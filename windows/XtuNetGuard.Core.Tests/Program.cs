using System.Text.Json;
using XtuNetGuard.Core.Handover;
using XtuNetGuard.Core.Models;
using XtuNetGuard.Core.Protocol;
using XtuNetGuard.Core.Util;

int passed = 0;
int failed = 0;

void Check(string name, Action test)
{
    try
    {
        test();
        passed++;
        Console.WriteLine($"  [PASS] {name}");
    }
    catch (Exception ex)
    {
        failed++;
        Console.WriteLine($"  [FAIL] {name}: {ex.Message}");
    }
}

void AssertEq<T>(T expected, T actual, string msg = "")
{
    if (!EqualityComparer<T>.Default.Equals(expected, actual))
        throw new Exception($"{msg} expected=<{expected}> actual=<{actual}>");
}

Console.WriteLine("=== 1. Cross-Platform Golden Tests (fixtures/handover_cases.json) ===");
var fixturePath = Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "..", "..", "..", "..", "..", "fixtures", "handover_cases.json"));
if (!File.Exists(fixturePath))
    fixturePath = @"C:\Users\李宗耀\.gemini\antigravity\scratch\xtu-net-guard\fixtures\handover_cases.json";

var engine = new HandoverEngine();
using (var doc = JsonDocument.Parse(File.ReadAllText(fixturePath)))
{
    foreach (var c in doc.RootElement.GetProperty("cases").EnumerateArray())
    {
        var id = c.GetProperty("id").GetString()!;
        Check($"golden/{id}", () =>
        {
            var trigger = Enum.Parse<HandoverTrigger>(c.GetProperty("trigger").GetString()!);
            var mode = Enum.Parse<HandoverMode>(c.GetProperty("mode").GetString()!);
            var now = c.GetProperty("nowEpochSec").GetInt64();
            var selfIp = c.GetProperty("selfIp").GetString();
            var selfMac = c.GetProperty("selfMac").GetString();
            var prot = c.GetProperty("protectedMacs").EnumerateArray().Select(x => x.GetString()!).ToHashSet();
            var pre = c.GetProperty("preemptibleRules").EnumerateArray().Select(x => new PreemptibleRule(
                x.GetProperty("mac").GetString()!,
                x.GetProperty("priority").GetInt32(),
                x.TryGetProperty("alias", out var al) ? al.GetString() ?? "" : ""
            )).ToList();
            var online = c.GetProperty("onlineDevices").EnumerateArray().Select(x => new OnlineDevice(
                Mac: x.GetProperty("mac").GetString()!,
                Ip: x.GetProperty("ip").GetString()!,
                LoginTimeEpochSec: x.GetProperty("loginTimeEpochSec").GetInt64()
            )).ToList();
            var st = c.GetProperty("state");
            var state = new HandoverState(
                st.GetProperty("lastSelfKickEpochSec").ValueKind == JsonValueKind.Null ? null : st.GetProperty("lastSelfKickEpochSec").GetInt64(),
                st.GetProperty("recentKickConflictCount").GetInt32(),
                st.GetProperty("cooldownUntilEpochSec").ValueKind == JsonValueKind.Null ? null : st.GetProperty("cooldownUntilEpochSec").GetInt64()
            );

            var decision = engine.Decide(trigger, mode, now, selfIp, selfMac, prot, pre, online, state);
            var exp = c.GetProperty("expected");
            AssertEq(Enum.Parse<HandoverAction>(exp.GetProperty("action").GetString()!), decision.Action, "action");
            var expMac = exp.GetProperty("targetMac").ValueKind == JsonValueKind.Null ? null : exp.GetProperty("targetMac").GetString();
            AssertEq(expMac, decision.TargetDevice?.Mac, "targetMac");
            if (exp.TryGetProperty("cooldownUntilEpochSec", out var ecd) && ecd.ValueKind != JsonValueKind.Null)
                AssertEq(ecd.GetInt64(), decision.NextState.CooldownUntilEpochSec, "cooldownUntil");
            if (exp.TryGetProperty("cooldownCleared", out var ecc))
                AssertEq(ecc.GetBoolean(), decision.CooldownCleared, "cooldownCleared");
        });
    }
}

Console.WriteLine("=== 2. STRICT vs PERSONAL_SEAMLESS, Protocol, Crypto & Sync Codec Tests ===");

Check("STRICT never auto-kicks [移动] mobile device; PERSONAL_SEAMLESS kicks it and protects PC", () =>
{
    var pc = new OnlineDevice("112233445566", "172.17.28.85", 0, "uuid-pc", "[保护]MyPC", OnlineDuration: "2时10分0秒", OnlineDurationSec: XtuSelfServiceClient.ParseDurationSeconds("2时10分0秒"));
    var pad = new OnlineDevice("998877665544", "172.25.224.47", 0, "uuid-pad", "[移动]Redmi", OnlineDuration: "0时15分0秒", OnlineDurationSec: XtuSelfServiceClient.ParseDurationSeconds("0时15分0秒"));

    var dStrict = engine.Decide(HandoverTrigger.USER_MANUAL, HandoverMode.STRICT, 10000, "172.25.227.85", "aabbccddeeff", new HashSet<string>(), [], [pc, pad], new HandoverState(), protectLongestOnlineFallback: true);
    AssertEq(HandoverAction.NOTIFY_MANUAL_SELECTION, dStrict.Action, "STRICT must prompt");

    var dSeamless = engine.Decide(HandoverTrigger.USER_MANUAL, HandoverMode.PERSONAL_SEAMLESS, 10000, "172.25.227.85", "aabbccddeeff", new HashSet<string>(), [], [pc, pad], new HandoverState(), protectLongestOnlineFallback: true);
    AssertEq(HandoverAction.KICK_AND_RETRY, dSeamless.Action, "PERSONAL_SEAMLESS auto-kicks mobile");
    AssertEq("uuid-pad", dSeamless.TargetDevice?.SessionKey, "must kick pad, not PC");
});

Check("Cookie jar preserves dual-path SESSION cookies & promotes JSESSIONID", () =>
{
    var jar = new PortalCookieJar();
    jar.StoreFromResponse("https://zz.xtu.edu.cn/eportal/index.jsp", new HttpResponse(302, new() { ["Set-Cookie"] = ["JSESSIONID=abc123; Path=/eportal"] }));
    jar.PromoteJSessionIdToRoot("zz.xtu.edu.cn");
    AssertEq("JSESSIONID=abc123", jar.BuildCookieHeader("https://zz.xtu.edu.cn/api/aggregation/portal/portalAuthen/login"));

    var jar2 = new PortalCookieJar();
    jar2.StoreFromResponse("https://zz.xtu.edu.cn/self/index", new HttpResponse(302, new() { ["Set-Cookie"] = ["SESSION=root-sid; Path=/"] }));
    jar2.StoreFromResponse("https://zz.xtu.edu.cn/cas-sso/login", new HttpResponse(200, new() { ["Set-Cookie"] = ["SESSION=cas-sid; Path=/cas-sso/"] }));
    AssertEq("SESSION=cas-sid; SESSION=root-sid", jar2.BuildCookieHeader("https://zz.xtu.edu.cn/cas-sso/login?service=x"));
    AssertEq("SESSION=root-sid", jar2.BuildCookieHeader("https://zz.xtu.edu.cn/sam/api/userself/devices"));
});

Check("ParseOnlineDevices parses bindNoSense + noSenseUuid cleanly", () =>
{
    var json = """{"code":200,"data":{"onlineDevices":[{"deviceName":"[保护]宿舍电脑","userMac":"E0-0A-F6-93-89-E9","userIpv4":"172.17.28.85","onlineDuration":"1时5分2秒","onlineUserUuid":"u1","currentDevice":true,"bindNoSense":true,"noSenseUuid":"ns-1"}]}}""";
    var list = XtuSelfServiceClient.ParseOnlineDevicesResponse(json)!;
    AssertEq(1, list.Count);
    AssertEq(true, list[0].IsServerTaggedProtected);
    AssertEq(true, list[0].BindNoSense);
    AssertEq("ns-1", list[0].NoSenseUuid);
    AssertEq(3902L, list[0].OnlineDurationSec);
});

Check("ConfigSyncCodec round-trips identically to Android format (XTUNG1:)", () =>
{
    var code = ConfigSyncCodec.Encode(new SyncPayload(HandoverMode.PERSONAL_SEAMLESS, ["E0:0A:F6:93:89:E9"], [new PreemptibleRule("aa-bb-cc-dd-ee-ff", 10, "Phone")]));
    AssertEq(true, code.StartsWith("XTUNG1:"));
    var decoded = ConfigSyncCodec.Decode(code)!;
    AssertEq(HandoverMode.PERSONAL_SEAMLESS, decoded.Mode);
    AssertEq(true, decoded.ProtectedMacs.Contains("e00af69389e9"));
    AssertEq(1, decoded.PreemptibleRules.Count);
});

Check("Desensitizer masks student ID, password, private IP and MAC", () =>
{
    var masked = Desensitizer.MaskText("user=202305010123 pwd=SuperSecret! ip=172.17.28.85 mac=E0:0A:F6:93:89:E9", "202305010123", "SuperSecret!");
    AssertEq(false, masked.Contains("SuperSecret!"));
    AssertEq(false, masked.Contains("202305010123"));
    AssertEq(true, masked.Contains("172.17.*.*.85"));
});

Check("ReleaseUpdateParser compares semver and picks Windows zip asset with SHA-256", () =>
{
    AssertEq(true, XtuNetGuard.Core.Update.ReleaseUpdateParser.IsNewer("1.0.0", "v1.0.1"));
    AssertEq(true, XtuNetGuard.Core.Update.ReleaseUpdateParser.IsNewer("1.2.2", "v1.2.10"));
    AssertEq(false, XtuNetGuard.Core.Update.ReleaseUpdateParser.IsNewer("1.0.0", "v1.0.0"));
    var json = """{"tag_name":"v1.1.0","name":"v1.1.0","body":"修复若干问题","html_url":"https://github.com/Darry-cpu/xtu-net-guard/releases/tag/v1.1.0","assets":[{"name":"XTU-Net-Guard-v1.1.0-Windows-x64.zip","size":1008833,"digest":"sha256:ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789","browser_download_url":"https://github.com/Darry-cpu/xtu-net-guard/releases/download/v1.1.0/win.zip"}]}""";
    var info = XtuNetGuard.Core.Update.ReleaseUpdateParser.ParseGithubLatestRelease(json, ".zip")!;
    AssertEq("v1.1.0", info.TagName);
    AssertEq(true, info.DownloadUrl.EndsWith("win.zip"));
    AssertEq("abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789", info.Sha256);
    AssertEq(1008833L, info.SizeBytes);
});

Check("ReleaseUpdateParser parses update.json manifest, enforces repo URL guardrail, and plans multi-mirror candidates", () =>
{
    const string validSha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    var manifest = $$"""
        {
          "schemaVersion": 1,
          "tagName": "v1.0.6",
          "title": "XTU Net Guard v1.0.6",
          "notes": "国内多节点加速更新",
          "htmlUrl": "https://github.com/Darry-cpu/xtu-net-guard/releases/tag/v1.0.6",
          "mirrorPrefixes": ["https://custom.mirror.example", "https://v6.gh-proxy.org/"],
          "windows": {
            "url": "https://github.com/Darry-cpu/xtu-net-guard/releases/download/v1.0.6/XTU-Net-Guard-v1.0.6-Windows-x64.zip",
            "sha256": "{{validSha}}",
            "sizeBytes": 1024000,
            "domesticUrls": ["https://cnb.cool/darry/xtu-net-guard/-/releases/download/v1.0.6/win.zip"]
          }
        }
        """;
    var info = XtuNetGuard.Core.Update.ReleaseUpdateParser.ParseUpdateManifest(manifest, "windows")!;
    AssertEq("v1.0.6", info.TagName);
    AssertEq(validSha, info.Sha256);
    AssertEq(1, info.DomesticUrls!.Count);

    var candidates = XtuNetGuard.Core.Update.ReleaseUpdateParser.BuildDownloadCandidates(info);
    AssertEq(true, candidates[0].IsDomestic, "Domestic URL should rank first");
    AssertEq(true, candidates[1].Url.StartsWith("https://custom.mirror.example/https://github.com/"));
    AssertEq(info.DownloadUrl, candidates[^1].Url, "Direct GitHub fallback should be last");
    AssertEq(candidates.Select(c => c.Url).Distinct().Count(), candidates.Count, "No duplicate candidate URLs");

    var evil = manifest.Replace("https://github.com/Darry-cpu/xtu-net-guard/releases/download/", "https://evil.example.com/");
    AssertEq(true, XtuNetGuard.Core.Update.ReleaseUpdateParser.ParseUpdateManifest(evil, "windows") is null, "Evil URL must be rejected");

    var noSha = manifest.Replace(validSha, "");
    var noShaInfo = XtuNetGuard.Core.Update.ReleaseUpdateParser.ParseUpdateManifest(noSha, "windows")!;
    AssertEq(0, noShaInfo.DomesticUrls!.Count, "Domestic URLs require valid SHA-256");
    var noShaCandidates = XtuNetGuard.Core.Update.ReleaseUpdateParser.BuildDownloadCandidates(noShaInfo);
    AssertEq(1, noShaCandidates.Count, "Third-party mirrors require valid SHA-256");
    AssertEq(noShaInfo.DownloadUrl, noShaCandidates[0].Url, "Fallback must be direct official GitHub URL");

    var manifestCandidates = XtuNetGuard.Core.Update.ReleaseUpdateParser.BuildManifestCandidates();
    AssertEq(true, manifestCandidates.Count >= 2);
    AssertEq(XtuNetGuard.Core.Update.ReleaseUpdateParser.RawManifestUrl, manifestCandidates[^1].Url);
});

Check("HandoverEngine never mixes onlineDurationSec with epoch timestamps when duration is partially missing", () =>
{
    var olderNoDuration = new OnlineDevice("112233445566", "172.25.224.10", 1_700_000_000L, OnlineDurationSec: -1L);
    var newerWithDuration = new OnlineDevice("998877665544", "172.25.224.20", 1_700_007_200L, OnlineDurationSec: 7_200L);
    var decision = engine.Decide(
        HandoverTrigger.USER_MANUAL,
        HandoverMode.PERSONAL_SEAMLESS,
        1_700_010_000L,
        "172.25.227.85",
        "aabbccddeeff",
        new HashSet<string>(),
        [],
        [olderNoDuration, newerWithDuration],
        new HandoverState(),
        protectLongestOnlineFallback: true);
    AssertEq("112233445566", decision.TargetDevice?.Mac, "must compare loginTimeEpochSec consistently");
});

Console.WriteLine("=== 3. Windows Campus Network Detection Matrix Tests ===");

Check("Android 13-15 phone hotspot (10.35.99.229/24, GW==DNS, non-XTU SSID) is rejected as EXTERNAL_WIFI_ONLINE", () =>
{
    var mock = new MockTransport(url => url.Contains("connecttest.txt")
        ? new HttpResponse(200, new(), PortalClient.ExpectMsftBody)
        : url.Contains("172.16.0.32")
            ? throw new TimeoutException("unreachable")
            : new HttpResponse(200, new(), """{"code":200,"data":"https://zz.xtu.edu.cn/cas-sso"}"""));
    var client = new PortalClient(mock);
    var ctx = new CampusNetworkContext(
        LocalIpv4: "10.35.99.229",
        IsMetered: false,
        IsWifi: true,
        ProfileName: "OPPO Find X9s Pro  15",
        GatewayIpv4: "10.35.99.243",
        DnsServers: ["10.35.99.243"],
        PrefixLength: 24);
    var res = client.Probe(networkContext: ctx, verifyCampusIfOnline: true);
    AssertEq(ProbeStatus.EXTERNAL_WIFI_ONLINE, res.Status, "Android hotspot must NOT be treated as XTU");
});

Check("External home/cafe Wi-Fi with non-XTU SSID (even on 10.x or 172.16.x) is rejected when 172.16.0.32 unreachable", () =>
{
    var mock = new MockTransport(url => url.Contains("connecttest.txt")
        ? new HttpResponse(200, new(), PortalClient.ExpectMsftBody)
        : url.Contains("172.16.0.32")
            ? throw new TimeoutException("unreachable")
            : new HttpResponse(200, new(), """{"code":200,"data":"https://zz.xtu.edu.cn/cas-sso"}"""));
    var client = new PortalClient(mock);
    var ctx = new CampusNetworkContext(
        LocalIpv4: "172.16.5.42",
        IsMetered: false,
        IsWifi: true,
        ProfileName: "Starbucks_5G",
        GatewayIpv4: "172.16.5.1",
        DnsServers: ["223.5.5.5"],
        PrefixLength: 24);
    var res = client.Probe(networkContext: ctx, verifyCampusIfOnline: true);
    AssertEq(ProbeStatus.EXTERNAL_WIFI_ONLINE, res.Status, "External Wi-Fi must NOT be treated as XTU");
});

Check("Real XTU-STUDENT Wi-Fi is recognized as XTU_ONLINE even when Windows Metered connection is enabled", () =>
{
    var mock = new MockTransport(url => url.Contains("connecttest.txt")
        ? new HttpResponse(200, new(), PortalClient.ExpectMsftBody)
        : new HttpResponse(200, new(), """{"code":200,"data":"https://zz.xtu.edu.cn/cas-sso"}"""));
    var client = new PortalClient(mock);
    var ctx = new CampusNetworkContext(
        LocalIpv4: "172.25.225.68",
        IsMetered: true,
        IsWifi: true,
        ProfileName: "XTU-STUDENT",
        GatewayIpv4: "172.25.240.1",
        DnsServers: ["114.114.114.114", "8.8.8.8"],
        PrefixLength: 20);
    var res = client.Probe(networkContext: ctx, verifyCampusIfOnline: true);
    AssertEq(ProbeStatus.XTU_ONLINE, res.Status, "XTU-STUDENT with Windows Metered=true should still be XTU_ONLINE");
});

Check("Real XTU-STUDENT Wi-Fi is recognized as XTU_ONLINE when direct portal is reachable", () =>
{
    var mock = new MockTransport(url => url.Contains("connecttest.txt")
        ? new HttpResponse(200, new(), PortalClient.ExpectMsftBody)
        : new HttpResponse(200, new(), """{"code":200,"data":"https://zz.xtu.edu.cn/cas-sso"}"""));
    var client = new PortalClient(mock);
    var ctx = new CampusNetworkContext(
        LocalIpv4: "172.25.224.47",
        IsMetered: false,
        IsWifi: true,
        ProfileName: "XTU-STUDENT",
        GatewayIpv4: "172.25.224.1",
        DnsServers: ["202.197.224.2"],
        PrefixLength: 20);
    var res = client.Probe(networkContext: ctx, verifyCampusIfOnline: true);
    AssertEq(ProbeStatus.XTU_ONLINE, res.Status, "XTU-STUDENT should be XTU_ONLINE");
});

Check("Dorm Wi-Fi router behind XTU wall port (192.168.1.x) is recognized when 172.16.0.32 responds as XTU", () =>
{
    var mock = new MockTransport(url => url.Contains("connecttest.txt")
        ? new HttpResponse(200, new(), PortalClient.ExpectMsftBody)
        : url.Contains("172.16.0.32")
            ? new HttpResponse(302, new() { ["Location"] = ["https://zz.xtu.edu.cn/eportal/index.jsp"] })
            : new HttpResponse(200, new(), """{"code":200,"data":"https://zz.xtu.edu.cn/cas-sso"}"""));
    var client = new PortalClient(mock);
    var ctx = new CampusNetworkContext(
        LocalIpv4: "192.168.1.105",
        IsMetered: false,
        IsWifi: true,
        ProfileName: "Dorm402_5G",
        GatewayIpv4: "192.168.1.1",
        DnsServers: ["192.168.1.1"],
        PrefixLength: 24);
    var res = client.Probe(networkContext: ctx, verifyCampusIfOnline: true);
    AssertEq(ProbeStatus.XTU_ONLINE, res.Status, "Dorm router reaching 172.16.0.32 should be XTU_ONLINE");
});

Check("XTU Dorm Wired Ethernet (172.17.28.85, ProfileName='网络') is recognized as XTU_ONLINE", () =>
{
    var mock = new MockTransport(url => url.Contains("connecttest.txt")
        ? new HttpResponse(200, new(), PortalClient.ExpectMsftBody)
        : new HttpResponse(200, new(), """{"code":200,"data":"https://zz.xtu.edu.cn/cas-sso"}"""));
    var client = new PortalClient(mock);
    var ctx = new CampusNetworkContext(
        LocalIpv4: "172.17.28.85",
        IsMetered: false,
        IsWifi: false,
        ProfileName: "网络",
        GatewayIpv4: "172.17.28.1",
        DnsServers: ["202.197.224.2"],
        PrefixLength: 22);
    var res = client.Probe(networkContext: ctx, verifyCampusIfOnline: true);
    AssertEq(ProbeStatus.XTU_ONLINE, res.Status, "Dorm wired Ethernet should be XTU_ONLINE");
});

Check("TUN Fake-IP 198.18.0.1 is flagged as virtual/fake IP", () =>
{
    AssertEq(true, PortalClient.IsFakeOrVirtualIp("198.18.0.1"));
    AssertEq(true, PortalClient.IsFakeOrVirtualIp("198.19.12.34"));
    AssertEq(false, PortalClient.IsLikelyXtuCampusSubnet("198.18.0.1"));
});

Console.WriteLine($"\nSummary: {passed} passed, {failed} failed.");
return failed == 0 ? 0 : 1;

sealed class MockTransport(Func<string, HttpResponse> handler) : IHttpTransport
{
    public HttpResponse Execute(HttpRequest request) => handler(request.Url);
}
