namespace XtuNetGuard.Core.Models;

public enum ProbeStatus
{
    XTU_ONLINE,
    EXTERNAL_WIFI_ONLINE,
    XTU_PORTAL_REQUIRED,
    OTHER_PORTAL,
    OFFLINE
}

public sealed record ProbeResult(
    ProbeStatus Status,
    string? ProbeUrl = null,
    string? RedirectUrl = null,
    string? QueryString = null,
    int? HttpStatus = null,
    string Detail = ""
);

public sealed record PortalSessionInfo(
    string SessionId,
    string UserIp = "",
    string UserMac = "",
    string NasIp = "",
    string CustomPageId = "",
    string PortalMainUrl = ""
);

public enum LoginOutcome
{
    SUCCESS,
    ALREADY_ONLINE,
    CREDENTIAL_REJECTED,
    ACCOUNT_RESTRICTED,
    MAX_DEVICES_EXCEEDED,
    CAPTCHA_REQUIRED,
    ISP_ERROR,
    NETWORK_ERROR,
    UNKNOWN_ERROR
}

public sealed record LoginResult(
    LoginOutcome Outcome,
    string Message,
    string? SessionId = null,
    string? UserIndex = null,
    int? RawCode = null
)
{
    public bool IsHardFuse =>
        Outcome is LoginOutcome.CREDENTIAL_REJECTED or LoginOutcome.ACCOUNT_RESTRICTED;
}

public sealed record HeartbeatResult(
    bool Ok,
    int? ServerIntervalSec = null,
    bool SessionExpired = false,
    string Message = ""
);

public sealed record CasCaptchaChallenge(
    string LoginUrl,
    string Croypto,
    string Execution,
    byte[]? ImageBytes,
    string HintMessage = "请输入校园网自助服务验证码"
);
