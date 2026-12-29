using System.Diagnostics;
using System.IO;
using System.IO.Compression;
using System.Net.Http;
using System.Reflection;
using System.Text;
using System.Text.RegularExpressions;
using XtuNetGuard.Core.Update;

namespace XtuNetGuard.App.Services;

public enum WindowsUpdateApplyOutcome
{
    RestartingToApply,
    OpenedExtractedFolder,
    Failed
}

/// <summary>
/// Lightweight GitHub Releases update checker & automatic ZIP downloader/updater for Windows.
/// Uses the default system internet route so it reaches GitHub smoothly.
/// </summary>
public static class WindowsUpdateChecker
{
    public static string CurrentVersion
    {
        get
        {
            var v = Assembly.GetExecutingAssembly().GetName().Version;
            return v is null ? "1.0.0" : $"{v.Major}.{v.Minor}.{Math.Max(0, v.Build)}";
        }
    }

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

    /// <summary>
    /// Downloads the Windows release ZIP with streaming progress and extracts it to a clean temp folder.
    /// Returns the extracted directory containing XtuNetGuard.exe.
    /// </summary>
    public static async Task<(bool Ok, string ExtractedDir, string ErrorMessage)> DownloadAndExtractUpdateAsync(
        AppReleaseInfo release,
        Action<long, long> onProgress,
        CancellationToken ct)
    {
        var url = (release.DownloadUrl ?? "").Trim();
        if (string.IsNullOrWhiteSpace(url) ||
            (!url.EndsWith(".zip", StringComparison.OrdinalIgnoreCase) && !url.Contains("/releases/download/", StringComparison.OrdinalIgnoreCase)))
        {
            return (false, "", "该版本未附带 Windows 压缩包直链，请改用浏览器下载");
        }

        var safeTag = Regex.Replace(release.TagName ?? "latest", @"[^A-Za-z0-9._-]", "_");
        var tempRoot = Path.Combine(Path.GetTempPath(), "XtuNetGuard_Update");
        var zipPath = Path.Combine(tempRoot, $"XTU-Net-Guard-{safeTag}-Windows-x64.zip");
        var extractRoot = Path.Combine(tempRoot, $"extracted_{safeTag}");

        try
        {
            Directory.CreateDirectory(tempRoot);
            if (File.Exists(zipPath)) File.Delete(zipPath);
            if (Directory.Exists(extractRoot)) Directory.Delete(extractRoot, recursive: true);

            using var handler = new HttpClientHandler { AllowAutoRedirect = true };
            using var client = new HttpClient(handler) { Timeout = TimeSpan.FromMinutes(3) };
            using var req = new HttpRequestMessage(HttpMethod.Get, url);
            req.Headers.Add("User-Agent", $"XTU-Net-Guard-Windows/{CurrentVersion}");

            using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct);
            if (!resp.IsSuccessStatusCode)
                return (false, "", $"下载失败 (HTTP {(int)resp.StatusCode})");

            var totalBytes = resp.Content.Headers.ContentLength ?? -1L;
            var buffer = new byte[16 * 1024];
            long downloaded = 0;
            long lastReportTicks = 0;
            bool checkedHeader = false;

            await using (var netStream = await resp.Content.ReadAsStreamAsync(ct))
            await using (var fs = new FileStream(zipPath, FileMode.Create, FileAccess.Write, FileShare.None, 16 * 1024, useAsync: true))
            {
                while (true)
                {
                    var read = await netStream.ReadAsync(buffer, ct);
                    if (read <= 0) break;
                    if (!checkedHeader)
                    {
                        checkedHeader = true;
                        if (read < 2 || buffer[0] != 0x50 || buffer[1] != 0x4B)
                            return (false, "", "下载的内容不是有效的 ZIP 压缩包");
                    }
                    await fs.WriteAsync(buffer.AsMemory(0, read), ct);
                    downloaded += read;
                    var nowTicks = Environment.TickCount64;
                    if (nowTicks - lastReportTicks >= 80 || (totalBytes > 0 && downloaded >= totalBytes))
                    {
                        lastReportTicks = nowTicks;
                        onProgress(downloaded, totalBytes);
                    }
                }
            }

            if (downloaded < 50_000)
                return (false, "", "安装包下载不完整，请重试");

            onProgress(downloaded, totalBytes > 0 ? totalBytes : downloaded);
            ZipFile.ExtractToDirectory(zipPath, extractRoot, overwriteFiles: true);

            // Locate the folder that actually contains XtuNetGuard.exe (root or nested subfolder)
            var exeFile = Directory.GetFiles(extractRoot, "XtuNetGuard.exe", SearchOption.AllDirectories).FirstOrDefault();
            if (exeFile is null)
                return (false, "", "压缩包内未找到 XtuNetGuard.exe");

            var payloadDir = Path.GetDirectoryName(exeFile) ?? extractRoot;
            return (true, payloadDir, "");
        }
        catch (OperationCanceledException)
        {
            return (false, "", "已取消下载");
        }
        catch (Exception ex)
        {
            return (false, "", $"下载或解压失败：{ex.Message}");
        }
    }

    /// <summary>
    /// Applies an extracted Windows update into the current app directory via a detached PowerShell
    /// handoff script (waits for current PID exit, copies files, relaunches XtuNetGuard.exe),
    /// or opens the extracted folder in Explorer if the current directory is read-only.
    /// </summary>
    public static WindowsUpdateApplyOutcome ApplyExtractedUpdate(string extractedDir)
    {
        try
        {
            if (string.IsNullOrWhiteSpace(extractedDir) || !Directory.Exists(extractedDir))
                return WindowsUpdateApplyOutcome.Failed;

            var targetDir = AppContext.BaseDirectory.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
            var targetExe = Path.Combine(targetDir, "XtuNetGuard.exe");
            bool writable = false;
            try
            {
                var probe = Path.Combine(targetDir, $".update_probe_{Environment.ProcessId}.tmp");
                File.WriteAllText(probe, "ok");
                File.Delete(probe);
                writable = File.Exists(targetExe);
            }
            catch { }

            if (!writable)
            {
                Process.Start(new ProcessStartInfo("explorer.exe", $"\"{extractedDir}\"") { UseShellExecute = true });
                return WindowsUpdateApplyOutcome.OpenedExtractedFolder;
            }

            var scriptPath = Path.Combine(Path.GetTempPath(), "XtuNetGuard_Update", "apply_update.ps1");
            static string PsLit(string s) => "'" + s.Replace("'", "''") + "'";
            var script = $$"""
                $ErrorActionPreference = 'SilentlyContinue'
                $pidToWait = {{Environment.ProcessId}}
                for ($i = 0; $i -lt 40; $i++) {
                    if (-not (Get-Process -Id $pidToWait -ErrorAction SilentlyContinue)) { break }
                    Start-Sleep -Milliseconds 250
                }
                Start-Sleep -Milliseconds 300
                $src = {{PsLit(extractedDir)}}
                $dst = {{PsLit(targetDir)}}
                Copy-Item -Path (Join-Path $src '*') -Destination $dst -Recurse -Force
                Start-Process -FilePath {{PsLit(targetExe)}}
                Start-Sleep -Seconds 2
                Remove-Item -Path {{PsLit(Path.GetDirectoryName(scriptPath) ?? "")}} -Recurse -Force
                """;
            // UTF-8 with BOM so Windows PowerShell 5.1 reads non-ASCII user paths (e.g. Chinese usernames) cleanly!
            File.WriteAllText(scriptPath, script, new UTF8Encoding(encoderShouldEmitUTF8Identifier: true));

            Process.Start(new ProcessStartInfo
            {
                FileName = "powershell.exe",
                Arguments = $"-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File \"{scriptPath}\"",
                UseShellExecute = false,
                CreateNoWindow = true
            });
            return WindowsUpdateApplyOutcome.RestartingToApply;
        }
        catch
        {
            return WindowsUpdateApplyOutcome.Failed;
        }
    }

    public static string FormatSize(long bytes)
    {
        if (bytes >= 1024L * 1024L) return $"{bytes / (1024.0 * 1024.0):F2} MB";
        if (bytes >= 1024L) return $"{bytes / 1024.0:F0} KB";
        return $"{Math.Max(0, bytes)} B";
    }

    public static void OpenReleasePage(AppReleaseInfo release)
    {
        var target = string.IsNullOrWhiteSpace(release.DownloadUrl) ? release.HtmlUrl : release.DownloadUrl;
        try
        {
            Process.Start(new ProcessStartInfo(target) { UseShellExecute = true });
        }
        catch { }
    }
}
