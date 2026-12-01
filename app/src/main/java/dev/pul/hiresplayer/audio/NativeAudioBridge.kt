package dev.pul.hiresplayer.audio

import dev.pul.hiresplayer.model.AudioPathStatus
import dev.pul.hiresplayer.model.DacKind
import dev.pul.hiresplayer.model.OutputModePolicy
import dev.pul.hiresplayer.model.PeqBandConfig
import dev.pul.hiresplayer.model.SignalChainInfo

/**
 * Direct JNI Bridge to `libhires_native.so` (C++17 USB UAC Isochronous Engine + Oboe/AAudio + Rust FLAC Core).
 * Every `external fun` maps 1:1 to `Java_dev_pul_hiresplayer_audio_NativeAudioBridge_*` in `jni_bridge.cpp`.
 */
class NativeAudioBridge {

    data class FlacMeta(
        val validFlac: Boolean,
        val sampleRateHz: Int,
        val channels: Int,
        val bitDepth: Int,
        val durationMs: Long,
        val bitrateKbps: Int,
        val coverArtSize: Int,
        val title: String,
        val artist: String,
        val album: String
    )

    data class EngineStats(
        val stateCode: Int,
        val sampleRateHz: Int,
        val channels: Int,
        val bitDepth: Int,
        val positionMs: Long,
        val durationMs: Long,
        val ringBufferedFrames: Int,
        val ringCapacityFrames: Int,
        val underrunCount: Long,
        val bitPerfectActive: Boolean,
        val trackChangedSeq: Int,
        val gaplessQueued: Boolean
    )

    companion object {
        @Volatile
        private var nativeLoaded = false

        fun ensureLoaded(): Boolean {
            if (!nativeLoaded) {
                synchronized(this) {
                    if (!nativeLoaded) {
                        nativeLoaded = runCatching {
                            System.loadLibrary("hires_native")
                            true
                        }.getOrDefault(false)
                    }
                }
            }
            return nativeLoaded
        }
    }

    init {
        ensureLoaded()
    }

    // ---- Native JNI declarations (1:1 with app/src/main/cpp/jni_bridge.cpp) ----
    private external fun nativeInit(ringCapacityFrames: Int): Boolean
    private external fun nativeDestroy()
    private external fun nativeValidateFlacHeader(headerBytes: ByteArray): Boolean
    private external fun nativeProbeFlacFd(fd: Int, fileSizeBytes: Long): String
    private external fun nativeProbeFlacPath(path: String): String
    private external fun nativeExtractCoverFd(fd: Int, maxBytes: Int): ByteArray?
    private external fun nativeLoadFlacFd(detachedFd: Int, fileSizeBytes: Long): Int
    private external fun nativeLoadFlacPath(path: String): Int
    private external fun nativeQueueNextFlacFd(detachedFd: Int, fileSizeBytes: Long): Int
    private external fun nativeClearNextQueue()
    private external fun nativePlay()
    private external fun nativePause()
    private external fun nativeStop()
    private external fun nativeSeekMs(posMs: Long): Int
    private external fun nativeAttachUsbDac(
        usbFd: Int,
        rawDescriptors: ByteArray,
        vid: Int,
        pid: Int,
        productName: String
    ): Boolean
    private external fun nativeDetachUsbDac()
    private external fun nativeSetOutputPolicy(policyCode: Int)
    private external fun nativePollFormatSwitch()
    private external fun nativeSetSwVolume(linearGain: Float)
    private external fun nativeSetLocalPeq(
        enabled: Boolean,
        preampDb: Float,
        filterTypes: IntArray,
        freqsHz: FloatArray,
        gainsDb: FloatArray,
        qFactors: FloatArray
    )
    private external fun nativeComputeAutoPreampDb(
        filterTypes: IntArray,
        freqsHz: FloatArray,
        gainsDb: FloatArray,
        qFactors: FloatArray
    ): Float
    private external fun nativeJa11SetHwVolume(vol0To60: Int): Boolean
    private external fun nativeJa11SetEqProgram(prog0To4: Int): Boolean
    private external fun nativeJa11SetPreamp(preampDb: Float): Boolean
    private external fun nativeJa11SetPeqBand(
        bandIdx: Int,
        filterType: Int,
        freqHz: Float,
        gainDb: Float,
        qFactor: Float
    ): Boolean
    private external fun nativeJa11SaveFlash(): Boolean
    private external fun nativeJa11ResetEq(): Boolean
    private external fun nativeGetStats(): LongArray
    private external fun nativeGetAudioPathStatus(): String
    private external fun nativeGetUsbDiagnostic(): String
    private external fun nativeSetForcedSampleRate(srHz: Int)
    private external fun nativeSetForcedBitDepth(bits: Int)
    private external fun nativeSetUsbHardwareVolumePct(pct: Int): Boolean
    private external fun nativeGetSignalChainPacked(): String

    // ---- Safe Kotlin Wrappers ----
    fun initEngine(ringCapacityFrames: Int = 65536): Boolean =
        if (nativeLoaded) nativeInit(ringCapacityFrames) else false

    fun destroyEngine() {
        if (nativeLoaded) nativeDestroy()
    }

    fun validateFlacHeader(headerBytes: ByteArray): Boolean =
        if (nativeLoaded) nativeValidateFlacHeader(headerBytes) else false

    fun probeFlacFd(fd: Int, fileSizeBytes: Long): FlacMeta =
        parseMeta(if (nativeLoaded) nativeProbeFlacFd(fd, fileSizeBytes) else "")

    fun probeFlacPath(path: String): FlacMeta =
        parseMeta(if (nativeLoaded) nativeProbeFlacPath(path) else "")

    fun extractCoverFd(fd: Int, maxBytes: Int = 4 * 1024 * 1024): ByteArray? =
        if (nativeLoaded) nativeExtractCoverFd(fd, maxBytes) else null

    fun loadFlacFd(detachedFd: Int, fileSizeBytes: Long): Int =
        if (nativeLoaded) nativeLoadFlacFd(detachedFd, fileSizeBytes) else -1

    fun loadFlacPath(path: String): Int =
        if (nativeLoaded) nativeLoadFlacPath(path) else -1

    fun queueNextFlacFd(detachedFd: Int, fileSizeBytes: Long): Int =
        if (nativeLoaded) nativeQueueNextFlacFd(detachedFd, fileSizeBytes) else -1

    fun clearNextQueue() {
        if (nativeLoaded) nativeClearNextQueue()
    }

    fun play() { if (nativeLoaded) nativePlay() }
    fun pause() { if (nativeLoaded) nativePause() }
    fun stop() { if (nativeLoaded) nativeStop() }
    fun seekMs(posMs: Long): Int = if (nativeLoaded) nativeSeekMs(posMs) else -1

    fun attachUsbDac(usbFd: Int, rawDescriptors: ByteArray, vid: Int, pid: Int, productName: String): Boolean =
        if (nativeLoaded) nativeAttachUsbDac(usbFd, rawDescriptors, vid, pid, productName) else false

    fun detachUsbDac() { if (nativeLoaded) nativeDetachUsbDac() }

    fun setOutputPolicy(policy: OutputModePolicy) {
        if (nativeLoaded) nativeSetOutputPolicy(policy.nativeCode)
    }

    fun pollFormatSwitch() { if (nativeLoaded) nativePollFormatSwitch() }
    fun setSwVolume(linearGain: Float) { if (nativeLoaded) nativeSetSwVolume(linearGain) }

    fun setLocalPeq(enabled: Boolean, preampDb: Float, bands: List<PeqBandConfig>) {
        if (!nativeLoaded) return
        val clamped = bands.take(5)
        nativeSetLocalPeq(
            enabled = enabled,
            preampDb = preampDb,
            filterTypes = clamped.map { it.filterType }.toIntArray(),
            freqsHz = clamped.map { it.freqHz }.toFloatArray(),
            gainsDb = clamped.map { it.gainDb }.toFloatArray(),
            qFactors = clamped.map { it.qFactor }.toFloatArray()
        )
    }

    fun computeAutoPreampDb(bands: List<PeqBandConfig>): Float {
        if (!nativeLoaded || bands.isEmpty()) return 0f
        val clamped = bands.take(5)
        return nativeComputeAutoPreampDb(
            filterTypes = clamped.map { it.filterType }.toIntArray(),
            freqsHz = clamped.map { it.freqHz }.toFloatArray(),
            gainsDb = clamped.map { it.gainDb }.toFloatArray(),
            qFactors = clamped.map { it.qFactor }.toFloatArray()
        )
    }

    fun ja11SetHwVolume(vol: Int): Boolean = if (nativeLoaded) nativeJa11SetHwVolume(vol.coerceIn(0, 60)) else false
    fun ja11SetEqProgram(prog: Int): Boolean = if (nativeLoaded) nativeJa11SetEqProgram(prog.coerceIn(0, 4)) else false
    fun ja11SetPreamp(preampDb: Float): Boolean = if (nativeLoaded) nativeJa11SetPreamp(preampDb) else false
    fun ja11SetPeqBand(band: PeqBandConfig): Boolean =
        if (nativeLoaded) nativeJa11SetPeqBand(band.bandIndex, band.filterType, band.freqHz, band.gainDb, band.qFactor) else false
    fun ja11SaveFlash(): Boolean = if (nativeLoaded) nativeJa11SaveFlash() else false
    fun ja11ResetEq(): Boolean = if (nativeLoaded) nativeJa11ResetEq() else false

    fun getStats(): EngineStats {
        if (!nativeLoaded) return EngineStats(0, 0, 2, 16, 0, 0, 0, 65536, 0, false, 0, false)
        val a = nativeGetStats()
        if (a.size < 10) return EngineStats(0, 0, 2, 16, 0, 0, 0, 65536, 0, false, 0, false)
        val flags = a[9].toInt()
        return EngineStats(
            stateCode = a[0].toInt(),
            sampleRateHz = a[1].toInt(),
            channels = a[2].toInt(),
            bitDepth = a[3].toInt(),
            positionMs = a[4],
            durationMs = a[5],
            ringBufferedFrames = a[6].toInt(),
            ringCapacityFrames = a[7].toInt(),
            underrunCount = a[8],
            bitPerfectActive = (flags and 1) != 0,
            trackChangedSeq = (flags ushr 8) and 0xFF,
            gaplessQueued = ((flags ushr 16) and 1) != 0
        )
    }

    fun getAudioPathStatus(): AudioPathStatus {
        if (!nativeLoaded) return AudioPathStatus()
        val raw = nativeGetAudioPathStatus()
        val parts = raw.split('|', limit = 7)
        if (parts.size < 7) return AudioPathStatus()
        val backend = parts[0].toIntOrNull() ?: 0
        val dacKind = DacKind.fromCode(parts[1].toIntOrNull() ?: 0)
        return AudioPathStatus(
            isUsbDirect = backend == 1,
            dacKind = dacKind,
            sampleRateHz = parts[2].toIntOrNull() ?: 48000,
            bitDepth = parts[3].toIntOrNull() ?: 24,
            bitPerfect = parts[4] == "1",
            dacName = parts[5],
            badgeText = parts[6]
        )
    }

    fun getUsbDiagnostic(): String =
        if (nativeLoaded) nativeGetUsbDiagnostic() else "Native library not loaded"

    fun setForcedSampleRate(srHz: Int) {
        if (nativeLoaded) nativeSetForcedSampleRate(srHz.coerceAtLeast(0))
    }

    fun setForcedBitDepth(bits: Int) {
        if (nativeLoaded) nativeSetForcedBitDepth(bits)
    }

    fun setUsbHardwareVolumePct(pct: Int): Boolean =
        if (nativeLoaded) nativeSetUsbHardwareVolumePct(pct.coerceIn(0, 100)) else false

    fun getSignalChain(): SignalChainInfo {
        if (!nativeLoaded) return SignalChainInfo()
        val raw = nativeGetSignalChainPacked()
        val p = raw.split('|', limit = 19)
        if (p.size < 19) return SignalChainInfo()
        return SignalChainInfo(
            sourceSampleRateHz = p[0].toIntOrNull() ?: 0,
            sourceBitDepth = p[1].toIntOrNull() ?: 0,
            sourceChannels = p[2].toIntOrNull() ?: 2,
            outputBackend = p[3],
            outputSampleRateHz = p[4].toIntOrNull() ?: 0,
            outputBitDepth = p[5].toIntOrNull() ?: 0,
            outputPcmFormat = p[6],
            bitPerfect = p[7] == "1",
            dacName = p[8],
            uacVersion = p[9].toIntOrNull() ?: 0,
            supportedModes = p[10],
            hwVolPct = p[11].toIntOrNull() ?: 75,
            hwVolDb = p[12].toFloatOrNull() ?: -12.0f,
            hwVolMinDb = p[13].toFloatOrNull() ?: -60.0f,
            hwVolMaxDb = p[14].toFloatOrNull() ?: 0.0f,
            ringBufferedFrames = p[15].toIntOrNull() ?: 0,
            ringCapacityFrames = p[16].toIntOrNull() ?: 65536,
            underruns = p[17].toLongOrNull() ?: 0L,
            usbDiagnostic = p[18]
        )
    }

    private fun parseMeta(raw: String): FlacMeta {
        val p = raw.split('|', limit = 10)
        if (p.size < 10 || p[0] != "1") {
            return FlacMeta(false, 0, 0, 0, 0L, 0, 0, "", "", "")
        }
        return FlacMeta(
            validFlac = true,
            sampleRateHz = p[1].toIntOrNull() ?: 0,
            channels = p[2].toIntOrNull() ?: 2,
            bitDepth = p[3].toIntOrNull() ?: 16,
            durationMs = p[4].toLongOrNull() ?: 0L,
            bitrateKbps = p[5].toIntOrNull() ?: 0,
            coverArtSize = p[6].toIntOrNull() ?: 0,
            title = p[7],
            artist = p[8],
            album = p[9]
        )
    }
}
