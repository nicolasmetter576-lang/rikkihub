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
 * 局域网同步的三张表（v53 → v54 AutoMigration）：升级后都是空的，列默认值照实体；删工作区级联删它的同步文件夹。
 */
@RunWith(AndroidJUnit4::class)
class LanSyncTablesMigrationInstrumentedTest {
    private val testDbName = "lan-sync-tables-migration-test"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        SQLiteConfiguration.openHelperFactory(InstrumentationRegistry.getInstrumentation().targetContext),
    )

    @Test
    fun tablesAreAddedEmptyWithDefaultsAndFollowWorkspaceDeletion() {
        helper.createDatabase(testDbName, 53).use { db ->
            val workspace = ContentValues().apply {
                put("id", "w1")
                put("name", "Notes")
                put("root", "w1")
                put("shell_status", "DISABLED")
                put("created_at", 1L)
                put("updated_at", 1L)
            }
            db.insert("workspaces", SQLiteDatabase.CONFLICT_ABORT, workspace)
        }
        helper.runMigrationsAndValidate(testDbName, 54, true).use { db ->
            for (table in listOf("lan_sync_devices", "lan_sync_folders", "lan_sync_meta")) {
                db.query("SELECT COUNT(*) FROM $table").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals(table, 0, c.getInt(0))
                }
            }
            db.execSQL("INSERT INTO lan_sync_devices (device_id, name, created_at) VALUES ('D', 'PC', 1)")
            db.execSQL("INSERT INTO lan_sync_folders (folder_id, workspace_id, label, created_at) VALUES ('abcde-fghij', 'w1', 'Notes', 1)")
            db.query("SELECT addresses FROM lan_sync_devices").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("[\"dynamic\"]", c.getString(0))
            }
            db.query("SELECT type, device_ids, paused, sync_mode, sync_interval_minutes, last_synced_at FROM lan_sync_folders").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("send_receive", c.getString(0))
                assertEquals("[]", c.getString(1))
                assertEquals(0, c.getInt(2))
                assertEquals("auto", c.getString(3))
                assertEquals(30, c.getInt(4))
                assertTrue(c.isNull(5))
            }
            db.execSQL("PRAGMA foreign_keys = ON")
            db.execSQL("DELETE FROM workspaces WHERE id = 'w1'")
            db.query("SELECT COUNT(*) FROM lan_sync_folders").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(0, c.getInt(0))
            }
        }
    }
}
