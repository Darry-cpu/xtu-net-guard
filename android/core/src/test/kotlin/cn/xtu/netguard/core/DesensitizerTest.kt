package cn.xtu.netguard.core

import cn.xtu.netguard.core.util.Desensitizer
import cn.xtu.netguard.core.util.MacNormalizer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesensitizerTest {
    @Test
    fun `masks password studentId private IP and MAC`() {
        val raw = "userId=202305551234 password=MySuperSecret! ip=10.12.34.56 mac=AA:BB:CC:DD:EE:FF macAddr=aabbccddeeff"
        val masked = Desensitizer.maskText(raw, secretUserId = "202305551234", secretPassword = "MySuperSecret!")

        assertFalse(masked.contains("MySuperSecret!"))
        assertFalse(masked.contains("202305551234"))
        assertFalse(masked.contains("10.12.34.56"))
        assertFalse(masked.contains("AA:BB:CC:DD:EE:FF"))
        assertFalse(masked.contains("aabbccddeeff"))
        assertTrue(masked.contains("***PASSWORD***"))
        assertTrue(masked.contains("20********34"))
        assertTrue(masked.contains("10.*.*.56"))
    }

    @Test
    fun `normalizes MAC formats consistently`() {
        assertEquals("aabbccddeeff", MacNormalizer.normalize("AA:BB:CC:DD:EE:FF"))
        assertEquals("aabbccddeeff", MacNormalizer.normalize("aa-bb-cc-dd-ee-ff"))
        assertEquals("AA:BB:CC:DD:EE:FF", MacNormalizer.formatColon("aabbccddeeff"))
        assertEquals("", MacNormalizer.normalize("not-a-mac"))
    }

    @Test
    fun `config sync codec round-trips protected MACs and mode without secrets`() {
        val orig = cn.xtu.netguard.core.util.SyncPayload(
            mode = cn.xtu.netguard.core.model.HandoverMode.PERSONAL_SEAMLESS,
            protectedMacs = setOf("E0:0A:F6:93:89:EA"),
            preemptibleRules = listOf(cn.xtu.netguard.core.model.PreemptibleRule("aa:bb:cc:dd:ee:ff", 10, "Pad")),
        )
        val encoded = cn.xtu.netguard.core.util.ConfigSyncCodec.encode(orig)
        assertTrue(encoded.startsWith("XTUNG1:"))
        val decoded = cn.xtu.netguard.core.util.ConfigSyncCodec.decode("同步口令：$encoded")
        assertEquals(orig.mode, decoded?.mode)
        assertEquals(setOf("e00af69389ea"), decoded?.protectedMacs)
        assertEquals(1, decoded?.preemptibleRules?.size)
    }
}
