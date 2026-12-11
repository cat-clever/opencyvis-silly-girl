package ai.sillygirl.schedule

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import ai.sillygirl.AgentService
import ai.sillygirl.R
import ai.sillygirl.db.AppDatabase
import ai.sillygirl.db.RoutineEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScheduleManagerTest {

    private lateinit var app: Application

    @Before
    fun setup() {
        app = ApplicationProvider.getApplicationContext()
        shadowOf(app).clearStartedServices()
    }

    private fun sampleRoutine(
        id: Int = 0,
        instruction: String = "Check today's weather",
        scheduleEnabled: Boolean = true,
        nextTriggerAt: Long? = 1_800_000_000_000L,
    ) = RoutineEntity(
        id = id,
        name = "Morning Brief",
        icon = "⏰",
        instruction = instruction,
        description = null,
        category = "custom",
        isPinned = false,
        useCount = 0,
        lastUsedAt = null,
        createdAt = 1_700_000_000_000L,
        sortOrder = 100,
        scheduleEnabled = scheduleEnabled,
        triggerType = "time",
        scheduleHour = 9,
        scheduleMinute = 0,
        nextTriggerAt = nextTriggerAt,
    )

    @Test
    fun `resolveInstruction resolves string resource key and preserves literal text`() {
        val builtIn = sampleRoutine(instruction = "schedule_system_memory_cleanup_instruction")
        assertEquals(
            app.getString(R.string.schedule_system_memory_cleanup_instruction),
            ScheduleManager.resolveInstruction(app, builtIn),
        )

        val literal = sampleRoutine(instruction = "Open calendar and summarize meetings")
        assertEquals(
            "Open calendar and summarize meetings",
            ScheduleManager.resolveInstruction(app, literal),
        )
    }

    @Test
    fun `buildStartScheduledIntent sets AgentService action and extras`() {
        val routine = sampleRoutine(id = 42, instruction = "Summarize unread emails")
        val intent = ScheduleManager.buildStartScheduledIntent(app, routine)

        assertEquals(AgentService::class.java.name, intent.component?.className)
        assertEquals(ScheduleManager.ACTION_START_SCHEDULED, intent.action)
        assertEquals("Summarize unread emails", intent.getStringExtra("instruction"))
        assertEquals(42, intent.getIntExtra("routine_id", -1))
    }

    @Test
    fun `runNow returns false and skips service when instruction is blank`() {
        val routine = sampleRoutine(id = 7, instruction = "   ")
        val started = ScheduleManager.runNow(app, routine)

        assertFalse(started)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun `runNow starts AgentService and updates stats without altering nextTriggerAt`() = runBlocking {
        val dao = AppDatabase.getInstance(app).routineDao()
        val expectedNext = 1_900_000_000_000L
        val stored = withContext(Dispatchers.IO) {
            val insertedId = dao.insertRoutine(
                sampleRoutine(
                    instruction = "Check weather",
                    scheduleEnabled = false,
                    nextTriggerAt = expectedNext,
                )
            ).toInt()
            dao.getById(insertedId)!!
        }

        val started = withContext(Dispatchers.IO) {
            ScheduleManager.runNow(app, stored)
        }

        assertTrue(started)
        val startedIntent = shadowOf(app).nextStartedService
        assertNotNull(startedIntent)
        assertEquals(AgentService::class.java.name, startedIntent.component?.className)
        assertEquals(ScheduleManager.ACTION_START_SCHEDULED, startedIntent.action)
        assertEquals("Check weather", startedIntent.getStringExtra("instruction"))
        assertEquals(stored.id, startedIntent.getIntExtra("routine_id", -1))

        val updated = withContext(Dispatchers.IO) { dao.getById(stored.id)!! }
        assertEquals(1, updated.useCount)
        assertNotNull(updated.lastTriggeredAt)
        assertEquals(expectedNext, updated.nextTriggerAt)
    }
}
