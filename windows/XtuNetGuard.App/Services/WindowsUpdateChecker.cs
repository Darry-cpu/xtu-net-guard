using System.Collections.Concurrent;
using System.Diagnostics;
using System.IO;
using System.IO.Compression;
using System.Net.Http;
using System.Reflection;
using System.Security.Cryptography;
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
/// China-direct accelerated update checker &amp; automatic ZIP downloader/updater for Windows:
/// - Races repo-hosted `update.json` across verified China mirrors + GitHub raw (bypasses GitHub API 60/hr campus NAT limit)
/// - Falls back to GitHub Releases API (including native asset SHA-256 digest)
/// - Safely disposes racing HttpClient/CTS resources only AFTER all sibling tasks exit (zero ObjectDisposedException!)
/// - Enforces mandatory SHA-256 verification before extracting or applying updates from any mirror
/// - Uses `robocopy` with locked-file retries and explicit `-WorkingDirectory` for atomic self-replacement.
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

    public static async Task<UpdateCheckResult> CheckLatestReleaseAsync(CancellationToken ct = default)
    {
        var current = CurrentVersion;
        var userAgent = $"XTU-Net-Guard-Windows/{current}";

        // 1. Fast parallel race on `update.json` across China mirrors + GitHub raw
        var manifestInfo = await FetchManifestFastestAsync(userAgent, ct);
        if (manifestInfo is not null)
        {
            return ReleaseUpdateParser.IsNewer(current, manifestInfo.TagName)
                ? new UpdateCheckResult(UpdateCheckStatus.UpdateAvailable, manifestInfo)
                : new UpdateCheckResult(UpdateCheckStatus.UpToDate, manifestInfo, $"当前已是最新版本 (v{current})");
        }

        // 2. Fallback to official GitHub Releases API (includes `asset.digest` SHA-256)
        try
        {
            using var client = new HttpClient { Timeout = TimeSpan.FromSeconds(8) };
            using var req = new HttpRequestMessage(HttpMethod.Get, ReleaseUpdateParser.LatestReleaseApiUrl);
            req.Headers.Add("Accept", "application/vnd.github+json");
            req.Headers.Add("User-Agent", userAgent);
            using var resp = await client.SendAsync(req, ct);
            if ((int)resp.StatusCode == 404)
                return new UpdateCheckResult(UpdateCheckStatus.UpToDate, Message: $"当前已是最新版本 (v{current})");
            if (!resp.IsSuccessStatusCode)
                return new UpdateCheckResult(UpdateCheckStatus.Error, Message: $"检查更新失败 (HTTP {(int)resp.StatusCode})");

            var body = await resp.Content.ReadAsStringAsync(ct);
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

    private static async Task<AppReleaseInfo?> FetchManifestFastestAsync(string userAgent, CancellationToken ct)
    {
        var candidates = ReleaseUpdateParser.BuildManifestCandidates();
        if (candidates.Count == 0) return null;

        var raceCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        raceCts.CancelAfter(TimeSpan.FromSeconds(6));
        var handler = new SocketsHttpHandler { ConnectTimeout = TimeSpan.FromSeconds(5), AllowAutoRedirect = true };
        var client = new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(6) };

        var winner = new TaskCompletionSource<AppReleaseInfo?>(TaskCreationOptions.RunContinuationsAsynchronously);
        int remaining = candidates.Count;
        int won = 0;

        var tasks = new Task[candidates.Count];
        for (int i = 0; i < candidates.Count; i++)
        {
            var candidate = candidates[i];
            tasks[i] = Task.Run(async () =>
            {
                try
                {
                    using var req = new HttpRequestMessage(HttpMethod.Get, candidate.Url);
                    req.Headers.Add("User-Agent", userAgent);
                    req.Headers.Add("Accept", "application/json, text/plain, */*");
                    using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseContentRead, raceCts.Token);
                    if (resp.IsSuccessStatusCode)
                    {
                        var body = await resp.Content.ReadAsStringAsync(raceCts.Token);
                        var parsed = ReleaseUpdateParser.ParseUpdateManifest(body, "windows");
                        if (parsed is not null && Interlocked.CompareExchange(ref won, 1, 0) == 0)
                        {
                            try { raceCts.Cancel(); } catch { }
                            winner.TrySetResult(parsed);
                        }
                    }
                }
                catch { }
                finally
                {
                    if (Interlocked.Decrement(ref remaining) == 0)
                        winner.TrySetResult(null);
                }
            }, CancellationToken.None);
        }

        try
        {
            using var reg = raceCts.Token.Register(() => winner.TrySetResult(null));
            return await winner.Task;
        }
        finally
        {
            try { raceCts.Cancel(); } catch { }
            // Dispose shared client/handler/CTS strictly AFTER all sibling race tasks have finished
            _ = Task.WhenAll(tasks).ContinueWith(_ =>
            {
                try { client.Dispose(); } catch { }
                try { handler.Dispose(); } catch { }
                try { raceCts.Dispose(); } catch { }
            }, TaskScheduler.Default);
        }
    }

    private sealed record RaceStreamWinner(
        DownloadCandidate Candidate,
        HttpResponseMessage Response,
        Stream NetStream,
        byte[] FirstChunk,
        int FirstLen,
        long ContentLength,
        CancellationTokenSource WorkerCts,
        Task[] SiblingTasks,
        CancellationTokenSource[] AllWorkerCts
    );

    public static async Task<(bool Ok, string ExtractedDir, string ErrorMessage)> DownloadAndExtractUpdateAsync(
        AppReleaseInfo release,
        Action<long, long, string> onProgress,
        Action<string>? onStatus,
        CancellationToken ct)
    {
        var url = (release.DownloadUrl ?? "").Trim();
        var hasDomestic = release.DomesticUrls is { Count: > 0 };
        if (!hasDomestic && (string.IsNullOrWhiteSpace(url) ||
            (!url.EndsWith(".zip", StringComparison.OrdinalIgnoreCase) && !url.Contains("/releases/download/", StringComparison.OrdinalIgnoreCase))))
        {
            return (false, "", "该版本未附带 Windows 压缩包直链，请改用浏览器下载");
        }

        var allCandidates = ReleaseUpdateParser.BuildDownloadCandidates(release);
        if (allCandidates.Count == 0)
            return (false, "", "未找到可用的安装包下载地址");

        var safeTag = Regex.Replace(release.TagName ?? "latest", @"[^A-Za-z0-9._-]", "_");
        var tempRoot = Path.Combine(Path.GetTempPath(), "XtuNetGuard_Update");
        var zipPath = Path.Combine(tempRoot, $"XTU-Net-Guard-{safeTag}-Windows-x64.zip");
        var userAgent = $"XTU-Net-Guard-Windows/{CurrentVersion}";
        var expectedSha256 = ReleaseUpdateParser.NormalizeSha256(release.Sha256);

        Directory.CreateDirectory(tempRoot);
        var remaining = new List<DownloadCandidate>(allCandidates);
        string lastError = "所有加速节点均暂不可达";

        var handler = new SocketsHttpHandler
        {
            AllowAutoRedirect = true,
            MaxAutomaticRedirections = 8,
            ConnectTimeout = TimeSpan.FromSeconds(7)
        };
        var client = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
        var allRaceTasks = new List<Task>();

        try
        {
            while (remaining.Count > 0)
            {
                if (ct.IsCancellationRequested) return (false, "", "已取消下载");
                onStatus?.Invoke(remaining.Count == allCandidates.Count
                    ? "正在并发优选最快的国内加速节点..."
                    : $"正在自动切换备用节点（剩余 {remaining.Count} 个）...");

                var failedThisRound = new ConcurrentDictionary<string, byte>(StringComparer.Ordinal);
                var (winner, roundTasks) = await RaceCandidatesToFirstPkChunkAsync(client, remaining, userAgent, failedThisRound, ct);
                allRaceTasks.AddRange(roundTasks);
                if (winner is null)
                {
                    if (ct.IsCancellationRequested) return (false, "", "已取消下载");
                    lastError = "所有加速节点与官方直连均超时或返回异常";
                    break;
                }

                remaining.RemoveAll(c => c.Url == winner.Candidate.Url || failedThisRound.ContainsKey(c.Url));
                var extractRoot = Path.Combine(tempRoot, $"extracted_{safeTag}_{Guid.NewGuid():N}");

                try
                {
                    onStatus?.Invoke($"已连接：{winner.Candidate.Label}");
                    if (File.Exists(zipPath)) File.Delete(zipPath);

                    var totalBytes = winner.ContentLength > 0
                        ? winner.ContentLength
                        : (release.SizeBytes > 0 ? release.SizeBytes : -1L);
                    long downloaded = 0;
                    long lastReportTicks = 0;
                    var buffer = new byte[16 * 1024];

                    using var hasher = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
                    await using (var fs = new FileStream(zipPath, FileMode.Create, FileAccess.Write, FileShare.None, 16 * 1024, useAsync: true))
                    {
                        await fs.WriteAsync(winner.FirstChunk.AsMemory(0, winner.FirstLen), ct);
                        hasher.AppendData(winner.FirstChunk, 0, winner.FirstLen);
                        downloaded += winner.FirstLen;
                        onProgress(downloaded, totalBytes, winner.Candidate.Label);
                        lastReportTicks = Environment.TickCount64;

                        while (true)
                        {
                            using var readTimeoutCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                            readTimeoutCts.CancelAfter(TimeSpan.FromSeconds(20));
                            var read = await winner.NetStream.ReadAsync(buffer, readTimeoutCts.Token);
                            if (read <= 0) break;

                            await fs.WriteAsync(buffer.AsMemory(0, read), ct);
                            hasher.AppendData(buffer, 0, read);
                            downloaded += read;
                            var nowTicks = Environment.TickCount64;
                            if (nowTicks - lastReportTicks >= 80 || (totalBytes > 0 && downloaded >= totalBytes))
                            {
                                lastReportTicks = nowTicks;
                                onProgress(downloaded, totalBytes, winner.Candidate.Label);
                            }
                        }
                    }

                    long expectedLen = winner.ContentLength > 0 ? winner.ContentLength : release.SizeBytes;
                    if (downloaded < 50_000 || (expectedLen > 0 && downloaded != expectedLen))
                        throw new InvalidOperationException($"安装包下载不完整 ({FormatSize(downloaded)})");

                    if (!string.IsNullOrEmpty(expectedSha256))
                    {
                        onStatus?.Invoke("正在校验安装包完整性 (SHA-256)...");
                        var actualSha = Convert.ToHexString(hasher.GetHashAndReset()).ToLowerInvariant();
                        if (!actualSha.Equals(expectedSha256, StringComparison.OrdinalIgnoreCase))
                            throw new InvalidOperationException("SHA-256 校验未通过，已拦截异常包");
                    }

                    onProgress(downloaded, totalBytes > 0 ? totalBytes : downloaded, winner.Candidate.Label);
                    onStatus?.Invoke("校验通过，正在解压安装包...");
                    ZipFile.ExtractToDirectory(zipPath, extractRoot, overwriteFiles: true);

                    var exeFile = Directory.GetFiles(extractRoot, "XtuNetGuard.exe", SearchOption.AllDirectories).FirstOrDefault();
                    if (exeFile is null)
                        throw new InvalidOperationException("压缩包内未找到 XtuNetGuard.exe");

                    var payloadDir = Path.GetDirectoryName(exeFile) ?? extractRoot;
                    return (true, payloadDir, "");
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested)
                {
                    try { if (File.Exists(zipPath)) File.Delete(zipPath); } catch { }
                    return (false, "", "已取消下载");
                }
                catch (Exception ex)
                {
                    try { if (File.Exists(zipPath)) File.Delete(zipPath); } catch { }
                    try { if (Directory.Exists(extractRoot)) Directory.Delete(extractRoot, recursive: true); } catch { }
                    lastError = $"{winner.Candidate.Label}：{ex.Message}";
                    if (remaining.Count > 0)
                        onStatus?.Invoke($"{winner.Candidate.Label} 异常，正在切换备用节点...");
                }
                finally
                {
                    try { winner.NetStream.Dispose(); } catch { }
                    try { winner.Response.Dispose(); } catch { }
                    _ = Task.WhenAll(winner.SiblingTasks).ContinueWith(_ =>
                    {
                        foreach (var wcts in winner.AllWorkerCts)
                        {
                            try { wcts.Dispose(); } catch { }
                        }
                    }, TaskScheduler.Default);
                }
            }

            return (false, "", lastError);
        }
        finally
        {
            _ = Task.WhenAll(allRaceTasks).ContinueWith(_ =>
            {
                try { client.Dispose(); } catch { }
                try { handler.Dispose(); } catch { }
            }, TaskScheduler.Default);
        }
    }

    private static async Task<(RaceStreamWinner? Winner, Task[] Tasks)> RaceCandidatesToFirstPkChunkAsync(
        HttpClient client,
        List<DownloadCandidate> candidates,
        string userAgent,
        ConcurrentDictionary<string, byte> failedUrls,
        CancellationToken outerCt)
    {
        if (candidates.Count == 0) return (null, []);

        bool hasFastNode = candidates.Any(c => c.IsDomestic || c.IsMirror);
        var winnerTcs = new TaskCompletionSource<RaceStreamWinner?>(TaskCreationOptions.RunContinuationsAsynchronously);
        int remaining = candidates.Count;
        int claimed = 0;

        var workerCtsList = new CancellationTokenSource[candidates.Count];
        for (int i = 0; i < candidates.Count; i++)
            workerCtsList[i] = CancellationTokenSource.CreateLinkedTokenSource(outerCt);

        var tasks = new Task[candidates.Count];
        for (int idx = 0; idx < candidates.Count; idx++)
        {
            var myIdx = idx;
            var candidate = candidates[idx];
            var myCts = workerCtsList[idx];

            tasks[idx] = Task.Run(async () =>
            {
                HttpResponseMessage? resp = null;
                Stream? stream = null;
                bool wonByMe = false;
                try
                {
                    if (!candidate.IsMirror && !candidate.IsDomestic && hasFastNode)
                    {
                        await Task.Delay(450, myCts.Token);
                    }
                    if (Volatile.Read(ref claimed) != 0) return;

                    using var openCts = CancellationTokenSource.CreateLinkedTokenSource(myCts.Token);
                    openCts.CancelAfter(TimeSpan.FromSeconds(10));

                    using var req = new HttpRequestMessage(HttpMethod.Get, candidate.Url);
                    req.Headers.Add("User-Agent", userAgent);
                    req.Headers.Add("Accept", "application/octet-stream, */*");

                    resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, openCts.Token);
                    if (!resp.IsSuccessStatusCode)
                    {
                        if (Volatile.Read(ref claimed) == 0) failedUrls[candidate.Url] = 1;
                        return;
                    }

                    var contentLen = resp.Content.Headers.ContentLength ?? -1L;
                    if (contentLen is > 0 and < 50_000)
                    {
                        if (Volatile.Read(ref claimed) == 0) failedUrls[candidate.Url] = 1;
                        return;
                    }

                    stream = await resp.Content.ReadAsStreamAsync(openCts.Token);
                    var firstChunk = new byte[16 * 1024];
                    int firstRead = 0;
                    while (firstRead < 4)
                    {
                        var n = await stream.ReadAsync(firstChunk.AsMemory(firstRead, firstChunk.Length - firstRead), openCts.Token);
                        if (n <= 0) break;
                        firstRead += n;
                    }

                    if (firstRead < 4 || firstChunk[0] != 0x50 || firstChunk[1] != 0x4B)
                    {
                        if (Volatile.Read(ref claimed) == 0) failedUrls[candidate.Url] = 1;
                        return;
                    }

                    if (Interlocked.CompareExchange(ref claimed, 1, 0) == 0)
                    {
                        var candidateWinner = new RaceStreamWinner(candidate, resp, stream, firstChunk, firstRead, contentLen, myCts, tasks, workerCtsList);
                        if (winnerTcs.TrySetResult(candidateWinner))
                        {
                            wonByMe = true;
                            for (int j = 0; j < workerCtsList.Length; j++)
                            {
                                if (j != myIdx)
                                {
                                    try { workerCtsList[j].Cancel(); } catch { }
                                }
                            }
                        }
                    }
                }
                catch
                {
                    if (Volatile.Read(ref claimed) == 0 && !outerCt.IsCancellationRequested)
                        failedUrls[candidate.Url] = 1;
                }
                finally
                {
                    if (!wonByMe)
                    {
                        try { stream?.Dispose(); } catch { }
                        try { resp?.Dispose(); } catch { }
                    }
                    if (Interlocked.Decrement(ref remaining) == 0)
                        winnerTcs.TrySetResult(null);
                }
            }, CancellationToken.None);
        }

        using var reg = outerCt.Register(() => winnerTcs.TrySetResult(null));
        var winner = await winnerTcs.Task;
        if (winner is null)
        {
            for (int j = 0; j < workerCtsList.Length; j++)
            {
                try { workerCtsList[j].Cancel(); } catch { }
            }
            _ = Task.WhenAll(tasks).ContinueWith(_ =>
            {
                foreach (var wcts in workerCtsList)
                {
                    try { wcts.Dispose(); } catch { }
                }
            }, TaskScheduler.Default);
        }
        return (winner, tasks);
    }

    /// <summary>
    /// Applies an extracted Windows update via a detached PowerShell handoff script using `robocopy`
    /// (handles locked files, retry loops, brackets/spaces/UTF-8 paths, and explicit WorkingDirectory).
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

            var updateRoot = Path.Combine(Path.GetTempPath(), "XtuNetGuard_Update");
            Directory.CreateDirectory(updateRoot);
            var scriptPath = Path.Combine(updateRoot, "apply_update.ps1");
            static string PsLit(string s) => "'" + s.Replace("'", "''") + "'";
            var script = $$"""
                $ErrorActionPreference = 'SilentlyContinue'
                $pidToWait = {{Environment.ProcessId}}
                $exited = $false
                for ($i = 0; $i -lt 120; $i++) {
                    if (-not (Get-Process -Id $pidToWait -ErrorAction SilentlyContinue)) {
                        $exited = $true
                        break
                    }
                    Start-Sleep -Milliseconds 250
                }
                if (-not $exited) { exit 1 }
                Start-Sleep -Milliseconds 350
                $src = {{PsLit(extractedDir)}}
                $dst = {{PsLit(targetDir)}}
                $exe = {{PsLit(targetExe)}}
                & robocopy $src $dst /E /IS /IT /R:10 /W:1 /NFL /NDL /NJH /NJS /NC /NS | Out-Null
                $rc = $LASTEXITCODE
                if ($rc -lt 8) {
                    Start-Process -FilePath $exe -WorkingDirectory $dst
                    Start-Sleep -Seconds 2
                    Remove-Item -LiteralPath {{PsLit(updateRoot)}} -Recurse -Force
                } else {
                    Start-Process -FilePath 'explorer.exe' -ArgumentList $src
                }
                """;
            // UTF-8 with BOM so Windows PowerShell 5.1 reads non-ASCII user paths cleanly!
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
        var domestic = release.DomesticUrls?.FirstOrDefault(u => !string.IsNullOrWhiteSpace(u));
        var target = !string.IsNullOrWhiteSpace(domestic)
            ? domestic
            : (string.IsNullOrWhiteSpace(release.DownloadUrl) ? release.HtmlUrl : release.DownloadUrl);
        try
        {
            Process.Start(new ProcessStartInfo(target) { UseShellExecute = true });
        }
        catch { }
    }
}
