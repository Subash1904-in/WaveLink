package com.example.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.audio.WaveSessionManager
import com.example.data.SavedSettings
import com.example.model.ConnectionState
import com.example.model.DiscoveredHost
import com.example.model.LatencyPreset
import com.example.model.QrPairingPayload
import com.example.model.StreamTelemetry
import com.example.model.WindowsAudioState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class PairingTab {
    AUTO_DISCOVERY,
    QR_SCAN,
    MANUAL_IP
}

data class WaveUiState(
    val connectionState: ConnectionState = ConnectionState.Disconnected,
    val discoveredHosts: List<DiscoveredHost> = emptyList(),
    val isScanning: Boolean = false,
    val savedSettings: SavedSettings = SavedSettings(),
    val windowsState: WindowsAudioState = WindowsAudioState(),
    val telemetry: StreamTelemetry = StreamTelemetry(),
    val latencyPreset: LatencyPreset = LatencyPreset.LOW,
    val phoneGain: Float = 1.0f,
    val isPairingSheetOpen: Boolean = false,
    val activePairingTab: PairingTab = PairingTab.AUTO_DISCOVERY,
    val isDeviceSheetOpen: Boolean = false,
    val isGuideSheetOpen: Boolean = false,
    val pairingError: String? = null
)

class WaveLinkViewModel(application: Application) : AndroidViewModel(application) {

    private val session = WaveSessionManager.getInstance(application)

    private val sheetState = MutableStateFlow(SheetFlags())
    private var volumeSendJob: Job? = null

    private data class SheetFlags(
        val pairingOpen: Boolean = false,
        val pairingTab: PairingTab = PairingTab.AUTO_DISCOVERY,
        val deviceOpen: Boolean = false,
        val guideOpen: Boolean = false,
        val pairingError: String? = null
    )

    val uiState: StateFlow<WaveUiState> = combine(
        session.connectionState,
        session.discovery.hosts,
        session.discovery.isScanning,
        session.preferences.settings,
        session.windowsState,
        session.telemetry,
        session.latencyPreset,
        session.phoneGain,
        sheetState
    ) { values ->
        val conn = values[0] as ConnectionState
        @Suppress("UNCHECKED_CAST")
        val hosts = values[1] as List<DiscoveredHost>
        val scanning = values[2] as Boolean
        val saved = values[3] as SavedSettings
        val winState = values[4] as WindowsAudioState
        val tele = values[5] as StreamTelemetry
        val preset = values[6] as LatencyPreset
        val gain = values[7] as Float
        val sheets = values[8] as SheetFlags

        WaveUiState(
            connectionState = conn,
            discoveredHosts = hosts,
            isScanning = scanning,
            savedSettings = saved,
            windowsState = winState,
            telemetry = tele,
            latencyPreset = preset,
            phoneGain = gain,
            isPairingSheetOpen = sheets.pairingOpen,
            activePairingTab = sheets.pairingTab,
            isDeviceSheetOpen = sheets.deviceOpen,
            isGuideSheetOpen = sheets.guideOpen,
            pairingError = sheets.pairingError
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = WaveUiState()
    )

    fun openPairingSheet(tab: PairingTab = PairingTab.AUTO_DISCOVERY) {
        sheetState.value = sheetState.value.copy(
            pairingOpen = true,
            pairingTab = tab,
            pairingError = null
        )
        session.startDiscovery()
    }

    fun selectPairingTab(tab: PairingTab) {
        sheetState.value = sheetState.value.copy(
            pairingTab = tab,
            pairingError = null
        )
    }

    fun closePairingSheet() {
        sheetState.value = sheetState.value.copy(pairingOpen = false, pairingError = null)
        session.stopDiscovery()
    }

    fun refreshDiscovery() {
        session.stopDiscovery()
        session.startDiscovery()
    }

    fun openDeviceSheet() {
        sheetState.value = sheetState.value.copy(deviceOpen = true)
    }

    fun closeDeviceSheet() {
        sheetState.value = sheetState.value.copy(deviceOpen = false)
    }

    fun openGuideSheet() {
        sheetState.value = sheetState.value.copy(guideOpen = true)
    }

    fun closeGuideSheet() {
        sheetState.value = sheetState.value.copy(guideOpen = false)
    }

    fun pairWithHost(host: DiscoveredHost, pin: String) {
        val cleanPin = pin.trim()
        if (cleanPin.length < 4) {
            sheetState.value = sheetState.value.copy(
                pairingError = "Enter the 6-digit PIN shown on the Windows Companion."
            )
            return
        }
        sheetState.value = sheetState.value.copy(pairingOpen = false, pairingError = null)
        session.connectAndPair(host, cleanPin, autoStartStream = true)
    }

    fun pairManual(ip: String, ctrlPortStr: String, pin: String) {
        val cleanIp = ip.trim()
        if (cleanIp.isBlank()) {
            sheetState.value = sheetState.value.copy(pairingError = "Enter a valid local IPv4 address.")
            return
        }
        val ctrlPort = ctrlPortStr.trim().toIntOrNull()?.takeIf { it in 1024..65535 } ?: 49201
        val host = DiscoveredHost(
            id = cleanIp,
            name = cleanIp,
            ipAddress = cleanIp,
            controlPort = ctrlPort,
            audioPort = ctrlPort + 1,
            osLabel = "Manual Endpoint"
        )
        pairWithHost(host, pin)
    }

    fun handleQrScanned(rawPayload: String): Boolean {
        val parsed = QrPairingPayload.parse(rawPayload) ?: return false
        val host = DiscoveredHost(
            id = parsed.ip,
            name = parsed.name,
            ipAddress = parsed.ip,
            controlPort = parsed.controlPort,
            audioPort = parsed.audioPort,
            osLabel = "Windows Companion (QR)"
        )
        sheetState.value = sheetState.value.copy(pairingOpen = false, pairingError = null)
        session.connectAndPair(host, parsed.pin, autoStartStream = true)
        return true
    }

    fun reconnectSavedHost() {
        val saved = uiState.value.savedSettings
        val host = saved.savedHost
        if (host != null && saved.savedPin.isNotBlank()) {
            session.connectAndPair(host, saved.savedPin, autoStartStream = true)
        } else {
            openPairingSheet(PairingTab.AUTO_DISCOVERY)
        }
    }

    fun forgetSavedHost() {
        viewModelScope.launch {
            session.disconnect()
            session.preferences.clearPairedHost()
        }
    }

    fun onOrbPressed() {
        when (uiState.value.connectionState) {
            is ConnectionState.Disconnected,
            is ConnectionState.Discovering -> reconnectSavedHost()
            is ConnectionState.Streaming,
            is ConnectionState.ConnectedPaused,
            is ConnectionState.Error -> session.toggleStream()
            is ConnectionState.Connecting -> session.disconnect()
        }
    }

    fun disconnect() {
        session.disconnect()
    }

    fun selectLatencyPreset(preset: LatencyPreset) {
        session.setLatencyPreset(preset)
    }

    fun onWindowsVolumeChanged(volume: Float) {
        volumeSendJob?.cancel()
        volumeSendJob = viewModelScope.launch {
            // Immediate optimistic update + brief coalesce so slider drag stays silky smooth
            session.setWindowsVolume(volume)
            delay(25)
        }
    }

    fun toggleWindowsMute() {
        session.toggleWindowsMute()
    }

    fun onPhoneGainChanged(gain: Float) {
        session.setPhoneGain(gain)
    }

    fun selectWindowsDevice(deviceId: String) {
        session.selectWindowsDevice(deviceId)
        closeDeviceSheet()
    }
}
