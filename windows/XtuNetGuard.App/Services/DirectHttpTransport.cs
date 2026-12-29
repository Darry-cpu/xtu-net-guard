using System.Collections;
using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Text;
using XtuNetGuard.Core.Protocol;
using CoreHttpRequest = XtuNetGuard.Core.Protocol.HttpRequest;
using CoreHttpResponse = XtuNetGuard.Core.Protocol.HttpResponse;

namespace XtuNetGuard.App.Services;

public sealed record PhysicalNicInfo(
    string Name,
    int InterfaceIndex,
    string AdapterId,
    string Ipv4,
    int PrefixLength,
    string GatewayIpv4,
    IReadOnlyList<string> DnsServers,
    string DnsSuffix,
    string Mac,
    bool IsWifi,
    string ProfileName,
    bool IsMetered,
    bool VpnOrProxyActive,
    long BytesReceived,
    long BytesSent
)
{
    public CampusNetworkContext ToCampusContext() => new(
        LocalIpv4: Ipv4,
        IsMetered: IsMetered,
        IsWifi: IsWifi,
        ProfileName: ProfileName,
        GatewayIpv4: GatewayIpv4,
        DnsServers: DnsServers,
        PrefixLength: PrefixLength,
        DnsSuffix: DnsSuffix
    );
}

/// <summary>
/// Reads active Windows Network Profile names (Wi-Fi SSID / Ethernet profile name) and metered cost
/// directly from Windows Network List Manager COM API — zero Admin elevation and zero Location permission!
/// </summary>
internal static class WindowsNetworkProfileReader
{
    [ComImport, Guid("DCB00C01-570F-4A9B-8D69-199FDBA5723B")]
    private class NetworkListManagerClass { }

    [ComImport, Guid("DCB00000-570F-4A9B-8D69-199FDBA5723B"), InterfaceType(ComInterfaceType.InterfaceIsDual)]
    private interface INetworkListManager
    {
        [return: MarshalAs(UnmanagedType.Interface)]
        IEnumerable GetNetworks(int flags);
        [return: MarshalAs(UnmanagedType.Interface)]
        object GetNetwork(Guid gdNetworkId);
        [return: MarshalAs(UnmanagedType.Interface)]
        IEnumerable GetNetworkConnections();
    }

    [ComImport, Guid("DCB00005-570F-4A9B-8D69-199FDBA5723B"), InterfaceType(ComInterfaceType.InterfaceIsDual)]
    private interface INetworkConnection
    {
        [return: MarshalAs(UnmanagedType.Interface)]
        INetwork GetNetwork();
        bool IsConnectedToInternet { get; }
        bool IsConnected { get; }
        int GetConnectivity();
        Guid GetConnectionId();
        Guid GetAdapterId();
        int GetDomainType();
    }

    [ComImport, Guid("DCB00002-570F-4A9B-8D69-199FDBA5723B"), InterfaceType(ComInterfaceType.InterfaceIsDual)]
    private interface INetwork
    {
        [return: MarshalAs(UnmanagedType.BStr)]
        string GetName();
    }

    [ComImport, Guid("DCB0000A-570F-4A9B-8D69-199FDBA5723B"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface INetworkConnectionCost
    {
        void GetCost(out uint pCost);
    }

    private static readonly object CacheLock = new();
    private static Dictionary<Guid, (string ProfileName, bool IsMetered)>? _cached;
    private static long _cachedAtTicks;
    private const long CacheTtlMs = 5_000L;

    public static void InvalidateCache()
    {
        lock (CacheLock) { _cached = null; _cachedAtTicks = 0; }
    }

    public static Dictionary<Guid, (string ProfileName, bool IsMetered)> ReadAll()
    {
        var now = Environment.TickCount64;
        lock (CacheLock)
        {
            if (_cached is not null && now - _cachedAtTicks < CacheTtlMs)
                return _cached;
        }

        var result = new Dictionary<Guid, (string, bool)>();
        bool readSucceeded = false;
        INetworkListManager? nlm = null;
        IEnumerable? conns = null;
        try
        {
            nlm = (INetworkListManager)new NetworkListManagerClass();
            conns = nlm.GetNetworkConnections();
            foreach (var raw in conns)
            {
                INetworkConnection? conn = raw as INetworkConnection;
                INetwork? net = null;
                try
                {
                    if (conn is null) continue;
                    var adapterId = conn.GetAdapterId();
                    net = conn.GetNetwork();
                    var name = (net?.GetName() ?? "").Trim();
                    bool metered = false;
                    try
                    {
                        if (conn is INetworkConnectionCost costObj)
                        {
                            costObj.GetCost(out uint cost);
                            // NLM_CONNECTION_COST_FIXED (0x2) | NLM_CONNECTION_COST_VARIABLE (0x4)
                            metered = (cost & 0x6u) != 0;
                        }
                    }
                    catch { }
                    // Prefer non-empty profile names instead of letting an inactive/unnamed connection overwrite a real SSID
                    if (!result.TryGetValue(adapterId, out var existing) ||
                        (!string.IsNullOrEmpty(name) && string.IsNullOrEmpty(existing.Item1)) ||
                        (conn.IsConnected && !string.IsNullOrEmpty(name)))
                    {
                        result[adapterId] = (name, metered);
                    }
                }
                catch { }
                finally
                {
                    if (net is not null && Marshal.IsComObject(net)) try { Marshal.ReleaseComObject(net); } catch { }
                    if (conn is not null && Marshal.IsComObject(conn)) try { Marshal.ReleaseComObject(conn); } catch { }
                }
            }
            readSucceeded = true;
        }
        catch { }
        finally
        {
            if (conns is not null && Marshal.IsComObject(conns)) try { Marshal.ReleaseComObject(conns); } catch { }
            if (nlm is not null && Marshal.IsComObject(nlm)) try { Marshal.ReleaseComObject(nlm); } catch { }
        }

        if (readSucceeded)
        {
            lock (CacheLock)
            {
                _cached = result;
                _cachedAtTicks = Environment.TickCount64;
            }
        }
        return result;
    }
}

/// <summary>
/// Direct physical-NIC-bound HTTP transport for Windows.
/// Bypasses BOTH Windows system HTTP proxies (UseProxy = false) AND Layer-3 TUN adapters / Fake-IP DNS
/// by resolving DNS directly over UDP bound with IP_UNICAST_IF to the physical NIC and binding every
/// TCP socket with IP_UNICAST_IF + local physical IPv4 address.
/// </summary>
public sealed class DirectHttpTransport : IHttpTransport, IDisposable
{
    private const int IpUnicastIfOption = 31; // WinSock IP_UNICAST_IF (IPPROTO_IP)
    private static readonly IPAddress KnownXtuPortalIpv4 = IPAddress.Parse("202.197.229.40");

    private static readonly string[] VpnTunKeywords =
    [
        "clash", "mihomo", "wintun", "wireguard", "tailscale", "zerotier",
        "tap-windows", "vpn", "sing-box", "v2ray", "nekoray",
        "flclash", "nexgen", "hiddify", "shadowsocks", "surge", "sangfor",
        "easyconnect", "anyconnect", "openvpn", "mullvad", "warp"
    ];

    private static readonly System.Text.RegularExpressions.Regex VpnWordBoundaryRegex =
        new(@"\b(?:tun|meta|tap)\d*\b", System.Text.RegularExpressions.RegexOptions.IgnoreCase | System.Text.RegularExpressions.RegexOptions.Compiled);

    private static readonly string[] VirtualVmKeywords =
    [
        "vmware", "virtualbox", "hyper-v", "wsl", "bluetooth", "vethernet",
        "npcap", "loopback", "virtual", "km-test", "teredo", "isatap"
    ];

    private readonly bool _bindToPhysicalNic;
    private readonly SocketsHttpHandler _handler;
    private readonly HttpClient _client;

    public DirectHttpTransport(bool bindToPhysicalNic = true)
    {
        _bindToPhysicalNic = bindToPhysicalNic;
        _handler = new SocketsHttpHandler
        {
            UseProxy = !bindToPhysicalNic,
            AllowAutoRedirect = false,
            UseCookies = false,
            PooledConnectionLifetime = TimeSpan.Zero, // Never reuse stale sockets across sleep/reconnect/TUN toggles
            ConnectTimeout = TimeSpan.FromSeconds(5),
            AutomaticDecompression = DecompressionMethods.GZip | DecompressionMethods.Deflate
        };
        if (bindToPhysicalNic)
        {
            _handler.ConnectCallback = ConnectOverPhysicalNicAsync;
        }
        _client = new HttpClient(_handler, disposeHandler: true)
        {
            Timeout = Timeout.InfiniteTimeSpan
        };
    }

    private static async ValueTask<Stream> ConnectOverPhysicalNicAsync(
        SocketsHttpConnectionContext context,
        CancellationToken cancellationToken)
    {
        var host = context.DnsEndPoint.Host;
        var port = context.DnsEndPoint.Port;
        var nic = DetectActivePhysicalNic();

        if (nic is null || nic.InterfaceIndex <= 0 || !IPAddress.TryParse(nic.Ipv4, out var localIp))
        {
            var fallback = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp) { NoDelay = true };
            try
            {
                await fallback.ConnectAsync(host, port, cancellationToken).ConfigureAwait(false);
                return new NetworkStream(fallback, ownsSocket: true);
            }
            catch
            {
                fallback.Dispose();
                throw;
            }
        }

        var targetIp = await ResolveIpv4DirectAsync(host, nic, localIp, cancellationToken).ConfigureAwait(false)
            ?? throw new SocketException((int)SocketError.HostNotFound);

        var socket = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp) { NoDelay = true };
        try
        {
            // Windows IP_UNICAST_IF expects the interface index in network byte order (big-endian)
            socket.SetSocketOption(SocketOptionLevel.IP, (SocketOptionName)IpUnicastIfOption, IPAddress.HostToNetworkOrder(nic.InterfaceIndex));
            socket.Bind(new IPEndPoint(localIp, 0));
            await socket.ConnectAsync(new IPEndPoint(targetIp, port), cancellationToken).ConfigureAwait(false);
            return new NetworkStream(socket, ownsSocket: true);
        }
        catch
        {
            socket.Dispose();
            throw;
        }
    }

    /// <summary>
    /// Resolves host -> IPv4 via RFC 1035 UDP DNS A-record query bound strictly to the physical NIC
    /// (IP_UNICAST_IF + Bind(localIp)), completely bypassing TUN Fake-IP DNS (198.18.0.0/15).
    /// </summary>
    private static async Task<IPAddress?> ResolveIpv4DirectAsync(
        string host, PhysicalNicInfo nic, IPAddress localIp, CancellationToken ct)
    {
        if (IPAddress.TryParse(host, out var literal))
            return literal;

        // Build ordered list of real physical IPv4 DNS servers (ignoring TUN Fake-IP / loopback DNS)
        var dnsCandidates = new List<IPAddress>();
        void AddDns(string? raw)
        {
            if (string.IsNullOrWhiteSpace(raw) || PortalClient.IsFakeOrVirtualIp(raw)) return;
            if (IPAddress.TryParse(raw.Trim(), out var ip) &&
                ip.AddressFamily == AddressFamily.InterNetwork &&
                !dnsCandidates.Contains(ip))
            {
                dnsCandidates.Add(ip);
            }
        }

        foreach (var d in nic.DnsServers) AddDns(d);
        AddDns(nic.GatewayIpv4);
        // Public domestic fallback DNS (bound to physical NIC) in case a proxy overwrote the NIC's DNS to 127.0.0.1/198.18.0.2
        AddDns("223.5.5.5");
        AddDns("119.29.29.29");

        foreach (var dnsServer in dnsCandidates)
        {
            var resolved = await QueryUdpDnsARecordAsync(host, dnsServer, nic.InterfaceIndex, localIp, ct).ConfigureAwait(false);
            if (resolved is not null && !PortalClient.IsFakeOrVirtualIp(resolved.ToString()))
                return resolved;
        }

        // Known XTU portal IPv4 fallback if physical DNS is unavailable (TLS SNI + cert validation still uses zz.xtu.edu.cn)
        if (host.Equals("zz.xtu.edu.cn", StringComparison.OrdinalIgnoreCase))
            return KnownXtuPortalIpv4;

        // Last-resort system DNS (strictly rejecting 198.18.0.0/15 Fake-IPs)
        try
        {
            var addrs = await Dns.GetHostAddressesAsync(host, AddressFamily.InterNetwork, ct).ConfigureAwait(false);
            var clean = addrs.FirstOrDefault(a => !PortalClient.IsFakeOrVirtualIp(a.ToString()));
            if (clean is not null) return clean;
        }
        catch { }

        return null;
    }

    private static async Task<IPAddress?> QueryUdpDnsARecordAsync(
        string host, IPAddress dnsServer, int ifIndex, IPAddress localIp, CancellationToken outerCt)
    {
        try
        {
            using var udp = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
            udp.SetSocketOption(SocketOptionLevel.IP, (SocketOptionName)IpUnicastIfOption, IPAddress.HostToNetworkOrder(ifIndex));
            udp.Bind(new IPEndPoint(localIp, 0));
            // Connect locks the UDP socket to dnsServer:53 so stray packets from other peers are rejected by the kernel
            udp.Connect(new IPEndPoint(dnsServer, 53));

            ushort txId = (ushort)Random.Shared.Next(1, 65535);
            var query = BuildDnsAQueryPacket(host, txId);

            using var cts = CancellationTokenSource.CreateLinkedTokenSource(outerCt);
            cts.CancelAfter(600);

            await udp.SendAsync(query, SocketFlags.None, cts.Token).ConfigureAwait(false);

            var buf = new byte[512];
            int received = await udp.ReceiveAsync(buf, SocketFlags.None, cts.Token).ConfigureAwait(false);
            return ParseFirstARecord(buf, received, txId);
        }
        catch
        {
            return null;
        }
    }

    private static byte[] BuildDnsAQueryPacket(string host, ushort txId)
    {
        var ms = new MemoryStream(64);
        // Header: ID, Flags=0x0100 (RD=1), QDCOUNT=1, ANCOUNT=0, NSCOUNT=0, ARCOUNT=0
        ms.WriteByte((byte)(txId >> 8));
        ms.WriteByte((byte)(txId & 0xFF));
        ms.WriteByte(0x01); ms.WriteByte(0x00);
        ms.WriteByte(0x00); ms.WriteByte(0x01);
        ms.WriteByte(0x00); ms.WriteByte(0x00);
        ms.WriteByte(0x00); ms.WriteByte(0x00);
        ms.WriteByte(0x00); ms.WriteByte(0x00);

        foreach (var label in host.TrimEnd('.').Split('.'))
        {
            var bytes = Encoding.ASCII.GetBytes(label);
            ms.WriteByte((byte)bytes.Length);
            ms.Write(bytes, 0, bytes.Length);
        }
        ms.WriteByte(0x00); // Root terminator
        ms.WriteByte(0x00); ms.WriteByte(0x01); // QTYPE = A (1)
        ms.WriteByte(0x00); ms.WriteByte(0x01); // QCLASS = IN (1)
        return ms.ToArray();
    }

    private static IPAddress? ParseFirstARecord(byte[] buf, int len, ushort expectedTxId)
    {
        if (len < 12) return null;
        ushort id = (ushort)((buf[0] << 8) | buf[1]);
        if (id != expectedTxId) return null;
        // Require QR=1 (response) and RCODE=0 (NOERROR)
        if ((buf[2] & 0x80) == 0 || (buf[3] & 0x0F) != 0) return null;
        int qdCount = (buf[4] << 8) | buf[5];
        int anCount = (buf[6] << 8) | buf[7];
        if (anCount <= 0) return null;

        int pos = 12;
        // Skip questions
        for (int q = 0; q < qdCount; q++)
        {
            pos = SkipDnsName(buf, len, pos);
            if (pos < 0 || pos + 4 > len) return null;
            pos += 4; // QTYPE + QCLASS
        }

        // Scan answers for TYPE=1 (A), CLASS=1 (IN), RDLENGTH=4
        for (int a = 0; a < anCount; a++)
        {
            pos = SkipDnsName(buf, len, pos);
            if (pos < 0 || pos + 10 > len) return null;
            int rType = (buf[pos] << 8) | buf[pos + 1];
            int rClass = (buf[pos + 2] << 8) | buf[pos + 3];
            int rdLen = (buf[pos + 8] << 8) | buf[pos + 9];
            pos += 10;
            if (pos + rdLen > len) return null;
            if (rType == 1 && rClass == 1 && rdLen == 4)
            {
                var ip = new IPAddress(new ReadOnlySpan<byte>(buf, pos, 4));
                if (!PortalClient.IsFakeOrVirtualIp(ip.ToString()))
                    return ip;
            }
            pos += rdLen;
        }
        return null;
    }

    private static int SkipDnsName(byte[] buf, int len, int pos)
    {
        int safety = 0;
        while (pos < len && safety++ < 128)
        {
            byte b = buf[pos];
            if (b == 0) return pos + 1;
            int prefix = b & 0xC0;
            if (prefix == 0xC0) return pos + 2 <= len ? pos + 2 : -1; // Compression pointer
            if (prefix != 0) return -1; // Invalid RFC 1035 label bits
            pos += 1 + b;
        }
        return -1;
    }

    public CoreHttpResponse Execute(CoreHttpRequest request)
    {
        using var cts = new CancellationTokenSource(TimeSpan.FromMilliseconds(Math.Max(1100, request.TimeoutMs)));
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
    /// Finds the active physical NIC (Ethernet or Wi-Fi), strictly ignoring virtual/TUN/VPN/VM/zero-MAC adapters,
    /// and optionally attaches its Windows Network List Manager profile name (SSID) and metered status.
    /// Pass <paramref name="includeProfileMetadata"/> = false on high-frequency UI traffic ticks to avoid COM RPCs.
    /// </summary>
    public static PhysicalNicInfo? DetectActivePhysicalNic(bool includeProfileMetadata = true)
    {
        bool vpnOrProxy = IsSystemProxyEnabled();
        var profiles = includeProfileMetadata
            ? WindowsNetworkProfileReader.ReadAll()
            : new Dictionary<Guid, (string ProfileName, bool IsMetered)>();
        var candidates = new List<(NetworkInterface Nic, PhysicalNicInfo Info, int Score)>();

        NetworkInterface[] allNics;
        try { allNics = NetworkInterface.GetAllNetworkInterfaces(); }
        catch { return null; }

        foreach (var nic in allNics)
        {
            try
            {
                if (nic.OperationalStatus != OperationalStatus.Up) continue;
                if (nic.NetworkInterfaceType is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel) continue;

                var desc = $"{nic.Name} {nic.Description}".ToLowerInvariant();
                var props = nic.GetIPProperties();
                var v4Addrs = props.UnicastAddresses
                    .Where(u => u.Address.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(u.Address))
                    .ToList();
                bool isFakeIpRange = v4Addrs.Any(u =>
                {
                    var s = u.Address.ToString();
                    return s.StartsWith("198.18.", StringComparison.Ordinal) || s.StartsWith("198.19.", StringComparison.Ordinal);
                });
                var unicastV4 = v4Addrs.FirstOrDefault(u => !PortalClient.IsFakeOrVirtualIp(u.Address.ToString()))
                                ?? v4Addrs.FirstOrDefault();
                var ipv4 = unicastV4?.Address.ToString() ?? "";

                bool isPropVirtual = (int)nic.NetworkInterfaceType == 53;

                if (VpnTunKeywords.Any(k => desc.Contains(k, StringComparison.Ordinal)) ||
                    VpnWordBoundaryRegex.IsMatch(desc) || isPropVirtual || isFakeIpRange)
                {
                    vpnOrProxy = true;
                    continue;
                }
                if (VirtualVmKeywords.Any(k => desc.Contains(k, StringComparison.Ordinal)))
                    continue;

                var macBytes = nic.GetPhysicalAddress().GetAddressBytes();
                if (macBytes.Length != 6 || macBytes.All(b => b == 0))
                    continue; // Virtual / TUN adapters have empty or all-zero MAC

                if (string.IsNullOrWhiteSpace(ipv4) || PortalClient.IsFakeOrVirtualIp(ipv4))
                    continue;

                int ifIndex = 0;
                try { ifIndex = props.GetIPv4Properties().Index; } catch { }

                var gw = props.GatewayAddresses
                    .Select(g => g.Address)
                    .FirstOrDefault(a => a.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(a))
                    ?.ToString() ?? "";

                var dnsList = props.DnsAddresses
                    .Where(a => a.AddressFamily == AddressFamily.InterNetwork && !PortalClient.IsFakeOrVirtualIp(a.ToString()))
                    .Select(a => a.ToString())
                    .Distinct()
                    .ToList();

                var isWifi = nic.NetworkInterfaceType == NetworkInterfaceType.Wireless80211 ||
                             desc.Contains("wi-fi", StringComparison.Ordinal) ||
                             desc.Contains("wlan", StringComparison.Ordinal) ||
                             desc.Contains("wireless", StringComparison.Ordinal);

                var mac = BitConverter.ToString(macBytes).Replace("-", "").ToLowerInvariant();
                int prefixLen = unicastV4?.PrefixLength ?? 0;

                string profileName = "";
                bool isMetered = false;
                if (Guid.TryParse(nic.Id, out var adapterGuid) && profiles.TryGetValue(adapterGuid, out var prof))
                {
                    profileName = prof.ProfileName;
                    isMetered = prof.IsMetered;
                }

                long rx = 0, tx = 0;
                try
                {
                    // GetIPStatistics() returns 64-bit IPv4 + IPv6 total bytes (covers dual-stack CERNET IPv6 traffic too)
                    var stats = nic.GetIPStatistics();
                    rx = Math.Max(0L, stats.BytesReceived);
                    tx = Math.Max(0L, stats.BytesSent);
                }
                catch
                {
                    try
                    {
                        var v4 = nic.GetIPv4Statistics();
                        rx = Math.Max(0L, v4.BytesReceived);
                        tx = Math.Max(0L, v4.BytesSent);
                    }
                    catch { }
                }

                var info = new PhysicalNicInfo(
                    Name: nic.Name,
                    InterfaceIndex: ifIndex,
                    AdapterId: nic.Id,
                    Ipv4: ipv4,
                    PrefixLength: prefixLen,
                    GatewayIpv4: gw,
                    DnsServers: dnsList,
                    DnsSuffix: props.DnsSuffix ?? "",
                    Mac: mac,
                    IsWifi: isWifi,
                    ProfileName: profileName,
                    IsMetered: isMetered,
                    VpnOrProxyActive: false, // Filled after scanning all adapters
                    BytesReceived: rx,
                    BytesSent: tx
                );

                var ctx = info.ToCampusContext();
                int score = 0;
                if (PortalClient.IsXtuProfileName(profileName)) score += 400;
                if (PortalClient.HasXtuCampusDns(ctx)) score += 300;
                if (!PortalClient.IsLikelyMobileHotspot(ctx) && PortalClient.IsLikelyXtuCampusSubnet(ipv4, isMetered: false)) score += 180;
                if (!string.IsNullOrWhiteSpace(gw)) score += 60;
                if (nic.NetworkInterfaceType == NetworkInterfaceType.Ethernet) score += 25;
                if (isWifi) score += 15;
                if (PortalClient.IsLikelyMobileHotspot(ctx)) score -= 120;

                candidates.Add((nic, info, score));
            }
            catch
            {
                // Ignore transient NetworkInformationException while an adapter is appearing/disappearing
            }
        }

        if (candidates.Count == 0) return null;
        var best = candidates.OrderByDescending(c => c.Score).First().Info;
        return best with { VpnOrProxyActive = vpnOrProxy };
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

/// <summary>
/// Self-Service transport wrapper: tries direct physical-NIC transport first (works on XTU campus even
/// before login and when TUN/proxy is active), and falls back to the standard system internet route
/// if direct connection fails while off-campus.
/// </summary>
public sealed class FallbackHttpTransport : IHttpTransport
{
    private readonly IHttpTransport _primary;
    private readonly IHttpTransport _fallback;

    public FallbackHttpTransport(IHttpTransport primary, IHttpTransport fallback)
    {
        _primary = primary;
        _fallback = fallback;
    }

    public CoreHttpResponse Execute(CoreHttpRequest request)
    {
        try
        {
            return _primary.Execute(request);
        }
        catch
        {
            return _fallback.Execute(request);
        }
    }
}
