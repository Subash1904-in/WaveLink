package com.example

import com.example.audio.DecodedAudioPacket
import com.example.audio.JitterRingBuffer
import com.example.model.QrPairingPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WaveLinkCoreTest {

    private fun buildPacket(seq: Int, tsUs: Long, pcmValue: Short): ByteArray {
        val pcmBytes = 960
        val bb = ByteBuffer.allocate(JitterRingBuffer.HEADER_SIZE + pcmBytes).order(ByteOrder.BIG_ENDIAN)
        bb.put('W'.code.toByte())
        bb.put('L'.code.toByte())
        bb.put('A'.code.toByte())
        bb.put('K'.code.toByte())
        bb.putInt(seq)
        bb.putLong(tsUs)
        bb.putShort(480)
        bb.put(2)
        bb.put(0)

        val pcmBb = ByteBuffer.allocate(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        repeat(pcmBytes / 2) { pcmBb.putShort(pcmValue) }
        bb.put(pcmBb.array())
        return bb.array()
    }

    @Test
    fun `parses valid WLAK binary packet and rejects invalid magic`() {
        val raw = buildPacket(seq = 42, tsUs = 123456L, pcmValue = 1000)
        val parsed = JitterRingBuffer.parsePacket(raw, raw.size)
        assertNotNull(parsed)
        assertEquals(42L, parsed!!.sequence)
        assertEquals(48000, parsed.sampleRateHz)
        assertEquals(2, parsed.channels)
        assertEquals(960, parsed.pcmBytes.size)

        val corrupt = raw.copyOf().apply { this[0] = 'X'.code.toByte() }
        assertNull(JitterRingBuffer.parsePacket(corrupt, corrupt.size))
    }

    @Test
    fun `reorders out-of-order packets and measures amplitude`() {
        val buffer = JitterRingBuffer(initialTargetMs = 10)
        val p1 = JitterRingBuffer.parsePacket(buildPacket(1, 5000L, 12000), 980)!!
        val p2 = JitterRingBuffer.parsePacket(buildPacket(2, 10000L, 12000), 980)!!
        val p3 = JitterRingBuffer.parsePacket(buildPacket(3, 15000L, 12000), 980)!!

        buffer.offer(p1, 1_000_000L)
        buffer.offer(p3, 11_000_000L)
        buffer.offer(p2, 12_000_000L)

        val stats = buffer.snapshotStats()
        assertTrue(stats.amplitude > 0.2f)
        assertTrue(stats.bufferFillMs >= 14f)

        assertNotNull(buffer.pollForPlayback())
        assertNotNull(buffer.pollForPlayback())
    }

    @Test
    fun `parses valid wavelink QR pairing URI and rejects non-wavelink URIs`() {
        val uri = "wavelink://pair?ip=192.168.1.55&ctrl=49201&audio=49202&pin=839201&name=STUDIO-PC"
        val parsed = QrPairingPayload.parse(uri)
        assertNotNull(parsed)
        assertEquals("192.168.1.55", parsed!!.ip)
        assertEquals(49201, parsed.controlPort)
        assertEquals(49202, parsed.audioPort)
        assertEquals("839201", parsed.pin)
        assertEquals("STUDIO-PC", parsed.name)

        assertNull(QrPairingPayload.parse("https://example.com"))
    }
}
