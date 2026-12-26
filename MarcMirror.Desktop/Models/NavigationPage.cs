namespace MarcMirror.Desktop.Models;

/// <summary>
/// Sidebar navigation destinations inside the main window.
/// </summary>
public enum NavigationPage
{
    Dashboard,
    Connection,
    DisplaySettings,
    Performance,
    About
}

/// <summary>
/// Supported transport modes for receiving an Android screen stream.
/// </summary>
public enum ConnectionMode
{
    UsbTcp,
    WiFi
}

/// <summary>
/// Lifecycle state of a mirroring connection.
/// </summary>
public enum ConnectionState
{
    Disconnected,
    Listening,
    Connecting,
    AwaitingConfirmation,
    Connected,
    Reconnecting,
    Error
}

/// <summary>
/// Pairing/trust verification state for a remote Android device.
/// </summary>
public enum PairingStatus
{
    Unpaired,
    PendingConfirmation,
    Trusted,
    Rejected
}

/// <summary>
/// Video codec options supported by the protocol specification.
/// </summary>
public enum VideoCodec
{
    H264,
    H265
}

/// <summary>
/// Target resolution presets offered in display settings.
/// </summary>
public enum ResolutionPreset
{
    Native,
    P720,
    P1080,
    P1440,
    P2160
}

/// <summary>
/// Video preview scaling modes.
/// </summary>
public enum PreviewScaleMode
{
    FitToWindow,
    Fullscreen
}

/// <summary>
/// Qualitative link quality derived strictly from real received telemetry.
/// </summary>
public enum ConnectionQuality
{
    Unknown,
    Excellent,
    Good,
    Fair,
    Poor
}
