package me.rerere.rikkihub.data.creator

import me.rerere.rikkihub.data.creator.definition.CreatorToolNamespace
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 只有配置工具的固定名称命中，用户自建或 MCP 的相似名称不受影响。 */
class CreatorToolNamespaceTest {

    @Test
    fun `creator wire names flagged`() {
        assertTrue(CreatorToolNamespace.isCreatorWireName("creator_list_objects"))
        assertTrue(CreatorToolNamespace.isCreatorWireName("creator_propose_undo"))
    }

    @Test
    fun `similar and ordinary names not flagged`() {
        assertFalse(CreatorToolNamespace.isCreatorWireName("creator_notes"))
        assertFalse(CreatorToolNamespace.isCreatorWireName("mcp__server__creator_propose_undo"))
        assertFalse(CreatorToolNamespace.isCreatorWireName("workspace_shell"))
    }
}
