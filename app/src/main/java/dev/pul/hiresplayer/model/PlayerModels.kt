package dev.pul.hiresplayer.model

import kotlinx.serialization.Serializable

@Serializable
enum class OutputModePolicy(val nativeCode: Int, val configKey: String, val label: String) {
    AUTO_USB_BYPASS_THEN_AAUDIO(0, "auto_usb_bypass_then_aaudio", "Auto (USB Direct -> AAudio)"),
    FORCE_USB_DIRECT(1, "force_usb_direct", "Force USB Direct Bypass"),
    FORCE_AAUDIO(2, "force_aaudio", "Force AAudio / System");

    companion object {
        fun fromCode(code: Int): OutputModePolicy =
            entries.firstOrNull { it.nativeCode == code } ?: AUTO_USB_BYPASS_THEN_AAUDIO
    }
}

@Serializable
enum class TargetDacPreference(val label: String) {
    AUTO_ALL_UAC("Auto (KT02H20 / FiiO JA11 / UAC)"),
    PREFER_KT02H20("Prioritize KT02H20"),
    PREFER_FIIO_JA11("Prioritize FiiO JA11 / JM12")
}

@Serializable
enum class RepeatMode {
    OFF,
    ALL,
    ONE
}

enum class DacKind(val nativeCode: Int) {
    NONE(0),
    GENERIC_UAC(1),
    KT02H20(2),
    FIIO_JA11(3);

    companion object {
        fun fromCode(code: Int): DacKind = entries.firstOrNull { it.nativeCode == code } ?: NONE
    }
}

@Serializable
data class ScanDirectory(
    val uri: String,
    val displayName: String,
    val isSafTree: Boolean = true,
    val addedAtEpochMs: Long = System.currentTimeMillis()
)

@Serializable
data class PeqBandConfig(
    val bandIndex: Int,
    val filterType: Int = 0, // 0=PK, 1=LSQ, 2=HSQ
    val freqHz: Float,
    val gainDb: Float,
    val qFactor: Float = 1.0f
)

@Serializable
data class PlaylistEntry(
    val id: String,
    val name: String,
    val trackUris: List<String> = emptyList()
)

@Serializable
data class AppConfig(
    val schemaVersion: Int = 1,
    val scanDirectories: List<ScanDirectory> = emptyList(),
    val flacOnlyStrict: Boolean = true,
    val verifyFlacMagicHeader: Boolean = true,
    val outputMode: OutputModePolicy = OutputModePolicy.AUTO_USB_BYPASS_THEN_AAUDIO,
    val targetDacPreference: TargetDacPreference = TargetDacPreference.AUTO_ALL_UAC,
    val lastTrackUri: String? = null,
    val lastPositionMs: Long = 0L,
    val shuffleEnabled: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val swVolumeGain: Float = 1.0f,
    val usbHardwareVolumePct: Int = 75,         // 0..100% Universal UAC1/UAC2 Hardware DAC Volume
    val interceptVolumeKeysForDac: Boolean = true,
    val forcedSampleRateHz: Int = 0,            // 0 = Auto (Bit-Perfect Native), or 44100..384000
    val forcedBitDepth: Int = 0,                // 0 = Auto (Native), or 16 / 24 / 32
    val ja11HwVolume: Int = 45, // 0..60
    val ja11AutoPreampEnabled: Boolean = true,
    val ja11PreampDb: Float = 0.0f,
    val ja11EqProgram: Int = 4, // 0=Vocal, 1=Classic, 2=Bass, 3=User1, 4=Off(Bypass)
    val localPeqSlot: Int = 0,  // 0=Bypass, 1=Harman, 2=Warm, 3=Vocal, 4=User Custom
    val localPeqEnabled: Boolean = false,
    val peqBands: List<PeqBandConfig> = defaultPeqBands(),
    val playlists: List<PlaylistEntry> = emptyList()
)

fun defaultPeqBands(): List<PeqBandConfig> = listOf(
    PeqBandConfig(bandIndex = 0, filterType = 0, freqHz = 60f, gainDb = 0f, qFactor = 1.0f),
    PeqBandConfig(bandIndex = 1, filterType = 0, freqHz = 230f, gainDb = 0f, qFactor = 1.0f),
    PeqBandConfig(bandIndex = 2, filterType = 0, freqHz = 910f, gainDb = 0f, qFactor = 1.0f),
    PeqBandConfig(bandIndex = 3, filterType = 0, freqHz = 3600f, gainDb = 0f, qFactor = 1.0f),
    PeqBandConfig(bandIndex = 4, filterType = 2, freqHz = 11000f, gainDb = 0f, qFactor = 0.7f)
)

data class FlacTrack(
    val uri: String,
    val localPath: String? = null,
    val displayName: String,
    val folderName: String,
    val folderKey: String,
    val title: String,
    val artist: String,
    val album: String,
    val sampleRateHz: Int,
    val bitDepth: Int,
    val channels: Int,
    val durationMs: Long,
    val bitrateKbps: Int,
    val fileSizeBytes: Long,
    val hasCoverArt: Boolean = false
) {
    val formatSpecLabel: String
        get() {
            val sr = if (sampleRateHz % 1000 == 0) "${sampleRateHz / 1000}kHz"
            else String.format("%.1fkHz", sampleRateHz / 1000.0)
            return "FLAC • $sr / ${bitDepth}-bit • ${bitrateKbps} kbps"
        }
}

data class AudioPathStatus(
    val isUsbDirect: Boolean = false,
    val dacKind: DacKind = DacKind.NONE,
    val sampleRateHz: Int = 48000,
    val bitDepth: Int = 24,
    val bitPerfect: Boolean = false,
    val dacName: String = "BLUETOOTH / SYSTEM",
    val badgeText: String = "AAUDIO • BLUETOOTH / SYSTEM"
)

data class PlaybackSnapshot(
    val isPlaying: Boolean = false,
    val currentTrack: FlacTrack? = null,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val ringBufferedFrames: Int = 0,
    val ringCapacityFrames: Int = 65536,
    val underrunCount: Long = 0L,
    val bitPerfectActive: Boolean = false,
    val gaplessQueued: Boolean = false
)

/** Salt Player-style real-time audio signal chain & DAC hardware telemetry */
data class SignalChainInfo(
    val sourceSampleRateHz: Int = 0,
    val sourceBitDepth: Int = 0,
    val sourceChannels: Int = 2,
    val outputBackend: String = "Idle",
    val outputSampleRateHz: Int = 0,
    val outputBitDepth: Int = 0,
    val outputPcmFormat: String = "Float32",
    val bitPerfect: Boolean = false,
    val dacName: String = "Phone / Bluetooth",
    val uacVersion: Int = 0,
    val supportedModes: String = "System Mixer",
    val hwVolPct: Int = 75,
    val hwVolDb: Float = -12.0f,
    val hwVolMinDb: Float = -60.0f,
    val hwVolMaxDb: Float = 0.0f,
    val ringBufferedFrames: Int = 0,
    val ringCapacityFrames: Int = 65536,
    val underruns: Long = 0L,
    val usbDiagnostic: String = "No USB DAC attached"
)
