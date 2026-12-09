package com.example.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.ConnectionState
import com.example.model.PhoneAudioSource
import com.example.model.StreamDirection
import com.example.ui.theme.WaveTelemetryText

@Composable
fun StreamOrb(
    connectionState: ConnectionState,
    direction: StreamDirection,
    phoneAudioSource: PhoneAudioSource,
    amplitude: Float,
    hasSavedHost: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val haptics = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    val isStreaming = connectionState is ConnectionState.Streaming
    val isConnecting = connectionState is ConnectionState.Connecting
    val isPaused = connectionState is ConnectionState.ConnectedPaused
    val isError = connectionState is ConnectionState.Error

    val pressScale by animateFloatAsState(
        targetValue = if (isPressed) 0.94f else 1.0f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "orb_press_scale"
    )

    val smoothAmplitude by animateFloatAsState(
        targetValue = if (isStreaming) amplitude.coerceIn(0f, 1f) else 0f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "orb_amplitude"
    )

    val infiniteTransition = rememberInfiniteTransition(label = "orb_pulse")
    val breathPhase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "orb_breath"
    )

    val ringExpand by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "orb_wave"
    )

    val primaryColor = MaterialTheme.colorScheme.primary
    val silverColor = MaterialTheme.colorScheme.secondary
    val outlineColor = MaterialTheme.colorScheme.outline
    val surfaceColor = MaterialTheme.colorScheme.surfaceContainer
    val errorColor = MaterialTheme.colorScheme.error
    val cdOrb = stringResource(R.string.cd_stream_orb)

    Box(
        modifier = modifier
            .size(240.dp)
            .scale(pressScale),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(240.dp)) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val baseRadius = size.minDimension * 0.34f

            if (isStreaming) {
                val ripple1 = baseRadius + (size.minDimension * 0.14f * ringExpand) + (smoothAmplitude * 16f)
                val alpha1 = (1f - ringExpand) * (0.28f + smoothAmplitude * 0.35f)
                drawCircle(
                    color = primaryColor.copy(alpha = alpha1.coerceIn(0f, 0.7f)),
                    radius = ripple1,
                    center = center,
                    style = Stroke(width = 1.5.dp.toPx())
                )

                val delayed = (ringExpand + 0.5f) % 1f
                val ripple2 = baseRadius + (size.minDimension * 0.14f * delayed) + (smoothAmplitude * 10f)
                val alpha2 = (1f - delayed) * (0.20f + smoothAmplitude * 0.25f)
                drawCircle(
                    color = silverColor.copy(alpha = alpha2.coerceIn(0f, 0.5f)),
                    radius = ripple2,
                    center = center,
                    style = Stroke(width = 1.dp.toPx())
                )

                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            primaryColor.copy(alpha = 0.12f + smoothAmplitude * 0.14f),
                            Color.Transparent
                        ),
                        center = center,
                        radius = baseRadius * 1.48f
                    ),
                    radius = baseRadius * 1.48f,
                    center = center
                )
            } else {
                val idleRadius = baseRadius + (breathPhase * 6.dp.toPx())
                val idleColor = if (isError) errorColor.copy(alpha = 0.35f) else outlineColor.copy(alpha = 0.5f + breathPhase * 0.25f)
                drawCircle(
                    color = idleColor,
                    radius = idleRadius,
                    center = center,
                    style = Stroke(width = 1.dp.toPx())
                )
            }
        }

        val coreBorderColor = when {
            isError -> errorColor
            isStreaming -> primaryColor
            isPaused || isConnecting -> silverColor
            else -> outlineColor
        }

        val coreFillBrush = when {
            isStreaming -> Brush.radialGradient(
                colors = listOf(
                    MaterialTheme.colorScheme.surfaceContainerHigh,
                    surfaceColor
                )
            )
            else -> Brush.radialGradient(
                colors = listOf(
                    surfaceColor,
                    MaterialTheme.colorScheme.background
                )
            )
        }

        Box(
            modifier = Modifier
                .size(156.dp)
                .clip(CircleShape)
                .background(coreFillBrush)
                .border(
                    width = if (isStreaming) 1.5.dp else 1.dp,
                    color = coreBorderColor,
                    shape = CircleShape
                )
                .testTag("stream_orb_button")
                .semantics { contentDescription = cdOrb }
                .clickable(
                    interactionSource = interactionSource,
                    indication = ripple(bounded = true, color = primaryColor),
                    role = Role.Button,
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onClick()
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                val icon = when {
                    isStreaming && direction == StreamDirection.PHONE_TO_PC && phoneAudioSource == PhoneAudioSource.MICROPHONE -> Icons.Rounded.Mic
                    isStreaming -> Icons.Rounded.GraphicEq
                    isConnecting -> Icons.Rounded.Sync
                    isPaused && direction == StreamDirection.PHONE_TO_PC -> Icons.Rounded.ArrowUpward
                    isPaused -> Icons.Rounded.PlayArrow
                    hasSavedHost && direction == StreamDirection.PHONE_TO_PC -> Icons.Rounded.ArrowUpward
                    hasSavedHost -> Icons.Rounded.PlayArrow
                    else -> Icons.Rounded.Link
                }
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (isError) errorColor else primaryColor,
                    modifier = Modifier.size(34.dp)
                )
                Spacer(modifier = Modifier.height(10.dp))
                val label = when {
                    isStreaming && direction == StreamDirection.PHONE_TO_PC -> "SENDING"
                    isStreaming -> "STREAMING"
                    isConnecting -> "PAIRING"
                    isPaused && direction == StreamDirection.PHONE_TO_PC -> "SEND AUDIO"
                    isPaused -> "RESUME"
                    isError -> "RETRY"
                    hasSavedHost && direction == StreamDirection.PHONE_TO_PC -> "SEND AUDIO"
                    hasSavedHost -> "RECONNECT"
                    else -> "PAIR PC"
                }
                Text(
                    text = label,
                    style = WaveTelemetryText.MicroLabel,
                    color = if (isStreaming) primaryColor else silverColor
                )
                if (isStreaming) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Icon(
                        imageVector = Icons.Rounded.Pause,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }
        }
    }
}
