using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.Web.WebView2.Core;
using Status = Microsoft.Web.WebView2.Core.CoreWebView2WebErrorStatus;

namespace Wedged.WinUI.Controls;

public sealed partial class PageLoadError : UserControl
{
    private CoreWebView2? _page;
    private Status _status;

    public PageLoadError()
    {
        InitializeComponent();
        WedgedStrings.Localize(this, Refresh);
    }

    // Leave certificate warnings, authentication and interstitials to the browser.
    internal void Update(CoreWebView2? page, Status status)
    {
        _status = status;
        _page = status is Status.HostNameNotResolved or Status.Timeout or Status.CannotConnect
            or Status.Disconnected or Status.ConnectionAborted or Status.ConnectionReset ? page : null;
        Visibility = _page == null ? Visibility.Collapsed : Visibility.Visible;
        Refresh();
    }

    private void Refresh()
    {
        if (_page == null) return;
        Heading.Text = WedgedStrings.Get("error.title");
        Message.Text = _status switch
        {
            Status.Timeout => WedgedStrings.Get("error.timeout"),
            Status.Disconnected => WedgedStrings.Get("error.offline"),
            _ => WedgedStrings.Format("error.load", "url", _page.Source)
        };
        Retry.Content = WedgedStrings.Get("common.retry");
    }

    private void OnRetry(object sender, RoutedEventArgs args) => _page?.Reload();
}
