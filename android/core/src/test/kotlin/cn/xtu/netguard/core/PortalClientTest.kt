package cn.xtu.netguard.core

import cn.xtu.netguard.core.model.LoginOutcome
import cn.xtu.netguard.core.model.ProbeStatus
import cn.xtu.netguard.core.protocol.HttpRequest
import cn.xtu.netguard.core.protocol.HttpResponse
import cn.xtu.netguard.core.protocol.HttpTransport
import cn.xtu.netguard.core.protocol.PortalClient
import cn.xtu.netguard.core.protocol.PortalCookieJar
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class PortalClientTest {
    private class MockTransport(
        private val handler: (HttpRequest) -> HttpResponse,
    ) : HttpTransport {
        val recorded = mutableListOf<HttpRequest>()
        override fun execute(request: HttpRequest): HttpResponse {
            recorded += request
            return handler(request)
        }
    }

    private fun readFixture(name: String): String {
        var dir = File(System.getProperty("user.dir"))
        repeat(5) {
            val f = File(dir, "fixtures/$name")
            if (f.exists()) return f.readText(Charsets.UTF_8)
            dir = dir.parentFile ?: return@repeat
        }
        error("Fixture not found: $name")
    }

    @Test
    fun `probe detects XTU 302 redirect and extracts queryString without location permission`() {
        val raw = readFixture("portal_probe_redirect.txt")
        val loc = raw.lines().first { it.startsWith("Location:") }.substringAfter("Location:").trim()

        val transport = MockTransport {
            HttpResponse(statusCode = 302, headers = mapOf("Location" to listOf(loc)))
        }
        val client = PortalClient(transport)
        val probe = client.probe()

        assertEquals(ProbeStatus.XTU_PORTAL_REQUIRED, probe.status)
        assertTrue(probe.queryString!!.contains("wlanuserip=10.10.0.101"))
    }

    @Test
    fun `probe detects XTU HTML inline redirect`() {
        val html = readFixture("portal_probe_html.txt")
        val transport = MockTransport {
            HttpResponse(statusCode = 200, body = html)
        }
        val probe = PortalClient(transport).probe()
        assertEquals(ProbeStatus.XTU_PORTAL_REQUIRED, probe.status)
        assertTrue(probe.queryString!!.contains("mac=aabbcc001122"))
    }

    @Test
    fun `probe ignores non-XTU captive portal redirects`() {
        val transport = MockTransport {
            HttpResponse(statusCode = 302, headers = mapOf("Location" to listOf("http://hotel-wifi.example.com/login")))
        }
        val probe = PortalClient(transport).probe()
        assertEquals(ProbeStatus.OTHER_PORTAL, probe.status)
    }

    @Test
    fun `login promotes JSESSIONID from eportal to root path and succeeds`() {
        val successJson = readFixture("portal_login_success.json")
        val jar = PortalCookieJar()
        val transport = MockTransport { req ->
            when {
                req.url.contains("/eportal/index.jsp") -> HttpResponse(
                    statusCode = 302,
                    headers = mapOf(
                        "Location" to listOf("https://zz.xtu.edu.cn/eportal/success?sessionId=sid-abc-123"),
                        "Set-Cookie" to listOf("JSESSIONID=cookie-xyz; Path=/eportal; HttpOnly"),
                    ),
                )
                req.url.contains("/api/aggregation/portal/portalAuthen/login") -> {
                    // Crucial check: promoted JSESSIONID MUST be sent to /api/aggregation/*
                    assertTrue(req.headers["Cookie"].orEmpty().contains("JSESSIONID=cookie-xyz"))
                    HttpResponse(statusCode = 200, body = successJson)
                }
                else -> error("Unexpected URL: ${req.url}")
            }
        }
        val client = PortalClient(transport, jar)
        val res = client.login(
            userId = "202300010002",
            password = "secret",
            queryString = "wlanuserip=10.10.0.101&mac=aabbcc001122",
        )
        assertEquals(LoginOutcome.SUCCESS, res.outcome)
        assertEquals("sid-abc-123", res.sessionId)
        assertNotNull(res.userIndex)
        assertFalse(res.isHardFuse)
    }

    @Test
    fun `wrong password and arrears trigger immediate hard fuse without fallback retry`() {
        for ((fixture, expected) in listOf(
            "portal_login_wrong_pwd.json" to LoginOutcome.CREDENTIAL_REJECTED,
            "portal_login_arrears.json" to LoginOutcome.ACCOUNT_RESTRICTED,
        )) {
            val body = readFixture(fixture)
            val transport = MockTransport { req ->
                if (req.url.contains("/eportal/index.jsp")) {
                    HttpResponse(302, mapOf("Location" to listOf("https://zz.xtu.edu.cn/eportal?sessionId=s1")))
                } else {
                    HttpResponse(200, body = body)
                }
            }
            val res = PortalClient(transport).login("20230001", "bad", "wlanuserip=10.10.0.1")
            assertEquals(expected, res.outcome)
            assertTrue(res.isHardFuse)
            // Must stop immediately: index.jsp + portalAuthen/login = 2 requests only (NO flowIdentityVerify!)
            assertEquals(2, transport.recorded.size)
        }
    }

    @Test
    fun `max devices exceeded returns MAX_DEVICES_EXCEEDED without fallback retry`() {
        val body = readFixture("portal_login_max_devices.json")
        val transport = MockTransport { req ->
            if (req.url.contains("/eportal/index.jsp")) {
                HttpResponse(302, mapOf("Location" to listOf("https://zz.xtu.edu.cn/eportal?sessionId=s2")))
            } else {
                HttpResponse(200, body = body)
            }
        }
        val res = PortalClient(transport).login("20230001", "pwd", "wlanuserip=10.10.0.1")
        assertEquals(LoginOutcome.MAX_DEVICES_EXCEEDED, res.outcome)
        assertFalse(res.isHardFuse)
        assertEquals(2, transport.recorded.size)
    }

    @Test
    fun `heartbeat parses ok interval and expired session`() {
        val okJson = readFixture("portal_heartbeat_ok.json")
        val expJson = readFixture("portal_heartbeat_expired.json")

        val okRes = PortalClient(MockTransport { HttpResponse(200, body = okJson) }).sendHeartbeat("s1")
        assertTrue(okRes.ok)
        assertEquals(300, okRes.serverIntervalSec)
        assertFalse(okRes.sessionExpired)

        val expRes = PortalClient(MockTransport { HttpResponse(401, body = expJson) }).sendHeartbeat("s1")
        assertFalse(expRes.ok)
        assertTrue(expRes.sessionExpired)
    }

    @Test
    fun `code 200 with null userIndex and result fail is NEVER misclassified as success`() {
        val trickyBody = """{"code":200,"message":"ok","data":{"result":"fail","userIndex":null,"message":"已达到同时在线用户数量上限"}}"""
        val transport = MockTransport { req ->
            if (req.url.contains("/eportal/index.jsp")) {
                HttpResponse(302, mapOf("Location" to listOf("https://zz.xtu.edu.cn/eportal?sessionId=s3")))
            } else {
                HttpResponse(200, body = trickyBody)
            }
        }
        val res = PortalClient(transport).login("20230001", "pwd", "wlanuserip=10.10.0.1")
        assertEquals(LoginOutcome.MAX_DEVICES_EXCEEDED, res.outcome)
    }

    @Test
    fun `probe distinguishes mobile hotspot and home Wi-Fi from XTU campus network`() {
        val onlineTransport = MockTransport { req ->
            when {
                req.url.contains("connecttest.txt") -> HttpResponse(200, body = PortalClient.EXPECT_MSFT_BODY)
                req.url.contains("sso/server/name") -> HttpResponse(200, body = """{"code":200,"data":"https://zz.xtu.edu.cn/cas-sso"}""")
                else -> HttpResponse(404)
            }
        }
        val client = PortalClient(onlineTransport)

        // Phone hotspot (metered) -> EXTERNAL_WIFI_ONLINE, NEVER XTU_ONLINE!
        val hotspot = client.probe(wifiIpv4 = "192.168.43.12", isMetered = true)
        assertEquals(ProbeStatus.EXTERNAL_WIFI_ONLINE, hotspot.status)

        // Home Wi-Fi / Android hotspot (192.168.x.x even if unmetered) -> EXTERNAL_WIFI_ONLINE
        val home = client.probe(wifiIpv4 = "192.168.1.105", isMetered = false)
        assertEquals(ProbeStatus.EXTERNAL_WIFI_ONLINE, home.status)

        // Real XTU campus Wi-Fi (172.25.224.47 unmetered + portal reachable) -> XTU_ONLINE
        val campus = client.probe(wifiIpv4 = "172.25.224.47", isMetered = false)
        assertEquals(ProbeStatus.XTU_ONLINE, campus.status)
    }

    @Test
    fun `login extracts real decrypted userMac from index jsp Location even when queryString mac is encrypted`() {
        val successJson = readFixture("portal_login_success.json")
        var sentLoginBody = ""
        val transport = MockTransport { req ->
            when {
                req.url.contains("/eportal/index.jsp") -> HttpResponse(
                    statusCode = 302,
                    headers = mapOf(
                        "Location" to listOf("https://zz.xtu.edu.cn/portal/portal-main?sessionId=sid-999&userIp=172.25.227.85&userMac=4aa1f11bb20c&nasIp=192.168.251.235&customPageId=cp123"),
                        "Set-Cookie" to listOf("JSESSIONID=j-999; Path=/eportal; HttpOnly"),
                    ),
                )
                req.url.contains("/api/aggregation/portal/portalAuthen/login") -> {
                    sentLoginBody = req.body.orEmpty()
                    HttpResponse(200, body = successJson)
                }
                else -> error("Unexpected ${req.url}")
            }
        }
        val res = PortalClient(transport).login(
            userId = "202300010002",
            password = "secret",
            queryString = "wlanuserip=6bd9e97e7885a4e1b71725dd2871b390&mac=83492bf34fc75b553f34441f1b4b6619",
        )
        assertEquals(LoginOutcome.SUCCESS, res.outcome)
        assertTrue(sentLoginBody.contains("\"macAddr\":\"4aa1f11bb20c\""))
    }
}
