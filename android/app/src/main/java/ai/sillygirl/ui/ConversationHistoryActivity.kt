package ai.sillygirl.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import ai.sillygirl.BaseActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ai.sillygirl.R
import ai.sillygirl.db.ChatHistoryRepository
import ai.sillygirl.db.ConversationEntity
import ai.sillygirl.engine.ConversationMemoryExtraction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class ConversationHistoryActivity : BaseActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var historyRepo: ChatHistoryRepository
    private lateinit var adapter: ConversationHistoryAdapter
    private lateinit var sourceFiltersContainer: LinearLayout
    private var allConversations: List<ConversationEntity> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_conversation_history)

        historyRepo = ChatHistoryRepository(this)

        adapter = ConversationHistoryAdapter(
            this,
            onClick = { conv -> openDetail(conv) },
            onLongClick = { conv -> showConversationMenu(conv) }
        )

        sourceFiltersContainer = findViewById(R.id.container_source_filters)

        findViewById<RecyclerView>(R.id.recycler_conversations).apply {
            layoutManager = LinearLayoutManager(this@ConversationHistoryActivity)
            adapter = this@ConversationHistoryActivity.adapter
        }

        findViewById<Button>(R.id.btn_back).setOnClickListener { finish() }

        renderSourceFilters()
        loadConversations()
    }

    override fun onResume() {
        super.onResume()
        loadConversations()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun renderSourceFilters() {
        ConversationSourceTag.renderFilterPills(
            context = this,
            container = sourceFiltersContainer,
            conversations = allConversations,
            selectedSource = adapter.getSourceFilter(),
            onSelect = { selected ->
                adapter.setSourceFilter(selected)
                renderSourceFilters()
            },
        )
    }

    private fun loadConversations() {
        scope.launch {
            val conversations = historyRepo.getAllConversations()
            allConversations = conversations
            adapter.submitList(conversations)
            renderSourceFilters()
        }
    }

    private fun openDetail(conv: ConversationEntity) {
        val intent = Intent(this, ConversationDetailActivity::class.java).apply {
            putExtra("conversation_id", conv.id)
            putExtra("conversation_title", conv.title)
            putExtra("conversation_status", conv.status)
            putExtra("conversation_created_at", conv.createdAt)
        }
        startActivity(intent)
    }

    /** Long-press menu for a history row: extract memories, pin/unpin, delete. */
    private fun showConversationMenu(conv: ConversationEntity) {
        val actions = arrayOf(
            getString(R.string.conversation_menu_extract_memory),
            getString(
                if (conv.pinned) R.string.conversation_menu_unpin
                else R.string.conversation_menu_pin
            ),
            getString(R.string.routine_manage_delete)
        )
        AlertDialog.Builder(this)
            .setTitle(conv.title)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> extractMemories(conv)
                    1 -> togglePinned(conv)
                    2 -> confirmDelete(conv)
                }
            }
            .show()
    }

    private fun togglePinned(conv: ConversationEntity) {
        scope.launch {
            historyRepo.setPinned(conv.id, !conv.pinned)
            loadConversations()
        }
    }

    private fun extractMemories(conv: ConversationEntity) {
        Toast.makeText(this, R.string.conversation_memory_extracting, Toast.LENGTH_SHORT).show()
        scope.launch {
            val message = try {
                val extracted = ConversationMemoryExtraction.extract(this@ConversationHistoryActivity, conv.id)
                if (extracted.isEmpty()) {
                    getString(R.string.conversation_memory_none)
                } else {
                    getString(R.string.conversation_memory_extracted, extracted.size)
                }
            } catch (e: Exception) {
                getString(R.string.conversation_memory_failed, e.message ?: e.javaClass.simpleName)
            }
            Toast.makeText(this@ConversationHistoryActivity, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun confirmDelete(conv: ConversationEntity) {
        AlertDialog.Builder(this)
            .setTitle(R.string.home_delete_conversation_title)
            .setMessage(getString(R.string.home_delete_conversation_message, conv.title))
            .setPositiveButton(R.string.routine_manage_delete) { _, _ ->
                scope.launch {
                    historyRepo.deleteConversation(conv.id)
                    allConversations = allConversations.filterNot { it.id == conv.id }
                    adapter.removeConversation(conv.id)
                    renderSourceFilters()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }
}
