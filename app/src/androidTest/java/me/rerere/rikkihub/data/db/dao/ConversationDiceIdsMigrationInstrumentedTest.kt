package me.rerere.rikkihub.data.db.dao

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.room.testing.MigrationTestHelper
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
 * `conversationentity.dice_ids`（v52 → v53 AutoMigration）。
 * 升级前的会话没有选骰子（`[]`），其余列原样保留。
 */
@RunWith(AndroidJUnit4::class)
class ConversationDiceIdsMigrationInstrumentedTest {
    private val testDbName = "conversation-dice-ids-migration-test"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        SQLiteConfiguration.openHelperFactory(InstrumentationRegistry.getInstrumentation().targetContext),
    )

    @Test
    fun existingConversationsHaveNoDice() {
        helper.createDatabase(testDbName, 52).use { db ->
            val values = ContentValues().apply {
                put("id", "c52")
                put("assistant_id", "0950e2dc-9bd5-4801-afa3-aa887aa36b4e")
                put("title", "old")
                put("nodes", "[]")
                put("create_at", 1L)
                put("update_at", 1L)
                put("lorebook_ids", "[\"b\"]")
            }
            db.insert("conversationentity", SQLiteDatabase.CONFLICT_ABORT, values)
        }
        helper.runMigrationsAndValidate(testDbName, 53, true).use { db ->
            db.query("SELECT lorebook_ids, dice_ids FROM conversationentity WHERE id = 'c52'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("[\"b\"]", c.getString(0))
                assertEquals("[]", c.getString(1))
            }
        }
    }
}
