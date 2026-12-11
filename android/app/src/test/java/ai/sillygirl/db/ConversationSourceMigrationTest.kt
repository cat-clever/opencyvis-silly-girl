package ai.sillygirl.db

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConversationSourceMigrationTest {

    @Test
    fun `normalizeSource maps known channels and defaults unknown to local`() {
        assertEquals(ConversationEntity.SOURCE_LOCAL, ConversationEntity.normalizeSource(null))
        assertEquals(ConversationEntity.SOURCE_LOCAL, ConversationEntity.normalizeSource(""))
        assertEquals(ConversationEntity.SOURCE_LOCAL, ConversationEntity.normalizeSource("unknown"))
        assertEquals(ConversationEntity.SOURCE_TELEGRAM, ConversationEntity.normalizeSource("telegram"))
        assertEquals(ConversationEntity.SOURCE_TELEGRAM, ConversationEntity.normalizeSource("TG"))
        assertEquals(ConversationEntity.SOURCE_QQ, ConversationEntity.normalizeSource("qq"))
        assertEquals(ConversationEntity.SOURCE_FEISHU, ConversationEntity.normalizeSource("feishu"))
        assertEquals(ConversationEntity.SOURCE_DINGTALK, ConversationEntity.normalizeSource("dingtalk"))
        assertEquals(ConversationEntity.SOURCE_NOTIFICATION, ConversationEntity.normalizeSource("notification"))
        assertEquals(ConversationEntity.SOURCE_SCHEDULED, ConversationEntity.normalizeSource("scheduled"))
    }

    @Test
    fun `MIGRATION_9_10 adds source column and backfills notification and message sources`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val dbName = "migration_9_10_test.db"
        context.deleteDatabase(dbName)

        // Create a v9 schema database manually.
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(9) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE conversations (
                                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                title TEXT NOT NULL,
                                status TEXT NOT NULL,
                                createdAt INTEGER NOT NULL,
                                updatedAt INTEGER NOT NULL,
                                pinned INTEGER NOT NULL DEFAULT 0,
                                metricsJson TEXT
                            )
                            """.trimIndent()
                        )
                        db.execSQL(
                            """
                            CREATE TABLE chat_messages (
                                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                conversationId INTEGER NOT NULL,
                                type TEXT NOT NULL,
                                text TEXT NOT NULL,
                                timestamp INTEGER NOT NULL,
                                source TEXT NOT NULL DEFAULT 'local',
                                remoteChatId TEXT,
                                imagePath TEXT,
                                FOREIGN KEY(conversationId) REFERENCES conversations(id) ON DELETE CASCADE
                            )
                            """.trimIndent()
                        )
                        db.execSQL("CREATE INDEX index_chat_messages_conversationId ON chat_messages (conversationId)")
                        db.execSQL(
                            """
                            CREATE TABLE global_memories (
                                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                `key` TEXT NOT NULL,
                                value TEXT NOT NULL,
                                category TEXT NOT NULL,
                                source TEXT NOT NULL,
                                createdAt INTEGER NOT NULL,
                                updatedAt INTEGER NOT NULL,
                                enabled INTEGER NOT NULL
                            )
                            """.trimIndent()
                        )
                        db.execSQL("CREATE UNIQUE INDEX index_global_memories_key ON global_memories (`key`)")
                        db.execSQL(
                            """
                            CREATE TABLE routines (
                                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                name TEXT NOT NULL,
                                icon TEXT NOT NULL,
                                instruction TEXT NOT NULL,
                                description TEXT,
                                category TEXT NOT NULL,
                                isPinned INTEGER NOT NULL,
                                useCount INTEGER NOT NULL,
                                lastUsedAt INTEGER,
                                createdAt INTEGER NOT NULL,
                                sortOrder INTEGER NOT NULL,
                                scheduleEnabled INTEGER NOT NULL DEFAULT 0,
                                triggerType TEXT,
                                scheduleHour INTEGER,
                                scheduleMinute INTEGER,
                                scheduleRepeatDays TEXT,
                                intervalMinutes INTEGER,
                                intervalStartHour INTEGER,
                                intervalEndHour INTEGER,
                                geoLatitude REAL,
                                geoLongitude REAL,
                                geoRadiusMeters REAL,
                                geoTriggerOnEnter INTEGER,
                                geoLocationName TEXT,
                                lastTriggeredAt INTEGER,
                                nextTriggerAt INTEGER
                            )
                            """.trimIndent()
                        )
                        db.execSQL(
                            """
                            CREATE TABLE skills (
                                id TEXT NOT NULL,
                                name TEXT NOT NULL,
                                description TEXT NOT NULL,
                                version TEXT NOT NULL,
                                source TEXT NOT NULL,
                                sourceUrl TEXT,
                                enabled INTEGER NOT NULL,
                                useCount INTEGER NOT NULL,
                                lastUsedAt INTEGER,
                                createdAt INTEGER NOT NULL,
                                updatedAt INTEGER NOT NULL,
                                PRIMARY KEY(id)
                            )
                            """.trimIndent()
                        )
                        db.execSQL("CREATE INDEX index_skills_name ON skills (name)")

                        db.execSQL("INSERT INTO conversations (id, title, status, createdAt, updatedAt, pinned) VALUES (1, 'Local chat', 'completed', 100, 100, 0)")
                        db.execSQL("INSERT INTO conversations (id, title, status, createdAt, updatedAt, pinned) VALUES (2, '[Notification Event] New alert', 'completed', 200, 200, 0)")
                        db.execSQL("INSERT INTO conversations (id, title, status, createdAt, updatedAt, pinned) VALUES (3, 'TG chat', 'completed', 300, 300, 0)")
                        db.execSQL("INSERT INTO chat_messages (conversationId, type, text, timestamp, source) VALUES (3, 'USER_INPUT', 'hi', 301, 'telegram')")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase.close()

        // Re-open through Room with MIGRATION_9_10 to validate schema + backfill.
        val migratedDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_9_10)
            .allowMainThreadQueries()
            .build()

        try {
            val byId = migratedDb.chatDao().getAllConversations().associateBy { it.id }
            assertEquals(ConversationEntity.SOURCE_LOCAL, byId[1L]?.source)
            assertEquals(ConversationEntity.SOURCE_NOTIFICATION, byId[2L]?.source)
            assertEquals(ConversationEntity.SOURCE_TELEGRAM, byId[3L]?.source)
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }
}
