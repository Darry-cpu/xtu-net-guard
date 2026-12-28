package cn.xtu.netguard.core.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

data class HttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    val contentType: String? = null,
    val timeoutMs: Int = 8_000,
    val followRedirects: Boolean = false,
)

data class HttpResponse(
    val statusCode: Int,
    val headers: Map<String, List<String>> = emptyMap(),
    val body: String = "",
    val bodyBytes: ByteArray = ByteArray(0),
) {
    fun firstHeader(name: String): String? {
        val key = headers.keys.firstOrNull { it.equals(name, ignoreCase = true) } ?: return null
        return headers[key]?.firstOrNull()
    }

    fun allHeaders(name: String): List<String> {
        val key = headers.keys.firstOrNull { it.equals(name, ignoreCase = true) } ?: return emptyList()
        return headers[key].orEmpty()
    }
}

interface HttpTransport {
    fun execute(request: HttpRequest): HttpResponse
}

/**
 * RFC 6265 path-aware cookie store.
 * Crucial for Ruijie v5 + Spring Security OAuth2 / CAS-SSO:
 * - Preserves separate `SESSION` cookies for `/` and `/cas-sso/` and sends BOTH
 *   (longest path first) when posting to `/cas-sso/login`.
 * - Supports promoting `JSESSIONID` from `/eportal` to `/` for `/api/aggregation/`.
 * - Supports JSON serialization for encrypted persistence across app restarts.
 */
class PortalCookieJar {
    data class CookieEntry(val host: String, val path: String, val name: String, val value: String)
    private data class CookieKey(val host: String, val path: String, val name: String)

    private val cookies = LinkedHashMap<CookieKey, String>()

    fun storeFromResponse(url: String, response: HttpResponse) {
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return
        }
        val host = uri.host?.lowercase().orEmpty()
        if (host.isEmpty()) return

        for (raw in response.allHeaders("Set-Cookie")) {
            val parts = raw.split(";")
            val pair = parts.firstOrNull()?.trim() ?: continue
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) continue
            val name = pair.substring(0, eqIdx).trim()
            val value = pair.substring(eqIdx + 1).trim()
            var cookieHost = host
            var cookiePath = "/"
            var maxAgeZero = false
            for (attr in parts.drop(1)) {
                val trimmed = attr.trim()
                when {
                    trimmed.startsWith("path=", ignoreCase = true) -> {
                        cookiePath = trimmed.substring(5).trim().ifEmpty { "/" }
                    }
                    trimmed.startsWith("domain=", ignoreCase = true) -> {
                        cookieHost = trimmed.substring(7).trim().trimStart('.').lowercase().ifEmpty { host }
                    }
                    trimmed.equals("max-age=0", ignoreCase = true) -> {
                        maxAgeZero = true
                    }
                }
            }
            val key = CookieKey(cookieHost, cookiePath, name)
            if (maxAgeZero || value.isEmpty()) {
                cookies.remove(key)
            } else {
                cookies[key] = value
            }
        }
    }

    fun promoteJSessionIdToRoot(targetHost: String = "zz.xtu.edu.cn") {
        val hostLower = targetHost.lowercase()
        val match = cookies.entries.firstOrNull { (k, _) ->
            k.name == "JSESSIONID" && (hostLower == k.host || hostLower.endsWith(".${k.host}"))
        } ?: return
        cookies[CookieKey(hostLower, "/", "JSESSIONID")] = match.value
    }

    fun buildCookieHeader(url: String): String? {
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return null
        }
        val host = uri.host?.lowercase() ?: return null
        val path = uri.rawPath.orEmpty().ifEmpty { "/" }

        // RFC 6265: include ALL path-matching cookies (including same-name cookies on different paths),
        // ordered by most-specific (longest) path first.
        val matched = cookies.entries
            .filter { (key, _) ->
                val hostMatch = host == key.host || host.endsWith(".${key.host}")
                val pathMatch = pathMatches(path, key.path)
                hostMatch && pathMatch
            }
            .sortedByDescending { it.key.path.length }

        if (matched.isEmpty()) return null
        return matched.joinToString("; ") { "${it.key.name}=${it.value}" }
    }

    private fun pathMatches(requestPath: String, cookiePath: String): Boolean {
        if (cookiePath == "/") return true
        val normCookie = cookiePath.trimEnd('/')
        return requestPath == normCookie || requestPath.startsWith("$normCookie/")
    }

    fun getCookie(name: String): String? =
        cookies.entries.firstOrNull { it.key.name == name }?.value

    fun snapshotEntries(): List<CookieEntry> =
        cookies.entries.map { CookieEntry(it.key.host, it.key.path, it.key.name, it.value) }

    fun toJsonString(): String {
        val arr = JSONArray()
        for (e in snapshotEntries()) {
            arr.put(
                JSONObject().apply {
                    put("h", e.host)
                    put("p", e.path)
                    put("n", e.name)
                    put("v", e.value)
                }
            )
        }
        return arr.toString()
    }

    fun restoreFromJson(raw: String?) {
        if (raw.isNullOrBlank()) return
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val h = o.optString("h", "")
                val p = o.optString("p", "/")
                val n = o.optString("n", "")
                val v = o.optString("v", "")
                if (h.isNotBlank() && n.isNotBlank() && v.isNotBlank()) {
                    cookies[CookieKey(h, p, n)] = v
                }
            }
        } catch (_: Exception) {
        }
    }

    fun clear() = cookies.clear()
}
