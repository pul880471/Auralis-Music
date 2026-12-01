package dev.pul.hiresplayer.config

import android.content.Context
import dev.pul.hiresplayer.model.AppConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Pure Kotlin JSON serializer for AppConfig so configuration round-trips can be verified
 * deterministically on both Android runtime and host JVM unit tests.
 */
object ConfigSerializer {
    val json: Json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    fun encode(config: AppConfig): String = json.encodeToString(config)

    fun decode(raw: String): AppConfig = json.decodeFromString<AppConfig>(raw)
}

/**
 * Atomic persistent configuration manager stored in `context.filesDir/hires_player_config.json`.
 * Automatically persists scan directories, FLAC-only rules, output mode preference, target DAC
 * settings, last played FLAC track URI & position (ms), shuffle/repeat, volume/gain, and PEQ state.
 * Also supports optional JSON backup export/import via Android SAF.
 */
class PersistentConfigStore(private val context: Context) {
    private val fileMutex = Mutex()
    private val configFile: File
        get() = File(context.filesDir, CONFIG_FILENAME)

    suspend fun load(): AppConfig = withContext(Dispatchers.IO) {
        fileMutex.withLock {
            val file = configFile
            if (!file.exists()) {
                return@withLock AppConfig()
            }
            runCatching {
                ConfigSerializer.decode(file.readText(Charsets.UTF_8))
            }.getOrElse {
                AppConfig()
            }
        }
    }

    suspend fun save(config: AppConfig) = withContext(Dispatchers.IO) {
        fileMutex.withLock {
            val file = configFile
            val tmp = File(file.parentFile, "$CONFIG_FILENAME.tmp")
            val payload = ConfigSerializer.encode(config)
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    suspend fun exportBackupJson(): String = ConfigSerializer.encode(load())

    suspend fun importBackupJson(rawJson: String): Result<AppConfig> = runCatching {
        val parsed = ConfigSerializer.decode(rawJson).copy(
            // Always preserve strict FLAC-only enforcement
            flacOnlyStrict = true,
            verifyFlacMagicHeader = true
        )
        save(parsed)
        parsed
    }

    companion object {
        const val CONFIG_FILENAME = "hires_player_config.json"
    }
}
