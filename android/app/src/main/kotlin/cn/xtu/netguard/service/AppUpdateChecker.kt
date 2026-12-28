package cn.xtu.netguard.service

import android.content.Context
import android.content.Intent
import android.net.Uri
import cn.xtu.netguard.core.update.AppReleaseInfo
import cn.xtu.netguard.core.update.ReleaseUpdateParser
import cn.xtu.netguard.core.update.UpdateCheckResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * Lightweight, privacy-safe GitHub Releases update checker for Android.
 * Uses the system default internet route so it reaches api.github.com smoothly over
 * campus Wi-Fi, home Wi-Fi, or 4G/5G cellular data.
 */
object AppUpdateChecker {
    private const val AUTO_CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L // 12 hours

    fun getInstalledVersionName(context: Context): String {
        return runCatching {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            pi.versionName.orEmpty().ifBlank { "1.0.0" }
        }.getOrDefault("1.0.0")
    }

    fun shouldRunSilentAutoCheck(lastCheckMs: Long): Boolean {
        return System.currentTimeMillis() - lastCheckMs >= AUTO_CHECK_INTERVAL_MS
    }

    suspend fun checkLatestRelease(context: Context): UpdateCheckResult = withContext(Dispatchers.IO) {
        val current = getInstalledVersionName(context)
        try {
            val conn = (URL(ReleaseUpdateParser.LATEST_RELEASE_API_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 7_000
                readTimeout = 7_000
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
        } catch (e: Exception) {
            UpdateCheckResult.Error("网络暂不可达，无法检查更新")
        }
    }

    fun openReleaseDownload(context: Context, release: AppReleaseInfo) {
        val target = release.htmlUrl.ifBlank { release.downloadUrl }
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
