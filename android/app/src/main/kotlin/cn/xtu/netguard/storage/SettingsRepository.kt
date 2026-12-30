package cn.xtu.netguard.storage

import android.content.Context
import cn.xtu.netguard.core.model.HandoverMode
import cn.xtu.netguard.core.model.HandoverState
import cn.xtu.netguard.core.model.PreemptibleRule
import cn.xtu.netguard.core.util.Desensitizer
import cn.xtu.netguard.core.util.MacNormalizer
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsRepository(context: Context) {
    private val prefs = context.getSharedPreferences("xtu_net_guard_prefs", Context.MODE_PRIVATE)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    var handoverMode: HandoverMode
        get() = runCatching {
            HandoverMode.valueOf(prefs.getString(KEY_MODE, HandoverMode.STRICT.name)!!)
        }.getOrDefault(HandoverMode.STRICT)
        set(value) = prefs.edit().putString(KEY_MODE, value.name).apply()

    var serviceOverride: String
        get() = prefs.getString(KEY_SERVICE_OVERRIDE, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SERVICE_OVERRIDE, value.trim()).apply()

    var screenOnHeartbeatEnabled: Boolean
        get() = prefs.getBoolean(KEY_HEARTBEAT_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_HEARTBEAT_ENABLED, value).apply()

    var hapticFeedbackEnabled: Boolean
        get() = prefs.getBoolean(KEY_HAPTIC_FEEDBACK, true)
        set(value) = prefs.edit().putBoolean(KEY_HAPTIC_FEEDBACK, value).apply()

    var protectLongestOnlineEnabled: Boolean
        get() = prefs.getBoolean(KEY_PROTECT_LONGEST, true)
        set(value) = prefs.edit().putBoolean(KEY_PROTECT_LONGEST, value).apply()

    var autoCloseWifiAfterSelfKick: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CLOSE_WIFI_SELF_KICK, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CLOSE_WIFI_SELF_KICK, value).apply()

    var autoDisableMobileMab: Boolean
        get() = prefs.getBoolean(KEY_AUTO_DISABLE_MOBILE_MAB, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_DISABLE_MOBILE_MAB, value).apply()

    var onboardingCompleted: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_COMPLETED, false)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDING_COMPLETED, value).apply()

    var lastUpdateCheckMs: Long
        get() = prefs.getLong(KEY_LAST_UPDATE_CHECK_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_UPDATE_CHECK_MS, value).apply()

    var ignoredUpdateTag: String
        get() = prefs.getString(KEY_IGNORED_UPDATE_TAG, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_IGNORED_UPDATE_TAG, value.trim()).apply()

    var manualOfflineLock: Boolean
        get() = prefs.getBoolean(KEY_MANUAL_OFFLINE_LOCK, false)
        set(value) = prefs.edit().putBoolean(KEY_MANUAL_OFFLINE_LOCK, value).apply()

    var persistentNotificationEnabled: Boolean
        get() = prefs.getBoolean(KEY_PERSISTENT_NOTIF, false)
        set(value) = prefs.edit().putBoolean(KEY_PERSISTENT_NOTIF, value).apply()

    var fluidCloudEnabled: Boolean
        get() = prefs.getBoolean(KEY_FLUID_CLOUD_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_FLUID_CLOUD_ENABLED, value).apply()

    var lastSessionId: String
        get() = prefs.getString(KEY_LAST_SESSION_ID, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_LAST_SESSION_ID, value).apply()

    var lastStatusTitle: String
        get() = prefs.getString(KEY_LAST_STATUS_TITLE, "待检测").orEmpty()
        set(value) = prefs.edit().putString(KEY_LAST_STATUS_TITLE, value).apply()

    var lastStatusDetail: String
        get() = prefs.getString(KEY_LAST_STATUS_DETAIL, "连上湘大 Wi-Fi 后可一键连网").orEmpty()
        set(value) = prefs.edit().putString(KEY_LAST_STATUS_DETAIL, value).apply()

    fun getProtectedMacs(): Set<String> {
        val raw = prefs.getStringSet(KEY_PROTECTED_MACS, emptySet()).orEmpty()
        return raw.mapNotNull { MacNormalizer.normalize(it).ifEmpty { null } }.toSet()
    }

    fun addProtectedMac(rawMac: String): Boolean {
        val norm = MacNormalizer.normalize(rawMac)
        if (norm.isEmpty()) return false
        val next = getProtectedMacs().toMutableSet()
        next.add(norm)
        prefs.edit().putStringSet(KEY_PROTECTED_MACS, next).apply()
        return true
    }

    fun removeProtectedMac(rawMac: String) {
        val norm = MacNormalizer.normalize(rawMac)
        val next = getProtectedMacs().toMutableSet()
        next.remove(norm)
        prefs.edit().putStringSet(KEY_PROTECTED_MACS, next).apply()
    }

    fun clearProtectedMacs() {
        prefs.edit().putStringSet(KEY_PROTECTED_MACS, emptySet()).apply()
    }

    fun getProtectedSessionKeys(): Set<String> =
        prefs.getStringSet(KEY_PROTECTED_UUIDS, emptySet()).orEmpty().filter { it.isNotBlank() }.toSet()

    fun addProtectedSessionKey(uuid: String) {
        if (uuid.isBlank()) return
        val next = getProtectedSessionKeys().toMutableList()
        next.remove(uuid.trim())
        next.add(uuid.trim())
        // Cap stale historical session UUIDs so count never inflates across reconnects
        val capped = if (next.size > 4) next.takeLast(4).toSet() else next.toSet()
        prefs.edit().putStringSet(KEY_PROTECTED_UUIDS, capped).apply()
    }

    fun pruneProtectedSessionKeys(liveUuids: Set<String>) {
        val current = getProtectedSessionKeys()
        val kept = current.filter { it in liveUuids }.toSet()
        if (kept.size != current.size) {
            prefs.edit().putStringSet(KEY_PROTECTED_UUIDS, kept).apply()
        }
    }

    fun pruneProtectedIps(liveAllowedIps: Set<String>) {
        val current = getProtectedIps()
        val kept = current.filter { it in liveAllowedIps }.toSet()
        if (kept.size != current.size) {
            prefs.edit().putStringSet(KEY_PROTECTED_IPS, kept).apply()
        }
    }

    fun removeProtectedSessionKey(uuid: String) {
        val next = getProtectedSessionKeys().toMutableSet()
        next.remove(uuid.trim())
        prefs.edit().putStringSet(KEY_PROTECTED_UUIDS, next).apply()
    }

    fun getProtectedIps(): Set<String> =
        prefs.getStringSet(KEY_PROTECTED_IPS, emptySet()).orEmpty().filter { it.isNotBlank() }.toSet()

    fun addProtectedIp(ip: String) {
        if (ip.isBlank()) return
        val next = getProtectedIps().toMutableSet()
        next.add(ip.trim())
        prefs.edit().putStringSet(KEY_PROTECTED_IPS, next).apply()
    }

    fun removeProtectedIp(ip: String) {
        val next = getProtectedIps().toMutableSet()
        next.remove(ip.trim())
        prefs.edit().putStringSet(KEY_PROTECTED_IPS, next).apply()
    }

    fun getPreemptibleRules(): List<PreemptibleRule> {
        val raw = prefs.getString(KEY_PREEMPTIBLE_RULES, "[]") ?: "[]"
        val out = mutableListOf<PreemptibleRule>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val mac = MacNormalizer.normalize(o.optString("mac", ""))
                if (mac.isNotEmpty()) {
                    out += PreemptibleRule(
                        mac = mac,
                        priority = o.optInt("priority", 50),
                        alias = o.optString("alias", ""),
                    )
                }
            }
        }
        return out
    }

    fun addPreemptibleRule(rawMac: String, priority: Int, alias: String = ""): Boolean {
        val norm = MacNormalizer.normalize(rawMac)
        if (norm.isEmpty()) return false
        val list = getPreemptibleRules().filterNot { it.mac == norm }.toMutableList()
        list += PreemptibleRule(norm, priority.coerceIn(1, 100), alias.trim())
        savePreemptibleRules(list)
        return true
    }

    fun clearPreemptibleRules() {
        savePreemptibleRules(emptyList())
    }

    private fun savePreemptibleRules(rules: List<PreemptibleRule>) {
        val arr = JSONArray()
        for (r in rules) {
            arr.put(
                JSONObject().apply {
                    put("mac", r.mac)
                    put("priority", r.priority)
                    put("alias", r.alias)
                }
            )
        }
        prefs.edit().putString(KEY_PREEMPTIBLE_RULES, arr.toString()).apply()
    }

    fun getHandoverState(): HandoverState {
        val lastKick = prefs.getLong(KEY_LAST_KICK_SEC, -1L).takeIf { it > 0L }
        val conflict = prefs.getInt(KEY_CONFLICT_COUNT, 0)
        val cooldown = prefs.getLong(KEY_COOLDOWN_UNTIL_SEC, -1L).takeIf { it > 0L }
        return HandoverState(lastKick, conflict, cooldown)
    }

    fun saveHandoverState(state: HandoverState) {
        prefs.edit()
            .putLong(KEY_LAST_KICK_SEC, state.lastSelfKickEpochSec ?: -1L)
            .putInt(KEY_CONFLICT_COUNT, state.recentKickConflictCount)
            .putLong(KEY_COOLDOWN_UNTIL_SEC, state.cooldownUntilEpochSec ?: -1L)
            .apply()
    }

    @Synchronized
    fun appendMaskedLog(message: String, secretUserId: String? = null, secretPassword: String? = null) {
        val masked = Desensitizer.maskText(message, secretUserId, secretPassword)
        val entry = "[${timeFmt.format(Date())}] $masked"
        val current = getLogs().toMutableList()
        current.add(entry)
        val trimmed = if (current.size > MAX_LOG_LINES) current.takeLast(MAX_LOG_LINES) else current
        prefs.edit().putString(KEY_LOGS, trimmed.joinToString("\n")).apply()
    }

    fun getLogs(): List<String> {
        val raw = prefs.getString(KEY_LOGS, "").orEmpty()
        return if (raw.isBlank()) emptyList() else raw.lines()
    }

    fun buildDiagnosticBundle(secretUserId: String?): String {
        val sb = StringBuilder()
        sb.appendLine("=== XTU Net Guard Diagnostic Bundle (Desensitized) ===")
        sb.appendLine("User: ${Desensitizer.maskStudentId(secretUserId)}")
        sb.appendLine("HandoverMode: $handoverMode")
        sb.appendLine("ProtectedCount: ${getProtectedMacs().size}, PreemptibleCount: ${getPreemptibleRules().size}")
        sb.appendLine("ScreenOnHeartbeat: $screenOnHeartbeatEnabled")
        sb.appendLine("CooldownUntilEpochSec: ${getHandoverState().cooldownUntilEpochSec ?: "none"}")
        sb.appendLine("LastStatus: $lastStatusTitle | $lastStatusDetail")
        sb.appendLine("--- Recent Logs ---")
        getLogs().forEach { sb.appendLine(it) }
        return Desensitizer.maskText(sb.toString(), secretUserId = secretUserId)
    }

    companion object {
        private const val MAX_LOG_LINES = 80
        private const val KEY_MODE = "handover_mode"
        private const val KEY_SERVICE_OVERRIDE = "service_override"
        private const val KEY_HEARTBEAT_ENABLED = "heartbeat_enabled"
        private const val KEY_HAPTIC_FEEDBACK = "haptic_feedback_enabled"
        private const val KEY_PROTECT_LONGEST = "protect_longest_online"
        private const val KEY_AUTO_CLOSE_WIFI_SELF_KICK = "auto_close_wifi_self_kick"
        private const val KEY_AUTO_DISABLE_MOBILE_MAB = "auto_disable_mobile_mab"
        private const val KEY_ONBOARDING_COMPLETED = "onboarding_completed"
        private const val KEY_LAST_UPDATE_CHECK_MS = "last_update_check_ms"
        private const val KEY_IGNORED_UPDATE_TAG = "ignored_update_tag"
        private const val KEY_MANUAL_OFFLINE_LOCK = "manual_offline_lock"
        private const val KEY_PERSISTENT_NOTIF = "persistent_notif"
        private const val KEY_FLUID_CLOUD_ENABLED = "fluid_cloud_enabled"
        private const val KEY_LAST_SESSION_ID = "last_session_id"
        private const val KEY_LAST_STATUS_TITLE = "last_status_title"
        private const val KEY_LAST_STATUS_DETAIL = "last_status_detail"
        private const val KEY_PROTECTED_MACS = "protected_macs"
        private const val KEY_PROTECTED_UUIDS = "protected_uuids"
        private const val KEY_PROTECTED_IPS = "protected_ips"
        private const val KEY_PREEMPTIBLE_RULES = "preemptible_rules"
        private const val KEY_LAST_KICK_SEC = "last_kick_sec"
        private const val KEY_CONFLICT_COUNT = "conflict_count"
        private const val KEY_COOLDOWN_UNTIL_SEC = "cooldown_until_sec"
        private const val KEY_LOGS = "masked_logs"
    }
}
