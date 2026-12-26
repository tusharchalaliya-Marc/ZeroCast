using System.Windows;
using MarcMirror.Desktop.Models;
using MarcMirror.Desktop.Services;
using MarcMirror.Desktop.Video;
using MarcMirror.Desktop.ViewModels;
using MarcMirror.Desktop.Views;

namespace MarcMirror.Desktop;

/// <summary>
/// Application composition root managing dependency lifetimes, settings load,
/// standalone mirror window lifecycle, global exception logging, and graceful shutdown.
/// </summary>
public partial class App : Application
{
    private LoggingService? _logger;
    private SettingsService? _settings;
    private DeviceDiscoveryService? _discovery;
    private ConnectionManager? _connectionManager;
    private VideoRenderer? _renderer;
    private MirrorWindow? _mirrorWindow;

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);

        _logger = new LoggingService();
        _logger.Info("ZeroCast v1.0.0 starting...");

        DispatcherUnhandledException += (_, args) =>
        {
            _logger.Error($"Unhandled UI exception: {args.Exception}");
            MessageBox.Show(
                $"An unexpected error occurred:\n{args.Exception.Message}",
                "ZeroCast",
                MessageBoxButton.OK,
                MessageBoxImage.Error);
            args.Handled = true;
        };

        _settings = new SettingsService(_logger);
        var loaded = _settings.Load();

        _discovery = new DeviceDiscoveryService(_logger);
        var decoder = new VideoDecoder(_logger);
        _renderer = new VideoRenderer();

        _connectionManager = new ConnectionManager(_logger, _settings, decoder, _renderer);

        // Start listening automatically on launch so phones can connect with zero IP typing.
        if (loaded.AutoDeviceDiscovery)
        {
            _ = _connectionManager.StartAsync(ConnectionMode.UsbTcp);
        }

        // Automatically open/update the standalone mirror window when frames arrive,
        // and close it when the mirroring session disconnects.
        _renderer.SurfaceUpdated += (_, _) => Dispatcher.BeginInvoke(() =>
        {
            if (_renderer.HasFrame)
            {
                EnsureMirrorWindowShown();
            }
            else
            {
                CloseMirrorWindow();
            }
        });

        _connectionManager.ConnectionChanged += (_, info) => Dispatcher.BeginInvoke(() =>
        {
            if (info.State is ConnectionState.Disconnected or ConnectionState.Listening or ConnectionState.Error)
            {
                CloseMirrorWindow();
            }
        });

        var dashboardVm = new DashboardViewModel(
            _connectionManager,
            _settings,
            _discovery,
            _logger,
            _renderer,
            openMirrorWindow: () => Dispatcher.BeginInvoke(EnsureMirrorWindowShown));

        var connectionVm = new ConnectionViewModel(_settings, _connectionManager, _discovery, _logger);
        var settingsVm = new SettingsViewModel(_settings, _connectionManager, _logger);
        var performanceVm = new PerformanceViewModel(_connectionManager, _logger);
        var mainVm = new MainViewModel(_settings, _connectionManager, dashboardVm, connectionVm, settingsVm, performanceVm);

        var mainWindow = new MainWindow(mainVm, _settings)
        {
            Width = loaded.WindowWidth,
            Height = loaded.WindowHeight
        };

        if (loaded.StartMinimized)
        {
            mainWindow.WindowState = WindowState.Minimized;
        }
        else if (loaded.WindowMaximized)
        {
            mainWindow.WindowState = WindowState.Maximized;
        }

        MainWindow = mainWindow;
        mainWindow.Show();
    }

    private void EnsureMirrorWindowShown()
    {
        if (_renderer is null)
        {
            return;
        }

        if (_mirrorWindow is null)
        {
            _mirrorWindow = new MirrorWindow();
            if (_connectionManager is not null)
            {
                _mirrorWindow.AttachAudioPlayer(_connectionManager.AudioPlayer);
            }
            _mirrorWindow.Closed += (_, _) => _mirrorWindow = null;
        }

        var deviceName = _connectionManager?.ConnectionInfo.ConnectedDevice?.Name;
        _mirrorWindow.SetSurface(_renderer.VideoSurface, _renderer.FrameWidth, _renderer.FrameHeight, deviceName);

        if (!_mirrorWindow.IsVisible)
        {
            _mirrorWindow.Show();
        }
        else if (_mirrorWindow.WindowState == WindowState.Minimized)
        {
            _mirrorWindow.WindowState = WindowState.Normal;
            _mirrorWindow.Activate();
        }
    }

    private void CloseMirrorWindow()
    {
        if (_mirrorWindow is not null)
        {
            var win = _mirrorWindow;
            _mirrorWindow = null;
            win.ResetSizing();
            win.Close();
        }
    }

    protected override async void OnExit(ExitEventArgs e)
    {
        try
        {
            CloseMirrorWindow();
            _discovery?.Dispose();

            if (_connectionManager is not null)
            {
                await _connectionManager.DisposeAsync().ConfigureAwait(false);
            }

            _logger?.Info("ZeroCast shut down cleanly.");
            _logger?.Dispose();
        }
        catch
        {
            // Never block exit.
        }

        base.OnExit(e);
    }
}
