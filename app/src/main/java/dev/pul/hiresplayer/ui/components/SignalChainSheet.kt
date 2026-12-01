package dev.pul.hiresplayer.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.pul.hiresplayer.model.AppConfig
import dev.pul.hiresplayer.model.FlacTrack
import dev.pul.hiresplayer.model.SignalChainInfo
import dev.pul.hiresplayer.ui.theme.OneUiCardShape
import dev.pul.hiresplayer.ui.theme.OneUiColors
import dev.pul.hiresplayer.ui.theme.OneUiPillShape
import kotlin.math.roundToInt

/**
 * Salt Player-style Audio Quality & Signal Chain Inspector Bottom Sheet:
 * Shows the complete lossless audio pipeline from Source FLAC -> Rust Decoder & Ring Buffer ->
 * DSP/Resampler -> Hardware USB DAC / Oboe Output, plus instant Direct Hardware DAC Volume control!
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SignalChainSheet(
    track: FlacTrack?,
    config: AppConfig,
    chain: SignalChainInfo,
    onHardwareVolumeChange: (Int) -> Unit,
    onOpenFullSettings: () -> Unit,
    onOpenPeqSheet: () -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = OneUiColors.CardSurface,
        shape = OneUiCardShape
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Audio Quality & Signal Path", style = MaterialTheme.typography.titleLarge)
                Surface(
                    shape = OneUiPillShape,
                    color = if (chain.bitPerfect) OneUiColors.UsbEmerald.copy(alpha = 0.20f) else OneUiColors.CardElevated
                ) {
                    Text(
                        text = if (chain.bitPerfect) "BIT-PERFECT" else "ACTIVE DSP / SYS",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = if (chain.bitPerfect) OneUiColors.UsbEmerald else OneUiColors.HiResGold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }

            // Stage 1: Source FLAC
            SignalStageCard(
                stepLabel = "1. SOURCE FILE",
                title = if (track != null) "FLAC Lossless • ${formatHz(track.sampleRateHz)} / ${track.bitDepth}-bit" else "No FLAC Loaded",
                subtitle = if (track != null) "${track.bitrateKbps} kbps • ${if (track.channels == 2) "Stereo" else "Mono"} • ${track.displayName}" else "Select a verified .flac track",
                accent = OneUiColors.HiResGold
            )

            // Stage 2: Rust Core Decoder & Lock-Free SPSC Ring
            val ringPct = if (chain.ringCapacityFrames > 0) (chain.ringBufferedFrames * 100 / chain.ringCapacityFrames) else 0
            SignalStageCard(
                stepLabel = "2. RUST DECODER & LOCK-FREE RING",
                title = "claxon Native ${if (chain.sourceBitDepth > 0) "${chain.sourceBitDepth}-bit" else ""} PCM • Buffer $ringPct%",
                subtitle = "${chain.ringBufferedFrames} / ${chain.ringCapacityFrames} frames • Underruns: ${chain.underruns}",
                accent = OneUiColors.OneUiBlue
            )

            // Stage 3: DSP & Sample Rate Stage
            val dspTitle = when {
                chain.bitPerfect -> "Direct Bit-Perfect Bypass (0 dB SW)"
                config.forcedSampleRateHz > 0 && config.forcedSampleRateHz != chain.sourceSampleRateHz ->
                    "Hermite Cubic Resampler -> ${formatHz(config.forcedSampleRateHz)}"
                config.localPeqEnabled -> "5-Band Biquad PEQ + Preamp (${String.format("%.1f", config.ja11PreampDb)} dB)"
                else -> "Float32 System Path"
            }
            SignalStageCard(
                stepLabel = "3. DSP / RESAMPLER / VOLUME STAGE",
                title = dspTitle,
                subtitle = if (chain.bitPerfect) "Software volume locked at 100% — controlled by DAC hardware" else "Configured via Output & PEQ Settings",
                accent = if (chain.bitPerfect) OneUiColors.UsbEmerald else OneUiColors.HiResGold
            )

            // Stage 4: Hardware DAC / Output Device
            val uacTag = if (chain.uacVersion > 0) " (UAC ${chain.uacVersion}.0)" else ""
            SignalStageCard(
                stepLabel = "4. HARDWARE OUTPUT",
                title = "${chain.outputBackend} • ${chain.dacName}$uacTag",
                subtitle = "${formatHz(chain.outputSampleRateHz)} / ${chain.outputBitDepth}-bit (${chain.outputPcmFormat}) • Modes: ${chain.supportedModes}",
                accent = if (chain.uacVersion > 0) OneUiColors.UsbEmerald else OneUiColors.OneUiBlue
            )

            // Direct Hardware DAC Volume Control Slider (ALL UAC1/UAC2 DACs!)
            Surface(shape = OneUiCardShape, color = OneUiColors.CardElevated, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            IconButton(
                                onClick = { onHardwareVolumeChange(if (config.usbHardwareVolumePct == 0) 65 else 0) },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    imageVector = if (config.usbHardwareVolumePct == 0) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                                    contentDescription = "Mute DAC",
                                    tint = OneUiColors.UsbEmerald
                                )
                            }
                            Text("Hardware DAC Volume", style = MaterialTheme.typography.titleMedium)
                        }
                        Text(
                            text = if (config.usbHardwareVolumePct == 0) "MUTED"
                            else "${config.usbHardwareVolumePct}% (${String.format("%.1f dB", chain.hwVolDb)})",
                            style = MaterialTheme.typography.labelLarge,
                            color = OneUiColors.HiResGold
                        )
                    }
                    Slider(
                        value = config.usbHardwareVolumePct.toFloat(),
                        onValueChange = { onHardwareVolumeChange(it.roundToInt()) },
                        valueRange = 0f..100f
                    )
                    Text(
                        text = "Controls UAC1/UAC2 Hardware Feature Unit (${String.format("%.0f..%.0f dB", chain.hwVolMinDb, chain.hwVolMaxDb)}) directly — zero digital bit loss!",
                        style = MaterialTheme.typography.labelSmall,
                        color = OneUiColors.TextSecondary
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { onDismiss(); onOpenPeqSheet() },
                    shape = OneUiPillShape,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.Equalizer, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("PEQ / JA11")
                }
                Button(
                    onClick = { onDismiss(); onOpenFullSettings() },
                    shape = OneUiPillShape,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Audio Settings")
                }
            }
            Spacer(Modifier.height(14.dp))
        }
    }
}

@Composable
private fun SignalStageCard(stepLabel: String, title: String, subtitle: String, accent: Color) {
    Surface(shape = OneUiCardShape, color = OneUiColors.CardElevated, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(stepLabel, style = MaterialTheme.typography.labelSmall, color = accent)
            Text(title, style = MaterialTheme.typography.titleMedium, color = OneUiColors.TextPrimary)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = OneUiColors.TextSecondary)
        }
    }
}

private fun formatHz(srHz: Int): String {
    if (srHz <= 0) return "-- kHz"
    return if (srHz % 1000 == 0) "${srHz / 1000} kHz" else String.format("%.1f kHz", srHz / 1000.0)
}
