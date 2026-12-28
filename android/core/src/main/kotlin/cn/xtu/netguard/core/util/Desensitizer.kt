package cn.xtu.netguard.core.util

/**
 * Masks sensitive student IDs, raw passwords, private IPs, and MAC addresses
 * before writing logs or exporting diagnostic bundles.
 */
object Desensitizer {
    private val PRIVATE_IP_REGEX =
        Regex("""\b(10|172\.(?:1[6-9]|2\d|3[01])|192\.168)\.(\d{1,3})\.(\d{1,3})(?:\.(\d{1,3}))?\b""")
    private val COLON_MAC_REGEX =
        Regex("""\b([0-9a-fA-F]{2}[:-]){5}[0-9a-fA-F]{2}\b""")
    private val COMPACT_MAC_FIELD_REGEX =
        Regex("""(macAddr|nodeMac|mac)["']?\s*[:=]\s*["']?([0-9a-fA-F]{12})["']?""", RegexOption.IGNORE_CASE)
    private val STUDENT_ID_REGEX =
        Regex("""\b(\d{2})\d{6,9}(\d{2})\b""")

    fun maskStudentId(userId: String?): String {
        if (userId.isNullOrBlank()) return ""
        if (userId.length <= 4) return "*".repeat(userId.length)
        return userId.take(2) + "*".repeat(userId.length - 4) + userId.takeLast(2)
    }

    fun maskMac(rawMac: String?): String {
        val norm = MacNormalizer.normalize(rawMac)
        if (norm.length != 12) return "***"
        return "${norm.substring(0, 2)}:${norm.substring(2, 4)}:**:**:**:${norm.substring(10, 12)}".uppercase()
    }

    fun maskText(
        raw: String,
        secretUserId: String? = null,
        secretPassword: String? = null,
    ): String {
        if (raw.isEmpty()) return raw
        var out = raw
        if (!secretPassword.isNullOrEmpty()) {
            out = out.replace(secretPassword, "***PASSWORD***")
        }
        if (!secretUserId.isNullOrBlank()) {
            out = out.replace(secretUserId, maskStudentId(secretUserId))
        }
        out = PRIVATE_IP_REGEX.replace(out) { m ->
            val prefix = m.groupValues[1]
            val last = m.groupValues[4].ifEmpty { m.groupValues[3] }
            "$prefix.*.*.$last"
        }
        out = COLON_MAC_REGEX.replace(out) { m ->
            val s = m.value
            s.take(6) + "**:**:" + s.takeLast(2)
        }
        out = COMPACT_MAC_FIELD_REGEX.replace(out) { m ->
            val field = m.groupValues[1]
            val mac = m.groupValues[2]
            "$field=\"${mac.take(4)}******${mac.takeLast(2)}\""
        }
        out = STUDENT_ID_REGEX.replace(out) { m ->
            "${m.groupValues[1]}******${m.groupValues[2]}"
        }
        return out
    }
}
