package dev.pul.hiresplayer.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pul.hiresplayer.model.AudioPathStatus
import dev.pul.hiresplayer.model.DacKind
import dev.pul.hiresplayer.ui.theme.OneUiColors
import dev.pul.hiresplayer.ui.theme.OneUiPillShape

/**
 * Real-time Audio Output Path Badge shown prominently in Now Playing & Library:
 * - `USB DIRECT • KT02H20 • 96kHz / 24-bit (Bit-Perfect)`
 * - `USB DIRECT • FiiO JA11 • 192kHz / 24-bit` (clickable for quick JA11 PEQ / HW Volume sheet!)
 * - `AAUDIO • BLUETOOTH / SYSTEM`
 */
@Composable
fun AudioPathBadge(
    status: AudioPathStatus,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val accent = when {
        status.isUsbDirect && status.dacKind == DacKind.FIIO_JA11 -> OneUiColors.HiResGold
        status.isUsbDirect -> OneUiColors.UsbEmerald
        else -> OneUiColors.OneUiBlue
    }

    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = OneUiPillShape,
        color = OneUiColors.CardElevated,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.55f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = if (status.isUsbDirect) Icons.Rounded.Usb else Icons.Rounded.BluetoothAudio,
                contentDescription = "Audio Path",
                tint = accent,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = status.badgeText,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                color = OneUiColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (status.dacKind == DacKind.FIIO_JA11) {
                Icon(
                    imageVector = Icons.Rounded.GraphicEq,
                    contentDescription = "JA11 PEQ & HW Volume",
                    tint = OneUiColors.HiResGold,
                    modifier = Modifier.size(15.dp)
                )
            }
        }
    }
}
