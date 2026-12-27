using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class AccountPage : Page
{
    private bool _languageSubscribed;

    public AccountPage()
    {
        InitializeComponent();
        ApplyLanguage();
        Loaded += (_, _) =>
        {
            if (!_languageSubscribed)
            {
                _languageSubscribed = true;
                SettingsStore.LanguageChanged += OnLanguageChanged;
            }
            ApplyLanguage();
            Apply();
        };
        Unloaded += (_, _) =>
        {
            if (!_languageSubscribed) return;
            _languageSubscribed = false;
            SettingsStore.LanguageChanged -= OnLanguageChanged;
        };
    }

    private static string Tr(string zh, string en) => SettingsStore.Tr(zh, en);

    private void OnLanguageChanged()
    {
        ApplyLanguage();
        Apply();
    }

    /// <summary>Re-apply every static string in the current UI
    /// language (LoginPage pattern); dynamic values re-render in
    /// Apply() so a language switch redraws the whole page.</summary>
    private void ApplyLanguage()
    {
        TitleText.Text = Tr("账户中心", "Account");
        SubtitleText.Text = Tr("管理您的账户信息、套餐和服务",
            "Manage your account, plan and services");
        LogoutButton.Content = Tr("退出登录", "Sign out");
        PersonalAccountText.Text = Tr("个人账户", "Personal account");
        SyncButtonText.Text = Tr("同步", "Sync");
        MyPlanText.Text = Tr("我的套餐", "My plan");
        RemainingRatioLabel.Text = Tr("剩余比例", "Remaining");
        ExpiryLabel.Text = Tr("套餐到期时间", "Plan expires");
        PurchaseButton.Content = Tr("购买与续费  ›", "Buy or renew  ›");
        WebServicesTitle.Text = Tr("网页服务", "Web services");
        WebServicesNote.Text = Tr("将在默认浏览器中打开",
            "Opens in your default browser");
        PurchaseEntryTitle.Text = Tr("购买与续费", "Buy or renew");
        PurchaseEntryDesc.Text = Tr("套餐管理及服务续费",
            "Manage your plan and renew service");
        GiftCardTitle.Text = Tr("礼品卡", "Gift cards");
        GiftCardDesc.Text = Tr("兑换和管理礼品卡",
            "Redeem and manage gift cards");
        WalletTitle.Text = Tr("钱包充值", "Wallet top-up");
        WalletDesc.Text = Tr("账户余额管理", "Manage your account balance");
        InviteTitle.Text = Tr("邀请好友", "Invite friends");
        InviteDesc.Text = Tr("邀请奖励与推广",
            "Referral rewards and promotion");
        OrdersTitle.Text = Tr("我的订单", "My orders");
        OrdersDesc.Text = Tr("查看历史订单和支付记录",
            "View order and payment history");
        SecurityTitle.Text = Tr("账户安全", "Account security");
        SecurityDesc.Text = Tr("登录和安全设置",
            "Sign-in and security settings");
        AccountServiceStatusText.Text = Tr("账户服务状态",
            "Account service status");
        DataSyncTitle.Text = Tr("数据同步", "Data sync");
        DeviceMgmtTitle.Text = Tr("设备管理", "Devices");
    }

    private void Apply()
    {
        var s = AppState.Current;
        // Subscription-link identity stores a display label in
        // Email (either language, set at sign-in); re-localize it
        // here so a later language switch redraws correctly.
        var email = s.Email is "订阅链接" or "Subscription link"
            ? Tr("订阅链接", "Subscription link") : s.Email;
        EmailText.Text = email == null ? Tr("未登录", "Not signed in")
            : MaskEmail(email);
        AvatarText.Text = string.IsNullOrEmpty(email) ? "F"
            : email[..1].ToUpperInvariant();
        // SyncState is a Chinese logic key (AccountSync contract);
        // only the badge display is localized.
        SyncBadge.Text = s.SyncState switch
        {
            "已同步" or "Synced" => Tr("已同步", "Synced"),
            "同步中" or "Syncing" => Tr("同步中", "Syncing"),
            "同步失败" or "Sync failed" => Tr("同步失败", "Sync failed"),
            "未同步" or "Not synced" => Tr("未同步", "Not synced"),
            _ => s.SyncState,
        };
        SyncText.Text = s.LastSync == null
            ? Tr("登录后同步账户与套餐",
                "Sign in to sync your account and plan")
            : Tr($"最近同步：{s.LastSync.Value.LocalDateTime:yyyy-MM-dd HH:mm}",
                $"Last synced: {s.LastSync.Value.LocalDateTime:yyyy-MM-dd HH:mm}");
        PlanNameText.Text = s.TotalGb > 0 ? s.PlanName : "";
        PlanStateText.Text = s.PlanState;
        RemainingText.Text = s.TotalGb > 0 ? $"{s.RemainingGb:0.00} GB" : "— GB";
        TotalText.Text = s.TotalGb > 0
            ? Tr($"剩余可用流量 / 总流量 {s.TotalGb:0.00} GB",
                $"Remaining data / Total {s.TotalGb:0.00} GB")
            : Tr("剩余可用流量 / 总流量 —", "Remaining data / Total —");
        var ratio = s.TotalGb > 0 ? s.RemainingGb / s.TotalGb * 100 : 0;
        RatioText.Text = s.TotalGb > 0 ? $"{ratio:0.0}%" : "—";
        TrafficBar.Value = ratio;
        ExpiryText.Text = s.Expiry;
        TrafficMetaText.Text = s.TotalGb > 0
            ? Tr($"最多设备：{s.MaxDevices} 台 · 用量更新：{s.UsageUpdated}",
                $"Up to {s.MaxDevices} devices · Usage updated: {s.UsageUpdated}")
            : "";
        LogoutButton.Visibility = s.IsSignedIn ? Visibility.Visible : Visibility.Collapsed;
        var synced = s.SyncState is "已同步" or "Synced";
        SyncStateText.Text = synced
            ? Tr("账户数据已同步", "Account data is synced")
            : Tr("账户数据待同步", "Account data not synced yet");
        SyncOkText.Text = synced ? Tr("正常", "OK") : Tr("待同步", "Pending");
        DeviceText.Text = s.MaxDevices > 0
            ? Tr($"最多绑定 {s.MaxDevices} 台设备",
                $"Up to {s.MaxDevices} devices")
            : Tr("设备上限 —", "Device limit —");
        DeviceBadgeText.Text = s.MaxDevices > 0
            ? Tr($"上限 {s.MaxDevices}", $"Max {s.MaxDevices}") : "—";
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
        MainWindow.ShowProgressToast(Tr("同步中…", "Syncing…"));
        try
        {
            await AccountSync.SyncAsync();
            MainWindow.ShowToast(InfoBarSeverity.Success,
                Tr("同步完成。", "Sync complete."));
        }
        catch (Exception ex)
        {
            AppState.Current.SyncState = "同步失败";
            MainWindow.ShowToast(InfoBarSeverity.Error,
                Tr("同步失败：", "Sync failed: ") + ex.Message);
        }
        finally { SyncButton.IsEnabled = true; Apply(); }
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
            // CONNECTING counts too: a tunnel still coming up
            // at sign-out would otherwise finish connecting
            // under the signed-out identity (and a due marker
            // could auto-connect the next sign-in).
            if (AppState.Current.EngineState is
                    "CONNECTED" or "CONNECTING" or "DISCONNECTING")
                AppState.Current.ObserveEngineState(
                    await UpdateChecker
                        .DeliberateDisconnectAsync());
            else
                // Even disconnected, a due marker must not
                // auto-connect the next sign-in.
                await UpdateChecker.ClearReconnectMarkersAsync();
        }
        catch { /* sign-out proceeds; engine state rechecked on login */ }
        AccountSync.SignOut();
        MainWindow.Instance?.RefreshFooter();
        MainWindow.Instance?.ShowLogin();
    }
}
