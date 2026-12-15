package ai.sillygirl.config

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import ai.sillygirl.db.AppDatabase
import ai.sillygirl.db.BundledSkills
import ai.sillygirl.db.ChatMessageEntity
import ai.sillygirl.db.ConversationEntity
import ai.sillygirl.ui.MessageType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConfigBackupManagerTest {

    @Test
    fun roundTrip_preservesAllPrefsAndFiles() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // Populate main config (AI, IM, FRP, Web Remote, Blacklist, UI, Int/Long/Float)
        val mainPrefs = context.getSharedPreferences(ConfigRepository.PREFS_NAME, Context.MODE_PRIVATE)
        mainPrefs.edit()
            .clear()
            .putString("api_provider", "deepseek")
            .putString("api_key", "sk-secret-123")
            .putString("telegram_bot_token", "tg-token-abc")
            .putString("web_remote_frp_server_addr", "frp.example.com")
            .putBoolean("web_remote_frp_enabled", true)
            .putInt("launcher_icon_variant", 3)
            .putLong("sample_long", 9876543210L)
            .putFloat("sample_float", 1.25f)
            .putStringSet("app_blacklist", setOf("com.bank.a", "com.bank.b"))
            .commit()

        // Populate AI profiles & ACP servers
        context.getSharedPreferences("sillygirl_profiles", Context.MODE_PRIVATE)
            .edit().clear()
            .putString("profiles_json", """[{"name":"DeepSeek","provider":"deepseek"},{"name":"OpenAI","provider":"openai"}]""")
            .commit()
        context.getSharedPreferences("sillygirl_acp_servers", Context.MODE_PRIVATE)
            .edit().clear()
            .putString("servers_json", """[{"id":"1","name":"MyVPS","url":"wss://vps.example.com"}]""")
            .putString("active_server_id", "1")
            .commit()

        // Populate file-backed configs: MCP, Bookmarks, Soul & Soul library
        val mcpFile = File(context.filesDir, "alpine-rootfs/var/sillygirl/mcp-servers/servers.json")
        mcpFile.parentFile?.mkdirs()
        mcpFile.writeText("""{"mcpServers":{"browser":{"url":"http://127.0.0.1:46883/mcp"}}}""")

        val bookmarksFile = File(context.filesDir, "browser_bookmarks.json")
        bookmarksFile.writeText("""[{"title":"Home","url":"https://www.91kfc.vip/"}]""")

        val soulFile = File(context.filesDir, "sillygirl-global/memory/SOUL.md")
        soulFile.parentFile?.mkdirs()
        soulFile.writeText("# Silly Girl\nFriendly assistant")

        val soulsDir = File(context.filesDir, "sillygirl-global/memory/souls")
        soulsDir.deleteRecursively()
        val soulLibFile = File(soulsDir, "coder.md")
        soulLibFile.parentFile?.mkdirs()
        soulLibFile.writeText("# Coder\nConcise engineer")

        val proxyStateFile = File(context.filesDir, "mihomo/selection_state.json")
        proxyStateFile.parentFile?.mkdirs()
        proxyStateFile.writeText("""{"selectedOpenVpnId":"ovpn-1","routingMode":"parallel","bypassCn":true}""")

        // Populate a user skill (with nested script + binary asset) and a bundled skill
        val skillsRoot = File(context.filesDir, "sillygirl-global/skills")
        skillsRoot.deleteRecursively()
        val userSkillDir = File(skillsRoot, "my-custom-skill")
        File(userSkillDir, "scripts").mkdirs()
        File(userSkillDir, "assets").mkdirs()
        val userSkillMd = """
            ---
            name: My Custom Skill
            version: 2.3.0
            description: Custom workflow helper
            ---
            # Instructions
            Run scripts/helper.py
        """.trimIndent()
        File(userSkillDir, "SKILL.md").writeText(userSkillMd)
        File(userSkillDir, "scripts/helper.py").writeText("print('hello skill')\n")
        val binaryAsset = byteArrayOf(0x00, 0x01, 0x7F, 0x80.toByte(), 0xFF.toByte())
        File(userSkillDir, "assets/icon.bin").writeBytes(binaryAsset)

        val bundledSkillDir = File(skillsRoot, BundledSkills.BROWSER_USE_ID)
        bundledSkillDir.mkdirs()
        File(bundledSkillDir, "SKILL.md").writeText("---\nname: Bundled\n---\nBuilt-in")

        // Export
        val backupJson = ConfigBackupManager.exportToJson(context, includeDatabase = false)

        // Inspect summary (bundled skill must be excluded)
        val summary = ConfigBackupManager.inspectBackup(backupJson).getOrThrow()
        assertEquals(ConfigBackupManager.BACKUP_VERSION, summary.formatVersion)
        assertEquals(2, summary.aiProfilesCount)
        assertEquals(1, summary.acpServersCount)
        assertEquals(1, summary.mcpServersCount)
        assertEquals(1, summary.bookmarksCount)
        assertTrue(summary.hasSoul)
        assertEquals(1, summary.soulLibraryFilesCount)
        assertEquals(1, summary.skillsCount)
        assertTrue(summary.hasProxyState)
        assertFalse(backupJson.contains(""""id": "${BundledSkills.BROWSER_USE_ID}""""))

        // Wipe local state to simulate a fresh device
        for (name in ConfigBackupManager.BACKUP_PREFS_NAMES) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        mcpFile.delete()
        bookmarksFile.delete()
        soulFile.delete()
        soulLibFile.delete()
        proxyStateFile.delete()
        skillsRoot.deleteRecursively()

        // Import
        val importResult = ConfigBackupManager.importFromJson(
            context,
            backupJson,
            includeDatabase = false,
            applyRuntimeEffects = false,
        )
        assertTrue("Import should succeed: ${importResult.exceptionOrNull()}", importResult.isSuccess)

        // Verify restored SharedPreferences
        val restoredMain = context.getSharedPreferences(ConfigRepository.PREFS_NAME, Context.MODE_PRIVATE)
        assertEquals("deepseek", restoredMain.getString("api_provider", null))
        assertEquals("sk-secret-123", restoredMain.getString("api_key", null))
        assertEquals("tg-token-abc", restoredMain.getString("telegram_bot_token", null))
        assertEquals("frp.example.com", restoredMain.getString("web_remote_frp_server_addr", null))
        assertTrue(restoredMain.getBoolean("web_remote_frp_enabled", false))
        assertEquals(3, restoredMain.getInt("launcher_icon_variant", -1))
        assertEquals(9876543210L, restoredMain.getLong("sample_long", -1L))
        assertEquals(1.25f, restoredMain.getFloat("sample_float", 0f), 0.0001f)
        assertEquals(setOf("com.bank.a", "com.bank.b"), restoredMain.getStringSet("app_blacklist", emptySet()))

        val restoredAcp = context.getSharedPreferences("sillygirl_acp_servers", Context.MODE_PRIVATE)
        assertEquals("1", restoredAcp.getString("active_server_id", null))

        // Verify restored files
        assertTrue(mcpFile.exists())
        assertTrue(mcpFile.readText().contains("46883"))
        assertTrue(bookmarksFile.exists())
        assertTrue(bookmarksFile.readText().contains("91kfc.vip"))
        assertEquals("# Silly Girl\nFriendly assistant", soulFile.readText())
        assertEquals("# Coder\nConcise engineer", soulLibFile.readText())
        assertTrue(proxyStateFile.exists())
        assertTrue(proxyStateFile.readText().contains("ovpn-1"))

        // Verify restored user skill files (text, nested script, binary asset)
        assertEquals(userSkillMd, File(userSkillDir, "SKILL.md").readText())
        assertEquals("print('hello skill')\n", File(userSkillDir, "scripts/helper.py").readText())
        assertArrayEquals(binaryAsset, File(userSkillDir, "assets/icon.bin").readBytes())
        assertFalse(File(skillsRoot, BundledSkills.BROWSER_USE_ID).exists())
    }

    @Test
    fun inspectBackup_rejectsInvalidFormatAndUnsupportedVersion() {
        assertTrue(ConfigBackupManager.inspectBackup("""{"hello":"world"}""").isFailure)
        assertTrue(
            ConfigBackupManager.inspectBackup(
                """{"format":"${ConfigBackupManager.BACKUP_FORMAT}","version":999}"""
            ).isFailure
        )
    }

    @Test
    fun isSafeFileName_blocksTraversal() {
        assertTrue(ConfigBackupManager.isSafeFileName("coder.md"))
        assertFalse(ConfigBackupManager.isSafeFileName("../evil.md"))
        assertFalse(ConfigBackupManager.isSafeFileName("sub/file.md"))
        assertFalse(ConfigBackupManager.isSafeFileName(".."))
        assertFalse(ConfigBackupManager.isSafeFileName(""))
    }

    @Test
    fun isSafeRelativePath_blocksTraversal() {
        assertTrue(ConfigBackupManager.isSafeRelativePath("SKILL.md"))
        assertTrue(ConfigBackupManager.isSafeRelativePath("scripts/helper.py"))
        assertTrue(ConfigBackupManager.isSafeRelativePath("a/b/c.bin"))
        assertFalse(ConfigBackupManager.isSafeRelativePath(""))
        assertFalse(ConfigBackupManager.isSafeRelativePath("/etc/passwd"))
        assertFalse(ConfigBackupManager.isSafeRelativePath("../evil.sh"))
        assertFalse(ConfigBackupManager.isSafeRelativePath("scripts/../evil.sh"))
        assertFalse(ConfigBackupManager.isSafeRelativePath("scripts//helper.py"))
        assertFalse(ConfigBackupManager.isSafeRelativePath("scripts/"))
        assertFalse(ConfigBackupManager.isSafeRelativePath("./SKILL.md"))
    }

    @Test
    fun encryptedZip_roundTripAndWrongKeyRejection() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences(ConfigRepository.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear()
            .putString("api_key", "sk-top-secret-key-999")
            .putString("web_remote_frp_token", "frp-super-secret")
            .commit()

        val key = ConfigBackupManager.generateRandomKey()
        assertTrue(key.startsWith("SG-"))
        assertEquals(22, key.length)

        val zipBytes = ConfigBackupManager.exportToEncryptedZip(
            context,
            passphrase = key,
            includeDatabase = false,
        )
        assertTrue(ConfigBackupManager.isZipArchive(zipBytes))

        // Ensure plaintext secrets are not exposed inside the ZIP archive bytes.
        val rawAsText = String(zipBytes, Charsets.ISO_8859_1)
        assertFalse(rawAsText.contains("sk-top-secret-key-999"))
        assertFalse(rawAsText.contains("frp-super-secret"))

        // Wrong key must fail decryption
        val wrongResult = ConfigBackupManager.decryptZipToJson(zipBytes, "SG-WRONG-KEY-0000")
        assertTrue(wrongResult.isFailure)

        // Correct key decrypts cleanly and restores state
        val decryptedJson = ConfigBackupManager.decryptZipToJson(zipBytes, key).getOrThrow()
        prefs.edit().clear().commit()

        val restored = ConfigBackupManager.importFromJson(
            context,
            decryptedJson,
            includeDatabase = false,
            applyRuntimeEffects = false,
        )
        assertTrue(restored.isSuccess)
        assertEquals("sk-top-secret-key-999", prefs.getString("api_key", null))
        assertEquals("frp-super-secret", prefs.getString("web_remote_frp_token", null))
    }

    @Test
    fun roundTrip_preservesConversationsMessagesAndRemapsImChannelId() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = AppDatabase.getInstance(context)
        val chatDao = db.chatDao()
        val configRepo = ConfigRepository(context)

        val (localConvId, tgConvId) = withContext(Dispatchers.IO) {
            // Start clean
            for (existing in chatDao.getAllConversations()) {
                chatDao.deleteConversation(existing.id)
            }

            val localId = chatDao.insertConversation(
                ConversationEntity(
                    title = "Check weather in Shanghai",
                    status = "completed",
                    createdAt = 1_700_000_000_000L,
                    updatedAt = 1_700_000_050_000L,
                    pinned = true,
                    metricsJson = """{"inputTokens":120,"outputTokens":45}""",
                    source = ConversationEntity.SOURCE_LOCAL,
                )
            )
            chatDao.insertMessages(
                listOf(
                    ChatMessageEntity(
                        conversationId = localId,
                        type = MessageType.USER_INPUT.name,
                        text = "Check weather in Shanghai",
                        timestamp = 1_700_000_001_000L,
                        source = ConversationEntity.SOURCE_LOCAL,
                    ),
                    ChatMessageEntity(
                        conversationId = localId,
                        type = MessageType.AGENT_SCREENSHOT.name,
                        text = "",
                        timestamp = 1_700_000_002_000L,
                        source = ConversationEntity.SOURCE_LOCAL,
                        imagePath = "/data/user/0/ai.sillygirl/files/chat_media/$localId/step_1.jpg",
                    ),
                    ChatMessageEntity(
                        conversationId = localId,
                        type = MessageType.AGENT_RESULT.name,
                        text = "Sunny, 24°C.",
                        timestamp = 1_700_000_003_000L,
                        source = ConversationEntity.SOURCE_LOCAL,
                    ),
                )
            )

            val tgId = chatDao.insertConversation(
                ConversationEntity(
                    title = "Telegram task",
                    status = "running",
                    createdAt = 1_700_000_100_000L,
                    updatedAt = 1_700_000_150_000L,
                    pinned = false,
                    metricsJson = null,
                    source = ConversationEntity.SOURCE_TELEGRAM,
                )
            )
            chatDao.insertMessage(
                ChatMessageEntity(
                    conversationId = tgId,
                    type = MessageType.USER_INPUT.name,
                    text = "Ping from TG",
                    timestamp = 1_700_000_101_000L,
                    source = ConversationEntity.SOURCE_TELEGRAM,
                    remoteChatId = "tg-chat-42",
                )
            )
            localId to tgId
        }
        assertTrue(localConvId > 0L)
        configRepo.setImChannelConversationId("telegram", tgConvId)

        // Export including database
        val backupJson = ConfigBackupManager.exportToJson(context, includeDatabase = true)

        // Inspect summary: 2 conversations, 3 text messages (empty AGENT_SCREENSHOT excluded)
        val summary = ConfigBackupManager.inspectBackup(backupJson).getOrThrow()
        assertEquals(2, summary.conversationsCount)
        assertEquals(3, summary.messagesCount)

        // Wipe conversations and insert a placeholder row so imported rows get new IDs
        withContext(Dispatchers.IO) {
            for (existing in chatDao.getAllConversations()) {
                chatDao.deleteConversation(existing.id)
            }
            val placeholderId = chatDao.insertConversation(
                ConversationEntity(
                    title = "Pre-existing on target device",
                    status = "completed",
                    createdAt = 1_600_000_000_000L,
                    updatedAt = 1_600_000_000_000L,
                    source = ConversationEntity.SOURCE_LOCAL,
                )
            )
            chatDao.deleteConversation(placeholderId)
        }

        // Import
        val importResult = ConfigBackupManager.importFromJson(
            context,
            backupJson,
            includeDatabase = true,
            applyRuntimeEffects = false,
        )
        assertTrue("Import should succeed: ${importResult.exceptionOrNull()}", importResult.isSuccess)

        val (restoredLocal, localMsgs, restoredTg, tgMsgs) = withContext(Dispatchers.IO) {
            val restoredConvs = chatDao.getAllConversations()
            assertEquals(2, restoredConvs.size)
            val local = restoredConvs.first { it.title == "Check weather in Shanghai" }
            val tg = restoredConvs.first { it.title == "Telegram task" }
            listOf(local, chatDao.getMessages(local.id), tg, chatDao.getMessages(tg.id))
        }
        @Suppress("UNCHECKED_CAST")
        val localConv = restoredLocal as ConversationEntity
        @Suppress("UNCHECKED_CAST")
        val localMessages = localMsgs as List<ChatMessageEntity>
        @Suppress("UNCHECKED_CAST")
        val tgConv = restoredTg as ConversationEntity
        @Suppress("UNCHECKED_CAST")
        val tgMessages = tgMsgs as List<ChatMessageEntity>

        assertTrue(localConv.pinned)
        assertEquals("completed", localConv.status)
        assertEquals("""{"inputTokens":120,"outputTokens":45}""", localConv.metricsJson)
        assertEquals(ConversationEntity.SOURCE_LOCAL, localConv.source)
        assertEquals(2, localMessages.size)
        assertEquals(MessageType.USER_INPUT.name, localMessages[0].type)
        assertEquals("Check weather in Shanghai", localMessages[0].text)
        assertEquals(MessageType.AGENT_RESULT.name, localMessages[1].type)
        assertEquals("Sunny, 24°C.", localMessages[1].text)
        assertEquals(null, localMessages[1].imagePath)

        assertFalse(tgConv.pinned)
        assertEquals("stopped", tgConv.status) // "running" normalized to "stopped"
        assertEquals(ConversationEntity.SOURCE_TELEGRAM, tgConv.source)
        assertEquals(1, tgMessages.size)
        assertEquals("tg-chat-42", tgMessages[0].remoteChatId)

        // IM channel conversation ID should be remapped to the new restored Telegram conversation ID
        assertEquals(tgConv.id, configRepo.getImChannelConversationId("telegram"))

        // Re-importing the same backup must be idempotent (no duplicate conversations or messages)
        val reimportResult = ConfigBackupManager.importFromJson(
            context,
            backupJson,
            includeDatabase = true,
            applyRuntimeEffects = false,
        )
        assertTrue(reimportResult.isSuccess)
        withContext(Dispatchers.IO) {
            assertEquals(2, chatDao.getAllConversations().size)
            assertEquals(2, chatDao.getMessages(localConv.id).size)
            assertEquals(1, chatDao.getMessages(tgConv.id).size)
        }
    }
}
