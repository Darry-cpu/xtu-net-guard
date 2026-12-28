using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using XtuNetGuard.Core.Models;

namespace XtuNetGuard.Core.Util;

public static class MacNormalizer
{
    private static readonly Regex HexOnly = new("[^0-9a-fA-F]", RegexOptions.Compiled);

    public static string Normalize(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return "";
        var clean = HexOnly.Replace(raw, "").ToLowerInvariant();
        return clean.Length == 12 ? clean : "";
    }

    public static string FormatColon(string? raw)
    {
        var norm = Normalize(raw);
        if (norm.Length != 12) return raw ?? "";
        var upper = norm.ToUpperInvariant();
        return string.Join(":", Enumerable.Range(0, 6).Select(i => upper.Substring(i * 2, 2)));
    }
}

public static class Desensitizer
{
    private static readonly Regex Ipv4Regex = new(@"\b(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})\b", RegexOptions.Compiled);
    private static readonly Regex MacRegex = new(@"\b([0-9a-fA-F]{2}[:-]){5}[0-9a-fA-F]{2}\b", RegexOptions.Compiled);

    public static string MaskStudentId(string? id)
    {
        var s = (id ?? "").Trim();
        if (s.Length <= 4) return s.Length == 0 ? "未配置" : "****";
        return $"{s[..2]}{new string('*', s.Length - 4)}{s[^2..]}";
    }

    public static string MaskText(string raw, string? secretUserId = null, string? secretPassword = null)
    {
        var result = raw ?? "";
        if (!string.IsNullOrEmpty(secretPassword))
            result = result.Replace(secretPassword, "[REDACTED_PWD]", StringComparison.Ordinal);
        if (!string.IsNullOrWhiteSpace(secretUserId))
            result = result.Replace(secretUserId.Trim(), MaskStudentId(secretUserId), StringComparison.Ordinal);

        result = Ipv4Regex.Replace(result, m =>
        {
            var a = m.Groups[1].Value;
            var b = m.Groups[2].Value;
            var d = m.Groups[4].Value;
            return $"{a}.{b}.*.*.{d}";
        });

        result = MacRegex.Replace(result, m =>
        {
            var v = m.Value;
            return v.Length >= 8 ? $"{v[..5]}:**:**:{v[^2..]}" : "**:**:**";
        });

        return result;
    }
}

public sealed record SyncPayload(
    HandoverMode Mode,
    HashSet<string> ProtectedMacs,
    List<PreemptibleRule> PreemptibleRules
);

/// <summary>
/// Cross-platform zero-server configuration sync codec (100% compatible with Android ConfigSyncCodec).
/// Format: XTUNG1:&lt;base64url-json&gt; — contains mode + protected/preemptible MACs, NEVER passwords.
/// </summary>
public static class ConfigSyncCodec
{
    private const string Prefix = "XTUNG1:";

    public static string Encode(SyncPayload payload)
    {
        var obj = new
        {
            v = 1,
            mode = payload.Mode.ToString(),
            protectedMacs = payload.ProtectedMacs.Select(MacNormalizer.Normalize).Where(x => x.Length == 12).Distinct().Order().ToArray(),
            preemptible = payload.PreemptibleRules.Select(r => new
            {
                mac = MacNormalizer.Normalize(r.Mac),
                priority = r.Priority,
                alias = r.Alias
            }).Where(x => x.mac.Length == 12).ToArray()
        };
        var json = JsonSerializer.Serialize(obj);
        var b64 = Convert.ToBase64String(Encoding.UTF8.GetBytes(json))
            .TrimEnd('=')
            .Replace('+', '-')
            .Replace('/', '_');
        return Prefix + b64;
    }

    public static SyncPayload? Decode(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return null;
        var idx = raw.IndexOf(Prefix, StringComparison.Ordinal);
        if (idx < 0) return null;
        var token = raw[(idx + Prefix.Length)..].Trim().Split([' ', '\r', '\n', '\t'], StringSplitOptions.RemoveEmptyEntries).FirstOrDefault();
        if (string.IsNullOrWhiteSpace(token)) return null;
        try
        {
            var padded = token.Replace('-', '+').Replace('_', '/');
            var rem = padded.Length % 4;
            if (rem != 0) padded += new string('=', 4 - rem);
            var json = Encoding.UTF8.GetString(Convert.FromBase64String(padded));
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            var modeStr = root.TryGetProperty("mode", out var mProp) ? mProp.GetString() : null;
            var mode = Enum.TryParse<HandoverMode>(modeStr, out var parsedMode) ? parsedMode : HandoverMode.STRICT;

            var prot = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            if (root.TryGetProperty("protectedMacs", out var pArr) && pArr.ValueKind == JsonValueKind.Array)
            {
                foreach (var el in pArr.EnumerateArray())
                {
                    var norm = MacNormalizer.Normalize(el.GetString());
                    if (norm.Length == 12) prot.Add(norm);
                }
            }

            var pre = new List<PreemptibleRule>();
            if (root.TryGetProperty("preemptible", out var rArr) && rArr.ValueKind == JsonValueKind.Array)
            {
                foreach (var el in rArr.EnumerateArray())
                {
                    var mac = el.TryGetProperty("mac", out var mp) ? MacNormalizer.Normalize(mp.GetString()) : "";
                    if (mac.Length != 12) continue;
                    var prio = el.TryGetProperty("priority", out var pp) && pp.TryGetInt32(out var pv) ? pv : 50;
                    var alias = el.TryGetProperty("alias", out var ap) ? (ap.GetString() ?? "") : "";
                    pre.Add(new PreemptibleRule(mac, prio, alias));
                }
            }

            return new SyncPayload(mode, prot, pre);
        }
        catch
        {
            return null;
        }
    }
}
