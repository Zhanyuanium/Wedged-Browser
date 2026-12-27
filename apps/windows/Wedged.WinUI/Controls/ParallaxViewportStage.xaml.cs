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

/// <summary>
/// 120Hz Compositor-driven dual-viewport parallax pan overlay for Narrow Mode horizontal capsule scrubbing.
/// Shows current and adjacent tab previews translating smoothly side-by-side with a 14dip gap
/// and subtle 0.96 -> 1.0 depth scale while WebView2 remains untouched underneath.
/// </summary>
public sealed partial class ParallaxViewportStage : UserControl
{
    private const float InterPageGapDip = 14f;
    private const float RestNeighborScale = 0.96f;

    private Visual? _stageVisual;
    private Visual? _prevVisual;
    private Visual? _currentVisual;
    private Visual? _nextVisual;
    private Compositor? _compositor;

    private HardwareRoundedClipHandle? _prevClip;
    private HardwareRoundedClipHandle? _currentClip;
    private HardwareRoundedClipHandle? _nextClip;

    private float _viewportWidth = 400f;
    private float _viewportHeight = 720f;
    private float _lastProgress;
    private int _scrubSessionId;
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
        UpdateClipBounds();
    }

    private void OnUnloaded(object sender, RoutedEventArgs e)
    {
        _prevClip?.Dispose();
        _prevClip = null;
        _currentClip?.Dispose();
        _currentClip = null;
        _nextClip?.Dispose();
        _nextClip = null;
    }

    private void EnsureVisuals()
    {
        if (_stageVisual is not null)
        {
            return;
        }

        ElementCompositionPreview.SetIsTranslationEnabled(PrevCardBorder, true);
        ElementCompositionPreview.SetIsTranslationEnabled(CurrentCardBorder, true);
        ElementCompositionPreview.SetIsTranslationEnabled(NextCardBorder, true);

        _stageVisual = ElementCompositionPreview.GetElementVisual(StageRootGrid);
        _prevVisual = ElementCompositionPreview.GetElementVisual(PrevCardBorder);
        _currentVisual = ElementCompositionPreview.GetElementVisual(CurrentCardBorder);
        _nextVisual = ElementCompositionPreview.GetElementVisual(NextCardBorder);
        _compositor = _stageVisual.Compositor;

        _prevClip = ResponsiveMotionController.ApplyHardwareRoundedClip(PrevCardBorder, 12f);
        _currentClip = ResponsiveMotionController.ApplyHardwareRoundedClip(CurrentCardBorder, 12f);
        _nextClip = ResponsiveMotionController.ApplyHardwareRoundedClip(NextCardBorder, 12f);
    }

    private void OnStageSizeChanged(object sender, SizeChangedEventArgs e)
    {
        if (e.NewSize.Width > 1 && e.NewSize.Height > 1)
        {
            _viewportWidth = (float)e.NewSize.Width;
            _viewportHeight = (float)e.NewSize.Height;
            UpdateClipBounds();
            if (_isActive)
            {
                ApplyParallaxProgress(_lastProgress);
            }
        }
    }

    private void UpdateClipBounds()
    {
        if (_stageVisual is null || _compositor is null)
        {
            return;
        }

        // Clip the parallax stage strictly to the viewport slot bounds
        _stageVisual.Clip = _compositor.CreateInsetClip(0f, 0f, 0f, 0f);
    }

    /// <summary>
    /// Prepares current, previous, and next tab previews and activates the parallax stage.
    /// Zero FFI calls happen on subsequent 120Hz frames.
    /// </summary>
    public void BeginScrub(
        TabNodeSnapshot? prevTab,
        TabNodeSnapshot? currentTab,
        TabNodeSnapshot? nextTab,
        Color spaceAccent,
        IWebViewHostService? webViewHost)
    {
        EnsureVisuals();
        var session = Interlocked.Increment(ref _scrubSessionId);
        _isActive = true;

        HasPrevTab = prevTab is not null;
        HasNextTab = nextTab is not null;

        PrevCardBorder.Visibility = HasPrevTab ? Visibility.Visible : Visibility.Collapsed;
        NextCardBorder.Visibility = HasNextTab ? Visibility.Visible : Visibility.Collapsed;

        PopulateCardMetadata(prevTab, spaceAccent, PrevMonogramBadge, PrevMonogramText, PrevTitleText, PrevHostText, PrevPreviewImage);
        PopulateCardMetadata(currentTab, spaceAccent, CurrentMonogramBadge, CurrentMonogramText, CurrentTitleText, CurrentHostText, CurrentPreviewImage);
        PopulateCardMetadata(nextTab, spaceAccent, NextMonogramBadge, NextMonogramText, NextTitleText, NextHostText, NextPreviewImage);

        if (webViewHost is not null)
        {
            if (prevTab is not null)
            {
                var cachedPrev = webViewHost.GetCachedTabPreviewPng(prevTab.Id);
                if (cachedPrev is { Length: > 0 })
                {
                    _ = ApplyPreviewBytesAsync(cachedPrev, PrevPreviewImage, session);
                }
            }

            if (nextTab is not null)
            {
                var cachedNext = webViewHost.GetCachedTabPreviewPng(nextTab.Id);
                if (cachedNext is { Length: > 0 })
                {
                    _ = ApplyPreviewBytesAsync(cachedNext, NextPreviewImage, session);
                }
            }

            if (currentTab is not null)
            {
                var cachedCurrent = webViewHost.GetCachedTabPreviewPng(currentTab.Id);
                if (cachedCurrent is { Length: > 0 })
                {
                    _ = ApplyPreviewBytesAsync(cachedCurrent, CurrentPreviewImage, session);
                }

                // Refresh live snapshot asynchronously without blocking first scrub frame
                _ = CaptureAndApplyLivePreviewAsync(webViewHost, currentTab.Id, CurrentPreviewImage, session);
            }
        }

        Visibility = Visibility.Visible;
        if (_stageVisual is not null)
        {
            _stageVisual.StopAnimation("Opacity");
            _stageVisual.Opacity = 1f;
        }

        ApplyParallaxProgress(0f);
    }

    /// <summary>
    /// Updates all three viewport cards on the GPU compositor for a single 120Hz frame.
    /// normalizedProgress in [-1.15, +1.15]:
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

        var width = Math.Max(_viewportWidth, 240f);
        var height = Math.Max(_viewportHeight, 320f);
        var center = new Vector3(width * 0.5f, height * 0.5f, 0f);
        var stride = width + InterPageGapDip;

        var offsetX = normalizedProgress * stride;
        var absP = Math.Clamp(Math.Abs(normalizedProgress), 0f, 1f);

        // Current card gently recesses 1.0 -> 0.96 as neighbor rises 0.96 -> 1.0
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

    /// <summary>
    /// Smoothly crossfades the preview stage out once the underlying real WebView2 is ready
    /// (or when the scrub snapped back to the current tab).
    /// </summary>
    public async Task FadeOutAndHideAsync(int durationMs = 130)
    {
        var session = _scrubSessionId;
        if (!_isActive)
        {
            return;
        }

        if (_stageVisual is not null && _compositor is not null && durationMs > 0)
        {
            var fade = _compositor.CreateScalarKeyFrameAnimation();
            fade.InsertKeyFrame(1f, 0f);
            fade.Duration = TimeSpan.FromMilliseconds(durationMs);
            _stageVisual.StartAnimation("Opacity", fade);
            await Task.Delay(durationMs);
        }

        if (session != _scrubSessionId)
        {
            // A new scrub interrupted the fade-out mid-flight
            return;
        }

        _isActive = false;
        Visibility = Visibility.Collapsed;
        if (_stageVisual is not null)
        {
            _stageVisual.Opacity = 1f;
        }
    }

    public void CancelImmediate()
    {
        Interlocked.Increment(ref _scrubSessionId);
        _isActive = false;
        Visibility = Visibility.Collapsed;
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
        titleText.Text = string.IsNullOrWhiteSpace(tab.Title)
            ? WedgedUiHelpers.ExtractDisplayHost(tab.Url)
            : tab.Title;
        hostText.Text = WedgedUiHelpers.ExtractDisplayHost(tab.Url);
    }

    private async Task CaptureAndApplyLivePreviewAsync(
        IWebViewHostService webViewHost,
        string tabId,
        Image targetImage,
        int session)
    {
        try
        {
            var bytes = await webViewHost.CaptureTabPreviewPngAsync(tabId);
            if (bytes is { Length: > 0 } && session == _scrubSessionId)
            {
                await ApplyPreviewBytesAsync(bytes, targetImage, session);
            }
        }
        catch
        {
            // Keep branded fallback card visible on capture error
        }
    }

    private async Task ApplyPreviewBytesAsync(byte[] pngBytes, Image targetImage, int session)
    {
        try
        {
            using var stream = new InMemoryRandomAccessStream();
            await stream.WriteAsync(pngBytes.AsBuffer());
            stream.Seek(0);

            if (session != _scrubSessionId)
            {
                return;
            }

            var bitmap = new BitmapImage();
            await bitmap.SetSourceAsync(stream);

            if (session != _scrubSessionId)
            {
                return;
            }

            targetImage.Source = bitmap;
            targetImage.Visibility = Visibility.Visible;
        }
        catch
        {
            // Keep branded fallback card visible on decode error
        }
    }
}
