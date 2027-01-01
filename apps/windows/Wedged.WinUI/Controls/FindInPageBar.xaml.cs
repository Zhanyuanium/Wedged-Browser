using Microsoft.UI.Input;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Windows.System;
using Windows.UI.Core;

namespace Wedged.WinUI.Controls;

public sealed partial class FindInPageBar : UserControl
{
    public event Action<string, bool>? QuerySubmitted;
    public event Action? Closed;
    public bool IsOpen => Visibility == Visibility.Visible;
    public string Query => QueryBox.Text;

    public FindInPageBar()
    {
        InitializeComponent();
        WedgedStrings.Localize(this, () =>
        {
            QueryBox.PlaceholderText = WedgedStrings.FindInPage;
            AutomationProperties.SetName(QueryBox, WedgedStrings.FindInPage);
            Label(PreviousButton, WedgedStrings.Get("find.previous"));
            Label(NextButton, WedgedStrings.Get("find.next"));
            Label(DismissButton, WedgedStrings.Get("find.close"));
        });
        PreviousButton.IsEnabled = NextButton.IsEnabled = false;
    }

    private static void Label(Button button, string text)
    {
        AutomationProperties.SetName(button, text);
        ToolTipService.SetToolTip(button, text);
    }

    public void Open()
    {
        Visibility = Visibility.Visible;
        DispatcherQueue.TryEnqueue(() =>
        {
            if (!IsOpen) return;
            QueryBox.Focus(FocusState.Programmatic);
            QueryBox.SelectAll();
        });
    }

    public void Close()
    {
        if (!IsOpen) return;
        Visibility = Visibility.Collapsed;
        QueryBox.Text = CountLabel.Text = string.Empty;
        Closed?.Invoke();
    }

    public void SetMatchCount(int count)
    {
        CountLabel.Text = Query.Length == 0 ? string.Empty :
            count == 0 ? WedgedStrings.Get("find.noMatches") : count.ToString("N0");
    }

    private void OnQueryChanged(object sender, TextChangedEventArgs e)
    {
        PreviousButton.IsEnabled = NextButton.IsEnabled = Query.Length > 0;
        CountLabel.Text = string.Empty;
        if (IsOpen) QuerySubmitted?.Invoke(Query, true);
    }

    private void OnPreviewKey(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key == VirtualKey.Escape) Close();
        else if (e.Key == VirtualKey.Enter && QueryBox.FocusState != FocusState.Unfocused && Query.Length > 0)
        {
            var shift = InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Shift);
            QuerySubmitted?.Invoke(Query, (shift & CoreVirtualKeyStates.Down) == 0);
        }
        else return;
        e.Handled = true;
    }

    private void OnPrevious(object sender, RoutedEventArgs e) => QuerySubmitted?.Invoke(Query, false);
    private void OnNext(object sender, RoutedEventArgs e) => QuerySubmitted?.Invoke(Query, true);
    private void OnDismiss(object sender, RoutedEventArgs e) => Close();
}
