package dev.pul.hiresplayer.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.pul.hiresplayer.model.AppConfig
import dev.pul.hiresplayer.model.DacKind
import dev.pul.hiresplayer.ui.theme.OneUiCardShape
import dev.pul.hiresplayer.ui.theme.OneUiColors
import kotlin.math.roundToInt

/**
 * Samsung One UI Bottom Sheet for FiiO JA11 (0x2972:0x0102) Hardware Control & Local PEQ:
 * - Hardware Volume (0..60)
 * - Auto Preamp toggle + real-time headroom dB readout
 * - JA11 Onboard EQ Program selector (Vocal, Classic, Bass, User 1, Off/Bypass)
 * - 5-Band Parametric EQ sliders (-12..+12 dB) + Local PEQ preset slots
 * - Save User 1 PEQ + Master Gain permanently to FiiO JA11 onboard flash (CMD 0x19)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Ja11ControlSheet(
    config: AppConfig,
    connectedDac: DacKind,
    onHwVolumeChange: (Int) -> Unit,
    onAutoPreampToggle: (Boolean) -> Unit,
    onEqProgramSelect: (Int) -> Unit,
    onBandGainChange: (Int, Float) -> Unit,
    onLocalPeqSlotSelect: (Int) -> Unit,
    onSaveFlash: () -> Unit,
    onDismiss: () -> Unit
) {
    val isJa11 = connectedDac == DacKind.FIIO_JA11
    val eqLabels = listOf("Vocal", "Classic", "Bass", "User 1", "Bypass")
    val localSlots = listOf("Bypass", "Harman", "Warm", "Vocal", "Custom")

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
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = if (isJa11) "FiiO JA11 • Hardware DSP & Volume" else "Local PEQ & Auto Preamp",
                style = MaterialTheme.typography.titleLarge,
                color = OneUiColors.TextPrimary
            )

            // 1. Hardware Volume (0-60) for FiiO JA11
            if (isJa11) {
                Surface(shape = OneUiCardShape, color = OneUiColors.CardElevated) {
                    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("JA11 Hardware Volume", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "${config.ja11HwVolume} / 60",
                                style = MaterialTheme.typography.labelLarge,
                                color = OneUiColors.HiResGold
                            )
                        }
                        Slider(
                            value = config.ja11HwVolume.toFloat(),
                            onValueChange = { onHwVolumeChange(it.roundToInt()) },
                            valueRange = 0f..60f,
                            steps = 59
                        )
                    }
                }
            }

            // 2. Auto Preamp Headroom Card
            Surface(shape = OneUiCardShape, color = OneUiColors.CardElevated) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Auto Preamp (Anti-Clip)", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = String.format("Active Master Gain: %.1f dB", config.ja11PreampDb),
                            style = MaterialTheme.typography.bodyMedium,
                            color = OneUiColors.TextSecondary
                        )
                    }
                    Switch(
                        checked = config.ja11AutoPreampEnabled,
                        onCheckedChange = onAutoPreampToggle
                    )
                }
            }

            // 3. Hardware EQ Program (JA11) or Local PEQ Preset Slot
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = if (isJa11) "JA11 Onboard EQ Program" else "Local PEQ Preset Slot",
                    style = MaterialTheme.typography.labelLarge,
                    color = OneUiColors.TextSecondary
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val items = if (isJa11) eqLabels else localSlots
                    val selected = if (isJa11) config.ja11EqProgram else config.localPeqSlot
                    items.forEachIndexed { idx, label ->
                        FilterChip(
                            selected = selected == idx,
                            onClick = { if (isJa11) onEqProgramSelect(idx) else onLocalPeqSlotSelect(idx) },
                            label = { Text(label, maxLines = 1) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            // 4. 5-Band Parametric EQ Sliders
            Surface(shape = OneUiCardShape, color = OneUiColors.CardElevated) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "5-Band Parametric EQ (-12 to +12 dB)",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                    )
                    config.peqBands.forEach { band ->
                        val fLabel = if (band.freqHz >= 1000f) String.format("%.1fkHz", band.freqHz / 1000f)
                        else "${band.freqHz.roundToInt()}Hz"
                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("Band ${band.bandIndex + 1} • $fLabel (Q ${String.format("%.1f", band.qFactor)})",
                                    style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    String.format("%+.1f dB", band.gainDb),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = OneUiColors.OneUiBlue
                                )
                            }
                            Slider(
                                value = band.gainDb,
                                onValueChange = { onBandGainChange(band.bandIndex, it) },
                                valueRange = -12f..12f
                            )
                        }
                    }
                }
            }

            if (isJa11) {
                Button(
                    onClick = onSaveFlash,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = OneUiCardShape
                ) {
                    Text("Save User 1 & Preamp to JA11 Flash")
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}
