using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using XtuNetGuard.Core.Models;
using XtuNetGuard.Core.Util;

namespace XtuNetGuard.Core.Protocol;

public enum SelfServiceStatus
{
    Success,
    CaptchaRequired,
    CredentialRejected,
    Failure
}

public sealed record SelfServiceResult<T>(
    SelfServiceStatus Status,
    T? Data = default,
    CasCaptchaChallenge? Challenge = null,
    string Message = ""
)
{
    public bool IsSuccess => Status == SelfServiceStatus.Success;
}

public enum PortalSsoOutcomeKind { Success, CaptchaRequired, Failed }
public sealed record PortalSsoOutcome(PortalSsoOutcomeKind Kind, string Message = "");

/// <summary>
/// Native Xiangtan University Ruijie v5 Self-Service &amp; CAS-SSO Client (C# .NET 8 parity with Android).
/// Verified endpoints on https://zz.xtu.edu.cn.
/// </summary>
public sealed class XtuSelfServiceClient
{
    private const string UserAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36";

    public const string PathSelfIndex = "/self/index";
    public const string PathDevices = "/sam/api/userself/devices";
    public const string PathKickBatch = "/sam/api/userself/devices/kick-offline/batch";
    public const string PathDeviceModify = "/sam/api/userself/devices/modify";
    public const string PathNoSenseUnbind = "/sam/api/userself/nosense/unbind/batch";
    public const string PathCaptchaImg = "/cas-sso/api/captcha/generate/DEFAULT";

    private static readonly Regex CroyptoRe = new(@"id=""login-croypto""[^>]*>([^<]+)<", RegexOptions.Compiled);
    private static readonly Regex FlowkeyRe = new(@"id=""login-page-flowkey""[^>]*>([^<]+)<", RegexOptions.Compiled);
    private static readonly Regex ErrorCodeRe = new(@"id=""login-error-code""[^>]*>([^<]*)<", RegexOptions.Compiled);
    private static readonly Regex FailMsgRe = new(@"id=""loginFailMessage""[^>]*>([^<]*)<", RegexOptions.Compiled);

    private static readonly Regex DurDayRe = new(@"(\d+)\s*天", RegexOptions.Compiled);
    private static readonly Regex DurHourRe = new(@"(\d+)\s*(?:小)?时", RegexOptions.Compiled);
    private static readonly Regex DurMinRe = new(@"(\d+)\s*分", RegexOptions.Compiled);
    private static readonly Regex DurSecRe = new(@"(\d+)\s*秒", RegexOptions.Compiled);

    private readonly IHttpTransport _transport;
    public PortalCookieJar CookieJar { get; }
    private readonly string _baseUrl;

    public XtuSelfServiceClient(IHttpTransport transport, PortalCookieJar? cookieJar = null, string baseUrl = PortalAllowList.DefaultPortalBase)
    {
        _transport = transport;
        CookieJar = cookieJar ?? new PortalCookieJar();
        _baseUrl = baseUrl.TrimEnd('/');
    }

    public static string AesEcbEncrypt(string plainText, string croyptoBase64)
    {
        var keyBytes = Convert.FromBase64String(croyptoBase64.Trim());
        using var aes = Aes.Create();
        aes.Key = keyBytes;
        aes.Mode = CipherMode.ECB;
        aes.Padding = PaddingMode.PKCS7;
        using var enc = aes.CreateEncryptor();
        var plainBytes = Encoding.UTF8.GetBytes(plainText);
        var cipherBytes = enc.TransformFinalBlock(plainBytes, 0, plainBytes.Length);
        return Convert.ToBase64String(cipherBytes);
    }

    public static long ParseDurationSeconds(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return -1;
        long d = DurDayRe.Match(raw) is { Success: true } md ? long.Parse(md.Groups[1].Value) : 0;
        long h = DurHourRe.Match(raw) is { Success: true } mh ? long.Parse(mh.Groups[1].Value) : 0;
        long m = DurMinRe.Match(raw) is { Success: true } mm ? long.Parse(mm.Groups[1].Value) : 0;
        long s = DurSecRe.Match(raw) is { Success: true } ms ? long.Parse(ms.Groups[1].Value) : 0;
        var total = d * 86400 + h * 3600 + m * 60 + s;
        return (total > 0 || raw.Contains('秒') || raw.Contains('分') || raw.Contains('时')) ? total : -1;
    }

    public static List<OnlineDevice>? ParseOnlineDevicesResponse(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return null;
        var trimmed = raw.Trim();
        if (!trimmed.StartsWith('{')) return null;
        try
        {
            using var doc = JsonDocument.Parse(trimmed);
            var root = doc.RootElement;
            if (!root.TryGetProperty("code", out var cp) || cp.GetInt32() != 200) return null;
            if (!root.TryGetProperty("data", out var data) || data.ValueKind != JsonValueKind.Object) return null;

            var list = new List<OnlineDevice>();
            if (!data.TryGetProperty("onlineDevices", out var arr) || arr.ValueKind != JsonValueKind.Array)
                return list;

            int idx = 0;
            foreach (var item in arr.EnumerateArray())
            {
                if (item.ValueKind != JsonValueKind.Object) continue;
                var mac = MacNormalizer.Normalize(
                    GetStr(item, "userMac") is { Length: > 0 } m1 ? m1 :
                    GetStr(item, "mac") is { Length: > 0 } m2 ? m2 :
                    GetStr(item, "macAddr"));
                if (mac.Length != 12) continue;

                var durStr = GetStr(item, "onlineDuration");
                var ip = GetStr(item, "userIpv4") is { Length: > 0 } ip1 ? ip1 : GetStr(item, "ip");
                var loginTime = GetLong(item, "loginTime", GetLong(item, "onlineTime", idx));
                var sessionKey = GetStr(item, "onlineUserUuid") is { Length: > 0 } sk1 ? sk1 : GetStr(item, "sessionId");
                var devType = GetStr(item, "deviceType") is { Length: > 0 } dt1 ? dt1 : GetStr(item, "authType");
                var defSvc = GetStr(item, "defaultServiceOperaporsConfigUuid") is { Length: > 0 } ds ? ds : "00_DEFAULT_IN_PACKAGE";

                list.Add(new OnlineDevice(
                    Mac: mac,
                    Ip: ip,
                    LoginTimeEpochSec: loginTime,
                    SessionKey: sessionKey,
                    DeviceName: GetStr(item, "deviceName"),
                    TerminalType: devType,
                    TerminalTypeInt: GetInt(item, "terminalType", 1),
                    DefaultServiceUuid: defSvc,
                    OnlineDuration: durStr,
                    OnlineDurationSec: ParseDurationSeconds(durStr),
                    IsCurrentDevice: GetBool(item, "currentDevice"),
                    UnifiedAuth: GetBool(item, "unifiedAuthentication"),
                    BindNoSense: GetBool(item, "bindNoSense"),
                    NoSenseUuid: GetStr(item, "noSenseUuid"),
                    Area: GetStr(item, "location")));
                idx++;
            }
            return list;
        }
        catch
        {
            return null;
        }
    }

    public SelfServiceResult<bool> EnsureAuthenticated(
        string username, string password, string captchaCode = "", CasCaptchaChallenge? pendingChallenge = null)
    {
        if (pendingChallenge is null)
        {
            var probe = PostSelfApi(PathDevices, "{}");
            if (probe is { StatusCode: 200 } && ParseOnlineDevicesResponse(probe.Body) is not null)
                return new SelfServiceResult<bool>(SelfServiceStatus.Success, true);
        }

        string loginUrl, croypto, execution;
        if (pendingChallenge is not null)
        {
            loginUrl = pendingChallenge.LoginUrl;
            croypto = pendingChallenge.Croypto;
            execution = pendingChallenge.Execution;
        }
        else
        {
            var landed = FollowRedirectsGet($"{_baseUrl}{PathSelfIndex}");
            if (landed is null)
                return new SelfServiceResult<bool>(SelfServiceStatus.Failure, Message: "无法连接湘大自助服务（zz.xtu.edu.cn）");
            if (landed.Value.FinalUrl.Contains("/self", StringComparison.Ordinal) && !landed.Value.FinalUrl.Contains("/cas-sso/", StringComparison.Ordinal))
            {
                var verifyLanded = PostSelfApi(PathDevices, "{}");
                if (verifyLanded is { StatusCode: 200 } && ParseOnlineDevicesResponse(verifyLanded.Body) is not null)
                    return new SelfServiceResult<bool>(SelfServiceStatus.Success, true);
            }

            croypto = CroyptoRe.Match(landed.Value.Response.Body).Groups[1].Value.Trim();
            execution = FlowkeyRe.Match(landed.Value.Response.Body).Groups[1].Value.Trim();
            if (string.IsNullOrEmpty(croypto) || string.IsNullOrEmpty(execution))
                return new SelfServiceResult<bool>(SelfServiceStatus.Failure, Message: "未能解析 CAS 登录令牌");
            loginUrl = landed.Value.FinalUrl;
        }

        var submitUrl = loginUrl.Contains("accept-language=", StringComparison.Ordinal)
            ? loginUrl
            : $"{loginUrl}{(loginUrl.Contains('?') ? "&" : "?")}accept-language=zh-CN";

        string encPwd, encCap;
        try
        {
            encPwd = AesEcbEncrypt(password, croypto);
            encCap = AesEcbEncrypt(captchaCode.Trim(), croypto);
        }
        catch (Exception ex)
        {
            return new SelfServiceResult<bool>(SelfServiceStatus.Failure, Message: $"密码加密失败: {ex.Message}");
        }

        var form = EncodeForm([
            ("username", username.Trim()),
            ("type", "UsernamePassword"),
            ("_eventId", "submit"),
            ("geolocation", ""),
            ("execution", execution),
            ("captcha_code", captchaCode.Trim()),
            ("croypto", croypto),
            ("password", encPwd),
            ("captcha_payload", encCap)
        ]);

        var headers = BaseHeaders(submitUrl, "text/html,application/xhtml+xml,*/*");
        headers["Origin"] = _baseUrl;
        headers["Referer"] = loginUrl;

        HttpResponse postResp;
        try
        {
            postResp = _transport.Execute(new HttpRequest("POST", submitUrl, headers, form, "application/x-www-form-urlencoded", 12_000, false));
        }
        catch (Exception ex)
        {
            return new SelfServiceResult<bool>(SelfServiceStatus.Failure, Message: $"自助服务登录异常: {ex.Message}");
        }
        CookieJar.StoreFromResponse(submitUrl, postResp);

        var finalUrl = submitUrl;
        var finalResp = postResp;
        if (postResp.StatusCode is 301 or 302 or 303 or 307 or 308)
        {
            var loc = ResolveUrl(submitUrl, postResp.FirstHeader("Location") ?? "");
            if (!string.IsNullOrEmpty(loc) && PortalAllowList.IsAllowedUrl(loc))
            {
                var followed = FollowRedirectsGet(loc);
                if (followed is not null)
                {
                    finalUrl = followed.Value.FinalUrl;
                    finalResp = followed.Value.Response;
                }
            }
        }

        var verify = PostSelfApi(PathDevices, "{}");
        if (verify is { StatusCode: 200 } && ParseOnlineDevicesResponse(verify.Body) is not null)
            return new SelfServiceResult<bool>(SelfServiceStatus.Success, true);

        var errHtml = finalResp.Body ?? "";
        var errCode = ErrorCodeRe.Match(errHtml).Groups[1].Value.Trim();
        var failMsg = FailMsgRe.Match(errHtml).Groups[1].Value.Trim();
        var combined = $"{errCode} {failMsg}".Trim();

        if (combined.Contains("密码") || combined.Contains("BadCredentials", StringComparison.OrdinalIgnoreCase) || combined.Contains("AccountNotFound", StringComparison.OrdinalIgnoreCase))
            return new SelfServiceResult<bool>(SelfServiceStatus.CredentialRejected, Message: string.IsNullOrEmpty(failMsg) ? "学号或密码错误，请核对后重试" : failMsg);

        var nextCroypto = CroyptoRe.Match(errHtml).Groups[1].Value.Trim();
        var nextExec = FlowkeyRe.Match(errHtml).Groups[1].Value.Trim();
        if (string.IsNullOrEmpty(nextCroypto) || string.IsNullOrEmpty(nextExec))
        {
            var fresh = FollowRedirectsGet($"{_baseUrl}{PathSelfIndex}");
            if (fresh is not null)
            {
                finalUrl = fresh.Value.FinalUrl;
                nextCroypto = CroyptoRe.Match(fresh.Value.Response.Body).Groups[1].Value.Trim();
                nextExec = FlowkeyRe.Match(fresh.Value.Response.Body).Groups[1].Value.Trim();
            }
        }
        if (string.IsNullOrEmpty(nextCroypto)) nextCroypto = croypto;
        if (string.IsNullOrEmpty(nextExec)) nextExec = execution;
        var imgBytes = FetchCaptchaImageBytes();
        var hint = combined.Contains("captcha", StringComparison.OrdinalIgnoreCase) || combined.Contains("验证码")
            ? "验证码不正确或已过期，请重新输入"
            : (!string.IsNullOrEmpty(combined) ? combined : "湘大自助服务要求输入图形验证码");

        return new SelfServiceResult<bool>(
            SelfServiceStatus.CaptchaRequired,
            Challenge: new CasCaptchaChallenge(string.IsNullOrEmpty(finalUrl) ? loginUrl : finalUrl, nextCroypto, nextExec, imgBytes, hint),
            Message: hint);
    }

    public SelfServiceResult<List<OnlineDevice>> ListOnlineDevices(
        string username, string password, string captchaCode = "", CasCaptchaChallenge? pendingChallenge = null)
    {
        var auth = EnsureAuthenticated(username, password, captchaCode, pendingChallenge);
        if (!auth.IsSuccess)
            return new SelfServiceResult<List<OnlineDevice>>(auth.Status, null, auth.Challenge, auth.Message);

        var resp = PostSelfApi(PathDevices, "{}");
        if (resp is null)
            return new SelfServiceResult<List<OnlineDevice>>(SelfServiceStatus.Failure, Message: "查询在线设备失败（网络异常）");
        var list = ParseOnlineDevicesResponse(resp.Body);
        return list is not null
            ? new SelfServiceResult<List<OnlineDevice>>(SelfServiceStatus.Success, list)
            : new SelfServiceResult<List<OnlineDevice>>(SelfServiceStatus.Failure, Message: $"在线设备接口返回异常 (HTTP {resp.StatusCode})");
    }

    public SelfServiceResult<bool> KickDevice(OnlineDevice device)
    {
        if (string.IsNullOrWhiteSpace(device.SessionKey))
            return new SelfServiceResult<bool>(SelfServiceStatus.Failure, Message: "该设备缺少 onlineUserUuid，无法下线");
        var payload = JsonSerializer.Serialize(new
        {
            onlineUserUuids = new[] { device.SessionKey },
            kickUnifiedAuthOffline = !(device.UnifiedAuth && device.IsCurrentDevice)
        });
        var resp = PostSelfApi(PathKickBatch, payload);
        if (resp is null)
            return new SelfServiceResult<bool>(SelfServiceStatus.Failure, Message: "踢下线请求网络异常");
        var code = ExtractCode(resp.Body);
        return resp.StatusCode == 200 && code == 200
            ? new SelfServiceResult<bool>(SelfServiceStatus.Success, true)
            : new SelfServiceResult<bool>(SelfServiceStatus.Failure, Message: $"踢下线失败 (HTTP {resp.StatusCode}, code={code})");
    }

    public bool RenameDeviceOnServer(OnlineDevice device, string newName)
    {
        var macDash = MacNormalizer.FormatColon(device.Mac).Replace(':', '-');
        var payload = JsonSerializer.Serialize(new
        {
            userMac = macDash,
            name = newName.Length > 32 ? newName[..32] : newName,
            location = device.Area,
            defaultServiceOperaporsConfigUuid = string.IsNullOrWhiteSpace(device.DefaultServiceUuid) ? "00_DEFAULT_IN_PACKAGE" : device.DefaultServiceUuid,
            terminalType = device.TerminalTypeInt
        });
        var resp = PostSelfApi(PathDeviceModify, payload);
        return resp is { StatusCode: 200 } && ExtractCode(resp.Body) == 200;
    }

    public bool TagDeviceProtectedOnServer(OnlineDevice device, bool protect, string? fallbackLabel = null)
    {
        var baseName = device.CleanDisplayName;
        if (baseName is "我的设备" or "在线终端" && !string.IsNullOrWhiteSpace(fallbackLabel))
            baseName = fallbackLabel.Trim();
        var newName = protect ? $"{OnlineDevice.ProtectedNamePrefix}{baseName}" : baseName;
        return RenameDeviceOnServer(device, newName);
    }

    public SelfServiceResult<bool> UnbindNoSense(string noSenseUuid)
    {
        if (string.IsNullOrWhiteSpace(noSenseUuid))
            return new SelfServiceResult<bool>(SelfServiceStatus.Failure, Message: "该设备未绑定无感认证");
        var payload = JsonSerializer.Serialize(new { noSenseUuids = new[] { noSenseUuid } });
        var resp = PostSelfApi(PathNoSenseUnbind, payload);
        if (resp is null)
            return new SelfServiceResult<bool>(SelfServiceStatus.Failure, Message: "解绑无感认证请求失败");
        var code = ExtractCode(resp.Body);
        return resp.StatusCode == 200 && code == 200
            ? new SelfServiceResult<bool>(SelfServiceStatus.Success, true)
            : new SelfServiceResult<bool>(SelfServiceStatus.Failure, Message: $"关闭无感认证失败 (HTTP {resp.StatusCode}, code={code})");
    }

    public PortalSsoOutcome SubmitPortalSsoForm(string ssoUrl, string username, string password)
    {
        HttpResponse getResp;
        try
        {
            getResp = _transport.Execute(new HttpRequest("GET", ssoUrl, BaseHeaders(ssoUrl, "text/html,*/*"), TimeoutMs: 10_000));
        }
        catch (Exception ex)
        {
            return new PortalSsoOutcome(PortalSsoOutcomeKind.Failed, ex.Message);
        }
        CookieJar.StoreFromResponse(ssoUrl, getResp);
        var croypto = CroyptoRe.Match(getResp.Body).Groups[1].Value.Trim();
        var execution = FlowkeyRe.Match(getResp.Body).Groups[1].Value.Trim();
        if (string.IsNullOrEmpty(croypto) || string.IsNullOrEmpty(execution))
            return new PortalSsoOutcome(PortalSsoOutcomeKind.Failed, "Portal SSO token missing");

        string encPwd, encCap;
        try
        {
            encPwd = AesEcbEncrypt(password, croypto);
            encCap = AesEcbEncrypt("", croypto);
        }
        catch (Exception ex)
        {
            return new PortalSsoOutcome(PortalSsoOutcomeKind.Failed, ex.Message);
        }

        var postUrl = $"{ssoUrl}&accept-language=zh-CN";
        var form = EncodeForm([
            ("username", username.Trim()),
            ("type", "UsernamePassword"),
            ("_eventId", "submit"),
            ("geolocation", ""),
            ("execution", execution),
            ("captcha_code", ""),
            ("croypto", croypto),
            ("password", encPwd),
            ("captcha_payload", encCap)
        ]);
        var headers = BaseHeaders(postUrl, "text/html,*/*");
        headers["Origin"] = _baseUrl;
        headers["Referer"] = ssoUrl;

        HttpResponse postResp;
        try
        {
            postResp = _transport.Execute(new HttpRequest("POST", postUrl, headers, form, "application/x-www-form-urlencoded", 12_000, false));
        }
        catch (Exception ex)
        {
            return new PortalSsoOutcome(PortalSsoOutcomeKind.Failed, ex.Message);
        }
        CookieJar.StoreFromResponse(postUrl, postResp);

        var loc = postResp.FirstHeader("Location") ?? "";
        if (postResp.StatusCode is 301 or 302 or 303 && !string.IsNullOrEmpty(loc))
        {
            var resolved = ResolveUrl(postUrl, loc);
            var followed = PortalAllowList.IsAllowedUrl(resolved) ? FollowRedirectsGet(resolved) : null;
            var finalUrl = followed?.FinalUrl ?? resolved;
            if (finalUrl.Contains("ticket=", StringComparison.Ordinal) ||
                finalUrl.Contains("auth-success", StringComparison.Ordinal) ||
                finalUrl.Contains("success", StringComparison.Ordinal))
                return new PortalSsoOutcome(PortalSsoOutcomeKind.Success);
        }

        var errCode = ErrorCodeRe.Match(postResp.Body).Groups[1].Value.Trim();
        var failMsg = FailMsgRe.Match(postResp.Body).Groups[1].Value.Trim();
        var combined = $"{errCode} {failMsg}".Trim();
        if (combined.Contains("captcha", StringComparison.OrdinalIgnoreCase) || combined.Contains("验证码"))
            return new PortalSsoOutcome(PortalSsoOutcomeKind.CaptchaRequired, combined);
        return new PortalSsoOutcome(PortalSsoOutcomeKind.Failed, string.IsNullOrEmpty(combined) ? "CAS-SSO portal auth did not complete" : combined);
    }

    private HttpResponse? PostSelfApi(string path, string jsonBody)
    {
        var url = $"{_baseUrl}{path}";
        var headers = BaseHeaders(url, "application/json, text/plain, */*");
        headers["clientType"] = "self";
        headers["Origin"] = _baseUrl;
        headers["Referer"] = $"{_baseUrl}{PathSelfIndex}";
        try
        {
            var resp = _transport.Execute(new HttpRequest("POST", url, headers, jsonBody, "application/json;charset=UTF-8", 10_000, false));
            CookieJar.StoreFromResponse(url, resp);
            return resp;
        }
        catch
        {
            return null;
        }
    }

    private byte[]? FetchCaptchaImageBytes()
    {
        var url = $"{_baseUrl}{PathCaptchaImg}";
        try
        {
            var resp = _transport.Execute(new HttpRequest("GET", url, BaseHeaders(url, "image/*,*/*"), TimeoutMs: 8_000));
            CookieJar.StoreFromResponse(url, resp);
            return resp.BodyBytes is { Length: > 0 } ? resp.BodyBytes : null;
        }
        catch { return null; }
    }

    private (string FinalUrl, HttpResponse Response)? FollowRedirectsGet(string startUrl, int maxHops = 8)
    {
        var current = startUrl;
        for (int i = 0; i < maxHops; i++)
        {
            if (!PortalAllowList.IsAllowedUrl(current)) return null;
            HttpResponse resp;
            try
            {
                resp = _transport.Execute(new HttpRequest("GET", current, BaseHeaders(current, "text/html,application/xhtml+xml,application/json,*/*"), TimeoutMs: 10_000, FollowRedirects: false));
            }
            catch { return null; }
            CookieJar.StoreFromResponse(current, resp);
            var loc = resp.FirstHeader("Location");
            if (resp.StatusCode is 301 or 302 or 303 or 307 or 308 && !string.IsNullOrWhiteSpace(loc))
            {
                var next = ResolveUrl(current, loc);
                if (next == current) return (current, resp);
                current = next;
            }
            else
            {
                return (current, resp);
            }
        }
        return null;
    }

    private static string ResolveUrl(string baseUrl, string location)
    {
        if (Uri.TryCreate(location, UriKind.Absolute, out var abs)) return abs.ToString();
        if (Uri.TryCreate(baseUrl, UriKind.Absolute, out var b) && Uri.TryCreate(b, location, out var rel)) return rel.ToString();
        return location;
    }

    private Dictionary<string, string> BaseHeaders(string url, string accept)
    {
        var map = new Dictionary<string, string>
        {
            ["User-Agent"] = UserAgent,
            ["Accept"] = accept
        };
        var cookie = CookieJar.BuildCookieHeader(url);
        if (!string.IsNullOrEmpty(cookie)) map["Cookie"] = cookie;
        return map;
    }

    private static string EncodeForm(IEnumerable<(string K, string V)> pairs) =>
        string.Join("&", pairs.Select(p => $"{Uri.EscapeDataString(p.K)}={Uri.EscapeDataString(p.V)}"));

    private static int ExtractCode(string? body)
    {
        if (string.IsNullOrWhiteSpace(body)) return -1;
        try
        {
            using var doc = JsonDocument.Parse(body);
            return doc.RootElement.TryGetProperty("code", out var c) && c.TryGetInt32(out var v) ? v : -1;
        }
        catch { return -1; }
    }

    private static string GetStr(JsonElement obj, string prop)
    {
        if (!obj.TryGetProperty(prop, out var el) || el.ValueKind is JsonValueKind.Null or JsonValueKind.Undefined) return "";
        var s = el.ValueKind == JsonValueKind.String ? (el.GetString() ?? "") : el.ToString();
        return s.Equals("null", StringComparison.OrdinalIgnoreCase) ? "" : s.Trim();
    }

    private static long GetLong(JsonElement obj, string prop, long fallback) =>
        obj.TryGetProperty(prop, out var el) && el.TryGetInt64(out var v) ? v : fallback;

    private static int GetInt(JsonElement obj, string prop, int fallback) =>
        obj.TryGetProperty(prop, out var el) && el.TryGetInt32(out var v) ? v : fallback;

    private static bool GetBool(JsonElement obj, string prop) =>
        obj.TryGetProperty(prop, out var el) && el.ValueKind == JsonValueKind.True;
}
