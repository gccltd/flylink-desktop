using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Documents;
using Microsoft.UI.Xaml.Media;
using Windows.System;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class LoginPage : Page
{
    private string? _totpSession;
    private string? _totpUser;
    private bool _accountTab = true;
    private bool _webWaiting;
    private bool _languageSubscribed;

    public LoginPage()
    {
        InitializeComponent();
        ApplyLanguage();
        Loaded += (_, _) =>
        {
            if (_languageSubscribed) return;
            _languageSubscribed = true;
            SettingsStore.LanguageChanged += ApplyLanguage;
            ApplyLanguage();
        };
        Unloaded += (_, _) =>
        {
            if (!_languageSubscribed) return;
            _languageSubscribed = false;
            SettingsStore.LanguageChanged -= ApplyLanguage;
        };
    }

    public event Action? SignedIn;

    private static string Tr(string zh, string en) => SettingsStore.Tr(zh, en);

    /// <summary>Re-apply every visible string in the current UI
    /// language (login page fully bilingual; the choice persists
    /// in SettingsStore and is restored on next launch).</summary>
    private void ApplyLanguage()
    {
        HeroLead.Text = Tr("安全连接，", "Secure connection, ");
        HeroAccent.Text = Tr("隐私优先。", "privacy first.");
        HeroSub.Text = Tr("登录后即可查看套餐、选择节点。",
            "Sign in to see your plan and pick a node.");
        ToolTipService.SetToolTip(SiteButton, Tr("官网", "Website"));
        LangText.Text = SettingsStore.IsEnglish ? "中文" : "EN";
        TabAccount.Content = Tr("账号登录", "Account");
        TabSub.Content = Tr("订阅链接", "Subscription link");
        WelcomeTitle.Text = Tr("欢迎回来", "Welcome back");
        EmailLabel.Text = Tr("电子邮箱", "Email");
        EmailBox.PlaceholderText = Tr("邮箱", "Email");
        PasswordLabel.Text = Tr("密码", "Password");
        PasswordBox.PlaceholderText = Tr("请输入密码", "Enter password");
        RememberBox.Content = Tr("记住我", "Remember me");
        ForgotButton.Content = Tr("忘记密码？", "Forgot password?");
        TotpLabel.Text = Tr("双重验证", "Two-factor code");
        TotpBox.PlaceholderText = Tr("6 位验证码", "6-digit code");
        SubLabel.Text = Tr("订阅链接", "Subscription link");
        SubLinkBox.PlaceholderText = Tr("粘贴订阅链接",
            "Paste your subscription link");
        SubNote.Text = Tr("链接仅保存在本机（DPAPI 加密）。",
            "Link stays on this device (DPAPI encrypted).");
        RestoreLoginButton.Content = Tr("恢复登录", "Restore sign-in");
        CancelWebLoginButton.Content = CancelWebLoginButton.IsEnabled
            ? Tr("取消网页登录", "Cancel web sign-in")
            : Tr("正在取消…", "Cancelling…");
        NoAccountText.Text = Tr("还没有账户？", "No account yet?");
        RegisterButton.Content = Tr("立即注册", "Register now");
        HelpText.Text = Tr("帮助中心", "Help center");
        TermsButton.Content = Tr("服务条款", "Terms of Service");
        PrivacyButton.Content = Tr("隐私政策", "Privacy Policy");
        RefreshTabText();
        RefreshWebLoginText();
    }

    private void RefreshTabText()
    {
        LoginSub.Text = _accountTab
            ? Tr("使用邮箱和密码登录 FlinkVPN",
                "Sign in to FlinkVPN with email and password")
            : Tr("粘贴订阅链接即可使用",
                "Paste a subscription link to get started");
        LoginButton.Content = _totpSession != null
            ? Tr("验证并登录  →", "Verify and sign in  →")
            : _accountTab
                ? Tr("登录  →", "Sign in  →")
                : Tr("使用订阅链接  →", "Use subscription link  →");
    }

    private void RefreshWebLoginText()
    {
        WebLoginText.Inlines.Clear();
        if (_webWaiting)
        {
            WebLoginText.Inlines.Add(new Run
            {
                Text = Tr("等待浏览器确认…请在用户中心点确认",
                    "Waiting for browser confirmation…"),
            });
            return;
        }
        WebLoginText.Inlines.Add(new Run
            { Text = Tr("通过 ", "Sign in with ") });
        WebLoginText.Inlines.Add(new Run
        {
            Text = "FlinkVPN",
            FontStyle = Windows.UI.Text.FontStyle.Italic,
            Foreground = new SolidColorBrush(
                Windows.UI.Color.FromArgb(255, 0x00, 0x6E, 0xFF)),
        });
        WebLoginText.Inlines.Add(new Run
            { Text = Tr(" 登录", "") });
    }

    private void ShowTab(bool account)
    {
        _accountTab = account;
        AccountForm.Visibility = account ? Visibility.Visible : Visibility.Collapsed;
        SubForm.Visibility = account ? Visibility.Collapsed : Visibility.Visible;
        TabAccount.Background = new SolidColorBrush(account
            ? Microsoft.UI.Colors.White : Microsoft.UI.Colors.Transparent);
        TabSub.Background = new SolidColorBrush(account
            ? Microsoft.UI.Colors.Transparent : Microsoft.UI.Colors.White);
        RefreshTabText();
    }

    private void TabAccount_Click(object sender, RoutedEventArgs e) => ShowTab(true);
    private void TabSub_Click(object sender, RoutedEventArgs e) => ShowTab(false);

    private void Lang_Click(object sender, RoutedEventArgs e)
    {
        // Persisted immediately; LanguageChanged re-applies this
        // page (and any other subscriber) in the new language.
        SettingsStore.SetLanguage(SettingsStore.IsEnglish ? "zh" : "en");
        ApplyLanguage();
    }

    private void ShowError(string message)
    {
        MainWindow.ShowToast(InfoBarSeverity.Error, message);
    }

    private void ShowNotice(string message)
    {
        MainWindow.ShowToast(InfoBarSeverity.Informational, message);
    }

    /// <summary>Yi speedup: enter home first, sync in the
    /// background; the capsule reports completion/failure and
    /// pages refresh from AppState when data lands.</summary>
    private void EnterHomeSyncBackground()
    {
        SignedIn?.Invoke();
        MainWindow.ShowProgressToast(Tr("同步中…", "Syncing…"));
        _ = Task.Run(async () =>
        {
            try
            {
                await AccountSync.SyncAsync();
                DispatcherQueue.TryEnqueue(() =>
                {
                    MainWindow.ShowToast(InfoBarSeverity.Success,
                        Tr("同步完成。", "Sync complete."));
                    MainWindow.Instance?.RefreshFooter();
                    MainWindow.Instance?.RefreshCurrentPage();
                });
            }
            catch (Exception ex)
            {
                DispatcherQueue.TryEnqueue(() =>
                    MainWindow.ShowToast(InfoBarSeverity.Error,
                        Tr("同步失败：", "Sync failed: ") + ex.Message));
            }
        });
    }

    private async void LoginButton_Click(object sender, RoutedEventArgs e)
    {
        if (_webWaiting) return;
        LoginButton.IsEnabled = false;
        try
        {
            if (!_accountTab)
            {
                await AccountSync.LoginWithSubLinkAsync(SubLinkBox.Text);
                SignedIn?.Invoke();
                return;
            }
            if (_totpSession != null && _totpUser != null)
            {
                await AccountSync.TotpAsync(_totpSession, _totpUser,
                    TotpBox.Text.Trim(), RememberBox.IsChecked == true);
                EnterHomeSyncBackground();
                return;
            }
            var email = EmailBox.Text.Trim();
            var password = PasswordBox.Password;
            if (email.Length == 0 || password.Length == 0)
            {
                ShowError(Tr("请填写邮箱和密码。",
                    "Enter your email and password."));
                return;
            }
            var result = await AccountSync.LoginAsync(
                email, password, RememberBox.IsChecked == true);
            if (result.TotpRequired)
            {
                _totpSession = result.Session;
                _totpUser = result.Username ?? email;
                TotpPanel.Visibility = Visibility.Visible;
                RefreshTabText();
                return;
            }
            EnterHomeSyncBackground();
        }
        catch (Exception ex) { ShowError(ex.Message); }
        finally { LoginButton.IsEnabled = !_webWaiting; }
    }

    private async void RestoreLogin_Click(object sender, RoutedEventArgs e)
    {
        if (_webWaiting) return;
        // Compose parity: restore a saved session without re-typing.
        try
        {
            if (await AccountSync.RestoreAsync())
            {
                EnterHomeSyncBackground();
            }
            else ShowError(AccountSync.LastRestoreFailure switch
            {
                // Network failure is not an expired sign-in:
                // the saved session stays for the next try.
                AccountSync.RestoreFailure.Network => Tr(
                    "网络连接失败，登录状态已保留，请联网后重试恢复登录。",
                    "Network connection failed. Your sign-in is kept; reconnect and try Restore sign-in again."),
                AccountSync.RestoreFailure.Service => Tr(
                    "服务暂时不可用或操作太频繁，登录状态已保留，请稍后重试恢复登录。",
                    "The service is temporarily unavailable or rate-limited. Your sign-in is kept; try Restore sign-in again later."),
                AccountSync.RestoreFailure.Superseded => Tr(
                    "登录状态已变更，请确认当前登录状态后重试。",
                    "Your sign-in changed. Check your current sign-in and try again."),
                AccountSync.RestoreFailure.Expired => Tr(
                    "登录已过期，请重新登录。",
                    "Your sign-in has expired. Please sign in again."),
                _ => Tr("没有可恢复的登录，请重新登录。",
                    "There is no saved sign-in to restore. Please sign in again."),
            });
        }
        catch (Exception ex) { ShowError(ex.Message); }
    }

    private async void Social_Click(object sender, RoutedEventArgs e)
    {
        var url = (sender as Button)?.Tag as string switch
        {
            "telegram" => "https://t.me/flyline_vpn_bot",
            "github" => "https://github.com/gccltd/flylink-desktop",
            _ => "https://flinkvpn.com",
        };
        await Launcher.LaunchUriAsync(new Uri(url));
    }

    /// <summary>"通过 FlinkVPN 登录": PKCE + loopback callback in
    /// AccountSync; the browser confirms at the Portal and this
    /// page waits (cancellable) for the sign-in to land here.</summary>
    private async void WebLogin_Click(object sender, RoutedEventArgs e)
    {
        if (_webWaiting) return;
        _webWaiting = true;
        WebLoginButton.IsEnabled = false;
        LoginButton.IsEnabled = false;
        RestoreLoginButton.IsEnabled = false;
        CancelWebLoginButton.Visibility = Visibility.Visible;
        CancelWebLoginButton.IsEnabled = true;
        RefreshWebLoginText();
        ApplyLanguage();
        ShowNotice(Tr(
            "请在浏览器打开的用户中心确认登录，确认后自动回到这里（5 分钟内有效）。",
            "Confirm the sign-in in the user center opened in your browser; you will return here automatically (valid for 5 minutes)."));
        try
        {
            await AccountSync.LoginWithWebAsync(
                async url => await Launcher.LaunchUriAsync(new Uri(url)));
            EnterHomeSyncBackground();
        }
        catch (Exception ex)
        {
            if (ex.Message is "已取消网页登录。" or "Web sign-in cancelled.")
                ShowNotice(ex.Message);
            else
                ShowError(ex.Message);
        }
        finally
        {
            _webWaiting = false;
            WebLoginButton.IsEnabled = true;
            LoginButton.IsEnabled = true;
            RestoreLoginButton.IsEnabled = true;
            CancelWebLoginButton.Visibility = Visibility.Collapsed;
            CancelWebLoginButton.IsEnabled = true;
            RefreshWebLoginText();
            ApplyLanguage();
        }
    }

    private void CancelWebLogin_Click(object sender, RoutedEventArgs e)
    {
        CancelWebLoginButton.IsEnabled = false;
        CancelWebLoginButton.Content = Tr("正在取消…", "Cancelling…");
        AccountSync.CancelWebLogin();
    }

    private async void Register_Click(object sender, RoutedEventArgs e) =>
        await Launcher.LaunchUriAsync(new Uri("https://web.flinkvpn.com/web/register/"));
    private async void Forgot_Click(object sender, RoutedEventArgs e) =>
        await Launcher.LaunchUriAsync(new Uri("https://web.flinkvpn.com/"));
    private async void Help_Click(object sender, RoutedEventArgs e) =>
        await Launcher.LaunchUriAsync(new Uri("https://flinkvpn.com/use"));
    private async void Terms_Click(object sender, RoutedEventArgs e) =>
        await Launcher.LaunchUriAsync(new Uri("https://flinkvpn.com/terms"));
    private async void Privacy_Click(object sender, RoutedEventArgs e) =>
        await Launcher.LaunchUriAsync(new Uri("https://flinkvpn.com/privacy"));
}
