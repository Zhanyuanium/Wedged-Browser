using System.Diagnostics;
using System.Numerics;
using Microsoft.UI.Composition;
using Microsoft.UI.Composition.Interactions;
using Microsoft.UI.Input;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Input;

namespace Wedged.WinUI.Motion;

/// <summary>
/// 120Hz interactive composition motion engine for Wedged's responsive Windows 11 shell.
/// Enforces 1:1 continuous progress binding, mid-flight spring interruptibility,
/// true initial-velocity projection, hardware DWM rounded-corner clipping, and zero FFI calls per frame.
/// </summary>
public sealed partial class ResponsiveMotionController : IInteractionTrackerOwner, IDisposable
{
    private const float HorizontalScrubCommitProjectionPx = 72f;
    private const float HorizontalScrubMaxTravelPx = 148f;
    private const float HorizontalProjectionTauSec = 0.16f;
    private const float VerticalProjectionTauSec = 0.18f;
    private const float SpaceSwipeCommitProjectionPx = 68f;
    private const float SpaceSwipeMaxTravelPx = 128f;
    private const float ScrollShrinkFullDistanceDip = 96f;
    private const float ScrollExpandFullDistanceDip = 72f;

    private Compositor? _compositor;

    // Capsule + Drawer composition visuals
    private UIElement? _capsuleElement;
    private Visual? _capsuleVisual;
    private UIElement? _scrubFeedbackElement;
    private Visual? _scrubFeedbackVisual;
    private UIElement? _drawerElement;
    private Visual? _drawerVisual;
    private UIElement? _drawerHandleElement;
    private UIElement? _scrimElement;
    private Visual? _scrimVisual;

    // Native Composition InteractionTracker + VisualInteractionSource (DirectManipulation)
    private InteractionTracker? _capsuleTracker;
    private VisualInteractionSource? _capsuleInteractionSource;
    private CompositionPropertySet? _motionProps;

    // Active gesture axis & state
    private GestureAxis _activeCapsuleAxis = GestureAxis.None;
    private float _capsuleScrubX;
    private float _drawerClosedHeight = 520f;
    private float _drawerCurrentY = 520f;
    private bool _isDrawerOpen;
    private bool _isCapsulePointerActive;

    // Continuous scroll-shrink state (pure GPU transform; never mutates WebView layout height)
    private float _scrollShrinkProgress;
    private float _scrollTranslateY;
    private float _scrollScale = 1f;

    // Analytical spring trackers for exact mid-flight interruptibility
    private SpringFlightState _capsuleFlight;
    private SpringFlightState _drawerFlight;
    private readonly VelocityEstimator _capsuleVelocity = new();
    private readonly VelocityEstimator _drawerVelocity = new();

    // Attached horizontal Space swipe surfaces (wide sidebar & narrow drawer share the exact same physics)
    private readonly List<SpaceSwipeChannel> _spaceChannels = new();

    // Trackpad wheel-scrub settle timers (per-channel)
    private DispatcherTimer? _capsuleWheelSettleTimer;
    private bool _disposed;

    /// <summary>
    /// Fired ONCE when a horizontal capsule scrub settles on an adjacent tab (-1 = previous, +1 = next).
    /// Zero FFI calls occur during 120Hz frame updates.
    /// </summary>
    public event Action<int>? TabScrubCommitted;

    /// <summary>
    /// Fired continuously on UI gesture updates for lightweight visual scrub hint text (direction &amp; normalized progress).
    /// Pure UI-only feedback; never invokes Rust FFI.
    /// </summary>
    public event Action<float>? TabScrubPreviewChanged;

    /// <summary>
    /// Fired ONCE when the pull-up drawer opens or closes.
    /// </summary>
    public event Action<bool>? DrawerOpenStateChanged;

    /// <summary>
    /// Fired ONCE when a horizontal Space swipe settles (-1 = previous space, +1 = next space).
    /// </summary>
    public event Action<int>? SpaceSwipeCommitted;

    public bool IsDrawerOpen => _isDrawerOpen;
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
        UIElement capsuleElement,
        UIElement? scrubFeedbackElement,
        UIElement drawerElement,
        UIElement? drawerHandleElement,
        UIElement scrimElement)
    {
        DetachNarrowCapsuleAndDrawer();

        _capsuleElement = capsuleElement;
        _scrubFeedbackElement = scrubFeedbackElement;
        _drawerElement = drawerElement;
        _drawerHandleElement = drawerHandleElement;
        _scrimElement = scrimElement;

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
        }

        _motionProps = _compositor.CreatePropertySet();
        _motionProps.InsertScalar("DrawerHeight", _drawerClosedHeight);
        _motionProps.InsertScalar("ScrubProgress", 0f);

        // Configure native Microsoft.UI.Composition.Interactions.InteractionTracker + VisualInteractionSource
        SetupInteractionTracker(_capsuleVisual);

        // Bind scrim opacity directly on the compositor thread to drawer Translation.Y
        BindDrawerScrimExpression();

        // Bind scrub indicator opacity/offset on the compositor thread to capsule Translation.X
        BindScrubFeedbackExpression();

        // Set initial closed position for drawer without flash
        _drawerCurrentY = _drawerClosedHeight;
        _drawerVisual.Properties.InsertVector3("Translation", new Vector3(0f, _drawerClosedHeight, 0f));
        _capsuleVisual.Properties.InsertVector3("Translation", Vector3.Zero);
        _capsuleVisual.Scale = Vector3.One;
        _capsuleVisual.Opacity = 1f;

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

    public void UpdateDrawerBounds(double drawerHeight)
    {
        var clamped = (float)Math.Clamp(drawerHeight, 260.0, 960.0);
        if (Math.Abs(clamped - _drawerClosedHeight) < 1f)
        {
            return;
        }

        _drawerClosedHeight = clamped;
        _motionProps?.InsertScalar("DrawerHeight", clamped);

        if (_capsuleTracker is not null)
        {
            _capsuleTracker.MinPosition = new Vector3(-HorizontalScrubMaxTravelPx, -clamped, 0f);
            _capsuleTracker.MaxPosition = new Vector3(HorizontalScrubMaxTravelPx, 0f, 0f);
        }

        if (!_isDrawerOpen && _drawerVisual is not null && !_drawerFlight.IsActive)
        {
            _drawerCurrentY = clamped;
            _drawerVisual.Properties.InsertVector3("Translation", new Vector3(0f, clamped, 0f));
        }
    }

    public void AttachSpaceSwipeSurface(UIElement gestureRegion, UIElement animatedContent)
    {
        ElementCompositionPreview.SetIsTranslationEnabled(animatedContent, true);
        var visual = ElementCompositionPreview.GetElementVisual(animatedContent);
        var channel = new SpaceSwipeChannel(this, gestureRegion, visual);
        _spaceChannels.Add(channel);
    }

    /// <summary>
    /// Programmatically opens or closes the isomorphic tab drawer using the exact same
    /// physical spring solver (remains 100% interruptible mid-flight).
    /// </summary>
    public void SetDrawerOpen(bool open, float initialVelocityY = 0f)
    {
        if (_drawerVisual is null || _compositor is null)
        {
            _isDrawerOpen = open;
            DrawerOpenStateChanged?.Invoke(open);
            return;
        }

        // Capture live mid-flight position if already animating
        var currentY = SampleDrawerY();
        _drawerCurrentY = currentY;
        _drawerVisual.StopAnimation("Translation");
        _drawerVisual.Properties.InsertVector3("Translation", new Vector3(0f, currentY, 0f));

        var targetY = open ? 0f : _drawerClosedHeight;
        var changed = _isDrawerOpen != open;
        _isDrawerOpen = open;

        var spring = CreateSpring(_compositor, dampingRatio: 0.80f, periodMs: 56);
        spring.FinalValue = new Vector3(0f, targetY, 0f);
        spring.InitialVelocity = new Vector3(0f, Math.Clamp(initialVelocityY, -3200f, 3200f), 0f);

        _drawerFlight = SpringFlightState.Start(currentY, targetY, initialVelocityY, 0.80f, 0.056f);
        _drawerVisual.StartAnimation("Translation", spring);

        // Gently settle capsule back to its neutral transform when drawer opens/closes
        if (open)
        {
            ResetScrollShrinkWithSpring();
        }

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
        if (_capsuleVisual is null || _compositor is null || _isDrawerOpen || _isCapsulePointerActive)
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

        _scrollShrinkProgress = next;
        ApplyCapsuleScrollTransformImmediate(next);
    }

    public void ResetScrollShrinkWithSpring()
    {
        _scrollShrinkProgress = 0f;
        if (_capsuleVisual is null || _compositor is null)
        {
            return;
        }

        var springPos = CreateSpring(_compositor, dampingRatio: 0.82f, periodMs: 50);
        springPos.FinalValue = new Vector3(_capsuleScrubX, 0f, 0f);
        _capsuleVisual.StartAnimation("Translation", springPos);

        var springScale = CreateSpring(_compositor, dampingRatio: 0.84f, periodMs: 52);
        springScale.FinalValue = Vector3.One;
        _capsuleVisual.StartAnimation("Scale", springScale);

        var opacityAnim = _compositor.CreateScalarKeyFrameAnimation();
        opacityAnim.InsertKeyFrame(1f, 1f);
        opacityAnim.Duration = TimeSpan.FromMilliseconds(160);
        _capsuleVisual.StartAnimation("Opacity", opacityAnim);

        _scrollTranslateY = 0f;
        _scrollScale = 1f;
    }

    private void ApplyCapsuleScrollTransformImmediate(float progress)
    {
        if (_capsuleVisual is null)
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

        _capsuleVisual.StopAnimation("Scale");
        _capsuleVisual.StopAnimation("Opacity");

        if (!_capsuleFlight.IsActive)
        {
            _capsuleVisual.StopAnimation("Translation");
            _capsuleVisual.Properties.InsertVector3("Translation", new Vector3(_capsuleScrubX, _scrollTranslateY, 0f));
        }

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
        _capsuleTracker.MinPosition = new Vector3(-HorizontalScrubMaxTravelPx, -_drawerClosedHeight, 0f);
        _capsuleTracker.MaxPosition = new Vector3(HorizontalScrubMaxTravelPx, 0f, 0f);

        _capsuleInteractionSource = VisualInteractionSource.Create(capsuleVisual);
        _capsuleInteractionSource.PositionXSourceMode = InteractionSourceMode.EnabledWithInertia;
        _capsuleInteractionSource.PositionYSourceMode = InteractionSourceMode.EnabledWithInertia;
        _capsuleInteractionSource.IsPositionXRailsEnabled = true;
        _capsuleInteractionSource.IsPositionYRailsEnabled = true;
        _capsuleInteractionSource.ManipulationRedirectionMode =
            VisualInteractionSourceRedirectionMode.CapableTouchpadAndPointerWheel;

        _capsuleTracker.InteractionSources.Add(_capsuleInteractionSource);

        // Configure inertia resting values for true velocity-projected spring snapping on X
        var snapNext = InteractionTrackerInertiaRestingValue.Create(_compositor);
        snapNext.Condition = _compositor.CreateExpressionAnimation("this.Target.NaturalRestingPosition.X <= -72");
        snapNext.RestingValue = _compositor.CreateExpressionAnimation("-148");

        var snapPrev = InteractionTrackerInertiaRestingValue.Create(_compositor);
        snapPrev.Condition = _compositor.CreateExpressionAnimation("this.Target.NaturalRestingPosition.X >= 72");
        snapPrev.RestingValue = _compositor.CreateExpressionAnimation("148");

        var snapCenter = InteractionTrackerInertiaRestingValue.Create(_compositor);
        snapCenter.Condition = _compositor.CreateExpressionAnimation("true");
        snapCenter.RestingValue = _compositor.CreateExpressionAnimation("0");

        _capsuleTracker.ConfigurePositionXInertiaModifiers(
            new InteractionTrackerInertiaModifier[] { snapNext, snapPrev, snapCenter });
    }

    private void BindDrawerScrimExpression()
    {
        if (_compositor is null || _scrimVisual is null || _drawerVisual is null || _motionProps is null)
        {
            return;
        }

        var expr = _compositor.CreateExpressionAnimation(
            "Clamp(1.0 - (drawer.Translation.Y / Max(props.DrawerHeight, 1.0)), 0.0, 1.0)");
        expr.SetReferenceParameter("drawer", _drawerVisual);
        expr.SetReferenceParameter("props", _motionProps);
        _scrimVisual.StartAnimation("Opacity", expr);
    }

    private void BindScrubFeedbackExpression()
    {
        if (_compositor is null || _scrubFeedbackVisual is null || _capsuleVisual is null)
        {
            return;
        }

        var opacityExpr = _compositor.CreateExpressionAnimation(
            "Clamp(Abs(capsule.Translation.X) / 42.0, 0.0, 1.0)");
        opacityExpr.SetReferenceParameter("capsule", _capsuleVisual);
        _scrubFeedbackVisual.StartAnimation("Opacity", opacityExpr);

        var offsetExpr = _compositor.CreateExpressionAnimation(
            "Vector3(capsule.Translation.X * 0.35, -Abs(capsule.Translation.X) * 0.06, 0.0)");
        offsetExpr.SetReferenceParameter("capsule", _capsuleVisual);
        _scrubFeedbackVisual.StartAnimation("Translation", offsetExpr);
    }

    private void OnCapsulePointerPressed(object sender, PointerRoutedEventArgs e)
    {
        // Mid-flight interruption: capture exact in-flight position immediately on touch/click down
        InterruptCapsuleAndDrawerMidFlight();

        // Forward touch pointers to InteractionTracker when DirectManipulation is available
        if (e.Pointer.PointerDeviceType == PointerDeviceType.Touch && _capsuleInteractionSource is not null)
        {
            try
            {
                _capsuleInteractionSource.TryRedirectForManipulation(e.GetCurrentPoint(_capsuleElement));
            }
            catch
            {
                // Gracefully fall back to ManipulationDelta pipeline on devices without DM redirection
            }
        }
    }

    private void InterruptCapsuleAndDrawerMidFlight()
    {
        if (_capsuleVisual is not null && _capsuleFlight.IsActive)
        {
            _capsuleScrubX = SampleCapsuleX();
            _capsuleFlight.Stop();
            _capsuleVisual.StopAnimation("Translation");
            _capsuleVisual.Properties.InsertVector3("Translation", new Vector3(_capsuleScrubX, _scrollTranslateY, 0f));
        }

        if (_drawerVisual is not null && _drawerFlight.IsActive)
        {
            _drawerCurrentY = SampleDrawerY();
            _drawerFlight.Stop();
            _drawerVisual.StopAnimation("Translation");
            _drawerVisual.Properties.InsertVector3("Translation", new Vector3(0f, _drawerCurrentY, 0f));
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
        InterruptCapsuleAndDrawerMidFlight();
        _capsuleVelocity.Reset();
        _drawerVelocity.Reset();

        // Restore full scale smoothly when user grabs a scroll-shrunken capsule
        if (_scrollShrinkProgress > 0.01f)
        {
            _scrollShrinkProgress = 0f;
            _scrollTranslateY = 0f;
            _scrollScale = 1f;
            if (_capsuleVisual is not null)
            {
                _capsuleVisual.Scale = Vector3.One;
                _capsuleVisual.Opacity = 1f;
            }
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
        }

        if (_activeCapsuleAxis == GestureAxis.Horizontal)
        {
            var nextX = ApplyRubberBand(_capsuleScrubX + dx, HorizontalScrubMaxTravelPx);
            _capsuleScrubX = nextX;
            _capsuleVelocity.RecordSample(nextX);

            _capsuleVisual.Properties.InsertVector3("Translation", new Vector3(_capsuleScrubX, 0f, 0f));
            TabScrubPreviewChanged?.Invoke(_capsuleScrubX / HorizontalScrubCommitProjectionPx);
        }
        else if (_activeCapsuleAxis == GestureAxis.Vertical)
        {
            var nextY = _drawerCurrentY + dy;
            // Rubber-band over-pull past top (0) or bottom (_drawerClosedHeight)
            if (nextY < 0f)
            {
                nextY *= 0.28f;
            }
            else if (nextY > _drawerClosedHeight)
            {
                nextY = _drawerClosedHeight + ((nextY - _drawerClosedHeight) * 0.25f);
            }

            _drawerCurrentY = nextY;
            _drawerVelocity.RecordSample(nextY);
            _drawerVisual.Properties.InsertVector3("Translation", new Vector3(0f, _drawerCurrentY, 0f));
        }

        e.Handled = true;
    }

    private void OnCapsuleManipulationCompleted(object sender, ManipulationCompletedRoutedEventArgs e)
    {
        _isCapsulePointerActive = false;
        var velocityX = _capsuleVelocity.GetVelocityPxPerSec((float)e.Velocities.Linear.X * 1000f);
        var velocityY = _drawerVelocity.GetVelocityPxPerSec((float)e.Velocities.Linear.Y * 1000f);

        if (_activeCapsuleAxis == GestureAxis.Horizontal)
        {
            SettleCapsuleHorizontalScrub(velocityX);
        }
        else if (_activeCapsuleAxis == GestureAxis.Vertical)
        {
            SettleDrawerVerticalPull(velocityY);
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

        // Precision trackpad two-finger horizontal swipe over the floating capsule
        if (props.IsHorizontalMouseWheel)
        {
            InterruptCapsuleAndDrawerMidFlight();
            var step = delta * 0.45f;
            _capsuleScrubX = ApplyRubberBand(_capsuleScrubX - step, HorizontalScrubMaxTravelPx);
            _capsuleVelocity.RecordSample(_capsuleScrubX);
            _capsuleVisual.Properties.InsertVector3("Translation", new Vector3(_capsuleScrubX, 0f, 0f));
            TabScrubPreviewChanged?.Invoke(_capsuleScrubX / HorizontalScrubCommitProjectionPx);

            _capsuleWheelSettleTimer?.Stop();
            _capsuleWheelSettleTimer?.Start();
            e.Handled = true;
        }
        else if (delta > 0 && !_isDrawerOpen)
        {
            // Upward trackpad swipe on capsule smoothly pulls open the isomorphic drawer
            SetDrawerOpen(true, initialVelocityY: -delta * 4f);
            e.Handled = true;
        }
    }

    private void OnCapsuleWheelSettleTick(object? sender, object e)
    {
        _capsuleWheelSettleTimer?.Stop();
        var vx = _capsuleVelocity.GetVelocityPxPerSec(0f);
        SettleCapsuleHorizontalScrub(vx);
    }

    private void SettleCapsuleHorizontalScrub(float velocityX)
    {
        if (_capsuleVisual is null || _compositor is null)
        {
            _capsuleScrubX = 0f;
            return;
        }

        var projectedX = _capsuleScrubX + (velocityX * HorizontalProjectionTauSec);
        var commitDelta = 0;
        if (projectedX <= -HorizontalScrubCommitProjectionPx)
        {
            commitDelta = 1; // Scrubbed left -> Next tab
        }
        else if (projectedX >= HorizontalScrubCommitProjectionPx)
        {
            commitDelta = -1; // Scrubbed right -> Previous tab
        }

        var startX = _capsuleScrubX;
        _capsuleScrubX = 0f;

        var spring = CreateSpring(_compositor, dampingRatio: 0.78f, periodMs: 52);
        spring.FinalValue = new Vector3(0f, _scrollTranslateY, 0f);
        spring.InitialVelocity = new Vector3(Math.Clamp(velocityX, -2800f, 2800f), 0f, 0f);

        _capsuleFlight = SpringFlightState.Start(startX, 0f, velocityX, 0.78f, 0.052f);
        _capsuleVisual.StartAnimation("Translation", spring);

        TabScrubPreviewChanged?.Invoke(0f);

        // Emit ONE discrete commit event upon settle (zero FFI inside 120Hz frame loop)
        if (commitDelta != 0)
        {
            TabScrubCommitted?.Invoke(commitDelta);
        }
    }

    private void SettleDrawerVerticalPull(float velocityY)
    {
        var projectedY = _drawerCurrentY + (velocityY * VerticalProjectionTauSec);
        var shouldOpen = projectedY < (_drawerClosedHeight * 0.56f);
        SetDrawerOpen(shouldOpen, velocityY);
    }

    private void OnDrawerHandlePointerPressed(object sender, PointerRoutedEventArgs e)
    {
        InterruptCapsuleAndDrawerMidFlight();
    }

    private void OnDrawerHandleManipulationStarted(object sender, ManipulationStartedRoutedEventArgs e)
    {
        InterruptCapsuleAndDrawerMidFlight();
        _drawerVelocity.Reset();
    }

    private void OnDrawerHandleManipulationDelta(object sender, ManipulationDeltaRoutedEventArgs e)
    {
        if (_drawerVisual is null)
        {
            return;
        }

        var nextY = _drawerCurrentY + (float)e.Delta.Translation.Y;
        if (nextY < 0f)
        {
            nextY *= 0.28f;
        }
        else if (nextY > _drawerClosedHeight)
        {
            nextY = _drawerClosedHeight + ((nextY - _drawerClosedHeight) * 0.25f);
        }

        _drawerCurrentY = nextY;
        _drawerVelocity.RecordSample(nextY);
        _drawerVisual.Properties.InsertVector3("Translation", new Vector3(0f, _drawerCurrentY, 0f));
        e.Handled = true;
    }

    private void OnDrawerHandleManipulationCompleted(object sender, ManipulationCompletedRoutedEventArgs e)
    {
        var vy = _drawerVelocity.GetVelocityPxPerSec((float)e.Velocities.Linear.Y * 1000f);
        SettleDrawerVerticalPull(vy);
        e.Handled = true;
    }

    internal void EmitSpaceSwipeCommitted(int delta) => SpaceSwipeCommitted?.Invoke(delta);

    private float SampleCapsuleX()
    {
        if (_capsuleFlight.IsActive)
        {
            return _capsuleFlight.SampleCurrent();
        }
        return _capsuleScrubX;
    }

    private float SampleDrawerY()
    {
        if (_drawerFlight.IsActive)
        {
            return _drawerFlight.SampleCurrent();
        }
        return _drawerCurrentY;
    }

    internal static SpringVector3NaturalMotionAnimation CreateSpring(
        Compositor compositor,
        float dampingRatio,
        int periodMs)
    {
        var spring = compositor.CreateSpringVector3Animation();
        spring.DampingRatio = dampingRatio;
        spring.Period = TimeSpan.FromMilliseconds(periodMs);
        return spring;
    }

    private static float ApplyRubberBand(float value, float limit)
    {
        var abs = Math.Abs(value);
        if (abs <= limit)
        {
            return value;
        }

        var overflow = abs - limit;
        var damped = limit + (overflow * 0.24f);
        return Math.Sign(value) * Math.Min(damped, limit * 1.35f);
    }

    // IInteractionTrackerOwner callbacks (for DirectManipulation touch & precision trackpad flows)
    public void ValuesChanged(InteractionTracker sender, InteractionTrackerValuesChangedArgs args)
    {
        if (_isCapsulePointerActive || _capsuleVisual is null)
        {
            return;
        }

        var pos = args.Position;
        if (Math.Abs(pos.X) > 0.5f)
        {
            _capsuleScrubX = ApplyRubberBand(-pos.X, HorizontalScrubMaxTravelPx);
            _capsuleVisual.Properties.InsertVector3("Translation", new Vector3(_capsuleScrubX, 0f, 0f));
            TabScrubPreviewChanged?.Invoke(_capsuleScrubX / HorizontalScrubCommitProjectionPx);
        }
    }

    public void IdleStateEntered(InteractionTracker sender, InteractionTrackerIdleStateEnteredArgs args)
    {
        if (!_isCapsulePointerActive && Math.Abs(_capsuleScrubX) > 1f)
        {
            SettleCapsuleHorizontalScrub(0f);
        }
    }

    public void InteractingStateEntered(InteractionTracker sender, InteractionTrackerInteractingStateEnteredArgs args)
    {
        InterruptCapsuleAndDrawerMidFlight();
    }

    public void InertiaStateEntered(InteractionTracker sender, InteractionTrackerInertiaStateEnteredArgs args)
    {
        if (!_isCapsulePointerActive && Math.Abs(_capsuleScrubX) > 1f)
        {
            SettleCapsuleHorizontalScrub(-args.PositionVelocityInPixelsPerSecond.X);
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
        _motionProps?.Dispose();
        _motionProps = null;
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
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
    /// Tracks exact analytical damped-spring position so mid-flight pointer interruption is 100% jump-free.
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

        public bool IsActive
        {
            get
            {
                if (!_active)
                {
                    return false;
                }

                var elapsed = GetElapsedSeconds();
                if (elapsed > 0.75f)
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
                _dampingRatio = Math.Clamp(dampingRatio, 0.2f, 0.99f),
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
            if (t >= 0.75f)
            {
                _active = false;
                return _finalValue;
            }

            // Analytical underdamped harmonic oscillator solution around _finalValue
            var x0 = _startValue - _finalValue;
            var v0 = _initialVelocity;
            var z = _dampingRatio;
            var wn = _omega;
            var wd = wn * MathF.Sqrt(1f - (z * z));
            var decay = MathF.Exp(-z * wn * t);
            var c1 = x0;
            var c2 = (v0 + (z * wn * x0)) / wd;
            var displacement = decay * ((c1 * MathF.Cos(wd * t)) + (c2 * MathF.Sin(wd * t)));
            return _finalValue + displacement;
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
    /// 1:1 horizontal continuous Space paging surface (shared by Wide Sidebar and Narrow Tab Drawer).
    /// </summary>
    private sealed class SpaceSwipeChannel : IDisposable
    {
        private readonly ResponsiveMotionController _owner;
        private readonly UIElement _region;
        private readonly Visual _contentVisual;
        private readonly Compositor _compositor;
        private readonly VelocityEstimator _velocity = new();
        private readonly DispatcherTimer _wheelSettleTimer;

        private float _offsetX;
        private SpringFlightState _flight;
        private bool _draggingHorizontal;

        public SpaceSwipeChannel(ResponsiveMotionController owner, UIElement region, Visual contentVisual)
        {
            _owner = owner;
            _region = region;
            _contentVisual = contentVisual;
            _compositor = contentVisual.Compositor;

            _region.ManipulationMode |= ManipulationModes.TranslateX | ManipulationModes.System;
            _region.PointerPressed += OnPointerPressed;
            _region.ManipulationStarted += OnManipulationStarted;
            _region.ManipulationDelta += OnManipulationDelta;
            _region.ManipulationCompleted += OnManipulationCompleted;
            _region.PointerWheelChanged += OnPointerWheelChanged;

            _wheelSettleTimer = new DispatcherTimer
            {
                Interval = TimeSpan.FromMilliseconds(130),
            };
            _wheelSettleTimer.Tick += OnWheelSettleTick;
        }

        private void InterruptFlight()
        {
            if (_flight.IsActive)
            {
                _offsetX = _flight.SampleCurrent();
                _flight.Stop();
                _contentVisual.StopAnimation("Translation");
                _contentVisual.Properties.InsertVector3("Translation", new Vector3(_offsetX, 0f, 0f));
            }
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

            _offsetX = ApplyRubberBand(_offsetX + (float)e.Delta.Translation.X, SpaceSwipeMaxTravelPx);
            _velocity.RecordSample(_offsetX);
            _contentVisual.Properties.InsertVector3("Translation", new Vector3(_offsetX, 0f, 0f));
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
            var props = e.GetCurrentPoint(_region).Properties;
            if (!props.IsHorizontalMouseWheel || props.MouseWheelDelta == 0)
            {
                return;
            }

            InterruptFlight();
            _offsetX = ApplyRubberBand(_offsetX - (props.MouseWheelDelta * 0.42f), SpaceSwipeMaxTravelPx);
            _velocity.RecordSample(_offsetX);
            _contentVisual.Properties.InsertVector3("Translation", new Vector3(_offsetX, 0f, 0f));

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
            var projected = _offsetX + (velocityX * HorizontalProjectionTauSec);
            var delta = 0;
            if (projected <= -SpaceSwipeCommitProjectionPx)
            {
                delta = 1;
            }
            else if (projected >= SpaceSwipeCommitProjectionPx)
            {
                delta = -1;
            }

            var start = _offsetX;
            _offsetX = 0f;

            var spring = CreateSpring(_compositor, dampingRatio: 0.80f, periodMs: 54);
            spring.FinalValue = Vector3.Zero;
            spring.InitialVelocity = new Vector3(Math.Clamp(velocityX, -2600f, 2600f), 0f, 0f);
            _flight = SpringFlightState.Start(start, 0f, velocityX, 0.80f, 0.054f);
            _contentVisual.StartAnimation("Translation", spring);

            if (delta != 0)
            {
                _owner.EmitSpaceSwipeCommitted(delta);
            }
        }

        public void Dispose()
        {
            _wheelSettleTimer.Stop();
            _wheelSettleTimer.Tick -= OnWheelSettleTick;
            _region.PointerPressed -= OnPointerPressed;
            _region.ManipulationStarted -= OnManipulationStarted;
            _region.ManipulationDelta -= OnManipulationDelta;
            _region.ManipulationCompleted -= OnManipulationCompleted;
            _region.PointerWheelChanged -= OnPointerWheelChanged;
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
