using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media.Imaging;
using Windows.Storage.Streams;
using System.Runtime.InteropServices.WindowsRuntime;

namespace Wedged.WinUI.Controls;

// The first child is the placeholder. Keep it until the PNG actually decodes.
public sealed partial class SiteIconView : Grid
{
    private readonly Image _image = new();
    private int _request;
    private static event Action<string, string>? Changed;

    public static readonly DependencyProperty UrlProperty = DependencyProperty.Register(
        nameof(Url), typeof(string), typeof(SiteIconView),
        new PropertyMetadata(null, (owner, _) => ((SiteIconView)owner).Refresh()));

    public string? Url
    {
        get => (string?)GetValue(UrlProperty);
        set => SetValue(UrlProperty, value);
    }

    public SiteIconView()
    {
        Loaded += (_, _) =>
        {
            if (!Children.Contains(_image)) Children.Add(_image);
            Changed += OnIconChanged;
            Refresh();
        };
        Unloaded += (_, _) =>
        {
            Changed -= OnIconChanged;
            _request++;
        };
        WedgedStrings.Localize(this, () => AutomationProperties.SetName(this, WedgedStrings.Get("a11y.siteIcon")));
    }

    internal static void Notify(string url, string path) => Changed?.Invoke(url, path);

    private void OnIconChanged(string url, string path)
    {
        if (Url == url) Refresh(path);
    }

    private async void Refresh(string? path = null)
    {
        if (!IsLoaded || Children.Count < 2) return;
        var request = ++_request;
        if (path == null)
        {
            _image.Source = null;
            Children[0].Opacity = 1;
        }
        if (!Uri.TryCreate(Url, UriKind.Absolute, out var uri) || uri.Scheme is not ("http" or "https")) return;
        var core = App.CurrentApp.CoreService;
        try
        {
            path ??= await Task.Run(() => core.ReadFavicon(uri.AbsoluteUri));
            if (path == null || request != _request) return;
            var bytes = await File.ReadAllBytesAsync(path);
            if (request != _request) return;
            using var stream = new InMemoryRandomAccessStream();
            await stream.WriteAsync(bytes.AsBuffer());
            stream.Seek(0);
            var bitmap = new BitmapImage();
            await bitmap.SetSourceAsync(stream);
            if (request != _request) return;
            _image.Source = bitmap;
            Children[0].Opacity = 0;
        }
        catch (Exception ex) { System.Diagnostics.Debug.WriteLine(ex); }
    }
}
