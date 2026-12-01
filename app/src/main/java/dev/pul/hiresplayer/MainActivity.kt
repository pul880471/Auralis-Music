package dev.pul.hiresplayer

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import dev.pul.hiresplayer.audio.HiResPlaybackService
import dev.pul.hiresplayer.ui.components.Ja11ControlSheet
import dev.pul.hiresplayer.ui.components.SignalChainSheet
import dev.pul.hiresplayer.ui.screens.LibraryScreen
import dev.pul.hiresplayer.ui.screens.NowPlayingScreen
import dev.pul.hiresplayer.ui.screens.QueueBottomSheet
import dev.pul.hiresplayer.ui.screens.SettingsScreen
import dev.pul.hiresplayer.ui.theme.OneUiColors
import dev.pul.hiresplayer.ui.theme.OneUiHiResTheme
import dev.pul.hiresplayer.ui.theme.OneUiPillShape
import dev.pul.hiresplayer.viewmodel.PlayerViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: PlayerViewModel by viewModels()
    private val openNowPlayingSignal = mutableStateOf(false)
    private var lastVolumeKeyHijacked = false

    // Android Storage Access Framework (SAF) arbitrary directory picker (internal, SD, USB OTG!)
    private val openDirectoryTreeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        if (treeUri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            runCatching { contentResolver.takePersistableUriPermission(treeUri, flags) }
            val label = DocumentFile.fromTreeUri(this, treeUri)?.name
                ?: treeUri.lastPathSegment
                ?: "FLAC Folder"
            viewModel.addSafDirectory(treeUri, label)
        }
    }

    // Optional Persistent Config JSON Backup Export
    private val exportConfigLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { destUri: Uri? ->
        if (destUri != null) {
            viewModel.exportConfigBackup { json ->
                runCatching {
                    contentResolver.openOutputStream(destUri)?.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                }
            }
        }
    }

    // Optional Persistent Config JSON Backup Import
    private val importConfigLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { srcUri: Uri? ->
        if (srcUri != null) {
            runCatching {
                contentResolver.openInputStream(srcUri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            }.getOrNull()?.let { raw ->
                viewModel.importConfigBackup(raw)
            }
        }
    }

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* needed on Android 13-15 so Samsung One UI Live Media Pill & playback card display */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        handleIncomingIntent(intent)

        setContent {
            OneUiHiResTheme {
                val config by viewModel.config.collectAsState()
                val tracks by viewModel.tracks.collectAsState()
                val thumbnails by viewModel.thumbnails.collectAsState()
                val isScanning by viewModel.isScanning.collectAsState()
                val playback by viewModel.playback.collectAsState()
                val audioPath by viewModel.audioPath.collectAsState()
                val signalChain by viewModel.signalChain.collectAsState()
                val hwVolOverlayText by viewModel.hwVolOverlayText.collectAsState()
                val coverBitmap by viewModel.coverBitmap.collectAsState()
                val queue by viewModel.queue.collectAsState()
                val statusMessage by viewModel.statusMessage.collectAsState()

                var showNowPlaying by remember { mutableStateOf(openNowPlayingSignal.value) }
                var showSettingsScreen by remember { mutableStateOf(false) }
                var showSignalChainSheet by remember { mutableStateOf(false) }
                var showJa11Sheet by remember { mutableStateOf(false) }
                var showQueueSheet by remember { mutableStateOf(false) }
                val snackbarHostState = remember { SnackbarHostState() }

                LaunchedEffect(openNowPlayingSignal.value) {
                    if (openNowPlayingSignal.value) {
                        showSettingsScreen = false
                        showNowPlaying = true
                        openNowPlayingSignal.value = false
                    }
                }

                LaunchedEffect(statusMessage) {
                    statusMessage?.let { msg ->
                        snackbarHostState.showSnackbar(msg)
                        viewModel.clearStatusMessage()
                    }
                }

                BackHandler(enabled = showSettingsScreen || showNowPlaying) {
                    when {
                        showSettingsScreen -> showSettingsScreen = false
                        showNowPlaying -> showNowPlaying = false
                    }
                }

                Box(modifier = Modifier.fillMaxSize()) {
                    when {
                        showSettingsScreen -> {
                            SettingsScreen(
                                config = config,
                                signalChain = signalChain,
                                onBack = { showSettingsScreen = false },
                                onHardwareVolumeChange = { viewModel.setUsbHardwareVolumePct(it) },
                                onInterceptVolumeKeysToggle = viewModel::setInterceptVolumeKeysForDac,
                                onReleaseUsbDac = viewModel::releaseUsbDacToSystem,
                                onOutputModeSelect = viewModel::setOutputMode,
                                onForcedSampleRateSelect = viewModel::setForcedSampleRate,
                                onForcedBitDepthSelect = viewModel::setForcedBitDepth,
                                onTargetDacSelect = viewModel::setTargetDacPreference,
                                onOpenSignalChain = { showSignalChainSheet = true },
                                onOpenPeqSheet = { showJa11Sheet = true },
                                onPickSafDirectory = { openDirectoryTreeLauncher.launch(null) },
                                onRemoveDirectory = viewModel::removeScanDirectory,
                                onRescanLibrary = viewModel::rescanLibrary,
                                onClearCache = viewModel::clearCache,
                                onExportConfig = { exportConfigLauncher.launch("auralis_config.json") },
                                onImportConfig = { importConfigLauncher.launch(arrayOf("application/json")) }
                            )
                        }
                        showNowPlaying -> {
                            NowPlayingScreen(
                                config = config,
                                playback = playback,
                                audioPath = audioPath,
                                coverBitmap = coverBitmap,
                                onBack = { showNowPlaying = false },
                                onTogglePlayPause = viewModel::togglePlayPause,
                                onNext = viewModel::onMediaNext,
                                onPrevious = viewModel::onMediaPrevious,
                                onSeekMs = viewModel::onMediaSeekTo,
                                onToggleShuffle = viewModel::toggleShuffle,
                                onCycleRepeat = viewModel::cycleRepeatMode,
                                onOpenSignalChain = { showSignalChainSheet = true },
                                onOpenJa11Sheet = { showJa11Sheet = true },
                                onOpenQueue = { showQueueSheet = true }
                            )
                        }
                        else -> {
                            LibraryScreen(
                                config = config,
                                tracks = tracks,
                                thumbnails = thumbnails,
                                isScanning = isScanning,
                                playback = playback,
                                audioPath = audioPath,
                                coverBitmap = coverBitmap,
                                onRequestThumbnail = viewModel::requestThumbnail,
                                onPickSafDirectory = { openDirectoryTreeLauncher.launch(null) },
                                onRemoveDirectory = viewModel::removeScanDirectory,
                                onRescan = viewModel::rescanLibrary,
                                onPlayTrack = { track, q ->
                                    viewModel.playTrack(track, q)
                                    showNowPlaying = true
                                },
                                onTogglePlayPause = viewModel::togglePlayPause,
                                onNext = viewModel::onMediaNext,
                                onPrevious = viewModel::onMediaPrevious,
                                onOpenNowPlaying = { showNowPlaying = true },
                                onOpenQueue = { showQueueSheet = true },
                                onOpenSignalChain = { showSignalChainSheet = true },
                                onOpenPeqSheet = { showJa11Sheet = true },
                                onOpenSettingsScreen = { showSettingsScreen = true },
                                onCreatePlaylist = viewModel::createPlaylist,
                                onDeletePlaylist = viewModel::deletePlaylist,
                                onClearCache = viewModel::clearCache
                            )
                        }
                    }

                    // Floating One UI Hardware DAC Volume OSD Pill when Volume +/- keys adjust the DAC directly
                    AnimatedVisibility(
                        visible = hwVolOverlayText != null,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .statusBarsPadding()
                            .padding(top = 12.dp)
                    ) {
                        Surface(
                            shape = OneUiPillShape,
                            color = OneUiColors.CardElevated.copy(alpha = 0.96f),
                            border = BorderStroke(1.dp, OneUiColors.UsbEmerald.copy(alpha = 0.65f)),
                            shadowElevation = 10.dp
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.VolumeUp,
                                    contentDescription = null,
                                    tint = OneUiColors.UsbEmerald,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = hwVolOverlayText ?: "",
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                    color = OneUiColors.TextPrimary
                                )
                            }
                        }
                    }

                    SnackbarHost(
                        hostState = snackbarHostState,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding()
                    )
                }

                if (showSignalChainSheet) {
                    SignalChainSheet(
                        track = playback.currentTrack,
                        config = config,
                        chain = signalChain,
                        onHardwareVolumeChange = { viewModel.setUsbHardwareVolumePct(it) },
                        onOpenFullSettings = {
                            showSignalChainSheet = false
                            showSettingsScreen = true
                        },
                        onOpenPeqSheet = {
                            showSignalChainSheet = false
                            showJa11Sheet = true
                        },
                        onDismiss = { showSignalChainSheet = false }
                    )
                }

                if (showJa11Sheet) {
                    Ja11ControlSheet(
                        config = config,
                        connectedDac = audioPath.dacKind,
                        onHwVolumeChange = viewModel::setJa11HwVolume,
                        onAutoPreampToggle = viewModel::setJa11AutoPreamp,
                        onEqProgramSelect = viewModel::setJa11EqProgram,
                        onBandGainChange = { idx, gain -> viewModel.updatePeqBand(idx, gain) },
                        onLocalPeqSlotSelect = viewModel::selectLocalPeqSlot,
                        onSaveFlash = viewModel::ja11SaveToFlash,
                        onDismiss = { showJa11Sheet = false }
                    )
                }

                if (showQueueSheet) {
                    QueueBottomSheet(
                        queue = queue,
                        currentTrack = playback.currentTrack,
                        onSelectTrack = { tr -> viewModel.playTrack(tr, queue) },
                        onDismiss = { showQueueSheet = false }
                    )
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val handled = viewModel.handlePhysicalVolumeKey(isUp = keyCode == KeyEvent.KEYCODE_VOLUME_UP)
            if (handled) {
                lastVolumeKeyHijacked = true
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) && lastVolumeKeyHijacked) {
            lastVolumeKeyHijacked = false
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        (application as HiResPlayerApp).usbDacManager.handleAttachIntent(intent)
        if (intent?.getBooleanExtra(HiResPlaybackService.EXTRA_OPEN_NOW_PLAYING, false) == true) {
            openNowPlayingSignal.value = true
        }
    }
}
