package cn.xtu.netguard.core.protocol

import java.net.URI

/**
 * Zero-location-permission XTU campus network detection allow-list.
 * Only redirect URLs whose host matches this allow-list trigger authentication.
 */
object PortalAllowList {
    val ALLOWED_HOSTS: Set<String> = setOf(
        "zz.xtu.edu.cn",
        "172.16.0.32",
    )

    const val DEFAULT_PORTAL_BASE = "https://zz.xtu.edu.cn"
    const val SELF_SERVICE_URL = "https://zz.xtu.edu.cn/self/index"

    fun isAllowedUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return try {
            val host = URI(url).host?.lowercase() ?: return false
            host in ALLOWED_HOSTS
        } catch (_: Exception) {
            false
        }
    }

    fun extractPortalBase(redirectUrl: String?): String {
        if (redirectUrl.isNullOrBlank()) return DEFAULT_PORTAL_BASE
        return try {
            val uri = URI(redirectUrl)
            val host = uri.host?.lowercase() ?: return DEFAULT_PORTAL_BASE
            if (host !in ALLOWED_HOSTS) return DEFAULT_PORTAL_BASE
            val scheme = when {
                host == "zz.xtu.edu.cn" -> "https" // network_security_config enforces HTTPS for zz.xtu.edu.cn
                uri.scheme.equals("http", ignoreCase = true) -> "http"
                else -> "https"
            }
            val portPart = if (uri.port != -1 && uri.port != 80 && uri.port != 443) ":${uri.port}" else ""
            "$scheme://$host$portPart"
        } catch (_: Exception) {
            DEFAULT_PORTAL_BASE
        }
    }
}
