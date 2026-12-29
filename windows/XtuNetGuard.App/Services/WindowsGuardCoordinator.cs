using Microsoft.Win32;
using System.Net.NetworkInformation;
using XtuNetGuard.Core.Handover;
using XtuNetGuard.Core.Models;
using XtuNetGuard.Core.Protocol;
using XtuNetGuard.Core.Util;

namespace XtuNetGuard.App.Services;

public enum GuardUiState
{
    IDLE,
    WORKING,
    ONLINE,
    EXTERNAL_WIFI,
    PORTAL_REQUIRED,
    COOLDOWN,
    HARD_FUSE,
    OFFLINE
}

public sealed record GuardSnapshot(
    GuardUiState UiState,
    string Title,
    string Detail,
    long? CooldownUntilEpochSec = null,
    List<OnlineDevice>? ManualSelectDevices = null
);

public sealed record ConnectOutcome(
    GuardSnapshot Snapshot,
    CasCaptchaChallenge? CaptchaChallenge = null
);

public sealed class WindowsGuardCoordinator : IDisposable
{
    private readonly DpapiSecureStore _secure;
    private readonly SettingsStore _settings;
    private readonly MonthlyTrafficStore _traffic;
    private readonly DirectHttpTransport _transport = new(bindToPhysicalNic: true);
    private readonly DirectHttpTransport _systemTransport = new(bindToPhysicalNic: false);
    private readonly HandoverEngine _handover = new();
    private readonly SemaphoreSlim _mutex = new(1, 1);

    private readonly System.Threading.Timer _bgTimer;
    private readonly CancellationTokenSource _disposeCts = new();
    private int _bgTickCount;
    private int _bgTickRunning;
    private int _networkChangeGen;
    private volatile bool _hardFuseActive;
    private volatile bool _disposed;
    private string _hardFuseReason = "";

    public void ClearHardFuse()
    {
        _hardFuseActive = false;
        _hardFuseReason = "";
    }

    public GuardSnapshot CurrentSnapshot { get; private set; }
    public List<OnlineDevice> OnlineDevices { get; private set; } = new();

    public event Action<GuardSnapshot>? SnapshotChanged;
    public event Action<List<OnlineDevice>>? OnlineDevicesChanged;
    public event Action<string, string>? AlertRaised;

    public WindowsGuardCoordinator(DpapiSecureStore secure, SettingsStore settings, MonthlyTrafficStore traffic)
    {
        _secure = secure;
        _settings = settings;
        _traffic = traffic;
        CurrentSnapshot = new GuardSnapshot(
            GuardUiState.IDLE,
            settings.Current.LastStatusTitle,
            settings.Current.LastStatusDetail,
            settings.Current.CooldownUntilEpochSec);

        // Kick off initial Windows SRUM monthly campus traffic calibration in background
        _traffic.TriggerSrumRefreshAsync(force: true);

        // Background 60s probe + 240s heartbeat + monthly traffic checkpoint
        _bgTimer = new System.Threading.Timer(_ => _ = RunBackgroundTickAsync(), null, TimeSpan.FromSeconds(30), TimeSpan.FromSeconds(60));
        SystemEvents.PowerModeChanged += OnPowerModeChanged;
        NetworkChange.NetworkAddressChanged += OnNetworkAddressChanged;
    }

    private void OnPowerModeChanged(object sender, PowerModeChangedEventArgs e)
    {
        if (_disposed || _hardFuseActive) return;
        if (e.Mode == PowerModes.Resume && _settings.Current.AutoReconnectOnWake)
        {
            _settings.AppendMaskedLog("检测到 Windows 休眠唤醒，延迟 3 秒自动检测并恢复校园网");
            _ = Task.Run(async () =>
            {
                try
                {
                    await Task.Delay(3000, _disposeCts.Token);
                    if (_disposed || _hardFuseActive) return;
                    await ConnectAsync(HandoverTrigger.FOREGROUND_SCREEN_ON);
                }
                catch { }
            });
        }
    }

    private void OnNetworkAddressChanged(object? sender, EventArgs e)
    {
        if (_disposed) return;
        WindowsNetworkProfileReader.InvalidateCache();
        var gen = Interlocked.Increment(ref _networkChangeGen);
        _ = Task.Run(async () =>
        {
            try
            {
                await Task.Delay(1500, _disposeCts.Token);
                // Debounce rapid DHCP/adapter bursts so we only probe once after network settles
                if (_disposed || Volatile.Read(ref _networkChangeGen) != gen) return;
                var snap = await ProbeOnlyAsync();
                if (!_disposed && !_hardFuseActive && snap.UiState == GuardUiState.PORTAL_REQUIRED && _secure.LoadCredentials() is not null)
                    await ConnectAsync(HandoverTrigger.FOREGROUND_SCREEN_ON);
            }
            catch { }
        });
    }

    private async Task RunBackgroundTickAsync()
    {
        if (_disposed) return;
        if (Interlocked.CompareExchange(ref _bgTickRunning, 1, 0) != 0) return;
        var tick = Interlocked.Increment(ref _bgTickCount);
        try
        {
            var snap = await ProbeOnlyAsync();
            if (_disposed) return;
            if (!_hardFuseActive && snap.UiState == GuardUiState.PORTAL_REQUIRED && _secure.LoadCredentials() is not null)
            {
                await ConnectAsync(HandoverTrigger.FOREGROUND_SCREEN_ON);
            }
            else if (snap.UiState == GuardUiState.ONLINE && _settings.Current.HeartbeatEnabled && tick % 4 == 0)
            {
                await SendHeartbeatAsync();
            }
        }
        catch { }
        finally
        {
            Volatile.Write(ref _bgTickRunning, 0);
        }
    }

    private XtuSelfServiceClient BuildSelfClient()
    {
        var jar = new PortalCookieJar();
        jar.RestoreFromJson(_secure.LoadSelfCookies());
        return new XtuSelfServiceClient(new FallbackHttpTransport(_transport, _systemTransport), jar);
    }

    private void PersistSelfCookies(XtuSelfServiceClient client)
    {
        var json = client.CookieJar.ToJsonString();
        if (json.Length > 2) _secure.SaveSelfCookies(json);
    }

    private void SyncServerProtectedDevices(List<OnlineDevice> devices)
    {
        var liveUuids = devices.Select(d => d.SessionKey).Where(s => !string.IsNullOrWhiteSpace(s)).ToHashSet();
        var liveProtectedIps = devices
            .Where(x => x.IsServerTaggedProtected && !string.IsNullOrWhiteSpace(x.Ip))
            .Select(x => x.Ip)
            .ToHashSet(StringComparer.Ordinal);
        _settings.Update(d =>
        {
            // Prune stale session keys and dynamic DHCP IPs against live online devices
            d.ProtectedSessionKeys = d.ProtectedSessionKeys.Where(liveUuids.Contains).ToHashSet(StringComparer.Ordinal);
            d.ProtectedIps = d.ProtectedIps.Where(ip => liveProtectedIps.Contains(ip) || devices.Any(dev => dev.Ip == ip && d.ProtectedSessionKeys.Contains(dev.SessionKey))).ToHashSet(StringComparer.Ordinal);
            foreach (var dev in devices.Where(x => x.IsServerTaggedProtected))
            {
                if (!string.IsNullOrWhiteSpace(dev.Mac)) d.ProtectedMacs.Add(MacNormalizer.Normalize(dev.Mac));
                if (!string.IsNullOrWhiteSpace(dev.SessionKey)) d.ProtectedSessionKeys.Add(dev.SessionKey);
                if (!string.IsNullOrWhiteSpace(dev.Ip)) d.ProtectedIps.Add(dev.Ip);
            }
        });
    }

    /// <summary>
    /// PC Post-Login Hygiene: automatically tags this Windows PC as `[保护] &lt;PCName&gt;` on XTU server
    /// so your Android phones/tablets recognize and protect it during multi-device handovers!
    /// </summary>
    private void SchedulePcAutoProtectTag(string studentId, string password)
    {
        if (_disposed || !_settings.Current.AutoProtectThisPc) return;
        _ = Task.Run(async () =>
        {
            try
            {
                await Task.Delay(1200, _disposeCts.Token);
                if (_disposed) return;
                var self = BuildSelfClient();
                var res = self.ListOnlineDevices(studentId, password);
                PersistSelfCookies(self);
                if (!res.IsSuccess || res.Data is null) return;
                OnlineDevices = res.Data;
                OnlineDevicesChanged?.Invoke(res.Data);
                SyncServerProtectedDevices(res.Data);

                var nic = DirectHttpTransport.DetectActivePhysicalNic();
                var me = res.Data.FirstOrDefault(d => d.IsCurrentDevice)
                         ?? res.Data.FirstOrDefault(d => nic is not null && !string.IsNullOrWhiteSpace(nic.Ipv4) && d.Ip == nic.Ipv4);
                if (me is not null)
                {
                    _settings.Update(s =>
                    {
                        if (!string.IsNullOrWhiteSpace(me.Mac)) s.ProtectedMacs.Add(MacNormalizer.Normalize(me.Mac));
                        if (!string.IsNullOrWhiteSpace(me.SessionKey)) s.ProtectedSessionKeys.Add(me.SessionKey);
                        if (!string.IsNullOrWhiteSpace(me.Ip)) s.ProtectedIps.Add(me.Ip);
                    });
                    if (!me.IsServerTaggedProtected)
                    {
                        var pcLabel = Environment.MachineName;
                        var ok = self.TagDeviceProtectedOnServer(me, true, pcLabel);
                        PersistSelfCookies(self);
                        _settings.AppendMaskedLog($"已自动将本电脑标记为 [保护]{pcLabel}（云端同步={ok}）", studentId, password);
                    }
                }
            }
            catch { }
        });
    }

    public async Task<GuardSnapshot> ProbeOnlyAsync()
    {
        if (_disposed) return CurrentSnapshot;
        bool acquired = false;
        try { await _mutex.WaitAsync(_disposeCts.Token); acquired = true; }
        catch { return CurrentSnapshot; }
        try
        {
            if (_disposed) return CurrentSnapshot;
            return await Task.Run(() =>
            {
                var nic = DirectHttpTransport.DetectActivePhysicalNic();
                if (nic is null)
                    return Publish(GuardUiState.OFFLINE, "未检测到校园网卡", "请确认网线或 XTU-STUDENT Wi-Fi 已连接", nic);

                var portal = new PortalClient(_transport);
                var res = portal.Probe(networkContext: nic.ToCampusContext(), verifyCampusIfOnline: true);
                var profileTag = !string.IsNullOrWhiteSpace(nic.ProfileName) ? $" · {nic.ProfileName}" : "";
                return res.Status switch
                {
                    ProbeStatus.XTU_ONLINE =>
                        Publish(GuardUiState.ONLINE, "湘大校园网已连通", $"{nic.Name} ({nic.Ipv4}){profileTag} 外网畅通", nic),
                    ProbeStatus.EXTERNAL_WIFI_ONLINE =>
                        Publish(GuardUiState.EXTERNAL_WIFI, "非湘大校园网", string.IsNullOrWhiteSpace(res.Detail) ? "当前连的是校外网络或手机热点，保持静默" : res.Detail, nic),
                    ProbeStatus.XTU_PORTAL_REQUIRED when _hardFuseActive =>
                        Publish(GuardUiState.HARD_FUSE, "账号或余额异常（已熔断防锁号）", string.IsNullOrWhiteSpace(_hardFuseReason) ? "请核对账号密码后手动点击连网" : _hardFuseReason, nic),
                    ProbeStatus.XTU_PORTAL_REQUIRED =>
                        Publish(GuardUiState.PORTAL_REQUIRED, "湘大校园网 · 待登录", $"点一下「一键连网」即可上网{profileTag}", nic),
                    ProbeStatus.OTHER_PORTAL =>
                        Publish(GuardUiState.EXTERNAL_WIFI, "校外认证网络", "检测到非湘大认证门户，保持静默", nic),
                    _ =>
                        Publish(GuardUiState.OFFLINE, "网络不可达", res.Detail, nic)
                };
            });
        }
        finally { if (acquired) SafeReleaseMutex(); }
    }

    public async Task<SelfServiceResult<List<OnlineDevice>>> FetchOnlineDevicesAsync(
        string captchaCode = "", CasCaptchaChallenge? pending = null)
    {
        var creds = _secure.LoadCredentials();
        if (creds is null)
            return new SelfServiceResult<List<OnlineDevice>>(SelfServiceStatus.Failure, Message: "请先在「设置」中保存湘大学号与校园网密码");

        return await Task.Run(() =>
        {
            var nic = DirectHttpTransport.DetectActivePhysicalNic(includeProfileMetadata: false);
            var self = BuildSelfClient();
            var res = self.ListOnlineDevices(creds.StudentId, creds.Password, captchaCode, pending);
            PersistSelfCookies(self);
            if (res.IsSuccess && res.Data is not null)
            {
                var list = res.Data;
                if (nic is not null && !string.IsNullOrWhiteSpace(nic.Ipv4) && !list.Any(d => d.IsCurrentDevice))
                {
                    list = list.Select(d => d.Ip == nic.Ipv4 ? d with { IsCurrentDevice = true } : d).ToList();
                    res = res with { Data = list };
                }
                OnlineDevices = list;
                SyncServerProtectedDevices(list);
                OnlineDevicesChanged?.Invoke(list);
                var protCount = list.Count(d => d.IsServerTaggedProtected);
                var mabCount = list.Count(d => d.BindNoSense);
                _settings.AppendMaskedLog($"已刷新在线设备：在线 {list.Count} 台（云端保护={protCount}，已开无感={mabCount}）", creds.StudentId, creds.Password);
            }
            return res;
        });
    }

    public async Task<SelfServiceResult<List<OnlineDevice>>> KickDeviceAsync(OnlineDevice device)
    {
        var creds = _secure.LoadCredentials();
        if (creds is null)
            return new SelfServiceResult<List<OnlineDevice>>(SelfServiceStatus.Failure, Message: "未配置校园网账号");

        return await Task.Run(async () =>
        {
            var nic = DirectHttpTransport.DetectActivePhysicalNic();
            var isSelf = device.IsCurrentDevice || (nic is not null && device.Ip == nic.Ipv4);

            var self = BuildSelfClient();
            var auth = self.EnsureAuthenticated(creds.StudentId, creds.Password);
            if (!auth.IsSuccess)
            {
                PersistSelfCookies(self);
                return new SelfServiceResult<List<OnlineDevice>>(auth.Status, null, auth.Challenge, auth.Message);
            }
            var k = self.KickDevice(device);
            if (!k.IsSuccess)
            {
                PersistSelfCookies(self);
                return new SelfServiceResult<List<OnlineDevice>>(k.Status, null, k.Challenge, k.Message);
            }

            if (isSelf) _traffic.FlushAndMarkOffline();
            _settings.AppendMaskedLog(isSelf ? $"已主动下线本机 {device.Ip}" : $"已提交下线指令 {device.CleanDisplayName} ({device.Ip})", creds.StudentId, creds.Password);
            if (isSelf)
            {
                _settings.Update(s => s.LastSessionId = "");
                Publish(GuardUiState.PORTAL_REQUIRED, "本机已主动下线", "湘大网关生效约需 30 秒，点「一键连网」可恢复", nic);
            }

            await Task.Delay(1500);
            var refreshed = self.ListOnlineDevices(creds.StudentId, creds.Password);
            PersistSelfCookies(self);
            if (refreshed.IsSuccess && refreshed.Data is not null)
            {
                OnlineDevices = refreshed.Data;
                OnlineDevicesChanged?.Invoke(refreshed.Data);
            }
            return refreshed;
        });
    }

    public async Task<bool> ToggleProtectDeviceAsync(OnlineDevice device, bool protect)
    {
        var creds = _secure.LoadCredentials();
        _settings.Update(s =>
        {
            var nm = MacNormalizer.Normalize(device.Mac);
            if (protect)
            {
                if (nm.Length == 12) s.ProtectedMacs.Add(nm);
                if (!string.IsNullOrWhiteSpace(device.SessionKey)) s.ProtectedSessionKeys.Add(device.SessionKey);
                if (!string.IsNullOrWhiteSpace(device.Ip)) s.ProtectedIps.Add(device.Ip);
            }
            else
            {
                if (nm.Length == 12) s.ProtectedMacs.Remove(nm);
                if (!string.IsNullOrWhiteSpace(device.SessionKey)) s.ProtectedSessionKeys.Remove(device.SessionKey);
                if (!string.IsNullOrWhiteSpace(device.Ip)) s.ProtectedIps.Remove(device.Ip);
            }
        });

        return await Task.Run(() =>
        {
            var self = BuildSelfClient();
            if (creds is not null)
            {
                var auth = self.EnsureAuthenticated(creds.StudentId, creds.Password);
                if (!auth.IsSuccess)
                {
                    PersistSelfCookies(self);
                    return false;
                }
            }
            var ok = self.TagDeviceProtectedOnServer(device, protect, device.IsCurrentDevice ? Environment.MachineName : null);
            PersistSelfCookies(self);
            _settings.AppendMaskedLog(protect ? $"已锁定保护在线会话 {device.Ip}（云端同步={ok}）" : $"已取消锁定保护 {device.Ip}");
            return ok;
        });
    }

    public async Task<SelfServiceResult<List<OnlineDevice>>> UnbindNoSenseAsync(OnlineDevice device)
    {
        var creds = _secure.LoadCredentials();
        if (creds is null)
            return new SelfServiceResult<List<OnlineDevice>>(SelfServiceStatus.Failure, Message: "未配置校园网账号");

        return await Task.Run(async () =>
        {
            var self = BuildSelfClient();
            var auth = self.EnsureAuthenticated(creds.StudentId, creds.Password);
            if (!auth.IsSuccess)
            {
                PersistSelfCookies(self);
                return new SelfServiceResult<List<OnlineDevice>>(auth.Status, null, auth.Challenge, auth.Message);
            }
            var u = self.UnbindNoSense(device.NoSenseUuid);
            if (!u.IsSuccess)
            {
                PersistSelfCookies(self);
                return new SelfServiceResult<List<OnlineDevice>>(u.Status, null, u.Challenge, u.Message);
            }
            _settings.AppendMaskedLog($"已关闭设备 {device.Ip} 的网关无感认证(MAB)", creds.StudentId, creds.Password);
            await Task.Delay(1000);
            var refreshed = self.ListOnlineDevices(creds.StudentId, creds.Password);
            PersistSelfCookies(self);
            if (refreshed.IsSuccess && refreshed.Data is not null)
            {
                OnlineDevices = refreshed.Data;
                SyncServerProtectedDevices(refreshed.Data);
                OnlineDevicesChanged?.Invoke(refreshed.Data);
            }
            return refreshed;
        });
    }

    public async Task<ConnectOutcome> ConnectAsync(
        HandoverTrigger trigger, string captchaCode = "", CasCaptchaChallenge? pending = null)
    {
        if (_disposed) return new ConnectOutcome(CurrentSnapshot);
        bool acquired = false;
        try { await _mutex.WaitAsync(_disposeCts.Token); acquired = true; }
        catch { return new ConnectOutcome(CurrentSnapshot); }
        try
        {
            if (_disposed) return new ConnectOutcome(CurrentSnapshot);
            var creds = _secure.LoadCredentials();
            if (creds is null)
            {
                var msg = _secure.CorruptionRecovered
                    ? "检测到系统密钥变更，请在「设置」重新保存学号和密码。"
                    : "请先在「设置」中保存湘大学号与校园网密码。";
                return new ConnectOutcome(Publish(GuardUiState.HARD_FUSE, "未配置校园网账号", msg, null));
            }

            if (trigger == HandoverTrigger.USER_MANUAL)
            {
                ClearHardFuse();
                var st = _settings.GetHandoverState();
                if (st.CooldownUntilEpochSec.HasValue)
                {
                    _settings.SaveHandoverState(st with { CooldownUntilEpochSec = null, RecentKickConflictCount = 0 });
                    _settings.AppendMaskedLog("用户主动连网，已解除冷却期", creds.StudentId, creds.Password);
                }
            }
            else if (_hardFuseActive)
            {
                return new ConnectOutcome(CurrentSnapshot);
            }

            var nic = DirectHttpTransport.DetectActivePhysicalNic();
            if (nic is null)
                return new ConnectOutcome(Publish(GuardUiState.OFFLINE, "未检测到校园网卡", "请先连接网线或 XTU-STUDENT Wi-Fi", null));

            Publish(GuardUiState.WORKING, "正在检测校园网...", "正在直连物理网卡探测认证状态", nic);

            var jar = new PortalCookieJar();
            var portal = new PortalClient(_transport, jar);
            var probe = await Task.Run(() => portal.Probe(networkContext: nic.ToCampusContext(), verifyCampusIfOnline: true));

            if (probe.Status == ProbeStatus.XTU_ONLINE)
            {
                _settings.AppendMaskedLog("探测湘大校园网已在线，无需重复登录", creds.StudentId, creds.Password);
                SchedulePcAutoProtectTag(creds.StudentId, creds.Password);
                return new ConnectOutcome(Publish(GuardUiState.ONLINE, "湘大校园网已连通", $"{nic.Name} ({nic.Ipv4}) 外网畅通", nic));
            }
            if (probe.Status is ProbeStatus.EXTERNAL_WIFI_ONLINE or ProbeStatus.OTHER_PORTAL)
                return new ConnectOutcome(Publish(GuardUiState.EXTERNAL_WIFI, "非湘大校园网", probe.Detail, nic));
            if (probe.Status == ProbeStatus.OFFLINE)
                return new ConnectOutcome(Publish(GuardUiState.OFFLINE, "网络不可达", probe.Detail, nic));

            var qs = probe.QueryString ?? "";
            var portalBase = PortalAllowList.ExtractPortalBase(probe.RedirectUrl);
            var serviceOverride = string.IsNullOrWhiteSpace(_settings.Current.ServiceOverride) ? null : _settings.Current.ServiceOverride;

            // Pre-flight check before logging in
            var self = BuildSelfClient();
            var pre = await RunPreFlightHandoverAsync(trigger, portal, self, nic, qs, portalBase, serviceOverride, creds, captchaCode, pending);
            if (pre is not null) return pre;

            Publish(GuardUiState.WORKING, "正在认证湘大校园网...", "正在提交加密凭据", nic);
            _settings.AppendMaskedLog($"检测到湘大门户重定向，开始直连登录 ({portalBase})", creds.StudentId, creds.Password);
            var loginRes = await Task.Run(() => portal.Login(creds.StudentId, creds.Password, qs, serviceOverride, nic.Ipv4, nic.Mac, portalBase, autoLogin: true));
            _settings.AppendMaskedLog($"门户返回 outcome={loginRes.Outcome} code={loginRes.RawCode} msg={loginRes.Message}", creds.StudentId, creds.Password);

            if (loginRes.Outcome is LoginOutcome.SUCCESS or LoginOutcome.ALREADY_ONLINE)
            {
                if (!string.IsNullOrWhiteSpace(loginRes.SessionId))
                    _settings.Update(s => s.LastSessionId = loginRes.SessionId);
                var snap = await VerifyOnlineAfterLoginAsync(portal, nic, creds);
                if (snap.UiState == GuardUiState.ONLINE)
                    SchedulePcAutoProtectTag(creds.StudentId, creds.Password);
                return new ConnectOutcome(snap);
            }
            if (loginRes.IsHardFuse)
            {
                _hardFuseActive = true;
                _hardFuseReason = loginRes.Message;
                AlertRaised?.Invoke("校园网认证熔断", $"已暂停自动重试防锁号：{loginRes.Message}");
                return new ConnectOutcome(Publish(GuardUiState.HARD_FUSE, "账号或余额异常", loginRes.Message, nic));
            }
            if (loginRes.Outcome == LoginOutcome.MAX_DEVICES_EXCEEDED)
            {
                return await HandleMaxDevicesExceededAsync(trigger, portal, self, nic, qs, portalBase, serviceOverride, creds, captchaCode, pending);
            }
            return new ConnectOutcome(Publish(GuardUiState.PORTAL_REQUIRED, "登录未通过", string.IsNullOrWhiteSpace(loginRes.Message) ? "门户认证失败，请重试" : loginRes.Message, nic));
        }
        finally { if (acquired) SafeReleaseMutex(); }
    }

    public async Task<GuardSnapshot> KickDeviceAndConnectAsync(OnlineDevice target)
    {
        if (_disposed) return CurrentSnapshot;
        bool acquired = false;
        try { await _mutex.WaitAsync(_disposeCts.Token); acquired = true; }
        catch { return CurrentSnapshot; }
        try
        {
            if (_disposed) return CurrentSnapshot;
            ClearHardFuse();
            var creds = _secure.LoadCredentials();
            if (creds is null)
                return Publish(GuardUiState.HARD_FUSE, "未配置账号", "请先在「设置」中保存账号", null);
            var nic = DirectHttpTransport.DetectActivePhysicalNic();
            if (nic is null)
                return Publish(GuardUiState.OFFLINE, "未检测到网卡", "请检查网络连接", null);

            var jar = new PortalCookieJar();
            var portal = new PortalClient(_transport, jar);
            var probe = await Task.Run(() => portal.Probe(networkContext: nic.ToCampusContext(), verifyCampusIfOnline: true));
            if (probe.Status == ProbeStatus.XTU_ONLINE)
                return Publish(GuardUiState.ONLINE, "湘大校园网已连通", "外网探测通过", nic);
            if (probe.Status != ProbeStatus.XTU_PORTAL_REQUIRED)
                return Publish(GuardUiState.OFFLINE, "未检测到湘大门户", probe.Detail, nic);

            var qs = probe.QueryString ?? "";
            var portalBase = PortalAllowList.ExtractPortalBase(probe.RedirectUrl);
            var svc = string.IsNullOrWhiteSpace(_settings.Current.ServiceOverride) ? null : _settings.Current.ServiceOverride;
            var self = BuildSelfClient();
            var auth = await Task.Run(() => self.EnsureAuthenticated(creds.StudentId, creds.Password));
            PersistSelfCookies(self);
            if (!auth.IsSuccess)
                return Publish(GuardUiState.PORTAL_REQUIRED, "自助服务认证未通过", auth.Message, nic);
            return await KickAndLoginWithGatewayWaitAsync(target, portal, self, nic, qs, portalBase, svc, creds);
        }
        finally { if (acquired) SafeReleaseMutex(); }
    }

    private async Task<ConnectOutcome?> RunPreFlightHandoverAsync(
        HandoverTrigger trigger, PortalClient portal, XtuSelfServiceClient self, PhysicalNicInfo nic,
        string qs, string portalBase, string? serviceOverride, CampusCredentials creds,
        string captchaCode, CasCaptchaChallenge? pending)
    {
        var listRes = await Task.Run(() => self.ListOnlineDevices(creds.StudentId, creds.Password, captchaCode, pending));
        PersistSelfCookies(self);
        if (listRes.Status == SelfServiceStatus.CaptchaRequired && listRes.Challenge is not null)
        {
            if (_settings.Current.HandoverMode == HandoverMode.STRICT && trigger == HandoverTrigger.USER_MANUAL)
                return new ConnectOutcome(Publish(GuardUiState.PORTAL_REQUIRED, "请完成一次安全验证", "输入验证码后将按安全确认模式处理在线设备", nic), listRes.Challenge);
            return null;
        }
        if (!listRes.IsSuccess || listRes.Data is null) return null;

        OnlineDevices = listRes.Data;
        SyncServerProtectedDevices(listRes.Data);
        OnlineDevicesChanged?.Invoke(listRes.Data);
        if (listRes.Data.Count < 2) return null;

        var decision = _handover.Decide(
            trigger, _settings.Current.HandoverMode, DateTimeOffset.UtcNow.ToUnixTimeSeconds(),
            nic.Ipv4, PortalClient.ExtractQueryParam(qs, "mac") ?? nic.Mac,
            _settings.Current.ProtectedMacs, _settings.Current.PreemptibleRules,
            listRes.Data, _settings.GetHandoverState(),
            _settings.Current.ProtectedSessionKeys, _settings.Current.ProtectedIps,
            _settings.Current.ProtectLongestOnline);
        _settings.SaveHandoverState(decision.NextState);

        return decision.Action switch
        {
            HandoverAction.KICK_AND_RETRY when decision.TargetDevice is not null =>
                new ConnectOutcome(await KickAndLoginWithGatewayWaitAsync(decision.TargetDevice, portal, self, nic, qs, portalBase, serviceOverride, creds)),
            HandoverAction.HOLD_COOLDOWN or HandoverAction.ENTER_COOLDOWN =>
                new ConnectOutcome(Publish(GuardUiState.COOLDOWN, "防互踢冷却中", "多设备争抢名额，手动点击按钮可立即恢复", nic, decision.NextState.CooldownUntilEpochSec)),
            HandoverAction.NOTIFY_MANUAL_SELECTION =>
                NotifyManualSelection(listRes.Data, nic),
            _ => null
        };
    }

    private async Task<ConnectOutcome> HandleMaxDevicesExceededAsync(
        HandoverTrigger trigger, PortalClient portal, XtuSelfServiceClient self, PhysicalNicInfo nic,
        string qs, string portalBase, string? serviceOverride, CampusCredentials creds,
        string captchaCode, CasCaptchaChallenge? pending)
    {
        var listRes = await Task.Run(() => self.ListOnlineDevices(creds.StudentId, creds.Password, captchaCode, pending));
        PersistSelfCookies(self);
        if (listRes.Status == SelfServiceStatus.CaptchaRequired && listRes.Challenge is not null)
            return new ConnectOutcome(Publish(GuardUiState.PORTAL_REQUIRED, "请输入验证码以继续", listRes.Challenge.HintMessage, nic), listRes.Challenge);
        if (!listRes.IsSuccess || listRes.Data is null)
            return new ConnectOutcome(Publish(GuardUiState.PORTAL_REQUIRED, "设备已满 2 台", listRes.Message, nic));

        OnlineDevices = listRes.Data;
        SyncServerProtectedDevices(listRes.Data);
        OnlineDevicesChanged?.Invoke(listRes.Data);

        var decision = _handover.Decide(
            trigger, _settings.Current.HandoverMode, DateTimeOffset.UtcNow.ToUnixTimeSeconds(),
            nic.Ipv4, PortalClient.ExtractQueryParam(qs, "mac") ?? nic.Mac,
            _settings.Current.ProtectedMacs, _settings.Current.PreemptibleRules,
            listRes.Data, _settings.GetHandoverState(),
            _settings.Current.ProtectedSessionKeys, _settings.Current.ProtectedIps,
            _settings.Current.ProtectLongestOnline);
        _settings.SaveHandoverState(decision.NextState);

        return decision.Action switch
        {
            HandoverAction.KICK_AND_RETRY when decision.TargetDevice is not null =>
                new ConnectOutcome(await KickAndLoginWithGatewayWaitAsync(decision.TargetDevice, portal, self, nic, qs, portalBase, serviceOverride, creds)),
            HandoverAction.HOLD_COOLDOWN or HandoverAction.ENTER_COOLDOWN =>
                new ConnectOutcome(Publish(GuardUiState.COOLDOWN, "防互踢冷却中", "手动点按钮可立即恢复", nic, decision.NextState.CooldownUntilEpochSec)),
            _ => NotifyManualSelection(listRes.Data, nic)
        };
    }

    private ConnectOutcome NotifyManualSelection(List<OnlineDevice> devices, PhysicalNicInfo nic)
    {
        var isStrict = _settings.Current.HandoverMode == HandoverMode.STRICT;
        var title = isStrict ? $"安全确认：已有 {devices.Count} 台设备在线" : "在线设备均受保护（请手动选择）";
        var msg = isStrict
            ? "当前为安全确认模式，绝不自动踢人。请选择要下线的设备，或取消本次连网。"
            : "为防误踢受保护设备已暂停自动登录，请手动选择。";
        AlertRaised?.Invoke(title, msg);
        return new ConnectOutcome(Publish(GuardUiState.PORTAL_REQUIRED, title, msg, nic, manualDevices: devices));
    }

    private async Task<GuardSnapshot> KickAndLoginWithGatewayWaitAsync(
        OnlineDevice target, PortalClient portal, XtuSelfServiceClient self, PhysicalNicInfo nic,
        string qs, string portalBase, string? serviceOverride, CampusCredentials creds)
    {
        var label = target.CleanDisplayName;
        Publish(GuardUiState.WORKING, $"正在下线 {label}...", "湘大网关生效约需 10~30 秒，请稍候", nic);
        _settings.AppendMaskedLog($"提交下线指令({label})，等待校园网网关释放名额", creds.StudentId, creds.Password);

        var kickRes = await Task.Run(() => self.KickDevice(target));
        PersistSelfCookies(self);
        if (!kickRes.IsSuccess)
            return Publish(GuardUiState.PORTAL_REQUIRED, "下线旧设备失败", kickRes.Message, nic);

        int[] waitsSec = [3, 5, 6, 8, 10];
        int elapsed = 0;
        string lastMsg = "";
        for (int i = 0; i < waitsSec.Length; i++)
        {
            for (int s = 0; s < waitsSec[i]; s++)
            {
                await Task.Delay(1000);
                elapsed++;
                Publish(GuardUiState.WORKING, $"等待校园网释放名额 ({elapsed}s)...", "湘大网关下线约需 30 秒生效，释放后自动连网", nic);
            }
            var loginRes = await Task.Run(() => portal.Login(creds.StudentId, creds.Password, qs, serviceOverride, nic.Ipv4, nic.Mac, portalBase, autoLogin: true));
            if (loginRes.Outcome is LoginOutcome.SUCCESS or LoginOutcome.ALREADY_ONLINE)
            {
                if (!string.IsNullOrWhiteSpace(loginRes.SessionId))
                    _settings.Update(s => s.LastSessionId = loginRes.SessionId);
                var snap = await VerifyOnlineAfterLoginAsync(portal, nic, creds);
                if (snap.UiState == GuardUiState.ONLINE)
                    SchedulePcAutoProtectTag(creds.StudentId, creds.Password);
                return snap;
            }
            if (loginRes.IsHardFuse)
                return Publish(GuardUiState.HARD_FUSE, "账号或余额异常", loginRes.Message, nic);
            lastMsg = loginRes.Message;
            if (loginRes.Outcome is not (LoginOutcome.MAX_DEVICES_EXCEEDED or LoginOutcome.UNKNOWN_ERROR)) break;
        }
        return Publish(GuardUiState.PORTAL_REQUIRED, "校园网网关释放超时", string.IsNullOrWhiteSpace(lastMsg) ? "湘大网关下线较慢（约 30 秒），请稍候再点一键连网" : lastMsg, nic);
    }

    private async Task<GuardSnapshot> VerifyOnlineAfterLoginAsync(PortalClient portal, PhysicalNicInfo nic, CampusCredentials creds)
    {
        int[] waits = [1500, 2500, 3000];
        foreach (var w in waits)
        {
            await Task.Delay(w);
            var verify = await Task.Run(() => portal.Probe(networkContext: nic.ToCampusContext(), verifyCampusIfOnline: true));
            if (verify.Status == ProbeStatus.XTU_ONLINE)
            {
                _settings.AppendMaskedLog("认证成功并通过外网校验", creds.StudentId, creds.Password);
                return Publish(GuardUiState.ONLINE, "湘大校园网已连通", $"{nic.Name} ({nic.Ipv4}) 认证成功，外网畅通", nic);
            }
        }
        return Publish(GuardUiState.PORTAL_REQUIRED, "网关放行中，请稍候重试", "如仍无法上网，请检查在线设备是否满员", nic);
    }

    public async Task<bool> SendHeartbeatAsync()
    {
        var sid = _settings.Current.LastSessionId;
        if (string.IsNullOrWhiteSpace(sid)) return false;
        var res = await Task.Run(() => new PortalClient(_transport).SendHeartbeat(sid));
        if (res.Ok)
        {
            _settings.AppendMaskedLog($"PC 轻心跳保活成功 (建议周期 {res.ServerIntervalSec ?? 300}s)");
            return true;
        }
        if (res.SessionExpired) _settings.Update(s => s.LastSessionId = "");
        _settings.AppendMaskedLog($"心跳保活失效: {res.Message}");
        return false;
    }

    private GuardSnapshot Publish(
        GuardUiState state, string title, string detail, PhysicalNicInfo? nic,
        long? cooldown = null, List<OnlineDevice>? manualDevices = null)
    {
        if (state == GuardUiState.ONLINE)
        {
            _traffic.RegisterCampusNic(nic);
            _traffic.SampleForState(GuardUiState.ONLINE);
        }
        else if (state is GuardUiState.OFFLINE or GuardUiState.EXTERNAL_WIFI or GuardUiState.PORTAL_REQUIRED or GuardUiState.HARD_FUSE)
        {
            _traffic.FlushAndMarkOffline();
        }

        // Only rewrite settings.json when status text actually changed (avoids redundant 60s SSD writes)
        var prev = _settings.Current;
        if (prev.LastStatusTitle != title || prev.LastStatusDetail != detail)
        {
            _settings.Update(s =>
            {
                s.LastStatusTitle = title;
                s.LastStatusDetail = detail;
            });
        }

        var snap = new GuardSnapshot(state, title, detail, cooldown ?? prev.CooldownUntilEpochSec, manualDevices);
        CurrentSnapshot = snap;
        SnapshotChanged?.Invoke(snap);
        return snap;
    }

    private void SafeReleaseMutex()
    {
        try { _mutex.Release(); } catch (ObjectDisposedException) { } catch (SemaphoreFullException) { }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        try { _disposeCts.Cancel(); } catch { }
        _bgTimer.Dispose();
        SystemEvents.PowerModeChanged -= OnPowerModeChanged;
        NetworkChange.NetworkAddressChanged -= OnNetworkAddressChanged;
        _traffic.FlushAndMarkOffline();
        _transport.Dispose();
        _systemTransport.Dispose();
        try { _disposeCts.Dispose(); } catch { }
    }
}
