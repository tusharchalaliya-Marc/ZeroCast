using System.Diagnostics;
using System.IO;
using System.Threading.Channels;
using MarcMirror.Desktop.Models;
using MarcMirror.Desktop.Services;

namespace MarcMirror.Desktop.Video;

/// <summary>
/// Low-latency Annex-B H.264 / H.265 decoder powered by FFmpeg.
/// Never silently drops P-frames mid-GOP: if the input queue ever overflows,
/// it flushes, re-enters keyframe wait, and raises KeyFrameRequested so a clean
/// IDR restarts decoding with zero smearing or macroblocking.
/// </summary>
public sealed class VideoDecoder(LoggingService logger) : IVideoDecoder
{
    private const int InputQueueCapacity = 64;

    private readonly LoggingService _logger = logger ?? throw new ArgumentNullException(nameof(logger));
    private readonly object _sync = new();

    private DecoderConfiguration? _configuration;
    private byte[]? _cachedCodecConfig;
    private bool _configSentToProcess;
    private bool _waitingForKeyFrame = true;

    private Process? _ffmpegProcess;
    private CancellationTokenSource? _decodeCts;
    private Channel<byte[]>? _inputChannel;
    private Task? _writerTask;
    private Task? _readerTask;
    private Task? _stderrTask;
    private string? _resolvedFfmpegPath;

    public string BackendName => _resolvedFfmpegPath is not null
        ? $"FFmpeg Low-Latency Decoder ({Path.GetFileName(_resolvedFfmpegPath)})"
        : "FFmpeg Low-Latency Decoder (ffmpeg.exe not found)";

    public bool IsInitialized { get; private set; }
    public bool IsHardwareAccelerated => false;

    public event EventHandler<VideoFrame>? FrameDecoded;
    public event EventHandler? KeyFrameRequested;

    public bool Initialize(DecoderConfiguration configuration)
    {
        ArgumentNullException.ThrowIfNull(configuration);

        lock (_sync)
        {
            StopPipelineLocked();

            _configuration = configuration;
            _waitingForKeyFrame = true;
            _configSentToProcess = false;

            if (configuration.CodecConfigData.Length > 0)
            {
                _cachedCodecConfig = [.. configuration.CodecConfigData];
            }

            if (configuration.Width <= 0 || configuration.Height <= 0)
            {
                _logger.Warn($"Decoder cannot initialize with invalid dimensions: {configuration.Width}x{configuration.Height}.");
                return false;
            }

            _resolvedFfmpegPath = ResolveFfmpegExecutable();
            if (_resolvedFfmpegPath is null)
            {
                _logger.Error(
                    "ffmpeg.exe was not found on PATH or in WinGet packages. " +
                    "Install FFmpeg (e.g. `winget install Gyan.FFmpeg.Essentials`) to enable live H.264/H.265 decoding.");
                return false;
            }

            return StartPipelineLocked(configuration, _resolvedFfmpegPath);
        }
    }

    public void SubmitCodecConfig(ReadOnlyMemory<byte> configData)
    {
        if (configData.IsEmpty)
        {
            return;
        }

        lock (_sync)
        {
            _cachedCodecConfig = configData.ToArray();
            _configSentToProcess = false;
            _logger.Info($"Cached codec configuration ({_cachedCodecConfig.Length} bytes).");

            if (IsInitialized && _inputChannel is not null)
            {
                if (_inputChannel.Writer.TryWrite(_cachedCodecConfig))
                {
                    _configSentToProcess = true;
                }
            }
        }
    }

    public void DecodePacket(ReadOnlyMemory<byte> encodedData, long timestampUs, bool isKeyFrame)
    {
        if (encodedData.IsEmpty)
        {
            return;
        }

        Channel<byte[]>? channel;
        byte[]? configToPrepend = null;
        var shouldRequestKeyFrame = false;

        lock (_sync)
        {
            if (!IsInitialized || _inputChannel is null)
            {
                return;
            }

            // Detect IDR/config NAL units directly in Annex-B bytes in case the sender
            // omits the KeyFrame header flag.
            var detectedKeyFrame = isKeyFrame || ContainsKeyFrameNal(encodedData.Span, _configuration?.Codec ?? VideoCodec.H264);

            // Strictly wait for an actual keyframe while recovering — NEVER decode a P-frame
            // without a valid reference frame (that causes severe smearing/blockiness).
            if (_waitingForKeyFrame)
            {
                if (!detectedKeyFrame)
                {
                    return;
                }

                _waitingForKeyFrame = false;
            }

            if (detectedKeyFrame && !_configSentToProcess && _cachedCodecConfig is { Length: > 0 })
            {
                configToPrepend = _cachedCodecConfig;
                _configSentToProcess = true;
            }

            channel = _inputChannel;

            if (configToPrepend is not null && !channel.Writer.TryWrite(configToPrepend))
            {
                RecoverOnOverflowLocked(channel);
                shouldRequestKeyFrame = true;
            }
            else if (!channel.Writer.TryWrite(encodedData.ToArray()))
            {
                // Queue is full: NEVER silently drop a single P-frame mid-GOP.
                // Discard stale frames, wait for next IDR keyframe, and request one immediately.
                RecoverOnOverflowLocked(channel);
                shouldRequestKeyFrame = true;
            }
        }

        if (shouldRequestKeyFrame)
        {
            KeyFrameRequested?.Invoke(this, EventArgs.Empty);
        }
    }

    private void RecoverOnOverflowLocked(Channel<byte[]> channel)
    {
        while (channel.Reader.TryRead(out _))
        {
        }

        _waitingForKeyFrame = true;
        _configSentToProcess = false;
        _logger.Warn("Decoder queue overflowed — flushed stale packets and waiting for fresh IDR keyframe.");
    }

    public void Reset()
    {
        lock (_sync)
        {
            StopPipelineLocked();
            _configuration = null;
            _cachedCodecConfig = null;
            _configSentToProcess = false;
            _waitingForKeyFrame = true;
        }
    }

    public void Dispose() => Reset();

    private bool StartPipelineLocked(DecoderConfiguration config, string ffmpegPath)
    {
        var inputFormat = config.Codec == VideoCodec.H265 ? "hevc" : "h264";
        var width = config.Width % 2 == 0 ? config.Width : config.Width - 1;
        var height = config.Height % 2 == 0 ? config.Height : config.Height - 1;
        if (width < 2 || height < 2)
        {
            return false;
        }

        var args =
            $"-hide_banner -loglevel warning " +
            $"-fflags nobuffer+flush_packets+discardcorrupt -flags low_delay -flags2 fast " +
            $"-probesize 1024 -analyzeduration 0 -thread_type slice -threads 0 -sws_flags fast_bilinear " +
            $"-f {inputFormat} -i pipe:0 " +
            $"-fps_mode passthrough -an -sn " +
            $"-s {width}x{height} -f rawvideo -pix_fmt bgra pipe:1";

        var psi = new ProcessStartInfo
        {
            FileName = ffmpegPath,
            Arguments = args,
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardInput = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true
        };

        try
        {
            var process = Process.Start(psi);
            if (process is null)
            {
                _logger.Error("Failed to start FFmpeg decoder process.");
                return false;
            }

            try
            {
                process.PriorityClass = ProcessPriorityClass.AboveNormal;
            }
            catch
            {
                // Non-fatal if OS restricts process priority elevation.
            }

            _ffmpegProcess = process;
            _decodeCts = new CancellationTokenSource();
            var ct = _decodeCts.Token;

            // Bounded channel with FullMode.Wait so TryWrite explicitly reports overflow
            // instead of silently dropping P-frames mid-GOP.
            _inputChannel = Channel.CreateBounded<byte[]>(new BoundedChannelOptions(InputQueueCapacity)
            {
                FullMode = BoundedChannelFullMode.Wait,
                SingleReader = true,
                SingleWriter = false
            });

            if (_cachedCodecConfig is { Length: > 0 })
            {
                _inputChannel.Writer.TryWrite(_cachedCodecConfig);
                _configSentToProcess = true;
            }

            IsInitialized = true;
            _logger.Info($"FFmpeg decoder started: {config.Codec} {width}x{height} @ {config.TargetFps} FPS ({ffmpegPath}).");

            var stdin = process.StandardInput.BaseStream;
            var stdout = process.StandardOutput.BaseStream;
            var stderr = process.StandardError;

            _writerTask = Task.Run(() => WriteLoopAsync(_inputChannel, stdin, ct), ct);
            _readerTask = Task.Run(() => ReadLoopAsync(stdout, width, height, config.Codec, ct), ct);
            _stderrTask = Task.Run(() => StderrLoopAsync(stderr, ct), ct);

            return true;
        }
        catch (Exception ex)
        {
            _logger.Error($"Failed to launch FFmpeg decoder: {ex.Message}");
            StopPipelineLocked();
            return false;
        }
    }

    private async Task WriteLoopAsync(Channel<byte[]> channel, Stream stdin, CancellationToken ct)
    {
        try
        {
            while (await channel.Reader.WaitToReadAsync(ct).ConfigureAwait(false))
            {
                var wroteAny = false;
                while (channel.Reader.TryRead(out var packet))
                {
                    await stdin.WriteAsync(packet, ct).ConfigureAwait(false);
                    wroteAny = true;
                }

                // Batch-flush once after draining all currently queued packets.
                if (wroteAny)
                {
                    await stdin.FlushAsync(ct).ConfigureAwait(false);
                }
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown.
        }
        catch (Exception ex) when (ex is IOException or ObjectDisposedException)
        {
            _logger.Warn($"FFmpeg stdin pipe closed: {ex.Message}");
        }
    }

    private async Task ReadLoopAsync(Stream stdout, int width, int height, VideoCodec codec, CancellationToken ct)
    {
        var stride = width * 4;
        var frameSize = stride * height;
        var decodedCount = 0L;

        // Single dedicated decode buffer — VideoRenderer synchronously copies into its own
        // locked staging buffer inside FrameDecoded, so this buffer is 100% safe to reuse
        // immediately on the next read with zero race conditions and zero per-frame allocations.
        var readBuffer = new byte[frameSize];

        try
        {
            while (!ct.IsCancellationRequested)
            {
                var read = await ReadExactAsync(stdout, readBuffer, ct).ConfigureAwait(false);
                if (!read)
                {
                    break;
                }

                decodedCount++;
                if (decodedCount == 1)
                {
                    _logger.Info($"FFmpeg decoded first frame: {width}x{height} ({frameSize} bytes BGRA).");
                }

                var frame = new VideoFrame
                {
                    Width = width,
                    Height = height,
                    Stride = stride,
                    SourceCodec = codec,
                    Buffer = readBuffer,
                    PresentationTimestampUs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() * 1000
                };

                FrameDecoded?.Invoke(this, frame);
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown.
        }
        catch (Exception ex) when (ex is IOException or ObjectDisposedException)
        {
            _logger.Warn($"FFmpeg stdout pipe closed: {ex.Message}");
        }
    }

    private async Task StderrLoopAsync(StreamReader stderr, CancellationToken ct)
    {
        try
        {
            while (!ct.IsCancellationRequested)
            {
                var line = await stderr.ReadLineAsync(ct).ConfigureAwait(false);
                if (line is null)
                {
                    break;
                }

                if (!string.IsNullOrWhiteSpace(line))
                {
                    _logger.Warn($"[FFmpeg] {line}");
                }
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown.
        }
        catch
        {
            // Ignore stderr reader errors on exit.
        }
    }

    private static async Task<bool> ReadExactAsync(Stream stream, byte[] buffer, CancellationToken ct)
    {
        var offset = 0;
        while (offset < buffer.Length)
        {
            var n = await stream.ReadAsync(buffer.AsMemory(offset, buffer.Length - offset), ct)
                .ConfigureAwait(false);
            if (n == 0)
            {
                return false;
            }

            offset += n;
        }

        return true;
    }

    /// <summary>
    /// Scans an Annex-B byte buffer for H.264/H.265 IDR or parameter-set start codes.
    /// </summary>
    private static bool ContainsKeyFrameNal(ReadOnlySpan<byte> data, VideoCodec codec)
    {
        for (var i = 0; i + 4 < data.Length; i++)
        {
            int nalOffset;
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1)
            {
                nalOffset = i + 3;
            }
            else if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1)
            {
                nalOffset = i + 4;
            }
            else
            {
                continue;
            }

            if (nalOffset >= data.Length)
            {
                break;
            }

            var headerByte = data[nalOffset];
            if (codec == VideoCodec.H264)
            {
                var nalType = headerByte & 0x1F;
                if (nalType is 5 or 7 or 8) // IDR, SPS, PPS
                {
                    return true;
                }
            }
            else
            {
                var nalType = (headerByte >> 1) & 0x3F;
                if (nalType is 19 or 20 or 21 or 32 or 33 or 34) // IDR/CRA, VPS, SPS, PPS
                {
                    return true;
                }
            }
        }

        return false;
    }

    private void StopPipelineLocked()
    {
        IsInitialized = false;

        try { _inputChannel?.Writer.TryComplete(); } catch { /* ignore */ }
        _inputChannel = null;

        try { _decodeCts?.Cancel(); } catch { /* ignore */ }

        var process = _ffmpegProcess;
        _ffmpegProcess = null;
        if (process is not null)
        {
            try
            {
                if (!process.HasExited)
                {
                    process.Kill(entireProcessTree: true);
                }
            }
            catch { /* ignore */ }

            try { process.Dispose(); } catch { /* ignore */ }
        }

        _decodeCts?.Dispose();
        _decodeCts = null;
        _writerTask = null;
        _readerTask = null;
        _stderrTask = null;
    }

    /// <summary>
    /// Locates ffmpeg.exe in the app folder, PATH, or WinGet package install directory.
    /// </summary>
    public static string? ResolveFfmpegExecutable()
    {
        var local = Path.Combine(AppContext.BaseDirectory, "ffmpeg.exe");
        if (File.Exists(local))
        {
            return local;
        }

        var pathEnv = Environment.GetEnvironmentVariable("PATH");
        if (!string.IsNullOrWhiteSpace(pathEnv))
        {
            foreach (var dir in pathEnv.Split(Path.PathSeparator, StringSplitOptions.RemoveEmptyEntries))
            {
                try
                {
                    var candidate = Path.Combine(dir.Trim(), "ffmpeg.exe");
                    if (File.Exists(candidate))
                    {
                        return candidate;
                    }
                }
                catch { /* skip invalid path entries */ }
            }
        }

        try
        {
            var wingetPackages = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "Microsoft",
                "WinGet",
                "Packages");

            if (Directory.Exists(wingetPackages))
            {
                var found = Directory.EnumerateFiles(wingetPackages, "ffmpeg.exe", SearchOption.AllDirectories)
                    .FirstOrDefault();
                if (found is not null)
                {
                    return found;
                }
            }
        }
        catch { /* ignore */ }

        foreach (var candidate in new[]
        {
            @"C:\ffmpeg\bin\ffmpeg.exe",
            @"C:\Program Files\ffmpeg\bin\ffmpeg.exe"
        })
        {
            if (File.Exists(candidate))
            {
                return candidate;
            }
        }

        return null;
    }
}
