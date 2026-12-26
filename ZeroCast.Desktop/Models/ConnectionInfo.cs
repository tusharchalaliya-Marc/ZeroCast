namespace MarcMirror.Desktop.Models;

/// <summary>
/// Runtime connection metadata exposed to the UI and services.
/// </summary>
public sealed class ConnectionInfo
{
    public const int DefaultTcpPort = 45800;

    public ConnectionState State { get; set; } = ConnectionState.Disconnected;
    public ConnectionMode Mode { get; set; } = ConnectionMode.UsbTcp;
    public PairingStatus PairingStatus { get; set; } = PairingStatus.Unpaired;
    public string RemoteEndpoint { get; set; } = string.Empty;
    public string ListenEndpoint { get; set; } = string.Empty;
    public int Port { get; set; } = DefaultTcpPort;
    public uint SessionId { get; set; }
    public DeviceInfo? ConnectedDevice { get; set; }
    public string StatusMessage { get; set; } = "Disconnected";
    public DateTimeOffset? ConnectedSince { get; set; }
    public bool IsLocalNetworkOnly { get; set; } = true;
}
