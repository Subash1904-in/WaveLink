package com.example.network

import android.os.Build
import android.os.SystemClock
import com.example.model.DiscoveredHost
import com.example.model.WindowsAudioDevice
import com.example.model.WindowsAudioState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket

sealed interface ControlEvent {
    data class Authenticated(
        val hostName: String,
        val audioState: WindowsAudioState,
        val audioTcpPort: Int = 49203
    ) : ControlEvent
    data class AuthFailed(val reason: String) : ControlEvent
    data class StateUpdated(val audioState: WindowsAudioState) : ControlEvent
    data class RttMeasured(val rttMs: Float) : ControlEvent
    data class Disconnected(val reason: String?) : ControlEvent
}

class WaveControlClient {

    private var socket: Socket? = null
    private var writer: BufferedWriter? = null
    private var readerJob: Job? = null
    private var pingJob: Job? = null
    private val sendMutex = Mutex()

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    fun connect(
        scope: CoroutineScope,
        host: DiscoveredHost,
        pin: String,
        localUdpPort: Int,
        onEvent: (ControlEvent) -> Unit
    ) {
        disconnect(notify = false, onEvent = null)

        readerJob = scope.launch(Dispatchers.IO) {
            var disconnectReason: String? = null
            try {
                val tcpSocket = Socket().apply {
                    tcpNoDelay = true
                    soTimeout = 0
                    connect(InetSocketAddress(host.ipAddress, host.controlPort), 4500)
                }
                socket = tcpSocket
                writer = BufferedWriter(OutputStreamWriter(tcpSocket.getOutputStream(), Charsets.UTF_8))
                val reader = BufferedReader(InputStreamReader(tcpSocket.getInputStream(), Charsets.UTF_8))

                // Send HELLO handshake
                val hello = JSONObject().apply {
                    put("type", "HELLO")
                    put("pin", pin)
                    put("clientName", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                    put("udpPort", localUdpPort)
                }
                sendJson(hello)

                // Wait for first line (WELCOME or AUTH_ERROR)
                val firstLine = reader.readLine()
                if (firstLine == null) {
                    onEvent(ControlEvent.AuthFailed("Host closed connection during handshake"))
                    return@launch
                }

                val firstJson = JSONObject(firstLine)
                when (firstJson.optString("type")) {
                    "WELCOME" -> {
                        _isConnected.value = true
                        val state = parseAudioState(firstJson)
                        val resolvedName = firstJson.optString("hostName").ifBlank { host.name }
                        val audioTcpPort = firstJson.optInt("audioTcpPort", host.controlPort + 2)
                        onEvent(ControlEvent.Authenticated(resolvedName, state, audioTcpPort))

                        // Start RTT ping loop
                        pingJob = launch {
                            while (isActive && _isConnected.value) {
                                val ping = JSONObject().apply {
                                    put("type", "PING")
                                    put("ts", SystemClock.elapsedRealtimeNanos())
                                }
                                sendJson(ping)
                                delay(1000)
                            }
                        }
                    }

                    "AUTH_ERROR" -> {
                        val reason = firstJson.optString("message").ifBlank { "Invalid pairing PIN" }
                        onEvent(ControlEvent.AuthFailed(reason))
                        return@launch
                    }

                    else -> {
                        onEvent(ControlEvent.AuthFailed("Unexpected response from desktop companion"))
                        return@launch
                    }
                }

                // Read loop
                while (isActive) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    try {
                        val msg = JSONObject(line)
                        when (msg.optString("type")) {
                            "STATE" -> onEvent(ControlEvent.StateUpdated(parseAudioState(msg)))
                            "PONG" -> {
                                val sentNs = msg.optLong("ts", 0L)
                                if (sentNs > 0L) {
                                    val rttMs = ((SystemClock.elapsedRealtimeNanos() - sentNs) / 1_000_000f)
                                        .coerceIn(0.2f, 500f)
                                    onEvent(ControlEvent.RttMeasured(rttMs))
                                }
                            }
                        }
                    } catch (_: Exception) {
                        // Ignore malformed line
                    }
                }
            } catch (e: Exception) {
                disconnectReason = e.localizedMessage ?: "Connection lost"
            } finally {
                val wasConnected = _isConnected.value
                cleanupResources()
                if (wasConnected || disconnectReason != null) {
                    onEvent(ControlEvent.Disconnected(disconnectReason))
                }
            }
        }
    }

    suspend fun sendStartStream(
        localUdpPort: Int,
        direction: com.example.model.StreamDirection = com.example.model.StreamDirection.PC_TO_PHONE
    ) {
        sendJson(JSONObject().apply {
            put("type", "START_STREAM")
            put("udpPort", localUdpPort)
            put("direction", direction.name)
        })
    }

    suspend fun sendAudioTransportMode(mode: String) {
        sendJson(JSONObject().apply {
            put("type", "AUDIO_TRANSPORT")
            put("mode", mode)
        })
    }

    suspend fun sendStopStream() {
        sendJson(JSONObject().apply {
            put("type", "STOP_STREAM")
        })
    }

    suspend fun sendSetVolume(volume: Float) {
        sendJson(JSONObject().apply {
            put("type", "SET_VOLUME")
            put("volume", volume.coerceIn(0f, 1f).toDouble())
        })
    }

    suspend fun sendSetMute(muted: Boolean) {
        sendJson(JSONObject().apply {
            put("type", "SET_MUTE")
            put("muted", muted)
        })
    }

    suspend fun sendSetDevice(deviceId: String) {
        sendJson(JSONObject().apply {
            put("type", "SET_DEVICE")
            put("deviceId", deviceId)
        })
    }

    fun disconnect(notify: Boolean = false, onEvent: ((ControlEvent) -> Unit)? = null) {
        pingJob?.cancel()
        pingJob = null
        readerJob?.cancel()
        readerJob = null
        cleanupResources()
        if (notify) {
            onEvent?.invoke(ControlEvent.Disconnected(null))
        }
    }

    private suspend fun sendJson(json: JSONObject) {
        val payload = json.toString()
        withContext(Dispatchers.IO) {
            sendMutex.withLock {
                sendRawLocked(payload)
            }
        }
    }

    private fun sendRawLocked(line: String) {
        try {
            val w = writer ?: return
            w.write(line)
            w.write("\n")
            w.flush()
        } catch (_: Exception) {
        }
    }

    private fun cleanupResources() {
        _isConnected.value = false
        try {
            writer?.close()
        } catch (_: Exception) {
        }
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        writer = null
        socket = null
    }

    private fun parseAudioState(json: JSONObject): WindowsAudioState {
        val vol = json.optDouble("volume", 0.75).toFloat().coerceIn(0f, 1f)
        val muted = json.optBoolean("muted", false)
        val activeId = json.optString("activeDeviceId", "")
        val hasVirtualDriver = json.optBoolean("hasVirtualDriver", false)
        val phoneOutputActive = json.optBoolean("phoneOutputActive", false)
        val devicesArr = json.optJSONArray("devices") ?: JSONArray()
        val devices = buildList {
            for (i in 0 until devicesArr.length()) {
                val obj = devicesArr.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                val name = obj.optString("name")
                if (id.isNotBlank() && name.isNotBlank()) {
                    add(
                        WindowsAudioDevice(
                            id = id,
                            name = name,
                            isDefault = obj.optBoolean("isDefault", false),
                            isPhoneEndpoint = obj.optBoolean("isPhoneEndpoint", false) || id == "wavelink://phone-wifi"
                        )
                    )
                }
            }
        }
        val activeName = devices.firstOrNull { it.id == activeId }?.name
            ?: devices.firstOrNull { it.isDefault }?.name
            ?: "Default Output"

        return WindowsAudioState(
            masterVolume = vol,
            isMuted = muted,
            activeDeviceId = activeId,
            activeDeviceName = activeName,
            hasVirtualDriver = hasVirtualDriver,
            phoneOutputActive = phoneOutputActive,
            devices = devices
        )
    }
}
