package ai.sillygirl.remoteim

import ai.sillygirl.AgentService
import ai.sillygirl.config.ConfigRepository
import ai.sillygirl.db.ConversationEntity
import ai.sillygirl.engine.AgentEngine
import ai.sillygirl.engine.AgentState
import ai.sillygirl.engine.StepResult
import ai.sillygirl.engine.StepScreenshot
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImAgentBridgeTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var manager: ImChannelManager
    private lateinit var config: ConfigRepository
    private lateinit var stringProvider: ImStringProvider
    private lateinit var bridge: ImAgentBridge

    @Before
    fun setup() {
        Dispatchers.setMain(dispatcher)
        manager = mockk(relaxed = true)
        config = mockk(relaxed = true)
        stringProvider = mockk(relaxed = true)
        every { config.imProgressIntervalSeconds } returns 15
        bridge = ImAgentBridge(manager, config, stringProvider)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun step(step: Int, thought: String) = StepResult(
        step = step,
        actionType = "click",
        thought = thought,
        success = true,
        detail = "",
        durationMs = 0,
        completed = false
    )

    @Test
    fun `other channels send the thought then the step screenshot`() =
        runTest(dispatcher.scheduler) {
            bridge.bindActiveSession("telegram", "chat-1")

            bridge.onStepResult(step(1, "clicked search"))
            advanceUntilIdle()
            coVerify(exactly = 1) {
                manager.sendText("telegram", "chat-1", "clicked search", false)
            }

            val bytes = byteArrayOf(9)
            bridge.onStepScreenshot(bytes)
            advanceUntilIdle()
            coVerify(exactly = 1) { manager.sendPhoto("telegram", "chat-1", bytes, "", false) }
        }

    @Test
    fun `other channels throttle progress updates to the interval`() =
        runTest(dispatcher.scheduler) {
            bridge.bindActiveSession("telegram", "chat-1")

            bridge.onStepResult(step(1, "first"))
            bridge.onStepScreenshot(byteArrayOf(1))
            advanceUntilIdle()
            coVerify(exactly = 1) { manager.sendText("telegram", "chat-1", "first", false) }
            coVerify(exactly = 1) {
                manager.sendPhoto("telegram", "chat-1", byteArrayOf(1), "", false)
            }

            bridge.onStepResult(step(2, "second"))
            bridge.onStepScreenshot(byteArrayOf(2))
            advanceTimeBy(5_000)
            runCurrent()

            // Still inside the 15s window — nothing new goes out.
            coVerify(exactly = 0) { manager.sendText("telegram", "chat-1", "second", false) }
            coVerify(exactly = 0) {
                manager.sendPhoto("telegram", "chat-1", byteArrayOf(2), "", false)
            }

            advanceUntilIdle()
            coVerify(exactly = 1) { manager.sendText("telegram", "chat-1", "second", false) }
            coVerify(exactly = 1) {
                manager.sendPhoto("telegram", "chat-1", byteArrayOf(2), "", false)
            }
        }

    @Test
    fun `qq holds the step screenshot until the task completes`() =
        runTest(dispatcher.scheduler) {
            bridge.bindActiveSession("qq", "chat-1")
            every { stringProvider.notifyTaskComplete("done") } returns "task complete"

            bridge.onStepResult(step(1, "opened settings"))
            // Before QQ_FIRST_PROGRESS_DELAY_MS, no progress text goes out yet.
            advanceTimeBy(5_000)
            runCurrent()
            coVerify(exactly = 0) { manager.sendText("qq", "chat-1", "opened settings", false) }

            // After the initial delay, the first progress update is delivered.
            advanceUntilIdle()
            coVerify(exactly = 1) { manager.sendText("qq", "chat-1", "opened settings", false) }

            val frame = byteArrayOf(1, 2, 3)
            bridge.onStepScreenshot(frame)
            advanceUntilIdle()
            // No per-step photo on QQ.
            coVerify(exactly = 0) { manager.sendPhoto(any(), any(), any(), any(), any()) }

            bridge.onStateChanged(AgentState.Paused)
            bridge.onStateChanged(AgentState.Idle("done"))
            advanceUntilIdle()

            coVerify(exactly = 1) {
                manager.sendPhoto("qq", "chat-1", frame, "task complete", true)
            }
        }

    @Test
    fun `qq quick task skips pending progress when task completes`() =
        runTest(dispatcher.scheduler) {
            bridge.bindActiveSession("qq", "chat-1")
            every { stringProvider.notifyTaskComplete("ok") } returns "done ok"

            bridge.onStepResult(step(1, "clicking button"))
            advanceTimeBy(2_000)
            runCurrent()

            // Task finishes quickly before the first progress delay expires
            bridge.onStateChanged(AgentState.Paused)
            bridge.onStateChanged(AgentState.Idle("ok"))
            advanceUntilIdle()

            coVerify(exactly = 0) { manager.sendText("qq", "chat-1", "clicking button", false) }
            coVerify(exactly = 1) { manager.sendText("qq", "chat-1", "done ok", true) }
        }

    @Test
    fun `qq caps progress updates per window to preserve passive reply budget`() =
        runTest(dispatcher.scheduler) {
            bridge.bindActiveSession("qq", "chat-1")

            bridge.onStepResult(step(1, "step 1"))
            advanceUntilIdle()
            coVerify(exactly = 1) { manager.sendText("qq", "chat-1", "step 1", false) }

            bridge.onStepResult(step(2, "step 2"))
            advanceUntilIdle()
            coVerify(exactly = 1) { manager.sendText("qq", "chat-1", "step 2", false) }

            // 3rd progress update in the same window is suppressed to save budget
            bridge.onStepResult(step(3, "step 3"))
            advanceUntilIdle()
            coVerify(exactly = 0) { manager.sendText("qq", "chat-1", "step 3", false) }
        }

    @Test
    fun `qq priority photo failure falls back to forced completion text`() =
        runTest(dispatcher.scheduler) {
            bridge.bindActiveSession("qq", "chat-1")
            every { stringProvider.notifyTaskComplete("done") } returns "task complete"
            io.mockk.coEvery {
                manager.sendPhoto("qq", "chat-1", any(), "task complete", true)
            } throws java.io.IOException("upload failed")

            bridge.onStepScreenshot(byteArrayOf(1, 2, 3))
            bridge.onStateChanged(AgentState.Paused)
            bridge.onStateChanged(AgentState.Idle("done"))
            advanceUntilIdle()

            coVerify(exactly = 1) { manager.sendText("qq", "chat-1", "task complete", true) }
        }

    @Test
    fun `qq delivers only the newest held frame`() =
        runTest(dispatcher.scheduler) {
            bridge.bindActiveSession("qq", "chat-1")

            val firstFrame = byteArrayOf(1)
            val latestFrame = byteArrayOf(2)
            bridge.onStepScreenshot(firstFrame)
            bridge.onStepScreenshot(latestFrame)

            bridge.onStateChanged(AgentState.Paused)
            bridge.onStateChanged(AgentState.Idle(null))
            advanceUntilIdle()

            coVerify(exactly = 1) { manager.sendPhoto("qq", "chat-1", latestFrame, any(), true) }
            coVerify(exactly = 0) { manager.sendPhoto("qq", "chat-1", firstFrame, any(), any()) }
        }

    @Test
    fun `continue mode reuses last conversation per channel and persists resolved id`() =
        runTest(dispatcher.scheduler) {
            val svc = mockk<AgentService>(relaxed = true)
            every { svc.engineFlow } returns MutableStateFlow(null)
            every { config.imSessionMode } returns ConfigRepository.IM_SESSION_CONTINUE
            every { config.getImChannelConversationId("feishu") } returns 42L
            val callbackSlot = slot<(Long) -> Unit>()
            every {
                svc.startAgent(
                    instruction = any(),
                    conversationId = any(),
                    imageBase64 = any(),
                    reasoningEffortOverride = any(),
                    permissionModeOverride = any(),
                    autoRestart = any(),
                    source = any(),
                    onConversationResolved = capture(callbackSlot),
                )
            } answers {
                callbackSlot.captured.invoke(42L)
            }

            bridge.bind(svc)
            bridge.bindActiveSession("feishu", "ou_1")
            bridge.startTask("follow up")

            verify(exactly = 1) {
                svc.startAgent(
                    instruction = "follow up",
                    conversationId = 42L,
                    imageBase64 = isNull(),
                    reasoningEffortOverride = any(),
                    permissionModeOverride = any(),
                    autoRestart = false,
                    source = "feishu",
                    onConversationResolved = any(),
                )
            }
            verify(exactly = 1) { config.setImChannelConversationId("feishu", 42L) }
        }

    @Test
    fun `new session mode always starts with null conversationId`() =
        runTest(dispatcher.scheduler) {
            val svc = mockk<AgentService>(relaxed = true)
            every { svc.engineFlow } returns MutableStateFlow(null)
            every { config.imSessionMode } returns ConfigRepository.IM_SESSION_NEW
            every { config.getImChannelConversationId("feishu") } returns 42L

            bridge.bind(svc)
            bridge.bindActiveSession("feishu", "ou_1")
            bridge.startTask("fresh task")

            verify(exactly = 1) {
                svc.startAgent(
                    instruction = "fresh task",
                    conversationId = isNull(),
                    imageBase64 = isNull(),
                    reasoningEffortOverride = any(),
                    permissionModeOverride = any(),
                    autoRestart = false,
                    source = "feishu",
                    onConversationResolved = any(),
                )
            }
        }

    @Test
    fun `resetConversation clears saved conversation id for channel`() {
        val svc = mockk<AgentService>(relaxed = true)
        every { svc.engineFlow } returns MutableStateFlow(null)
        bridge.bind(svc)
        bridge.bindActiveSession("feishu", "ou_1")

        bridge.resetConversation("feishu")

        verify(exactly = 1) { config.setImChannelConversationId("feishu", null) }
        verify(exactly = 1) { svc.resetConversation() }
    }

    @Test
    fun `notification agent runs do not mirror progress or completion to Remote IM`() =
        runTest(dispatcher.scheduler) {
            val stateFlow = MutableStateFlow<AgentState>(AgentState.Idle())
            val stepsFlow = MutableSharedFlow<StepResult>(extraBufferCapacity = 4)
            val shotsFlow = MutableSharedFlow<StepScreenshot>(extraBufferCapacity = 4)
            val engine = mockk<AgentEngine>(relaxed = true)
            every { engine.state } returns stateFlow
            every { engine.stepResults } returns stepsFlow
            every { engine.stepScreenshots } returns shotsFlow

            val engineFlow = MutableStateFlow<AgentEngine?>(null)
            val svc = mockk<AgentService>(relaxed = true)
            every { svc.engineFlow } returns engineFlow
            every { svc.currentTaskSource } returns ConversationEntity.SOURCE_NOTIFICATION
            every { config.imSendStepScreenshots } returns true
            every { stringProvider.notifyTaskComplete(any()) } returns "task complete"

            bridge.bind(svc)
            bridge.bindActiveSession("feishu", "ou_1")
            engineFlow.value = engine
            runCurrent()

            stateFlow.value = AgentState.Running(1, "running custom skill")
            stepsFlow.tryEmit(step(1, "sent notification via custom skill"))
            shotsFlow.tryEmit(StepScreenshot(1, byteArrayOf(1, 2, 3)))
            stateFlow.value = AgentState.Idle("notified via skill")
            advanceUntilIdle()

            coVerify(exactly = 0) { manager.sendText(any(), any(), any(), any()) }
            coVerify(exactly = 0) { manager.sendPhoto(any(), any(), any(), any(), any()) }
            coVerify(exactly = 0) { manager.sendTyping(any(), any()) }
        }
}
