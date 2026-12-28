package cn.xtu.netguard.core.util

object MacNormalizer {
    private val NON_HEX = Regex("[^0-9a-fA-F]")

    /**
     * Normalize any MAC string (aa:bb:cc:dd:ee:ff, AA-BB-..., aabbccddeeff)
     * to 12-character lowercase hexadecimal. Returns empty string if blank/invalid.
     */
    fun normalize(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val cleaned = NON_HEX.replace(raw, "").lowercase()
        return if (cleaned.length == 12) cleaned else ""
    }

    /** Format 12-char hex MAC into human-readable colon format AA:BB:CC:DD:EE:FF. */
    fun formatColon(raw: String?): String {
        val norm = normalize(raw)
        if (norm.length != 12) return raw.orEmpty()
        return norm.chunked(2).joinToString(":").uppercase()
    }
}
