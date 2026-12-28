namespace XtuNetGuard.Core.Models;

public enum HandoverMode
{
    STRICT,
    PERSONAL_SEAMLESS
}

public enum HandoverTrigger
{
    USER_MANUAL,
    FOREGROUND_SCREEN_ON,
    BACKGROUND_SCREEN_OFF
}

public enum DeviceTier
{
    PROTECTED,
    PREEMPTIBLE,
    UNKNOWN
}

public enum HandoverAction
{
    DEFER_SCREEN_OFF,
    HOLD_COOLDOWN,
    ENTER_COOLDOWN,
    NOTIFY_MANUAL_SELECTION,
    KICK_AND_RETRY
}

public sealed record PreemptibleRule(
    string Mac,
    int Priority = 50,
    string Alias = ""
);

public sealed record OnlineDevice(
    string Mac,
    string Ip = "",
    long LoginTimeEpochSec = 0,
    string SessionKey = "",
    string DeviceName = "",
    string TerminalType = "",
    int TerminalTypeInt = 1,
    string DefaultServiceUuid = "00_DEFAULT_IN_PACKAGE",
    string OnlineDuration = "",
    long OnlineDurationSec = -1,
    bool IsCurrentDevice = false,
    bool UnifiedAuth = false,
    bool BindNoSense = false,
    string NoSenseUuid = "",
    string Area = ""
)
{
    public const string ProtectedNamePrefix = "[保护]";
    public const string MobileNamePrefix = "[移动]";

    public bool IsServerTaggedProtected =>
        DeviceName.StartsWith(ProtectedNamePrefix, StringComparison.Ordinal);

    public bool IsServerTaggedMobile =>
        DeviceName.StartsWith(MobileNamePrefix, StringComparison.Ordinal);

    public string CleanDisplayName
    {
        get
        {
            var s = DeviceName;
            if (s.StartsWith(ProtectedNamePrefix, StringComparison.Ordinal))
                s = s[ProtectedNamePrefix.Length..];
            if (s.StartsWith(MobileNamePrefix, StringComparison.Ordinal))
                s = s[MobileNamePrefix.Length..];
            s = s.Trim();
            return string.IsNullOrWhiteSpace(s)
                ? (string.IsNullOrWhiteSpace(TerminalType) ? "在线终端" : TerminalType)
                : s;
        }
    }
}

public sealed record HandoverState(
    long? LastSelfKickEpochSec = null,
    int RecentKickConflictCount = 0,
    long? CooldownUntilEpochSec = null
);

public sealed record HandoverDecision(
    HandoverAction Action,
    OnlineDevice? TargetDevice,
    HandoverState NextState,
    bool CooldownCleared = false,
    string Reason = ""
);
