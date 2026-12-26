using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MarcMirror.Desktop.Models;
using MarcMirror.Desktop.Services;

namespace MarcMirror.Desktop.ViewModels;

/// <summary>
/// ViewModel for Display Settings and Application Settings.
/// Explicitly separates user preferences from device-negotiated capabilities.
/// </summary>
public sealed partial class SettingsViewModel : ObservableObject
{
    private readonly SettingsService _settings;
    private readonly ConnectionManager _connectionManager;
    private readonly LoggingService _logger;

    [ObservableProperty]
    private ResolutionPreset _preferredResolution;

    [ObservableProperty]
    private int _preferredFps;

    [ObservableProperty]
    private VideoCodec _preferredCodec;

    [ObservableProperty]
    private int _preferredBitrateMbps;

    [ObservableProperty]
    private string _capabilityStatusBanner =
        "Preference only — not yet negotiated with an Android device.";

    [ObservableProperty]
    private bool _isNegotiatedWithDevice;

    [ObservableProperty]
    private bool _startMinimized;

    [ObservableProperty]
    private bool _rememberLastConnectionMode;

    [ObservableProperty]
    private bool _saveDisplayPreferences;

    [ObservableProperty]
    private string _selectedTheme = "DarkCharcoal";

    [ObservableProperty]
    private string _saveFeedback = string.Empty;

    public IReadOnlyList<ResolutionPreset> ResolutionOptions { get; } =
        [ResolutionPreset.Native, ResolutionPreset.P720, ResolutionPreset.P1080, ResolutionPreset.P1440, ResolutionPreset.P2160];

    public IReadOnlyList<int> FpsOptions { get; } = [30, 60, 90, 120];
    public IReadOnlyList<VideoCodec> CodecOptions { get; } = [VideoCodec.H264, VideoCodec.H265];
    public IReadOnlyList<string> ThemeOptions { get; } = ["DarkCharcoal"];

    public string SettingsFilePath => _settings.SettingsFilePath;
    public string LogDirectoryPath => _logger.LogDirectory;

    public SettingsViewModel(
        SettingsService settings,
        ConnectionManager connectionManager,
        LoggingService logger)
    {
        _settings = settings;
        _connectionManager = connectionManager;
        _logger = logger;

        var s = _settings.Current;
        PreferredResolution = s.PreferredResolution;
        PreferredFps = s.PreferredFps;
        PreferredCodec = s.PreferredCodec;
        PreferredBitrateMbps = s.PreferredBitrateMbps;
        StartMinimized = s.StartMinimized;
        RememberLastConnectionMode = s.RememberLastConnectionMode;
        SaveDisplayPreferences = s.SaveDisplayPreferences;
        SelectedTheme = s.Theme;

        _connectionManager.CapabilitiesReported += (_, device) =>
        {
            CapabilityStatusBanner = $"Device reported capabilities: {device.CapabilitiesSummary}";
        };

        _connectionManager.StreamConfigAcknowledged += (_, ack) =>
        {
            IsNegotiatedWithDevice = ack.Applied;
            CapabilityStatusBanner = _connectionManager.CurrentVideoPreferences.NegotiationStatusText;
        };
    }

    [RelayCommand]
    private async Task ApplyAndSaveAsync()
    {
        var video = new VideoSettings
        {
            PreferredResolution = PreferredResolution,
            PreferredFps = PreferredFps,
            PreferredCodec = PreferredCodec,
            PreferredBitrateMbps = PreferredBitrateMbps
        }.Validate();

        var s = _settings.Current;
        if (SaveDisplayPreferences)
        {
            s.ApplyVideoSettings(video);
        }

        s.StartMinimized = StartMinimized;
        s.RememberLastConnectionMode = RememberLastConnectionMode;
        s.SaveDisplayPreferences = SaveDisplayPreferences;
        s.Theme = SelectedTheme;
        _settings.Save(s);

        await _connectionManager.RequestStreamConfigurationAsync(video);
        IsNegotiatedWithDevice = _connectionManager.CurrentVideoPreferences.IsNegotiatedWithDevice;
        CapabilityStatusBanner = _connectionManager.CurrentVideoPreferences.NegotiationStatusText;
        SaveFeedback = $"Preferences saved ({DateTime.Now:HH:mm:ss})";
        _logger.Info($"Display preferences updated: {video.PreferredResolution}, {video.PreferredFps} FPS, {video.PreferredCodec}, {video.PreferredBitrateMbps} Mbps.");
    }

    [RelayCommand]
    private void ResetDefaults()
    {
        PreferredResolution = ResolutionPreset.Native;
        PreferredFps = 60;
        PreferredCodec = VideoCodec.H264;
        PreferredBitrateMbps = 16;
        SaveFeedback = "Reset to defaults (click Save Preferences to persist).";
    }
}
