namespace MarcMirror.Desktop.Models;

/// <summary>
/// Configurable video preferences requested by the desktop client.
/// These are NOT marked as applied until a connected Android device reports
/// its capabilities and acknowledges the configuration.
/// </summary>
public sealed class VideoSettings
{
    public const int MinBitrateMbps = 2;
    public const int MaxBitrateMbps = 50;

    public ResolutionPreset PreferredResolution { get; set; } = ResolutionPreset.P1080;
    public int PreferredFps { get; set; } = 60;
    public VideoCodec PreferredCodec { get; set; } = VideoCodec.H264;
    public int PreferredBitrateMbps { get; set; } = 10;

    /// <summary>
    /// Runtime negotiation state — never persisted as true to disk.
    /// </summary>
    public bool IsNegotiatedWithDevice { get; set; }

    public string NegotiationStatusText { get; set; } =
        "Preference saved — awaiting Android capability report";

    /// <summary>
    /// Validates and clamps settings to safe, documented bounds.
    /// </summary>
    public VideoSettings Validate()
    {
        var allowedFps = new[] { 30, 60, 90, 120 };
        var fps = allowedFps.Contains(PreferredFps) ? PreferredFps : 60;
        var bitrate = Math.Clamp(PreferredBitrateMbps, MinBitrateMbps, MaxBitrateMbps);
        var resolution = Enum.IsDefined(PreferredResolution)
            ? PreferredResolution
            : ResolutionPreset.Native;
        var codec = Enum.IsDefined(PreferredCodec) ? PreferredCodec : VideoCodec.H264;

        return new VideoSettings
        {
            PreferredResolution = resolution,
            PreferredFps = fps,
            PreferredCodec = codec,
            PreferredBitrateMbps = bitrate,
            IsNegotiatedWithDevice = false,
            NegotiationStatusText = "Preference saved — awaiting Android capability report"
        };
    }

    public static string FormatResolution(ResolutionPreset preset) => preset switch
    {
        ResolutionPreset.Native => "Native",
        ResolutionPreset.P720 => "720p (1280×720)",
        ResolutionPreset.P1080 => "1080p (1920×1080)",
        ResolutionPreset.P1440 => "1440p (2560×1440)",
        ResolutionPreset.P2160 => "2160p (3840×2160)",
        _ => "Native"
    };

    public static (int Width, int Height) GetResolutionDimensions(ResolutionPreset preset) => preset switch
    {
        ResolutionPreset.P720 => (1280, 720),
        ResolutionPreset.P1080 => (1920, 1080),
        ResolutionPreset.P1440 => (2560, 1440),
        ResolutionPreset.P2160 => (3840, 2160),
        _ => (0, 0)
    };
}
