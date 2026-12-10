package com.example.model

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

enum class TransportMode(val label: String) {
    WIFI("Wi-Fi"),
    BLUETOOTH("Bluetooth")
}

enum class StreamDirection(val label: String, val shortLabel: String) {
    PC_TO_PHONE("PC → Phone", "PC to Phone"),
    PHONE_TO_PC("Phone → PC", "Phone to PC")
}

enum class PhoneAudioSource(val label: String, val subtitle: String) {
    MEDIA_AUDIO("Media Audio", "App & system playback"),
    MICROPHONE("Microphone", "Wireless PC mic")
}

enum class LatencyPreset(
    val label: String,
    val targetMs: Int,
    val subtitle: String
) {
    ULTRA_LOW("Ultra", 15, "15 ms • 5 GHz close"),
    LOW("Low", 30, "30 ms • Responsive"),
    BALANCED("Balanced", 50, "50 ms • Hi-Fi default"),
    STABLE("Studio", 100, "100 ms • Lossless")
}

data class DiscoveredHost(
    val id: String,
    val name: String,
    val ipAddress: String = "",
    val controlPort: Int = 49201,
    val audioPort: Int = 49202,
    val bluetoothAddress: String = "",
    val transport: TransportMode = TransportMode.WIFI,
    val osLabel: String = "Windows PC",
    val isSaved: Boolean = false,
    val lastSeenMs: Long = System.currentTimeMillis()
)

data class BluetoothDeviceItem(
    val name: String,
    val address: String,
    val isConnected: Boolean = false
)

data class WindowsAudioDevice(
    val id: String,
    val name: String,
    val isDefault: Boolean,
    val isPhoneEndpoint: Boolean = false
)

data class WindowsAudioState(
    val masterVolume: Float = 0.75f,
    val isMuted: Boolean = false,
    val activeDeviceId: String = "",
    val activeDeviceName: String = "Default Output",
    val hasVirtualDriver: Boolean = false,
    val phoneOutputActive: Boolean = false,
    val devices: List<WindowsAudioDevice> = emptyList()
)

data class StreamTelemetry(
    val networkRttMs: Float = 0f,
    val bufferFillMs: Float = 0f,
    val jitterMs: Float = 0f,
    val packetLossPercent: Float = 0f,
    val amplitude: Float = 0f,
    val sampleRateHz: Int = 48000,
    val bitrateKbps: Int = 1536,
    val protocolLabel: String = "UDP",
    val packetsTransferred: Long = 0L
) {
    val totalEstimatedLatencyMs: Int
        get() = ((networkRttMs / 2f) + bufferFillMs).toInt().coerceAtLeast(0)
}

sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data class Discovering(val hostCount: Int) : ConnectionState
    data class Connecting(val host: DiscoveredHost) : ConnectionState
    data class ConnectedPaused(val host: DiscoveredHost) : ConnectionState
    data class Streaming(
        val host: DiscoveredHost,
        val direction: StreamDirection = StreamDirection.PC_TO_PHONE,
        val transport: TransportMode = host.transport
    ) : ConnectionState
    data class Error(val message: String, val host: DiscoveredHost? = null) : ConnectionState
}

data class QrPairingPayload(
    val ip: String,
    val controlPort: Int,
    val audioPort: Int,
    val pin: String,
    val name: String
) {
    companion object {
        fun parse(raw: String): QrPairingPayload? {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("wavelink://", ignoreCase = true)) return null
            return try {
                val uri = URI(trimmed)
                val params = (uri.rawQuery ?: "").split('&')
                    .mapNotNull { pair ->
                        val idx = pair.indexOf('=')
                        if (idx <= 0) return@mapNotNull null
                        val key = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8.name())
                        val value = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8.name())
                        key to value
                    }
                    .toMap()
                val ip = params["ip"]?.takeIf { it.isNotBlank() } ?: return null
                val ctrl = params["ctrl"]?.toIntOrNull() ?: 49201
                val audio = params["audio"]?.toIntOrNull() ?: 49202
                val pin = params["pin"]?.takeIf { it.isNotBlank() } ?: ""
                val name = params["name"]?.takeIf { it.isNotBlank() } ?: ip
                QrPairingPayload(
                    ip = ip,
                    controlPort = ctrl,
                    audioPort = audio,
                    pin = pin,
                    name = name
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}
