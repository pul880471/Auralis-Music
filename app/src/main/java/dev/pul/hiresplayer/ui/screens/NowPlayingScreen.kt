package dev.pul.hiresplayer.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pul.hiresplayer.model.*
import dev.pul.hiresplayer.ui.components.AudioPathBadge
import dev.pul.hiresplayer.ui.theme.*

/**
 * Samsung Music One UI Now Playing Screen:
 * - Soft ambient vertical gradient derived dynamically from the track's album art fading into `#000000` OLED
 * - Large centered `24dp` rounded Album Art card + real-time Audio Path Badge
 * - Bottom-heavy thumb-friendly Samsung Music transport controls + Queue & JA11 PEQ quick actions
 */
@Composable
fun NowPlayingScreen(
    config: AppConfig,
    playback: PlaybackSnapshot,
    audioPath: AudioPathStatus,
    coverBitmap: Bitmap?,
    onBack: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSeekMs: (Long) -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onOpenSignalChain: () -> Unit,
    onOpenJa11Sheet: () -> Unit,
    onOpenQueue: () -> Unit
) {
    val track = playback.currentTrack
    val accent = remember(coverBitmap) { extractDynamicAccent(coverBitmap) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    0.0f to accent.copy(alpha = 0.34f),
                    0.48f to Color(0xFF0E0E13),
                    1.0f to OneUiColors.OledBlack
                )
            )
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 22.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // 1. Minimal Samsung Music Top Bar + Audio Path Badge
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "Back", tint = OneUiColors.TextPrimary, modifier = Modifier.size(30.dp))
                }
                Text(
                    text = track?.album ?: "Auralis",
                    style = MaterialTheme.typography.titleMedium,
                    color = OneUiColors.TextPrimary.copy(alpha = 0.85f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                    textAlign = TextAlign.Center
                )
                IconButton(onClick = onOpenQueue) {
                    Icon(Icons.AutoMirrored.Rounded.QueueMusic, contentDescription = "Up Next Queue", tint = OneUiColors.TextPrimary)
                }
            }

            Spacer(Modifier.height(6.dp))
            AudioPathBadge(status = audioPath, onClick = onOpenSignalChain)
        }

        // 2. Centered Large 24dp Rounded Album Art Card
        Surface(
            shape = OneUiCardShape,
            color = OneUiColors.CardSurface,
            shadowElevation = 18.dp,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .padding(horizontal = 6.dp, vertical = 8.dp)
        ) {
            if (coverBitmap != null) {
                Image(
                    bitmap = coverBitmap.asImageBitmap(),
                    contentDescription = "FLAC Album Art",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clip(OneUiCardShape)
                )
            } else {
                val (c1, c2) = remember(track?.album) { coverGradientForKey(track?.album ?: "Auralis") }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Brush.linearGradient(listOf(c1, c2))),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Rounded.Album, contentDescription = null, tint = Color.White.copy(alpha = 0.85f), modifier = Modifier.size(92.dp))
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = track?.formatSpecLabel ?: "AURALIS LOSSLESS FLAC",
                            style = MaterialTheme.typography.labelLarge,
                            color = Color.White.copy(alpha = 0.92f)
                        )
                    }
                }
            }
        }

        // 3. Bottom-Heavy Samsung Music Thumb-Zone Controls
        Column(
            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Track Title, Artist & PEQ quick button row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = track?.title ?: "No Track Playing",
                        style = MaterialTheme.typography.headlineMedium,
                        color = OneUiColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = track?.artist ?: "Select a FLAC file from Library",
                        style = MaterialTheme.typography.bodyLarge,
                        color = OneUiColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = onOpenJa11Sheet) {
                    Icon(
                        Icons.Rounded.Equalizer,
                        contentDescription = "FiiO JA11 & PEQ",
                        tint = if (audioPath.dacKind == DacKind.FIIO_JA11) OneUiColors.HiResGold else OneUiColors.TextPrimary
                    )
                }
            }

            if (track != null) {
                Surface(
                    onClick = onOpenSignalChain,
                    shape = OneUiPillShape,
                    color = OneUiColors.CardElevated.copy(alpha = 0.85f)
                ) {
                    Text(
                        text = track.formatSpecLabel + if (playback.gaplessQueued) " • Gapless" else "",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = OneUiColors.HiResGold,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                    )
                }
            }

            // Scrubber
            val dur = playback.durationMs.coerceAtLeast(1L)
            val pos = playback.positionMs.coerceIn(0L, dur)
            var draggingPos by remember(track?.uri) { mutableStateOf<Float?>(null) }

            Column {
                Slider(
                    value = draggingPos ?: pos.toFloat(),
                    onValueChange = { draggingPos = it },
                    onValueChangeFinished = {
                        draggingPos?.let { onSeekMs(it.toLong()) }
                        draggingPos = null
                    },
                    valueRange = 0f..dur.toFloat(),
                    colors = SliderDefaults.colors(
                        thumbColor = Color.White,
                        activeTrackColor = accent,
                        inactiveTrackColor = Color.White.copy(alpha = 0.22f)
                    )
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(formatTimeMs((draggingPos?.toLong()) ?: pos), style = MaterialTheme.typography.labelSmall, color = OneUiColors.TextSecondary)
                    Text(formatTimeMs(dur), style = MaterialTheme.typography.labelSmall, color = OneUiColors.TextSecondary)
                }
            }

            // Primary Samsung Music Transport Row (Shuffle | Prev | Big Play/Pause | Next | Repeat)
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                IconButton(onClick = onToggleShuffle) {
                    Icon(
                        Icons.Rounded.Shuffle,
                        contentDescription = "Shuffle",
                        tint = if (config.shuffleEnabled) accent else OneUiColors.TextSecondary
                    )
                }
                IconButton(onClick = onPrevious, modifier = Modifier.size(54.dp)) {
                    Icon(Icons.Rounded.SkipPrevious, contentDescription = "Previous", tint = Color.White, modifier = Modifier.size(38.dp))
                }
                Surface(
                    onClick = onTogglePlayPause,
                    shape = CircleShape,
                    color = accent,
                    modifier = Modifier.size(72.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (playback.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = "Play/Pause",
                            tint = Color.White,
                            modifier = Modifier.size(40.dp)
                        )
                    }
                }
                IconButton(onClick = onNext, modifier = Modifier.size(54.dp)) {
                    Icon(Icons.Rounded.SkipNext, contentDescription = "Next", tint = Color.White, modifier = Modifier.size(38.dp))
                }
                IconButton(onClick = onCycleRepeat) {
                    val icon = if (config.repeatMode == RepeatMode.ONE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat
                    val tint = if (config.repeatMode == RepeatMode.OFF) OneUiColors.TextSecondary else accent
                    Icon(icon, contentDescription = "Repeat", tint = tint)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueBottomSheet(
    queue: List<FlacTrack>,
    currentTrack: FlacTrack?,
    onSelectTrack: (FlacTrack) -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = OneUiColors.CardSurface,
        shape = OneUiCardShape
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
            Text("Up Next (${queue.size} FLAC)", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(10.dp))
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                contentPadding = PaddingValues(bottom = 24.dp)
            ) {
                items(queue, key = { it.uri }) { item ->
                    val active = item.uri == currentTrack?.uri
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectTrack(item); onDismiss() }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (active) Icons.Rounded.GraphicEq else Icons.Rounded.MusicNote,
                            contentDescription = null,
                            tint = if (active) OneUiColors.SamsungMusicPink else OneUiColors.TextSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                item.title,
                                style = MaterialTheme.typography.titleMedium,
                                color = if (active) OneUiColors.SamsungMusicPink else OneUiColors.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "${item.artist} • ${item.formatSpecLabel}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = OneUiColors.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatTimeMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return String.format("%d:%02d", min, sec)
}
