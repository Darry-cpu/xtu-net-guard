package cn.xtu.netguard.core.handover

import cn.xtu.netguard.core.model.DeviceTier
import cn.xtu.netguard.core.model.HandoverAction
import cn.xtu.netguard.core.model.HandoverDecision
import cn.xtu.netguard.core.model.HandoverMode
import cn.xtu.netguard.core.model.HandoverState
import cn.xtu.netguard.core.model.HandoverTrigger
import cn.xtu.netguard.core.model.OnlineDevice
import cn.xtu.netguard.core.model.PreemptibleRule
import cn.xtu.netguard.core.util.MacNormalizer

/**
 * Pure, deterministic Multi-Device Handover & Anti-Ping-Pong State Machine.
 * Conforms strictly to `docs/handover-rules.md` and `fixtures/handover_cases.json`,
 * AND adds MAC-free protection for Xiangtan University's randomized-MAC gateway:
 * - Protects devices by live `onlineUserUuid` (`protectedSessionKeys`), live `userIpv4`
 *   (`protectedIps`), server `[保护]` tag, OR MAC.
 * - Prefers kicking devices tagged `[移动]` by our own mobile app before touching any untagged PC.
 * - Optionally protects the longest-online device (`protectLongestOnlineFallback`) when neither
 *   is explicitly tagged, since a dorm PC typically stays online much longer than a phone/tablet.
 */
class HandoverEngine(
    private val conflictWindowSec: Long = DEFAULT_CONFLICT_WINDOW_SEC,
    private val cooldownDurationSec: Long = DEFAULT_COOLDOWN_DURATION_SEC,
    private val conflictThreshold: Int = DEFAULT_CONFLICT_THRESHOLD,
) {
    companion object {
        const val DEFAULT_CONFLICT_WINDOW_SEC = 300L   // 5 minutes
        const val DEFAULT_COOLDOWN_DURATION_SEC = 900L // 15 minutes
        const val DEFAULT_CONFLICT_THRESHOLD = 2
    }

    fun decide(
        trigger: HandoverTrigger,
        mode: HandoverMode,
        nowEpochSec: Long,
        selfIp: String?,
        selfMac: String?,
        protectedMacs: Set<String>,
        preemptibleRules: List<PreemptibleRule>,
        onlineDevices: List<OnlineDevice>,
        currentState: HandoverState,
        protectedSessionKeys: Set<String> = emptySet(),
        protectedIps: Set<String> = emptySet(),
        protectLongestOnlineFallback: Boolean = false,
    ): HandoverDecision {
        // Rule 1: Never auto-kick when the device is screen-off in background.
        if (trigger == HandoverTrigger.BACKGROUND_SCREEN_OFF) {
            return HandoverDecision(
                action = HandoverAction.DEFER_SCREEN_OFF,
                nextState = currentState,
                reason = "Screen is off; automatic handover deferred.",
            )
        }

        // Rule 2: Handle cooldown; manual trigger immediately clears cooldown.
        var workingState = currentState
        var cooldownCleared = false
        val activeCooldown = workingState.cooldownUntilEpochSec
        if (activeCooldown != null && nowEpochSec < activeCooldown) {
            if (trigger == HandoverTrigger.USER_MANUAL) {
                workingState = workingState.copy(
                    cooldownUntilEpochSec = null,
                    recentKickConflictCount = 0,
                )
                cooldownCleared = true
            } else {
                return HandoverDecision(
                    action = HandoverAction.HOLD_COOLDOWN,
                    nextState = workingState,
                    reason = "Active cooldown until $activeCooldown; automatic trigger suppressed.",
                )
            }
        } else if (activeCooldown != null && nowEpochSec >= activeCooldown) {
            workingState = workingState.copy(
                cooldownUntilEpochSec = null,
                recentKickConflictCount = 0,
            )
        }

        // Rule 3: Conflict detection ONLY for automatic triggers within 5 minutes of our own kick.
        if (trigger == HandoverTrigger.FOREGROUND_SCREEN_ON) {
            val lastKick = workingState.lastSelfKickEpochSec
            val withinWindow = lastKick != null && (nowEpochSec - lastKick) in 0..conflictWindowSec
            val updatedConflictCount = if (withinWindow) {
                workingState.recentKickConflictCount + 1
            } else {
                0
            }
            if (updatedConflictCount >= conflictThreshold) {
                val until = nowEpochSec + cooldownDurationSec
                return HandoverDecision(
                    action = HandoverAction.ENTER_COOLDOWN,
                    nextState = workingState.copy(
                        recentKickConflictCount = updatedConflictCount,
                        cooldownUntilEpochSec = until,
                    ),
                    reason = "Repeated handover conflict within ${conflictWindowSec}s; entering ${cooldownDurationSec}s cooldown.",
                )
            }
            workingState = workingState.copy(recentKickConflictCount = updatedConflictCount)
        }

        // Rule 4: Normalize sets and evaluate candidates (MAC-free + MAC-compatible).
        val normalizedSelfMac = MacNormalizer.normalize(selfMac)
        val normalizedProtectedMacs = protectedMacs.mapNotNull { MacNormalizer.normalize(it).ifEmpty { null } }.toSet()
        val preemptibleByMac = preemptibleRules
            .mapNotNull { rule ->
                val norm = MacNormalizer.normalize(rule.mac)
                if (norm.isEmpty()) null else norm to rule.copy(mac = norm)
            }
            .toMap()

        data class Candidate(
            val device: OnlineDevice,
            val tier: DeviceTier,
            val isSelfTaggedMobile: Boolean,
            val priority: Int,
        )

        val candidates = onlineDevices.mapNotNull { rawDevice ->
            val normMac = MacNormalizer.normalize(rawDevice.mac)
            if (normMac.isEmpty()) return@mapNotNull null

            val normalizedDevice = rawDevice.copy(mac = normMac)
            val isSelf = normalizedDevice.isCurrentDevice ||
                (normalizedSelfMac.isNotEmpty() && normMac == normalizedSelfMac) ||
                (!selfIp.isNullOrBlank() && normalizedDevice.ip == selfIp)
            if (isSelf) return@mapNotNull null

            val isProtected = normalizedDevice.isServerTaggedProtected ||
                (normalizedDevice.sessionKey.isNotBlank() && normalizedDevice.sessionKey in protectedSessionKeys) ||
                (normalizedDevice.ip.isNotBlank() && normalizedDevice.ip in protectedIps) ||
                (normMac in normalizedProtectedMacs)

            val tier = when {
                isProtected -> DeviceTier.PROTECTED
                normMac in preemptibleByMac -> DeviceTier.PREEMPTIBLE
                // In STRICT (安全确认) mode, NEVER silently auto-kick [移动] devices —
                // always ask the user via confirmation dialog/notification!
                // In PERSONAL_SEAMLESS (智能无感) mode, prefer kicking [移动] mobile devices first.
                mode == HandoverMode.PERSONAL_SEAMLESS && normalizedDevice.isServerTaggedMobile ->
                    DeviceTier.PREEMPTIBLE
                else -> DeviceTier.UNKNOWN
            }

            when (tier) {
                DeviceTier.PROTECTED -> null // Never auto-kick protected devices!
                DeviceTier.PREEMPTIBLE -> Candidate(
                    device = normalizedDevice,
                    tier = DeviceTier.PREEMPTIBLE,
                    isSelfTaggedMobile = normalizedDevice.isServerTaggedMobile,
                    priority = if (normalizedDevice.isServerTaggedMobile) 0 else (preemptibleByMac[normMac]?.priority ?: 50),
                )
                DeviceTier.UNKNOWN -> if (mode == HandoverMode.PERSONAL_SEAMLESS) {
                    Candidate(
                        device = normalizedDevice,
                        tier = DeviceTier.UNKNOWN,
                        isSelfTaggedMobile = false,
                        priority = Int.MAX_VALUE,
                    )
                } else {
                    null
                }
            }
        }

        if (candidates.isEmpty()) {
            return HandoverDecision(
                action = HandoverAction.NOTIFY_MANUAL_SELECTION,
                nextState = workingState,
                cooldownCleared = cooldownCleared,
                reason = "No eligible device to auto-kick under mode=$mode.",
            )
        }

        val chosen = candidates.sortedWith(
            compareBy<Candidate>(
                // 1) Self-tagged [移动] mobile devices FIRST (guaranteed NOT the main PC!)
                { if (it.isSelfTaggedMobile) 0 else 1 },
                // 2) Explicit PREEMPTIBLE before UNKNOWN
                { if (it.tier == DeviceTier.PREEMPTIBLE) 0 else 1 },
                // 3) Lower priority number first
                { it.priority },
                // 4) When protectLongestOnlineFallback is ON and onlineDurationSec is known,
                //    kick the SHORTER-online device so a long-running dorm PC stays protected!
                {
                    if (protectLongestOnlineFallback && it.device.onlineDurationSec >= 0L) {
                        it.device.onlineDurationSec
                    } else {
                        it.device.loginTimeEpochSec
                    }
                },
                // 5) Stable tie-breaker
                { it.device.mac },
            )
        ).first().device

        val nextState = workingState.copy(
            lastSelfKickEpochSec = nowEpochSec,
            recentKickConflictCount = if (trigger == HandoverTrigger.USER_MANUAL) {
                0
            } else {
                workingState.recentKickConflictCount.coerceAtLeast(1)
            },
        )

        return HandoverDecision(
            action = HandoverAction.KICK_AND_RETRY,
            targetDevice = chosen,
            nextState = nextState,
            cooldownCleared = cooldownCleared,
            reason = "Selected ${chosen.mac} under mode=$mode.",
        )
    }
}
