package ai.sillygirl.notification

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import ai.sillygirl.config.ConfigRepository
import ai.sillygirl.remoteim.FakeImChannel
import ai.sillygirl.remoteim.ImChannelManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationTriageTest {

    @Test
    fun `shouldMonitorPackage excludes own package and respects scope`() {
        val ownPkg = "ai.sillygirl"
        val selected = setOf("com.tencent.mm", "com.eg.android.AlipayGphone")

        assertFalse(
            NotificationTriage.shouldMonitorPackage(
                ownPkg,
                ownPkg,
                ConfigRepository.NOTIFICATION_SCOPE_ALL,
                selected,
            )
        )
        assertTrue(
            NotificationTriage.shouldMonitorPackage(
                "com.example.other",
                ownPkg,
                ConfigRepository.NOTIFICATION_SCOPE_ALL,
                selected,
            )
        )
        assertTrue(
            NotificationTriage.shouldMonitorPackage(
                "com.tencent.mm",
                ownPkg,
                ConfigRepository.NOTIFICATION_SCOPE_SELECTED,
                selected,
            )
        )
        assertFalse(
            NotificationTriage.shouldMonitorPackage(
                "com.example.other",
                ownPkg,
                ConfigRepository.NOTIFICATION_SCOPE_SELECTED,
                selected,
            )
        )
    }

    @Test
    fun `parseDecision handles plain and fenced JSON`() {
        val plain = NotificationTriage.parseDecision("""{"notify": true, "summary": "[微信] 张三: 晚上见"}""")
        assertNotNull(plain)
        assertTrue(plain!!.shouldNotify)
        assertEquals("[微信] 张三: 晚上见", plain.summary)

        val fenced = NotificationTriage.parseDecision(
            """
            ```json
            {"notify": false, "summary": ""}
            ```
            """.trimIndent()
        )
        assertNotNull(fenced)
        assertFalse(fenced!!.shouldNotify)
        assertEquals("", fenced.summary)

        assertNull(NotificationTriage.parseDecision("not json at all"))
        assertNull(NotificationTriage.parseDecision(""))
    }

    @Test
    fun `buildPrompts includes custom rule and notification fields`() {
        val event = NotificationEvent(
            packageName = "com.tencent.mm",
            appName = "WeChat",
            title = "Alice",
            text = "Are you free tonight?",
        )
        val (sysWithRule, userWithRule) = NotificationTriage.buildPrompts(event, "Only notify WeChat DMs")
        assertTrue(sysWithRule.contains("Only notify WeChat DMs"))
        assertTrue(userWithRule.contains("WeChat (com.tencent.mm)"))
        assertTrue(userWithRule.contains("Title: Alice"))
        assertTrue(userWithRule.contains("Content: Are you free tonight?"))

        val (sysNoRule, _) = NotificationTriage.buildPrompts(event, "")
        assertFalse(sysNoRule.contains("User's custom filtering rule"))
    }

    @Test
    fun `resolvePairedTargets returns only active and paired channels`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = ConfigRepository(context)
        config.feishuAllowedOpenId = "ou_123"
        config.telegramAllowedChatId = "tg_456"
        config.qqAllowedOpenId = ""

        val manager = ImChannelManager()
        manager.register(FakeImChannel("feishu"))
        manager.register(FakeImChannel("qq"))

        val targets = NotificationTriage.resolvePairedTargets(config, manager)
        assertEquals(listOf("feishu" to "ou_123"), targets)
    }

    @Test
    fun `resolveSendTargets defaults to the active conversation channel`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = ConfigRepository(context)
        config.feishuAllowedOpenId = ""
        config.telegramAllowedChatId = "tg_456"
        config.qqAllowedOpenId = "qq_789"

        val manager = ImChannelManager()
        manager.register(FakeImChannel("telegram"))
        manager.register(FakeImChannel("qq"))

        // No conversation yet: every paired channel is used.
        assertEquals(
            listOf("telegram" to "tg_456", "qq" to "qq_789"),
            NotificationTriage.resolveSendTargets(config, manager, null),
        )

        // A Telegram conversation must not leak its messages into QQ.
        manager.setActiveChannel("telegram")
        assertEquals(
            listOf("telegram" to "tg_456"),
            NotificationTriage.resolveSendTargets(config, manager, null),
        )

        // Explicit targets still win.
        assertEquals(
            listOf("qq" to "qq_789"),
            NotificationTriage.resolveSendTargets(config, manager, "qq"),
        )
        assertEquals(
            listOf("telegram" to "tg_456", "qq" to "qq_789"),
            NotificationTriage.resolveSendTargets(config, manager, "all"),
        )
    }

    @Test
    fun `resolveQuickPushChannelFilter maps auto, all, and specific channels`() = runBlocking {
        assertNull(NotificationTriage.resolveQuickPushChannelFilter(null))
        assertNull(NotificationTriage.resolveQuickPushChannelFilter(""))
        assertNull(NotificationTriage.resolveQuickPushChannelFilter(ConfigRepository.NOTIFICATION_IM_CHANNEL_AUTO))
        assertNull(NotificationTriage.resolveQuickPushChannelFilter(" AUTO "))
        assertEquals(
            "all",
            NotificationTriage.resolveQuickPushChannelFilter(ConfigRepository.NOTIFICATION_IM_CHANNEL_ALL),
        )
        assertEquals("feishu", NotificationTriage.resolveQuickPushChannelFilter("Feishu"))
        assertEquals("dingtalk", NotificationTriage.resolveQuickPushChannelFilter(" dingtalk "))

        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = ConfigRepository(context)
        config.feishuAllowedOpenId = "ou_123"
        config.telegramAllowedChatId = "tg_456"
        config.dingtalkAllowedStaffId = "dt_789"

        val manager = ImChannelManager()
        manager.register(FakeImChannel("feishu"))
        manager.register(FakeImChannel("telegram"))
        manager.register(FakeImChannel("dingtalk"))
        manager.setActiveChannel("telegram")

        // Configured specific channel overrides the active conversation channel.
        config.notificationListenerImChannel = "feishu"
        val feishuFilter = NotificationTriage.resolveQuickPushChannelFilter(config.notificationListenerImChannel)
        assertEquals(
            listOf("feishu" to "ou_123"),
            NotificationTriage.resolveSendTargets(config, manager, feishuFilter),
        )

        // Configured "all" sends to every paired channel even when one channel is active.
        config.notificationListenerImChannel = ConfigRepository.NOTIFICATION_IM_CHANNEL_ALL
        val allFilter = NotificationTriage.resolveQuickPushChannelFilter(config.notificationListenerImChannel)
        assertEquals(
            listOf("telegram" to "tg_456", "feishu" to "ou_123", "dingtalk" to "dt_789"),
            NotificationTriage.resolveSendTargets(config, manager, allFilter),
        )

        // Configured "auto" follows the active conversation channel.
        config.notificationListenerImChannel = ConfigRepository.NOTIFICATION_IM_CHANNEL_AUTO
        val autoFilter = NotificationTriage.resolveQuickPushChannelFilter(config.notificationListenerImChannel)
        assertEquals(
            listOf("telegram" to "tg_456"),
            NotificationTriage.resolveSendTargets(config, manager, autoFilter),
        )
    }

    @Test
    fun `buildAgentInstruction includes skills remote im social tools and notify_user`() {
        val event = NotificationEvent(
            packageName = "com.tencent.mm",
            appName = "WeChat",
            title = "Boss",
            text = "Call me ASAP",
        )
        val instruction = NotificationTriage.buildAgentInstruction(
            event = event,
            decision = TriageDecision(shouldNotify = true, summary = "[WeChat] Boss: Call me ASAP"),
            customRule = "Notify via WeChat or Feishu",
        )
        assertTrue(instruction.contains("load_skill"))
        assertTrue(instruction.contains("user-notify"))
        assertTrue(instruction.contains("send_remote_im"))
        assertTrue(instruction.contains("notify_user"))
        assertTrue(instruction.contains("WeChat"))
        assertTrue(instruction.contains("Notify via WeChat or Feishu"))
        assertTrue(instruction.contains("do NOT also call send_remote_im"))
    }
}
