package cn.xtu.netguard.core.update

import org.json.JSONObject
import java.net.URI
import java.util.Locale

data class DownloadCandidate(
    val label: String,
    val url: String,
    val isMirror: Boolean,
    val isDomestic: Boolean = false,
)

data class AppReleaseInfo(
    val tagName: String,
    val versionName: String,
    val title: String,
    val notes: String,
    val htmlUrl: String,
    val downloadUrl: String,
    val publishedAt: String = "",
    val sha256: String = "",
    val sizeBytes: Long = -1L,
    val domesticUrls: List<String> = emptyList(),
    val mirrorPrefixes: List<String> = emptyList(),
)

sealed class UpdateCheckResult {
    data class UpdateAvailable(val release: AppReleaseInfo) : UpdateCheckResult()
    data class UpToDate(val currentVersion: String, val latestVersion: String) : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

/**
 * Zero-dependency release update parser, China-direct multi-mirror candidate planner,
 * and SHA-256 normalizer shared across Android and Windows (1-for-1 parity).
 *
 * Primary metadata source: repo-hosted `update.json` (fetched via China mirrors + raw GitHub
 * to bypass GitHub API's 60 req/hr campus NAT rate limit and allow remote mirror-list updates).
 * Fallback metadata source: GitHub Releases API (including native `asset.digest` SHA-256).
 */
object ReleaseUpdateParser {
    const val RAW_MANIFEST_URL = "https://raw.githubusercontent.com/Darry-cpu/xtu-net-guard/main/update.json"
    const val LATEST_RELEASE_API_URL = "https://api.github.com/repos/Darry-cpu/xtu-net-guard/releases/latest"
    const val RELEASES_PAGE_URL = "https://github.com/Darry-cpu/xtu-net-guard/releases/latest"
    const val REPO_DOWNLOAD_PREFIX = "https://github.com/Darry-cpu/xtu-net-guard/releases/download/"
    const val REPO_HTML_PREFIX = "https://github.com/Darry-cpu/xtu-net-guard/"

    /**
     * Verified China-accessible GitHub proxy mirrors (empirically benchmarked direct from XTU campus WLAN).
     * Always paired with mandatory SHA-256 verification and automatic failover to sibling mirrors / GitHub direct.
     */
    val DEFAULT_MIRROR_PREFIXES: List<String> = listOf(
        "https://v6.gh-proxy.org/",
        "https://hk.gh-proxy.com/",
        "https://edgeone.gh-proxy.org/",
        "https://gh-proxy.org/",
        "https://ghproxy.net/",
    )

    private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")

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

    fun normalizeSha256(raw: String?): String {
        val cleaned = raw.orEmpty().trim()
            .removePrefix("sha256:")
            .removePrefix("SHA256:")
            .trim()
            .lowercase(Locale.US)
        return if (SHA256_HEX_REGEX.matches(cleaned)) cleaned else ""
    }

    fun normalizeMirrorPrefix(raw: String?): String? {
        val s = raw.orEmpty().trim()
        if (!s.startsWith("https://", ignoreCase = false)) return null
        if (s.any { it.isWhitespace() || it.code < 0x20 }) return null
        val host = extractHost(s) ?: return null
        if (host.equals("github.com", ignoreCase = true) || host.equals("raw.githubusercontent.com", ignoreCase = true)) {
            return null
        }
        return if (s.endsWith("/")) s else "$s/"
    }

    fun extractHost(url: String): String? = runCatching {
        URI(url).host?.lowercase(Locale.US)?.takeIf { it.isNotBlank() && it.contains('.') }
    }.getOrNull()

    fun buildManifestCandidates(extraMirrors: List<String> = emptyList()): List<DownloadCandidate> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<DownloadCandidate>()
        for (raw in extraMirrors + DEFAULT_MIRROR_PREFIXES) {
            val prefix = normalizeMirrorPrefix(raw) ?: continue
            val url = prefix + RAW_MANIFEST_URL
            if (seen.add(url)) {
                val host = extractHost(prefix) ?: "mirror"
                result.add(DownloadCandidate(label = "加速镜像 ($host)", url = url, isMirror = true))
            }
        }
        if (seen.add(RAW_MANIFEST_URL)) {
            result.add(DownloadCandidate(label = "GitHub 官方源", url = RAW_MANIFEST_URL, isMirror = false))
        }
        return result
    }

    /**
     * Builds the ordered list of download candidates for an update package:
     * 1. Verified domestic direct CDN URLs (when configured in update.json with SHA-256)
     * 2. Accelerated China GitHub mirrors (remote hot-updatable list + built-in defaults)
     * 3. Canonical GitHub direct URL as final fallback
     */
    fun buildDownloadCandidates(release: AppReleaseInfo): List<DownloadCandidate> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<DownloadCandidate>()

        for (raw in release.domesticUrls) {
            val u = raw.trim()
            if (u.startsWith("https://") && !u.any { it.isWhitespace() } && seen.add(u)) {
                val host = extractHost(u) ?: "国内节点"
                result.add(DownloadCandidate(label = "国内直连 ($host)", url = u, isMirror = false, isDomestic = true))
            }
        }

        val canonical = release.downloadUrl.trim()
        val hasValidSha = normalizeSha256(release.sha256).isNotEmpty()
        val isGithubAsset = canonical.startsWith("https://github.com/") ||
            canonical.startsWith("https://objects.githubusercontent.com/")
        // Security guardrail: only route downloads through third-party mirrors when SHA-256 is present!
        if (isGithubAsset && hasValidSha) {
            val mergedPrefixes = LinkedHashSet<String>()
            for (p in release.mirrorPrefixes) normalizeMirrorPrefix(p)?.let { mergedPrefixes.add(it) }
            for (p in DEFAULT_MIRROR_PREFIXES) normalizeMirrorPrefix(p)?.let { mergedPrefixes.add(it) }
            for (prefix in mergedPrefixes) {
                val mirrored = prefix + canonical
                if (seen.add(mirrored)) {
                    val host = extractHost(prefix) ?: "镜像节点"
                    result.add(DownloadCandidate(label = "加速节点 ($host)", url = mirrored, isMirror = true))
                }
            }
        }

        if (canonical.startsWith("https://") && seen.add(canonical)) {
            result.add(DownloadCandidate(label = "GitHub 官方直连", url = canonical, isMirror = false))
        }
        return result
    }

    /**
     * Parses repo-hosted `update.json` for the target platform (`"android"` or `"windows"`).
     * Enforces canonical repo prefix on `url` and requires a valid SHA-256 before enabling `domesticUrls`.
     */
    fun parseUpdateManifest(jsonRaw: String?, platformKey: String): AppReleaseInfo? {
        val trimmed = jsonRaw.orEmpty().trim()
        if (!trimmed.startsWith("{")) return null
        return try {
            val root = JSONObject(trimmed)
            val tag = root.optCleanString("tagName")
            if (tag.isBlank()) return null

            val platformObj = root.optJSONObject(platformKey) ?: return null
            val downloadUrl = platformObj.optCleanString("url")
            if (!downloadUrl.startsWith(REPO_DOWNLOAD_PREFIX)) return null

            val rawHtmlUrl = root.optCleanString("htmlUrl")
            val htmlUrl = if (rawHtmlUrl.startsWith(REPO_HTML_PREFIX)) rawHtmlUrl else RELEASES_PAGE_URL

            val sha256 = normalizeSha256(platformObj.optCleanString("sha256"))
            val sizeBytes = platformObj.optLong("sizeBytes", -1L).takeIf { it > 0L } ?: -1L

            val mirrors = ArrayList<String>()
            val mirrorArr = root.optJSONArray("mirrorPrefixes")
            if (mirrorArr != null) {
                for (i in 0 until mirrorArr.length()) {
                    if (mirrorArr.isNull(i)) continue
                    normalizeMirrorPrefix(mirrorArr.optString(i, ""))?.let { mirrors.add(it) }
                }
            }

            // Security guardrail: only accept third-party domestic direct URLs when SHA-256 is present.
            val domesticUrls = ArrayList<String>()
            if (sha256.isNotEmpty()) {
                val domArr = platformObj.optJSONArray("domesticUrls")
                if (domArr != null) {
                    for (i in 0 until domArr.length()) {
                        if (domArr.isNull(i)) continue
                        val u = domArr.optString(i, "").trim()
                        if (u.startsWith("https://") && !u.any { it.isWhitespace() } && extractHost(u) != null) {
                            domesticUrls.add(u)
                        }
                    }
                }
            }

            AppReleaseInfo(
                tagName = tag,
                versionName = normalizeVersion(tag),
                title = root.optCleanString("title").ifBlank { "XTU Net Guard $tag" },
                notes = root.optCleanString("notes"),
                htmlUrl = htmlUrl,
                downloadUrl = downloadUrl,
                publishedAt = root.optCleanString("publishedAt"),
                sha256 = sha256,
                sizeBytes = sizeBytes,
                domesticUrls = domesticUrls,
                mirrorPrefixes = mirrors,
            )
        } catch (_: Exception) {
            null
        }
    }

    fun parseGithubLatestRelease(jsonRaw: String, preferredAssetSuffix: String = ".apk"): AppReleaseInfo? {
        val trimmed = jsonRaw.trim()
        if (!trimmed.startsWith("{")) return null
        return try {
            val root = JSONObject(trimmed)
            if (root.optBoolean("draft", false)) return null
            val tag = root.optCleanString("tag_name")
            if (tag.isBlank()) return null

            val htmlUrl = root.optCleanString("html_url").ifBlank { RELEASES_PAGE_URL }
            var downloadUrl = htmlUrl
            var sha256 = ""
            var sizeBytes = -1L
            val assets = root.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optCleanString("name")
                    val url = asset.optCleanString("browser_download_url")
                    if (name.endsWith(preferredAssetSuffix, ignoreCase = true) && url.startsWith("https://")) {
                        downloadUrl = url
                        sha256 = normalizeSha256(asset.optCleanString("digest"))
                        val sz = asset.optLong("size", -1L)
                        if (sz > 0L) sizeBytes = sz
                        break
                    }
                }
            }

            AppReleaseInfo(
                tagName = tag,
                versionName = normalizeVersion(tag),
                title = root.optCleanString("name").ifBlank { "XTU Net Guard $tag" },
                notes = root.optCleanString("body"),
                htmlUrl = htmlUrl,
                downloadUrl = downloadUrl,
                publishedAt = root.optCleanString("published_at"),
                sha256 = sha256,
                sizeBytes = sizeBytes,
            )
        } catch (_: Exception) {
            null
        }
    }

    /** Android's org.json.JSONObject.optString returns literal "null" for JSON null values! */
    private fun JSONObject.optCleanString(key: String): String {
        if (!has(key) || isNull(key)) return ""
        val v = optString(key, "")
        return if (v.equals("null", ignoreCase = true)) "" else v.trim()
    }
}
