# 湘潭大学校园网协议规范（XTU Protocol Specification）

> **状态说明**：
> - `[VERIFIED_MIT]`：已从 MIT 开源实网逆向项目（`wgr513/xtu-campus-net`）核实的湘大新版锐捷 v5 门户协议。
> - `[PENDING_M0]`：需在湘潭大学真实校园网环境下运行 `python tools/xtu_probe.py` 抓包核实后再冻结的接口细节。严禁在未核实前猜测或硬编码字段。

---

## 1. 门户域名白名单与安全边界

仅当明文 HTTP 探测被网关劫持并重定向到以下允许域/地址时，才判定当前 Wi-Fi 为湘潭大学校园网：

- 主门户域名：`zz.xtu.edu.cn`（HTTPS 443）
- 内网门户 IP：`172.16.0.32`
- 已知特征路径：`/eportal/index.jsp`

在校外 Wi-Fi 或家用宽带下，探测不命中上述白名单时必须静默退出，绝不发送任何学号或密码。

---

## 2. 连通性探测（Captive Portal Probe） `[VERIFIED_MIT]`

必须使用 **明文 HTTP** 且 **禁止自动跟随重定向**（`allow_redirects = false`），并强制绑定到活跃 Wi-Fi 网卡（绕过 VPN/TUN 与系统 HTTP 代理）：

| 探测 URL | 判定“在线（ONLINE）”条件 | 判定“需认证（PORTAL）”条件 |
| --- | --- | --- |
| `http://www.msftconnecttest.com/connecttest.txt` | HTTP 200 且响应体包含 `Microsoft Connect Test` | 301/302/303/307/308 且 `Location` 命中白名单；或 200 响应体含 `eportal/index.jsp` / `top.self.location.href` |
| `http://connect.rom.miui.com/generate_204` | HTTP 204，或 HTTP 200 且响应体去空白后为空 | 同上 |
| `http://wifi.vivo.com.cn/generate_204` | HTTP 204，或 HTTP 200 且响应体去空白后为空 | 同上 |

若重定向 URL 命中白名单，提取 `?` 之后的原始 `queryString`（包含 `wlanuserip`、`wlanacname`、`nasip`、`mac` 等参数）。

---

## 3. 会话初始化与 Cookie 路径修正 `[VERIFIED_MIT]`

### 3.1 获取 `sessionId`
- 请求：`GET https://zz.xtu.edu.cn/eportal/index.jsp?<queryString>`（禁止自动跟随重定向）
- 响应：`Location` 响应头查询参数中包含 `sessionId=<UUID/HEX>`
- **关键 Cookie 坑点**：服务端返回的 `Set-Cookie: JSESSIONID=...; Path=/eportal` 带有路径限制，会导致后续 `/api/aggregation/*` 请求不携带 `JSESSIONID`。客户端**必须将该 `JSESSIONID` 复制一份到 `host=zz.xtu.edu.cn, path=/`**。

---

## 4. 门户直连认证（Primary） `[VERIFIED_MIT]`

- 请求：`POST https://zz.xtu.edu.cn/api/aggregation/portal/portalAuthen/login`
- `Content-Type: application/json;charset=UTF-8`
- 请求体：
```json
{
  "password": "<PASSWORD>",
  "queryString": "<RAW_QUERY_STRING>",
  "service": null,
  "userId": "<STUDENT_ID>",
  "autoLogin": true,
  "macAddr": "<12位小写十六进制MAC或空串>",
  "mode": "pc",
  "sessionId": "<SESSION_ID>"
}
```
- `service` 字段说明 `[PENDING_M0]`：默认 `null`；需通过 M0 实网核验区分校园网/电信/移动/联通宽带时应填入的具体字符串枚举（当前客户端提供可选覆盖配置）。
- 成功条件：`data.result == "success"`，或 `code == 200 && data.userIndex` 非空。
- 二次确认：接口返回成功后，必须等待 1~2 秒再发一次公网 204/connecttest 探测，确认外网真实放行。

---

## 5. 新版工作流认证（Fallback） `[VERIFIED_MIT]`

当 `portalAuthen/login` 失败且非硬熔断错误时，尝试流程认证接口：

1. 获取当前节点：
   - `POST https://zz.xtu.edu.cn/eportal/workFlow/getCurrentNode`
   - Body：`{"sessionId": "<SESSION_ID>", "flowKey": "portal_auth"}`
   - 从 `data.flowSessionInfo.flowParam.flowSessionId`（回退 `data.sessionId` / 原 `sessionId`）提取 `flowSessionId`。
2. 提交身份校验：
   - `POST https://zz.xtu.edu.cn/api/aggregation/portal/flowProcedure/flowIdentityVerify`
   - Body：
```json
{
  "nodeIp": "<LOCAL_WIFI_IP>",
  "nodeMac": "<12位小写十六进制MAC>",
  "flowParam": {
    "currentStage": "AUTHENTICATION",
    "flowSessionId": "<FLOW_SESSION_ID>",
    "code": "no",
    "state": null,
    "queryString": "<RAW_QUERY_STRING>",
    "mode": null
  },
  "userName": "<STUDENT_ID>",
  "userPassword": "<PASSWORD>",
  "isEncrypted": false,
  "authenticationMethod": "ACCOUNT_PASSWORD",
  "mode": "pc",
  "sessionId": "<SESSION_ID>"
}
```
   - 成功条件：`data.verifySuccess == true`。

---

## 6. 亮屏轻心跳 / 常驻保活 `[VERIFIED_MIT]`

- 请求：`POST https://zz.xtu.edu.cn/api/aggregation/portal/flowProcedure/heartbeat`
- Body：`{"sessionId": "<SESSION_ID>"}`
- 成功响应：`code == 200`，`data.heartBeat` 为服务端建议周期（实测约 `300` 秒；客户端按 240 秒或 `min(240, heartBeat - 30)` 执行）。
- Android 策略：**仅亮屏期间执行，息屏自动停止**；Windows 策略：常驻每 240 秒执行。

---

## 7. 错误文案分类与熔断规则 `[VERIFIED_MIT + 持续扩充]`

| 分类 | 匹配关键词 | 客户端动作 |
| --- | --- | --- |
| `CREDENTIAL_REJECTED`（硬熔断） | `密码错误`、`密码不正确`、`用户不存在`、`用户名或密码` | **立刻停止自动重试**，弹通知提示检查账号密码 |
| `ACCOUNT_RESTRICTED`（硬熔断） | `欠费`、`余额不足`、`停机`、`封禁`、`暂停使用` | **立刻停止自动重试**，弹通知提示检查校园网账户状态 |
| `MAX_DEVICES_EXCEEDED`（触发顶号） | `达到同时在线用户数量上限`、`在线用户数量上限` | 进入 `HandoverEngine` 多设备顶号状态机 |
| `ALREADY_ONLINE` | `已经在线` | 执行公网 204 校验，若已通则转在线态 |
| `ISP_ERROR` | `RD103`、`RD204` | 记录诊断信息，退避重试，不触发顶号 |
| `CAPTCHA_REQUIRED` | `验证码`、`captcha` | 不做 OCR，拉起绑定 Wi-Fi 的内置 WebView 兜底 |

---

## 8. 待 M0 实网抓包核验项 `[PENDING_M0]`

请连接湘大校园网后运行 `python tools/xtu_probe.py --all`，将脱敏结果回填至下表并更新对应 `fixtures/` 文件：

### 8.1 公共区 `XTU-FREE` / `XTU-FREE-2`
- 是否支持 `portalAuthen/login` 直连：[ ] 待核验
- 是否跳转 `/sam-sso/login` 或强制图形验证码：[ ] 待核验
- `service` 运营商参数枚举值：[ ] 待核验

### 8.2 未认证状态访问自助服务 (`https://zz.xtu.edu.cn/self/index`)
- 已在线实测：`GET https://zz.xtu.edu.cn/self/index` 返回 `HTTP 302 -> /login`；`GET https://zz.xtu.edu.cn/sam-sso/login` 返回 `HTTP 200`（锐捷 SAM/CAS SSO 用户名密码页，`<meta name="env-sso-prefix" content="/cas-sso" />`）。
- 未认证（无外网）时 Wi-Fi 能否直接打开自助服务：[ ] 待断网态核验
- 自助服务登录接口路径、参数及是否需要图形验证码：[ ] 待核验
- 获取在线设备列表接口路径与返回字段（MAC / IP / 登录时间 / 终端类型 / sessionId / userIndex）：[ ] 待核验
- 强制指定设备下线（踢设备）接口路径、请求方法与参数：[ ] 待核验

### 8.3 门户主动注销接口
- 注销接口路径与参数（用于“息屏主动让位”功能）：[ ] 待核验
- 注销后 2 台设备并发额度是否秒级释放：[ ] 待核验

### 8.4 HTTPS 证书链核验 `[LIVE_VERIFIED 2026-12-28]`
- Windows 系统信任库直接验证通过：`CN=*.xtu.edu.cn`、`O=湘潭大学`，签发者 `XinChaCha Trust RSA OV SSL CA 2`，有效期至 `2027-01-02`。
- Android 客户端保持严格系统 TLS 校验（绝不全局关闭 SSL 校验）；若个别旧安卓机型缺少该中间 CA，再仅对 `zz.xtu.edu.cn` 在 `network_security_config.xml` 中做最小范围信任配置。
