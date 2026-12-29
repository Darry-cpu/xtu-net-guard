using System.Text.Json;
using System.Text.RegularExpressions;

namespace XtuNetGuard.Core.Update;

public sealed record DownloadCandidate(
    string Label,
    string Url,
    bool IsMirror,
    bool IsDomestic = false
);

public sealed record AppReleaseInfo(
    string TagName,
    string VersionName,
    string Title,
    string Notes,
    string HtmlUrl,
    string DownloadUrl,
    string PublishedAt = "",
    string Sha256 = "",
    long SizeBytes = -1L,
    IReadOnlyList<string>? DomesticUrls = null,
    IReadOnlyList<string>? MirrorPrefixes = null
);

public enum UpdateCheckStatus { UpdateAvailable, UpToDate, Error }

public sealed record UpdateCheckResult(
    UpdateCheckStatus Status,
    AppReleaseInfo? Release = null,
    string Message = ""
);

/// <summary>
/// Zero-dependency release update parser, China-direct multi-mirror candidate planner,
/// and SHA-256 normalizer matching Android ReleaseUpdateParser 1-for-1.
/// </summary>
public static class ReleaseUpdateParser
{
    public const string RawManifestUrl = "https://raw.githubusercontent.com/Darry-cpu/xtu-net-guard/main/update.json";
    public const string LatestReleaseApiUrl = "https://api.github.com/repos/Darry-cpu/xtu-net-guard/releases/latest";
    public const string ReleasesPageUrl = "https://github.com/Darry-cpu/xtu-net-guard/releases/latest";
    public const string RepoDownloadPrefix = "https://github.com/Darry-cpu/xtu-net-guard/releases/download/";
    public const string RepoHtmlPrefix = "https://github.com/Darry-cpu/xtu-net-guard/";

    /// <summary>
    /// Verified China-accessible GitHub proxy mirrors (empirically benchmarked direct from XTU campus WLAN).
    /// Always paired with mandatory SHA-256 verification and automatic failover.
    /// </summary>
    public static readonly IReadOnlyList<string> DefaultMirrorPrefixes =
    [
        "https://v6.gh-proxy.org/",
        "https://hk.gh-proxy.com/",
        "https://edgeone.gh-proxy.org/",
        "https://gh-proxy.org/",
        "https://ghproxy.net/"
    ];

    private static readonly Regex Sha256HexRegex = new("^[0-9a-f]{64}$", RegexOptions.Compiled);

    public static string NormalizeVersion(string? raw)
    {
        var s = (raw ?? "").Trim();
        if (s.StartsWith("v", StringComparison.OrdinalIgnoreCase)) s = s[1..];
        var dash = s.IndexOf('-');
        if (dash >= 0) s = s[..dash];
        return s.Trim();
    }

    public static int CompareVersions(string current, string latest)
    {
        var a = NormalizeVersion(current).Split('.').Select(x => int.TryParse(x, out var v) ? v : 0).ToArray();
        var b = NormalizeVersion(latest).Split('.').Select(x => int.TryParse(x, out var v) ? v : 0).ToArray();
        var len = Math.Max(a.Length, b.Length);
        for (int i = 0; i < len; i++)
        {
            var av = i < a.Length ? a[i] : 0;
            var bv = i < b.Length ? b[i] : 0;
            if (av != bv) return av.CompareTo(bv);
        }
        return 0;
    }

    public static bool IsNewer(string currentVersion, string latestTagOrVersion) =>
        CompareVersions(currentVersion, latestTagOrVersion) < 0;

    public static string NormalizeSha256(string? raw)
    {
        var cleaned = (raw ?? "").Trim();
        if (cleaned.StartsWith("sha256:", StringComparison.OrdinalIgnoreCase))
            cleaned = cleaned["sha256:".Length..];
        cleaned = cleaned.Trim().ToLowerInvariant();
        return Sha256HexRegex.IsMatch(cleaned) ? cleaned : "";
    }

    public static string? NormalizeMirrorPrefix(string? raw)
    {
        var s = (raw ?? "").Trim();
        if (!s.StartsWith("https://", StringComparison.Ordinal)) return null;
        if (s.Any(c => char.IsWhiteSpace(c) || c < 0x20)) return null;
        var host = ExtractHost(s);
        if (host is null) return null;
        if (host.Equals("github.com", StringComparison.OrdinalIgnoreCase) ||
            host.Equals("raw.githubusercontent.com", StringComparison.OrdinalIgnoreCase))
            return null;
        return s.EndsWith('/') ? s : s + "/";
    }

    public static string? ExtractHost(string url)
    {
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri)) return null;
        var h = uri.Host?.ToLowerInvariant();
        return !string.IsNullOrWhiteSpace(h) && h.Contains('.') ? h : null;
    }

    public static List<DownloadCandidate> BuildManifestCandidates(IEnumerable<string>? extraMirrors = null)
    {
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var result = new List<DownloadCandidate>();
        var all = (extraMirrors ?? []).Concat(DefaultMirrorPrefixes);
        foreach (var raw in all)
        {
            var prefix = NormalizeMirrorPrefix(raw);
            if (prefix is null) continue;
            var url = prefix + RawManifestUrl;
            if (seen.Add(url))
            {
                var host = ExtractHost(prefix) ?? "mirror";
                result.Add(new DownloadCandidate($"加速镜像 ({host})", url, IsMirror: true));
            }
        }
        if (seen.Add(RawManifestUrl))
        {
            result.Add(new DownloadCandidate("GitHub 官方源", RawManifestUrl, IsMirror: false));
        }
        return result;
    }

    public static List<DownloadCandidate> BuildDownloadCandidates(AppReleaseInfo release)
    {
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var result = new List<DownloadCandidate>();

        if (release.DomesticUrls is not null)
        {
            foreach (var raw in release.DomesticUrls)
            {
                var u = (raw ?? "").Trim();
                if (u.StartsWith("https://", StringComparison.Ordinal) && !u.Any(char.IsWhiteSpace) && seen.Add(u))
                {
                    var host = ExtractHost(u) ?? "国内节点";
                    result.Add(new DownloadCandidate($"国内直连 ({host})", u, IsMirror: false, IsDomestic: true));
                }
            }
        }

        var canonical = (release.DownloadUrl ?? "").Trim();
        var hasValidSha = !string.IsNullOrEmpty(NormalizeSha256(release.Sha256));
        var isGithubAsset = canonical.StartsWith("https://github.com/", StringComparison.Ordinal) ||
                            canonical.StartsWith("https://objects.githubusercontent.com/", StringComparison.Ordinal);
        // Security guardrail: only route downloads through third-party proxy mirrors when SHA-256 is present!
        if (isGithubAsset && hasValidSha)
        {
            var mergedPrefixes = new HashSet<string>(StringComparer.Ordinal);
            var orderedPrefixes = new List<string>();
            foreach (var raw in (release.MirrorPrefixes ?? []).Concat(DefaultMirrorPrefixes))
            {
                var norm = NormalizeMirrorPrefix(raw);
                if (norm is not null && mergedPrefixes.Add(norm))
                    orderedPrefixes.Add(norm);
            }
            foreach (var prefix in orderedPrefixes)
            {
                var mirrored = prefix + canonical;
                if (seen.Add(mirrored))
                {
                    var host = ExtractHost(prefix) ?? "镜像节点";
                    result.Add(new DownloadCandidate($"加速节点 ({host})", mirrored, IsMirror: true));
                }
            }
        }

        if (canonical.StartsWith("https://", StringComparison.Ordinal) && seen.Add(canonical))
        {
            result.Add(new DownloadCandidate("GitHub 官方直连", canonical, IsMirror: false));
        }
        return result;
    }

    /// <summary>
    /// Parses repo-hosted `update.json` for the target platform ("android" or "windows").
    /// Enforces canonical repo prefix on `url` and requires a valid SHA-256 before enabling `domesticUrls`.
    /// </summary>
    public static AppReleaseInfo? ParseUpdateManifest(string? jsonRaw, string platformKey = "windows")
    {
        if (string.IsNullOrWhiteSpace(jsonRaw)) return null;
        var trimmed = jsonRaw.Trim();
        if (!trimmed.StartsWith('{')) return null;
        try
        {
            using var doc = JsonDocument.Parse(trimmed);
            var root = doc.RootElement;
            var tag = GetSafeString(root, "tagName");
            if (string.IsNullOrEmpty(tag)) return null;

            if (!root.TryGetProperty(platformKey, out var plat) || plat.ValueKind != JsonValueKind.Object)
                return null;

            var downloadUrl = GetSafeString(plat, "url");
            if (!downloadUrl.StartsWith(RepoDownloadPrefix, StringComparison.Ordinal)) return null;

            var rawHtml = GetSafeString(root, "htmlUrl");
            var htmlUrl = rawHtml.StartsWith(RepoHtmlPrefix, StringComparison.Ordinal) ? rawHtml : ReleasesPageUrl;

            var sha256 = NormalizeSha256(GetSafeString(plat, "sha256"));
            var sizeBytes = plat.TryGetProperty("sizeBytes", out var sz) && sz.TryGetInt64(out var parsedSz) && parsedSz > 0
                ? parsedSz
                : -1L;

            var mirrors = new List<string>();
            if (root.TryGetProperty("mirrorPrefixes", out var mp) && mp.ValueKind == JsonValueKind.Array)
            {
                foreach (var item in mp.EnumerateArray())
                {
                    if (item.ValueKind != JsonValueKind.String) continue;
                    var norm = NormalizeMirrorPrefix(item.GetString());
                    if (norm is not null) mirrors.Add(norm);
                }
            }

            var domesticUrls = new List<string>();
            if (!string.IsNullOrEmpty(sha256) &&
                plat.TryGetProperty("domesticUrls", out var du) &&
                du.ValueKind == JsonValueKind.Array)
            {
                foreach (var item in du.EnumerateArray())
                {
                    if (item.ValueKind != JsonValueKind.String) continue;
                    var u = (item.GetString() ?? "").Trim();
                    if (u.StartsWith("https://", StringComparison.Ordinal) && !u.Any(char.IsWhiteSpace) && ExtractHost(u) is not null)
                        domesticUrls.Add(u);
                }
            }

            var rawTitle = GetSafeString(root, "title");
            var title = !string.IsNullOrWhiteSpace(rawTitle) ? rawTitle : $"XTU Net Guard {tag}";
            var notes = GetSafeString(root, "notes");
            var pub = GetSafeString(root, "publishedAt");

            return new AppReleaseInfo(
                tag,
                NormalizeVersion(tag),
                title,
                notes,
                htmlUrl,
                downloadUrl,
                pub,
                sha256,
                sizeBytes,
                domesticUrls,
                mirrors);
        }
        catch
        {
            return null;
        }
    }

    public static AppReleaseInfo? ParseGithubLatestRelease(string? jsonRaw, string preferredAssetSuffix = ".zip")
    {
        if (string.IsNullOrWhiteSpace(jsonRaw)) return null;
        var trimmed = jsonRaw.Trim();
        if (!trimmed.StartsWith('{')) return null;
        try
        {
            using var doc = JsonDocument.Parse(trimmed);
            var root = doc.RootElement;
            if (root.TryGetProperty("draft", out var dr) && dr.ValueKind == JsonValueKind.True) return null;
            var tag = root.TryGetProperty("tag_name", out var tp) ? (tp.GetString() ?? "").Trim() : "";
            if (string.IsNullOrEmpty(tag)) return null;

            var htmlUrl = root.TryGetProperty("html_url", out var hu) && !string.IsNullOrWhiteSpace(hu.GetString())
                ? hu.GetString()!.Trim()
                : ReleasesPageUrl;
            var downloadUrl = htmlUrl;
            var sha256 = "";
            var sizeBytes = -1L;

            if (root.TryGetProperty("assets", out var assets) && assets.ValueKind == JsonValueKind.Array)
            {
                foreach (var asset in assets.EnumerateArray())
                {
                    var name = asset.TryGetProperty("name", out var np) ? (np.GetString() ?? "") : "";
                    var url = asset.TryGetProperty("browser_download_url", out var up) ? (up.GetString() ?? "").Trim() : "";
                    if (name.EndsWith(preferredAssetSuffix, StringComparison.OrdinalIgnoreCase) && url.StartsWith("https://", StringComparison.Ordinal))
                    {
                        downloadUrl = url;
                        if (asset.TryGetProperty("digest", out var dg))
                            sha256 = NormalizeSha256(dg.GetString());
                        if (asset.TryGetProperty("size", out var sz) && sz.TryGetInt64(out var parsedSz) && parsedSz > 0)
                            sizeBytes = parsedSz;
                        break;
                    }
                }
            }

            var rawTitle = GetSafeString(root, "name");
            var title = !string.IsNullOrWhiteSpace(rawTitle) ? rawTitle : $"XTU Net Guard {tag}";
            var notes = GetSafeString(root, "body");
            var pub = GetSafeString(root, "published_at");

            return new AppReleaseInfo(tag, NormalizeVersion(tag), title, notes, htmlUrl, downloadUrl, pub, sha256, sizeBytes);
        }
        catch
        {
            return null;
        }
    }

    private static string GetSafeString(JsonElement obj, string prop)
    {
        if (!obj.TryGetProperty(prop, out var el) || el.ValueKind != JsonValueKind.String)
            return "";
        return (el.GetString() ?? "").Trim();
    }
}
