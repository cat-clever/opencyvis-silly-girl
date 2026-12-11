package ai.sillygirl.proxy

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.switchmaterial.SwitchMaterial
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import ai.sillygirl.BaseActivity
import ai.sillygirl.R
import ai.sillygirl.db.ProxyProfileEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Independent Proxy node pool management: import share links (vless/trojan/vmess/ss/hysteria2,
 * batch or Base64 subscription) or Clash/mihomo YAML files; export single/batch share URIs,
 * QR codes, or standalone mihomo YAML.
 */
class ProxyManageActivity : BaseActivity() {

    companion object {
        const val EXTRA_CREATE_MESH_TYPE = "create_mesh_type"
    }

    private lateinit var repository: ProxyRepository
    private lateinit var adapter: ProxyNodeAdapter
    private lateinit var emptyView: TextView
    private var currentList: List<ProxyProfileEntity> = emptyList()
    private var pendingExportContent: String? = null

    private val importYamlLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val content = readTextFromUri(uri)
            if (content.isNullOrBlank()) {
                toast("无法读取 YAML 文件")
                return@registerForActivityResult
            }
            importRawText(content)
        }
    }

    private val exportYamlLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/yaml")
    ) { uri ->
        val content = pendingExportContent
        pendingExportContent = null
        if (uri != null && content != null) {
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(content.toByteArray(Charsets.UTF_8))
                        }
                    }.isSuccess
                }
                toast(if (ok) getString(R.string.proxy_exported_toast) else "导出失败")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_proxy_pool)

        repository = ProxyRepository(this)
        findViewById<TextView>(R.id.text_title).setText(R.string.proxy_nodes_manage_title)
        emptyView = findViewById<TextView>(R.id.text_empty).apply {
            setText(R.string.proxy_nodes_empty)
        }

        val exportBatchBtn = findViewById<View>(R.id.btn_export_batch)
        exportBatchBtn.visibility = View.VISIBLE
        exportBatchBtn.setOnClickListener { showBatchExportMenu() }

        adapter = ProxyNodeAdapter(
            onClick = { showNodeActions(it) },
            onLongClick = { showNodeActions(it) },
        )
        findViewById<RecyclerView>(R.id.recycler_profiles).apply {
            layoutManager = LinearLayoutManager(this@ProxyManageActivity)
            adapter = this@ProxyManageActivity.adapter
        }

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<View>(R.id.btn_add).setOnClickListener { showImportMenu() }

        when (intent?.getStringExtra(EXTRA_CREATE_MESH_TYPE)?.lowercase()) {
            "easytier" -> showCreateEasyTierDialog()
            "tailscale" -> showCreateTailscaleDialog()
            "zerotier" -> showCreateZeroTierDialog()
        }
    }

    override fun onResume() {
        super.onResume()
        loadProfiles()
    }

    private fun loadProfiles() {
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) { repository.getAllProxyProfiles() }
            currentList = list
            val sel = repository.preferences.current()
            val activeId = sel.selectedProxyId ?: sel.selectedMeshProfileId
            adapter.submit(list, activeId)
            emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun showImportMenu() {
        val options = arrayOf(
            "手动添加代理节点（v2rayNG 风格表单）",
            getString(R.string.proxy_nodes_import_uri),
            getString(R.string.proxy_nodes_import_yaml),
            "新建 EasyTier 组网配置",
            "新建 Tailscale 组网配置",
            "新建 ZeroTier 组网配置",
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.proxy_nodes_manage_title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showManualAddProtocolPicker()
                    1 -> showPasteUriDialog()
                    2 -> importYamlLauncher.launch(arrayOf("*/*"))
                    3 -> showCreateEasyTierDialog()
                    4 -> showCreateTailscaleDialog()
                    5 -> showCreateZeroTierDialog()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showManualAddProtocolPicker() {
        val protocols = listOf(
            "VLESS" to "vless",
            "VMess" to "vmess",
            "Trojan" to "trojan",
            "Shadowsocks (SS)" to "ss",
            "Hysteria2" to "hysteria2",
            "WireGuard" to "wireguard",
            "SOCKS5" to "socks5",
            "HTTP" to "http",
        )
        AlertDialog.Builder(this)
            .setTitle("选择节点协议")
            .setItems(protocols.map { it.first }.toTypedArray()) { _, which ->
                showV2rayNgNodeEditor(protocols[which].second, existing = null)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun createLabeledField(
        container: LinearLayout,
        label: String,
        hintText: String,
        initial: String = "",
        password: Boolean = false,
    ): EditText {
        val tv = TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(getColor(R.color.settings_summary))
            setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0, 0)
        }
        val et = EditText(this).apply {
            hint = hintText
            setSingleLine(true)
            inputType = if (password) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT
            }
            setText(initial)
        }
        container.addView(tv)
        container.addView(et)
        return et
    }

    private fun saveMeshProfile(profile: ProxyProfileEntity) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { repository.saveProxyProfile(profile) }
            repository.preferences.setSelectedMeshProfileId(profile.id)
            loadProfiles()
            if (VpnStatusStore.read(this@ProxyManageActivity).state == VpnConnectionState.CONNECTED) {
                DualProxyVpnService.reload(this@ProxyManageActivity)
            }
            toast("已保存并设为当前内网隧道：${profile.name}")
        }
    }

    private fun showCreateEasyTierDialog() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val nameInput = createLabeledField(container, "配置名称", "EasyTier 内网", "EasyTier")
        val netNameInput = createLabeledField(container, "网络名 (network-name)", "必填，例如 my-net")
        val netSecretInput = createLabeledField(container, "网络密钥 (network-secret)", "必填", password = true)
        val peersInput = createLabeledField(
            container,
            "引导节点 (peers，逗号分隔)",
            "tcp://public.easytier.cn:11010",
            "tcp://public.easytier.cn:11010",
        )
        val ipv4Input = createLabeledField(container, "虚拟 IPv4 (留空则自动 DHCP)", "例如 10.144.144.2")
        val hostnameInput = createLabeledField(container, "主机名 (hostname，可选)", "sillygirl-android")

        AlertDialog.Builder(this)
            .setTitle("新建 EasyTier 组网")
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(R.string.proxy_action_save) { _, _ ->
                val name = nameInput.text.toString().trim().ifEmpty { "EasyTier" }
                val netName = netNameInput.text.toString().trim()
                val netSecret = netSecretInput.text.toString().trim()
                val peers = peersInput.text.toString()
                    .split(',', '\n', ';')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                val ipv4 = ipv4Input.text.toString().trim()
                val hostname = hostnameInput.text.toString().trim()
                if (netName.isEmpty()) {
                    toast("请填写网络名 (network-name)")
                    return@setPositiveButton
                }
                val id = java.util.UUID.randomUUID().toString()
                val sb = StringBuilder()
                sb.appendLine("name: ${OvpnExporter.yamlQuote(name)}")
                sb.appendLine("type: easytier")
                sb.appendLine("network-name: ${OvpnExporter.yamlQuote(netName)}")
                if (netSecret.isNotEmpty()) sb.appendLine("network-secret: ${OvpnExporter.yamlQuote(netSecret)}")
                if (hostname.isNotEmpty()) sb.appendLine("hostname: ${OvpnExporter.yamlQuote(hostname)}")
                if (ipv4.isNotEmpty()) {
                    sb.appendLine("ipv4: ${OvpnExporter.yamlQuote(ipv4)}")
                    sb.appendLine("dhcp: false")
                } else {
                    sb.appendLine("dhcp: true")
                }
                if (peers.isNotEmpty()) {
                    sb.appendLine("peers:")
                    peers.forEach { p -> sb.appendLine("  - ${OvpnExporter.yamlQuote(p)}") }
                }
                sb.appendLine("udp: true")
                val now = System.currentTimeMillis()
                saveMeshProfile(
                    ProxyProfileEntity(
                        id = id,
                        name = name,
                        type = "easytier",
                        server = netName,
                        port = 0,
                        yamlSnippet = sb.toString().trimEnd(),
                        rawShareUri = null,
                        createdAt = now,
                        updatedAt = now,
                    )
                )
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showCreateTailscaleDialog() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val nameInput = createLabeledField(container, "配置名称", "Tailscale", "Tailscale")
        val authKeyInput = createLabeledField(container, "预授权密钥 (auth-key)", "tskey-auth-...", password = true)
        val hostnameInput = createLabeledField(container, "主机名 (hostname，可选)", "sillygirl-android")
        val controlUrlInput = createLabeledField(container, "控制服务器 (control-url，Headscale 可填，官方留空)", "https://controlplane.tailscale.com")
        val exitNodeInput = createLabeledField(container, "Exit Node (可选)", "留空仅访问内网")

        AlertDialog.Builder(this)
            .setTitle("新建 Tailscale 组网")
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(R.string.proxy_action_save) { _, _ ->
                val name = nameInput.text.toString().trim().ifEmpty { "Tailscale" }
                val authKey = authKeyInput.text.toString().trim()
                val hostname = hostnameInput.text.toString().trim()
                val controlUrl = controlUrlInput.text.toString().trim()
                val exitNode = exitNodeInput.text.toString().trim()
                if (authKey.isEmpty()) {
                    toast("请填写 Tailscale auth-key")
                    return@setPositiveButton
                }
                val id = java.util.UUID.randomUUID().toString()
                val sb = StringBuilder()
                sb.appendLine("name: ${OvpnExporter.yamlQuote(name)}")
                sb.appendLine("type: tailscale")
                sb.appendLine("auth-key: ${OvpnExporter.yamlQuote(authKey)}")
                if (hostname.isNotEmpty()) sb.appendLine("hostname: ${OvpnExporter.yamlQuote(hostname)}")
                if (controlUrl.isNotEmpty()) sb.appendLine("control-url: ${OvpnExporter.yamlQuote(controlUrl)}")
                if (exitNode.isNotEmpty()) sb.appendLine("exit-node: ${OvpnExporter.yamlQuote(exitNode)}")
                sb.appendLine("accept-routes: true")
                sb.appendLine("ephemeral: false")
                sb.appendLine("udp: true")
                val now = System.currentTimeMillis()
                saveMeshProfile(
                    ProxyProfileEntity(
                        id = id,
                        name = name,
                        type = "tailscale",
                        server = controlUrl.ifEmpty { "tailscale" },
                        port = 0,
                        yamlSnippet = sb.toString().trimEnd(),
                        rawShareUri = null,
                        createdAt = now,
                        updatedAt = now,
                    )
                )
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showCreateZeroTierDialog() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val nameInput = createLabeledField(container, "配置名称", "ZeroTier", "ZeroTier")
        val networkInput = createLabeledField(container, "Network ID (16 位十六进制)", "例如 8056c2e21c000001")
        val secretInput = createLabeledField(container, "Identity Secret (可选，留空自动生成)", "", password = true)
        val planetInput = createLabeledField(container, "自定义 Planet (可选)", "留空使用官方 Planet")

        AlertDialog.Builder(this)
            .setTitle("新建 ZeroTier 组网")
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(R.string.proxy_action_save) { _, _ ->
                val name = nameInput.text.toString().trim().ifEmpty { "ZeroTier" }
                val network = networkInput.text.toString().trim()
                val secret = secretInput.text.toString().trim()
                val planet = planetInput.text.toString().trim()
                if (network.isEmpty()) {
                    toast("请填写 ZeroTier Network ID")
                    return@setPositiveButton
                }
                val id = java.util.UUID.randomUUID().toString()
                val sb = StringBuilder()
                sb.appendLine("name: ${OvpnExporter.yamlQuote(name)}")
                sb.appendLine("type: zerotier")
                sb.appendLine("network: ${OvpnExporter.yamlQuote(network)}")
                if (secret.isNotEmpty()) sb.appendLine("identity-secret: ${OvpnExporter.yamlQuote(secret)}")
                if (planet.isNotEmpty()) sb.appendLine("planet: ${OvpnExporter.yamlQuote(planet)}")
                sb.appendLine("udp: true")
                val now = System.currentTimeMillis()
                saveMeshProfile(
                    ProxyProfileEntity(
                        id = id,
                        name = name,
                        type = "zerotier",
                        server = network,
                        port = 0,
                        yamlSnippet = sb.toString().trimEnd(),
                        rawShareUri = null,
                        createdAt = now,
                        updatedAt = now,
                    )
                )
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showPasteUriDialog() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val input = EditText(this).apply {
            hint = "粘贴 vless:// / trojan:// / vmess:// / ss:// / hysteria2://（支持多行或 Base64 订阅）"
            minLines = 5
            maxLines = 12
            setPadding(pad, pad, pad, pad)
        }

        // Pre-fill from clipboard if it looks like a proxy URI
        val cm = getSystemService(ClipboardManager::class.java)
        val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        if (clip.startsWith("vless://", true) ||
            clip.startsWith("trojan://", true) ||
            clip.startsWith("vmess://", true) ||
            clip.startsWith("ss://", true) ||
            clip.startsWith("hysteria2://", true) ||
            clip.startsWith("hy2://", true)
        ) {
            input.setText(clip)
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.proxy_nodes_import_uri)
            .setView(ScrollView(this).apply { addView(input) })
            .setPositiveButton(android.R.string.ok) { _, _ ->
                importRawText(input.text.toString())
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun importRawText(raw: String) {
        val parsed = ProxyUriParser.parseAuto(raw)
        if (parsed.profiles.isEmpty()) {
            val msg = parsed.errors.joinToString("\n").ifBlank { "未解析到有效节点" }
            AlertDialog.Builder(this)
                .setTitle("导入失败")
                .setMessage(msg)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }

        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                repository.saveProxyProfiles(parsed.profiles)
            }
            if (repository.preferences.current().selectedProxyId == null) {
                repository.preferences.setSelectedProxyId(parsed.profiles.first().id)
            }
            loadProfiles()
            val msg = buildString {
                append(getString(R.string.proxy_imported_count, parsed.profiles.size))
                if (parsed.errors.isNotEmpty()) {
                    append("（跳过 ${parsed.errors.size} 条无效项）")
                }
            }
            toast(msg)
        }
    }

    private fun showBatchExportMenu() {
        if (currentList.isEmpty()) {
            toast("暂无可导出的代理节点")
            return
        }
        val options = arrayOf(
            getString(R.string.proxy_nodes_export_all_uri),
            getString(R.string.proxy_nodes_export_all_yaml),
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.proxy_nodes_manage_title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val uris = ProxyExporter.exportShareUris(currentList)
                        if (uris.isBlank()) {
                            toast(getString(R.string.proxy_nodes_no_uri))
                        } else {
                            copyToClipboard("proxy_uris", uris)
                        }
                    }
                    1 -> {
                        pendingExportContent = ProxyExporter.exportToMihomoYaml(currentList)
                        exportYamlLauncher.launch("sillygirl-proxies.yaml")
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showNodeActions(profile: ProxyProfileEntity) {
        val isMesh = profile.type.lowercase() in ProxyRepository.MESH_TYPES
        val options = if (isMesh) {
            arrayOf(
                "设为内网隧道（与代理并行）",
                "设为外网代理节点",
                getString(R.string.proxy_nodes_edit),
                getString(R.string.proxy_nodes_export_yaml),
                getString(R.string.proxy_action_delete),
            )
        } else {
            arrayOf(
                getString(R.string.proxy_action_select_active),
                getString(R.string.proxy_nodes_edit),
                getString(R.string.proxy_nodes_copy_uri),
                getString(R.string.proxy_nodes_show_qr),
                getString(R.string.proxy_nodes_export_yaml),
                getString(R.string.proxy_action_delete),
            )
        }
        AlertDialog.Builder(this)
            .setTitle(profile.name)
            .setItems(options) { _, which ->
                if (isMesh) {
                    when (which) {
                        0 -> {
                            repository.preferences.setSelectedMeshProfileId(profile.id)
                            loadProfiles()
                            if (VpnStatusStore.read(this).state == VpnConnectionState.CONNECTED) {
                                DualProxyVpnService.reload(this)
                                toast(getString(R.string.proxy_reloaded_toast))
                            }
                        }
                        1 -> {
                            repository.preferences.setSelectedProxyId(profile.id)
                            loadProfiles()
                            if (VpnStatusStore.read(this).state == VpnConnectionState.CONNECTED) {
                                DualProxyVpnService.reload(this)
                                toast(getString(R.string.proxy_reloaded_toast))
                            }
                        }
                        2 -> showEditNodeDialog(profile)
                        3 -> {
                            pendingExportContent = ProxyExporter.exportToMihomoYaml(listOf(profile))
                            exportYamlLauncher.launch("${profile.name}.yaml")
                        }
                        4 -> confirmDelete(profile)
                    }
                    return@setItems
                }
                when (which) {
                    0 -> {
                        repository.preferences.setSelectedProxyId(profile.id)
                        loadProfiles()
                        if (VpnStatusStore.read(this).state == VpnConnectionState.CONNECTED) {
                            DualProxyVpnService.reload(this)
                            toast(getString(R.string.proxy_reloaded_toast))
                        }
                    }
                    1 -> {
                        val t = profile.type.lowercase()
                        if (t in setOf("vless", "vmess", "trojan", "ss", "hysteria2", "wireguard", "socks5", "http")) {
                            showV2rayNgNodeEditor(t, existing = profile)
                        } else {
                            showEditNodeDialog(profile)
                        }
                    }
                    2 -> {
                        val uri = profile.rawShareUri
                        if (uri.isNullOrBlank()) {
                            toast(getString(R.string.proxy_nodes_no_uri))
                        } else {
                            copyToClipboard(profile.name, uri)
                        }
                    }
                    3 -> {
                        val uri = profile.rawShareUri
                        if (uri.isNullOrBlank()) {
                            toast(getString(R.string.proxy_nodes_no_uri))
                        } else {
                            showQrDialog(profile.name, uri)
                        }
                    }
                    4 -> {
                        pendingExportContent = ProxyExporter.exportToMihomoYaml(listOf(profile))
                        val safeName = profile.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "proxy" }
                        exportYamlLauncher.launch("$safeName.yaml")
                    }
                    5 -> confirmDelete(profile)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * v2rayNG-style structured form for creating or editing a proxy node
     * (VLESS / VMess / Trojan / SS / Hysteria2 / WireGuard / SOCKS5 / HTTP).
     */
    private fun showV2rayNgNodeEditor(protocolType: String, existing: ProxyProfileEntity?) {
        val proto = protocolType.lowercase()
        val flat = existing?.let { flattenYamlToFields(it.yamlSnippet).toMap() }.orEmpty()
        fun field(vararg keys: String): String {
            for (k in keys) {
                flat.entries.firstOrNull { it.key.equals(k, ignoreCase = true) }?.value?.let { v ->
                    if (v.isNotBlank()) return v
                }
            }
            return ""
        }

        val dp = resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }

        fun addSection(title: String) {
            container.addView(
                TextView(this).apply {
                    text = title
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(getColor(R.color.settings_accent))
                    setPadding(0, (14 * dp).toInt(), 0, (4 * dp).toInt())
                }
            )
        }

        fun addField(
            parent: LinearLayout,
            label: String,
            hintText: String,
            initial: String = "",
            number: Boolean = false,
        ): EditText {
            parent.addView(
                TextView(this).apply {
                    text = label
                    textSize = 12f
                    setTextColor(getColor(R.color.settings_summary))
                    setPadding(0, (6 * dp).toInt(), 0, 0)
                }
            )
            val et = EditText(this).apply {
                hint = hintText
                setSingleLine(true)
                inputType = if (number) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT
                setText(initial)
            }
            parent.addView(et)
            return et
        }

        fun addSpinner(parent: LinearLayout, label: String, options: List<String>, current: String): Spinner {
            parent.addView(
                TextView(this).apply {
                    text = label
                    textSize = 12f
                    setTextColor(getColor(R.color.settings_summary))
                    setPadding(0, (8 * dp).toInt(), 0, 0)
                }
            )
            val sp = Spinner(this).apply {
                adapter = ArrayAdapter(this@ProxyManageActivity, android.R.layout.simple_spinner_dropdown_item, options)
                val idx = options.indexOfFirst { it.equals(current, ignoreCase = true) }.coerceAtLeast(0)
                setSelection(idx)
            }
            parent.addView(sp)
            return sp
        }

        fun addSwitch(parent: LinearLayout, label: String, checked: Boolean): SwitchMaterial {
            val sw = SwitchMaterial(this).apply {
                text = label
                isChecked = checked
                setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
            }
            parent.addView(sw)
            return sw
        }

        // 1. Base section
        addSection("基础信息 (${proto.uppercase()})")
        val nameInput = addField(container, "别名 (remarks)", "例如 香港节点-01", existing?.name ?: proto.uppercase())
        val serverInput = addField(container, "服务器地址 (address)", "example.com 或 IP", existing?.server ?: field("server"))
        val defaultPort = when (proto) {
            "ss" -> "8388"
            "socks5" -> "1080"
            "http" -> "8080"
            "wireguard" -> "51820"
            else -> "443"
        }
        val portInput = addField(
            container,
            "端口 (port)",
            defaultPort,
            existing?.port?.takeIf { it > 0 }?.toString() ?: field("port").ifBlank { defaultPort },
            number = true,
        )

        // 2. Protocol Auth section
        addSection("协议认证")
        var uuidInput: EditText? = null
        var flowSpinner: Spinner? = null
        var alterIdInput: EditText? = null
        var cipherSpinner: Spinner? = null
        var passwordInput: EditText? = null
        var usernameInput: EditText? = null
        var obfsSpinner: Spinner? = null
        var obfsPwdInput: EditText? = null
        var upInput: EditText? = null
        var downInput: EditText? = null
        var wgIpInput: EditText? = null
        var wgPrivKeyInput: EditText? = null
        var wgPubKeyInput: EditText? = null
        var wgPskInput: EditText? = null
        var wgMtuInput: EditText? = null

        when (proto) {
            "vless" -> {
                uuidInput = addField(container, "用户 ID (UUID)", "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx", field("uuid"))
                flowSpinner = addSpinner(container, "流控 (flow)", listOf("", "xtls-rprx-vision"), field("flow"))
            }
            "vmess" -> {
                uuidInput = addField(container, "用户 ID (UUID)", "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx", field("uuid"))
                alterIdInput = addField(container, "额外 ID (alterId)", "0", field("alterId").ifBlank { "0" }, number = true)
                cipherSpinner = addSpinner(
                    container,
                    "加密方式 (cipher)",
                    listOf("auto", "aes-128-gcm", "chacha20-poly1305", "none", "zero"),
                    field("cipher").ifBlank { "auto" },
                )
            }
            "trojan" -> {
                passwordInput = addField(container, "密码 (password)", "必填", field("password"))
            }
            "ss" -> {
                cipherSpinner = addSpinner(
                    container,
                    "加密方式 (cipher)",
                    listOf(
                        "aes-256-gcm",
                        "aes-128-gcm",
                        "chacha20-ietf-poly1305",
                        "2022-blake3-aes-128-gcm",
                        "2022-blake3-aes-256-gcm",
                        "2022-blake3-chacha20-poly1305",
                    ),
                    field("cipher").ifBlank { "aes-256-gcm" },
                )
                passwordInput = addField(container, "密码 (password)", "必填", field("password"))
            }
            "hysteria2" -> {
                passwordInput = addField(container, "密码 (password)", "必填", field("password"))
                obfsSpinner = addSpinner(container, "混淆 (obfs)", listOf("", "salamander"), field("obfs"))
                obfsPwdInput = addField(container, "混淆密码 (obfs-password)", "可选", field("obfs-password"))
                upInput = addField(container, "上行带宽 (up，可选)", "例如 50 Mbps", field("up"))
                downInput = addField(container, "下行带宽 (down，可选)", "例如 200 Mbps", field("down"))
            }
            "socks5", "http" -> {
                usernameInput = addField(container, "用户名 (username，可选)", "可选", field("username"))
                passwordInput = addField(container, "密码 (password，可选)", "可选", field("password"))
            }
            "wireguard" -> {
                wgIpInput = addField(container, "本机虚拟 IP (ip)", "例如 10.0.0.2", field("ip"))
                wgPrivKeyInput = addField(container, "私钥 (private-key)", "Base64 私钥", field("private-key"))
                wgPubKeyInput = addField(container, "服务端公钥 (public-key)", "Base64 公钥", field("public-key"))
                wgPskInput = addField(container, "预共享密钥 (preshared-key，可选)", "可选", field("preshared-key"))
                wgMtuInput = addField(container, "MTU (可选)", "1420", field("mtu"), number = true)
            }
        }

        // 3. Transport section (for vless / vmess / trojan)
        val hasTransport = proto in setOf("vless", "vmess", "trojan")
        var networkSpinner: Spinner? = null
        var hostInput: EditText? = null
        var pathInput: EditText? = null
        var xhttpModeSpinner: Spinner? = null
        var transportDetailBox: LinearLayout? = null
        var xhttpModeBox: LinearLayout? = null

        if (hasTransport) {
            addSection("传输层设置")
            val networks = listOf("tcp", "ws", "grpc", "h2", "http", "xhttp")
            val curNet = field("network").ifBlank { "tcp" }
            networkSpinner = addSpinner(container, "传输协议 (network)", networks, curNet)

            transportDetailBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            container.addView(transportDetailBox)
            hostInput = addField(
                transportDetailBox,
                "伪装域名 (Host)",
                "例如 example.com",
                field("ws-opts.headers.Host", "xhttp-opts.host", "h2-opts.host", "http-opts.headers.Host"),
            )
            pathInput = addField(
                transportDetailBox,
                "路径 / ServiceName (path)",
                "例如 /ws 或 grpc-service-name",
                field("ws-opts.path", "grpc-opts.grpc-service-name", "xhttp-opts.path", "h2-opts.path", "http-opts.path"),
            )

            xhttpModeBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            transportDetailBox.addView(xhttpModeBox)
            xhttpModeSpinner = addSpinner(
                xhttpModeBox,
                "XHttp 模式 (xhttp-opts.mode)",
                listOf("auto", "stream-one", "packet-up", "stream-up"),
                field("xhttp-opts.mode").ifBlank { "auto" },
            )

            fun updateTransportVisibility(net: String) {
                transportDetailBox.visibility = if (net == "tcp") View.GONE else View.VISIBLE
                xhttpModeBox.visibility = if (net == "xhttp") View.VISIBLE else View.GONE
            }
            updateTransportVisibility(curNet.lowercase())
            networkSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    updateTransportVisibility(networks[pos])
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }

        // 4. TLS / Reality section
        val hasTls = proto in setOf("vless", "vmess", "trojan", "hysteria2", "socks5", "http")
        var securitySpinner: Spinner? = null
        var sniInput: EditText? = null
        var fpSpinner: Spinner? = null
        var alpnInput: EditText? = null
        var realityPubInput: EditText? = null
        var realitySidInput: EditText? = null
        var skipCertSwitch: SwitchMaterial? = null

        if (hasTls) {
            addSection("底层传输安全 (TLS / Reality)")
            val secOptions = if (proto == "vless" || proto == "trojan") {
                listOf("无", "TLS", "Reality")
            } else {
                listOf("无", "TLS")
            }
            val curSec = when {
                field("reality-opts.public-key").isNotBlank() -> "Reality"
                proto == "trojan" || proto == "hysteria2" -> "TLS"
                field("tls").equals("true", true) -> "TLS"
                else -> "无"
            }
            securitySpinner = addSpinner(container, "传输层安全", secOptions, curSec)

            val tlsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            container.addView(tlsBox)
            sniInput = addField(tlsBox, "SNI (servername / sni)", "例如 example.com", field("servername", "sni"))
            val fps = listOf("", "chrome", "firefox", "safari", "ios", "android", "edge", "random")
            fpSpinner = addSpinner(tlsBox, "TLS 指纹 (client-fingerprint)", fps, field("client-fingerprint"))
            alpnInput = addField(
                tlsBox,
                "ALPN (逗号分隔，可选)",
                "例如 h2,http/1.1 或 h3,h2",
                field("alpn").trim('[', ']'),
            )

            val realityBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            tlsBox.addView(realityBox)
            realityPubInput = addField(realityBox, "Reality PublicKey", "必填", field("reality-opts.public-key"))
            realitySidInput = addField(realityBox, "Reality ShortId", "可选", field("reality-opts.short-id"))

            skipCertSwitch = addSwitch(
                tlsBox,
                "跳过证书验证 (skip-cert-verify)",
                field("skip-cert-verify").equals("true", true),
            )

            fun updateSecVisibility(sec: String) {
                tlsBox.visibility = if (sec == "无") View.GONE else View.VISIBLE
                realityBox.visibility = if (sec == "Reality") View.VISIBLE else View.GONE
            }
            updateSecVisibility(curSec)
            securitySpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    updateSecVisibility(secOptions[pos])
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }

        val udpSwitch = addSwitch(
            container,
            "启用 UDP 转发 (udp)",
            field("udp").ifBlank { "true" }.equals("true", true),
        )

        val builder = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "新建 ${proto.uppercase()} 节点" else "编辑节点：${existing.name}")
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(R.string.proxy_action_save) { _, _ ->
                val name = nameInput.text.toString().trim().ifEmpty { proto.uppercase() }
                val server = serverInput.text.toString().trim()
                val port = portInput.text.toString().trim().toIntOrNull() ?: 0
                if (server.isEmpty() || port !in 1..65535) {
                    toast("请填写有效的服务器地址和端口 (1-65535)")
                    return@setPositiveButton
                }

                val entries = linkedMapOf<String, String>()
                entries["name"] = name
                entries["type"] = proto
                entries["server"] = server
                entries["port"] = port.toString()

                when (proto) {
                    "vless" -> {
                        val u = uuidInput?.text?.toString()?.trim().orEmpty()
                        if (u.isEmpty()) {
                            toast("请填写 VLESS UUID")
                            return@setPositiveButton
                        }
                        entries["uuid"] = u
                        val fl = flowSpinner?.selectedItem?.toString().orEmpty()
                        if (fl.isNotEmpty()) entries["flow"] = fl
                    }
                    "vmess" -> {
                        val u = uuidInput?.text?.toString()?.trim().orEmpty()
                        if (u.isEmpty()) {
                            toast("请填写 VMess UUID")
                            return@setPositiveButton
                        }
                        entries["uuid"] = u
                        entries["alterId"] = alterIdInput?.text?.toString()?.trim()?.ifEmpty { "0" } ?: "0"
                        entries["cipher"] = cipherSpinner?.selectedItem?.toString().orEmpty().ifEmpty { "auto" }
                    }
                    "trojan" -> {
                        val p = passwordInput?.text?.toString()?.trim().orEmpty()
                        if (p.isEmpty()) {
                            toast("请填写 Trojan 密码")
                            return@setPositiveButton
                        }
                        entries["password"] = p
                    }
                    "ss" -> {
                        val p = passwordInput?.text?.toString()?.trim().orEmpty()
                        if (p.isEmpty()) {
                            toast("请填写 Shadowsocks 密码")
                            return@setPositiveButton
                        }
                        entries["cipher"] = cipherSpinner?.selectedItem?.toString().orEmpty().ifEmpty { "aes-256-gcm" }
                        entries["password"] = p
                    }
                    "hysteria2" -> {
                        val p = passwordInput?.text?.toString()?.trim().orEmpty()
                        if (p.isEmpty()) {
                            toast("请填写 Hysteria2 密码")
                            return@setPositiveButton
                        }
                        entries["password"] = p
                        val ob = obfsSpinner?.selectedItem?.toString().orEmpty()
                        if (ob.isNotEmpty()) entries["obfs"] = ob
                        val obp = obfsPwdInput?.text?.toString()?.trim().orEmpty()
                        if (obp.isNotEmpty()) entries["obfs-password"] = obp
                        upInput?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { entries["up"] = it }
                        downInput?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { entries["down"] = it }
                    }
                    "socks5", "http" -> {
                        usernameInput?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { entries["username"] = it }
                        passwordInput?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { entries["password"] = it }
                    }
                    "wireguard" -> {
                        wgIpInput?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { entries["ip"] = it }
                        wgPrivKeyInput?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { entries["private-key"] = it }
                        wgPubKeyInput?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { entries["public-key"] = it }
                        wgPskInput?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { entries["preshared-key"] = it }
                        wgMtuInput?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { entries["mtu"] = it }
                    }
                }

                if (hasTransport) {
                    val net = networkSpinner?.selectedItem?.toString().orEmpty().ifEmpty { "tcp" }
                    if (net != "tcp") {
                        entries["network"] = net
                        val host = hostInput?.text?.toString()?.trim().orEmpty()
                        val path = pathInput?.text?.toString()?.trim().orEmpty()
                        when (net) {
                            "ws" -> {
                                if (path.isNotEmpty()) entries["ws-opts.path"] = path
                                if (host.isNotEmpty()) entries["ws-opts.headers.Host"] = host
                            }
                            "grpc" -> {
                                if (path.isNotEmpty()) entries["grpc-opts.grpc-service-name"] = path
                            }
                            "h2" -> {
                                if (path.isNotEmpty()) entries["h2-opts.path"] = path
                                if (host.isNotEmpty()) entries["h2-opts.host"] = "[$host]"
                            }
                            "http" -> {
                                if (path.isNotEmpty()) entries["http-opts.path"] = "[$path]"
                                if (host.isNotEmpty()) entries["http-opts.headers.Host"] = "[$host]"
                            }
                            "xhttp" -> {
                                if (path.isNotEmpty()) entries["xhttp-opts.path"] = path
                                if (host.isNotEmpty()) entries["xhttp-opts.host"] = host
                                val mode = xhttpModeSpinner?.selectedItem?.toString().orEmpty()
                                if (mode.isNotEmpty()) entries["xhttp-opts.mode"] = mode
                            }
                        }
                    }
                }

                if (hasTls) {
                    val sec = securitySpinner?.selectedItem?.toString().orEmpty()
                    if (sec == "TLS" || sec == "Reality") {
                        if (proto != "trojan" && proto != "hysteria2") {
                            entries["tls"] = "true"
                        }
                        val sni = sniInput?.text?.toString()?.trim().orEmpty()
                        if (sni.isNotEmpty()) {
                            val sniKey = if (proto == "trojan" || proto == "hysteria2") "sni" else "servername"
                            entries[sniKey] = sni
                        }
                        val fp = fpSpinner?.selectedItem?.toString().orEmpty()
                        if (fp.isNotEmpty()) entries["client-fingerprint"] = fp
                        val alpnRaw = alpnInput?.text?.toString()?.trim().orEmpty()
                        if (alpnRaw.isNotEmpty()) {
                            val parts = alpnRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                            if (parts.isNotEmpty()) entries["alpn"] = "[${parts.joinToString(", ")}]"
                        }
                        if (sec == "Reality") {
                            val pub = realityPubInput?.text?.toString()?.trim().orEmpty()
                            if (pub.isNotEmpty()) entries["reality-opts.public-key"] = pub
                            val sid = realitySidInput?.text?.toString()?.trim().orEmpty()
                            if (sid.isNotEmpty()) entries["reality-opts.short-id"] = sid
                        }
                        if (skipCertSwitch?.isChecked == true) {
                            entries["skip-cert-verify"] = "true"
                        }
                    } else if (proto == "vless" || proto == "vmess") {
                        entries["tls"] = "false"
                    }
                }

                entries["udp"] = if (udpSwitch.isChecked) "true" else "false"

                val rebuiltYaml = buildYamlFromFlatFields(entries.map { it.key to it.value })
                val now = System.currentTimeMillis()
                val saved = ProxyProfileEntity(
                    id = existing?.id ?: java.util.UUID.randomUUID().toString(),
                    name = name,
                    type = proto,
                    server = server,
                    port = port,
                    yamlSnippet = rebuiltYaml,
                    rawShareUri = null,
                    createdAt = existing?.createdAt ?: now,
                    updatedAt = now,
                )

                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { repository.saveProxyProfile(saved) }
                    if (existing == null && repository.preferences.current().selectedProxyId == null &&
                        repository.preferences.current().selectedSubscriptionId == null
                    ) {
                        repository.preferences.setSelectedProxyId(saved.id)
                    }
                    loadProfiles()
                    if (VpnStatusStore.read(this@ProxyManageActivity).state == VpnConnectionState.CONNECTED &&
                        repository.preferences.current().selectedProxyId == saved.id
                    ) {
                        DualProxyVpnService.reload(this@ProxyManageActivity)
                    }
                    toast(if (existing == null) "已添加节点：$name" else getString(R.string.proxy_saved_toast))
                }
            }
            .setNegativeButton(android.R.string.cancel, null)

        if (existing != null) {
            builder.setNeutralButton("高级 YAML 字段") { _, _ ->
                showEditNodeDialog(existing)
            }
        }
        builder.show()
    }

    private fun showEditNodeDialog(profile: ProxyProfileEntity) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }

        // Flatten every key-value in yamlSnippet (including nested blocks like reality-opts.public-key)
        val parsedFields = flattenYamlToFields(profile.yamlSnippet).toMutableList()
        fun ensureField(key: String, defaultVal: String) {
            if (parsedFields.none { it.first.equals(key, ignoreCase = true) }) {
                parsedFields.add(0, key to defaultVal)
            }
        }
        ensureField("port", profile.port.toString())
        ensureField("server", profile.server)
        ensureField("type", profile.type)
        ensureField("name", profile.name)

        // Also offer common protocol-specific optional fields if missing so users can easily fill them
        val commonSuggestions = when (profile.type.lowercase()) {
            "vless" -> listOf("uuid", "network", "tls", "udp", "flow", "servername", "client-fingerprint", "skip-cert-verify", "reality-opts.public-key", "reality-opts.short-id")
            "trojan" -> listOf("password", "sni", "udp", "network", "client-fingerprint", "skip-cert-verify")
            "vmess" -> listOf("uuid", "alterId", "cipher", "tls", "udp", "network", "servername", "skip-cert-verify")
            "ss" -> listOf("cipher", "password", "udp")
            "hysteria2" -> listOf("password", "sni", "skip-cert-verify", "obfs", "obfs-password")
            else -> emptyList()
        }
        for (suggested in commonSuggestions) {
            if (parsedFields.none { it.first.equals(suggested, ignoreCase = true) }) {
                parsedFields += suggested to ""
            }
        }

        val fieldInputs = linkedMapOf<String, EditText>()
        val fieldsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun addFieldRow(key: String, initialValue: String) {
            val tv = TextView(this).apply {
                text = key
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(getColor(R.color.settings_summary))
                setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0, 0)
            }
            val et = EditText(this).apply {
                setSingleLine(true)
                hint = "留空则不写入该字段"
                inputType = if (key.equals("port", true) || key.equals("alterId", true)) {
                    InputType.TYPE_CLASS_NUMBER
                } else {
                    InputType.TYPE_CLASS_TEXT
                }
                setText(initialValue)
            }
            fieldsContainer.addView(tv)
            fieldsContainer.addView(et)
            fieldInputs[key] = et
        }

        for ((k, v) in parsedFields) {
            addFieldRow(k, v)
        }

        val addFieldBtn = TextView(this).apply {
            text = getString(R.string.proxy_nodes_add_field)
            textSize = 13.5f
            setTextColor(getColor(R.color.settings_accent))
            setPadding(0, (14 * resources.displayMetrics.density).toInt(), 0, (6 * resources.displayMetrics.density).toInt())
            setOnClickListener {
                val keyEt = EditText(this@ProxyManageActivity).apply {
                    hint = "字段名（支持嵌套，如 ws-opts.path）"
                    setSingleLine(true)
                }
                AlertDialog.Builder(this@ProxyManageActivity)
                    .setTitle(R.string.proxy_nodes_add_field)
                    .setView(keyEt)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        val newKey = keyEt.text.toString().trim()
                        if (newKey.isNotEmpty() && !fieldInputs.containsKey(newKey)) {
                            addFieldRow(newKey, "")
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }

        container.addView(fieldsContainer)
        container.addView(addFieldBtn)

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.proxy_nodes_edit)
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(R.string.proxy_action_save, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val collected = linkedMapOf<String, String>()
                for ((k, et) in fieldInputs) {
                    val v = et.text.toString().trim()
                    if (v.isNotEmpty()) {
                        collected[k] = v
                    }
                }

                val newName = collected["name"].orEmpty()
                val newType = collected["type"].orEmpty().lowercase()
                val newServer = collected["server"].orEmpty()
                val newPort = collected["port"]?.toIntOrNull()

                if (newName.isEmpty() || newType.isEmpty() || newServer.isEmpty()) {
                    toast("name、type 与 server 不能为空")
                    return@setOnClickListener
                }
                if (newPort == null || newPort !in 1..65535) {
                    toast("port 必须在 1-65535 之间")
                    return@setOnClickListener
                }

                collected["type"] = newType
                val newYaml = serializeFieldsToYaml(collected)

                val updated = profile.copy(
                    name = newName,
                    type = newType,
                    server = newServer,
                    port = newPort,
                    yamlSnippet = newYaml,
                )

                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        repository.saveProxyProfile(updated)
                    }
                    dialog.dismiss()
                    loadProfiles()
                    if (repository.preferences.current().selectedProxyId == updated.id &&
                        VpnStatusStore.read(this@ProxyManageActivity).state == VpnConnectionState.CONNECTED
                    ) {
                        DualProxyVpnService.reload(this@ProxyManageActivity)
                        toast(getString(R.string.proxy_reloaded_toast))
                    }
                }
            }
        }
        dialog.show()
    }

    /**
     * Flattens a mihomo proxy YAML snippet (including nested maps like `reality-opts`,
     * `ws-opts`, `ws-opts.headers`, `grpc-opts`) into ordered `(dotKey, value)` pairs.
     */
    private fun flattenYamlToFields(yamlSnippet: String): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val pathStack = mutableListOf<Pair<Int, String>>() // (indent, key)

        for (rawLine in yamlSnippet.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val indent = rawLine.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
            val colon = trimmed.indexOf(':')
            if (colon <= 0) continue

            val key = trimmed.substring(0, colon).trim()
            val value = trimmed.substring(colon + 1).trim()

            while (pathStack.isNotEmpty() && pathStack.last().first >= indent) {
                pathStack.removeAt(pathStack.lastIndex)
            }

            if (value.isEmpty()) {
                pathStack += indent to key
            } else {
                val fullKey = if (pathStack.isEmpty()) key
                else pathStack.joinToString(".") { it.second } + ".$key"
                val unquoted = if (
                    (value.startsWith("\"") && value.endsWith("\"")) ||
                    (value.startsWith("'") && value.endsWith("'"))
                ) {
                    value.substring(1, value.length - 1)
                } else {
                    value
                }
                out += fullKey to unquoted
            }
        }
        return out
    }

    /**
     * Serializes ordered `(dotKey, value)` pairs back into properly indented mihomo YAML.
     */
    private fun serializeFieldsToYaml(fields: Map<String, String>): String {
        val root = linkedMapOf<String, Any>()

        for ((dotKey, rawVal) in fields) {
            val parts = dotKey.split('.').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isEmpty()) continue
            var cursor: MutableMap<String, Any> = root
            for (i in 0 until parts.lastIndex) {
                val seg = parts[i]
                @Suppress("UNCHECKED_CAST")
                val next = cursor.getOrPut(seg) { linkedMapOf<String, Any>() } as? MutableMap<String, Any>
                    ?: linkedMapOf<String, Any>().also { cursor[seg] = it }
                cursor = next
            }
            cursor[parts.last()] = rawVal
        }

        val sb = StringBuilder()
        fun emitMap(map: Map<String, Any>, indent: Int) {
            val prefix = " ".repeat(indent)
            for ((k, v) in map) {
                if (v is Map<*, *>) {
                    @Suppress("UNCHECKED_CAST")
                    val child = v as Map<String, Any>
                    if (child.isNotEmpty()) {
                        sb.appendLine("$prefix$k:")
                        emitMap(child, indent + 2)
                    }
                } else {
                    val str = v.toString()
                    sb.appendLine("$prefix$k: ${formatYamlScalar(k, str)}")
                }
            }
        }
        emitMap(root, 0)
        return sb.toString().trimEnd()
    }

    private fun formatYamlScalar(key: String, value: String): String {
        if (value == "true" || value == "false") return value
        if (value.startsWith("[") && value.endsWith("]")) return value
        if (key.equals("port", true) || key.equals("alterId", true)) {
            if (value.toIntOrNull() != null) return value
        }
        return OvpnExporter.yamlQuote(value)
    }

    private fun showQrDialog(title: String, payload: String) {
        val bitmap = generateQrBitmap(payload, 560)
        if (bitmap == null) {
            toast("二维码生成失败")
            return
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val imageView = ImageView(this).apply {
            setImageBitmap(bitmap)
            setPadding(pad, pad, pad, pad)
            adjustViewBounds = true
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(imageView)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.proxy_action_copy) { _, _ ->
                copyToClipboard(title, payload)
            }
            .show()
    }

    private fun generateQrBitmap(content: String, size: Int): Bitmap? = runCatching {
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val bitMatrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
        val pixels = IntArray(size * size)
        for (y in 0 until size) {
            val offset = y * size
            for (x in 0 until size) {
                pixels[offset + x] = if (bitMatrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
        }
        Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, size, 0, 0, size, size)
        }
    }.getOrNull()

    private fun confirmDelete(profile: ProxyProfileEntity) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.proxy_delete_confirm, profile.name))
            .setPositiveButton(R.string.proxy_action_delete) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        repository.deleteProxyProfile(profile.id)
                    }
                    loadProfiles()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        toast(getString(R.string.proxy_copied_toast))
    }

    private fun readTextFromUri(uri: Uri): String? = runCatching {
        contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
    }.getOrNull()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}

private class ProxyNodeAdapter(
    private val onClick: (ProxyProfileEntity) -> Unit,
    private val onLongClick: (ProxyProfileEntity) -> Unit,
) : RecyclerView.Adapter<ProxyNodeAdapter.VH>() {

    private val items = mutableListOf<ProxyProfileEntity>()
    private var activeId: String? = null

    fun submit(list: List<ProxyProfileEntity>, selectedId: String?) {
        items.clear()
        items.addAll(list)
        activeId = selectedId
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_proxy_profile, parent, false)
        return VH(view, onClick, onLongClick)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.bind(item, item.id == activeId)
    }

    class VH(
        itemView: View,
        private val onClick: (ProxyProfileEntity) -> Unit,
        private val onLongClick: (ProxyProfileEntity) -> Unit,
    ) : RecyclerView.ViewHolder(itemView) {
        private val cardRoot: View = itemView.findViewById(R.id.card_root)
        private val activeDot: View = itemView.findViewById(R.id.view_active_dot)
        private val nameText: TextView = itemView.findViewById(R.id.text_name)
        private val badgeText: TextView = itemView.findViewById(R.id.text_badge)
        private val endpointText: TextView = itemView.findViewById(R.id.text_endpoint)

        fun bind(item: ProxyProfileEntity, isActive: Boolean) {
            nameText.text = item.name
            badgeText.text = item.type.uppercase()
            endpointText.text = "${item.server}:${item.port}"
            activeDot.setBackgroundResource(
                if (isActive) R.drawable.bg_ai_radio_active else R.drawable.bg_ai_radio_inactive
            )
            cardRoot.setBackgroundResource(R.drawable.bg_settings_card)
            itemView.setOnClickListener { onClick(item) }
            itemView.setOnLongClickListener {
                onLongClick(item)
                true
            }
        }
    }
}
