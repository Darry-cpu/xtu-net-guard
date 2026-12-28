<div align="center">

<img src="docs/assets/brand_logo.png" width="112" height="112" alt="XTU Net Guard Logo" />

# XTU Net Guard · 湘潭大学校园网守护

**零广告 · 硬件加密 · 代理共存 · 保护宿舍主力电脑不掉线的湘潭大学 (XTU) 跨端校园网客户端**

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Platform: Android](https://img.shields.io/badge/Android-8.0%2B%20(Kotlin)-0EA571.svg)](#android-客户端)
[![Platform: Windows](https://img.shields.io/badge/Windows-10%2F11%20(.NET%208%20WPF)-4C8DFF.svg)](#windows-桌面端)
[![Privacy: Zero Telemetry](https://img.shields.io/badge/Privacy-Zero%20GPS%20%26%20Zero%20Telemetry-D99648.svg)](#安全与隐私承诺)

</div>

---

## 为什么做这个项目？

湘潭大学校园网（`XTU-STUDENT` / `XTU-FREE` / 宿舍有线网）在日常多设备使用中有几个非常折磨人的痛点：

1. **挂代理/梯子就打不开认证页**：开着 Clash / Mihomo / v2ray 时，浏览器和系统探测经常被代理劫持，必须先关代理才能重新登录校园网。
2. **2 台设备上限 + 随机 MAC + 网关无感 (MAB) 误踢主力电脑**：宿舍电脑正在下载、打游戏或跑实验，手机一连校园网就会被学校网关静默放行并把电脑直接踢下线；而且校园网对同一设备也会识别出多个 MAC，传统按 MAC 白名单的方案经常失效。
3. **自助服务反复登网页 + 下线延迟 30 秒**：想看在线设备或踢旧设备必须反复输密码登录网页；点了下线后校园网网关还要 ~30 秒才能释放名额。
4. **移动网络下无法远程管设备**：关掉 Wi-Fi 后想远程查看或踢掉宿舍旧设备非常麻烦。

**XTU Net Guard** 同时提供 **Android 端（手机 + 平板自适应）** 与 **Windows 11 桌面守护端**，从协议层和状态机层系统性解决以上全部问题。

---

## 界面预览

| Android 平板端（深色液态玻璃） | Android 新手 3 步引导（浅色） | Windows 11 无边框桌面端 |
| :---: | :---: | :---: |
| <img src="docs/assets/android_tablet_home.png" width="240" alt="Android Tablet Home" /> | <img src="docs/assets/android_onboarding.png" width="240" alt="Android Onboarding" /> | <img src="docs/assets/windows_home.png" width="340" alt="Windows 11 Desktop" /> |

---

## 核心特性

### 跨端一致能力
- **原生穿透代理直连校园网**：
  - **Android**：通过 `ConnectivityManager` 显式绑定 `TRANSPORT_WIFI` 物理网卡与 `Proxy.NO_PROXY` 直连探测及认证，完美兼容 Clash / Mihomo / v2rayNG 等 VPN 应用，**无需任何定位/GPS 权限**。
  - **Windows**：通过 `SocketsHttpHandler { UseProxy = false }` 绕过系统代理，并自动排除 Clash/Wintun/VM 等虚拟网卡，精准识别真实校园物理网卡。
- **不依赖脆弱 MAC 的主力电脑保护体系**：
  - **实时会话锁定 + 云端 `[保护]` 同步**：按实时 `onlineUserUuid`、`IP` 与服务器 `[保护]` 标签锁定宿舍电脑，不惧校园网 MAC 漂移；
  - **移动端自动多轮关闭网关无感认证 (MAB)**：湘大网关在每次登录后会异步重新开启无感 (`bindNoSense=true`)；安卓端登录后自动在 `0s / 4s / 12s / 26s` 多轮核验解绑移动端无感，彻底防止手机绕过 App 偷偷挤掉主力电脑；
  - **两种切换模式**：
    - **智能无感切换**（本人多设备推荐）：满 2 台时自动保护主力电脑、静默下线另一台非保护的手机/平板并完成连网；
    - **安全确认模式**（默认）：绝不私自踢掉任何在线设备，满 2 台时强制弹窗由你亲自挑选要下线的设备。
  - **30 秒网关延迟自适应**：手动下线提供 30 秒生效倒计时与自动分段刷新；自动切号时渐进重试等待网关释放名额，不误报“设备数已满”。
- **连续不中断的「本月校园网流量」账本**：仅统计校园网连通期间的真实流量（自动过滤手机热点与校外普通 Wi-Fi），断网重连、杀后台、设备重启均无缝续计，跨自然月自动结转。
- **内置 4G/5G 远程管理在线设备**：App 内直连湘大自助服务（缓存加密 Cookie + 静默 CAS-SSO + 原生图形验证码弹窗兜底），在仅使用移动数据时也可远程查看、锁定保护或下线任意设备。
- **跨端零服务器配置同步**：安卓与 Windows 共享同一套 `XTUNG1:` 同步口令格式（仅含模式与保护名单，绝不含密码），复制粘贴即可多端互通。
- **新手友好**：内置 **3 步液态玻璃新手使用引导**，首次启动自动展示，随时可在顶部 `?` 或设置页重看。

### 端侧专属亮点

| 特性 | Android 客户端 | Windows 桌面端 |
| :--- | :--- | :--- |
| **设计风格** | 液态玻璃日夜自适应 · `ViewPager2` 跟手横滑 + 悬浮弹性 Dock 栏 · 手机/平板竖屏/平板横屏三套自适应布局 | 一体化无边框 `WindowChrome` · Windows 11 原生圆角 · 日夜主题一键切换 · 底部悬浮滑动 Dock 栏 |
| **凭据安全** | `AndroidKeyStore` (`AES/GCM/NoPadding`) 硬件加密 + 密钥失效自动恢复 | Windows 原生 DPAPI (`ProtectedData`, `CurrentUser`) 本地加密 |
| **便捷入口** | 液态玻璃 `2×2` 桌面小部件（支持设置页一键添加）· 下拉控制中心「湘大校园网」快捷磁贴 · 通知栏常驻一键救网 | 系统托盘常驻守护 · 右键快捷连网/查设备 · 一键开机静默自启 · 桌面 & 开始菜单快捷方式 |
| **特色机制** | 本机下线后自动关闭 Wi-Fi（Android 10+ 呼出系统快捷面板并锁定防自动回连）· 息屏自动停心跳零耗电 | 登录后自动将本电脑云端标记为 `[保护]` · 240 秒轻量心跳 · 休眠/合盖唤醒自动恢复校园网 |

---

## 新手 3 步快速上手

1. **安装并保存账号**：下载最新 [Releases](../../releases) 中的 Android APK 或 Windows 便携压缩包，首次打开填入一次湘大学号与校园网密码（仅加密存于本机）。
2. **锁定宿舍主力电脑**：电脑端登录后会自动打上 `[保护]` 标签；也可在手机/平板切到「多设备」页，给宿舍电脑点一下 **「锁定保护此会话」**。
3. **按需选择切换模式**：本人使用手机 + 平板 + 电脑三台设备时，推荐切到 **「智能无感切换」**，并保持设置中的 **「登录后自动关闭本机网关无感认证 (MAB)」** 开启，之后拿起手机或平板即可自动保电脑、无缝切网。

---

## 仓库目录结构

```text
xtu-net-guard/
├── AGENTS.md                        # 工程规范、协议与安全红线
├── LICENSE                          # MIT License
├── docs/
│   ├── xtu-protocol.md              # 湘潭大学锐捷 v5 门户与自助服务协议文档
│   ├── handover-rules.md            # 多设备切换与防乒乓冷却状态机规范
│   └── assets/                      # 品牌图标与界面预览图
├── fixtures/
│   └── handover_cases.json          # Android (Kotlin) 与 Windows (C#) 共享跨端黄金测试集
├── tools/
│   └── xtu_probe.py                 # 零依赖实网协议探测与自动脱敏抓包脚本
├── android/                         # Android 原生工程 (Kotlin + Material 3)
│   ├── core/                        # 纯 JVM 协议与状态机模块 (:core)
│   └── app/                         # Android 客户端 (:app)
└── windows/                         # Windows 原生工程 (.NET 8 WPF + WinForms Tray)
    ├── XtuNetGuard.Core/            # 协议与状态机核心类库
    ├── XtuNetGuard.Core.Tests/      # 跨端黄金用例与协议测试套件
    └── XtuNetGuard.App/             # 无边框液态玻璃桌面守护客户端
```

---

## 从源码构建与测试

### Android 客户端（JDK 21 + Android SDK 35）

```bash
cd android
# 运行纯 JVM 单元测试（含 11 条跨端黄金用例）
./gradlew :core:test

# 构建 Debug / Release APK
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease
```

### Windows 桌面端（.NET 8.0 SDK）

```powershell
# 运行跨端黄金用例与核心测试（16 项全过）
dotnet run --project windows/XtuNetGuard.Core.Tests/XtuNetGuard.Core.Tests.csproj

# 编译并发布便携目录版至 windows/dist/
dotnet publish windows/XtuNetGuard.App/XtuNetGuard.App.csproj -c Release -o windows/dist
```

---

## 安全与隐私承诺

- **零第三方服务器**：所有请求仅直连湘潭大学官方域名白名单（`zz.xtu.edu.cn` / `172.16.0.32`）及标准系统连通性探测地址，绝不向任何第三方上传学号、密码或上网记录。
- **硬件/系统级本地加密**：Android 采用 `AndroidKeyStore AES-GCM`，Windows 采用 `DPAPI`，不落盘明文密码。
- **零定位权限 & 脱敏日志**：Android 端不申请任何定位/GPS 权限；所有运行日志与导出的诊断报告自动脱敏学号、密码、内网 IP 与 MAC 地址。
- **MIT 开源协议**：完全原创实现，无广告、无埋点、无遥测，欢迎湘大同学提交 Issue 与 PR！
