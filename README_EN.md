<p align="center">
  <img src="android/app/src/main/res/mipmap-xxxhdpi/ic_launcher_v5.png" width="120" alt="Silly Girl">
</p>

<h1 align="center">Silly Girl · 傻妞</h1>

<p align="center">
  <strong>The open-source AI phone on Android.</strong><br>
  Background virtual display control · On-device Alpine Linux sandbox · Skills, Memory &amp; MCP · Built-in Dual-Protocol Proxy &amp; Mesh VPN · Remote ACP &amp; IM control
</p>

<p align="center">
  <a href="README.md">中文文档</a> •
  <a href="#screenshots">Screenshots</a> •
  <a href="#core-capabilities">Features</a> •
  <a href="#quick-start">Quick Start</a> •
  <a href="#documentation">Docs</a> •
  <a href="CONTRIBUTING.md">Contributing</a>
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache_2.0-blue.svg" alt="License: Apache 2.0"></a>
  <img src="https://img.shields.io/badge/Android-11%2B-3DDC84.svg?logo=android&logoColor=white" alt="Android 11+">
  <img src="https://img.shields.io/badge/Kotlin-2.1-7F52FF.svg?logo=kotlin&logoColor=white" alt="Kotlin 2.1">
  <img src="https://img.shields.io/badge/Sandbox-Alpine_Linux_3.21-0D597F.svg?logo=alpinelinux&logoColor=white" alt="Alpine Linux 3.21">
</p>

> [!NOTE]
> **Origin & Attribution**
> - **Upstream & Inspiration**: This project is developed based on **opencyvis-phone**, and draws inspiration from **open minis** and **billion-context**.
> - **AI Co-Development**: This project is co-developed by **DeepSeek 4.1 Flash** and **Google Gemini 4 Neon**.

---

## Overview

**Silly Girl** turns any Android 11+ device into a transparent, model-agnostic AI phone. Give it a task via text, image, or on-device voice — it operates apps on an **isolated virtual display** in the background while you keep using your phone, runs real **Linux tools locally** without root, manages persistent **Memory, Skills, and MCP servers**, and delegates heavy coding or research tasks to **remote ACP agents**.

Unlike closed commercial "AI phones", you see every line of code, choose any cloud or local LLM, and control exactly what the agent is allowed to touch.

---

## Screenshots

> All screenshots below were captured directly from the running Android emulator (`ai.sillygirl.standard`).

<p align="center">
  <img src="docs/screenshots/home.png" width="23%" alt="Home & Chat" />
  <img src="docs/screenshots/virtual_display.png" width="23%" alt="Virtual Display" />
  <img src="docs/screenshots/linux_terminal.png" width="23%" alt="On-Device Linux Terminal" />
  <img src="docs/screenshots/settings.png" width="23%" alt="Settings" />
</p>
<p align="center">
  <sub><b>Left to right:</b> Chat &amp; Controls · Background Virtual Display · Alpine Linux Terminal · Settings</sub>
</p>

<p align="center">
  <img src="docs/screenshots/agent_skills.png" width="23%" alt="Agent Hub - Skills" />
  <img src="docs/screenshots/agent_mcp.png" width="23%" alt="Agent Hub - MCP" />
  <img src="docs/screenshots/acp_console.png" width="23%" alt="Remote ACP Console" />
  <img src="docs/screenshots/web_remote.jpg" width="23%" alt="Web Remote Desktop (LAN & FRP)" />
</p>
<p align="center">
  <sub><b>Left to right:</b> Agent Hub (Memory / Skills / MCP) · Local Browser MCP · Remote ACP Console · Web Remote Desktop (LAN &amp; FRP)</sub>
</p>

---

## Core Capabilities

### 1. Background Virtual Display Agent
Most phone-automation tools hijack your main screen. Silly Girl runs apps on an **isolated virtual display** so you can browse, chat, or watch videos uninterrupted while the agent works in the background.
- Watch the virtual display live anytime, take over with one tap, and hand control back when done.
- Built-in coordinate grid overlay skill for precise clicking inside WebViews, Flutter apps, and games without accessibility trees.
- Automatic `FLAG_SECURE` black-frame detection and handoff.

### 2. On-Device Alpine Linux Sandbox & Terminal
Silly Girl bundles a real **Alpine Linux 3.21** userland running under [PRoot](https://github.com/OpenMinis/proot) — no root required.
- **Two rootfs images**: Minimal (~8 MB, BusyBox + `apk`) or Full (~415 MB, preloaded with `python3`/`pip`, `nodejs`/`npm`, `gcc`/`g++`/`make`, `git`, `curl`, `ssh`, `vim`, `jq`, `sqlite`, `ripgrep`, `fd`, `tmux`, `htop`).
- **Interactive PTY Terminal**: Run shell commands directly in-app and watch agent shell calls streamed inline.
- **Storage & Mounts**: Shared `/var/sillygirl` workspace, memory, skills, mirror latency switcher (APK / pip / npm), read-only rootfs browser, and optional external folder mounts.
- Details: [docs/linux-sandbox.md](docs/linux-sandbox.md).

### 3. Agent Hub: Memory, Skills, MCP & Sub-Agents
- **Memory**: Persistent, searchable user preferences, profiles, and workflows (auto-extracted or manually managed).
- **Skills**: Modular built-in and custom skills (Virtual Display coordinate grid, Web Remote Control, multi-channel User Notifications, Browser automation, etc.).
- **Built-in Browser & MCP**: Integrated WebView browser (bookmarks, history, downloads) exposed via a local Streamable HTTP MCP server (`http://127.0.0.1:46883/mcp`), plus custom MCP server management.
- **Local Sub-Agents**: Spawn isolated headless sub-agents for parallel research and sandbox processing without disturbing the phone screen.

### 4. Remote ACP Delegation
Offload heavy repository analysis, software engineering, and deep research to a remote `agy acp` (or any ACP-compatible) server running on your Linux VPS or workstation via WebSocket (`scripts/acp-bridge/agy_acp_bridge.py`) over Tailscale or HTTPS/WSS, complete with a built-in **ACP Console**.
- Deployment guide: [docs/remote-acp-vps.md](docs/remote-acp-vps.md).

### 5. Remote IM & Web Remote Control
- **IM Control**: Control your phone remotely from **Feishu**, **DingTalk**, **Telegram**, or **QQ** — send tasks, receive screenshots and progress updates, answer follow-up questions, and monitor/reconnect channels from Settings. See [docs/remote-im-usage.md](docs/remote-im-usage.md).
- **Web Remote & FRP**: View and interact with the virtual display from any browser on your LAN, over a VPN (e.g., OpenVPN), or over the internet via the built-in FRP client. See [docs/web-remote-frp.md](docs/web-remote-frp.md).
  - **🔒 Brute-Force Protection**: Entering the wrong Web Remote password/token **5 times automatically shuts down the remote desktop** to protect your device.
  - **🤖 AI-Managed Remote Desktop & FRP**: **The AI agent can directly control Web Remote Desktop and FRP** — simply ask the AI (in-app or via Feishu / DingTalk / Telegram / QQ) to turn on/off the remote desktop, start/stop FRP tunneling, and share the access link on demand.

### 6. Built-in Dual-Protocol Proxy & Mesh VPN (Clash / mihomo + OpenVPN / Tailscale)
> Special thanks to [@cat-clever](https://github.com/cat-clever) for designing and contributing this feature.

Android only allows a single active `VpnService` at a time, which normally forces a choice between a Clash proxy and an internal/mesh VPN (OpenVPN, Tailscale, etc.). Silly Girl embeds the native **mihomo (Clash Meta) v1.19.34** Go core with **gVisor TUN** in a dedicated `:core` VPN process, combining **private/mesh tunnels** and **outbound proxy routing** inside one VPN so both your phone, the on-device Alpine Linux sandbox, and remote ACP/IM services stay seamlessly connected.

- **Dual-Track Tunnel & Proxy Management**:
  - **Internal Tunnel / Mesh Track**: Unified manager for **OpenVPN** (`.ovpn` import/export, multi-`remote` import, encrypted PKCS#8 private key decryption, automatic `PUSH_REPLY comp-lzo` adaptation, and keepalive `ping`/`ping-restart`) alongside **Tailscale**, **EasyTier**, and **ZeroTier** mesh networks.
  - **Proxy Node & Clash Subscription Track**: Batch import via `VLESS`, `Trojan`, `VMess`, `Shadowsocks (ss)`, `Hysteria2 (hy2)` share URIs, Base64 subscriptions, or full Clash/mihomo YAML configs; includes structured & full-field YAML editors, **live strategy-group node switching**, **real URLTest latency checks** (with customizable test URL), and custom mihomo routing rules.
- **Three Routing Modes (with Hot Reload)**:
  - **Parallel Split**: Routes private CIDRs/domains through OpenVPN / mesh tunnels while external traffic goes through your proxy, with optional **CN Direct Bypass (`GEOIP,CN`)**.
  - **Chain — OpenVPN over Proxy**: Dials the internal tunnel through the active proxy (`dialer-proxy`) to traverse restricted networks.
  - **Chain — Proxy over OpenVPN**: Routes outbound proxy connections through the internal tunnel.
  - Also supports **single-track mode** (proxy-only or OpenVPN-only with optional global takeover).
- **Offline Geo Databases, Reliability & Backup**:
  - Bundles compressed offline **GeoIP / GeoSite / ASN** databases with one-tap online updates.
  - Supports **auto-connect on launch**, **auto-reconnect on drop or network switch**, and an in-app **debug-level kernel log viewer**.
  - All internal tunnels, proxy nodes, subscriptions, and routing settings are included in **encrypted config backup & restore**.

### 7. Voice, Routines, Soul & Personalization
- **On-Device Voice Input**: Offline streaming ASR powered by [Sherpa-ONNX](https://github.com/k2-fsa/sherpa-onnx) with an in-app model downloader.
- **Routines & Automation**: Trigger saved tasks on a schedule, via geofencing, or with one tap.
- **Soul (Persona) & Multi-Provider Profiles**: Customize assistant personality; manage multiple LLM profiles (OpenAI-compatible, Anthropic, Ollama, Kimi, DeepSeek, etc.) with reasoning-effort slider and instant switching.
- **Themes & App Icons**: Full Day/Night theme, font/display scaling, and 8 selectable launcher icons.

---

## Install Modes & Architecture

<p align="center">
  <img src="docs/screenshots/architecture.jpg" width="100%" alt="Silly Girl Architecture">
</p>

Silly Girl uses a dual-backend privilege layer behind `PrivilegeBackend` while sharing 100% of the upper-layer AI engine, sandbox, and UI:

| | Standard Mode (`ai.sillygirl.standard`) | System App Mode (`ai.sillygirl`) |
|---|---|---|
| **Target Users** | Everyday Android 11+ devices (no root, no PC) | Developers & custom AOSP builds |
| **Privilege Source** | On-device ADB wireless pairing or [Shizuku](https://shizuku.rikka.app/) | Platform signing (`uid system`) |
| **Input & VD Control** | AIDL proxy to `PrivilegedService` | Direct system API / reflection |
| **Screen Capture** | Local `ImageReader` on VD Surface | `SurfaceControl.screenshot()` |

See [docs/architecture.md](docs/architecture.md) for the full technical architecture.

---

## Privacy & Security

- **Three Permission Modes**: **View Only** (observe without acting), **Ask** (default — requires approval before state-changing actions), and **Autonomous**.
- **App Blacklist**: Block the AI from opening or reading sensitive apps (banking, password managers, etc.).
- **Bring Your Own Model**: Connect cloud APIs, private gateways, or fully local models (e.g., Ollama).
- **Zero Telemetry**: No analytics, no tracking, no phone-home. Fully open source under Apache 2.0.

---

## Supported Models

Silly Girl is model-agnostic and works with **OpenAI-compatible**, **Anthropic**, **Ollama**, and **Kimi** APIs. Tested models include Qwen 3.5 Plus, Claude Opus 4, DeepSeek, MiMo v2.5, GPT-4o, and local Ollama models such as Gemma 4 (E2B / E4B / 26B-A4B) and Qwen 3.5 35B-A3B.

See [docs/model-benchmarks.md](docs/model-benchmarks.md) for full benchmark results.

---

## Quick Start

### Option 1: Install APK (Standard Mode)
1. Download `app-standard-release.apk` from [Releases](https://github.com/Aprilming/opencyvis-silly-girl/releases) and install on any Android 11+ phone.
2. Open **Silly Girl** and complete the setup wizard via **ADB wireless pairing** (enter the 6-digit code directly in the notification shade) or grant access via **Shizuku**.
3. Open **Settings → AI Service Profiles** and add your LLM endpoint (cloud or local).

> [!TIP]
> **Enabling Permissions with Wi-Fi Off**: Standard wireless ADB pairing requires Wi-Fi. If you want to enable permissions while **Wi-Fi is turned off**, you can use [shevery](https://github.com/HmnDev-Tech/shevery) + **TCP mode ADB** + **Compatibility Stub**.

You can also configure a provider via deeplink:

```bash
# Local Ollama
adb shell am start -a android.intent.action.VIEW \
  -d "sillygirl://config?provider=ollama&base_url=http://localhost:11434&model=gemma4:26b"

# OpenAI-compatible API
adb shell am start -a android.intent.action.VIEW \
  -d "sillygirl://config?provider=openai&base_url=https://api.example.com/v1&api_key=YOUR_KEY&model=qwen-vl-max"
```

### Option 2: Build from Source
Requires Android SDK (`compileSdk 36`), NDK, and JDK 17:

```bash
cd android

# Standard flavor (stock Android 11+)
./gradlew :app:assembleStandardRelease -Dorg.gradle.jvmargs="-Xmx4096m -Dfile.encoding=UTF-8"

# System App flavor (for custom AOSP builds)
./gradlew :app:assembleSystemRelease -Dorg.gradle.jvmargs="-Xmx4096m -Dfile.encoding=UTF-8"
```

For AOSP integration and platform signing, see [android/README-AOSP.md](android/README-AOSP.md).

---

## Documentation

- [Architecture Overview](docs/architecture.md)
- [On-Device Linux Sandbox](docs/linux-sandbox.md)
- [Remote ACP Delegation (VPS)](docs/remote-acp-vps.md)
- [Web Remote & FRP Deployment](docs/web-remote-frp.md)
- [Remote IM Control (Feishu / DingTalk / Telegram / QQ)](docs/remote-im-usage.md)
- [Model Benchmarks](docs/model-benchmarks.md)
- [AOSP System App Integration](android/README-AOSP.md)

---

## Contributing & License

Contributions, bug reports, security audits, and translations are welcome — see [CONTRIBUTING.md](CONTRIBUTING.md).

Licensed under the [Apache License 2.0](LICENSE).

### Acknowledgments
- [@cat-clever](https://github.com/cat-clever) — contributed the built-in Dual-Protocol Proxy (Clash / mihomo + OpenVPN / Tailscale / EasyTier / ZeroTier mesh networking) feature
- [mihomo (Clash Meta)](https://github.com/MetaCubeX/mihomo) — high-performance multi-protocol proxy and TUN core
- [PRoot](https://github.com/OpenMinis/proot) — unprivileged Linux userland sandbox
- [Shizuku](https://shizuku.rikka.app/) — user-space privilege backend & ADB pairing protocol
- [Sherpa-ONNX](https://github.com/k2-fsa/sherpa-onnx) — on-device streaming speech recognition
