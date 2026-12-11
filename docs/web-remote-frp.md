# Web 远程桌面与 FRP 内网穿透部署指南

傻妞内置了 noVNC 风格的 **Web 远程桌面**（默认监听 `0.0.0.0:6080`，覆盖局域网与 VPN 网卡），支持在任意浏览器中查看并操控手机的虚拟桌面。

根据网络环境，有三种远程访问方式：
1. **局域网直连**：手机与电脑在同一 Wi-Fi 下直接访问。
2. **异地组网 / VPN 直连（无需 FRP，推荐）**：使用 OpenVPN、Tailscale、WireGuard、ZeroTier 等组网直连，**已实测 OpenVPN 完全可用**。
3. **FRP 内网穿透**：通过一台带公网 IP 的服务器（VPS）将 Web 远程桌面映射到公网。

---

## 一、免 FRP 方案：异地组网 / VPN（实测 OpenVPN 可用）

如果你已经有异地组网或自建 VPN，**不需要部署 FRP**：

- **已实测**：**OpenVPN** 可正常访问，Tailscale / WireGuard / ZeroTier 等同理。
- **使用方法**：
  1. 手机和访问端（电脑 / 另一台手机）接入同一个 VPN / 异地组网。
  2. 在手机上打开 **设置 → Web 远程桌面 → 启用 Web 远程**。
  3. 点击 **访问地址**，选择 VPN 网卡对应的 IP 地址（或扫码），直接在浏览器打开即可。
- **优势**：无需公网暴露端口，流量自带 VPN 加密，配置最简单。

---

## 二、使用 Docker 部署 FRP 服务端（frps）

如果你希望在任意外网环境直接通过浏览器访问，可以在公网 VPS 上部署 `frps`。

### 1. 创建配置文件

在服务器上创建目录与配置文件 `/root/frps/frps.toml`：

```bash
mkdir -p /root/frps
```

将以下内容写入 `/root/frps/frps.toml`（请自行替换其中的密码与端口）：

```toml
bindAddr = "0.0.0.0"
bindPort = 34984
auth.token = "替换为你的强密码Token"

webServer.addr = "0.0.0.0"
webServer.port = 46545
webServer.user = "替换为后台用户名"
webServer.password = "替换为后台密码"
```

> **配置项说明**：
> - `bindPort`：`frps` 服务端监听端口，需与手机端填写的 **服务器端口** 一致（示例为 `34984`，可自定义）。
> - `auth.token`：客户端认证密钥，请替换为高强度随机字符串，需与手机端 **认证密码 (Token)** 一致。
> - `webServer.*`：可选的 frps Dashboard 管理面板配置；如不需要网页后台，可删除这 4 行。

### 2. 启动 frps 容器

```bash
docker run --restart=always --network host -d \
  -v /root/frps/frps.toml:/etc/frp/frps.toml \
  --name frps \
  snowdreamtech/frps:latest
```

查看运行日志确认启动成功：

```bash
docker logs -f frps
```

### 3. 放行防火墙 / 云服务器安全组端口

在云服务器安全组与系统防火墙（`ufw` / `firewalld`）中放行以下 TCP 端口：

| 端口 | 协议 | 用途 |
|---|---|---|
| `34984`（`bindPort`） | TCP | 供手机内置 `frpc` 连接服务端 |
| `16080`（默认远程映射端口） | TCP | 供浏览器公网访问 Web 远程桌面（与手机端“远程映射端口”一致） |
| `46545`（`webServer.port`，可选） | TCP | 访问 frps 管理后台（不需要外网查看时建议不放行） |

---

## 三、手机端（傻妞 App）配置 FRP

1. 打开 **设置 → Web 远程桌面 → FRP 内网穿透**。
2. 按服务端配置填写各项参数：
   - **服务器地址**：公网 VPS 的 IP 或域名
   - **服务器端口**：`34984`（对应 `frps.toml` 中的 `bindPort`）
   - **认证密码 (Token)**：对应 `frps.toml` 中的 `auth.token`
   - **远程映射端口**：例如 `16080`（需确保服务器已放行该端口）
   - **代理名称**：默认 `sillygirl-web`（同一 `frps` 下连接多台手机时每台需唯一）
   - **启用 TLS 加密**：按需开启
   - **启用 WSS**：按需开启（将 `frpc` 传输协议设为 `transport.protocol = "wss"`，适用于服务端通过 Nginx / Caddy / Cloudflare 等反向代理暴露 WSS 的场景）
3. 点击 **测试连通性**，确认 TCP 延迟与 FRP 认证握手全部通过。
4. 开启 **启用 FRP 穿透**，并返回上一级开启 **启用 Web 远程**。
5. 点击 **访问地址** 选择公网地址（`http://<服务器地址>:<远程映射端口>/?token=...`）复制到浏览器或扫码即可远程控制。

---

## 四、安全机制与 AI 快捷操控

- **密码输错 5 次自动关闭**：为防止公网暴露时的暴力破解，如果远程桌面密码 / 访问令牌**连续输入错误 5 次**，系统会**自动关闭 Web 远程桌面**，需要重新开启后方可继续访问。
- **支持通过 AI 开启/管理远程桌面与 FRP**：傻妞的 **AI 具备直接操作 Web 远程桌面与 FRP 内网穿透的能力**。你可以直接在 App 内或通过飞书 / Telegram / QQ 等远程 IM 对 AI 说（例如"帮我开启远程桌面和 FRP 并把链接发给我"），由 AI 按需开启或关闭，无需手动操作设置，也无需让远程桌面长期保持开启。
- **妥善保管访问链接**：访问 URL 中的 `token` 拥有虚拟桌面完整控制权；若疑似泄露，可在 **Web 远程桌面 → 重新生成访问令牌** 中立即作废旧链接。
- **防爆破保护**：服务端内置鉴权锁定机制，连续错误令牌超过 5 次将自动关闭 Web 远程桌面并发送通知。
- **加密传输**：公网长期使用建议优先采用 **异地组网（OpenVPN / Tailscale / WireGuard）**，或使用 Nginx / Caddy 为 FRP 映射端口套一层 HTTPS/WSS 反向代理。
