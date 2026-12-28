package cn.xtu.netguard.core

import cn.xtu.netguard.core.handover.HandoverEngine
import cn.xtu.netguard.core.model.HandoverAction
import cn.xtu.netguard.core.model.HandoverMode
import cn.xtu.netguard.core.model.HandoverState
import cn.xtu.netguard.core.model.HandoverTrigger
import cn.xtu.netguard.core.model.OnlineDevice
import cn.xtu.netguard.core.model.PreemptibleRule
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class HandoverEngineGoldenTest {
    private val engine = HandoverEngine()

    @Test
    fun `all golden cases in fixtures handover_cases json pass`() {
        val fixtureFile = locateFixturesDir().resolve("handover_cases.json")
        assertTrue(fixtureFile.exists(), "Fixture not found: ${fixtureFile.absolutePath}")

        val root = JSONObject(fixtureFile.readText(Charsets.UTF_8))
        val cases = root.getJSONArray("cases")
        assertTrue(cases.length() >= 10, "Expected at least 10 golden cases")

        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val id = c.getString("id")
            val trigger = HandoverTrigger.valueOf(c.getString("trigger"))
            val mode = HandoverMode.valueOf(c.getString("mode"))
            val now = c.getLong("nowEpochSec")
            val selfIp = c.optString("selfIp", "")
            val selfMac = c.optString("selfMac", "")

            val protectedSet = mutableSetOf<String>()
            val pArr = c.getJSONArray("protectedMacs")
            for (j in 0 until pArr.length()) protectedSet += pArr.getString(j)

            val rules = mutableListOf<PreemptibleRule>()
            val rArr = c.getJSONArray("preemptibleRules")
            for (j in 0 until rArr.length()) {
                val rObj = rArr.getJSONObject(j)
                rules += PreemptibleRule(
                    mac = rObj.getString("mac"),
                    priority = rObj.optInt("priority", 50),
                    alias = rObj.optString("alias", ""),
                )
            }

            val online = mutableListOf<OnlineDevice>()
            val dArr = c.getJSONArray("onlineDevices")
            for (j in 0 until dArr.length()) {
                val dObj = dArr.getJSONObject(j)
                online += OnlineDevice(
                    mac = dObj.getString("mac"),
                    ip = dObj.optString("ip", ""),
                    loginTimeEpochSec = dObj.optLong("loginTimeEpochSec", 0L),
                )
            }

            val stObj = c.getJSONObject("state")
            val state = HandoverState(
                lastSelfKickEpochSec = if (stObj.isNull("lastSelfKickEpochSec")) null else stObj.getLong("lastSelfKickEpochSec"),
                recentKickConflictCount = stObj.optInt("recentKickConflictCount", 0),
                cooldownUntilEpochSec = if (stObj.isNull("cooldownUntilEpochSec")) null else stObj.getLong("cooldownUntilEpochSec"),
            )

            val decision = engine.decide(
                trigger = trigger,
                mode = mode,
                nowEpochSec = now,
                selfIp = selfIp,
                selfMac = selfMac,
                protectedMacs = protectedSet,
                preemptibleRules = rules,
                onlineDevices = online,
                currentState = state,
            )

            val expected = c.getJSONObject("expected")
            val expectedAction = HandoverAction.valueOf(expected.getString("action"))
            assertEquals(expectedAction, decision.action, "Case '$id' action mismatch")

            if (expected.isNull("targetMac")) {
                assertEquals(null, decision.targetDevice?.mac, "Case '$id' expected null targetMac")
            } else {
                assertNotNull(decision.targetDevice, "Case '$id' expected non-null targetDevice")
                assertEquals(expected.getString("targetMac"), decision.targetDevice!!.mac, "Case '$id' targetMac mismatch")
            }

            if (expected.has("cooldownUntilEpochSec") && !expected.isNull("cooldownUntilEpochSec")) {
                assertEquals(
                    expected.getLong("cooldownUntilEpochSec"),
                    decision.nextState.cooldownUntilEpochSec,
                    "Case '$id' cooldownUntilEpochSec mismatch",
                )
            }

            if (expected.optBoolean("cooldownCleared", false)) {
                assertTrue(decision.cooldownCleared, "Case '$id' expected cooldownCleared=true")
                assertEquals(null, decision.nextState.cooldownUntilEpochSec, "Case '$id' cooldown should be cleared")
            }
        }
    }

    private fun locateFixturesDir(): File {
        var dir = File(System.getProperty("user.dir"))
        repeat(5) {
            val candidate = File(dir, "fixtures")
            if (candidate.isDirectory) return candidate
            dir = dir.parentFile ?: return candidate
        }
        return File("../../fixtures")
    }
}
