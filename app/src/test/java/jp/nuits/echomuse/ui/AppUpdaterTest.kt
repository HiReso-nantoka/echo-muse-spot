package jp.nuits.echomuse.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {
    @Test
    fun parsesLatestReleaseAssets() {
        val json = """
            {"tag_name":"v0.3.0","assets":[
              {"name":"notes.txt","browser_download_url":"https://example.invalid/notes.txt"},
              {"name":"echo-muse-spot.apk","browser_download_url":"https://example.invalid/app.apk"},
              {"name":"echo-muse-spot.apk.sha256","browser_download_url":"https://example.invalid/app.sha256"}
            ]}
        """.trimIndent()
        val release = AppUpdater.parseLatestRelease(json)
        assertEquals("0.3.0", release?.versionName)
        assertEquals("echo-muse-spot.apk", release?.apkName)
        assertEquals("https://example.invalid/app.apk", release?.apkUrl)
        assertEquals("https://example.invalid/app.sha256", release?.sha256Url)
    }

    @Test
    fun rejectsReleaseWithoutApk() {
        assertNull(AppUpdater.parseLatestRelease("""{"tag_name":"v1","assets":[]}"""))
        assertNull(AppUpdater.parseLatestRelease("not json"))
    }

    @Test
    fun comparesVersions() {
        assertTrue(AppUpdater.isNewer("0.3.0", "0.2.0"))
        assertTrue(AppUpdater.isNewer("v1.0", "0.9.9"))
        assertFalse(AppUpdater.isNewer("0.2.0", "0.2.0"))
        assertFalse(AppUpdater.isNewer("0.1.9", "0.2.0"))
    }

    private fun releaseJson(tag: String, prerelease: Boolean, draft: Boolean = false, sha: Boolean = true) =
        """{"tag_name":"$tag","prerelease":$prerelease,"draft":$draft,"assets":[
          {"name":"app.apk","browser_download_url":"https://example.invalid/$tag.apk"}
          ${if (sha) """,{"name":"app.apk.sha256","browser_download_url":"https://example.invalid/$tag.sha256"}""" else ""}
        ]}"""

    @Test
    fun prereleaseChannelPicksHighestIncludingBeta() {
        val json = "[" + listOf(
            releaseJson("v0.2.3", prerelease = false),
            releaseJson("v0.2.4-beta.1", prerelease = true),
            releaseJson("v0.2.4-beta.2", prerelease = true),
            releaseJson("v0.9.9", prerelease = true, draft = true),
            releaseJson("v0.9.8", prerelease = true, sha = false),
        ).joinToString(",") + "]"
        val beta = AppUpdater.parseReleaseList(json, AppUpdater.Channel.PRERELEASE)
        assertEquals("0.2.4-beta.2", beta?.versionName)
        assertEquals(true, beta?.prerelease)
        val stable = AppUpdater.parseReleaseList(json, AppUpdater.Channel.STABLE)
        assertEquals("0.2.3", stable?.versionName)
    }

    @Test
    fun comparesPrereleaseVersions() {
        assertTrue(AppUpdater.isNewer("0.2.4-beta.1", "0.2.3"))
        assertFalse(AppUpdater.isNewer("0.2.4-beta.1", "0.2.4"))
        assertTrue(AppUpdater.isNewer("0.2.4", "0.2.4-beta.9"))
        assertTrue(AppUpdater.isNewer("0.2.4-beta.2", "0.2.4-beta.1"))
        assertFalse(AppUpdater.isNewer("0.2.3", "0.2.3"))
    }

    @Test
    fun freeSpacePrecheckRequiresApkTwicePlusMargin() {
        val mb = 1024L * 1024
        // 57MB APK: 57*2 + 32MB margin = 146MB.
        assertEquals(146 * mb, AppUpdater.requiredFreeBytes(57 * mb))
        assertTrue(AppUpdater.hasEnoughSpace(146 * mb, 57 * mb))
        assertFalse(AppUpdater.hasEnoughSpace(145 * mb, 57 * mb))
        // Large APK: 10% margin (40MB) exceeds the 32MB floor.
        assertEquals(840 * mb, AppUpdater.requiredFreeBytes(400 * mb))
        // Unknown size: margin only; Content-Length gate runs later.
        assertEquals(32 * mb, AppUpdater.requiredFreeBytes(-1))
    }

    @Test
    fun parsesSha256Text() {
        val digest = "a".repeat(64)
        assertEquals(digest, AppUpdater.parseSha256("$digest  echo-muse-spot.apk\n"))
        assertEquals(digest, AppUpdater.parseSha256(digest.uppercase()))
        assertNull(AppUpdater.parseSha256("no digest here"))
    }
}
