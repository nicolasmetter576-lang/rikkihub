package me.rerere.ai.provider

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.providers.devin.DevinTool
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FreehandWirePolicyTest {
    private val policy = WorkspaceToolWirePolicy(freehandCommandName = "rikki_bash")
    private val tool = """{"type":"function","name":"rikki_bash"}"""
    private fun body(tools: String, fields: String = "") =
        Json.parseToJsonElement("""{"tools":[$tools],"temperature":0.5$fields}""").jsonObject

    private fun rejects(field: String, check: () -> Unit) {
        val error = assertThrows(WorkspaceToolPolicyConflictException::class.java, check)
        assertTrue(error.message, error.message!!.contains(field))
    }

    @Test fun chatCompletionsBlocksLegacyAndForcedCalls() {
        val chat = """{"type":"function","function":{"name":"rikki_bash"}}"""
        policy.enforceChatCompletionsBody(body(chat, ""","tool_choice":"auto""""))
        rejects("functions") { policy.enforceChatCompletionsBody(body(chat, ""","functions":[{"name":"unexpected"}]""")) }
        for (mode in listOf("required", "none")) {
            rejects("tool_choice") { policy.enforceChatCompletionsBody(body(chat, ""","tool_choice":"$mode"""")) }
        }
    }

    @Test fun responsesRejectsServerAndDuplicateFunctions() {
        policy.enforceResponsesApiBody(body(tool))
        for (entry in listOf(tool, """{"type":"web_search"}""", """{"type":"mcp"}""")) {
            rejects("tools") { policy.enforceResponsesApiBody(body("$tool,$entry")) }
        }
        rejects("tools") { policy.enforceResponsesApiBody(body("")) }
    }

    @Test fun claudeBlocksServerSubstitutionAndForcing() {
        val clause = """{"name":"rikki_bash"}"""
        policy.enforceClaudeMessagesBody(body(clause, ""","tool_choice":{"type":"auto"}"""))
        rejects("tools") { policy.enforceClaudeMessagesBody(body("""{"name":"rikki_bash","type":"web_search_20250305"}""")) }
        rejects("tool_choice") { policy.enforceClaudeMessagesBody(body(clause, ""","tool_choice":{"type":"tool","name":"rikki_bash"}""")) }
    }

    @Test fun googleRejectsGroundingNestedInSameEntryAndForcedMode() {
        val group = """{"functionDeclarations":[{"name":"rikki_bash"}]}"""
        policy.enforceGoogleGenerateContentBody(body(group))
        rejects("tools") { policy.enforceGoogleGenerateContentBody(body(group.dropLast(1) + ""","googleSearch":{}}""")) }
        rejects("functionCallingConfig.mode") {
            policy.enforceGoogleGenerateContentBody(body(group, ""","toolConfig":{"functionCallingConfig":{"mode":"ANY"}}"""))
        }
    }

    @Test fun interactionsChecksNestedSelector() {
        policy.enforceGoogleInteractionsBody(body(tool))
        rejects("generation_config.tool_choice") {
            policy.enforceGoogleInteractionsBody(body(tool, ""","generation_config":{"tool_choice":{"type":"function","name":"rikki_bash"}}"""))
        }
    }

    @Test fun devinRequiresActualAlias() {
        policy.enforceDevinChatTools(listOf(DevinTool(name = "rikki_bash")))
        rejects("tools") { policy.enforceDevinChatTools(listOf(DevinTool(name = "bash"))) }
        rejects("tools") { policy.enforceDevinChatTools(emptyList()) }
    }

    @Test fun collaborationUsesTheIssuedNamesAcrossAdaptingProviders() {
        val mixed = policy.copy(freehandToolNames = setOf("rikki_bash", "coordinate"))
        val contact = """{"type":"function","name":"coordinate","parameters":{"type":"object"}}"""
        val chat = """{"type":"function","function":{"name":"rikki_bash"}},{"type":"function","function":{"name":"coordinate"}}"""
        mixed.enforceChatCompletionsBody(body(chat, ""","mcp_servers":[],"toolConfig":{"functionCallingConfig":{"mode":"NONE"}}"""))
        mixed.enforceResponsesApiBody(body("$contact,$tool"))
        mixed.enforceGoogleInteractionsBody(body("$tool,$contact"))
        mixed.enforceClaudeMessagesBody(body("""{"name":"coordinate"},{"name":"rikki_bash"}"""))
        val nested = """{"functionDeclarations":[{"name":"coordinate"},{"name":"rikki_bash"}]}"""
        mixed.enforceGoogleGenerateContentBody(body(nested,
            ""","toolConfig":{"functionCallingConfig":{"allowedFunctionNames":["coordinate"]}}"""))
        mixed.enforceDevinChatTools(listOf(DevinTool(name = "rikki_bash"), DevinTool(name = "coordinate")))
        rejects("tools") { mixed.enforceResponsesApiBody(body("$tool,$tool")) }
        rejects("tools") { mixed.enforceResponsesApiBody(body("$contact,$tool,$contact")) }
        rejects("tools") { mixed.enforceGoogleGenerateContentBody(body(nested.replace("coordinate", "wrong"))) }
    }

    @Test fun disabledCommandsAllowPlainTextAndCommunicationOnly() {
        val none = WorkspaceToolWirePolicy(freehandToolNames = emptySet())
        for (raw in listOf("""{"tool_choice":"none","vendor":{"x":1}}""", """{"tools":null}""", """{"functions":[]}""")) {
            none.enforceChatCompletionsBody(Json.parseToJsonElement(raw).jsonObject)
        }
        val communication = none.copy(freehandToolNames = setOf("coordinate"))
        communication.enforceResponsesApiBody(body("""{"type":"function","name":"coordinate"}"""))
        rejects("tools") { communication.enforceResponsesApiBody(body(tool)) }
    }

    @Test fun noChangeForOtherModes() {
        WorkspaceToolWirePolicy().enforceResponsesApiBody(body("""{"type":"web_search"}""", ""","tool_choice":"required""""))
    }
}
