package dev.pul.hiresplayer.scanner

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.documentfile.provider.DocumentFile
import dev.pul.hiresplayer.audio.NativeAudioBridge
import dev.pul.hiresplayer.model.FlacTrack
import dev.pul.hiresplayer.model.ScanDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

/**
 * Pure FLAC-only validation rules:
 * 1. Strictly allows `.flac` extension (case-insensitive) and rejects `.mp3`, `.m4a`, `.aac`,
 *    `.ogg`, `.opus`, `.wav`, `.wma`, and all other non-FLAC media formats.
 * 2. Verifies the 4-byte `fLaC` magic marker (`0x66, 0x4C, 0x61, 0x43`) plus STREAMINFO block
 *    header (`type == 0`, `length == 34`) before admitting any file to library or queue!
 */
object FlacFileValidator {
    private val REJECTED_EXTENSIONS = setOf(
        "mp3", "m4a", "aac", "ogg", "opus", "wav", "wma", "alac", "aiff", "dsf", "dff", "mp4", "mkv"
    )

    fun isFlacExtension(fileName: String?): Boolean {
        if (fileName.isNullOrBlank()) return false
        val dot = fileName.lastIndexOf('.')
        if (dot < 0 || dot == fileName.lastIndex) return false
        val ext = fileName.substring(dot + 1).lowercase()
        if (ext in REJECTED_EXTENSIONS) return false
        return ext == "flac"
    }

    fun hasValidFlacHeader(header: ByteArray, length: Int = header.size): Boolean {
        if (length < 8) return false
        if (header[0] != 0x66.toByte() || // 'f'
            header[1] != 0x4C.toByte() || // 'L'
            header[2] != 0x61.toByte() || // 'a'
            header[3] != 0x43.toByte()    // 'C'
        ) {
            return false
        }
        val blockType = header[4].toInt() and 0x7F
        val blockLen = ((header[5].toInt() and 0xFF) shl 16) or
            ((header[6].toInt() and 0xFF) shl 8) or
            (header[7].toInt() and 0xFF)
        return blockType == 0 && blockLen == 34
    }

    fun verifyStreamHeader(stream: InputStream): Boolean {
        val buf = ByteArray(8)
        var read = 0
        while (read < 8) {
            val n = stream.read(buf, read, 8 - read)
            if (n <= 0) return false
            read += n
        }
        return hasValidFlacHeader(buf, read)
    }
}

/**
 * Recursive Any-Directory FLAC-Only Scanner:
 * - Traverses ALL user-selected SAF DocumentFile trees (internal storage, SD card, USB OTG drives)
 *   and accessible local filesystem paths without restricting to `/Music`.
 * - Enforces `.flac` extension + `fLaC` magic header + Rust native FLAC STREAMINFO/Vorbis probe.
 */
class FlacLibraryScanner(
    private val context: Context,
    private val nativeBridge: NativeAudioBridge
) {
    suspend fun scanDirectories(directories: List<ScanDirectory>): List<FlacTrack> =
        withContext(Dispatchers.IO) {
            val results = LinkedHashMap<String, FlacTrack>()
            for (dir in directories) {
                if (dir.isSafTree) {
                    val treeUri = Uri.parse(dir.uri)
                    val rootDoc = DocumentFile.fromTreeUri(context, treeUri) ?: continue
                    scanDocumentTreeRecursive(rootDoc, dir.displayName, dir.uri, results)
                } else {
                    val rootFile = File(dir.uri)
                    if (rootFile.exists() && rootFile.isDirectory) {
                        scanLocalFileRecursive(rootFile, results)
                    }
                }
            }
            results.values.sortedWith(compareBy<FlacTrack>({ it.folderName.lowercase() }, { it.title.lowercase() }))
        }

    private fun scanDocumentTreeRecursive(
        dir: DocumentFile,
        folderLabel: String,
        folderKey: String,
        out: MutableMap<String, FlacTrack>
    ) {
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return
        for (child in children) {
            if (child.isDirectory) {
                val subName = child.name ?: "Subfolder"
                scanDocumentTreeRecursive(child, subName, child.uri.toString(), out)
            } else if (child.isFile) {
                val name = child.name ?: continue
                if (!FlacFileValidator.isFlacExtension(name)) continue
                val track = probeSafFlac(child, folderLabel, folderKey) ?: continue
                out[track.uri] = track
            }
        }
    }

    private fun probeSafFlac(doc: DocumentFile, folderLabel: String, folderKey: String): FlacTrack? {
        val uri = doc.uri
        val name = doc.name ?: return null
        val size = doc.length().coerceAtLeast(0L)

        // 1. Fast Java-side 8-byte fLaC magic check before JNI probe
        val magicOk = runCatching {
            context.contentResolver.openInputStream(uri)?.use { FlacFileValidator.verifyStreamHeader(it) } ?: false
        }.getOrDefault(false)
        if (!magicOk) return null

        // 2. Native Rust FLAC STREAMINFO + Vorbis Comments + PICTURE metadata probe via FD
        var probed: NativeAudioBridge.FlacMeta? = null
        runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd: ParcelFileDescriptor ->
                probed = nativeBridge.probeFlacFd(pfd.fd, size)
            }
        }
        val meta = probed ?: return null
        if (!meta.validFlac) return null

        val fallbackTitle = name.removeSuffix(".flac").removeSuffix(".FLAC")
        return FlacTrack(
            uri = uri.toString(),
            localPath = null,
            displayName = name,
            folderName = folderLabel,
            folderKey = folderKey,
            title = meta.title.ifBlank { fallbackTitle },
            artist = meta.artist.ifBlank { "Unknown Artist" },
            album = meta.album.ifBlank { folderLabel },
            sampleRateHz = meta.sampleRateHz,
            bitDepth = meta.bitDepth,
            channels = meta.channels,
            durationMs = meta.durationMs,
            bitrateKbps = meta.bitrateKbps,
            fileSizeBytes = size,
            hasCoverArt = meta.coverArtSize > 0
        )
    }

    private fun scanLocalFileRecursive(dir: File, out: MutableMap<String, FlacTrack>) {
        val entries = dir.listFiles() ?: return
        for (entry in entries) {
            if (entry.isDirectory && !entry.name.startsWith(".")) {
                scanLocalFileRecursive(entry, out)
            } else if (entry.isFile) {
                if (!FlacFileValidator.isFlacExtension(entry.name)) continue
                val magicOk = runCatching {
                    entry.inputStream().use { FlacFileValidator.verifyStreamHeader(it) }
                }.getOrDefault(false)
                if (!magicOk) continue

                val meta = nativeBridge.probeFlacPath(entry.absolutePath)
                if (!meta.validFlac) continue
                val folder = entry.parentFile?.name ?: "Local"
                val uriStr = Uri.fromFile(entry).toString()
                val fallbackTitle = entry.nameWithoutExtension
                out[uriStr] = FlacTrack(
                    uri = uriStr,
                    localPath = entry.absolutePath,
                    displayName = entry.name,
                    folderName = folder,
                    folderKey = entry.parentFile?.absolutePath ?: folder,
                    title = meta.title.ifBlank { fallbackTitle },
                    artist = meta.artist.ifBlank { "Unknown Artist" },
                    album = meta.album.ifBlank { folder },
                    sampleRateHz = meta.sampleRateHz,
                    bitDepth = meta.bitDepth,
                    channels = meta.channels,
                    durationMs = meta.durationMs,
                    bitrateKbps = meta.bitrateKbps,
                    fileSizeBytes = entry.length(),
                    hasCoverArt = meta.coverArtSize > 0
                )
            }
        }
    }
}
