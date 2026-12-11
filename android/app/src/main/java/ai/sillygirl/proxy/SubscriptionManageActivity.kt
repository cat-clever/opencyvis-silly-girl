package ai.sillygirl.proxy

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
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
import ai.sillygirl.db.ProxySubscriptionEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Manages full Clash/mihomo subscription profiles (URL subscriptions & local
 * complete YAML configs with `proxies`, `proxy-groups`, `proxy-providers`,
 * `rule-providers`, and `rules`).
 */
class SubscriptionManageActivity : BaseActivity() {

    private lateinit var repository: ProxyRepository
    private lateinit var adapter: SubscriptionAdapter
    private lateinit var emptyView: TextView
    private var pendingExportContent: String? = null

    private val importYamlLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val fileName = resolveDisplayName(uri) ?: "本地配置"
            val content = readTextFromUri(uri)
            if (content.isNullOrBlank()) {
                toast("无法读取 YAML 文件")
                return@registerForActivityResult
            }
            importLocalYaml(content, fileName)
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
        findViewById<TextView>(R.id.text_title).setText(R.string.proxy_sub_manage_title)
        emptyView = findViewById<TextView>(R.id.text_empty).apply {
            setText(R.string.proxy_sub_empty)
        }

        adapter = SubscriptionAdapter(
            onClick = { showSubscriptionActions(it) },
            onLongClick = { showSubscriptionActions(it) },
        )
        findViewById<RecyclerView>(R.id.recycler_profiles).apply {
            layoutManager = LinearLayoutManager(this@SubscriptionManageActivity)
            adapter = this@SubscriptionManageActivity.adapter
        }

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<View>(R.id.btn_add).setOnClickListener { showAddMenu() }
    }

    override fun onResume() {
        super.onResume()
        loadSubscriptions()
    }

    private fun loadSubscriptions() {
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) { repository.getAllSubscriptions() }
            val activeId = repository.preferences.current().selectedSubscriptionId
            adapter.submit(list, activeId)
            emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun showAddMenu() {
        val options = arrayOf(
            getString(R.string.proxy_sub_add_url),
            getString(R.string.proxy_sub_import_file),
            getString(R.string.proxy_sub_import_paste),
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.proxy_sub_manage_title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showAddUrlDialog(null)
                    1 -> importYamlLauncher.launch(arrayOf("*/*"))
                    2 -> showPasteYamlDialog()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showAddUrlDialog(existing: ProxySubscriptionEntity?) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val nameInput = EditText(this).apply {
            hint = getString(R.string.proxy_sub_name_hint)
            setSingleLine(true)
            setText(existing?.name.orEmpty())
        }
        val urlInput = EditText(this).apply {
            hint = getString(R.string.proxy_sub_url_hint)
            minLines = 2
            maxLines = 4
            setText(existing?.url.orEmpty())
        }
        container.addView(nameInput)
        container.addView(urlInput)

        AlertDialog.Builder(this)
            .setTitle(if (existing == null) R.string.proxy_sub_add_url else R.string.proxy_sub_edit)
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val url = urlInput.text.toString().trim()
                val name = nameInput.text.toString().trim().ifEmpty { null }
                if (url.isBlank()) {
                    toast("请输入订阅链接")
                    return@setPositiveButton
                }
                fetchAndSaveSubscription(
                    url = url,
                    nameOverride = name,
                    existingId = existing?.id,
                    existingCreatedAt = existing?.createdAt,
                )
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showPasteYamlDialog() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val nameInput = EditText(this).apply {
            hint = getString(R.string.proxy_sub_name_hint)
            setSingleLine(true)
        }
        val contentInput = EditText(this).apply {
            hint = "粘贴完整 mihomo / Clash YAML 配置…"
            minLines = 6
            maxLines = 12
        }
        container.addView(nameInput)
        container.addView(contentInput)

        AlertDialog.Builder(this)
            .setTitle(R.string.proxy_sub_import_paste)
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val raw = contentInput.text.toString()
                if (raw.isBlank()) return@setPositiveButton
                val name = nameInput.text.toString().trim().ifEmpty { "本地配置" }
                importLocalYaml(raw, name)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun fetchAndSaveSubscription(
        url: String,
        nameOverride: String?,
        existingId: String?,
        existingCreatedAt: Long?,
    ) {
        toast(getString(R.string.proxy_sub_updating))
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                SubscriptionFetcher.fetchFromUrl(
                    url = url,
                    nameOverride = nameOverride,
                    existingId = existingId,
                    existingCreatedAt = existingCreatedAt,
                )
            }
            result.onFailure { err ->
                AlertDialog.Builder(this@SubscriptionManageActivity)
                    .setTitle("订阅更新失败")
                    .setMessage(err.message ?: "未知错误")
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }.onSuccess { entity ->
                withContext(Dispatchers.IO) {
                    repository.saveSubscription(entity)
                }
                val sel = repository.preferences.current()
                if (!sel.hasAnyProxyTrack) {
                    repository.preferences.setSelectedSubscriptionId(entity.id)
                } else if (sel.selectedSubscriptionId == entity.id &&
                    VpnStatusStore.read(this@SubscriptionManageActivity).state == VpnConnectionState.CONNECTED
                ) {
                    DualProxyVpnService.reload(this@SubscriptionManageActivity)
                }
                loadSubscriptions()
                toast(getString(R.string.proxy_sub_updated_toast, entity.nodeCount, entity.ruleCount))
            }
        }
    }

    private fun importLocalYaml(raw: String, name: String) {
        val result = SubscriptionFetcher.parseLocalContent(raw, name)
        result.onFailure { err ->
            AlertDialog.Builder(this)
                .setTitle("导入失败")
                .setMessage(err.message ?: "无法解析配置文件")
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }.onSuccess { entity ->
            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    repository.saveSubscription(entity)
                }
                if (!repository.preferences.current().hasAnyProxyTrack) {
                    repository.preferences.setSelectedSubscriptionId(entity.id)
                }
                loadSubscriptions()
                toast(getString(R.string.proxy_sub_updated_toast, entity.nodeCount, entity.ruleCount))
            }
        }
    }

    private fun showSubscriptionActions(sub: ProxySubscriptionEntity) {
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions += getString(R.string.proxy_action_select_active) to {
            repository.preferences.setSelectedSubscriptionId(sub.id)
            loadSubscriptions()
            if (VpnStatusStore.read(this).state == VpnConnectionState.CONNECTED) {
                DualProxyVpnService.reload(this)
                toast(getString(R.string.proxy_reloaded_toast))
            }
        }
        if (!sub.url.isNullOrBlank()) {
            actions += getString(R.string.proxy_sub_update_now) to {
                fetchAndSaveSubscription(
                    url = sub.url,
                    nameOverride = sub.name,
                    existingId = sub.id,
                    existingCreatedAt = sub.createdAt,
                )
            }
            actions += getString(R.string.proxy_sub_edit) to { showAddUrlDialog(sub) }
        }
        actions += getString(R.string.proxy_sub_export_yaml) to {
            pendingExportContent = sub.rawYaml
            val safe = sub.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "subscription" }
            exportYamlLauncher.launch("$safe.yaml")
        }
        actions += getString(R.string.proxy_action_delete) to { confirmDelete(sub) }

        AlertDialog.Builder(this)
            .setTitle(sub.name)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions[which].second()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmDelete(sub: ProxySubscriptionEntity) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.proxy_delete_confirm, sub.name))
            .setPositiveButton(R.string.proxy_action_delete) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        repository.deleteSubscription(sub.id)
                    }
                    loadSubscriptions()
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

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}

private class SubscriptionAdapter(
    private val onClick: (ProxySubscriptionEntity) -> Unit,
    private val onLongClick: (ProxySubscriptionEntity) -> Unit,
) : RecyclerView.Adapter<SubscriptionAdapter.VH>() {

    private val items = mutableListOf<ProxySubscriptionEntity>()
    private var activeId: String? = null

    fun submit(list: List<ProxySubscriptionEntity>, selectedId: String?) {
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
        private val onClick: (ProxySubscriptionEntity) -> Unit,
        private val onLongClick: (ProxySubscriptionEntity) -> Unit,
    ) : RecyclerView.ViewHolder(itemView) {
        private val cardRoot: View = itemView.findViewById(R.id.card_root)
        private val activeDot: View = itemView.findViewById(R.id.view_active_dot)
        private val nameText: TextView = itemView.findViewById(R.id.text_name)
        private val badgeText: TextView = itemView.findViewById(R.id.text_badge)
        private val endpointText: TextView = itemView.findViewById(R.id.text_endpoint)

        fun bind(item: ProxySubscriptionEntity, isActive: Boolean) {
            nameText.text = item.name
            badgeText.text = if (item.url != null) "URL" else "YAML"
            val parts = mutableListOf<String>()
            parts += "${item.nodeCount} 节点"
            if (item.groupCount > 0) parts += "${item.groupCount} 策略组"
            if (item.ruleCount > 0) parts += "${item.ruleCount} 规则"
            val total = item.totalBytes
            if (total != null && total > 0L) {
                val used = (item.uploadBytes ?: 0L) + (item.downloadBytes ?: 0L)
                parts += "${VpnStatusStore.formatBytes(used)} / ${VpnStatusStore.formatBytes(total)}"
            }
            endpointText.text = parts.joinToString(" · ")
            activeDot.setBackgroundResource(
                if (isActive) R.drawable.bg_ai_radio_active else R.drawable.bg_ai_radio_inactive
            )
            cardRoot.setBackgroundResource(
                if (isActive) R.drawable.bg_ai_profile_card_active else R.drawable.bg_ai_profile_card
            )
            itemView.setOnClickListener { onClick(item) }
            itemView.setOnLongClickListener {
                onLongClick(item)
                true
            }
        }
    }
}
