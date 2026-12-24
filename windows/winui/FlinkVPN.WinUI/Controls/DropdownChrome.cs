using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Media;

namespace FlinkVPN.WinUI.Controls;

/// <summary>
/// Round16 (Yi, v0.2.0 real machine): the ComboBox dropdown
/// outer frame rendered square despite OverlayCornerRadius=12
/// in ControlTheme (inner selected pill was rounded, panel
/// corners were not). Theme-key override does not reach the
/// popup border on the real machine, so set the radius on the
/// live PopupBorder every time a dropdown opens.
/// </summary>
public static class DropdownChrome
{
    public static void Attach(DependencyObject root)
    {
        if (root is ComboBox combo)
        {
            if (combo.Tag as string != "dropdown-chrome")
            {
                combo.Tag = "dropdown-chrome";
                combo.DropDownOpened += OnOpened;
            }
            return;
        }
        var count = VisualTreeHelper.GetChildrenCount(root);
        for (var i = 0; i < count; i++)
            Attach(VisualTreeHelper.GetChild(root, i));
    }

    private static void OnOpened(object sender, object e)
    {
        if (sender is not ComboBox combo || combo.XamlRoot is null) return;
        // Popup may not be in the tree on the same tick.
        combo.DispatcherQueue.TryEnqueue(() =>
        {
            foreach (var popup in VisualTreeHelper.GetOpenPopupsForXamlRoot(combo.XamlRoot))
                Round(popup.Child);
        });
    }

    private static void Round(DependencyObject? node)
    {
        if (node is null) return;
        if (node is Border border && border.Name == "PopupBorder")
        {
            border.CornerRadius = new CornerRadius(14);
            border.Padding = new Thickness(6);
            return;
        }
        var count = VisualTreeHelper.GetChildrenCount(node);
        for (var i = 0; i < count; i++)
            Round(VisualTreeHelper.GetChild(node, i));
    }
}
