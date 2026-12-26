using MarcMirror.Desktop.Services;
using NAudio.CoreAudioApi;
using NAudio.Wave;

namespace MarcMirror.Desktop.Audio;

/// <summary>
/// Low-latency live PCM audio player backed by NAudio (WASAPI shared mode, 40ms latency,
/// 120ms ring buffer with overflow discard so gameplay audio never drifts or builds lag).
/// </summary>
public sealed class AudioPlayer(LoggingService logger) : IDisposable
{
    private const int TargetBufferMs = 180;
    private readonly LoggingService _logger = logger ?? throw new ArgumentNullException(nameof(logger));
    private readonly object _sync = new();

    private IWavePlayer? _outputDevice;
    private BufferedWaveProvider? _buffer;
    private int _sampleRate;
    private int _channels;
    private int _bitsPerSample;
    private volatile bool _isMuted;
    private long _audioPacketCount;
    private bool _loggedNonZeroAudio;

    public bool IsInitialized
    {
        get
        {
            lock (_sync)
            {
                return _outputDevice is not null && _buffer is not null;
            }
        }
    }

    public bool IsMuted
    {
        get => _isMuted;
        set
        {
            _isMuted = value;
            lock (_sync)
            {
                if (_isMuted)
                {
                    _buffer?.ClearBuffer();
                }
            }
        }
    }

    public void Initialize(int sampleRate = 48000, int channels = 2, int bitsPerSample = 16)
    {
        sampleRate = sampleRate is >= 8000 and <= 192000 ? sampleRate : 48000;
        channels = channels is 1 or 2 ? channels : 2;
        bitsPerSample = bitsPerSample is 16 or 24 or 32 ? bitsPerSample : 16;

        lock (_sync)
        {
            // Guard against duplicate init with identical format.
            if (_outputDevice is not null &&
                _buffer is not null &&
                _sampleRate == sampleRate &&
                _channels == channels &&
                _bitsPerSample == bitsPerSample)
            {
                return;
            }

            StopLocked();

            try
            {
                var waveFormat = new WaveFormat(sampleRate, bitsPerSample, channels);
                var buffer = new BufferedWaveProvider(waveFormat, TimeSpan.FromMilliseconds(TargetBufferMs))
                {
                    DiscardOnBufferOverflow = true,
                    ReadFully = true
                };

                IWavePlayer output;
                try
                {
#pragma warning disable CS0618 // WasapiOut works cleanly with BufferedWaveProvider in NAudio 3.x
                    output = new WasapiOut(AudioClientShareMode.Shared, useEventSync: true, latency: 40);
#pragma warning restore CS0618
                    output.Init(buffer);
                }
                catch (Exception ex)
                {
                    _logger.Warn($"WasapiOut init failed ({ex.Message}); falling back to WaveOut.");
                    var waveOut = new WaveOut { NumberOfBuffers = 3 };
                    waveOut.Init(buffer);
                    output = waveOut;
                }

                output.Play();

                _buffer = buffer;
                _outputDevice = output;
                _sampleRate = sampleRate;
                _channels = channels;
                _bitsPerSample = bitsPerSample;

                _logger.Info($"Audio player started: PCM {sampleRate} Hz, {channels} ch, {bitsPerSample}-bit ({TargetBufferMs} ms cap).");
            }
            catch (Exception ex)
            {
                _logger.Error($"Failed to initialize audio playback: {ex.Message}");
                StopLocked();
            }
        }
    }

    public void SubmitPcmSamples(byte[] pcmBytes)
    {
        if (pcmBytes.Length == 0 || _isMuted)
        {
            return;
        }

        var count = Interlocked.Increment(ref _audioPacketCount);
        if (count == 1)
        {
            _logger.Info($"Received first AudioFrame packet ({pcmBytes.Length} bytes).");
        }

        if (!_loggedNonZeroAudio)
        {
            for (var i = 0; i + 1 < pcmBytes.Length; i += 2)
            {
                if (pcmBytes[i] != 0 || pcmBytes[i + 1] != 0)
                {
                    _loggedNonZeroAudio = true;
                    _logger.Info($"Audio stream contains real non-zero PCM signal (packet #{count}).");
                    break;
                }
            }
        }

        lock (_sync)
        {
            if (_buffer is null)
            {
                return;
            }

            _buffer.AddSamples(pcmBytes, 0, pcmBytes.Length);
        }
    }

    public void Stop()
    {
        lock (_sync)
        {
            StopLocked();
        }
    }

    private void StopLocked()
    {
        if (_outputDevice is not null)
        {
            try { _outputDevice.Stop(); } catch { /* ignore */ }
            try { _outputDevice.Dispose(); } catch { /* ignore */ }
            _outputDevice = null;
        }

        if (_buffer is not null)
        {
            try { _buffer.ClearBuffer(); } catch { /* ignore */ }
            _buffer = null;
        }

        _sampleRate = 0;
        _channels = 0;
        _bitsPerSample = 0;
        Interlocked.Exchange(ref _audioPacketCount, 0);
        _loggedNonZeroAudio = false;
    }

    public void Dispose() => Stop();
}
