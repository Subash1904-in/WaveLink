package com.example.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.HelpOutline
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.R
import com.example.model.ConnectionState
import com.example.model.PhoneAudioSource
import com.example.model.StreamDirection
import com.example.model.TransportMode
import com.example.ui.components.BufferSelector
import com.example.ui.components.StreamOrb
import com.example.ui.components.TelemetryStrip
import com.example.ui.components.TransportDirectionPills
import com.example.ui.components.WindowsControlDeck
import com.example.ui.sheets.CompanionGuideSheet
import com.example.ui.sheets.DeviceSwitcherSheet
import com.example.ui.sheets.PairingSheet
import com.example.ui.theme.WaveTelemetryText
import com.example.viewmodel.PairingTab
import com.example.viewmodel.WaveLinkViewModel
import com.example.viewmodel.WaveUiState

@Composable
fun WaveLinkApp(
    viewModel: WaveLinkViewModel = viewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val projectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            viewModel.startOutboundWithProjection(result.resultCode, data)
        }
    }

    val launchOutboundCapture = {
        if (state.phoneAudioSource == PhoneAudioSource.MEDIA_AUDIO &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        ) {
            val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            if (mpm != null) {
                projectionLauncher.launch(mpm.createScreenCaptureIntent())
            } else {
                viewModel.onOrbPressed()
            }
        } else {
            viewModel.onOrbPressed()
        }
    }

    val recordAudioLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchOutboundCapture()
        }
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        if (state.streamDirection == StreamDirection.PHONE_TO_PC &&
            viewModel.isReadyToStartOutboundCapture() &&
            state.connectionState !is ConnectionState.Streaming
        ) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                recordAudioLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                launchOutboundCapture()
            }
        } else {
            viewModel.onOrbPressed()
        }
    }

    val handleOrbClick = {
        val isStartingOutbound = state.streamDirection == StreamDirection.PHONE_TO_PC &&
            state.connectionState !is ConnectionState.Streaming &&
            viewModel.isReadyToStartOutboundCapture()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            state.savedSettings.hostFor(state.transportMode) != null
        ) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else if (isStartingOutbound) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                recordAudioLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                launchOutboundCapture()
            }
        } else {
            viewModel.onOrbPressed()
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 20.dp),
            contentAlignment = Alignment.TopCenter
        ) {
            val isExpandedLayout = maxWidth >= 720.dp
            val savedHostForMode = state.savedSettings.hostFor(state.transportMode)

            Column(
                modifier = Modifier
                    .widthIn(max = if (isExpandedLayout) 1040.dp else 560.dp)
                    .fillMaxSize()
            ) {
                TopStudioBar(
                    transportMode = state.transportMode,
                    onOpenPairing = { viewModel.openPairingSheet(PairingTab.AUTO_DISCOVERY) },
                    onOpenQr = {
                        viewModel.selectTransportMode(TransportMode.WIFI)
                        viewModel.openPairingSheet(PairingTab.QR_SCAN)
                    },
                    onOpenGuide = viewModel::openGuideSheet
                )

                if (isExpandedLayout) {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            HostIdentityBanner(
                                state = state,
                                onPairClick = { viewModel.openPairingSheet(PairingTab.AUTO_DISCOVERY) },
                                onDisconnect = viewModel::disconnect
                            )
                            TransportDirectionPills(
                                transportMode = state.transportMode,
                                streamDirection = state.streamDirection,
                                phoneAudioSource = state.phoneAudioSource,
                                onSelectTransport = viewModel::selectTransportMode,
                                onSelectDirection = viewModel::selectStreamDirection,
                                onSelectPhoneSource = viewModel::selectPhoneAudioSource
                            )
                            StreamOrb(
                                connectionState = state.connectionState,
                                direction = state.streamDirection,
                                phoneAudioSource = state.phoneAudioSource,
                                amplitude = state.telemetry.amplitude,
                                hasSavedHost = savedHostForMode != null,
                                onClick = handleOrbClick
                            )
                            TelemetryStrip(
                                telemetry = state.telemetry,
                                isStreaming = state.connectionState is ConnectionState.Streaming,
                                direction = state.streamDirection,
                                transportMode = state.transportMode,
                                phoneAudioSource = state.phoneAudioSource
                            )
                        }

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            BufferSelector(
                                selectedPreset = state.latencyPreset,
                                onSelectPreset = viewModel::selectLatencyPreset
                            )
                            WindowsControlDeck(
                                windowsState = state.windowsState,
                                phoneGain = state.phoneGain,
                                isConnected = state.connectionState is ConnectionState.Streaming ||
                                    state.connectionState is ConnectionState.ConnectedPaused,
                                onWindowsVolumeChanged = viewModel::onWindowsVolumeChanged,
                                onToggleMute = viewModel::toggleWindowsMute,
                                onPhoneGainChanged = viewModel::onPhoneGainChanged,
                                onOpenDeviceSwitcher = viewModel::openDeviceSheet
                            )
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(bottom = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        HostIdentityBanner(
                            state = state,
                            onPairClick = { viewModel.openPairingSheet(PairingTab.AUTO_DISCOVERY) },
                            onDisconnect = viewModel::disconnect
                        )

                        TransportDirectionPills(
                            transportMode = state.transportMode,
                            streamDirection = state.streamDirection,
                            phoneAudioSource = state.phoneAudioSource,
                            onSelectTransport = viewModel::selectTransportMode,
                            onSelectDirection = viewModel::selectStreamDirection,
                            onSelectPhoneSource = viewModel::selectPhoneAudioSource
                        )

                        StreamOrb(
                            connectionState = state.connectionState,
                            direction = state.streamDirection,
                            phoneAudioSource = state.phoneAudioSource,
                            amplitude = state.telemetry.amplitude,
                            hasSavedHost = savedHostForMode != null,
                            onClick = handleOrbClick
                        )

                        TelemetryStrip(
                            telemetry = state.telemetry,
                            isStreaming = state.connectionState is ConnectionState.Streaming,
                            direction = state.streamDirection,
                            transportMode = state.transportMode,
                            phoneAudioSource = state.phoneAudioSource
                        )

                        AnimatedVisibility(
                            visible = state.streamDirection == StreamDirection.PC_TO_PHONE,
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut() + shrinkVertically()
                        ) {
                            BufferSelector(
                                selectedPreset = state.latencyPreset,
                                onSelectPreset = viewModel::selectLatencyPreset
                            )
                        }

                        val isRemoteReady = state.connectionState is ConnectionState.Streaming ||
                            state.connectionState is ConnectionState.ConnectedPaused

                        AnimatedVisibility(
                            visible = isRemoteReady,
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut() + shrinkVertically()
                        ) {
                            WindowsControlDeck(
                                windowsState = state.windowsState,
                                phoneGain = state.phoneGain,
                                isConnected = true,
                                onWindowsVolumeChanged = viewModel::onWindowsVolumeChanged,
                                onToggleMute = viewModel::toggleWindowsMute,
                                onPhoneGainChanged = viewModel::onPhoneGainChanged,
                                onOpenDeviceSwitcher = viewModel::openDeviceSheet
                            )
                        }

                        if (!isRemoteReady) {
                            QuickActionFooter(
                                transportMode = state.transportMode,
                                hasSavedHost = savedHostForMode != null,
                                savedHostName = savedHostForMode?.name,
                                onPairClick = { viewModel.openPairingSheet(PairingTab.AUTO_DISCOVERY) },
                                onScanQrClick = {
                                    viewModel.selectTransportMode(TransportMode.WIFI)
                                    viewModel.openPairingSheet(PairingTab.QR_SCAN)
                                },
                                onForgetHost = viewModel::forgetSavedHost
                            )
                        }
                    }
                }
            }
        }
    }

    if (state.isPairingSheetOpen) {
        val autoStartOnPair = state.streamDirection == StreamDirection.PC_TO_PHONE
        PairingSheet(
            transportMode = state.transportMode,
            activeTab = state.activePairingTab,
            discoveredHosts = state.discoveredHosts,
            bondedBluetoothDevices = state.bondedBluetoothDevices,
            hasBluetoothPermission = state.hasBluetoothPermission,
            isBluetoothEnabled = state.isBluetoothEnabled,
            isScanning = state.isScanning,
            errorMessage = state.pairingError,
            onSelectTab = viewModel::selectPairingTab,
            onRefreshDiscovery = viewModel::refreshDiscovery,
            onPairHost = { host, pin -> viewModel.pairWithHost(host, pin, autoStartOnPair) },
            onPairBluetooth = { dev, pin -> viewModel.pairWithBluetoothDevice(dev, pin, autoStartOnPair) },
            onPairManual = { ip, port, pin -> viewModel.pairManual(ip, port, pin, autoStartOnPair) },
            onQrScanned = { raw -> viewModel.handleQrScanned(raw, autoStartOnPair) },
            onBluetoothPermissionUpdated = viewModel::refreshBluetoothDevices,
            onOpenGuide = {
                viewModel.closePairingSheet()
                viewModel.openGuideSheet()
            },
            onDismiss = viewModel::closePairingSheet
        )
    }

    if (state.isDeviceSheetOpen) {
        DeviceSwitcherSheet(
            devices = state.windowsState.devices,
            activeDeviceId = state.windowsState.activeDeviceId,
            onSelectDevice = viewModel::selectWindowsDevice,
            onDismiss = viewModel::closeDeviceSheet
        )
    }

    if (state.isGuideSheetOpen) {
        CompanionGuideSheet(
            onDismiss = viewModel::closeGuideSheet
        )
    }
}

@Composable
private fun TopStudioBar(
    transportMode: TransportMode,
    onOpenPairing: () -> Unit,
    onOpenQr: () -> Unit,
    onOpenGuide: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                text = stringResource(R.string.tagline),
                style = WaveTelemetryText.MicroLabel,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onOpenQr,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("top_qr_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.QrCodeScanner,
                    contentDescription = stringResource(R.string.action_scan_qr),
                    tint = MaterialTheme.colorScheme.secondary
                )
            }
            IconButton(
                onClick = onOpenGuide,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("top_guide_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.HelpOutline,
                    contentDescription = stringResource(R.string.cd_companion_guide),
                    tint = MaterialTheme.colorScheme.secondary
                )
            }
            Box(
                modifier = Modifier
                    .heightIn(min = 40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                    .testTag("top_pair_button")
                    .clickable(onClick = onOpenPairing)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (transportMode == TransportMode.BLUETOOTH) "Pair BT" else stringResource(R.string.action_pair_pc),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

@Composable
private fun HostIdentityBanner(
    state: WaveUiState,
    onPairClick: () -> Unit,
    onDisconnect: () -> Unit
) {
    val saved = state.savedSettings.hostFor(state.transportMode)
    val (statusLabel, hostLabel, isConnected, isError) = when (val conn = state.connectionState) {
        is ConnectionState.Streaming -> Quad(
            if (conn.direction == StreamDirection.PHONE_TO_PC) {
                stringResource(R.string.status_streaming_outbound)
            } else {
                stringResource(R.string.status_streaming)
            },
            "${conn.host.name} • ${conn.transport.label}",
            true,
            false
        )
        is ConnectionState.ConnectedPaused -> Quad(
            stringResource(R.string.status_paused),
            "${conn.host.name} • ${conn.host.transport.label}",
            true,
            false
        )
        is ConnectionState.Connecting -> Quad(
            stringResource(R.string.status_connecting),
            "${conn.host.name} • ${conn.host.transport.label}",
            false,
            false
        )
        is ConnectionState.Discovering -> Quad(
            stringResource(R.string.status_discovering),
            "${conn.hostCount} PCs detected on LAN",
            false,
            false
        )
        is ConnectionState.Error -> Quad(
            "CONNECTION ISSUE",
            conn.message,
            false,
            true
        )
        is ConnectionState.Disconnected -> {
            if (saved != null) {
                val detail = if (saved.transport == TransportMode.BLUETOOTH) {
                    "${saved.name} • ${saved.bluetoothAddress}"
                } else {
                    "${saved.name} • ${saved.ipAddress}"
                }
                Quad("SAVED ${state.transportMode.label.uppercase()} PC", detail, false, false)
            } else {
                Quad(
                    stringResource(R.string.status_disconnected),
                    if (state.transportMode == TransportMode.BLUETOOTH) "Tap Pair BT to choose PC" else "Tap Pair PC or Scan QR",
                    false,
                    false
                )
            }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(
                if (isError) MaterialTheme.colorScheme.errorContainer
                else MaterialTheme.colorScheme.surfaceContainerLow
            )
            .border(
                1.dp,
                if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outlineVariant,
                MaterialTheme.shapes.medium
            )
            .clickable(enabled = !isConnected, onClick = onPairClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            isError -> MaterialTheme.colorScheme.error
                            state.connectionState is ConnectionState.Streaming -> MaterialTheme.colorScheme.primary
                            isConnected -> MaterialTheme.colorScheme.secondary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(
                    text = statusLabel,
                    style = WaveTelemetryText.MicroLabel,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = hostLabel,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (isConnected) {
            IconButton(
                onClick = onDisconnect,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("disconnect_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.LinkOff,
                    contentDescription = stringResource(R.string.action_disconnect),
                    tint = MaterialTheme.colorScheme.secondary
                )
            }
        } else {
            Icon(
                imageVector = if (state.transportMode == TransportMode.BLUETOOTH) Icons.Rounded.Bluetooth else Icons.Rounded.Computer,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun QuickActionFooter(
    transportMode: TransportMode,
    hasSavedHost: Boolean,
    savedHostName: String?,
    onPairClick: () -> Unit,
    onScanQrClick: () -> Unit,
    onForgetHost: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = onPairClick,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("footer_auto_discover_button")
            ) {
                Text(if (transportMode == TransportMode.BLUETOOTH) "Select Bluetooth PC" else "Auto-Discover PC")
            }
            if (transportMode == TransportMode.WIFI) {
                OutlinedButton(
                    onClick = onScanQrClick,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("footer_scan_qr_button")
                ) {
                    Text("Scan Desktop QR")
                }
            }
        }

        if (hasSavedHost && !savedHostName.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onForgetHost)
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Forget saved PC ($savedHostName)",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private data class Quad<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D
)
