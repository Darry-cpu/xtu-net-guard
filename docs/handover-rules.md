# 多设备无感切换与防互踢状态机规范（Handover Rules）

湘潭大学学生账号并发上限为 **2 台设备**。本规范为 Android（Kotlin）与 Windows（Rust）双端共享的唯一决策依据，所有边界用例均固化于 [`fixtures/handover_cases.json`](../fixtures/handover_cases.json)。

---

## 1. 设备分类模型

| 类别 | 说明 | 是否允许自动踢掉 |
| --- | --- | --- |
| `PROTECTED` | 受保护主力设备（如宿舍固定 MAC 电脑/台式机） | **永不允许自动踢** |
| `PREEMPTIBLE` | 明确标记为可抢占的设备（可设优先级 `1..100`，数值越小越优先被踢） | 允许 |
| `UNKNOWN` | 不在上述名单中的设备（例如移动设备更换了随机 MAC，或临时借给他人） | 取决于用户所选接管模式 |

> **MAC 规范化**：所有 MAC 地址比较前统一去除 `:`、`-`、空格并转为 12 位小写十六进制（如 `aa:bb:cc:dd:ee:ff` → `aabbccddeeff`）。

---

## 2. 两种接管模式

为解决 Android 10+ / iOS 跨 SSID 使用随机 MAC 导致移动设备频繁落入 `UNKNOWN` 的问题，提供两档明确策略：

1. **`STRICT`（严格安全模式，默认）**
   - 仅允许自动踢 `PREEMPTIBLE` 名单中的设备。
   - 遇到 `PROTECTED` 或 `UNKNOWN` 设备时，绝不自动踢，推送通知交由用户手动选择。
   - 适用场景：账号曾临时借给他人，或希望严格可控。
2. **`PERSONAL_SEAMLESS`（个人无感模式，需用户主动勾选“此账号仅本人使用”）**
   - 严格保护 `PROTECTED` 固定 MAC 白名单（永不自动踢）。
   - 其余非保护在线设备（包括已标记的 `PREEMPTIBLE` 以及换了随机 MAC 的 `UNKNOWN` 设备）均视为本人移动设备，纳入候选池；**优先踢 `PREEMPTIBLE`（按优先级升序 → 上线最早），其次再踢 `UNKNOWN`（按上线最早）**。
   - 适用场景：宿舍台式机设固定 MAC 保护，手机/平板/笔记本在宿舍与教学楼间无感切换。

---

## 3. 触发时机与前置约束

1. **息屏静置克制**：
   - `trigger == BACKGROUND_SCREEN_OFF` 时，**禁止自动顶号**（返回 `DEFER_SCREEN_OFF`），避免包里的手机/平板把正在用的设备踢下线。
   - 仅当 `trigger` 为 `FOREGROUND_SCREEN_ON` 或 `USER_MANUAL` 时允许进入顶号决策。
2. **硬熔断优先**：
   - 遇到 `CREDENTIAL_REJECTED`、`ACCOUNT_RESTRICTED` 时直接 `STOP_HARD_FUSE`，不进入顶号流程。
3. **手动操作一键打破冷却**：
   - 当处于 15 分钟静默冷却期时：
     - 自动触发（`FOREGROUND_SCREEN_ON`）→ 返回 `HOLD_COOLDOWN`，禁止自动重连/顶号。
     - 用户主动点击（`USER_MANUAL`，含主界面按钮、通知栏、快捷磁贴、`2×2` 桌面小部件）→ **立刻清除冷却并继续执行接管决策**。

---

## 4. 防互踢冷却规则（抗漫游误伤）

- **单次踢人冷却记录**：每当本机成功执行一次自动踢人（`KICK_AND_RETRY`），记录 `lastSelfKickEpochSec`。
- **争抢检测窗口（5 分钟 = 300 秒）**：
  - 只有在 **本机刚刚执行过自动踢人后的 300 秒内**，再次发生掉线/超限并进入接管流程，才将 `recentKickConflictCount` 加 1。
  - 超过 300 秒的普通漫游断连（例如从宿舍走到教学楼）会重置 `recentKickConflictCount = 0`，不会误触发冷却。
- **进入 15 分钟冷却（900 秒）**：
  - 当 `recentKickConflictCount >= 2` 时，设置 `cooldownUntilEpochSec = now + 900`，本次自动触发返回 `ENTER_COOLDOWN`，并推送通知告知用户多设备争抢已暂停自动重连。

---

## 5. 满员顶号选靶排序算法

当收到 `MAX_DEVICES_EXCEEDED` 且拉取到在线设备列表 `onlineDevices` 后：

1. 排除本机当前会话（若本机 IP 或 MAC 意外已存在于在线列表中）。
2. 过滤掉所有 `PROTECTED` 设备。
3. 若模式为 `STRICT`：仅保留 `PREEMPTIBLE` 设备；若模式为 `PERSONAL_SEAMLESS`：保留 `PREEMPTIBLE` 与 `UNKNOWN` 设备。
4. 若候选列表为空：
   - 返回 `NOTIFY_MANUAL_SELECTION`（附带当前在线设备列表供用户手动决定是否踢出），**严禁自动乱踢**。
5. 对候选列表排序并选择第 1 台作为踢出目标：
   - 第一关键字：`PREEMPTIBLE` 优先于 `UNKNOWN`；
   - 第二关键字（同为 `PREEMPTIBLE`）：`priority` 数值越小越优先被踢；
   - 第三关键字：`loginTimeEpochSec` 越小（上线越早）越优先被踢；
   - 第四关键字（稳定兜底）：`mac` 字典序升序。
6. 输出动作：`KICK_AND_RETRY(target)` → 调用自助服务踢出该设备 → 等待 `2000 ms` → 重新执行直连认证 → 公网 204 探测确认。
