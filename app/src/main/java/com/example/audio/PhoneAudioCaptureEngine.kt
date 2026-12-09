package com.example.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import com.example.model.PhoneAudioSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Captures either Android internal media playback (AudioPlaybackCapture, API 29+)
 * or the phone microphone (AudioRecord) at 48 kHz 16-bit PCM and emits 5 ms WLAK frames.
 */
class PhoneAudioCaptureEngine {

    companion object {
        const val SAMPLE_RATE = 48000
        const val CHANNELS = 2
        const val FRAME_SAMPLES = 240 // 5 ms @ 48 kHz
        const val STEREO_FRAME_BYTES = FRAME_SAMPLES * CHANNELS * 2 // 960 bytes
        const val MONO_FRAME_BYTES = FRAME_SAMPLES * 2 // 480 bytes
    }

    private var captureJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var activeProjection: MediaProjection? = null

    @Volatile
    private var running = false

    @Volatile
    var latestAmplitude: Float = 0f
        private set

    private var sequenceNumber: Long = 0L

    @SuppressLint("MissingPermission")
    fun start(
        scope: CoroutineScope,
        source: PhoneAudioSource,
        mediaProjection: MediaProjection?,
        onPacketReady: suspend (ByteArray) -> Unit,
        onError: (String) -> Unit
    ) {
        stop()

        val formatStereo = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        var isMonoInput = false
        val record: AudioRecord? = when (source) {
            PhoneAudioSource.MEDIA_AUDIO -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    onError("Phone media audio capture requires Android 10+. Switch to Microphone source.")
                    return
                }
                if (mediaProjection == null) {
                    onError("Media projection consent is required to capture phone playback audio.")
                    return
                }
                activeProjection = mediaProjection
                val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(STEREO_FRAME_BYTES * 4)

                AudioRecord.Builder()
                    .setAudioFormat(formatStereo)
                    .setBufferSizeInBytes(minBuf)
                    .setAudioPlaybackCaptureConfig(captureConfig)
                    .build()
            }

            PhoneAudioSource.MICROPHONE -> {
                val minStereo = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val stereoAttempt = if (minStereo > 0) {
                    runCatching {
                        AudioRecord(
                            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                            SAMPLE_RATE,
                            AudioFormat.CHANNEL_IN_STEREO,
                            AudioFormat.ENCODING_PCM_16BIT,
                            maxOf(minStereo, STEREO_FRAME_BYTES * 4)
                        )
                    }.getOrNull()?.takeIf { it.state == AudioRecord.STATE_INITIALIZED }
                } else {
                    null
                }

                if (stereoAttempt != null) {
                    stereoAttempt
                } else {
                    isMonoInput = true
                    val minMono = AudioRecord.getMinBufferSize(
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                    ).coerceAtLeast(MONO_FRAME_BYTES * 4)
                    AudioRecord(
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minMono
                    )
                }
            }
        }

        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            record?.release()
            onError("Unable to initialize Android audio capture for ${source.label}.")
            return
        }

        audioRecord = record
        running = true
        sequenceNumber = 0L

        captureJob = scope.launch(Dispatchers.IO) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                record.startRecording()
                val monoBuf = ByteArray(MONO_FRAME_BYTES)
                val stereoBuf = ByteArray(STEREO_FRAME_BYTES)

                while (isActive && running) {
                    val readBytes = if (isMonoInput) {
                        val r = record.read(monoBuf, 0, MONO_FRAME_BYTES, AudioRecord.READ_BLOCKING)
                        if (r > 0) {
                            duplicateMonoToStereo(monoBuf, r, stereoBuf)
                            r * 2
                        } else {
                            r
                        }
                    } else {
                        record.read(stereoBuf, 0, STEREO_FRAME_BYTES, AudioRecord.READ_BLOCKING)
                    }

                    if (readBytes <= 0) continue

                    val amp = WavePacketCodec.computeRmsAmplitude(stereoBuf, readBytes)
                    latestAmplitude = (latestAmplitude * 0.4f) + (amp * 0.6f)
                    val isSilence = amp < 0.002f
                    val packet = WavePacketCodec.encodeAudioPacket(
                        sequence = ++sequenceNumber,
                        timestampUs = System.nanoTime() / 1000L,
                        sampleRateHz = SAMPLE_RATE,
                        channels = CHANNELS,
                        isSilence = isSilence,
                        pcmBytes = stereoBuf,
                        pcmLength = readBytes
                    )
                    onPacketReady(packet)
                }
            } catch (e: Exception) {
                if (running) {
                    onError(e.localizedMessage ?: "Phone audio capture interrupted.")
                }
            } finally {
                latestAmplitude = 0f
                releaseResources()
            }
        }
    }

    fun stop() {
        running = false
        captureJob?.cancel()
        captureJob = null
        latestAmplitude = 0f
        releaseResources()
    }

    private fun releaseResources() {
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null

        try {
            activeProjection?.stop()
        } catch (_: Exception) {
        }
        activeProjection = null
    }

    private fun duplicateMonoToStereo(mono: ByteArray, monoBytes: Int, stereoOut: ByteArray) {
        var inIdx = 0
        var outIdx = 0
        while (inIdx + 1 < monoBytes && outIdx + 3 < stereoOut.size) {
            val lo = mono[inIdx]
            val hi = mono[inIdx + 1]
            stereoOut[outIdx] = lo
            stereoOut[outIdx + 1] = hi
            stereoOut[outIdx + 2] = lo
            stereoOut[outIdx + 3] = hi
            inIdx += 2
            outIdx += 4
        }
    }
}
