using System.Collections.ObjectModel;
using System.Windows;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MarcMirror.Desktop.Models;
using MarcMirror.Desktop.Services;

namespace MarcMirror.Desktop.ViewModels;

/// <summary>
/// ViewModel for the Connection settings and local network diagnostics page.
/// </summary>
public sealed partial class ConnectionViewModel : ObservableObject
{
    private readonly SettingsService _settings;
    private readonly ConnectionManager _connectionManager;
    private readonly DeviceDiscoveryService _discovery;
    private readonly LoggingService _logger;

    [ObservableProperty]
    private ConnectionMode _preferredMode;

    [ObservableProperty]
    private bool _autoDeviceDiscovery;

    [ObservableProperty]
    private bool _localNetworkOnly;

    [ObservableProperty]
    private bool _requireConfirmation;

    [ObservableProperty]
    private string _manualIpAddress = string.Empty;

    [ObservableProperty]
    private string _manualIpValidationMessage = string.Empty;

    [ObservableProperty]
    private int _tcpPort;

    [ObservableProperty]
    private int _connectionTimeoutSeconds;

    [ObservableProperty]
    private bool _autoReconnect;

    [ObservableProperty]
    private int _maxReconnectAttempts;

    [ObservableProperty]
    private string _saveFeedback = string.Empty;

    [ObservableProperty]
    private string _listenStatus = "Receiver stopped";

    public ObservableCollection<string> LocalInterfaces { get; } = [];
    public ObservableCollection<DeviceInfo> DiscoveredDevices { get; } = [];

    public ConnectionViewModel(
        SettingsService settings,
        ConnectionManager connectionManager,
        DeviceDiscoveryService discovery,
        LoggingService logger)
    {
        _settings = settings;
        _connectionManager = connectionManager;
        _discovery = discovery;
        _logger = logger;

        LoadFromSettings();

        _connectionManager.ConnectionChanged += (_, info) =>
        {
            RunOnUi(() => ListenStatus = info.StatusMessage);
        };
    }

    public bool IsUsbMode
    {
        get => PreferredMode == ConnectionMode.UsbTcp;
        set { if (value) PreferredMode = ConnectionMode.UsbTcp; }
    }

    public bool IsWifiMode
    {
        get => PreferredMode == ConnectionMode.WiFi;
        set { if (value) PreferredMode = ConnectionMode.WiFi; }
    }

    partial void OnPreferredModeChanged(ConnectionMode value)
    {
        OnPropertyChanged(nameof(IsUsbMode));
        OnPropertyChanged(nameof(IsWifiMode));
    }

    private void LoadFromSettings()
    {
        var s = _settings.Current;
        PreferredMode = s.LastConnectionMode;
        AutoDeviceDiscovery = s.AutoDeviceDiscovery;
        LocalNetworkOnly = s.LocalNetworkOnly;
        RequireConfirmation = s.RequireConnectionConfirmation;
        ManualIpAddress = s.ManualIpAddress;
        TcpPort = s.TcpPort;
        ConnectionTimeoutSeconds = s.ConnectionTimeoutSeconds;
        AutoReconnect = s.AutoReconnect;
        MaxReconnectAttempts = s.MaxReconnectAttempts;

        RefreshInterfaces();
    }

    [RelayCommand]
    private void RefreshInterfaces()
    {
        LocalInterfaces.Clear();
        foreach (var addr in DeviceDiscoveryService.GetLocalHostAddresses())
        {
            LocalInterfaces.Add(addr);
        }
    }

    [RelayCommand]
    private void SaveSettings()
    {
        if (!string.IsNullOrWhiteSpace(ManualIpAddress) &&
            !DeviceDiscoveryService.ValidateManualIpAddress(ManualIpAddress, out _))
        {
            ManualIpValidationMessage = "Invalid IP address format.";
            return;
        }

        ManualIpValidationMessage = string.Empty;

        var s = _settings.Current;
        s.LastConnectionMode = PreferredMode;
        s.AutoDeviceDiscovery = AutoDeviceDiscovery;
        s.LocalNetworkOnly = LocalNetworkOnly;
        s.RequireConnectionConfirmation = RequireConfirmation;
        s.ManualIpAddress = ManualIpAddress.Trim();
        s.TcpPort = TcpPort;
        s.ConnectionTimeoutSeconds = ConnectionTimeoutSeconds;
        s.AutoReconnect = AutoReconnect;
        s.MaxReconnectAttempts = MaxReconnectAttempts;
        _settings.Save(s);

        TcpPort = _settings.Current.TcpPort;
        ConnectionTimeoutSeconds = _settings.Current.ConnectionTimeoutSeconds;
        SaveFeedback = $"Saved to settings.json ({DateTime.Now:HH:mm:ss})";
        _logger.Info("Connection settings saved.");
    }

    [RelayCommand]
    private async Task StartReceiverAsync()
    {
        SaveSettings();
        try
        {
            await _connectionManager.StartAsync(PreferredMode, TcpPort);
        }
        catch (Exception ex)
        {
            ListenStatus = ex.Message;
        }
    }

    [RelayCommand]
    private async Task StopReceiverAsync() => await _connectionManager.DisconnectAsync();

    [RelayCommand]
    private async Task ScanDevicesAsync()
    {
        DiscoveredDevices.Clear();
        var list = await _discovery.ScanAsync(CancellationToken.None);
        foreach (var d in list)
        {
            DiscoveredDevices.Add(d);
        }
    }

    private static void RunOnUi(Action action)
    {
        if (Application.Current?.Dispatcher is { } d && !d.CheckAccess())
        {
            d.BeginInvoke(action);
        }
        else
        {
            action();
        }
    }
}
