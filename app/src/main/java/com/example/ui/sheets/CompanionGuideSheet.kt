package com.example.ui.sheets

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.WaveTelemetryText

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CompanionGuideSheet(
    onDismiss: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "Windows Desktop Companion",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Native C# .NET 8 WPF + WASAPI & Bluetooth",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("close_guide_sheet")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.cd_close_sheet),
                        tint = MaterialTheme.colorScheme.secondary
                    )
                }
            }

            GuideStepCard(
                step = "01",
                title = "Launch WaveLink Desktop on Windows 10/11",
                body = "Run WaveLink.Desktop.exe (or 'dotnet run' in desktop-companion/WaveLink.Desktop). It binds both WASAPI loopback capture and Windows speaker output automatically."
            )

            GuideStepCard(
                step = "02",
                title = "Wi-Fi Mode (Lowest Latency)",
                body = "Connect both devices to the same Wi-Fi (5 GHz recommended). Allow UDP 49200 / 49202 and TCP 49201 in Windows Defender Firewall, then pair via Auto LAN or Scan QR."
            )

            GuideStepCard(
                step = "03",
                title = "Bluetooth Mode (Router-Free)",
                body = "Pair your phone and PC once in Windows & Android Bluetooth settings, toggle the transport pill to BT, tap Pair PC, and enter the 6-digit PIN shown on WaveLink Desktop."
            )

            GuideStepCard(
                step = "04",
                title = "Bidirectional Audio (PC ↔ Phone)",
                body = "Use PC → Phone to turn your phone into wireless PC speakers/headphones, or switch to Phone → PC to play Android app media audio or mic through your PC speakers."
            )
        }
    }
}

@Composable
private fun GuideStepCard(
    step: String,
    title: String,
    body: String
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.background)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
            .padding(14.dp)
    ) {
        Text(
            text = "STEP $step",
            style = WaveTelemetryText.MicroLabel,
            color = MaterialTheme.colorScheme.secondary
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
