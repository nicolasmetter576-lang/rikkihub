package me.rerere.rikkihub.data.ai.tools

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkihub.data.ai.mcp.McpServerConfig
import me.rerere.rikkihub.data.ai.mcp.McpTool
import me.rerere.rikkihub.data.ai.mcp.byWireName
import me.rerere.rikkihub.data.ai.mcp.offeredMcpTools
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.SubagentEdit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class SpecialistExternalAccessInstrumentedTest {
    @Test fun previewSeparatesMcpDeclarationsApprovalsAndPerRecipientChoices() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val runtime = GlobalContext.get().get<ChatToolFactory>().specialists
        val model = Model(modelId = "fixture", abilities = listOf(ModelAbility.TOOL))
        val role = WorkspaceSubagentPreset(
            key = "researcher", name = "Researcher", modelSelection = SubagentPresetModelSelection.PARENT,
            capabilities = setOf(SpecialistCapability.MEMORY_READ, SpecialistCapability.WEB_AND_EXTERNAL),
        )
        val lookup = McpTool(name = "lookup", readOnlyHint = true)
        val first = McpServerConfig.StreamableHTTPServer(commonOptions = McpCommonOptions(
            name = "documents", tools = listOf(lookup, McpTool(name = "remove", readOnlyHint = false),
                McpTool(name = "unspecified"), McpTool(name = "ask", readOnlyHint = true, needsApproval = true),
                McpTool(name = "hidden", enable = false)),
        ))
        val second = first.copy(id = Uuid.random(), commonOptions = first.commonOptions.copy(tools = listOf(lookup)))
        val disabled = second.copy(id = Uuid.random(), commonOptions = second.commonOptions.copy(enable = false))
        val unbound = second.copy(id = Uuid.random())
        val owner = Assistant(enableMemory = true, enableWebSearch = true, mcpServers = setOf(first.id, second.id, disabled.id))
        val chat = Conversation(assistantId = owner.id, messageNodes = emptyList())
        fun route(person: Assistant) = CompanionRoute(chat, person, null, listOf(role),
            Settings(assistants = listOf(person), mcpServers = listOf(first, disabled, unbound, second)))
        val source = route(owner)
        val policies = source.settings.offeredMcpTools(owner).byWireName()
        val receiver = "expert:${role.id}"
        val preview = runtime.inspectExpert(source, receiver, model, emptyList(), null)
        assertEquals(5, policies.size)
        assertEquals(policies.keys, preview.tools.filter { it.startsWith("mcp__") }.toSet())
        for ((wire, policy) in policies) {
            val text = preview.sections.single { it.kind == "tools" && it.title == wire }.text
            assertTrue(text.contains(policy.serverId.toString().take(8)))
            val declaration = when (policy.tool.readOnlyHint) {
                true -> R.string.external_declared_read_only
                false -> R.string.external_may_modify
                null -> R.string.external_undeclared
            }
            assertTrue(text.contains(context.getString(declaration)))
            assertTrue(text.contains(context.getString(if (policy.needsApproval) R.string.external_asks else R.string.external_without_prompt)))
        }
        val state = runtime.subagentState(source, true).first
        assertFalse(state.sources.single { it.id == "mcp:${disabled.id}" }.available)
        assertTrue(state.sources.none { it.id == "mcp:${unbound.id}" })
        val updated = runtime.subagentState(source, true, SubagentEdit(state.revision, "source", false,
            source = "mcp:${first.id}", recipient = role.id)).second
        val changed = route(owner.copy(subagents = updated))
        val filtered = runtime.inspectExpert(changed, receiver, model, emptyList(), null)
        assertEquals(policies.filterValues { it.serverId == second.id }.keys,
            filtered.tools.filter { it.startsWith("mcp__") }.toSet())
        assertTrue(BuiltinToolIds.SEARCH_WEB in filtered.tools && BuiltinToolIds.SCRAPE_WEB in filtered.tools)
        assertTrue(MemoryToolNames.READ in filtered.tools)
        assertTrue(filtered.tools.none { it in MemoryToolNames.WRITES })
        assertTrue(runtime.inspectExpert(changed, receiver, model.copy(abilities = emptyList()), emptyList(), null).tools.isEmpty())
    }
}
