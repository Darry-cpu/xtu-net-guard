using System.Diagnostics;
using System.Net.Http;
using System.Reflection;
using XtuNetGuard.Core.Update;

namespace XtuNetGuard.App.Services;

/// <summary>
/// Lightweight GitHub Releases update checker for Windows.
/// Uses the default system internet route so it reaches api.github.com smoothly.
/// </summary>
public static class WindowsUpdateChecker
{
    private const long AutoCheckIntervalMs = 12L * 60L * 60L * 1000L; // 12 hours

    public static string CurrentVersion
    {
        get
        {
            var v = Assembly.GetExecutingAssembly().GetName().Version;
            return v is null ? "1.0.0" : $"{v.Major}.{v.Minor}.{Math.Max(0, v.Build)}";
        }
    }

    public static bool ShouldRunSilentAutoCheck(long lastCheckEpochMs) =>
        DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - lastCheckEpochMs >= AutoCheckIntervalMs;

    public static async Task<UpdateCheckResult> CheckLatestReleaseAsync()
    {
        var current = CurrentVersion;
        try
        {
            using var client = new HttpClient { Timeout = TimeSpan.FromSeconds(8) };
            using var req = new HttpRequestMessage(HttpMethod.Get, ReleaseUpdateParser.LatestReleaseApiUrl);
            req.Headers.Add("Accept", "application/vnd.github+json");
            req.Headers.Add("User-Agent", $"XTU-Net-Guard-Windows/{current}");
            using var resp = await client.SendAsync(req);
            if ((int)resp.StatusCode == 404)
                return new UpdateCheckResult(UpdateCheckStatus.UpToDate, Message: $"当前已是最新版本 (v{current})");
            if (!resp.IsSuccessStatusCode)
                return new UpdateCheckResult(UpdateCheckStatus.Error, Message: $"检查更新失败 (HTTP {(int)resp.StatusCode})");

            var body = await resp.Content.ReadAsStringAsync();
            var info = ReleaseUpdateParser.ParseGithubLatestRelease(body, ".zip");
            if (info is null)
                return new UpdateCheckResult(UpdateCheckStatus.Error, Message: "未能解析版本信息");

            return ReleaseUpdateParser.IsNewer(current, info.TagName)
                ? new UpdateCheckResult(UpdateCheckStatus.UpdateAvailable, info)
                : new UpdateCheckResult(UpdateCheckStatus.UpToDate, info, $"当前已是最新版本 (v{current})");
        }
        catch
        {
            return new UpdateCheckResult(UpdateCheckStatus.Error, Message: "网络暂不可达，无法检查更新");
        }
    }

    public static void OpenReleasePage(AppReleaseInfo release)
    {
        var target = string.IsNullOrWhiteSpace(release.HtmlUrl) ? release.DownloadUrl : release.HtmlUrl;
        try
        {
            Process.Start(new ProcessStartInfo(target) { UseShellExecute = true });
        }
        catch { }
    }
}
