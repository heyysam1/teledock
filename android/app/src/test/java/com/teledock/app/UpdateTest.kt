package com.teledock.app

import com.teledock.app.data.UpdateCheck
import com.teledock.app.data.UpdateDownloadState
import com.teledock.app.data.UpdateUiStatus
import com.teledock.app.data.updateUiStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Update-check unit tests: version ordering (same table as the desktop
 * tests in tests/desktop-ui.test.mjs) and GitHub release parsing.
 */
class UpdateTest {

    @Test
    fun compareVersionsOrdersReleasesTheSemverWay() {
        val cases = listOf(
            Triple("0.1.3", "0.1.3", 0),
            Triple("v0.1.3", "0.1.3", 0),
            Triple("0.1.4", "0.1.3", 1),
            Triple("0.1.2", "0.1.3", -1),
            Triple("0.1.10", "0.1.9", 1), // numeric, not lexicographic
            Triple("0.2", "0.2.0", 0), // missing segments are zero
            Triple("1.0.0", "0.9.9", 1),
            Triple("1.0.0", "1.0.0-beta", 1), // release > its prereleases
            Triple("1.0.0-beta", "1.0.0-beta.1", -1),
            Triple("1.0.0-beta.2", "1.0.0-beta.10", -1),
            Triple("1.0.0-alpha.1", "1.0.0-alpha.beta", -1),
            Triple("1.0.0+build5", "1.0.0", 0)
        )
        for ((a, b, want) in cases) {
            assertEquals("$a vs $b", want, UpdateCheck.compareVersions(a, b))
            assertEquals(
                "$b vs $a",
                if (want == 0) 0 else -want,
                UpdateCheck.compareVersions(b, a)
            )
        }
        for (bad in listOf("", "latest", "0.1.x", "v", null)) {
            assertNull(UpdateCheck.compareVersions(bad, "0.1.3"))
            assertFalse(UpdateCheck.isNewerVersion(bad, "0.1.3"))
        }
    }

    private fun releaseJson(
        tag: String = "v0.1.4",
        htmlUrl: String =
            "https://github.com/heyysam1/teledock/releases/tag/v0.1.4",
        draft: Boolean = false,
        prerelease: Boolean = false
    ): String = """
        {
          "tag_name": "$tag",
          "html_url": "$htmlUrl",
          "draft": $draft,
          "prerelease": $prerelease,
          "name": "Tele Dock $tag"
        }
    """.trimIndent()

    @Test
    fun parseReleaseOnlySurfacesANewerPublishedRelease() {
        val available = UpdateCheck.parseReleaseJson(releaseJson(), "0.1.3")
        assertEquals(UpdateCheck.Status.AVAILABLE, available.status)
        assertEquals("0.1.4", available.version)
        assertEquals(
            "https://github.com/heyysam1/teledock/releases/tag/v0.1.4",
            available.url
        )

        assertEquals(
            UpdateCheck.Status.UP_TO_DATE,
            UpdateCheck.parseReleaseJson(releaseJson(tag = "v0.1.3"), "0.1.3")
                .status
        )
        assertEquals(
            UpdateCheck.Status.UP_TO_DATE,
            UpdateCheck.parseReleaseJson(releaseJson(tag = "v0.1.2"), "0.1.3")
                .status
        )
        assertEquals(
            UpdateCheck.Status.UP_TO_DATE,
            UpdateCheck.parseReleaseJson(releaseJson(draft = true), "0.1.3")
                .status
        )
        assertEquals(
            UpdateCheck.Status.UP_TO_DATE,
            UpdateCheck.parseReleaseJson(
                releaseJson(prerelease = true), "0.1.3"
            ).status
        )
        assertEquals(
            UpdateCheck.Status.FAILED,
            UpdateCheck.parseReleaseJson(releaseJson(tag = "nightly"), "0.1.3")
                .status
        )
        assertEquals(
            UpdateCheck.Status.FAILED,
            UpdateCheck.parseReleaseJson(null, "0.1.3").status
        )
        assertEquals(
            UpdateCheck.Status.FAILED,
            UpdateCheck.parseReleaseJson("not json", "0.1.3").status
        )
    }

    @Test
    fun parseReleaseNeverTrustsAForeignDownloadLink() {
        val foreign = UpdateCheck.parseReleaseJson(
            releaseJson(htmlUrl = "https://example.com/evil"), "0.1.3"
        )
        assertEquals(UpdateCheck.Status.AVAILABLE, foreign.status)
        assertEquals(UpdateCheck.RELEASES_URL, foreign.url)
    }

    @Test
    fun parseReleaseFindsTheApkAssetAndItsDigest() {
        val digest = "a".repeat(64)
        val body = """
            {
              "tag_name": "v0.1.4",
              "html_url":
                "https://github.com/heyysam1/teledock/releases/tag/v0.1.4",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "name": "Tele-Dock-0.1.4-setup.exe",
                  "digest": "sha256:${"b".repeat(64)}",
                  "browser_download_url":
                    "https://github.com/heyysam1/teledock/releases/download/v0.1.4/Tele-Dock-0.1.4-setup.exe"
                },
                {
                  "name": "Tele-Dock-0.1.4.apk",
                  "digest": "sha256:$digest",
                  "browser_download_url":
                    "https://github.com/heyysam1/teledock/releases/download/v0.1.4/Tele-Dock-0.1.4.apk"
                }
              ]
            }
        """.trimIndent()
        val result = UpdateCheck.parseReleaseJson(body, "0.1.3")
        assertEquals(UpdateCheck.Status.AVAILABLE, result.status)
        assertEquals(
            "https://github.com/heyysam1/teledock/releases/download/" +
                "v0.1.4/Tele-Dock-0.1.4.apk",
            result.apkUrl
        )
        // The APK asset's digest, not the setup.exe one before it.
        assertEquals(digest, result.apkSha256)
    }

    @Test
    fun parseReleaseIgnoresForeignOrMissingApkAssets() {
        val foreign = UpdateCheck.parseReleaseJson(
            releaseJson().dropLast(1) + """,
              "assets": [{
                "browser_download_url":
                  "https://example.com/Tele-Dock-0.1.4.apk"
              }]
            }""",
            "0.1.3"
        )
        assertEquals(UpdateCheck.Status.AVAILABLE, foreign.status)
        assertNull(foreign.apkUrl)
        assertNull(foreign.apkSha256)

        val none = UpdateCheck.parseReleaseJson(releaseJson(), "0.1.3")
        assertNull(none.apkUrl)
    }

    @Test
    fun uiStatusAlwaysShowsTheLiveState() {
        val available = UpdateCheck.Result(
            UpdateCheck.Status.AVAILABLE, version = "0.1.4"
        )
        val upToDate = UpdateCheck.Result(UpdateCheck.Status.UP_TO_DATE)
        val checkFailed = UpdateCheck.Result(UpdateCheck.Status.FAILED)
        // Nothing yet, and each plain result.
        assertEquals(
            UpdateUiStatus.NONE,
            updateUiStatus(false, null, UpdateDownloadState.IDLE)
        )
        assertEquals(
            UpdateUiStatus.AVAILABLE,
            updateUiStatus(false, available, UpdateDownloadState.IDLE)
        )
        assertEquals(
            UpdateUiStatus.UP_TO_DATE,
            updateUiStatus(false, upToDate, UpdateDownloadState.IDLE)
        )
        assertEquals(
            UpdateUiStatus.CHECK_FAILED,
            updateUiStatus(false, checkFailed, UpdateDownloadState.IDLE)
        )
        // A running check/download outranks the older result, so a
        // tap always shows feedback instead of looking dead.
        assertEquals(
            UpdateUiStatus.CHECKING,
            updateUiStatus(true, available, UpdateDownloadState.IDLE)
        )
        assertEquals(
            UpdateUiStatus.DOWNLOADING,
            updateUiStatus(
                true, available, UpdateDownloadState.DOWNLOADING
            )
        )
        // Failed / permission states stay visible for the retry tap.
        assertEquals(
            UpdateUiStatus.DOWNLOAD_FAILED,
            updateUiStatus(false, available, UpdateDownloadState.FAILED)
        )
        assertEquals(
            UpdateUiStatus.NEEDS_PERMISSION,
            updateUiStatus(
                false, available, UpdateDownloadState.NEEDS_PERMISSION
            )
        )
        // A fresh up-to-date result clears a stale download failure.
        assertEquals(
            UpdateUiStatus.UP_TO_DATE,
            updateUiStatus(false, upToDate, UpdateDownloadState.FAILED)
        )
    }

    @Test
    fun sha256HexMatchesKnownVector() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223" +
                "b00361a396177a9cb410ff61f20015ad",
            UpdateCheck.sha256Hex("abc".toByteArray())
        )
    }
}
