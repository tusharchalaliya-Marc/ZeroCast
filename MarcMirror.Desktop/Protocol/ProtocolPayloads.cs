using MarcMirror.Desktop.Models;

namespace MarcMirror.Desktop.Protocol;

/// <summary>
/// Sent by the Android client upon connecting to identify itself and initiate pairing.
/// </summary>
public sealed class HandshakeRequestPayload
{
    public string DeviceId { get; set; } = string.Empty;
    public string DeviceName { get; set; } = string.Empty;
    public string Manufacturer { get; set; } = string.Empty;
    public string Model { get; set; } = string.Empty;
    public string AndroidVersion { get; set; } = string.Empty;
    public string AppVersion { get; set; } = string.Empty;
    public string TransportMode { get; set; } = "usb_tcp";
    public bool SupportsAudio { get; set; }
}

/// <summary>
/// Sent by the Windows host in response to a handshake request.
/// </summary>
public sealed class HandshakeResponsePayload
{
    public bool Accepted { get; set; }
    public uint SessionId { get; set; }
    public string HostName { get; set; } = Environment.MachineName;
    public string HostVersion { get; set; } = "1.0.0";
    public string Reason { get; set; } = string.Empty;
    public bool ViewOnly { get; set; } = true;
    public bool SupportsAudio { get; set; }
}

/// <summary>
/// Sent by the Android client before streaming raw PCM audio chunks.
/// </summary>
public sealed class AudioConfigPayload
{
    public string Codec { get; set; } = "pcm";
    public int SampleRate { get; set; } = 48000;
    public int Channels { get; set; } = 2;
    public int BitsPerSample { get; set; } = 16;
}

/// <summary>
/// Sent by the Android client to advertise its actual MediaCodec / display capabilities.
/// </summary>
public sealed class DeviceCapabilitiesPayload
{
    public int NativeWidth { get; set; }
    public int NativeHeight { get; set; }
    public List<VideoCodec> SupportedCodecs { get; set; } = [];
    public List<int> SupportedFrameRates { get; set; } = [];
    public List<ResolutionPreset> SupportedResolutions { get; set; } = [];
    public int MaxBitrateMbps { get; set; }
}

/// <summary>
/// Sent by the Windows host to request a stream configuration from Android.
/// </summary>
public sealed class ConfigureStreamPayload
{
    public ResolutionPreset Resolution { get; set; } = ResolutionPreset.Native;
    public int Fps { get; set; } = 60;
    public VideoCodec Codec { get; set; } = VideoCodec.H264;
    public int BitrateMbps { get; set; } = 16;
}

/// <summary>
/// Sent by Android confirming the actual negotiated encoder parameters.
/// </summary>
public sealed class ConfigureStreamAckPayload
{
    public bool Applied { get; set; }
    public int AppliedWidth { get; set; }
    public int AppliedHeight { get; set; }
    public int AppliedFps { get; set; }
    public VideoCodec AppliedCodec { get; set; }
    public int AppliedBitrateMbps { get; set; }
    public string Message { get; set; } = string.Empty;
}

/// <summary>
/// Optional sender-side telemetry report sent periodically by Android.
/// </summary>
public sealed class StatsReportPayload
{
    public double EncoderFps { get; set; }
    public double BitrateMbps { get; set; }
    public long DroppedFrames { get; set; }
    public long TimestampUnixMs { get; set; }
}

/// <summary>
/// Generic error message payload.
/// </summary>
public sealed class ErrorPayload
{
    public string Code { get; set; } = string.Empty;
    public string Message { get; set; } = string.Empty;
}

/// <summary>
/// Graceful disconnect notification payload.
/// </summary>
public sealed class DisconnectPayload
{
    public string Reason { get; set; } = "User disconnected";
}
