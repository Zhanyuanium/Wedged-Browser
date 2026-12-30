using System.Diagnostics;
using System.IO.Pipes;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using Microsoft.Windows.AppLifecycle;
using Wedged.WinUI.Contracts;
using Windows.ApplicationModel.Activation;
using Windows.ApplicationModel.DataTransfer;
using Windows.ApplicationModel.DataTransfer.ShareTarget;
using Windows.Storage;

namespace Wedged.WinUI.Services;

internal sealed record ActivationPayload(IReadOnlyList<string> Targets, string? LocalFolder)
{
    public static ActivationPayload Empty { get; } = new(Array.Empty<string>(), null);
    public bool IsEmpty => Targets.Count == 0 && string.IsNullOrWhiteSpace(LocalFolder);
}

internal static partial class ActivationRouter
{
    private const int AsfwAny = -1;

    [LibraryImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static partial bool AllowSetForegroundWindow(int processId);

    internal static string GetPrimaryInstanceKey(IReadOnlyList<string> args) =>
        $"Wedged.Main.{ComputeScopeHash(args)}";

    private static string GetPipeName(IReadOnlyList<string> args) =>
        $"Wedged.SingleInstance.{ComputeScopeHash(args)}";

    private static string ComputeScopeHash(IReadOnlyList<string> args)
    {
        var profileRoot = FindOption(args, "user-data-dir")
            ?? FindOption(args, "db-path")
            ?? AppPaths.DefaultProfile;
        var identity = $"{Environment.UserName}|{Path.GetFullPath(profileRoot).TrimEnd('\\', '/').ToLowerInvariant()}";
        var hash = SHA256.HashData(Encoding.UTF8.GetBytes(identity));
        return Convert.ToHexString(hash)[..16].ToLowerInvariant();
    }

    internal static bool IsIndependentWindowInvocation(IReadOnlyList<string> args) =>
        args.Contains("--new-window", StringComparer.OrdinalIgnoreCase) ||
        args.Contains("--private", StringComparer.OrdinalIgnoreCase);

    internal static bool IsStandalonePwaInvocation(IReadOnlyList<string> args)
    {
        foreach (var arg in args)
        {
            if (arg.StartsWith("--pwa=", StringComparison.OrdinalIgnoreCase))
            {
                return true;
            }
        }
        return false;
    }

    internal static string? FindOption(IReadOnlyList<string> args, string name)
    {
        var prefix = $"--{name}=";
        for (var i = args.Count - 1; i >= 0; i--)
        {
            if (args[i].StartsWith(prefix, StringComparison.OrdinalIgnoreCase))
            {
                var value = args[i][prefix.Length..].Trim();
                if (value.Length >= 2 && value[0] == '"' && value[^1] == '"')
                {
                    value = value[1..^1];
                }
                return string.IsNullOrWhiteSpace(value) ? null : value;
            }
        }
        return null;
    }

    internal static bool TryNormalizeNavigableTarget(string? raw, out string normalized)
    {
        normalized = string.Empty;
        if (string.IsNullOrWhiteSpace(raw))
        {
            return false;
        }

        if (LocalFileUri.TryNormalize(raw, out var fileUri))
        {
            normalized = fileUri;
            return true;
        }

        var trimmed = raw.Trim();
        if (trimmed.Length >= 2 && trimmed[0] == '"' && trimmed[^1] == '"')
        {
            trimmed = trimmed[1..^1].Trim();
        }

        if (Uri.TryCreate(trimmed, UriKind.Absolute, out var uri) &&
            uri.Scheme is "https" or "http" or "about")
        {
            normalized = uri.Scheme == "about" ? trimmed : uri.AbsoluteUri;
            return true;
        }

        return false;
    }

    internal static ActivationPayload FromCommandLine(IReadOnlyList<string> args)
    {
        var targets = new List<string>();
        if (FindOption(args, "open-url") is { } openUrl &&
            TryNormalizeNavigableTarget(openUrl, out var normalizedOptionUrl))
        {
            AddDistinct(targets, normalizedOptionUrl);
        }

        foreach (var arg in args)
        {
            if (string.IsNullOrWhiteSpace(arg) || arg.StartsWith("--", StringComparison.Ordinal))
            {
                continue;
            }

            if (TryNormalizeNavigableTarget(arg, out var normalizedArg))
            {
                AddDistinct(targets, normalizedArg);
            }
        }

        var localFolder = FindOption(args, "open-local-folder");
        return new ActivationPayload(targets, localFolder);
    }

    internal static async Task<ActivationPayload> FromActivationArgsAsync(
        AppActivationArguments? activated,
        IReadOnlyList<string>? cliArgs = null)
    {
        var targets = new List<string>();
        string? localFolder = null;

        if (cliArgs is not null)
        {
            var cliPayload = FromCommandLine(cliArgs);
            foreach (var item in cliPayload.Targets)
            {
                AddDistinct(targets, item);
            }
            localFolder = cliPayload.LocalFolder;
        }

        if (activated is null)
        {
            return new ActivationPayload(targets, localFolder);
        }

        try
        {
            switch (activated.Kind)
            {
                case ExtendedActivationKind.File when activated.Data is IFileActivatedEventArgs fileArgs:
                    ExtractFileTargets(fileArgs.Files, targets);
                    break;

                case ExtendedActivationKind.ShareTarget when activated.Data is IShareTargetActivatedEventArgs shareArgs:
                    await ExtractShareTargetsAsync(shareArgs.ShareOperation, targets).ConfigureAwait(false);
                    break;

                case ExtendedActivationKind.Protocol when activated.Data is IProtocolActivatedEventArgs protocolArgs:
                    if (TryNormalizeNavigableTarget(protocolArgs.Uri?.AbsoluteUri, out var protocolTarget))
                    {
                        AddDistinct(targets, protocolTarget);
                    }
                    break;

                case ExtendedActivationKind.Launch when cliArgs is null && activated.Data is ILaunchActivatedEventArgs launchArgs:
                    if (!string.IsNullOrWhiteSpace(launchArgs.Arguments))
                    {
                        var parsedArgs = SplitCommandLine(launchArgs.Arguments);
                        var launchPayload = FromCommandLine(parsedArgs);
                        foreach (var item in launchPayload.Targets)
                        {
                            AddDistinct(targets, item);
                        }
                        localFolder ??= launchPayload.LocalFolder;
                    }
                    break;
            }
        }
        catch (Exception ex)
        {
            Debug.WriteLine(ex);
        }

        return new ActivationPayload(targets, localFolder);
    }

    internal static async Task<bool> TryForwardToPrimaryAsync(
        AppInstance primaryInstance,
        AppActivationArguments? activated,
        IReadOnlyList<string> cliArgs)
    {
        try
        {
            AllowSetForegroundWindow(AsfwAny);
        }
        catch (Exception ex)
        {
            Debug.WriteLine(ex);
        }

        var payload = await FromActivationArgsAsync(activated, cliArgs).ConfigureAwait(false);
        if (await TrySendOverPipeAsync(GetPipeName(cliArgs), payload).ConfigureAwait(false))
        {
            return true;
        }

        if (activated is not null && activated.Kind != ExtendedActivationKind.ShareTarget)
        {
            try
            {
                await primaryInstance.RedirectActivationToAsync(activated).AsTask().ConfigureAwait(false);
                return true;
            }
            catch (Exception ex)
            {
                Debug.WriteLine(ex);
            }
        }

        return false;
    }

    internal static IDisposable StartPrimaryPipeListener(IReadOnlyList<string> cliArgs, Action<ActivationPayload> onPayloadReceived)
    {
        var cts = new CancellationTokenSource();
        var pipeName = GetPipeName(cliArgs);
        _ = RunPipeServerLoopAsync(pipeName, onPayloadReceived, cts.Token);
        return new PipeListenerSubscription(cts);
    }

    private static async Task<bool> TrySendOverPipeAsync(string pipeName, ActivationPayload payload)
    {
        try
        {
            await using var client = new NamedPipeClientStream(".", pipeName, PipeDirection.Out, PipeOptions.Asynchronous);
            using var timeoutCts = new CancellationTokenSource(TimeSpan.FromMilliseconds(500));
            await client.ConnectAsync(timeoutCts.Token).ConfigureAwait(false);

            await using var buffer = new MemoryStream();
            await using (var writer = new BinaryWriter(buffer, Encoding.UTF8, leaveOpen: true))
            {
                writer.Write(1); // Wire format version 1
                writer.Write(payload.LocalFolder ?? string.Empty);
                writer.Write(payload.Targets.Count);
                foreach (var target in payload.Targets)
                {
                    writer.Write(target);
                }
            }

            buffer.Position = 0;
            await buffer.CopyToAsync(client, timeoutCts.Token).ConfigureAwait(false);
            await client.FlushAsync(timeoutCts.Token).ConfigureAwait(false);
            return true;
        }
        catch (Exception ex)
        {
            Debug.WriteLine(ex);
            return false;
        }
    }

    private static async Task RunPipeServerLoopAsync(string pipeName, Action<ActivationPayload> onPayloadReceived, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                await using var server = new NamedPipeServerStream(
                    pipeName,
                    PipeDirection.In,
                    NamedPipeServerStream.MaxAllowedServerInstances,
                    PipeTransmissionMode.Byte,
                    PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly);

                await server.WaitForConnectionAsync(ct).ConfigureAwait(false);

                using var memory = new MemoryStream();
                await server.CopyToAsync(memory, ct).ConfigureAwait(false);
                memory.Position = 0;

                if (memory.Length > 0)
                {
                    using var reader = new BinaryReader(memory, Encoding.UTF8, leaveOpen: true);
                    var version = reader.ReadInt32();
                    if (version == 1)
                    {
                        var folder = reader.ReadString();
                        var count = Math.Clamp(reader.ReadInt32(), 0, 128);
                        var targets = new List<string>(count);
                        for (var i = 0; i < count; i++)
                        {
                            var item = reader.ReadString();
                            if (!string.IsNullOrWhiteSpace(item))
                            {
                                AddDistinct(targets, item);
                            }
                        }

                        onPayloadReceived(new ActivationPayload(
                            targets,
                            string.IsNullOrWhiteSpace(folder) ? null : folder));
                    }
                }
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (Exception ex)
            {
                Debug.WriteLine(ex);
                try { await Task.Delay(100, ct).ConfigureAwait(false); }
                catch (OperationCanceledException) { break; }
            }
        }
    }

    private static void ExtractFileTargets(IReadOnlyList<IStorageItem>? items, List<string> targets)
    {
        if (items is null)
        {
            return;
        }

        foreach (var item in items)
        {
            if (!string.IsNullOrWhiteSpace(item?.Path) &&
                LocalFileUri.TryNormalize(item.Path, out var fileUri))
            {
                AddDistinct(targets, fileUri);
            }
        }
    }

    private static async Task ExtractShareTargetsAsync(ShareOperation? shareOperation, List<string> targets)
    {
        if (shareOperation is null)
        {
            return;
        }

        try
        {
            var data = shareOperation.Data;
            if (data is not null)
            {
                if (data.Contains(StandardDataFormats.StorageItems))
                {
                    var items = await data.GetStorageItemsAsync().AsTask().ConfigureAwait(false);
                    ExtractFileTargets(items, targets);
                }

                if (data.Contains(StandardDataFormats.WebLink))
                {
                    var webLink = await data.GetWebLinkAsync().AsTask().ConfigureAwait(false);
                    if (TryNormalizeNavigableTarget(webLink?.AbsoluteUri, out var normalizedLink))
                    {
                        AddDistinct(targets, normalizedLink);
                    }
                }

                if (data.Contains(StandardDataFormats.ApplicationLink))
                {
                    var appLink = await data.GetApplicationLinkAsync().AsTask().ConfigureAwait(false);
                    if (TryNormalizeNavigableTarget(appLink?.AbsoluteUri, out var normalizedAppLink))
                    {
                        AddDistinct(targets, normalizedAppLink);
                    }
                }

                if (data.Contains(StandardDataFormats.Uri))
                {
                    var sharedUri = await data.GetUriAsync().AsTask().ConfigureAwait(false);
                    if (TryNormalizeNavigableTarget(sharedUri?.AbsoluteUri, out var normalizedUri))
                    {
                        AddDistinct(targets, normalizedUri);
                    }
                }

                if (targets.Count == 0 && data.Contains(StandardDataFormats.Text))
                {
                    var text = await data.GetTextAsync().AsTask().ConfigureAwait(false);
                    ExtractTargetsFromSharedText(text, targets);
                }
            }
        }
        catch (Exception ex)
        {
            Debug.WriteLine(ex);
        }
        finally
        {
            try { shareOperation.ReportCompleted(); }
            catch (Exception ex) { Debug.WriteLine(ex); }
        }
    }

    internal static void ExtractTargetsFromSharedText(string? text, List<string> targets)
    {
        if (string.IsNullOrWhiteSpace(text))
        {
            return;
        }

        var trimmed = text.Trim();
        if (TryNormalizeNavigableTarget(trimmed, out var direct))
        {
            AddDistinct(targets, direct);
            return;
        }

        foreach (var line in trimmed.Split(['\r', '\n'], StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
        {
            if (TryNormalizeNavigableTarget(line, out var lineTarget))
            {
                AddDistinct(targets, lineTarget);
                continue;
            }

            foreach (var token in line.Split([' ', '\t'], StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
            {
                var candidate = token.Trim('"', '\'', '<', '>', '(', ')', '[', ']', ',', ';');
                if (TryNormalizeNavigableTarget(candidate, out var tokenTarget))
                {
                    AddDistinct(targets, tokenTarget);
                }
            }
        }
    }

    internal static IReadOnlyList<string> SplitCommandLine(string commandLine)
    {
        var args = new List<string>();
        if (string.IsNullOrWhiteSpace(commandLine))
        {
            return args;
        }

        var current = new StringBuilder();
        var inQuotes = false;
        var hasToken = false;

        for (var i = 0; i < commandLine.Length; i++)
        {
            var ch = commandLine[i];
            if (ch == '\\')
            {
                var backslashes = 1;
                while (i + 1 < commandLine.Length && commandLine[i + 1] == '\\')
                {
                    backslashes++;
                    i++;
                }

                if (i + 1 < commandLine.Length && commandLine[i + 1] == '"')
                {
                    current.Append('\\', backslashes / 2);
                    if (backslashes % 2 == 0)
                    {
                        inQuotes = !inQuotes;
                    }
                    else
                    {
                        current.Append('"');
                    }
                    i++;
                    hasToken = true;
                }
                else
                {
                    current.Append('\\', backslashes);
                    hasToken = true;
                }
            }
            else if (ch == '"')
            {
                inQuotes = !inQuotes;
                hasToken = true;
            }
            else if (char.IsWhiteSpace(ch) && !inQuotes)
            {
                if (hasToken)
                {
                    args.Add(current.ToString());
                    current.Clear();
                    hasToken = false;
                }
            }
            else
            {
                current.Append(ch);
                hasToken = true;
            }
        }

        if (hasToken)
        {
            args.Add(current.ToString());
        }

        return args;
    }

    private static void AddDistinct(List<string> list, string value)
    {
        if (!list.Contains(value, StringComparer.Ordinal))
        {
            list.Add(value);
        }
    }

    private sealed class PipeListenerSubscription(CancellationTokenSource cts) : IDisposable
    {
        public void Dispose()
        {
            try { cts.Cancel(); }
            catch (ObjectDisposedException) { }
            cts.Dispose();
        }
    }
}
