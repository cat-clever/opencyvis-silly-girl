package ai.sillygirl.engine

import android.content.Context
import ai.sillygirl.config.ConfigRepository
import ai.sillygirl.db.ChatHistoryRepository
import ai.sillygirl.db.GlobalMemoryRepository
import ai.sillygirl.db.SkillRepository
import ai.sillygirl.llm.LLMClientFactory
import ai.sillygirl.llm.TextCompletionClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Runs the same memory extractor used after a task, but on demand for a
 * conversation chosen from the history list ("提取记忆").
 *
 * This is an explicit user action, so it ignores the auto-memory preference:
 * turning off automatic extraction should not stop a manual extract. The
 * extractor still protects user-authored memories and filters secrets.
 */
object ConversationMemoryExtraction {

    suspend fun extract(context: Context, conversationId: Long): List<ExtractedMemory> =
        withContext(Dispatchers.IO) {
            val messages = ChatHistoryRepository(context).getMessages(conversationId)
            val transcript = AutoMemoryExtractor.buildTranscript(messages)
            if (!AutoMemoryExtractor.shouldExtract(transcript)) return@withContext emptyList()

            val config = ConfigRepository(context)
            val client = LLMClientFactory.create(
                provider = config.apiProvider,
                apiKey = config.apiKey,
                model = config.model,
                baseUrl = config.baseUrl,
            )
            try {
                val textClient = client as? TextCompletionClient
                    ?: throw IllegalStateException("The current provider does not support text completion")
                AutoMemoryExtractor(
                    memoryRepository = GlobalMemoryRepository(context),
                    textClient = textClient,
                    skillRepository = SkillRepository(context),
                ).extractAndStore(transcript)
            } finally {
                runCatching { client.shutdown() }
            }
        }
}
