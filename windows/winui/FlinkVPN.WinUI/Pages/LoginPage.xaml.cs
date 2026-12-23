using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace FlinkVPN.WinUI.Pages;

public sealed partial class LoginPage : Page
{
    public LoginPage() => InitializeComponent();

    private void LoginButton_Click(object sender, RoutedEventArgs e)
    {
        // TODO(auth): port CognitoAuth.kt + DesktopWebLogin.kt +
        // DpapiSecureStore.kt (DPAPI session store, no plaintext).
        // Credentials are never logged or stored by this Draft shell.
        LoginInfo.Severity = InfoBarSeverity.Informational;
        LoginInfo.Message = "登录尚未接通（Draft 壳）。";
        LoginInfo.IsOpen = true;
    }
}
