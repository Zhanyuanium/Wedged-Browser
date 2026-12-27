using System.Diagnostics;
using System.Numerics;
using Microsoft.UI.Composition;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Wedged.WinUI.Controls;
using Windows.Foundation;

namespace Wedged.WinUI.Motion;

public sealed class ResponsiveMotionController : IDisposable
{
    private const float CapsuleParallaxRatio = 0.42f;
    private const float CapsuleRestCornerRadiusDip = 26f;
    private const float ActiveTabRowCornerRadiusDip = 10f;
    private const float ScrollShrinkFullDistanceDip = 96f;
    private const float ScrollExpandFullDistanceDip = 72f;

    private FrameworkElement? _stageRootElement;
    private FrameworkElement? _capsuleElement;
    private Visual? _capsuleVisual;
    private HardwareRoundedClipHandle? _capsuleClip;
    private UIElement? _capsuleChromeContent;
    private UIElement? _capsuleMorphTabContent;
    private Visual? _scrubFeedbackVisual;
    private ParallaxViewportStage? _parallaxStage;

    private FrameworkElement? _drawerElement;
    private Visual? _drawerVisual;
    private UIElement? _drawerHandleElement;
    private UIElement? _scrimElement;
    private Visual? _scrimVisual;
    private Func<Rect?>? _activeTabTargetRectProvider;
    private Action<double>? _activeTabRowOpacitySetter;

    private readonly List<SpacePagingChannel> _spaceChannels = new();
    private readonly WheelInput _wheel = new();
    private DragInput? _drag;
    private DragAxis _axis;
    private float _origin;
    private float _capsuleOriginX;
    private float _trackWidth;
    private float _scrubProgress;
    private float _scrubCapsuleVisualX;
    private float _drawerProgress;
    private float _drawerTravelDistanceDip = 420f;
    private Rect _cachedTargetActiveTabRect;
    private bool _hasCachedTargetRect;
    private Spring _flight;
    private Spring _capsuleReturn;
    private bool _isRenderingHooked;
    private bool _disposed;

    private float _scrollShrinkProgress;
    private float _scrollTranslateY;
    private float _scrollScale = 1f;
    private Spring _scrollResetFlight;

    public event Action? TabScrubStarted;
    public event Action<int>? TabScrubSettled;
    public event Action<float>? TabScrubPreviewChanged;
    public event Action<int>? SpaceSwipeCommitted;
    public bool IsDrawerOpen { get; private set; }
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
        UIElement drawerHandleElement,
        UIElement scrimElement,
        Func<Rect?> activeTabTargetRectProvider,
        Action<double> activeTabRowOpacitySetter)
    {
        _stageRootElement = stageRootElement;
        _capsuleElement = capsuleElement;
        _capsuleClip = capsuleClip;
        _capsuleChromeContent = capsuleChromeContent;
        _capsuleMorphTabContent = capsuleMorphTabContent;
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

        if (scrubFeedbackElement is not null)
        {
            ElementCompositionPreview.SetIsTranslationEnabled(scrubFeedbackElement, true);
            _scrubFeedbackVisual = ElementCompositionPreview.GetElementVisual(scrubFeedbackElement);
            _scrubFeedbackVisual.Opacity = 0f;
        }

        _drag = new DragInput(stageRootElement, [capsuleElement, drawerHandleElement],
            (region, dx, dy) => region == drawerHandleElement || _axis == DragAxis.Vertical || dy > dx
                ? DragAxis.Vertical : DragAxis.Horizontal,
            Begin, Move, Settle, trackOnRoot: true);
        capsuleElement.AddHandler(UIElement.PointerWheelChangedEvent, new PointerEventHandler(OnWheel), true);
        drawerHandleElement.AddHandler(UIElement.PointerWheelChangedEvent, new PointerEventHandler(OnWheel), true);
        stageRootElement.AddHandler(UIElement.PointerWheelChangedEvent, new PointerEventHandler(ContinueWheel), true);
        ApplyHeroMorphVisualState(0);
        FinishDrawer(false);
    }

    public void UpdateDrawerBounds(double stageHeight)
    {
        _drawerTravelDistanceDip = (float)Math.Clamp(stageHeight * 0.62, 240, 560);
        _hasCachedTargetRect = false;
        if (_axis == DragAxis.Vertical) ApplyHeroMorphVisualState(_drawerProgress);
    }

    public void AttachSpacePagingView(WorkspaceTabTreeView workspaceView) =>
        _spaceChannels.Add(new SpacePagingChannel(this, workspaceView));

    public void ResetForBreakpoint()
    {
        _drag?.Finish();
        _wheel.Stop();
        foreach (var channel in _spaceChannels) channel.ResetForBreakpoint();
        _flight = _capsuleReturn = _scrollResetFlight = default;
        _axis = DragAxis.None;
        _scrollScale = 1;
        _scrollTranslateY = _scrollShrinkProgress = _drawerProgress = 0;
        _scrubProgress = _scrubCapsuleVisualX = 0;
        _parallaxStage?.CancelImmediate();
        UpdateScrubFeedbackVisual(0);
        ApplyHeroMorphVisualState(0);
        FinishDrawer(false);
    }

    private void Begin(DragAxis axis)
    {
        _wheel.Stop();
        _flight = _capsuleReturn = default;
        if (axis == DragAxis.Horizontal)
        {
            if (_axis != DragAxis.Horizontal)
            {
                _trackWidth = GetScrubTrackWidthDip();
                TabScrubStarted?.Invoke();
            }
            _origin = _scrubProgress;
            _capsuleOriginX = _scrubCapsuleVisualX;
        }
        else
        {
            if (_axis == DragAxis.Horizontal)
            {
                _scrubProgress = _scrubCapsuleVisualX = 0;
                UpdateScrubFeedbackVisual(0);
            }
            _parallaxStage?.CancelImmediate();
            _scrollResetFlight = default;
            RefreshTargetActiveTabRect();
            _origin = _drawerProgress;
        }
        _axis = axis;
    }

    private void Move(float distance)
    {
        if (_axis == DragAxis.Vertical)
        {
            _drawerProgress = Math.Clamp(_origin + distance / _drawerTravelDistanceDip, -0.06f, 1.05f);
            ApplyHeroMorphVisualState(_drawerProgress);
            return;
        }

        var p = _origin + distance / _trackWidth;
        var available = p < 0 ? _parallaxStage!.HasNextTab : _parallaxStage!.HasPrevTab;
        p = available ? Math.Clamp(p, -1, 1) : p / (1 + Math.Abs(p) * 5);
        ApplyScrubFrameVisuals(p, _capsuleOriginX + (p - _origin) * _trackWidth * CapsuleParallaxRatio);
    }

    private void Settle(float speed)
    {
        if (_axis == DragAxis.Vertical)
        {
            var velocity = speed / _drawerTravelDistanceDip;
            var projected = _drawerProgress + velocity * 0.14f;
            StartDrawerSpring(projected > (IsDrawerOpen ? 0.45f : 0.55f), velocity);
            return;
        }

        var vx = speed / _trackWidth;
        var destination = Snap(_scrubProgress, vx);
        if ((destination > 0 && !_parallaxStage!.HasPrevTab) ||
            (destination < 0 && !_parallaxStage!.HasNextTab)) destination = 0;

        _flight = new Spring(_scrubProgress, destination, vx);
        _capsuleReturn = new Spring(_scrubCapsuleVisualX, 0, speed * CapsuleParallaxRatio);
        EnsureRenderingLoopActive();
    }

    private static int Snap(float progress, float velocity)
    {
        var projected = progress + velocity * 0.14f;
        return Math.Abs(projected) < 0.36f ? 0 : Math.Sign(projected);
    }

    public void SetDrawerOpen(bool open, float initialVelocityProgressPerSec = 0)
    {
        if (_drag?.IsDragging == true) return;
        Begin(DragAxis.Vertical);
        StartDrawerSpring(open, initialVelocityProgressPerSec);
    }

    private void StartDrawerSpring(bool open, float velocity)
    {
        _flight = new Spring(_drawerProgress, open ? 1 : 0, velocity);
        EnsureRenderingLoopActive();
    }

    // Neither the moving visuals nor their ancestors change hit testing during input or flight.
    private void FinishDrawer(bool open)
    {
        IsDrawerOpen = open;
        if (_capsuleElement != null) _capsuleElement.IsHitTestVisible = !open;
        if (_drawerElement != null) _drawerElement.IsHitTestVisible = open;
        if (_scrimElement != null) _scrimElement.IsHitTestVisible = open;
        if (open)
        {
            _scrollScale = 1;
            _scrollTranslateY = _scrollShrinkProgress = 0;
        }
    }

    private void ContinueWheel(object sender, PointerRoutedEventArgs e)
    {
        if (_wheel.Active && !e.Handled) OnWheel(sender, e);
    }

    private void OnWheel(object sender, PointerRoutedEventArgs e)
    {
        if (_drag?.IsDragging == true) return;
        var props = e.GetCurrentPoint(_stageRootElement).Properties;
        var horizontal = props.IsHorizontalMouseWheel;
        if (props.MouseWheelDelta == 0 || (horizontal && (IsDrawerOpen || _axis == DragAxis.Vertical))) return;
        var axis = horizontal ? DragAxis.Horizontal : DragAxis.Vertical;
        if (!_wheel.Active) Begin(axis);
        if (axis == _axis)
            _wheel.Push(horizontal ? -props.MouseWheelDelta : props.MouseWheelDelta, Move, Settle);
        e.Handled = true;
    }

    /// <summary>
    /// Continuous 1:1 webpage scroll coupling for the floating bottom capsule.
    /// Drives ONLY GPU compositor Translation.Y, Scale, and Opacity.
    /// NEVER touches WebView layout height or triggers XAML layout passes.
    /// </summary>
    public void OnViewportScrolled(double deltaY, double scrollTopY)
    {
        if (_capsuleVisual is null || IsDrawerOpen || _drawerProgress > 0.01f ||
            _axis != DragAxis.None)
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

        _scrollResetFlight = default;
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
        _scrollResetFlight = new Spring(start, 0, 0);
        EnsureRenderingLoopActive();
    }

    private void ApplyCapsuleScrollTransformImmediate(float progress)
    {
        if (_capsuleVisual is null || _drawerProgress > 0.01f || _axis == DragAxis.Vertical)
        {
            return;
        }

        var size = _capsuleVisual.Size;
        if (size.X > 0 && size.Y > 0)
        {
            _capsuleVisual.CenterPoint = new Vector3(size.X * 0.5f, size.Y * 0.5f, 0f);
        }

        _scrollTranslateY = progress * 16f;
        _scrollScale = 1f - (progress * 0.14f);
        var opacity = 1f - (progress * 0.20f);

        _capsuleVisual.Properties.InsertVector3("Translation", new Vector3(_scrubCapsuleVisualX, _scrollTranslateY, 0f));
        _capsuleVisual.Scale = new Vector3(_scrollScale, _scrollScale, 1f);
        _capsuleVisual.Opacity = opacity;
    }

    private float GetScrubTrackWidthDip()
    {
        var capsuleWidth = _capsuleElement is not null && _capsuleElement.ActualWidth > 1
            ? (float)_capsuleElement.ActualWidth
            : 340f;
        return capsuleWidth;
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
    /// Applies the exact 120Hz continuous Hero Morph frame for drawerProgress in [-0.06, 1.05].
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

        var targetW = (float)targetRect.Width;
        var targetH = (float)targetRect.Height;
        var targetCx = (float)(targetRect.X + (targetRect.Width * 0.5));
        var targetCy = (float)(targetRect.Y + (targetRect.Height * 0.5));

        // 1. Continuous Hero Morph of the Floating Capsule itself -> Active Tab Row slot
        var scaleX = Lerp(1f, targetW / restW, t);
        var scaleY = Lerp(1f, targetH / restH, t);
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
        if (_capsuleElement is Microsoft.UI.Xaml.Controls.Border border)
            border.CornerRadius = new CornerRadius(cornerRadius);

        // Smooth internal content crossfade: capsule controls fade out -> active tab row styling fades in
        if (_capsuleChromeContent is not null)
        {
            _capsuleChromeContent.Opacity = Math.Clamp(1.0 - (t * 2.35), 0.0, 1.0);
        }
        if (_capsuleMorphTabContent is not null)
        {
            _capsuleMorphTabContent.Opacity = Math.Clamp((t - 0.14) * 2.1, 0.0, 1.0);
        }

        // Seamless final crossfade handoff (t: 0.96 -> 1.0) between morphing capsule & live active tab row
        float capsuleOpacity;
        double activeRowOpacity;
        if (t <= 0.001f)
        {
            capsuleOpacity = 1f - (_scrollShrinkProgress * 0.20f);
            activeRowOpacity = 1.0;
        }
        else if (t < 0.96f)
        {
            capsuleOpacity = 1f - _scrollShrinkProgress * 0.20f * (1 - t);
            activeRowOpacity = 0.0;
        }
        else
        {
            var handoff = (t - 0.96f) / 0.04f;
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

        _drawerVisual.CenterPoint = new Vector3(drawerW * 0.5f, drawerH * 0.35f, 0f);
        _drawerVisual.Properties.InsertVector3("Translation", new Vector3(0f, drawerOffsetY, 0f));
        _drawerVisual.Scale = new Vector3(drawerScale, drawerScale, 1f);
        _drawerVisual.Opacity = drawerOpacity;

        if (_scrimVisual is not null)
        {
            _scrimVisual.Opacity = t;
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
        if (_flight.Active || _capsuleReturn.Active)
        {
            if (_axis == DragAxis.Horizontal)
            {
                ApplyScrubFrameVisuals(Math.Clamp(_flight.Step(0.001f), -1, 1), _capsuleReturn.Step(0.3f));
                if (!_flight.Active && !_capsuleReturn.Active)
                {
                    var delta = -(int)_scrubProgress;
                    _axis = DragAxis.None;
                    _scrubProgress = _scrubCapsuleVisualX = 0;
                    _capsuleVisual!.Properties.InsertVector3("Translation", new Vector3(0, _scrollTranslateY, 0));
                    UpdateScrubFeedbackVisual(0);
                    TabScrubSettled?.Invoke(delta);
                }
            }
            else
            {
                _drawerProgress = Math.Clamp(_flight.Step(0.001f), -0.06f, 1.05f);
                ApplyHeroMorphVisualState(_drawerProgress);
                if (!_flight.Active)
                {
                    _axis = DragAxis.None;
                    FinishDrawer(_drawerProgress == 1);
                }
            }
        }
        if (_scrollResetFlight.Active)
        {
            _scrollShrinkProgress = _scrollResetFlight.Step(0.001f);
            ApplyCapsuleScrollTransformImmediate(_scrollShrinkProgress);
        }
        var paging = false;
        foreach (var channel in _spaceChannels) paging |= channel.Step();
        if (!paging && !_flight.Active && !_capsuleReturn.Active && !_scrollResetFlight.Active)
        {
            _isRenderingHooked = false;
            CompositionTarget.Rendering -= OnCompositionRendering;
        }
    }

    private static float Lerp(float a, float b, float t) => a + (b - a) * t;

    // Exact critically damped solution at display time, including on 120 Hz displays.
    // Active is cleared only by Step returning the exact endpoint, even after a stalled frame.
    private struct Spring(float start, float target, float velocity)
    {
        private readonly long _startTime = Stopwatch.GetTimestamp();
        public bool Active { get; private set; } = true;

        public float Step(float epsilon)
        {
            if (!Active) return target;
            const float omega = 26;
            var t = (float)Stopwatch.GetElapsedTime(_startTime).TotalSeconds;
            var b = velocity + omega * (start - target);
            var decay = MathF.Exp(-omega * t);
            var displacement = (start - target + b * t) * decay;
            var speed = b * decay - omega * displacement;
            Active = t < 0.5f && (Math.Abs(displacement) > epsilon || Math.Abs(speed) > 20 * epsilon);
            return Active ? target + displacement : target;
        }
    }

    private sealed class WheelInput
    {
        private readonly DispatcherTimer _timer = new() { Interval = TimeSpan.FromMilliseconds(110) };
        private readonly VelocityEstimator _velocity = new();
        private float _distance;
        private Action<float>? _settle;

        public bool Active => _timer.IsEnabled;

        public WheelInput()
        {
            _timer.Tick += (_, _) =>
            {
                var settle = _settle;
                Stop();
                settle?.Invoke(_velocity.Speed);
            };
        }

        public void Push(float delta, Action<float> move, Action<float> settle)
        {
            if (!Active)
            {
                _distance = 0;
                _velocity.Reset();
                _velocity.Record(0);
            }
            _timer.Stop();
            _distance += delta;
            _velocity.Record(_distance);
            _settle = settle;
            _timer.Start();
            move(_distance);
        }

        public void Stop()
        {
            _timer.Stop();
            _settle = null;
        }
    }

    private sealed class SpacePagingChannel : IDisposable
    {
        private readonly ResponsiveMotionController _owner;
        private readonly WorkspaceTabTreeView _view;
        private readonly DragInput _drag;
        private readonly WheelInput _wheel = new();
        private Spring _flight;
        private float _origin;

        public SpacePagingChannel(ResponsiveMotionController owner, WorkspaceTabTreeView view)
        {
            _owner = owner;
            _view = view;
            _drag = new DragInput(view, [view.TabListSwipeRegion, view.SpacesStripSwipeRegion],
                (_, dx, dy) => dx > 8 && dx > dy * 1.4f ? DragAxis.Horizontal : DragAxis.None,
                Begin, Move, Settle);
            view.TabListSwipeRegion.AddHandler(UIElement.PointerWheelChangedEvent, new PointerEventHandler(OnWheel), true);
            view.SpacesStripSwipeRegion.AddHandler(UIElement.PointerWheelChangedEvent, new PointerEventHandler(OnWheel), true);
            view.PagingReset += Reset;
        }

        public void ResetForBreakpoint() => _view.ResetPagingTrackOffset();

        private void Reset()
        {
            _drag.Finish();
            _wheel.Stop();
            _flight = default;
            _origin = 0;
        }

        private void Begin(DragAxis axis)
        {
            _wheel.Stop();
            _flight = default;
            _origin = _view.PagingOffset;
            _view.IsPaging = true;
        }

        private void Move(float distance)
        {
            var limit = _view.CanPageSpaces ? _view.PagingStrideDip : 32;
            _view.SetPagingTrackOffset(Math.Clamp(_origin + distance, -limit, limit));
        }

        private void OnWheel(object sender, PointerRoutedEventArgs e)
        {
            var props = e.GetCurrentPoint(_view).Properties;
            if (_drag.IsDragging || !props.IsHorizontalMouseWheel || props.MouseWheelDelta == 0) return;
            if (!_wheel.Active) Begin(DragAxis.Horizontal);
            _wheel.Push(-props.MouseWheelDelta, Move, Settle);
            e.Handled = true;
        }

        private void Settle(float velocity)
        {
            var stride = _view.PagingStrideDip;
            var target = _view.CanPageSpaces ? Snap(_view.PagingOffset / stride, velocity / stride) : 0;
            _flight = new Spring(_view.PagingOffset, target * stride, velocity);
            _owner.EnsureRenderingLoopActive();
        }

        public bool Step()
        {
            if (!_flight.Active) return false;
            var x = _flight.Step(0.35f);
            _view.SetPagingTrackOffset(Math.Clamp(x, -_view.PagingStrideDip, _view.PagingStrideDip));
            if (_flight.Active) return true;

            // SwitchSpace publishes synchronously. The new panes and the zero offset
            // must be presented together, even when the host declines the commit.
            try
            {
                if (x != 0) _owner.SpaceSwipeCommitted?.Invoke(-Math.Sign(x));
            }
            finally
            {
                if (_view.IsPaging) _view.ResetPagingTrackOffset();
            }
            return false;
        }

        public void Dispose()
        {
            _view.PagingReset -= Reset;
            _drag.Dispose();
            _wheel.Stop();
            _view.TabListSwipeRegion.RemoveHandler(UIElement.PointerWheelChangedEvent, new PointerEventHandler(OnWheel));
            _view.SpacesStripSwipeRegion.RemoveHandler(UIElement.PointerWheelChangedEvent, new PointerEventHandler(OnWheel));
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _drag?.Dispose();
        _wheel.Stop();
        _capsuleElement?.RemoveHandler(UIElement.PointerWheelChangedEvent, new PointerEventHandler(OnWheel));
        _drawerHandleElement?.RemoveHandler(UIElement.PointerWheelChangedEvent, new PointerEventHandler(OnWheel));
        _stageRootElement?.RemoveHandler(UIElement.PointerWheelChangedEvent, new PointerEventHandler(ContinueWheel));
        foreach (var channel in _spaceChannels) channel.Dispose();
        _spaceChannels.Clear();
        if (_isRenderingHooked) CompositionTarget.Rendering -= OnCompositionRendering;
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
