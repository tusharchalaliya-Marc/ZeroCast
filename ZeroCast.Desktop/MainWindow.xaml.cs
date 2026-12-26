using System.ComponentModel;
using System.Windows;
using MarcMirror.Desktop.Services;
using MarcMirror.Desktop.ViewModels;

namespace MarcMirror.Desktop;

public partial class MainWindow : Window
{
    private readonly SettingsService _settings;

    public MainWindow(MainViewModel viewModel, SettingsService settings)
    {
        InitializeComponent();
        DataContext = viewModel;
        _settings = settings;
    }

    private void OnSourceInitialized(object? sender, EventArgs e) =>
        GlassBackdropHelper.ApplyLiquidGlass(this);

    private void OnMinimizeClick(object sender, RoutedEventArgs e) =>
        WindowState = WindowState.Minimized;

    private void OnMaximizeClick(object sender, RoutedEventArgs e) =>
        WindowState = WindowState == WindowState.Maximized
            ? WindowState.Normal
            : WindowState.Maximized;

    private void OnCloseClick(object sender, RoutedEventArgs e) => Close();

    protected override void OnClosing(CancelEventArgs e)
    {
        var isMaximized = WindowState == WindowState.Maximized;
        _settings.Current.WindowMaximized = isMaximized;

        if (!isMaximized)
        {
            _settings.Current.WindowWidth = ActualWidth > 0 ? ActualWidth : Width;
            _settings.Current.WindowHeight = ActualHeight > 0 ? ActualHeight : Height;
        }
        else if (RestoreBounds.Width > 0 && RestoreBounds.Height > 0)
        {
            _settings.Current.WindowWidth = RestoreBounds.Width;
            _settings.Current.WindowHeight = RestoreBounds.Height;
        }

        _settings.Save();
        base.OnClosing(e);
    }
}
