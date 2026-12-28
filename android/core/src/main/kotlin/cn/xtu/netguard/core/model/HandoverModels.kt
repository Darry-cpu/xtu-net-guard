package cn.xtu.netguard.core.model

enum class HandoverMode {
    /** Default safe mode: only auto-kick devices explicitly marked PREEMPTIBLE. */
    STRICT,

    /**
     * Opt-in mode for personal-only accounts: protect fixed-MAC PROTECTED allow-list,
     * allow preempting any non-protected online device (handles Android/iOS random MACs).
     */
    PERSONAL_SEAMLESS,
}

enum class HandoverTrigger {
    /** Device screen is off / background Doze -> NEVER auto-kick. */
    BACKGROUND_SCREEN_OFF,

    /** Device is actively being used (screen on) -> subject to cooldown & policy. */
    FOREGROUND_SCREEN_ON,

    /** Explicit user tap (main button / notification / QS tile / 2x2 widget) -> breaks cooldown. */
    USER_MANUAL,
}

enum class DeviceTier {
    PROTECTED,
    PREEMPTIBLE,
    UNKNOWN,
}

data class PreemptibleRule(
    val mac: String,
    val priority: Int = 50,
    val alias: String = "",
)

data class HandoverState(
    val lastSelfKickEpochSec: Long? = null,
    val recentKickConflictCount: Int = 0,
    val cooldownUntilEpochSec: Long? = null,
)

enum class HandoverAction {
    /** Screen is off; defer handover until the user wakes the device. */
    DEFER_SCREEN_OFF,

    /** Still inside an active 15-minute cooldown; stay silent for automatic triggers. */
    HOLD_COOLDOWN,

    /** Rapid repeated conflict detected within 5 minutes of our last kick; enter 15-min cooldown. */
    ENTER_COOLDOWN,

    /** No eligible kick target (all protected, or unknown under STRICT mode); ask user manually. */
    NOTIFY_MANUAL_SELECTION,

    /** Kick the chosen device, wait 2 seconds, and retry portal login. */
    KICK_AND_RETRY,
}

data class HandoverDecision(
    val action: HandoverAction,
    val targetDevice: OnlineDevice? = null,
    val nextState: HandoverState,
    val cooldownCleared: Boolean = false,
    val reason: String = "",
)
