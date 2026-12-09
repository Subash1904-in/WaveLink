package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Speaker
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.example.model.PhoneAudioSource
import com.example.model.StreamDirection
import com.example.model.TransportMode

@Composable
fun TransportDirectionPills(
    transportMode: TransportMode,
    streamDirection: StreamDirection,
    phoneAudioSource: PhoneAudioSource,
    onSelectTransport: (TransportMode) -> Unit,
    onSelectDirection: (StreamDirection) -> Unit,
    onSelectPhoneSource: (PhoneAudioSource) -> Unit,
    modifier: Modifier = Modifier
) {
    val haptics = LocalHapticFeedback.current

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Compact Transport + Direction pills sitting directly above the Stream Orb
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Transport Toggle: Wi-Fi | Bluetooth
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                CompactPillOption(
                    label = "Wi-Fi",
                    icon = Icons.Rounded.Wifi,
                    selected = transportMode == TransportMode.WIFI,
                    testTag = "transport_wifi_pill",
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelectTransport(TransportMode.WIFI)
                    },
                    modifier = Modifier.weight(1f)
                )
                CompactPillOption(
                    label = "BT",
                    icon = Icons.Rounded.Bluetooth,
                    selected = transportMode == TransportMode.BLUETOOTH,
                    testTag = "transport_bt_pill",
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelectTransport(TransportMode.BLUETOOTH)
                    },
                    modifier = Modifier.weight(1f)
                )
            }

            // Direction Toggle: PC -> Phone | Phone -> PC
            Row(
                modifier = Modifier
                    .weight(1.35f)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                CompactPillOption(
                    label = "PC → Phone",
                    icon = Icons.Rounded.Headphones,
                    selected = streamDirection == StreamDirection.PC_TO_PHONE,
                    testTag = "direction_pc_to_phone_pill",
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelectDirection(StreamDirection.PC_TO_PHONE)
                    },
                    modifier = Modifier.weight(1f)
                )
                CompactPillOption(
                    label = "Phone → PC",
                    icon = Icons.Rounded.Speaker,
                    selected = streamDirection == StreamDirection.PHONE_TO_PC,
                    testTag = "direction_phone_to_pc_pill",
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelectDirection(StreamDirection.PHONE_TO_PC)
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Secondary Phone Source selector when Phone -> PC is active
        AnimatedVisibility(
            visible = streamDirection == StreamDirection.PHONE_TO_PC,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                CompactPillOption(
                    label = "Phone Media Audio",
                    icon = Icons.Rounded.GraphicEq,
                    selected = phoneAudioSource == PhoneAudioSource.MEDIA_AUDIO,
                    testTag = "source_media_audio_pill",
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelectPhoneSource(PhoneAudioSource.MEDIA_AUDIO)
                    },
                    modifier = Modifier.weight(1f)
                )
                CompactPillOption(
                    label = "Microphone",
                    icon = Icons.Rounded.Mic,
                    selected = phoneAudioSource == PhoneAudioSource.MICROPHONE,
                    testTag = "source_microphone_pill",
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelectPhoneSource(PhoneAudioSource.MICROPHONE)
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun CompactPillOption(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    testTag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bgColor by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerLow,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "pill_bg"
    )
    val fgColor by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "pill_fg"
    )

    Box(
        modifier = modifier
            .heightIn(min = 42.dp)
            .clip(CircleShape)
            .background(bgColor)
            .testTag(testTag)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fgColor,
                modifier = Modifier.size(14.dp)
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = fgColor,
                maxLines = 1
            )
        }
    }
}
