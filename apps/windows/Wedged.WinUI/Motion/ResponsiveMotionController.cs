using System.Diagnostics;
using System.Numerics;
using Microsoft.UI.Composition;
using Microsoft.UI.Composition.Interactions;
using Microsoft.UI.Input;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Wedged.WinUI.Controls;
using Windows.Foundation;

namespace Wedged.WinUI.Motion;

/// <summary>
/// 120Hz interactive composition motion engine for Wedged's responsive Windows 11 shell.
/// Powers:
///   1. Narrow Mode horizontal capsule scrub with coordinated dual-viewport parallax pan (~0.42x capsule ratio).
///   2. Narrow Mode pull-up continuous Hero Morph directly from bottom capsule into the active tab row.
///   3. True 3-pane continuous horizontal Space paging (strictly over tab content + Spaces strip).
///   4. Continuous GPU-only webpage scroll capsule shrink (zero WebView2 layout height mutation).
/// Every gesture enforces 1:1 progress binding, mid-flight interruptibility, true velocity projection, and zero FFI per frame.
/// </summary>
public sealed partial class ResponsiveMotionController : IInteractionTrackerOwner, IDisposable
{
    private const float HorizontalProjectionTauSec = 0.16f;
    private const float VerticalProjectionTauSec = 0.18f;
    private const float ScrubCommitProgressThreshold = 0.34f;
    private const float CapsuleParallaxRatio = 0.42f;
    private const float CapsuleRestCornerRadiusDip = 26f;
    private const float ActiveTabRowCornerRadiusDip = 10f;
    private const float ScrollShrinkFullDistanceDip = 96f;
    private const float ScrollExpandFullDistanceDip = 72f;

    private Compositor? _compositor;

    // Narrow Mode Capsule + Hero Morph + Parallax Stage visuals
    private FrameworkElement? _stageRootElement;
    private FrameworkElement? _capsuleElement;
    private Visual? _capsuleVisual;
    private HardwareRoundedClipHandle? _capsuleClip;
    private UIElement? _capsuleChromeContent;
    private UIElement? _capsuleMorphTabContent;
    private UIElement? _scrubFeedbackElement;
    private Visual? _scrubFeedbackVisual;
    private ParallaxViewportStage? _parallaxStage;

    private FrameworkElement? _drawerElement;
    private Visual? _drawerVisual;
    private UIElement? _drawerHandleElement;
    private UIElement? _scrimElement;
    private Visual? _scrimVisual;
    private Func<Rect?>? _activeTabTargetRectProvider;
    private Action<double>? _activeTabRowOpacitySetter;

    // Native Composition InteractionTracker + VisualInteractionSource (DirectManipulation)
    private InteractionTracker? _capsuleTracker;
    private VisualInteractionSource? _capsuleInteractionSource;

    // Active capsule gesture axis & state
    private GestureAxis _activeCapsuleAxis = GestureAxis.None;
    private bool _isCapsulePointerActive;

    // 1. Horizontal dual-viewport parallax scrub state
    private float _scrubProgress;
    private float _scrubCapsuleVisualX;
    private bool _isScrubSessionActive;
    private int _pendingScrubCommitDelta;
    private SpringFlightState _scrubProgressFlight;
    private SpringFlightState _scrubCapsuleXFlight;
    private readonly VelocityEstimator _scrubVelocity = new();

    // 2. Vertical Hero Morph drawer state (0.0 = floating capsule at rest, 1.0 = active tab row in open overview)
    private float _drawerProgress;
    private float _drawerTravelDistanceDip = 420f;
    private bool _isDrawerOpen;
    private bool _pendingDrawerTargetOpen;
    private Rect _cachedTargetActiveTabRect;
    private bool _hasCachedTargetRect;
    private SpringFlightState _drawerMorphFlight;
    private readonly VelocityEstimator _drawerVelocity = new();

    // 3. Continuous scroll-shrink state (pure GPU transform; never mutates WebView height)
    private float _scrollShrinkProgress;
    private float _scrollTranslateY;
    private float _scrollScale = 1f;
    private SpringFlightState _scrollResetFlight;

    // 4. Attached 3-pane horizontal Space paging channels (Wide Sidebar & Narrow Drawer)
    private readonly List<SpacePagingChannel> _spaceChannels = new();

    // Trackpad wheel-scrub settle timer
    private DispatcherTimer? _capsuleWheelSettleTimer;
    private bool _isRenderingHooked;
    private bool _disposed;

    /// <summary>
    /// Fired ONCE when horizontal capsule scrub begins so host can prepare adjacent tab previews.
    /// </summary>
    public event Action? TabScrubStarted;

    /// <summary>
    /// Fired ONCE when the horizontal parallax spring settles (-1 = prev, 0 = cancelled/snap back, +1 = next).
    /// Zero FFI calls happen during 120Hz frames.
    /// </summary>
    public event Action<int>? TabScrubSettled;

    /// <summary>
    /// Fired continuously on UI gesture updates for lightweight scrub hint text. Pure UI-only feedback.
    /// </summary>
    public event Action<float>? TabScrubPreviewChanged;

    /// <summary>
    /// Fired ONCE when the pull-up hero morph settles open or closed.
    /// </summary>
    public event Action<bool>? DrawerOpenStateChanged;

    /// <summary>
    /// Fired ONCE when a 3-pane horizontal Space paging spring settles on an adjacent Space (-1 or +1).
    /// </summary>
    public event Action<int>? SpaceSwipeCommitted;

    public bool IsDrawerOpen => _isDrawerOpen;
    public float DrawerProgress => _drawerProgress;
    public float ScrollShrinkProgress => _scrollShrinkProgress;

    /// <summary>
    /// Applies a DWM hardware-accelerated rounded rectangle clip bound directly to the visual's live Size.
    /// </summary>
    public static HardwareRoundedClipHandle ApplyHardwareRoundedClip(UIElement element, float cornerRadiusDip)
    {
        var visual = ElementCompositionPreview.GetElementVisual(element);
        var compositor = visual.Compositor;

        var geometry = compositor.CreateRoundedRectangleGeometry();
        geometry.CornerRadius = new Vector2(cornerRadiusDip, cornerRadiusDip);

        var sizeExpr = compositor.CreateExpressionAnimation("host.Size");
        sizeExpr.SetReferenceParameter("host", visual);
        geometry.StartAnimation("Size", sizeExpr);

        var clip = compositor.CreateGeometricClip(geometry);
        visual.Clip = clip;

        return new HardwareRoundedClipHandle(geometry, clip, visual);
    }

    public void AttachNarrowCapsuleAndDrawer(
        FrameworkElement stageRootElement,
        FrameworkElement capsuleElement,
        HardwareRoundedClipHandle? capsuleClip,
        UIElement capsuleChromeContent,
        UIElement capsuleMorphTabContent,
        UIElement? scrubFeedbackElement,
        ParallaxViewportStage parallaxStage,
        FrameworkElement drawerElement,
        UIElement? drawerHandleElement,
        UIElement scrimElement,
        Func<Rect?> activeTabTargetRectProvider,
        Action<double> activeTabRowOpacitySetter)
    {
        DetachNarrowCapsuleAndDrawer();

        _stageRootElement = stageRootElement;
        _capsuleElement = capsuleElement;
        _capsuleClip = capsuleClip;
        _capsuleChromeContent = capsuleChromeContent;
        _capsuleMorphTabContent = capsuleMorphTabContent;
        _scrubFeedbackElement = scrubFeedbackElement;
        _parallaxStage = parallaxStage;
        _drawerElement = drawerElement;
        _drawerHandleElement = drawerHandleElement;
        _scrimElement = scrimElement;
        _activeTabTargetRectProvider = activeTabTargetRectProvider;
        _activeTabRowOpacitySetter = activeTabRowOpacitySetter;

        ElementCompositionPreview.SetIsTranslationEnabled(capsuleElement, true);
        ElementCompositionPreview.SetIsTranslationEnabled(drawerElement, true);

        _capsuleVisual = ElementCompositionPreview.GetElementVisual(capsuleElement);
        _drawerVisual = ElementCompositionPreview.GetElementVisual(drawerElement);
        _scrimVisual = ElementCompositionPreview.GetElementVisual(scrimElement);
        _compositor = _capsuleVisual.Compositor;

        if (scrubFeedbackElement is not null)
        {
            ElementCompositionPreview.SetIsTranslationEnabled(scrubFeedbackElement, true);
            _scrubFeedbackVisual = ElementCompositionPreview.GetElementVisual(scrubFeedbackElement);
            _scrubFeedbackVisual.Opacity = 0f;
        }

        // Configure native Microsoft.UI.Composition.Interactions.InteractionTracker + VisualInteractionSource
        SetupInteractionTracker(_capsuleVisual);

        // Initial closed state at rest (progress = 0)
        _drawerProgress = 0f;
        _isDrawerOpen = false;
        _scrubProgress = 0f;
        _scrubCapsuleVisualX = 0f;
        ApplyHeroMorphVisualState(0f);

        // Wire capsule orthogonal pointer/manipulation/wheel handlers (strictly confined to physical pill bounds)
        capsuleElement.ManipulationMode = ManipulationModes.TranslateX | ManipulationModes.TranslateY | ManipulationModes.TranslateInertia;
        capsuleElement.PointerPressed += OnCapsulePointerPressed;
        capsuleElement.ManipulationStarting += OnCapsuleManipulationStarting;
        capsuleElement.ManipulationStarted += OnCapsuleManipulationStarted;
        capsuleElement.ManipulationDelta += OnCapsuleManipulationDelta;
        capsuleElement.ManipulationCompleted += OnCapsuleManipulationCompleted;
        capsuleElement.PointerWheelChanged += OnCapsulePointerWheelChanged;

        if (drawerHandleElement is not null)
        {
            drawerHandleElement.ManipulationMode = ManipulationModes.TranslateY | ManipulationModes.TranslateInertia;
            drawerHandleElement.PointerPressed += OnDrawerHandlePointerPressed;
            drawerHandleElement.ManipulationStarted += OnDrawerHandleManipulationStarted;
            drawerHandleElement.ManipulationDelta += OnDrawerHandleManipulationDelta;
            drawerHandleElement.ManipulationCompleted += OnDrawerHandleManipulationCompleted;
        }

        _capsuleWheelSettleTimer = new DispatcherTimer
        {
            Interval = TimeSpan.FromMilliseconds(140),
        };
        _capsuleWheelSettleTimer.Tick += OnCapsuleWheelSettleTick;
    }

    public void UpdateDrawerBounds(double stageHeight)
    {
        var travel = (float)Math.Clamp(stageHeight * 0.62, 240.0, 560.0);
        _drawerTravelDistanceDip = travel;
        _hasCachedTargetRect = false;

        if (_capsuleTracker is not null)
        {
            _capsuleTracker.MinPosition = new Vector3(-260f, -travel, 0f);
            _capsuleTracker.MaxPosition = new Vector3(260f, 0f, 0f);
        }

        if (!_drawerMorphFlight.IsActive && !_isCapsulePointerActive)
        {
            ApplyHeroMorphVisualState(_isDrawerOpen ? 1f : 0f);
        }
    }

    /// <summary>
    /// Attaches true 3-pane continuous horizontal Space paging strictly to the workspace's
    /// TabListSwipeRegion and SpacesStripSwipeRegion (NEVER empty sidebar blank space!).
    /// </summary>
    public void AttachSpacePagingView(WorkspaceTabTreeView workspaceView)
    {
        var channel = new SpacePagingChannel(this, workspaceView);
        _spaceChannels.Add(channel);
    }

    /// <summary>
    /// Programmatically opens or closes the isomorphic tab overview via the exact same
    /// continuous Hero Morph spring solver (100% interruptible mid-flight).
    /// </summary>
    public void SetDrawerOpen(bool open, float initialVelocityProgressPerSec = 0f)
    {
        var target = open ? 1f : 0f;
        _pendingDrawerTargetOpen = open;

        if (_capsuleVisual is null || _drawerVisual is null)
        {
            _drawerProgress = target;
            var changedImmediate = _isDrawerOpen != open;
            _isDrawerOpen = open;
            if (changedImmediate)
            {
                DrawerOpenStateChanged?.Invoke(open);
            }
            return;
        }

        // Cancel any active horizontal scrub cleanly before morphing vertically
        if (_isScrubSessionActive)
        {
            _scrubProgressFlight.Stop();
            _scrubCapsuleXFlight.Stop();
            _scrubProgress = 0f;
            _scrubCapsuleVisualX = 0f;
            _isScrubSessionActive = false;
            _pendingScrubCommitDelta = 0;
            _parallaxStage?.CancelImmediate();
            UpdateScrubFeedbackVisual(0f);
        }

        if (open)
        {
            _scrollShrinkProgress = 0f;
            _scrollTranslateY = 0f;
            _scrollScale = 1f;
            _scrollResetFlight.Stop();
        }

        RefreshTargetActiveTabRect();

        var current = _drawerMorphFlight.IsActive ? _drawerMorphFlight.SampleCurrent() : _drawerProgress;
        _drawerProgress = current;

        if (_scrimElement is not null)
        {
            _scrimElement.IsHitTestVisible = open;
        }

        _drawerMorphFlight = SpringFlightState.Start(
            current,
            target,
            Math.Clamp(initialVelocityProgressPerSec, -12f, 12f),
            dampingRatio: 0.82f,
            periodSec: 0.056f);

        EnsureRenderingLoopActive();

        var changed = _isDrawerOpen != open;
        _isDrawerOpen = open;
        if (changed)
        {
            DrawerOpenStateChanged?.Invoke(open);
        }
    }

    /// <summary>
    /// Continuous 1:1 webpage scroll coupling for the floating bottom capsule.
    /// Drives ONLY GPU compositor Translation.Y, Scale, and Opacity.
    /// NEVER touches WebView layout height or triggers XAML layout passes.
    /// </summary>
    public void OnViewportScrolled(double deltaY, double scrollTopY)
    {
        if (_capsuleVisual is null || _isDrawerOpen || _drawerProgress > 0.01f ||
            _isCapsulePointerActive || _isScrubSessionActive)
        {
            return;
        }

        if (scrollTopY <= 6.0)
        {
            if (_scrollShrinkProgress > 0.001f)
            {
                ResetScrollShrinkWithSpring();
            }
            return;
        }

        var next = _scrollShrinkProgress;
        if (deltaY > 0)
        {
            next += (float)(deltaY / ScrollShrinkFullDistanceDip);
        }
        else if (deltaY < 0)
        {
            next += (float)(deltaY / ScrollExpandFullDistanceDip);
        }

        next = Math.Clamp(next, 0f, 1f);
        if (Math.Abs(next - _scrollShrinkProgress) < 0.0005f)
        {
            return;
        }

        _scrollResetFlight.Stop();
        _scrollShrinkProgress = next;
        ApplyCapsuleScrollTransformImmediate(next);
    }

    public void ResetScrollShrinkWithSpring()
    {
        if (_scrollShrinkProgress <= 0.001f)
        {
            _scrollShrinkProgress = 0f;
            return;
        }

        var start = _scrollShrinkProgress;
        _scrollResetFlight = SpringFlightState.Start(start, 0f, 0f, dampingRatio: 0.84f, periodSec: 0.052f);
        EnsureRenderingLoopActive();
    }

    private void ApplyCapsuleScrollTransformImmediate(float progress)
    {
        if (_capsuleVisual is null || _drawerProgress > 0.01f || _drawerMorphFlight.IsActive)
        {
            return;
        }

        var size = _capsuleVisual.Size;
        if (size.X > 0 && size.Y > 0)
        {
            _capsuleVisual.CenterPoint = new Vector3(size.X * 0.5f, size.Y, 0f);
        }

        _scrollTranslateY = progress * 16f;
        _scrollScale = 1f - (progress * 0.14f);
        var opacity = 1f - (progress * 0.20f);

        _capsuleVisual.Properties.InsertVector3("Translation", new Vector3(_scrubCapsuleVisualX, _scrollTranslateY, 0f));
        _capsuleVisual.Scale = new Vector3(_scrollScale, _scrollScale, 1f);
        _capsuleVisual.Opacity = opacity;
    }

    private void SetupInteractionTracker(Visual capsuleVisual)
    {
        if (_compositor is null)
        {
            return;
        }

        _capsuleTracker = InteractionTracker.CreateWithOwner(_compositor, this);
        _capsuleTracker.MinPosition = new Vector3(-260f, -_drawerTravelDistanceDip, 0f);
        _capsuleTracker.MaxPosition = new Vector3(260f, 0f, 0f);

        _capsuleInteractionSource = VisualInteractionSource.Create(capsuleVisual);
        _capsuleInteractionSource.PositionXSourceMode = InteractionSourceMode.EnabledWithInertia;
        _capsuleInteractionSource.PositionYSourceMode = InteractionSourceMode.EnabledWithInertia;
        _capsuleInteractionSource.IsPositionXRailsEnabled = true;
        _capsuleInteractionSource.IsPositionYRailsEnabled = true;
        _capsuleInteractionSource.ManipulationRedirectionMode =
            VisualInteractionSourceRedirectionMode.CapableTouchpadAndPointerWheel;

        _capsuleTracker.InteractionSources.Add(_capsuleInteractionSource);
    }

    private float GetScrubTrackWidthDip()
    {
        var capsuleWidth = _capsuleElement is not null && _capsuleElement.ActualWidth > 1
            ? (float)_capsuleElement.ActualWidth
            : 340f;
        return Math.Clamp(capsuleWidth * 0.62f, 160f, 260f);
    }

    private void RefreshTargetActiveTabRect()
    {
        if (_activeTabTargetRectProvider is not null)
        {
            var measured = _activeTabTargetRectProvider();
            if (measured is { Width: > 20, Height: > 20 } rect)
            {
                _cachedTargetActiveTabRect = rect;
                _hasCachedTargetRect = true;
                return;
            }
        }

        // Clean fallback geometry matching the first tab row inside NarrowTabDrawer
        var stageW = _stageRootElement is not null && _stageRootElement.ActualWidth > 1
            ? _stageRootElement.ActualWidth
            : 400.0;
        var drawerW = Math.Min(stageW, 560.0);
        var drawerLeft = (stageW - drawerW) * 0.5;
        var stageH = _stageRootElement is not null && _stageRootElement.ActualHeight > 1
            ? _stageRootElement.ActualHeight
            : 720.0;
        var drawerTop = Math.Max(48.0, stageH - (_drawerElement?.ActualHeight > 1 ? _drawerElement.ActualHeight : stageH * 0.80));
        _cachedTargetActiveTabRect = new Rect(drawerLeft + 14.0, drawerTop + 82.0, Math.Max(drawerW - 30.0, 180.0), 38.0);
        _hasCachedTargetRect = true;
    }

    private Rect GetCapsuleRestRectInStage()
    {
        var stageW = _stageRootElement is not null && _stageRootElement.ActualWidth > 1
            ? _stageRootElement.ActualWidth
            : 400.0;
        var stageH = _stageRootElement is not null && _stageRootElement.ActualHeight > 1
            ? _stageRootElement.ActualHeight
            : 720.0;
        var capW = _capsuleElement is not null && _capsuleElement.ActualWidth > 1
            ? _capsuleElement.ActualWidth
            : Math.Clamp(stageW - 48.0, 200.0, 520.0);
        var capH = _capsuleElement is not null && _capsuleElement.ActualHeight > 1
            ? _capsuleElement.ActualHeight
            : 52.0;

        var left = (stageW - capW) * 0.5;
        var top = stageH - 14.0 - capH;
        return new Rect(left, top, capW, capH);
    }

    /// <summary>
    /// Applies the exact 120Hz continuous Hero Morph frame for drawerProgress in [-0.08, 1.06].
    /// Simultaneously morphs FloatingCapsule into the active tab row slot while unfolding the
    /// surrounding IsomorphicTabDrawer and scrim around it.
    /// </summary>
    private void ApplyHeroMorphVisualState(float rawProgress)
    {
        if (_capsuleVisual is null || _drawerVisual is null)
        {
            return;
        }

        var t = Math.Clamp(rawProgress, 0f, 1f);
        var over = rawProgress - t;

        if (!_hasCachedTargetRect)
        {
            RefreshTargetActiveTabRect();
        }

        var restRect = GetCapsuleRestRectInStage();
        var targetRect = _cachedTargetActiveTabRect;

        var restW = (float)Math.Max(restRect.Width, 120.0);
        var restH = (float)Math.Max(restRect.Height, 44.0);
        var restCx = (float)(restRect.X + (restRect.Width * 0.5));
        var restCy = (float)(restRect.Y + (restRect.Height * 0.5));

        var targetW = (float)Math.Max(targetRect.Width, 120.0);
        var targetH = (float)Math.Max(targetRect.Height, 34.0);
        var targetCx = (float)(targetRect.X + (targetRect.Width * 0.5));
        var targetCy = (float)(targetRect.Y + (targetRect.Height * 0.5));

        // 1. Continuous Hero Morph of the Floating Capsule itself -> Active Tab Row slot
        var scaleX = Lerp(1f, Math.Clamp(targetW / restW, 0.55f, 1.35f), t);
        var scaleY = Lerp(1f, Math.Clamp(targetH / restH, 0.58f, 1.15f), t);
        var tx = ((targetCx - restCx) * t) + (_scrubCapsuleVisualX * (1f - t));
        var ty = ((targetCy - restCy) * (t + (over * 0.30f))) + (_scrollTranslateY * (1f - t));

        _capsuleVisual.CenterPoint = new Vector3(restW * 0.5f, restH * 0.5f, 0f);
        _capsuleVisual.Properties.InsertVector3("Translation", new Vector3(tx, ty, 0f));
        _capsuleVisual.Scale = new Vector3(
            scaleX * Lerp(_scrollScale, 1f, t),
            scaleY * Lerp(_scrollScale, 1f, t),
            1f);

        // Hardware DWM rounded corner morph: 26dip pill -> 10dip active tab row
        var cornerRadius = Lerp(CapsuleRestCornerRadiusDip, ActiveTabRowCornerRadiusDip, t);
        _capsuleClip?.UpdateCornerRadius(cornerRadius);

        // Smooth internal content crossfade: capsule controls fade out -> active tab row styling fades in
        if (_capsuleChromeContent is not null)
        {
            _capsuleChromeContent.Opacity = Math.Clamp(1.0 - (t * 2.35), 0.0, 1.0);
        }
        if (_capsuleMorphTabContent is not null)
        {
            _capsuleMorphTabContent.Opacity = Math.Clamp((t - 0.14) * 2.1, 0.0, 1.0);
        }

        // Seamless final crossfade handoff (t: 0.85 -> 1.0) between morphing capsule & live active tab row
        float capsuleOpacity;
        double activeRowOpacity;
        if (t <= 0.001f)
        {
            capsuleOpacity = 1f - (_scrollShrinkProgress * 0.20f);
            activeRowOpacity = 1.0;
        }
        else if (t < 0.85f)
        {
            capsuleOpacity = 1f;
            activeRowOpacity = 0.0;
        }
        else
        {
            var handoff = (t - 0.85f) / 0.15f;
            capsuleOpacity = 1f - handoff;
            activeRowOpacity = handoff;
        }

        _capsuleVisual.Opacity = Math.Clamp(capsuleOpacity, 0f, 1f);
        _activeTabRowOpacitySetter?.Invoke(activeRowOpacity);

        // 2. Surrounding Isomorphic Tab Overview Layer unfolds around the rising capsule
        var drawerW = _drawerElement is not null && _drawerElement.ActualWidth > 1
            ? (float)_drawerElement.ActualWidth
            : restW;
        var drawerH = _drawerElement is not null && _drawerElement.ActualHeight > 1
            ? (float)_drawerElement.ActualHeight
            : 520f;

        var drawerScale = Lerp(0.94f, 1.0f, t);
        var drawerOffsetY = Lerp(48f, 0f, t) - (over * 24f);
        var drawerOpacity = Math.Clamp((t - 0.08f) / 0.82f, 0f, 1f);

        _drawerVisual.CenterPoint = new Vector3(drawerW * 0.5f, Math.Clamp(drawerH * 0.35f, 80f, drawerH * 0.5f), 0f);
        _drawerVisual.Properties.InsertVector3("Translation", new Vector3(0f, drawerOffsetY, 0f));
        _drawerVisual.Scale = new Vector3(drawerScale, drawerScale, 1f);
        _drawerVisual.Opacity = drawerOpacity;

        if (_scrimVisual is not null)
        {
            _scrimVisual.Opacity = t;
        }

        if (_drawerElement is not null)
        {
            _drawerElement.IsHitTestVisible = t >= 0.90f;
        }
        if (_capsuleElement is not null)
        {
            _capsuleElement.IsHitTestVisible = t <= 0.15f;
        }
    }

    private void ApplyScrubFrameVisuals(float progress, float capsuleVisualX)
    {
        _scrubProgress = progress;
        _scrubCapsuleVisualX = capsuleVisualX;

        _parallaxStage?.ApplyParallaxProgress(progress);

        if (_capsuleVisual is not null && _drawerProgress <= 0.01f)
        {
            _capsuleVisual.Properties.InsertVector3("Translation", new Vector3(capsuleVisualX, _scrollTranslateY, 0f));
        }

        UpdateScrubFeedbackVisual(progress);
        TabScrubPreviewChanged?.Invoke(progress);
    }

    private void UpdateScrubFeedbackVisual(float progress)
    {
        if (_scrubFeedbackVisual is null)
        {
            return;
        }

        var abs = Math.Abs(progress);
        _scrubFeedbackVisual.Opacity = Math.Clamp((abs - 0.05f) / 0.25f, 0f, 1f);
        _scrubFeedbackVisual.Properties.InsertVector3(
            "Translation",
            new Vector3(_scrubCapsuleVisualX * 0.55f, -abs * 6f, 0f));
    }

    // =========================================================================
    // Capsule Orthogonal Pointer / Manipulation / Trackpad Handlers
    // =========================================================================
    private void OnCapsulePointerPressed(object sender, PointerRoutedEventArgs e)
    {
        InterruptActiveFlights();

        if (e.Pointer.PointerDeviceType == PointerDeviceType.Touch && _capsuleInteractionSource is not null)
        {
            try
            {
                _capsuleInteractionSource.TryRedirectForManipulation(e.GetCurrentPoint(_capsuleElement));
            }
            catch
            {
                // Gracefully fall back to ManipulationDelta pipeline
            }
        }
    }

    private void InterruptActiveFlights()
    {
        if (_scrubProgressFlight.IsActive)
        {
            _scrubProgress = _scrubProgressFlight.SampleCurrent();
            _scrubProgressFlight.Stop();
            _pendingScrubCommitDelta = 0;
        }

        if (_scrubCapsuleXFlight.IsActive)
        {
            _scrubCapsuleVisualX = _scrubCapsuleXFlight.SampleCurrent();
            _scrubCapsuleXFlight.Stop();
        }

        if (_drawerMorphFlight.IsActive)
        {
            _drawerProgress = _drawerMorphFlight.SampleCurrent();
            _drawerMorphFlight.Stop();
        }

        if (_scrollResetFlight.IsActive)
        {
            _scrollShrinkProgress = _scrollResetFlight.SampleCurrent();
            _scrollResetFlight.Stop();
        }
    }

    private void OnCapsuleManipulationStarting(object sender, ManipulationStartingRoutedEventArgs e)
    {
        e.Mode = ManipulationModes.TranslateX | ManipulationModes.TranslateY;
    }

    private void OnCapsuleManipulationStarted(object sender, ManipulationStartedRoutedEventArgs e)
    {
        _isCapsulePointerActive = true;
        _activeCapsuleAxis = GestureAxis.None;
        InterruptActiveFlights();
        _scrubVelocity.Reset();
        _drawerVelocity.Reset();

        // Restore full scale smoothly when user grabs a scroll-shrunken capsule
        if (_scrollShrinkProgress > 0.01f)
        {
            _scrollShrinkProgress = 0f;
            _scrollTranslateY = 0f;
            _scrollScale = 1f;
            ApplyHeroMorphVisualState(_drawerProgress);
        }
    }

    private void OnCapsuleManipulationDelta(object sender, ManipulationDeltaRoutedEventArgs e)
    {
        if (_capsuleVisual is null || _drawerVisual is null)
        {
            return;
        }

        var dx = (float)e.Delta.Translation.X;
        var dy = (float)e.Delta.Translation.Y;

        if (_activeCapsuleAxis == GestureAxis.None)
        {
            var cumX = Math.Abs(e.Cumulative.Translation.X);
            var cumY = Math.Abs(e.Cumulative.Translation.Y);
            if (cumX < 3.0 && cumY < 3.0)
            {
                return;
            }

            _activeCapsuleAxis = cumX >= cumY ? GestureAxis.Horizontal : GestureAxis.Vertical;
            if (_activeCapsuleAxis == GestureAxis.Horizontal)
            {
                BeginHorizontalScrubSessionIfNeeded();
            }
            else
            {
                RefreshTargetActiveTabRect();
            }
        }

        if (_activeCapsuleAxis == GestureAxis.Horizontal)
        {
            StepHorizontalParallaxScrub(dx);
        }
        else if (_activeCapsuleAxis == GestureAxis.Vertical)
        {
            StepVerticalHeroMorph(dy);
        }

        e.Handled = true;
    }

    private void OnCapsuleManipulationCompleted(object sender, ManipulationCompletedRoutedEventArgs e)
    {
        _isCapsulePointerActive = false;

        if (_activeCapsuleAxis == GestureAxis.Horizontal)
        {
            var vx = _scrubVelocity.GetVelocityPxPerSec((float)e.Velocities.Linear.X * 1000f);
            SettleHorizontalParallaxScrub(vx);
        }
        else if (_activeCapsuleAxis == GestureAxis.Vertical)
        {
            var vy = _drawerVelocity.GetVelocityPxPerSec((float)e.Velocities.Linear.Y * 1000f);
            SettleVerticalHeroMorph(vy);
        }

        _activeCapsuleAxis = GestureAxis.None;
        e.Handled = true;
    }

    private void OnCapsulePointerWheelChanged(object sender, PointerRoutedEventArgs e)
    {
        if (_capsuleVisual is null || _drawerVisual is null)
        {
            return;
        }

        var point = e.GetCurrentPoint(_capsuleElement);
        var props = point.Properties;
        var delta = props.MouseWheelDelta;
        if (delta == 0)
        {
            return;
        }

        if (props.IsHorizontalMouseWheel)
        {
            InterruptActiveFlights();
            BeginHorizontalScrubSessionIfNeeded();
            StepHorizontalParallaxScrub(-delta * 0.55f);

            _capsuleWheelSettleTimer?.Stop();
            _capsuleWheelSettleTimer?.Start();
            e.Handled = true;
        }
        else if (delta > 0 && !_isDrawerOpen)
        {
            SetDrawerOpen(true, initialVelocityProgressPerSec: Math.Clamp(delta / 45f, 1.5f, 7f));
            e.Handled = true;
        }
    }

    private void OnCapsuleWheelSettleTick(object? sender, object e)
    {
        _capsuleWheelSettleTimer?.Stop();
        var vx = _scrubVelocity.GetVelocityPxPerSec(0f);
        SettleHorizontalParallaxScrub(vx);
    }

    private void BeginHorizontalScrubSessionIfNeeded()
    {
        if (_isScrubSessionActive)
        {
            return;
        }

        _isScrubSessionActive = true;
        _pendingScrubCommitDelta = 0;
        TabScrubStarted?.Invoke();
    }

    private void StepHorizontalParallaxScrub(float deltaX)
    {
        var trackWidth = GetScrubTrackWidthDip();
        var canGoRight = _parallaxStage?.HasPrevTab ?? false;
        var canGoLeft = _parallaxStage?.HasNextTab ?? false;

        var rawProgress = _scrubProgress + (deltaX / trackWidth);

        // Apply elastic resistance when dragging past an edge with no neighbor tab
        if (rawProgress > 0f && !canGoRight)
        {
            rawProgress = ApplyRubberBand(rawProgress, 0.14f);
        }
        else if (rawProgress < 0f && !canGoLeft)
        {
            rawProgress = ApplyRubberBand(rawProgress, 0.14f);
        }
        else
        {
            rawProgress = ApplyRubberBand(rawProgress, 1.0f);
        }

        var capsuleVisualX = rawProgress * trackWidth * CapsuleParallaxRatio;
        _scrubVelocity.RecordSample(rawProgress * trackWidth);
        ApplyScrubFrameVisuals(rawProgress, capsuleVisualX);
    }

    private void SettleHorizontalParallaxScrub(float velocityPxPerSec)
    {
        var trackWidth = GetScrubTrackWidthDip();
        var velocityProgress = velocityPxPerSec / trackWidth;
        var projectedProgress = _scrubProgress + (velocityProgress * HorizontalProjectionTauSec);

        var canGoPrev = _parallaxStage?.HasPrevTab ?? false;
        var canGoNext = _parallaxStage?.HasNextTab ?? false;

        var commitDelta = 0;
        var targetProgress = 0f;
        if (projectedProgress <= -ScrubCommitProgressThreshold && canGoNext)
        {
            commitDelta = 1; // Swipe left -> Next tab slides in from right
            targetProgress = -1f;
        }
        else if (projectedProgress >= ScrubCommitProgressThreshold && canGoPrev)
        {
            commitDelta = -1; // Swipe right -> Previous tab slides in from left
            targetProgress = 1f;
        }

        _pendingScrubCommitDelta = commitDelta;

        // Synchronized 120Hz springs: viewport track glides to -1 / 0 / +1 while capsule springs home to 0
        _scrubProgressFlight = SpringFlightState.Start(
            _scrubProgress,
            targetProgress,
            Math.Clamp(velocityProgress, -14f, 14f),
            dampingRatio: 0.82f,
            periodSec: 0.056f);

        _scrubCapsuleXFlight = SpringFlightState.Start(
            _scrubCapsuleVisualX,
            0f,
            Math.Clamp(velocityPxPerSec * CapsuleParallaxRatio, -2400f, 2400f),
            dampingRatio: 0.80f,
            periodSec: 0.052f);

        EnsureRenderingLoopActive();
    }

    private void StepVerticalHeroMorph(float deltaY)
    {
        var travel = Math.Max(_drawerTravelDistanceDip, 220f);
        // Dragging UP (negative deltaY) increases progress 0 -> 1
        var nextP = _drawerProgress - (deltaY / travel);

        if (nextP < 0f)
        {
            nextP = Math.Max(nextP * 0.28f, -0.08f);
        }
        else if (nextP > 1f)
        {
            nextP = 1f + Math.Min((nextP - 1f) * 0.22f, 0.06f);
        }

        _drawerProgress = nextP;
        _drawerVelocity.RecordSample(nextP * travel);
        ApplyHeroMorphVisualState(nextP);
    }

    private void SettleVerticalHeroMorph(float velocityYForHandleOrCapsule)
    {
        var travel = Math.Max(_drawerTravelDistanceDip, 220f);
        // Velocity recorded in progress*travel space (positive = opening upward)
        var velocityProgress = _drawerVelocity.GetVelocityPxPerSec(-velocityYForHandleOrCapsule) / travel;
        var projected = _drawerProgress + (velocityProgress * VerticalProjectionTauSec);
        var shouldOpen = projected >= 0.42f;
        SetDrawerOpen(shouldOpen, velocityProgress);
    }

    // =========================================================================
    // Drawer Handle Reverse Hero Morph Drag
    // =========================================================================
    private void OnDrawerHandlePointerPressed(object sender, PointerRoutedEventArgs e)
    {
        InterruptActiveFlights();
    }

    private void OnDrawerHandleManipulationStarted(object sender, ManipulationStartedRoutedEventArgs e)
    {
        InterruptActiveFlights();
        RefreshTargetActiveTabRect();
        _drawerVelocity.Reset();
    }

    private void OnDrawerHandleManipulationDelta(object sender, ManipulationDeltaRoutedEventArgs e)
    {
        StepVerticalHeroMorph((float)e.Delta.Translation.Y);
        e.Handled = true;
    }

    private void OnDrawerHandleManipulationCompleted(object sender, ManipulationCompletedRoutedEventArgs e)
    {
        SettleVerticalHeroMorph((float)e.Velocities.Linear.Y * 1000f);
        e.Handled = true;
    }

    // =========================================================================
    // Unified 120Hz CompositionTarget.Rendering Spring Stepper (Zero Idle CPU)
    // =========================================================================
    private void EnsureRenderingLoopActive()
    {
        if (!_isRenderingHooked && !_disposed)
        {
            _isRenderingHooked = true;
            CompositionTarget.Rendering += OnCompositionRendering;
        }
    }

    private void OnCompositionRendering(object? sender, object e)
    {
        var anyActive = false;

        // 1. Horizontal Dual-Viewport Parallax Scrub Spring
        if (_scrubProgressFlight.IsActive || _scrubCapsuleXFlight.IsActive)
        {
            var nextProgress = _scrubProgressFlight.IsActive ? _scrubProgressFlight.SampleCurrent() : _scrubProgressFlight.FinalValue;
            var nextCapsuleX = _scrubCapsuleXFlight.IsActive ? _scrubCapsuleXFlight.SampleCurrent() : 0f;
            ApplyScrubFrameVisuals(nextProgress, nextCapsuleX);

            if (_scrubProgressFlight.IsSettled(0.008f) && _scrubCapsuleXFlight.IsSettled(0.6f))
            {
                var finalProgress = _scrubProgressFlight.FinalValue;
                var commitDelta = _pendingScrubCommitDelta;
                _scrubProgressFlight.Stop();
                _scrubCapsuleXFlight.Stop();
                _pendingScrubCommitDelta = 0;

                ApplyScrubFrameVisuals(finalProgress, 0f);
                UpdateScrubFeedbackVisual(0f);

                _isScrubSessionActive = false;
                _scrubProgress = 0f;
                _scrubCapsuleVisualX = 0f;

                // Emit ONE discrete commit event strictly AFTER the spring settles!
                TabScrubSettled?.Invoke(commitDelta);
            }
            else
            {
                anyActive = true;
            }
        }

        // 2. Vertical Continuous Hero Morph Spring
        if (_drawerMorphFlight.IsActive)
        {
            var nextP = _drawerMorphFlight.SampleCurrent();
            _drawerProgress = nextP;
            ApplyHeroMorphVisualState(nextP);

            if (_drawerMorphFlight.IsSettled(0.004f))
            {
                var finalP = _drawerMorphFlight.FinalValue;
                _drawerMorphFlight.Stop();
                _drawerProgress = finalP;
                ApplyHeroMorphVisualState(finalP);
                if (_scrimElement is not null)
                {
                    _scrimElement.IsHitTestVisible = _pendingDrawerTargetOpen;
                }
            }
            else
            {
                anyActive = true;
            }
        }

        // 3. Scroll-Shrink Spring Reset
        if (_scrollResetFlight.IsActive)
        {
            var nextS = _scrollResetFlight.SampleCurrent();
            _scrollShrinkProgress = Math.Clamp(nextS, 0f, 1f);
            ApplyCapsuleScrollTransformImmediate(_scrollShrinkProgress);

            if (_scrollResetFlight.IsSettled(0.005f))
            {
                _scrollResetFlight.Stop();
                _scrollShrinkProgress = 0f;
                _scrollTranslateY = 0f;
                _scrollScale = 1f;
                ApplyCapsuleScrollTransformImmediate(0f);
            }
            else
            {
                anyActive = true;
            }
        }

        // 4. Active 3-Pane Space Paging Channels
        for (var i = 0; i < _spaceChannels.Count; i++)
        {
            if (_spaceChannels[i].StepSpringFrame())
            {
                anyActive = true;
            }
        }

        if (!anyActive && _isRenderingHooked)
        {
            _isRenderingHooked = false;
            CompositionTarget.Rendering -= OnCompositionRendering;
        }
    }

    internal void RequestRenderingFrame() => EnsureRenderingLoopActive();
    internal void EmitSpaceSwipeCommitted(int delta) => SpaceSwipeCommitted?.Invoke(delta);

    internal static float Lerp(float a, float b, float t) => a + ((b - a) * t);

    internal static float ApplyRubberBand(float value, float limit)
    {
        var abs = Math.Abs(value);
        if (abs <= limit)
        {
            return value;
        }

        var overflow = abs - limit;
        var damped = limit + (overflow * 0.24f);
        return Math.Sign(value) * Math.Min(damped, limit + 0.18f);
    }

    internal static float ApplyRubberBandPx(float value, float limit)
    {
        var abs = Math.Abs(value);
        if (abs <= limit)
        {
            return value;
        }

        var overflow = abs - limit;
        var damped = limit + (overflow * 0.24f);
        return Math.Sign(value) * Math.Min(damped, limit * 1.25f);
    }

    // IInteractionTrackerOwner callbacks (DirectManipulation touch & precision trackpad flows)
    public void ValuesChanged(InteractionTracker sender, InteractionTrackerValuesChangedArgs args)
    {
        if (_isCapsulePointerActive || _capsuleVisual is null || _isDrawerOpen)
        {
            return;
        }

        var pos = args.Position;
        if (Math.Abs(pos.X) > 1.5f)
        {
            BeginHorizontalScrubSessionIfNeeded();
            var trackWidth = GetScrubTrackWidthDip();
            var nextProgress = ApplyRubberBand(-pos.X / trackWidth, 1f);
            ApplyScrubFrameVisuals(nextProgress, nextProgress * trackWidth * CapsuleParallaxRatio);
        }
    }

    public void IdleStateEntered(InteractionTracker sender, InteractionTrackerIdleStateEnteredArgs args)
    {
        if (!_isCapsulePointerActive && _isScrubSessionActive && !_scrubProgressFlight.IsActive)
        {
            SettleHorizontalParallaxScrub(0f);
        }
    }

    public void InteractingStateEntered(InteractionTracker sender, InteractionTrackerInteractingStateEnteredArgs args)
    {
        InterruptActiveFlights();
    }

    public void InertiaStateEntered(InteractionTracker sender, InteractionTrackerInertiaStateEnteredArgs args)
    {
        if (!_isCapsulePointerActive && _isScrubSessionActive)
        {
            SettleHorizontalParallaxScrub(-args.PositionVelocityInPixelsPerSecond.X);
        }
    }

    public void CustomAnimationStateEntered(InteractionTracker sender, InteractionTrackerCustomAnimationStateEnteredArgs args) { }
    public void RequestIgnored(InteractionTracker sender, InteractionTrackerRequestIgnoredArgs args) { }

    private void DetachNarrowCapsuleAndDrawer()
    {
        if (_capsuleElement is not null)
        {
            _capsuleElement.PointerPressed -= OnCapsulePointerPressed;
            _capsuleElement.ManipulationStarting -= OnCapsuleManipulationStarting;
            _capsuleElement.ManipulationStarted -= OnCapsuleManipulationStarted;
            _capsuleElement.ManipulationDelta -= OnCapsuleManipulationDelta;
            _capsuleElement.ManipulationCompleted -= OnCapsuleManipulationCompleted;
            _capsuleElement.PointerWheelChanged -= OnCapsulePointerWheelChanged;
        }

        if (_drawerHandleElement is not null)
        {
            _drawerHandleElement.PointerPressed -= OnDrawerHandlePointerPressed;
            _drawerHandleElement.ManipulationStarted -= OnDrawerHandleManipulationStarted;
            _drawerHandleElement.ManipulationDelta -= OnDrawerHandleManipulationDelta;
            _drawerHandleElement.ManipulationCompleted -= OnDrawerHandleManipulationCompleted;
        }

        if (_capsuleWheelSettleTimer is not null)
        {
            _capsuleWheelSettleTimer.Stop();
            _capsuleWheelSettleTimer.Tick -= OnCapsuleWheelSettleTick;
            _capsuleWheelSettleTimer = null;
        }

        _capsuleTracker?.Dispose();
        _capsuleTracker = null;
        _capsuleInteractionSource?.Dispose();
        _capsuleInteractionSource = null;
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        if (_isRenderingHooked)
        {
            _isRenderingHooked = false;
            CompositionTarget.Rendering -= OnCompositionRendering;
        }

        DetachNarrowCapsuleAndDrawer();

        foreach (var ch in _spaceChannels)
        {
            ch.Dispose();
        }
        _spaceChannels.Clear();
    }

    private enum GestureAxis
    {
        None,
        Horizontal,
        Vertical,
    }

    /// <summary>
    /// Analytical underdamped harmonic spring state for exact 120Hz sampling &amp; zero-jump mid-flight interruption.
    /// </summary>
    private struct SpringFlightState
    {
        private float _startValue;
        private float _finalValue;
        private float _initialVelocity;
        private float _dampingRatio;
        private float _omega;
        private long _startTicks;
        private bool _active;

        public float FinalValue => _finalValue;

        public bool IsActive
        {
            get
            {
                if (!_active)
                {
                    return false;
                }

                if (GetElapsedSeconds() > 0.65f)
                {
                    _active = false;
                    return false;
                }
                return true;
            }
        }

        public static SpringFlightState Start(float start, float final, float velocity, float dampingRatio, float periodSec)
        {
            return new SpringFlightState
            {
                _startValue = start,
                _finalValue = final,
                _initialVelocity = velocity,
                _dampingRatio = Math.Clamp(dampingRatio, 0.25f, 0.99f),
                _omega = (2f * MathF.PI) / Math.Max(periodSec, 0.02f),
                _startTicks = Stopwatch.GetTimestamp(),
                _active = true,
            };
        }

        public void Stop() => _active = false;

        public float SampleCurrent()
        {
            if (!_active)
            {
                return _finalValue;
            }

            var t = GetElapsedSeconds();
            if (t >= 0.65f)
            {
                _active = false;
                return _finalValue;
            }

            var x0 = _startValue - _finalValue;
            var v0 = _initialVelocity;
            var z = _dampingRatio;
            var wn = _omega;
            var wd = wn * MathF.Sqrt(1f - (z * z));
            var decay = MathF.Exp(-z * wn * t);
            var c1 = x0;
            var c2 = (v0 + (z * wn * x0)) / wd;
            return _finalValue + (decay * ((c1 * MathF.Cos(wd * t)) + (c2 * MathF.Sin(wd * t))));
        }

        public bool IsSettled(float positionEpsilon)
        {
            if (!_active)
            {
                return true;
            }

            var t = GetElapsedSeconds();
            if (t >= 0.42f)
            {
                return true;
            }

            if (t < 0.08f)
            {
                return false;
            }

            var current = SampleCurrent();
            return Math.Abs(current - _finalValue) <= positionEpsilon;
        }

        private float GetElapsedSeconds() =>
            (float)(Stopwatch.GetTimestamp() - _startTicks) / Stopwatch.Frequency;
    }

    private sealed class VelocityEstimator
    {
        private const int Capacity = 6;
        private readonly float[] _positions = new float[Capacity];
        private readonly long[] _timestamps = new long[Capacity];
        private int _count;
        private int _head;

        public void Reset()
        {
            _count = 0;
            _head = 0;
        }

        public void RecordSample(float position)
        {
            _positions[_head] = position;
            _timestamps[_head] = Stopwatch.GetTimestamp();
            _head = (_head + 1) % Capacity;
            if (_count < Capacity)
            {
                _count++;
            }
        }

        public float GetVelocityPxPerSec(float fallbackVelocity)
        {
            if (_count < 2)
            {
                return fallbackVelocity;
            }

            var newestIdx = (_head - 1 + Capacity) % Capacity;
            var oldestIdx = (_head - _count + Capacity) % Capacity;
            var dt = (float)(_timestamps[newestIdx] - _timestamps[oldestIdx]) / Stopwatch.Frequency;
            if (dt < 0.004f)
            {
                return fallbackVelocity;
            }

            var v = (_positions[newestIdx] - _positions[oldestIdx]) / dt;
            return Math.Clamp(v, -4500f, 4500f);
        }
    }

    /// <summary>
    /// True 3-pane continuous 1:1 horizontal Space paging channel.
    /// Translates Prev/Current/Next real Space panes together on Translation.X, springs to -stride / 0 / +stride
    /// using release velocity projection, and commits ONE discrete SwitchSpace strictly upon settle.
    /// Strictly attaches ONLY to TabListSwipeRegion and SpacesStripSwipeRegion (never blank sidebar space).
    /// </summary>
    private sealed class SpacePagingChannel : IDisposable
    {
        private readonly ResponsiveMotionController _owner;
        private readonly WorkspaceTabTreeView _view;
        private readonly UIElement _tabListRegion;
        private readonly UIElement _spacesStripRegion;
        private readonly Visual _trackVisual;
        private readonly VelocityEstimator _velocity = new();
        private readonly DispatcherTimer _wheelSettleTimer;

        private float _offsetX;
        private int _pendingCommitDelta;
        private SpringFlightState _flight;
        private bool _draggingHorizontal;

        public SpacePagingChannel(ResponsiveMotionController owner, WorkspaceTabTreeView view)
        {
            _owner = owner;
            _view = view;
            _tabListRegion = view.TabListSwipeRegion;
            _spacesStripRegion = view.SpacesStripSwipeRegion;

            ElementCompositionPreview.SetIsTranslationEnabled(view.PagingTrackElement, true);
            _trackVisual = ElementCompositionPreview.GetElementVisual(view.PagingTrackElement);

            WireRegion(_tabListRegion);
            WireRegion(_spacesStripRegion);

            _wheelSettleTimer = new DispatcherTimer
            {
                Interval = TimeSpan.FromMilliseconds(130),
            };
            _wheelSettleTimer.Tick += OnWheelSettleTick;
        }

        private void WireRegion(UIElement region)
        {
            region.ManipulationMode |= ManipulationModes.TranslateX | ManipulationModes.System;
            region.PointerPressed += OnPointerPressed;
            region.ManipulationStarted += OnManipulationStarted;
            region.ManipulationDelta += OnManipulationDelta;
            region.ManipulationCompleted += OnManipulationCompleted;
            region.PointerWheelChanged += OnPointerWheelChanged;
        }

        private void UnwireRegion(UIElement region)
        {
            region.PointerPressed -= OnPointerPressed;
            region.ManipulationStarted -= OnManipulationStarted;
            region.ManipulationDelta -= OnManipulationDelta;
            region.ManipulationCompleted -= OnManipulationCompleted;
            region.PointerWheelChanged -= OnPointerWheelChanged;
        }

        private void InterruptFlight()
        {
            if (_flight.IsActive)
            {
                _offsetX = _flight.SampleCurrent();
                _flight.Stop();
                _pendingCommitDelta = 0;
                ApplyTrackOffset(_offsetX);
            }
        }

        private void ApplyTrackOffset(float x)
        {
            _offsetX = x;
            _trackVisual.Properties.InsertVector3("Translation", new Vector3(x, 0f, 0f));
        }

        private void OnPointerPressed(object sender, PointerRoutedEventArgs e) => InterruptFlight();

        private void OnManipulationStarted(object sender, ManipulationStartedRoutedEventArgs e)
        {
            InterruptFlight();
            _velocity.Reset();
            _draggingHorizontal = false;
        }

        private void OnManipulationDelta(object sender, ManipulationDeltaRoutedEventArgs e)
        {
            if (!_draggingHorizontal)
            {
                if (Math.Abs(e.Cumulative.Translation.X) > 6.0 &&
                    Math.Abs(e.Cumulative.Translation.X) > Math.Abs(e.Cumulative.Translation.Y) * 1.35)
                {
                    _draggingHorizontal = true;
                }
                else
                {
                    return;
                }
            }

            var stride = _view.PagingStrideDip;
            var limit = _view.CanPageSpaces ? stride : 36f;
            var nextX = ApplyRubberBandPx(_offsetX + (float)e.Delta.Translation.X, limit);
            _velocity.RecordSample(nextX);
            ApplyTrackOffset(nextX);
            e.Handled = true;
        }

        private void OnManipulationCompleted(object sender, ManipulationCompletedRoutedEventArgs e)
        {
            if (!_draggingHorizontal)
            {
                return;
            }

            _draggingHorizontal = false;
            var vx = _velocity.GetVelocityPxPerSec((float)e.Velocities.Linear.X * 1000f);
            Settle(vx);
            e.Handled = true;
        }

        private void OnPointerWheelChanged(object sender, PointerRoutedEventArgs e)
        {
            var region = sender as UIElement ?? _tabListRegion;
            var props = e.GetCurrentPoint(region).Properties;
            if (!props.IsHorizontalMouseWheel || props.MouseWheelDelta == 0)
            {
                return;
            }

            InterruptFlight();
            var stride = _view.PagingStrideDip;
            var limit = _view.CanPageSpaces ? stride : 36f;
            var nextX = ApplyRubberBandPx(_offsetX - (props.MouseWheelDelta * 0.65f), limit);
            _velocity.RecordSample(nextX);
            ApplyTrackOffset(nextX);

            _wheelSettleTimer.Stop();
            _wheelSettleTimer.Start();
            e.Handled = true;
        }

        private void OnWheelSettleTick(object? sender, object e)
        {
            _wheelSettleTimer.Stop();
            Settle(_velocity.GetVelocityPxPerSec(0f));
        }

        private void Settle(float velocityX)
        {
            var stride = _view.PagingStrideDip;
            var commitThreshold = stride * 0.34f;
            var projected = _offsetX + (velocityX * HorizontalProjectionTauSec);

            var delta = 0;
            var targetX = 0f;
            if (_view.CanPageSpaces)
            {
                if (projected <= -commitThreshold)
                {
                    delta = 1; // Swiped left -> Next Space slides in from right
                    targetX = -stride;
                }
                else if (projected >= commitThreshold)
                {
                    delta = -1; // Swiped right -> Previous Space slides in from left
                    targetX = stride;
                }
            }

            _pendingCommitDelta = delta;
            _flight = SpringFlightState.Start(
                _offsetX,
                targetX,
                Math.Clamp(velocityX, -2800f, 2800f),
                dampingRatio: 0.82f,
                periodSec: 0.056f);

            _owner.RequestRenderingFrame();
        }

        public bool StepSpringFrame()
        {
            if (!_flight.IsActive)
            {
                return false;
            }

            var nextX = _flight.SampleCurrent();
            ApplyTrackOffset(nextX);

            if (_flight.IsSettled(0.8f))
            {
                var finalX = _flight.FinalValue;
                var delta = _pendingCommitDelta;
                _flight.Stop();
                _pendingCommitDelta = 0;

                if (delta != 0)
                {
                    // Commit ONE discrete Space switch; BindViewModel re-centers track to 0 seamlessly on the same frame
                    ApplyTrackOffset(finalX);
                    _owner.EmitSpaceSwipeCommitted(delta);
                    _offsetX = 0f;
                }
                else
                {
                    ApplyTrackOffset(0f);
                }
                return false;
            }

            return true;
        }

        public void Dispose()
        {
            _wheelSettleTimer.Stop();
            _wheelSettleTimer.Tick -= OnWheelSettleTick;
            UnwireRegion(_tabListRegion);
            UnwireRegion(_spacesStripRegion);
        }
    }
}

public sealed class HardwareRoundedClipHandle : IDisposable
{
    private readonly CompositionRoundedRectangleGeometry _geometry;
    private readonly CompositionGeometricClip _clip;
    private readonly Visual _visual;

    public HardwareRoundedClipHandle(
        CompositionRoundedRectangleGeometry geometry,
        CompositionGeometricClip clip,
        Visual visual)
    {
        _geometry = geometry;
        _clip = clip;
        _visual = visual;
    }

    public void UpdateCornerRadius(float radiusDip)
    {
        _geometry.CornerRadius = new Vector2(radiusDip, radiusDip);
    }

    public void Dispose()
    {
        if (_visual.Clip == _clip)
        {
            _visual.Clip = null;
        }
        _clip.Dispose();
        _geometry.Dispose();
    }
}
