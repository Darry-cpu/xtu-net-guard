package cn.xtu.netguard.core.protocol

import cn.xtu.netguard.core.model.HeartbeatResult
import cn.xtu.netguard.core.model.LoginOutcome
import cn.xtu.netguard.core.model.LoginResult
import cn.xtu.netguard.core.model.PortalSessionInfo
import cn.xtu.netguard.core.model.ProbeResult
import cn.xtu.netguard.core.model.ProbeStatus
import cn.xtu.netguard.core.util.MacNormalizer
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin Xiangtan University Ruijie v5 Portal Client.
 * Grounded strictly in docs/xtu-protocol.md & live captures on zz.xtu.edu.cn.
 */
class PortalClient(
    private val transport: HttpTransport,
    private val cookieJar: PortalCookieJar = PortalCookieJar(),
    private val portalBase: String = PortalAllowList.DEFAULT_PORTAL_BASE,
) {
    companion object {
        val PROBE_URLS = listOf(
            "http://www.msftconnecttest.com/connecttest.txt",
            "http://connect.rom.miui.com/generate_204",
            "http://wifi.vivo.com.cn/generate_204",
            "http://123.123.123.123",
        )
        const val EXPECT_MSFT_BODY = "Microsoft Connect Test"
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

        private val HTML_HREF_REGEX = Regex("""top\.self\.location\.href\s*=\s*['"]([^'"]+)['"]""")
        private val GENERIC_HREF_REGEX = Regex("""location\.href\s*=\s*['"]([^'"]*eportal/index\.jsp[^'"]*)['"]""")
        private val EPORTAL_INLINE_REGEX = Regex("""(https?://[^'"<\s]*eportal/index\.jsp\?[^'"<\s]+)""")
        private val RELATIVE_EPORTAL_REGEX = Regex("""eportal/index\.jsp\?([^'"<\s]+)""")

        private val CREDENTIAL_KEYWORDS = listOf("密码错误", "密码不正确", "用户不存在", "用户名或密码")
        private val RESTRICTED_KEYWORDS = listOf("欠费", "余额不足", "停机", "封禁", "暂停使用")
        private val MAX_DEVICE_KEYWORDS = listOf("达到同时在线用户数量上限", "在线用户数量上限", "终端数已达上限", "同时在线数")
        private val ALREADY_ONLINE_KEYWORDS = listOf("已经在线")
        private val CAPTCHA_KEYWORDS = listOf("验证码", "captcha")
        private val ISP_KEYWORDS = listOf("RD103", "RD204")

        fun classifyErrorMessage(message: String): LoginOutcome {
            val msg = message.trim()
            val lower = msg.lowercase()
            return when {
                CREDENTIAL_KEYWORDS.any { msg.contains(it) } -> LoginOutcome.CREDENTIAL_REJECTED
                RESTRICTED_KEYWORDS.any { msg.contains(it) } -> LoginOutcome.ACCOUNT_RESTRICTED
                MAX_DEVICE_KEYWORDS.any { msg.contains(it) } -> LoginOutcome.MAX_DEVICES_EXCEEDED
                ALREADY_ONLINE_KEYWORDS.any { msg.contains(it) } -> LoginOutcome.ALREADY_ONLINE
                CAPTCHA_KEYWORDS.any { lower.contains(it.lowercase()) } -> LoginOutcome.CAPTCHA_REQUIRED
                ISP_KEYWORDS.any { msg.contains(it, ignoreCase = true) } -> LoginOutcome.ISP_ERROR
                else -> LoginOutcome.UNKNOWN_ERROR
            }
        }

        fun extractQueryParam(rawQuery: String?, name: String): String? {
            if (rawQuery.isNullOrBlank()) return null
            val cleaned = rawQuery.replace("&amp;", "&")
            for (part in cleaned.split("&")) {
                val idx = part.indexOf('=')
                if (idx <= 0) continue
                val key = part.substring(0, idx)
                if (key == name) {
                    val value = part.substring(idx + 1)
                    return try {
                        URLDecoder.decode(value, StandardCharsets.UTF_8.name())
                    } catch (_: Exception) {
                        value
                    }
                }
            }
            return null
        }

        /**
         * Distinguishes XTU campus Wi-Fi subnets from mobile hotspots and home routers
         * with ZERO location permission!
         * - Mobile hotspots are metered (isMetered == true), or 192.168.x.x (Android/Windows)
         *   or 172.20.10.x (iOS Personal Hotspot).
         * - XTU campus Wi-Fi is unmetered and assigns 172.16-31.x.x (non-172.20.10), 10.x.x.x, or 202.197.x.x.
         */
        fun isLikelyXtuCampusSubnet(
            ipv4: String,
            isMetered: Boolean,
            prefixLength: Int = 0,
            gatewayIpv4: String = "",
            dnsServers: List<String> = emptyList(),
        ): Boolean {
            if (isMetered) return false
            val ip = ipv4.trim()
            if (ip.isBlank()) return false
            if (ip.startsWith("192.168.")) return false
            if (ip.startsWith("172.20.10.")) return false // iOS Personal Hotspot
            if (ip.startsWith("169.254.")) return false
            if (ip.startsWith("198.18.") || ip.startsWith("198.19.")) return false // TUN Fake-IP
            // Android 13-15 random /24 hotspot: 10.x.x.x/24 where phone is both GW and sole IPv4 DNS
            if (ip.startsWith("10.") && prefixLength == 24 && gatewayIpv4.isNotBlank() && dnsServers.isNotEmpty() &&
                dnsServers.all { it.trim() == gatewayIpv4.trim() }
            ) {
                return false
            }
            if (ip.startsWith("10.") || ip.startsWith("202.197.")) return true
            if (ip.startsWith("172.")) {
                val second = ip.split(".").getOrNull(1)?.toIntOrNull() ?: return false
                return second in 16..31
            }
            return false
        }
    }

    /**
     * Probe captive portal status over cleartext HTTP without following redirects.
     * When internet is already reachable, distinguishes XTU campus Wi-Fi from external Wi-Fi/hotspots
     * using [wifiIpv4], [isMetered], subnet metadata, and live reachability of `zz.xtu.edu.cn`.
     */
    fun probe(
        urls: List<String> = PROBE_URLS,
        wifiIpv4: String = "",
        isMetered: Boolean = false,
        verifyCampusIfOnline: Boolean = true,
        prefixLength: Int = 0,
        gatewayIpv4: String = "",
        dnsServers: List<String> = emptyList(),
    ): ProbeResult {
        var lastError = ""
        for (url in urls) {
            val resp = try {
                transport.execute(
                    HttpRequest(
                        method = "GET",
                        url = url,
                        headers = baseHeaders(url),
                        timeoutMs = 3_000,
                        followRedirects = false,
                    )
                )
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
                continue
            }

            val location = resp.firstHeader("Location").orEmpty().replace("&amp;", "&")
            val body = resp.body

            // Case 1: HTTP 3xx captive portal redirect
            if (resp.statusCode in listOf(301, 302, 303, 307, 308) && location.isNotBlank()) {
                return if (PortalAllowList.isAllowedUrl(location)) {
                    val qs = location.substringAfter("?", "")
                    ProbeResult(
                        status = ProbeStatus.XTU_PORTAL_REQUIRED,
                        probeUrl = url,
                        redirectUrl = location,
                        queryString = qs.ifBlank { null },
                        httpStatus = resp.statusCode,
                        detail = "HTTP ${resp.statusCode} redirect to allow-listed XTU portal",
                    )
                } else {
                    ProbeResult(
                        status = ProbeStatus.OTHER_PORTAL,
                        probeUrl = url,
                        redirectUrl = location,
                        httpStatus = resp.statusCode,
                        detail = "Redirect host not in XTU allow-list",
                    )
                }
            }

            // Case 2: HTTP 200 HTML meta/JS redirect to eportal/index.jsp
            val htmlRedirect = (
                HTML_HREF_REGEX.find(body)?.groupValues?.getOrNull(1)
                    ?: GENERIC_HREF_REGEX.find(body)?.groupValues?.getOrNull(1)
                    ?: EPORTAL_INLINE_REGEX.find(body)?.groupValues?.getOrNull(1)
                )?.replace("&amp;", "&")

            if (!htmlRedirect.isNullOrBlank()) {
                return if (PortalAllowList.isAllowedUrl(htmlRedirect)) {
                    ProbeResult(
                        status = ProbeStatus.XTU_PORTAL_REQUIRED,
                        probeUrl = url,
                        redirectUrl = htmlRedirect,
                        queryString = htmlRedirect.substringAfter("?", "").ifBlank { null },
                        httpStatus = resp.statusCode,
                        detail = "HTML redirect to allow-listed XTU portal",
                    )
                } else {
                    ProbeResult(
                        status = ProbeStatus.OTHER_PORTAL,
                        probeUrl = url,
                        redirectUrl = htmlRedirect,
                        httpStatus = resp.statusCode,
                        detail = "HTML redirect host not in XTU allow-list",
                    )
                }
            }
            if (body.contains("eportal/index.jsp")) {
                val hasAllowedHost = PortalAllowList.ALLOWED_HOSTS.any { body.contains(it, ignoreCase = true) }
                if (!hasAllowedHost) {
                    return ProbeResult(
                        status = ProbeStatus.OTHER_PORTAL,
                        probeUrl = url,
                        httpStatus = resp.statusCode,
                        detail = "Inline eportal/index.jsp without allow-listed XTU host",
                    )
                }
                val relQs = RELATIVE_EPORTAL_REGEX.find(body)?.groupValues?.getOrNull(1)?.replace("&amp;", "&")
                return ProbeResult(
                    status = ProbeStatus.XTU_PORTAL_REQUIRED,
                    probeUrl = url,
                    redirectUrl = "$portalBase/eportal/index.jsp${if (!relQs.isNullOrBlank()) "?$relQs" else ""}",
                    queryString = relQs,
                    httpStatus = resp.statusCode,
                    detail = "Inline eportal/index.jsp detected",
                )
            }

            // Case 3: Internet is reachable -> verify whether this Wi-Fi is actually XTU campus network!
            val internetReachable = (url.endsWith("connecttest.txt") && resp.statusCode == 200 && body.contains(EXPECT_MSFT_BODY)) ||
                (!url.endsWith("connecttest.txt") && !url.contains("123.123.123.123") && (resp.statusCode == 204 || (resp.statusCode == 200 && body.isBlank())))

            if (internetReachable) {
                if (!verifyCampusIfOnline) {
                    return ProbeResult(ProbeStatus.XTU_ONLINE, url, httpStatus = resp.statusCode, detail = "Online probe OK")
                }
                if (isMetered) {
                    return ProbeResult(
                        status = ProbeStatus.EXTERNAL_WIFI_ONLINE,
                        probeUrl = url,
                        httpStatus = resp.statusCode,
                        detail = "检测到手机热点 / 按流量计费 Wi-Fi，非湘大校园网",
                    )
                }
                if (wifiIpv4.isNotBlank() && !isLikelyXtuCampusSubnet(wifiIpv4, isMetered, prefixLength, gatewayIpv4, dnsServers)) {
                    return ProbeResult(
                        status = ProbeStatus.EXTERNAL_WIFI_ONLINE,
                        probeUrl = url,
                        httpStatus = resp.statusCode,
                        detail = "当前为普通局域网 Wi-Fi，非湘大校园网",
                    )
                }
                // Double-check zz.xtu.edu.cn portal endpoint reachability on this Wi-Fi
                val campusReachable = isXtuPortalReachable()
                return if (campusReachable) {
                    ProbeResult(
                        status = ProbeStatus.XTU_ONLINE,
                        probeUrl = url,
                        httpStatus = resp.statusCode,
                        detail = "湘大校园网已连通，外网探测通过",
                    )
                } else {
                    ProbeResult(
                        status = ProbeStatus.EXTERNAL_WIFI_ONLINE,
                        probeUrl = url,
                        httpStatus = resp.statusCode,
                        detail = "已连入普通 Wi-Fi，无法直连湘大门户",
                    )
                }
            }
        }

        return ProbeResult(
            status = ProbeStatus.OFFLINE,
            detail = lastError.ifBlank { "All probe URLs failed" },
        )
    }

    fun isXtuPortalReachable(overrideBase: String = portalBase): Boolean {
        return try {
            val url = "${overrideBase.trimEnd('/')}/sam-sso/api/sso/server/name"
            val r = transport.execute(
                HttpRequest(
                    method = "GET",
                    url = url,
                    headers = baseHeaders(url),
                    timeoutMs = 3_000,
                    followRedirects = false,
                )
            )
            r.statusCode == 200 && r.body.contains("cas-sso")
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Exchange portal queryString for a full [PortalSessionInfo] including the REAL
     * server-decrypted `userIp`, `userMac` (12-char hex), `nasIp`, and `customPageId`
     * from the `302 Location` header, and promote `JSESSIONID` to Path=/ .
     */
    fun acquireSessionInfo(queryString: String, overrideBase: String = portalBase): PortalSessionInfo? {
        val cleanQs = queryString.replace("&amp;", "&")
        val url = "${overrideBase.trimEnd('/')}/eportal/index.jsp?$cleanQs"
        val resp = try {
            transport.execute(
                HttpRequest(
                    method = "GET",
                    url = url,
                    headers = baseHeaders(url),
                    timeoutMs = 8_000,
                    followRedirects = false,
                )
            )
        } catch (_: Exception) {
            return null
        }

        cookieJar.storeFromResponse(url, resp)
        val host = try {
            URI(overrideBase).host ?: "zz.xtu.edu.cn"
        } catch (_: Exception) {
            "zz.xtu.edu.cn"
        }
        cookieJar.promoteJSessionIdToRoot(host)

        val loc = resp.firstHeader("Location") ?: return null
        val locQuery = loc.substringAfter("?", "")
        val sid = extractQueryParam(locQuery, "sessionId")?.ifBlank { null } ?: return null
        return PortalSessionInfo(
            sessionId = sid,
            userIp = extractQueryParam(locQuery, "userIp").orEmpty(),
            userMac = MacNormalizer.normalize(extractQueryParam(locQuery, "userMac")),
            nasIp = extractQueryParam(locQuery, "nasIp").orEmpty(),
            customPageId = extractQueryParam(locQuery, "customPageId").orEmpty(),
            portalMainUrl = loc,
        )
    }

    fun acquireSessionId(queryString: String, overrideBase: String = portalBase): String? =
        acquireSessionInfo(queryString, overrideBase)?.sessionId

    /**
     * Full direct authentication:
     * 1) `GET /eportal/index.jsp?<qs>` -> extracts real `sessionId`, decrypted `userMac`, `userIp`, `nasIp`, `customPageId`
     * 2) `POST /api/aggregation/portal/portalAuthen/login` using REAL decrypted `userMac`
     * 3) Fallback to `flowIdentityVerify` if primary fails with non-fuse, non-max-device error
     * 4) Fallback to `sam-sso/login` / `cas-sso/login` AES-ECB portal login if both JSON APIs fail!
     */
    fun login(
        userId: String,
        password: String,
        queryString: String,
        service: String? = null,
        localIp: String = "",
        localMac: String = "",
        overrideBase: String = portalBase,
    ): LoginResult {
        val base = overrideBase.trimEnd('/')
        val cleanQs = queryString.replace("&amp;", "&")
        val session = acquireSessionInfo(cleanQs, base)
            ?: return LoginResult(LoginOutcome.NETWORK_ERROR, "无法获取门户 sessionId，请确认已连上湘大 Wi-Fi")

        val macFromQuery = MacNormalizer.normalize(extractQueryParam(cleanQs, "mac"))
        val resolvedMac = session.userMac
            .ifEmpty { macFromQuery }
            .ifEmpty { MacNormalizer.normalize(localMac) }
        val resolvedIp = session.userIp
            .ifBlank { extractQueryParam(cleanQs, "wlanuserip").orEmpty() }
            .ifBlank { localIp }

        val primary = postPortalAuthenLogin(
            base = base,
            session = session,
            userId = userId,
            password = password,
            queryString = cleanQs,
            mac = resolvedMac,
            service = service,
        )

        if (primary.outcome == LoginOutcome.SUCCESS ||
            primary.outcome == LoginOutcome.ALREADY_ONLINE ||
            primary.isHardFuse ||
            primary.outcome == LoginOutcome.MAX_DEVICES_EXCEEDED ||
            primary.outcome == LoginOutcome.CAPTCHA_REQUIRED
        ) {
            return primary
        }

        // Fallback 1: Ruijie v5 flowIdentityVerify
        val fallback = postFlowIdentityVerify(
            base = base,
            session = session,
            userId = userId,
            password = password,
            queryString = cleanQs,
            ip = resolvedIp,
            mac = resolvedMac,
        )
        if (fallback.outcome == LoginOutcome.SUCCESS ||
            fallback.outcome == LoginOutcome.ALREADY_ONLINE ||
            fallback.isHardFuse ||
            fallback.outcome == LoginOutcome.MAX_DEVICES_EXCEEDED
        ) {
            return fallback
        }

        // Fallback 2: Ruijie v5 /cas-sso/login (or /sam-sso/login) AES-ECB portal flow
        if (session.customPageId.isNotBlank() && resolvedIp.isNotBlank() && resolvedMac.isNotBlank()) {
            val ssoFallback = tryPortalCasSsoLogin(
                base = base,
                session = session,
                userId = userId,
                password = password,
                ip = resolvedIp,
                mac = resolvedMac,
            )
            if (ssoFallback.outcome == LoginOutcome.SUCCESS ||
                ssoFallback.isHardFuse ||
                ssoFallback.outcome == LoginOutcome.MAX_DEVICES_EXCEEDED ||
                ssoFallback.outcome == LoginOutcome.CAPTCHA_REQUIRED
            ) {
                return ssoFallback
            }
        }

        return primary
    }

    private fun postPortalAuthenLogin(
        base: String,
        session: PortalSessionInfo,
        userId: String,
        password: String,
        queryString: String,
        mac: String,
        service: String?,
    ): LoginResult {
        val url = "$base/api/aggregation/portal/portalAuthen/login"
        val bodyObj = JSONObject().apply {
            put("password", password)
            put("queryString", queryString)
            put("service", if (service.isNullOrBlank()) JSONObject.NULL else service)
            put("userId", userId)
            put("autoLogin", false)
            put("macAddr", mac)
            put("mode", "mobile")
            put("sessionId", session.sessionId)
        }

        val headers = baseHeaders(url).toMutableMap().apply {
            put("Origin", base)
            if (session.portalMainUrl.isNotBlank()) {
                put("Referer", session.portalMainUrl)
            }
        }

        val resp = try {
            transport.execute(
                HttpRequest(
                    method = "POST",
                    url = url,
                    headers = headers,
                    body = bodyObj.toString(),
                    contentType = "application/json;charset=UTF-8",
                    timeoutMs = 14_000,
                    followRedirects = false,
                )
            )
        } catch (e: Exception) {
            return LoginResult(LoginOutcome.NETWORK_ERROR, e.message ?: "portalAuthen/login request error", sessionId = session.sessionId)
        }
        cookieJar.storeFromResponse(url, resp)

        val root = parseJsonSafely(resp.body)
            ?: return LoginResult(LoginOutcome.UNKNOWN_ERROR, "Invalid JSON from portalAuthen/login (HTTP ${resp.statusCode})", sessionId = session.sessionId)

        val code = root.optInt("code", -1)
        val data = root.optJSONObject("data")
        val resultStr = data.optNonNullString("result")
        val userIndex = data.optNonNullString("userIndex")
        val msg = data.optNonNullString("message").ifBlank { root.optNonNullString("message") }

        val explicitFail = resultStr.equals("fail", ignoreCase = true) || resultStr.equals("false", ignoreCase = true)
        if (!explicitFail && (resultStr.equals("success", ignoreCase = true) || (code == 200 && userIndex.isNotBlank()))) {
            return LoginResult(
                outcome = LoginOutcome.SUCCESS,
                message = msg.ifBlank { "OK" },
                sessionId = session.sessionId,
                userIndex = userIndex.ifBlank { null },
                rawCode = code,
            )
        }

        val outcome = classifyErrorMessage(msg)
        return LoginResult(
            outcome = outcome,
            message = msg.ifBlank { "portalAuthen/login failed (code=$code)" },
            sessionId = session.sessionId,
            rawCode = code,
        )
    }

    private fun postFlowIdentityVerify(
        base: String,
        session: PortalSessionInfo,
        userId: String,
        password: String,
        queryString: String,
        ip: String,
        mac: String,
    ): LoginResult {
        val nodeUrl = "$base/eportal/workFlow/getCurrentNode"
        var flowSessionId = session.sessionId
        try {
            val nodeBody = JSONObject().apply {
                put("sessionId", session.sessionId)
                put("flowKey", "portal_auth")
            }
            val nodeResp = transport.execute(
                HttpRequest(
                    method = "POST",
                    url = nodeUrl,
                    headers = baseHeaders(nodeUrl),
                    body = nodeBody.toString(),
                    contentType = "application/json;charset=UTF-8",
                    timeoutMs = 8_000,
                )
            )
            cookieJar.storeFromResponse(nodeUrl, nodeResp)
            val nodeData = parseJsonSafely(nodeResp.body)?.optJSONObject("data")
            val fromFlowParam = nodeData
                ?.optJSONObject("flowSessionInfo")
                ?.optJSONObject("flowParam")
                .optNonNullString("flowSessionId")
            val fromNode = nodeData.optNonNullString("sessionId")
            flowSessionId = fromFlowParam.ifBlank { fromNode.ifBlank { session.sessionId } }
        } catch (_: Exception) {
        }

        val verifyUrl = "$base/api/aggregation/portal/flowProcedure/flowIdentityVerify"
        val flowParam = JSONObject().apply {
            put("currentStage", "AUTHENTICATION")
            put("flowSessionId", flowSessionId)
            put("code", "no")
            put("state", JSONObject.NULL)
            put("queryString", queryString)
            put("mode", JSONObject.NULL)
        }
        val verifyBody = JSONObject().apply {
            put("nodeIp", ip)
            put("nodeMac", mac)
            put("flowParam", flowParam)
            put("userName", userId)
            put("userPassword", password)
            put("isEncrypted", false)
            put("authenticationMethod", "ACCOUNT_PASSWORD")
            put("mode", "pc")
            put("sessionId", session.sessionId)
        }

        val resp = try {
            transport.execute(
                HttpRequest(
                    method = "POST",
                    url = verifyUrl,
                    headers = baseHeaders(verifyUrl),
                    body = verifyBody.toString(),
                    contentType = "application/json;charset=UTF-8",
                    timeoutMs = 14_000,
                )
            )
        } catch (e: Exception) {
            return LoginResult(LoginOutcome.NETWORK_ERROR, e.message ?: "flowIdentityVerify request error", sessionId = session.sessionId)
        }

        val root = parseJsonSafely(resp.body)
            ?: return LoginResult(LoginOutcome.UNKNOWN_ERROR, "Invalid JSON from flowIdentityVerify", sessionId = session.sessionId)
        val data = root.optJSONObject("data")
        if (data?.optBoolean("verifySuccess", false) == true) {
            return LoginResult(LoginOutcome.SUCCESS, "OK (flowIdentityVerify)", sessionId = session.sessionId, rawCode = root.optInt("code", 200))
        }
        val msg = data.optNonNullString("message").ifBlank { root.optNonNullString("message") }
        return LoginResult(classifyErrorMessage(msg), msg, sessionId = session.sessionId, rawCode = root.optInt("code", -1))
    }

    /**
     * Fallback 2: Ruijie v5 CAS-SSO Portal login (used when portalAuthen/login returns
     * "Portal认证失败,请刷新重试！" on encrypted-query / SSO-enforced portals).
     */
    private fun tryPortalCasSsoLogin(
        base: String,
        session: PortalSessionInfo,
        userId: String,
        password: String,
        ip: String,
        mac: String,
    ): LoginResult {
        val ssoPath = "$base/cas-sso/login?flowSessionId=${session.sessionId}" +
            "&customPageId=${session.customPageId}" +
            "&preview=false&appType=normal&language=zh-CN" +
            "&nasIp=${session.nasIp}&userIp=$ip&userMac=$mac"
        val ssoRes = XtuSelfServiceClient(transport, cookieJar, base)
            .submitPortalSsoForm(ssoPath, userId, password)
        return when (ssoRes) {
            is XtuSelfServiceClient.PortalSsoOutcome.Success ->
                LoginResult(LoginOutcome.SUCCESS, "OK (CAS-SSO)", sessionId = session.sessionId, rawCode = 200)
            is XtuSelfServiceClient.PortalSsoOutcome.CaptchaRequired ->
                LoginResult(LoginOutcome.CAPTCHA_REQUIRED, "校园网需要输入验证码", sessionId = session.sessionId)
            is XtuSelfServiceClient.PortalSsoOutcome.Failed ->
                LoginResult(classifyErrorMessage(ssoRes.message), ssoRes.message, sessionId = session.sessionId)
        }
    }

    /**
     * Lightweight session heartbeat (screen-on only on Android, continuous on Windows).
     */
    fun sendHeartbeat(sessionId: String, overrideBase: String = portalBase): HeartbeatResult {
        if (sessionId.isBlank()) {
            return HeartbeatResult(ok = false, sessionExpired = true, message = "Empty sessionId")
        }
        val url = "${overrideBase.trimEnd('/')}/api/aggregation/portal/flowProcedure/heartbeat"
        val body = JSONObject().put("sessionId", sessionId).toString()
        val resp = try {
            transport.execute(
                HttpRequest(
                    method = "POST",
                    url = url,
                    headers = baseHeaders(url),
                    body = body,
                    contentType = "application/json;charset=UTF-8",
                    timeoutMs = 8_000,
                )
            )
        } catch (e: Exception) {
            return HeartbeatResult(ok = false, message = e.message ?: "Heartbeat network error")
        }

        val root = parseJsonSafely(resp.body)
            ?: return HeartbeatResult(ok = false, message = "Invalid heartbeat JSON (HTTP ${resp.statusCode})")
        val code = root.optInt("code", -1)
        val data = root.optJSONObject("data")
        if (code == 200) {
            val beat = data?.optInt("heartBeat", 0)?.takeIf { it > 0 }
            return HeartbeatResult(ok = true, serverIntervalSec = beat, message = "OK")
        }
        val msg = root.optNonNullString("message").ifBlank { "Heartbeat failed" }
        return HeartbeatResult(
            ok = false,
            sessionExpired = code == 401 || msg.contains("expire", ignoreCase = true) || msg.contains("失效"),
            message = msg,
        )
    }

    private fun baseHeaders(url: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map["User-Agent"] = USER_AGENT
        map["Accept"] = "application/json, text/plain, */*"
        cookieJar.buildCookieHeader(url)?.let { map["Cookie"] = it }
        return map
    }

    private fun parseJsonSafely(raw: String): JSONObject? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) return null
        return try {
            JSONObject(trimmed)
        } catch (_: Exception) {
            null
        }
    }

    private fun JSONObject?.optNonNullString(key: String): String {
        if (this == null || !has(key) || isNull(key)) return ""
        val value = optString(key, "")
        return if (value.equals("null", ignoreCase = true)) "" else value
    }
}
