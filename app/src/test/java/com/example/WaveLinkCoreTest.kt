package com.example

import com.example.audio.JitterRingBuffer
import com.example.audio.WavePacketCodec
import com.example.model.QrPairingPayload
import com.example.model.StreamTelemetry
import com.example.model.WindowsAudioDevice
import com.example.model.WindowsAudioState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WaveLinkCoreTest {

    private fun buildPacket(seq: Int, tsUs: Long, pcmValue: Short): ByteArray {
        val pcmBb = ByteBuffer.allocate(960).order(ByteOrder.LITTLE_ENDIAN)
        repeat(480) { pcmBb.putShort(pcmValue) }
        return WavePacketCodec.encodeAudioPacket(
            sequence = seq.toLong(),
            timestampUs = tsUs,
            sampleRateHz = 48000,
            channels = 2,
            isSilence = false,
            pcmBytes = pcmBb.array()
        )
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

        val p4 = JitterRingBuffer.parsePacket(buildPacket(4, 20000L, 12000), 980)!!
        buffer.offer(p4, 17_000_000L)
        assertNotNull(buffer.pollForPlayback())
    }

    @Test
    fun `round trips RFCOMM multiplexed control and audio frames`() {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        val ctrlBytes = """{"type":"PING","ts":999}""".toByteArray(Charsets.UTF_8)
        val audioBytes = buildPacket(seq = 7, tsUs = 5000L, pcmValue = 2500)

        WavePacketCodec.writeRfcommFrame(dos, WavePacketCodec.RFCOMM_FRAME_CONTROL, ctrlBytes)
        WavePacketCodec.writeRfcommFrame(dos, WavePacketCodec.RFCOMM_FRAME_AUDIO, audioBytes)

        val dis = DataInputStream(ByteArrayInputStream(baos.toByteArray()))
        val frame1 = WavePacketCodec.readRfcommFrame(dis)
        val frame2 = WavePacketCodec.readRfcommFrame(dis)

        assertNotNull(frame1)
        assertNotNull(frame2)
        assertEquals(WavePacketCodec.RFCOMM_FRAME_CONTROL, frame1!!.first)
        assertArrayEquals(ctrlBytes, frame1.second)
        assertEquals(WavePacketCodec.RFCOMM_FRAME_AUDIO, frame2!!.first)
        assertArrayEquals(audioBytes, frame2.second)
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

    @Test
    fun `tracks connected wifi phone as windows output device and telemetry protocol`() {
        val phoneDevice = WindowsAudioDevice(
            id = "wavelink://phone-wifi",
            name = "Phone: Pixel 8 (WaveLink Wi-Fi)",
            isDefault = true,
            isPhoneEndpoint = true
        )
        val speakerDevice = WindowsAudioDevice(
            id = "{0.0.0.00000000}.{abc}",
            name = "Speakers (Realtek Audio)",
            isDefault = false,
            isPhoneEndpoint = false
        )
        val state = WindowsAudioState(
            activeDeviceId = phoneDevice.id,
            activeDeviceName = phoneDevice.name,
            hasVirtualDriver = true,
            phoneOutputActive = true,
            devices = listOf(phoneDevice, speakerDevice)
        )
        assertTrue(state.phoneOutputActive)
        assertTrue(state.devices.first().isPhoneEndpoint)
        assertFalse(state.devices.last().isPhoneEndpoint)

        val tele = StreamTelemetry(networkRttMs = 10f, bufferFillMs = 20f, protocolLabel = "TCP", packetsTransferred = 150L)
        assertEquals("TCP", tele.protocolLabel)
        assertEquals(150L, tele.packetsTransferred)
        assertEquals(25, tele.totalEstimatedLatencyMs)
    }
}
