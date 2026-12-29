package cn.xtu.netguard.service

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import cn.xtu.netguard.core.update.AppReleaseInfo
import cn.xtu.netguard.core.update.ReleaseUpdateParser
import cn.xtu.netguard.core.update.UpdateCheckResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale

enum class ApkInstallOutcome {
    LAUNCHED_INSTALLER,
    NEED_INSTALL_PERMISSION,
    FAILED,
}

/**
 * Lightweight, privacy-safe GitHub Releases update checker & automatic in-app APK downloader for Android.
 * Uses the system default internet route so it reaches GitHub smoothly over campus Wi-Fi or 4G/5G.
 */
object AppUpdateChecker {
    private const val SESSION_CHECK_THROTTLE_MS = 60_000L // Prevent redundant checks on screen rotation

    @Volatile
    private var lastAutoCheckInProcessMs: Long = 0L

    fun getInstalledVersionName(context: Context): String {
        return runCatching {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            pi.versionName.orEmpty().ifBlank { "1.0.0" }
        }.getOrDefault("1.0.0")
    }

    /**
     * Runs once per cold launch (throttled 60s in memory for configuration changes)
     * so users immediately see the modal update popup whenever a new release ships.
     */
    fun shouldRunStartupCheck(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastAutoCheckInProcessMs < SESSION_CHECK_THROTTLE_MS) return false
        lastAutoCheckInProcessMs = now
        return true
    }

    fun resetStartupCheckThrottle() {
        lastAutoCheckInProcessMs = 0L
    }

    suspend fun checkLatestRelease(context: Context): UpdateCheckResult = withContext(Dispatchers.IO) {
        val current = getInstalledVersionName(context)
        try {
            val conn = (URL(ReleaseUpdateParser.LATEST_RELEASE_API_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "XTU-Net-Guard-Android/$current")
                setRequestProperty("Connection", "close")
            }
            try {
                val code = conn.responseCode
                if (code == 404) {
                    return@withContext UpdateCheckResult.UpToDate(current, current)
                }
                if (code !in 200..299) {
                    return@withContext UpdateCheckResult.Error("检查更新失败 (HTTP $code)")
                }
                val body = conn.inputStream.use { String(it.readBytes(), StandardCharsets.UTF_8) }
                val release = ReleaseUpdateParser.parseGithubLatestRelease(body, ".apk")
                    ?: return@withContext UpdateCheckResult.Error("未能解析版本信息")

                if (ReleaseUpdateParser.isNewer(current, release.tagName)) {
                    UpdateCheckResult.UpdateAvailable(release)
                } else {
                    UpdateCheckResult.UpToDate(current, release.versionName)
                }
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            UpdateCheckResult.Error("网络暂不可达，无法检查更新")
        }
    }

    /**
     * Automatically downloads the release APK to app cache with live progress callbacks,
     * following GitHub Releases -> objects.githubusercontent.com redirects cleanly.
     */
    suspend fun downloadReleaseApk(
        context: Context,
        release: AppReleaseInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        val urlStr = release.downloadUrl.trim()
        if (urlStr.isBlank() || (!urlStr.endsWith(".apk", ignoreCase = true) && !urlStr.contains("/releases/download/", ignoreCase = true))) {
            return@withContext Result.failure(IllegalStateException("该版本未附带直链安装包，请改用浏览器下载"))
        }

        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        // Clean up older cached APKs to keep storage tidy
        updatesDir.listFiles()?.forEach { old ->
            if (old.isFile && (old.name.endsWith(".apk") || old.name.endsWith(".part"))) {
                runCatching { old.delete() }
            }
        }

        val safeTag = release.tagName.replace(Regex("""[^A-Za-z0-9._-]"""), "_")
        val partFile = File(updatesDir, "XTU-Net-Guard-$safeTag.apk.part")
        val finalFile = File(updatesDir, "XTU-Net-Guard-$safeTag.apk")

        var currentUrl = urlStr
        var redirects = 0
        var conn: HttpURLConnection? = null
        try {
            while (redirects < 8) {
                ensureActive()
                val nextConn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    connectTimeout = 12_000
                    readTimeout = 20_000
                    setRequestProperty("User-Agent", "XTU-Net-Guard-Android/${getInstalledVersionName(context)}")
                    setRequestProperty("Accept", "application/octet-stream, */*")
                }
                val code = nextConn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val loc = nextConn.getHeaderField("Location").orEmpty()
                    nextConn.disconnect()
                    if (loc.isBlank()) {
                        return@withContext Result.failure(IllegalStateException("下载跳转地址为空"))
                    }
                    currentUrl = URL(URL(currentUrl), loc).toString()
                    redirects++
                    continue
                }
                conn = nextConn
                break
            }

            val activeConn = conn ?: return@withContext Result.failure(IllegalStateException("下载重定向次数过多"))
            val code = activeConn.responseCode
            if (code !in 200..299) {
                return@withContext Result.failure(IllegalStateException("下载失败 (HTTP $code)"))
            }

            val totalBytes = activeConn.contentLengthLong
            var downloaded = 0L
            var lastEmitMs = 0L
            val buffer = ByteArray(16 * 1024)
            var checkedHeader = false

            activeConn.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    while (true) {
                        ensureActive()
                        val read = input.read(buffer)
                        if (read <= 0) break
                        if (!checkedHeader) {
                            checkedHeader = true
                            // APK files are ZIP archives starting with PK\x03\x04
                            if (read < 4 || buffer[0] != 0x50.toByte() || buffer[1] != 0x4B.toByte()) {
                                return@withContext Result.failure(IllegalStateException("下载内容不是有效的 APK 安装包"))
                            }
                        }
                        output.write(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 80L || (totalBytes > 0 && downloaded >= totalBytes)) {
                            lastEmitMs = now
                            onProgress(downloaded, totalBytes)
                        }
                    }
                    output.flush()
                }
            }

            if (downloaded < 100_000L) {
                partFile.delete()
                return@withContext Result.failure(IllegalStateException("安装包下载不完整，请重试"))
            }
            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            onProgress(downloaded, if (totalBytes > 0) totalBytes else downloaded)
            Result.success(finalFile)
        } catch (e: Exception) {
            runCatching { partFile.delete() }
            Result.failure(e)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * Triggers Android's native package installer for a downloaded APK via FileProvider.
     */
    fun installDownloadedApk(context: Context, apkFile: File): ApkInstallOutcome {
        if (!apkFile.exists()) return ApkInstallOutcome.FAILED
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            runCatching {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }
            return ApkInstallOutcome.NEED_INSTALL_PERMISSION
        }

        return runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            ApkInstallOutcome.LAUNCHED_INSTALLER
        }.getOrDefault(ApkInstallOutcome.FAILED)
    }

    fun formatSize(bytes: Long): String {
        if (bytes >= 1024L * 1024L) return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        if (bytes >= 1024L) return String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        return "$bytes B"
    }

    fun openReleaseDownload(context: Context, release: AppReleaseInfo) {
        val target = release.downloadUrl.ifBlank { release.htmlUrl }
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
