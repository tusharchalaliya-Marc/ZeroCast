package com.marcmirror.android.capture

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import com.marcmirror.android.protocol.AudioConfigPayload
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Captures internal device playback audio (`48 kHz`, stereo, 16-bit signed PCM little-endian)
 * via Android's AudioPlaybackCapture API using the active MediaProjection token.
 *
 * Uses strictly the three OS-supported playback capture usages:
 *   - USAGE_MEDIA
 *   - USAGE_GAME
 *   - USAGE_UNKNOWN
 *
 * Adding USAGE_VOICE_COMMUNICATION causes AOSP's AudioPlaybackCaptureConfiguration.Builder.build()
 * (or AudioRecord creation) to reject/mute the entire capture rule on Android 10–16.
 *
 * Note: Android requires the `RECORD_AUDIO` permission for `AudioPlaybackCapture`,
 * even though ZeroCast streams internal playback audio only and never opens the microphone.
 */
class AudioCaptureManager(
    private val context: Context,
    private val onAudioFrame: (ByteArray) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null

    val audioConfig = AudioConfigPayload(
        codec = "pcm",
        sampleRate = SAMPLE_RATE,
        channels = CHANNEL_COUNT,
        bitsPerSample = BITS_PER_SAMPLE,
    )

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * Initializes AudioRecord, starts recording, verifies `RECORDSTATE_RECORDING`,
     * invokes [onBeforeStreaming] (to send `AudioConfig` before the first `AudioFrame`),
     * and begins the 10ms PCM read loop on a high-priority audio thread.
     */
    @SuppressLint("MissingPermission")
    fun start(
        mediaProjection: MediaProjection,
        onBeforeStreaming: () -> Unit = {},
    ): Boolean {
        if (running.get()) return true
        if (!hasPermission()) {
            Log.w(TAG, "RECORD_AUDIO permission not granted; skipping internal audio capture")
            return false
        }

        val captureConfig = try {
            AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to build AudioPlaybackCaptureConfiguration", e)
            return false
        }

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val minBufferSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufferSize <= 0) {
            Log.e(TAG, "Invalid AudioRecord minBufferSize: $minBufferSize")
            return false
        }
        // Larger internal ring buffer prevents audio underruns during heavy game + network load
        val bufferSize = maxOf(minBufferSize * 2, CHUNK_BYTES * 8)

        val record = try {
            AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(bufferSize)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create AudioRecord for playback capture", e)
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord failed to initialize (state=${record.state}, bufferSize=$bufferSize)")
            try {
                record.release()
            } catch (_: Exception) {
            }
            return false
        }

        try {
            record.startRecording()
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord.startRecording threw", e)
            try {
                record.release()
            } catch (_: Exception) {
            }
            return false
        }

        val recordingState = record.recordingState
        if (recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            Log.e(TAG, "AudioRecord did not enter RECORDSTATE_RECORDING (state=$recordingState)")
            releaseRecordQuietly(record)
            return false
        }

        Log.i(
            TAG,
            "AudioRecord started OK (rate=$SAMPLE_RATE, ch=$CHANNEL_COUNT, 16-bit, " +
                "minBuf=$minBufferSize, buf=$bufferSize, chunk=$CHUNK_BYTES, recordingState=$recordingState)",
        )

        audioRecord = record
        running.set(true)

        // Send AudioConfig strictly AFTER recordingState == RECORDSTATE_RECORDING
        // and BEFORE the read loop emits the first AudioFrame (0x23)
        onBeforeStreaming()

        captureThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            } catch (_: Exception) {
            }

            val readBuffer = ByteArray(CHUNK_BYTES)
            var readCount = 0
            var loggedFirstNonZero = false

            try {
                while (running.get()) {
                    val read = try {
                        record.read(readBuffer, 0, readBuffer.size, AudioRecord.READ_BLOCKING)
                    } catch (e: Exception) {
                        if (running.get()) {
                            Log.w(TAG, "AudioRecord.read error", e)
                        }
                        break
                    }

                    if (read > 0) {
                        readCount++
                        if (readCount <= 3 || !loggedFirstNonZero) {
                            val peak = computePeakAmplitude(readBuffer, read)
                            if (peak > 0 && !loggedFirstNonZero) {
                                loggedFirstNonZero = true
                                Log.i(
                                    TAG,
                                    "Audio read #$readCount: bytes=$read, peakAmplitude=$peak (NON-ZERO audio captured!)",
                                )
                            } else if (readCount <= 3) {
                                Log.i(
                                    TAG,
                                    "Audio read #$readCount: bytes=$read, peakAmplitude=$peak (silence)",
                                )
                            }
                        }
                        val copy = readBuffer.copyOf(read)
                        onAudioFrame(copy)
                    } else if (read < 0) {
                        Log.w(TAG, "AudioRecord.read returned error code $read")
                        break
                    }
                }
            } finally {
                releaseRecordQuietly(record)
            }
        }, "ZeroCastAudioCapture").apply {
            isDaemon = true
            start()
        }

        return true
    }

    private fun computePeakAmplitude(pcm16Le: ByteArray, length: Int): Int {
        var peak = 0
        var i = 0
        while (i + 1 < length) {
            val sample = ((pcm16Le[i + 1].toInt() shl 8) or (pcm16Le[i].toInt() and 0xFF)).toShort().toInt()
            val amp = abs(sample)
            if (amp > peak) peak = amp
            i += 2
        }
        return peak
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        val record = audioRecord
        audioRecord = null
        if (record != null) {
            try {
                record.stop()
            } catch (_: Exception) {
            }
        }
        val thread = captureThread
        captureThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(250L)
            } catch (_: Exception) {
            }
        }
        if (record != null) {
            releaseRecordQuietly(record)
        }
        Log.i(TAG, "Internal audio capture stopped")
    }

    private fun releaseRecordQuietly(record: AudioRecord) {
        try {
            if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                record.stop()
            }
        } catch (_: Exception) {
        }
        try {
            record.release()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "AudioCaptureManager"
        const val SAMPLE_RATE = 48_000
        const val CHANNEL_COUNT = 2
        const val BITS_PER_SAMPLE = 16
        // 20 ms per packet = 960 frames * 2 channels * 2 bytes = 3840 bytes (halves TCP mutex contention & stops crackle)
        private const val CHUNK_BYTES = 960 * CHANNEL_COUNT * (BITS_PER_SAMPLE / 8)
    }
}
