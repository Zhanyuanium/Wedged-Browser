using System.Diagnostics;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.Windows.AppLifecycle;
using Wedged.WinUI.Services;

namespace Wedged.WinUI;

public static class Program
{
    internal static AppActivationArguments? InitialActivationArgs { get; private set; }
    private static IDisposable? _pipeListener;

    [STAThread]
    public static int Main(string[] args)
    {
        WinRT.ComWrappersSupport.InitializeComWrappers();

        AppActivationArguments? activated = null;
        try
        {
            activated = AppInstance.GetCurrent().GetActivatedEventArgs();
        }
        catch (Exception ex)
        {
            Debug.WriteLine(ex);
        }
        InitialActivationArgs = activated;

        if (!ActivationRouter.IsStandalonePwaInvocation(args) && !ActivationRouter.IsIndependentWindowInvocation(args))
        {
            AppInstance? primary = null;
            try
            {
                primary = AppInstance.FindOrRegisterForKey(ActivationRouter.GetPrimaryInstanceKey(args));
            }
            catch (Exception ex)
            {
                Debug.WriteLine(ex);
            }

            if (primary is not null && !primary.IsCurrent)
            {
                var redirected = Task.Run(() =>
                    ActivationRouter.TryForwardToPrimaryAsync(primary, activated, args))
                    .GetAwaiter()
                    .GetResult();
                if (redirected)
                {
                    return 0;
                }
            }
            else
            {
                if (primary is not null)
                {
                    primary.Activated += OnPrimaryInstanceActivated;
                }
                _pipeListener = ActivationRouter.StartPrimaryPipeListener(
                    args,
                    payload => App.EnqueueExternalPayload(payload));
            }
        }

        try
        {
            Application.Start(p =>
            {
                var context = new DispatcherQueueSynchronizationContext(DispatcherQueue.GetForCurrentThread());
                SynchronizationContext.SetSynchronizationContext(context);
                _ = new App();
            });
        }
        finally
        {
            _pipeListener?.Dispose();
            _pipeListener = null;
        }

        return 0;
    }

    private static void OnPrimaryInstanceActivated(object? sender, AppActivationArguments args)
    {
        _ = Task.Run(async () =>
        {
            var payload = await ActivationRouter.FromActivationArgsAsync(args).ConfigureAwait(false);
            App.EnqueueExternalPayload(payload);
        });
    }
}
