package com.example.viewmodel

import android.app.Application
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.audio.WaveSessionManager
import com.example.data.SavedSettings
import com.example.model.BluetoothDeviceItem
import com.example.model.ConnectionState
import com.example.model.DiscoveredHost
import com.example.model.LatencyPreset
import com.example.model.PhoneAudioSource
import com.example.model.QrPairingPayload
import com.example.model.StreamDirection
import com.example.model.StreamTelemetry
import com.example.model.TransportMode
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
    val transportMode: TransportMode = TransportMode.WIFI,
    val streamDirection: StreamDirection = StreamDirection.PC_TO_PHONE,
    val phoneAudioSource: PhoneAudioSource = PhoneAudioSource.MEDIA_AUDIO,
    val discoveredHosts: List<DiscoveredHost> = emptyList(),
    val bondedBluetoothDevices: List<BluetoothDeviceItem> = emptyList(),
    val hasBluetoothPermission: Boolean = false,
    val isBluetoothEnabled: Boolean = false,
    val isScanning: Boolean = false,
    val savedSettings: SavedSettings = SavedSettings(),
    val windowsState: WindowsAudioState = WindowsAudioState(),
    val telemetry: StreamTelemetry = StreamTelemetry(),
    val latencyPreset: LatencyPreset = LatencyPreset.BALANCED,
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
    private val btSnapshot = MutableStateFlow(BtSnapshot())
    private var volumeSendJob: Job? = null

    private data class SheetFlags(
        val pairingOpen: Boolean = false,
        val pairingTab: PairingTab = PairingTab.AUTO_DISCOVERY,
        val deviceOpen: Boolean = false,
        val guideOpen: Boolean = false,
        val pairingError: String? = null
    )

    private data class BtSnapshot(
        val devices: List<BluetoothDeviceItem> = emptyList(),
        val hasPermission: Boolean = false,
        val isEnabled: Boolean = false
    )

    init {
        refreshBluetoothDevices()
    }

    val uiState: StateFlow<WaveUiState> = combine(
        session.connectionState,
        session.transportMode,
        session.streamDirection,
        session.phoneAudioSource,
        session.discovery.hosts,
        session.discovery.isScanning,
        session.preferences.settings,
        session.windowsState,
        session.telemetry,
        session.latencyPreset,
        session.phoneGain,
        sheetState,
        btSnapshot
    ) { values ->
        val conn = values[0] as ConnectionState
        val transport = values[1] as TransportMode
        val direction = values[2] as StreamDirection
        val source = values[3] as PhoneAudioSource
        @Suppress("UNCHECKED_CAST")
        val hosts = values[4] as List<DiscoveredHost>
        val scanning = values[5] as Boolean
        val saved = values[6] as SavedSettings
        val winState = values[7] as WindowsAudioState
        val tele = values[8] as StreamTelemetry
        val preset = values[9] as LatencyPreset
        val gain = values[10] as Float
        val sheets = values[11] as SheetFlags
        val bt = values[12] as BtSnapshot

        WaveUiState(
            connectionState = conn,
            transportMode = transport,
            streamDirection = direction,
            phoneAudioSource = source,
            discoveredHosts = hosts,
            bondedBluetoothDevices = bt.devices,
            hasBluetoothPermission = bt.hasPermission,
            isBluetoothEnabled = bt.isEnabled,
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

    fun refreshBluetoothDevices() {
        btSnapshot.value = BtSnapshot(
            devices = session.bluetooth.getBondedDevices(),
            hasPermission = session.bluetooth.hasConnectPermission(),
            isEnabled = session.bluetooth.isBluetoothEnabled()
        )
    }

    fun selectTransportMode(mode: TransportMode) {
        session.setTransportMode(mode)
        if (mode == TransportMode.BLUETOOTH) {
            refreshBluetoothDevices()
        }
    }

    fun selectStreamDirection(direction: StreamDirection) {
        session.setStreamDirection(direction)
    }

    fun selectPhoneAudioSource(source: PhoneAudioSource) {
        session.setPhoneAudioSource(source)
    }

    fun openPairingSheet(tab: PairingTab = PairingTab.AUTO_DISCOVERY) {
        sheetState.value = sheetState.value.copy(
            pairingOpen = true,
            pairingTab = tab,
            pairingError = null
        )
        if (uiState.value.transportMode == TransportMode.BLUETOOTH) {
            refreshBluetoothDevices()
        } else {
            session.startDiscovery()
        }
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
        if (uiState.value.transportMode == TransportMode.BLUETOOTH) {
            refreshBluetoothDevices()
        } else {
            session.stopDiscovery()
            session.startDiscovery()
        }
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

    fun pairWithHost(host: DiscoveredHost, pin: String, autoStartStream: Boolean = true) {
        val cleanPin = pin.trim()
        if (cleanPin.length < 4) {
            sheetState.value = sheetState.value.copy(
                pairingError = "Enter the 6-digit PIN shown on the Windows Companion."
            )
            return
        }
        sheetState.value = sheetState.value.copy(pairingOpen = false, pairingError = null)
        session.connectAndPair(host, cleanPin, autoStartStream = autoStartStream)
    }

    fun pairWithBluetoothDevice(device: BluetoothDeviceItem, pin: String, autoStartStream: Boolean = true) {
        val host = DiscoveredHost(
            id = device.address,
            name = device.name,
            bluetoothAddress = device.address,
            transport = TransportMode.BLUETOOTH,
            osLabel = "Bluetooth RFCOMM"
        )
        pairWithHost(host, pin, autoStartStream)
    }

    fun pairManual(ip: String, ctrlPortStr: String, pin: String, autoStartStream: Boolean = true) {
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
            transport = TransportMode.WIFI,
            osLabel = "Manual Endpoint"
        )
        pairWithHost(host, pin, autoStartStream)
    }

    fun handleQrScanned(rawPayload: String, autoStartStream: Boolean = true): Boolean {
        val parsed = QrPairingPayload.parse(rawPayload) ?: return false
        val host = DiscoveredHost(
            id = parsed.ip,
            name = parsed.name,
            ipAddress = parsed.ip,
            controlPort = parsed.controlPort,
            audioPort = parsed.audioPort,
            transport = TransportMode.WIFI,
            osLabel = "Windows Companion (QR)"
        )
        sheetState.value = sheetState.value.copy(pairingOpen = false, pairingError = null)
        session.connectAndPair(host, parsed.pin, autoStartStream = autoStartStream)
        return true
    }

    fun reconnectSavedHost(autoStartStream: Boolean = true) {
        val saved = uiState.value.savedSettings
        val mode = uiState.value.transportMode
        val host = saved.hostFor(mode)
        if (host != null && (saved.savedPin.isNotBlank() || mode == TransportMode.BLUETOOTH)) {
            session.connectAndPair(host, saved.savedPin.ifBlank { "000000" }, autoStartStream = autoStartStream)
        } else {
            openPairingSheet(PairingTab.AUTO_DISCOVERY)
        }
    }

    fun forgetSavedHost() {
        viewModelScope.launch {
            session.disconnect()
            session.preferences.clearPairedHost(uiState.value.transportMode)
        }
    }

    fun isReadyToStartOutboundCapture(): Boolean {
        val s = uiState.value
        return s.streamDirection == StreamDirection.PHONE_TO_PC &&
            (s.connectionState is ConnectionState.ConnectedPaused ||
                s.savedSettings.hostFor(s.transportMode) != null)
    }

    fun onOrbPressed(autoStartStream: Boolean = true) {
        when (uiState.value.connectionState) {
            is ConnectionState.Disconnected,
            is ConnectionState.Discovering -> reconnectSavedHost(autoStartStream)
            is ConnectionState.Streaming,
            is ConnectionState.ConnectedPaused,
            is ConnectionState.Error -> session.toggleStream()
            is ConnectionState.Connecting -> session.disconnect()
        }
    }

    fun startOutboundWithProjection(resultCode: Int, data: Intent) {
        val conn = uiState.value.connectionState
        if (conn is ConnectionState.ConnectedPaused) {
            session.startStreamWithMediaProjection(resultCode, data)
        } else {
            val saved = uiState.value.savedSettings
            val host = saved.hostFor(uiState.value.transportMode)
            if (host != null) {
                session.connectAndPair(
                    host = host,
                    pin = saved.savedPin,
                    autoStartStream = true,
                    projectionResultCode = resultCode,
                    projectionData = data
                )
            }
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
