package cn.xtu.netguard.core.update

import org.json.JSONObject

data class AppReleaseInfo(
    val tagName: String,
    val versionName: String,
    val title: String,
    val notes: String,
    val htmlUrl: String,
    val downloadUrl: String,
    val publishedAt: String = "",
)

sealed class UpdateCheckResult {
    data class UpdateAvailable(val release: AppReleaseInfo) : UpdateCheckResult()
    data class UpToDate(val currentVersion: String, val latestVersion: String) : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

/**
 * Zero-dependency GitHub Releases update parser & semantic version comparator.
 * Checks `https://api.github.com/repos/Darry-cpu/xtu-net-guard/releases/latest`.
 */
object ReleaseUpdateParser {
    const val LATEST_RELEASE_API_URL = "https://api.github.com/repos/Darry-cpu/xtu-net-guard/releases/latest"
    const val RELEASES_PAGE_URL = "https://github.com/Darry-cpu/xtu-net-guard/releases/latest"

    fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V").substringBefore("-").trim()

    /**
     * Compares two semantic version strings (e.g. "1.0.0" vs "1.2.10").
     * Returns negative if [current] < [latest], 0 if equal, positive if [current] > [latest].
     */
    fun compareVersions(current: String, latest: String): Int {
        val a = normalizeVersion(current).split(".").map { it.toIntOrNull() ?: 0 }
        val b = normalizeVersion(latest).split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(a.size, b.size)
        for (i in 0 until maxLen) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        return 0
    }

    fun isNewer(currentVersion: String, latestTagOrVersion: String): Boolean =
        compareVersions(currentVersion, latestTagOrVersion) < 0

    fun parseGithubLatestRelease(jsonRaw: String, preferredAssetSuffix: String = ".apk"): AppReleaseInfo? {
        val trimmed = jsonRaw.trim()
        if (!trimmed.startsWith("{")) return null
        return try {
            val root = JSONObject(trimmed)
            if (root.optBoolean("draft", false)) return null
            val tag = root.optString("tag_name", "").trim()
            if (tag.isBlank()) return null

            val htmlUrl = root.optString("html_url", "").trim().ifBlank { RELEASES_PAGE_URL }
            var downloadUrl = htmlUrl
            val assets = root.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    val url = asset.optString("browser_download_url", "").trim()
                    if (name.endsWith(preferredAssetSuffix, ignoreCase = true) && url.startsWith("https://")) {
                        downloadUrl = url
                        break
                    }
                }
            }

            AppReleaseInfo(
                tagName = tag,
                versionName = normalizeVersion(tag),
                title = root.optString("name", "").trim().ifBlank { "XTU Net Guard $tag" },
                notes = root.optString("body", "").trim(),
                htmlUrl = htmlUrl,
                downloadUrl = downloadUrl,
                publishedAt = root.optString("published_at", "").trim(),
            )
        } catch (_: Exception) {
            null
        }
    }
}
