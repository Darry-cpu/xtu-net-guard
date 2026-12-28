using System.IO;
using System.Text.Json;

namespace XtuNetGuard.App.Services;

public sealed record MonthlyTrafficSnapshot(
    string MonthKey,
    long MonthRxBytes,
    long MonthTxBytes,
    long RxBytesPerSec,
    long TxBytesPerSec
)
{
    public long MonthTotalBytes => MonthRxBytes + MonthTxBytes;
}

/// <summary>
/// Persistent Monthly Campus Network Traffic Ledger for Windows.
/// Measures physical campus NIC counters (excluding virtual Clash/VPN/TUN adapters),
/// survives disconnects, reconnects, app restarts, and PC reboots cleanly.
/// </summary>
public sealed class MonthlyTrafficStore
{
    private sealed class PersistedLedger
    {
        public string MonthKey { get; set; } = "";
        public long MonthRx { get; set; }
        public long MonthTx { get; set; }
        public long LastRawRx { get; set; } = -1;
        public long LastRawTx { get; set; } = -1;
        public bool LastWasCampus { get; set; }
        public string LastNicName { get; set; } = "";
    }

    private readonly string _path;
    private readonly object _lock = new();
    private PersistedLedger _ledger;
    private long _lastSpeedRx = -1;
    private long _lastSpeedTx = -1;
    private long _lastSpeedTickMs;

    public MonthlyTrafficStore(string appDataDir)
    {
        Directory.CreateDirectory(appDataDir);
        _path = Path.Combine(appDataDir, "monthly_traffic.json");
        _ledger = Load();
    }

    public MonthlyTrafficSnapshot SampleAndAccumulate(bool isCampusOnline, PhysicalNicInfo? nic)
    {
        lock (_lock)
        {
            var currentMonth = DateTime.Now.ToString("yyyy-MM");
            EnsureCurrentMonthLocked(currentMonth, nic);

            long rxRate = 0, txRate = 0;
            if (nic is not null)
            {
                var sameNic = string.IsNullOrEmpty(_ledger.LastNicName) || _ledger.LastNicName == nic.Name;
                if (_ledger.LastRawRx >= 0 && _ledger.LastRawTx >= 0 && sameNic)
                {
                    var dRx = nic.BytesReceived >= _ledger.LastRawRx ? nic.BytesReceived - _ledger.LastRawRx : nic.BytesReceived;
                    var dTx = nic.BytesSent >= _ledger.LastRawTx ? nic.BytesSent - _ledger.LastRawTx : nic.BytesSent;
                    if (isCampusOnline && _ledger.LastWasCampus)
                    {
                        _ledger.MonthRx += dRx;
                        _ledger.MonthTx += dTx;
                    }
                }

                // Smooth independent live speed window
                var nowMs = Environment.TickCount64;
                if (isCampusOnline && _lastSpeedRx >= 0 && _lastSpeedTickMs > 0 && sameNic)
                {
                    var dt = Math.Max(300L, nowMs - _lastSpeedTickMs);
                    if (dt <= 10_000L)
                    {
                        var sRx = Math.Max(0L, nic.BytesReceived - _lastSpeedRx);
                        var sTx = Math.Max(0L, nic.BytesSent - _lastSpeedTx);
                        rxRate = (sRx * 1000L) / dt;
                        txRate = (sTx * 1000L) / dt;
                    }
                }
                _lastSpeedRx = nic.BytesReceived;
                _lastSpeedTx = nic.BytesSent;
                _lastSpeedTickMs = nowMs;

                _ledger.LastRawRx = nic.BytesReceived;
                _ledger.LastRawTx = nic.BytesSent;
                _ledger.LastNicName = nic.Name;
            }

            _ledger.LastWasCampus = isCampusOnline;
            SaveLocked();
            return new MonthlyTrafficSnapshot(currentMonth, _ledger.MonthRx, _ledger.MonthTx, rxRate, txRate);
        }
    }

    public void FlushAndMarkOffline(PhysicalNicInfo? nic)
    {
        lock (_lock)
        {
            var currentMonth = DateTime.Now.ToString("yyyy-MM");
            EnsureCurrentMonthLocked(currentMonth, nic);
            if (_ledger.LastWasCampus && nic is not null && _ledger.LastRawRx >= 0 &&
                (string.IsNullOrEmpty(_ledger.LastNicName) || _ledger.LastNicName == nic.Name))
            {
                var dRx = nic.BytesReceived >= _ledger.LastRawRx ? nic.BytesReceived - _ledger.LastRawRx : nic.BytesReceived;
                var dTx = nic.BytesSent >= _ledger.LastRawTx ? nic.BytesSent - _ledger.LastRawTx : nic.BytesSent;
                _ledger.MonthRx += dRx;
                _ledger.MonthTx += dTx;
                _ledger.LastRawRx = nic.BytesReceived;
                _ledger.LastRawTx = nic.BytesSent;
            }
            _ledger.LastWasCampus = false;
            SaveLocked();
        }
    }

    public MonthlyTrafficSnapshot PeekCurrent()
    {
        lock (_lock)
        {
            var currentMonth = DateTime.Now.ToString("yyyy-MM");
            EnsureCurrentMonthLocked(currentMonth, null);
            return new MonthlyTrafficSnapshot(currentMonth, _ledger.MonthRx, _ledger.MonthTx, 0, 0);
        }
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
            _ledger.LastNicName = nic?.Name ?? "";
            SaveLocked();
        }
    }

    private PersistedLedger Load()
    {
        try
        {
            if (File.Exists(_path))
            {
                var d = JsonSerializer.Deserialize<PersistedLedger>(File.ReadAllText(_path));
                if (d is not null) return d;
            }
        }
        catch { }
        return new PersistedLedger { MonthKey = DateTime.Now.ToString("yyyy-MM") };
    }

    private void SaveLocked()
    {
        try { File.WriteAllText(_path, JsonSerializer.Serialize(_ledger)); } catch { }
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
