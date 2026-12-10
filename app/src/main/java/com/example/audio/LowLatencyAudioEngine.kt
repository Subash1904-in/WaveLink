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
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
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

    @Volatile
    var receivedPackets: Long = 0L
        private set

    @Volatile
    var activeProtocolLabel: String = "UDP"
        private set

    private var udpSocket: DatagramSocket? = null
    private var tcpAudioSocket: Socket? = null
    private var remoteAddrCache: InetAddress? = null
    private var receiveJob: Job? = null
    private var tcpFallbackJob: Job? = null
    private var playbackJob: Job? = null
    private var punchJob: Job? = null

    val localPort: Int
        get() = udpSocket?.localPort ?: 0

    fun setLatencyPreset(preset: LatencyPreset) {
        jitterBuffer.targetBufferMs = preset.targetMs
    }

    suspend fun prepareSocket(): Int = withContext(Dispatchers.IO) {
        val existing = udpSocket
        if (existing != null && !existing.isClosed) {
            return@withContext existing.localPort
        }
        val socket = DatagramSocket(null).apply {
            reuseAddress = true
            receiveBufferSize = 256 * 1024
            soTimeout = 200
            bind(InetSocketAddress(0))
        }
        udpSocket = socket
        socket.localPort
    }

    suspend fun startWifiReceive(
        scope: CoroutineScope,
        remoteIp: String,
        remoteAudioPort: Int,
        remoteTcpAudioPort: Int,
        pin: String,
        preset: LatencyPreset,
        onFallbackToTcp: suspend () -> Unit
    ) {
        stopAudioLoopsOnly()
        jitterBuffer.reset()
        jitterBuffer.targetBufferMs = preset.targetMs
        receivedPackets = 0L
        activeProtocolLabel = "UDP"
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
                delay(1500)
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
                        receivedPackets++
                        jitterBuffer.offer(decoded)
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }

        // Watchdog: if no UDP packets arrive within 1.4s (e.g., Windows Firewall / router blocks UDP),
        // seamlessly fall back to TCP audio stream on remoteTcpAudioPort.
        tcpFallbackJob = scope.launch(Dispatchers.IO) {
            delay(1400)
            if (!isActive || !running || receivedPackets > 0L) return@launch

            var tcpSock: Socket? = null
            try {
                tcpSock = Socket().apply {
                    tcpNoDelay = true
                    receiveBufferSize = 128 * 1024
                    soTimeout = 4000
                    connect(InetSocketAddress(remoteIp, remoteTcpAudioPort), 3500)
                }
                tcpAudioSocket = tcpSock
                val out = OutputStreamWriter(tcpSock.getOutputStream(), Charsets.UTF_8)
                val handshake = JSONObject().apply {
                    put("pin", pin)
                    put("direction", "PC_TO_PHONE")
                }.toString()
                out.write(handshake)
                out.write("\n")
                out.flush()

                activeProtocolLabel = "TCP"
                onFallbackToTcp()

                val input = DataInputStream(BufferedInputStream(tcpSock.getInputStream(), 32 * 1024))
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                while (isActive && running) {
                    val frameLen = try {
                        input.readInt()
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    if (frameLen <= 0 || frameLen > 65536) break
                    val buf = ByteArray(frameLen)
                    input.readFully(buf)
                    val decoded = JitterRingBuffer.parsePacket(buf, buf.size)
                    if (decoded != null) {
                        receivedPackets++
                        jitterBuffer.offer(decoded)
                    }
                }
            } catch (_: Exception) {
            } finally {
                try {
                    tcpSock?.close()
                } catch (_: Exception) {
                }
                if (tcpAudioSocket === tcpSock) {
                    tcpAudioSocket = null
                }
            }
        }

        startPlaybackLoop(scope)
    }

    fun startExternalReceive(
        scope: CoroutineScope,
        preset: LatencyPreset,
        protocolLabel: String = "BT"
    ) {
        stopAudioLoopsOnly()
        jitterBuffer.reset()
        jitterBuffer.targetBufferMs = preset.targetMs
        receivedPackets = 0L
        activeProtocolLabel = protocolLabel
        running = true
        startPlaybackLoop(scope)
    }

    fun feedExternalPacket(data: ByteArray, length: Int = data.size) {
        if (!running) return
        val decoded = JitterRingBuffer.parsePacket(data, length) ?: return
        receivedPackets++
        jitterBuffer.offer(decoded)
    }

    suspend fun prepareOutboundUdp(remoteIp: String) = withContext(Dispatchers.IO) {
        prepareSocket()
        remoteAddrCache = runCatching { InetAddress.getByName(remoteIp) }.getOrNull()
    }

    suspend fun sendOutboundUdpPacket(packet: ByteArray, remoteIp: String, remoteAudioPort: Int) {
        withContext(Dispatchers.IO) {
            try {
                val socket = udpSocket ?: return@withContext
                val addr = remoteAddrCache ?: InetAddress.getByName(remoteIp).also { remoteAddrCache = it }
                socket.send(DatagramPacket(packet, packet.size, addr, remoteAudioPort))
            } catch (_: Exception) {
            }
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
        tcpFallbackJob?.cancel()
        playbackJob?.cancel()
        punchJob = null
        receiveJob = null
        tcpFallbackJob = null
        playbackJob = null
        try {
            tcpAudioSocket?.close()
        } catch (_: Exception) {
        } finally {
            tcpAudioSocket = null
        }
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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val lowLatency = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(optimalBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build()
            }.getOrNull()
            if (lowLatency != null && lowLatency.state == AudioTrack.STATE_INITIALIZED) {
                return lowLatency
            }
            lowLatency?.release()
        }

        return try {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(optimalBytes * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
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
