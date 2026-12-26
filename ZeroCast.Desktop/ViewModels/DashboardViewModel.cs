using System.Collections.ObjectModel;
using System.Windows;
using System.Windows.Media;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MarcMirror.Desktop.Models;
using MarcMirror.Desktop.Services;
using MarcMirror.Desktop.Video;

namespace MarcMirror.Desktop.ViewModels;

public sealed record LocalIpChip(string InterfaceName, string Address)
{
    public string DisplayLabel => $"{InterfaceName}  {Address}";
}

/// <summary>
/// ViewModel for the main Dashboard page containing connection controls,
/// the central screen preview surface, and live telemetry cards.
/// </summary>
public sealed partial class DashboardViewModel : ObservableObject
{
    private readonly ConnectionManager _connectionManager;
    private readonly SettingsService _settings;
    private readonly DeviceDiscoveryService _discovery;
    private readonly LoggingService _logger;
    private readonly Action _openMirrorWindow;

    [ObservableProperty]
    private ConnectionMode _selectedMode;

    [ObservableProperty]
    private ConnectionState _connectionState = ConnectionState.Disconnected;

    [ObservableProperty]
    private string _statusMessage = "Disconnected — ready to connect";

    [ObservableProperty]
    private string _deviceName = "No device connected";

    [ObservableProperty]
    private string _pairingStatusText = "Unpaired";

    [ObservableProperty]
    private bool _isAwaitingConfirmation;

    [ObservableProperty]
    private string _pendingDeviceLabel = string.Empty;

    [ObservableProperty]
    private bool _isConnectedOrListening;

    [ObservableProperty]
    private bool _isFullscreen;

    [ObservableProperty]
    private string _scaleModeLabel = "Fit to Window";

    [ObservableProperty]
    private string _fpsText = "—";

    [ObservableProperty]
    private string _resolutionText = "—";

    [ObservableProperty]
    private string _bitrateText = "—";

    [ObservableProperty]
    private string _connectionTypeText = "None";

    [ObservableProperty]
    private string _latencyText = "—";

    [ObservableProperty]
    private string _droppedFramesText = "0";

    [ObservableProperty]
    private string _qualityText = "Unknown";

    [ObservableProperty]
    private bool _hasVideoFrame;

    [ObservableProperty]
    private bool _isConnected;

    [ObservableProperty]
    private string _mirrorWindowStateText = "Closed";

    [ObservableProperty]
    private string _streamHeaderLabel = "No incoming stream";

    [ObservableProperty]
    private string _mirrorStatusNote = "Connect a phone to open the mirror.";

    [ObservableProperty]
    private ImageSource? _videoSurface;

    [ObservableProperty]
    private string _previewOverlayTitle = "No Active Video Stream";

    [ObservableProperty]
    private string _previewOverlaySubtitle =
        "Start the receiver and connect your phone app.";

    [ObservableProperty]
    private string _localHostAddressesText = string.Empty;

    [ObservableProperty]
    private int _connectionPort;

    [ObservableProperty]
    private string _connectionGuideTitle = "Wired (USB) setup";

    [ObservableProperty]
    private string _connectionGuideStep1 = "1. Connect your phone to this PC with a USB cable.";

    [ObservableProperty]
    private string _connectionGuideStep2 = "2. Turn on USB tethering on your phone (or use USB forwarding).";

    [ObservableProperty]
    private string _connectionGuideStep3 = "3. Click Start Receiver, then enter the USB address and Port on your phone.";

    [ObservableProperty]
    private string _currentWifiName = "Not connected";

    [ObservableProperty]
    private bool _hasDiscoveredDevices;

    [ObservableProperty]
    private bool _hasNoMatchingIpChips;

    [ObservableProperty]
    private string _noMatchingIpMessage = string.Empty;

    private IReadOnlyList<DeviceInfo> _allDiscoveredDevices = [];

    public ObservableCollection<LocalIpChip> LocalIpChips { get; } = [];
    public ObservableCollection<DeviceInfo> DiscoveredDevices { get; } = [];

    public DashboardViewModel(
        ConnectionManager connectionManager,
        SettingsService settings,
        DeviceDiscoveryService discovery,
        LoggingService logger,
        IVideoRenderer videoRenderer,
        Action? openMirrorWindow = null)
    {
        _connectionManager = connectionManager;
        _settings = settings;
        _discovery = discovery;
        _logger = logger;
        _openMirrorWindow = openMirrorWindow ?? (() => { });

        SelectedMode = _settings.Current.RememberLastConnectionMode
            ? _settings.Current.LastConnectionMode
            : ConnectionMode.UsbTcp;

        UpdateConnectionGuide(SelectedMode);
        RefreshLocalAddresses();

        if (_settings.Current.AutoDeviceDiscovery)
        {
            _discovery.StartBackgroundDiscovery(_settings.Current.TcpPort);
        }

        CurrentWifiName = _discovery.CurrentWifiName;
        _discovery.DevicesUpdated += (_, devices) => RunOnUi(() =>
        {
            _allDiscoveredDevices = devices;
            ApplyFilteredDevices();
        });

        _connectionManager.ConnectionChanged += (_, info) => RunOnUi(() => ApplyConnectionInfo(info));
        _connectionManager.StatsUpdated += (_, stats) => RunOnUi(() => ApplyStats(stats));
        _connectionManager.ConfirmationRequested += (_, device) => RunOnUi(() =>
        {
            IsAwaitingConfirmation = true;
            PendingDeviceLabel = $"{device.Name} ({device.IpAddress})";
        });

        videoRenderer.SurfaceUpdated += (_, _) => RunOnUi(() =>
        {
            VideoSurface = videoRenderer.VideoSurface;
            HasVideoFrame = videoRenderer.HasFrame;
            MirrorWindowStateText = HasVideoFrame ? "Open" : "Closed";
            StreamHeaderLabel = HasVideoFrame ? "Incoming stream" : "No incoming stream";

            if (HasVideoFrame)
            {
                MirrorStatusNote = $"Streaming {videoRenderer.FrameWidth} × {videoRenderer.FrameHeight}";
                PreviewOverlayTitle = $"Streaming in Separate Window ({videoRenderer.FrameWidth} × {videoRenderer.FrameHeight})";
                PreviewOverlaySubtitle = "Your phone screen is open in the standalone ZeroCast window. Press F11 or double-click it for fullscreen.";
            }
            else
            {
                MirrorStatusNote = IsConnected ? "View-only display" : "Connect a phone to open the mirror.";
            }
        });
    }

    public bool IsUsbModeSelected
    {
        get => SelectedMode == ConnectionMode.UsbTcp;
        set
        {
            if (value)
            {
                SelectedMode = ConnectionMode.UsbTcp;
            }
        }
    }

    public bool IsWifiModeSelected
    {
        get => SelectedMode == ConnectionMode.WiFi;
        set
        {
            if (value)
            {
                SelectedMode = ConnectionMode.WiFi;
            }
        }
    }

    partial void OnSelectedModeChanged(ConnectionMode value)
    {
        OnPropertyChanged(nameof(IsUsbModeSelected));
        OnPropertyChanged(nameof(IsWifiModeSelected));
        UpdateConnectionGuide(value);
        RefreshLocalAddresses();
        ApplyFilteredDevices();
        _settings.Current.LastConnectionMode = value;
        _settings.Save();
    }

    private void ApplyFilteredDevices()
    {
        DiscoveredDevices.Clear();
        foreach (var d in _allDiscoveredDevices.Where(d => d.TransportMode == SelectedMode))
        {
            DiscoveredDevices.Add(d);
        }

        HasDiscoveredDevices = DiscoveredDevices.Count > 0;
    }

    private void UpdateConnectionGuide(ConnectionMode mode)
    {
        if (mode == ConnectionMode.WiFi)
        {
            ConnectionGuideTitle = "Wireless (Wi-Fi) setup";
            ConnectionGuideStep1 = "1. Connect your phone and this PC to the same Wi-Fi network.";
            ConnectionGuideStep2 = "2. Open ZeroCast on your phone — it will appear above automatically.";
            ConnectionGuideStep3 = "3. Click Send Request (or tap your PC on the phone) to start mirroring.";
        }
        else
        {
            ConnectionGuideTitle = "Wired (USB) setup — no USB debugging needed";
            ConnectionGuideStep1 = "1. Connect your phone to this PC with a USB cable.";
            ConnectionGuideStep2 = "2. On your phone, turn on USB Tethering (Settings → Hotspot & tethering → USB tethering).";
            ConnectionGuideStep3 = "3. Open ZeroCast on your phone — it will appear above automatically (or use the USB address & Port).";
        }
    }

    [RelayCommand]
    private async Task ConnectAsync()
    {
        try
        {
            IsAwaitingConfirmation = false;
            // Both Wired (USB tethering) and Wireless (Wi-Fi) use our active framed receiver on port 45800.
            await _connectionManager.StartAsync(ConnectionMode.UsbTcp);
        }
        catch (Exception ex)
        {
            StatusMessage = $"Error: {ex.Message}";
            ConnectionState = ConnectionState.Error;
            _logger.Error($"Connect failed: {ex.Message}");
        }
    }

    [RelayCommand]
    private async Task DisconnectAsync()
    {
        IsAwaitingConfirmation = false;
        await _connectionManager.DisconnectAsync();
        PreviewOverlayTitle = "No Active Video Stream";
        PreviewOverlaySubtitle = "Start the receiver and connect your phone app.";
    }

    [RelayCommand]
    private async Task DiscoverDevicesAsync()
    {
        StatusMessage = "Scanning local network for ZeroCast devices...";
        RefreshLocalAddresses();
        var found = await _discovery.ScanAsync(CancellationToken.None);
        StatusMessage = found.Count == 0
            ? $"No Android devices discovered yet. Listening port: {_settings.Current.TcpPort}"
            : $"Found {found.Count} device(s).";
    }

    [RelayCommand]
    private async Task ConfirmPairingAsync()
    {
        IsAwaitingConfirmation = false;
        await _connectionManager.RespondToPairingAsync(accept: true);
    }

    [RelayCommand]
    private async Task RejectPairingAsync()
    {
        IsAwaitingConfirmation = false;
        await _connectionManager.RespondToPairingAsync(accept: false);
    }

    [RelayCommand]
    private void ToggleFullscreen()
    {
        IsFullscreen = !IsFullscreen;
        ScaleModeLabel = IsFullscreen ? "Exit Fullscreen" : "Fit to Window";
    }

    [RelayCommand]
    private void SetFitToWindow()
    {
        IsFullscreen = false;
        ScaleModeLabel = "Fit to Window";
    }

    [RelayCommand]
    private void OpenMirrorWindow() => _openMirrorWindow();

    [RelayCommand]
    private void CopyIpAddress(object? value)
    {
        var text = value?.ToString();
        if (string.IsNullOrWhiteSpace(text))
        {
            return;
        }

        try
        {
            Clipboard.SetText(text);
            StatusMessage = $"Copied {text} to clipboard";
        }
        catch
        {
            // Ignore clipboard lock errors.
        }
    }

    [RelayCommand]
    private async Task RequestDeviceConnectAsync(DeviceInfo? device)
    {
        if (device is null)
        {
            return;
        }

        if (!_connectionManager.ConnectionInfo.State.Equals(ConnectionState.Listening) &&
            !_connectionManager.ConnectionInfo.State.Equals(ConnectionState.Connected))
        {
            await _connectionManager.StartAsync(ConnectionMode.UsbTcp);
        }

        await _discovery.SendConnectRequestAsync(device);
        StatusMessage = $"Sent pairing request to {device.Name} — accept on your phone.";
    }

    private void RefreshLocalAddresses()
    {
        ConnectionPort = _settings.Current.TcpPort;
        CurrentWifiName = DeviceDiscoveryService.GetCurrentWifiSsid();

        var allAdapters = DeviceDiscoveryService.GetActiveAdapters();
        LocalHostAddressesText = string.Join("  •  ", allAdapters.Select(a => $"{a.Address} ({a.Category})"));

        // Strictly show ONLY USB addresses in Wired (USB) mode, and ONLY Wi-Fi addresses in Wireless (Wi-Fi) mode.
        var matching = SelectedMode == ConnectionMode.UsbTcp
            ? allAdapters.Where(a => a.IsUsb).ToList()
            : allAdapters.Where(a => a.IsWiFi).ToList();

        LocalIpChips.Clear();
        foreach (var adapter in matching)
        {
            LocalIpChips.Add(new LocalIpChip(adapter.Category, adapter.Address));
        }

        HasNoMatchingIpChips = LocalIpChips.Count == 0;
        NoMatchingIpMessage = SelectedMode == ConnectionMode.UsbTcp
            ? "No USB tethering detected — enable USB Tethering on your phone"
            : "No Wi-Fi connection detected";
    }

    private void ApplyConnectionInfo(ConnectionInfo info)
    {
        ConnectionState = info.State;
        ConnectionPort = info.Port > 0 ? info.Port : _settings.Current.TcpPort;
        StatusMessage = info.StatusMessage;
        DeviceName = info.ConnectedDevice?.Name ?? "No device connected";
        PairingStatusText = info.PairingStatus.ToString();
        IsConnected = info.State == ConnectionState.Connected;
        IsConnectedOrListening = info.State is ConnectionState.Listening
            or ConnectionState.Connecting
            or ConnectionState.AwaitingConfirmation
            or ConnectionState.Connected;
        MirrorStatusNote = HasVideoFrame
            ? MirrorStatusNote
            : (IsConnected ? "View-only display" : "Connect a phone to open the mirror.");

        if (info.State == ConnectionState.Listening)
        {
            PreviewOverlayTitle = $"Waiting for Phone (Port {info.Port})";
            PreviewOverlaySubtitle = "Open ZeroCast on your phone to connect.";
        }
        else if (info.State == ConnectionState.Connected && !HasVideoFrame)
        {
            PreviewOverlayTitle = "Connected — Starting Screen Mirror";
            PreviewOverlaySubtitle =
                "Preparing your phone's screen for display.";
        }
        else if (info.State == ConnectionState.Disconnected)
        {
            PreviewOverlayTitle = "No Active Video Stream";
            PreviewOverlaySubtitle = "Start the receiver and connect your phone app.";
        }
    }

    private void ApplyStats(PerformanceStats stats)
    {
        FpsText = stats.FpsText;
        ResolutionText = stats.ResolutionText;
        BitrateText = stats.BitrateText;
        ConnectionTypeText = stats.ConnectionTypeText;
        LatencyText = stats.LatencyText;
        DroppedFramesText = stats.DroppedFrames.ToString();
        QualityText = stats.Quality.ToString();
    }

    private static void RunOnUi(Action action)
    {
        if (Application.Current?.Dispatcher is { } dispatcher && !dispatcher.CheckAccess())
        {
            dispatcher.BeginInvoke(action);
        }
        else
        {
            action();
        }
    }
}
