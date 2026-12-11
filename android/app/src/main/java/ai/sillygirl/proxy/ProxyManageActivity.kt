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
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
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
    }

    override fun onResume() {
        super.onResume()
        loadProfiles()
    }

    private fun loadProfiles() {
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) { repository.getAllProxyProfiles() }
            currentList = list
            val activeId = repository.preferences.current().selectedProxyId
            adapter.submit(list, activeId)
            emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun showImportMenu() {
        val options = arrayOf(
            getString(R.string.proxy_nodes_import_uri),
            getString(R.string.proxy_nodes_import_yaml),
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.proxy_nodes_manage_title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showPasteUriDialog()
                    1 -> importYamlLauncher.launch(arrayOf("*/*"))
                }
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
        val options = arrayOf(
            getString(R.string.proxy_action_select_active),
            getString(R.string.proxy_nodes_edit),
            getString(R.string.proxy_nodes_copy_uri),
            getString(R.string.proxy_nodes_show_qr),
            getString(R.string.proxy_nodes_export_yaml),
            getString(R.string.proxy_action_delete),
        )
        AlertDialog.Builder(this)
            .setTitle(profile.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        repository.preferences.setSelectedProxyId(profile.id)
                        loadProfiles()
                        if (VpnStatusStore.read(this).state == VpnConnectionState.CONNECTED) {
                            DualProxyVpnService.reload(this)
                            toast(getString(R.string.proxy_reloaded_toast))
                        }
                    }
                    1 -> showEditNodeDialog(profile)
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

    private fun showEditNodeDialog(profile: ProxyProfileEntity) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }

        fun addField(label: String, initial: String, inputTypeFlags: Int = InputType.TYPE_CLASS_TEXT): EditText {
            val tv = TextView(this).apply {
                text = label
                textSize = 12f
                setTextColor(getColor(R.color.settings_summary))
                setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0, 0)
            }
            val et = EditText(this).apply {
                setSingleLine(true)
                inputType = inputTypeFlags
                setText(initial)
            }
            container.addView(tv)
            container.addView(et)
            return et
        }

        val nameInput = addField("节点名称", profile.name)
        val typeInput = addField("协议类型 (vless / trojan / vmess / ss / hysteria2)", profile.type)
        val serverInput = addField(getString(R.string.proxy_field_server), profile.server)
        val portInput = addField(getString(R.string.proxy_field_port), profile.port.toString(), InputType.TYPE_CLASS_NUMBER)

        val yamlLabel = TextView(this).apply {
            text = getString(R.string.proxy_nodes_edit_yaml_label)
            textSize = 12f
            setTextColor(getColor(R.color.settings_summary))
            setPadding(0, (12 * resources.displayMetrics.density).toInt(), 0, 0)
        }
        val yamlInput = EditText(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12.5f
            minLines = 8
            maxLines = 18
            setText(profile.yamlSnippet)
        }
        container.addView(yamlLabel)
        container.addView(yamlInput)

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.proxy_nodes_edit)
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(R.string.proxy_action_save, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val newName = nameInput.text.toString().trim()
                val newType = typeInput.text.toString().trim().lowercase()
                val newServer = serverInput.text.toString().trim()
                val newPort = portInput.text.toString().trim().toIntOrNull()
                val rawYaml = yamlInput.text.toString().trim()

                if (newName.isEmpty() || newType.isEmpty() || newServer.isEmpty()) {
                    toast("名称、协议类型与服务器地址不能为空")
                    return@setOnClickListener
                }
                if (newPort == null || newPort !in 1..65535) {
                    toast("端口必须在 1-65535 之间")
                    return@setOnClickListener
                }
                if (rawYaml.isEmpty()) {
                    toast("YAML 配置不能为空")
                    return@setOnClickListener
                }

                // Sync edited top-level fields back into yamlSnippet so both stay consistent
                val syncedYaml = syncTopLevelYamlFields(
                    yamlSnippet = rawYaml,
                    name = newName,
                    type = newType,
                    server = newServer,
                    port = newPort,
                )

                val updated = profile.copy(
                    name = newName,
                    type = newType,
                    server = newServer,
                    port = newPort,
                    yamlSnippet = syncedYaml,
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

    private fun syncTopLevelYamlFields(
        yamlSnippet: String,
        name: String,
        type: String,
        server: String,
        port: Int,
    ): String {
        val updates = linkedMapOf(
            "name" to OvpnExporter.yamlQuote(name),
            "type" to type,
            "server" to OvpnExporter.yamlQuote(server),
            "port" to port.toString(),
        )
        val seen = mutableSetOf<String>()
        val result = mutableListOf<String>()

        for (line in yamlSnippet.lines()) {
            val isTopLevel = line.isNotEmpty() && !line.startsWith(" ") && !line.startsWith("\t")
            if (isTopLevel && line.contains(':')) {
                val key = line.substringBefore(':').trim().lowercase()
                val replacement = updates[key]
                if (replacement != null) {
                    result += "$key: $replacement"
                    seen += key
                    continue
                }
            }
            result += line
        }

        // Prepend any missing required fields
        val missing = updates.filterKeys { it !in seen }.map { (k, v) -> "$k: $v" }
        return (missing + result).joinToString("\n").trimEnd()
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
