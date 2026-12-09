package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.model.StreamTelemetry
import com.example.ui.theme.WaveTelemetryText
import java.util.Locale

@Composable
fun TelemetryStrip(
    telemetry: StreamTelemetry,
    isStreaming: Boolean,
    modifier: Modifier = Modifier
) {
    val shape = MaterialTheme.shapes.medium
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
            .padding(horizontal = 16.dp, vertical = 14.dp)
            .testTag("telemetry_strip"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        TelemetryCell(
            label = "LATENCY",
            value = if (isStreaming) "${telemetry.totalEstimatedLatencyMs} ms" else "— ms",
            highlight = isStreaming
        )
        VerticalHairline()
        TelemetryCell(
            label = "JITTER",
            value = if (isStreaming) String.format(Locale.US, "%.1f ms", telemetry.jitterMs) else "— ms",
            highlight = false
        )
        VerticalHairline()
        TelemetryCell(
            label = "LOSS",
            value = if (isStreaming) String.format(Locale.US, "%.1f%%", telemetry.packetLossPercent) else "0.0%",
            highlight = false
        )
        VerticalHairline()
        TelemetryCell(
            label = "AUDIO",
            value = "${telemetry.sampleRateHz / 1000}kHz",
            highlight = false
        )
    }
}

@Composable
private fun TelemetryCell(
    label: String,
    value: String,
    highlight: Boolean
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label,
            style = WaveTelemetryText.MicroLabel,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = value,
            style = WaveTelemetryText.MetricCompact,
            color = if (highlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary
        )
    }
}

@Composable
private fun VerticalHairline() {
    Spacer(
        modifier = Modifier
            .width(1.dp)
            .height(26.dp)
            .background(MaterialTheme.colorScheme.outlineVariant)
    )
}
