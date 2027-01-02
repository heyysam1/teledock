package com.teledock.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Update check against the latest published GitHub release of
 * heyysam1/teledock. One unauthenticated GET, no account, no telemetry;
 * only the tag and release URL are read. Every failure (offline,
 * rate-limited, malformed reply) is a plain [Status.FAILED] the caller
 * can stay silent about. Mirrors desktop/src/update.js; keep the
 * version rules in step on both sides.
 */
object UpdateCheck {

    const val ENDPOINT =
        "https://api.github.com/repos/heyysam1/teledock/releases/latest"
    const val RELEASES_URL =
        "https://github.com/heyysam1/teledock/releases/latest"
    private const val RELEASE_PREFIX =
        "https://github.com/heyysam1/teledock/releases/"
    private const val TIMEOUT_MS = 8_000

    enum class Status { AVAILABLE, UP_TO_DATE, FAILED }

    data class Result(
        val status: Status,
        val version: String? = null,
        val url: String? = null,
        /** Direct APK asset of the release, for in-app download. */
        val apkUrl: String? = null,
        /** GitHub's SHA-256 digest of that asset, when published. */
        val apkSha256: String? = null
    )

    private data class Parsed(val core: List<Long>, val pre: List<String>?)

    /** "v0.1.4", "0.2", "1.0.0-beta.1"; anything else is null, so a tag
     *  we cannot read is never treated as newer. */
    private fun parseVersion(value: String?): Parsed? {
        var text = value?.trim()?.removePrefix("v")?.removePrefix("V")
            ?: return null
        if (text.isEmpty()) return null
        // Build metadata never orders versions.
        text = text.substringBefore('+')
        var pre: List<String>? = null
        val dash = text.indexOf('-')
        if (dash >= 0) {
            pre = text.substring(dash + 1).split('.')
            text = text.substring(0, dash)
            if (pre.any { !it.matches(Regex("[0-9A-Za-z-]+")) }) return null
        }
        val core = text.split('.').map { part ->
            if (!part.matches(Regex("\\d+"))) return null
            part.toLongOrNull() ?: return null
        }
        return Parsed(core, pre)
    }

    /**
     * -1 / 0 / 1, or null when either side is unreadable. Missing core
     * segments count as 0 ("0.2" == "0.2.0"); a release outranks its
     * own prereleases ("1.0.0" > "1.0.0-beta"), prerelease identifiers
     * compare numerically when both are numbers (semver rules).
     */
    fun compareVersions(a: String?, b: String?): Int? {
        val left = parseVersion(a) ?: return null
        val right = parseVersion(b) ?: return null
        val length = maxOf(left.core.size, right.core.size)
        for (i in 0 until length) {
            val l = left.core.getOrElse(i) { 0L }
            val r = right.core.getOrElse(i) { 0L }
            if (l != r) return if (l < r) -1 else 1
        }
        val leftPre = left.pre
        val rightPre = right.pre
        if (leftPre == null && rightPre == null) return 0
        if (leftPre == null) return 1
        if (rightPre == null) return -1
        val preLength = maxOf(leftPre.size, rightPre.size)
        for (k in 0 until preLength) {
            if (k >= leftPre.size) return -1
            if (k >= rightPre.size) return 1
            val li = leftPre[k]
            val ri = rightPre[k]
            if (li == ri) continue
            val ln = li.matches(Regex("\\d+"))
            val rn = ri.matches(Regex("\\d+"))
            if (ln && rn) return if (li.toLong() < ri.toLong()) -1 else 1
            if (ln != rn) return if (ln) -1 else 1 // numeric < alphanumeric
            return if (li < ri) -1 else 1
        }
        return 0
    }

    fun isNewerVersion(candidate: String?, current: String?): Boolean =
        compareVersions(candidate, current) == 1

    /**
     * GitHub release JSON body -> [Result]. Only tag_name, html_url,
     * draft and prerelease are read, with plain field extraction so
     * this stays unit-testable without an Android JSON runtime. Drafts
     * and prereleases never count (releases/latest already excludes
     * them; this is belt and braces). The download link is only
     * trusted when it points at this repo's releases; anything else
     * falls back to the canonical releases page.
     */
    fun parseReleaseJson(body: String?, currentVersion: String): Result {
        if (body.isNullOrBlank()) return Result(Status.FAILED)
        if (booleanField(body, "draft") || booleanField(body, "prerelease")) {
            return Result(Status.UP_TO_DATE)
        }
        val tag = stringField(body, "tag_name")?.trim()
            ?: return Result(Status.FAILED)
        val version = tag.removePrefix("v").removePrefix("V")
        val order = compareVersions(version, currentVersion)
            ?: return Result(Status.FAILED)
        if (order <= 0) return Result(Status.UP_TO_DATE)
        val htmlUrl = stringField(body, "html_url")
        val url = if (htmlUrl != null && htmlUrl.startsWith(RELEASE_PREFIX)) {
            htmlUrl
        } else {
            RELEASES_URL
        }
        val (apkUrl, apkSha256) = apkAsset(body)
        return Result(
            Status.AVAILABLE,
            version = version,
            url = url,
            apkUrl = apkUrl,
            apkSha256 = apkSha256
        )
    }

    /**
     * The release's APK asset: a browser_download_url under this
     * repo's release downloads ending in .apk, plus the asset's
     * published SHA-256 digest when GitHub provides one (the digest
     * field sits in the same asset object, before its download URL).
     * Anything else is ignored, so a foreign or non-APK asset can
     * never be handed to the installer.
     */
    fun apkAsset(body: String): Pair<String?, String?> {
        val urlPattern = Regex(
            "\"browser_download_url\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\""
        )
        var previousUrlEnd = 0
        for (match in urlPattern.findAll(body)) {
            val raw = match.groupValues[1]
                .replace("\\/", "/")
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
            val isApk = raw.startsWith(
                "https://github.com/heyysam1/teledock/releases/download/"
            ) && raw.substringBefore('?').endsWith(".apk")
            if (isApk) {
                val before = body.substring(previousUrlEnd, match.range.first)
                val digest = Regex(
                    "\"digest\"\\s*:\\s*\"sha256:([0-9a-fA-F]{64})\""
                ).findAll(before).lastOrNull()?.groupValues?.get(1)
                    ?.lowercase()
                return raw to digest
            }
            previousUrlEnd = match.range.last + 1
        }
        return null to null
    }

    /** SHA-256 of [bytes] as lowercase hex (APK digest verification). */
    fun sha256Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun stringField(body: String, name: String): String? {
        val match = Regex(
            "\"" + Regex.escape(name) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\""
        ).find(body) ?: return null
        return match.groupValues[1]
            .replace("\\/", "/")
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
    }

    private fun booleanField(body: String, name: String): Boolean =
        Regex("\"" + Regex.escape(name) + "\"\\s*:\\s*true")
            .containsMatchIn(body)

    /**
     * One GET with hard timeouts, off the main thread. Resolves to a
     * [parseReleaseJson] result, or FAILED for offline / HTTP error /
     * unreadable reply. Never throws (cancellation aside), so a failed
     * check can never block or crash the app.
     */
    suspend fun check(currentVersion: String): Result =
        withContext(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(ENDPOINT).openConnection()
                    as HttpURLConnection).apply {
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    requestMethod = "GET"
                    setRequestProperty(
                        "Accept", "application/vnd.github+json"
                    )
                    setRequestProperty("User-Agent", "TeleDock-Android")
                }
                if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                    return@withContext Result(Status.FAILED)
                }
                val body = connection.inputStream
                    .bufferedReader(Charsets.UTF_8).use { it.readText() }
                parseReleaseJson(body, currentVersion)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result(Status.FAILED)
            } finally {
                connection?.disconnect()
            }
        }
}

/** In-app APK download/install state shown on the banner and in Settings. */
enum class UpdateDownloadState { IDLE, DOWNLOADING, FAILED, NEEDS_PERMISSION }

/** The one update status the banner and Settings both render. */
enum class UpdateUiStatus {
    NONE, CHECKING, DOWNLOADING, DOWNLOAD_FAILED, NEEDS_PERMISSION,
    AVAILABLE, UP_TO_DATE, CHECK_FAILED
}

/**
 * Collapse check + download state into the single status to show.
 * A running download or check outranks any older result, so a tap
 * always has visible feedback; a fresh UP_TO_DATE result outranks a
 * stale download failure from an earlier release.
 */
fun updateUiStatus(
    checking: Boolean,
    result: UpdateCheck.Result?,
    downloadState: UpdateDownloadState
): UpdateUiStatus = when {
    downloadState == UpdateDownloadState.DOWNLOADING ->
        UpdateUiStatus.DOWNLOADING
    checking -> UpdateUiStatus.CHECKING
    result?.status == UpdateCheck.Status.UP_TO_DATE ->
        UpdateUiStatus.UP_TO_DATE
    downloadState == UpdateDownloadState.FAILED ->
        UpdateUiStatus.DOWNLOAD_FAILED
    downloadState == UpdateDownloadState.NEEDS_PERMISSION ->
        UpdateUiStatus.NEEDS_PERMISSION
    result?.status == UpdateCheck.Status.AVAILABLE ->
        UpdateUiStatus.AVAILABLE
    result?.status == UpdateCheck.Status.FAILED ->
        UpdateUiStatus.CHECK_FAILED
    else -> UpdateUiStatus.NONE
}
