using System.Diagnostics;
using System.Runtime.InteropServices;
using Microsoft.Web.WebView2.Core;
using Microsoft.Win32.SafeHandles;

namespace Wedged.WinUI.Services;

// Independent windows and PWAs can share the same WebView2 browser. Keep
// the profile lease until the last controller in this process is gone.
internal sealed partial class WebViewProcessLifetime(string directory)
{
    private readonly string _name = ActivationRouter.GetPrimaryInstanceKey(new[] { "--user-data-dir=" + directory }) + ".WebView";
    private EventWaitHandle? _lease;

    internal void Acquire() => _lease ??= new EventWaitHandle(false, EventResetMode.ManualReset, _name);

    internal async Task DrainAsync(CoreWebView2Environment? environment)
    {
        if (environment == null) return;
        var browser = environment.GetProcessInfos().FirstOrDefault(p => p.Kind == CoreWebView2ProcessKind.Browser);
        if (browser == null) return;
        var start = Stopwatch.GetTimestamp();
        var processes = BrowserProcesses((int)browser.ProcessId);
        await Task.Run(() =>
        {
            try
            {
                // Leave time for Chromium's normal profile flush and for the
                // shell to exit inside the same half-second close budget.
                foreach (var process in processes)
                {
                    var remaining = 200 - (int)Stopwatch.GetElapsedTime(start).TotalMilliseconds;
                    if (remaining <= 0 || !process.WaitForExit(remaining)) break;
                }
                _lease?.Dispose();
                if (EventWaitHandle.TryOpenExisting(_name, out var shared))
                {
                    shared.Dispose();
                    return;
                }
                foreach (var process in processes)
                {
                    try { if (!process.HasExited) process.Kill(); }
                    catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception)
                    {
                        Debug.WriteLine(ex);
                    }
                }
            }
            finally { foreach (var process in processes) process.Dispose(); }
        });
    }

    // GetProcessInfos omits crashpad. Snapshot the browser's own children
    // before Close can orphan them, pinning handles against PID reuse.
    private static List<Process> BrowserProcesses(int browserId)
    {
        List<Process> result = [];
        int owner = 0;
        HashSet<int> live = [];
        using var snapshot = CreateToolhelp32Snapshot(2, 0);
        if (snapshot.IsInvalid) return result;
        var entry = new ProcessEntry { Size = (uint)Marshal.SizeOf<ProcessEntry>() };
        if (!Process32FirstW(snapshot, ref entry)) return result;
        do
        {
            live.Add(entry.Id);
            if (entry.Id == browserId) owner = entry.ParentId;
            if (entry.Id != browserId && entry.ParentId != browserId) continue;
            try
            {
                var process = Process.GetProcessById(entry.Id);
                if (process.ProcessName == "msedgewebview2" && !process.HasExited)
                {
                    _ = process.Handle;
                    result.Add(process);
                }
                else process.Dispose();
            }
            catch (Exception ex) when (ex is ArgumentException or InvalidOperationException or System.ComponentModel.Win32Exception)
            {
                Debug.WriteLine(ex);
            }
        } while (Process32NextW(snapshot, ref entry));
        // An older host sharing this profile may not hold a lease.
        if (owner != Environment.ProcessId && live.Contains(owner))
        {
            foreach (var process in result) process.Dispose();
            return [];
        }
        return result;
    }

    [StructLayout(LayoutKind.Sequential)]
    private unsafe struct ProcessEntry
    {
        public uint Size, Usage;
        public int Id;
        public nuint Heap;
        public uint Module, Threads;
        public int ParentId, Priority;
        public uint Flags;
        public fixed char FileName[260];
    }

    [LibraryImport("kernel32.dll")]
    private static partial SafeFileHandle CreateToolhelp32Snapshot(uint flags, uint processId);

    [LibraryImport("kernel32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static partial bool Process32FirstW(SafeFileHandle snapshot, ref ProcessEntry entry);

    [LibraryImport("kernel32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static partial bool Process32NextW(SafeFileHandle snapshot, ref ProcessEntry entry);
}
