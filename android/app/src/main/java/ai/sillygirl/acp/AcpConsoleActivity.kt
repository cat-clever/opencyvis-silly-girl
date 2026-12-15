package ai.sillygirl.acp

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ai.sillygirl.BaseActivity
import ai.sillygirl.R
import ai.sillygirl.ui.ChatMarkdown
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Standalone bubble-chat console for direct multi-turn interaction with a
 * remote ACP server (e.g. `agy acp` on a VPS).
 *
 * Uses [AcpSessionStore] to keep the active WebSocket session and transcript
 * alive across activity exits so reopening is instant.
 */
class AcpConsoleActivity : BaseActivity() {

    companion object {
        const val EXTRA_SERVER_ID = "acp_server_id"
        private const val STREAM_FLUSH_INTERVAL_MS = 50L
    }

    private lateinit var repository: AcpServerRepository
    private lateinit var textServerName: TextView
    private lateinit var textConnectionStatus: TextView
    private lateinit var recyclerChat: RecyclerView
    private lateinit var textEmptyChat: TextView
    private lateinit var permissionBar: LinearLayout
    private lateinit var textPermissionTitle: TextView
    private lateinit var permissionButtons: LinearLayout
    private lateinit var inputPrompt: EditText
    private lateinit var btnSendStop: Button

    private val adapter = AcpChatAdapter(AcpSessionStore.messages) { text -> copyToClipboard(text) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var currentServer: AcpServerConfig? = null
    private var stateJob: Job? = null
    private var eventsJob: Job? = null
    private var connectJob: Job? = null
    private var activeTurnJob: Job? = null
    private var streamingAgentIndex: Int = -1
    private var streamingThoughtIndex: Int = -1
    private var pendingDirtyItem: AcpSessionStore.ChatItem? = null
    private var flushScheduled: Boolean = false

    private val flushStreamRunnable = Runnable {
        flushScheduled = false
        val item = pendingDirtyItem
        pendingDirtyItem = null
        if (item != null && adapter.notifyItemUpdated(item)) {
            scrollToBottom()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_acp_console)

        repository = AcpServerRepository(this)
        adapter.setShowThoughts(repository.showThoughts())
        textServerName = findViewById(R.id.text_server_name)
        textConnectionStatus = findViewById(R.id.text_connection_status)
        recyclerChat = findViewById(R.id.recycler_acp_chat)
        textEmptyChat = findViewById(R.id.text_empty_chat)
        permissionBar = findViewById(R.id.permission_bar)
        textPermissionTitle = findViewById(R.id.text_permission_title)
        permissionButtons = findViewById(R.id.permission_buttons)
        inputPrompt = findViewById(R.id.input_prompt)
        btnSendStop = findViewById(R.id.btn_send_stop)

        recyclerChat.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        recyclerChat.adapter = adapter
        recyclerChat.itemAnimator = null // Avoid flicker during streaming updates

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<View>(R.id.server_selector).setOnClickListener { showServerPicker() }
        findViewById<View>(R.id.btn_new_session).setOnClickListener { startFreshSession() }
        findViewById<View>(R.id.btn_acp_settings).setOnClickListener {
            startActivity(Intent(this, AcpSettingsActivity::class.java))
        }

        inputPrompt.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                onSendOrStop()
                true
            } else {
                false
            }
        }
        btnSendStop.setOnClickListener { onSendOrStop() }

        val requestedId = intent.getStringExtra(EXTRA_SERVER_ID)
        val initial = requestedId?.let { repository.findById(it) } ?: repository.getActiveOrFirst()
        if (initial == null) {
            toast(getString(R.string.acp_no_server_configured))
            startActivity(Intent(this, AcpSettingsActivity::class.java))
            finish()
            return
        }
        attachOrConnect(initial)
    }

    override fun onResume() {
        super.onResume()
        adapter.setShowThoughts(repository.showThoughts())
        updateEmptyState()
        val active = currentServer?.let { repository.findById(it.id) } ?: repository.getActiveOrFirst()
        if (active == null) {
            currentServer = null
            detachCollectors()
            AcpSessionStore.clear()
            adapter.refresh()
            updateEmptyState()
            textServerName.text = getString(R.string.acp_console_title)
            textConnectionStatus.text = getString(R.string.acp_no_server_configured)
            return
        }
        if (currentServer == null || currentServer?.id != active.id ||
            currentServer?.url != active.url || currentServer?.token != active.token ||
            currentServer?.cwd != active.cwd ||
            currentServer?.allowSelfSignedCert != active.allowSelfSignedCert
        ) {
            attachOrConnect(active)
        } else {
            currentServer = active
            AcpSessionStore.updateServerMeta(active)
            textServerName.text = active.name
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(flushStreamRunnable)
        // Detach UI collectors only — keep the WebSocket session alive in AcpSessionStore
        detachCollectors()
        super.onDestroy()
    }

    private fun attachOrConnect(server: AcpServerConfig) {
        currentServer = server
        repository.setActiveServerId(server.id)
        textServerName.text = server.name
        hidePermissionBar()

        if (AcpSessionStore.matches(server)) {
            AcpSessionStore.updateServerMeta(server)
            val existingSession = AcpSessionStore.session!!
            attachSessionCollectors(existingSession)
            adapter.refresh()
            updateEmptyState()
            scrollToBottom()
            return
        }

        if (AcpSessionStore.matchesConfig(server)) {
            AcpSessionStore.updateServerMeta(server)
            val existingSession = AcpSessionStore.session!!
            attachSessionCollectors(existingSession)
            adapter.refresh()
            updateEmptyState()
            scrollToBottom()
            launchConnect(existingSession)
            return
        }

        selectAndConnect(server)
    }

    private fun selectAndConnect(server: AcpServerConfig) {
        detachCollectors()
        connectJob?.cancel()
        connectJob = null
        activeTurnJob?.cancel()
        activeTurnJob = null
        currentServer = server
        repository.setActiveServerId(server.id)
        textServerName.text = server.name
        streamingAgentIndex = -1
        streamingThoughtIndex = -1
        hidePermissionBar()

        val newSession = AcpInteractiveSession(server)
        AcpSessionStore.replace(server, newSession)
        adapter.refresh()
        updateEmptyState()
        attachSessionCollectors(newSession)
        launchConnect(newSession)
    }

    private fun launchConnect(session: AcpInteractiveSession) {
        connectJob?.cancel()
        connectJob = lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { session.connectSerialized() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                appendSystemMessage(getString(R.string.acp_connect_failed, e.message ?: e.javaClass.simpleName))
            }
        }
    }

    private fun attachSessionCollectors(s: AcpInteractiveSession) {
        detachCollectors()
        updateConnectionUi(s.state.value)
        stateJob = lifecycleScope.launch {
            s.state.collect { st -> updateConnectionUi(st) }
        }
        eventsJob = lifecycleScope.launch {
            s.events.collect { event -> handleAcpEvent(event) }
        }
    }

    private fun detachCollectors() {
        stateJob?.cancel()
        stateJob = null
        eventsJob?.cancel()
        eventsJob = null
    }

    private fun startFreshSession() {
        val active = currentServer ?: return
        val s = AcpSessionStore.session
        if (s == null) {
            selectAndConnect(active)
            return
        }
        connectJob?.cancel()
        connectJob = null
        if (s.state.value == AcpConnectionState.BUSY) {
            s.cancelCurrentTurn()
        }
        activeTurnJob?.cancel()
        activeTurnJob = null
        hidePermissionBar()
        AcpSessionStore.messages.clear()
        adapter.refresh()
        streamingAgentIndex = -1
        streamingThoughtIndex = -1
        updateEmptyState()
        connectJob = lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { s.startNewSessionSerialized() }
                appendSystemMessage(getString(R.string.acp_session_reset))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                appendSystemMessage(getString(R.string.acp_connect_failed, e.message ?: e.javaClass.simpleName))
            }
        }
    }

    private fun onSendOrStop() {
        val s = AcpSessionStore.session
        if (s != null && s.state.value == AcpConnectionState.BUSY) {
            s.cancelCurrentTurn()
            activeTurnJob?.cancel()
            hidePermissionBar()
            return
        }
        val prompt = inputPrompt.text.toString().trim()
        if (prompt.isEmpty()) return
        val active = currentServer ?: run {
            startActivity(Intent(this, AcpSettingsActivity::class.java))
            return
        }

        inputPrompt.text.clear()
        hidePermissionBar()
        streamingAgentIndex = -1
        streamingThoughtIndex = -1
        addChatItem(AcpSessionStore.ChatItem(AcpSessionStore.ChatItem.Type.USER, prompt))

        activeTurnJob = lifecycleScope.launch {
            try {
                val activeSession = AcpSessionStore.session ?: AcpInteractiveSession(active).also {
                    AcpSessionStore.replace(active, it)
                    attachSessionCollectors(it)
                }
                withContext(Dispatchers.IO) { activeSession.sendPromptSerialized(prompt) }
            } catch (_: CancellationException) {
                appendSystemMessage(getString(R.string.acp_turn_cancelled))
            } catch (e: Exception) {
                appendSystemMessage(getString(R.string.acp_error_prefix, e.message ?: e.javaClass.simpleName))
            } finally {
                flushPendingStreamImmediately()
                streamingAgentIndex = -1
                streamingThoughtIndex = -1
                hidePermissionBar()
            }
        }
    }

    private fun handleAcpEvent(event: AcpEvent) {
        when (event) {
            is AcpEvent.Connected -> {
                appendSystemMessage(getString(R.string.acp_connected_banner, event.agentLabel))
            }
            is AcpEvent.ThoughtChunk -> {
                if (streamingThoughtIndex < 0) {
                    streamingThoughtIndex = addChatItem(
                        AcpSessionStore.ChatItem(AcpSessionStore.ChatItem.Type.THOUGHT, event.text)
                    )
                } else {
                    appendToItemThrottled(streamingThoughtIndex, event.text)
                }
            }
            is AcpEvent.ToolUpdate -> {
                flushPendingStreamImmediately()
                streamingAgentIndex = -1
                addChatItem(AcpSessionStore.ChatItem(AcpSessionStore.ChatItem.Type.TOOL, event.title))
            }
            is AcpEvent.MessageChunk -> {
                streamingThoughtIndex = -1
                if (streamingAgentIndex < 0) {
                    streamingAgentIndex = addChatItem(
                        AcpSessionStore.ChatItem(AcpSessionStore.ChatItem.Type.AGENT, event.text)
                    )
                } else {
                    appendToItemThrottled(streamingAgentIndex, event.text)
                }
            }
            is AcpEvent.PermissionRequested -> showPermissionBar(event.prompt)
            is AcpEvent.TurnFinished -> {
                flushPendingStreamImmediately()
                streamingAgentIndex = -1
                streamingThoughtIndex = -1
                hidePermissionBar()
            }
            is AcpEvent.Error -> {
                flushPendingStreamImmediately()
                appendSystemMessage(getString(R.string.acp_error_prefix, event.message))
            }
            is AcpEvent.Disconnected -> {
                flushPendingStreamImmediately()
                hidePermissionBar()
            }
        }
    }

    private fun addChatItem(item: AcpSessionStore.ChatItem): Int {
        AcpSessionStore.messages.add(item)
        val idx = AcpSessionStore.messages.lastIndex
        if (adapter.onItemAdded(item)) {
            updateEmptyState()
            scrollToBottom()
        }
        return idx
    }

    private fun appendToItemThrottled(index: Int, delta: String) {
        if (index !in AcpSessionStore.messages.indices) return
        val item = AcpSessionStore.messages[index]
        item.text += delta
        if (adapter.isVisible(item)) {
            pendingDirtyItem = item
            if (!flushScheduled) {
                flushScheduled = true
                mainHandler.postDelayed(flushStreamRunnable, STREAM_FLUSH_INTERVAL_MS)
            }
        }
    }

    private fun flushPendingStreamImmediately() {
        mainHandler.removeCallbacks(flushStreamRunnable)
        flushScheduled = false
        val item = pendingDirtyItem
        pendingDirtyItem = null
        if (item != null && adapter.notifyItemUpdated(item)) {
            scrollToBottom()
        }
    }

    private fun showPermissionBar(prompt: AcpProtocol.PermissionPrompt) {
        textPermissionTitle.text = getString(R.string.acp_permission_request_title, prompt.title)
        permissionButtons.removeAllViews()
        val options = prompt.options
        if (options.isEmpty()) {
            addPermissionButton(getString(R.string.acp_permission_cancel)) {
                AcpSessionStore.session?.respondPermission(prompt.requestId, null)
                hidePermissionBar()
            }
        } else {
            for (opt in options.take(3)) {
                addPermissionButton(opt.name) {
                    AcpSessionStore.session?.respondPermission(prompt.requestId, opt.optionId)
                    hidePermissionBar()
                }
            }
        }
        permissionBar.visibility = View.VISIBLE
    }

    private fun addPermissionButton(label: String, onClick: () -> Unit) {
        val btn = Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 12.5f
            setOnClickListener { onClick() }
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = (6 * resources.displayMetrics.density).toInt() }
        permissionButtons.addView(btn, lp)
    }

    private fun hidePermissionBar() {
        permissionBar.visibility = View.GONE
        permissionButtons.removeAllViews()
    }

    private fun showServerPicker() {
        val servers = repository.load()
        if (servers.isEmpty()) {
            startActivity(Intent(this, AcpSettingsActivity::class.java))
            return
        }
        val labels = servers.map { "${it.name} (${it.displayHost()})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.acp_select_server)
            .setItems(labels) { _, which ->
                val chosen = servers[which]
                if (chosen.id != currentServer?.id) {
                    selectAndConnect(chosen)
                }
            }
            .setNeutralButton(R.string.acp_manage_servers) { _, _ ->
                startActivity(Intent(this, AcpSettingsActivity::class.java))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateConnectionUi(state: AcpConnectionState) {
        textConnectionStatus.text = when (state) {
            AcpConnectionState.DISCONNECTED -> getString(R.string.acp_status_disconnected)
            AcpConnectionState.CONNECTING -> getString(R.string.acp_status_connecting)
            AcpConnectionState.CONNECTED -> getString(R.string.acp_status_connected)
            AcpConnectionState.BUSY -> getString(R.string.acp_status_running)
        }
        btnSendStop.text = if (state == AcpConnectionState.BUSY) {
            getString(R.string.acp_btn_stop)
        } else {
            getString(R.string.acp_btn_send)
        }
    }

    private fun appendSystemMessage(text: String) {
        addChatItem(AcpSessionStore.ChatItem(AcpSessionStore.ChatItem.Type.SYSTEM, text))
    }

    private fun updateEmptyState() {
        textEmptyChat.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
    }

    private fun scrollToBottom() {
        if (adapter.itemCount > 0) {
            recyclerChat.scrollToPosition(adapter.itemCount - 1)
        }
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("acp_message", text))
        toast(getString(R.string.acp_copied))
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}

internal class AcpChatAdapter(
    private val sourceItems: List<AcpSessionStore.ChatItem>,
    private val onLongPressCopy: (String) -> Unit,
) : RecyclerView.Adapter<AcpChatAdapter.Holder>() {

    private var showThoughts: Boolean = true
    private val visibleItems: MutableList<AcpSessionStore.ChatItem> = mutableListOf()

    init {
        rebuildVisibleItems()
    }

    fun isVisible(item: AcpSessionStore.ChatItem): Boolean =
        showThoughts || item.type != AcpSessionStore.ChatItem.Type.THOUGHT

    fun setShowThoughts(show: Boolean) {
        if (showThoughts == show) return
        showThoughts = show
        refresh()
    }

    fun refresh() {
        rebuildVisibleItems()
        notifyDataSetChanged()
    }

    fun onItemAdded(item: AcpSessionStore.ChatItem): Boolean {
        if (!isVisible(item)) return false
        visibleItems.add(item)
        notifyItemInserted(visibleItems.lastIndex)
        return true
    }

    fun notifyItemUpdated(item: AcpSessionStore.ChatItem): Boolean {
        for (i in visibleItems.lastIndex downTo 0) {
            if (visibleItems[i] === item) {
                notifyItemChanged(i)
                return true
            }
        }
        return false
    }

    private fun rebuildVisibleItems() {
        visibleItems.clear()
        for (item in sourceItems) {
            if (isVisible(item)) visibleItems.add(item)
        }
    }

    override fun getItemCount(): Int = visibleItems.size

    override fun getItemViewType(position: Int): Int = visibleItems[position].type.ordinal

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val ctx = parent.context
        val density = ctx.resources.displayMetrics.density
        val type = AcpSessionStore.ChatItem.Type.entries[viewType]
        return when (type) {
            AcpSessionStore.ChatItem.Type.USER -> {
                val view = LayoutInflater.from(ctx).inflate(R.layout.item_chat_user, parent, false)
                Holder(view, view.findViewById(R.id.text_message))
            }
            AcpSessionStore.ChatItem.Type.AGENT -> {
                val view = LayoutInflater.from(ctx).inflate(R.layout.item_chat_agent, parent, false)
                Holder(view, view.findViewById(R.id.text_message))
            }
            AcpSessionStore.ChatItem.Type.TOOL -> {
                val container = FrameLayout(ctx).apply {
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    setPadding(0, (4 * density).toInt(), 0, (4 * density).toInt())
                }
                val tv = TextView(ctx).apply {
                    setBackgroundResource(R.drawable.bg_tool_capsule)
                    setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_medium))
                    textSize = 12.5f
                    setPadding(
                        (12 * density).toInt(),
                        (6 * density).toInt(),
                        (12 * density).toInt(),
                        (6 * density).toInt(),
                    )
                }
                container.addView(tv, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ))
                Holder(container, tv)
            }
            AcpSessionStore.ChatItem.Type.THOUGHT, AcpSessionStore.ChatItem.Type.SYSTEM -> {
                val container = FrameLayout(ctx).apply {
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    setPadding(0, (4 * density).toInt(), 0, (4 * density).toInt())
                }
                val tv = TextView(ctx).apply {
                    setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_medium))
                    textSize = if (type == AcpSessionStore.ChatItem.Type.THOUGHT) 13f else 12f
                    if (type == AcpSessionStore.ChatItem.Type.SYSTEM) {
                        gravity = Gravity.CENTER_HORIZONTAL
                    }
                }
                container.addView(tv, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ))
                Holder(container, tv)
            }
        }
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = visibleItems[position]
        when (item.type) {
            AcpSessionStore.ChatItem.Type.AGENT -> {
                ChatMarkdown.render(holder.textView, item.text)
            }
            AcpSessionStore.ChatItem.Type.THOUGHT -> {
                ChatMarkdown.render(holder.textView, "💭 ${item.text}")
            }
            AcpSessionStore.ChatItem.Type.TOOL -> {
                holder.textView.movementMethod = null
                holder.textView.text = "⚙ ${item.text}"
            }
            else -> {
                holder.textView.movementMethod = null
                holder.textView.text = item.text
            }
        }
        holder.textView.setOnLongClickListener {
            onLongPressCopy(item.text)
            true
        }
    }

    class Holder(itemView: View, val textView: TextView) : RecyclerView.ViewHolder(itemView)
}
