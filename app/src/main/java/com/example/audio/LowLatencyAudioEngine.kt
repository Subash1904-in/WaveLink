package com.example.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import com.example.model.LatencyPreset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import kotlin.math.roundToInt

class LowLatencyAudioEngine(private val context: Context) {

    companion object {
        const val SAMPLE_RATE = 48000
        const val CHANNELS = 2
    }

    private val jitterBuffer = JitterRingBuffer(
        initialTargetMs = LatencyPreset.LOW.targetMs,
        sampleRateHz = SAMPLE_RATE,
        channels = CHANNELS
    )

    @Volatile
    var phoneGain: Float = 1.0f
        set(value) {
            field = value.coerceIn(0f, 1.5f)
        }

    @Volatile
    private var running = false

    private var udpSocket: DatagramSocket? = null
    private var remoteAddrCache: InetAddress? = null
    private var receiveJob: Job? = null
    private var playbackJob: Job? = null
    private var punchJob: Job? = null

    val localPort: Int
        get() = udpSocket?.localPort ?: 0

    fun setLatencyPreset(preset: LatencyPreset) {
        jitterBuffer.targetBufferMs = preset.targetMs
    }

    fun prepareSocket(): Int {
        if (udpSocket != null && !udpSocket!!.isClosed) {
            return udpSocket!!.localPort
        }
        val socket = DatagramSocket(null).apply {
            reuseAddress = true
            receiveBufferSize = 256 * 1024
            soTimeout = 200
            bind(InetSocketAddress(0))
        }
        udpSocket = socket
        return socket.localPort
    }

    fun startWifiReceive(
        scope: CoroutineScope,
        remoteIp: String,
        remoteAudioPort: Int,
        preset: LatencyPreset
    ) {
        stopAudioLoopsOnly()
        jitterBuffer.reset()
        jitterBuffer.targetBufferMs = preset.targetMs
        prepareSocket()
        running = true

        val socket = udpSocket ?: return

        punchJob = scope.launch(Dispatchers.IO) {
            val punchPayload = "WL_JOIN".toByteArray(Charsets.UTF_8)
            val addr = runCatching { InetAddress.getByName(remoteIp) }.getOrNull()
            remoteAddrCache = addr
            while (isActive && running && addr != null) {
                try {
                    socket.send(DatagramPacket(punchPayload, punchPayload.size, addr, remoteAudioPort))
                } catch (_: Exception) {
                }
                delay(2000)
            }
        }

        receiveJob = scope.launch(Dispatchers.IO) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val rxBuf = ByteArray(2048)
            val packet = DatagramPacket(rxBuf, rxBuf.size)
            while (isActive && running) {
                try {
                    socket.receive(packet)
                    val decoded = JitterRingBuffer.parsePacket(packet.data, packet.length)
                    if (decoded != null) {
                        jitterBuffer.offer(decoded)
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }

        startPlaybackLoop(scope)
    }

    fun startExternalReceive(
        scope: CoroutineScope,
        preset: LatencyPreset
    ) {
        stopAudioLoopsOnly()
        jitterBuffer.reset()
        jitterBuffer.targetBufferMs = preset.targetMs
        running = true
        startPlaybackLoop(scope)
    }

    fun feedExternalPacket(data: ByteArray, length: Int = data.size) {
        if (!running) return
        val decoded = JitterRingBuffer.parsePacket(data, length) ?: return
        jitterBuffer.offer(decoded)
    }

    fun prepareOutboundUdp(remoteIp: String) {
        prepareSocket()
        remoteAddrCache = runCatching { InetAddress.getByName(remoteIp) }.getOrNull()
    }

    fun sendOutboundUdpPacket(packet: ByteArray, remoteIp: String, remoteAudioPort: Int) {
        try {
            val socket = udpSocket ?: return
            val addr = remoteAddrCache ?: InetAddress.getByName(remoteIp).also { remoteAddrCache = it }
            socket.send(DatagramPacket(packet, packet.size, addr, remoteAudioPort))
        } catch (_: Exception) {
        }
    }

    private fun startPlaybackLoop(scope: CoroutineScope) {
        playbackJob = scope.launch(Dispatchers.IO) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val audioTrack = createLowLatencyTrack()
            if (audioTrack == null) {
                running = false
                return@launch
            }
            try {
                audioTrack.play()
                val silenceFrame = ByteArray(960)
                while (isActive && running) {
                    val pcm = jitterBuffer.pollForPlayback()
                    if (pcm != null) {
                        val gain = phoneGain
                        if (gain != 1.0f) {
                            applyGainInPlace(pcm, gain)
                        }
                        audioTrack.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                    } else {
                        audioTrack.write(silenceFrame, 0, silenceFrame.size, AudioTrack.WRITE_BLOCKING)
                    }
                }
            } catch (_: Exception) {
            } finally {
                try {
                    audioTrack.pause()
                    audioTrack.flush()
                    audioTrack.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    fun snapshotStats(): BufferStats = jitterBuffer.snapshotStats()

    fun stop() {
        stopAudioLoopsOnly()
        remoteAddrCache = null
        try {
            udpSocket?.close()
        } catch (_: Exception) {
        } finally {
            udpSocket = null
        }
    }

    private fun stopAudioLoopsOnly() {
        running = false
        punchJob?.cancel()
        receiveJob?.cancel()
        playbackJob?.cancel()
        punchJob = null
        receiveJob = null
        playbackJob = null
    }

    private fun createLowLatencyTrack(): AudioTrack? {
        val channelMask = AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBufBytes = AudioTrack.getMinBufferSize(SAMPLE_RATE, channelMask, encoding)
            .coerceAtLeast(1920)

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val hwFrames = audioManager?.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
            ?.toIntOrNull()
            ?.coerceAtLeast(128) ?: 240
        val optimalBytes = maxOf(minBufBytes, hwFrames * 4 * 2)

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(channelMask)
            .setEncoding(encoding)
            .build()

        val builder = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setBufferSizeInBytes(optimalBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }

        return try {
            builder.build()
        } catch (_: Exception) {
            null
        }
    }

    private fun applyGainInPlace(pcm: ByteArray, gain: Float) {
        var i = 0
        while (i + 1 < pcm.size) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val scaled = (sample * gain).roundToInt().coerceIn(-32768, 32767)
            pcm[i] = (scaled and 0xFF).toByte()
            pcm[i + 1] = ((scaled shr 8) and 0xFF).toByte()
            i += 2
        }
    }
}
