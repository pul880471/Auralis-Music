package dev.pul.hiresplayer.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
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
import androidx.compose.ui.unit.sp
import dev.pul.hiresplayer.model.*
import dev.pul.hiresplayer.ui.components.AudioPathBadge
import dev.pul.hiresplayer.ui.theme.*

/**
 * Authentic Samsung Music One UI OLED Library Screen:
 * - Clean minimal top bar: `Auralis` + live Search icon + 3-dot Overflow menu
 * - Horizontal Samsung Music text tabs (`Tracks` | `Albums` | `Folders` | `Artists` | `Playlists`)
 *   with large bold active tab & muted inactive tabs
 * - Sweeping `28dp` top-rounded content sheet (`#17171A` on true `#000000` OLED)
 * - 2-column square rounded (`22dp`) Album & Folder cover cards just like Samsung Music
 * - Signature floating Samsung Music Pill Mini-Player at the bottom (circular art, title/artist,
 *   Prev / Play-Pause / Next / Queue controls, tinted dynamically from album artwork!)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    config: AppConfig,
    tracks: List<FlacTrack>,
    thumbnails: Map<String, Bitmap>,
    isScanning: Boolean,
    playback: PlaybackSnapshot,
    audioPath: AudioPathStatus,
    coverBitmap: Bitmap?,
    onRequestThumbnail: (FlacTrack) -> Unit,
    onPickSafDirectory: () -> Unit,
    onRemoveDirectory: (ScanDirectory) -> Unit,
    onRescan: () -> Unit,
    onPlayTrack: (FlacTrack, List<FlacTrack>) -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onOpenNowPlaying: () -> Unit,
    onOpenQueue: () -> Unit,
    onOpenSignalChain: () -> Unit,
    onOpenPeqSheet: () -> Unit,
    onOpenSettingsScreen: () -> Unit,
    onCreatePlaylist: (String) -> Unit,
    onDeletePlaylist: (String) -> Unit,
    onClearCache: () -> Unit
) {
    val tabs = listOf("Tracks", "Albums", "Folders", "Artists", "Playlists")
    var selectedTab by remember { mutableIntStateOf(0) }
    var searchOpen by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var overflowExpanded by remember { mutableStateOf(false) }
    var showCreatePlaylistDialog by remember { mutableStateOf(false) }
    var newPlaylistName by remember { mutableStateOf("") }

    val filteredTracks = remember(tracks, searchQuery) {
        if (searchQuery.isBlank()) tracks
        else {
            val q = searchQuery.trim().lowercase()
            tracks.filter {
                it.title.lowercase().contains(q) ||
                    it.artist.lowercase().contains(q) ||
                    it.album.lowercase().contains(q) ||
                    it.folderName.lowercase().contains(q)
            }
        }
    }

    val pillAccent = remember(coverBitmap) { extractDynamicAccent(coverBitmap) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(OneUiColors.OledBlack)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // 1. Samsung Music Minimal Top App Bar ("Auralis" + Search + 3-dot menu)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                if (searchOpen) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text("Search FLAC tracks, albums, folders...", maxLines = 1) },
                        singleLine = true,
                        shape = OneUiPillShape,
                        modifier = Modifier.weight(1f).height(50.dp),
                        trailingIcon = {
                            IconButton(onClick = {
                                searchQuery = ""
                                searchOpen = false
                            }) {
                                Icon(Icons.Rounded.Close, contentDescription = "Close Search")
                            }
                        }
                    )
                } else {
                    Text(
                        text = "Auralis",
                        style = MaterialTheme.typography.titleLarge.copy(
                            fontSize = 22.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-0.3).sp
                        ),
                        color = OneUiColors.TextPrimary
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { searchOpen = true }) {
                            Icon(Icons.Rounded.Search, contentDescription = "Search", tint = OneUiColors.TextPrimary)
                        }
                        IconButton(onClick = onOpenSettingsScreen) {
                            Icon(Icons.Rounded.Settings, contentDescription = "Settings", tint = OneUiColors.TextPrimary)
                        }
                        Box {
                            IconButton(onClick = { overflowExpanded = true }) {
                                Icon(Icons.Rounded.MoreVert, contentDescription = "More Options", tint = OneUiColors.TextPrimary)
                            }
                            DropdownMenu(
                                expanded = overflowExpanded,
                                onDismissRequest = { overflowExpanded = false },
                                containerColor = OneUiColors.CardElevated,
                                shape = RoundedCornerShape(18.dp)
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Add FLAC Folder") },
                                    leadingIcon = { Icon(Icons.Rounded.CreateNewFolder, contentDescription = null) },
                                    onClick = { overflowExpanded = false; onPickSafDirectory() }
                                )
                                DropdownMenuItem(
                                    text = { Text("Rescan Library") },
                                    leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
                                    onClick = { overflowExpanded = false; onRescan() }
                                )
                                DropdownMenuItem(
                                    text = { Text("Signal Chain & HW DAC Vol") },
                                    leadingIcon = { Icon(Icons.Rounded.Insights, contentDescription = null) },
                                    onClick = { overflowExpanded = false; onOpenSignalChain() }
                                )
                                DropdownMenuItem(
                                    text = { Text("FiiO JA11 & Local PEQ") },
                                    leadingIcon = { Icon(Icons.Rounded.Equalizer, contentDescription = null) },
                                    onClick = { overflowExpanded = false; onOpenPeqSheet() }
                                )
                                DropdownMenuItem(
                                    text = { Text("Settings") },
                                    leadingIcon = { Icon(Icons.Rounded.Settings, contentDescription = null) },
                                    onClick = { overflowExpanded = false; onOpenSettingsScreen() }
                                )
                                DropdownMenuItem(
                                    text = { Text("Clear Cache") },
                                    leadingIcon = { Icon(Icons.Rounded.CleaningServices, contentDescription = null) },
                                    onClick = { overflowExpanded = false; onClearCache() }
                                )
                            }
                        }
                    }
                }
            }

            // 2. Signature Samsung Music Scrollable Horizontal Text Tabs (Bold Active vs Muted Inactive)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(22.dp)
            ) {
                tabs.forEachIndexed { idx, title ->
                    val active = selectedTab == idx
                    Text(
                        text = title,
                        fontSize = if (active) 22.sp else 16.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        color = if (active) OneUiColors.TextPrimary else OneUiColors.TextSecondary.copy(alpha = 0.72f),
                        modifier = Modifier
                            .clickable { selectedTab = idx }
                            .padding(vertical = 2.dp)
                    )
                }
            }

            // Compact Real-Time Hi-Res Audio Path Pill tucked cleanly above the content sheet (tap -> Salt Signal Chain!)
            Box(modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp)) {
                AudioPathBadge(status = audioPath, onClick = onOpenSignalChain)
            }

            if (isScanning) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                    color = OneUiColors.OneUiBlue
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            // 3. Sweeping Samsung Music Top-Rounded Content Container (28dp radius, #17171A)
            Surface(
                shape = OneUiSheetTopShape,
                color = OneUiColors.CardSurface,
                modifier = Modifier.fillMaxWidth().weight(1f)
            ) {
                val bottomClearance = if (playback.currentTrack != null) 92.dp else 18.dp
                when (selectedTab) {
                    0 -> SamsungTracksList(
                        tracks = filteredTracks,
                        thumbnails = thumbnails,
                        activeTrack = playback.currentTrack,
                        bottomPadding = bottomClearance,
                        onRequestThumbnail = onRequestThumbnail,
                        onPlayTrack = onPlayTrack,
                        onPickSafDirectory = onPickSafDirectory
                    )
                    1 -> SamsungAlbumsGrid(
                        tracks = filteredTracks,
                        thumbnails = thumbnails,
                        bottomPadding = bottomClearance,
                        onRequestThumbnail = onRequestThumbnail,
                        onPlayAlbum = { list -> if (list.isNotEmpty()) onPlayTrack(list.first(), list) }
                    )
                    2 -> SamsungFoldersGrid(
                        directories = config.scanDirectories,
                        tracks = filteredTracks,
                        thumbnails = thumbnails,
                        bottomPadding = bottomClearance,
                        onRequestThumbnail = onRequestThumbnail,
                        onPickSafDirectory = onPickSafDirectory,
                        onRemoveDirectory = onRemoveDirectory,
                        onPlayFolder = { list -> if (list.isNotEmpty()) onPlayTrack(list.first(), list) }
                    )
                    3 -> SamsungArtistsList(
                        tracks = filteredTracks,
                        bottomPadding = bottomClearance,
                        onPlayArtist = { list -> if (list.isNotEmpty()) onPlayTrack(list.first(), list) }
                    )
                    4 -> SamsungPlaylistsTab(
                        playlists = config.playlists,
                        allTracks = tracks,
                        bottomPadding = bottomClearance,
                        onCreateClick = { showCreatePlaylistDialog = true },
                        onDeletePlaylist = onDeletePlaylist,
                        onPlayPlaylist = { list -> if (list.isNotEmpty()) onPlayTrack(list.first(), list) }
                    )
                }
            }
        }

        // 4. Iconic Samsung Music Floating Pill Mini-Player pinned cleanly at the bottom!
        if (playback.currentTrack != null) {
            SamsungFloatingPillMiniPlayer(
                track = playback.currentTrack,
                isPlaying = playback.isPlaying,
                coverBitmap = coverBitmap ?: thumbnails[playback.currentTrack.uri],
                accentColor = pillAccent,
                onOpenNowPlaying = onOpenNowPlaying,
                onPrevious = onPrevious,
                onTogglePlayPause = onTogglePlayPause,
                onNext = onNext,
                onOpenQueue = onOpenQueue,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            )
        }
    }

    if (showCreatePlaylistDialog) {
        AlertDialog(
            onDismissRequest = { showCreatePlaylistDialog = false },
            containerColor = OneUiColors.CardElevated,
            title = { Text("New FLAC Playlist") },
            text = {
                OutlinedTextField(
                    value = newPlaylistName,
                    onValueChange = { newPlaylistName = it },
                    placeholder = { Text("e.g. 24-bit Studio Masters") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onCreatePlaylist(newPlaylistName)
                    newPlaylistName = ""
                    showCreatePlaylistDialog = false
                }) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { showCreatePlaylistDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun SamsungTracksList(
    tracks: List<FlacTrack>,
    thumbnails: Map<String, Bitmap>,
    activeTrack: FlacTrack?,
    bottomPadding: androidx.compose.ui.unit.Dp,
    onRequestThumbnail: (FlacTrack) -> Unit,
    onPlayTrack: (FlacTrack, List<FlacTrack>) -> Unit,
    onPickSafDirectory: () -> Unit
) {
    if (tracks.isEmpty()) {
        Column(
            modifier = Modifier.fillMaxSize().padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(Icons.Rounded.LibraryMusic, contentDescription = null, tint = OneUiColors.OneUiBlue, modifier = Modifier.size(52.dp))
            Spacer(Modifier.height(14.dp))
            Text("No FLAC Music Found", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(6.dp))
            Text(
                "Tap below to choose any folder (Internal, SD Card, or USB OTG). Auralis strictly admits verified 16-bit & 24-bit FLAC streams.",
                style = MaterialTheme.typography.bodyMedium,
                color = OneUiColors.TextSecondary,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(18.dp))
            Button(onClick = onPickSafDirectory, shape = OneUiPillShape) {
                Icon(Icons.Rounded.CreateNewFolder, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Select FLAC Folder")
            }
        }
        return
    }

    LazyColumn(contentPadding = PaddingValues(top = 12.dp, bottom = bottomPadding)) {
        // Samsung Music top quick action bar (Shuffle / Play All + Track count)
        item {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilledTonalButton(
                        onClick = { onPlayTrack(tracks.random(), tracks.shuffled()) },
                        shape = OneUiPillShape,
                        colors = ButtonDefaults.filledTonalButtonColors(containerColor = OneUiColors.CardElevated),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Rounded.Shuffle, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Shuffle", style = MaterialTheme.typography.labelLarge)
                    }
                    FilledTonalButton(
                        onClick = { onPlayTrack(tracks.first(), tracks) },
                        shape = OneUiPillShape,
                        colors = ButtonDefaults.filledTonalButtonColors(containerColor = OneUiColors.CardElevated),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Play all", style = MaterialTheme.typography.labelLarge)
                    }
                }
                Text(
                    "${tracks.size} FLAC",
                    style = MaterialTheme.typography.labelSmall,
                    color = OneUiColors.TextSecondary
                )
            }
        }

        items(tracks, key = { it.uri }) { track ->
            LaunchedEffect(track.uri) { onRequestThumbnail(track) }
            val thumb = thumbnails[track.uri]
            val isCurrent = activeTrack?.uri == track.uri
            val (gradA, gradB) = remember(track.album) { coverGradientForKey(track.album) }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onPlayTrack(track, tracks) }
                    .padding(horizontal = 18.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Rounded 48dp Album Thumbnail
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Brush.linearGradient(listOf(gradA, gradB))),
                    contentAlignment = Alignment.Center
                ) {
                    if (thumb != null) {
                        Image(
                            bitmap = thumb.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Icon(
                            imageVector = if (isCurrent) Icons.Rounded.GraphicEq else Icons.Rounded.MusicNote,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.88f),
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }

                Spacer(Modifier.width(14.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = track.title,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium
                        ),
                        color = if (isCurrent) OneUiColors.SamsungMusicPink else OneUiColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = track.artist,
                        style = MaterialTheme.typography.bodyMedium,
                        color = OneUiColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                // Compact Hi-Res Spec Chip (e.g., 24/96, 24/192, 16/44)
                val srShort = if (track.sampleRateHz % 1000 == 0) "${track.sampleRateHz / 1000}" else "${track.sampleRateHz / 1000}"
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (track.bitDepth >= 24) OneUiColors.HiResGold.copy(alpha = 0.16f) else OneUiColors.CardElevated
                ) {
                    Text(
                        text = "${track.bitDepth}/$srShort",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (track.bitDepth >= 24) OneUiColors.HiResGold else OneUiColors.TextSecondary,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                    )
                }
            }
            HorizontalDivider(
                color = OneUiColors.Divider.copy(alpha = 0.4f),
                modifier = Modifier.padding(start = 80.dp, end = 18.dp)
            )
        }
    }
}

@Composable
private fun SamsungAlbumsGrid(
    tracks: List<FlacTrack>,
    thumbnails: Map<String, Bitmap>,
    bottomPadding: androidx.compose.ui.unit.Dp,
    onRequestThumbnail: (FlacTrack) -> Unit,
    onPlayAlbum: (List<FlacTrack>) -> Unit
) {
    val albums = remember(tracks) { tracks.groupBy { it.album }.entries.toList() }
    if (albums.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("No albums yet", color = OneUiColors.TextSecondary)
        }
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = bottomPadding),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        items(albums, key = { it.key }) { (albumName, albumTracks) ->
            val rep = albumTracks.first()
            LaunchedEffect(rep.uri) { onRequestThumbnail(rep) }
            val thumb = thumbnails[rep.uri]
            val (c1, c2) = remember(albumName) { coverGradientForKey(albumName) }

            Column(
                modifier = Modifier.fillMaxWidth().clickable { onPlayAlbum(albumTracks) },
                horizontalAlignment = Alignment.Start
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .clip(RoundedCornerShape(22.dp))
                        .background(Brush.linearGradient(listOf(c1, c2))),
                    contentAlignment = Alignment.Center
                ) {
                    if (thumb != null) {
                        Image(
                            bitmap = thumb.asImageBitmap(),
                            contentDescription = albumName,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(14.dp)) {
                            Icon(Icons.Rounded.Album, contentDescription = null, tint = Color.White.copy(alpha = 0.9f), modifier = Modifier.size(44.dp))
                            Spacer(Modifier.height(6.dp))
                            Text(
                                albumName,
                                style = MaterialTheme.typography.labelLarge,
                                color = Color.White,
                                maxLines = 2,
                                textAlign = TextAlign.Center,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(albumName, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${rep.artist} • ${albumTracks.size} FLAC",
                    style = MaterialTheme.typography.bodyMedium,
                    color = OneUiColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun SamsungFoldersGrid(
    directories: List<ScanDirectory>,
    tracks: List<FlacTrack>,
    thumbnails: Map<String, Bitmap>,
    bottomPadding: androidx.compose.ui.unit.Dp,
    onRequestThumbnail: (FlacTrack) -> Unit,
    onPickSafDirectory: () -> Unit,
    onRemoveDirectory: (ScanDirectory) -> Unit,
    onPlayFolder: (List<FlacTrack>) -> Unit
) {
    val grouped = remember(tracks) { tracks.groupBy { it.folderName }.entries.toList() }

    Column(modifier = Modifier.fillMaxSize()) {
        // Compact SAF Folder Chips strip at top of Folders sheet
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AssistChip(
                onClick = onPickSafDirectory,
                label = { Text("+ Add Folder") },
                leadingIcon = { Icon(Icons.Rounded.CreateNewFolder, contentDescription = null, modifier = Modifier.size(16.dp)) }
            )
            directories.forEach { dir ->
                InputChip(
                    selected = true,
                    onClick = { onRemoveDirectory(dir) },
                    label = { Text(dir.displayName, maxLines = 1) },
                    trailingIcon = { Icon(Icons.Rounded.Close, contentDescription = "Remove", modifier = Modifier.size(15.dp)) }
                )
            }
        }

        if (grouped.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Add a folder containing .flac files above", color = OneUiColors.TextSecondary)
            }
            return
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = bottomPadding),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            items(grouped, key = { it.key }) { (folder, folderTracks) ->
                val rep = folderTracks.first()
                LaunchedEffect(rep.uri) { onRequestThumbnail(rep) }
                val thumb = thumbnails[rep.uri]
                val (c1, c2) = remember(folder) { coverGradientForKey(folder) }

                Column(modifier = Modifier.fillMaxWidth().clickable { onPlayFolder(folderTracks) }) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(22.dp))
                            .background(Brush.linearGradient(listOf(c1, c2))),
                        contentAlignment = Alignment.Center
                    ) {
                        if (thumb != null) {
                            Image(
                                bitmap = thumb.asImageBitmap(),
                                contentDescription = folder,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Icon(Icons.Rounded.Folder, contentDescription = null, tint = Color.White.copy(alpha = 0.9f), modifier = Modifier.size(52.dp))
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(folder, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${folderTracks.size} FLAC track(s)", style = MaterialTheme.typography.bodyMedium, color = OneUiColors.TextSecondary)
                }
            }
        }
    }
}

@Composable
private fun SamsungArtistsList(
    tracks: List<FlacTrack>,
    bottomPadding: androidx.compose.ui.unit.Dp,
    onPlayArtist: (List<FlacTrack>) -> Unit
) {
    val artists = remember(tracks) { tracks.groupBy { it.artist }.entries.toList() }
    LazyColumn(contentPadding = PaddingValues(top = 12.dp, bottom = bottomPadding)) {
        items(artists, key = { it.key }) { (artist, artistTracks) ->
            val (c1, c2) = remember(artist) { coverGradientForKey(artist) }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onPlayArtist(artistTracks) }
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(Brush.linearGradient(listOf(c1, c2))),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        artist.take(1).uppercase(),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = Color.White
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(artist, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${artistTracks.size} FLAC track(s)", style = MaterialTheme.typography.bodyMedium, color = OneUiColors.TextSecondary)
                }
            }
        }
    }
}

@Composable
private fun SamsungPlaylistsTab(
    playlists: List<PlaylistEntry>,
    allTracks: List<FlacTrack>,
    bottomPadding: androidx.compose.ui.unit.Dp,
    onCreateClick: () -> Unit,
    onDeletePlaylist: (String) -> Unit,
    onPlayPlaylist: (List<FlacTrack>) -> Unit
) {
    LazyColumn(
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = bottomPadding),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Button(onClick = onCreateClick, shape = OneUiPillShape, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                Icon(Icons.AutoMirrored.Rounded.PlaylistAdd, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Create New Playlist")
            }
        }
        items(playlists, key = { it.id }) { pl ->
            val resolved = pl.trackUris.mapNotNull { u -> allTracks.firstOrNull { it.uri == u } }
            Surface(
                shape = OneUiCardShape,
                color = OneUiColors.CardElevated,
                modifier = Modifier.fillMaxWidth().clickable { onPlayPlaylist(resolved) }
            ) {
                Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.AutoMirrored.Rounded.QueueMusic, contentDescription = null, tint = OneUiColors.HiResGold)
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(pl.name, style = MaterialTheme.typography.titleMedium)
                        Text("${resolved.size} FLAC track(s)", style = MaterialTheme.typography.bodyMedium, color = OneUiColors.TextSecondary)
                    }
                    IconButton(onClick = { onDeletePlaylist(pl.id) }) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete", tint = OneUiColors.DangerRed)
                    }
                }
            }
        }
    }
}

/**
 * Iconic Samsung Music Floating Pill Mini-Player:
 * Vibrant album-art-tinted full pill with circular cover art, Title/Artist,
 * and Prev | Play/Pause | Next | Queue controls right on the bar!
 */
@Composable
private fun SamsungFloatingPillMiniPlayer(
    track: FlacTrack,
    isPlaying: Boolean,
    coverBitmap: Bitmap?,
    accentColor: Color,
    onOpenNowPlaying: () -> Unit,
    onPrevious: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onOpenQueue: () -> Unit,
    modifier: Modifier = Modifier
) {
    val darker = Color(
        red = (accentColor.red * 0.72f).coerceIn(0f, 1f),
        green = (accentColor.green * 0.72f).coerceIn(0f, 1f),
        blue = (accentColor.blue * 0.72f).coerceIn(0f, 1f),
        alpha = 0.97f
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(64.dp)
            .clip(OneUiPillShape)
            .background(Brush.horizontalGradient(listOf(accentColor.copy(alpha = 0.96f), darker)))
            .clickable(onClick = onOpenNowPlaying)
            .padding(start = 10.dp, end = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Circular 44dp Album Art Thumbnail (signature Samsung Music pill!)
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.22f)),
                contentAlignment = Alignment.Center
            ) {
                if (coverBitmap != null) {
                    Image(
                        bitmap = coverBitmap.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(Icons.Rounded.Album, contentDescription = null, tint = Color.White, modifier = Modifier.size(26.dp))
                }
            }

            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = track.artist,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.82f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // Signature Samsung Music 4-button transport strip on the pill: Prev | Play/Pause | Next | Queue
            IconButton(onClick = onPrevious, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Rounded.SkipPrevious, contentDescription = "Previous", tint = Color.White, modifier = Modifier.size(22.dp))
            }
            IconButton(onClick = onTogglePlayPause, modifier = Modifier.size(40.dp)) {
                Icon(
                    imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = "Play/Pause",
                    tint = Color.White,
                    modifier = Modifier.size(28.dp)
                )
            }
            IconButton(onClick = onNext, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Rounded.SkipNext, contentDescription = "Next", tint = Color.White, modifier = Modifier.size(22.dp))
            }
            IconButton(onClick = onOpenQueue, modifier = Modifier.size(36.dp)) {
                Icon(Icons.AutoMirrored.Rounded.QueueMusic, contentDescription = "Queue", tint = Color.White, modifier = Modifier.size(21.dp))
            }
        }
    }
}
