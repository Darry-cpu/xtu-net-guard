using System.Text.Json;

namespace XtuNetGuard.Core.Update;

public sealed record AppReleaseInfo(
    string TagName,
    string VersionName,
    string Title,
    string Notes,
    string HtmlUrl,
    string DownloadUrl,
    string PublishedAt = ""
);

public enum UpdateCheckStatus { UpdateAvailable, UpToDate, Error }

public sealed record UpdateCheckResult(
    UpdateCheckStatus Status,
    AppReleaseInfo? Release = null,
    string Message = ""
);

/// <summary>
/// Zero-dependency GitHub Releases update parser &amp; semantic version comparator
/// matching Android ReleaseUpdateParser 1-for-1.
/// </summary>
public static class ReleaseUpdateParser
{
    public const string LatestReleaseApiUrl = "https://api.github.com/repos/Darry-cpu/xtu-net-guard/releases/latest";
    public const string ReleasesPageUrl = "https://github.com/Darry-cpu/xtu-net-guard/releases/latest";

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

            if (root.TryGetProperty("assets", out var assets) && assets.ValueKind == JsonValueKind.Array)
            {
                foreach (var asset in assets.EnumerateArray())
                {
                    var name = asset.TryGetProperty("name", out var np) ? (np.GetString() ?? "") : "";
                    var url = asset.TryGetProperty("browser_download_url", out var up) ? (up.GetString() ?? "").Trim() : "";
                    if (name.EndsWith(preferredAssetSuffix, StringComparison.OrdinalIgnoreCase) && url.StartsWith("https://", StringComparison.Ordinal))
                    {
                        downloadUrl = url;
                        break;
                    }
                }
            }

            var title = root.TryGetProperty("name", out var nm) && !string.IsNullOrWhiteSpace(nm.GetString())
                ? nm.GetString()!.Trim()
                : $"XTU Net Guard {tag}";
            var notes = root.TryGetProperty("body", out var bd) ? (bd.GetString() ?? "").Trim() : "";
            var pub = root.TryGetProperty("published_at", out var pb) ? (pb.GetString() ?? "").Trim() : "";

            return new AppReleaseInfo(tag, NormalizeVersion(tag), title, notes, htmlUrl, downloadUrl, pub);
        }
        catch
        {
            return null;
        }
    }
}
