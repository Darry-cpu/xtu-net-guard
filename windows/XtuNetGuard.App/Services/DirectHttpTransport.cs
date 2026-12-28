using System.Net;
using System.Net.Http;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using XtuNetGuard.Core.Protocol;
using CoreHttpRequest = XtuNetGuard.Core.Protocol.HttpRequest;
using CoreHttpResponse = XtuNetGuard.Core.Protocol.HttpResponse;

namespace XtuNetGuard.App.Services;

public sealed record PhysicalNicInfo(
    string Name,
    string Ipv4,
    string Mac,
    bool IsWifi,
    bool VpnOrProxyActive,
    long BytesReceived,
    long BytesSent
);

/// <summary>
/// Direct proxy-bypassing HTTP transport for Windows.
/// Explicitly disables system HTTP proxy (UseProxy = false) so Clash/Mihomo/v2rayN/VPN
/// proxies never intercept XTU captive-portal probes or zz.xtu.edu.cn authentication!
/// </summary>
public sealed class DirectHttpTransport : IHttpTransport, IDisposable
{
    private readonly SocketsHttpHandler _handler;
    private readonly HttpClient _client;

    public DirectHttpTransport()
    {
        _handler = new SocketsHttpHandler
        {
            UseProxy = false,
            AllowAutoRedirect = false,
            UseCookies = false,
            PooledConnectionLifetime = TimeSpan.Zero, // Never reuse stale sockets across sleep/reconnect
            ConnectTimeout = TimeSpan.FromSeconds(5),
            AutomaticDecompression = DecompressionMethods.GZip | DecompressionMethods.Deflate
        };
        _client = new HttpClient(_handler, disposeHandler: true)
        {
            Timeout = Timeout.InfiniteTimeSpan
        };
    }

    public CoreHttpResponse Execute(CoreHttpRequest request)
    {
        using var cts = new CancellationTokenSource(TimeSpan.FromMilliseconds(Math.Max(1500, request.TimeoutMs)));
        using var msg = new HttpRequestMessage(new HttpMethod(request.Method), request.Url);

        if (request.Headers is not null)
        {
            foreach (var (k, v) in request.Headers)
            {
                if (k.Equals("Content-Type", StringComparison.OrdinalIgnoreCase)) continue;
                msg.Headers.TryAddWithoutValidation(k, v);
            }
        }
        msg.Headers.ConnectionClose = true;

        if (request.Body is not null)
        {
            var mediaType = "application/json";
            if (!string.IsNullOrWhiteSpace(request.ContentType))
            {
                var semi = request.ContentType.IndexOf(';');
                mediaType = (semi > 0 ? request.ContentType[..semi] : request.ContentType).Trim();
            }
            msg.Content = new StringContent(request.Body, Encoding.UTF8, mediaType);
        }

        using var resp = _client.Send(msg, HttpCompletionOption.ResponseContentRead, cts.Token);
        var rawBytes = resp.Content.ReadAsByteArrayAsync(cts.Token).GetAwaiter().GetResult();
        var contentType = resp.Content.Headers.ContentType?.MediaType ?? "";
        var bodyStr = contentType.StartsWith("image/", StringComparison.OrdinalIgnoreCase)
            ? ""
            : Encoding.UTF8.GetString(rawBytes);

        var headers = new Dictionary<string, List<string>>(StringComparer.OrdinalIgnoreCase);
        foreach (var h in resp.Headers)
            headers[h.Key] = h.Value.ToList();
        foreach (var h in resp.Content.Headers)
        {
            if (headers.TryGetValue(h.Key, out var existing)) existing.AddRange(h.Value);
            else headers[h.Key] = h.Value.ToList();
        }

        return new CoreHttpResponse((int)resp.StatusCode, headers, bodyStr, rawBytes);
    }

    /// <summary>
    /// Finds the active physical campus NIC (Ethernet or Wi-Fi), ignoring virtual VPN/TUN/Clash/VM adapters,
    /// and reports whether a VPN/Clash TUN or system proxy is currently active alongside campus network.
    /// </summary>
    public static PhysicalNicInfo? DetectActivePhysicalNic()
    {
        bool vpnOrProxy = IsSystemProxyEnabled();
        var candidates = new List<(NetworkInterface Nic, string Ip, string Mac, bool IsWifi, int Score)>();

        foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (nic.OperationalStatus != OperationalStatus.Up) continue;
            if (nic.NetworkInterfaceType is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel) continue;

            var desc = $"{nic.Name} {nic.Description}".ToLowerInvariant();
            if (desc.Contains("clash") || desc.Contains("mihomo") || desc.Contains("wintun") ||
                desc.Contains("wireguard") || desc.Contains("tailscale") || desc.Contains("zerotier") ||
                desc.Contains("tap-windows") || desc.Contains("tun") || desc.Contains("vpn") ||
                desc.Contains("sing-box") || desc.Contains("v2ray") || desc.Contains("meta"))
            {
                vpnOrProxy = true;
                continue;
            }
            if (desc.Contains("vmware") || desc.Contains("virtualbox") || desc.Contains("hyper-v") ||
                desc.Contains("wsl") || desc.Contains("bluetooth") || desc.Contains("vethernet"))
            {
                continue;
            }

            var props = nic.GetIPProperties();
            var ipv4 = props.UnicastAddresses
                .Select(u => u.Address)
                .FirstOrDefault(a => a.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(a))
                ?.ToString() ?? "";
            if (string.IsNullOrWhiteSpace(ipv4) || ipv4.StartsWith("169.254.", StringComparison.Ordinal))
                continue;

            var isWifi = nic.NetworkInterfaceType == NetworkInterfaceType.Wireless80211 || desc.Contains("wi-fi") || desc.Contains("wlan") || desc.Contains("wireless");
            var mac = BitConverter.ToString(nic.GetPhysicalAddress().GetAddressBytes()).Replace("-", "").ToLowerInvariant();

            int score = 0;
            if (PortalClient.IsLikelyXtuCampusSubnet(ipv4)) score += 200;
            if (props.GatewayAddresses.Any(g => g.Address.AddressFamily == AddressFamily.InterNetwork)) score += 50;
            if (nic.NetworkInterfaceType == NetworkInterfaceType.Ethernet) score += 20;
            if (isWifi) score += 15;

            candidates.Add((nic, ipv4, mac, isWifi, score));
        }

        if (candidates.Count == 0) return null;
        var best = candidates.OrderByDescending(c => c.Score).First();
        long rx = 0, tx = 0;
        try
        {
            var stats = best.Nic.GetIPv4Statistics();
            rx = Math.Max(0L, stats.BytesReceived);
            tx = Math.Max(0L, stats.BytesSent);
        }
        catch { }

        return new PhysicalNicInfo(best.Nic.Name, best.Ip, best.Mac, best.IsWifi, vpnOrProxy, rx, tx);
    }

    private static bool IsSystemProxyEnabled()
    {
        try
        {
            using var key = Microsoft.Win32.Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Internet Settings");
            if (key?.GetValue("ProxyEnable") is int enabled && enabled != 0)
                return true;
        }
        catch { }
        return false;
    }

    public void Dispose() => _client.Dispose();
}
