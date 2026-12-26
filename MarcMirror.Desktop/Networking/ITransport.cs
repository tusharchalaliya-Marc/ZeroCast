using MarcMirror.Desktop.Models;
using MarcMirror.Desktop.Protocol;

namespace MarcMirror.Desktop.Networking;

/// <summary>
/// Event arguments for connection state changes emitted by any transport.
/// </summary>
public sealed class TransportStateChangedEventArgs(
    ConnectionState state,
    string message,
    string? remoteEndpoint = null) : EventArgs
{
    public ConnectionState State { get; } = state;
    public string Message { get; } = message;
    public string? RemoteEndpoint { get; } = remoteEndpoint;
}

/// <summary>
/// Event arguments for a fully framed protocol message received by a transport.
/// </summary>
public sealed class MessageReceivedEventArgs(
    ProtocolMessage message,
    string remoteEndpoint) : EventArgs
{
    public ProtocolMessage Message { get; } = message;
    public string RemoteEndpoint { get; } = remoteEndpoint;
}

/// <summary>
/// Event arguments for transport-level errors.
/// </summary>
public sealed class TransportErrorEventArgs(
    string message,
    Exception? exception = null) : EventArgs
{
    public string Message { get; } = message;
    public Exception? Exception { get; } = exception;
}

/// <summary>
/// Abstraction for a mirroring transport (TCP wired, future WebRTC wireless, etc.).
/// Keeps protocol handling and UI layers decoupled from the underlying socket/media engine.
/// </summary>
public interface ITransport : IAsyncDisposable
{
    string Name { get; }
    ConnectionMode Mode { get; }
    ConnectionState State { get; }
    bool IsRunning { get; }
    bool IsConnected { get; }
    string ListenEndpoint { get; }
    string RemoteEndpoint { get; }

    event EventHandler<TransportStateChangedEventArgs>? StateChanged;
    event EventHandler<MessageReceivedEventArgs>? MessageReceived;
    event EventHandler<TransportErrorEventArgs>? ErrorOccurred;

    /// <summary>
    /// Starts receiving incoming connections on the configured port/interface.
    /// </summary>
    Task StartAsync(int port, bool localNetworkOnly, CancellationToken cancellationToken);

    /// <summary>
    /// Sends a complete framed protocol message to the currently connected peer.
    /// </summary>
    Task SendAsync(ProtocolMessage message, CancellationToken cancellationToken);

    /// <summary>
    /// Disconnects the current peer while keeping the transport cleanly stopped.
    /// </summary>
    Task StopAsync();
}
