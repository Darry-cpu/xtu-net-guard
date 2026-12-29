using XtuNetGuard.Core.Models;
using XtuNetGuard.Core.Util;

namespace XtuNetGuard.Core.Handover;

/// <summary>
/// Pure, deterministic Multi-Device Handover &amp; Anti-Ping-Pong State Machine.
/// 100% parity with Kotlin HandoverEngine and shared golden tests in fixtures/handover_cases.json.
/// </summary>
public sealed class HandoverEngine
{
    public const long DefaultConflictWindowSec = 300;
    public const long DefaultCooldownDurationSec = 900;
    public const int DefaultConflictThreshold = 2;

    private readonly long _conflictWindowSec;
    private readonly long _cooldownDurationSec;
    private readonly int _conflictThreshold;

    public HandoverEngine(
        long conflictWindowSec = DefaultConflictWindowSec,
        long cooldownDurationSec = DefaultCooldownDurationSec,
        int conflictThreshold = DefaultConflictThreshold)
    {
        _conflictWindowSec = conflictWindowSec;
        _cooldownDurationSec = cooldownDurationSec;
        _conflictThreshold = conflictThreshold;
    }

    public HandoverDecision Decide(
        HandoverTrigger trigger,
        HandoverMode mode,
        long nowEpochSec,
        string? selfIp,
        string? selfMac,
        IReadOnlySet<string> protectedMacs,
        IReadOnlyList<PreemptibleRule> preemptibleRules,
        IReadOnlyList<OnlineDevice> onlineDevices,
        HandoverState currentState,
        IReadOnlySet<string>? protectedSessionKeys = null,
        IReadOnlySet<string>? protectedIps = null,
        bool protectLongestOnlineFallback = false)
    {
        // Rule 1: Never auto-kick when background/screen-off
        if (trigger == HandoverTrigger.BACKGROUND_SCREEN_OFF)
        {
            return new HandoverDecision(
                HandoverAction.DEFER_SCREEN_OFF,
                null,
                currentState,
                false,
                "Screen is off; automatic handover deferred.");
        }

        // Rule 2: Cooldown check (USER_MANUAL immediately clears cooldown)
        var workingState = currentState;
        var cooldownCleared = false;
        if (workingState.CooldownUntilEpochSec is long activeCd && nowEpochSec < activeCd)
        {
            if (trigger == HandoverTrigger.USER_MANUAL)
            {
                workingState = workingState with { CooldownUntilEpochSec = null, RecentKickConflictCount = 0 };
                cooldownCleared = true;
            }
            else
            {
                return new HandoverDecision(
                    HandoverAction.HOLD_COOLDOWN,
                    null,
                    workingState,
                    false,
                    $"Active cooldown until {activeCd}; automatic trigger suppressed.");
            }
        }
        else if (workingState.CooldownUntilEpochSec is long expiredCd && nowEpochSec >= expiredCd)
        {
            workingState = workingState with { CooldownUntilEpochSec = null, RecentKickConflictCount = 0 };
        }

        // Rule 3: Conflict detection ONLY for automatic triggers within 5 minutes of own kick
        if (trigger == HandoverTrigger.FOREGROUND_SCREEN_ON)
        {
            var lastKick = workingState.LastSelfKickEpochSec;
            var withinWindow = lastKick.HasValue && (nowEpochSec - lastKick.Value) >= 0 && (nowEpochSec - lastKick.Value) <= _conflictWindowSec;
            var updatedCount = withinWindow ? workingState.RecentKickConflictCount + 1 : 0;
            if (updatedCount >= _conflictThreshold)
            {
                var until = nowEpochSec + _cooldownDurationSec;
                return new HandoverDecision(
                    HandoverAction.ENTER_COOLDOWN,
                    null,
                    workingState with { RecentKickConflictCount = updatedCount, CooldownUntilEpochSec = until },
                    false,
                    $"Repeated handover conflict within {_conflictWindowSec}s; entering {_cooldownDurationSec}s cooldown.");
            }
            workingState = workingState with { RecentKickConflictCount = updatedCount };
        }

        // Rule 4: Candidate filtering (MAC-free + MAC-compatible)
        var normSelfMac = MacNormalizer.Normalize(selfMac);
        var normProtMacs = protectedMacs.Select(MacNormalizer.Normalize).Where(x => x.Length == 12).ToHashSet(StringComparer.Ordinal);
        var preemptByMac = new Dictionary<string, PreemptibleRule>(StringComparer.Ordinal);
        foreach (var rule in preemptibleRules)
        {
            var nm = MacNormalizer.Normalize(rule.Mac);
            if (nm.Length == 12) preemptByMac[nm] = rule with { Mac = nm };
        }
        var protUuids = protectedSessionKeys ?? new HashSet<string>();
        var protIps = protectedIps ?? new HashSet<string>();

        var candidates = new List<(OnlineDevice Device, DeviceTier Tier, bool IsSelfTaggedMobile, int Priority)>();
        foreach (var raw in onlineDevices)
        {
            var normMac = MacNormalizer.Normalize(raw.Mac);
            if (normMac.Length != 12) continue;

            var dev = raw with { Mac = normMac };
            var isSelf = dev.IsCurrentDevice ||
                         (normSelfMac.Length == 12 && normMac == normSelfMac) ||
                         (!string.IsNullOrWhiteSpace(selfIp) && dev.Ip == selfIp);
            if (isSelf) continue;

            var isProtected = dev.IsServerTaggedProtected ||
                              (!string.IsNullOrWhiteSpace(dev.SessionKey) && protUuids.Contains(dev.SessionKey)) ||
                              (!string.IsNullOrWhiteSpace(dev.Ip) && protIps.Contains(dev.Ip)) ||
                              normProtMacs.Contains(normMac);

            var tier = isProtected
                ? DeviceTier.PROTECTED
                : preemptByMac.ContainsKey(normMac)
                    ? DeviceTier.PREEMPTIBLE
                    : (mode == HandoverMode.PERSONAL_SEAMLESS && dev.IsServerTaggedMobile)
                        ? DeviceTier.PREEMPTIBLE
                        : DeviceTier.UNKNOWN;

            if (tier == DeviceTier.PROTECTED) continue;
            if (tier == DeviceTier.PREEMPTIBLE)
            {
                var prio = dev.IsServerTaggedMobile ? 0 : (preemptByMac.TryGetValue(normMac, out var r) ? r.Priority : 50);
                candidates.Add((dev, DeviceTier.PREEMPTIBLE, dev.IsServerTaggedMobile, prio));
            }
            else if (mode == HandoverMode.PERSONAL_SEAMLESS)
            {
                candidates.Add((dev, DeviceTier.UNKNOWN, false, int.MaxValue));
            }
        }

        if (candidates.Count == 0)
        {
            return new HandoverDecision(
                HandoverAction.NOTIFY_MANUAL_SELECTION,
                null,
                workingState,
                cooldownCleared,
                $"No eligible device to auto-kick under mode={mode}.");
        }

        var allHaveDuration = protectLongestOnlineFallback && candidates.All(c => c.Device.OnlineDurationSec >= 0);
        var chosen = candidates
            .OrderBy(c => c.IsSelfTaggedMobile ? 0 : 1)
            .ThenBy(c => c.Tier == DeviceTier.PREEMPTIBLE ? 0 : 1)
            .ThenBy(c => c.Priority)
            .ThenBy(c => allHaveDuration ? c.Device.OnlineDurationSec : c.Device.LoginTimeEpochSec)
            .ThenBy(c => c.Device.Mac, StringComparer.Ordinal)
            .First()
            .Device;

        var nextState = workingState with
        {
            LastSelfKickEpochSec = nowEpochSec,
            RecentKickConflictCount = trigger == HandoverTrigger.USER_MANUAL
                ? 0
                : Math.Max(workingState.RecentKickConflictCount, 1)
        };

        return new HandoverDecision(
            HandoverAction.KICK_AND_RETRY,
            chosen,
            nextState,
            cooldownCleared,
            $"Selected {chosen.Mac} under mode={mode}.");
    }
}
