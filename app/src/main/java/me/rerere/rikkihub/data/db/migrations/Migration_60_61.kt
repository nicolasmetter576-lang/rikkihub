package me.rerere.rikkihub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkihub.data.db.DatabaseMigrationTracker

private val retiredKeys = setOf("book_contents", "book_read", "book_search", "book_update", "str_replace_editor")
private val standardFiles = listOf("workspace_read_file", "workspace_write_file", "workspace_edit_file")

internal fun migrateWorkspaceTools(
    raw: String, minimal: Boolean, approval: Boolean, conflict: Boolean = false,
): String {
    val old = runCatching { Json.parseToJsonElement(raw) as JsonObject }.getOrNull()
    if (old == null && (!conflict || approval)) return raw
    val values = old.orEmpty().toMutableMap()
    fun merge(source: String, target: String) {
        fun setting(key: String): Boolean? {
            val rawValue = values[key] ?: return null
            return (rawValue as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: approval
        }
        val prior = setting(source)
        val specific = setting(target)
        if (prior != null) values[target] = JsonPrimitive(
            if (approval) prior || specific == true else prior && specific != false,
        )
    }
    if (minimal) {
        merge("bash", "workspace_shell")
        standardFiles.forEach { merge("str_replace_editor", it) }
        values.remove("bash")
    }
    values.keys.removeAll(retiredKeys)
    if (conflict && !approval) {
        for (key in standardFiles + listOf("workspace_shell", "bash", "subagent")) {
            values[key] = JsonPrimitive(false)
        }
    }
    return if (values == old) raw else JsonObject(values).toString()
}

val Migration_60_61 = object : Migration(60, 61) {
    override fun migrate(db: SupportSQLiteDatabase) {
        DatabaseMigrationTracker.onMigrationStart(60, 61)
        try {
            db.execSQL(
                """
                CREATE TABLE workspaces_new (
                    id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, root TEXT NOT NULL,
                    shell_status TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,
                    last_access_at INTEGER, tool_approvals TEXT NOT NULL DEFAULT '{}',
                    tool_enablement TEXT NOT NULL DEFAULT '{}', expose_upload INTEGER NOT NULL DEFAULT 1,
                    expose_skills INTEGER NOT NULL DEFAULT 1, expose_tool_outputs INTEGER NOT NULL DEFAULT 1,
                    subagent_model_id TEXT, subagent_allow_context INTEGER NOT NULL DEFAULT 0,
                    subagent_presets TEXT NOT NULL DEFAULT '[]', shell_compatibility_mode INTEGER NOT NULL DEFAULT 0,
                    first_message_file_snapshot INTEGER NOT NULL DEFAULT 0,
                    first_message_file_snapshot_depth INTEGER NOT NULL DEFAULT 1,
                    previous_workspace_config TEXT, remote_enabled INTEGER NOT NULL DEFAULT 0,
                    codemode_mode TEXT NOT NULL DEFAULT 'off', codemode_approval TEXT NOT NULL DEFAULT 'follow_tools',
                    linux_runtime_id TEXT DEFAULT '__legacy_unmigrated__', freehand INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO workspaces_new SELECT id, name, root, shell_status, created_at, updated_at,
                    last_access_at, tool_approvals, tool_enablement, expose_upload, expose_skills,
                    expose_tool_outputs, subagent_model_id, subagent_allow_context, subagent_presets,
                    shell_compatibility_mode, first_message_file_snapshot, first_message_file_snapshot_depth,
                    NULL, remote_enabled, codemode_mode, codemode_approval,
                    CASE WHEN book_mode AND NOT remote_enabled AND linux_runtime_id = '__legacy_unmigrated__'
                        THEN NULL ELSE linux_runtime_id END,
                    CASE WHEN book_mode OR harness_minimal THEN 0 ELSE freehand END
                FROM workspaces
                """.trimIndent(),
            )
            db.query(
                "SELECT id, harness_minimal, book_mode, freehand, book_prompt_language, tool_enablement, tool_approvals FROM workspaces",
            ).use { rows ->
                while (rows.moveToNext()) {
                    val minimal = rows.getInt(1) != 0
                    val book = rows.getInt(2) != 0
                    val freehand = rows.getInt(3) != 0
                    val conflict = minimal && book || freehand && (minimal || book)
                    val enabled = migrateWorkspaceTools(rows.getString(5), minimal, approval = false, conflict)
                    val approvals = migrateWorkspaceTools(rows.getString(6), minimal, approval = true, conflict)
                    if (!minimal && !book && rows.getString(5) == enabled && rows.getString(6) == approvals) continue
                    val original = buildJsonObject {
                        put("mode", when {
                            minimal -> "HARNESS_MINIMAL"
                            book -> "BOOK"
                            freehand -> "FREEHAND"
                            else -> "NORMAL"
                        })
                        put("minimal", minimal)
                        put("book", book)
                        put("freehand", freehand)
                        put("language", rows.getString(4))
                        put("enablement", rows.getString(5))
                        put("approvals", rows.getString(6))
                    }
                    db.execSQL(
                        "UPDATE workspaces_new SET tool_enablement=?, tool_approvals=?, previous_workspace_config=? WHERE id=?",
                        arrayOf(enabled, approvals, original.toString(), rows.getString(0)),
                    )
                }
            }
            // DROP TABLE can cascade while foreign keys are enabled. Keep the children and their indexes intact.
            val dependents = listOf("workspace_device_mounts", "workspace_remote_configs", "lan_sync_folders")
            for (table in dependents) {
                db.execSQL("CREATE TEMP TABLE saved_$table AS SELECT * FROM $table")
                db.execSQL("DELETE FROM $table")
            }
            db.execSQL("DROP TABLE workspaces")
            db.execSQL("ALTER TABLE workspaces_new RENAME TO workspaces")
            db.execSQL("CREATE UNIQUE INDEX index_workspaces_root ON workspaces(root)")
            db.execSQL("CREATE INDEX index_workspaces_updated_at ON workspaces(updated_at)")
            for (table in dependents) {
                db.execSQL("INSERT INTO $table SELECT * FROM saved_$table")
                db.execSQL("DROP TABLE saved_$table")
            }
        } finally {
            DatabaseMigrationTracker.onMigrationEnd()
        }
    }
}
