using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class AccountPage : Page
{
    public AccountPage()
    {
        InitializeComponent();
        Loaded += (_, _) => Apply();
    }
    private void Apply()
    {
        var s = AppState.Current;
        EmailText.Text = s.Email == null ? "未登录" : MaskEmail(s.Email);
        AvatarText.Text = string.IsNullOrEmpty(s.Email) ? "F" : s.Email[..1].ToUpperInvariant();
        SyncBadge.Text = s.SyncState;
        SyncText.Text = s.LastSync == null ? "登录后同步账户与套餐"
            : $"最近同步：{s.LastSync.Value.LocalDateTime:yyyy-MM-dd HH:mm}";
        PlanNameText.Text = s.TotalGb > 0 ? s.PlanName : "";
        PlanStateText.Text = s.PlanState;
        RemainingText.Text = s.TotalGb > 0 ? $"{s.RemainingGb:0.00} GB" : "— GB";
        TotalText.Text = s.TotalGb > 0 ? $"剩余可用流量 / 总流量 {s.TotalGb:0.00} GB" : "剩余可用流量 / 总流量 —";
        var ratio = s.TotalGb > 0 ? s.RemainingGb / s.TotalGb * 100 : 0;
        RatioText.Text = s.TotalGb > 0 ? $"{ratio:0.0}%" : "—";
        TrafficBar.Value = ratio;
        ExpiryText.Text = s.Expiry;
        TrafficMetaText.Text = s.TotalGb > 0
            ? $"最多设备：{s.MaxDevices} 台 · 用量更新：{s.UsageUpdated}" : "";
        LogoutButton.Visibility = s.IsSignedIn ? Visibility.Visible : Visibility.Collapsed;
        var synced = s.SyncState == "已同步";
        SyncStateText.Text = synced ? "账户数据已同步" : "账户数据待同步";
        SyncOkText.Text = synced ? "正常" : "待同步";
        DeviceText.Text = s.MaxDevices > 0 ? $"最多绑定 {s.MaxDevices} 台设备" : "设备上限 —";
        DeviceBadgeText.Text = s.MaxDevices > 0 ? $"上限 {s.MaxDevices}" : "—";
    }
    private static string MaskEmail(string email)
    {
        var at = email.IndexOf('@');
        return at > 1 ? $"{email[0]}***{email[at..]}" : email;
    }
    private async void SyncButton_Click(object sender, RoutedEventArgs e)
    {
        SyncButton.IsEnabled = false;
        AppState.Current.SyncState = "同步中";
        Apply();
        try
        {
            await AccountSync.SyncAsync();
            AccountInfo.Severity = InfoBarSeverity.Success;
            AccountInfo.Message = "同步完成。";
        }
        catch (Exception ex)
        {
            AppState.Current.SyncState = "同步失败";
            AccountInfo.Severity = InfoBarSeverity.Error;
            AccountInfo.Message = ex.Message;
        }
        finally { SyncButton.IsEnabled = true; Apply(); AccountInfo.IsOpen = true; }
    }
    private async void WebEntry_Click(object sender, RoutedEventArgs e)
    {
        var tag = (sender as Button)?.Tag as string ?? "dashboard";
        await Windows.System.Launcher.LaunchUriAsync(
            new Uri($"https://web.flinkvpn.com/#portal={tag}"));
    }
    private async void Logout_Click(object sender, RoutedEventArgs e)
    {
        // Disconnect first: never leave the tunnel running under
        // the signed-out identity (Compose parity).
        try
        {
            if (AppState.Current.EngineState == "CONNECTED")
                AppState.Current.ObserveEngineState(
                    await MainWindow.Ipc.StopEngineAsync());
        }
        catch { /* sign-out proceeds; engine state rechecked on login */ }
        AccountSync.SignOut();
        MainWindow.Instance?.RefreshFooter();
        MainWindow.Instance?.ShowLogin();
    }
}
