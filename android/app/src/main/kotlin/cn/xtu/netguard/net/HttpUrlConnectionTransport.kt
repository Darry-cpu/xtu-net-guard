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
 * Zero-dependency HttpTransport backed by Android's Network.openConnection(url, Proxy.NO_PROXY)
 * (or system default route when [wifiNetwork] is null, used as fallback when a non-bypassable VPN
 * rejects direct wlan0 socket binding with EPERM).
 */
class HttpUrlConnectionTransport(
    private val wifiNetwork: Network?,
) : HttpTransport {

    companion object {
        private const val MAX_BODY_BYTES = 2 * 1024 * 1024 // 2 MB cap against rogue captive-portal responses
    }

    override fun execute(request: HttpRequest): HttpResponse {
        val url = URL(request.url)

        val conn = (if (wifiNetwork != null) {
            wifiNetwork.openConnection(url, Proxy.NO_PROXY)
        } else {
            url.openConnection()
        }) as HttpURLConnection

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
            val rawBytes = stream?.use { readCappedBytes(it, MAX_BODY_BYTES) } ?: ByteArray(0)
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

    private fun readCappedBytes(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var remaining = maxBytes
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size, remaining))
            if (n <= 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
        return out.toByteArray()
    }
}

/**
 * Tries the physical Wi-Fi transport first; if blocked by a non-bypassable VPN (`bypassable=false` -> EPERM),
 * transparently falls back to the active default network so Self-Service and status checks keep working.
 */
class FallbackHttpTransport(
    private val primary: HttpTransport,
    private val fallback: HttpTransport,
) : HttpTransport {
    override fun execute(request: HttpRequest): HttpResponse {
        return try {
            primary.execute(request)
        } catch (_: Exception) {
            fallback.execute(request)
        }
    }
}
