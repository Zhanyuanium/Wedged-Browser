using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Wedged.WinUI.Motion;

namespace Wedged.WinUI.Controls;

/// <summary>
/// Pull-up vertical tab sheet for Narrow Mode (&lt; 760dip).
/// Backed by the EXACT same <see cref="WorkspaceTabTreeView"/> component as the Wide Sidebar.
/// </summary>
public sealed partial class IsomorphicTabDrawer : UserControl
{
    private HardwareRoundedClipHandle? _clipHandle;

    public event Action? CloseRequested;

    public WorkspaceTabTreeView IsomorphicWorkspaceView => WorkspaceView;
    public UIElement HandleRegion => DrawerHandleBar;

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
