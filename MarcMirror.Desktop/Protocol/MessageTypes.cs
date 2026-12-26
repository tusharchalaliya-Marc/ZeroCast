namespace MarcMirror.Desktop.Protocol;

/// <summary>
/// Wire-level message types for the MARC MIRROR framed binary protocol (v1).
/// Values are intentionally spaced by category for future expansion.
/// </summary>
public enum MessageType : byte
{
    // Connection & Session Lifecycle (0x01 - 0x0F)
    HandshakeRequest = 0x01,
    HandshakeResponse = 0x02,
    Ping = 0x03,
    Pong = 0x04,
    Disconnect = 0x05,
    Error = 0x06,

    // Capability & Configuration (0x10 - 0x1F)
    DeviceCapabilities = 0x10,
    ConfigureStream = 0x11,
    ConfigureStreamAck = 0x12,
    RequestKeyFrame = 0x13,

    // Media Stream (0x20 - 0x2F)
    VideoConfig = 0x20,   // SPS/PPS (H.264) or VPS/SPS/PPS (H.265)
    VideoFrame = 0x21,    // Encoded access unit / NAL packet
    AudioConfig = 0x22,   // UTF-8 JSON: {"codec":"pcm","sampleRate":48000,"channels":2,"bitsPerSample":16}
    AudioFrame = 0x23,    // Raw little-endian interleaved 16-bit signed PCM bytes (pcm_s16le, ~10ms chunks)

    // Telemetry (0x30 - 0x3F)
    StatsReport = 0x30
}

/// <summary>
/// Bit flags stored in the 4-byte flags field of every protocol frame header.
/// </summary>
[Flags]
public enum FrameFlags : uint
{
    None = 0,
    KeyFrame = 1 << 0,
    CodecConfig = 1 << 1,
    EndOfStream = 1 << 2
}
