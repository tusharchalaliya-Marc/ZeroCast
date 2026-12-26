namespace MarcMirror.Desktop.Models;

/// <summary>
/// Represents a discovered or connected Android device and its reported capabilities.
/// </summary>
public sealed class DeviceInfo
{
    public string DeviceId { get; init; } = string.Empty;
    public string Name { get; set; } = "Unknown Device";
    public string Manufacturer { get; set; } = string.Empty;
    public string Model { get; set; } = string.Empty;
    public string AndroidVersion { get; set; } = string.Empty;
    public string IpAddress { get; set; } = string.Empty;
    public int Port { get; set; } = 45800;
    public ConnectionMode TransportMode { get; set; } = ConnectionMode.UsbTcp;
    public PairingStatus PairingStatus { get; set; } = PairingStatus.Unpaired;
    public DateTimeOffset LastSeen { get; set; } = DateTimeOffset.UtcNow;

    /// <summary>
    /// Whether the device has actively sent a capability report.
    /// Until true, display settings are treated as user preferences only.
    /// </summary>
    public bool HasReportedCapabilities { get; set; }

    public int NativeWidth { get; set; }
    public int NativeHeight { get; set; }
    public List<VideoCodec> SupportedCodecs { get; set; } = [];
    public List<int> SupportedFrameRates { get; set; } = [];
    public List<ResolutionPreset> SupportedResolutions { get; set; } = [];
    public int MaxBitrateMbps { get; set; }
    public string CapabilitiesSummary => HasReportedCapabilities
        ? $"{NativeWidth}x{NativeHeight} | Codecs: {string.Join(", ", SupportedCodecs)} | Max {MaxBitrateMbps} Mbps"
        : "Not reported (connect Android app to negotiate capabilities)";
}
