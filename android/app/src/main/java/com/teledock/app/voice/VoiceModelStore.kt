package com.teledock.app.voice

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * On-phone TinyASR model packs, downloaded once into
 * filesDir/voice-models and used fully offline afterwards.
 *
 * Flow follows upstream INTEGRATION.md: fetch models.json, resolve the
 * bn / en / silero-vad / tinylid codes against tinyasr_version(),
 * download each distinct .gz once, unpack to a temp file and rename, so
 * a half-downloaded pack is never loaded. The resolved link + version
 * are saved beside each file; a different link on a later check means
 * an update is available (old file keeps working until swapped).
 */
class VoiceModelStore(context: Context) {

    private val dir = File(context.filesDir, "voice-models")
        .apply { mkdirs() }
    private val prefs = context.getSharedPreferences(
        "tele-dock-voice", Context.MODE_PRIVATE
    )

    sealed interface DownloadState {
        data object Idle : DownloadState
        data class Running(val fileName: String, val percent: Int?) :
            DownloadState
        data object Done : DownloadState
        data class Failed(val reason: String) : DownloadState
    }

    /** Unpacked pack file for a code, when present and usable. */
    fun fileFor(code: String): File? {
        val name = prefs.getString("file:$code", null) ?: return null
        val version = prefs.getInt("version:$code", Int.MAX_VALUE)
        if (TinyAsrNative.available && version > TinyAsrNative.version()) {
            return null // app downgraded: pack needs a newer library
        }
        val file = File(dir, name)
        return if (file.isFile && file.length() > 0) file else null
    }

    /** Both dictation languages + VAD + language ID on the phone. */
    fun isReady(): Boolean =
        VoiceCatalog.NEEDED_CODES.all { fileFor(it) != null }

    /** Bytes already on the phone, for the settings/status line. */
    fun installedBytes(): Long =
        dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L

    fun deleteAll() {
        dir.listFiles()?.forEach { it.delete() }
        prefs.edit().clear().apply()
    }

    /**
     * Download (or refresh) every needed pack. Progress is reported per
     * file; already-current files are skipped. Returns true when every
     * needed code resolves to a file on disk afterwards.
     */
    suspend fun downloadAll(
        onState: (DownloadState) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val catalogText = fetchText(VoiceCatalog.MODELS_JSON_URL)
                ?: run {
                    onState(DownloadState.Failed("catalog"))
                    return@withContext false
                }
            // Without the native library there is no version to gate on;
            // still fetch the newest packs so they are ready the moment
            // a build with the library lands. fileFor() re-checks the
            // saved version against the real library before any load.
            val libVersion = if (TinyAsrNative.available) {
                TinyAsrNative.version()
            } else {
                Int.MAX_VALUE
            }
            val resolved = VoiceCatalog.resolve(
                VoiceCatalog.parse(catalogText), libVersion
            )
            if (resolved.size < VoiceCatalog.NEEDED_CODES.size) {
                onState(DownloadState.Failed("catalog"))
                return@withContext false
            }
            for (entry in VoiceCatalog.filesToDownload(resolved)) {
                val codes = resolved.filterValues {
                    it.fileName == entry.fileName
                }.keys
                val current = codes.all { code ->
                    prefs.getString("url:$code", null) == entry.modelUrl &&
                        fileFor(code) != null
                }
                if (current) continue
                onState(DownloadState.Running(entry.fileName, 0))
                val ok = downloadAndUnpack(entry) { percent ->
                    onState(DownloadState.Running(entry.fileName, percent))
                }
                if (!ok) {
                    onState(DownloadState.Failed(entry.fileName))
                    return@withContext false
                }
                prefs.edit().apply {
                    for (code in codes) {
                        putString("file:$code", entry.fileName)
                        putString("url:$code", entry.modelUrl)
                        putInt("version:$code", entry.version)
                    }
                }.apply()
            }
            val ready = isReady()
            onState(
                if (ready) DownloadState.Done
                else DownloadState.Failed("incomplete")
            )
            ready
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onState(DownloadState.Failed("network"))
            false
        }
    }

    private fun fetchText(url: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = open(url)
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                null
            } else {
                connection.inputStream.bufferedReader().use { it.readText() }
            }
        } catch (e: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    /** Download one .gz pack, gunzip to temp, rename into place. */
    private fun downloadAndUnpack(
        entry: VoiceCatalog.Entry,
        onPercent: (Int?) -> Unit
    ): Boolean {
        var connection: HttpURLConnection? = null
        val temp = File(dir, entry.fileName + ".part")
        return try {
            connection = open(entry.modelUrl)
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                return false
            }
            val total = connection.contentLengthLong
            if (total > MAX_PACK_BYTES) return false
            var unpacked = 0L
            var lastPercent = -1
            // Count raw bytes under the gzip layer for real progress.
            val counting = object : java.io.FilterInputStream(
                connection.inputStream
            ) {
                var count = 0L
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val read = super.read(b, off, len)
                    if (read > 0) {
                        count += read
                        if (total > 0) {
                            val percent = (count * 100 / total).toInt()
                                .coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onPercent(percent)
                            }
                        }
                    }
                    return read
                }
            }
            GZIPInputStream(counting).use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        unpacked += read
                        if (unpacked > MAX_UNPACKED_BYTES) return false
                        output.write(buffer, 0, read)
                    }
                }
            }
            if (unpacked == 0L) return false
            if (lastPercent != 100) onPercent(100)
            val target = File(dir, entry.fileName)
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            target.length() > 0
        } catch (e: Exception) {
            temp.delete()
            false
        } finally {
            connection?.disconnect()
        }
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            requestMethod = "GET"
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "TeleDock-Android")
        }

    private companion object {
        const val TIMEOUT_MS = 30_000
        // Packs are 30-38 MiB gzipped; helpers are far smaller.
        const val MAX_PACK_BYTES = 64L * 1024 * 1024
        const val MAX_UNPACKED_BYTES = 96L * 1024 * 1024
    }
}
