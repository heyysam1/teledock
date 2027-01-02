package com.teledock.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * In-app APK update: download the release APK into the app cache,
 * verify GitHub's published SHA-256 digest when there is one, then
 * hand the file to Android's package installer, which shows its own
 * install prompt. The upgrade only installs over this app when the
 * APK is signed with the same key as the installed build; Android
 * enforces that, and a differently signed APK is refused by the
 * installer UI (the user then has to uninstall once and reinstall).
 */
object UpdateInstaller {

    enum class Launch { LAUNCHED, NEEDS_PERMISSION, FAILED }

    private const val APK_PREFIX =
        "https://github.com/heyysam1/teledock/releases/download/"
    private const val MAX_APK_BYTES = 400L * 1024 * 1024
    private const val TIMEOUT_MS = 30_000

    /**
     * Download [apkUrl] to cache/updates, reporting whole percents
     * (null when the server sends no length). Returns the verified
     * file, or null on any failure: offline, HTTP error, oversize,
     * or a digest mismatch. A partial file is never left behind
     * under the final name.
     */
    suspend fun download(
        context: Context,
        version: String,
        apkUrl: String,
        expectedSha256: String?,
        onProgress: (Int?) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        if (!apkUrl.startsWith(APK_PREFIX) ||
            !apkUrl.substringBefore('?').endsWith(".apk")
        ) {
            return@withContext null
        }
        var partial: File? = null
        var connection: HttpURLConnection? = null
        try {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            // Only one pending update at a time; drop older downloads.
            dir.listFiles()?.forEach { it.delete() }
            val target = File(dir, "Tele-Dock-$version.apk")
            val partialFile = File(dir, "Tele-Dock-$version.apk.part")
            partial = partialFile
            connection = (URL(apkUrl).openConnection()
                as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "TeleDock-Android")
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                return@withContext null
            }
            val total = connection.contentLengthLong
            if (total > MAX_APK_BYTES) return@withContext null
            var downloaded = 0L
            var lastPercent = -1
            var oversize = false
            connection.inputStream.use { input ->
                partialFile.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        downloaded += read
                        if (downloaded > MAX_APK_BYTES) {
                            oversize = true
                            break
                        }
                        output.write(buffer, 0, read)
                        if (total > 0) {
                            val percent =
                                (downloaded * 100 / total).toInt()
                                    .coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                withContext(Dispatchers.Main) {
                                    onProgress(percent)
                                }
                            }
                        }
                    }
                }
            }
            if (oversize || downloaded == 0L) {
                partialFile.delete()
                return@withContext null
            }
            if (expectedSha256 != null &&
                sha256Hex(partialFile) != expectedSha256.lowercase()
            ) {
                partialFile.delete()
                return@withContext null
            }
            if (!partialFile.renameTo(target)) {
                partialFile.copyTo(target, overwrite = true)
                partialFile.delete()
            }
            withContext(Dispatchers.Main) { onProgress(100) }
            target
        } catch (e: CancellationException) {
            partial?.delete()
            throw e
        } catch (e: Exception) {
            partial?.delete()
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Open Android's install prompt for [apk]. When the user has not
     * allowed this app to install packages yet, send them to that
     * system setting first and report NEEDS_PERMISSION so the UI can
     * say to tap Download again afterwards.
     */
    fun launchInstall(context: Context, apk: File): Launch {
        return try {
            if (Build.VERSION.SDK_INT >= 26 &&
                !context.packageManager.canRequestPackageInstalls()
            ) {
                val settings = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + context.packageName)
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(settings)
                return Launch.NEEDS_PERMISSION
            }
            val uri = FileProvider.getUriForFile(
                context, context.packageName + ".fileprovider", apk
            )
            val install = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(
                    uri, "application/vnd.android.package-archive"
                )
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_ACTIVITY_NEW_TASK
                )
            }
            context.startActivity(install)
            Launch.LAUNCHED
        } catch (e: Exception) {
            Launch.FAILED
        }
    }
}
