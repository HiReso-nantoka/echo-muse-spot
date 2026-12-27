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

    @Test
    fun parsesSha256Text() {
        val digest = "a".repeat(64)
        assertEquals(digest, AppUpdater.parseSha256("$digest  echo-muse-spot.apk\n"))
        assertEquals(digest, AppUpdater.parseSha256(digest.uppercase()))
        assertNull(AppUpdater.parseSha256("no digest here"))
    }
}
