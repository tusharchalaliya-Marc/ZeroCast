namespace MarcMirror.Desktop.Models;

/// <summary>
/// Real-time telemetry snapshot. Values remain null / "--" when no active
/// video stream is being decoded so that fake statistics are never displayed.
/// </summary>
public sealed class PerformanceStats
{
    public bool HasActiveStream { get; set; }
    public double? CurrentFps { get; set; }
    public int? Width { get; set; }
    public int? Height { get; set; }
    public double? BitrateMbps { get; set; }
    public ConnectionMode? ActiveConnectionMode { get; set; }
    public double? LatencyMs { get; set; }
    public long DroppedFrames { get; set; }
    public long TotalFramesReceived { get; set; }
    public long TotalBytesReceived { get; set; }
    public ConnectionQuality Quality { get; set; } = ConnectionQuality.Unknown;
    public DateTimeOffset Timestamp { get; set; } = DateTimeOffset.UtcNow;

    public string ResolutionText => (Width is > 0 && Height is > 0)
        ? $"{Width} × {Height}"
        : "—";

    public string FpsText => CurrentFps.HasValue ? $"{CurrentFps.Value:F1} FPS" : "—";
    public string BitrateText => BitrateMbps.HasValue ? $"{BitrateMbps.Value:F2} Mbps" : "—";
    public string LatencyText => LatencyMs.HasValue ? $"{LatencyMs.Value:F1} ms" : "—";
    public string ConnectionTypeText => ActiveConnectionMode switch
    {
        ConnectionMode.UsbTcp => "Wired (USB)",
        ConnectionMode.WiFi => "Wireless (Wi-Fi)",
        _ => "Not connected"
    };

    public static PerformanceStats Empty => new()
    {
        HasActiveStream = false,
        Quality = ConnectionQuality.Unknown
    };
}
