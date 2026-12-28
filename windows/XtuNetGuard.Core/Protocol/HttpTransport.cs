using System.Text.Json;

namespace XtuNetGuard.Core.Protocol;

public sealed record HttpRequest(
    string Method,
    string Url,
    Dictionary<string, string>? Headers = null,
    string? Body = null,
    string? ContentType = null,
    int TimeoutMs = 10_000,
    bool FollowRedirects = false
);

public sealed record HttpResponse(
    int StatusCode,
    Dictionary<string, List<string>>? Headers = null,
    string Body = "",
    byte[]? BodyBytes = null
)
{
    public string? FirstHeader(string name)
    {
        if (Headers is null) return null;
        foreach (var (k, vals) in Headers)
        {
            if (k.Equals(name, StringComparison.OrdinalIgnoreCase))
                return vals.FirstOrDefault();
        }
        return null;
    }

    public List<string> AllHeaders(string name)
    {
        var result = new List<string>();
        if (Headers is null) return result;
        foreach (var (k, vals) in Headers)
        {
            if (k.Equals(name, StringComparison.OrdinalIgnoreCase))
                result.AddRange(vals);
        }
        return result;
    }
}

public interface IHttpTransport
{
    HttpResponse Execute(HttpRequest request);
}

/// <summary>
/// RFC 6265 path-aware cookie jar with JSESSIONID root promotion for XTU Ruijie v5
/// and dual-path SESSION cookie support (/ vs /cas-sso/).
/// </summary>
public sealed class PortalCookieJar
{
    private readonly record struct CookieKey(string Host, string Path, string Name);
    private readonly Dictionary<CookieKey, string> _cookies = new();
    private readonly object _lock = new();

    public void StoreFromResponse(string requestUrl, HttpResponse response)
    {
        if (!Uri.TryCreate(requestUrl, UriKind.Absolute, out var uri)) return;
        var defaultHost = uri.Host.ToLowerInvariant();
        var defaultPath = ExtractDefaultPath(uri.AbsolutePath);

        lock (_lock)
        {
            foreach (var raw in response.AllHeaders("Set-Cookie"))
            {
                var parts = raw.Split(';');
                if (parts.Length == 0) continue;
                var nv = parts[0].Trim();
                var eq = nv.IndexOf('=');
                if (eq <= 0) continue;
                var name = nv[..eq].Trim();
                var value = nv[(eq + 1)..].Trim();

                var host = defaultHost;
                var path = defaultPath;
                var expired = false;
                for (int i = 1; i < parts.Length; i++)
                {
                    var attr = parts[i].Trim();
                    if (attr.StartsWith("path=", StringComparison.OrdinalIgnoreCase))
                    {
                        var p = attr[5..].Trim();
                        if (!string.IsNullOrEmpty(p)) path = p;
                    }
                    else if (attr.StartsWith("domain=", StringComparison.OrdinalIgnoreCase))
                    {
                        var d = attr[7..].Trim().TrimStart('.').ToLowerInvariant();
                        if (!string.IsNullOrEmpty(d)) host = d;
                    }
                    else if (attr.Equals("max-age=0", StringComparison.OrdinalIgnoreCase))
                    {
                        expired = true;
                    }
                }

                var key = new CookieKey(host, path, name);
                if (expired || string.IsNullOrEmpty(value))
                    _cookies.Remove(key);
                else
                    _cookies[key] = value;
            }
        }
    }

    public void PromoteJSessionIdToRoot(string host)
    {
        var normHost = host.ToLowerInvariant();
        lock (_lock)
        {
            string? found = null;
            foreach (var (k, v) in _cookies)
            {
                if (k.Host == normHost && k.Name.Equals("JSESSIONID", StringComparison.OrdinalIgnoreCase) && !string.IsNullOrEmpty(v))
                {
                    found = v;
                    break;
                }
            }
            if (found is not null)
                _cookies[new CookieKey(normHost, "/", "JSESSIONID")] = found;
        }
    }

    public string? BuildCookieHeader(string requestUrl)
    {
        if (!Uri.TryCreate(requestUrl, UriKind.Absolute, out var uri)) return null;
        var reqHost = uri.Host.ToLowerInvariant();
        var reqPath = string.IsNullOrEmpty(uri.AbsolutePath) ? "/" : uri.AbsolutePath;

        lock (_lock)
        {
            var matched = _cookies
                .Where(kv => HostMatches(reqHost, kv.Key.Host) && PathMatches(reqPath, kv.Key.Path))
                .OrderByDescending(kv => kv.Key.Path.Length)
                .ThenBy(kv => kv.Key.Name, StringComparer.Ordinal)
                .Select(kv => $"{kv.Key.Name}={kv.Value}")
                .ToList();
            return matched.Count == 0 ? null : string.Join("; ", matched);
        }
    }

    public string ToJsonString()
    {
        lock (_lock)
        {
            var list = _cookies.Select(kv => new { h = kv.Key.Host, p = kv.Key.Path, n = kv.Key.Name, v = kv.Value }).ToList();
            return JsonSerializer.Serialize(list);
        }
    }

    public void RestoreFromJson(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return;
        try
        {
            using var doc = JsonDocument.Parse(json);
            if (doc.RootElement.ValueKind != JsonValueKind.Array) return;
            lock (_lock)
            {
                foreach (var el in doc.RootElement.EnumerateArray())
                {
                    var h = el.GetProperty("h").GetString() ?? "";
                    var p = el.GetProperty("p").GetString() ?? "/";
                    var n = el.GetProperty("n").GetString() ?? "";
                    var v = el.GetProperty("v").GetString() ?? "";
                    if (!string.IsNullOrEmpty(h) && !string.IsNullOrEmpty(n) && !string.IsNullOrEmpty(v))
                        _cookies[new CookieKey(h, p, n)] = v;
                }
            }
        }
        catch { }
    }

    private static string ExtractDefaultPath(string absPath)
    {
        if (string.IsNullOrEmpty(absPath) || !absPath.StartsWith('/')) return "/";
        var idx = absPath.LastIndexOf('/');
        return idx <= 0 ? "/" : absPath[..(idx + 1)];
    }

    private static bool HostMatches(string reqHost, string cookieHost) =>
        reqHost == cookieHost || reqHost.EndsWith("." + cookieHost, StringComparison.Ordinal);

    private static bool PathMatches(string reqPath, string cookiePath)
    {
        if (cookiePath == "/") return true;
        if (reqPath == cookiePath) return true;
        if (cookiePath.EndsWith('/')) return reqPath.StartsWith(cookiePath, StringComparison.Ordinal);
        return reqPath.StartsWith(cookiePath + "/", StringComparison.Ordinal);
    }
}
