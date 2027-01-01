package jp.nuits.echomuse.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.StatFs
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * In-app update check against GitHub Releases.
 *
 * A release is expected to carry two assets: the APK and a `.sha256`
 * file (either a bare hex digest or `sha256sum` output). The downloaded
 * APK is only handed to the system installer after its SHA-256 matches
 * the published digest and its signing certificate matches the running
 * app, so a tampered or foreign APK is never installed.
 */
object AppUpdater {
    // Change these if the distribution repository moves.
    const val RELEASE_OWNER = "HiReso-nantoka"
    const val RELEASE_REPO = "echo-muse-spot"

    /** Which GitHub releases the update check considers. */
    enum class Channel {
        /** Latest stable release only (GitHub's /releases/latest). */
        STABLE,

        /** Highest version among stable and prerelease (debug) builds. */
        PRERELEASE,
    }

    data class Release(
        val versionName: String,
        val apkName: String,
        val apkUrl: String,
        val sha256Url: String?,
        val prerelease: Boolean = false,
        val apkSize: Long = -1,
    )

    fun latestReleaseUrl(owner: String = RELEASE_OWNER, repo: String = RELEASE_REPO): String =
        "https://api.github.com/repos/$owner/$repo/releases/latest"

    fun releaseListUrl(owner: String = RELEASE_OWNER, repo: String = RELEASE_REPO): String =
        "https://api.github.com/repos/$owner/$repo/releases?per_page=30"

    /** Parses a GitHub "latest release" JSON payload; null when unusable. */
    fun parseLatestRelease(json: String): Release? {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
        return parseRelease(root)
    }

    /**
     * Picks the highest-version usable release from a GitHub release-list
     * payload. Drafts are always skipped; prereleases only count on the
     * [Channel.PRERELEASE] channel. A release without both an APK and a
     * `.sha256` asset is unusable and never selected.
     */
    fun parseReleaseList(json: String, channel: Channel): Release? {
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return null
        var best: Release? = null
        for (i in 0 until array.length()) {
            val root = array.optJSONObject(i) ?: continue
            if (root.optBoolean("draft")) continue
            if (channel == Channel.STABLE && root.optBoolean("prerelease")) continue
            val release = parseRelease(root) ?: continue
            if (release.sha256Url == null) continue
            if (best == null || compareVersions(release.versionName, best.versionName) > 0) {
                best = release
            }
        }
        return best
    }

    private fun parseRelease(root: JSONObject): Release? {
        val tag = root.optString("tag_name").trim()
        if (tag.isEmpty()) return null
        val assets = root.optJSONArray("assets") ?: return null
        var apkName: String? = null
        var apkUrl: String? = null
        var shaUrl: String? = null
        var apkSize = -1L
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            val url = asset.optString("browser_download_url")
            if (url.isEmpty()) continue
            when {
                name.endsWith(".apk", ignoreCase = true) -> {
                    apkName = name
                    apkUrl = url
                    apkSize = asset.optLong("size", -1)
                }
                name.endsWith(".sha256", ignoreCase = true) -> shaUrl = url
            }
        }
        val name = apkName ?: return null
        val url = apkUrl ?: return null
        return Release(tag.removePrefix("v"), name, url, shaUrl, root.optBoolean("prerelease"), apkSize)
    }

    /**
     * Dotted-version comparison with semver-style prerelease suffixes:
     * `0.2.4-beta.1` is newer than `0.2.3` but older than `0.2.4`.
     * Returns negative/zero/positive like [Comparable.compareTo].
     */
    fun compareVersions(a: String, b: String): Int {
        fun core(v: String): List<Int> =
            v.trim().removePrefix("v").substringBefore('-').substringBefore('+')
                .split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        fun suffix(v: String): List<String> =
            v.trim().removePrefix("v").substringBefore('+')
                .substringAfter('-', "").split('.').filter { it.isNotEmpty() }
        val ca = core(a)
        val cb = core(b)
        for (i in 0 until maxOf(ca.size, cb.size)) {
            val x = ca.getOrElse(i) { 0 }
            val y = cb.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        val sa = suffix(a)
        val sb = suffix(b)
        if (sa.isEmpty() || sb.isEmpty()) {
            // A plain release outranks its own prereleases.
            return when {
                sa.isEmpty() && sb.isEmpty() -> 0
                sa.isEmpty() -> 1
                else -> -1
            }
        }
        for (i in 0 until maxOf(sa.size, sb.size)) {
            val x = sa.getOrNull(i) ?: return -1
            val y = sb.getOrNull(i) ?: return 1
            val xn = x.toIntOrNull()
            val yn = y.toIntOrNull()
            val cmp = when {
                xn != null && yn != null -> xn.compareTo(yn)
                xn != null -> -1 // numeric identifiers rank below text
                yn != null -> 1
                else -> x.compareTo(y)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }

    fun isNewer(candidate: String, current: String): Boolean =
        compareVersions(candidate, current) > 0

    /** Extracts the first 64-hex digest from sha256sum-style text. */
    fun parseSha256(text: String): String? =
        Regex("[0-9a-fA-F]{64}").find(text)?.value?.lowercase()

    fun sha256Hex(file: File): String {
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

    fun fetchLatestRelease(): Release? = fetchRelease(Channel.STABLE)

    fun fetchRelease(channel: Channel): Release? = when (channel) {
        Channel.STABLE -> httpGetText(latestReleaseUrl())?.let { parseLatestRelease(it) }
        Channel.PRERELEASE ->
            httpGetText(releaseListUrl())?.let { parseReleaseList(it, channel) }
    }

    fun httpGetText(url: String): String? = runCatching {
        val connection = open(url)
        try {
            if (connection.responseCode !in 200..299) return null
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }.getOrNull()

    /**
     * Free bytes required before an update download starts: the APK itself,
     * a second copy for the system installer's staging/extraction, plus a
     * safety margin (32 MiB or 10% of the APK, whichever is larger).
     * Unknown size (<=0) requires just the margin; the Content-Length is
     * re-checked after response headers, before the body is read.
     */
    fun requiredFreeBytes(apkSize: Long): Long {
        val margin = maxOf(32L * 1024 * 1024, if (apkSize > 0) apkSize / 10 else 0)
        return if (apkSize > 0) apkSize * 2 + margin else margin
    }

    fun hasEnoughSpace(freeBytes: Long, apkSize: Long): Boolean =
        freeBytes >= requiredFreeBytes(apkSize)

    /** Usable bytes on the filesystem holding [dir], or -1 if unknown. */
    fun usableBytes(dir: File): Long = runCatching {
        dir.mkdirs()
        StatFs(dir.absolutePath).availableBytes
    }.getOrDefault(-1)

    fun insufficientSpaceError(freeBytes: Long, apkSize: Long): String =
        "insufficient space: need ${requiredFreeBytes(apkSize) / (1024 * 1024)}MB" +
            " free ${freeBytes / (1024 * 1024)}MB"

    /** Last download failure detail, for display/diagnostics. */
    @Volatile var lastDownloadError: String? = null
        private set

    /**
     * Downloads [url] to [dest] via a `.part` temp file. A truncated or
     * size-mismatched download never replaces [dest]: the byte count must
     * match both Content-Length (when sent) and [expectedSize] (the GitHub
     * asset size, when known). Stale partial files are cleared first.
     */
    fun download(url: String, dest: File, expectedSize: Long = -1): Boolean {
        lastDownloadError = null
        val part = File(dest.parentFile, dest.name + ".part")
        return runCatching {
            dest.parentFile?.mkdirs()
            part.delete()
            // Precheck before any network traffic when the asset size is
            // known (GitHub always reports it), so a full device fails
            // immediately instead of midway through the download/install.
            if (expectedSize > 0) {
                val free = usableBytes(dest.parentFile ?: dest)
                if (free >= 0 && !hasEnoughSpace(free, expectedSize)) {
                    lastDownloadError = insufficientSpaceError(free, expectedSize)
                    return false
                }
            }
            val connection = open(url)
            try {
                if (connection.responseCode !in 200..299) {
                    lastDownloadError = "HTTP ${connection.responseCode}"
                    return false
                }
                val contentLength = connection.contentLengthLong
                // Second gate for unknown/mismatched asset size: headers
                // are in but the body has not been read yet.
                val declared = maxOf(contentLength, expectedSize)
                if (declared > 0) {
                    val free = usableBytes(dest.parentFile ?: dest)
                    if (free >= 0 && !hasEnoughSpace(free, declared)) {
                        lastDownloadError = insufficientSpaceError(free, declared)
                        return false
                    }
                }
                connection.inputStream.use { input ->
                    part.outputStream().use { output -> input.copyTo(output) }
                }
                val got = part.length()
                if (got <= 0) { lastDownloadError = "empty download"; return false }
                if (contentLength > 0 && got != contentLength) {
                    lastDownloadError = "truncated $got/$contentLength"
                    return false
                }
                if (expectedSize > 0 && got != expectedSize) {
                    lastDownloadError = "size $got/$expectedSize"
                    return false
                }
                dest.delete()
                if (!part.renameTo(dest)) {
                    part.copyTo(dest, overwrite = true)
                    part.delete()
                }
                dest.length() == got
            } finally {
                connection.disconnect()
                if (part.exists()) part.delete()
            }
        }.getOrElse {
            lastDownloadError = it.javaClass.simpleName + ": " + (it.message ?: "")
            part.delete()
            false
        }
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "echo-muse-spot-updater")
            setRequestProperty("Accept", "application/vnd.github+json")
        }

    /**
     * True when the APK at [apk] is signed with the same certificate as
     * the running app. Any doubt (unparseable APK, missing certs) is a no.
     */
    fun signatureMatches(context: Context, apk: File): Boolean {
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val archive = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.getPackageArchiveInfo(
                    apk.absolutePath,
                    PackageManager.PackageInfoFlags.of(flags.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apk.absolutePath, flags)
            }
        }.getOrNull() ?: return false
        if (archive.packageName != context.packageName) return false
        val current = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(flags.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, flags)
            }
        }.getOrNull() ?: return false
        val archiveCerts = archive.signingInfo?.apkContentsSigners
            ?.map { sha256Hex(it.toByteArray()) }?.toSet().orEmpty()
        val currentCerts = current.signingInfo?.apkContentsSigners
            ?.map { sha256Hex(it.toByteArray()) }?.toSet().orEmpty()
        return archiveCerts.isNotEmpty() && archiveCerts == currentCerts
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
