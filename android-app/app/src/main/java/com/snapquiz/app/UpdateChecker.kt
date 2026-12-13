package com.snapquiz.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkFilename: String,
    val downloadUrl: String,
    val requiresAuth: Boolean,
    val sizeBytes: Long,
    val sha256: String,
    val releaseNotes: String,
    val sourceName: String
)

sealed class UpdateCheckResult {
    data class UpdateAvailable(val info: UpdateInfo) : UpdateCheckResult()
    data class UpToDate(val currentVersion: String, val sourceName: String) : UpdateCheckResult()
    data class Failed(val error: String) : UpdateCheckResult()
}

object UpdateChecker {
    private const val GITEE_LATEST_API =
        "https://gitee.com/api/v5/repos/fan-yixu/snap-quiz-assistant/releases/latest"
    private const val GITHUB_LATEST_API =
        "https://api.github.com/repos/fanmm01/snap-quiz-assistant/releases/latest"

    fun checkLatest(serverUrl: String, token: String): UpdateCheckResult {
        val errors = ArrayList<String>()

        // Channel 1: Self-hosted server (fast in China + SHA-256 verified)
        val base = serverUrl.trim().trimEnd('/')
        if (base.isNotEmpty() && !base.contains("YOUR_SERVER_IP")) {
            try {
                val info = fetchFromServer(base, token)
                if (info != null) {
                    return evaluate(info)
                }
            } catch (e: Throwable) {
                errors.add("服务器: ${e.message}")
            }
        }

        // Channel 2: Gitee Public Release API
        try {
            val info = fetchFromGitRelease(GITEE_LATEST_API, "Gitee Release")
            if (info != null) {
                return evaluate(info)
            }
        } catch (e: Throwable) {
            errors.add("Gitee: ${e.message}")
        }

        // Channel 3: GitHub Public Release API
        try {
            val info = fetchFromGitRelease(GITHUB_LATEST_API, "GitHub Release")
            if (info != null) {
                return evaluate(info)
            }
        } catch (e: Throwable) {
            errors.add("GitHub: ${e.message}")
        }

        val summary = errors.joinToString(" | ").ifBlank { "未找到可用发布版本" }
        return UpdateCheckResult.Failed(summary)
    }

    private fun evaluate(info: UpdateInfo): UpdateCheckResult {
        val newer = if (info.versionCode > 0) {
            info.versionCode > BuildConfig.VERSION_CODE
        } else {
            compareSemver(info.versionName, BuildConfig.VERSION_NAME) > 0
        }
        return if (newer) {
            UpdateCheckResult.UpdateAvailable(info)
        } else {
            UpdateCheckResult.UpToDate(BuildConfig.VERSION_NAME, info.sourceName)
        }
    }

    private fun fetchFromServer(baseUrl: String, token: String): UpdateInfo? {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("$baseUrl/api/app/latest").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 8000
                if (token.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            if (!json.optBoolean("available", false)) return null

            val rawDl = json.optString("download_url", "").trim()
            if (rawDl.isEmpty()) return null
            val fullDl = if (rawDl.startsWith("http://") || rawDl.startsWith("https://")) {
                rawDl
            } else {
                baseUrl + (if (rawDl.startsWith("/")) rawDl else "/$rawDl")
            }
            val filename = json.optString("apk_filename", "SnapQuiz-update.apk").ifBlank { "SnapQuiz-update.apk" }
            return UpdateInfo(
                versionCode = json.optInt("version_code", 0),
                versionName = json.optString("version_name", "").trimStart('v', 'V'),
                apkFilename = filename,
                downloadUrl = fullDl,
                requiresAuth = !rawDl.startsWith("http"),
                sizeBytes = json.optLong("apk_size", 0L),
                sha256 = json.optString("sha256", "").trim().lowercase(),
                releaseNotes = json.optString("release_notes", ""),
                sourceName = "个人服务器"
            )
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun fetchFromGitRelease(apiUrl: String, sourceName: String): UpdateInfo? {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 7000
                readTimeout = 10000
                setRequestProperty("User-Agent", "SnapQuiz-Android/${BuildConfig.VERSION_NAME}")
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name", "").trim().trimStart('v', 'V')
            if (tag.isEmpty()) return null

            val assets = json.optJSONArray("assets") ?: return null
            var apkName = ""
            var dlUrl = ""
            var sizeBytes = 0L
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name", "")
                val url = a.optString("browser_download_url", "")
                if (name.endsWith(".apk", ignoreCase = true) && url.isNotBlank()) {
                    apkName = name
                    dlUrl = url
                    sizeBytes = a.optLong("size", 0L)
                    break
                }
            }
            if (dlUrl.isEmpty()) return null

            return UpdateInfo(
                versionCode = 0,
                versionName = tag,
                apkFilename = apkName,
                downloadUrl = dlUrl,
                requiresAuth = false,
                sizeBytes = sizeBytes,
                sha256 = "",
                releaseNotes = json.optString("body", ""),
                sourceName = sourceName
            )
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    fun downloadApk(
        context: Context,
        info: UpdateInfo,
        token: String,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { old ->
            if (old.isFile && old.name.endsWith(".apk")) {
                old.delete()
            }
        }
        val safeName = info.apkFilename.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .let { if (it.endsWith(".apk")) it else "$it.apk" }
        val outFile = File(dir, safeName)
        val tmpFile = File(dir, "$safeName.part")

        var currentUrl = info.downloadUrl
        var sendAuth = info.requiresAuth
        var conn: HttpURLConnection? = null

        try {
            // Follow up to 6 redirects (including cross-host CDN redirects on Gitee/GitHub)
            for (hop in 0..6) {
                conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    connectTimeout = 15000
                    readTimeout = 60000
                    setRequestProperty("User-Agent", "SnapQuiz-Android/${BuildConfig.VERSION_NAME}")
                    if (sendAuth && token.isNotBlank()) {
                        setRequestProperty("Authorization", "Bearer $token")
                    }
                }
                val code = conn.responseCode
                if (code in 301..303 || code == 307 || code == 308) {
                    val loc = conn.getHeaderField("Location")
                        ?: throw RuntimeException("下载重定向缺少 Location")
                    val resolved = URL(URL(currentUrl), loc).toString()
                    conn.disconnect()
                    conn = null
                    // Never forward Bearer token across domains on redirect
                    if (URL(resolved).host != URL(currentUrl).host) {
                        sendAuth = false
                    }
                    currentUrl = resolved
                    continue
                }
                if (code !in 200..299) {
                    throw RuntimeException("下载失败 (HTTP $code)")
                }
                break
            }

            val activeConn = conn ?: throw RuntimeException("下载重定向次数过多")
            val total = activeConn.contentLengthLong.let { if (it > 0) it else info.sizeBytes }
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L

            activeConn.inputStream.use { input ->
                FileOutputStream(tmpFile).use { fos ->
                    val buf = ByteArray(16384)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        downloaded += n
                        onProgress(downloaded, total)
                    }
                    fos.flush()
                }
            }

            if (info.sha256.isNotBlank()) {
                val actualHex = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualHex.equals(info.sha256, ignoreCase = true)) {
                    tmpFile.delete()
                    throw RuntimeException("APK 完整性校验失败（SHA-256 不匹配）")
                }
            }

            if (outFile.exists()) outFile.delete()
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
            return outFile
        } catch (t: Throwable) {
            tmpFile.delete()
            throw t
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    fun compareSemver(a: String, b: String): Int {
        val pa = a.trim().trimStart('v', 'V').split(".", "-", "_").mapNotNull { it.toIntOrNull() }
        val pb = b.trim().trimStart('v', 'V').split(".", "-", "_").mapNotNull { it.toIntOrNull() }
        val maxLen = maxOf(pa.size, pb.size)
        for (i in 0 until maxLen) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }
}
