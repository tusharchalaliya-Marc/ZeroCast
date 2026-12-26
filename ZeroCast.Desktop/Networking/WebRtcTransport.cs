using MarcMirror.Desktop.Models;
using MarcMirror.Desktop.Protocol;
using MarcMirror.Desktop.Services;

namespace MarcMirror.Desktop.Networking;

/// <summary>
/// Architectural integration point for the future wireless WebRTC transport.
///
/// NOTE: WebRTC media negotiation (SDP/ICE/DTLS/SRTP) is NOT yet implemented.
/// Starting this transport explicitly reports a NotSupportedException rather
/// than simulating a wireless connection.
/// </summary>
public sealed class WebRtcTransport(LoggingService logger) : ITransport
{
    private readonly LoggingService _logger = logger ?? throw new ArgumentNullException(nameof(logger));

    public string Name => "WebRTC Wireless Transport (Planned)";
    public ConnectionMode Mode => ConnectionMode.WiFi;
    public ConnectionState State { get; private set; } = ConnectionState.Disconnected;
    public bool IsRunning => false;
    public bool IsConnected => false;
    public string ListenEndpoint => string.Empty;
    public string RemoteEndpoint => string.Empty;

#pragma warning disable CS0067 // Events reserved for future WebRTC implementation
    public event EventHandler<TransportStateChangedEventArgs>? StateChanged;
    public event EventHandler<MessageReceivedEventArgs>? MessageReceived;
    public event EventHandler<TransportErrorEventArgs>? ErrorOccurred;
#pragma warning restore CS0067

    public Task StartAsync(int port, bool localNetworkOnly, CancellationToken cancellationToken)
    {
        const string msg =
            "Wireless (Wi-Fi) mode is coming soon. " +
            "Please select Wired (USB) to connect your phone.";

        _logger.Warn(msg);
        State = ConnectionState.Error;
        StateChanged?.Invoke(this, new TransportStateChangedEventArgs(State, msg));
        return Task.FromException(new NotSupportedException(msg));
    }

    public Task SendAsync(ProtocolMessage message, CancellationToken cancellationToken) =>
        Task.FromException(new NotSupportedException("WebRTC transport is not yet implemented."));

    public Task StopAsync()
    {
        State = ConnectionState.Disconnected;
        StateChanged?.Invoke(this, new TransportStateChangedEventArgs(State, "WebRTC transport idle (not yet implemented)"));
        return Task.CompletedTask;
    }

    public ValueTask DisposeAsync() => ValueTask.CompletedTask;
}
