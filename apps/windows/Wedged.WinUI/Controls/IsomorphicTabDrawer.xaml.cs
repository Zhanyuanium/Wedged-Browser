using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Wedged.WinUI.Motion;

namespace Wedged.WinUI.Controls;

/// <summary>
/// Narrow Mode isomorphic tab overview layer (&lt; 760dip).
/// Backed by the EXACT same 3-pane <see cref="WorkspaceTabTreeView"/> as the Wide Sidebar,
/// and unfolds continuously around the hero-morphing floating bottom capsule.
/// </summary>
public sealed partial class IsomorphicTabDrawer : UserControl
{
    private HardwareRoundedClipHandle? _clipHandle;

    public event Action? CloseRequested;

    public WorkspaceTabTreeView IsomorphicWorkspaceView => WorkspaceView;
    public UIElement HandleRegion => DrawerHandleBar;
    public FrameworkElement SurfaceElement => DrawerSurfaceBorder;

    public IsomorphicTabDrawer()
    {
        InitializeComponent();
        Loaded += OnLoaded;
        Unloaded += OnUnloaded;
    }

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        _clipHandle?.Dispose();
        _clipHandle = ResponsiveMotionController.ApplyHardwareRoundedClip(DrawerSurfaceBorder, 18f);
    }

    private void OnUnloaded(object sender, RoutedEventArgs e)
    {
        _clipHandle?.Dispose();
        _clipHandle = null;
    }

    private void OnCloseButtonClick(object sender, RoutedEventArgs e)
    {
        CloseRequested?.Invoke();
    }
}
