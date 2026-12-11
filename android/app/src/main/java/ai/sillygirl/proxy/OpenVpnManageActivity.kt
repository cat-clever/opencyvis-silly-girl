package ai.sillygirl.proxy

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.switchmaterial.SwitchMaterial
import ai.sillygirl.BaseActivity
import ai.sillygirl.R
import ai.sillygirl.db.OpenVpnProfileEntity
import ai.sillygirl.db.ProxyProfileEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Independent OpenVPN profile pool management: import `.ovpn` (file or paste,
 * with external certificate inlining), edit credentials/DNS, export `.ovpn`
 * (with plaintext credential safety prompt) or mihomo YAML, and delete.
 */
class OpenVpnManageActivity : BaseActivity() {

    companion object {
        const val EXTRA_CREATE_MESH_TYPE = "create_mesh_type"
    }

    private lateinit var repository: ProxyRepository
    private lateinit var adapter: TunnelAdapter
    private lateinit var emptyView: TextView

    // Pending import state for external cert/key inlining
    private var pendingRawOvpn: String? = null
    private var pendingDefaultName: String = "OpenVPN"
    private var pendingExternalFiles: MutableMap<String, String> = mutableMapOf()
    private var pendingMissingRef: OvpnParser.ExternalFileRef? = null

    // Pending export payload
    private var pendingExportContent: String? = null

    private val importOvpnFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val fileName = resolveDisplayName(uri) ?: "OpenVPN"
            val content = readTextFromUri(uri)
            if (content.isNullOrBlank()) {
                toast("无法读取文件内容")
                return@registerForActivityResult
            }
            pendingRawOvpn = content
            pendingDefaultName = fileName
            pendingExternalFiles.clear()
            attemptParsePendingOvpn()
        }
    }

    private val pickExternalCertLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val ref = pendingMissingRef
        pendingMissingRef = null
        if (uri != null && ref != null) {
            val content = readTextFromUri(uri)
            if (content.isNullOrBlank()) {
                toast("无法读取外置证书文件")
                return@registerForActivityResult
            }
            pendingExternalFiles[ref.directive] = content
            attemptParsePendingOvpn()
        }
    }

    private val exportDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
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
        findViewById<TextView>(R.id.text_title).text = "内网隧道管理"
        emptyView = findViewById<TextView>(R.id.text_empty).apply {
            text = "暂无内网隧道配置\n点击右上角 + 添加 OpenVPN、EasyTier、Tailscale 或 ZeroTier"
        }

        adapter = TunnelAdapter(
            onClick = { handleTunnelItemClick(it) },
            onLongClick = { handleTunnelItemClick(it) },
        )
        findViewById<RecyclerView>(R.id.recycler_profiles).apply {
            layoutManager = LinearLayoutManager(this@OpenVpnManageActivity)
            adapter = this@OpenVpnManageActivity.adapter
        }

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<View>(R.id.btn_add).setOnClickListener { showImportMenu() }

        when (intent?.getStringExtra(EXTRA_CREATE_MESH_TYPE)?.lowercase()) {
            "easytier" -> showMeshEditor("easytier", null)
            "tailscale" -> showMeshEditor("tailscale", null)
            "zerotier" -> showMeshEditor("zerotier", null)
        }
    }

    override fun onResume() {
        super.onResume()
        loadProfiles()
    }

    private fun loadProfiles() {
        lifecycleScope.launch {
            val (ovpns, meshes) = withContext(Dispatchers.IO) {
                val o = repository.getAllOpenVpnProfiles()
                val m = repository.getAllProxyProfiles()
                    .filter { it.type.lowercase() in ProxyRepository.MESH_TYPES }
                o to m
            }
            val sel = repository.preferences.current()
            val combined = buildList<TunnelItem> {
                ovpns.forEach { add(TunnelItem.OpenVpn(it)) }
                meshes.filter { it.type.equals("easytier", true) }.forEach { add(TunnelItem.Mesh(it)) }
                meshes.filter { it.type.equals("tailscale", true) }.forEach { add(TunnelItem.Mesh(it)) }
                meshes.filter { it.type.equals("zerotier", true) }.forEach { add(TunnelItem.Mesh(it)) }
            }
            adapter.submit(combined, sel.selectedOpenVpnId, sel.selectedMeshProfileId)
            emptyView.visibility = if (combined.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun handleTunnelItemClick(item: TunnelItem) {
        when (item) {
            is TunnelItem.OpenVpn -> showProfileActions(item.profile)
            is TunnelItem.Mesh -> showMeshActions(item.profile)
        }
    }

    private fun showImportMenu() {
        val options = arrayOf(
            "OpenVPN · 导入 .ovpn 文件",
            "OpenVPN · 粘贴配置文本",
            "EasyTier · 新建组网隧道",
            "Tailscale · 新建组网隧道",
            "ZeroTier · 新建组网隧道",
        )
        AlertDialog.Builder(this)
            .setTitle("添加内网隧道")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> importOvpnFileLauncher.launch(arrayOf("*/*"))
                    1 -> showPasteOvpnDialog()
                    2 -> showMeshEditor("easytier", null)
                    3 -> showMeshEditor("tailscale", null)
                    4 -> showMeshEditor("zerotier", null)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showMeshActions(profile: ProxyProfileEntity) {
        val options = arrayOf(
            getString(R.string.proxy_action_select_active),
            "编辑隧道配置",
            getString(R.string.proxy_openvpn_export_yaml),
            getString(R.string.proxy_action_delete),
        )
        AlertDialog.Builder(this)
            .setTitle("[${profile.type.uppercase()}] ${profile.name}")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        repository.preferences.setSelectedMeshProfileId(profile.id)
                        loadProfiles()
                        if (VpnStatusStore.read(this).state == VpnConnectionState.CONNECTED) {
                            DualProxyVpnService.reload(this)
                            toast(getString(R.string.proxy_reloaded_toast))
                        }
                    }
                    1 -> showMeshEditor(profile.type.lowercase(), profile)
                    2 -> {
                        pendingExportContent = ProxyExporter.exportToMihomoYaml(listOf(profile))
                        exportDocumentLauncher.launch("${sanitizeFileName(profile.name)}-${profile.type.lowercase()}.yaml")
                    }
                    3 -> {
                        AlertDialog.Builder(this)
                            .setMessage(getString(R.string.proxy_delete_confirm, profile.name))
                            .setPositiveButton(R.string.proxy_action_delete) { _, _ ->
                                lifecycleScope.launch {
                                    withContext(Dispatchers.IO) { repository.deleteProxyProfile(profile.id) }
                                    loadProfiles()
                                }
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun extractYamlScalar(yaml: String, key: String): String {
        val prefix = "$key:"
        for (line in yaml.lines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith(prefix, ignoreCase = true)) {
                return trimmed.substringAfter(':').trim().trim('"', '\'')
            }
        }
        return ""
    }

    private fun extractYamlList(yaml: String, key: String): List<String> {
        val result = mutableListOf<String>()
        var inList = false
        for (line in yaml.lines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("$key:", ignoreCase = true)) {
                val rest = trimmed.substringAfter(':').trim()
                if (rest.startsWith("[") && rest.endsWith("]")) {
                    rest.removePrefix("[").removeSuffix("]").split(',')
                        .map { it.trim().trim('"', '\'') }
                        .filter { it.isNotEmpty() }
                        .forEach { result += it }
                    return result
                }
                inList = true
                continue
            }
            if (inList) {
                if (trimmed.startsWith("- ")) {
                    val v = trimmed.removePrefix("- ").trim().trim('"', '\'')
                    if (v.isNotEmpty()) result += v
                } else if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                    break
                }
            }
        }
        return result
    }

    private fun showMeshEditor(meshType: String, existing: ProxyProfileEntity?) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        fun addField(label: String, hintText: String, initial: String = "", password: Boolean = false): EditText {
            container.addView(
                TextView(this).apply {
                    text = label
                    textSize = 12f
                    setTextColor(getColor(R.color.settings_summary))
                    setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0, 0)
                }
            )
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
            container.addView(et)
            return et
        }

        val y = existing?.yamlSnippet.orEmpty()
        fun saveMesh(profile: ProxyProfileEntity) {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { repository.saveProxyProfile(profile) }
                if (existing == null && !repository.preferences.current().hasAnyInternalTrack) {
                    repository.preferences.setSelectedMeshProfileId(profile.id)
                }
                loadProfiles()
                if (VpnStatusStore.read(this@OpenVpnManageActivity).state == VpnConnectionState.CONNECTED &&
                    repository.preferences.current().selectedMeshProfileId == profile.id
                ) {
                    DualProxyVpnService.reload(this@OpenVpnManageActivity)
                }
                toast(if (existing == null) "已添加隧道：${profile.name}" else "已保存隧道：${profile.name}")
            }
        }

        when (meshType) {
            "easytier" -> {
                val nameInput = addField("配置名称", "EasyTier 内网", existing?.name ?: "EasyTier")
                val netNameInput = addField("网络名 (network-name)", "必填，例如 my-net", extractYamlScalar(y, "network-name"))
                val netSecretInput = addField("网络密钥 (network-secret)", "必填", extractYamlScalar(y, "network-secret"), password = true)
                val peersInit = extractYamlList(y, "peers").joinToString(", ").ifBlank {
                    if (existing == null) "tcp://public.easytier.cn:11010" else ""
                }
                val peersInput = addField("引导节点 (peers，逗号分隔)", "tcp://public.easytier.cn:11010", peersInit)
                val ipv4Input = addField("虚拟 IPv4 (留空则自动 DHCP)", "例如 10.144.144.2", extractYamlScalar(y, "ipv4"))
                val hostnameInput = addField("主机名 (hostname，可选)", "sillygirl-android", extractYamlScalar(y, "hostname"))

                AlertDialog.Builder(this)
                    .setTitle(if (existing == null) "新建 EasyTier 隧道" else "编辑 EasyTier：${existing.name}")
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
                        saveMesh(
                            ProxyProfileEntity(
                                id = existing?.id ?: java.util.UUID.randomUUID().toString(),
                                name = name,
                                type = "easytier",
                                server = netName,
                                port = 0,
                                yamlSnippet = sb.toString().trimEnd(),
                                rawShareUri = null,
                                createdAt = existing?.createdAt ?: now,
                                updatedAt = now,
                            )
                        )
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            "tailscale" -> {
                val nameInput = addField("配置名称", "Tailscale", existing?.name ?: "Tailscale")
                val authKeyInput = addField("预授权密钥 (auth-key)", "tskey-auth-...", extractYamlScalar(y, "auth-key"), password = true)
                val hostnameInput = addField("主机名 (hostname，可选)", "sillygirl-android", extractYamlScalar(y, "hostname"))
                val controlUrlInput = addField("控制服务器 (control-url，Headscale 可填，官方留空)", "https://controlplane.tailscale.com", extractYamlScalar(y, "control-url"))
                val exitNodeInput = addField("Exit Node (可选)", "留空仅访问内网", extractYamlScalar(y, "exit-node"))

                AlertDialog.Builder(this)
                    .setTitle(if (existing == null) "新建 Tailscale 隧道" else "编辑 Tailscale：${existing.name}")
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
                        saveMesh(
                            ProxyProfileEntity(
                                id = existing?.id ?: java.util.UUID.randomUUID().toString(),
                                name = name,
                                type = "tailscale",
                                server = controlUrl.ifEmpty { "tailscale" },
                                port = 0,
                                yamlSnippet = sb.toString().trimEnd(),
                                rawShareUri = null,
                                createdAt = existing?.createdAt ?: now,
                                updatedAt = now,
                            )
                        )
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            "zerotier" -> {
                val nameInput = addField("配置名称", "ZeroTier", existing?.name ?: "ZeroTier")
                val networkInput = addField("Network ID (16 位十六进制)", "例如 8056c2e21c000001", extractYamlScalar(y, "network"))
                val secretInput = addField("Identity Secret (可选，留空自动生成)", "", extractYamlScalar(y, "identity-secret"), password = true)
                val planetInput = addField("自定义 Planet (可选)", "留空使用官方 Planet", extractYamlScalar(y, "planet"))

                AlertDialog.Builder(this)
                    .setTitle(if (existing == null) "新建 ZeroTier 隧道" else "编辑 ZeroTier：${existing.name}")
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
                        val sb = StringBuilder()
                        sb.appendLine("name: ${OvpnExporter.yamlQuote(name)}")
                        sb.appendLine("type: zerotier")
                        sb.appendLine("network: ${OvpnExporter.yamlQuote(network)}")
                        if (secret.isNotEmpty()) sb.appendLine("identity-secret: ${OvpnExporter.yamlQuote(secret)}")
                        if (planet.isNotEmpty()) sb.appendLine("planet: ${OvpnExporter.yamlQuote(planet)}")
                        sb.appendLine("udp: true")
                        val now = System.currentTimeMillis()
                        saveMesh(
                            ProxyProfileEntity(
                                id = existing?.id ?: java.util.UUID.randomUUID().toString(),
                                name = name,
                                type = "zerotier",
                                server = network,
                                port = 0,
                                yamlSnippet = sb.toString().trimEnd(),
                                rawShareUri = null,
                                createdAt = existing?.createdAt ?: now,
                                updatedAt = now,
                            )
                        )
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun showPasteOvpnDialog() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val nameInput = EditText(this).apply {
            hint = "配置名称（可选）"
            setSingleLine(true)
        }
        val contentInput = EditText(this).apply {
            hint = "粘贴 .ovpn 文本内容…"
            minLines = 6
            maxLines = 12
        }
        container.addView(nameInput)
        container.addView(contentInput)

        AlertDialog.Builder(this)
            .setTitle(R.string.proxy_openvpn_import_paste)
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val raw = contentInput.text.toString()
                if (raw.isBlank()) return@setPositiveButton
                pendingRawOvpn = raw
                pendingDefaultName = nameInput.text.toString().trim().ifEmpty { "OpenVPN" }
                pendingExternalFiles.clear()
                attemptParsePendingOvpn()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun attemptParsePendingOvpn(keyPassphrase: String? = null) {
        val raw = pendingRawOvpn ?: return
        when (val result = OvpnParser.parse(raw, pendingDefaultName, pendingExternalFiles, keyPassphrase = keyPassphrase)) {
            is OvpnParser.ParseResult.Error -> {
                AlertDialog.Builder(this)
                    .setTitle("导入失败")
                    .setMessage(result.message)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
            is OvpnParser.ParseResult.NeedsKeyPassphrase -> {
                val pad = (16 * resources.displayMetrics.density).toInt()
                val pwdInput = EditText(this).apply {
                    hint = "请输入客户端私钥密码"
                    setSingleLine(true)
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    setPadding(pad, pad, pad, pad)
                }
                AlertDialog.Builder(this)
                    .setTitle("私钥已加密")
                    .setMessage("该 OpenVPN 配置包含加密的客户端私钥，请输入解密密码（导入后将以本地加密形式安全保存）：")
                    .setView(pwdInput)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        attemptParsePendingOvpn(keyPassphrase = pwdInput.text.toString())
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            is OvpnParser.ParseResult.MissingExternalFiles -> {
                val firstMissing = result.missingRefs.first()
                pendingMissingRef = firstMissing
                AlertDialog.Builder(this)
                    .setTitle(R.string.proxy_openvpn_missing_ext_title)
                    .setMessage(
                        getString(
                            R.string.proxy_openvpn_missing_ext_msg,
                            firstMissing.fileName,
                            firstMissing.directive,
                        )
                    )
                    .setPositiveButton(R.string.proxy_openvpn_pick_file) { _, _ ->
                        pickExternalCertLauncher.launch(arrayOf("*/*"))
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            is OvpnParser.ParseResult.Success -> {
                pendingRawOvpn = null
                pendingExternalFiles.clear()
                if (result.allRemotes.size > 1) {
                    val labels = mutableListOf("全部导入（共 ${result.allRemotes.size} 个服务器地址）")
                    result.allRemotes.forEach { ep ->
                        labels += "${ep.server}:${ep.port} (${(ep.proto ?: result.profile.proto).uppercase()})"
                    }
                    AlertDialog.Builder(this)
                        .setTitle("检测到多个服务器地址 (remote)")
                        .setItems(labels.toTypedArray()) { _, which ->
                            val profilesToSave = if (which == 0) {
                                result.allRemotes.mapIndexed { idx, ep ->
                                    result.profile.copy(
                                        id = if (idx == 0) result.profile.id else java.util.UUID.randomUUID().toString(),
                                        name = "${result.profile.name} (${ep.server}:${ep.port})",
                                        server = ep.server,
                                        port = ep.port,
                                        proto = ep.proto ?: result.profile.proto,
                                    )
                                }
                            } else {
                                val ep = result.allRemotes[which - 1]
                                listOf(
                                    result.profile.copy(
                                        server = ep.server,
                                        port = ep.port,
                                        proto = ep.proto ?: result.profile.proto,
                                    )
                                )
                            }
                            saveImportedOpenVpnProfiles(profilesToSave, result.requiresAuthUserPass)
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                } else {
                    saveImportedOpenVpnProfiles(listOf(result.profile), result.requiresAuthUserPass)
                }
            }
        }
    }

    private fun saveImportedOpenVpnProfiles(
        profiles: List<OpenVpnProfileEntity>,
        requiresAuthUserPass: Boolean,
    ) {
        if (profiles.isEmpty()) return
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                profiles.forEach { repository.saveOpenVpnProfile(it) }
            }
            if (!repository.preferences.current().hasAnyInternalTrack) {
                repository.preferences.setSelectedOpenVpnId(profiles.first().id)
            }
            loadProfiles()
            toast(getString(R.string.proxy_imported_count, profiles.size))
            if (requiresAuthUserPass) {
                showEditAuthDialog(profiles.first())
            }
        }
    }

    private fun showProfileActions(profile: OpenVpnProfileEntity) {
        val options = arrayOf(
            getString(R.string.proxy_action_select_active),
            getString(R.string.proxy_openvpn_edit_profile),
            getString(R.string.proxy_openvpn_export_ovpn),
            getString(R.string.proxy_openvpn_export_yaml),
            getString(R.string.proxy_action_delete),
        )
        AlertDialog.Builder(this)
            .setTitle(profile.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        repository.preferences.setSelectedOpenVpnId(profile.id)
                        loadProfiles()
                        if (VpnStatusStore.read(this).state == VpnConnectionState.CONNECTED) {
                            DualProxyVpnService.reload(this)
                            toast(getString(R.string.proxy_reloaded_toast))
                        }
                    }
                    1 -> showEditAuthDialog(profile)
                    2 -> confirmExportOvpn(profile)
                    3 -> exportMihomoYaml(profile)
                    4 -> confirmDelete(profile)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showEditAuthDialog(profile: OpenVpnProfileEntity) {
        lifecycleScope.launch {
            val decrypted = withContext(Dispatchers.IO) {
                repository.getOpenVpnProfileDecrypted(profile.id)
            } ?: profile

            val pad = (16 * resources.displayMetrics.density).toInt()
            val container = LinearLayout(this@OpenVpnManageActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad / 2, pad, 0)
            }
            fun addLabeledInput(label: String, initial: String, hintText: String, inputTypeFlags: Int = InputType.TYPE_CLASS_TEXT): EditText {
                val tv = TextView(this@OpenVpnManageActivity).apply {
                    text = label
                    textSize = 12f
                    setTextColor(getColor(R.color.settings_summary))
                    setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0, 0)
                }
                val et = EditText(this@OpenVpnManageActivity).apply {
                    hint = hintText
                    setSingleLine(true)
                    inputType = inputTypeFlags
                    setText(initial)
                }
                container.addView(tv)
                container.addView(et)
                return et
            }

            val nameInput = addLabeledInput("配置名称", decrypted.name, "配置名称")
            val serverInput = addLabeledInput(
                getString(R.string.proxy_field_server),
                decrypted.server,
                "vpn.example.com",
            )
            val portInput = addLabeledInput(
                getString(R.string.proxy_field_port),
                decrypted.port.toString(),
                "1194",
                InputType.TYPE_CLASS_NUMBER,
            )
            val protoInput = addLabeledInput(
                getString(R.string.proxy_field_proto),
                decrypted.proto,
                "udp / tcp",
            )
            val cipherInput = addLabeledInput(
                getString(R.string.proxy_field_cipher),
                decrypted.cipher,
                "AES-256-GCM",
            )
            val authInput = addLabeledInput(
                getString(R.string.proxy_field_auth),
                decrypted.auth,
                "SHA256",
            )
            val userInput = addLabeledInput(
                "用户名",
                decrypted.username.orEmpty(),
                getString(R.string.proxy_openvpn_username_hint),
            )
            val passInput = addLabeledInput(
                "密码",
                decrypted.password.orEmpty(),
                getString(R.string.proxy_openvpn_password_hint),
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            )
            val dnsInput = addLabeledInput(
                "自定义内网 DNS",
                decrypted.customDns.orEmpty(),
                getString(R.string.proxy_openvpn_dns_hint),
            )
            val compLzoSwitch = SwitchMaterial(this@OpenVpnManageActivity).apply {
                text = "启用 LZO 帧头 (comp-lzo)"
                isChecked = !decrypted.compLzo.isNullOrBlank() &&
                    !decrypted.compLzo.equals("off", ignoreCase = true)
                setPadding(0, (10 * resources.displayMetrics.density).toInt(), 0, 0)
            }
            val compLzoHint = TextView(this@OpenVpnManageActivity).apply {
                text = "仅当服务端启用或推送 comp-lzo 时开启（如握手成功但数据不通）；现代未启用 LZO 的服务端开启会导致 lzo decompression failed 断连"
                textSize = 11.5f
                setTextColor(getColor(R.color.settings_summary))
            }
            container.addView(compLzoSwitch)
            container.addView(compLzoHint)

            val dialog = AlertDialog.Builder(this@OpenVpnManageActivity)
                .setTitle(R.string.proxy_openvpn_edit_profile)
                .setView(ScrollView(this@OpenVpnManageActivity).apply { addView(container) })
                .setPositiveButton(R.string.proxy_action_save, null)
                .setNegativeButton(android.R.string.cancel, null)
                .create()

            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val server = serverInput.text.toString().trim()
                    val port = portInput.text.toString().trim().toIntOrNull()
                    if (server.isEmpty()) {
                        toast("服务器地址不能为空")
                        return@setOnClickListener
                    }
                    if (port == null || port !in 1..65535) {
                        toast("端口必须在 1-65535 之间")
                        return@setOnClickListener
                    }
                    val proto = OvpnParser.normalizeProto(protoInput.text.toString().ifBlank { decrypted.proto })
                    val cipher = OvpnParser.normalizeCipher(cipherInput.text.toString().ifBlank { decrypted.cipher })
                    val auth = authInput.text.toString().trim().uppercase().ifBlank { decrypted.auth }

                    val updated = decrypted.copy(
                        name = nameInput.text.toString().trim().ifEmpty { decrypted.name },
                        server = server,
                        port = port,
                        proto = proto,
                        cipher = cipher,
                        auth = auth,
                        compLzo = if (compLzoSwitch.isChecked) "yes" else null,
                        username = userInput.text.toString().trim().ifEmpty { null },
                        password = passInput.text.toString().ifEmpty { null },
                        customDns = dnsInput.text.toString().trim().ifEmpty { null },
                    )
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            repository.saveOpenVpnProfile(updated)
                        }
                        dialog.dismiss()
                        loadProfiles()
                        if (repository.preferences.current().selectedOpenVpnId == updated.id &&
                            VpnStatusStore.read(this@OpenVpnManageActivity).state == VpnConnectionState.CONNECTED
                        ) {
                            DualProxyVpnService.reload(this@OpenVpnManageActivity)
                            toast(getString(R.string.proxy_reloaded_toast))
                        }
                    }
                }
            }
            dialog.show()
        }
    }

    private fun confirmExportOvpn(profile: OpenVpnProfileEntity) {
        lifecycleScope.launch {
            val decrypted = withContext(Dispatchers.IO) {
                repository.getOpenVpnProfileDecrypted(profile.id)
            } ?: profile

            val hasCreds = !decrypted.username.isNullOrBlank() || !decrypted.password.isNullOrBlank()
            if (!hasCreds) {
                pendingExportContent = OvpnExporter.exportToOvpn(decrypted, includeCredentials = false)
                exportDocumentLauncher.launch("${sanitizeFileName(decrypted.name)}.ovpn")
                return@launch
            }

            AlertDialog.Builder(this@OpenVpnManageActivity)
                .setTitle(R.string.proxy_openvpn_export_creds_title)
                .setMessage(R.string.proxy_openvpn_export_creds_msg)
                .setPositiveButton(R.string.proxy_openvpn_export_without_creds) { _, _ ->
                    pendingExportContent = OvpnExporter.exportToOvpn(decrypted, includeCredentials = false)
                    exportDocumentLauncher.launch("${sanitizeFileName(decrypted.name)}.ovpn")
                }
                .setNeutralButton(R.string.proxy_openvpn_export_with_creds) { _, _ ->
                    pendingExportContent = OvpnExporter.exportToOvpn(decrypted, includeCredentials = true)
                    exportDocumentLauncher.launch("${sanitizeFileName(decrypted.name)}.ovpn")
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun exportMihomoYaml(profile: OpenVpnProfileEntity) {
        lifecycleScope.launch {
            val decrypted = withContext(Dispatchers.IO) {
                repository.getOpenVpnProfileDecrypted(profile.id)
            } ?: profile
            pendingExportContent = OvpnExporter.exportStandaloneYaml(decrypted)
            exportDocumentLauncher.launch("${sanitizeFileName(decrypted.name)}-openvpn.yaml")
        }
    }

    private fun confirmDelete(profile: OpenVpnProfileEntity) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.proxy_delete_confirm, profile.name))
            .setPositiveButton(R.string.proxy_action_delete) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        repository.deleteOpenVpnProfile(profile.id)
                    }
                    loadProfiles()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun readTextFromUri(uri: Uri): String? = runCatching {
        contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
    }.getOrNull()

    private fun resolveDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "profile" }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}

private sealed class TunnelItem {
    data class OpenVpn(val profile: OpenVpnProfileEntity) : TunnelItem()
    data class Mesh(val profile: ProxyProfileEntity) : TunnelItem()
}

private class TunnelAdapter(
    private val onClick: (TunnelItem) -> Unit,
    private val onLongClick: (TunnelItem) -> Unit,
) : RecyclerView.Adapter<TunnelAdapter.VH>() {

    private val items = mutableListOf<TunnelItem>()
    private var activeOpenVpnId: String? = null
    private var activeMeshId: String? = null

    fun submit(list: List<TunnelItem>, selectedOpenVpnId: String?, selectedMeshId: String?) {
        items.clear()
        items.addAll(list)
        activeOpenVpnId = selectedOpenVpnId
        activeMeshId = selectedMeshId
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
        val isActive = when (item) {
            is TunnelItem.OpenVpn -> item.profile.id == activeOpenVpnId
            is TunnelItem.Mesh -> item.profile.id == activeMeshId
        }
        holder.bind(item, isActive)
    }

    class VH(
        itemView: View,
        private val onClick: (TunnelItem) -> Unit,
        private val onLongClick: (TunnelItem) -> Unit,
    ) : RecyclerView.ViewHolder(itemView) {
        private val cardRoot: View = itemView.findViewById(R.id.card_root)
        private val activeDot: View = itemView.findViewById(R.id.view_active_dot)
        private val nameText: TextView = itemView.findViewById(R.id.text_name)
        private val badgeText: TextView = itemView.findViewById(R.id.text_badge)
        private val endpointText: TextView = itemView.findViewById(R.id.text_endpoint)

        fun bind(item: TunnelItem, isActive: Boolean) {
            when (item) {
                is TunnelItem.OpenVpn -> {
                    nameText.text = item.profile.name
                    badgeText.text = "OPENVPN"
                    endpointText.text = "${item.profile.server}:${item.profile.port} · ${item.profile.proto.uppercase()} · ${item.profile.cipher} · ${item.profile.auth}"
                }
                is TunnelItem.Mesh -> {
                    nameText.text = item.profile.name
                    badgeText.text = item.profile.type.uppercase()
                    endpointText.text = item.profile.server.ifBlank { item.profile.type.uppercase() }
                }
            }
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
