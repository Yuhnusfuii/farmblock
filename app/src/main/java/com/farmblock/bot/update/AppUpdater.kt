package com.farmblock.bot.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** One GitHub release, reduced to what the updater needs. */
data class ReleaseInfo(
    val tagName: String,
    val name: String,
    val body: String,
    val htmlUrl: String,
    /** Download URL of the first `.apk` asset, or null if the release has no APK attached. */
    val apkUrl: String?,
    /** Size of that asset in bytes, or 0 if unknown. */
    val apkSize: Long,
)

/**
 * In-app auto-update through GitHub Releases of [REPO].
 *
 * Release convention: tag `vX.Y.Z` (matching `versionName` in app/build.gradle.kts) with the signed APK
 * attached as an asset. In-place upgrades only work when the new APK is signed with the SAME key as the
 * installed one, otherwise Android rejects it ("App not installed" / package conflicts).
 *
 * [isNewerVersion] and [parseLatestRelease] are pure Kotlin/org.json and covered by JVM unit tests.
 * Network calls are blocking: call them from `Dispatchers.IO`.
 */
object AppUpdater {

    const val REPO = "Yuhnusfuii/farmblock"
    const val LATEST_RELEASE_URL = "https://api.github.com/repos/$REPO/releases/latest"
    const val APK_MIME = "application/vnd.android.package-archive"

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val USER_AGENT = "FarmBlockBot-Updater"

    // ------------------------------------------------------------------ pure logic (JVM-testable)

    /**
     * True if [latestTag] is a strictly higher SemVer than [currentVersion].
     * Accepts an optional `v`/`V` prefix, missing components (`1.2` == `1.2.0`) and build metadata
     * (`+abc`, ignored). A pre-release (`1.0.2-beta`) is lower than the plain release (`1.0.2`).
     * Unparseable input returns false so a malformed tag never triggers an update prompt.
     */
    fun isNewerVersion(latestTag: String, currentVersion: String): Boolean {
        val latest = SemVer.parse(latestTag) ?: return false
        val current = SemVer.parse(currentVersion) ?: return false
        return latest > current
    }

    /** Parses the JSON of `GET /repos/{owner}/{repo}/releases/latest`. Returns null on invalid JSON / missing tag. */
    fun parseLatestRelease(json: String): ReleaseInfo? = try {
        val o = JSONObject(json)
        val tag = o.optString("tag_name", "").trim()
        if (tag.isEmpty()) {
            null
        } else {
            var apkUrl: String? = null
            var apkSize = 0L
            val assets = o.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val assetName = a.optString("name", "")
                    val url = a.optString("browser_download_url", "")
                    if (url.isNotEmpty() && (assetName.endsWith(".apk", true) || url.endsWith(".apk", true))) {
                        apkUrl = url
                        apkSize = a.optLong("size", 0L)
                        break
                    }
                }
            }
            ReleaseInfo(
                tagName = tag,
                name = o.optNullableString("name") ?: tag,
                body = o.optNullableString("body") ?: "",
                htmlUrl = o.optNullableString("html_url") ?: "https://github.com/$REPO/releases/latest",
                apkUrl = apkUrl,
                apkSize = apkSize,
            )
        }
    } catch (e: org.json.JSONException) {
        null
    }

    /** org.json's optString turns JSON null into the string "null"; treat it as absent instead. */
    private fun JSONObject.optNullableString(key: String): String? =
        if (isNull(key)) null else optString(key, "").takeIf { it.isNotBlank() }

    internal data class SemVer(val core: List<Int>, val preRelease: String?) : Comparable<SemVer> {
        override fun compareTo(other: SemVer): Int {
            for (i in 0 until maxOf(core.size, other.core.size)) {
                val c = core.getOrElse(i) { 0 }.compareTo(other.core.getOrElse(i) { 0 })
                if (c != 0) return c
            }
            return when {
                preRelease == other.preRelease -> 0
                preRelease == null -> 1   // release > pre-release
                other.preRelease == null -> -1
                else -> comparePreRelease(preRelease, other.preRelease)
            }
        }

        companion object {
            fun parse(raw: String): SemVer? {
                val s = raw.trim().removePrefix("v").removePrefix("V").substringBefore('+')
                if (s.isEmpty()) return null
                val coreStr = s.substringBefore('-')
                val pre = s.substringAfter('-', "").ifEmpty { null }
                val parts = coreStr.split('.')
                if (parts.isEmpty() || parts.size > 4) return null
                val nums = parts.map { it.toIntOrNull()?.takeIf { n -> n >= 0 } ?: return null }
                return SemVer(nums, pre)
            }

            /** SemVer §11: dot-separated identifiers, numeric ones compared numerically and lower than alphanumeric. */
            private fun comparePreRelease(a: String, b: String): Int {
                val pa = a.split('.')
                val pb = b.split('.')
                for (i in 0 until minOf(pa.size, pb.size)) {
                    val na = pa[i].toIntOrNull()
                    val nb = pb[i].toIntOrNull()
                    val c = when {
                        na != null && nb != null -> na.compareTo(nb)
                        na != null -> -1
                        nb != null -> 1
                        else -> pa[i].compareTo(pb[i])
                    }
                    if (c != 0) return c
                }
                return pa.size.compareTo(pb.size)
            }
        }
    }

    // ------------------------------------------------------------------ network (call on Dispatchers.IO)

    /** Fetches the latest release, or null on any network/HTTP/parse error (404 = no releases yet). */
    fun checkLatest(): ReleaseInfo? {
        val conn = (URL(LATEST_RELEASE_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", USER_AGENT)
        }
        return try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            parseLatestRelease(conn.inputStream.bufferedReader().use { it.readText() })
        } catch (e: IOException) {
            null
        } finally {
            conn.disconnect()
        }
    }

    /** Default download target: `cacheDir/updates/farmblock-update.apk` (exposed via FileProvider `cache-path updates/`). */
    fun updateFile(context: Context): File = File(File(context.cacheDir, "updates"), "farmblock-update.apk")

    /**
     * Downloads [url] to [destFile] (via a `.part` temp file), reporting progress 0..100.
     * Follows GitHub's https redirect to its asset CDN. Returns false on any error or cancellation
     * (thread interrupt / [onProgress] throwing CancellationException is propagated).
     */
    fun downloadApk(url: String, destFile: File, onProgress: (Int) -> Unit): Boolean {
        destFile.parentFile?.mkdirs()
        val tmp = File(destFile.parentFile, destFile.name + ".part")
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/octet-stream")
                setRequestProperty("User-Agent", USER_AGENT)
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return false
            val total = conn.contentLengthLong
            var done = 0L
            var lastPct = -1
            onProgress(0)
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (Thread.currentThread().isInterrupted) return false
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                        }
                    }
                }
            }
            if (total > 0 && done != total) return false
            if (done == 0L) return false
            if (destFile.exists()) destFile.delete()
            if (!tmp.renameTo(destFile)) return false
            onProgress(100)
            return true
        } catch (e: IOException) {
            return false
        } finally {
            conn?.disconnect()
            if (tmp.exists()) tmp.delete()
        }
    }

    // ------------------------------------------------------------------ install

    /** True if the user has allowed this app to install packages ("Install unknown apps"). */
    fun canInstall(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

    /**
     * Opens the system installer for [apkFile]. If "Install unknown apps" is not yet allowed for this app,
     * opens that settings page instead and returns false — call again after the user comes back.
     * (minSdk is 30, so the Android 8+ permission model always applies.)
     */
    fun installApk(context: Context, apkFile: File): Boolean {
        if (!context.packageManager.canRequestPackageInstalls()) {
            val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(settings)
            } catch (e: ActivityNotFoundException) {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            return false
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val install = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, APK_MIME)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(install)
        return true
    }
}
