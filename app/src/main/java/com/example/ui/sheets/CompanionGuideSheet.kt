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
                        text = "Native C# .NET 8 WPF + WASAPI",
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
                body = "Run the bundled C# .NET 8 project in desktop-companion/WaveLink.Desktop via Visual Studio or 'dotnet run'. It binds WASAPI loopback directly without virtual audio cables."
            )

            GuideStepCard(
                step = "02",
                title = "Same Wi-Fi & Firewall Ports",
                body = "Ensure your Windows PC and Android phone share the same local Wi-Fi (5 GHz recommended). Allow UDP 49200 / 49202 and TCP 49201 through Windows Defender Firewall if prompted."
            )

            GuideStepCard(
                step = "03",
                title = "Instant QR or Auto-Discovery Pairing",
                body = "Your PC appears automatically under Auto LAN, or tap Scan QR and point your camera at the QR code on the WaveLink Desktop dashboard."
            )

            GuideStepCard(
                step = "04",
                title = "Sub-20ms Tuning",
                body = "Start with the Low (20ms) buffer preset for gaming and video. Switch to Ultra (10ms) on strong 5 GHz Wi-Fi, or Balanced/Stable on congested networks."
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
