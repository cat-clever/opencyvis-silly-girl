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
import ai.sillygirl.BaseActivity
import ai.sillygirl.R
import ai.sillygirl.db.OpenVpnProfileEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Independent OpenVPN profile pool management: import `.ovpn` (file or paste,
 * with external certificate inlining), edit credentials/DNS, export `.ovpn`
 * (with plaintext credential safety prompt) or mihomo YAML, and delete.
 */
class OpenVpnManageActivity : BaseActivity() {

    private lateinit var repository: ProxyRepository
    private lateinit var adapter: OpenVpnAdapter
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
        findViewById<TextView>(R.id.text_title).setText(R.string.proxy_openvpn_manage_title)
        emptyView = findViewById<TextView>(R.id.text_empty).apply {
            setText(R.string.proxy_openvpn_empty)
        }

        adapter = OpenVpnAdapter(
            onClick = { showProfileActions(it) },
            onLongClick = { showProfileActions(it) },
        )
        findViewById<RecyclerView>(R.id.recycler_profiles).apply {
            layoutManager = LinearLayoutManager(this@OpenVpnManageActivity)
            adapter = this@OpenVpnManageActivity.adapter
        }

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<View>(R.id.btn_add).setOnClickListener { showImportMenu() }
    }

    override fun onResume() {
        super.onResume()
        loadProfiles()
    }

    private fun loadProfiles() {
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) { repository.getAllOpenVpnProfiles() }
            val activeId = repository.preferences.current().selectedOpenVpnId
            adapter.submit(list, activeId)
            emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun showImportMenu() {
        val options = arrayOf(
            getString(R.string.proxy_openvpn_import_file),
            getString(R.string.proxy_openvpn_import_paste),
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.proxy_openvpn_manage_title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> importOvpnFileLauncher.launch(arrayOf("*/*"))
                    1 -> showPasteOvpnDialog()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        repository.saveOpenVpnProfile(result.profile)
                    }
                    if (repository.preferences.current().selectedOpenVpnId == null) {
                        repository.preferences.setSelectedOpenVpnId(result.profile.id)
                    }
                    loadProfiles()
                    toast(getString(R.string.proxy_imported_count, 1))
                    if (result.requiresAuthUserPass) {
                        showEditAuthDialog(result.profile)
                    }
                }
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

private class OpenVpnAdapter(
    private val onClick: (OpenVpnProfileEntity) -> Unit,
    private val onLongClick: (OpenVpnProfileEntity) -> Unit,
) : RecyclerView.Adapter<OpenVpnAdapter.VH>() {

    private val items = mutableListOf<OpenVpnProfileEntity>()
    private var activeId: String? = null

    fun submit(list: List<OpenVpnProfileEntity>, selectedId: String?) {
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
        private val onClick: (OpenVpnProfileEntity) -> Unit,
        private val onLongClick: (OpenVpnProfileEntity) -> Unit,
    ) : RecyclerView.ViewHolder(itemView) {
        private val cardRoot: View = itemView.findViewById(R.id.card_root)
        private val activeDot: View = itemView.findViewById(R.id.view_active_dot)
        private val nameText: TextView = itemView.findViewById(R.id.text_name)
        private val badgeText: TextView = itemView.findViewById(R.id.text_badge)
        private val endpointText: TextView = itemView.findViewById(R.id.text_endpoint)

        fun bind(item: OpenVpnProfileEntity, isActive: Boolean) {
            nameText.text = item.name
            badgeText.text = item.proto.uppercase()
            endpointText.text = "${item.server}:${item.port} · ${item.cipher} · ${item.auth}"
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
