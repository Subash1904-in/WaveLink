package com.example.audio

import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

object WavePacketCodec {
    const val HEADER_SIZE = 20
    val MAGIC = byteArrayOf('W'.code.toByte(), 'L'.code.toByte(), 'A'.code.toByte(), 'K'.code.toByte())

    const val RFCOMM_FRAME_CONTROL: Byte = 0x01
    const val RFCOMM_FRAME_AUDIO: Byte = 0x02

    fun encodeAudioPacket(
        sequence: Long,
        timestampUs: Long,
        sampleRateHz: Int,
        channels: Int,
        isSilence: Boolean,
        pcmBytes: ByteArray,
        pcmLength: Int = pcmBytes.size
    ): ByteArray {
        val out = ByteArray(HEADER_SIZE + pcmLength)
        out[0] = MAGIC[0]
        out[1] = MAGIC[1]
        out[2] = MAGIC[2]
        out[3] = MAGIC[3]

        val bb = ByteBuffer.wrap(out, 4, HEADER_SIZE - 4).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(sequence.toInt())
        bb.putLong(timestampUs)
        bb.putShort((sampleRateHz / 100).toShort())
        bb.put(channels.toByte())
        bb.put(if (isSilence) 1 else 0)

        System.arraycopy(pcmBytes, 0, out, HEADER_SIZE, pcmLength)
        return out
    }

    fun writeRfcommFrame(output: DataOutputStream, frameType: Byte, payload: ByteArray, length: Int = payload.size) {
        output.writeByte(frameType.toInt())
        output.writeInt(length)
        output.write(payload, 0, length)
        output.flush()
    }

    fun readRfcommFrame(input: DataInputStream): Pair<Byte, ByteArray>? {
        val frameType = input.readByte()
        val length = input.readInt()
        if (length <= 0 || length > 65536) return null
        val payload = ByteArray(length)
        input.readFully(payload)
        return frameType to payload
    }

    fun computeRmsAmplitude(pcm: ByteArray, length: Int = pcm.size, isSilence: Boolean = false): Float {
        if (isSilence || length < 4) return 0f
        var sumSq = 0.0
        var count = 0
        var i = 0
        while (i + 1 < length) {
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
