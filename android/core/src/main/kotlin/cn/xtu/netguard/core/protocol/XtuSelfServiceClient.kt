package cn.xtu.netguard.core.protocol

import cn.xtu.netguard.core.model.CasCaptchaChallenge
import cn.xtu.netguard.core.model.OnlineDevice
import cn.xtu.netguard.core.model.TrafficFlowItem
import cn.xtu.netguard.core.model.TrafficOverview
import cn.xtu.netguard.core.util.MacNormalizer
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

sealed class SelfServiceResult<out T> {
    data class Success<T>(val data: T) : SelfServiceResult<T>()
    data class CaptchaRequired(val challenge: CasCaptchaChallenge) : SelfServiceResult<Nothing>()
    data class CredentialRejected(val message: String) : SelfServiceResult<Nothing>()
    data class Failure(val message: String) : SelfServiceResult<Nothing>()
}

/**
 * Native Xiangtan University Ruijie v5 Self-Service & CAS-SSO Client.
 * Live-verified endpoints on `https://zz.xtu.edu.cn`:
 * - OAuth2 entry: `GET /self/index` -> `/oauth2/authorization/custom-self` -> `/cas-sso/login`
 * - Online devices: `POST /sam/api/userself/devices`
 * - Kick offline: `POST /sam/api/userself/devices/kick-offline/batch`
 * - Rename/tag device: `POST /sam/api/userself/devices/modify`
 */
class XtuSelfServiceClient(
    private val transport: HttpTransport,
    val cookieJar: PortalCookieJar = PortalCookieJar(),
    private val baseUrl: String = PortalAllowList.DEFAULT_PORTAL_BASE,
) {
    sealed class PortalSsoOutcome {
        data object Success : PortalSsoOutcome()
        data object CaptchaRequired : PortalSsoOutcome()
        data class Failed(val message: String) : PortalSsoOutcome()
    }

    companion object {
        private const val UA =
            "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

        const val PATH_SELF_INDEX = "/self/index"
        const val PATH_DEVICES = "/sam/api/userself/devices"
        const val PATH_KICK_BATCH = "/sam/api/userself/devices/kick-offline/batch"
        const val PATH_DEVICE_MODIFY = "/sam/api/userself/devices/modify"
        const val PATH_NOSENSE_UNBIND = "/sam/api/userself/nosense/unbind/batch"
        const val PATH_PACKAGE_OVERVIEW = "/sam/api/userself/package/overview"
        const val PATH_PACKAGE_FLOW = "/sam/api/userself/package/flow"
        const val PATH_CAPTCHA_IMG = "/cas-sso/api/captcha/generate/DEFAULT"

        private val CROYPTO_RE = Regex("""id="login-croypto"[^>]*>([^<]+)<""")
        private val FLOWKEY_RE = Regex("""id="login-page-flowkey"[^>]*>([^<]+)<""")
        private val ERROR_CODE_RE = Regex("""id="login-error-code"[^>]*>([^<]*)<""")
        private val FAIL_MSG_RE = Regex("""id="loginFailMessage"[^>]*>([^<]*)<""")

        fun aesEcbEncrypt(plainText: String, croyptoBase64: String): String {
            val keyBytes = Base64.getDecoder().decode(croyptoBase64.trim())
            val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
            val encrypted = cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8))
            return Base64.getEncoder().encodeToString(encrypted)
        }

        private val DURATION_H_RE = Regex("""(\d+)\s*(?:小)?时""")
        private val DURATION_M_RE = Regex("""(\d+)\s*分""")
        private val DURATION_S_RE = Regex("""(\d+)\s*秒""")
        private val DURATION_D_RE = Regex("""(\d+)\s*天""")

        fun parseDurationSeconds(raw: String?): Long {
            if (raw.isNullOrBlank()) return -1L
            val days = DURATION_D_RE.find(raw)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            val hours = DURATION_H_RE.find(raw)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            val mins = DURATION_M_RE.find(raw)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            val secs = DURATION_S_RE.find(raw)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            val total = days * 86400L + hours * 3600L + mins * 60L + secs
            return if (total > 0L || raw.contains("秒") || raw.contains("分") || raw.contains("时")) total else -1L
        }

        fun parseOnlineDevicesResponse(raw: String): List<OnlineDevice>? {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{")) return null
            val root = try {
                JSONObject(trimmed)
            } catch (_: Exception) {
                return null
            }
            if (root.optInt("code", -1) != 200) return null
            val data = root.optJSONObject("data") ?: return null
            val onlineArr = data.optJSONArray("onlineDevices") ?: JSONArray()

            val out = ArrayList<OnlineDevice>(onlineArr.length())
            for (i in 0 until onlineArr.length()) {
                val item = onlineArr.optJSONObject(i) ?: continue
                val mac = MacNormalizer.normalize(
                    item.optCleanString("userMac")
                        .ifBlank { item.optCleanString("mac") }
                        .ifBlank { item.optCleanString("macAddr") }
                )
                if (mac.isEmpty()) continue
                val durationStr = item.optCleanString("onlineDuration")
                out += OnlineDevice(
                    mac = mac,
                    ip = item.optCleanString("userIpv4").ifBlank { item.optCleanString("ip") },
                    loginTimeEpochSec = item.optLong("loginTime", item.optLong("onlineTime", i.toLong())),
                    sessionKey = item.optCleanString("onlineUserUuid")
                        .ifBlank { item.optCleanString("sessionId") },
                    deviceName = item.optCleanString("deviceName"),
                    terminalType = item.optCleanString("deviceType").ifBlank { item.optCleanString("authType") },
                    terminalTypeInt = item.optInt("terminalType", 1),
                    defaultServiceUuid = item.optCleanString("defaultServiceOperaporsConfigUuid")
                        .ifBlank { "00_DEFAULT_IN_PACKAGE" },
                    onlineDuration = durationStr,
                    onlineDurationSec = parseDurationSeconds(durationStr),
                    isCurrentDevice = item.optBoolean("currentDevice", false),
                    unifiedAuth = item.optBoolean("unifiedAuthentication", false),
                    bindNoSense = item.optBoolean("bindNoSense", false),
                    noSenseUuid = item.optCleanString("noSenseUuid"),
                    area = item.optCleanString("location"),
                )
            }
            return out
        }

        fun parseTrafficOverview(overviewRaw: String?, flowRaw: String?): TrafficOverview? {
            var pkgName = ""
            var rule = ""
            var period = ""
            var used = ""
            var pct: Int? = null
            var balance = ""
            var parsedAny = false

            if (!overviewRaw.isNullOrBlank() && overviewRaw.trim().startsWith("{")) {
                try {
                    val root = JSONObject(overviewRaw.trim())
                    if (root.optInt("code", -1) == 200) {
                        parsedAny = true
                        val data = root.optJSONObject("data")
                        if (data != null) {
                            val policy = data.optJSONObject("policyInfo")
                            val periodObj = data.optJSONObject("periodInfo")
                            val usedObj = data.optJSONObject("usedInfo")
                            val acctObj = data.optJSONObject("accountInfo")

                            pkgName = policy?.optCleanString("packageName").orEmpty()
                            rule = policy?.optCleanString("periodAndTimeOrFlowDetail").orEmpty()
                            period = periodObj?.optCleanString("dateRangeDesc").orEmpty()
                            used = usedObj?.optCleanString("usedFreeDesc").orEmpty()
                            if (usedObj != null && usedObj.has("flowUsingPercentages") && !usedObj.isNull("flowUsingPercentages")) {
                                pct = usedObj.optDouble("flowUsingPercentages", -1.0)
                                    .takeIf { it >= 0.0 }?.toInt()?.coerceIn(0, 100)
                            }
                            balance = acctObj?.optCleanString("currentFee").orEmpty()
                        }
                    }
                } catch (_: Exception) {
                }
            }

            val items = mutableListOf<TrafficFlowItem>()
            if (!flowRaw.isNullOrBlank() && flowRaw.trim().startsWith("{")) {
                try {
                    val root = JSONObject(flowRaw.trim())
                    if (root.optInt("code", -1) == 200) {
                        parsedAny = true
                        val data = root.optJSONObject("data")
                        val groups = data?.optJSONArray("availableFreeItems")
                        if (groups != null) {
                            for (i in 0 until groups.length()) {
                                val g = groups.optJSONObject(i) ?: continue
                                val charges = g.optJSONArray("chargeItems") ?: continue
                                for (j in 0 until charges.length()) {
                                    val c = charges.optJSONObject(j) ?: continue
                                    val itemPct = if (c.has("usingPercentages") && !c.isNull("usingPercentages")) {
                                        c.optDouble("usingPercentages", -1.0)
                                            .takeIf { it >= 0.0 }?.toInt()?.coerceIn(0, 100)
                                    } else {
                                        null
                                    }
                                    items += TrafficFlowItem(
                                        name = c.optCleanString("name"),
                                        totalDesc = c.optCleanString("totalFreeValueDesc"),
                                        leftDesc = c.optCleanString("leftFreeValueDesc"),
                                        usedPercent = itemPct,
                                    )
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }

            if (!parsedAny) return null
            if (pct == null) {
                pct = items.firstOrNull { it.usedPercent != null }?.usedPercent
            }
            return TrafficOverview(
                packageName = pkgName,
                ruleDesc = rule,
                periodDesc = period,
                usedDesc = used,
                usedPercent = pct,
                balanceDesc = balance,
                flowItems = items,
                updatedAtEpochMs = System.currentTimeMillis(),
            )
        }

        private fun JSONObject.optCleanString(key: String): String {
            if (!has(key) || isNull(key)) return ""
            val v = optString(key, "")
            return if (v.equals("null", ignoreCase = true)) "" else v.trim()
        }
    }

    /**
     * Ensure we have a valid authenticated `/self` session, reusing cached cookies when still alive.
     * Attempts silent CAS-SSO AES-ECB login first; returns [SelfServiceResult.CaptchaRequired]
     * with the real CAPTCHA PNG bytes if the server demands interactive verification.
     */
    fun ensureAuthenticated(
        username: String,
        password: String,
        captchaCode: String = "",
        pendingChallenge: CasCaptchaChallenge? = null,
    ): SelfServiceResult<Unit> {
        val base = baseUrl.trimEnd('/')

        // Fast path: if no explicit captcha submission, check whether cached cookies already work!
        if (pendingChallenge == null) {
            val probe = postSelfApi(PATH_DEVICES, "{}")
            if (probe != null && probe.statusCode == 200 && parseOnlineDevicesResponse(probe.body) != null) {
                return SelfServiceResult.Success(Unit)
            }
        }

        val loginUrl: String
        val croypto: String
        val execution: String

        if (pendingChallenge != null) {
            loginUrl = pendingChallenge.loginUrl
            croypto = pendingChallenge.croypto
            execution = pendingChallenge.execution
        } else {
            // Walk /self/index -> /oauth2/authorization/custom-self -> /cas-sso/login?service=...
            val landed = followRedirectsGet("$base$PATH_SELF_INDEX")
                ?: return SelfServiceResult.Failure("无法连接湘大自助服务（zz.xtu.edu.cn）")

            if (landed.finalUrl.contains("/self") && !landed.finalUrl.contains("/cas-sso/")) {
                return SelfServiceResult.Success(Unit)
            }

            croypto = CROYPTO_RE.find(landed.response.body)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            execution = FLOWKEY_RE.find(landed.response.body)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (croypto.isBlank() || execution.isBlank()) {
                return SelfServiceResult.Failure("未能解析 CAS 登录令牌（页面结构异常）")
            }
            loginUrl = landed.finalUrl
        }

        val submitUrl = if (loginUrl.contains("accept-language=")) {
            loginUrl
        } else {
            val sep = if (loginUrl.contains("?")) "&" else "?"
            "${loginUrl}${sep}accept-language=zh-CN"
        }

        val encPwd = try {
            aesEcbEncrypt(password, croypto)
        } catch (e: Exception) {
            return SelfServiceResult.Failure("密码加密失败: ${e.message}")
        }
        val encCaptcha = try {
            aesEcbEncrypt(captchaCode.trim(), croypto)
        } catch (_: Exception) {
            ""
        }

        val form = encodeForm(
            listOf(
                "username" to username.trim(),
                "type" to "UsernamePassword",
                "_eventId" to "submit",
                "geolocation" to "",
                "execution" to execution,
                "captcha_code" to captchaCode.trim(),
                "croypto" to croypto,
                "password" to encPwd,
                "captcha_payload" to encCaptcha,
            )
        )

        val headers = baseHeaders(submitUrl, accept = "text/html,application/xhtml+xml,*/*").toMutableMap().apply {
            put("Origin", base)
            put("Referer", loginUrl)
        }

        val postResp = try {
            transport.execute(
                HttpRequest(
                    method = "POST",
                    url = submitUrl,
                    headers = headers,
                    body = form,
                    contentType = "application/x-www-form-urlencoded",
                    timeoutMs = 12_000,
                    followRedirects = false,
                )
            )
        } catch (e: Exception) {
            return SelfServiceResult.Failure("自助服务登录请求异常: ${e.message}")
        }
        cookieJar.storeFromResponse(submitUrl, postResp)

        // Follow OAuth2 callback redirect chain back to /self/index
        val finalResult = if (postResp.statusCode in listOf(301, 302, 303, 307, 308)) {
            val loc = resolveUrl(submitUrl, postResp.firstHeader("Location").orEmpty())
            if (loc.isNotBlank() && PortalAllowList.isAllowedUrl(loc)) {
                followRedirectsGet(loc) ?: RedirectOutcome(submitUrl, postResp)
            } else {
                RedirectOutcome(submitUrl, postResp)
            }
        } else {
            RedirectOutcome(submitUrl, postResp)
        }

        // Verify live session by hitting /sam/api/userself/devices
        val verify = postSelfApi(PATH_DEVICES, "{}")
        if (verify != null && verify.statusCode == 200 && parseOnlineDevicesResponse(verify.body) != null) {
            return SelfServiceResult.Success(Unit)
        }

        // Otherwise inspect CAS error page (captcha vs bad password)
        val errHtml = finalResult.response.body
        val errCode = ERROR_CODE_RE.find(errHtml)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val failMsg = FAIL_MSG_RE.find(errHtml)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val combined = "$errCode $failMsg".trim()

        if (combined.contains("密码") || combined.contains("BadCredentials", ignoreCase = true) ||
            combined.contains("AccountNotFound", ignoreCase = true)
        ) {
            return SelfServiceResult.CredentialRejected(failMsg.ifBlank { "学号或密码错误，请核对后重试" })
        }

        val nextCroypto = CROYPTO_RE.find(errHtml)?.groupValues?.getOrNull(1)?.trim().orEmpty().ifBlank { croypto }
        val nextExec = FLOWKEY_RE.find(errHtml)?.groupValues?.getOrNull(1)?.trim().orEmpty().ifBlank { execution }

        // Fetch captcha image bytes for native Glass Captcha Dialog
        val imgBytes = fetchCaptchaImageBytes()
        val hint = when {
            combined.contains("captcha", ignoreCase = true) || combined.contains("验证码") ->
                "验证码不正确或已过期，请重新输入"
            combined.isNotBlank() -> combined
            else -> "湘大自助服务要求输入图形验证码"
        }
        return SelfServiceResult.CaptchaRequired(
            CasCaptchaChallenge(
                loginUrl = finalResult.finalUrl.ifBlank { loginUrl },
                croypto = nextCroypto,
                execution = nextExec,
                imageBytes = imgBytes,
                hintMessage = hint,
            )
        )
    }

    /**
     * Fetch live online devices from `POST /sam/api/userself/devices`.
     */
    fun listOnlineDevices(
        username: String = "",
        password: String = "",
        captchaCode: String = "",
        pendingChallenge: CasCaptchaChallenge? = null,
    ): SelfServiceResult<List<OnlineDevice>> {
        val fast = postSelfApi(PATH_DEVICES, "{}")
        if (fast != null && fast.statusCode == 200) {
            val parsed = parseOnlineDevicesResponse(fast.body)
            if (parsed != null) return SelfServiceResult.Success(parsed)
        }

        if (username.isBlank() || password.isEmpty()) {
            return SelfServiceResult.Failure("未配置学号密码，无法自动查询在线设备")
        }

        when (val auth = ensureAuthenticated(username, password, captchaCode, pendingChallenge)) {
            is SelfServiceResult.Success -> Unit
            is SelfServiceResult.CaptchaRequired -> return auth
            is SelfServiceResult.CredentialRejected -> return auth
            is SelfServiceResult.Failure -> return auth
        }

        val resp = postSelfApi(PATH_DEVICES, "{}")
            ?: return SelfServiceResult.Failure("拉取在线设备请求失败")
        val devices = parseOnlineDevicesResponse(resp.body)
            ?: return SelfServiceResult.Failure("在线设备接口返回异常 (HTTP ${resp.statusCode})")
        return SelfServiceResult.Success(devices)
    }

    /**
     * Fetch campus package overview, account balance, and remaining flow quota
     * via `POST /sam/api/userself/package/overview` & `POST /sam/api/userself/package/flow`.
     */
    fun fetchTrafficOverview(
        username: String = "",
        password: String = "",
    ): SelfServiceResult<TrafficOverview> {
        var ovResp = postSelfApi(PATH_PACKAGE_OVERVIEW, "{}")
        var flResp = postSelfApi(PATH_PACKAGE_FLOW, "{}")
        var parsed = parseTrafficOverview(ovResp?.body, flResp?.body)
        if (parsed != null) return SelfServiceResult.Success(parsed)

        if (username.isBlank() || password.isEmpty()) {
            return SelfServiceResult.Failure("未配置学号密码，无法查询校园网流量")
        }
        when (val auth = ensureAuthenticated(username, password)) {
            is SelfServiceResult.Success -> Unit
            is SelfServiceResult.CaptchaRequired -> return auth
            is SelfServiceResult.CredentialRejected -> return auth
            is SelfServiceResult.Failure -> return auth
        }
        ovResp = postSelfApi(PATH_PACKAGE_OVERVIEW, "{}")
        flResp = postSelfApi(PATH_PACKAGE_FLOW, "{}")
        parsed = parseTrafficOverview(ovResp?.body, flResp?.body)
            ?: return SelfServiceResult.Failure("校园网流量接口暂未返回数据")
        return SelfServiceResult.Success(parsed)
    }

    /**
     * Kick a specific online device via `POST /sam/api/userself/devices/kick-offline/batch`.
     */
    fun kickDevice(device: OnlineDevice): SelfServiceResult<Unit> {
        if (device.sessionKey.isBlank()) {
            return SelfServiceResult.Failure("该设备缺少 onlineUserUuid，无法下线")
        }
        val payload = JSONObject().apply {
            put("onlineUserUuids", JSONArray().put(device.sessionKey))
            put("kickUnifiedAuthOffline", !(device.unifiedAuth && device.isCurrentDevice))
        }
        val resp = postSelfApi(PATH_KICK_BATCH, payload.toString())
            ?: return SelfServiceResult.Failure("踢下线请求网络异常")

        val code = try {
            JSONObject(resp.body).optInt("code", -1)
        } catch (_: Exception) {
            -1
        }
        return if (resp.statusCode == 200 && code == 200) {
            SelfServiceResult.Success(Unit)
        } else {
            SelfServiceResult.Failure("踢下线失败 (HTTP ${resp.statusCode}, code=$code)")
        }
    }

    /**
     * Best-effort server-side device name tagging via `/sam/api/userself/devices/modify`.
     * Uses full Ruijie v5 5-field contract so server accepts rename cleanly.
     */
    fun renameDeviceOnServer(device: OnlineDevice, newName: String): Boolean {
        val macDash = MacNormalizer.formatColon(device.mac).replace(":", "-")
        val payload = JSONObject().apply {
            put("userMac", macDash)
            put("name", newName.take(32))
            put("location", device.area)
            put("defaultServiceOperaporsConfigUuid", device.defaultServiceUuid.ifBlank { "00_DEFAULT_IN_PACKAGE" })
            put("terminalType", device.terminalTypeInt)
        }
        val resp = postSelfApi(PATH_DEVICE_MODIFY, payload.toString()) ?: return false
        return try {
            resp.statusCode == 200 && JSONObject(resp.body).optInt("code", -1) == 200
        } catch (_: Exception) {
            false
        }
    }

    fun tagDeviceProtectedOnServer(device: OnlineDevice, protect: Boolean): Boolean {
        val baseName = device.deviceName
            .removePrefix(OnlineDevice.PROTECTED_NAME_PREFIX)
            .removePrefix(OnlineDevice.MOBILE_NAME_PREFIX)
            .trim()
            .ifBlank { device.terminalType.ifBlank { "主力电脑" } }
        val newName = if (protect) "${OnlineDevice.PROTECTED_NAME_PREFIX}$baseName" else baseName
        return renameDeviceOnServer(device, newName)
    }

    fun tagDeviceAsMobileOnServer(device: OnlineDevice, mobileLabel: String): Boolean {
        if (device.isServerTaggedProtected) return false
        val cleanLabel = mobileLabel.trim().ifBlank { "安卓设备" }
        val targetName = "${OnlineDevice.MOBILE_NAME_PREFIX}$cleanLabel"
        if (device.deviceName == targetName) return true
        return renameDeviceOnServer(device, targetName)
    }

    /**
     * Unbind 7-day MAC seamless auth (MAB) on a mobile device via
     * `POST /sam/api/userself/nosense/unbind/batch` so the campus gateway stops
     * silently auto-authenticating that phone and kicking the user's protected PC.
     */
    fun unbindNoSense(noSenseUuid: String): SelfServiceResult<Unit> {
        if (noSenseUuid.isBlank()) {
            return SelfServiceResult.Failure("该设备未绑定无感认证")
        }
        val payload = JSONObject().put("noSenseUuids", JSONArray().put(noSenseUuid))
        val resp = postSelfApi(PATH_NOSENSE_UNBIND, payload.toString())
            ?: return SelfServiceResult.Failure("解绑无感认证请求失败")
        val parsed = try {
            JSONObject(resp.body)
        } catch (_: Exception) {
            null
        }
        val code = parsed?.optInt("code", -1) ?: -1
        val msg = parsed?.optCleanString("message").orEmpty()
        return if (resp.statusCode == 200 && code == 200) {
            SelfServiceResult.Success(Unit)
        } else {
            SelfServiceResult.Failure("关闭无感认证失败 (HTTP ${resp.statusCode}, code=$code, $msg)")
        }
    }

    /**
     * Portal CAS-SSO form submission fallback (when `portalAuthen/login` rejects encrypted query).
     */
    fun submitPortalSsoForm(ssoUrl: String, username: String, password: String): PortalSsoOutcome {
        val getResp = try {
            transport.execute(
                HttpRequest(
                    method = "GET",
                    url = ssoUrl,
                    headers = baseHeaders(ssoUrl, accept = "text/html,*/*"),
                    timeoutMs = 10_000,
                )
            )
        } catch (e: Exception) {
            return PortalSsoOutcome.Failed(e.message ?: "SSO GET failed")
        }
        cookieJar.storeFromResponse(ssoUrl, getResp)

        val croypto = CROYPTO_RE.find(getResp.body)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val execution = FLOWKEY_RE.find(getResp.body)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (croypto.isBlank() || execution.isBlank()) {
            return PortalSsoOutcome.Failed("Portal SSO token missing")
        }

        val encPwd = try {
            aesEcbEncrypt(password, croypto)
        } catch (e: Exception) {
            return PortalSsoOutcome.Failed("AES encrypt error: ${e.message}")
        }
        val encCap = try {
            aesEcbEncrypt("", croypto)
        } catch (_: Exception) {
            ""
        }

        val postUrl = "$ssoUrl&accept-language=zh-CN"
        val form = encodeForm(
            listOf(
                "username" to username.trim(),
                "type" to "UsernamePassword",
                "_eventId" to "submit",
                "geolocation" to "",
                "execution" to execution,
                "captcha_code" to "",
                "croypto" to croypto,
                "password" to encPwd,
                "captcha_payload" to encCap,
            )
        )

        val headers = baseHeaders(postUrl, accept = "text/html,*/*").toMutableMap().apply {
            put("Origin", baseUrl.trimEnd('/'))
            put("Referer", ssoUrl)
        }
        val postResp = try {
            transport.execute(
                HttpRequest(
                    method = "POST",
                    url = postUrl,
                    headers = headers,
                    body = form,
                    contentType = "application/x-www-form-urlencoded",
                    timeoutMs = 12_000,
                    followRedirects = false,
                )
            )
        } catch (e: Exception) {
            return PortalSsoOutcome.Failed(e.message ?: "SSO POST failed")
        }
        cookieJar.storeFromResponse(postUrl, postResp)

        val loc = postResp.firstHeader("Location").orEmpty()
        if (postResp.statusCode in listOf(301, 302, 303) && loc.isNotBlank()) {
            val resolved = resolveUrl(postUrl, loc)
            val followed = if (PortalAllowList.isAllowedUrl(resolved)) followRedirectsGet(resolved) else null
            val finalUrl = followed?.finalUrl ?: resolved
            val followOk = followed == null || followed.response.statusCode in 200..399
            if (followOk && (resolved.contains("ticket=") || finalUrl.contains("ticket=") || finalUrl.contains("auth-success") || finalUrl.contains("success"))) {
                return PortalSsoOutcome.Success
            }
        }

        val errCode = ERROR_CODE_RE.find(postResp.body)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val failMsg = FAIL_MSG_RE.find(postResp.body)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val combined = "$errCode $failMsg".trim()
        return when {
            combined.contains("captcha", ignoreCase = true) || combined.contains("验证码") ->
                PortalSsoOutcome.CaptchaRequired
            combined.isNotBlank() -> PortalSsoOutcome.Failed(combined)
            else -> PortalSsoOutcome.Failed("CAS-SSO portal auth did not complete")
        }
    }

    private fun postSelfApi(path: String, jsonBody: String): HttpResponse? {
        val base = baseUrl.trimEnd('/')
        val url = "$base$path"
        val headers = baseHeaders(url, accept = "application/json, text/plain, */*").toMutableMap().apply {
            put("clientType", "self")
            put("Origin", base)
            put("Referer", "$base$PATH_SELF_INDEX")
        }
        return try {
            val resp = transport.execute(
                HttpRequest(
                    method = "POST",
                    url = url,
                    headers = headers,
                    body = jsonBody,
                    contentType = "application/json;charset=UTF-8",
                    timeoutMs = 10_000,
                    followRedirects = false,
                )
            )
            cookieJar.storeFromResponse(url, resp)
            resp
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchCaptchaImageBytes(): ByteArray? {
        val url = "${baseUrl.trimEnd('/')}$PATH_CAPTCHA_IMG"
        return try {
            val resp = transport.execute(
                HttpRequest(
                    method = "GET",
                    url = url,
                    headers = baseHeaders(url, accept = "image/*,*/*"),
                    timeoutMs = 8_000,
                )
            )
            cookieJar.storeFromResponse(url, resp)
            resp.bodyBytes.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    private data class RedirectOutcome(val finalUrl: String, val response: HttpResponse)

    private fun followRedirectsGet(startUrl: String, maxHops: Int = 8): RedirectOutcome? {
        var current = startUrl
        repeat(maxHops) {
            if (!PortalAllowList.isAllowedUrl(current)) return null
            val resp = try {
                transport.execute(
                    HttpRequest(
                        method = "GET",
                        url = current,
                        headers = baseHeaders(current, accept = "text/html,application/xhtml+xml,application/json,*/*"),
                        timeoutMs = 10_000,
                        followRedirects = false,
                    )
                )
            } catch (_: Exception) {
                return null
            }
            cookieJar.storeFromResponse(current, resp)
            val loc = resp.firstHeader("Location")
            if (resp.statusCode in listOf(301, 302, 303, 307, 308) && !loc.isNullOrBlank()) {
                val next = resolveUrl(current, loc)
                if (next == current) return RedirectOutcome(current, resp)
                current = next
            } else {
                return RedirectOutcome(current, resp)
            }
        }
        return null
    }

    private fun resolveUrl(currentUrl: String, location: String): String {
        return try {
            URI(currentUrl).resolve(location).toString()
        } catch (_: Exception) {
            location
        }
    }

    private fun baseHeaders(url: String, accept: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map["User-Agent"] = UA
        map["Accept"] = accept
        cookieJar.buildCookieHeader(url)?.let { map["Cookie"] = it }
        return map
    }

    private fun encodeForm(pairs: List<Pair<String, String>>): String =
        pairs.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, StandardCharsets.UTF_8.name())}=${URLEncoder.encode(v, StandardCharsets.UTF_8.name())}"
        }
}
