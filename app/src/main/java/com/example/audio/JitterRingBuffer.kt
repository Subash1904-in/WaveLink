package com.example.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

data class DecodedAudioPacket(
    val sequence: Long,
    val timestampUs: Long,
    val sampleRateHz: Int,
    val channels: Int,
    val isSilence: Boolean,
    val pcmBytes: ByteArray
)

data class BufferStats(
    val bufferFillMs: Float,
    val jitterMs: Float,
    val packetLossPercent: Float,
    val amplitude: Float,
    val lostPacketCount: Int = 0
)

/**
 * Sequence-ordered jitter buffer for incoming WaveLink PCM packets.
 * Packet header (20 bytes, big-endian):
 *   0..3  : Magic "WLAK"
 *   4..7  : uint32 sequence number
 *   8..15 : int64 timestamp in microseconds
 *   16..17: uint16 sampleRate / 100 (e.g. 480 -> 48000 Hz)
 *   18    : uint8 channels (2)
 *   19    : uint8 flags (bit 0 = silence)
 *   20..N : 16-bit signed little-endian PCM payload
 */
class JitterRingBuffer(
    initialTargetMs: Int = 50,
    private val sampleRateHz: Int = 48000,
    private val channels: Int = 2
) {
    companion object {
        const val HEADER_SIZE = 20
        val MAGIC = byteArrayOf('W'.code.toByte(), 'L'.code.toByte(), 'A'.code.toByte(), 'K'.code.toByte())

        fun parsePacket(data: ByteArray, length: Int): DecodedAudioPacket? {
            if (length < HEADER_SIZE) return null
            if (data[0] != MAGIC[0] || data[1] != MAGIC[1] || data[2] != MAGIC[2] || data[3] != MAGIC[3]) {
                return null
            }
            val bb = ByteBuffer.wrap(data, 4, length - 4).order(ByteOrder.BIG_ENDIAN)
            val seq = bb.int.toLong() and 0xFFFFFFFFL
            val tsUs = bb.long
            val sr = (bb.short.toInt() and 0xFFFF) * 100
            val ch = bb.get().toInt() and 0xFF
            val flags = bb.get().toInt() and 0xFF
            val pcmLen = length - HEADER_SIZE
            val pcm = ByteArray(pcmLen)
            System.arraycopy(data, HEADER_SIZE, pcm, 0, pcmLen)
            return DecodedAudioPacket(
                sequence = seq,
                timestampUs = tsUs,
                sampleRateHz = if (sr > 0) sr else 48000,
                channels = if (ch > 0) ch else 2,
                isSilence = (flags and 0x01) != 0,
                pcmBytes = pcm
            )
        }
    }

    private val lock = Any()
    private val packets = ArrayDeque<DecodedAudioPacket>(96)

    @Volatile
    var targetBufferMs: Int = initialTargetMs
        set(value) {
            field = value.coerceIn(10, 160)
        }

    private var isBuffering: Boolean = true
    private var lastPolledSeq: Long = -1L
    private var lastArrivalNs: Long = 0L
    private var lastSenderTsUs: Long = 0L
    private var jitterEmaMs: Float = 0f
    private var lastAmplitude: Float = 0f

    private var playedWindowCount: Int = 0
    private var lostWindowCount: Int = 0
    private var lostTotalCount: Int = 0
    private var lossPercent: Float = 0f

    private val bytesPerMs: Float = (sampleRateHz * channels * 2) / 1000f

    fun reset() {
        synchronized(lock) {
            packets.clear()
            isBuffering = true
            lastPolledSeq = -1L
            lastArrivalNs = 0L
            lastSenderTsUs = 0L
            jitterEmaMs = 0f
            lastAmplitude = 0f
            playedWindowCount = 0
            lostWindowCount = 0
            lostTotalCount = 0
            lossPercent = 0f
        }
    }

    fun offer(packet: DecodedAudioPacket, arrivalNs: Long = System.nanoTime()) {
        val amp = computeRmsAmplitude(packet.pcmBytes, packet.isSilence)
        synchronized(lock) {
            lastAmplitude = (lastAmplitude * 0.45f) + (amp * 0.55f)

            if (lastArrivalNs != 0L && lastSenderTsUs != 0L) {
                val arrivalDeltaMs = (arrivalNs - lastArrivalNs) / 1_000_000f
                val senderDeltaMs = (packet.timestampUs - lastSenderTsUs) / 1000f
                val transitDiff = abs(arrivalDeltaMs - senderDeltaMs).coerceAtMost(100f)
                jitterEmaMs += (transitDiff - jitterEmaMs) * 0.1f
            }
            lastArrivalNs = arrivalNs
            lastSenderTsUs = packet.timestampUs

            // Drop packets that arrived after their playback window already passed
            if (lastPolledSeq != -1L && packet.sequence <= lastPolledSeq) {
                return
            }

            // Smooth clock-drift compensation: gently blend and trim 1 stereo frame (4 bytes)
            // when buffer exceeds 1.45x target instead of abruptly dropping an entire 5ms packet.
            val currentBytes = bufferedBytesLocked()
            val driftThresholdBytes = (targetBufferMs * 1.45f * bytesPerMs).toInt()
            val frameBytes = channels * 2
            val effectivePacket = if (currentBytes > driftThresholdBytes && packet.pcmBytes.size >= frameBytes * 4) {
                trimOneFrameSmoothly(packet, frameBytes)
            } else {
                packet
            }

            if (packets.isEmpty() || effectivePacket.sequence > packets.last().sequence) {
                packets.addLast(effectivePacket)
            } else {
                val idx = packets.indexOfFirst { it.sequence >= effectivePacket.sequence }
                if (idx >= 0 && packets[idx].sequence != effectivePacket.sequence) {
                    packets.add(idx, effectivePacket)
                }
            }

            // Hard safety ceiling for bursty network spikes: trim oldest if buffer exceeds target * 2.8
            val maxBytes = ((targetBufferMs * 2.8f).coerceAtLeast(40f) * bytesPerMs).toInt()
            var totalBytes = bufferedBytesLocked()
            while (totalBytes > maxBytes && packets.size > 1) {
                val dropped = packets.removeFirst()
                lastPolledSeq = dropped.sequence
                totalBytes -= dropped.pcmBytes.size
            }
        }
    }

    fun pollForPlayback(): ByteArray? {
        synchronized(lock) {
            if (packets.isEmpty()) {
                isBuffering = true
                return null
            }

            if (isBuffering) {
                val prefillBytes = ((targetBufferMs * 0.85f).coerceAtLeast(5f) * bytesPerMs).toInt()
                if (bufferedBytesLocked() < prefillBytes) {
                    return null
                }
                isBuffering = false
            }

            val next = packets.removeFirst()
            if (lastPolledSeq != -1L && next.sequence > lastPolledSeq + 1) {
                val missed = (next.sequence - lastPolledSeq - 1).toInt().coerceAtMost(50)
                lostWindowCount += missed
                lostTotalCount += missed
            }
            lastPolledSeq = next.sequence
            playedWindowCount++
            val total = playedWindowCount + lostWindowCount
            if (total >= 100) {
                lossPercent = (lostWindowCount.toFloat() / total.toFloat()) * 100f
                playedWindowCount = 0
                lostWindowCount = 0
            }
            return next.pcmBytes
        }
    }

    fun snapshotStats(): BufferStats {
        synchronized(lock) {
            val fillMs = bufferedBytesLocked() / bytesPerMs
            return BufferStats(
                bufferFillMs = fillMs,
                jitterMs = jitterEmaMs,
                packetLossPercent = lossPercent,
                amplitude = lastAmplitude,
                lostPacketCount = lostTotalCount
            )
        }
    }

    private fun trimOneFrameSmoothly(packet: DecodedAudioPacket, frameBytes: Int): DecodedAudioPacket {
        val src = packet.pcmBytes
        val newLen = src.size - frameBytes
        val trimmed = src.copyOf(newLen)
        // Average the new final stereo frame with the discarded trailing frame to prevent any step click
        if (newLen >= frameBytes) {
            for (ch in 0 until channels) {
                val offsetNew = newLen - frameBytes + (ch * 2)
                val offsetDiscarded = newLen + (ch * 2)
                val s1 = ((src[offsetNew + 1].toInt() shl 8) or (src[offsetNew].toInt() and 0xFF))
                val s2 = ((src[offsetDiscarded + 1].toInt() shl 8) or (src[offsetDiscarded].toInt() and 0xFF))
                val avg = (s1 + s2) / 2
                trimmed[offsetNew] = (avg and 0xFF).toByte()
                trimmed[offsetNew + 1] = ((avg shr 8) and 0xFF).toByte()
            }
        }
        return packet.copy(pcmBytes = trimmed)
    }

    private fun bufferedBytesLocked(): Int {
        var sum = 0
        for (p in packets) sum += p.pcmBytes.size
        return sum
    }

    private fun computeRmsAmplitude(pcm: ByteArray, isSilence: Boolean): Float {
        if (isSilence || pcm.size < 4) return 0f
        var sumSq = 0.0
        var count = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val norm = sample / 32768.0
            sumSq += norm * norm
            count++
            i += 8
        }
        if (count == 0) return 0f
        val rms = sqrt(sumSq / count).toFloat()
        return (rms * 2.6f).coerceIn(0f, 1f)
    }
}
