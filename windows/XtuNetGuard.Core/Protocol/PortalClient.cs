using System.Net;
using System.Text.Json;
using System.Text.RegularExpressions;
using XtuNetGuard.Core.Models;
using XtuNetGuard.Core.Util;

namespace XtuNetGuard.Core.Protocol;

/// <summary>
/// Xiangtan University Ruijie v5 Portal Client (exact protocol parity with Android PortalClient).
/// </summary>
public sealed class PortalClient
{
    public static readonly string[] ProbeUrls =
    [
        "http://www.msftconnecttest.com/connecttest.txt",
        "http://connect.rom.miui.com/generate_204",
        "http://wifi.vivo.com.cn/generate_204",
        "http://123.123.123.123"
    ];

    public const string ExpectMsftBody = "Microsoft Connect Test";
    private const string UserAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36";

    private static readonly Regex HtmlHrefRegex = new(@"top\.self\.location\.href\s*=\s*['""]([^'""]+)['""]", RegexOptions.Compiled);
    private static readonly Regex GenericHrefRegex = new(@"location\.href\s*=\s*['""]([^'""]*eportal/index\.jsp[^'""]*)['""]", RegexOptions.Compiled);
    private static readonly Regex EportalInlineRegex = new(@"(https?://[^'""<\s]*eportal/index\.jsp\?[^'""<\s]+)", RegexOptions.Compiled);
    private static readonly Regex RelativeEportalRegex = new(@"eportal/index\.jsp\?([^'""<\s]+)", RegexOptions.Compiled);

    private static readonly string[] CredentialKeywords = ["密码错误", "密码不正确", "用户不存在", "用户名或密码"];
    private static readonly string[] RestrictedKeywords = ["欠费", "余额不足", "停机", "封禁", "暂停使用"];
    private static readonly string[] MaxDeviceKeywords = ["达到同时在线用户数量上限", "在线用户数量上限", "终端数已达上限", "同时在线数"];
    private static readonly string[] AlreadyOnlineKeywords = ["已经在线"];
    private static readonly string[] CaptchaKeywords = ["验证码", "captcha"];
    private static readonly string[] IspKeywords = ["RD103", "RD204"];

    private readonly IHttpTransport _transport;
    private readonly PortalCookieJar _cookieJar;
    private readonly string _portalBase;

    public PortalClient(IHttpTransport transport, PortalCookieJar? cookieJar = null, string portalBase = PortalAllowList.DefaultPortalBase)
    {
        _transport = transport;
        _cookieJar = cookieJar ?? new PortalCookieJar();
        _portalBase = portalBase.TrimEnd('/');
    }

    public static LoginOutcome ClassifyErrorMessage(string? message)
    {
        var msg = (message ?? "").Trim();
        var lower = msg.ToLowerInvariant();
        if (CredentialKeywords.Any(k => msg.Contains(k, StringComparison.Ordinal))) return LoginOutcome.CREDENTIAL_REJECTED;
        if (RestrictedKeywords.Any(k => msg.Contains(k, StringComparison.Ordinal))) return LoginOutcome.ACCOUNT_RESTRICTED;
        if (MaxDeviceKeywords.Any(k => msg.Contains(k, StringComparison.Ordinal))) return LoginOutcome.MAX_DEVICES_EXCEEDED;
        if (AlreadyOnlineKeywords.Any(k => msg.Contains(k, StringComparison.Ordinal))) return LoginOutcome.ALREADY_ONLINE;
        if (CaptchaKeywords.Any(k => lower.Contains(k.ToLowerInvariant(), StringComparison.Ordinal))) return LoginOutcome.CAPTCHA_REQUIRED;
        if (IspKeywords.Any(k => msg.Contains(k, StringComparison.OrdinalIgnoreCase))) return LoginOutcome.ISP_ERROR;
        return LoginOutcome.UNKNOWN_ERROR;
    }

    public static string? ExtractQueryParam(string? rawQuery, string name)
    {
        if (string.IsNullOrWhiteSpace(rawQuery)) return null;
        var cleaned = rawQuery.Replace("&amp;", "&", StringComparison.Ordinal);
        foreach (var part in cleaned.Split('&'))
        {
            var idx = part.IndexOf('=');
            if (idx <= 0) continue;
            if (part[..idx] == name)
            {
                try { return WebUtility.UrlDecode(part[(idx + 1)..]); }
                catch { return part[(idx + 1)..]; }
            }
        }
        return null;
    }

    public static bool IsLikelyXtuCampusSubnet(string ipv4, bool isMetered = false)
    {
        if (isMetered) return false;
        var ip = (ipv4 ?? "").Trim();
        if (string.IsNullOrEmpty(ip)) return false;
        if (ip.StartsWith("192.168.", StringComparison.Ordinal)) return false;
        if (ip.StartsWith("172.20.10.", StringComparison.Ordinal)) return false;
        if (ip.StartsWith("169.254.", StringComparison.Ordinal)) return false;
        if (ip.StartsWith("10.", StringComparison.Ordinal) || ip.StartsWith("202.197.", StringComparison.Ordinal)) return true;
        if (ip.StartsWith("172.", StringComparison.Ordinal))
        {
            var segs = ip.Split('.');
            if (segs.Length >= 2 && int.TryParse(segs[1], out var second))
                return second is >= 16 and <= 31;
        }
        return false;
    }

    public ProbeResult Probe(
        IEnumerable<string>? urls = null,
        string localIpv4 = "",
        bool isMetered = false,
        bool verifyCampusIfOnline = true)
    {
        var lastError = "";
        foreach (var url in urls ?? ProbeUrls)
        {
            HttpResponse resp;
            try
            {
                resp = _transport.Execute(new HttpRequest("GET", url, BaseHeaders(url), TimeoutMs: 3_500, FollowRedirects: false));
            }
            catch (Exception ex)
            {
                lastError = ex.Message;
                continue;
            }

            var location = (resp.FirstHeader("Location") ?? "").Replace("&amp;", "&", StringComparison.Ordinal);
            var body = resp.Body ?? "";

            // Case 1: HTTP 3xx captive portal redirect
            if (resp.StatusCode is 301 or 302 or 303 or 307 or 308 && !string.IsNullOrWhiteSpace(location))
            {
                if (PortalAllowList.IsAllowedUrl(location))
                {
                    var qIdx = location.IndexOf('?');
                    var qs = qIdx >= 0 ? location[(qIdx + 1)..] : null;
                    return new ProbeResult(ProbeStatus.XTU_PORTAL_REQUIRED, url, location, string.IsNullOrWhiteSpace(qs) ? null : qs, resp.StatusCode, $"HTTP {resp.StatusCode} redirect to XTU portal");
                }
                return new ProbeResult(ProbeStatus.OTHER_PORTAL, url, location, null, resp.StatusCode, "Redirect host not in XTU allow-list");
            }

            // Case 2: HTML JS/meta redirect to eportal/index.jsp
            var htmlRedirect = (
                HtmlHrefRegex.Match(body).Groups[1].Value is { Length: > 0 } m1 ? m1 :
                GenericHrefRegex.Match(body).Groups[1].Value is { Length: > 0 } m2 ? m2 :
                EportalInlineRegex.Match(body).Groups[1].Value
            ).Replace("&amp;", "&", StringComparison.Ordinal);

            if (!string.IsNullOrWhiteSpace(htmlRedirect))
            {
                if (PortalAllowList.IsAllowedUrl(htmlRedirect))
                {
                    var qIdx = htmlRedirect.IndexOf('?');
                    var qs = qIdx >= 0 ? htmlRedirect[(qIdx + 1)..] : null;
                    return new ProbeResult(ProbeStatus.XTU_PORTAL_REQUIRED, url, htmlRedirect, string.IsNullOrWhiteSpace(qs) ? null : qs, resp.StatusCode, "HTML redirect to XTU portal");
                }
                return new ProbeResult(ProbeStatus.OTHER_PORTAL, url, htmlRedirect, null, resp.StatusCode, "HTML redirect host not in XTU allow-list");
            }

            if (body.Contains("eportal/index.jsp", StringComparison.Ordinal))
            {
                var relQs = RelativeEportalRegex.Match(body).Groups[1].Value.Replace("&amp;", "&", StringComparison.Ordinal);
                var target = string.IsNullOrWhiteSpace(relQs) ? $"{_portalBase}/eportal/index.jsp" : $"{_portalBase}/eportal/index.jsp?{relQs}";
                return new ProbeResult(ProbeStatus.XTU_PORTAL_REQUIRED, url, target, string.IsNullOrWhiteSpace(relQs) ? null : relQs, resp.StatusCode, "Inline eportal/index.jsp detected");
            }

            // Case 3: Internet reachable -> verify whether this is XTU campus network
            var internetOk = (url.EndsWith("connecttest.txt", StringComparison.Ordinal) && resp.StatusCode == 200 && body.Contains(ExpectMsftBody, StringComparison.Ordinal)) ||
                             (!url.EndsWith("connecttest.txt", StringComparison.Ordinal) && !url.Contains("123.123.123.123", StringComparison.Ordinal) &&
                              (resp.StatusCode == 204 || (resp.StatusCode == 200 && string.IsNullOrWhiteSpace(body))));

            if (internetOk)
            {
                if (!verifyCampusIfOnline)
                    return new ProbeResult(ProbeStatus.XTU_ONLINE, url, HttpStatus: resp.StatusCode, Detail: "Online probe OK");
                if (isMetered)
                    return new ProbeResult(ProbeStatus.EXTERNAL_WIFI_ONLINE, url, HttpStatus: resp.StatusCode, Detail: "检测到手机热点/按流量计费网络，非湘大校园网");
                if (!string.IsNullOrWhiteSpace(localIpv4) && !IsLikelyXtuCampusSubnet(localIpv4, isMetered))
                    return new ProbeResult(ProbeStatus.EXTERNAL_WIFI_ONLINE, url, HttpStatus: resp.StatusCode, Detail: "当前为校外普通网络，非湘大校园网");

                return IsXtuPortalReachable()
                    ? new ProbeResult(ProbeStatus.XTU_ONLINE, url, HttpStatus: resp.StatusCode, Detail: "湘大校园网已连通，外网畅通")
                    : new ProbeResult(ProbeStatus.EXTERNAL_WIFI_ONLINE, url, HttpStatus: resp.StatusCode, Detail: "已连入校外网络，无法直连湘大门户");
            }
        }

        return new ProbeResult(ProbeStatus.OFFLINE, Detail: string.IsNullOrWhiteSpace(lastError) ? "网络探测不可达" : lastError);
    }

    public bool IsXtuPortalReachable(string? overrideBase = null)
    {
        try
        {
            var url = $"{(overrideBase ?? _portalBase).TrimEnd('/')}/sam-sso/api/sso/server/name";
            var resp = _transport.Execute(new HttpRequest("GET", url, BaseHeaders(url), TimeoutMs: 3_500, FollowRedirects: false));
            return resp.StatusCode == 200 && (resp.Body ?? "").Contains("cas-sso", StringComparison.Ordinal);
        }
        catch
        {
            return false;
        }
    }

    public PortalSessionInfo? AcquireSessionInfo(string queryString, string? overrideBase = null)
    {
        var baseUrl = (overrideBase ?? _portalBase).TrimEnd('/');
        var cleanQs = queryString.Replace("&amp;", "&", StringComparison.Ordinal);
        var url = $"{baseUrl}/eportal/index.jsp?{cleanQs}";
        HttpResponse resp;
        try
        {
            resp = _transport.Execute(new HttpRequest("GET", url, BaseHeaders(url), TimeoutMs: 8_000, FollowRedirects: false));
        }
        catch
        {
            return null;
        }

        _cookieJar.StoreFromResponse(url, resp);
        var host = Uri.TryCreate(baseUrl, UriKind.Absolute, out var u) ? u.Host : "zz.xtu.edu.cn";
        _cookieJar.PromoteJSessionIdToRoot(host);

        var loc = resp.FirstHeader("Location");
        if (string.IsNullOrWhiteSpace(loc)) return null;
        var qIdx = loc.IndexOf('?');
        var locQuery = qIdx >= 0 ? loc[(qIdx + 1)..] : "";
        var sid = ExtractQueryParam(locQuery, "sessionId");
        if (string.IsNullOrWhiteSpace(sid)) return null;

        return new PortalSessionInfo(
            SessionId: sid,
            UserIp: ExtractQueryParam(locQuery, "userIp") ?? "",
            UserMac: MacNormalizer.Normalize(ExtractQueryParam(locQuery, "userMac")),
            NasIp: ExtractQueryParam(locQuery, "nasIp") ?? "",
            CustomPageId: ExtractQueryParam(locQuery, "customPageId") ?? "",
            PortalMainUrl: loc);
    }

    public LoginResult Login(
        string userId,
        string password,
        string queryString,
        string? service = null,
        string localIp = "",
        string localMac = "",
        string? overrideBase = null,
        bool autoLogin = true)
    {
        var baseUrl = (overrideBase ?? _portalBase).TrimEnd('/');
        var cleanQs = queryString.Replace("&amp;", "&", StringComparison.Ordinal);
        var session = AcquireSessionInfo(cleanQs, baseUrl);
        if (session is null)
            return new LoginResult(LoginOutcome.NETWORK_ERROR, "无法获取门户 sessionId，请确认已连上湘大校园网");

        var resolvedMac = !string.IsNullOrEmpty(session.UserMac) ? session.UserMac :
            MacNormalizer.Normalize(ExtractQueryParam(cleanQs, "mac")) is { Length: 12 } qm ? qm :
            MacNormalizer.Normalize(localMac);
        var resolvedIp = !string.IsNullOrWhiteSpace(session.UserIp) ? session.UserIp :
            ExtractQueryParam(cleanQs, "wlanuserip") ?? localIp;

        var primary = PostPortalAuthenLogin(baseUrl, session, userId, password, cleanQs, resolvedMac, service, autoLogin);
        if (primary.Outcome is LoginOutcome.SUCCESS or LoginOutcome.ALREADY_ONLINE or LoginOutcome.MAX_DEVICES_EXCEEDED or LoginOutcome.CAPTCHA_REQUIRED || primary.IsHardFuse)
            return primary;

        var fallback = PostFlowIdentityVerify(baseUrl, session, userId, password, cleanQs, resolvedIp, resolvedMac);
        if (fallback.Outcome is LoginOutcome.SUCCESS or LoginOutcome.ALREADY_ONLINE or LoginOutcome.MAX_DEVICES_EXCEEDED || fallback.IsHardFuse)
            return fallback;

        if (!string.IsNullOrWhiteSpace(session.CustomPageId) && !string.IsNullOrWhiteSpace(resolvedIp) && !string.IsNullOrWhiteSpace(resolvedMac))
        {
            var ssoPath = $"{baseUrl}/cas-sso/login?flowSessionId={session.SessionId}&customPageId={session.CustomPageId}&preview=false&appType=normal&language=zh-CN&nasIp={session.NasIp}&userIp={resolvedIp}&userMac={resolvedMac}";
            var ssoOutcome = new XtuSelfServiceClient(_transport, _cookieJar, baseUrl).SubmitPortalSsoForm(ssoPath, userId, password);
            if (ssoOutcome.Kind == PortalSsoOutcomeKind.Success)
                return new LoginResult(LoginOutcome.SUCCESS, "OK (CAS-SSO)", session.SessionId, null, 200);
            if (ssoOutcome.Kind == PortalSsoOutcomeKind.CaptchaRequired)
                return new LoginResult(LoginOutcome.CAPTCHA_REQUIRED, "校园网需要输入验证码", session.SessionId);
            var ssoClassified = ClassifyErrorMessage(ssoOutcome.Message);
            if (ssoClassified is LoginOutcome.CREDENTIAL_REJECTED or LoginOutcome.ACCOUNT_RESTRICTED or LoginOutcome.MAX_DEVICES_EXCEEDED)
                return new LoginResult(ssoClassified, ssoOutcome.Message, session.SessionId);
        }

        return primary;
    }

    private LoginResult PostPortalAuthenLogin(
        string baseUrl, PortalSessionInfo session, string userId, string password,
        string queryString, string mac, string? service, bool autoLogin)
    {
        var url = $"{baseUrl}/api/aggregation/portal/portalAuthen/login";
        var payload = JsonSerializer.Serialize(new
        {
            password,
            queryString,
            service = string.IsNullOrWhiteSpace(service) ? null : service,
            userId,
            autoLogin,
            macAddr = mac,
            mode = "pc",
            sessionId = session.SessionId
        });

        var headers = BaseHeaders(url);
        headers["Origin"] = baseUrl;
        if (!string.IsNullOrWhiteSpace(session.PortalMainUrl))
            headers["Referer"] = session.PortalMainUrl;

        HttpResponse resp;
        try
        {
            resp = _transport.Execute(new HttpRequest("POST", url, headers, payload, "application/json;charset=UTF-8", 14_000, false));
        }
        catch (Exception ex)
        {
            return new LoginResult(LoginOutcome.NETWORK_ERROR, ex.Message, session.SessionId);
        }
        _cookieJar.StoreFromResponse(url, resp);

        try
        {
            using var doc = JsonDocument.Parse(resp.Body);
            var root = doc.RootElement;
            var code = root.TryGetProperty("code", out var cp) && cp.TryGetInt32(out var cv) ? cv : -1;
            var hasData = root.TryGetProperty("data", out var data) && data.ValueKind == JsonValueKind.Object;
            var resultStr = hasData ? GetCleanString(data, "result") : "";
            var userIndex = hasData ? GetCleanString(data, "userIndex") : "";
            var msg = hasData ? GetCleanString(data, "message") : "";
            if (string.IsNullOrWhiteSpace(msg)) msg = GetCleanString(root, "message");

            var explicitFail = resultStr.Equals("fail", StringComparison.OrdinalIgnoreCase) || resultStr.Equals("false", StringComparison.OrdinalIgnoreCase);
            if (!explicitFail && (resultStr.Equals("success", StringComparison.OrdinalIgnoreCase) || (code == 200 && !string.IsNullOrWhiteSpace(userIndex))))
                return new LoginResult(LoginOutcome.SUCCESS, string.IsNullOrWhiteSpace(msg) ? "OK" : msg, session.SessionId, string.IsNullOrWhiteSpace(userIndex) ? null : userIndex, code);

            return new LoginResult(ClassifyErrorMessage(msg), string.IsNullOrWhiteSpace(msg) ? $"portalAuthen/login failed (code={code})" : msg, session.SessionId, null, code);
        }
        catch
        {
            return new LoginResult(LoginOutcome.UNKNOWN_ERROR, $"Invalid JSON from portalAuthen/login (HTTP {resp.StatusCode})", session.SessionId);
        }
    }

    private LoginResult PostFlowIdentityVerify(
        string baseUrl, PortalSessionInfo session, string userId, string password,
        string queryString, string ip, string mac)
    {
        var flowSessionId = session.SessionId;
        try
        {
            var nodeUrl = $"{baseUrl}/eportal/workFlow/getCurrentNode";
            var nodeBody = JsonSerializer.Serialize(new { sessionId = session.SessionId, flowKey = "portal_auth" });
            var nodeResp = _transport.Execute(new HttpRequest("POST", nodeUrl, BaseHeaders(nodeUrl), nodeBody, "application/json;charset=UTF-8", 8_000));
            _cookieJar.StoreFromResponse(nodeUrl, nodeResp);
            using var doc = JsonDocument.Parse(nodeResp.Body);
            if (doc.RootElement.TryGetProperty("data", out var data) && data.ValueKind == JsonValueKind.Object)
            {
                if (data.TryGetProperty("flowSessionInfo", out var fsi) &&
                    fsi.TryGetProperty("flowParam", out var fp) &&
                    GetCleanString(fp, "flowSessionId") is { Length: > 0 } fs)
                    flowSessionId = fs;
                else if (GetCleanString(data, "sessionId") is { Length: > 0 } ds)
                    flowSessionId = ds;
            }
        }
        catch { }

        var verifyUrl = $"{baseUrl}/api/aggregation/portal/flowProcedure/flowIdentityVerify";
        var verifyBody = JsonSerializer.Serialize(new
        {
            nodeIp = ip,
            nodeMac = mac,
            flowParam = new
            {
                currentStage = "AUTHENTICATION",
                flowSessionId,
                code = "no",
                state = (string?)null,
                queryString,
                mode = (string?)null
            },
            userName = userId,
            userPassword = password,
            isEncrypted = false,
            authenticationMethod = "ACCOUNT_PASSWORD",
            mode = "pc",
            sessionId = session.SessionId
        });

        try
        {
            var resp = _transport.Execute(new HttpRequest("POST", verifyUrl, BaseHeaders(verifyUrl), verifyBody, "application/json;charset=UTF-8", 14_000));
            using var doc = JsonDocument.Parse(resp.Body);
            var root = doc.RootElement;
            var code = root.TryGetProperty("code", out var cp) && cp.TryGetInt32(out var cv) ? cv : -1;
            if (root.TryGetProperty("data", out var data) && data.ValueKind == JsonValueKind.Object)
            {
                if (data.TryGetProperty("verifySuccess", out var vs) && vs.ValueKind == JsonValueKind.True)
                    return new LoginResult(LoginOutcome.SUCCESS, "OK (flowIdentityVerify)", session.SessionId, null, code);
                var msg = GetCleanString(data, "message");
                if (string.IsNullOrWhiteSpace(msg)) msg = GetCleanString(root, "message");
                return new LoginResult(ClassifyErrorMessage(msg), msg, session.SessionId, null, code);
            }
            return new LoginResult(LoginOutcome.UNKNOWN_ERROR, "flowIdentityVerify failed", session.SessionId, null, code);
        }
        catch (Exception ex)
        {
            return new LoginResult(LoginOutcome.NETWORK_ERROR, ex.Message, session.SessionId);
        }
    }

    public HeartbeatResult SendHeartbeat(string sessionId, string? overrideBase = null)
    {
        if (string.IsNullOrWhiteSpace(sessionId))
            return new HeartbeatResult(false, null, true, "Empty sessionId");
        var url = $"{(overrideBase ?? _portalBase).TrimEnd('/')}/api/aggregation/portal/flowProcedure/heartbeat";
        var body = JsonSerializer.Serialize(new { sessionId });
        try
        {
            var resp = _transport.Execute(new HttpRequest("POST", url, BaseHeaders(url), body, "application/json;charset=UTF-8", 8_000));
            using var doc = JsonDocument.Parse(resp.Body);
            var root = doc.RootElement;
            var code = root.TryGetProperty("code", out var cp) && cp.TryGetInt32(out var cv) ? cv : -1;
            if (code == 200)
            {
                int? beat = null;
                if (root.TryGetProperty("data", out var data) && data.TryGetProperty("heartBeat", out var hb) && hb.TryGetInt32(out var bv) && bv > 0)
                    beat = bv;
                return new HeartbeatResult(true, beat, false, "OK");
            }
            var msg = GetCleanString(root, "message");
            return new HeartbeatResult(false, null, code == 401 || msg.Contains("expire", StringComparison.OrdinalIgnoreCase) || msg.Contains("失效"), msg);
        }
        catch (Exception ex)
        {
            return new HeartbeatResult(false, null, false, ex.Message);
        }
    }

    private Dictionary<string, string> BaseHeaders(string url)
    {
        var map = new Dictionary<string, string>
        {
            ["User-Agent"] = UserAgent,
            ["Accept"] = "application/json, text/plain, */*"
        };
        var cookie = _cookieJar.BuildCookieHeader(url);
        if (!string.IsNullOrEmpty(cookie)) map["Cookie"] = cookie;
        return map;
    }

    private static string GetCleanString(JsonElement obj, string prop)
    {
        if (!obj.TryGetProperty(prop, out var el) || el.ValueKind is JsonValueKind.Null or JsonValueKind.Undefined)
            return "";
        var s = el.ValueKind == JsonValueKind.String ? (el.GetString() ?? "") : el.ToString();
        return s.Equals("null", StringComparison.OrdinalIgnoreCase) ? "" : s.Trim();
    }
}
