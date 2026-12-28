namespace XtuNetGuard.Core.Protocol;

public static class PortalAllowList
{
    public static readonly HashSet<string> AllowedHosts = new(StringComparer.OrdinalIgnoreCase)
    {
        "zz.xtu.edu.cn",
        "172.16.0.32"
    };

    public const string DefaultPortalBase = "https://zz.xtu.edu.cn";
    public const string SelfServiceUrl = "https://zz.xtu.edu.cn/self/index";

    public static bool IsAllowedUrl(string? url)
    {
        if (string.IsNullOrWhiteSpace(url)) return false;
        return Uri.TryCreate(url, UriKind.Absolute, out var uri) && AllowedHosts.Contains(uri.Host);
    }

    public static string ExtractPortalBase(string? redirectUrl)
    {
        if (string.IsNullOrWhiteSpace(redirectUrl)) return DefaultPortalBase;
        if (!Uri.TryCreate(redirectUrl, UriKind.Absolute, out var uri)) return DefaultPortalBase;
        if (!AllowedHosts.Contains(uri.Host)) return DefaultPortalBase;
        var scheme = uri.Scheme.Equals("http", StringComparison.OrdinalIgnoreCase) || uri.Scheme.Equals("https", StringComparison.OrdinalIgnoreCase)
            ? uri.Scheme.ToLowerInvariant()
            : "https";
        var portPart = !uri.IsDefaultPort && uri.Port > 0 ? $":{uri.Port}" : "";
        return $"{scheme}://{uri.Host}{portPart}";
    }
}
