package com.aiyougame.companion.memory.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Main Room database for the app.
 * Contains:
 * - ChatMessageEntity: Chat history (local only, never synced)
 * - UserProfileEntity: User profile with affection level (local only, never synced)
 * - KeyEventEntity: Important user-character events (local only, never synced)
 *
 */
@Database(
    entities = [
        ChatMessageEntity::class,
        UserProfileEntity::class,
        KeyEventEntity::class
    ],
    version = 2,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    companion object {
        const val DATABASE_NAME = "aiyougame.db"

        @JvmStatic val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) = with(database) {
                // V1 shipped with a single profile key. Chat already had characterCode
                // and some builds made both timestamps NOT NULL. Rebuild inside
                // Room's upgrade transaction so a failed copy preserves the old DB.
                val chat = columns("chat_history")
                execSQL(
                    """CREATE TABLE chat_history_v2 (
                        msgId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        role TEXT NOT NULL, content TEXT NOT NULL, timestamp INTEGER,
                        isSent INTEGER NOT NULL, isSummarized INTEGER NOT NULL,
                        characterCode TEXT NOT NULL, userId TEXT NOT NULL)"""
                )
                if (chat.isNotEmpty()) {
                    val character = if ("characterCode" in chat) "characterCode" else "'gu_chen'"
                    execSQL(
                        """INSERT INTO chat_history_v2
                            SELECT msgId, role, content, timestamp, isSent, isSummarized,
                            $character, userId FROM chat_history"""
                    )
                    execSQL("DROP TABLE chat_history")
                }
                execSQL("ALTER TABLE chat_history_v2 RENAME TO chat_history")
                execSQL("CREATE INDEX index_chat_history_userId_characterCode ON chat_history(userId, characterCode)")
                execSQL("CREATE INDEX index_chat_history_timestamp ON chat_history(timestamp)")

                val profiles = columns("user_profile")
                execSQL(
                    """CREATE TABLE user_profile_v2 (
                        id TEXT NOT NULL, characterCode TEXT NOT NULL, nickname TEXT,
                        gender TEXT, age INTEGER, interests TEXT NOT NULL, moodLogs TEXT NOT NULL,
                        affectionLevel INTEGER NOT NULL, updatedAt INTEGER NOT NULL,
                        PRIMARY KEY(id, characterCode))"""
                )
                if (profiles.isNotEmpty()) {
                    val character = if ("characterCode" in profiles) "characterCode" else "'gu_chen'"
                    execSQL(
                        """INSERT INTO user_profile_v2
                            SELECT id, $character, nickname, gender, age, interests,
                            moodLogs, affectionLevel, updatedAt FROM user_profile"""
                    )
                    execSQL("DROP TABLE user_profile")
                }
                execSQL("ALTER TABLE user_profile_v2 RENAME TO user_profile")
                execSQL("CREATE UNIQUE INDEX index_user_profile_id_characterCode ON user_profile(id, characterCode)")

                execSQL(
                    """CREATE TABLE key_events_v2 (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, characterId TEXT NOT NULL,
                        type TEXT NOT NULL, content TEXT NOT NULL, happenedAt INTEGER)"""
                )
                if (columns("key_events").isNotEmpty()) {
                    execSQL(
                        """INSERT INTO key_events_v2
                            SELECT id, characterId, type, content, happenedAt FROM key_events"""
                    )
                    execSQL("DROP TABLE key_events")
                }
                execSQL("ALTER TABLE key_events_v2 RENAME TO key_events")
                execSQL("CREATE INDEX index_key_events_characterId_happenedAt ON key_events(characterId, happenedAt)")
            }

            private fun SupportSQLiteDatabase.columns(table: String): Set<String> =
                query("PRAGMA table_info($table)").use { cursor ->
                    val column = cursor.getColumnIndexOrThrow("name")
                    buildSet {
                        while (cursor.moveToNext()) add(cursor.getString(column))
                    }
                }
        }
    }

    abstract fun chatMessageDao(): ChatMessageDao
    abstract fun userProfileDao(): UserProfileDao
    abstract fun keyEventDao(): KeyEventDao
}
