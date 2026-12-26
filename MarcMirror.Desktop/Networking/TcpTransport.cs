using System.IO;
using System.Net;
using System.Net.Sockets;
using MarcMirror.Desktop.Models;
using MarcMirror.Desktop.Protocol;
using MarcMirror.Desktop.Services;

namespace MarcMirror.Desktop.Networking;

/// <summary>
/// Asynchronous TCP receiver implementing the MARC MIRROR framed binary protocol.
/// Designed for wired USB tethering / local LAN connections without requiring ADB.
/// Only one active mirroring session is accepted at a time; concurrent attempts
/// are cleanly rejected to prevent session hijacking.
/// </summary>
public sealed class TcpTransport(LoggingService logger) : ITransport
{
    private readonly LoggingService _logger = logger ?? throw new ArgumentNullException(nameof(logger));
    private readonly SemaphoreSlim _sendLock = new(1, 1);
    private readonly object _stateLock = new();

    private TcpListener? _listener;
    private TcpClient? _activeClient;
    private NetworkStream? _activeStream;
    private CancellationTokenSource? _sessionCts;
    private Task? _acceptLoopTask;
    private int _isDisposed;

    public string Name => "TCP Framed Transport";
    public ConnectionMode Mode => ConnectionMode.UsbTcp;
    public ConnectionState State { get; private set; } = ConnectionState.Disconnected;
    public bool IsRunning => _listener is not null;
    public bool IsConnected => _activeClient?.Connected == true;
    public string ListenEndpoint { get; private set; } = string.Empty;
    public string RemoteEndpoint { get; private set; } = string.Empty;

    public event EventHandler<TransportStateChangedEventArgs>? StateChanged;
    public event EventHandler<MessageReceivedEventArgs>? MessageReceived;
    public event EventHandler<TransportErrorEventArgs>? ErrorOccurred;

    /// <summary>
    /// Starts the TCP listener on the specified port.
    /// </summary>
    public Task StartAsync(int port, bool localNetworkOnly, CancellationToken cancellationToken)
    {
        ObjectDisposedException.ThrowIf(_isDisposed != 0, this);

        if (port is < 1024 or > 65535)
        {
            throw new ArgumentOutOfRangeException(nameof(port), port, "Port must be between 1024 and 65535.");
        }

        if (_listener is not null)
        {
            _logger.Warn("TCP transport is already running.");
            return Task.CompletedTask;
        }

        // Bind to loopback when localNetworkOnly is requested and no LAN interface is desired,
        // or IPAddress.Any with strict private-subnet validation per incoming client.
        // Defaulting to IPAddress.Any allows USB-tethered/LAN phones on private subnets
        // while rejecting public/non-private remote IPs inside AcceptLoopAsync.
        var bindAddress = localNetworkOnly ? IPAddress.Any : IPAddress.Any;
        _listener = new TcpListener(bindAddress, port);
        _listener.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
        _listener.Start(backlog: 4);

        ListenEndpoint = $"{bindAddress}:{port}";
        _sessionCts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);

        SetState(ConnectionState.Listening, $"Waiting for phone on port {port}");
        _logger.Info($"TCP receiver started on {ListenEndpoint} (LocalNetworkOnly={localNetworkOnly}).");

        _acceptLoopTask = Task.Run(
            () => AcceptLoopAsync(localNetworkOnly, _sessionCts.Token),
            _sessionCts.Token);

        return Task.CompletedTask;
    }

    public async Task SendAsync(ProtocolMessage message, CancellationToken cancellationToken)
    {
        ArgumentNullException.ThrowIfNull(message);

        NetworkStream? stream;
        lock (_stateLock)
        {
            stream = _activeStream;
        }

        if (stream is null)
        {
            throw new InvalidOperationException("Cannot send message: no active TCP client is connected.");
        }

        await _sendLock.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            await ProtocolSerializer.WriteMessageAsync(stream, message, cancellationToken)
                .ConfigureAwait(false);
        }
        finally
        {
            _sendLock.Release();
        }
    }

    public async Task StopAsync()
    {
        CancellationTokenSource? cts;
        TcpListener? listener;
        Task? acceptTask;

        lock (_stateLock)
        {
            cts = _sessionCts;
            _sessionCts = null;
            listener = _listener;
            _listener = null;
            acceptTask = _acceptLoopTask;
            _acceptLoopTask = null;
        }

        if (cts is not null)
        {
            await cts.CancelAsync().ConfigureAwait(false);
        }

        try
        {
            listener?.Stop();
        }
        catch (Exception ex)
        {
            _logger.Warn($"Error while stopping TCP listener: {ex.Message}");
        }

        await CloseActiveClientAsync("Transport stopped").ConfigureAwait(false);

        if (acceptTask is not null)
        {
            try
            {
                await acceptTask.ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                // Expected on shutdown.
            }
            catch (Exception ex)
            {
                _logger.Warn($"TCP accept loop exited with exception: {ex.Message}");
            }
        }

        cts?.Dispose();
        ListenEndpoint = string.Empty;
        RemoteEndpoint = string.Empty;
        SetState(ConnectionState.Disconnected, "Disconnected");
        _logger.Info("TCP receiver stopped.");
    }

    private async Task AcceptLoopAsync(bool localNetworkOnly, CancellationToken cancellationToken)
    {
        while (!cancellationToken.IsCancellationRequested)
        {
            TcpClient incomingClient;
            try
            {
                var listener = _listener;
                if (listener is null)
                {
                    break;
                }

                incomingClient = await listener.AcceptTcpClientAsync(cancellationToken)
                    .ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (ObjectDisposedException)
            {
                break;
            }
            catch (SocketException ex)
            {
                if (cancellationToken.IsCancellationRequested)
                {
                    break;
                }

                _logger.Error($"Socket error accepting TCP connection: {ex.Message}");
                ErrorOccurred?.Invoke(this, new TransportErrorEventArgs("TCP accept error", ex));
                await Task.Delay(250, cancellationToken).ConfigureAwait(false);
                continue;
            }

            var remoteIpEndPoint = incomingClient.Client.RemoteEndPoint as IPEndPoint;
            var remoteText = remoteIpEndPoint?.ToString() ?? "unknown";

            // Security: enforce private/loopback subnet only when localNetworkOnly is enabled.
            if (localNetworkOnly && remoteIpEndPoint is not null && !IsPrivateOrLoopback(remoteIpEndPoint.Address))
            {
                _logger.Warn($"Rejected non-local TCP connection from {remoteText}.");
                SafeDisposeClient(incomingClient);
                continue;
            }

            // Safely reject concurrent connection attempts when a client is already active.
            if (_activeClient is not null)
            {
                _logger.Warn($"Rejected concurrent TCP connection from {remoteText}; session already active.");
                SafeDisposeClient(incomingClient);
                continue;
            }

            try
            {
                incomingClient.NoDelay = true;
                incomingClient.ReceiveBufferSize = 2 * 1024 * 1024;
                incomingClient.SendBufferSize = 256 * 1024;
            }
            catch (Exception ex)
            {
                _logger.Warn($"Could not tune TCP socket options for {remoteText}: {ex.Message}");
            }

            lock (_stateLock)
            {
                _activeClient = incomingClient;
                _activeStream = incomingClient.GetStream();
                RemoteEndpoint = remoteText;
            }

            _logger.Info($"Accepted TCP connection from {remoteText}.");
            SetState(ConnectionState.AwaitingConfirmation, $"Incoming connection from {remoteText}", remoteText);

            await ReceiveLoopAsync(incomingClient, remoteText, cancellationToken).ConfigureAwait(false);

            // After the client disconnects, return to Listening if still running.
            if (!cancellationToken.IsCancellationRequested && _listener is not null)
            {
                SetState(ConnectionState.Listening, $"Listening on {ListenEndpoint}");
            }
        }
    }

    private async Task ReceiveLoopAsync(TcpClient client, string remoteText, CancellationToken cancellationToken)
    {
        try
        {
            var stream = client.GetStream();
            while (!cancellationToken.IsCancellationRequested)
            {
                var message = await ProtocolSerializer.ReadMessageAsync(stream, cancellationToken)
                    .ConfigureAwait(false);

                if (message is null)
                {
                    _logger.Info($"TCP client {remoteText} disconnected cleanly.");
                    break;
                }

                MessageReceived?.Invoke(this, new MessageReceivedEventArgs(message, remoteText));
            }
        }
        catch (OperationCanceledException)
        {
            // Normal cancellation.
        }
        catch (ProtocolException ex)
        {
            _logger.Error($"Protocol violation from {remoteText}: {ex.Message}");
            ErrorOccurred?.Invoke(this, new TransportErrorEventArgs($"Protocol error: {ex.Message}", ex));
        }
        catch (Exception ex) when (ex is IOException or SocketException)
        {
            _logger.Warn($"Network error with TCP client {remoteText}: {ex.Message}");
            ErrorOccurred?.Invoke(this, new TransportErrorEventArgs($"Network error: {ex.Message}", ex));
        }
        catch (Exception ex)
        {
            _logger.Error($"Unexpected error in TCP receive loop ({remoteText}): {ex.Message}");
            ErrorOccurred?.Invoke(this, new TransportErrorEventArgs($"Unexpected error: {ex.Message}", ex));
        }
        finally
        {
            await CloseActiveClientAsync($"Client {remoteText} closed").ConfigureAwait(false);
        }
    }

    private Task CloseActiveClientAsync(string reason)
    {
        TcpClient? client;
        NetworkStream? stream;

        lock (_stateLock)
        {
            client = _activeClient;
            stream = _activeStream;
            _activeClient = null;
            _activeStream = null;
            RemoteEndpoint = string.Empty;
        }

        if (stream is not null)
        {
            try { stream.Dispose(); } catch { /* ignore */ }
        }

        if (client is not null)
        {
            SafeDisposeClient(client);
            _logger.Info($"Closed active TCP session: {reason}");
        }

        return Task.CompletedTask;
    }

    private void SetState(ConnectionState state, string message, string? remoteEndpoint = null)
    {
        State = state;
        StateChanged?.Invoke(this, new TransportStateChangedEventArgs(state, message, remoteEndpoint));
    }

    private static void SafeDisposeClient(TcpClient client)
    {
        try { client.Close(); } catch { /* ignore */ }
        try { client.Dispose(); } catch { /* ignore */ }
    }

    /// <summary>
    /// Validates that an IP address belongs to loopback, RFC 1918 private ranges,
    /// link-local ranges (commonly used by USB tethering / Wi-Fi Direct), or IPv6 ULA/link-local.
    /// </summary>
    public static bool IsPrivateOrLoopback(IPAddress address)
    {
        if (IPAddress.IsLoopback(address))
        {
            return true;
        }

        if (address.IsIPv4MappedToIPv6)
        {
            address = address.MapToIPv4();
        }

        if (address.AddressFamily == AddressFamily.InterNetwork)
        {
            var bytes = address.GetAddressBytes();
            return bytes[0] switch
            {
                10 => true,                                      // 10.0.0.0/8
                172 => bytes[1] >= 16 && bytes[1] <= 31,         // 172.16.0.0/12
                192 => bytes[1] == 168,                          // 192.168.0.0/16
                169 => bytes[1] == 254,                          // 169.254.0.0/16 (link-local / USB)
                _ => false
            };
        }

        if (address.AddressFamily == AddressFamily.InterNetworkV6)
        {
            return address.IsIPv6LinkLocal || address.IsIPv6UniqueLocal;
        }

        return false;
    }

    public async ValueTask DisposeAsync()
    {
        if (Interlocked.Exchange(ref _isDisposed, 1) != 0)
        {
            return;
        }

        await StopAsync().ConfigureAwait(false);
        _sendLock.Dispose();
    }
}
