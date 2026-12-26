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
 * 提炼材料表（v64 → v65 AutoMigration）：升级保留已有文风与粘贴原文，新增空的材料与目录段表，
 * 且删文风或删材料时按外键级联清理。
 */
@RunWith(AndroidJUnit4::class)
class DistillMaterialMigrationInstrumentedTest {
    private val testDbName = "distill-material-migration-test"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        SQLiteConfiguration.openHelperFactory(InstrumentationRegistry.getInstrumentation().targetContext),
    )

    @Test
    fun migratesFrom64To65PreservesExistingDistillDataAndCascadesDeletes() {
        helper.createDatabase(testDbName, 64).use { db ->
            db.execSQL(
                "INSERT INTO distill_style (id, name, created_at, updated_at) " +
                    "VALUES ('s1', '既有文风一', 100, 100), ('s2', '既有文风二', 200, 200)",
            )
            db.execSQL(
                "INSERT INTO distill_source (id, style_id, title, char_length, created_at, updated_at) " +
                    "VALUES ('src1', 's1', '粘贴原文', 12, 100, 100)",
            )
        }

        helper.runMigrationsAndValidate(testDbName, 65, true).use { db ->
            // Existing v64 data survives untouched.
            assertEquals(listOf("s1", "s2"), db.strings("SELECT id FROM distill_style ORDER BY id"))
            assertEquals(listOf("src1"), db.strings("SELECT id FROM distill_source"))

            // New tables are added empty.
            assertEquals(0, db.count("distill_material"))
            assertEquals(0, db.count("distill_material_section"))

            db.execSQL("PRAGMA foreign_keys = ON")

            // Insert materials relying on column defaults and verify them.
            db.execSQL(
                "INSERT INTO distill_material (id, style_id, title, file_name, format, text_file, char_length, created_at, updated_at) " +
                    "VALUES ('m1', 's1', '书一', 'a.epub', 'epub', '00000000-0000-0000-0000-000000000001.text', 100, 300, 300), " +
                    "('m2', 's2', '书二', 'b.txt', 'text', '00000000-0000-0000-0000-000000000002.text', 200, 400, 400)",
            )
            db.query("SELECT revision, author, active, order_index, issues_json FROM distill_material WHERE id = 'm1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1L, c.getLong(0))
                assertEquals("", c.getString(1))
                assertEquals(1, c.getInt(2))
                assertEquals(0, c.getInt(3))
                assertEquals("[]", c.getString(4))
            }

            db.execSQL(
                "INSERT INTO distill_material_section (material_id, section_index, title, preview, level, start_offset, end_offset, tokens, supplement, selected) " +
                    "VALUES ('m1', 0, '第一章', '前几字', 1, 0, 100, 30, 0, 1), " +
                    "('m2', 0, '第一章', '另一书', 1, 0, 200, 60, 0, 1)",
            )
            assertEquals(2, db.count("distill_material_section"))

            // Deleting a material cascades to its sections.
            db.execSQL("DELETE FROM distill_material WHERE id = 'm1'")
            assertEquals(listOf("m2"), db.strings("SELECT id FROM distill_material"))
            assertEquals(listOf("m2"), db.strings("SELECT material_id FROM distill_material_section"))

            // Deleting the parent style cascades to its remaining material and sections.
            db.execSQL("DELETE FROM distill_style WHERE id = 's2'")
            assertEquals(0, db.count("distill_material"))
            assertEquals(0, db.count("distill_material_section"))
            assertEquals(listOf("s1"), db.strings("SELECT id FROM distill_style"))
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
