using System.Windows.Input;
using FlinkVPN.WinUI.Pages;
using FlinkVPN.WinUI.Services;
using Microsoft.UI.Composition.SystemBackdrops;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Windows.Graphics;

namespace FlinkVPN.WinUI;

public sealed partial class MainWindow : Window
{
    public static EngineIpcClient Ipc { get; } = new();
    public ICommand ShowWindowCommand { get; }

    public MainWindow()
    {
        InitializeComponent();
        ShowWindowCommand = new RelayCommand(ShowWindow);

        // Native Fluent material: Mica backdrop (Win11), Acrylic fallback.
        if (MicaController.IsSupported())
            SystemBackdrop = new MicaBackdrop { Kind = MicaKind.Base };
        else if (DesktopAcrylicController.IsSupported())
            SystemBackdrop = new DesktopAcrylicBackdrop();

        ExtendsContentIntoTitleBar = true;
        AppWindow.Resize(new SizeInt32(1120, 744));
        AppWindow.TitleBar.PreferredHeightOption = TitleBarHeightOption.Tall;

        // Close hides to tray (engine keeps running); exit is explicit.
        AppWindow.Closing += (_, e) =>
        {
            e.Cancel = true;
            AppWindow.Hide();
        };

        Nav.SelectedItem = Nav.MenuItems[0];
        ContentFrame.Navigate(typeof(HomePage));

        // CI screenshot hook: FLINK_CAPTURE=<path.png> renders the
        // window once and exits. Never set in production.
        var capture = Environment.GetEnvironmentVariable("FLINK_CAPTURE");
        if (!string.IsNullOrEmpty(capture))
        {
            ContentFrame.Loaded += async (_, _) =>
            {
                await Task.Delay(1500);
                try
                {
                    var bitmap = new Microsoft.UI.Xaml.Media.Imaging.RenderTargetBitmap();
                    await bitmap.RenderAsync(Content);
                    var pixels = await bitmap.GetPixelsAsync();
                    using var stream = System.IO.File.Create(capture);
                    var encoder = await Windows.Graphics.Imaging.BitmapEncoder.CreateAsync(
                        Windows.Graphics.Imaging.BitmapEncoder.PngEncoderId,
                        stream.AsRandomAccessStream());
                    encoder.SetPixelData(
                        Windows.Graphics.Imaging.BitmapPixelFormat.Bgra8,
                        Windows.Graphics.Imaging.BitmapAlphaMode.Premultiplied,
                        (uint)bitmap.PixelWidth, (uint)bitmap.PixelHeight,
                        96, 96, System.Runtime.InteropServices.WindowsRuntime.WindowsRuntimeBufferExtensions.ToArray(pixels));
                    await encoder.FlushAsync();
                }
                finally { Application.Current.Exit(); }
            };
        }
    }

    private void Nav_SelectionChanged(NavigationView sender,
        NavigationViewSelectionChangedEventArgs args)
    {
        if (args.SelectedItem is not NavigationViewItem item) return;
        var page = item.Tag as string switch
        {
            "nodes" => typeof(NodesPage),
            "account" => typeof(AccountPage),
            "settings" => typeof(SettingsPage),
            _ => typeof(HomePage),
        };
        if (ContentFrame.CurrentSourcePageType != page)
            ContentFrame.Navigate(page);
    }

    public void NavigateToLogin() => ContentFrame.Navigate(typeof(LoginPage));

    private void ShowWindow()
    {
        AppWindow.Show();
        Activate();
    }

    private void TrayOpen_Click(object sender, RoutedEventArgs e) => ShowWindow();

    private async void TrayDisconnect_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            if (!Ipc.IsConnected) await Ipc.ConnectAsync();
            await Ipc.StopEngineAsync();
        }
        catch { /* honest no-op: status page will show real state */ }
    }

    private void TrayExit_Click(object sender, RoutedEventArgs e)
    {
        Application.Current.Exit();
    }

    private sealed class RelayCommand(Action run) : ICommand
    {
        public event EventHandler? CanExecuteChanged;
        public bool CanExecute(object? parameter) => true;
        public void Execute(object? parameter) => run();
    }
}
