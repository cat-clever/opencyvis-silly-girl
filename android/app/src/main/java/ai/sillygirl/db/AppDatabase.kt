package ai.sillygirl.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ConversationEntity::class,
        ChatMessageEntity::class,
        GlobalMemoryEntity::class,
        RoutineEntity::class,
        SkillEntity::class,
        OpenVpnProfileEntity::class,
        ProxyProfileEntity::class,
        ProxySubscriptionEntity::class
    ],
    version = 12
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun chatDao(): ChatDao
    abstract fun globalMemoryDao(): GlobalMemoryDao
    abstract fun routineDao(): RoutineDao
    abstract fun skillDao(): SkillDao
    abstract fun openVpnProfileDao(): OpenVpnProfileDao
    abstract fun proxyProfileDao(): ProxyProfileDao
    abstract fun proxySubscriptionDao(): ProxySubscriptionDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `global_memories` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `key` TEXT NOT NULL,
                        `value` TEXT NOT NULL,
                        `category` TEXT NOT NULL,
                        `source` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        `enabled` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_global_memories_key` ON `global_memories` (`key`)"
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chat_messages ADD COLUMN source TEXT NOT NULL DEFAULT 'local'")
                db.execSQL("ALTER TABLE chat_messages ADD COLUMN remoteChatId TEXT")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `routines` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `icon` TEXT NOT NULL,
                        `instruction` TEXT NOT NULL,
                        `description` TEXT,
                        `category` TEXT NOT NULL,
                        `isPinned` INTEGER NOT NULL,
                        `useCount` INTEGER NOT NULL,
                        `lastUsedAt` INTEGER,
                        `createdAt` INTEGER NOT NULL,
                        `sortOrder` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE routines ADD COLUMN scheduleEnabled INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE routines ADD COLUMN triggerType TEXT")
                db.execSQL("ALTER TABLE routines ADD COLUMN scheduleHour INTEGER")
                db.execSQL("ALTER TABLE routines ADD COLUMN scheduleMinute INTEGER")
                db.execSQL("ALTER TABLE routines ADD COLUMN scheduleRepeatDays TEXT")
                db.execSQL("ALTER TABLE routines ADD COLUMN intervalMinutes INTEGER")
                db.execSQL("ALTER TABLE routines ADD COLUMN intervalStartHour INTEGER")
                db.execSQL("ALTER TABLE routines ADD COLUMN intervalEndHour INTEGER")
                db.execSQL("ALTER TABLE routines ADD COLUMN geoLatitude REAL")
                db.execSQL("ALTER TABLE routines ADD COLUMN geoLongitude REAL")
                db.execSQL("ALTER TABLE routines ADD COLUMN geoRadiusMeters REAL")
                db.execSQL("ALTER TABLE routines ADD COLUMN geoTriggerOnEnter INTEGER")
                db.execSQL("ALTER TABLE routines ADD COLUMN geoLocationName TEXT")
                db.execSQL("ALTER TABLE routines ADD COLUMN lastTriggeredAt INTEGER")
                db.execSQL("ALTER TABLE routines ADD COLUMN nextTriggerAt INTEGER")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `skills` (
                        `id` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `description` TEXT NOT NULL,
                        `version` TEXT NOT NULL,
                        `source` TEXT NOT NULL,
                        `sourceUrl` TEXT,
                        `enabled` INTEGER NOT NULL,
                        `useCount` INTEGER NOT NULL,
                        `lastUsedAt` INTEGER,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_skills_name` ON `skills` (`name`)"
                )
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE conversations ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE conversations ADD COLUMN metricsJson TEXT")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chat_messages ADD COLUMN imagePath TEXT")
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE conversations ADD COLUMN source TEXT NOT NULL DEFAULT 'local'"
                )
                db.execSQL(
                    """
                    UPDATE conversations
                    SET source = 'notification'
                    WHERE title LIKE '[Notification Event]%'
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    UPDATE conversations
                    SET source = (
                        SELECT m.source FROM chat_messages m
                        WHERE m.conversationId = conversations.id AND m.source != 'local'
                        ORDER BY m.timestamp ASC LIMIT 1
                    )
                    WHERE source = 'local' AND EXISTS (
                        SELECT 1 FROM chat_messages m
                        WHERE m.conversationId = conversations.id AND m.source != 'local'
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `openvpn_profiles` (
                        `id` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `server` TEXT NOT NULL,
                        `port` INTEGER NOT NULL,
                        `proto` TEXT NOT NULL,
                        `cipher` TEXT NOT NULL,
                        `dataCiphers` TEXT,
                        `auth` TEXT NOT NULL,
                        `username` TEXT,
                        `password` TEXT,
                        `caCert` TEXT NOT NULL,
                        `clientCert` TEXT,
                        `clientKey` TEXT,
                        `tlsAuth` TEXT,
                        `keyDirection` TEXT,
                        `tlsCrypt` TEXT,
                        `tlsCryptV2` TEXT,
                        `customDns` TEXT,
                        `rawOvpnBackup` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `proxy_profiles` (
                        `id` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `type` TEXT NOT NULL,
                        `server` TEXT NOT NULL,
                        `port` INTEGER NOT NULL,
                        `yamlSnippet` TEXT NOT NULL,
                        `rawShareUri` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `proxy_subscriptions` (
                        `id` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `url` TEXT,
                        `rawYaml` TEXT NOT NULL,
                        `nodeCount` INTEGER NOT NULL,
                        `groupCount` INTEGER NOT NULL,
                        `ruleCount` INTEGER NOT NULL,
                        `primaryGroupName` TEXT,
                        `uploadBytes` INTEGER,
                        `downloadBytes` INTEGER,
                        `totalBytes` INTEGER,
                        `expireTimestamp` INTEGER,
                        `lastUpdatedAt` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE openvpn_profiles ADD COLUMN compLzo TEXT")
            }
        }

        fun getInstance(context: Context): AppDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "sillygirl.db"
                )
                    .addMigrations(
                        MIGRATION_1_2,
                        MIGRATION_2_3,
                        MIGRATION_3_4,
                        MIGRATION_4_5,
                        MIGRATION_5_6,
                        MIGRATION_6_7,
                        MIGRATION_7_8,
                        MIGRATION_8_9,
                        MIGRATION_9_10,
                        MIGRATION_10_11,
                        MIGRATION_11_12
                    )
                    .addCallback(object : Callback() {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            super.onCreate(db)
                            // Pre-fill builtin routines on first creation
                            populateBuiltinRoutines(db)
                        }

                        override fun onOpen(db: SupportSQLiteDatabase) {
                            super.onOpen(db)
                            db.query("SELECT COUNT(*) FROM routines").use { cursor ->
                                if (cursor.moveToFirst() && cursor.getInt(0) == 0) {
                                    populateBuiltinRoutines(db)
                                }
                            }
                            // Ensure debug routines exist (added in later version)
                            db.query("SELECT COUNT(*) FROM routines WHERE category = 'debug'").use { cursor ->
                                if (cursor.moveToFirst() && cursor.getInt(0) == 0) {
                                    populateDebugRoutines(db)
                                }
                            }
                            // Ensure default system scheduled tasks exist
                            ensureSystemSchedules(db)
                        }
                    })
                    .build()
                    .also { INSTANCE = it }
            }

        private fun populateBuiltinRoutines(db: SupportSQLiteDatabase) {
            val now = System.currentTimeMillis()
            val routines = listOf(
                Triple("routine_coffee", "☕", "routine_coffee_instruction"),
                Triple("routine_email", "📧", "routine_email_instruction"),
                Triple("routine_calendar", "📅", "routine_calendar_instruction"),
                Triple("routine_weather", "🌤️", "routine_weather_instruction"),
                Triple("routine_open_app", "📱", "routine_open_app_instruction")
            )
            routines.forEachIndexed { index, (name, icon, instruction) ->
                db.execSQL(
                    """
                    INSERT OR IGNORE INTO routines (name, icon, instruction, description, category, isPinned, useCount, lastUsedAt, createdAt, sortOrder, scheduleEnabled)
                    VALUES (?, ?, ?, ?, 'builtin', 0, 0, NULL, ?, ?, 0)
                    """.trimIndent(),
                    arrayOf(name, icon, instruction, "${name}_desc", now, index)
                )
            }
            // Debug routines (category = 'debug')
            populateDebugRoutines(db)
            // Default system scheduled tasks (category = 'system')
            ensureSystemSchedules(db)
        }

        private fun populateDebugRoutines(db: SupportSQLiteDatabase) {
            val now = System.currentTimeMillis()
            val debugRoutines = listOf(
                Triple("routine_open_settings", "⚙", "action:open_settings")
            )
            debugRoutines.forEachIndexed { index, (name, icon, instruction) ->
                db.execSQL(
                    """
                    INSERT OR IGNORE INTO routines (name, icon, instruction, description, category, isPinned, useCount, lastUsedAt, createdAt, sortOrder, scheduleEnabled)
                    VALUES (?, ?, ?, ?, 'debug', 0, 0, NULL, ?, ?, 0)
                    """.trimIndent(),
                    arrayOf(name, icon, instruction, "${name}_desc", now, 100 + index)
                )
            }
        }

        internal fun ensureSystemSchedules(db: SupportSQLiteDatabase) {
            db.query(
                "SELECT COUNT(*) FROM routines WHERE category = ? AND name = ?",
                arrayOf(RoutineEntity.CATEGORY_SYSTEM, RoutineEntity.SYSTEM_MEMORY_CLEANUP_NAME)
            ).use { cursor ->
                if (cursor.moveToFirst() && cursor.getInt(0) > 0) return
            }
            val now = System.currentTimeMillis()
            db.execSQL(
                """
                INSERT INTO routines (
                    name, icon, instruction, description, category,
                    isPinned, useCount, lastUsedAt, createdAt, sortOrder,
                    scheduleEnabled, triggerType, scheduleHour, scheduleMinute, scheduleRepeatDays
                )
                VALUES (?, ?, ?, ?, ?, 0, 0, NULL, ?, -100, 1, 'time', ?, ?, NULL)
                """.trimIndent(),
                arrayOf<Any>(
                    RoutineEntity.SYSTEM_MEMORY_CLEANUP_NAME,
                    RoutineEntity.SYSTEM_MEMORY_CLEANUP_ICON,
                    RoutineEntity.SYSTEM_MEMORY_CLEANUP_INSTRUCTION,
                    RoutineEntity.SYSTEM_MEMORY_CLEANUP_DESC,
                    RoutineEntity.CATEGORY_SYSTEM,
                    now,
                    RoutineEntity.SYSTEM_MEMORY_CLEANUP_HOUR,
                    RoutineEntity.SYSTEM_MEMORY_CLEANUP_MINUTE,
                )
            )
        }

        fun ensureBuiltinRoutines(context: Context) {
            val db = getInstance(context).openHelper.writableDatabase
            db.query("SELECT COUNT(*) FROM routines").use { cursor ->
                if (cursor.moveToFirst() && cursor.getInt(0) == 0) {
                    populateBuiltinRoutines(db)
                }
            }
            ensureSystemSchedules(db)
        }
    }
}
