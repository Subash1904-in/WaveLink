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
import kotlin.math.tanh

class LowLatencyAudioEngine(private val context: Context) {

    companion object {
        const val SAMPLE_RATE = 48000
        const val CHANNELS = 2
    }

    private val jitterBuffer = JitterRingBuffer(
        initialTargetMs = LatencyPreset.BALANCED.targetMs,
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
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            val rxBuf = ByteArray(4096)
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

        // Watchdog + Lossless Auto-Upgrade:
        // 1) If no UDP packets arrive within 1.4s (firewall/NAT), switch to TCP :49203.
        // 2) If UDP exhibits packet loss (>= 3 missed packets or > 0.5% loss), automatically
        //    upgrade to reliable TCP :49203 for crackle-free, lossless PCM delivery.
        tcpFallbackJob = scope.launch(Dispatchers.IO) {
            delay(1400)
            var shouldUpgradeToTcp = (receivedPackets == 0L)
            while (!shouldUpgradeToTcp && isActive && running && activeProtocolLabel == "UDP") {
                val stats = jitterBuffer.snapshotStats()
                if (stats.lostPacketCount >= 3 || (receivedPackets >= 50L && stats.packetLossPercent > 0.5f)) {
                    shouldUpgradeToTcp = true
                    break
                }
                delay(500)
            }
            if (!isActive || !running || !shouldUpgradeToTcp) return@launch

            var tcpSock: Socket? = null
            try {
                tcpSock = Socket().apply {
                    tcpNoDelay = true
                    receiveBufferSize = 256 * 1024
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

                // Stop redundant UDP loops once TCP stream is active
                punchJob?.cancel()
                receiveJob?.cancel()

                val input = DataInputStream(BufferedInputStream(tcpSock.getInputStream(), 64 * 1024))
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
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
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            val audioTrack = createLowLatencyTrack(jitterBuffer.targetBufferMs)
            if (audioTrack == null) {
                running = false
                return@launch
            }
            try {
                audioTrack.play()
                val plcFrame = ByteArray(960)
                var lastLeftSample = 0f
                var lastRightSample = 0f
                var wasUnderrun = false

                while (isActive && running) {
                    val pcm = jitterBuffer.pollForPlayback()
                    if (pcm != null && pcm.size >= 4) {
                        val gain = phoneGain
                        if (gain != 1.0f) {
                            applyGainInPlace(pcm, gain)
                        }
                        if (wasUnderrun) {
                            applyFadeInInPlace(pcm, fadeFrames = 96)
                            wasUnderrun = false
                        }
                        val tailIdx = pcm.size - 4
                        lastLeftSample = readSample(pcm, tailIdx).toFloat()
                        lastRightSample = readSample(pcm, tailIdx + 2).toFloat()
                        audioTrack.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                    } else {
                        wasUnderrun = true
                        fillPlcDecayFrame(plcFrame, lastLeftSample, lastRightSample) { l, r ->
                            lastLeftSample = l
                            lastRightSample = r
                        }
                        audioTrack.write(plcFrame, 0, plcFrame.size, AudioTrack.WRITE_BLOCKING)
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

    private fun createLowLatencyTrack(targetBufferMs: Int): AudioTrack? {
        val channelMask = AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBufBytes = AudioTrack.getMinBufferSize(SAMPLE_RATE, channelMask, encoding)
            .coerceAtLeast(3840)

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val hwFrames = audioManager?.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
            ?.toIntOrNull()
            ?.coerceAtLeast(192) ?: 240
        // Generous HAL ring buffer prevents AudioMixer starvation clicks during GC or UI redraws
        val halTargetBytes = (targetBufferMs * 192).coerceIn(16384, 65536)
        val optimalBytes = maxOf(minBufBytes * 2, hwFrames * 4 * 8, halTargetBytes)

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
            val perfMode = if (targetBufferMs < 40) {
                AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
            } else {
                AudioTrack.PERFORMANCE_MODE_NONE
            }
            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(optimalBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(perfMode)
                    .build()
            }.getOrNull()
            if (track != null && track.state == AudioTrack.STATE_INITIALIZED) {
                return track
            }
            track?.release()
        }

        return try {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(optimalBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (_: Exception) {
            null
        }
    }

    private fun readSample(pcm: ByteArray, offset: Int): Int {
        val lo = pcm[offset].toInt() and 0xFF
        val hi = pcm[offset + 1].toInt()
        return (hi shl 8) or lo
    }

    private fun writeSample(pcm: ByteArray, offset: Int, sample: Int) {
        val clamped = sample.coerceIn(-32768, 32767)
        pcm[offset] = (clamped and 0xFF).toByte()
        pcm[offset + 1] = ((clamped shr 8) and 0xFF).toByte()
    }

    private fun applyFadeInInPlace(pcm: ByteArray, fadeFrames: Int) {
        val totalFrames = pcm.size / 4
        val rampFrames = minOf(fadeFrames, totalFrames)
        if (rampFrames <= 0) return
        for (frame in 0 until rampFrames) {
            val factor = frame.toFloat() / rampFrames.toFloat()
            val idx = frame * 4
            val l = (readSample(pcm, idx) * factor).roundToInt()
            val r = (readSample(pcm, idx + 2) * factor).roundToInt()
            writeSample(pcm, idx, l)
            writeSample(pcm, idx + 2, r)
        }
    }

    private inline fun fillPlcDecayFrame(
        frame: ByteArray,
        startLeft: Float,
        startRight: Float,
        onFinish: (Float, Float) -> Unit
    ) {
        var l = startLeft
        var r = startRight
        var idx = 0
        while (idx + 3 < frame.size) {
            l *= 0.96f
            r *= 0.96f
            writeSample(frame, idx, l.roundToInt())
            writeSample(frame, idx + 2, r.roundToInt())
            idx += 4
        }
        onFinish(if (kotlin.math.abs(l) < 1f) 0f else l, if (kotlin.math.abs(r) < 1f) 0f else r)
    }

    private fun applyGainInPlace(pcm: ByteArray, gain: Float) {
        var i = 0
        while (i + 1 < pcm.size) {
            val sample = readSample(pcm, i) / 32768.0
            var scaled = sample * gain
            // Soft-knee limiting above 0.95 prevents digital clipping distortion at >100% phone gain
            val absVal = kotlin.math.abs(scaled)
            if (absVal > 0.95) {
                val excess = (absVal - 0.95) / 0.05
                val limited = 0.95 + 0.05 * tanh(excess)
                scaled = if (scaled < 0) -limited else limited
            }
            val pcmOut = (scaled * 32767.0).roundToInt().coerceIn(-32768, 32767)
            writeSample(pcm, i, pcmOut)
            i += 2
        }
    }
}
