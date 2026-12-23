using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class AccountPage : Page
{
    public AccountPage() => InitializeComponent();

    private void SyncButton_Click(object sender, RoutedEventArgs e)
    {
        // TODO(portal): PortalApi sync (account/plan/traffic) with
        // syncing/success/failure states. Real data only; nothing is
        // simulated to fill space (account spec).
        AccountInfo.Severity = InfoBarSeverity.Informational;
        AccountInfo.Message = "账户同步尚未接通（Draft 壳）。";
        AccountInfo.IsOpen = true;
    }

    private async void WebEntry_Click(object sender, RoutedEventArgs e)
    {
        // Web entries open the portal in the system browser, same as
        // the Compose shell. TODO: signed deep links per entry.
        var tag = (sender as Button)?.Tag as string ?? "";
        var uri = new Uri($"https://portal.flinkvpn.com/?entry={tag}");
        await Windows.System.Launcher.LaunchUriAsync(uri);
    }
}
