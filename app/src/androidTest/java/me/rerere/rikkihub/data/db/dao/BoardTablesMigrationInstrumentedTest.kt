package me.rerere.rikkihub.data.db.dao

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.SQLiteConfiguration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 看板的六张表（v54 → v55 AutoMigration）：升级后都是空的；删会话时单会话看板连同绑定、会话记录一起删，
 * 持久看板和它的历史留下。
 */
@RunWith(AndroidJUnit4::class)
class BoardTablesMigrationInstrumentedTest {
    private val testDbName = "board-tables-migration-test"
    private val tables = listOf(
        "board", "board_assistant_binding", "board_conversation_binding", "board_session", "board_revision", "board_blob",
    )

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        SQLiteConfiguration.openHelperFactory(InstrumentationRegistry.getInstrumentation().targetContext),
    )

    @Test
    fun tablesAreAddedEmptyAndFollowConversationDeletion() {
        helper.createDatabase(testDbName, 54).use { db ->
            db.execSQL("INSERT INTO ConversationEntity (id, title, nodes, create_at, update_at) VALUES ('c1', 't', '[]', 1, 1)")
            db.execSQL("INSERT INTO ConversationEntity (id, title, nodes, create_at, update_at) VALUES ('c2', 't', '[]', 1, 1)")
        }
        helper.runMigrationsAndValidate(testDbName, 55, true).use { db ->
            tables.forEach { assertEquals(it, 0, db.count(it)) }

            db.execSQL("PRAGMA foreign_keys = ON")
            // c1 owns a conversation board; c2 uses a persistent one.
            db.execSQL("INSERT INTO board (id, name, kind, owner_conversation_id, created_at, updated_at) VALUES ('own', 'b', 'CONVERSATION', 'c1', 1, 1)")
            db.execSQL("INSERT INTO board (id, name, kind, created_at, updated_at) VALUES ('shared', 'b', 'PERSISTENT', 1, 1)")
            db.execSQL("INSERT INTO board_conversation_binding (conversation_id, board_id) VALUES ('c1', 'own'), ('c2', 'shared')")
            db.execSQL("INSERT INTO board_session (board_id, conversation_id) VALUES ('own', 'c1'), ('shared', 'c2')")
            db.execSQL(
                "INSERT INTO board_revision (id, board_id, conversation_id, anchor_message_id, created_at, source, panels, theme, state) " +
                    "VALUES ('r1', 'own', 'c1', 'm1', 1, 'USER', '[]', '{}', '{}'), ('r2', 'shared', 'c2', 'm1', 1, 'USER', '[]', '{}', '{}')"
            )
            db.execSQL("INSERT INTO board_blob (board_id, hash, content) VALUES ('own', 'h', 'x'), ('shared', 'h', 'x')")
            db.query("SELECT settings, layout, locked FROM board WHERE id = 'own'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("{}", c.getString(0))
                assertEquals("{}", c.getString(1))
                assertEquals(0, c.getInt(2))
            }

            db.execSQL("DELETE FROM ConversationEntity WHERE id IN ('c1', 'c2')")

            assertEquals(listOf("shared"), db.strings("SELECT id FROM board"))
            assertEquals(0, db.count("board_conversation_binding"))
            assertEquals(0, db.count("board_session"))
            assertEquals(listOf("r2"), db.strings("SELECT id FROM board_revision"))
            assertEquals(listOf("shared"), db.strings("SELECT board_id FROM board_blob"))
        }
    }

    private fun SupportSQLiteDatabase.count(table: String): Int = query("SELECT COUNT(*) FROM $table").use { c ->
        assertTrue(c.moveToFirst())
        c.getInt(0)
    }

    private fun SupportSQLiteDatabase.strings(sql: String): List<String> = query(sql).use { c ->
        buildList { while (c.moveToNext()) add(c.getString(0)) }
    }
}
