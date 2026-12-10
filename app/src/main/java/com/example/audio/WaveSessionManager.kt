package com.example.audio

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import androidx.core.content.ContextCompat
import com.example.data.WavePreferencesRepository
import com.example.model.ConnectionState
import com.example.model.DiscoveredHost
import com.example.model.LatencyPreset
import com.example.model.PhoneAudioSource
import com.example.model.StreamDirection
import com.example.model.StreamTelemetry
import com.example.model.TransportMode
import com.example.model.WindowsAudioState
import com.example.network.BluetoothTransportClient
import com.example.network.ControlEvent
import com.example.network.LanDiscoveryManager
import com.example.network.WaveControlClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Coordinates Wi-Fi & Bluetooth transports, bidirectional audio pipelines
 * (PC -> Phone playback and Phone -> PC capture), Foreground Service, and preferences.
 */
class WaveSessionManager private constructor(private val appContext: Context) {

    companion object {
        @Volatile
        private var instance: WaveSessionManager? = null

        fun getInstance(context: Context): WaveSessionManager {
            return instance ?: synchronized(this) {
                instance ?: WaveSessionManager(context.applicationContext).also { instance = it }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val preferences = WavePreferencesRepository(appContext)
    val discovery = LanDiscoveryManager(appContext)
    val bluetooth = BluetoothTransportClient(appContext)
    private val wifiControl = WaveControlClient()
    private val audioEngine = LowLatencyAudioEngine(appContext)
    private val phoneCapture = PhoneAudioCaptureEngine(appContext)

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _windowsState = MutableStateFlow(WindowsAudioState())
    val windowsState: StateFlow<WindowsAudioState> = _windowsState.asStateFlow()

    private val _telemetry = MutableStateFlow(StreamTelemetry())
    val telemetry: StateFlow<StreamTelemetry> = _telemetry.asStateFlow()

    private val _latencyPreset = MutableStateFlow(LatencyPreset.BALANCED)
    val latencyPreset: StateFlow<LatencyPreset> = _latencyPreset.asStateFlow()

    private val _phoneGain = MutableStateFlow(1.0f)
    val phoneGain: StateFlow<Float> = _phoneGain.asStateFlow()

    private val _transportMode = MutableStateFlow(TransportMode.WIFI)
    val transportMode: StateFlow<TransportMode> = _transportMode.asStateFlow()

    private val _streamDirection = MutableStateFlow(StreamDirection.PC_TO_PHONE)
    val streamDirection: StateFlow<StreamDirection> = _streamDirection.asStateFlow()

    private val _phoneAudioSource = MutableStateFlow(PhoneAudioSource.MEDIA_AUDIO)
    val phoneAudioSource: StateFlow<PhoneAudioSource> = _phoneAudioSource.asStateFlow()

    private var activeHost: DiscoveredHost? = null
    private var activePin: String = ""
    private var activeAudioTcpPort: Int = 49203
    private var outboundPacketsSent: Long = 0L
    private var telemetryJob: Job? = null

    private var pendingProjectionResultCode: Int? = null
    private var pendingProjectionData: Intent? = null

    init {
        scope.launch {
            val saved = preferences.settings.first()
            _latencyPreset.value = saved.latencyPreset
            _phoneGain.value = saved.phoneGain
            _transportMode.value = saved.transportMode
            _streamDirection.value = saved.streamDirection
            _phoneAudioSource.value = saved.phoneAudioSource
            audioEngine.setLatencyPreset(saved.latencyPreset)
            audioEngine.phoneGain = saved.phoneGain
        }
    }

    fun startDiscovery() {
        if (_transportMode.value == TransportMode.WIFI) {
            discovery.startDiscovery(scope)
            if (_connectionState.value is ConnectionState.Disconnected) {
                _connectionState.value = ConnectionState.Discovering(discovery.hosts.value.size)
            }
        }
    }

    fun stopDiscovery() {
        discovery.stopDiscovery()
        if (_connectionState.value is ConnectionState.Discovering) {
            _connectionState.value = ConnectionState.Disconnected
        }
    }

    fun setTransportMode(mode: TransportMode) {
        if (_transportMode.value == mode) return
        disconnect()
        _transportMode.value = mode
        scope.launch {
            preferences.saveTransportMode(mode)
        }
    }

    fun setStreamDirection(direction: StreamDirection) {
        if (_streamDirection.value == direction) return
        val wasStreaming = _connectionState.value is ConnectionState.Streaming
        val host = activeHost
        if (wasStreaming && host != null) {
            pauseStream()
        }
        _streamDirection.value = direction
        scope.launch {
            preferences.saveStreamDirection(direction)
        }
    }

    fun setPhoneAudioSource(source: PhoneAudioSource) {
        if (_phoneAudioSource.value == source) return
        if (_connectionState.value is ConnectionState.Streaming && _streamDirection.value == StreamDirection.PHONE_TO_PC) {
            pauseStream()
        }
        _phoneAudioSource.value = source
        scope.launch {
            preferences.savePhoneAudioSource(source)
        }
    }

    fun connectAndPair(
        host: DiscoveredHost,
        pin: String,
        autoStartStream: Boolean = true,
        projectionResultCode: Int? = null,
        projectionData: Intent? = null
    ) {
        activeHost = host
        activePin = pin
        activeAudioTcpPort = host.controlPort + 2
        if (projectionResultCode != null && projectionData != null) {
            pendingProjectionResultCode = projectionResultCode
            pendingProjectionData = projectionData
        }
        _connectionState.value = ConnectionState.Connecting(host)

        val handleControlEvent: (ControlEvent) -> Unit = { event ->
            scope.launch {
                when (event) {
                    is ControlEvent.Authenticated -> {
                        val updatedHost = host.copy(name = event.hostName, isSaved = true)
                        activeHost = updatedHost
                        activeAudioTcpPort = event.audioTcpPort
                        _windowsState.value = event.audioState
                        preferences.savePairedHost(updatedHost, pin)
                        discovery.stopDiscovery()

                        if (autoStartStream) {
                            startActiveDirectionStream(updatedHost)
                        } else {
                            _connectionState.value = ConnectionState.ConnectedPaused(updatedHost)
                        }
                    }

                    is ControlEvent.AuthFailed -> {
                        stopStreamingInternal(keepControl = false)
                        _connectionState.value = ConnectionState.Error(event.reason, host)
                    }

                    is ControlEvent.StateUpdated -> {
                        _windowsState.value = event.audioState
                    }

                    is ControlEvent.RttMeasured -> {
                        _telemetry.value = _telemetry.value.copy(networkRttMs = event.rttMs)
                    }

                    is ControlEvent.Disconnected -> {
                        stopStreamingInternal(keepControl = false)
                        _connectionState.value = if (event.reason != null) {
                            ConnectionState.Error("Disconnected: ${event.reason}", activeHost)
                        } else {
                            ConnectionState.Disconnected
                        }
                    }
                }
            }
        }

        if (host.transport == TransportMode.BLUETOOTH) {
            bluetooth.connect(
                scope = scope,
                host = host,
                pin = pin,
                onControlEvent = handleControlEvent,
                onAudioPacket = { packetBytes ->
                    audioEngine.feedExternalPacket(packetBytes, packetBytes.size)
                }
            )
        } else {
            scope.launch {
                val localUdpPort = audioEngine.prepareSocket()
                wifiControl.connect(
                    scope = scope,
                    host = host,
                    pin = pin,
                    localUdpPort = localUdpPort,
                    onEvent = handleControlEvent
                )
            }
        }
    }

    fun startStreamWithMediaProjection(resultCode: Int, data: Intent) {
        pendingProjectionResultCode = resultCode
        pendingProjectionData = data
        val host = activeHost ?: return
        scope.launch {
            startActiveDirectionStream(host)
        }
    }

    fun toggleStream() {
        when (val state = _connectionState.value) {
            is ConnectionState.Streaming -> pauseStream()
            is ConnectionState.ConnectedPaused -> {
                scope.launch { startActiveDirectionStream(state.host) }
            }
            is ConnectionState.Error -> {
                val host = state.host ?: activeHost
                if (host != null && (activePin.isNotBlank() || host.transport == TransportMode.BLUETOOTH)) {
                    connectAndPair(host, activePin, autoStartStream = true)
                }
            }
            else -> Unit
        }
    }

    private suspend fun startActiveDirectionStream(host: DiscoveredHost) {
        val direction = _streamDirection.value
        val source = _phoneAudioSource.value

        if (direction == StreamDirection.PC_TO_PHONE) {
            if (host.transport == TransportMode.BLUETOOTH) {
                audioEngine.startExternalReceive(scope, _latencyPreset.value, protocolLabel = "BT")
                bluetooth.sendStartStream(StreamDirection.PC_TO_PHONE)
            } else {
                val port = audioEngine.prepareSocket()
                audioEngine.startWifiReceive(
                    scope = scope,
                    remoteIp = host.ipAddress,
                    remoteAudioPort = host.audioPort,
                    remoteTcpAudioPort = activeAudioTcpPort,
                    pin = activePin,
                    preset = _latencyPreset.value,
                    onFallbackToTcp = {
                        wifiControl.sendAudioTransportMode("TCP")
                    }
                )
                wifiControl.sendStartStream(port, StreamDirection.PC_TO_PHONE)
            }

            _connectionState.value = ConnectionState.Streaming(host, direction, host.transport)
            startTelemetrySampler(direction)
            startForegroundService(
                hostName = host.name,
                mode = AudioStreamService.MODE_MEDIA_PLAYBACK,
                description = "PC → Phone via ${host.transport.label} • 48 kHz PCM"
            )
        } else {
            // PHONE_TO_PC
            outboundPacketsSent = 0L
            if (host.transport == TransportMode.WIFI) {
                val port = audioEngine.prepareSocket()
                audioEngine.prepareOutboundUdp(host.ipAddress)
                wifiControl.sendStartStream(port, StreamDirection.PHONE_TO_PC)
            } else {
                bluetooth.sendStartStream(StreamDirection.PHONE_TO_PC)
            }

            if (source == PhoneAudioSource.MEDIA_AUDIO) {
                // Start Foreground Service with MEDIA_PROJECTION before calling getMediaProjection()
                startForegroundService(
                    hostName = host.name,
                    mode = AudioStreamService.MODE_MEDIA_PROJECTION,
                    description = "Phone Media → PC via ${host.transport.label}"
                )
            } else {
                startForegroundService(
                    hostName = host.name,
                    mode = AudioStreamService.MODE_MICROPHONE,
                    description = "Phone Mic → PC via ${host.transport.label}"
                )
                beginPhoneCapture(host, PhoneAudioSource.MICROPHONE, projection = null)
            }
        }
    }

    fun onProjectionForegroundReady() {
        val host = activeHost ?: return
        val resultCode = pendingProjectionResultCode
        val data = pendingProjectionData
        if (resultCode == null || data == null) {
            _connectionState.value = ConnectionState.Error("Media audio capture permission missing.", host)
            return
        }
        pendingProjectionResultCode = null
        pendingProjectionData = null

        val mpm = appContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        val projection = mpm?.getMediaProjection(resultCode, data)
        if (projection == null) {
            _connectionState.value = ConnectionState.Error("Unable to start MediaProjection.", host)
            return
        }
        beginPhoneCapture(host, PhoneAudioSource.MEDIA_AUDIO, projection)
    }

    private fun beginPhoneCapture(
        host: DiscoveredHost,
        source: PhoneAudioSource,
        projection: android.media.projection.MediaProjection?
    ) {
        _connectionState.value = ConnectionState.Streaming(host, StreamDirection.PHONE_TO_PC, host.transport)
        startTelemetrySampler(StreamDirection.PHONE_TO_PC)

        phoneCapture.start(
            scope = scope,
            source = source,
            mediaProjection = projection,
            onPacketReady = { packet ->
                outboundPacketsSent++
                if (host.transport == TransportMode.BLUETOOTH) {
                    bluetooth.sendAudioPacket(packet)
                } else {
                    audioEngine.sendOutboundUdpPacket(packet, host.ipAddress, host.audioPort)
                }
            },
            onError = { errMsg ->
                scope.launch {
                    stopStreamingInternal(keepControl = true)
                    _connectionState.value = ConnectionState.Error(errMsg, host)
                }
            }
        )
    }

    private fun startForegroundService(hostName: String, mode: String, description: String) {
        val intent = Intent(appContext, AudioStreamService::class.java).apply {
            action = AudioStreamService.ACTION_START
            putExtra(AudioStreamService.EXTRA_HOST_NAME, hostName)
            putExtra(AudioStreamService.EXTRA_FGS_MODE, mode)
            putExtra(AudioStreamService.EXTRA_DIRECTION_LABEL, description)
        }
        ContextCompat.startForegroundService(appContext, intent)
    }

    fun pauseStream() {
        val host = activeHost ?: return
        scope.launch {
            if (host.transport == TransportMode.BLUETOOTH) {
                bluetooth.sendStopStream()
            } else {
                wifiControl.sendStopStream()
            }
        }
        stopStreamingInternal(keepControl = true)
        _connectionState.value = ConnectionState.ConnectedPaused(host)
    }

    fun disconnect() {
        stopStreamingInternal(keepControl = false)
        wifiControl.disconnect()
        bluetooth.disconnect()
        activeHost = null
        _connectionState.value = ConnectionState.Disconnected
        _telemetry.value = StreamTelemetry()
    }

    fun setLatencyPreset(preset: LatencyPreset) {
        _latencyPreset.value = preset
        audioEngine.setLatencyPreset(preset)
        scope.launch {
            preferences.saveLatencyPreset(preset)
        }
    }

    fun setPhoneGain(gain: Float) {
        val clamped = gain.coerceIn(0f, 1.5f)
        _phoneGain.value = clamped
        audioEngine.phoneGain = clamped
        scope.launch {
            preferences.savePhoneGain(clamped)
        }
    }

    fun setWindowsVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        _windowsState.value = _windowsState.value.copy(masterVolume = clamped)
        scope.launch {
            if (activeHost?.transport == TransportMode.BLUETOOTH) {
                bluetooth.sendSetVolume(clamped)
            } else {
                wifiControl.sendSetVolume(clamped)
            }
        }
    }

    fun toggleWindowsMute() {
        val nextMuted = !_windowsState.value.isMuted
        _windowsState.value = _windowsState.value.copy(isMuted = nextMuted)
        scope.launch {
            if (activeHost?.transport == TransportMode.BLUETOOTH) {
                bluetooth.sendSetMute(nextMuted)
            } else {
                wifiControl.sendSetMute(nextMuted)
            }
        }
    }

    fun selectWindowsDevice(deviceId: String) {
        val device = _windowsState.value.devices.firstOrNull { it.id == deviceId }
        if (device != null) {
            _windowsState.value = _windowsState.value.copy(
                activeDeviceId = device.id,
                activeDeviceName = device.name,
                phoneOutputActive = device.isPhoneEndpoint
            )
        }
        scope.launch {
            if (activeHost?.transport == TransportMode.BLUETOOTH) {
                bluetooth.sendSetDevice(deviceId)
            } else {
                wifiControl.sendSetDevice(deviceId)
            }
        }
    }

    private fun startTelemetrySampler(direction: StreamDirection) {
        telemetryJob?.cancel()
        telemetryJob = scope.launch {
            while (isActive && _connectionState.value is ConnectionState.Streaming) {
                if (direction == StreamDirection.PC_TO_PHONE) {
                    val stats = audioEngine.snapshotStats()
                    _telemetry.value = _telemetry.value.copy(
                        bufferFillMs = stats.bufferFillMs,
                        jitterMs = stats.jitterMs,
                        packetLossPercent = stats.packetLossPercent,
                        amplitude = stats.amplitude,
                        protocolLabel = audioEngine.activeProtocolLabel,
                        packetsTransferred = audioEngine.receivedPackets
                    )
                } else {
                    val transportLabel = if (activeHost?.transport == TransportMode.BLUETOOTH) "BT" else "UDP"
                    _telemetry.value = _telemetry.value.copy(
                        bufferFillMs = 5f,
                        jitterMs = 0f,
                        packetLossPercent = 0f,
                        amplitude = phoneCapture.latestAmplitude,
                        protocolLabel = transportLabel,
                        packetsTransferred = outboundPacketsSent
                    )
                }
                delay(80)
            }
        }
    }

    private fun stopStreamingInternal(keepControl: Boolean) {
        telemetryJob?.cancel()
        telemetryJob = null
        phoneCapture.stop()
        audioEngine.stop()
        _telemetry.value = _telemetry.value.copy(
            bufferFillMs = 0f,
            amplitude = 0f,
            packetsTransferred = 0L
        )
        val stopIntent = Intent(appContext, AudioStreamService::class.java).apply {
            action = AudioStreamService.ACTION_STOP
        }
        appContext.startService(stopIntent)
        if (!keepControl) {
            wifiControl.disconnect()
            bluetooth.disconnect()
        }
    }
}
