using System.Numerics;
using System.Runtime.InteropServices.WindowsRuntime;
using Microsoft.UI.Composition;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Motion;
using Windows.Storage.Streams;
using Windows.UI;

namespace Wedged.WinUI.Controls;

/// <summary>Places the two neighbor previews alongside the live viewport.</summary>
public sealed partial class ParallaxViewportStage : UserControl
{
    private const float InterPageGapDip = 14f;
    internal static float Stride(float width) => width + InterPageGapDip;
    private const float RestNeighborScale = 0.95f;

    private Visual? _stageVisual;
    private Visual? _prevVisual;
    private Visual? _currentVisual;
    private Visual? _nextVisual;
    private FrameworkElement? _liveSlot;

    private HardwareRoundedClipHandle? _prevClip;
    private HardwareRoundedClipHandle? _currentClip;
    private HardwareRoundedClipHandle? _nextClip;

    private float _viewportWidth = 400f;
    private float _viewportHeight = 720f;
    private float _lastProgress;
    private readonly Dictionary<string, (byte[] Bytes, BitmapImage Image)> _decoded = new();
    private string? _prevId, _nextId;
    private int _generation;
    private bool _isActive;

    public bool HasPrevTab { get; private set; }
    public bool HasNextTab { get; private set; }
    public bool IsStageActive => _isActive;
    public float ViewportWidthDip => _viewportWidth;

    public ParallaxViewportStage()
    {
        InitializeComponent();
        Loaded += OnLoaded;
        Unloaded += OnUnloaded;
    }

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        EnsureVisuals();
    }

    internal void AttachViewport(FrameworkElement slot)
    {
        _liveSlot = slot;
        ElementCompositionPreview.SetIsTranslationEnabled(slot, true);
        _currentVisual = ElementCompositionPreview.GetElementVisual(slot);
    }

    private void OnUnloaded(object sender, RoutedEventArgs e)
    {
        CancelImmediate();
        _generation++;
        _prevClip?.Dispose();
        _prevClip = null;
        _currentClip?.Dispose();
        _currentClip = null;
        _nextClip?.Dispose();
        _nextClip = null;
        _stageVisual = null;
        _decoded.Clear();
    }

    private void EnsureVisuals()
    {
        if (_stageVisual is not null)
        {
            return;
        }

        ElementCompositionPreview.SetIsTranslationEnabled(PrevCardBorder, true);
        ElementCompositionPreview.SetIsTranslationEnabled(NextCardBorder, true);

        _stageVisual = ElementCompositionPreview.GetElementVisual(StageRootGrid);
        _prevVisual = ElementCompositionPreview.GetElementVisual(PrevCardBorder);
        _nextVisual = ElementCompositionPreview.GetElementVisual(NextCardBorder);
        _stageVisual.Clip = _stageVisual.Compositor.CreateInsetClip();

        _prevClip = ResponsiveMotionController.ApplyHardwareRoundedClip(PrevCardBorder, 12f);
        _nextClip = ResponsiveMotionController.ApplyHardwareRoundedClip(NextCardBorder, 12f);
    }

    private void OnStageSizeChanged(object sender, SizeChangedEventArgs e)
    {
        if (e.NewSize.Width > 1 && e.NewSize.Height > 1)
        {
            _viewportWidth = (float)e.NewSize.Width;
            _viewportHeight = (float)e.NewSize.Height;
            if (_isActive)
            {
                ApplyParallaxProgress(_lastProgress);
            }
        }
    }

    internal ImageSource? IncomingImage(int delta) =>
        (delta > 0 ? NextPreviewImage : PrevPreviewImage).Source;

    internal ImageSource? CachedImage(string id, IWebViewHostService? host) =>
        _decoded.TryGetValue(id, out var entry) && entry.Bytes == host?.GetCachedTabPreviewPng(id)
            ? entry.Image : null;

    public void BeginScrub(
        TabNodeSnapshot? prevTab,
        TabNodeSnapshot? nextTab,
        Color spaceAccent,
        IWebViewHostService? webViewHost)
    {
        EnsureVisuals();
        _isActive = true;
        _currentClip ??= ResponsiveMotionController.ApplyHardwareRoundedClip(_liveSlot!, 12f);
        _prevId = prevTab?.Id;
        _nextId = nextTab?.Id;

        HasPrevTab = prevTab is not null;
        HasNextTab = nextTab is not null;

        PrevCardBorder.Visibility = HasPrevTab ? Visibility.Visible : Visibility.Collapsed;
        NextCardBorder.Visibility = HasNextTab ? Visibility.Visible : Visibility.Collapsed;

        PopulateCardMetadata(prevTab, spaceAccent, PrevMonogramBadge, PrevMonogramText, PrevTitleText, PrevHostText, PrevPreviewImage);
        PopulateCardMetadata(nextTab, spaceAccent, NextMonogramBadge, NextMonogramText, NextTitleText, NextHostText, NextPreviewImage);

        ShowPreview(prevTab, PrevPreviewImage, webViewHost);
        ShowPreview(nextTab, NextPreviewImage, webViewHost);

        Opacity = 1;

        ApplyParallaxProgress(0f);
    }

    /// <summary>
    /// Updates all three viewport cards on the GPU compositor for a single 120Hz frame.
    /// normalizedProgress in [-1, +1]:
    ///   negative = dragging left (Current moves left, Next enters from right),
    ///   positive = dragging right (Current moves right, Prev enters from left).
    /// </summary>
    public void ApplyParallaxProgress(float normalizedProgress)
    {
        EnsureVisuals();
        _lastProgress = normalizedProgress;

        if (_prevVisual is null || _currentVisual is null || _nextVisual is null)
        {
            return;
        }

        var width = _viewportWidth;
        var height = _viewportHeight;
        var center = new Vector3(width * 0.5f, height * 0.5f, 0f);
        var stride = Stride(width);

        var offsetX = normalizedProgress * stride;
        var absP = Math.Clamp(Math.Abs(normalizedProgress), 0f, 1f);

        // Current card gently recesses 1.0 -> 0.95 as neighbor rises 0.95 -> 1.0
        var currentScale = 1f - ((1f - RestNeighborScale) * absP);
        var incomingScale = RestNeighborScale + ((1f - RestNeighborScale) * absP);

        _currentVisual.CenterPoint = center;
        _currentVisual.Properties.InsertVector3("Translation", new Vector3(offsetX, 0f, 0f));
        _currentVisual.Scale = new Vector3(currentScale, currentScale, 1f);

        if (HasPrevTab)
        {
            var prevScale = normalizedProgress > 0f ? incomingScale : RestNeighborScale;
            _prevVisual.CenterPoint = center;
            _prevVisual.Properties.InsertVector3("Translation", new Vector3(offsetX - stride, 0f, 0f));
            _prevVisual.Scale = new Vector3(prevScale, prevScale, 1f);
        }

        if (HasNextTab)
        {
            var nextScale = normalizedProgress < 0f ? incomingScale : RestNeighborScale;
            _nextVisual.CenterPoint = center;
            _nextVisual.Properties.InsertVector3("Translation", new Vector3(offsetX + stride, 0f, 0f));
            _nextVisual.Scale = new Vector3(nextScale, nextScale, 1f);
        }
    }

    public void CancelImmediate()
    {
        if (!_isActive) return;
        _currentClip?.Dispose();
        _currentClip = null;
        _prevId = _nextId = null;
        _isActive = false;
        Opacity = 0;
        foreach (var visual in new[] { _prevVisual, _currentVisual, _nextVisual })
        {
            if (visual == null) continue;
            visual.Properties.InsertVector3("Translation", Vector3.Zero);
            visual.Scale = Vector3.One;
        }
        PrevPreviewImage.Source = NextPreviewImage.Source = null;
    }

    private static void PopulateCardMetadata(
        TabNodeSnapshot? tab,
        Color spaceAccent,
        Border monogramBadge,
        TextBlock monogramText,
        TextBlock titleText,
        TextBlock hostText,
        Image previewImage)
    {
        previewImage.Source = null;
        previewImage.Visibility = Visibility.Collapsed;

        if (tab is null)
        {
            return;
        }

        monogramBadge.BorderBrush = new SolidColorBrush(WedgedUiHelpers.WithAlpha(spaceAccent, 180));
        monogramBadge.Background = new SolidColorBrush(WedgedUiHelpers.WithAlpha(spaceAccent, 38));
        monogramText.Text = WedgedUiHelpers.ExtractMonogram(tab.Title, tab.Url);
        titleText.Text = WedgedUiHelpers.DisplayPageTitle(tab.Title, tab.Url);
        hostText.Text = WedgedUiHelpers.ExtractDisplayAddress(tab.Url);
    }

    private void ShowPreview(TabNodeSnapshot? tab, Image image, IWebViewHostService? host)
    {
        if (tab == null || host?.GetCachedTabPreviewPng(tab.Id) is not { Length: > 0 } bytes) return;
        if (_decoded.TryGetValue(tab.Id, out var cached) && cached.Bytes == bytes)
            SetPreview(image, cached.Image);
        else
            _ = WarmAsync(tab.Id, bytes, host);
    }

    private static void SetPreview(Image image, BitmapImage bitmap)
    {
        image.Source = bitmap;
        image.Visibility = Visibility.Visible;
    }

    // Compare the actual capture, since two scroll positions share a URL.
    internal async Task WarmAsync(string id, byte[] pngBytes, IWebViewHostService host)
    {
        var generation = _generation;
        try
        {
            using var stream = new InMemoryRandomAccessStream();
            await stream.WriteAsync(pngBytes.AsBuffer());
            stream.Seek(0);
            var bitmap = new BitmapImage();
            await bitmap.SetSourceAsync(stream);
            if (generation != _generation || host.GetCachedTabPreviewPng(id) != pngBytes) return;
            _decoded.Remove(id);
            if (_decoded.Count >= 5) _decoded.Remove(_decoded.Keys.First());
            _decoded.Add(id, (pngBytes, bitmap));
            if (_prevId == id) SetPreview(PrevPreviewImage, bitmap);
            if (_nextId == id) SetPreview(NextPreviewImage, bitmap);
        }
        catch (Exception ex)
        {
            System.Diagnostics.Debug.WriteLine(ex);
        }
    }
}
