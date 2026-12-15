package ai.sillygirl.db

/**
 * Skills that ship with the app.
 *
 * These are installed automatically by [SkillRepository.ensureBundledSkills],
 * always have the `bundled` source, and cannot be deleted. Their folder ids are
 * reserved: user imports with the same name are given a different id.
 *
 * The content is deliberately kept in Kotlin rather than assets so a bundled
 * upgrade is applied atomically together with its version check.
 */
object BundledSkills {

    const val BROWSER_USE_ID = "browser-use"
    const val USER_ASK_ID = "user-ask"
    const val USER_NOTIFY_ID = "user-notify"
    const val SKILL_CREATOR_ID = "skill-creator"
    const val WEB_REMOTE_ID = "web-remote"
    const val DUAL_PROXY_ID = "dual-proxy"
    const val VD_COORDINATES_ID = "vd-coordinates"

    val ids: Set<String> = setOf(
        BROWSER_USE_ID,
        USER_ASK_ID,
        USER_NOTIFY_ID,
        SKILL_CREATOR_ID,
        WEB_REMOTE_ID,
        DUAL_PROXY_ID,
        VD_COORDINATES_ID,
    )

    data class Definition(
        val id: String,
        val version: String,
        val content: String
    )

    val all: List<Definition> = listOf(
        Definition(BROWSER_USE_ID, "1.2.0", BROWSER_USE),
        Definition(USER_ASK_ID, "1.2.0", USER_ASK),
        Definition(USER_NOTIFY_ID, "1.1.0", USER_NOTIFY),
        Definition(SKILL_CREATOR_ID, "2.1.0", SKILL_CREATOR),
        Definition(WEB_REMOTE_ID, "1.0.0", WEB_REMOTE),
        Definition(DUAL_PROXY_ID, "1.0.0", DUAL_PROXY),
        Definition(VD_COORDINATES_ID, "1.0.0", VD_COORDINATES),
    )

    fun isBundledId(id: String): Boolean = id in ids

    // ── Browser use ─────────────────────────────────────────────────────

    private const val BROWSER_USE = """---
name: 浏览器使用
version: 1.2.0
description: 使用内置浏览器（browser_use）打开网页、搜索、点击、输入、滚动、管理标签/书签/历史和下载文件到虚拟机。主 Agent 优先用本技能，虚拟机脚本或外部 Agent 可用 browser MCP。
---

# 浏览器使用

通过 `action_type=browser_use` 操作应用内置的 WebView 浏览器。它不依赖手机镜像，也不会打开系统浏览器。

## Skill 与 MCP 的选择原则

- **主 Agent 直接操作网页 → 用本 Skill (`browser_use`)**：响应最快，每步自动返回网页截图闭环，支持 `handoff_user` 人工接管，不要在主循环里用 `shell` 调 `minis-mcp-cli`。
- **虚拟机脚本 / 外部 Agent 控制网页 → 用 Browser MCP**：配置位于 `/var/sillygirl/mcp-servers/servers.json`（服务名 `browser`，与当前会话共享 Cookie 和 `/root/Downloads`），供虚拟机内脚本或第三方工具通过 `minis-mcp-cli` 调用。

> 浏览器截图是网页，不是手机屏幕。使用浏览器时不要用 `tap` / `type_text` / `swipe`，改用 `click` / `type` / `scroll`。

## 常用动作

- `navigate` + `url`：打开网页。没有协议时自动补 `https://`；搜索词会打开 Bing。
- `screenshot`：截取当前页面；加 `full_page=true` 可截取整页。
- `get_text` / `get_readable`：读取页面正文；先读再决定点哪里。
- `find_elements`：列出可交互元素及其 CSS selector。
- `click`：使用 `selector`，或最近一次截图中的像素坐标 `coordinate_x` / `coordinate_y`（自动换算）。
- `type`：向 `selector` 输入 `text`；搜索框可再调用 `press_enter`。
- `scroll`：`direction=up/down`，`amount` 为像素。
- `go_back` / `go_forward` / `reload`：页面导航。
- `execute_js`：需要精确取数时执行 JavaScript。
- `wait_for_dom_stable`：等待异步内容加载完成。
- `set_user_agent`：切换 `desktop` / `mobile` 并重新加载页面。

## 工作流程

1. 用 `navigate` 打开目标页，观察返回的截图。
2. 需要文字时用 `get_text`；需要操作时用 `find_elements` 找 selector。
3. 点击或输入后，每一步都会返回新截图；确认页面变化再继续。
4. 长页面用 `scroll`；搜索框可以 `type` 后 `press_enter`。
5. 关键数据用 `note` 记录，最后在 `finish` 的 thought 中给出完整结果。

## 安全边界

- 不要用 `type` 输入密码、短信验证码、支付密码等敏感信息；遇到登录、验证码或支付确认时，用 `handoff_user` 交给用户。用户需要亲自操作时，告诉用户打开“更多功能 → 浏览器”，看到的是同一个页面和会话。
- 提交订单、付款、发送消息、删除数据前先用 `ask_user` 确认。
- Google 登录在 WebView 中会被拒绝；告诉用户在系统浏览器登录，或让用户接管。
- 不绕过验证码、付费墙或访问限制。

## 完成标准

- 页面已显示目标内容，或操作已产生预期结果，再用 `finish`。
- thought 中写出实际读到的内容（例如价格、标题、结论），不要只写“已完成”。
"""

    // ── User interaction ────────────────────────────────────────────────

    private const val USER_ASK = """---
name: 用户交互
version: 1.2.0
description: 在任务中向用户确认或提问：需要用户选择方案、补充信息、授权有风险的操作，或遇到无法自行判断的情况时，使用 ask_user。涉及付款、删除、发送消息、登录验证或意图不明时使用。
---

# 用户交互

`ask_user` 是任务中与用户沟通的主要方式。目标是用最少的问题拿到继续任务所需的信息。

## 什么时候问

- 用户意图不明确，或存在多个合理方案且结果差异很大。
- 缺少只有用户知道的信息（地址、偏好、账号选择、时间安排）。
- 即将执行有风险或不可逆的操作：付款、下单、删除、发送消息、发布内容、修改系统设置。
- 遇到应用内的权限弹窗、指纹/人脸认证、系统确认框，截图里看不全或无法操作。
- 连续尝试失败，需要用户给出新线索。

## 什么时候不要用 ask_user

- 需要用户输入密码、PIN、支付密码、短信验证码：用 `handoff_user`，让用户自己在设备上输入。
- 任务本身不可能完成，或用户明确表示无法提供帮助：用 `fail` 并说明原因。
- 已经能从截图、记忆或技能说明中得到答案：不要重复询问。

## 提问方式

- 需要多块信息时，用 `questions` 一次列出 1-4 个问题；界面会显示成带标签页的卡片，用户逐题选择后统一提交。
- 每个问题必须有简短的 `header`（2-6 字）、完整的 `question` 和 2-5 个 `options`。
- 选项使用 `label` + `description`：label 是短标题，description 是一行补充（价格、日期、推荐理由等）。界面会自动追加“其他”自由输入项。
- 多种答案可以并存时才设 `multiSelect=true`，否则保持单选。
- 需要用户自由填写且没有合理选项时（地址、姓名、具体日期），不要硬造选项，直接留空或使用开放式 `question`，让用户在输入框回答。
- 一次只问当前任务真正需要的信息；不要问“你还有什么要求”这类空泛问题。
- 说明每个选项的后果，尤其是花钱、删除或对外发送的内容。

示例：

- 多问题：`ask_user(questions=[{"header":"地理位置","question":"你要查询哪个城市的天气？","options":[{"label":"杭州","description":"浙江省杭州市"},{"label":"北京","description":"北京市"},{"label":"上海","description":"上海市"}]},{"header":"时间","question":"你要查询哪一天的天气？","options":[{"label":"今天","description":"2026年12月9日"},{"label":"明天","description":"2026年12月10日"},{"label":"后天","description":"2026年12月11日"}]}])`
- 确认风险：`ask_user(question="即将提交订单：2 杯拿铁，共 56 元，使用默认地址。确认提交吗？", options=["确认提交", "取消"])`
- 简单补充信息：`ask_user(question="要查询哪个城市的天气？", options=["北京", "上海", "使用当前位置"])`

## 等待与继续

- 发出问题后停下当前操作，等待用户回答。
- 用户回答后，把答案作为新的约束继续执行；不要再次询问同一件事。
- 用户没有回答或选择跳过时，只执行安全、可撤销的动作；有风险的操作必须停下并说明原因。

## 任务结束

- 在 `finish` 的 thought 中总结用户的选择和最终结果，方便用户确认。
"""

    // ── Skill creator ───────────────────────────────────────────────────

    private const val SKILL_CREATOR = """---
name: 技能创建
version: 2.1.0
description: 创建或更新 Agent 技能（Skill）。当用户想把一套流程、领域知识或工具用法沉淀成可复用技能，或要求修改现有技能时使用。
---

# 技能创建

技能是存放在 `/var/sillygirl/skills/<id>/SKILL.md` 的指令包。模型只在需要时读取正文，因此元数据要清楚，正文要精炼。

## 何时创建技能

- 用户想把重复流程保存下来，例如“以后都按这个步骤做”。
- 需要补充模型不具备的领域知识、公司规范、接口约定。
- 需要把一组脚本、模板或参考资料和说明放在一起。
- 用户明确要求“创建一个技能”“把刚才的做法存成技能”。

## 技能结构

```
<id>/
├── SKILL.md          必需：YAML frontmatter + Markdown 指令
├── scripts/          可选：可执行脚本
├── references/       可选：按需读取的详细资料
└── assets/           可选：输出用的模板、图标等
```

`SKILL.md` 开头必须是 frontmatter：

```
---
name: 技能名称
version: 1.0.0
description: 说明这个技能做什么、什么时候使用。描述是触发技能的主要依据。
---
```

- `name` 用于展示和 `/` 调用；`id` 是目录名，建议使用小写英文和连字符。
- `description` 要写清触发场景和关键词，正文不要重复描述。
- 正文保持精炼，建议不超过 500 行；细节放到 `references/`。

## 创建流程

1. **理解需求**：向用户确认 2–3 个具体使用场景、输入和期望输出。
2. **规划内容**：确定哪些步骤必须写进 SKILL.md，哪些做成脚本或参考资料。
3. **创建目录和文件**：用 `shell` 执行，例如：
   `mkdir -p /var/sillygirl/skills/my-skill && cat > /var/sillygirl/skills/my-skill/SKILL.md <<'EOF' ... EOF`
4. **验证**：确认 frontmatter 能解析、步骤可执行；必要时用真实任务试跑。
5. **迭代**：根据实际使用修改，并在内容变化时提升 `version`。

创建后，进入“技能”页面刷新即可看到新技能；也可以用 `load_skill("my-skill")` 立即加载测试。

## 写作原则

- 用命令式、可执行的步骤，不写空泛介绍。
- 只写模型不知道的信息；默认模型已经很聪明，避免重复常识。
- 优先给简短示例，而不是长篇解释。
- 明确边界：哪些操作需要 `ask_user` 确认，哪些敏感信息必须 `handoff_user`。
- 不要创建 README、CHANGELOG、安装指南等对 Agent 无用的文件。

## 更新现有技能

- 先读取现有 `SKILL.md`，保留仍然有效的内容。
- 只修改需要变化的部分，提升 `version`。
- 如果技能有脚本，更新后重新执行一次验证。
"""

    // ── User notify ─────────────────────────────────────────────────────

    private const val USER_NOTIFY = """---
name: 用户通知
version: 1.1.0
description: 通过多种渠道向用户发送通知、提醒或消息汇总。支持调用已安装的通知/社交 Skill（Webhook、Bark、ntfy、邮件等）、远程 IM（send_remote_im：飞书/Telegram/QQ/钉钉）、本机社交工具（微信、QQ、飞书、钉钉、短信等）以及本地系统通知（notify_user）。
---

# 用户通知

当任务要求“通知我 / 提醒我 / 发消息告诉我”、定时任务汇报结果、或后台监听到需要触达用户的事件时，按以下策略选择最合适的通知渠道。

## 渠道选择顺序

按以下优先级选择渠道；**一旦某个渠道发送成功，直接调用 `finish` 结束，不要再重复通过远程 IM 等其他渠道发送**（除非用户规则明确要求多渠道同时发送）：

1. **优先检查已安装的通知 / 社交 Skill**
   - 先查看系统提示中的已安装技能列表；如果存在与当前需求匹配的技能（例如 Webhook、Bark、ntfy、PushDeer、Server酱、企业微信/钉钉/飞书群机器人、Discord、Slack、邮件等），先调用 `load_skill` 读取说明并按技能步骤执行。
   - **若匹配的 Skill 执行并发送成功，则通知已完成，直接调用 `finish`，不要再调用 `send_remote_im` 发送远程 IM 消息。**
2. **远程 IM 通道（`send_remote_im`）**
   - 仅当**没有匹配的通知 / 社交 Skill 或 Skill 执行失败**（或用户规则明确指定远程 IM）时，如果用户已配对飞书、Telegram、QQ 或钉钉，再调用 `send_remote_im(remote_im_message=..., remote_im_channel=...)`：
     - 指定渠道：`remote_im_channel="feishu"` / `"telegram"` / `"qq"` / `"dingtalk"`；
     - 留空：回到当前 IM 会话渠道（如从 Telegram 发起的任务只回 Telegram）；无会话时发送到所有已配对渠道；
     - `"all"`：向所有已配对渠道广播。
   - 适合后台任务、锁屏/息屏状态或需要快速远程触达的场景，不打断手机前台界面。
3. **本机社交工具（`open_app` / `list_apps` + UI 操作，或 `browser_use`）**
   - 当用户明确指定使用微信、QQ、飞书、钉钉、Telegram、WhatsApp、短信等社交工具通知，或远程 IM 未配对时使用。
   - 先用 `list_apps` / `open_app` 打开目标应用，定位到用户指定的联系人、群聊或“文件传输助手”，输入通知内容后发送。
   - 网页版社交/协作工具可通过 `browser_use` 操作。
4. **脚本与 Webhook（`shell`）**
   - 如果长期记忆（`<memory>`）或技能中保存了 Webhook URL、Bot Token 或推送端点，可直接用 `shell` 执行 `curl` 或脚本发送（例如飞书/钉钉/企业微信/Slack/Discord Webhook、Bark、ntfy）。
5. **本地系统通知（`notify_user`）**
   - 需要在本机通知栏/锁屏弹出提醒时，调用 `notify_user(notify_title=..., notify_message=..., notify_priority="high")`。
   - 可与其他渠道组合使用（例如同时发本地系统通知 + 远程 IM）。

## 内容规范

- 通知正文简明扼要，包含：**来源/主题 + 核心结论或关键数据（时间、金额、验证码、状态）**。
- 如果是一条来电/消息/告警转发，保留发送方和关键上下文，不要丢掉重要细节。

## 安全边界

- 向**用户本人**（已配对远程 IM、本地通知、微信“文件传输助手”、用户规则中明确指定的本人账号/Webhook）发送通知时，可直接执行。
- 若需要以用户身份向**第三方联系人或群聊**发送消息，且用户并未在当前指令或通知规则中明确指定接收人和内容，先调用 `ask_user` 确认接收人与消息正文再发送。
"""

    // ── Web remote control ──────────────────────────────────────────────

    private const val WEB_REMOTE = """---
name: Web 远程控制
version: 1.0.0
description: 开启、关闭或查询 Web 远程桌面与 FRP 内网穿透，并获取所有访问链接（含 FRP 公网地址与局域网/VPN 地址）。当用户要求打开/关闭远程桌面、开启/关闭 FRP、或获取远程访问链接时使用。
---

# Web 远程控制

通过内置工具 `action_type=web_remote` 直接管理手机的 Web 远程桌面和 FRP 内网穿透。**不要**去打开系统设置界面点击开关。

## 动作选择（`web_remote_action`）

- **开启 Web 远程桌面**（“打开远程桌面”“开启 web 远程”“给我远程控制链接”）：
  - 调用 `web_remote(web_remote_action="enable")`。
  - 会启动本地 Web 远程服务（若已配置且启用了 FRP，也会同步启动 FRP 隧道），并返回所有访问链接。
- **关闭 Web 远程桌面**（“关闭远程桌面”“关掉 web 远程”）：
  - 调用 `web_remote(web_remote_action="disable")`。
  - 会同时停止 Web 远程服务与 FRP 隧道。
- **仅开启 FRP 内网穿透**（“打开 frp”“开启内网穿透”“我要在公网访问”）：
  - 调用 `web_remote(web_remote_action="enable_frp")`。
  - 若 Web 远程尚未启动，会自动一并开启并返回所有访问链接；若未配置 FRP 服务器地址，工具会返回错误提示，此时请告知用户先在“设置 → Web 远程桌面 → FRP 内网穿透”中填写服务器地址与端口。
- **仅关闭 FRP 内网穿透**（“关闭 frp”“关掉内网穿透”“只保留局域网访问”）：
  - 调用 `web_remote(web_remote_action="disable_frp")`。
  - 仅停止 FRP 隧道，保留本地局域网/VPN 的 Web 远程访问。
- **查询状态与访问链接**（“远程桌面开了吗”“把访问链接发给我”“查看远程地址”）：
  - 调用 `web_remote(web_remote_action="status")`。

## 回复要求

- 调用 `web_remote` 后，在 `finish(reply=...)` 中明确告知当前状态（Web 远程与 FRP 隧道是否运行），并原样附上返回的全部可用访问链接（含 `token` 参数）。
- 如果用户是通过远程 IM（飞书 / Telegram / QQ / 钉钉）下达的指令，直接把状态和访问链接作为最终回复返回即可（IM 通道会自动回复给用户）；不要编造任何未在工具返回结果中出现的 IP、端口或 token。
"""

    // ── Dual-protocol proxy control ─────────────────────────────────────

    private const val DUAL_PROXY = """---
name: 双协议代理控制
version: 1.0.0
description: 控制手机内置的双协议代理（OpenVPN/Mesh + Clash/mihomo VPN）：查询状态、开启、关闭、暂停、恢复、热重载、开关 Debug 日志、读取/清空 Debug 日志、列出配置、切换策略组节点、切换路由模式及测速。当用户要求操作代理/VPN 或排查代理日志时使用。
---

# 双协议代理控制

通过内置工具 `action_type=proxy` 直接管理双协议代理。**不要**去打开设置页面点击按钮。

## 常用动作（`proxy_action`）

- **查询状态**：`proxy(proxy_action="status")` — 查看连接状态（connected / connecting / paused / disconnected / error）、OpenVPN 与 Clash 双轨状态、内网 IP、实时网速、路由模式、Debug 日志开关和策略组。
- **开启 / 恢复代理**：`proxy(proxy_action="start")` 或 `proxy(proxy_action="resume")` — 启动或从暂停状态恢复双协议 VPN。若系统尚未授予 VPN 权限或未选择任何配置，工具会返回明确提示。
- **暂停代理**：`proxy(proxy_action="pause")` — 临时暂停代理（释放 TUN 并标记为 `paused`，保留当前配置与自动重连抑制），后续可用 `resume` 或 `start` 恢复。
- **关闭代理**：`proxy(proxy_action="stop")` — 完全断开双协议代理（状态变为 `disconnected`）。
- **热重载配置**：`proxy(proxy_action="reload")` — 在不中断 VPN 通道的情况下热重载 mihomo 配置。
- **Debug 日志**：
  - 开启 Debug：`proxy(proxy_action="enable_debug")`（已连接时立即生效）。
  - 关闭 Debug：`proxy(proxy_action="disable_debug")`。
  - 获取 Debug 日志：`proxy(proxy_action="get_logs", proxy_log_lines=150)`（默认 120 行，最大 500 行）。
  - 清空日志：`proxy(proxy_action="clear_logs")`。
- **配置与策略组**：
  - 列出全部配置与实时策略组：`proxy(proxy_action="list_profiles")`。
  - 切换策略组节点：`proxy(proxy_action="select_group", proxy_group="组名", proxy_node="节点名")`。
  - 切换路由模式：`proxy(proxy_action="set_routing_mode", proxy_routing_mode="parallel" | "chain_ovpn_over_proxy" | "chain_proxy_over_ovpn")`。
  - 测试延迟：`proxy(proxy_action="test_delay")`（可选 `proxy_group` 或 `proxy_node`）。

## 排查建议

- 当用户要求排查代理连接问题时，建议顺序：`status` → 若 Debug 未开启则 `enable_debug` → 复现或等待片刻 → `get_logs` 读取日志并分析报错原因，不要编造日志内容。
"""

    // ── Virtual display coordinate grid ─────────────────────────────────

    private const val VD_COORDINATES = """---
name: 虚拟桌面坐标标记
version: 1.0.0
description: 为虚拟桌面截图叠加像素坐标网格、边缘标尺和交叉点坐标标签，辅助精准定位点击坐标。当界面缺少 UI 元素树（如游戏、WebView、Flutter、自定义图标）或点击偏离目标时使用。
---

# 虚拟桌面坐标标记

启用本技能后，系统会自动在每帧**虚拟桌面截图**上叠加青色像素坐标网格、顶部/左侧标尺刻度以及交叉点 `x,y` 标签。

## 坐标系说明

- 所有网格数字和 `x,y` 标签均为**虚拟桌面原始像素坐标**（`(0,0)` 为左上角，向右 `x` 增大，向下 `y` 增大）。
- **直接将读出的 `(x, y)` 传给 `tap(x, y)`**，不要做 0–1000 归一化，也不要按物理机屏幕分辨率换算。

## 精确定位步骤

1. **有 UI 元素列表时优先用 `center=(cx,cy)`**：如果当前步骤提供了元素列表与 `[id]` 编号框，直接使用目标元素的 `center=(cx,cy)`。
2. **无元素列表或元素未覆盖时，用坐标网格读数**：
   - 找到离目标最近的主网格交叉点圆点及其 `x,y` 标签（或顶部/左侧边缘标尺刻度）。
   - 借助主网格线之间的次级网格线（等分辅助线），估算目标中心相对该交叉点的像素偏移 `(Δx, Δy)`，相加即得点击坐标。
3. **结合红色虚拟鼠标指针纠偏**：
   - 截图中红色鼠标指针标记了上一次 `tap(x, y)` 的实际落点。
   - 若上一次点击未命中目标，观察红色指针与目标之间的网格距离，直接在原坐标上做增量修正（例如指针在目标左侧半格约 50px，则下次 `x + 50`）。

## 适用边界

- 仅作用于**虚拟桌面截图**；使用 `browser_use` 操作内置网页时，仍使用 `selector` 或网页截图自身的 `coordinate_x` / `coordinate_y`。
- 如不需要截图网格辅助，可在「技能」页面关闭「虚拟桌面坐标标记」。
"""
}
