package me.rerere.rikkihub.service

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.provider.Model
import me.rerere.common.prompt.PromptRegistry
import me.rerere.common.prompt.PromptTemplate
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.tools.BuiltinToolCatalog
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot
import me.rerere.rikkihub.data.ai.tools.ToolExecutionConfig
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.ai.tools.isBuiltinParallel
import me.rerere.rikkihub.data.ai.tools.resolvedDescription
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertEquals
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.board.WorkDelivery
import me.rerere.rikkihub.data.board.WorkKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class WorkRunTest {
    @Test fun sharedDisablingAndReenablingUsesTheNameSeenByEachRole() {
        val cli = ConversationCliSession(CliAgent.AGY, profileMode = AgyProfileMode.WORKSPACE_AGENT)
        val raw = "coordinate"
        val wire = "rk__coordinate"
        val tool = WorkRun.communication(CollaborationConfig(), "main", child = false).single()
        val api = ChatToolSnapshot(listOf(tool), mapOf(raw to tool), collaborationIdentities = mapOf(raw to { raw }))
        val bridge = AcpLocalBridge.buildExposedTools(AcpLocalBridge.nativeToolsToBridge(listOf(tool)))
        val turnOff = ContextEdit("main", ContextPolicy(disabledTools = setOf(wire)), ContextPolicy())
        val unrelated = setOf("ext__server__coordinate", "rk__coordinate_2", "agy:coordinate")
        val disabled = turnOff.sharedToolChanges("companion", unrelated, cli)
        val filtered = ContextPolicy(disabledTools = disabled).filter(api)
        assertTrue(filtered.tools.isEmpty() && filtered.bindings.isEmpty() && filtered.collaborationIdentities.isEmpty())
        val turnOn = ContextEdit("main", turnOff.previous, turnOff.policy)
        assertEquals(unrelated, turnOn.sharedToolChanges("companion", disabled, cli))
        val toMain = ContextEdit("companion", ContextPolicy(disabledTools = setOf(raw)), ContextPolicy())
        val off = toMain.sharedToolChanges("main", unrelated, cli)
        assertEquals(unrelated + wire, off)
        assertTrue(AcpLocalBridge.withManagedTools(bridge, off).isEmpty())
        val on = toMain.copy(policy = toMain.previous, previous = toMain.policy).sharedToolChanges("main", off, cli)
        assertEquals(unrelated, on)
        assertTrue(wire in AcpLocalBridge.withManagedTools(bridge, on))
        assertFalse(ToolExecutionConfig(parallelOverrides = mapOf(raw to true)).isBuiltinParallel(raw))
    }

    @Test fun rawCustomAndApiSessionsKeepTheirOriginalToolNames() {
        val edit = ContextEdit("main", ContextPolicy(disabledTools = setOf("rk__coordinate")), ContextPolicy())
        for (cli in listOf(null, ConversationCliSession("custom"),
            ConversationCliSession(CliAgent.AGY, profileMode = AgyProfileMode.RAW_AGY),
            ConversationCliSession(CliAgent.AGY, acpSessionId = "legacy"))) {
            assertEquals(edit.policy.disabledTools, edit.sharedToolChanges("companion", emptySet(), cli))
        }
    }

    @Test fun communicationUsesTheSameEditableDescriptionInSettingsApiAndAgy() {
        val registry = PromptRegistry.data
        val key = "tool.coordinate.description"
        val custom = PromptTemplate("mine", "Mine", entries = mapOf(key to "Contact {{user}}. More details."))
        val spec = BuiltinToolCatalog.require(BuiltinToolIds.COORDINATE)
        val config = CollaborationConfig(mode = CollaborationMode.SOLO)
        for (template in registry.builtins.values + custom) {
            val texts = PromptTexts.of(template, registry, "Mika")
            val tool = WorkRun.communication(config, "main", child = false, texts = texts).single()
            val expected = spec.resolvedDescription(emptyMap(), texts).replace("{{user}}", "Mika")
            assertEquals(template.id, "[wait, reply, status] $expected", tool.description)
            val bridge = AcpLocalBridge.buildExposedTools(AcpLocalBridge.nativeToolsToBridge(listOf(tool)))
            assertEquals(tool.description, bridge.getValue("rk__coordinate").description)
            val guide = AcpLocalBridge.buildToolCheatSheet(bridge, managed = true)
            assertTrue(guide, "rk__coordinate [wait, reply, status] ${expected.substringBefore(". ")}" in guide)
        }
    }

    @Test fun editingTheDescriptionCannotChangeTheProtocolOrGrantActions() {
        val overrides = mapOf("coordinate" to ToolOverride(name = "renamed", description = "My message.", systemPrompt = "extra"))
        val config = CollaborationConfig(mode = CollaborationMode.TRINE, mainAware = false, peerMessaging = false, activeWake = false)
        assertTrue(WorkRun.communication(config, "main", child = false, overrides = overrides).isEmpty())
        val template = PromptTemplate("child", "Child", entries = mapOf(
            "tool.coordinate.description" to "Default", "tool.coordinate.to" to "Parent or sibling",
        ))
        val texts = PromptTexts.of(template, PromptRegistry.data, "Mika")
        val tool = WorkRun.communication(config, "expert:proof", child = true, mayAssign = false,
            overrides = overrides, texts = texts).single()
        assertEquals("coordinate", tool.name)
        assertEquals("[ask, message] My message.", tool.description)
        assertEquals("", tool.systemPrompt(Model(), emptyList()))
        val schema = tool.parameters() as InputSchema.Obj
        assertEquals(listOf("action"), schema.required)
        assertEquals(setOf("action", "to", "text"), schema.properties.keys)
        assertEquals("Parent or sibling", schema.properties.getValue("to").jsonObject.getValue("description").jsonPrimitive.content)
        assertEquals(listOf("ask", "message"), schema.properties.getValue("action").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test fun aPeerCanAnswerWithoutReceivingDispatchOrWakeAuthority() {
        val settings = CollaborationConfig(mode = CollaborationMode.TRINE, peerMessaging = true)
        val tool = WorkRun.communication(settings, "expert:proof", child = true).single()
        val schema = (tool.parameters() as InputSchema.Obj).properties
        val actions = schema.getValue("action").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content }
        assertTrue(actions.toString(), actions.containsAll(listOf("ask", "reply", "status")) && "question" in schema)
        assertFalse(actions.toString(), "wait" in actions || "wake" in actions)
    }

    @Test fun noUnrelatedContactsWhenRoleHasNobodyToReach() {
        val settings = CollaborationConfig(mode = CollaborationMode.TRINE, mainAware = false)
        assertTrue(WorkRun.communication(settings, "main", child = false).isEmpty())
        assertTrue(WorkRun.communication(settings, "companion", child = false, mayAssign = false).isEmpty())
    }

    @Test fun approvalUsesThePrivateDeliveryAndOnlyTheMatchingPendingDecision() {
        val receipt = UIMessagePart.Tool("same", "companion_request", "{}", listOf(UIMessagePart.Text("accepted")))
        val delivered = receipt.copy(output = receipt.output + UIMessagePart.Text("complete manuscript"))
        val question = UIMessagePart.Tool("same", "ask_user", "{}", emptyList(), approvalState = ToolApprovalState.Pending)
        val decision = question.copy(approvalState = ToolApprovalState.Answered("yes"))
        val waiting = UIMessage.assistant("").copy(parts = listOf(delivered, question))
        val chat = waiting.copy(parts = listOf(receipt, decision))
        val before = listOf(UIMessage.user("A"), waiting)
        val resumed = WorkRun.applyApproval(before, chat)
        assertEquals(listOf(delivered, decision), resumed.last().parts)
        assertEquals(listOf(receipt, decision), chat.parts)
        val changed = chat.copy(parts = listOf(receipt, decision.copy(input = """{"changed":true}""")))
        assertTrue(runCatching { WorkRun.applyApproval(before, changed) }.isFailure)
        assertTrue(runCatching { WorkRun.applyApproval(before, chat.copy(id = kotlin.uuid.Uuid.random())) }.isFailure)
    }

    @Test fun equalInputsAndQuestionRepliesGoOnlyToTheirOwnCalls() {
        fun receipt(id: String) = UIMessagePart.Tool("same", "coordinate", "{}",
            listOf(UIMessagePart.Text("same", buildJsonObject { put(WorkRun.RECEIPT, id) })))
        val unrelated = UIMessagePart.Tool("calendar", "calendar", "{}", listOf(UIMessagePart.Text("已登记依赖。")))
        val message = UIMessage.assistant("").copy(parts = listOf(receipt("a"), receipt("b"), receipt("q"), unrelated))
        val original = UIMessage.user("B")
        val events = listOf(
            WorkDelivery("a1", "a", "p", WorkKind.RESULT, null, 0, 0, true),
            WorkDelivery("b1", "b", "p", WorkKind.RESULT, null, 0, 0, true),
            WorkDelivery("q1", "b", "p", WorkKind.REPLY, null, 0, 0, true, questionId = "q"),
        )
        val data = Json.parseToJsonElement("""{"events":[{"id":"b1"},{"id":"q1"},{"id":"a1"}]}""").jsonObject
        val bodies = mutableListOf<String>()
        val result = WorkRun.pairResults(listOf(message, original), events, data) { bodies += it }
        assertEquals(3, bodies.size)
        assertTrue(WorkRun.includesDelivery(result, bodies))
        assertFalse(WorkRun.includesDelivery(result.drop(1), bodies))
        assertFalse(WorkRun.includesDelivery(listOf(message, original), bodies))
        assertFalse(WorkRun.includesDelivery(listOf(UIMessage.assistant(bodies.joinToString())), bodies))
        val tools = result.first().getTools()
        assertEquals(original, result.last())
        assertEquals(unrelated, tools.last())
        assertEquals(listOf("a1", "b1", "q1"), tools.take(3).map {
            val body = (it.output.last() as UIMessagePart.Text).text
            Json.parseToJsonElement(body).jsonObject.getValue("events").jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content
        })
    }
}
