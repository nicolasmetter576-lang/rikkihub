package me.rerere.rikkihub.data.ai.tools

import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.db.migrations.migrateWorkspaceTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * tool_enablement 纯模型测试: 缺省启用 / 稳定 ID / 损坏 fail-closed / 增量 merge.
 */
class WorkspaceToolEnablementTest {

    private fun entity(toolEnablement: String = "{}") = WorkspaceEntity(
        id = "w1",
        name = "w1",
        root = "w1",
        createdAt = 1L,
        updatedAt = 1L,
        toolEnablement = toolEnablement,
    )

    @Test
    fun stableIdsAreFixedPerMode() {
        assertEquals(
            setOf(
                "workspace_read_file", "workspace_write_file", "workspace_edit_file",
                "workspace_shell", "subagent",
            ),
            WorkspaceToolEnablement.normalIds.toSet(),
        )
        assertEquals(listOf("bash"), WorkspaceToolEnablement.idsFor(WorkspaceMode.FREEHAND))
        assertEquals(6, WorkspaceToolEnablement.configurableIds.size)
        assertEquals(WorkspaceToolEnablement.normalIds, WorkspaceToolEnablement.idsFor(WorkspaceMode.NORMAL))
    }

    @Test
    fun defaultsEnableEveryTool() {
        // 缺省迁移语义: 新列默认 "{}", 缺键即启用
        for (id in WorkspaceToolEnablement.configurableIds) {
            assertTrue("$id should default to enabled", entity().isToolEnabled(id))
            assertTrue(entity("{}").isToolEnabled(id))
        }
        assertEquals(emptyMap<String, Boolean>(), entity().toolEnablementOverrides())
    }

    @Test
    fun blankOrNullStorageIsCorruptNotDefault() {
        // 存储约定是非空 JSON 对象; null/blank 一律判损坏, 不容忍空串全开
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceToolEnablement.parse(null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceToolEnablement.parse("")
        }
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceToolEnablement.parse("   ")
        }
        assertNull(WorkspaceToolEnablement.tryParse(null))
        assertNull(WorkspaceToolEnablement.tryParse(""))
        // 判定入口对 blank 存储 fail-closed
        assertFalse(entity("").isToolEnabled("bash"))
        assertFalse(entity("  ").isToolEnabled("workspace_shell"))
    }

    @Test
    fun unknownStableIdIsNeverEnabled() {
        // 可配置集合之外的 ID (即使是存在的内建工具) 一律 false, 不缺键全开
        assertFalse(entity().isToolEnabled("search_web"))
        assertFalse(entity().isToolEnabled("memory_tool"))
        assertFalse(entity().isToolEnabled("use_skill"))
        assertFalse(entity("""{"bash":false}""").isToolEnabled("eval_javascript"))
    }

    @Test
    fun explicitFalseDisablesAndTrueReenables() {
        val disabled = entity("""{"workspace_shell":false}""")
        assertFalse(disabled.isToolEnabled("workspace_shell"))
        assertTrue(disabled.isToolEnabled("workspace_read_file"))
        val enabled = entity("""{"bash":true}""")
        assertTrue(enabled.isToolEnabled("bash"))
    }

    @Test
    fun corruptConfigsFailClosed() {
        // 非 JSON
        assertNull(WorkspaceToolEnablement.tryParse("not-json"))
        assertFalse(entity("not-json").isToolEnabled("bash"))
        // 非对象
        assertNull(WorkspaceToolEnablement.tryParse("true"))
        assertNull(WorkspaceToolEnablement.tryParse("[]"))
        assertFalse(entity("[true]").isToolEnabled("bash"))
    }

    @Test
    fun foreignAndMalformedValuesDoNotInvalidateNeighbors() {
        val raw = """{"search_web":{"extra":1},"bash":"true","workspace_write_file":true,"subagent":false}"""
        val updated = WorkspaceToolEnablement.mergedJson(raw, mapOf("workspace_shell" to false))
        assertTrue(updated.contains(""""search_web":{"extra":1}"""))
        val stored = entity(updated).copy(toolApprovals = raw)
        assertFalse(stored.isToolEnabled("bash"))
        assertTrue(stored.isToolEnabled("workspace_write_file"))
        assertFalse(stored.isToolEnabled("subagent"))
        assertFalse(stored.isToolEnabled("workspace_shell"))
        assertFalse(stored.isToolEnabled("search_web"))
        assertEquals(true, stored.toolApprovalOverrides()["bash"])
        assertEquals(false, stored.toolApprovalOverrides()["subagent"])
        for (value in listOf("1", "null", "[]", "{}")) {
            assertEquals(mapOf("bash" to false), WorkspaceToolEnablement.parse("""{"bash":$value}"""))
        }
    }

    @Test
    fun retiredEditorAndCommandMergeOnlyForTheirOriginalMode() {
        val overrides = """{"str_replace_editor":true,"workspace_write_file":false,"bash":false,"workspace_shell":true,"book_update":true,"extra":[1]}"""
        fun migrate(raw: String, approvals: Boolean = false) =
            migrateWorkspaceTools(raw, minimal = true, approval = approvals)
        val enabled = migrate(overrides)
        assertEquals(
            mapOf("workspace_read_file" to true, "workspace_write_file" to false,
                "workspace_edit_file" to true, "workspace_shell" to false),
            WorkspaceToolEnablement.parse(enabled),
        )
        assertTrue(enabled.contains(""""extra":[1]"""))
        assertFalse(enabled.contains("book_update"))
        assertEquals(enabled, migrate(enabled))
        assertTrue(WorkspaceToolEnablement.parse(migrate(overrides, approvals = true)).values.all { it })
        val malformed = """{"str_replace_editor":"false","bash":true,"workspace_shell":0}"""
        assertTrue(WorkspaceToolEnablement.parse(migrate(malformed)).values.none { it })
        assertTrue(WorkspaceToolEnablement.parse(migrate(malformed, approvals = true)).values.all { it })
        val freehand = """{"bash":false,"workspace_shell":true}"""
        assertEquals(freehand, migrateWorkspaceTools(freehand, minimal = false, approval = false))
        assertEquals("{}", migrate("{}"))
        assertEquals("{broken", migrate("{broken"))
        assertEquals("{broken", migrateWorkspaceTools("{broken", minimal = true, approval = true, conflict = true))
        val disabled = migrateWorkspaceTools("{broken", minimal = true, approval = false, conflict = true)
        assertEquals(WorkspaceToolEnablement.configurableIds.associateWith { false }, WorkspaceToolEnablement.parse(disabled))
    }

    @Test
    fun mergedJsonKeepsUntouchedKeys() {
        val merged = WorkspaceToolEnablement.mergedJson(
            """{"bash":false,"subagent":true}""",
            mapOf("workspace_shell" to false),
        )
        assertEquals(
            mapOf("bash" to false, "subagent" to true, "workspace_shell" to false),
            WorkspaceToolEnablement.parse(merged),
        )
    }

    @Test
    fun mergedJsonRejectsUnknownPatchKeys() {
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceToolEnablement.mergedJson("{}", mapOf("eval_javascript" to false))
        }
    }

    @Test
    fun mergedJsonRejectsCorruptExisting() {
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceToolEnablement.mergedJson("{broken", mapOf("bash" to false))
        }
    }

    @Test
    fun resetOnlyReplacesTheRecognizedSwitches() {
        val raw = """{"workspace_read_file":false,"extra":{"theme":"blue"},"bash":"bad"}"""
        assertEquals("""{"extra":{"theme":"blue"}}""", WorkspaceToolEnablement.validatedJson(emptyMap(), raw))
        assertEquals("{}", WorkspaceToolEnablement.validatedJson(emptyMap(), "{broken"))
    }

    @Test
    fun validatedJsonEnforcesStableIds() {
        assertEquals("{}", WorkspaceToolEnablement.validatedJson(emptyMap()))
        val json = WorkspaceToolEnablement.validatedJson(
            mapOf("workspace_shell" to false, "bash" to true),
        )
        assertEquals(
            mapOf("workspace_shell" to false, "bash" to true),
            WorkspaceToolEnablement.parse(json),
        )
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceToolEnablement.validatedJson(mapOf("not_a_tool" to false))
        }
    }
}
