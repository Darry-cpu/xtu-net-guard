package cn.xtu.netguard.service

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import cn.xtu.netguard.core.update.AppReleaseInfo
import cn.xtu.netguard.core.update.DownloadCandidate
import cn.xtu.netguard.core.update.ReleaseUpdateParser
import cn.xtu.netguard.core.update.UpdateCheckResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

enum class ApkInstallOutcome {
    LAUNCHED_INSTALLER,
    NEED_INSTALL_PERMISSION,
    FAILED,
}

/**
 * China-direct accelerated update checker & in-app APK downloader for Android:
 * - Races repo-hosted `update.json` across verified China mirrors + GitHub raw (bypasses GitHub API 60/hr campus NAT limit)
 * - Falls back to GitHub Releases API (including native asset SHA-256 digest)
 * - Races download candidates to first verified PK chunk, streams with live progress + SHA-256 integrity check,
 *   and automatically fails over to backup mirrors / GitHub direct on timeout, fake-200 HTML, or hash mismatch.
 */
object AppUpdateChecker {
    private const val SESSION_CHECK_THROTTLE_MS = 60_000L // Prevent redundant checks on screen rotation
    private val cleanupScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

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
        val userAgent = "XTU-Net-Guard-Android/$current"

        // 1. Fast parallel race on `update.json` across China mirrors + GitHub raw (zero API rate-limit!)
        val manifestRelease = fetchManifestFastest(userAgent)
        if (manifestRelease != null) {
            return@withContext if (ReleaseUpdateParser.isNewer(current, manifestRelease.tagName)) {
                UpdateCheckResult.UpdateAvailable(manifestRelease)
            } else {
                UpdateCheckResult.UpToDate(current, manifestRelease.versionName)
            }
        }

        // 2. Fallback to official GitHub Releases API (also returns native `digest: "sha256:..."`)
        try {
            val conn = openFollowingRedirects(
                startUrl = ReleaseUpdateParser.LATEST_RELEASE_API_URL,
                userAgent = userAgent,
                accept = "application/vnd.github+json",
                connectTimeoutMs = 8_000,
                readTimeoutMs = 8_000,
                activeConns = null,
                cancelledCheck = { false },
            ) ?: return@withContext UpdateCheckResult.Error("网络暂不可达，无法检查更新")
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
                runCatching { conn.disconnect() }
            }
        } catch (_: Exception) {
            UpdateCheckResult.Error("网络暂不可达，无法检查更新")
        }
    }

    private suspend fun fetchManifestFastest(userAgent: String): AppReleaseInfo? {
        val candidates = ReleaseUpdateParser.buildManifestCandidates()
        if (candidates.isEmpty()) return null

        val winner = CompletableDeferred<AppReleaseInfo?>()
        val remaining = AtomicInteger(candidates.size)
        val won = AtomicBoolean(false)
        val activeConns = ConcurrentHashMap.newKeySet<HttpURLConnection>()
        val raceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        for (candidate in candidates) {
            raceScope.launch {
                var conn: HttpURLConnection? = null
                try {
                    conn = openFollowingRedirects(
                        startUrl = candidate.url,
                        userAgent = userAgent,
                        accept = "application/json, text/plain, */*",
                        connectTimeoutMs = 5_500,
                        readTimeoutMs = 5_500,
                        activeConns = activeConns,
                        cancelledCheck = { won.get() },
                    )
                    if (conn != null && !won.get()) {
                        val code = conn.responseCode
                        if (code in 200..299) {
                            val body = conn.inputStream.use { String(it.readBytes(), StandardCharsets.UTF_8) }
                            val parsed = ReleaseUpdateParser.parseUpdateManifest(body, "android")
                            if (parsed != null && won.compareAndSet(false, true)) {
                                winner.complete(parsed)
                                disconnectAllAsync(activeConns)
                            }
                        }
                    }
                } catch (_: Exception) {
                    // Try other nodes silently
                } finally {
                    conn?.let {
                        activeConns.remove(it)
                        runCatching { it.disconnect() }
                    }
                    if (remaining.decrementAndGet() == 0) {
                        winner.complete(null)
                    }
                }
            }
        }

        return try {
            winner.await()
        } finally {
            won.set(true)
            raceScope.cancel()
            disconnectAllAsync(activeConns)
        }
    }

    private data class RaceStreamWinner(
        val candidate: DownloadCandidate,
        val conn: HttpURLConnection,
        val stream: InputStream,
        val firstChunk: ByteArray,
        val firstLen: Int,
        val totalBytes: Long,
    )

    /**
     * Automatically races verified China mirrors (with GitHub direct fallback) to first valid PK bytes,
     * streams the winning connection to cache with live progress, verifies SHA-256 + APK zip integrity,
     * and automatically fails over to remaining nodes on mid-stream drop or checksum mismatch.
     */
    suspend fun downloadReleaseApk(
        context: Context,
        release: AppReleaseInfo,
        onStatus: (String) -> Unit = {},
        onProgress: (downloadedBytes: Long, totalBytes: Long, sourceLabel: String) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        val urlStr = release.downloadUrl.trim()
        val hasDomestic = release.domesticUrls.isNotEmpty()
        if (!hasDomestic && (urlStr.isBlank() ||
                (!urlStr.endsWith(".apk", ignoreCase = true) && !urlStr.contains("/releases/download/", ignoreCase = true)))) {
            return@withContext Result.failure(IllegalStateException("该版本未附带直链安装包，请改用浏览器下载"))
        }

        val allCandidates = ReleaseUpdateParser.buildDownloadCandidates(release)
        if (allCandidates.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("未找到可用的安装包下载地址"))
        }

        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        updatesDir.listFiles()?.forEach { old ->
            if (old.isFile && (old.name.endsWith(".apk") || old.name.endsWith(".part"))) {
                runCatching { old.delete() }
            }
        }

        val safeTag = release.tagName.replace(Regex("""[^A-Za-z0-9._-]"""), "_")
        val partFile = File(updatesDir, "XTU-Net-Guard-$safeTag.apk.part")
        val finalFile = File(updatesDir, "XTU-Net-Guard-$safeTag.apk")
        val userAgent = "XTU-Net-Guard-Android/${getInstalledVersionName(context)}"
        val expectedSha256 = ReleaseUpdateParser.normalizeSha256(release.sha256)

        val remaining = ArrayList(allCandidates)
        var lastError = "所有加速节点均暂不可达"

        while (remaining.isNotEmpty()) {
            ensureActive()
            onStatus(
                if (remaining.size == allCandidates.size) {
                    "正在并发优选最快的国内加速节点..."
                } else {
                    "正在自动切换备用节点 (${remaining.size} 个可用)..."
                }
            )

            val failedThisRound = ConcurrentHashMap.newKeySet<String>()
            val winner = raceCandidatesToFirstPkChunk(remaining, userAgent, failedThisRound)
            if (winner == null) {
                lastError = "所有加速节点与官方直连均超时或返回异常"
                break
            }

            // Exclude the winner and any dead nodes discovered in this race from future failover rounds
            remaining.removeAll { it.url == winner.candidate.url || it.url in failedThisRound }

            var streamSucceeded = false
            try {
                onStatus("已连接：${winner.candidate.label}")
                runCatching { partFile.delete() }

                val digest = MessageDigest.getInstance("SHA-256")
                val totalBytes = when {
                    winner.totalBytes > 0L -> winner.totalBytes
                    release.sizeBytes > 0L -> release.sizeBytes
                    else -> -1L
                }
                var downloaded = 0L
                var lastEmitMs = 0L
                val buffer = ByteArray(16 * 1024)

                winner.stream.use { input ->
                    FileOutputStream(partFile).use { output ->
                        output.write(winner.firstChunk, 0, winner.firstLen)
                        digest.update(winner.firstChunk, 0, winner.firstLen)
                        downloaded += winner.firstLen
                        onProgress(downloaded, totalBytes, winner.candidate.label)
                        lastEmitMs = System.currentTimeMillis()

                        while (true) {
                            ensureActive()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= 80L || (totalBytes > 0 && downloaded >= totalBytes)) {
                                lastEmitMs = now
                                onProgress(downloaded, totalBytes, winner.candidate.label)
                            }
                        }
                        output.flush()
                    }
                }

                val expectedLen = if (winner.totalBytes > 0L) winner.totalBytes else release.sizeBytes
                if (downloaded < 100_000L || (expectedLen > 0L && downloaded != expectedLen)) {
                    throw IllegalStateException("安装包下载不完整 (${formatSize(downloaded)})")
                }

                if (expectedSha256.isNotEmpty()) {
                    onStatus("正在校验安装包完整性 (SHA-256)...")
                    val actualSha = digest.digest().joinToString("") { "%02x".format(Locale.US, it) }
                    if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
                        throw IllegalStateException("SHA-256 校验未通过，已拦截异常包")
                    }
                }

                // Quick ZIP/APK structure check (ensures AndroidManifest.xml exists inside)
                val validApkZip = runCatching {
                    ZipFile(partFile).use { zf -> zf.getEntry("AndroidManifest.xml") != null }
                }.getOrDefault(false)
                if (!validApkZip) {
                    throw IllegalStateException("安装包格式校验失败")
                }

                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }
                onProgress(downloaded, if (totalBytes > 0) totalBytes else downloaded, winner.candidate.label)
                streamSucceeded = true
                return@withContext Result.success(finalFile)
            } catch (e: kotlinx.coroutines.CancellationException) {
                runCatching { partFile.delete() }
                throw e
            } catch (e: Exception) {
                runCatching { partFile.delete() }
                lastError = "${winner.candidate.label}：${e.message ?: "传输中断"}"
                if (remaining.isNotEmpty()) {
                    onStatus("${winner.candidate.label} 异常，正在切换备用节点...")
                }
            } finally {
                if (!streamSucceeded) {
                    runCatching { winner.stream.close() }
                }
                runCatching { winner.conn.disconnect() }
            }
        }

        Result.failure(IllegalStateException(lastError))
    }

    private suspend fun raceCandidatesToFirstPkChunk(
        candidates: List<DownloadCandidate>,
        userAgent: String,
        failedUrls: MutableSet<String>,
    ): RaceStreamWinner? {
        if (candidates.isEmpty()) return null

        val hasFastNode = candidates.any { it.isDomestic || it.isMirror }
        val winnerDeferred = CompletableDeferred<RaceStreamWinner?>()
        val remaining = AtomicInteger(candidates.size)
        val claimed = AtomicBoolean(false)
        val activeConns = ConcurrentHashMap.newKeySet<HttpURLConnection>()
        val raceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        for (candidate in candidates) {
            raceScope.launch {
                var conn: HttpURLConnection? = null
                var stream: InputStream? = null
                var wonByMe = false
                try {
                    // Give domestic & China mirror nodes a brief 450ms head-start before joining GitHub direct
                    if (!candidate.isMirror && !candidate.isDomestic && hasFastNode) {
                        delay(450L)
                        if (claimed.get()) return@launch
                    }

                    conn = openFollowingRedirects(
                        startUrl = candidate.url,
                        userAgent = userAgent,
                        accept = "application/octet-stream, */*",
                        connectTimeoutMs = 7_500,
                        readTimeoutMs = 20_000,
                        disableCompression = true,
                        activeConns = activeConns,
                        cancelledCheck = { claimed.get() },
                    )
                    if (conn == null || claimed.get()) {
                        if (!claimed.get()) failedUrls.add(candidate.url)
                        return@launch
                    }

                    val code = conn.responseCode
                    if (code !in 200..299) {
                        if (!claimed.get()) failedUrls.add(candidate.url)
                        return@launch
                    }

                    val contentLen = conn.contentLengthLong
                    if (contentLen in 1L..99_999L) {
                        // Too small to be an APK (e.g. HTML error or redirect splash page)
                        if (!claimed.get()) failedUrls.add(candidate.url)
                        return@launch
                    }

                    val input = conn.inputStream
                    stream = input
                    val firstChunk = ByteArray(16 * 1024)
                    var firstRead = 0
                    while (firstRead < 4) {
                        val n = input.read(firstChunk, firstRead, firstChunk.size - firstRead)
                        if (n <= 0) break
                        firstRead += n
                    }
                    // Reject fake HTTP 200 HTML pages (APK must start with PK\x03\x04)
                    if (firstRead < 4 || firstChunk[0] != 0x50.toByte() || firstChunk[1] != 0x4B.toByte()) {
                        if (!claimed.get()) failedUrls.add(candidate.url)
                        return@launch
                    }

                    if (claimed.compareAndSet(false, true)) {
                        // Remove winner BEFORE completing deferred so parent's finally can NEVER disconnect the winner!
                        activeConns.remove(conn)
                        val candidateWinner = RaceStreamWinner(
                            candidate = candidate,
                            conn = conn,
                            stream = input,
                            firstChunk = firstChunk,
                            firstLen = firstRead,
                            totalBytes = contentLen,
                        )
                        if (winnerDeferred.complete(candidateWinner)) {
                            wonByMe = true
                            disconnectAllAsync(activeConns)
                        }
                    }
                } catch (_: Exception) {
                    if (!claimed.get()) failedUrls.add(candidate.url)
                } finally {
                    if (!wonByMe) {
                        runCatching { stream?.close() }
                        conn?.let {
                            activeConns.remove(it)
                            runCatching { it.disconnect() }
                        }
                    }
                    if (remaining.decrementAndGet() == 0) {
                        winnerDeferred.complete(null)
                    }
                }
            }
        }

        return try {
            winnerDeferred.await()
        } catch (ce: kotlinx.coroutines.CancellationException) {
            // If parent cancelled at the exact instant a winner completed, close the orphaned winner cleanly
            if (winnerDeferred.isCompleted) {
                runCatching {
                    winnerDeferred.getCompleted()?.let { orphan ->
                        runCatching { orphan.stream.close() }
                        runCatching { orphan.conn.disconnect() }
                    }
                }
            }
            throw ce
        } finally {
            claimed.set(true)
            raceScope.cancel()
            disconnectAllAsync(activeConns)
        }
    }

    private fun openFollowingRedirects(
        startUrl: String,
        userAgent: String,
        accept: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        disableCompression: Boolean = false,
        activeConns: MutableSet<HttpURLConnection>?,
        cancelledCheck: () -> Boolean,
    ): HttpURLConnection? {
        var currentUrl = startUrl
        val visited = HashSet<String>()
        var redirects = 0
        while (redirects < 8) {
            if (cancelledCheck() || !visited.add(currentUrl)) return null
            val nextConn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept", accept)
                if (disableCompression) {
                    setRequestProperty("Accept-Encoding", "identity")
                }
                setRequestProperty("Connection", "close")
            }
            activeConns?.add(nextConn)
            if (cancelledCheck()) {
                activeConns?.remove(nextConn)
                runCatching { nextConn.disconnect() }
                return null
            }

            val code = nextConn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = nextConn.getHeaderField("Location").orEmpty()
                activeConns?.remove(nextConn)
                runCatching { nextConn.disconnect() }
                if (loc.isBlank()) return null
                val resolved = URL(URL(currentUrl), loc).toString()
                // Enforce HTTPS-only redirects (no cleartext downgrade)
                if (!resolved.startsWith("https://", ignoreCase = true)) {
                    return null
                }
                currentUrl = resolved
                redirects++
                continue
            }
            return nextConn
        }
        return null
    }

    private fun disconnectAllAsync(conns: MutableSet<HttpURLConnection>) {
        if (conns.isEmpty()) return
        val snapshot = conns.toList()
        conns.clear()
        cleanupScope.launch {
            for (c in snapshot) {
                runCatching { c.disconnect() }
            }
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
        val target = release.domesticUrls.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: release.downloadUrl.ifBlank { release.htmlUrl }
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
