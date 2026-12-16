<p align="center">
  <img src="android/app/src/main/res/mipmap-xxxhdpi/ic_launcher_v5.png" width="120" alt="傻妞">
</p>

<h1 align="center">傻妞 · Silly Girl</h1>

<p align="center">
  <strong>开源 Android AI 手机。</strong><br>
  后台虚拟桌面操控 · 设备端 Alpine Linux 沙盒 · 记忆/技能/MCP · 双协议代理与异地组网 · 远程 ACP 与 IM 控制
</p>

<p align="center">
  <a href="README_EN.md">English</a> •
  <a href="#界面预览">界面预览</a> •
  <a href="#核心能力">核心能力</a> •
  <a href="#快速开始">快速开始</a> •
  <a href="#文档导航">文档导航</a> •
  <a href="CONTRIBUTING.md">参与贡献</a>
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache_2.0-blue.svg" alt="License: Apache 2.0"></a>
  <img src="https://img.shields.io/badge/Android-11%2B-3DDC84.svg?logo=android&logoColor=white" alt="Android 11+">
  <img src="https://img.shields.io/badge/Kotlin-2.1-7F52FF.svg?logo=kotlin&logoColor=white" alt="Kotlin 2.1">
  <img src="https://img.shields.io/badge/Sandbox-Alpine_Linux_3.21-0D597F.svg?logo=alpinelinux&logoColor=white" alt="Alpine Linux 3.21">
</p>

> [!NOTE]
> **项目来源与声明**
> - **项目来源与借鉴**：本项目基于 **opencyvis-phone** 开发，同时借鉴了 **open minis** 与 **billion-context** 的设计思路与能力。
> - **AI 协同开发**：本项目由 **DeepSeek 4.1 Flash** 与 **Google Gemini 4 Neon** 共同开发完成。

---

## 项目简介

**傻妞（Silly Girl）** 将任意 Android 11+ 设备变成一台完全透明、不绑定模型的开源 AI 手机。通过文字、图片或离线语音下达任务，它会在**隔离的虚拟显示器**上自动操作应用而不打扰你的正常使用，在设备本地免 Root 运行完整的 **Linux 工具链**，管理长期**记忆、技能（Skills）与 MCP 服务**，并可将重度编码与深度调研任务委派给**远程 ACP 智能体**。

与封闭的商业「AI 手机」不同，这里每一行代码都开源可审计，AI 模型与数据去向完全由你掌控。

---

## 界面预览

> 以下截图均直接截取自正在运行的 Android 模拟器（`ai.sillygirl.standard`）。

<p align="center">
  <img src="docs/screenshots/home.png" width="23%" alt="主界面与对话" />
  <img src="docs/screenshots/virtual_display.png" width="23%" alt="虚拟桌面" />
  <img src="docs/screenshots/linux_terminal.png" width="23%" alt="设备端 Linux 终端" />
  <img src="docs/screenshots/settings.png" width="23%" alt="设置页" />
</p>
<p align="center">
  <sub><b>从左至右：</b>对话主界面 · 后台虚拟桌面 · Alpine Linux 终端 · 设置中心</sub>
</p>

<p align="center">
  <img src="docs/screenshots/agent_skills.png" width="23%" alt="智能体中心 - 技能" />
  <img src="docs/screenshots/agent_mcp.png" width="23%" alt="智能体中心 - MCP" />
  <img src="docs/screenshots/acp_console.png" width="23%" alt="远程 ACP 控制台" />
  <img src="docs/screenshots/web_remote.jpg" width="23%" alt="Web 远程桌面（内网直连 / FRP）" />
</p>
<p align="center">
  <sub><b>从左至右：</b>智能体中心（记忆 / 技能 / MCP） · 内置浏览器 MCP · 远程 ACP 控制台 · Web 远程桌面（内网直连 / FRP）</sub>
</p>

---

## 核心能力

### 1. 后台虚拟桌面操控
绝大多数手机自动化工具都会霸占你的主屏幕。傻妞在**独立的虚拟显示器**上启动并操作应用——AI 在后台干活，你照常刷视频、回消息。
- 随时查看虚拟桌面实时画面，一键人工接管，处理完毕后再交还 AI。
- 内置「虚拟桌面坐标标记」技能，在游戏、WebView、Flutter 等缺少无障碍树的界面上也能精准点击。
- 自动检测 `FLAG_SECURE` 黑屏页面并提示人工接管。

### 2. 设备端 Alpine Linux 沙盒与终端
内置基于 [PRoot](https://github.com/OpenMinis/proot) 运行的真实 **Alpine Linux 3.21** 用户态环境，无需 Root。
- **双镜像可选**：精简版（约 8 MB，含 BusyBox + `apk`）与完整版（约 415 MB，预装 `python3`/`pip`、`nodejs`/`npm`、`gcc`/`g++`/`make`、`git`、`curl`、`ssh`、`vim`、`jq`、`sqlite`、`ripgrep`、`fd`、`tmux`、`htop`）。
- **交互式 PTY 终端**：应用内直接操作 Linux Shell，并实时镜像展示 Agent 执行的命令输出。
- **存储与镜像管理**：共享 `/var/sillygirl` 工作区、记忆与技能目录，支持 APK / pip / npm 镜像测速切换、只读文件系统浏览器以及外部目录挂载。
- 详见 [docs/linux-sandbox.md](docs/linux-sandbox.md)。

### 3. 智能体中心：记忆、技能、MCP 与子 Agent
- **长期记忆（Memory）**：自动提取或手动维护用户偏好、个人信息与常用工作流，支持分类检索与开关。
- **技能系统（Skills）**：内置与可扩展的模块化技能（虚拟桌面坐标标记、Web 远程控制、多渠道用户通知、浏览器操作等）。
- **内置浏览器与 MCP**：集成带书签、历史、下载管理的 WebView 浏览器，并通过本地 Streamable HTTP MCP 服务（`http://127.0.0.1:46883/mcp`）开放给沙盒内工具及 Coding Agent，同时支持管理自定义 MCP 服务器。
- **本地子 Agent（Sub-Agents）**：将调研、批量处理等任务交给无头子 Agent 在沙盒内并行执行，不干扰手机屏幕。

### 4. 远程 ACP 委派
通过轻量 WebSocket 桥接脚本（`scripts/acp-bridge/agy_acp_bridge.py`），经由 Tailscale 或 HTTPS/WSS 连接部署在 VPS 或开发机上的 `agy acp`（或其他兼容 ACP 的服务端），将复杂仓库分析、编程与深度研究交给远端处理，并提供内置 **ACP 控制台**。
- 部署说明见 [docs/remote-acp-vps.md](docs/remote-acp-vps.md)。

### 5. IM 远程控制与 Web 远程桌面
- **IM 远程控制**：通过 **飞书**、**钉钉**、**Telegram** 或 **QQ** 机器人远程下发任务、接收进度与截图、回答追问，并在设置页实时查看连接状态与一键重连。详见 [docs/remote-im-usage.md](docs/remote-im-usage.md)。
- **Web 远程桌面 & FRP**：在局域网浏览器、异地组网（如 OpenVPN）或通过内置 FRP 内网穿透公网实时查看并操控虚拟桌面。详见 [docs/web-remote-frp.md](docs/web-remote-frp.md)。
  - **🔒 密码防爆破保护**：Web 远程桌面密码 / 访问令牌**连续输入错误 5 次后会自动关闭远程桌面**，防止公网暴露时的暴力破解。
  - **🤖 支持 AI 自主开关与管理**：**AI 具备直接操作 Web 远程桌面与 FRP 的能力**——你可以直接在对话中（或通过飞书 / 钉钉 / Telegram / QQ 远程 IM）让 AI 按需开启/关闭远程桌面、启停 FRP 内网穿透并发送访问地址，用完即关，安全又省心。

### 6. 内置双协议代理与异地组网（Clash / mihomo + OpenVPN / Tailscale）
> 特别感谢 [@cat-clever](https://github.com/cat-clever) 设计并贡献本模块。

Android 系统同一时间只允许运行一个 `VpnService`，传统方式下「科学上网代理」与「OpenVPN / Tailscale 等异地组网」往往互斥。傻妞将 **mihomo (Clash Meta) v1.19.34** 原生 Go 内核与 **gVisor TUN** 集成在独立的 `:core` VPN 进程中，通过单个系统 VPN 同时承接**内网异地组网**与**外网代理分流**，让手机本机、设备端 Alpine Linux 沙盒以及远程 ACP / IM 服务都能无缝互通。

- **双轨道独立管理**：
  - **内网隧道 / 异地组网轨道**：支持 **OpenVPN**（完整 `.ovpn` 导入导出、多 `remote` 节点导入、加密 PKCS#8 私钥解密、自动适配 `PUSH_REPLY comp-lzo` 以及 `ping`/`ping-restart` 保活），并统一兼容 **Tailscale**、**EasyTier**、**ZeroTier** 等异地组网方案。
  - **代理节点与 Clash 订阅轨道**：支持 `VLESS`、`Trojan`、`VMess`、`Shadowsocks (ss)`、`Hysteria2 (hy2)` 分享链接批量导入、Base64 订阅以及完整 Clash/mihomo YAML 配置；提供结构化表单与全字段 YAML 编辑器，支持**策略组节点实时切换**、**真实 URLTest 延迟测速**（可自定义测速网址）与自定义 mihomo 分流规则。
- **三种路由与分流模式（支持热重载）**：
  - **并行分流（Parallel Split）**：内网网段与私有域名走 OpenVPN / 异地组网隧道，外网流量走代理节点，支持开启 **国内直连（`GEOIP,CN`）**。
  - **链式代理：OpenVPN 经由代理转发（OpenVPN over Proxy）**：通过 `dialer-proxy` 让内网隧道经由代理节点拨号，适合公网直连受限的场景。
  - **链式代理：代理经由 OpenVPN 转发（Proxy over OpenVPN）**：让外网代理流量经由内网隧道中转。
  - 支持**单轨道独立启用**（例如仅启用代理，或仅启用 OpenVPN 并按需开启全局接管）。
- **离线 Geo 数据库、稳定性与备份**：
  - 内置离线压缩版 **GeoIP / GeoSite / ASN** 数据库，支持在设置页一键在线更新。
  - 支持**启动自动连接**、**异常断线与切网自动重连**，内置 **Debug 级内核日志查看器**，方便排查握手与分流细节。
  - 所有内网隧道、代理节点、订阅与路由配置均已纳入**加密配置备份与恢复**。

### 7. 离线语音、例行任务、人设与个性化
- **设备端语音输入**：集成 [Sherpa-ONNX](https://github.com/k2-fsa/sherpa-onnx) 流式端侧语音识别，内置 ASR 模型下载器，全程本地识别。
- **例行任务（Routines）**：支持定时触发、地理围栏触发或一键执行常用任务。
- **人设（Soul）与多配置方案**：自由定制助手人设与语气；保存多套 AI 服务配置（支持 OpenAI 兼容、Anthropic、Ollama、Kimi、DeepSeek 等），提供推理强度滑块与快捷切换。
- **主题与图标**：支持深色/浅色模式、字体与界面缩放，以及 8 款可选应用图标。

---

## 安装模式与架构

<p align="center">
  <img src="docs/screenshots/architecture.jpg" width="100%" alt="傻妞个人 AI Agent 架构图">
</p>

两种安装模式共享全部上层 AI 引擎、Linux 沙盒与 UI，仅通过 `PrivilegeBackend` 隔离底层权限实现：

| | 标准模式（`ai.sillygirl.standard`） | 系统 App 模式（`ai.sillygirl`） |
|---|---|---|
| **适用人群** | 绝大多数 Android 11+ 日常手机（免 Root、免电脑） | 开发者与自定义 AOSP 镜像 |
| **权限来源** | 内置 ADB 无线配对 或 [Shizuku](https://shizuku.rikka.app/) | 平台签名（`uid system`） |
| **输入与 VD 管理** | AIDL 代理到 `PrivilegedService` | 系统 API / 反射直接调用 |
| **屏幕截取** | VD Surface 本地 `ImageReader` | `SurfaceControl.screenshot()` |

完整架构说明见 [docs/architecture.md](docs/architecture.md)。

---

## 隐私与安全

- **三级权限模式**：支持 **仅查看**、**需同意（默认，敏感/变更操作前询问确认）** 和 **全自动**。
- **敏感应用黑名单**：禁止 AI 打开或读取银行、密码管理器等敏感应用。
- **模型自主可控**：自由接入云端 API、私有网关或纯本地 Ollama 模型。
- **零遥测**：无埋点、无统计、不偷偷上传数据，Apache 2.0 开源可审计。

---

## 支持的模型

不绑定任何厂商，支持 **OpenAI 兼容**、**Anthropic**、**Ollama** 与 **Kimi** 接口。已测试模型包括 Qwen 3.5 Plus、Claude Opus 4、DeepSeek、MiMo v2.5、GPT-4o，以及本地 Ollama 模型 Gemma 4（E2B / E4B / 26B-A4B）、Qwen 3.5 35B-A3B 等。

详细评测见 [docs/model-benchmarks.md](docs/model-benchmarks.md)。

---

## 快速开始

### 方式一：直接安装 APK（标准模式，推荐）
1. 前往 [Releases](https://github.com/Aprilming/opencyvis-silly-girl/releases) 下载 `app-standard-release.apk` 并安装到任意 Android 11+ 手机。
2. 打开 **傻妞**，按引导完成 **ADB 无线配对**（看到 6 位配对码后下拉通知栏直接输入）或授权已运行的 **Shizuku**。
3. 进入 **设置 → AI 服务配置** 填写你的云端或本地 LLM 接口即可使用。

> [!TIP]
> **关闭 Wi-Fi 时开启权限**：常规 ADB 无线调试需要连接 Wi-Fi；如果希望在**关闭 Wi-Fi** 的同时开启权限，可以使用 [shevery](https://github.com/HmnDev-Tech/shevery) + **TCP 模式 ADB** + **兼容性存根**。

也支持通过 Deeplink 快速写入配置：

```bash
# 本地 Ollama
adb shell am start -a android.intent.action.VIEW \
  -d "sillygirl://config?provider=ollama&base_url=http://localhost:11434&model=gemma4:26b"

# OpenAI 兼容接口
adb shell am start -a android.intent.action.VIEW \
  -d "sillygirl://config?provider=openai&base_url=https://api.example.com/v1&api_key=YOUR_KEY&model=qwen-vl-max"
```

### 方式二：从源码编译
需要 Android SDK（`compileSdk 36`）、NDK 与 JDK 17：

```bash
cd android

# 标准版（推荐日常手机使用）
./gradlew :app:assembleStandardRelease -Dorg.gradle.jvmargs="-Xmx4096m -Dfile.encoding=UTF-8"

# 系统应用版（用于自定义 AOSP 镜像）
./gradlew :app:assembleSystemRelease -Dorg.gradle.jvmargs="-Xmx4096m -Dfile.encoding=UTF-8"
```

AOSP 集成与平台签名说明见 [android/README-AOSP.md](android/README-AOSP.md)。

---

## 文档导航

- [系统架构](docs/architecture.md)
- [设备端 Linux 沙盒](docs/linux-sandbox.md)
- [远端 ACP 部署指南（VPS）](docs/remote-acp-vps.md)
- [Web 远程桌面与 FRP 部署指南](docs/web-remote-frp.md)
- [IM 远程控制使用说明（飞书 / 钉钉 / Telegram / QQ）](docs/remote-im-usage.md)
- [模型评测报告](docs/model-benchmarks.md)
- [AOSP 系统应用集成](android/README-AOSP.md)

---

## 参与贡献与许可证

欢迎提交代码、Bug 反馈、安全审计、翻译与文档改进，详见 [CONTRIBUTING.md](CONTRIBUTING.md)。

本项目基于 [Apache License 2.0](LICENSE) 开源。

### 致谢
- [@cat-clever](https://github.com/cat-clever) — 贡献内置双协议代理（Clash / mihomo + OpenVPN / Tailscale / EasyTier / ZeroTier 异地组网）核心功能
- [mihomo (Clash Meta)](https://github.com/MetaCubeX/mihomo) — 高性能多协议代理与 TUN 内核
- [PRoot](https://github.com/OpenMinis/proot) — 免 Root Linux 用户态沙盒
- [Shizuku](https://shizuku.rikka.app/) — 用户态权限后端与 ADB 配对协议
- [Sherpa-ONNX](https://github.com/k2-fsa/sherpa-onnx) — 设备端流式语音识别
