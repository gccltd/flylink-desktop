using FlinkVPN.WinUI.Services;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Windows.System;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class LoginPage : Page
{
    private string? _totpSession;
    private string? _totpUser;
    private bool _accountTab = true;

    public LoginPage()
    {
        InitializeComponent();
    }

    public event Action? SignedIn;

    private void ShowTab(bool account)
    {
        _accountTab = account;
        AccountForm.Visibility = account ? Visibility.Visible : Visibility.Collapsed;
        SubForm.Visibility = account ? Visibility.Collapsed : Visibility.Visible;
        TabAccount.Background = new SolidColorBrush(account
            ? Microsoft.UI.Colors.White : Microsoft.UI.Colors.Transparent);
        TabSub.Background = new SolidColorBrush(account
            ? Microsoft.UI.Colors.Transparent : Microsoft.UI.Colors.White);
        LoginSub.Text = account
            ? "使用邮箱和密码登录 FlinkVPN" : "粘贴订阅链接即可使用";
        LoginButton.Content = account ? "登录  →" : "使用订阅链接  →";
    }

    private void TabAccount_Click(object sender, RoutedEventArgs e) => ShowTab(true);
    private void TabSub_Click(object sender, RoutedEventArgs e) => ShowTab(false);
    private void Lang_Click(object sender, RoutedEventArgs e) =>
        ShowError("英文界面暂未开放。");

    private void ShowError(string message)
    {
        LoginInfo.Severity = InfoBarSeverity.Error;
        LoginInfo.Message = message;
        LoginInfo.IsOpen = true;
    }

    private async void LoginButton_Click(object sender, RoutedEventArgs e)
    {
        LoginInfo.IsOpen = false;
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
                await AccountSync.SyncAsync();
                SignedIn?.Invoke();
                return;
            }
            var email = EmailBox.Text.Trim();
            var password = PasswordBox.Password;
            if (email.Length == 0 || password.Length == 0)
            {
                ShowError("请填写邮箱和密码。");
                return;
            }
            var result = await AccountSync.LoginAsync(
                email, password, RememberBox.IsChecked == true);
            if (result.TotpRequired)
            {
                _totpSession = result.Session;
                _totpUser = result.Username ?? email;
                TotpPanel.Visibility = Visibility.Visible;
                LoginButton.Content = "验证并登录  →";
                return;
            }
            await AccountSync.SyncAsync();
            SignedIn?.Invoke();
        }
        catch (Exception ex) { ShowError(ex.Message); }
        finally { LoginButton.IsEnabled = true; }
    }

    private async void RestoreLogin_Click(object sender, RoutedEventArgs e)
    {
        // Compose parity: restore a saved session without re-typing.
        try
        {
            if (await AccountSync.RestoreAsync())
            {
                await AccountSync.SyncAsync();
                SignedIn?.Invoke();
            }
            else ShowError("没有可恢复的登录，请重新登录。");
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
    private async void WebLogin_Click(object sender, RoutedEventArgs e) =>
        await Launcher.LaunchUriAsync(new Uri("https://web.flinkvpn.com/"));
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
