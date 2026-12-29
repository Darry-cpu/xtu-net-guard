using System.IO;
using System.Text.Json;

namespace XtuNetGuard.App.Services;

public sealed record MonthlyTrafficSnapshot(
    string MonthKey,
    long MonthRxBytes,
    long MonthTxBytes,
    long RxBytesPerSec,
    long TxBytesPerSec,
    bool IsSystemCalibrated = false,
    string SourceLabel = ""
)
{
    public long MonthTotalBytes => MonthRxBytes + MonthTxBytes;
}

/// <summary>
/// OS-accurate Monthly Campus Network Traffic Ledger for Windows (Schema v2):
/// 1. Primary monthly source: Windows 10/11 native SRUM (`WindowsSrumTrafficReader`), giving exact per-SSID
///    `XTU-STUDENT` / `XTU-FREE` (+ verified campus Ethernet) monthly RX/TX matching Windows Settings -> Data Usage.
/// 2. Live sub-minute delta &amp; speed: strictly accumulates verified campus-online deltas from FRESH 64-bit
///    IPv4+IPv6 physical NIC stats (never mixes phone hotspot / external Wi-Fi bytes into SRUM pending buffer,
///    never trusts stale pre-probe snapshots, never adds full boot counter on jitter/reset).
/// 3. Disk-friendly: throttles &amp; atomically persists JSON writes instead of hammering SSD every 2 seconds.
/// </summary>
public sealed class MonthlyTrafficStore
{
    private const int CurrentSchemaVersion = 2;
    private const long SaveThrottleMs = 30_000L;
    private const long SaveDirtyBytesThreshold = 1024L * 1024L; // 1 MB

    private sealed class PersistedLedger
    {
        public int SchemaVersion { get; set; } = CurrentSchemaVersion;
        public string MonthKey { get; set; } = "";
        public long MonthRx { get; set; }
        public long MonthTx { get; set; }
        public long LastRawRx { get; set; } = -1;
        public long LastRawTx { get; set; } = -1;
        public bool LastWasCampus { get; set; }
        public string LastNicId { get; set; } = "";
        public long LastBootEpochSec { get; set; }
        public List<string> CampusWiredProfiles { get; set; } = new();
    }

    private readonly string _path;
    private readonly object _lock = new();
    private PersistedLedger _ledger;
    private long _lastSavedTickMs;
    private long _unsavedDeltaBytes;

    // Live real-time speed window (strictly physical NIC fresh stats)
    private long _lastSpeedRx = -1;
    private long _lastSpeedTx = -1;
    private long _lastSpeedTickMs;
    private string _lastSpeedNicId = "";

    // Windows OS SRUM calibrated monthly baseline + strictly campus-only pending delta
    private bool _hasSrumBaseline;
    private string _srumMonthKey = "";
    private long _srumRx;
    private long _srumTx;
    private long _srumPendingRx;
    private long _srumPendingTx;
    private string _srumProfileSummary = "";
    private long _lastSrumRefreshTickMs;
    private long _srumBackoffMs = 45_000L;
    private int _srumRefreshInFlight;

    public MonthlyTrafficStore(string appDataDir)
    {
        Directory.CreateDirectory(appDataDir);
        _path = Path.Combine(appDataDir, "monthly_traffic.json");
        _ledger = Load();
    }

    /// <summary>
    /// Records a verified campus wired Ethernet profile name (e.g., dorm wall-port "网络")
    /// so Windows SRUM includes its monthly traffic alongside XTU-STUDENT / XTU-FREE.
    /// </summary>
    public void RegisterCampusNic(PhysicalNicInfo? nic)
    {
        if (nic is null || nic.IsWifi || string.IsNullOrWhiteSpace(nic.ProfileName)) return;
        bool added = false;
        lock (_lock)
        {
            var trimmed = nic.ProfileName.Trim();
            if (!_ledger.CampusWiredProfiles.Contains(trimmed, StringComparer.OrdinalIgnoreCase))
            {
                _ledger.CampusWiredProfiles.Add(trimmed);
                SaveLocked(force: true);
                added = true;
            }
        }
        if (added)
        {
            TriggerSrumRefreshAsync(force: true);
        }
    }

    /// <summary>
    /// Triggers an asynchronous background refresh of Windows OS SRUM monthly campus usage.
    /// Unconditionally throttled (45s on success, 60s backoff on failure) so unavailable SRUM never loops.
    /// </summary>
    public void TriggerSrumRefreshAsync(bool force = false)
    {
        var nowTick = Environment.TickCount64;
        var lastTick = Volatile.Read(ref _lastSrumRefreshTickMs);
        var interval = Volatile.Read(ref _srumBackoffMs);
        if (!force && lastTick > 0 && nowTick - lastTick < interval)
            return;
        if (Interlocked.CompareExchange(ref _srumRefreshInFlight, 1, 0) != 0)
            return;

        _ = Task.Run(() =>
        {
            try
            {
                List<string> wiredSnapshot;
                lock (_lock)
                {
                    wiredSnapshot = new List<string>(_ledger.CampusWiredProfiles);
                }
                var res = WindowsSrumTrafficReader.QueryCurrentMonthCampusUsage(wiredSnapshot);
                var freshNic = DirectHttpTransport.DetectActivePhysicalNic(includeProfileMetadata: false);

                lock (_lock)
                {
                    var currentMonth = DateTime.Now.ToString("yyyy-MM");
                    EnsureCurrentMonthLocked(currentMonth, freshNic);
                    Volatile.Write(ref _lastSrumRefreshTickMs, Environment.TickCount64);

                    // Guard against midnight month rollover mid-query
                    if (res.Ok && res.MonthKey == currentMonth)
                    {
                        Volatile.Write(ref _srumBackoffMs, 45_000L);
                        bool srumAdvanced = !_hasSrumBaseline ||
                                            _srumMonthKey != currentMonth ||
                                            res.MonthRxBytes != _srumRx ||
                                            res.MonthTxBytes != _srumTx;
                        _hasSrumBaseline = true;
                        _srumMonthKey = currentMonth;
                        _srumRx = res.MonthRxBytes;
                        _srumTx = res.MonthTxBytes;
                        _srumProfileSummary = res.MatchedProfilesSummary;

                        // Reset campus-only pending buffer only when SRUM itself actually flushed new bytes
                        if (srumAdvanced)
                        {
                            _srumPendingRx = 0;
                            _srumPendingTx = 0;
                        }

                        _ledger.MonthRx = Math.Max(_ledger.MonthRx, res.MonthRxBytes);
                        _ledger.MonthTx = Math.Max(_ledger.MonthTx, res.MonthTxBytes);
                        SaveLocked(force: true);
                    }
                    else
                    {
                        // Back off 60s when SRUM has no matching profiles or is unavailable
                        Volatile.Write(ref _srumBackoffMs, 60_000L);
                    }
                }
            }
            catch
            {
                Volatile.Write(ref _lastSrumRefreshTickMs, Environment.TickCount64);
                Volatile.Write(ref _srumBackoffMs, 60_000L);
            }
            finally
            {
                Volatile.Write(ref _srumRefreshInFlight, 0);
            }
        });
    }

    /// <summary>
    /// Samples fresh physical NIC counters inside lock for live speed &amp; continuous accounting.
    /// Safe to invoke from background threads; never wipes state during IDLE/WORKING startup.
    /// </summary>
    public MonthlyTrafficSnapshot SampleForState(GuardUiState state)
    {
        var freshNic = DirectHttpTransport.DetectActivePhysicalNic(includeProfileMetadata: false);

        if (state == GuardUiState.ONLINE)
            TriggerSrumRefreshAsync(force: false);

        lock (_lock)
        {
            var currentMonth = DateTime.Now.ToString("yyyy-MM");
            EnsureCurrentMonthLocked(currentMonth, freshNic);

            // During IDLE/WORKING (startup before initial probe completes), NEVER wipe LastWasCampus!
            if (state is GuardUiState.IDLE or GuardUiState.WORKING)
            {
                return BuildSnapshotLocked(currentMonth, isCampusOnline: false, rxRate: 0, txRate: 0);
            }

            bool isCampusOnline = state == GuardUiState.ONLINE;
            bool stateChanged = _ledger.LastWasCampus != isCampusOnline;
            long rxRate = 0, txRate = 0;

            if (freshNic is not null)
            {
                var nicKey = !string.IsNullOrWhiteSpace(freshNic.AdapterId) ? freshNic.AdapterId : freshNic.Name;
                var sameNic = string.IsNullOrEmpty(_ledger.LastNicId) || _ledger.LastNicId == nicKey;
                var bootEpoch = CurrentBootEpochSec();
                var sameBoot = _ledger.LastBootEpochSec > 0 && Math.Abs(bootEpoch - _ledger.LastBootEpochSec) <= 15;

                if (_ledger.LastRawRx >= 0 && _ledger.LastRawTx >= 0 && sameNic && sameBoot)
                {
                    var dRx = freshNic.BytesReceived >= _ledger.LastRawRx ? freshNic.BytesReceived - _ledger.LastRawRx : 0L;
                    var dTx = freshNic.BytesSent >= _ledger.LastRawTx ? freshNic.BytesSent - _ledger.LastRawTx : 0L;
                    if (isCampusOnline && _ledger.LastWasCampus)
                    {
                        _ledger.MonthRx += dRx;
                        _ledger.MonthTx += dTx;
                        // Accumulate strictly campus-verified bytes into SRUM pending buffer (never hotspot/home Wi-Fi!)
                        if (_hasSrumBaseline && _srumMonthKey == currentMonth)
                        {
                            _srumPendingRx += dRx;
                            _srumPendingTx += dTx;
                        }
                        _unsavedDeltaBytes += dRx + dTx;
                    }
                }

                // Live real-time speed strictly from physical NIC fresh stats
                var nowMs = Environment.TickCount64;
                if (isCampusOnline && _lastSpeedRx >= 0 && _lastSpeedTickMs > 0 && _lastSpeedNicId == nicKey)
                {
                    var dt = nowMs - _lastSpeedTickMs;
                    if (dt is >= 300L and <= 10_000L)
                    {
                        var sRx = freshNic.BytesReceived >= _lastSpeedRx ? freshNic.BytesReceived - _lastSpeedRx : 0L;
                        var sTx = freshNic.BytesSent >= _lastSpeedTx ? freshNic.BytesSent - _lastSpeedTx : 0L;
                        rxRate = (sRx * 1000L) / dt;
                        txRate = (sTx * 1000L) / dt;
                    }
                }
                _lastSpeedRx = freshNic.BytesReceived;
                _lastSpeedTx = freshNic.BytesSent;
                _lastSpeedTickMs = nowMs;
                _lastSpeedNicId = nicKey;

                _ledger.LastRawRx = freshNic.BytesReceived;
                _ledger.LastRawTx = freshNic.BytesSent;
                _ledger.LastNicId = nicKey;
                _ledger.LastBootEpochSec = bootEpoch;
            }

            _ledger.LastWasCampus = isCampusOnline;
            SaveLocked(force: stateChanged);
            return BuildSnapshotLocked(currentMonth, isCampusOnline, rxRate, txRate);
        }
    }

    public void FlushAndMarkOffline()
    {
        var freshNic = DirectHttpTransport.DetectActivePhysicalNic(includeProfileMetadata: false);
        lock (_lock)
        {
            var currentMonth = DateTime.Now.ToString("yyyy-MM");
            EnsureCurrentMonthLocked(currentMonth, freshNic);
            if (_ledger.LastWasCampus && freshNic is not null && _ledger.LastRawRx >= 0)
            {
                var nicKey = !string.IsNullOrWhiteSpace(freshNic.AdapterId) ? freshNic.AdapterId : freshNic.Name;
                var sameNic = string.IsNullOrEmpty(_ledger.LastNicId) || _ledger.LastNicId == nicKey;
                var sameBoot = _ledger.LastBootEpochSec > 0 && Math.Abs(CurrentBootEpochSec() - _ledger.LastBootEpochSec) <= 15;
                if (sameNic && sameBoot)
                {
                    var dRx = freshNic.BytesReceived >= _ledger.LastRawRx ? freshNic.BytesReceived - _ledger.LastRawRx : 0L;
                    var dTx = freshNic.BytesSent >= _ledger.LastRawTx ? freshNic.BytesSent - _ledger.LastRawTx : 0L;
                    _ledger.MonthRx += dRx;
                    _ledger.MonthTx += dTx;
                    if (_hasSrumBaseline && _srumMonthKey == currentMonth)
                    {
                        _srumPendingRx += dRx;
                        _srumPendingTx += dTx;
                    }
                }
                _ledger.LastRawRx = freshNic.BytesReceived;
                _ledger.LastRawTx = freshNic.BytesSent;
                _ledger.LastNicId = nicKey;
                _ledger.LastBootEpochSec = CurrentBootEpochSec();
            }
            _ledger.LastWasCampus = false;
            _lastSpeedRx = -1;
            _lastSpeedTx = -1;
            _lastSpeedTickMs = 0;
            SaveLocked(force: true);
        }
    }

    public MonthlyTrafficSnapshot PeekCurrent()
    {
        lock (_lock)
        {
            var currentMonth = DateTime.Now.ToString("yyyy-MM");
            EnsureCurrentMonthLocked(currentMonth, null);
            return BuildSnapshotLocked(currentMonth, isCampusOnline: false, rxRate: 0, txRate: 0);
        }
    }

    private MonthlyTrafficSnapshot BuildSnapshotLocked(
        string currentMonth, bool isCampusOnline, long rxRate, long txRate)
    {
        if (_hasSrumBaseline && _srumMonthKey == currentMonth)
        {
            var label = string.IsNullOrWhiteSpace(_srumProfileSummary)
                ? "Windows 系统精准统计"
                : $"Windows 系统精准统计 ({_srumProfileSummary})";
            return new MonthlyTrafficSnapshot(
                currentMonth,
                _srumRx + _srumPendingRx,
                _srumTx + _srumPendingTx,
                rxRate,
                txRate,
                IsSystemCalibrated: true,
                SourceLabel: label);
        }

        return new MonthlyTrafficSnapshot(
            currentMonth,
            _ledger.MonthRx,
            _ledger.MonthTx,
            rxRate,
            txRate,
            IsSystemCalibrated: false,
            SourceLabel: isCampusOnline ? "本机物理网卡实时统计" : "断网重连自动续计");
    }

    private void EnsureCurrentMonthLocked(string currentMonth, PhysicalNicInfo? nic)
    {
        if (_ledger.MonthKey != currentMonth)
        {
            _ledger.MonthKey = currentMonth;
            _ledger.MonthRx = 0;
            _ledger.MonthTx = 0;
            _ledger.LastRawRx = nic?.BytesReceived ?? -1;
            _ledger.LastRawTx = nic?.BytesSent ?? -1;
            _ledger.LastNicId = nic?.AdapterId ?? "";
            _ledger.LastBootEpochSec = CurrentBootEpochSec();
            _hasSrumBaseline = false;
            _srumMonthKey = "";
            _srumRx = 0;
            _srumTx = 0;
            _srumPendingRx = 0;
            _srumPendingTx = 0;
            _lastSpeedRx = -1;
            _lastSpeedTx = -1;
            _lastSpeedTickMs = 0;
            SaveLocked(force: true);
        }
    }

    private static long CurrentBootEpochSec() =>
        DateTimeOffset.UtcNow.ToUnixTimeSeconds() - (Environment.TickCount64 / 1000L);

    private PersistedLedger Load()
    {
        try
        {
            if (File.Exists(_path))
            {
                var d = JsonSerializer.Deserialize<PersistedLedger>(File.ReadAllText(_path));
                if (d is not null && d.SchemaVersion >= CurrentSchemaVersion)
                    return d;
            }
        }
        catch { }
        return new PersistedLedger
        {
            SchemaVersion = CurrentSchemaVersion,
            MonthKey = DateTime.Now.ToString("yyyy-MM"),
            LastBootEpochSec = CurrentBootEpochSec()
        };
    }

    private void SaveLocked(bool force)
    {
        var now = Environment.TickCount64;
        if (!force &&
            _unsavedDeltaBytes < SaveDirtyBytesThreshold &&
            _lastSavedTickMs > 0 &&
            now - _lastSavedTickMs < SaveThrottleMs)
        {
            return;
        }
        try
        {
            var tmp = _path + ".tmp";
            File.WriteAllText(tmp, JsonSerializer.Serialize(_ledger));
            File.Move(tmp, _path, overwrite: true);
            _lastSavedTickMs = now;
            _unsavedDeltaBytes = 0;
        }
        catch { }
    }

    public static string FormatBytes(long bytes)
    {
        if (bytes >= 1024L * 1024 * 1024) return $"{bytes / (1024.0 * 1024 * 1024):F2} GB";
        if (bytes >= 1024L * 1024) return $"{bytes / (1024.0 * 1024):F1} MB";
        if (bytes >= 1024L) return $"{bytes / 1024.0:F0} KB";
        return $"{Math.Max(0L, bytes)} B";
    }

    public static string FormatSpeed(long bps)
    {
        if (bps >= 1024L * 1024) return $"{bps / (1024.0 * 1024):F1} MB/s";
        if (bps >= 1024L) return $"{bps / 1024.0:F0} KB/s";
        return $"{Math.Max(0L, bps)} B/s";
    }

    public static string FormatMonthLabel(string monthKey)
    {
        var p = monthKey.Split('-');
        return p.Length == 2 && int.TryParse(p[1], out var m) ? $"{p[0]}年{m}月" : monthKey;
    }
}
