package cn.xtu.netguard.net

import android.net.Network
import cn.xtu.netguard.core.protocol.HttpRequest
import cn.xtu.netguard.core.protocol.HttpResponse
import cn.xtu.netguard.core.protocol.HttpTransport
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.nio.charset.StandardCharsets
import javax.net.ssl.HttpsURLConnection

/**
 * Zero-dependency HttpTransport backed by Android's Network.openConnection(url, Proxy.NO_PROXY).
 * Fixes background-resume stale socket issues on ColorOS / HyperOS:
 * - Always sends `Connection: close` so HttpURLConnection NEVER reuses frozen/dead keep-alive sockets!
 * - Skips DNS lookup for IP literals (e.g. 123.123.123.123) so captive-portal probes work even when DNS is down.
 * - Binds sockets & DNS strictly to the active Wi-Fi Network, bypassing VPN/TUN and system HTTP proxy.
 */
class HttpUrlConnectionTransport(
    private val wifiNetwork: Network,
) : HttpTransport {

    companion object {
        private val IPV4_LITERAL = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    }

    override fun execute(request: HttpRequest): HttpResponse {
        val url = URL(request.url)
        val host = url.host.orEmpty()

        // Pre-resolve non-IP hosts strictly through the bound Wi-Fi Network so VPN DNS cannot hijack portal hosts.
        if (host.isNotBlank() && !IPV4_LITERAL.matches(host)) {
            wifiNetwork.getAllByName(host)
        }

        val conn = wifiNetwork.openConnection(url, Proxy.NO_PROXY) as HttpURLConnection
        try {
            conn.requestMethod = request.method
            conn.connectTimeout = request.timeoutMs
            conn.readTimeout = request.timeoutMs
            conn.instanceFollowRedirects = request.followRedirects
            conn.useCaches = false
            // Crucial: prevent reusing dead keep-alive sockets after OEM background freeze (ColorOS/HyperOS)!
            conn.setRequestProperty("Connection", "close")

            if (conn is HttpsURLConnection) {
                conn.instanceFollowRedirects = request.followRedirects
            }

            for ((k, v) in request.headers) {
                if (!k.equals("Connection", ignoreCase = true)) {
                    conn.setRequestProperty(k, v)
                }
            }
            if (!request.contentType.isNullOrBlank()) {
                conn.setRequestProperty("Content-Type", request.contentType)
            }

            if (request.body != null) {
                conn.doOutput = true
                val bytes = request.body!!.toByteArray(StandardCharsets.UTF_8)
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }

            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            val rawBytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            val contentType = conn.contentType.orEmpty()
            val responseBody = if (contentType.startsWith("image/", ignoreCase = true)) {
                ""
            } else {
                String(rawBytes, StandardCharsets.UTF_8)
            }

            val headersMap = LinkedHashMap<String, List<String>>()
            for ((k, values) in conn.headerFields) {
                if (k != null && values != null) {
                    headersMap[k] = values
                }
            }

            return HttpResponse(
                statusCode = code,
                headers = headersMap,
                body = responseBody,
                bodyBytes = rawBytes,
            )
        } finally {
            conn.disconnect()
        }
    }
}
