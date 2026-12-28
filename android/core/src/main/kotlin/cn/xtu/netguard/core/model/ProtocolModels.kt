package cn.xtu.netguard.core.model

enum class ProbeStatus {
    /** Confirmed online on Xiangtan University campus network. */
    XTU_ONLINE,

    /** Online on a non-XTU Wi-Fi (e.g. mobile hotspot, home router, cafe Wi-Fi). */
    EXTERNAL_WIFI_ONLINE,

    /** Redirected to an allow-listed XTU portal host (`zz.xtu.edu.cn` / `172.16.0.32`). */
    XTU_PORTAL_REQUIRED,

    /** Redirected to a non-XTU captive portal (hotel/other campus) -> stay silent. */
    OTHER_PORTAL,

    /** Network unreachable or Wi-Fi disconnected. */
    OFFLINE,
}

data class ProbeResult(
    val status: ProbeStatus,
    val probeUrl: String? = null,
    val redirectUrl: String? = null,
    val queryString: String? = null,
    val httpStatus: Int? = null,
    val detail: String = "",
)

data class PortalSessionInfo(
    val sessionId: String,
    val userIp: String = "",
    val userMac: String = "",
    val nasIp: String = "",
    val customPageId: String = "",
    val portalMainUrl: String = "",
)

enum class LoginOutcome {
    SUCCESS,
    ALREADY_ONLINE,
    CREDENTIAL_REJECTED,
    ACCOUNT_RESTRICTED,
    MAX_DEVICES_EXCEEDED,
    CAPTCHA_REQUIRED,
    ISP_ERROR,
    NETWORK_ERROR,
    UNKNOWN_ERROR,
}

data class LoginResult(
    val outcome: LoginOutcome,
    val message: String = "",
    val sessionId: String? = null,
    val userIndex: String? = null,
    val rawCode: Int? = null,
) {
    /** Hard-fuse errors where automatic retries MUST stop immediately to prevent account lock. */
    val isHardFuse: Boolean
        get() = outcome == LoginOutcome.CREDENTIAL_REJECTED || outcome == LoginOutcome.ACCOUNT_RESTRICTED
}

data class HeartbeatResult(
    val ok: Boolean,
    val serverIntervalSec: Int? = null,
    val sessionExpired: Boolean = false,
    val message: String = "",
)

data class OnlineDevice(
    val mac: String,
    val ip: String = "",
    val loginTimeEpochSec: Long = 0L,
    val sessionKey: String = "",
    val deviceName: String = "",
    val terminalType: String = "",
    val terminalTypeInt: Int = 1,
    val defaultServiceUuid: String = "00_DEFAULT_IN_PACKAGE",
    val onlineDuration: String = "",
    val onlineDurationSec: Long = -1L,
    val isCurrentDevice: Boolean = false,
    val unifiedAuth: Boolean = false,
    val bindNoSense: Boolean = false,
    val noSenseUuid: String = "",
    val area: String = "",
) {
    val isServerTaggedProtected: Boolean
        get() = deviceName.startsWith(PROTECTED_NAME_PREFIX)

    val isServerTaggedMobile: Boolean
        get() = deviceName.startsWith(MOBILE_NAME_PREFIX)

    companion object {
        const val PROTECTED_NAME_PREFIX = "[保护]"
        const val MOBILE_NAME_PREFIX = "[移动]"
    }
}

data class CasCaptchaChallenge(
    val loginUrl: String,
    val croypto: String,
    val execution: String,
    val imageBytes: ByteArray?,
    val hintMessage: String = "请输入图形验证码",
)

data class TrafficFlowItem(
    val name: String = "",
    val totalDesc: String = "",
    val leftDesc: String = "",
    val usedPercent: Int? = null,
)

data class TrafficOverview(
    val packageName: String = "",
    val ruleDesc: String = "",
    val periodDesc: String = "",
    val usedDesc: String = "",
    val usedPercent: Int? = null,
    val balanceDesc: String = "",
    val flowItems: List<TrafficFlowItem> = emptyList(),
    val updatedAtEpochMs: Long = 0L,
)
