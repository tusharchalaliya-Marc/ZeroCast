using System.Security.Cryptography;
using MarcMirror.Desktop.Audio;
using MarcMirror.Desktop.Models;
using MarcMirror.Desktop.Networking;
using MarcMirror.Desktop.Protocol;
using MarcMirror.Desktop.Video;

namespace MarcMirror.Desktop.Services;

/// <summary>
/// Coordinates transports, protocol handshakes, capability negotiation,
/// pairing confirmation, video decoder staging, and real-time telemetry.
/// </summary>
public sealed class ConnectionManager : IAsyncDisposable
{
    private readonly LoggingService _logger;
    private readonly SettingsService _settings;
    private readonly IVideoDecoder _videoDecoder;
    private readonly IVideoRenderer _videoRenderer;
    private readonly AudioPlayer _audioPlayer;
    private readonly TcpTransport _tcpTransport;
    private readonly WebRtcTransport _webRtcTransport;

    private ITransport? _activeTransport;
    private CancellationTokenSource? _lifecycleCts;
    private DeviceInfo? _pendingDevice;
    private uint _currentSessionId;
    private long _bytesSinceLastTick;
    private long _framesSinceLastTick;
    private long _totalFrames;
    private long _totalBytes;
    private long _lastKeyFrameRequestMs;
    private DateTimeOffset _lastStatsTimestamp = DateTimeOffset.UtcNow;
    private Timer? _statsTimer;

    public ConnectionInfo ConnectionInfo { get; } = new();
    public VideoSettings CurrentVideoPreferences { get; private set; }
    public PerformanceStats LatestStats { get; private set; } = PerformanceStats.Empty;
    public AudioPlayer AudioPlayer => _audioPlayer;

    public event EventHandler<ConnectionInfo>? ConnectionChanged;
    public event EventHandler<PerformanceStats>? StatsUpdated;
    public event EventHandler<DeviceInfo>? ConfirmationRequested;
    public event EventHandler<DeviceInfo>? CapabilitiesReported;
    public event EventHandler<ConfigureStreamAckPayload>? StreamConfigAcknowledged;

    public ConnectionManager(
        LoggingService logger,
        SettingsService settings,
        IVideoDecoder videoDecoder,
        IVideoRenderer videoRenderer,
        AudioPlayer? audioPlayer = null)
    {
        _logger = logger ?? throw new ArgumentNullException(nameof(logger));
        _settings = settings ?? throw new ArgumentNullException(nameof(settings));
        _videoDecoder = videoDecoder ?? throw new ArgumentNullException(nameof(videoDecoder));
        _videoRenderer = videoRenderer ?? throw new ArgumentNullException(nameof(videoRenderer));
        _audioPlayer = audioPlayer ?? new AudioPlayer(_logger);

        CurrentVideoPreferences = _settings.Current.ToVideoSettings();

        _tcpTransport = new TcpTransport(_logger);
        _webRtcTransport = new WebRtcTransport(_logger);

        WireTransportEvents(_tcpTransport);
        WireTransportEvents(_webRtcTransport);

        _videoDecoder.FrameDecoded += OnFrameDecoded;
        _videoDecoder.KeyFrameRequested += OnKeyFrameRequested;
    }

    private async void OnKeyFrameRequested(object? sender, EventArgs e)
    {
        // Throttle automatic keyframe recovery requests to at most once every 250 ms.
        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var prevMs = Interlocked.Read(ref _lastKeyFrameRequestMs);
        if (nowMs - prevMs < 250)
        {
            return;
        }

        if (Interlocked.CompareExchange(ref _lastKeyFrameRequestMs, nowMs, prevMs) != prevMs)
        {
            return;
        }

        await RequestKeyFrameAsync().ConfigureAwait(false);
    }

    public async Task StartAsync(ConnectionMode mode, int? portOverride = null)
    {
        await DisconnectAsync().ConfigureAwait(false);

        var port = portOverride ?? _settings.Current.TcpPort;
        var localOnly = _settings.Current.LocalNetworkOnly;

        _activeTransport = mode == ConnectionMode.WiFi ? _webRtcTransport : _tcpTransport;
        _lifecycleCts = new CancellationTokenSource();

        ConnectionInfo.Mode = mode;
        ConnectionInfo.Port = port;
        ConnectionInfo.IsLocalNetworkOnly = localOnly;
        ConnectionInfo.PairingStatus = PairingStatus.Unpaired;
        ConnectionInfo.ConnectedDevice = null;

        try
        {
            await _activeTransport.StartAsync(port, localOnly, _lifecycleCts.Token)
                .ConfigureAwait(false);

            ConnectionInfo.ListenEndpoint = _activeTransport.ListenEndpoint;
            StartStatsTimer();
        }
        catch (Exception ex)
        {
            ConnectionInfo.State = ConnectionState.Error;
            ConnectionInfo.StatusMessage = ex.Message;
            _logger.Error($"Failed to start {mode} transport: {ex.Message}");
            RaiseConnectionChanged();
            throw;
        }
    }

    public async Task DisconnectAsync()
    {
        StopStatsTimer();

        if (_activeTransport is not null && _activeTransport.IsConnected && _currentSessionId != 0)
        {
            try
            {
                var disconnectMsg = ProtocolSerializer.CreateJsonMessage(
                    MessageType.Disconnect,
                    _currentSessionId,
                    new DisconnectPayload { Reason = "Host disconnected" });

                using var timeoutCts = new CancellationTokenSource(TimeSpan.FromSeconds(2));
                await _activeTransport.SendAsync(disconnectMsg, timeoutCts.Token)
                    .ConfigureAwait(false);
            }
            catch
            {
                // Best-effort graceful disconnect notification.
            }
        }

        if (_lifecycleCts is not null)
        {
            await _lifecycleCts.CancelAsync().ConfigureAwait(false);
            _lifecycleCts.Dispose();
            _lifecycleCts = null;
        }

        if (_activeTransport is not null)
        {
            await _activeTransport.StopAsync().ConfigureAwait(false);
            _activeTransport = null;
        }

        _pendingDevice = null;
        _currentSessionId = 0;
        _videoDecoder.Reset();
        _videoRenderer.Clear();
        _audioPlayer.Stop();

        ResetCounters();
        ConnectionInfo.State = ConnectionState.Disconnected;
        ConnectionInfo.PairingStatus = PairingStatus.Unpaired;
        ConnectionInfo.ConnectedDevice = null;
        ConnectionInfo.RemoteEndpoint = string.Empty;
        ConnectionInfo.ListenEndpoint = string.Empty;
        ConnectionInfo.SessionId = 0;
        ConnectionInfo.ConnectedSince = null;
        ConnectionInfo.StatusMessage = "Disconnected";

        CurrentVideoPreferences.IsNegotiatedWithDevice = false;
        CurrentVideoPreferences.NegotiationStatusText =
            "Preference saved — awaiting Android capability report";

        RaiseConnectionChanged();
        StatsUpdated?.Invoke(this, PerformanceStats.Empty);
    }

    /// <summary>
    /// Confirms or rejects an incoming device handshake when confirmation is required.
    /// </summary>
    public async Task RespondToPairingAsync(bool accept)
    {
        if (_activeTransport is null || !_activeTransport.IsConnected || _pendingDevice is null)
        {
            return;
        }

        if (accept)
        {
            _currentSessionId = GenerateSessionId();
            _pendingDevice.PairingStatus = PairingStatus.Trusted;

            ConnectionInfo.SessionId = _currentSessionId;
            ConnectionInfo.ConnectedDevice = _pendingDevice;
            ConnectionInfo.PairingStatus = PairingStatus.Trusted;
            ConnectionInfo.State = ConnectionState.Connected;
            ConnectionInfo.ConnectedSince = DateTimeOffset.UtcNow;
            ConnectionInfo.StatusMessage = $"Connected to {_pendingDevice.Name} (View-Only)";

            var response = ProtocolSerializer.CreateJsonMessage(
                MessageType.HandshakeResponse,
                _currentSessionId,
                new HandshakeResponsePayload
                {
                    Accepted = true,
                    SessionId = _currentSessionId,
                    HostName = Environment.MachineName,
                    HostVersion = "1.0.0",
                    Reason = "Accepted by host",
                    ViewOnly = true,
                    SupportsAudio = true
                });

            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(_settings.Current.ConnectionTimeoutSeconds));
            await _activeTransport.SendAsync(response, cts.Token).ConfigureAwait(false);
            _logger.Info($"Accepted pairing with {_pendingDevice.Name} (SessionId={_currentSessionId}).");
            RaiseConnectionChanged();
        }
        else
        {
            _pendingDevice.PairingStatus = PairingStatus.Rejected;
            var reject = ProtocolSerializer.CreateJsonMessage(
                MessageType.HandshakeResponse,
                0,
                new HandshakeResponsePayload
                {
                    Accepted = false,
                    SessionId = 0,
                    HostName = Environment.MachineName,
                    HostVersion = "1.0.0",
                    Reason = "Rejected by host user",
                    ViewOnly = true
                });

            try
            {
                using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(2));
                await _activeTransport.SendAsync(reject, cts.Token).ConfigureAwait(false);
            }
            catch
            {
                // Ignore send errors on rejection.
            }

            _logger.Warn($"Rejected pairing request from {_pendingDevice.Name}.");
            await DisconnectAsync().ConfigureAwait(false);
        }
    }

    public async Task RequestStreamConfigurationAsync(VideoSettings settings)
    {
        CurrentVideoPreferences = settings.Validate();

        if (_activeTransport is not { IsConnected: true } || _currentSessionId == 0)
        {
            CurrentVideoPreferences.IsNegotiatedWithDevice = false;
            CurrentVideoPreferences.NegotiationStatusText =
                "Preference saved — will send when an Android device connects";
            return;
        }

        var payload = new ConfigureStreamPayload
        {
            Resolution = CurrentVideoPreferences.PreferredResolution,
            Fps = CurrentVideoPreferences.PreferredFps,
            Codec = CurrentVideoPreferences.PreferredCodec,
            BitrateMbps = CurrentVideoPreferences.PreferredBitrateMbps
        };

        var message = ProtocolSerializer.CreateJsonMessage(
            MessageType.ConfigureStream,
            _currentSessionId,
            payload);

        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(_settings.Current.ConnectionTimeoutSeconds));
        await _activeTransport.SendAsync(message, cts.Token).ConfigureAwait(false);
        CurrentVideoPreferences.NegotiationStatusText = "Configuration sent — awaiting device acknowledgment";
        _logger.Info($"Sent ConfigureStream request ({payload.Resolution}, {payload.Fps} FPS, {payload.Codec}, {payload.BitrateMbps} Mbps).");
    }

    private void WireTransportEvents(ITransport transport)
    {
        transport.StateChanged += OnTransportStateChanged;
        transport.MessageReceived += OnMessageReceived;
        transport.ErrorOccurred += OnTransportError;
    }

    private void OnTransportStateChanged(object? sender, TransportStateChangedEventArgs e)
    {
        if (sender != _activeTransport)
        {
            return;
        }

        ConnectionInfo.State = e.State;
        ConnectionInfo.StatusMessage = e.Message;
        if (!string.IsNullOrEmpty(e.RemoteEndpoint))
        {
            ConnectionInfo.RemoteEndpoint = e.RemoteEndpoint;
        }
        else if (e.State is ConnectionState.Listening or ConnectionState.Disconnected)
        {
            ConnectionInfo.RemoteEndpoint = string.Empty;
            ConnectionInfo.ConnectedDevice = null;
            ConnectionInfo.PairingStatus = PairingStatus.Unpaired;
            ConnectionInfo.ConnectedSince = null;
            _pendingDevice = null;
            _currentSessionId = 0;
            ResetCounters();
        }

        RaiseConnectionChanged();
    }

    private async void OnMessageReceived(object? sender, MessageReceivedEventArgs e)
    {
        try
        {
            var msg = e.Message;
            Interlocked.Add(ref _bytesSinceLastTick, msg.TotalSize);
            Interlocked.Add(ref _totalBytes, msg.TotalSize);

            switch (msg.Type)
            {
                case MessageType.HandshakeRequest:
                    await HandleHandshakeRequestAsync(msg, e.RemoteEndpoint).ConfigureAwait(false);
                    break;

                case MessageType.Ping:
                    await HandlePingAsync(msg).ConfigureAwait(false);
                    break;

                case MessageType.DeviceCapabilities:
                    HandleDeviceCapabilities(msg);
                    break;

                case MessageType.ConfigureStreamAck:
                    HandleConfigureStreamAck(msg);
                    break;

                case MessageType.VideoConfig:
                    _logger.Info($"Received codec configuration packet ({msg.Payload.Length} bytes).");
                    _videoDecoder.SubmitCodecConfig(msg.Payload);
                    break;

                case MessageType.VideoFrame:
                    Interlocked.Increment(ref _framesSinceLastTick);
                    var frameNumber = Interlocked.Increment(ref _totalFrames);
                    if (frameNumber == 1)
                    {
                        _logger.Info($"Received first VideoFrame packet ({msg.Payload.Length} bytes, Flags={msg.Flags}).");
                    }
                    if (msg.Flags.HasFlag(FrameFlags.CodecConfig))
                    {
                        _videoDecoder.SubmitCodecConfig(msg.Payload);
                    }
                    else
                    {
                        var isKey = msg.Flags.HasFlag(FrameFlags.KeyFrame);
                        _videoDecoder.DecodePacket(
                            msg.Payload,
                            DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() * 1000,
                            isKey);
                    }
                    break;

                case MessageType.AudioConfig:
                    var audioConfig = ProtocolSerializer.ReadJsonPayload<AudioConfigPayload>(msg);
                    if (audioConfig is not null)
                    {
                        _audioPlayer.Initialize(
                            audioConfig.SampleRate,
                            audioConfig.Channels,
                            audioConfig.BitsPerSample);
                    }
                    break;

                case MessageType.AudioFrame:
                    // Do NOT count audio frames toward video FPS.
                    _audioPlayer.SubmitPcmSamples(msg.Payload);
                    break;

                case MessageType.StatsReport:
                    HandleStatsReport(msg);
                    break;

                case MessageType.Disconnect:
                    var disconnect = ProtocolSerializer.ReadJsonPayload<DisconnectPayload>(msg);
                    _logger.Info($"Remote peer requested disconnect: {disconnect?.Reason ?? "No reason given"}");
                    await DisconnectAsync().ConfigureAwait(false);
                    break;

                case MessageType.Error:
                    var error = ProtocolSerializer.ReadJsonPayload<ErrorPayload>(msg);
                    _logger.Error($"Remote error [{error?.Code}]: {error?.Message}");
                    break;
            }
        }
        catch (Exception ex)
        {
            _logger.Error($"Error handling incoming protocol message ({e.Message.Type}): {ex.Message}");
        }
    }

    private async Task HandleHandshakeRequestAsync(ProtocolMessage msg, string remoteEndpoint)
    {
        var req = ProtocolSerializer.ReadJsonPayload<HandshakeRequestPayload>(msg);
        var hostIp = remoteEndpoint.Split(':')[0];

        var device = new DeviceInfo
        {
            DeviceId = string.IsNullOrWhiteSpace(req?.DeviceId) ? remoteEndpoint : req.DeviceId,
            Name = string.IsNullOrWhiteSpace(req?.DeviceName) ? $"Android ({hostIp})" : req.DeviceName,
            Manufacturer = req?.Manufacturer ?? string.Empty,
            Model = req?.Model ?? string.Empty,
            AndroidVersion = req?.AndroidVersion ?? string.Empty,
            IpAddress = hostIp,
            Port = ConnectionInfo.Port,
            TransportMode = ConnectionInfo.Mode,
            PairingStatus = PairingStatus.PendingConfirmation,
            LastSeen = DateTimeOffset.UtcNow
        };

        _pendingDevice = device;
        ConnectionInfo.ConnectedDevice = device;
        ConnectionInfo.PairingStatus = PairingStatus.PendingConfirmation;

        if (_settings.Current.RequireConnectionConfirmation)
        {
            ConnectionInfo.State = ConnectionState.AwaitingConfirmation;
            ConnectionInfo.StatusMessage = $"Confirm connection from {device.Name}";
            _logger.Info($"Incoming handshake from {device.Name} awaiting user confirmation.");
            RaiseConnectionChanged();
            ConfirmationRequested?.Invoke(this, device);
        }
        else
        {
            await RespondToPairingAsync(accept: true).ConfigureAwait(false);
        }
    }

    private async Task HandlePingAsync(ProtocolMessage msg)
    {
        if (_activeTransport is null || !_activeTransport.IsConnected)
        {
            return;
        }

        var pong = new ProtocolMessage
        {
            Version = ProtocolMessage.CurrentVersion,
            Type = MessageType.Pong,
            SessionId = _currentSessionId,
            Flags = FrameFlags.None,
            Payload = msg.Payload
        };

        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(2));
        await _activeTransport.SendAsync(pong, cts.Token).ConfigureAwait(false);
    }

    private async void HandleDeviceCapabilities(ProtocolMessage msg)
    {
        var caps = ProtocolSerializer.ReadJsonPayload<DeviceCapabilitiesPayload>(msg);
        if (caps is null || ConnectionInfo.ConnectedDevice is null)
        {
            return;
        }

        var device = ConnectionInfo.ConnectedDevice;
        device.HasReportedCapabilities = true;
        device.NativeWidth = caps.NativeWidth;
        device.NativeHeight = caps.NativeHeight;
        device.SupportedCodecs = caps.SupportedCodecs;
        device.SupportedFrameRates = caps.SupportedFrameRates;
        device.SupportedResolutions = caps.SupportedResolutions;
        device.MaxBitrateMbps = caps.MaxBitrateMbps;

        _logger.Info($"Device {device.Name} reported capabilities: {device.CapabilitiesSummary}");
        CapabilitiesReported?.Invoke(this, device);
        RaiseConnectionChanged();

        // Automatically negotiate stream configuration clamped to the device's real capabilities
        // so mirroring starts immediately after pairing without manual Settings save.
        try
        {
            var clamped = ClampPreferencesToCapabilities(CurrentVideoPreferences, device);
            await RequestStreamConfigurationAsync(clamped).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _logger.Warn($"Auto ConfigureStream failed: {ex.Message}");
        }
    }

    private static VideoSettings ClampPreferencesToCapabilities(VideoSettings prefs, DeviceInfo device)
    {
        var result = prefs.Validate();

        if (device.SupportedCodecs.Count > 0 && !device.SupportedCodecs.Contains(result.PreferredCodec))
        {
            result.PreferredCodec = device.SupportedCodecs[0];
        }

        if (device.SupportedFrameRates.Count > 0 && !device.SupportedFrameRates.Contains(result.PreferredFps))
        {
            // Pick highest supported FPS <= preferred, otherwise lowest supported.
            var lowerOrEqual = device.SupportedFrameRates.Where(f => f <= result.PreferredFps).OrderDescending().ToList();
            result.PreferredFps = lowerOrEqual.Count > 0 ? lowerOrEqual[0] : device.SupportedFrameRates.Min();
        }

        if (device.SupportedResolutions.Count > 0 && !device.SupportedResolutions.Contains(result.PreferredResolution))
        {
            result.PreferredResolution = device.SupportedResolutions.Contains(ResolutionPreset.Native)
                ? ResolutionPreset.Native
                : device.SupportedResolutions[0];
        }

        if (device.MaxBitrateMbps >= VideoSettings.MinBitrateMbps)
        {
            result.PreferredBitrateMbps = Math.Min(result.PreferredBitrateMbps, device.MaxBitrateMbps);
        }

        return result;
    }

    private async void HandleConfigureStreamAck(ProtocolMessage msg)
    {
        var ack = ProtocolSerializer.ReadJsonPayload<ConfigureStreamAckPayload>(msg);
        if (ack is null)
        {
            return;
        }

        CurrentVideoPreferences.IsNegotiatedWithDevice = ack.Applied;
        CurrentVideoPreferences.NegotiationStatusText = ack.Applied
            ? $"Applied by device: {ack.AppliedWidth}×{ack.AppliedHeight} @ {ack.AppliedFps} FPS ({ack.AppliedCodec}, {ack.AppliedBitrateMbps} Mbps)"
            : $"Rejected by device: {ack.Message}";

        _logger.Info($"ConfigureStreamAck: Applied={ack.Applied}, {ack.Message}");
        StreamConfigAcknowledged?.Invoke(this, ack);

        if (ack.Applied)
        {
            var initialized = _videoDecoder.Initialize(new DecoderConfiguration
            {
                Codec = ack.AppliedCodec,
                Width = ack.AppliedWidth,
                Height = ack.AppliedHeight,
                TargetFps = ack.AppliedFps,
                PreferHardwareAcceleration = true
            });

            if (initialized)
            {
                await RequestKeyFrameAsync().ConfigureAwait(false);
            }
        }
    }

    public async Task RequestKeyFrameAsync()
    {
        if (_activeTransport is not { IsConnected: true } || _currentSessionId == 0)
        {
            return;
        }

        try
        {
            var req = new ProtocolMessage
            {
                Version = ProtocolMessage.CurrentVersion,
                Type = MessageType.RequestKeyFrame,
                SessionId = _currentSessionId,
                Flags = FrameFlags.None,
                Payload = []
            };

            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(2));
            await _activeTransport.SendAsync(req, cts.Token).ConfigureAwait(false);
            _logger.Info("Sent RequestKeyFrame to Android encoder.");
        }
        catch (Exception ex)
        {
            _logger.Warn($"Failed to send RequestKeyFrame: {ex.Message}");
        }
    }

    private void HandleStatsReport(ProtocolMessage msg)
    {
        var report = ProtocolSerializer.ReadJsonPayload<StatsReportPayload>(msg);
        if (report is null)
        {
            return;
        }

        LatestStats.DroppedFrames = report.DroppedFrames;
        StatsUpdated?.Invoke(this, LatestStats);
    }

    private void OnFrameDecoded(object? sender, VideoFrame frame)
    {
        _videoRenderer.RenderFrame(frame);
        LatestStats.HasActiveStream = true;
        LatestStats.Width = frame.Width;
        LatestStats.Height = frame.Height;
    }

    private void OnTransportError(object? sender, TransportErrorEventArgs e)
    {
        if (sender != _activeTransport)
        {
            return;
        }

        _logger.Error($"Transport error: {e.Message}");
    }

    private void StartStatsTimer()
    {
        StopStatsTimer();
        _lastStatsTimestamp = DateTimeOffset.UtcNow;
        _statsTimer = new Timer(OnStatsTimerTick, null, TimeSpan.FromSeconds(1), TimeSpan.FromSeconds(1));
    }

    private void StopStatsTimer()
    {
        _statsTimer?.Dispose();
        _statsTimer = null;
    }

    private void OnStatsTimerTick(object? state)
    {
        var now = DateTimeOffset.UtcNow;
        var elapsedSec = Math.Max((now - _lastStatsTimestamp).TotalSeconds, 0.1);
        _lastStatsTimestamp = now;

        var bytes = Interlocked.Exchange(ref _bytesSinceLastTick, 0);
        var frames = Interlocked.Exchange(ref _framesSinceLastTick, 0);

        if (ConnectionInfo.State != ConnectionState.Connected)
        {
            LatestStats = PerformanceStats.Empty;
            StatsUpdated?.Invoke(this, LatestStats);
            return;
        }

        var bitrateMbps = (bytes * 8.0) / (elapsedSec * 1_000_000.0);
        var fps = frames / elapsedSec;

        LatestStats = new PerformanceStats
        {
            HasActiveStream = _totalFrames > 0,
            CurrentFps = _totalFrames > 0 ? fps : null,
            Width = _videoRenderer.FrameWidth > 0 ? _videoRenderer.FrameWidth : null,
            Height = _videoRenderer.FrameHeight > 0 ? _videoRenderer.FrameHeight : null,
            BitrateMbps = bytes > 0 ? bitrateMbps : null,
            ActiveConnectionMode = ConnectionInfo.Mode,
            LatencyMs = null, // Populated once round-trip timestamp measurement runs with Android peer
            DroppedFrames = LatestStats.DroppedFrames,
            TotalFramesReceived = _totalFrames,
            TotalBytesReceived = _totalBytes,
            Quality = _totalFrames > 0
                ? ComputeQuality(fps, CurrentVideoPreferences.PreferredFps)
                : ConnectionQuality.Unknown,
            Timestamp = now
        };

        StatsUpdated?.Invoke(this, LatestStats);
    }

    private static ConnectionQuality ComputeQuality(double actualFps, int targetFps)
    {
        if (targetFps <= 0 || actualFps <= 0)
        {
            return ConnectionQuality.Unknown;
        }

        var ratio = actualFps / targetFps;
        return ratio switch
        {
            >= 0.92 => ConnectionQuality.Excellent,
            >= 0.75 => ConnectionQuality.Good,
            >= 0.50 => ConnectionQuality.Fair,
            _ => ConnectionQuality.Poor
        };
    }

    private void ResetCounters()
    {
        Interlocked.Exchange(ref _bytesSinceLastTick, 0);
        Interlocked.Exchange(ref _framesSinceLastTick, 0);
        Interlocked.Exchange(ref _totalFrames, 0);
        Interlocked.Exchange(ref _totalBytes, 0);
        LatestStats = PerformanceStats.Empty;
    }

    private void RaiseConnectionChanged() => ConnectionChanged?.Invoke(this, ConnectionInfo);

    private static uint GenerateSessionId() =>
        (uint)RandomNumberGenerator.GetInt32(1, int.MaxValue);

    public async ValueTask DisposeAsync()
    {
        StopStatsTimer();
        _videoDecoder.FrameDecoded -= OnFrameDecoded;
        _videoDecoder.KeyFrameRequested -= OnKeyFrameRequested;
        await DisconnectAsync().ConfigureAwait(false);
        await _tcpTransport.DisposeAsync().ConfigureAwait(false);
        await _webRtcTransport.DisposeAsync().ConfigureAwait(false);
        _videoDecoder.Dispose();
        _videoRenderer.Dispose();
        _audioPlayer.Dispose();
    }
}
