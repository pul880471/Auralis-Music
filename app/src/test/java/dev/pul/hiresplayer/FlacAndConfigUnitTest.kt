package dev.pul.hiresplayer

import dev.pul.hiresplayer.config.ConfigSerializer
import dev.pul.hiresplayer.model.*
import dev.pul.hiresplayer.scanner.FlacFileValidator
import org.junit.Assert.*
import org.junit.Test

class FlacAndConfigUnitTest {

    @Test
    fun strictFlacExtensionAndHeaderValidation_rejectsAllNonFlac() {
        // Case-insensitive .flac accepted
        assertTrue(FlacFileValidator.isFlacExtension("01 - Studio Master.flac"))
        assertTrue(FlacFileValidator.isFlacExtension("HI_RES_24_192.FLAC"))
        assertTrue(FlacFileValidator.isFlacExtension("track.FlAc"))

        // Non-FLAC extensions strictly rejected
        val disallowed = listOf(
            "song.mp3", "track.m4a", "audio.aac", "podcast.ogg",
            "voice.opus", "pcm.wav", "legacy.wma", "noext", "fake.flac.mp3"
        )
        for (name in disallowed) {
            assertFalse("Must reject $name", FlacFileValidator.isFlacExtension(name))
        }

        // Valid fLaC magic + STREAMINFO (type=0, len=34)
        val validHeader = byteArrayOf(0x66, 0x4C, 0x61, 0x43, 0x00, 0x00, 0x00, 0x22)
        assertTrue(FlacFileValidator.hasValidFlacHeader(validHeader))

        // Renamed MP3 / WAV / OGG / M4A masquerading as .flac MUST be rejected!
        val mp3Renamed = byteArrayOf(0x49, 0x44, 0x33, 0x03, 0x00, 0x00, 0x00, 0x22) // ID3
        val wavRenamed = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x24, 0x00, 0x00, 0x00) // RIFF
        val oggRenamed = byteArrayOf(0x4F, 0x67, 0x67, 0x53, 0x00, 0x02, 0x00, 0x00) // OggS
        assertFalse(FlacFileValidator.hasValidFlacHeader(mp3Renamed))
        assertFalse(FlacFileValidator.hasValidFlacHeader(wavRenamed))
        assertFalse(FlacFileValidator.hasValidFlacHeader(oggRenamed))
    }

    @Test
    fun persistentConfigRoundTrip_preservesAllFieldsAcrossRestarts() {
        val original = AppConfig(
            scanDirectories = listOf(
                ScanDirectory("content://com.android.externalstorage.documents/tree/primary%3AHiResFLAC", "HiResFLAC", true, 1733000000000L),
                ScanDirectory("/storage/9C33-6BBD/Studio24bit", "Studio24bit", false, 1733000001000L)
            ),
            flacOnlyStrict = true,
            verifyFlacMagicHeader = true,
            outputMode = OutputModePolicy.FORCE_USB_DIRECT,
            targetDacPreference = TargetDacPreference.PREFER_FIIO_JA11,
            lastTrackUri = "content://com.android.externalstorage.documents/document/primary%3AHiResFLAC%2F01.flac",
            lastPositionMs = 142_850L,
            shuffleEnabled = true,
            repeatMode = RepeatMode.ALL,
            swVolumeGain = 0.85f,
            usbHardwareVolumePct = 68,
            interceptVolumeKeysForDac = true,
            forcedSampleRateHz = 96000,
            forcedBitDepth = 24,
            ja11HwVolume = 52,
            ja11AutoPreampEnabled = true,
            ja11PreampDb = -5.0f,
            ja11EqProgram = 3,
            localPeqSlot = 4,
            localPeqEnabled = true,
            peqBands = listOf(
                PeqBandConfig(0, 0, 21f, 3.3f, 0.5f),
                PeqBandConfig(1, 0, 160f, -2.7f, 1.2f),
                PeqBandConfig(2, 0, 620f, 1.9f, 1.0f),
                PeqBandConfig(3, 0, 10000f, -3.5f, 0.5f),
                PeqBandConfig(4, 2, 11000f, 2.0f, 0.7f)
            ),
            playlists = listOf(PlaylistEntry("pl-1", "24-bit Masters", listOf("content://test/01.flac")))
        )

        val encoded = ConfigSerializer.encode(original)
        val restored = ConfigSerializer.decode(encoded)

        assertEquals(original, restored)
        assertEquals(2, restored.scanDirectories.size)
        assertEquals(OutputModePolicy.FORCE_USB_DIRECT, restored.outputMode)
        assertEquals(TargetDacPreference.PREFER_FIIO_JA11, restored.targetDacPreference)
        assertEquals(142_850L, restored.lastPositionMs)
        assertEquals(52, restored.ja11HwVolume)
        assertEquals(68, restored.usbHardwareVolumePct)
        assertTrue(restored.interceptVolumeKeysForDac)
        assertEquals(96000, restored.forcedSampleRateHz)
        assertEquals(24, restored.forcedBitDepth)
        assertEquals(-5.0f, restored.ja11PreampDb, 0.001f)
        assertEquals(4, restored.localPeqSlot)
    }
}
