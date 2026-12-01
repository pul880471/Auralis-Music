package dev.pul.hiresplayer.viewmodel

import android.app.Application
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import dev.pul.hiresplayer.HiResPlayerApp
import dev.pul.hiresplayer.audio.HiResPlaybackService
import dev.pul.hiresplayer.model.*
import dev.pul.hiresplayer.scanner.FlacFileValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class PlayerViewModel(application: Application) : AndroidViewModel(application),
    HiResPlaybackService.TransportCallbacks {

    private val app = application as HiResPlayerApp
    private val bridge = app.nativeBridge
    private val configStore = app.configStore
    private val scanner = app.libraryScanner
    private val usbManager = app.usbDacManager

    private val _config = MutableStateFlow(AppConfig())
    val config: StateFlow<AppConfig> = _config.asStateFlow()

    private val _tracks = MutableStateFlow<List<FlacTrack>>(emptyList())
    val tracks: StateFlow<List<FlacTrack>> = _tracks.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _playback = MutableStateFlow(PlaybackSnapshot())
    val playback: StateFlow<PlaybackSnapshot> = _playback.asStateFlow()

    private val _audioPath = MutableStateFlow(AudioPathStatus())
    val audioPath: StateFlow<AudioPathStatus> = _audioPath.asStateFlow()

    private val _usbDiagnostic = MutableStateFlow("No USB DAC attached")
    val usbDiagnostic: StateFlow<String> = _usbDiagnostic.asStateFlow()

    private val _signalChain = MutableStateFlow(SignalChainInfo())
    val signalChain: StateFlow<SignalChainInfo> = _signalChain.asStateFlow()

    private val _hwVolOverlayText = MutableStateFlow<String?>(null)
    val hwVolOverlayText: StateFlow<String?> = _hwVolOverlayText.asStateFlow()

    private val _coverBitmap = MutableStateFlow<Bitmap?>(null)
    val coverBitmap: StateFlow<Bitmap?> = _coverBitmap.asStateFlow()

    private val _queue = MutableStateFlow<List<FlacTrack>>(emptyList())
    val queue: StateFlow<List<FlacTrack>> = _queue.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    // In-memory LRU thumbnail cache for snappy Samsung Music track/album rows!
    private val thumbCache = object : LruCache<String, Bitmap>(64) {}
    private val _thumbnails = MutableStateFlow<Map<String, Bitmap>>(emptyMap())
    val thumbnails: StateFlow<Map<String, Bitmap>> = _thumbnails.asStateFlow()

    private var controllerFuture: ListenableFuture<MediaController>? = null
    @Volatile
    private var mediaController: MediaController? = null
    private var activeQueue: List<FlacTrack> = emptyList()
    private var currentIndex: Int = -1
    private var lastTrackSeq: Int = 0
    private var lastPositionPersistMs: Long = 0L

    init {
        HiResPlaybackService.transportCallback = this
        usbManager.onDacStateChanged = {
            bridge.setUsbHardwareVolumePct(_config.value.usbHardwareVolumePct)
            _audioPath.value = bridge.getAudioPathStatus()
            _usbDiagnostic.value = bridge.getUsbDiagnostic()
            _signalChain.value = bridge.getSignalChain()
        }
        connectMediaSessionController()
        startupRestore()
        startTelemetryLoop()
    }

    private fun connectMediaSessionController() {
        runCatching {
            val token = SessionToken(app, ComponentName(app, HiResPlaybackService::class.java))
            val future = MediaController.Builder(app, token).buildAsync()
            controllerFuture = future
            future.addListener({
                runCatching {
                    mediaController = future.get()
                    HiResPlaybackService.notifyStateChanged()
                }
            }, MoreExecutors.directExecutor())
        }
    }

    private fun syncMediaSessionPlayback(playing: Boolean) {
        HiResPlaybackService.notifyStateChanged(isPlaying = playing)
        val ctrl = mediaController ?: return
        viewModelScope.launch(Dispatchers.Main) {
            runCatching {
                if (playing) {
                    if (!ctrl.isPlaying) ctrl.play()
                } else {
                    if (ctrl.isPlaying) ctrl.pause()
                }
            }
        }
    }

    fun requestThumbnail(track: FlacTrack) {
        if (!track.hasCoverArt) return
        if (thumbCache.get(track.uri) != null) return
        viewModelScope.launch(Dispatchers.IO) {
            if (thumbCache.get(track.uri) != null) return@launch
            val bytes = readCoverArtBytes(track) ?: return@launch
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            var sample = 1
            while (opts.outWidth / sample > 256 && opts.outHeight / sample > 256) sample *= 2
            val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decOpts) ?: return@launch
            thumbCache.put(track.uri, bmp)
            _thumbnails.value = _thumbnails.value + (track.uri to bmp)
        }
    }

    private fun readCoverArtBytes(track: FlacTrack): ByteArray? {
        return runCatching {
            if (track.localPath != null) {
                android.os.ParcelFileDescriptor.open(
                    File(track.localPath),
                    android.os.ParcelFileDescriptor.MODE_READ_ONLY
                ).use { pfd -> bridge.extractCoverFd(pfd.fd) }
            } else {
                app.contentResolver.openFileDescriptor(Uri.parse(track.uri), "r")?.use { pfd ->
                    bridge.extractCoverFd(pfd.fd)
                }
            }
        }.getOrNull()
    }

    override fun onCleared() {
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onCleared()
    }

    private fun startupRestore() {
        viewModelScope.launch {
            val restored = configStore.load()
            _config.value = restored

            // Restore native audio preferences & USB DAC target handling
            bridge.setOutputPolicy(restored.outputMode)
            bridge.setForcedSampleRate(restored.forcedSampleRateHz)
            bridge.setForcedBitDepth(restored.forcedBitDepth)
            bridge.setUsbHardwareVolumePct(restored.usbHardwareVolumePct)
            bridge.setSwVolume(restored.swVolumeGain)
            applyLocalPeqToNative(restored)
            usbManager.startMonitoring(restored.targetDacPreference)
            _audioPath.value = bridge.getAudioPathStatus()
            _signalChain.value = bridge.getSignalChain()

            // Rescan persisted SAF/local directories cleanly on startup
            if (restored.scanDirectories.isNotEmpty()) {
                rescanLibraryInternal(restored.scanDirectories, restoreLastTrack = true)
            }
        }
    }

    private fun startTelemetryLoop() {
        viewModelScope.launch {
            while (isActive) {
                bridge.pollFormatSwitch()
                val st = bridge.getStats()
                val cur = _playback.value

                // Detect gapless boundary transition inside Rust engine!
                if (st.trackChangedSeq != lastTrackSeq && currentIndex >= 0 && activeQueue.isNotEmpty()) {
                    lastTrackSeq = st.trackChangedSeq
                    val nextIdx = resolveNextIndex(currentIndex)
                    if (nextIdx >= 0) {
                        currentIndex = nextIdx
                        val nextTrack = activeQueue[nextIdx]
                        HiResPlaybackService.currentMetadataTrack = nextTrack
                        loadCoverArtAsync(nextTrack)
                        queueNextTrackGapless(nextIdx)
                        persistConfig { it.copy(lastTrackUri = nextTrack.uri, lastPositionMs = 0L) }
                    }
                }

                // Auto-advance when current track finishes and wasn't gaplessly pre-queued
                if (st.stateCode == 3 /* ENDED */ && cur.isPlaying && activeQueue.isNotEmpty()) {
                    onMediaNext()
                }

                val activeTrack = activeQueue.getOrNull(currentIndex) ?: cur.currentTrack
                _playback.value = PlaybackSnapshot(
                    isPlaying = st.stateCode == 1,
                    currentTrack = activeTrack,
                    positionMs = st.positionMs,
                    durationMs = if (st.durationMs > 0) st.durationMs else (activeTrack?.durationMs ?: 0L),
                    ringBufferedFrames = st.ringBufferedFrames,
                    ringCapacityFrames = st.ringCapacityFrames,
                    underrunCount = st.underrunCount,
                    bitPerfectActive = st.bitPerfectActive,
                    gaplessQueued = st.gaplessQueued
                )
                _audioPath.value = bridge.getAudioPathStatus()
                _usbDiagnostic.value = bridge.getUsbDiagnostic()
                _signalChain.value = bridge.getSignalChain()

                // Periodically persist playback position (every 5s while playing)
                val now = System.currentTimeMillis()
                if (st.stateCode == 1 && now - lastPositionPersistMs >= 5000L && activeTrack != null) {
                    lastPositionPersistMs = now
                    persistConfig { it.copy(lastTrackUri = activeTrack.uri, lastPositionMs = st.positionMs) }
                }

                delay(250L)
            }
        }
    }

    // ---- Custom Any-Directory SAF & Local Folder Management ----
    fun addSafDirectory(treeUri: Uri, label: String) {
        val uriStr = treeUri.toString()
        val cur = _config.value.scanDirectories
        if (cur.any { it.uri == uriStr }) {
            _statusMessage.value = "Folder already added: $label"
            return
        }
        val updated = cur + ScanDirectory(uri = uriStr, displayName = label, isSafTree = true)
        persistConfig { it.copy(scanDirectories = updated) }
        rescanLibrary()
    }

    fun addLocalDirectoryPath(path: String) {
        val dir = File(path.trim())
        if (!dir.exists() || !dir.isDirectory) {
            _statusMessage.value = "Directory not accessible: $path"
            return
        }
        val canonical = dir.absolutePath
        val cur = _config.value.scanDirectories
        if (cur.any { it.uri == canonical }) return
        val updated = cur + ScanDirectory(uri = canonical, displayName = dir.name.ifBlank { canonical }, isSafTree = false)
        persistConfig { it.copy(scanDirectories = updated) }
        rescanLibrary()
    }

    fun removeScanDirectory(dir: ScanDirectory) {
        val updated = _config.value.scanDirectories.filterNot { it.uri == dir.uri }
        persistConfig { it.copy(scanDirectories = updated) }
        rescanLibrary()
    }

    fun rescanLibrary() {
        viewModelScope.launch {
            rescanLibraryInternal(_config.value.scanDirectories, restoreLastTrack = false)
        }
    }

    private suspend fun rescanLibraryInternal(dirs: List<ScanDirectory>, restoreLastTrack: Boolean) {
        _isScanning.value = true
        val found = scanner.scanDirectories(dirs)
        _tracks.value = found
        _isScanning.value = false
        _statusMessage.value = "Scanned ${found.size} verified FLAC track(s)"

        if (restoreLastTrack && found.isNotEmpty()) {
            val savedUri = _config.value.lastTrackUri
            val savedPos = _config.value.lastPositionMs
            val matchIdx = if (savedUri != null) found.indexOfFirst { it.uri == savedUri } else -1
            if (matchIdx >= 0) {
                activeQueue = found
                _queue.value = found
                currentIndex = matchIdx
                val track = found[matchIdx]
                if (loadTrackIntoNative(track)) {
                    if (savedPos > 0L && savedPos < track.durationMs) {
                        bridge.seekMs(savedPos)
                    }
                    HiResPlaybackService.currentMetadataTrack = track
                    loadCoverArtAsync(track)
                    _playback.value = _playback.value.copy(
                        currentTrack = track,
                        positionMs = savedPos,
                        durationMs = track.durationMs,
                        isPlaying = false
                    )
                }
            }
        }
    }

    // ---- Playback & Gapless Queue ----
    fun playTrack(track: FlacTrack, queue: List<FlacTrack> = _tracks.value) {
        // Double-enforce strict FLAC-only before queuing/playing
        if (!FlacFileValidator.isFlacExtension(track.displayName)) {
            _statusMessage.value = "Rejected non-FLAC file: ${track.displayName}"
            return
        }
        viewModelScope.launch {
            activeQueue = if (queue.isNotEmpty()) queue else listOf(track)
            _queue.value = activeQueue
            currentIndex = activeQueue.indexOfFirst { it.uri == track.uri }.coerceAtLeast(0)

            val loaded = withContext(Dispatchers.IO) { loadTrackIntoNative(track) }
            if (!loaded) {
                _statusMessage.value = "Invalid FLAC header or unreadable file: ${track.displayName}"
                return@launch
            }
            HiResPlaybackService.currentMetadataTrack = track
            bridge.play()
            loadCoverArtAsync(track)
            syncMediaSessionPlayback(playing = true)
            queueNextTrackGapless(currentIndex)
            persistConfig { it.copy(lastTrackUri = track.uri, lastPositionMs = 0L) }
            _audioPath.value = bridge.getAudioPathStatus()
            _usbDiagnostic.value = bridge.getUsbDiagnostic()
        }
    }

    private fun loadTrackIntoNative(track: FlacTrack): Boolean {
        if (track.localPath != null) {
            return bridge.loadFlacPath(track.localPath) == 0
        }
        return runCatching {
            val pfd = app.contentResolver.openFileDescriptor(Uri.parse(track.uri), "r") ?: return false
            val detachedFd = pfd.detachFd() // Rust FlacStreamDecoder takes ownership of detached FD!
            bridge.loadFlacFd(detachedFd, track.fileSizeBytes) == 0
        }.getOrDefault(false)
    }

    private fun queueNextTrackGapless(fromIndex: Int) {
        val nextIdx = resolveNextIndex(fromIndex)
        if (nextIdx < 0) {
            bridge.clearNextQueue()
            return
        }
        val nextTrack = activeQueue[nextIdx]
        viewModelScope.launch(Dispatchers.IO) {
            if (nextTrack.localPath != null) {
                // Local paths opened as read-only FD for unified detached-FD gapless path
                runCatching {
                    val pfd = android.os.ParcelFileDescriptor.open(
                        File(nextTrack.localPath),
                        android.os.ParcelFileDescriptor.MODE_READ_ONLY
                    )
                    bridge.queueNextFlacFd(pfd.detachFd(), nextTrack.fileSizeBytes)
                }
            } else {
                runCatching {
                    val pfd = app.contentResolver.openFileDescriptor(Uri.parse(nextTrack.uri), "r")
                    if (pfd != null) {
                        bridge.queueNextFlacFd(pfd.detachFd(), nextTrack.fileSizeBytes)
                    }
                }
            }
        }
    }

    private fun resolveNextIndex(fromIdx: Int): Int {
        if (activeQueue.isEmpty()) return -1
        val cfg = _config.value
        return when {
            cfg.repeatMode == RepeatMode.ONE -> fromIdx
            cfg.shuffleEnabled && activeQueue.size > 1 -> {
                var candidate = (activeQueue.indices).random()
                if (candidate == fromIdx) candidate = (fromIdx + 1) % activeQueue.size
                candidate
            }
            fromIdx + 1 < activeQueue.size -> fromIdx + 1
            cfg.repeatMode == RepeatMode.ALL -> 0
            else -> -1
        }
    }

    private fun loadCoverArtAsync(track: FlacTrack) {
        if (!track.hasCoverArt) {
            _coverBitmap.value = null
            HiResPlaybackService.currentCoverArtBytes = null
            HiResPlaybackService.notifyStateChanged()
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val bytes = readCoverArtBytes(track)
            HiResPlaybackService.currentCoverArtBytes = bytes
            val bmp = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            _coverBitmap.value = bmp
            if (bmp != null) {
                thumbCache.put(track.uri, bmp)
                _thumbnails.value = _thumbnails.value + (track.uri to bmp)
            }
            // Refresh Media3 notification + Samsung One UI Live Media Pill with album artwork!
            HiResPlaybackService.notifyStateChanged()
        }
    }

    fun clearCache() {
        viewModelScope.launch {
            var freedBytes = 0L
            withContext(Dispatchers.IO) {
                fun wipeDir(dir: File?) {
                    if (dir == null || !dir.exists()) return
                    dir.listFiles()?.forEach { child ->
                        if (child.isDirectory) {
                            wipeDir(child)
                            child.delete()
                        } else {
                            freedBytes += child.length()
                            child.delete()
                        }
                    }
                }
                wipeDir(app.cacheDir)
                wipeDir(app.externalCacheDir)
            }
            thumbCache.evictAll()
            _thumbnails.value = emptyMap()
            _coverBitmap.value = null
            _tracks.value = emptyList()
            val kb = freedBytes / 1024L
            _statusMessage.value = "Cache cleared (${kb} KB freed) — rescanning FLAC folders..."
            rescanLibrary()
        }
    }

    fun releaseUsbDacToSystem() {
        bridge.pause()
        usbManager.detachActiveDac()
        syncMediaSessionPlayback(playing = false)
        _audioPath.value = bridge.getAudioPathStatus()
        _usbDiagnostic.value = bridge.getUsbDiagnostic()
        _statusMessage.value = "USB DAC released back to Android system for other apps"
    }

    // ---- Transport Controls ----
    fun togglePlayPause() {
        if (_playback.value.isPlaying) onMediaPause() else onMediaPlay()
    }

    override fun onMediaPlay() {
        if (_playback.value.currentTrack == null && _tracks.value.isNotEmpty()) {
            playTrack(_tracks.value.first(), _tracks.value)
            return
        }
        if (controllerFuture == null) connectMediaSessionController()
        bridge.play()
        syncMediaSessionPlayback(playing = true)
        _audioPath.value = bridge.getAudioPathStatus()
        _usbDiagnostic.value = bridge.getUsbDiagnostic()
    }

    override fun onMediaPause() {
        bridge.pause()
        syncMediaSessionPlayback(playing = false)
        val pos = bridge.getStats().positionMs
        persistConfig { it.copy(lastPositionMs = pos) }
        _audioPath.value = bridge.getAudioPathStatus()
        _usbDiagnostic.value = bridge.getUsbDiagnostic()
    }

    override fun onMediaStop() {
        bridge.stop()
        syncMediaSessionPlayback(playing = false)
        persistConfig { it.copy(lastPositionMs = 0L) }
    }

    override fun onMediaNext() {
        val nextIdx = resolveNextIndex(currentIndex)
        if (nextIdx >= 0 && nextIdx < activeQueue.size) {
            playTrack(activeQueue[nextIdx], activeQueue)
        }
    }

    override fun onMediaPrevious() {
        if (activeQueue.isEmpty()) return
        if (_playback.value.positionMs > 3000L) {
            onMediaSeekTo(0L)
            return
        }
        val prevIdx = if (currentIndex > 0) currentIndex - 1 else activeQueue.lastIndex
        playTrack(activeQueue[prevIdx], activeQueue)
    }

    override fun onMediaSeekTo(posMs: Long) {
        bridge.seekMs(posMs.coerceAtLeast(0L))
        persistConfig { it.copy(lastPositionMs = posMs.coerceAtLeast(0L)) }
    }

    fun toggleShuffle() {
        persistConfig { it.copy(shuffleEnabled = !it.shuffleEnabled) }
    }

    fun cycleRepeatMode() {
        persistConfig { cfg ->
            val next = when (cfg.repeatMode) {
                RepeatMode.OFF -> RepeatMode.ALL
                RepeatMode.ALL -> RepeatMode.ONE
                RepeatMode.ONE -> RepeatMode.OFF
            }
            cfg.copy(repeatMode = next)
        }
    }

    // ---- Output Mode, Volume, Local PEQ & FiiO JA11 Controls ----
    fun setOutputMode(policy: OutputModePolicy) {
        bridge.setOutputPolicy(policy)
        persistConfig { it.copy(outputMode = policy) }
        _audioPath.value = bridge.getAudioPathStatus()
        _signalChain.value = bridge.getSignalChain()
    }

    fun setForcedSampleRate(srHz: Int) {
        bridge.setForcedSampleRate(srHz)
        persistConfig { it.copy(forcedSampleRateHz = srHz) }
        _audioPath.value = bridge.getAudioPathStatus()
        _signalChain.value = bridge.getSignalChain()
        val label = if (srHz == 0) "Auto (Bit-Perfect Native)" else "${srHz / 1000.0} kHz"
        _statusMessage.value = "Output Sample Rate: $label"
    }

    fun setForcedBitDepth(bits: Int) {
        bridge.setForcedBitDepth(bits)
        persistConfig { it.copy(forcedBitDepth = bits) }
        _audioPath.value = bridge.getAudioPathStatus()
        _signalChain.value = bridge.getSignalChain()
        val label = if (bits == 0) "Auto (Native)" else "${bits}-bit"
        _statusMessage.value = "Output Bit Depth: $label"
    }

    fun setUsbHardwareVolumePct(pct: Int, showOsd: Boolean = false) {
        val clamped = pct.coerceIn(0, 100)
        bridge.setUsbHardwareVolumePct(clamped)
        val jaSteps = ((clamped * 60) / 100).coerceIn(0, 60)
        persistConfig { it.copy(usbHardwareVolumePct = clamped, ja11HwVolume = jaSteps) }
        val sc = bridge.getSignalChain()
        _signalChain.value = sc
        if (showOsd) {
            val dbStr = if (clamped == 0) "MUTED" else String.format("%.1f dB", sc.hwVolDb)
            _hwVolOverlayText.value = "DAC HW Volume: $clamped% ($dbStr)"
            viewModelScope.launch {
                delay(1800L)
                if (_hwVolOverlayText.value?.startsWith("DAC HW Volume: $clamped%") == true) {
                    _hwVolOverlayText.value = null
                }
            }
        }
    }

    /**
     * Intercepts physical phone Volume Up/Down keys when a USB DAC is active in Direct mode so
     * volume adjusts the DAC hardware Feature Unit / JA11 amp directly (keeping SW PCM 100% bit-perfect!).
     */
    fun handlePhysicalVolumeKey(isUp: Boolean): Boolean {
        val cfg = _config.value
        val path = _audioPath.value
        if (!cfg.interceptVolumeKeysForDac) return false
        if (!path.isUsbDirect && usbManager.connectedDac.value == null) return false
        if (cfg.outputMode == OutputModePolicy.FORCE_AAUDIO) return false
        val step = if (isUp) 4 else -4
        setUsbHardwareVolumePct(cfg.usbHardwareVolumePct + step, showOsd = true)
        return true
    }

    fun setInterceptVolumeKeysForDac(enabled: Boolean) {
        persistConfig { it.copy(interceptVolumeKeysForDac = enabled) }
    }

    fun setTargetDacPreference(pref: TargetDacPreference) {
        usbManager.updateTargetPreference(pref)
        persistConfig { it.copy(targetDacPreference = pref) }
    }

    fun setSwVolume(gain: Float) {
        val clamped = gain.coerceIn(0f, 1f)
        bridge.setSwVolume(clamped)
        persistConfig { it.copy(swVolumeGain = clamped) }
    }

    fun setJa11HwVolume(volume0To60: Int) {
        val v = volume0To60.coerceIn(0, 60)
        bridge.ja11SetHwVolume(v)
        persistConfig { it.copy(ja11HwVolume = v) }
    }

    fun setJa11EqProgram(program0To4: Int) {
        val p = program0To4.coerceIn(0, 4)
        bridge.ja11SetEqProgram(p)
        persistConfig { it.copy(ja11EqProgram = p) }
    }

    fun setJa11AutoPreamp(enabled: Boolean) {
        val bands = _config.value.peqBands
        val preamp = if (enabled) bridge.computeAutoPreampDb(bands) else _config.value.ja11PreampDb
        bridge.ja11SetPreamp(preamp)
        persistConfig { it.copy(ja11AutoPreampEnabled = enabled, ja11PreampDb = preamp) }
    }

    fun updatePeqBand(bandIndex: Int, gainDb: Float, freqHz: Float? = null, qFactor: Float? = null) {
        val updated = _config.value.peqBands.map { b ->
            if (b.bandIndex == bandIndex) {
                b.copy(
                    gainDb = gainDb.coerceIn(-12f, 12f),
                    freqHz = (freqHz ?: b.freqHz).coerceIn(20f, 20000f),
                    qFactor = (qFactor ?: b.qFactor).coerceIn(0.1f, 10f)
                )
            } else b
        }
        val autoPreamp = if (_config.value.ja11AutoPreampEnabled) bridge.computeAutoPreampDb(updated) else _config.value.ja11PreampDb
        val changedBand = updated.firstOrNull { it.bandIndex == bandIndex }
        if (changedBand != null) {
            bridge.ja11SetPeqBand(changedBand)
            bridge.ja11SetPreamp(autoPreamp)
        }
        persistConfig { cfg ->
            val next = cfg.copy(peqBands = updated, ja11PreampDb = autoPreamp, localPeqSlot = 4)
            applyLocalPeqToNative(next)
            next
        }
    }

    fun selectLocalPeqSlot(slot: Int) {
        val bands = when (slot) {
            1 -> listOf(
                PeqBandConfig(0, 1, 80f, 3.0f, 0.7f),
                PeqBandConfig(1, 0, 250f, -1.2f, 1.0f),
                PeqBandConfig(2, 0, 1200f, 0.5f, 1.0f),
                PeqBandConfig(3, 0, 3200f, 2.2f, 1.4f),
                PeqBandConfig(4, 2, 10500f, 1.0f, 0.7f)
            )
            2 -> listOf(
                PeqBandConfig(0, 1, 90f, 3.8f, 0.7f),
                PeqBandConfig(1, 0, 300f, 1.2f, 1.0f),
                PeqBandConfig(2, 0, 1000f, 0.0f, 1.0f),
                PeqBandConfig(3, 0, 4500f, -1.5f, 1.2f),
                PeqBandConfig(4, 2, 11000f, -1.0f, 0.7f)
            )
            3 -> listOf(
                PeqBandConfig(0, 1, 80f, -1.0f, 0.8f),
                PeqBandConfig(1, 0, 350f, 0.5f, 1.0f),
                PeqBandConfig(2, 0, 1800f, 3.2f, 1.2f),
                PeqBandConfig(3, 0, 3800f, 2.0f, 1.3f),
                PeqBandConfig(4, 2, 10000f, 0.5f, 0.7f)
            )
            else -> defaultPeqBands()
        }
        val enabled = slot != 0
        val preamp = if (enabled) bridge.computeAutoPreampDb(bands) else 0f
        persistConfig { cfg ->
            val next = cfg.copy(
                localPeqSlot = slot,
                localPeqEnabled = enabled,
                peqBands = if (slot in 1..3) bands else cfg.peqBands,
                ja11PreampDb = preamp
            )
            applyLocalPeqToNative(next)
            next
        }
    }

    fun ja11SaveToFlash() {
        val ok = bridge.ja11SaveFlash()
        _statusMessage.value = if (ok) "Saved PEQ & Preamp to FiiO JA11 Flash!" else "FiiO JA11 not connected"
    }

    // ---- Playlists ----
    fun createPlaylist(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val pl = PlaylistEntry(id = UUID.randomUUID().toString(), name = trimmed)
        persistConfig { it.copy(playlists = it.playlists + pl) }
    }

    fun addTrackToPlaylist(playlistId: String, trackUri: String) {
        persistConfig { cfg ->
            cfg.copy(playlists = cfg.playlists.map { pl ->
                if (pl.id == playlistId && trackUri !in pl.trackUris) {
                    pl.copy(trackUris = pl.trackUris + trackUri)
                } else pl
            })
        }
    }

    fun deletePlaylist(playlistId: String) {
        persistConfig { cfg -> cfg.copy(playlists = cfg.playlists.filterNot { it.id == playlistId }) }
    }

    // ---- Optional Config JSON Export / Import Backup ----
    fun exportConfigBackup(onJsonReady: (String) -> Unit) {
        viewModelScope.launch {
            onJsonReady(configStore.exportBackupJson())
        }
    }

    fun importConfigBackup(rawJson: String) {
        viewModelScope.launch {
            val res = configStore.importBackupJson(rawJson)
            if (res.isSuccess) {
                val cfg = res.getOrThrow()
                _config.value = cfg
                bridge.setOutputPolicy(cfg.outputMode)
                applyLocalPeqToNative(cfg)
                _statusMessage.value = "Restored backup config (${cfg.scanDirectories.size} folder(s))"
                rescanLibrary()
            } else {
                _statusMessage.value = "Invalid config JSON backup"
            }
        }
    }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    private fun applyLocalPeqToNative(cfg: AppConfig) {
        bridge.setLocalPeq(cfg.localPeqEnabled, cfg.ja11PreampDb, cfg.peqBands)
    }

    private fun persistConfig(transform: (AppConfig) -> AppConfig) {
        val updated = transform(_config.value)
        _config.value = updated
        viewModelScope.launch {
            configStore.save(updated)
        }
    }
}
