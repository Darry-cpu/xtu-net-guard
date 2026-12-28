# XTU Net Guard - Engineering Guidelines

## Project Goal
Build a lightweight, privacy-first Xiangtan University (XTU) campus network auto-login and multi-device handover tool.
- Phase 1: Native Android client (Kotlin + Material 3; prioritize smooth UX and reliability first, keep dependencies clean without artificial APK size limits).
- Phase 2: Native Windows desktop & system tray client (.NET 8 WPF + DPAPI + zero-proxy `SocketsHttpHandler`, sharing `fixtures/handover_cases.json` golden tests with Android).
- License: MIT.

## Non-Negotiable Rules
1. Protocol Grounding:
   - Never guess or fabricate XTU API endpoints, form fields, cookies, or error strings.
   - Follow `docs/xtu-protocol.md` and offline fixtures in `fixtures/` strictly.
   - Any endpoint marked `[PENDING_M0]` (such as unauthenticated self-service kick APIs and portal logout) must remain explicitly guarded/configurable until verified by live XTU campus capture via `tools/xtu_probe.py`.
2. License Hygiene:
   - Never copy code from GPL-3.0 repositories (e.g., `camp-net-lens`). Only MIT-licensed patterns or original code are allowed.
3. Security & Privacy:
   - Never store student IDs or passwords in plaintext.
   - On Android, use direct `AndroidKeyStore` (`AES/GCM/NoPadding`) + DataStore/Preferences (never deprecated `EncryptedSharedPreferences`), with graceful recovery on keystore corruption (clear corrupted ciphertext and prompt re-entry; never crash).
   - On Windows (Phase 2), use Windows Credential Manager / DPAPI.
   - Never log raw passwords; mask student IDs, private IPs, and MAC addresses in all logs and exported diagnostic bundles.
   - Zero telemetry, zero analytics SDKs, zero third-party OCR APIs, zero location/GPS permissions on Android.
4. Network & Platform Safety:
   - On Android, always bind campus probes and auth requests to the active `TRANSPORT_WIFI` `Network` via `ConnectivityManager` (never fall back to cellular).
   - Must work alongside active `VpnService` / TUN apps (e.g., Clash/Mihomo/v2rayNG): explicitly select the `TRANSPORT_WIFI` `Network`, bind its `SocketFactory` + `Dns` (`Network.getAllByName`), and pass `Proxy.NO_PROXY` to bypass system HTTP proxies.
   - Detect XTU campus network strictly by portal redirect origin allow-list (`zz.xtu.edu.cn`, `172.16.0.32`) rather than reading Wi-Fi SSID.
   - Copy `JSESSIONID` received with `Path=/eportal` to `Path=/` for `zz.xtu.edu.cn` so `/api/aggregation/*` receives the session cookie.
   - In `network_security_config.xml`, permit cleartext HTTP only for captive-portal probe hosts; never disable global TLS certificate verification.
   - Do not run aggressive background/Doze heartbeat loops on Android; use event-driven reconnect plus screen-on heartbeat only.
5. Multi-Device Handover Safety:
   - Support two handover modes:
     - `STRICT` (default): only auto-kick devices explicitly marked `PREEMPTIBLE`; never auto-kick `PROTECTED` or `UNKNOWN`.
     - `PERSONAL_SEAMLESS` (opt-in, user confirms account is personal-only): never auto-kick `PROTECTED` (fixed-MAC allow-list); treat non-protected online devices as eligible (oldest login first) to cope with Android/iOS randomized MACs across SSIDs.
   - Trigger auto-handover only when the device is actively used (screen on) or user-initiated.
   - Enforce a 15-minute cooldown ONLY when repeated disconnects/kicks happen shortly (within 5 minutes) after this device itself performed a handover kick, preventing false triggers during Wi-Fi roaming.
   - User-initiated actions (main button, notification action, Quick Settings Tile, 2x2 widget) MUST immediately bypass/clear any active cooldown.
   - Stop retrying immediately (hard fuse) on credential rejection, account arrears, ban, or missing eligible kick targets.
6. Cross-Platform Parity & Verification:
   - Keep `fixtures/handover_cases.json` as the single source of truth for handover state machine golden tests across Kotlin (Phase 1) and Rust (Phase 2).
   - Keep dependencies minimal; never bundle headless browsers or heavy runtimes into the mobile client.
   - Never commit signing keystores, `.env`, or real credentials.
   - After every meaningful change, run unit tests and verify a clean Gradle (or Cargo) build before reporting completion.
