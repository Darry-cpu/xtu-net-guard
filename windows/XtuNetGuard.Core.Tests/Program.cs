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

Console.WriteLine($"\nSummary: {passed} passed, {failed} failed.");
return failed == 0 ? 0 : 1;
