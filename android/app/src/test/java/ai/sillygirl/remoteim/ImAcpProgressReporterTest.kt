package ai.sillygirl.remoteim

import ai.sillygirl.acp.AcpProgress
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImAcpProgressReporterTest {

    @Test
    fun `flushes tool updates early, coalesces same tool status, and emits heartbeat`() = runBlocking {
        val sent = mutableListOf<String>()
        var typingCount = 0
        var fakeNow = 10_000L

        val reporter = ImAcpProgressReporter(
            serverName = "agy",
            channelId = "telegram",
            intervalMs = 1_000L,
            sendText = { sent.add(it) },
            sendTyping = { typingCount++ },
            initialDelayMs = 5_000L,
            firstToolCoalesceMs = 50L,
            typingIntervalMs = 500L,
            clock = { fakeNow },
        )

        reporter.start(this)
        try {
            fakeNow = 11_000L
            reporter.onProgress(AcpProgress(AcpProgress.Kind.STATUS, "Connected: agy 1.0"))
            reporter.onProgress(AcpProgress(AcpProgress.Kind.THOUGHT, "Inspecting repository files"))
            reporter.onProgress(AcpProgress(AcpProgress.Kind.TOOL, "Read file (in_progress)", toolCalls = 1))
            reporter.onProgress(AcpProgress(AcpProgress.Kind.TOOL, "Read file (completed)", toolCalls = 1))
            reporter.onProgress(AcpProgress(AcpProgress.Kind.TOOL, "Run tests (in_progress)", toolCalls = 2))

            // Wait for first coalesced flush
            for (i in 0 until 40) {
                if (sent.isNotEmpty()) break
                delay(25)
            }
            assertEquals(1, sent.size)
            val first = sent[0]
            assertTrue(first.contains("⏳ [agy · 1s]"))
            assertTrue(first.contains("💭 Inspecting repository files"))
            assertTrue(first.contains("⚙ Read file (completed)"))
            assertTrue(!first.contains("Read file (in_progress)"))
            assertTrue(first.contains("⚙ Run tests (in_progress)"))

            // Advance clock and wait for heartbeat while Run tests is still running
            fakeNow = 26_000L
            for (i in 0 until 60) {
                if (sent.size >= 2) break
                delay(30)
            }
            assertTrue(sent.size >= 2)
            assertTrue(sent[1].contains("⏳ [agy · 16s]"))
            assertTrue(sent[1].contains("⚙ Run tests (in_progress)"))
            assertTrue(typingCount >= 1)
        } finally {
            reporter.stop()
        }
    }

    @Test
    fun `fast task without tool calls sends no intermediate progress`() = runBlocking {
        val sent = mutableListOf<String>()
        val reporter = ImAcpProgressReporter(
            serverName = "agy",
            channelId = "feishu",
            intervalMs = 1_000L,
            sendText = { sent.add(it) },
            initialDelayMs = 2_000L,
        )

        reporter.start(this)
        reporter.onProgress(AcpProgress(AcpProgress.Kind.STATUS, "Connected: agy 1.0"))
        delay(50)
        reporter.stop()

        assertTrue(sent.isEmpty())
    }

    @Test
    fun `qq channel enforces passive reply budget cap`() = runBlocking {
        val sent = mutableListOf<String>()
        var fakeNow = 0L
        val reporter = ImAcpProgressReporter(
            serverName = "agy",
            channelId = "qq",
            intervalMs = 1_000L,
            sendText = { sent.add(it) },
            qqFirstDelayMs = 40L,
            qqMinIntervalMs = 40L,
            qqMaxUpdates = 2,
            clock = { fakeNow },
        )

        reporter.start(this)
        try {
            fakeNow = 12_000L
            reporter.onProgress(AcpProgress(AcpProgress.Kind.TOOL, "Build project (in_progress)", toolCalls = 1))
            delay(250)
            assertEquals(2, sent.size)
        } finally {
            reporter.stop()
        }
    }
}
