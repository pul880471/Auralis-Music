package dev.pul.hiresplayer.audio

import android.app.PendingIntent
import android.content.Intent
import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.pul.hiresplayer.HiResPlayerApp
import dev.pul.hiresplayer.MainActivity
import dev.pul.hiresplayer.R
import dev.pul.hiresplayer.model.FlacTrack

/**
 * AndroidX Media3 Foreground MediaSessionService configured for full Samsung One UI integration:
 * - Shows the Live Media Pill next to the status bar clock (Samsung One UI Now Bar / Media Chip)
 *   with custom Auralis small icon + active track title.
 * - Expands into Android 13-15 / Samsung Quick Panel & Lockscreen playback controls with
 *   real embedded FLAC album art, live scrubber position, and Play/Pause/Prev/Next buttons.
 * - Tapping the expanded media card opens Auralis directly onto Now Playing.
 * - Requests system AudioFocus (USAGE_MEDIA) while 100% of audio decoding & USB/AAudio output
 *   runs directly in our native Rust + C++17 engine!
 */
@OptIn(UnstableApi::class)
class HiResPlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private lateinit var nativePlayerBridge: NativeSessionPlayer
    private lateinit var audioManager: AudioManager
    private var focusRequest: AudioFocusRequest? = null

    companion object {
        const val EXTRA_OPEN_NOW_PLAYING = "dev.pul.hiresplayer.OPEN_NOW_PLAYING"

        @Volatile
        var transportCallback: TransportCallbacks? = null

        @Volatile
        var currentMetadataTrack: FlacTrack? = null

        @Volatile
        var currentCoverArtBytes: ByteArray? = null

        @Volatile
        var activeTrackPlaying: Boolean = false

        @Volatile
        private var activeInstance: HiResPlaybackService? = null

        fun notifyStateChanged(isPlaying: Boolean? = null) {
            if (isPlaying != null) activeTrackPlaying = isPlaying
            val svc = activeInstance ?: return
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    if (activeTrackPlaying) svc.requestMediaAudioFocus()
                    svc.nativePlayerBridge.refreshState()
                }
            }
        }
    }

    interface TransportCallbacks {
        fun onMediaPlay()
        fun onMediaPause()
        fun onMediaNext()
        fun onMediaPrevious()
        fun onMediaSeekTo(posMs: Long)
        fun onMediaStop()
    }

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                transportCallback?.onMediaPause()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager

        // Configure Media3 notification provider with Auralis's custom monochrome status-bar icon!
        val notificationProvider = DefaultMediaNotificationProvider.Builder(this)
            .setChannelId("auralis_playback_channel")
            .setChannelName(R.string.app_name)
            .build()
            .apply {
                setSmallIcon(R.drawable.ic_launcher_monochrome)
            }
        setMediaNotificationProvider(notificationProvider)

        val app = application as HiResPlayerApp
        nativePlayerBridge = NativeSessionPlayer(Looper.getMainLooper(), app.nativeBridge)

        // PendingIntent so tapping the status-bar Live Media Pill / expanded card opens Now Playing!
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_NOW_PLAYING, true)
        }
        val sessionActivityPi = PendingIntent.getActivity(
            this,
            1001,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        mediaSession = MediaSession.Builder(this, nativePlayerBridge)
            .setId("dev.pul.hiresplayer.auralis.session")
            .setSessionActivity(sessionActivityPi)
            .build()
    }

    private fun requestMediaAudioFocus() {
        val attrs = PlatformAudioAttributes.Builder()
            .setUsage(PlatformAudioAttributes.USAGE_MEDIA)
            .setContentType(PlatformAudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener(audioFocusListener)
            .build()
        focusRequest = req
        runCatching { audioManager.requestAudioFocus(req) }
    }

    private fun abandonMediaAudioFocus() {
        focusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        focusRequest = null
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val bridge = (application as HiResPlayerApp).nativeBridge
        val stats = bridge.getStats()
        if (stats.stateCode != 1 /* Playing */) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        abandonMediaAudioFocus()
        if (activeInstance === this) activeInstance = null
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }

    /**
     * Media3 SimpleBasePlayer facade driving Android's MediaSession + Samsung One UI Live Media Pill
     * while 100% of FLAC decoding and Direct USB / AAudio output runs in Rust + C++17.
     */
    private class NativeSessionPlayer(
        looper: Looper,
        private val bridge: NativeAudioBridge
    ) : SimpleBasePlayer(looper) {

        fun refreshState() {
            invalidateState()
        }

        override fun getState(): State {
            val stats = bridge.getStats()
            val track = currentMetadataTrack
            val isPlaying = (stats.stateCode == 1) || activeTrackPlaying
            val playbackState = when {
                track == null -> Player.STATE_IDLE
                stats.stateCode == 3 && !isPlaying -> Player.STATE_ENDED
                else -> Player.STATE_READY
            }

            val commands = Player.Commands.Builder()
                .addAll(
                    Player.COMMAND_PLAY_PAUSE,
                    Player.COMMAND_STOP,
                    Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_GET_METADATA,
                    Player.COMMAND_GET_TIMELINE
                )
                .build()

            val playlist = if (track != null) {
                val metaBuilder = MediaMetadata.Builder()
                    .setTitle(track.title)
                    .setArtist(track.artist)
                    .setAlbumTitle(track.album)
                    .setSubtitle(track.formatSpecLabel)
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                currentCoverArtBytes?.let { artBytes ->
                    if (artBytes.isNotEmpty()) {
                        metaBuilder.setArtworkData(artBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    }
                }
                val meta = metaBuilder.build()
                val item = MediaItem.Builder()
                    .setMediaId(track.uri)
                    .setUri(track.uri)
                    .setMediaMetadata(meta)
                    .build()
                val durUs = (if (stats.durationMs > 0) stats.durationMs else track.durationMs)
                    .coerceAtLeast(1L) * 1000L
                listOf(
                    MediaItemData.Builder(track.uri)
                        .setMediaItem(item)
                        .setMediaMetadata(meta)
                        .setDurationUs(durUs)
                        .setIsSeekable(true)
                        .build()
                )
            } else {
                emptyList()
            }

            val mediaAttrs = AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build()

            return State.Builder()
                .setAvailableCommands(commands)
                .setAudioAttributes(mediaAttrs)
                .setPlayWhenReady(isPlaying, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .setPlaybackState(playbackState)
                .setPlaylist(playlist)
                .setCurrentMediaItemIndex(if (playlist.isNotEmpty()) 0 else C.INDEX_UNSET)
                .setContentPositionMs { bridge.getStats().positionMs }
                .build()
        }

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            if (playWhenReady != activeTrackPlaying) {
                activeTrackPlaying = playWhenReady
                if (playWhenReady) {
                    transportCallback?.onMediaPlay() ?: bridge.play()
                } else {
                    transportCallback?.onMediaPause() ?: bridge.pause()
                }
            }
            invalidateState()
            return Futures.immediateVoidFuture()
        }

        override fun handleStop(): ListenableFuture<*> {
            transportCallback?.onMediaStop() ?: bridge.stop()
            invalidateState()
            return Futures.immediateVoidFuture()
        }

        override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
            when (seekCommand) {
                Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> {
                    transportCallback?.onMediaNext()
                }
                Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> {
                    transportCallback?.onMediaPrevious()
                }
                else -> {
                    transportCallback?.onMediaSeekTo(positionMs) ?: bridge.seekMs(positionMs)
                }
            }
            invalidateState()
            return Futures.immediateVoidFuture()
        }
    }
}
