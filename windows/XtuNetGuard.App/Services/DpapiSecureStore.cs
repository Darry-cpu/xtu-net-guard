using System.IO;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace XtuNetGuard.App.Services;

public sealed record CampusCredentials(string StudentId, string Password);

/// <summary>
/// Hardware/OS-backed Windows DPAPI credential storage (DataProtectionScope.CurrentUser).
/// Zero plaintext passwords on disk; recovers cleanly on corruption instead of crashing.
/// </summary>
public sealed class DpapiSecureStore
{
    private static readonly byte[] Entropy = Encoding.UTF8.GetBytes("XTU.NetGuard.DPAPI.v1");
    private readonly string _credsPath;
    private readonly string _cookiesPath;
    private readonly object _lock = new();

    public bool CorruptionRecovered { get; private set; }

    public DpapiSecureStore(string appDataDir)
    {
        Directory.CreateDirectory(appDataDir);
        _credsPath = Path.Combine(appDataDir, "creds.dpapi");
        _cookiesPath = Path.Combine(appDataDir, "self_cookies.dpapi");
    }

    public void SaveCredentials(string studentId, string password)
    {
        var json = JsonSerializer.Serialize(new { u = studentId.Trim(), p = password });
        var cipher = ProtectedData.Protect(Encoding.UTF8.GetBytes(json), Entropy, DataProtectionScope.CurrentUser);
        lock (_lock)
        {
            WriteAtomic(_credsPath, cipher);
            CorruptionRecovered = false;
        }
    }

    public CampusCredentials? LoadCredentials()
    {
        lock (_lock)
        {
            if (!File.Exists(_credsPath)) return null;
            try
            {
                var cipher = File.ReadAllBytes(_credsPath);
                var plain = Encoding.UTF8.GetString(ProtectedData.Unprotect(cipher, Entropy, DataProtectionScope.CurrentUser));
                using var doc = JsonDocument.Parse(plain);
                var u = doc.RootElement.GetProperty("u").GetString() ?? "";
                var p = doc.RootElement.GetProperty("p").GetString() ?? "";
                return string.IsNullOrWhiteSpace(u) || string.IsNullOrEmpty(p) ? null : new CampusCredentials(u, p);
            }
            catch
            {
                CorruptionRecovered = true;
                TryDelete(_credsPath);
                TryDelete(_cookiesPath);
                return null;
            }
        }
    }

    public void SaveSelfCookies(string cookiesJson)
    {
        if (string.IsNullOrWhiteSpace(cookiesJson) || cookiesJson.Length <= 2) return;
        try
        {
            var cipher = ProtectedData.Protect(Encoding.UTF8.GetBytes(cookiesJson), Entropy, DataProtectionScope.CurrentUser);
            lock (_lock) { WriteAtomic(_cookiesPath, cipher); }
        }
        catch { }
    }

    public string? LoadSelfCookies()
    {
        lock (_lock)
        {
            if (!File.Exists(_cookiesPath)) return null;
            try
            {
                var cipher = File.ReadAllBytes(_cookiesPath);
                return Encoding.UTF8.GetString(ProtectedData.Unprotect(cipher, Entropy, DataProtectionScope.CurrentUser));
            }
            catch
            {
                TryDelete(_cookiesPath);
                return null;
            }
        }
    }

    public void ClearSelfCookies()
    {
        lock (_lock) { TryDelete(_cookiesPath); }
    }

    private static void WriteAtomic(string path, byte[] bytes)
    {
        var tmp = path + ".tmp";
        File.WriteAllBytes(tmp, bytes);
        File.Move(tmp, path, overwrite: true);
    }

    private static void TryDelete(string path)
    {
        try { if (File.Exists(path)) File.Delete(path); } catch { }
    }
}
