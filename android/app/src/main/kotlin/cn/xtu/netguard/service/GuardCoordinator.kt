package cn.xtu.netguard.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import cn.xtu.netguard.R
import cn.xtu.netguard.XtuNetGuardApp
import cn.xtu.netguard.core.handover.HandoverEngine
import cn.xtu.netguard.core.model.CasCaptchaChallenge
import cn.xtu.netguard.core.model.HandoverAction
import cn.xtu.netguard.core.model.HandoverTrigger
import cn.xtu.netguard.core.model.LoginOutcome
import cn.xtu.netguard.core.model.OnlineDevice
import cn.xtu.netguard.core.model.ProbeStatus
import cn.xtu.netguard.core.protocol.PortalAllowList
import cn.xtu.netguard.core.protocol.PortalClient
import cn.xtu.netguard.core.protocol.PortalCookieJar
import cn.xtu.netguard.core.protocol.SelfServiceResult
import cn.xtu.netguard.core.protocol.XtuSelfServiceClient
import cn.xtu.netguard.core.util.MacNormalizer
import cn.xtu.netguard.net.FallbackHttpTransport
import cn.xtu.netguard.net.HttpUrlConnectionTransport
import cn.xtu.netguard.net.NetworkBinder
import cn.xtu.netguard.net.WifiBinding
import cn.xtu.netguard.storage.MonthlyTrafficStore
import cn.xtu.netguard.storage.SecureStore
import cn.xtu.netguard.storage.SettingsRepository
import cn.xtu.netguard.ui.MainActivity
import cn.xtu.netguard.ui.PortalWebFallbackActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class GuardUiState {
    IDLE,
    WORKING,
    ONLINE,
    EXTERNAL_WIFI,
    PORTAL_REQUIRED,
    COOLDOWN,
    HARD_FUSE,
    OFFLINE,
}

data class GuardSnapshot(
    val uiState: GuardUiState,
    val title: String,
    val detail: String,
    val cooldownUntilEpochSec: Long? = null,
    val suggestWebFallbackUrl: String? = null,
    val manualSelectDevices: List<OnlineDevice> = emptyList(),
)

data class KickDeviceOutcome(
    val result: SelfServiceResult<List<OnlineDevice>>,
    val wasCurrentDevice: Boolean,
    val kickSucceeded: Boolean = false,
)

class GuardCoordinator(
    private val context: Context,
    private val secureStore: SecureStore,
    private val settings: SettingsRepository,
    private val monthlyTraffic: MonthlyTrafficStore,
    private val binder: NetworkBinder,
) {
    private val handoverEngine = HandoverEngine()
    private val mutex = Mutex()
    private val selfServiceMutex = Mutex()
    private val hygieneScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var mabHygieneJob: Job? = null
    @Volatile
    private var lastPeriodicMabCheckMs: Long = 0L

    private val _snapshot = MutableStateFlow(
        GuardSnapshot(
            uiState = GuardUiState.IDLE,
            title = settings.lastStatusTitle,
            detail = settings.lastStatusDetail,
            cooldownUntilEpochSec = settings.getHandoverState().cooldownUntilEpochSec,
        )
    )
    val snapshot: StateFlow<GuardSnapshot> = _snapshot

    private val _onlineDevices = MutableStateFlow<List<OnlineDevice>>(emptyList())
    val onlineDevices: StateFlow<List<OnlineDevice>> = _onlineDevices

    private fun buildSelfServiceClient(transport: cn.xtu.netguard.core.protocol.HttpTransport): XtuSelfServiceClient {
        val jar = PortalCookieJar()
        jar.restoreFromJson(secureStore.loadSelfSessionCookies())
        return XtuSelfServiceClient(transport, jar)
    }

    private fun createSelfServiceTransport(binding: WifiBinding): cn.xtu.netguard.core.protocol.HttpTransport {
        val primary = HttpUrlConnectionTransport(binding.network)
        return if (binding.vpnActive) {
            FallbackHttpTransport(primary, HttpUrlConnectionTransport(null))
        } else {
            primary
        }
    }

    /**
     * Probes campus status on physical Wi-Fi first (bypasses allowBypass VPNs cleanly).
     * When Android runs a non-bypassable VPN (`bypassable=false`), kernel fwmarkd denies direct
     * wlan0 socket binding with EPERM; in that case we inspect the physical Wi-Fi's real subnet,
     * metered flag, and system VALIDATED capability while verifying connectivity over the active route.
     */
    private suspend fun probeWithVpnFallback(
        wifi: WifiBinding,
        jar: PortalCookieJar = PortalCookieJar(),
    ): Pair<cn.xtu.netguard.core.model.ProbeResult, Boolean> {
        var res = PortalClient(HttpUrlConnectionTransport(wifi.network), jar).probe(
            wifiIpv4 = wifi.ipv4,
            isMetered = wifi.isMetered,
            verifyCampusIfOnline = true,
            prefixLength = wifi.prefixLength,
            gatewayIpv4 = wifi.gatewayIpv4,
            dnsServers = wifi.dnsServers,
        )
        if (res.status != ProbeStatus.OFFLINE) return res to false

        if (!wifi.vpnActive) {
            delay(350L)
            val retryWifi = binder.findActiveWifi() ?: wifi
            res = PortalClient(HttpUrlConnectionTransport(retryWifi.network), jar).probe(
                wifiIpv4 = retryWifi.ipv4,
                isMetered = retryWifi.isMetered,
                verifyCampusIfOnline = true,
                prefixLength = retryWifi.prefixLength,
                gatewayIpv4 = retryWifi.gatewayIpv4,
                dnsServers = retryWifi.dnsServers,
            )
            return res to false
        }

        // Non-bypassable VPN blocked direct wlan0 socket binding: verify via system default route
        // while still strictly enforcing the physical wlan0's real IPv4, metered flag, and gateway/DNS!
        val fallbackRes = PortalClient(HttpUrlConnectionTransport(null), jar).probe(
            wifiIpv4 = wifi.ipv4,
            isMetered = wifi.isMetered,
            verifyCampusIfOnline = true,
            prefixLength = wifi.prefixLength,
            gatewayIpv4 = wifi.gatewayIpv4,
            dnsServers = wifi.dnsServers,
        )
        if (fallbackRes.status == ProbeStatus.XTU_ONLINE || fallbackRes.status == ProbeStatus.EXTERNAL_WIFI_ONLINE) {
            return fallbackRes to true
        }
        // If system itself already validated physical wlan0 on a real XTU campus subnet (non-hotspot),
        // treat as XTU_ONLINE even if the non-bypassable VPN temporarily drops zz.xtu.edu.cn!
        if (wifi.isValidated && !wifi.hasCaptivePortal &&
            PortalClient.isLikelyXtuCampusSubnet(
                ipv4 = wifi.ipv4,
                isMetered = wifi.isMetered,
                prefixLength = wifi.prefixLength,
                gatewayIpv4 = wifi.gatewayIpv4,
                dnsServers = wifi.dnsServers,
            )
        ) {
            return cn.xtu.netguard.core.model.ProbeResult(
                status = ProbeStatus.XTU_ONLINE,
                detail = "湘大校园网已连通（系统已验证无线网络）",
            ) to true
        }
        return fallbackRes to true
    }

    private fun persistSelfCookies(client: XtuSelfServiceClient) {
        val json = client.cookieJar.toJsonString()
        if (json.length > 2) {
            secureStore.saveSelfSessionCookies(json)
        }
    }

    /**
     * Auto-sync any device whose server name starts with `[保护]` into local protectedMacs!
     */
    private fun syncServerProtectedDevices(devices: List<OnlineDevice>) {
        val liveUuids = devices.mapNotNull { it.sessionKey.ifBlank { null } }.toSet()
        settings.pruneProtectedSessionKeys(liveUuids)
        val liveProtectedSessionKeys = settings.getProtectedSessionKeys()
        val liveProtectedIps = devices
            .filter { it.isServerTaggedProtected || (it.sessionKey.isNotBlank() && it.sessionKey in liveProtectedSessionKeys) }
            .mapNotNull { it.ip.ifBlank { null } }
            .toSet()
        settings.pruneProtectedIps(liveProtectedIps)
        for (d in devices) {
            if (d.isServerTaggedProtected) {
                settings.addProtectedMac(d.mac)
                if (d.sessionKey.isNotBlank()) settings.addProtectedSessionKey(d.sessionKey)
                if (d.ip.isNotBlank()) settings.addProtectedIp(d.ip)
            }
        }
    }

    /**
     * Restores `isCurrentDevice = true` via local physical Wi-Fi IPv4 when XTU's server
     * returns `currentDevice = false` (which happens on NAT'd campus subnets like 172.17.x.x
     * or when requests traverse a non-bypassable VPN!).
     */
    private fun enrichCurrentDevice(devices: List<OnlineDevice>, localIpv4: String): List<OnlineDevice> {
        if (localIpv4.isBlank()) return devices
        if (devices.any { it.isCurrentDevice }) return devices
        return devices.map { d ->
            if (d.ip == localIpv4) d.copy(isCurrentDevice = true) else d
        }
    }

    private fun findCurrentDevice(devices: List<OnlineDevice>, localIpv4: String): OnlineDevice? =
        devices.firstOrNull { it.isCurrentDevice }
            ?: devices.firstOrNull { localIpv4.isNotBlank() && it.ip == localIpv4 }

    /**
     * Collects all mobile devices whose gateway MAB (`bindNoSense`) should be auto-unbound:
     * 1) This device (matched by `isCurrentDevice` OR `ip == localIpv4`), unless user locked it as `[保护]`;
     * 2) Any other `[移动]`-tagged mobile device (never touching `[保护]` or desktop sessions).
     */
    private fun findMobileMabTargets(devices: List<OnlineDevice>, localIpv4: String): List<OnlineDevice> {
        if (!settings.autoDisableMobileMab) return emptyList()
        val me = findCurrentDevice(devices, localIpv4)
        return devices.filter { d ->
            val isSelf = (me != null && d.sessionKey == me.sessionKey) || d.isCurrentDevice || (localIpv4.isNotBlank() && d.ip == localIpv4)
            val isEligibleMobile = isSelf || d.isServerTaggedMobile
            isEligibleMobile && !d.isServerTaggedProtected && d.bindNoSense && d.noSenseUuid.isNotBlank()
        }
    }

    /**
     * Multi-pass post-login mobile hygiene (solves Ruijie v5 async MAB binding lag!).
     * XTU's gateway often binds MAB (`bindNoSense=true`) asynchronously 2–12 seconds AFTER
     * portal login succeeds, so a single immediate check misses it. This runs non-blocking
     * verification passes at t=0s, 4s, 12s, and 26s until:
     * - this device is stamped `[移动]`, AND
     * - any newly created `noSenseUuid` is unbound AND re-verified as `bindNoSense == false`!
     */
    private fun schedulePostLoginMobileHygiene(studentId: String, password: String) {
        mabHygieneJob?.cancel()
        mabHygieneJob = hygieneScope.launch {
            val scheduleMs = longArrayOf(0L, 4_000L, 8_000L, 14_000L)
            var sawAndUnbound = false
            for ((passIdx, waitMs) in scheduleMs.withIndex()) {
                if (!isActive) return@launch
                if (waitMs > 0L) delay(waitMs)
                if (!isActive) return@launch
                val wifi = binder.findActiveWifi() ?: return@launch
                var done = false
                selfServiceMutex.withLock {
                    val transport = createSelfServiceTransport(wifi)
                    val selfClient = buildSelfServiceClient(transport)
                    val listRes = runCatching { selfClient.listOnlineDevices(studentId, password) }.getOrNull()
                    if (listRes !is SelfServiceResult.Success) return@withLock

                    val devices = enrichCurrentDevice(listRes.data, wifi.ipv4)
                    _onlineDevices.value = devices
                    syncServerProtectedDevices(devices)
                    val me = findCurrentDevice(devices, wifi.ipv4)
                    if (me != null && !me.isServerTaggedProtected && !me.isServerTaggedMobile) {
                        val label = "${Build.BRAND} ${Build.MODEL}".trim().take(20)
                        val ok = selfClient.tagDeviceAsMobileOnServer(me, label)
                        settings.appendMaskedLog("移动端自动标记($label): ok=$ok", studentId, password)
                    }
                    if (!settings.autoDisableMobileMab) {
                        persistSelfCookies(selfClient)
                        done = true
                        return@withLock
                    }
                    val targets = findMobileMabTargets(devices, wifi.ipv4)
                    if (targets.isNotEmpty()) {
                        var anyUnbound = false
                        for (t in targets) {
                            val unbindRes = selfClient.unbindNoSense(t.noSenseUuid)
                            if (unbindRes is SelfServiceResult.Success) {
                                anyUnbound = true
                                sawAndUnbound = true
                            } else if (unbindRes is SelfServiceResult.Failure) {
                                settings.appendMaskedLog("第 ${passIdx + 1} 次关闭无感待重试(${t.ip}): ${unbindRes.message}", studentId, password)
                            }
                        }
                        if (anyUnbound) {
                            delay(1_500L)
                            val verifyRes = runCatching { selfClient.listOnlineDevices(studentId, password) }.getOrNull()
                            if (verifyRes is SelfServiceResult.Success) {
                                val afterList = enrichCurrentDevice(verifyRes.data, wifi.ipv4)
                                _onlineDevices.value = afterList
                                syncServerProtectedDevices(afterList)
                                if (findMobileMabTargets(afterList, wifi.ipv4).isEmpty()) {
                                    settings.appendMaskedLog(
                                        "第 ${passIdx + 1} 次核验已彻底关闭移动端网关无感(MAB)",
                                        studentId,
                                        password,
                                    )
                                    persistSelfCookies(selfClient)
                                    done = true
                                    return@withLock
                                }
                            }
                        }
                    } else if (sawAndUnbound || passIdx >= 2) {
                        persistSelfCookies(selfClient)
                        done = true
                        return@withLock
                    }
                    persistSelfCookies(selfClient)
                }
                if (done) return@launch
            }
        }
    }

    /**
     * Periodic background self-heal called when campus Wi-Fi is online (both from foreground probe
     * and NetGuardService). Throttled to once every 60 seconds so silent gateway MAB re-bindings
     * are healed promptly even when the persistent service is disabled.
     */
    suspend fun ensureMobileMabDisabledIfOnline() = withContext(Dispatchers.IO) {
        if (!settings.autoDisableMobileMab) return@withContext
        if (mabHygieneJob?.isActive == true) return@withContext
        val now = System.currentTimeMillis()
        if (now - lastPeriodicMabCheckMs < 60_000L) return@withContext
        val creds = secureStore.loadCredentials() ?: return@withContext
        val wifi = binder.findActiveWifi() ?: return@withContext
        if (wifi.isMetered) return@withContext
        lastPeriodicMabCheckMs = now
        selfServiceMutex.withLock {
            val transport = createSelfServiceTransport(wifi)
            val selfClient = buildSelfServiceClient(transport)
            val listRes = runCatching { selfClient.listOnlineDevices(creds.studentId, creds.password) }.getOrNull()
            if (listRes is SelfServiceResult.Success) {
                val devices = enrichCurrentDevice(listRes.data, wifi.ipv4)
                _onlineDevices.value = devices
                syncServerProtectedDevices(devices)
                val me = findCurrentDevice(devices, wifi.ipv4)
                if (me != null && !me.isServerTaggedProtected && !me.isServerTaggedMobile) {
                    val label = "${Build.BRAND} ${Build.MODEL}".trim().take(20)
                    selfClient.tagDeviceAsMobileOnServer(me, label)
                }
                val targets = findMobileMabTargets(devices, wifi.ipv4)
                if (targets.isNotEmpty()) {
                    var anySuccess = false
                    for (t in targets) {
                        val u = selfClient.unbindNoSense(t.noSenseUuid)
                        if (u is SelfServiceResult.Success) {
                            anySuccess = true
                            settings.appendMaskedLog("自动巡检已关闭移动端 ${t.ip} 网关无感(MAB)", creds.studentId, creds.password)
                        }
                    }
                    if (anySuccess) {
                        delay(1_200L)
                        val refreshed = runCatching { selfClient.listOnlineDevices(creds.studentId, creds.password) }.getOrNull()
                        if (refreshed is SelfServiceResult.Success) {
                            val enriched = enrichCurrentDevice(refreshed.data, wifi.ipv4)
                            _onlineDevices.value = enriched
                            syncServerProtectedDevices(enriched)
                        }
                    }
                }
                persistSelfCookies(selfClient)
            }
        }
    }

    suspend fun probeOnly(): GuardSnapshot = withContext(Dispatchers.IO) {
        mutex.withLock {
            val wifi = binder.findActiveWifi()
            if (wifi == null) {
                return@withLock publish(GuardUiState.OFFLINE, "未连接校园 Wi-Fi", "请先在系统里连上 XTU-STUDENT 或 XTU-FREE")
            }
            val (res, usedVpnFallback) = probeWithVpnFallback(wifi)
            when (res.status) {
                ProbeStatus.XTU_ONLINE -> {
                    if (settings.autoDisableMobileMab) {
                        hygieneScope.launch { runCatching { ensureMobileMabDisabledIfOnline() } }
                    }
                    publish(GuardUiState.ONLINE, "湘大校园网已连通", "校园网畅通")
                }
                ProbeStatus.EXTERNAL_WIFI_ONLINE -> {
                    val reason = if (wifi.isMetered) {
                        "当前连的是手机热点，不是湘大校园网"
                    } else {
                        "当前连的是普通 Wi-Fi，不是湘大校园网"
                    }
                    publish(GuardUiState.EXTERNAL_WIFI, "非湘大校园网", reason)
                }
                ProbeStatus.XTU_PORTAL_REQUIRED -> {
                    publish(GuardUiState.PORTAL_REQUIRED, "湘大校园网 · 待登录", "点一下下方按钮即可上网")
                }
                ProbeStatus.OTHER_PORTAL -> {
                    publish(GuardUiState.EXTERNAL_WIFI, "校外 Wi-Fi", "检测到非湘大认证门户，保持静默")
                }
                ProbeStatus.OFFLINE -> {
                    if (usedVpnFallback && wifi.vpnActive && (!wifi.isValidated || wifi.hasCaptivePortal)) {
                        publish(
                            GuardUiState.PORTAL_REQUIRED,
                            "湘大校园网 · 待登录",
                            "当前 VPN 禁止应用绕过，请先暂时关闭 VPN（或将本应用加入分流白名单）后再点一键连网",
                        )
                    } else {
                        publish(GuardUiState.OFFLINE, "Wi-Fi 暂不可达", res.detail)
                    }
                }
            }
        }
    }

    /**
     * Native in-app online device query (`POST /sam/api/userself/devices`).
     * Reuses encrypted cached SESSION cookies; falls back to silent CAS-SSO AES-ECB login;
     * returns CaptchaRequired (with PNG bytes) only if server demands a captcha!
     */
    suspend fun fetchOnlineDevicesNative(
        captchaCode: String = "",
        pendingChallenge: CasCaptchaChallenge? = null,
    ): SelfServiceResult<List<OnlineDevice>> = withContext(Dispatchers.IO) {
        val net = binder.findAnyOnlineNetworkForSelfService()
            ?: return@withContext SelfServiceResult.Failure("当前无可用网络，无法查询在线设备")
        val creds = secureStore.loadCredentials()
            ?: return@withContext SelfServiceResult.Failure("请先保存湘大学号与校园网密码")

        val activeWifiIp = binder.findActiveWifi()?.ipv4.orEmpty()
        selfServiceMutex.withLock {
            val transport = createSelfServiceTransport(net)
            val selfClient = buildSelfServiceClient(transport)
            var res = selfClient.listOnlineDevices(
                username = creds.studentId,
                password = creds.password,
                captchaCode = captchaCode,
                pendingChallenge = pendingChallenge,
            )
            // Enrich local currentDevice via wlan0 IPv4 (handles NAT'd 172.17.x.x subnets & VPNs)
            // and auto-heal mobile MAB right inside device refresh!
            if (res is SelfServiceResult.Success) {
                val enriched = enrichCurrentDevice(res.data, activeWifiIp)
                res = SelfServiceResult.Success(enriched)
                if (settings.autoDisableMobileMab) {
                    val targets = findMobileMabTargets(enriched, activeWifiIp)
                    if (targets.isNotEmpty()) {
                        var anySuccess = false
                        for (t in targets) {
                            val u = selfClient.unbindNoSense(t.noSenseUuid)
                            if (u is SelfServiceResult.Success) {
                                anySuccess = true
                                settings.appendMaskedLog("刷新列表时自动关闭移动端 ${t.ip} 网关无感(MAB)", creds.studentId, creds.password)
                            }
                        }
                        if (anySuccess) {
                            delay(1_200L)
                            val verified = selfClient.listOnlineDevices(creds.studentId, creds.password)
                            if (verified is SelfServiceResult.Success) {
                                res = SelfServiceResult.Success(enrichCurrentDevice(verified.data, activeWifiIp))
                            }
                        }
                    }
                }
            }
            persistSelfCookies(selfClient)
            if (res is SelfServiceResult.Success) {
                _onlineDevices.value = res.data
                syncServerProtectedDevices(res.data)
                val mabCount = res.data.count { it.bindNoSense }
                val protCount = res.data.count { it.isServerTaggedProtected }
                settings.appendMaskedLog(
                    "已刷新在线设备：在线 ${res.data.size} 台（云端保护=$protCount，已开无感=$mabCount）",
                    creds.studentId,
                    creds.password,
                )
            }
            res
        }
    }

    suspend fun unbindNoSenseNative(device: OnlineDevice): SelfServiceResult<List<OnlineDevice>> = withContext(Dispatchers.IO) {
        val net = binder.findAnyOnlineNetworkForSelfService()
            ?: return@withContext SelfServiceResult.Failure("当前无可用网络，无法关闭无感认证")
        val creds = secureStore.loadCredentials()
            ?: return@withContext SelfServiceResult.Failure("未配置校园网账号")
        val activeWifiIp = binder.findActiveWifi()?.ipv4.orEmpty()
        selfServiceMutex.withLock {
            val transport = createSelfServiceTransport(net)
            val selfClient = buildSelfServiceClient(transport)
            val authRes = selfClient.ensureAuthenticated(creds.studentId, creds.password)
            if (authRes !is SelfServiceResult.Success) {
                persistSelfCookies(selfClient)
                return@withLock when (authRes) {
                    is SelfServiceResult.CaptchaRequired -> authRes
                    is SelfServiceResult.CredentialRejected -> authRes
                    is SelfServiceResult.Failure -> authRes
                    else -> SelfServiceResult.Failure("自助服务认证失败")
                }
            }
            val unbindRes = selfClient.unbindNoSense(device.noSenseUuid)
            if (unbindRes !is SelfServiceResult.Success) {
                persistSelfCookies(selfClient)
                return@withLock when (unbindRes) {
                    is SelfServiceResult.Failure -> unbindRes
                    else -> SelfServiceResult.Failure("关闭无感认证失败")
                }
            }
            settings.appendMaskedLog(
                "已关闭设备 ${device.ip} 的网关无感认证(MAB)，防止绕过 App 挤掉主力电脑",
                creds.studentId,
                creds.password,
            )
            delay(800L)
            val refreshed = selfClient.listOnlineDevices(creds.studentId, creds.password)
            persistSelfCookies(selfClient)
            if (refreshed is SelfServiceResult.Success) {
                val enriched = enrichCurrentDevice(refreshed.data, activeWifiIp)
                _onlineDevices.value = enriched
                syncServerProtectedDevices(enriched)
                return@withLock SelfServiceResult.Success(enriched)
            }
            refreshed
        }
    }

    suspend fun kickDeviceNative(device: OnlineDevice): KickDeviceOutcome = withContext(Dispatchers.IO) {
        val wifi = binder.findActiveWifi()
        val net = wifi ?: binder.findAnyOnlineNetworkForSelfService()
            ?: return@withContext KickDeviceOutcome(SelfServiceResult.Failure("当前无可用网络"), false, kickSucceeded = false)
        val creds = secureStore.loadCredentials()
            ?: return@withContext KickDeviceOutcome(SelfServiceResult.Failure("未配置账号"), false, kickSucceeded = false)

        val isSelf = wifi != null && (device.isCurrentDevice || (wifi.ipv4.isNotBlank() && device.ip == wifi.ipv4))
        selfServiceMutex.withLock {
            val transport = createSelfServiceTransport(net)
            val selfClient = buildSelfServiceClient(transport)
            val auth = selfClient.ensureAuthenticated(creds.studentId, creds.password)
            if (auth !is SelfServiceResult.Success) {
                persistSelfCookies(selfClient)
                val err: SelfServiceResult<List<OnlineDevice>> = when (auth) {
                    is SelfServiceResult.Failure -> auth
                    is SelfServiceResult.CaptchaRequired -> auth
                    is SelfServiceResult.CredentialRejected -> auth
                    else -> SelfServiceResult.Failure("自助服务认证失败")
                }
                return@withLock KickDeviceOutcome(err, isSelf, kickSucceeded = false)
            }
            val kickRes = selfClient.kickDevice(device)
            if (kickRes !is SelfServiceResult.Success) {
                persistSelfCookies(selfClient)
                val err: SelfServiceResult<List<OnlineDevice>> = when (kickRes) {
                    is SelfServiceResult.Failure -> kickRes
                    is SelfServiceResult.CaptchaRequired -> kickRes
                    is SelfServiceResult.CredentialRejected -> kickRes
                    else -> SelfServiceResult.Failure("踢下线失败")
                }
                return@withLock KickDeviceOutcome(err, isSelf, kickSucceeded = false)
            }
            if (isSelf) {
                monthlyTraffic.flushAndMarkOffline(isVpnActive = wifi?.vpnActive == true)
            }
            settings.appendMaskedLog(
                if (isSelf) "已主动下线本机 ${device.ip}" else "已下线设备 ${device.mac}",
                creds.studentId,
                creds.password,
            )
            if (isSelf) {
                settings.manualOfflineLock = true
                settings.lastSessionId = ""
                publish(GuardUiState.PORTAL_REQUIRED, "本机已主动下线", "已释放名额，不会自动回连（手动点一键连网可恢复）")
            }
            delay(1_500L)
            val refreshed = selfClient.listOnlineDevices(creds.studentId, creds.password)
            persistSelfCookies(selfClient)
            if (refreshed is SelfServiceResult.Success) {
                val enriched = enrichCurrentDevice(refreshed.data, wifi?.ipv4.orEmpty())
                _onlineDevices.value = enriched
                return@withLock KickDeviceOutcome(SelfServiceResult.Success(enriched), isSelf, kickSucceeded = true)
            }
            KickDeviceOutcome(refreshed, isSelf, kickSucceeded = true)
        }
    }

    suspend fun toggleProtectDeviceNative(device: OnlineDevice, protect: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (protect) {
            settings.addProtectedMac(device.mac)
            if (device.sessionKey.isNotBlank()) settings.addProtectedSessionKey(device.sessionKey)
            if (device.ip.isNotBlank()) settings.addProtectedIp(device.ip)
        } else {
            settings.removeProtectedMac(device.mac)
            if (device.sessionKey.isNotBlank()) settings.removeProtectedSessionKey(device.sessionKey)
            if (device.ip.isNotBlank()) settings.removeProtectedIp(device.ip)
        }
        val net = binder.findAnyOnlineNetworkForSelfService() ?: return@withContext true
        val creds = secureStore.loadCredentials()
        selfServiceMutex.withLock {
            val transport = createSelfServiceTransport(net)
            val selfClient = buildSelfServiceClient(transport)
            if (creds != null) {
                val auth = selfClient.ensureAuthenticated(creds.studentId, creds.password)
                if (auth !is SelfServiceResult.Success) {
                    persistSelfCookies(selfClient)
                    return@withLock false
                }
            }
            val synced = selfClient.tagDeviceProtectedOnServer(device, protect)
            persistSelfCookies(selfClient)
            settings.appendMaskedLog(
                if (protect) "已锁定保护在线会话 ${device.ip}（云端同步=$synced）" else "已取消保护 ${device.ip}",
            )
            synced
        }
    }

    suspend fun connect(
        trigger: HandoverTrigger,
        captchaCode: String = "",
        pendingChallenge: CasCaptchaChallenge? = null,
    ): Pair<GuardSnapshot, CasCaptchaChallenge?> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val creds = secureStore.loadCredentials()
            if (creds == null) {
                val msg = if (secureStore.corruptionRecovered) {
                    "检测到系统密钥变更，请重新填写学号和密码。"
                } else {
                    "请先保存湘大学号与校园网密码。"
                }
                return@withLock publish(GuardUiState.HARD_FUSE, "未配置账号", msg) to null
            }

            if (trigger == HandoverTrigger.USER_MANUAL) {
                settings.manualOfflineLock = false
                val st = settings.getHandoverState()
                if (st.cooldownUntilEpochSec != null) {
                    settings.saveHandoverState(st.copy(cooldownUntilEpochSec = null, recentKickConflictCount = 0))
                    settings.appendMaskedLog("用户主动连网，已解除冷却期", creds.studentId, creds.password)
                }
            } else if (settings.manualOfflineLock) {
                return@withLock publish(
                    GuardUiState.PORTAL_REQUIRED,
                    "本机已主动下线",
                    "已锁定防自动回连，点击下方按钮可重新连网",
                ) to null
            }

            val wifi = binder.findActiveWifi()
            if (wifi == null) {
                return@withLock publish(GuardUiState.OFFLINE, "未连接 Wi-Fi", "请先连上 XTU-STUDENT 或 XTU-FREE") to null
            }

            publish(GuardUiState.WORKING, "正在检测网络...", "已绑定 Wi-Fi 网卡")

            val jar = PortalCookieJar()
            val transport = HttpUrlConnectionTransport(wifi.network)
            val portal = PortalClient(transport, jar)

            val (probe, usedVpnFallback) = probeWithVpnFallback(wifi, jar)
            when (probe.status) {
                ProbeStatus.XTU_ONLINE -> {
                    settings.appendMaskedLog("探测湘大校园网已在线，无需重复登录", creds.studentId, creds.password)
                    if (settings.autoDisableMobileMab) {
                        schedulePostLoginMobileHygiene(creds.studentId, creds.password)
                    }
                    return@withLock publish(GuardUiState.ONLINE, "湘大校园网已连通", "外网探测通过") to null
                }
                ProbeStatus.EXTERNAL_WIFI_ONLINE -> {
                    val reason = if (wifi.isMetered) "当前连的是手机热点，不是湘大校园网" else "当前连的是普通 Wi-Fi，不是湘大校园网"
                    settings.appendMaskedLog("非湘大校园网，静默退出 ($reason)", creds.studentId, creds.password)
                    return@withLock publish(GuardUiState.EXTERNAL_WIFI, "非湘大校园网", reason) to null
                }
                ProbeStatus.OTHER_PORTAL -> {
                    settings.appendMaskedLog("重定向域名不在湘大白名单，静默退出", creds.studentId, creds.password)
                    return@withLock publish(GuardUiState.EXTERNAL_WIFI, "校外 Wi-Fi", "非湘大校园网门户") to null
                }
                ProbeStatus.OFFLINE -> {
                    if (usedVpnFallback && wifi.vpnActive && (!wifi.isValidated || wifi.hasCaptivePortal)) {
                        val hint = "当前 VPN 禁止应用绕过，请先暂时关闭 VPN（或将本应用加入分流白名单）后再点一键连网"
                        settings.appendMaskedLog("非绕过 VPN 拦截未认证校园网探测", creds.studentId, creds.password)
                        return@withLock publish(GuardUiState.PORTAL_REQUIRED, "湘大校园网 · 待登录", hint) to null
                    }
                    settings.appendMaskedLog("探测不可达: ${probe.detail}", creds.studentId, creds.password)
                    return@withLock publish(GuardUiState.OFFLINE, "Wi-Fi 暂不可达", probe.detail) to null
                }
                ProbeStatus.XTU_PORTAL_REQUIRED -> Unit
            }

            val qs = probe.queryString.orEmpty()
            val portalBase = PortalAllowList.extractPortalBase(probe.redirectUrl)
            val serviceOverride = settings.serviceOverride.ifBlank { null }

            // PRE-FLIGHT PROTECTED PC GUARD:
            // On XTU Ruijie, a 3rd login may FIFO-evict the oldest device (often your Protected PC!).
            // So BEFORE calling portal login, check live online devices via native Self-Service API
            // and kick the NON-protected mobile device first!
            val selfClient = buildSelfServiceClient(createSelfServiceTransport(wifi))
            val preFlightResult = runPreFlightHandoverCheck(
                trigger = trigger,
                portal = portal,
                transport = transport,
                selfClient = selfClient,
                wifi = wifi,
                qs = qs,
                portalBase = portalBase,
                serviceOverride = serviceOverride,
                studentId = creds.studentId,
                password = creds.password,
                captchaCode = captchaCode,
                pendingChallenge = pendingChallenge,
            )
            if (preFlightResult != null) {
                return@withLock preFlightResult
            }

            publish(GuardUiState.WORKING, "正在认证湘大校园网...", "正在提交加密凭据")
            settings.appendMaskedLog("检测到湘大门户重定向，开始直连登录 ($portalBase)", creds.studentId, creds.password)
            val loginRes = portal.login(
                userId = creds.studentId,
                password = creds.password,
                queryString = qs,
                service = serviceOverride,
                localIp = wifi.ipv4,
                overrideBase = portalBase,
            )
            settings.appendMaskedLog(
                "门户返回 outcome=${loginRes.outcome} code=${loginRes.rawCode} msg=${loginRes.message}",
                creds.studentId,
                creds.password,
            )

            when {
                loginRes.outcome == LoginOutcome.SUCCESS || loginRes.outcome == LoginOutcome.ALREADY_ONLINE -> {
                    loginRes.sessionId?.let { settings.lastSessionId = it }
                    val snap = verifyOnlineAfterLogin(portal, wifi, creds.studentId, creds.password)
                    if (snap.uiState == GuardUiState.ONLINE) {
                        schedulePostLoginMobileHygiene(creds.studentId, creds.password)
                    }
                    return@withLock snap to null
                }
                loginRes.isHardFuse -> {
                    settings.appendMaskedLog("触发硬熔断停止重试: ${loginRes.message}", creds.studentId, creds.password)
                    notifyAlert("校园网认证熔断", "已暂停自动重试防锁号：${loginRes.message}", openDevices = false)
                    return@withLock publish(GuardUiState.HARD_FUSE, "账号或余额异常", loginRes.message) to null
                }
                loginRes.outcome == LoginOutcome.MAX_DEVICES_EXCEEDED -> {
                    return@withLock handleMaxDevicesExceeded(
                        trigger = trigger,
                        portal = portal,
                        transport = transport,
                        selfClient = selfClient,
                        wifi = wifi,
                        qs = qs,
                        portalBase = portalBase,
                        serviceOverride = serviceOverride,
                        studentId = creds.studentId,
                        password = creds.password,
                        captchaCode = captchaCode,
                        pendingChallenge = pendingChallenge,
                    )
                }
                loginRes.outcome == LoginOutcome.CAPTCHA_REQUIRED -> {
                    val fallback = probe.redirectUrl ?: PortalAllowList.DEFAULT_PORTAL_BASE
                    settings.appendMaskedLog("门户要求验证码，提供 Wi-Fi 绑定页兜底", creds.studentId, creds.password)
                    return@withLock publish(
                        GuardUiState.PORTAL_REQUIRED,
                        "需要输入一次验证码",
                        "点下方“查看当前在线设备”或网页完成验证",
                        suggestWebFallbackUrl = fallback,
                    ) to null
                }
                else -> {
                    settings.appendMaskedLog("登录未成功 (${loginRes.outcome}): ${loginRes.message}", creds.studentId, creds.password)
                    return@withLock publish(
                        GuardUiState.PORTAL_REQUIRED,
                        "登录未通过",
                        loginRes.message.ifBlank { "门户认证失败，请重试" },
                        suggestWebFallbackUrl = probe.redirectUrl,
                    ) to null
                }
            }
        }
    }

    /**
     * Triggered when the user explicitly selects a device to kick inside the STRICT-mode
     * Glass Device Picker Dialog. Kicks the chosen device and waits up to ~32s for XTU's
     * gateway to free the slot before completing login cleanly.
     */
    suspend fun kickDeviceAndConnect(target: OnlineDevice): GuardSnapshot = withContext(Dispatchers.IO) {
        mutex.withLock {
            val creds = secureStore.loadCredentials()
                ?: return@withLock publish(GuardUiState.HARD_FUSE, "未配置账号", "请先保存湘大学号与密码")
            val wifi = binder.findActiveWifi()
                ?: return@withLock publish(GuardUiState.OFFLINE, "未连接 Wi-Fi", "请先连上 XTU-STUDENT 或 XTU-FREE")

            settings.manualOfflineLock = false
            val jar = PortalCookieJar()
            val transport = HttpUrlConnectionTransport(wifi.network)
            val portal = PortalClient(transport, jar)
            val selfClient = buildSelfServiceClient(createSelfServiceTransport(wifi))

            val (probe, _) = probeWithVpnFallback(wifi, jar)
            if (probe.status == ProbeStatus.XTU_ONLINE) {
                return@withLock publish(GuardUiState.ONLINE, "湘大校园网已连通", "外网探测通过")
            }
            if (probe.status != ProbeStatus.XTU_PORTAL_REQUIRED) {
                return@withLock publish(GuardUiState.OFFLINE, "未检测到湘大门户", probe.detail)
            }

            val qs = probe.queryString.orEmpty()
            val portalBase = PortalAllowList.extractPortalBase(probe.redirectUrl)
            val serviceOverride = settings.serviceOverride.ifBlank { null }

            val auth = selfServiceMutex.withLock {
                val res = selfClient.ensureAuthenticated(creds.studentId, creds.password)
                persistSelfCookies(selfClient)
                res
            }
            if (auth !is SelfServiceResult.Success) {
                return@withLock publish(GuardUiState.PORTAL_REQUIRED, "自助服务认证未通过", "请重试或打开多设备页刷新")
            }

            kickAndLoginWithGatewayWait(
                target = target,
                portal = portal,
                transport = transport,
                selfClient = selfClient,
                wifi = wifi,
                qs = qs,
                portalBase = portalBase,
                serviceOverride = serviceOverride,
                studentId = creds.studentId,
                password = creds.password,
            )
        }
    }

    /**
     * Kicks [target] and polls portal login across XTU's ~10–30s gateway eviction lag
     * so handover succeeds smoothly as soon as the quota slot actually frees up.
     */
    private suspend fun kickAndLoginWithGatewayWait(
        target: OnlineDevice,
        portal: PortalClient,
        transport: HttpUrlConnectionTransport,
        selfClient: XtuSelfServiceClient,
        wifi: WifiBinding,
        qs: String,
        portalBase: String,
        serviceOverride: String?,
        studentId: String,
        password: String,
    ): GuardSnapshot {
        val label = target.deviceName
            .removePrefix(OnlineDevice.PROTECTED_NAME_PREFIX)
            .removePrefix(OnlineDevice.MOBILE_NAME_PREFIX)
            .trim()
            .ifBlank { target.ip.ifBlank { target.mac } }
        publish(GuardUiState.WORKING, "正在下线 $label...", "湘大网关生效约需 10~30 秒，请稍候")
        settings.appendMaskedLog("提交下线指令($label)，等待校园网网关释放名额", studentId, password)

        val kickRes = selfServiceMutex.withLock {
            val res = selfClient.kickDevice(target)
            persistSelfCookies(selfClient)
            res
        }
        if (kickRes !is SelfServiceResult.Success) {
            return publish(GuardUiState.PORTAL_REQUIRED, "下线旧设备失败", "请打开在线设备列表手动下线")
        }

        // Retry login progressively up to ~32s while XTU's RADIUS/AC gateway flushes the kicked session
        val retryDelaysMs = longArrayOf(3_000L, 5_000L, 6_000L, 8_000L, 10_000L)
        var elapsedSec = 0
        var lastMessage = ""
        for ((idx, waitMs) in retryDelaysMs.withIndex()) {
            val stepSec = (waitMs / 1000L).toInt()
            for (s in 1..stepSec) {
                delay(1_000L)
                elapsedSec++
                publish(
                    GuardUiState.WORKING,
                    "等待校园网释放名额 (${elapsedSec}s)...",
                    "湘大网关下线约需 30 秒生效，释放后自动连网",
                    persistAndBroadcast = false,
                )
            }
            val loginRes = portal.login(
                userId = studentId,
                password = password,
                queryString = qs,
                service = serviceOverride,
                localIp = wifi.ipv4,
                overrideBase = portalBase,
            )
            settings.appendMaskedLog(
                "下线后第 ${idx + 1} 次尝试登录(${elapsedSec}s): outcome=${loginRes.outcome} msg=${loginRes.message}",
                studentId,
                password,
            )
            if (loginRes.outcome == LoginOutcome.SUCCESS || loginRes.outcome == LoginOutcome.ALREADY_ONLINE) {
                loginRes.sessionId?.let { settings.lastSessionId = it }
                val snap = verifyOnlineAfterLogin(portal, wifi, studentId, password)
                if (snap.uiState == GuardUiState.ONLINE) {
                    schedulePostLoginMobileHygiene(studentId, password)
                }
                return snap
            }
            if (loginRes.isHardFuse) {
                return publish(GuardUiState.HARD_FUSE, "账号或余额异常", loginRes.message)
            }
            lastMessage = loginRes.message
            // If failure wasn't quota/transient, no point waiting all 30s
            if (loginRes.outcome != LoginOutcome.MAX_DEVICES_EXCEEDED && loginRes.outcome != LoginOutcome.UNKNOWN_ERROR) {
                break
            }
        }
        return publish(
            GuardUiState.PORTAL_REQUIRED,
            "校园网网关释放超时",
            lastMessage.ifBlank { "湘大网关下线生效较慢（约 30 秒），请稍候再点一键连网" },
        )
    }

    private suspend fun runPreFlightHandoverCheck(
        trigger: HandoverTrigger,
        portal: PortalClient,
        transport: HttpUrlConnectionTransport,
        selfClient: XtuSelfServiceClient,
        wifi: WifiBinding,
        qs: String,
        portalBase: String,
        serviceOverride: String?,
        studentId: String,
        password: String,
        captchaCode: String,
        pendingChallenge: CasCaptchaChallenge?,
    ): Pair<GuardSnapshot, CasCaptchaChallenge?>? {
        val listRes = selfServiceMutex.withLock {
            val res = selfClient.listOnlineDevices(studentId, password, captchaCode, pendingChallenge)
            persistSelfCookies(selfClient)
            res
        }
        val isStrictMode = settings.handoverMode == cn.xtu.netguard.core.model.HandoverMode.STRICT
        val hasAnyProtection = settings.getProtectedMacs().isNotEmpty() ||
            settings.getProtectedSessionKeys().isNotEmpty() ||
            settings.getProtectedIps().isNotEmpty() ||
            settings.protectLongestOnlineEnabled
        if (listRes is SelfServiceResult.CaptchaRequired) {
            if (isStrictMode || (hasAnyProtection && trigger == HandoverTrigger.USER_MANUAL)) {
                settings.appendMaskedLog("登录前预检需输入一次自助服务验证码", studentId, password)
                if (trigger != HandoverTrigger.USER_MANUAL) {
                    notifyAlert("需要安全验证后连网", "安全确认模式下需输入验证码以确认在线设备，请打开 App 操作", openDevices = false)
                }
                return publish(GuardUiState.PORTAL_REQUIRED, "请完成一次安全验证", "输入验证码后将按当前模式安全处理在线设备") to listRes.challenge
            }
            return null
        }
        if (listRes !is SelfServiceResult.Success) {
            // In STRICT mode, never silently fall through to portal.login() when device quota cannot be checked!
            if (isStrictMode) {
                return publish(GuardUiState.PORTAL_REQUIRED, "安全确认 · 暂无法核验在线设备", "请稍后重试或左滑查看在线设备，绝不私自踢人") to null
            }
            return null
        }

        val devices = enrichCurrentDevice(listRes.data, wifi.ipv4)
        _onlineDevices.value = devices
        syncServerProtectedDevices(devices)

        if (devices.size < 2) return null

        val protectedMacs = settings.getProtectedMacs()
        val hasProtectedOnline = devices.any {
            it.isServerTaggedProtected || MacNormalizer.normalize(it.mac) in protectedMacs
        }

        settings.appendMaskedLog(
            "登录前预检：当前已有 ${devices.size} 台在线（模式=${settings.handoverMode}，含保护电脑=$hasProtectedOnline）",
            studentId,
            password,
        )
        val decision = handoverEngine.decide(
            trigger = trigger,
            mode = settings.handoverMode,
            nowEpochSec = System.currentTimeMillis() / 1000L,
            selfIp = wifi.ipv4,
            selfMac = PortalClient.extractQueryParam(qs, "mac"),
            protectedMacs = protectedMacs,
            preemptibleRules = settings.getPreemptibleRules(),
            onlineDevices = devices,
            currentState = settings.getHandoverState(),
            protectedSessionKeys = settings.getProtectedSessionKeys(),
            protectedIps = settings.getProtectedIps(),
            protectLongestOnlineFallback = settings.protectLongestOnlineEnabled,
        )
        settings.saveHandoverState(decision.nextState)

        return when (decision.action) {
            HandoverAction.KICK_AND_RETRY -> {
                val target = decision.targetDevice!!
                val snap = kickAndLoginWithGatewayWait(
                    target = target,
                    portal = portal,
                    transport = transport,
                    selfClient = selfClient,
                    wifi = wifi,
                    qs = qs,
                    portalBase = portalBase,
                    serviceOverride = serviceOverride,
                    studentId = studentId,
                    password = password,
                )
                snap to null
            }
            HandoverAction.DEFER_SCREEN_OFF ->
                publish(GuardUiState.PORTAL_REQUIRED, "设备已满 2 台（息屏暂缓）", "亮屏或手动点击后切换") to null
            HandoverAction.HOLD_COOLDOWN, HandoverAction.ENTER_COOLDOWN ->
                publish(
                    GuardUiState.COOLDOWN,
                    "防互踢冷却中",
                    "多设备争抢名额，手动点按钮可立即恢复",
                    cooldownUntilEpochSec = decision.nextState.cooldownUntilEpochSec,
                ) to null
            HandoverAction.NOTIFY_MANUAL_SELECTION -> {
                val isStrict = settings.handoverMode == cn.xtu.netguard.core.model.HandoverMode.STRICT
                val title = if (isStrict) "安全确认：已有 ${devices.size} 台设备在线" else "已保护主力电脑（请手动选择）"
                val msg = if (isStrict) {
                    "当前为安全确认模式，绝不自动踢人。请选择要下线的设备，或取消本次连网。"
                } else {
                    "在线设备均受保护，为防误踢主力电脑已暂停自动登录，请手动选择。"
                }
                settings.appendMaskedLog(msg, studentId, password)
                notifyAlert(title, msg, openDevices = true)
                publish(
                    GuardUiState.PORTAL_REQUIRED,
                    title,
                    msg,
                    manualSelectDevices = devices,
                ) to null
            }
        }
    }

    private suspend fun handleMaxDevicesExceeded(
        trigger: HandoverTrigger,
        portal: PortalClient,
        transport: HttpUrlConnectionTransport,
        selfClient: XtuSelfServiceClient,
        wifi: WifiBinding,
        qs: String,
        portalBase: String,
        serviceOverride: String?,
        studentId: String,
        password: String,
        captchaCode: String,
        pendingChallenge: CasCaptchaChallenge?,
    ): Pair<GuardSnapshot, CasCaptchaChallenge?> {
        settings.appendMaskedLog("门户返回设备数超限，拉取在线设备执行切换策略", studentId, password)
        val listRes = selfServiceMutex.withLock {
            val res = selfClient.listOnlineDevices(studentId, password, captchaCode, pendingChallenge)
            persistSelfCookies(selfClient)
            res
        }
        val devices = when (listRes) {
            is SelfServiceResult.CaptchaRequired -> {
                if (trigger != HandoverTrigger.USER_MANUAL) {
                    notifyAlert("需要验证码继续连网", listRes.challenge.hintMessage, openDevices = false)
                }
                return publish(GuardUiState.PORTAL_REQUIRED, "请输入验证码以继续", listRes.challenge.hintMessage) to listRes.challenge
            }
            is SelfServiceResult.CredentialRejected -> {
                return publish(GuardUiState.HARD_FUSE, "账号或密码不对", listRes.message) to null
            }
            is SelfServiceResult.Failure -> {
                return publish(GuardUiState.PORTAL_REQUIRED, "设备已满 2 台", listRes.message, suggestWebFallbackUrl = PortalAllowList.SELF_SERVICE_URL) to null
            }
            is SelfServiceResult.Success -> enrichCurrentDevice(listRes.data, wifi.ipv4)
        }
        _onlineDevices.value = devices
        syncServerProtectedDevices(devices)

        val decision = handoverEngine.decide(
            trigger = trigger,
            mode = settings.handoverMode,
            nowEpochSec = System.currentTimeMillis() / 1000L,
            selfIp = wifi.ipv4,
            selfMac = PortalClient.extractQueryParam(qs, "mac"),
            protectedMacs = settings.getProtectedMacs(),
            preemptibleRules = settings.getPreemptibleRules(),
            onlineDevices = devices,
            currentState = settings.getHandoverState(),
            protectedSessionKeys = settings.getProtectedSessionKeys(),
            protectedIps = settings.getProtectedIps(),
            protectLongestOnlineFallback = settings.protectLongestOnlineEnabled,
        )
        settings.saveHandoverState(decision.nextState)

        return when (decision.action) {
            HandoverAction.DEFER_SCREEN_OFF ->
                publish(GuardUiState.PORTAL_REQUIRED, "设备已满（息屏暂缓）", "亮屏或手动点击后切换") to null
            HandoverAction.HOLD_COOLDOWN ->
                publish(GuardUiState.COOLDOWN, "防互踢冷却中", "手动点按钮可立即恢复", cooldownUntilEpochSec = decision.nextState.cooldownUntilEpochSec) to null
            HandoverAction.ENTER_COOLDOWN -> {
                val msg = "检测到 5 分钟内多次争抢名额，已暂停自动重连 15 分钟。"
                notifyAlert("已进入 15 分钟冷却", msg, openDevices = false)
                publish(GuardUiState.COOLDOWN, "防互踢冷却中 (15分钟)", msg, cooldownUntilEpochSec = decision.nextState.cooldownUntilEpochSec) to null
            }
            HandoverAction.NOTIFY_MANUAL_SELECTION -> {
                val msg = "当前为安全确认模式（或设备受保护），请选择要下线的设备。"
                notifyAlert("安全确认：需选择下线设备", msg, openDevices = true)
                publish(
                    GuardUiState.PORTAL_REQUIRED,
                    "请手动选择下线设备",
                    msg,
                    manualSelectDevices = devices,
                ) to null
            }
            HandoverAction.KICK_AND_RETRY -> {
                val target = decision.targetDevice!!
                val snap = kickAndLoginWithGatewayWait(
                    target = target,
                    portal = portal,
                    transport = transport,
                    selfClient = selfClient,
                    wifi = wifi,
                    qs = qs,
                    portalBase = portalBase,
                    serviceOverride = serviceOverride,
                    studentId = studentId,
                    password = password,
                )
                snap to null
            }
        }
    }

    private suspend fun verifyOnlineAfterLogin(
        portal: PortalClient,
        wifi: WifiBinding,
        studentId: String,
        password: String,
    ): GuardSnapshot {
        val waitScheduleMs = longArrayOf(1_500L, 2_500L, 3_000L)
        var lastDetail = ""
        for (waitMs in waitScheduleMs) {
            delay(waitMs)
            val verify = portal.probe(
                wifiIpv4 = wifi.ipv4,
                isMetered = wifi.isMetered,
                verifyCampusIfOnline = true,
                prefixLength = wifi.prefixLength,
                gatewayIpv4 = wifi.gatewayIpv4,
                dnsServers = wifi.dnsServers,
            )
            if (verify.status == ProbeStatus.XTU_ONLINE) {
                settings.appendMaskedLog("认证成功并通过外网校验", studentId, password)
                return publish(GuardUiState.ONLINE, "湘大校园网已连通", "认证成功，外网畅通")
            }
            lastDetail = verify.detail
        }
        settings.appendMaskedLog("门户返回成功但多次探测外网尚未放行: $lastDetail", studentId, password)
        return publish(GuardUiState.PORTAL_REQUIRED, "网关放行中，请稍候重试", "如仍无法上网，请检查在线设备是否满员")
    }

    suspend fun sendScreenOnHeartbeat(): Boolean = withContext(Dispatchers.IO) {
        if (!settings.screenOnHeartbeatEnabled) return@withContext false
        val sid = settings.lastSessionId
        if (sid.isBlank()) return@withContext false
        val wifi = binder.findActiveWifi() ?: return@withContext false
        if (wifi.isMetered) return@withContext false
        val res = PortalClient(createSelfServiceTransport(wifi)).sendHeartbeat(sid)
        if (res.ok) {
            settings.appendMaskedLog("亮屏轻心跳保活成功 (建议周期 ${res.serverIntervalSec ?: 300}s)")
            true
        } else {
            if (res.sessionExpired) settings.lastSessionId = ""
            settings.appendMaskedLog("亮屏心跳失效: ${res.message}")
            false
        }
    }

    private fun publish(
        state: GuardUiState,
        title: String,
        detail: String,
        cooldownUntilEpochSec: Long? = settings.getHandoverState().cooldownUntilEpochSec,
        suggestWebFallbackUrl: String? = null,
        manualSelectDevices: List<OnlineDevice> = emptyList(),
        persistAndBroadcast: Boolean = true,
    ): GuardSnapshot {
        if (persistAndBroadcast) {
            val isVpn = binder.findActiveWifi()?.vpnActive == true
            when (state) {
                GuardUiState.ONLINE, GuardUiState.EXTERNAL_WIFI ->
                    monthlyTraffic.sampleForState(state, isVpnActive = isVpn)
                GuardUiState.OFFLINE, GuardUiState.PORTAL_REQUIRED, GuardUiState.HARD_FUSE ->
                    monthlyTraffic.flushAndMarkOffline(isVpnActive = isVpn)
                else -> Unit
            }
            if (settings.lastStatusTitle != title) settings.lastStatusTitle = title
            if (settings.lastStatusDetail != detail) settings.lastStatusDetail = detail
        }
        val snap = GuardSnapshot(state, title, detail, cooldownUntilEpochSec, suggestWebFallbackUrl, manualSelectDevices)
        _snapshot.value = snap
        if (persistAndBroadcast) {
            StatusWidgetProvider.refreshAll(context, title, detail)
            QuickConnectTileService.requestRefresh(context)
        }
        return snap
    }

    private fun notifyAlert(title: String, message: String, openDevices: Boolean) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val targetIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (openDevices) putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_DEVICES)
        }
        val pi = PendingIntent.getActivity(
            context,
            title.hashCode(),
            targetIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(context, XtuNetGuardApp.CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_tile_net)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { nm.notify(2001, notif) }
    }
}
