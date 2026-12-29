package cn.xtu.netguard.core

import cn.xtu.netguard.core.model.OnlineDevice
import cn.xtu.netguard.core.protocol.HttpRequest
import cn.xtu.netguard.core.protocol.HttpResponse
import cn.xtu.netguard.core.protocol.HttpTransport
import cn.xtu.netguard.core.protocol.PortalCookieJar
import cn.xtu.netguard.core.protocol.SelfServiceResult
import cn.xtu.netguard.core.protocol.XtuSelfServiceClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class XtuSelfServiceClientTest {
    @Test
    fun `cookie jar preserves separate SESSION cookies for root and cas-sso paths`() {
        val jar = PortalCookieJar()
        jar.storeFromResponse(
            "https://zz.xtu.edu.cn/self/index",
            HttpResponse(302, mapOf("Set-Cookie" to listOf("SESSION=root-sid; Path=/; HttpOnly"))),
        )
        jar.storeFromResponse(
            "https://zz.xtu.edu.cn/cas-sso/login",
            HttpResponse(200, mapOf("Set-Cookie" to listOf("SESSION=cas-sid; Path=/cas-sso/; HttpOnly"))),
        )

        val forCas = jar.buildCookieHeader("https://zz.xtu.edu.cn/cas-sso/login?service=abc")
        assertEquals("SESSION=cas-sid; SESSION=root-sid", forCas)

        val forSelf = jar.buildCookieHeader("https://zz.xtu.edu.cn/sam/api/userself/devices")
        assertEquals("SESSION=root-sid", forSelf)

        // Round-trip JSON persistence
        val restored = PortalCookieJar()
        restored.restoreFromJson(jar.toJsonString())
        assertEquals("SESSION=cas-sid; SESSION=root-sid", restored.buildCookieHeader("https://zz.xtu.edu.cn/cas-sso/login"))
    }

    @Test
    fun `parses Ruijie v5 onlineDevices and server-synced protected tag`() {
        val payload = """
            {
              "code": 200,
              "message": "OK",
              "data": {
                "onlineDevices": [
                  {
                    "deviceName": "[保护]宿舍主力电脑",
                    "deviceType": "PC",
                    "userMac": "E0-0A-F6-93-89-E9",
                    "userIpv4": "172.25.224.10",
                    "onlineDuration": "2小时15分",
                    "onlineUserUuid": "uuid-pc-1",
                    "currentDevice": false,
                    "unifiedAuthentication": true
                  },
                  {
                    "deviceName": "Xiaomi Pad",
                    "deviceType": "Android",
                    "userMac": "B2-56-00-C6-8D-32",
                    "userIpv4": "172.25.224.47",
                    "onlineDuration": "15分",
                    "onlineUserUuid": "uuid-pad-2",
                    "currentDevice": true,
                    "unifiedAuthentication": false
                  }
                ]
              }
            }
        """.trimIndent()

        val list = XtuSelfServiceClient.parseOnlineDevicesResponse(payload)!!
        assertEquals(2, list.size)
        assertEquals("e00af69389e9", list[0].mac)
        assertTrue(list[0].isServerTaggedProtected)
        assertEquals("uuid-pc-1", list[0].sessionKey)
        assertTrue(list[1].isCurrentDevice)
    }

    @Test
    fun `kickDevice posts exact Ruijie v5 kick-offline batch contract`() {
        var captured: HttpRequest? = null
        val transport = object : HttpTransport {
            override fun execute(request: HttpRequest): HttpResponse {
                captured = request
                return HttpResponse(200, body = """{"code":200,"message":"OK"}""")
            }
        }
        val client = XtuSelfServiceClient(transport)
        val res = client.kickDevice(
            OnlineDevice(
                mac = "b25600c68d32",
                ip = "172.25.224.47",
                sessionKey = "uuid-pad-2",
                isCurrentDevice = false,
                unifiedAuth = true,
            )
        )
        assertTrue(res is SelfServiceResult.Success)
        assertEquals("https://zz.xtu.edu.cn/sam/api/userself/devices/kick-offline/batch", captured?.url)
        assertEquals("self", captured?.headers?.get("clientType"))
        assertTrue(captured?.body.orEmpty().contains("uuid-pad-2"))
    }

    @Test
    fun `MAC-free handover kicks self-tagged mobile device and protects PC even with unknown random MAC`() {
        val engine = cn.xtu.netguard.core.handover.HandoverEngine()
        val pcWithRandomMac = OnlineDevice(
            mac = "112233445566",
            ip = "172.25.224.10",
            sessionKey = "uuid-pc-live",
            deviceName = "我的设备",
            onlineDuration = "3时10分0秒",
            onlineDurationSec = XtuSelfServiceClient.parseDurationSeconds("3时10分0秒"),
        )
        val padTaggedMobile = OnlineDevice(
            mac = "998877665544",
            ip = "172.25.224.47",
            sessionKey = "uuid-pad-live",
            deviceName = "[移动]Redmi Pad",
            onlineDuration = "0时15分0秒",
            onlineDurationSec = XtuSelfServiceClient.parseDurationSeconds("0时15分0秒"),
        )

        // In STRICT (安全确认) mode, even [移动] tagged mobile devices must NOT be silently auto-kicked —
        // user must be prompted to manually pick which device to disconnect!
        val dStrict = engine.decide(
            trigger = cn.xtu.netguard.core.model.HandoverTrigger.USER_MANUAL,
            mode = cn.xtu.netguard.core.model.HandoverMode.STRICT,
            nowEpochSec = 10000L,
            selfIp = "172.25.227.85",
            selfMac = "aabbccddeeff",
            protectedMacs = emptySet(),
            preemptibleRules = emptyList(),
            onlineDevices = listOf(pcWithRandomMac, padTaggedMobile),
            currentState = cn.xtu.netguard.core.model.HandoverState(),
            protectLongestOnlineFallback = true,
        )
        assertEquals(cn.xtu.netguard.core.model.HandoverAction.NOTIFY_MANUAL_SELECTION, dStrict.action)

        // In PERSONAL_SEAMLESS (智能无感) mode, [移动] mobile device IS auto-kicked and PC stays protected!
        val dSeamless = engine.decide(
            trigger = cn.xtu.netguard.core.model.HandoverTrigger.USER_MANUAL,
            mode = cn.xtu.netguard.core.model.HandoverMode.PERSONAL_SEAMLESS,
            nowEpochSec = 10000L,
            selfIp = "172.25.227.85",
            selfMac = "aabbccddeeff",
            protectedMacs = emptySet(),
            preemptibleRules = emptyList(),
            onlineDevices = listOf(pcWithRandomMac, padTaggedMobile),
            currentState = cn.xtu.netguard.core.model.HandoverState(),
            protectLongestOnlineFallback = true,
        )
        assertEquals(cn.xtu.netguard.core.model.HandoverAction.KICK_AND_RETRY, dSeamless.action)
        assertEquals("uuid-pad-live", dSeamless.targetDevice?.sessionKey)

        // Even when neither is tagged, protectLongestOnlineFallback protects the 3-hour dorm PC and kicks the 15-min phone!
        val untaggedPhone = padTaggedMobile.copy(deviceName = "我的设备")
        val d2 = engine.decide(
            trigger = cn.xtu.netguard.core.model.HandoverTrigger.USER_MANUAL,
            mode = cn.xtu.netguard.core.model.HandoverMode.PERSONAL_SEAMLESS,
            nowEpochSec = 10000L,
            selfIp = "172.25.227.85",
            selfMac = "aabbccddeeff",
            protectedMacs = emptySet(),
            preemptibleRules = emptyList(),
            onlineDevices = listOf(pcWithRandomMac, untaggedPhone),
            currentState = cn.xtu.netguard.core.model.HandoverState(),
            protectLongestOnlineFallback = true,
        )
        assertEquals("uuid-pad-live", d2.targetDevice?.sessionKey)

        // Live session UUID protection protects PC even when MAC changed completely!
        val d3 = engine.decide(
            trigger = cn.xtu.netguard.core.model.HandoverTrigger.USER_MANUAL,
            mode = cn.xtu.netguard.core.model.HandoverMode.PERSONAL_SEAMLESS,
            nowEpochSec = 10000L,
            selfIp = "172.25.227.85",
            selfMac = "aabbccddeeff",
            protectedMacs = emptySet(),
            preemptibleRules = emptyList(),
            onlineDevices = listOf(pcWithRandomMac),
            currentState = cn.xtu.netguard.core.model.HandoverState(),
            protectedSessionKeys = setOf("uuid-pc-live"),
        )
        assertEquals(cn.xtu.netguard.core.model.HandoverAction.NOTIFY_MANUAL_SELECTION, d3.action)
    }

    @Test
    fun `parses campus package overview balance and flow quota`() {
        val ovJson = """
            {
              "code": 200,
              "data": {
                "policyInfo": {"packageName": "学生包月套餐", "periodAndTimeOrFlowDetail": "每月 100GB"},
                "periodInfo": {"dateRangeDesc": "2026-12-01 ~ 2026-12-31"},
                "usedInfo": {"usedFreeDesc": "32.5 GB", "flowUsingPercentages": 33},
                "accountInfo": {"currentFee": "18.50 元"}
              }
            }
        """.trimIndent()
        val flJson = """
            {
              "code": 200,
              "data": {
                "availableFreeItems": [
                  {
                    "chargeItems": [
                      {"name": "校园网高速流量", "totalFreeValueDesc": "100 GB", "leftFreeValueDesc": "67.5 GB", "usingPercentages": 32.5}
                    ]
                  }
                ]
              }
            }
        """.trimIndent()

        val parsed = XtuSelfServiceClient.parseTrafficOverview(ovJson, flJson)!!
        assertEquals("学生包月套餐", parsed.packageName)
        assertEquals("32.5 GB", parsed.usedDesc)
        assertEquals("18.50 元", parsed.balanceDesc)
        assertEquals(33, parsed.usedPercent)
        assertEquals(1, parsed.flowItems.size)
        assertEquals("67.5 GB", parsed.flowItems[0].leftDesc)
    }

    @Test
    fun `parses bindNoSense and noSenseUuid and unbinds MAB via Ruijie batch endpoint`() {
        val payload = """
            {
              "code": 200,
              "message": "OK",
              "data": {
                "onlineDevices": [
                  {
                    "deviceName": "[移动]OPPO Phone",
                    "deviceType": "Android",
                    "userMac": "AA-BB-CC-DD-EE-FF",
                    "userIpv4": "172.25.227.85",
                    "onlineDuration": "5分12秒",
                    "onlineUserUuid": "uuid-phone-1",
                    "currentDevice": true,
                    "unifiedAuthentication": false,
                    "bindNoSense": true,
                    "noSenseUuid": "ns-uuid-9988"
                  }
                ]
              }
            }
        """.trimIndent()

        val list = XtuSelfServiceClient.parseOnlineDevicesResponse(payload)!!
        assertEquals(1, list.size)
        assertTrue(list[0].bindNoSense)
        assertEquals("ns-uuid-9988", list[0].noSenseUuid)

        var captured: HttpRequest? = null
        val transport = object : HttpTransport {
            override fun execute(request: HttpRequest): HttpResponse {
                captured = request
                return HttpResponse(200, body = """{"code":200,"message":"OK"}""")
            }
        }
        val client = XtuSelfServiceClient(transport)
        val res = client.unbindNoSense(list[0].noSenseUuid)
        assertTrue(res is SelfServiceResult.Success)
        assertEquals("https://zz.xtu.edu.cn/sam/api/userself/nosense/unbind/batch", captured?.url)
        assertEquals("self", captured?.headers?.get("clientType"))
        assertTrue(captured?.body.orEmpty().contains("ns-uuid-9988"))
    }

    @Test
    fun `release update parser compares semver and picks apk asset`() {
        assertTrue(cn.xtu.netguard.core.update.ReleaseUpdateParser.isNewer("1.0.0", "v1.0.1"))
        assertTrue(cn.xtu.netguard.core.update.ReleaseUpdateParser.isNewer("1.2.2", "v1.2.10"))
        assertEquals(0, cn.xtu.netguard.core.update.ReleaseUpdateParser.compareVersions("1.0.0", "v1.0.0"))
        assertTrue(!cn.xtu.netguard.core.update.ReleaseUpdateParser.isNewer("1.1.0", "v1.0.9"))

        val json = """
            {
              "tag_name": "v1.1.0",
              "name": "XTU Net Guard v1.1.0",
              "body": "新增功能 A",
              "html_url": "https://github.com/Darry-cpu/xtu-net-guard/releases/tag/v1.1.0",
              "assets": [
                {"name": "XTU-Net-Guard-v1.1.0-Windows-x64.zip", "size": 1008833, "digest": "sha256:9dfbf8a653f29dfbf8a653f29dfbf8a653f29dfbf8a653f29dfbf8a653f29dfb", "browser_download_url": "https://github.com/Darry-cpu/xtu-net-guard/releases/download/v1.1.0/win.zip"},
                {"name": "XTU-Net-Guard-v1.1.0-Android.apk", "size": 1850000, "digest": "sha256:ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789", "browser_download_url": "https://github.com/Darry-cpu/xtu-net-guard/releases/download/v1.1.0/app.apk"}
              ]
            }
        """.trimIndent()
        val parsed = cn.xtu.netguard.core.update.ReleaseUpdateParser.parseGithubLatestRelease(json, ".apk")!!
        assertEquals("v1.1.0", parsed.tagName)
        assertEquals("1.1.0", parsed.versionName)
        assertTrue(parsed.downloadUrl.endsWith("app.apk"))
        assertEquals("abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789", parsed.sha256)
        assertEquals(1850000L, parsed.sizeBytes)
    }

    @Test
    fun `update manifest parser enforces canonical url and plans multi-mirror candidates`() {
        val validSha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val manifest = """
            {
              "schemaVersion": 1,
              "tagName": "v1.0.6",
              "title": "XTU Net Guard v1.0.6",
              "notes": "国内多节点加速更新",
              "htmlUrl": "https://github.com/Darry-cpu/xtu-net-guard/releases/tag/v1.0.6",
              "mirrorPrefixes": ["https://custom.mirror.example", "https://v6.gh-proxy.org/"],
              "android": {
                "url": "https://github.com/Darry-cpu/xtu-net-guard/releases/download/v1.0.6/XTU-Net-Guard-v1.0.6-Android.apk",
                "sha256": "$validSha",
                "sizeBytes": 1820000,
                "domesticUrls": ["https://cnb.cool/darry/xtu-net-guard/-/releases/download/v1.0.6/app.apk"]
              }
            }
        """.trimIndent()

        val info = cn.xtu.netguard.core.update.ReleaseUpdateParser.parseUpdateManifest(manifest, "android")!!
        assertEquals("v1.0.6", info.tagName)
        assertEquals(validSha, info.sha256)
        assertEquals(1, info.domesticUrls.size)

        val candidates = cn.xtu.netguard.core.update.ReleaseUpdateParser.buildDownloadCandidates(info)
        assertTrue(candidates.first().isDomestic)
        assertTrue(candidates[1].url.startsWith("https://custom.mirror.example/https://github.com/"))
        assertTrue(candidates.last().url == info.downloadUrl && !candidates.last().isMirror)
        // Ensure deduplicated mirror entries
        assertEquals(candidates.map { it.url }.toSet().size, candidates.size)

        // Security guardrail: reject manifest pointing primary url outside official repo
        val evilManifest = manifest.replace("https://github.com/Darry-cpu/xtu-net-guard/releases/download/", "https://evil.example.com/")
        assertEquals(null, cn.xtu.netguard.core.update.ReleaseUpdateParser.parseUpdateManifest(evilManifest, "android"))

        // Security guardrail: ignore domesticUrls AND third-party mirrors when sha256 is missing
        val noShaManifest = manifest.replace(validSha, "")
        val noShaInfo = cn.xtu.netguard.core.update.ReleaseUpdateParser.parseUpdateManifest(noShaManifest, "android")!!
        assertTrue(noShaInfo.domesticUrls.isEmpty())
        val noShaCandidates = cn.xtu.netguard.core.update.ReleaseUpdateParser.buildDownloadCandidates(noShaInfo)
        assertEquals(1, noShaCandidates.size)
        assertEquals(noShaInfo.downloadUrl, noShaCandidates.first().url)

        // Manifest candidates include mirrors + raw GitHub fallback
        val manifestCandidates = cn.xtu.netguard.core.update.ReleaseUpdateParser.buildManifestCandidates()
        assertTrue(manifestCandidates.size >= 2)
        assertEquals(cn.xtu.netguard.core.update.ReleaseUpdateParser.RAW_MANIFEST_URL, manifestCandidates.last().url)
    }

    @Test
    fun `handover engine never mixes onlineDurationSec with epoch timestamps when duration is partially missing`() {
        val engine = cn.xtu.netguard.core.handover.HandoverEngine()
        val olderNoDuration = OnlineDevice(
            mac = "112233445566",
            ip = "172.25.224.10",
            loginTimeEpochSec = 1_700_000_000L,
            onlineDurationSec = -1L,
        )
        val newerWithDuration = OnlineDevice(
            mac = "998877665544",
            ip = "172.25.224.20",
            loginTimeEpochSec = 1_700_007_200L,
            onlineDurationSec = 7_200L,
        )
        val decision = engine.decide(
            trigger = cn.xtu.netguard.core.model.HandoverTrigger.USER_MANUAL,
            mode = cn.xtu.netguard.core.model.HandoverMode.PERSONAL_SEAMLESS,
            nowEpochSec = 1_700_010_000L,
            selfIp = "172.25.227.85",
            selfMac = "aabbccddeeff",
            protectedMacs = emptySet(),
            preemptibleRules = emptyList(),
            onlineDevices = listOf(olderNoDuration, newerWithDuration),
            currentState = cn.xtu.netguard.core.model.HandoverState(),
            protectLongestOnlineFallback = true,
        )
        assertEquals("112233445566", decision.targetDevice?.mac)
    }
}
