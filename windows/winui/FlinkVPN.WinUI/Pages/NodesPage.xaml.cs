using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class NodesPage : Page
{
    public sealed record NodeRow(string Name, string Protocol, string Latency);

    public NodesPage()
    {
        InitializeComponent();
        // TODO(portal): node list comes from PortalApi (subscription
        // nodes) after login. Placeholder rows are layout-only and
        // labelled as such; latency is never fabricated.
        NodeList.ItemsSource = new[]
        {
            new NodeRow("（登录后加载节点）", "—", "—"),
        };
    }

    private void ProbeButton_Click(object sender, RoutedEventArgs e)
    {
        // TODO(latency): port NodeLatencyProbe.kt multi-path race
        // (bound / system route / DNS / system proxy). Buttons only
        // give feedback, never spin (Yi rule).
        ProbeButton.IsEnabled = false;
        ProbeButton.IsEnabled = true;
    }
}
