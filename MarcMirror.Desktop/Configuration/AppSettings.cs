using MarcMirror.Desktop.Models;

namespace MarcMirror.Desktop.Configuration;

/// <summary>
/// Root schema persisted to %LOCALAPPDATA%\MarcMirror\settings.json.
/// </summary>
public sealed class AppSettings
{
    public int SchemaVersion { get; set; } = 1;

    // Display preferences
    public ResolutionPreset PreferredResolution { get; set; } = ResolutionPreset.P1080;
    public int PreferredFps { get; set; } = 60;
    public VideoCodec PreferredCodec { get; set; } = VideoCodec.H264;
    public int PreferredBitrateMbps { get; set; } = 10;

    // Connection preferences
    public ConnectionMode LastConnectionMode { get; set; } = ConnectionMode.UsbTcp;
    public bool RememberLastConnectionMode { get; set; } = true;
    public bool AutoDeviceDiscovery { get; set; } = true;
    public bool LocalNetworkOnly { get; set; } = true;
    public bool RequireConnectionConfirmation { get; set; } = true;
    public string ManualIpAddress { get; set; } = string.Empty;
    public int TcpPort { get; set; } = ConnectionInfo.DefaultTcpPort;
    public int ConnectionTimeoutSeconds { get; set; } = 10;
    public bool AutoReconnect { get; set; } = true;
    public int MaxReconnectAttempts { get; set; } = 3;

    // Application preferences
    public bool StartMinimized { get; set; }
    public bool SaveDisplayPreferences { get; set; } = true;
    public string Theme { get; set; } = "DarkCharcoal";

    // Window & navigation persistence
    public double WindowWidth { get; set; } = 1360;
    public double WindowHeight { get; set; } = 820;
    public bool WindowMaximized { get; set; }
    public NavigationPage LastSelectedPage { get; set; } = NavigationPage.Dashboard;

    public VideoSettings ToVideoSettings() => new VideoSettings
    {
        PreferredResolution = PreferredResolution,
        PreferredFps = PreferredFps,
        PreferredCodec = PreferredCodec,
        PreferredBitrateMbps = PreferredBitrateMbps
    }.Validate();

    public void ApplyVideoSettings(VideoSettings video)
    {
        var valid = video.Validate();
        PreferredResolution = valid.PreferredResolution;
        PreferredFps = valid.PreferredFps;
        PreferredCodec = valid.PreferredCodec;
        PreferredBitrateMbps = valid.PreferredBitrateMbps;
    }

    public AppSettings Sanitize()
    {
        var video = ToVideoSettings();
        ApplyVideoSettings(video);

        TcpPort = TcpPort is >= 1024 and <= 65535 ? TcpPort : ConnectionInfo.DefaultTcpPort;
        ConnectionTimeoutSeconds = Math.Clamp(ConnectionTimeoutSeconds, 3, 60);
        MaxReconnectAttempts = Math.Clamp(MaxReconnectAttempts, 0, 10);
        WindowWidth = double.IsFinite(WindowWidth) ? Math.Clamp(WindowWidth, 960, 4096) : 1360;
        WindowHeight = double.IsFinite(WindowHeight) ? Math.Clamp(WindowHeight, 620, 2560) : 820;
        LastConnectionMode = Enum.IsDefined(LastConnectionMode) ? LastConnectionMode : ConnectionMode.UsbTcp;
        LastSelectedPage = Enum.IsDefined(LastSelectedPage) ? LastSelectedPage : NavigationPage.Dashboard;
        Theme = string.IsNullOrWhiteSpace(Theme) ? "DarkCharcoal" : Theme;
        ManualIpAddress ??= string.Empty;

        return this;
    }
}
