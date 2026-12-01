package dev.pul.hiresplayer.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pul.hiresplayer.model.*
import dev.pul.hiresplayer.ui.theme.OneUiCardShape
import dev.pul.hiresplayer.ui.theme.OneUiColors
import dev.pul.hiresplayer.ui.theme.OneUiPillShape
import kotlin.math.roundToInt

/**
 * Dedicated Full-Screen Samsung One UI Settings Panel for Auralis:
 * 1. Universal USB DAC Hardware Control (ALL UAC1/UAC2 DACs: KT02H20, FiiO JA11, CX31993,
 *    ALC5686, CS43131, ES9281, Apple USB-C, Generic UAC) + Hardware DAC Volume + Volume-Key Hijack
 * 2. Salt Player-Style Output Audio Settings: Sample Rate (Auto / 44.1k .. 384kHz),
 *    Bit-Depth (Auto / 16 / 24 / 32-bit), Output Policy, Target DAC Priority, Signal Chain Inspector
 * 3. FLAC-Only Multi-Directory Library Management (SAF + Local)
 * 4. Cache, Storage & Config Backup Export/Import
 */
@Composable
fun SettingsScreen(
    config: AppConfig,
    signalChain: SignalChainInfo,
    onBack: () -> Unit,
    onHardwareVolumeChange: (Int) -> Unit,
    onInterceptVolumeKeysToggle: (Boolean) -> Unit,
    onReleaseUsbDac: () -> Unit,
    onOutputModeSelect: (OutputModePolicy) -> Unit,
    onForcedSampleRateSelect: (Int) -> Unit,
    onForcedBitDepthSelect: (Int) -> Unit,
    onTargetDacSelect: (TargetDacPreference) -> Unit,
    onOpenSignalChain: () -> Unit,
    onOpenPeqSheet: () -> Unit,
    onPickSafDirectory: () -> Unit,
    onRemoveDirectory: (ScanDirectory) -> Unit,
    onRescanLibrary: () -> Unit,
    onClearCache: () -> Unit,
    onExportConfig: () -> Unit,
    onImportConfig: () -> Unit
) {
    val sampleRateOptions = listOf(
        0 to "Auto (Bit-Perfect)",
        44100 to "44.1 kHz",
        48000 to "48 kHz",
        88200 to "88.2 kHz",
        96000 to "96 kHz",
        176400 to "176.4 kHz",
        192000 to "192 kHz",
        384000 to "384 kHz"
    )
    val bitDepthOptions = listOf(
        0 to "Auto (Native)",
        16 to "16-bit",
        24 to "24-bit",
        32 to "32-bit"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(OneUiColors.OledBlack)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Samsung One UI Settings Top Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back", tint = OneUiColors.TextPrimary)
            }
            Spacer(Modifier.width(4.dp))
            Column {
                Text(
                    text = "Auralis Settings",
                    style = MaterialTheme.typography.titleLarge.copy(fontSize = 22.sp, fontWeight = FontWeight.SemiBold),
                    color = OneUiColors.TextPrimary
                )
                Text(
                    text = "Universal USB DAC • Bit-Perfect Audio • FLAC Library",
                    style = MaterialTheme.typography.labelSmall,
                    color = OneUiColors.TextSecondary
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // ===== CARD 1: UNIVERSAL HARDWARE USB DAC VOLUME & CONTROL =====
            SettingsSectionHeader("USB DAC Hardware Control (All UAC1 / UAC2 DACs)")
            Surface(shape = OneUiCardShape, color = OneUiColors.CardSurface, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    // Live Connected DAC & Diagnostics
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = signalChain.dacName + if (signalChain.uacVersion > 0) " • UAC ${signalChain.uacVersion}.0" else "",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = if (signalChain.uacVersion > 0) OneUiColors.UsbEmerald else OneUiColors.TextPrimary
                            )
                            Text(
                                text = signalChain.usbDiagnostic,
                                style = MaterialTheme.typography.bodyMedium,
                                color = OneUiColors.TextSecondary
                            )
                            if (signalChain.uacVersion > 0) {
                                Text(
                                    text = "PCM Modes: ${signalChain.supportedModes}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = OneUiColors.HiResGold
                                )
                            }
                        }
                        IconButton(onClick = onOpenSignalChain) {
                            Icon(Icons.Rounded.Insights, contentDescription = "Signal Chain", tint = OneUiColors.OneUiBlue)
                        }
                    }

                    HorizontalDivider(color = OneUiColors.Divider)

                    // Direct Hardware DAC Volume Slider (0..100% + dB + Mute)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                IconButton(
                                    onClick = { onHardwareVolumeChange(if (config.usbHardwareVolumePct == 0) 65 else 0) },
                                    modifier = Modifier.size(30.dp)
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
                                else "${config.usbHardwareVolumePct}% (${String.format("%.1f dB", signalChain.hwVolDb)})",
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
                            text = "Direct DAC hardware Feature Unit control (${String.format("%.0f..%.0f dB", signalChain.hwVolMinDb, signalChain.hwVolMaxDb)}) — software gain stays 100% bit-perfect.",
                            style = MaterialTheme.typography.labelSmall,
                            color = OneUiColors.TextSecondary
                        )
                    }

                    HorizontalDivider(color = OneUiColors.Divider)

                    // Toggle: Phone Volume Buttons Control Hardware DAC Directly
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Volume Keys Control DAC Hardware", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Pressing phone Vol+/Vol- adjusts your USB DAC directly instead of Android software volume.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = OneUiColors.TextSecondary
                            )
                        }
                        Switch(
                            checked = config.interceptVolumeKeysForDac,
                            onCheckedChange = onInterceptVolumeKeysToggle
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = onReleaseUsbDac,
                            shape = OneUiPillShape,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.UsbOff, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Release DAC", maxLines = 1)
                        }
                        Button(
                            onClick = onOpenPeqSheet,
                            shape = OneUiPillShape,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.Equalizer, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("PEQ / JA11", maxLines = 1)
                        }
                    }
                }
            }

            // ===== CARD 2: SALT PLAYER-STYLE SAMPLE RATE, BIT-DEPTH & OUTPUT ROUTING =====
            SettingsSectionHeader("Audio Engine • Sample Rate & Bit-Depth")
            Surface(shape = OneUiCardShape, color = OneUiColors.CardSurface, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    // Sample Rate Picker
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Output Sample Rate", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Choose Auto for true bit-perfect clock switching per FLAC file, or lock a fixed DAC clock (Hermite cubic resampling).",
                            style = MaterialTheme.typography.bodyMedium,
                            color = OneUiColors.TextSecondary
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            sampleRateOptions.forEach { (sr, label) ->
                                FilterChip(
                                    selected = config.forcedSampleRateHz == sr,
                                    onClick = { onForcedSampleRateSelect(sr) },
                                    label = { Text(label) }
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = OneUiColors.Divider)

                    // Bit-Depth Picker
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Output Bit-Depth (USB PCM Format)", style = MaterialTheme.typography.titleMedium)
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            bitDepthOptions.forEach { (bits, label) ->
                                FilterChip(
                                    selected = config.forcedBitDepth == bits,
                                    onClick = { onForcedBitDepthSelect(bits) },
                                    label = { Text(label) }
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = OneUiColors.Divider)

                    // Output Routing Policy
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Output Routing Mode", style = MaterialTheme.typography.titleMedium)
                        OutputModePolicy.entries.forEach { mode ->
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable { onOutputModeSelect(mode) }.padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(selected = config.outputMode == mode, onClick = { onOutputModeSelect(mode) })
                                Spacer(Modifier.width(8.dp))
                                Text(mode.label, style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                    }

                    HorizontalDivider(color = OneUiColors.Divider)

                    // Target DAC Priority
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Target USB DAC Priority", style = MaterialTheme.typography.titleMedium)
                        TargetDacPreference.entries.forEach { pref ->
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable { onTargetDacSelect(pref) }.padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(selected = config.targetDacPreference == pref, onClick = { onTargetDacSelect(pref) })
                                Spacer(Modifier.width(8.dp))
                                Text(pref.label, style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                    }

                    OutlinedButton(
                        onClick = onOpenSignalChain,
                        shape = OneUiPillShape,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.Insights, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Inspect Live Audio Signal Chain")
                    }
                }
            }

            // ===== CARD 3: FLAC-ONLY MULTI-DIRECTORY SCANNER =====
            SettingsSectionHeader("FLAC Library & Scan Folders (Strict fLaC Only)")
            Surface(shape = OneUiCardShape, color = OneUiColors.CardSurface, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("${config.scanDirectories.size} Configured Folder(s)", style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = onPickSafDirectory) { Text("+ Add Folder") }
                    }
                    if (config.scanDirectories.isEmpty()) {
                        Text("No folders selected yet. Tap '+ Add Folder' to scan any directory recursively.", style = MaterialTheme.typography.bodyMedium, color = OneUiColors.TextSecondary)
                    } else {
                        config.scanDirectories.forEach { dir ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(dir.displayName, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(if (dir.isSafTree) "SAF Tree (Recursive FLAC-Only)" else dir.uri, style = MaterialTheme.typography.labelSmall, color = OneUiColors.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                IconButton(onClick = { onRemoveDirectory(dir) }) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "Remove Folder", tint = OneUiColors.DangerRed)
                                }
                            }
                        }
                    }
                    OutlinedButton(onClick = onRescanLibrary, shape = OneUiPillShape, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Rescan All FLAC Folders")
                    }
                }
            }

            // ===== CARD 4: CACHE & PERSISTENT CONFIG BACKUP =====
            SettingsSectionHeader("Cache & Persistent Config")
            Surface(shape = OneUiCardShape, color = OneUiColors.CardSurface, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = onClearCache,
                        shape = OneUiPillShape,
                        colors = ButtonDefaults.buttonColors(containerColor = OneUiColors.CardElevated, contentColor = OneUiColors.HiResGold),
                        modifier = Modifier.fillMaxWidth().height(48.dp)
                    ) {
                        Icon(Icons.Rounded.CleaningServices, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Clear Cache & Rescan Library")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(onClick = onExportConfig, shape = OneUiPillShape, modifier = Modifier.weight(1f)) {
                            Text("Export JSON")
                        }
                        OutlinedButton(onClick = onImportConfig, shape = OneUiPillShape, modifier = Modifier.weight(1f)) {
                            Text("Import JSON")
                        }
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SettingsSectionHeader(text: String) {
    Text(
        text = text.uppercase(),
        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp),
        color = OneUiColors.TextSecondary,
        modifier = Modifier.padding(start = 12.dp, top = 4.dp)
    )
}
