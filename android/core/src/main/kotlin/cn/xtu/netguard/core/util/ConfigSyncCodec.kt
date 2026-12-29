package cn.xtu.netguard.core.util

import cn.xtu.netguard.core.model.HandoverMode
import cn.xtu.netguard.core.model.PreemptibleRule
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Base64

data class SyncPayload(
    val mode: HandoverMode,
    val protectedMacs: Set<String>,
    val preemptibleRules: List<PreemptibleRule>,
)

/**
 * Zero-server, privacy-safe multi-device configuration sync codec.
 * Encodes ONLY handover mode and protected/preemptible MAC lists (NEVER credentials/passwords!).
 * Format: `XTUNG1:<base64url-json>`
 */
object ConfigSyncCodec {
    private const val PREFIX = "XTUNG1:"

    fun encode(payload: SyncPayload): String {
        val root = JSONObject().apply {
            put("v", 1)
            put("mode", payload.mode.name)
            put("protected", JSONArray(payload.protectedMacs.mapNotNull { MacNormalizer.normalize(it).ifEmpty { null } }.sorted()))
            val rulesArr = JSONArray()
            for (r in payload.preemptibleRules) {
                val m = MacNormalizer.normalize(r.mac)
                if (m.isNotEmpty()) {
                    rulesArr.put(
                        JSONObject().apply {
                            put("m", m)
                            put("p", r.priority.coerceIn(1, 100))
                            if (r.alias.isNotBlank()) put("a", r.alias.take(24))
                        }
                    )
                }
            }
            put("preempt", rulesArr)
        }
        val b64 = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(root.toString().toByteArray(StandardCharsets.UTF_8))
        return PREFIX + b64
    }

    fun decode(raw: String?): SyncPayload? {
        val text = raw?.trim().orEmpty()
        val idx = text.indexOf(PREFIX)
        if (idx < 0) return null
        val token = text.substring(idx + PREFIX.length).takeWhile { !it.isWhitespace() }
        if (token.isBlank()) return null

        return try {
            val jsonBytes = Base64.getUrlDecoder().decode(token)
            val root = JSONObject(String(jsonBytes, StandardCharsets.UTF_8))
            val mode = runCatching { HandoverMode.valueOf(root.optString("mode", HandoverMode.STRICT.name)) }
                .getOrDefault(HandoverMode.STRICT)

            val protected = linkedSetOf<String>()
            val pArr = root.optJSONArray("protected")
            if (pArr != null) {
                for (i in 0 until pArr.length()) {
                    val m = MacNormalizer.normalize(pArr.optString(i, ""))
                    if (m.isNotEmpty()) protected += m
                }
            }

            val rules = mutableListOf<PreemptibleRule>()
            val rArr = root.optJSONArray("preempt")
            if (rArr != null) {
                for (i in 0 until rArr.length()) {
                    val o = rArr.optJSONObject(i) ?: continue
                    val m = MacNormalizer.normalize(o.optString("m", ""))
                    if (m.isNotEmpty()) {
                        val rawAlias = if (o.isNull("a")) "" else o.optString("a", "").let { if (it.equals("null", true)) "" else it }
                        rules += PreemptibleRule(
                            mac = m,
                            priority = o.optInt("p", 50).coerceIn(1, 100),
                            alias = rawAlias,
                        )
                    }
                }
            }
            SyncPayload(mode = mode, protectedMacs = protected, preemptibleRules = rules)
        } catch (_: Exception) {
            null
        }
    }
}
