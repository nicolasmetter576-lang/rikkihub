package me.rerere.rikkihub.data.db.dao

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.SQLiteConfiguration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceFreehandMigrationInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @get:Rule
    val helper = MigrationTestHelper(
        instrumentation,
        AppDatabase::class.java,
        emptyList(),
        SQLiteConfiguration.openHelperFactory(instrumentation.targetContext),
    )

    @Test
    fun migrate59To60PreservesWorkspaceRowsDependenciesAndPendingCalls() {
        val name = "workspace-freehand-migration"
        val tables = listOf(
            "workspaces", "workspace_device_mounts", "workspace_remote_configs",
            "lan_sync_devices", "lan_sync_folders", "message_node",
        )
        val before = helper.createDatabase(name, 59).use { db ->
            for ((id, book, minimal) in listOf(Triple("normal", 0, 0), Triple("book", 1, 0), Triple("minimal", 0, 1))) {
                db.execSQL(
                    """INSERT INTO workspaces (id, name, root, shell_status, created_at, updated_at, book_mode,
                       harness_minimal, remote_enabled, tool_enablement, tool_approvals, codemode_mode, expose_upload)
                       VALUES (?, ?, ?, 'READY', 10, 20, ?, ?, ?, '{"workspace_shell":false}', '{"bash":true}', 'only', 0)""",
                    arrayOf<Any>(id, "Workspace $id", "root-$id", book, minimal, book),
                )
            }
            db.execSQL(
                """INSERT INTO workspace_device_mounts (id, workspace_id, alias, source_relative_path, created_at, updated_at)
                   VALUES ('mount', 'minimal', 'notes', 'Documents/notes', 10, 20)""",
            )
            db.execSQL(
                """INSERT INTO workspace_remote_configs (workspace_id, host, username, auth_type, remote_path, updated_at)
                   VALUES ('book', 'example.invalid', 'user', 'PASSWORD', '/work', 20)""",
            )
            db.execSQL("INSERT INTO lan_sync_devices (device_id, name, created_at) VALUES ('device', 'Peer', 10)")
            db.execSQL(
                """INSERT INTO lan_sync_folders (folder_id, workspace_id, label, device_ids, created_at)
                   VALUES ('sync', 'normal', 'Notes', '["device"]', 10)""",
            )
            db.execSQL("INSERT INTO ConversationEntity (id, title, nodes, create_at, update_at) VALUES ('c', 'chat', '[]', 1, 2)")
            db.execSQL(
                """INSERT INTO message_node (id, conversation_id, node_index, messages, select_index)
                   VALUES ('node', 'c', 0, '[{"parts":[{"type":"tool","toolName":"bash","toolCallId":"call",
                   "input":"{}","approvalState":{"type":"pending"}}]}]', 0)""",
            )
            tables.associateWith { db.rows(it) }
        }

        helper.runMigrationsAndValidate(name, 60, true).use { db ->
            db.execSQL("PRAGMA foreign_keys = ON")
            for ((table, rows) in before) assertEquals(table, rows, db.rows(table))
            db.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
            assertEquals(3, db.count("workspaces WHERE freehand = 0"))
            db.execSQL(
                """INSERT INTO workspaces (id, name, root, shell_status, created_at, updated_at, freehand)
                   VALUES ('new', 'New', 'new', 'DISABLED', 11, 21, 1)""",
            )
            db.execSQL("UPDATE workspaces SET freehand = 1 WHERE id = 'normal'")
            assertEquals(2, db.count("workspaces WHERE freehand = 1"))
            assertEquals(1, db.count("lan_sync_folders WHERE workspace_id = 'normal'"))
            db.execSQL("DELETE FROM workspaces WHERE id <> 'new'")
            for (table in listOf("workspace_device_mounts", "workspace_remote_configs", "lan_sync_folders")) {
                assertEquals(table, 0, db.count(table))
            }
            assertEquals(1, db.count("workspaces WHERE id = 'new'"))
        }
    }

    private fun SupportSQLiteDatabase.rows(table: String) = query("SELECT rowid, * FROM $table ORDER BY rowid").use { cursor ->
        val columns = cursor.columnNames.indices.filter { cursor.getColumnName(it) != "freehand" }
        buildList {
            while (cursor.moveToNext()) add(columns.associate { cursor.getColumnName(it) to cursor.getString(it) })
        }
    }

    private fun SupportSQLiteDatabase.count(from: String) = query("SELECT COUNT(*) FROM $from").use {
        it.moveToFirst()
        it.getInt(0)
    }
}
