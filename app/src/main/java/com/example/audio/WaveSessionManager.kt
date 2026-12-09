package com.example.audio

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.example.data.WavePreferencesRepository
import com.example.model.ConnectionState
import com.example.model.DiscoveredHost
import com.example.model.LatencyPreset
import com.example.model.StreamTelemetry
import com.example.model.WindowsAudioState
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
 * Process-scoped coordinator bridging Foreground Service lifecycle, TCP control channel,
 * UDP low-latency audio engine, LAN discovery, and DataStore preferences.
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
    private val controlClient = WaveControlClient()
    private val audioEngine = LowLatencyAudioEngine(appContext)

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _windowsState = MutableStateFlow(WindowsAudioState())
    val windowsState: StateFlow<WindowsAudioState> = _windowsState.asStateFlow()

    private val _telemetry = MutableStateFlow(StreamTelemetry())
    val telemetry: StateFlow<StreamTelemetry> = _telemetry.asStateFlow()

    private val _latencyPreset = MutableStateFlow(LatencyPreset.LOW)
    val latencyPreset: StateFlow<LatencyPreset> = _latencyPreset.asStateFlow()

    private val _phoneGain = MutableStateFlow(1.0f)
    val phoneGain: StateFlow<Float> = _phoneGain.asStateFlow()

    private var activeHost: DiscoveredHost? = null
    private var activePin: String = ""
    private var telemetryJob: Job? = null

    init {
        scope.launch {
            val saved = preferences.settings.first()
            _latencyPreset.value = saved.latencyPreset
            _phoneGain.value = saved.phoneGain
            audioEngine.setLatencyPreset(saved.latencyPreset)
            audioEngine.phoneGain = saved.phoneGain
        }
    }

    fun startDiscovery() {
        discovery.startDiscovery(scope)
        if (_connectionState.value is ConnectionState.Disconnected) {
            _connectionState.value = ConnectionState.Discovering(discovery.hosts.value.size)
        }
    }

    fun stopDiscovery() {
        discovery.stopDiscovery()
        if (_connectionState.value is ConnectionState.Discovering) {
            _connectionState.value = ConnectionState.Disconnected
        }
    }

    fun connectAndPair(host: DiscoveredHost, pin: String, autoStartStream: Boolean = true) {
        activeHost = host
        activePin = pin
        _connectionState.value = ConnectionState.Connecting(host)

        val localUdpPort = audioEngine.prepareSocket()

        controlClient.connect(
            scope = scope,
            host = host,
            pin = pin,
            localUdpPort = localUdpPort
        ) { event ->
            scope.launch {
                when (event) {
                    is ControlEvent.Authenticated -> {
                        val updatedHost = host.copy(name = event.hostName, isSaved = true)
                        activeHost = updatedHost
                        _windowsState.value = event.audioState
                        preferences.savePairedHost(updatedHost, pin)
                        discovery.stopDiscovery()

                        if (autoStartStream) {
                            beginStreaming(updatedHost)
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
    }

    fun toggleStream() {
        when (val state = _connectionState.value) {
            is ConnectionState.Streaming -> pauseStream()
            is ConnectionState.ConnectedPaused -> {
                scope.launch { beginStreaming(state.host) }
            }
            is ConnectionState.Error -> {
                val host = state.host ?: activeHost
                if (host != null && activePin.isNotBlank()) {
                    connectAndPair(host, activePin, autoStartStream = true)
                }
            }
            else -> Unit
        }
    }

    private suspend fun beginStreaming(host: DiscoveredHost) {
        val port = audioEngine.prepareSocket()
        audioEngine.start(
            scope = scope,
            remoteIp = host.ipAddress,
            remoteAudioPort = host.audioPort,
            preset = _latencyPreset.value
        )
        controlClient.sendStartStream(port)
        _connectionState.value = ConnectionState.Streaming(host)
        startTelemetrySampler()

        val intent = Intent(appContext, AudioStreamService::class.java).apply {
            action = AudioStreamService.ACTION_START
            putExtra(AudioStreamService.EXTRA_HOST_NAME, host.name)
        }
        ContextCompat.startForegroundService(appContext, intent)
    }

    fun pauseStream() {
        val host = activeHost ?: return
        scope.launch {
            controlClient.sendStopStream()
        }
        stopStreamingInternal(keepControl = true)
        _connectionState.value = ConnectionState.ConnectedPaused(host)
    }

    fun disconnect() {
        stopStreamingInternal(keepControl = false)
        controlClient.disconnect()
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
            controlClient.sendSetVolume(clamped)
        }
    }

    fun toggleWindowsMute() {
        val nextMuted = !_windowsState.value.isMuted
        _windowsState.value = _windowsState.value.copy(isMuted = nextMuted)
        scope.launch {
            controlClient.sendSetMute(nextMuted)
        }
    }

    fun selectWindowsDevice(deviceId: String) {
        val device = _windowsState.value.devices.firstOrNull { it.id == deviceId }
        if (device != null) {
            _windowsState.value = _windowsState.value.copy(
                activeDeviceId = device.id,
                activeDeviceName = device.name
            )
        }
        scope.launch {
            controlClient.sendSetDevice(deviceId)
        }
    }

    private fun startTelemetrySampler() {
        telemetryJob?.cancel()
        telemetryJob = scope.launch {
            while (isActive && _connectionState.value is ConnectionState.Streaming) {
                val stats = audioEngine.snapshotStats()
                _telemetry.value = _telemetry.value.copy(
                    bufferFillMs = stats.bufferFillMs,
                    jitterMs = stats.jitterMs,
                    packetLossPercent = stats.packetLossPercent,
                    amplitude = stats.amplitude
                )
                delay(80)
            }
        }
    }

    private fun stopStreamingInternal(keepControl: Boolean) {
        telemetryJob?.cancel()
        telemetryJob = null
        audioEngine.stop()
        _telemetry.value = _telemetry.value.copy(
            bufferFillMs = 0f,
            amplitude = 0f
        )
        val stopIntent = Intent(appContext, AudioStreamService::class.java).apply {
            action = AudioStreamService.ACTION_STOP
        }
        appContext.startService(stopIntent)
        if (!keepControl) {
            controlClient.disconnect()
        }
    }
}
