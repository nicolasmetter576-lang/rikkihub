package me.rerere.rikkihub.data.ai.tools

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.mcp.LiveMcpToolPolicy
import me.rerere.rikkihub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkihub.data.ai.mcp.McpServerConfig
import me.rerere.rikkihub.data.ai.mcp.McpTool
import me.rerere.rikkihub.data.ai.mcp.byWireName
import me.rerere.rikkihub.data.ai.mcp.offeredMcpTools
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.GenericSubagentDefaults
import me.rerere.rikkihub.data.model.SubagentPolicy
import me.rerere.rikkihub.data.model.workerSources
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class SpecialistExternalAccessTest {
    private val lookup = McpTool(name = "lookup", readOnlyHint = true)
    private val ask = McpTool(name = "save", needsApproval = true, readOnlyHint = false)
    private val host = McpServerConfig.StreamableHTTPServer(commonOptions = McpCommonOptions(
        name = "research", tools = listOf(lookup, ask, McpTool(name = "inspect"), McpTool(name = "hidden", enable = false)),
    ))

    @Test fun sameNamesKeepDistinctServersAndApprovalIsIndependentOfReadOnlyHints() {
        val twin = host.copy(id = Uuid.random(), commonOptions = host.commonOptions.copy(tools = listOf(lookup)))
        val disabled = twin.copy(id = Uuid.random(), commonOptions = twin.commonOptions.copy(enable = false))
        val unbound = twin.copy(id = Uuid.random())
        val person = Assistant(mcpServers = setOf(host.id, twin.id, disabled.id))
        val settings = Settings(assistants = listOf(person), mcpServers = listOf(twin, disabled, unbound, host))
        val issued = settings.offeredMcpTools(person.copy(mcpServers = person.mcpServers + unbound.id)).byWireName()
        assertEquals(4, issued.size)
        assertEquals(setOf(twin.id, host.id), issued.values.filter { it.tool.name == lookup.name }.map { it.serverId }.toSet())
        assertEquals(issued, settings.copy(mcpServers = settings.mcpServers.reversed()).offeredMcpTools(person).byWireName())
        assertTrue(issued.getValue("mcp__research__save").needsApproval)
        assertEquals(false, issued.getValue("mcp__research__save").tool.readOnlyHint)
        assertEquals(null, issued.getValue("mcp__research__inspect").tool.readOnlyHint)
        assertFalse(issued.getValue("mcp__research__inspect").needsApproval)
        val single = settings.copy(assistants = listOf(person.copy(mcpServers = setOf(twin.id))))
        assertEquals(twin.id, single.offeredMcpTools(person).byWireName().getValue("mcp__research__lookup").serverId)
    }

    @Test fun originalRoleChoicesAndPerServerExceptionsSurviveChangingWorkspaces() {
        val other = Uuid.random()
        val actor = Assistant(mcpServers = setOf(host.id, other))
        val original = JsonInstant.decodeFromString<SubagentPolicy>("""{"genericDefaults":{"externalRead":false,"webRead":false}}""")
        val defaults = checkNotNull(original.genericDefaults)
        assertEquals(setOf("search_web"), actor.workerSources(GENERIC_EXPERT_ID, defaults.capabilities, defaults))
        val first = "mcp:${host.id}"
        val second = "mcp:$other"
        val grants = mapOf(
            first to mapOf("writer" to false, GENERIC_EXPERT_ID to true),
            "memory_write" to mapOf("writer" to false),
            "memory_read" to mapOf("editor" to true),
        )
        val policy = original.copy(externalGrants = grants)
        val saved = JsonInstant.decodeFromString<SubagentPolicy>(JsonInstant.encodeToString(policy))
        val next = actor.copy(subagents = saved).withWorkspace(Uuid.random()).withWorkspace(null)
        assertEquals(setOf("search_web", first), next.workerSources(GENERIC_EXPERT_ID, defaults.capabilities, defaults))
        assertEquals(setOf("search_web", "scrape_web", "memory_read", second),
            next.workerSources("writer", WorkspaceSubagentPresets.newRoleSources))
        assertEquals(setOf("memory_read"), next.workerSources("editor", emptySet()))
        assertTrue(next.workerSources("old_off", emptySet()).isEmpty())
        val off = GenericSubagentDefaults(webSearch = false, webRead = false, externalRead = false)
        assertEquals(setOf(first), next.workerSources(GENERIC_EXPERT_ID, off.capabilities, off))
        assertTrue(next.copy(mcpServers = emptySet()).workerSources(GENERIC_EXPERT_ID, off.capabilities, off).isEmpty())
    }

    @Test fun approvalIsSingleUseAndCannotSurviveRevocationOrCancellation() = runBlocking {
        val approvals = SpecialistApprovals()
        val policy = LiveMcpToolPolicy(host.id, "research", ask, ask.needsApproval, "issued")
        val args = buildJsonObject { put("entry", "one") }
        var calls = 0
        var current = true
        val raw = Tool("mcp__research__save", "save", needsApproval = { true },
            execute = { calls++; listOf(UIMessagePart.Text("saved")) })
        val gated = approvals.mcpTool(raw, policy, "chat", "reporter", "may modify") { check(current) }
            .authorized { check(current) }
        val refused = async(start = CoroutineStart.UNDISPATCHED) { gated.execute(args) }
        val first = approvals.pending.value.single()
        assertEquals("mcp:${host.id}", first.operation)
        assertEquals(args.toString(), first.after)
        assertTrue(first.path.contains("research") && first.path.contains("save"))
        assertFalse(approvals.resolve("another chat", first.id, true))
        assertTrue(approvals.resolve("chat", first.id, false))
        refused.await()
        assertFalse(approvals.resolve("chat", first.id, true))
        assertEquals(0, calls)
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { gated.execute(args) }
        cancelled.cancelAndJoin()
        assertTrue(approvals.pending.value.isEmpty())
        val stale = async(start = CoroutineStart.UNDISPATCHED) { runCatching { gated.execute(args) } }
        current = false
        assertTrue(approvals.resolve("chat", approvals.pending.value.single().id, true))
        assertTrue(stale.await().isFailure)
        assertEquals(0, calls)
        current = true
        val allowed = async(start = CoroutineStart.UNDISPATCHED) { gated.execute(args) }
        assertTrue(approvals.resolve("chat", approvals.pending.value.single().id, true))
        allowed.await()
        assertEquals(1, calls)
        assertTrue(approvals.pending.value.isEmpty())
    }
}
