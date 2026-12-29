using System.IO;
using System.Text;
using System.Text.Json;
using Microsoft.Win32;
using XtuNetGuard.Core.Models;
using XtuNetGuard.Core.Util;

namespace XtuNetGuard.App.Services;

public sealed class AppSettingsModel
{
    public HandoverMode HandoverMode { get; set; } = HandoverMode.STRICT;
    public bool AutoProtectThisPc { get; set; } = true;
    public bool HeartbeatEnabled { get; set; } = true;
    public bool AutoReconnectOnWake { get; set; } = true;
    public bool ProtectLongestOnline { get; set; } = true;
    public bool MinimizeToTrayOnClose { get; set; } = true;
    public bool OnboardingCompleted { get; set; } = false;
    public long LastUpdateCheckEpochMs { get; set; } = 0;
    public string IgnoredUpdateTag { get; set; } = "";
    public string ThemeMode { get; set; } = "Auto"; // Auto | Light | Dark
    public string ServiceOverride { get; set; } = "";
    public string LastSessionId { get; set; } = "";
    public string LastStatusTitle { get; set; } = "待检测";
    public string LastStatusDetail { get; set; } = "连上湘大校园网后可一键连网";
    public HashSet<string> ProtectedMacs { get; set; } = new(StringComparer.OrdinalIgnoreCase);
    public HashSet<string> ProtectedSessionKeys { get; set; } = new(StringComparer.Ordinal);
    public HashSet<string> ProtectedIps { get; set; } = new(StringComparer.Ordinal);
    public List<PreemptibleRule> PreemptibleRules { get; set; } = new();
    public long? LastSelfKickEpochSec { get; set; }
    public int RecentKickConflictCount { get; set; }
    public long? CooldownUntilEpochSec { get; set; }
    public List<string> MaskedLogs { get; set; } = new();
}

public sealed class SettingsStore
{
    private const string RunRegPath = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string RunValueName = "XtuNetGuard";

    private readonly string _path;
    private readonly object _lock = new();
    private AppSettingsModel _data;

    public SettingsStore(string appDataDir)
    {
        Directory.CreateDirectory(appDataDir);
        _path = Path.Combine(appDataDir, "settings.json");
        _data = Load();
    }

    /// <summary>
    /// Returns an isolated snapshot clone so concurrent background updates never race with
    /// UI or handover-engine iteration over mutable sets/lists.
    /// </summary>
    public AppSettingsModel Current
    {
        get
        {
            lock (_lock)
            {
                return new AppSettingsModel
                {
                    HandoverMode = _data.HandoverMode,
                    AutoProtectThisPc = _data.AutoProtectThisPc,
                    HeartbeatEnabled = _data.HeartbeatEnabled,
                    AutoReconnectOnWake = _data.AutoReconnectOnWake,
                    ProtectLongestOnline = _data.ProtectLongestOnline,
                    MinimizeToTrayOnClose = _data.MinimizeToTrayOnClose,
                    OnboardingCompleted = _data.OnboardingCompleted,
                    LastUpdateCheckEpochMs = _data.LastUpdateCheckEpochMs,
                    IgnoredUpdateTag = _data.IgnoredUpdateTag,
                    ThemeMode = _data.ThemeMode,
                    ServiceOverride = _data.ServiceOverride,
                    LastSessionId = _data.LastSessionId,
                    LastStatusTitle = _data.LastStatusTitle,
                    LastStatusDetail = _data.LastStatusDetail,
                    ProtectedMacs = new HashSet<string>(_data.ProtectedMacs, StringComparer.OrdinalIgnoreCase),
                    ProtectedSessionKeys = new HashSet<string>(_data.ProtectedSessionKeys, StringComparer.Ordinal),
                    ProtectedIps = new HashSet<string>(_data.ProtectedIps, StringComparer.Ordinal),
                    PreemptibleRules = new List<PreemptibleRule>(_data.PreemptibleRules),
                    LastSelfKickEpochSec = _data.LastSelfKickEpochSec,
                    RecentKickConflictCount = _data.RecentKickConflictCount,
                    CooldownUntilEpochSec = _data.CooldownUntilEpochSec,
                    MaskedLogs = new List<string>(_data.MaskedLogs)
                };
            }
        }
    }

    public void Update(Action<AppSettingsModel> mutator)
    {
        lock (_lock)
        {
            mutator(_data);
            SaveLocked();
        }
    }

    public HandoverState GetHandoverState()
    {
        lock (_lock)
            return new HandoverState(_data.LastSelfKickEpochSec, _data.RecentKickConflictCount, _data.CooldownUntilEpochSec);
    }

    public void SaveHandoverState(HandoverState st)
    {
        Update(d =>
        {
            d.LastSelfKickEpochSec = st.LastSelfKickEpochSec;
            d.RecentKickConflictCount = st.RecentKickConflictCount;
            d.CooldownUntilEpochSec = st.CooldownUntilEpochSec;
        });
    }

    public void AppendMaskedLog(string message, string? secretUser = null, string? secretPwd = null)
    {
        var masked = Desensitizer.MaskText(message, secretUser, secretPwd);
        var entry = $"[{DateTime.Now:HH:mm:ss}] {masked}";
        Update(d =>
        {
            d.MaskedLogs.Add(entry);
            if (d.MaskedLogs.Count > 100)
                d.MaskedLogs = d.MaskedLogs.TakeLast(100).ToList();
        });
    }

    public string BuildDiagnosticBundle(string? studentId)
    {
        lock (_lock)
        {
            var sb = new StringBuilder();
            sb.AppendLine("=== XTU Net Guard Windows Diagnostic Bundle (Desensitized) ===");
            sb.AppendLine($"OS: {Environment.OSVersion}");
            sb.AppendLine($"User: {Desensitizer.MaskStudentId(studentId)}");
            sb.AppendLine($"Mode: {_data.HandoverMode}, AutoProtectThisPc: {_data.AutoProtectThisPc}, Heartbeat: {_data.HeartbeatEnabled}");
            sb.AppendLine($"ProtectedIps: {_data.ProtectedIps.Count}, ProtectedMacs: {_data.ProtectedMacs.Count}");
            sb.AppendLine($"LastStatus: {_data.LastStatusTitle} | {_data.LastStatusDetail}");
            sb.AppendLine("--- Recent Logs ---");
            foreach (var l in _data.MaskedLogs) sb.AppendLine(l);
            return Desensitizer.MaskText(sb.ToString(), studentId);
        }
    }

    public static bool IsAutoStartEnabled()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunRegPath, false);
            return !string.IsNullOrWhiteSpace(key?.GetValue(RunValueName) as string);
        }
        catch { return false; }
    }

    public static bool SetAutoStartEnabled(bool enable)
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunRegPath, true)
                            ?? Registry.CurrentUser.CreateSubKey(RunRegPath);
            if (enable)
            {
                var exePath = Environment.ProcessPath;
                if (string.IsNullOrWhiteSpace(exePath)) return false;
                key.SetValue(RunValueName, $"\"{exePath}\" --minimized");
            }
            else
            {
                key.DeleteValue(RunValueName, false);
            }
            return true;
        }
        catch { return false; }
    }

    private AppSettingsModel Load()
    {
        try
        {
            if (File.Exists(_path))
            {
                var loaded = JsonSerializer.Deserialize<AppSettingsModel>(File.ReadAllText(_path));
                if (loaded is not null) return loaded;
            }
        }
        catch { }
        return new AppSettingsModel();
    }

    private void SaveLocked()
    {
        try
        {
            var json = JsonSerializer.Serialize(_data, new JsonSerializerOptions { WriteIndented = true });
            var tmp = _path + ".tmp";
            File.WriteAllText(tmp, json);
            File.Move(tmp, _path, overwrite: true);
        }
        catch { }
    }
}
