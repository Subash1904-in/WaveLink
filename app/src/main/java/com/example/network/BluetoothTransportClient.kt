package com.example.network

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.example.audio.WavePacketCodec
import com.example.model.BluetoothDeviceItem
import com.example.model.DiscoveredHost
import com.example.model.StreamDirection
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
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID

class BluetoothTransportClient(private val context: Context) {

    companion object {
        val WAVELINK_RFCOMM_UUID: UUID = UUID.fromString("7e6b2a10-4c9d-4e8a-9c31-8b5e2140a1b2")
    }

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private var socket: BluetoothSocket? = null
    private var dataOut: DataOutputStream? = null
    private var readerJob: Job? = null
    private var pingJob: Job? = null
    private val writeMutex = Mutex()

    fun isBluetoothAvailable(): Boolean = adapter != null

    fun isBluetoothEnabled(): Boolean = adapter?.isEnabled == true

    fun hasConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    @SuppressLint("MissingPermission")
    fun getBondedDevices(): List<BluetoothDeviceItem> {
        val btAdapter = adapter ?: return emptyList()
        if (!hasConnectPermission() || !btAdapter.isEnabled) return emptyList()
        return try {
            btAdapter.bondedDevices.orEmpty().map { dev ->
                BluetoothDeviceItem(
                    name = dev.name ?: dev.address,
                    address = dev.address
                )
            }.sortedBy { it.name.lowercase() }
        } catch (_: SecurityException) {
            emptyList()
        }
    }

    @SuppressLint("MissingPermission")
    fun connect(
        scope: CoroutineScope,
        host: DiscoveredHost,
        pin: String,
        onControlEvent: (ControlEvent) -> Unit,
        onAudioPacket: (ByteArray) -> Unit
    ) {
        disconnect()
        val btAdapter = adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            onControlEvent(ControlEvent.AuthFailed("Bluetooth is disabled on this device."))
            return
        }
        if (!hasConnectPermission()) {
            onControlEvent(ControlEvent.AuthFailed("Bluetooth permission is required."))
            return
        }

        readerJob = scope.launch(Dispatchers.IO) {
            var disconnectReason: String? = null
            try {
                val device = btAdapter.getRemoteDevice(host.bluetoothAddress)
                try {
                    if (btAdapter.isDiscovering) btAdapter.cancelDiscovery()
                } catch (_: SecurityException) {
                }

                val btSocket = device.createRfcommSocketToServiceRecord(WAVELINK_RFCOMM_UUID)
                btSocket.connect()
                socket = btSocket

                val input = DataInputStream(BufferedInputStream(btSocket.inputStream, 32 * 1024))
                val output = DataOutputStream(BufferedOutputStream(btSocket.outputStream, 16 * 1024))
                dataOut = output

                val hello = JSONObject().apply {
                    put("type", "HELLO")
                    put("pin", pin)
                    put("clientName", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                    put("transport", "BLUETOOTH")
                }
                writeFrameLocked(WavePacketCodec.RFCOMM_FRAME_CONTROL, hello.toString().toByteArray(Charsets.UTF_8))

                // Read first control frame (WELCOME or AUTH_ERROR)
                val firstFrame = WavePacketCodec.readRfcommFrame(input)
                if (firstFrame == null || firstFrame.first != WavePacketCodec.RFCOMM_FRAME_CONTROL) {
                    onControlEvent(ControlEvent.AuthFailed("Desktop companion did not respond over Bluetooth."))
                    return@launch
                }

                val firstJson = JSONObject(String(firstFrame.second, Charsets.UTF_8))
                when (firstJson.optString("type")) {
                    "WELCOME" -> {
                        _isConnected.value = true
                        val state = parseAudioState(firstJson)
                        val resolvedName = firstJson.optString("hostName").ifBlank { host.name }
                        onControlEvent(ControlEvent.Authenticated(resolvedName, state))

                        pingJob = launch {
                            while (isActive && _isConnected.value) {
                                val ping = JSONObject().apply {
                                    put("type", "PING")
                                    put("ts", SystemClock.elapsedRealtimeNanos())
                                }
                                sendControlJson(ping)
                                delay(1200)
                            }
                        }
                    }

                    "AUTH_ERROR" -> {
                        val reason = firstJson.optString("message").ifBlank { "Invalid pairing PIN" }
                        onControlEvent(ControlEvent.AuthFailed(reason))
                        return@launch
                    }

                    else -> {
                        onControlEvent(ControlEvent.AuthFailed("Unexpected Bluetooth handshake response."))
                        return@launch
                    }
                }

                // Multiplexed frame loop (control + audio)
                while (isActive) {
                    val frame = WavePacketCodec.readRfcommFrame(input) ?: break
                    when (frame.first) {
                        WavePacketCodec.RFCOMM_FRAME_AUDIO -> {
                            onAudioPacket(frame.second)
                        }

                        WavePacketCodec.RFCOMM_FRAME_CONTROL -> {
                            val line = String(frame.second, Charsets.UTF_8)
                            val msg = runCatching { JSONObject(line) }.getOrNull() ?: continue
                            when (msg.optString("type")) {
                                "STATE" -> onControlEvent(ControlEvent.StateUpdated(parseAudioState(msg)))
                                "PONG" -> {
                                    val sentNs = msg.optLong("ts", 0L)
                                    if (sentNs > 0L) {
                                        val rttMs = ((SystemClock.elapsedRealtimeNanos() - sentNs) / 1_000_000f)
                                            .coerceIn(0.5f, 500f)
                                        onControlEvent(ControlEvent.RttMeasured(rttMs))
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                disconnectReason = e.localizedMessage ?: "Bluetooth link closed"
            } finally {
                val wasConnected = _isConnected.value
                cleanup()
                if (wasConnected || disconnectReason != null) {
                    onControlEvent(ControlEvent.Disconnected(disconnectReason))
                }
            }
        }
    }

    suspend fun sendStartStream(direction: StreamDirection) {
        sendControlJson(JSONObject().apply {
            put("type", "START_STREAM")
            put("direction", direction.name)
        })
    }

    suspend fun sendStopStream() {
        sendControlJson(JSONObject().apply {
            put("type", "STOP_STREAM")
        })
    }

    suspend fun sendSetVolume(volume: Float) {
        sendControlJson(JSONObject().apply {
            put("type", "SET_VOLUME")
            put("volume", volume.coerceIn(0f, 1f).toDouble())
        })
    }

    suspend fun sendSetMute(muted: Boolean) {
        sendControlJson(JSONObject().apply {
            put("type", "SET_MUTE")
            put("muted", muted)
        })
    }

    suspend fun sendSetDevice(deviceId: String) {
        sendControlJson(JSONObject().apply {
            put("type", "SET_DEVICE")
            put("deviceId", deviceId)
        })
    }

    suspend fun sendAudioPacket(packet: ByteArray) {
        if (!_isConnected.value) return
        withContext(Dispatchers.IO) {
            writeMutex.withLock {
                try {
                    val out = dataOut ?: return@withLock
                    WavePacketCodec.writeRfcommFrame(out, WavePacketCodec.RFCOMM_FRAME_AUDIO, packet)
                } catch (_: Exception) {
                }
            }
        }
    }

    suspend fun sendControlJson(json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        withContext(Dispatchers.IO) {
            writeMutex.withLock {
                writeFrameLocked(WavePacketCodec.RFCOMM_FRAME_CONTROL, bytes)
            }
        }
    }

    fun disconnect() {
        pingJob?.cancel()
        pingJob = null
        readerJob?.cancel()
        readerJob = null
        cleanup()
    }

    private fun writeFrameLocked(frameType: Byte, payload: ByteArray) {
        try {
            val out = dataOut ?: return
            WavePacketCodec.writeRfcommFrame(out, frameType, payload)
        } catch (_: Exception) {
        }
    }

    private fun cleanup() {
        _isConnected.value = false
        try {
            dataOut?.close()
        } catch (_: Exception) {
        }
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        dataOut = null
        socket = null
    }

    private fun parseAudioState(json: JSONObject): WindowsAudioState {
        val vol = json.optDouble("volume", 0.75).toFloat().coerceIn(0f, 1f)
        val muted = json.optBoolean("muted", false)
        val activeId = json.optString("activeDeviceId", "")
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
                            isDefault = obj.optBoolean("isDefault", false)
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
            devices = devices
        )
    }
}
