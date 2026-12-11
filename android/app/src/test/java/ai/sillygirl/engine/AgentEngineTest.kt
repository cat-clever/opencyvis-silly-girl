package ai.sillygirl.engine

import ai.sillygirl.action.Action
import ai.sillygirl.action.ActionExecutor
import ai.sillygirl.capture.ScreenCapture
import ai.sillygirl.fixtures.FakeLlmClient
import ai.sillygirl.fixtures.buildFailResponse
import ai.sillygirl.fixtures.buildFinishResponse
import ai.sillygirl.fixtures.buildNoteResponse
import ai.sillygirl.fixtures.buildOpenAppResponse
import ai.sillygirl.fixtures.buildRememberResponse
import ai.sillygirl.fixtures.buildTapResponse
import ai.sillygirl.fixtures.buildWaitResponse
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class AgentEngineTest {

    @Before
    fun setUp() {
        mockkObject(ScreenCapture)
        mockkStatic(android.util.Base64::class)
        every { ScreenCapture.captureBase64() } returns FAKE_SCREENSHOT
        every { ScreenCapture.captureBase64(any(), any()) } returns FAKE_SCREENSHOT
        every { android.util.Base64.decode(any<String>(), any()) } answers {
            java.util.Base64.getDecoder().decode(firstArg<String>())
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(android.util.Base64::class)
        unmockkObject(ScreenCapture)
    }

    // --- AgentState data class tests ---

    @Test
    fun `initial state is Idle`() {
        val state: AgentState = AgentState.Idle()
        assertTrue(state is AgentState.Idle)
    }

    @Test
    fun `Running state holds step and thought`() {
        val state = AgentState.Running(step = 3, thought = "opening settings")
        assertEquals(3, state.step)
        assertEquals("opening settings", state.thought)
    }

    @Test
    fun `Error state holds message`() {
        val state = AgentState.Error(message = "API timeout")
        assertEquals("API timeout", state.message)
    }

    @Test
    fun `WaitingForUser state holds question and step`() {
        val state = AgentState.WaitingForUser(question = "Which contact?", step = 3)
        assertEquals("Which contact?", state.question)
        assertEquals(3, state.step)
    }

    @Test
    fun `WaitingForHandoff state holds reason and step`() {
        val state = AgentState.WaitingForHandoff(reason = "need login", step = 5)
        assertEquals("need login", state.reason)
        assertEquals(5, state.step)
    }

    @Test
    fun `Paused is a singleton object`() {
        assertSame(AgentState.Paused, AgentState.Paused)
    }

    // --- SIDE_EFFECT_ACTIONS tests ---

    @Test
    fun `side-effect actions include all mutating action types`() {
        val sideEffects = AgentEngine.SIDE_EFFECT_ACTIONS
        assertTrue("tap" in sideEffects)
        assertTrue("swipe" in sideEffects)
        assertTrue("type_text" in sideEffects)
        assertTrue("key_event" in sideEffects)
        assertTrue("open_app" in sideEffects)
        assertTrue("long_press" in sideEffects)
    }

    @Test
    fun `non-mutating actions are not side-effects`() {
        val sideEffects = AgentEngine.SIDE_EFFECT_ACTIONS
        assertFalse("wait" in sideEffects)
        assertFalse("note" in sideEffects)
        assertFalse("finish" in sideEffects)
        assertFalse("fail" in sideEffects)
        assertFalse("ask_user" in sideEffects)
        assertFalse("handoff_user" in sideEffects)
        assertFalse("remember" in sideEffects)
    }

    // --- StepResult tests ---

    @Test
    fun `StepResult holds all properties`() {
        val result = StepResult(
            step = 1, actionType = "tap", thought = "tapping button",
            success = true, detail = "tapped at (500, 300)", durationMs = 150L,
            completed = false
        )
        assertEquals(1, result.step)
        assertEquals("tap", result.actionType)
        assertTrue(result.success)
        assertFalse(result.completed)
    }

    @Test
    fun `StepResult completed flag for finish action`() {
        val result = StepResult(
            step = 5, actionType = "finish", thought = "task complete",
            success = true, detail = "completed", durationMs = 50L, completed = true
        )
        assertTrue(result.completed)
    }

    // --- System prompt tests ---

    @Test
    fun `system prompt contains real device coordinate system description`() {
        val prompt = LlmPrompts.systemPrompt(screenWidth = 1080, screenHeight = 2400)
        assertTrue(prompt.contains("1080x2400") || prompt.contains("1080×2400"))
        assertFalse(prompt.contains("0-1000 normalized"))
        assertTrue(prompt.contains("坐标") || prompt.contains("coordinate") || prompt.contains("Coordinate"))
    }

    @Test
    fun `system prompt contains all action types`() {
        val prompt = LlmPrompts.systemPrompt()
        for (actionType in listOf("tap", "swipe", "type_text", "key_event", "open_app", "wait", "finish", "fail", "ask_user")) {
            assertTrue("Should mention $actionType", prompt.contains(actionType))
        }
    }

    @Test
    fun `system prompt mentions ask_user with question and options parameters`() {
        val prompt = LlmPrompts.systemPrompt()
        assertTrue(prompt.contains("ask_user(question, options, questions)"))
    }

    // --- Engine integration tests with FakeLlmClient + MockK ---

    @Test
    fun `engine starts in Idle state`() {
        val engine = createEngine()
        val state = engine.state.value
        assertTrue("Engine should start Idle", state is AgentState.Idle)
    }

    @Test
    fun `engine with finish-only response completes`() = runTest {
        val fakeLlm = FakeLlmClient()
        fakeLlm.enqueue(buildFinishResponse("done"))

        val actionExecutor = mockk<ActionExecutor>(relaxed = true)
        val engine = AgentEngine(
            llmClient = fakeLlm,
            actionExecutor = actionExecutor,
            maxSteps = 10
        )

        engine.start("say hello")

        // Wait for engine to finish
        eventually { assertTrue(engine.state.value is AgentState.Idle) }

        // finish action should NOT call actionExecutor.execute (intercepted by engine)
        coVerify(exactly = 0) { actionExecutor.execute(any(), any()) }
        assertEquals(1, fakeLlm.requestHistory.size)
    }

    @Test
    fun `engine respects maxSteps limit`() = runTest {
        val fakeLlm = FakeLlmClient()
        // Queue more tap responses than maxSteps allows
        repeat(10) { fakeLlm.enqueue(buildTapResponse(500, 500)) }

        val actionExecutor = mockk<ActionExecutor>(relaxed = true)
        coEvery { actionExecutor.execute(any(), any()) } returns StepResult(
            step = 1, actionType = "tap", thought = "tap", success = true,
            detail = "", durationMs = 10, completed = false
        )

        val engine = AgentEngine(
            llmClient = fakeLlm,
            actionExecutor = actionExecutor,
            maxSteps = 3
        )

        engine.start("infinite task")
        eventually { assertTrue(engine.state.value is AgentState.Idle) }

        assertTrue("Should not exceed maxSteps", fakeLlm.requestHistory.size <= 4)
    }

    @Test
    fun `engine compacts and retries after a context overflow`() = runTest {
        val fakeLlm = FakeLlmClient()
        fakeLlm.failNext(
            ai.sillygirl.llm.LLMException(
                "LLM API error (400): {\"code\":\"context_length_exceeded\"}"
            )
        )
        fakeLlm.enqueue(buildFinishResponse("done"))

        // Enough history that emergency compaction has something to fold.
        val longTurns = buildList {
            repeat(40) {
                add(mapOf("role" to "user", "content" to "x".repeat(20_000)))
                add(
                    mapOf(
                        "role" to "assistant",
                        "content" to """{"action_type":"wait","thought":"waiting"}"""
                    )
                )
            }
        }

        val actionExecutor = mockk<ActionExecutor>(relaxed = true)
        val engine = AgentEngine(
            llmClient = fakeLlm,
            actionExecutor = actionExecutor,
            maxSteps = 10,
            initialTurns = longTurns,
        )

        engine.start("finish the task")
        // The engine runs on Dispatchers.Default, so wait on real time rather
        // than the test dispatcher's virtual clock.
        awaitEngineWork(fakeLlm, engine, minRequests = 2)

        // The rejected request was retried with a compacted history, and the
        // retry (not a fresh step) produced the finish action.
        assertEquals(2, fakeLlm.requestHistory.size)
        val retried = fakeLlm.requestHistory.last()
        assertTrue(
            "Compaction should shrink the retried prompt",
            retried.sumOf { it["content"].toString().length } <
                fakeLlm.requestHistory.first().sumOf { it["content"].toString().length }
        )
    }

    @Test
    fun `model-declared fail is not auto-restartable`() = runTest {
        val fakeLlm = FakeLlmClient()
        fakeLlm.enqueue(buildFailResponse("the account needs manual verification"))

        val engine = AgentEngine(
            llmClient = fakeLlm,
            actionExecutor = mockk<ActionExecutor>(relaxed = true),
            maxSteps = 10,
        )
        engine.start("check the account")

        val state = awaitTerminalError(engine, fakeLlm)
        assertEquals("the account needs manual verification", state.message)
        assertFalse(state.retryable)
    }

    @Test
    fun `non-screen actions do not forward step screenshots`() = runTest {
        val fakeLlm = FakeLlmClient()
        fakeLlm.enqueue(mapOf("action_type" to "memory", "memory_action" to "list", "thought" to "listing memories"))
        fakeLlm.enqueue(buildRememberResponse("pref", "dark", "ui", "saving preference"))
        fakeLlm.enqueue(buildNoteResponse("consolidated", "recording note"))
        fakeLlm.enqueue(mapOf("action_type" to "list_apps", "keyword" to "settings", "thought" to "checking apps"))
        fakeLlm.enqueue(buildWaitResponse("idle wait"))
        fakeLlm.enqueue(buildFinishResponse("memory organized"))

        val actionExecutor = mockk<ActionExecutor>(relaxed = true)
        coEvery { actionExecutor.execute(any(), any()) } answers {
            val action = firstArg<Action>()
            val step = secondArg<Int>()
            StepResult(step, action.typeName, action.thought, true, "ok", 10L, false)
        }

        val engine = AgentEngine(
            llmClient = fakeLlm,
            actionExecutor = actionExecutor,
            maxSteps = 10,
            shouldForwardScreenshot = { true },
        )
        val emittedSteps = mutableListOf<Int>()
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            engine.stepScreenshots.collect { emittedSteps.add(it.step) }
        }

        engine.start("整理记忆")
        awaitEngineWork(fakeLlm, engine, minRequests = 6)
        collector.cancel()

        assertTrue("Expected no step screenshots for non-screen actions, got $emittedSteps", emittedSteps.isEmpty())
    }

    @Test
    fun `step screenshots are forwarded only after virtual screen actions`() = runTest {
        val fakeLlm = FakeLlmClient()
        // Step 1: memory (no screen op) -> Step 2 should NOT forward
        fakeLlm.enqueue(mapOf("action_type" to "memory", "memory_action" to "list", "thought" to "read memory"))
        // Step 2: open_app (screen op) -> Step 3 SHOULD forward
        fakeLlm.enqueue(buildOpenAppResponse("Settings", "open settings"))
        // Step 3: wait right after screen op -> Step 4 SHOULD forward
        fakeLlm.enqueue(buildWaitResponse("wait for settings to load"))
        // Step 4: tap (screen op) -> Step 5 SHOULD forward
        fakeLlm.enqueue(buildTapResponse(200, 300, "tap item"))
        // Step 5: note (non-screen op) -> Step 6 should NOT forward
        fakeLlm.enqueue(buildNoteResponse("done reading", "take note"))
        // Step 6: finish
        fakeLlm.enqueue(buildFinishResponse("all done"))

        val actionExecutor = mockk<ActionExecutor>(relaxed = true)
        coEvery { actionExecutor.execute(any(), any()) } answers {
            val action = firstArg<Action>()
            val step = secondArg<Int>()
            StepResult(step, action.typeName, action.thought, true, "ok", 10L, false)
        }

        val engine = AgentEngine(
            llmClient = fakeLlm,
            actionExecutor = actionExecutor,
            maxSteps = 10,
            shouldForwardScreenshot = { true },
        )
        val emittedSteps = mutableListOf<Int>()
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            engine.stepScreenshots.collect { emittedSteps.add(it.step) }
        }

        engine.start("open settings and tap item")
        awaitEngineWork(fakeLlm, engine, minRequests = 6)
        collector.cancel()

        assertEquals(listOf(3, 4, 5), emittedSteps)
    }

    @Test
    fun `failed virtual screen action does not forward step screenshot`() = runTest {
        val fakeLlm = FakeLlmClient()
        fakeLlm.enqueue(buildOpenAppResponse("NonExistentApp", "open missing app"))
        fakeLlm.enqueue(buildFinishResponse("app not found"))

        val actionExecutor = mockk<ActionExecutor>(relaxed = true)
        coEvery { actionExecutor.execute(any(), any()) } returns StepResult(
            step = 1, actionType = "open_app", thought = "open missing app",
            success = false, detail = "App not found", durationMs = 10L, completed = false
        )

        val engine = AgentEngine(
            llmClient = fakeLlm,
            actionExecutor = actionExecutor,
            maxSteps = 10,
            shouldForwardScreenshot = { true },
        )
        val emittedSteps = mutableListOf<Int>()
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            engine.stepScreenshots.collect { emittedSteps.add(it.step) }
        }

        engine.start("open missing app")
        awaitEngineWork(fakeLlm, engine, minRequests = 2)
        collector.cancel()

        assertTrue("Expected no screenshot after failed open_app, got $emittedSteps", emittedSteps.isEmpty())
    }

    // --- Helpers ---

    companion object {
        private const val FAKE_SCREENSHOT = "/9j/4AAQSkZJRg=="
    }

    private fun createEngine(
        fakeLlm: FakeLlmClient = FakeLlmClient(),
        maxSteps: Int = 100
    ): AgentEngine {
        val actionExecutor = mockk<ActionExecutor>(relaxed = true)
        return AgentEngine(
            llmClient = fakeLlm,
            actionExecutor = actionExecutor,
            maxSteps = maxSteps
        )
    }

    private suspend fun eventually(
        timeoutMs: Long = 10000,
        intervalMs: Long = 100,
        block: () -> Unit
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastError: Throwable? = null
        while (System.currentTimeMillis() < deadline) {
            try { block(); return }
            catch (e: Throwable) {
                lastError = e
                kotlinx.coroutines.delay(intervalMs)
            }
        }
        throw AssertionError("Timed out after ${timeoutMs}ms", lastError)
    }

    /**
     * Wait for work on the engine's real Dispatchers.Default scope. The
     * coroutine test dispatcher's virtual delay would otherwise race ahead of
     * the engine's first LLM call.
     */
    private fun awaitEngineWork(
        fakeLlm: FakeLlmClient,
        engine: AgentEngine,
        minRequests: Int,
        timeoutMs: Long = 15000,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (fakeLlm.requestHistory.size >= minRequests &&
                engine.state.value is AgentState.Idle
            ) {
                return
            }
            Thread.sleep(20)
        }
        fail(
            "Engine did not finish: requests=${fakeLlm.requestHistory.size}, " +
                "state=${engine.state.value}"
        )
    }

    /** Wait for the engine to settle into an Error state on real time. */
    private fun awaitTerminalError(
        engine: AgentEngine,
        fakeLlm: FakeLlmClient,
        timeoutMs: Long = 15000,
    ): AgentState.Error {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val state = engine.state.value
            if (fakeLlm.requestHistory.isNotEmpty() && state is AgentState.Error) {
                return state
            }
            Thread.sleep(20)
        }
        fail(
            "Engine did not error: requests=${fakeLlm.requestHistory.size}, " +
                "state=${engine.state.value}"
        )
        throw AssertionError("Unreachable")
    }
}
