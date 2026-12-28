package com.aiyougame.companion.memory.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class AppDatabaseMigrationTest {

    @Test
    fun `migrate original v1 with required timestamps`() = runTest {
        migrateV1(nullableDates = false)
    }

    @Test
    fun `migrate later v1 with nullable timestamps`() = runTest {
        migrateV1(nullableDates = true)
    }

    private suspend fun migrateV1(nullableDates: Boolean) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "migration-$nullableDates.db"
        val constraint = if (nullableDates) "" else "NOT NULL"
        val date = if (nullableDates) "NULL" else "1234"
        val expectedDate = if (nullableDates) null else 1234L
        context.deleteDatabase(name)
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL(
                """CREATE TABLE chat_history (
                    msgId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, role TEXT NOT NULL,
                    content TEXT NOT NULL, timestamp INTEGER $constraint,
                    isSent INTEGER NOT NULL, isSummarized INTEGER NOT NULL,
                    characterCode TEXT NOT NULL, userId TEXT NOT NULL)"""
            )
            db.execSQL("CREATE INDEX index_chat_history_timestamp ON chat_history(timestamp)")
            db.execSQL("INSERT INTO chat_history VALUES (1, 'user', 'first', $date, 1, 0, 'gu_chen', 'local')")
            db.execSQL("INSERT INTO chat_history VALUES (9, 'assistant', 'second', $date, 0, 1, 'other', 'local')")
            db.execSQL(
                """CREATE TABLE user_profile (
                    id TEXT NOT NULL PRIMARY KEY, nickname TEXT, gender TEXT, age INTEGER,
                    interests TEXT NOT NULL, moodLogs TEXT NOT NULL,
                    affectionLevel INTEGER NOT NULL, updatedAt INTEGER NOT NULL)"""
            )
            db.execSQL("INSERT INTO user_profile VALUES ('local_user', 'legacy', NULL, 30, '[]', '[]', 73, 17)")
            db.execSQL(
                """CREATE TABLE key_events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    characterId TEXT NOT NULL, type TEXT NOT NULL, content TEXT NOT NULL,
                    happenedAt INTEGER $constraint)"""
            )
            db.execSQL("INSERT INTO key_events VALUES (4, 'other', 'test', 'remember', $date)")
            db.version = 1
        }

        val database = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_1_2)
            .build()
        try {
            assertEquals(2, database.openHelper.writableDatabase.version)
            val chat = database.chatMessageDao()
            assertEquals("first", chat.queryByCharacter("gu_chen", 10).first().single().content)
            assertEquals(
                ChatMessageEntity(9, "assistant", "second", expectedDate, false, true, "other"),
                chat.queryByCharacter("other", 10).first().single()
            )
            assertTrue(chat.insert(ChatMessageEntity(role = "user", content = "new")) > 9)
            val profiles = database.userProfileDao()
            profiles.insertOrUpdate(UserProfileEntity(characterCode = "other", nickname = "new user"))
            assertEquals(
                UserProfileEntity(nickname = "legacy", age = 30, affectionLevel = 73, updatedAt = 17),
                profiles.getByCharacter("gu_chen")
            )
            assertEquals("new user", profiles.getByCharacter("other")?.nickname)
            assertEquals(
                KeyEventEntity(4, "other", "test", "remember", expectedDate),
                database.keyEventDao().queryByCharacter("other").first().single()
            )
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun `schema version 2 compiles and inMemory database works`() = runTest {
        // In-memory databases start fresh and don't apply migrations.
        // This test verifies the version-2 schema compiles correctly.
        val database = Room.inMemoryDatabaseBuilder<AppDatabase>(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java
        ).build()

        val chatDao = database.chatMessageDao()
        val profileDao = database.userProfileDao()
        val keyEventDao = database.keyEventDao()

        // Verify chat message with characterCode
        val msgId = chatDao.insert(
            ChatMessageEntity(
                characterCode = "gu_chen",
                role = "user",
                content = "test message",
                timestamp = System.currentTimeMillis()
            )
        )
        assertTrue(msgId > 0)

        val messages = chatDao.queryByCharacter("gu_chen", limit = 10).first()
        assertEquals(1, messages.size)
        assertEquals("gu_chen", messages[0].characterCode)

        // Verify user profile with characterCode
        profileDao.insertOrUpdate(
            UserProfileEntity(characterCode = "gu_chen", nickname = "TestUser", affectionLevel = 50)
        )
        val profile = profileDao.getByCharacter("gu_chen")
        assertNotNull(profile)
        assertEquals("gu_chen", profile?.characterCode)
        assertEquals("TestUser", profile?.nickname)
        assertEquals(50, profile?.affectionLevel)

        // Verify key event (already had characterId)
        val keyEventId = keyEventDao.insert(
            KeyEventEntity(characterId = "gu_chen", type = "preference_shared", content = "test event")
        )
        assertTrue(keyEventId > 0)

        database.close()
    }

    @Test
    fun `characterCode isolates profiles between characters`() = runTest {
        val database = Room.inMemoryDatabaseBuilder<AppDatabase>(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java
        ).build()

        val profileDao = database.userProfileDao()
        val chatDao = database.chatMessageDao()

        // Insert profiles for two different characters
        profileDao.insertOrUpdate(
            UserProfileEntity(characterCode = "gu_chen", nickname = "顾晨粉丝", affectionLevel = 80)
        )
        profileDao.insertOrUpdate(
            UserProfileEntity(characterCode = "new_char", nickname = "新角色粉丝", affectionLevel = 20)
        )

        // Insert messages for each character
        val now = System.currentTimeMillis()
        chatDao.insert(ChatMessageEntity(characterCode = "gu_chen", role = "user", content = "顾晨你好", timestamp = now))
        chatDao.insert(ChatMessageEntity(characterCode = "new_char", role = "user", content = "新角色你好", timestamp = now))

        // Verify isolation: gu_chen sees only gu_chen data
        val guChenMessages = chatDao.queryByCharacter("gu_chen", limit = 10).first()
        assertEquals(1, guChenMessages.size)
        assertEquals("顾晨你好", guChenMessages[0].content)

        val guChenProfile = profileDao.getByCharacter("gu_chen")
        assertEquals("顾晨粉丝", guChenProfile?.nickname)
        assertEquals(80, guChenProfile?.affectionLevel)

        // Verify isolation: new_char sees only new_char data
        val newCharMessages = chatDao.queryByCharacter("new_char", limit = 10).first()
        assertEquals(1, newCharMessages.size)
        assertEquals("新角色你好", newCharMessages[0].content)

        val newCharProfile = profileDao.getByCharacter("new_char")
        assertEquals("新角色粉丝", newCharProfile?.nickname)
        assertEquals(20, newCharProfile?.affectionLevel)

        database.close()
    }

    @Test
    fun `getByCharacter returns null for non-existent character`() = runTest {
        val database = Room.inMemoryDatabaseBuilder<AppDatabase>(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java
        ).build()

        val profile = database.userProfileDao().getByCharacter("non_existent")
        assertNull(profile)

        database.close()
    }

    @Test
    fun `observeByCharacter emits profile updates`() = runTest {
        val database = Room.inMemoryDatabaseBuilder<AppDatabase>(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java
        ).build()

        val dao = database.userProfileDao()

        dao.insertOrUpdate(UserProfileEntity(characterCode = "gu_chen", nickname = "初始昵称"))
        val observed = dao.observeByCharacter("gu_chen").first()
        assertNotNull(observed)
        assertEquals("初始昵称", observed?.nickname)

        // Update and observe again
        dao.insertOrUpdate(UserProfileEntity(characterCode = "gu_chen", nickname = "新昵称"))
        val updated = dao.observeByCharacter("gu_chen").first()
        assertEquals("新昵称", updated?.nickname)

        database.close()
    }
}
