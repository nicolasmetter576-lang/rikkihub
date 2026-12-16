package me.rerere.rikkihub.data.cli

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.workspace.WorkspaceManager

/** Display only. The fixed Linux sections and schemas come from isolated, synthetic ACP sessions. */
internal object AgyPromptTemplate {
    data class Result(
        val systemInstruction: JsonObject?,
        val tools: JsonArray?,
        val gaps: List<String> = emptyList(),
    )

    const val VERSION = "1.5.29"
    const val MANAGED_VERSION = "1.5.31"

    fun supports(version: String) = version == VERSION || version == MANAGED_VERSION


    @Serializable
    private data class Template(
        val identity: String,
        val artifacts: String,
        val conversationTranscript: String,
        val guidelines: String,
        val communicationStyle: String,
        val slashCommands: String,
        val messaging: String,
        val messagingWithAgents: String,
        val mcpIntro: String,
        val subagents: String,
        val rawAgents: String,
        val rawSkills: String,
        val cliOverrides: String,
        val userInformation: String,
        val rawTools: List<JsonObject>,
        val mcpTools: List<JsonObject>,
    )

    private val template by lazy {
        runCatching {
            AgyPromptTemplate::class.java.getResourceAsStream("/agy-context/$VERSION.json")
                ?.bufferedReader()?.use { Json.decodeFromString<Template>(it.readText()) }
        }.getOrNull()
    }

    private val mcpName = Regex("[a-zA-Z0-9_.-]+")

    // The two independent synthetic gateway probes used the same static sections and
    // declarations as the earlier client, but no inference parameters are shared.
    private val verified by lazy { verifyManagedProfile() }

    fun verifyManagedProfile(): Boolean {
        fun probe(body: String, cwd: String, names: List<String>, digest: String): Boolean {
            val sample = reconstruct(
                VERSION, "sample-$body", cwd, body, null, emptyList(), AcpLocalBridge.SERVER_NAME,
                names, board = false,
            )
            val parts = sample.systemInstruction?.get("parts") as? JsonArray ?: return false
            val text = (parts.singleOrNull() as? JsonObject)?.get("text")?.jsonPrimitive?.content ?: return false
            val tools = sample.tools ?: return false
            return sample.gaps.isEmpty() && sha256(text) == digest && sha256(canonical(tools).toString()) ==
                "cf4814fb71b6922fadb48c8450c9ea0cbf1780edec72576ad64e02447f6251e4"
        }
        return probe("alpha", "/workspace", listOf("lookup"),
            "73fc2e65bc13c6226d70e68af75137449382c3de28041f730975dc848cb594a2") &&
            probe("beta", "/workspace/example", listOf("save", "list", "note"),
                "b85cc2b10df492e62d8a204e5c7366c3968ca1f1b081336c16b7c67a2a76ff97")
    }

    private fun canonical(value: kotlinx.serialization.json.JsonElement): kotlinx.serialization.json.JsonElement =
        when (value) {
            is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonical(it.value) })
            is JsonArray -> JsonArray(value.map { canonical(it) })
            else -> value
        }

    private fun sha256(text: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray()).toHexString()

    fun reconstruct(
        version: String,
        sessionId: String,
        cwd: String,
        agentBody: String?,
        append: String?,
        builtinTools: List<String>,
        serverName: String?,
        toolNames: List<String>,
        board: Boolean,
        unsupported: Boolean = false,
        agents: List<Pair<String, String>> = emptyList(),
        processCwd: String = cwd,
    ): Result {
        if (!supports(version)) return Result(null, null, listOf("AGY_VERSION"))
        if (version == MANAGED_VERSION) {
            if (agentBody == null || board || agents.isNotEmpty() || builtinTools.isNotEmpty() ||
                serverName != AcpLocalBridge.SERVER_NAME || toolNames.isEmpty() || !append.isNullOrBlank() ||
                processCwd != cwd
            ) return Result(null, null, listOf("AGY_PROFILE"))
            if (!verified) return Result(null, null, listOf("AGY_TEMPLATE"))
        }
        val source = template ?: return Result(null, null, listOf("AGY_TEMPLATE"))
        val raw = agentBody == null
        val root = WorkspaceManager.ROOTFS_WORKSPACE_DIR
        val workspace = (cwd == root || cwd.startsWith("$root/")) && (processCwd == cwd || processCwd == root)
        if (!workspace || unsupported || sessionId.isBlank() || agentBody?.isBlank() == true || board && raw) {
            return Result(null, null, listOf("AGY_PROFILE"))
        }

        if (agents.map { it.first }.distinct().size != agents.size || agents.any { (name, description) ->
                !mcpName.matches(name) || description.isBlank() || description.any { it == '\n' || it == '\r' }
            }
        ) return Result(null, null, listOf("AGY_PROFILE"))

        val validServer = when {
            board -> serverName != null && mcpName.matches(serverName)
            serverName == null -> toolNames.isEmpty()
            else -> serverName == AcpLocalBridge.SERVER_NAME
        }
        if (!validServer || toolNames.any { !mcpName.matches(it) } || toolNames.distinct().size != toolNames.size) {
            return Result(null, null, listOf("AGY_MCP"))
        }

        val definitions = source.rawTools.associateBy { it.getValue("name").jsonPrimitive.content }
        val subagents = "invoke_subagent" in builtinTools
        val validTools = when {
            raw -> builtinTools.isEmpty() || builtinTools.toSet() == definitions.keys
            board -> builtinTools == listOf("read_file")
            else -> builtinTools.all { it in definitions && it != "manage_task" }
        }
        if (!validTools) return Result(null, null, listOf("AGY_TOOLS"))

        val dataDir = if (raw) AgyProfileStore.CONTAINER_ANTIGRAVITY_CLI_DIR else "${AgyProfileStore.GUEST_DIR}/antigravity-cli"
        val userInformation = source.userInformation
            .replace("{workspaces}", if (processCwd == cwd) "{cwd}" else "$processCwd\n- {cwd}")
            .replace("{dataDir}", dataDir)
            .replace("{sessionId}", sessionId)
            .replace("{cwd}", cwd)
        val mcp = serverName?.let {
            buildString {
                appendLine(source.mcpIntro)
                appendLine("# $it")
                if (toolNames.isNotEmpty()) {
                    appendLine("Lazy:")
                    toolNames.forEach { name -> appendLine(name) }
                }
                append("</mcp_servers>")
            }
        }
        val text = buildList {
            if (agentBody == null) {
                add(source.identity)
                add(source.artifacts)
                add(source.conversationTranscript)
                add(source.guidelines)
                add(source.communicationStyle)
                add(source.slashCommands)
                add(source.messagingWithAgents)
                mcp?.let(::add)
                add(source.subagents.replace("{agents}", source.rawAgents))
                add(source.rawSkills.replace("{dataDir}", dataDir))
                add(source.cliOverrides)
                add(userInformation)
            } else {
                // The CLI discards blank lines above the body but keeps the first line's indentation and internal CRLFs.
                val first = agentBody.indexOfFirst { !it.isWhitespace() }
                val body = agentBody.substring(agentBody.lastIndexOf('\n', first) + 1).trimEnd()
                add("<System Prompt>\n$body\n</System Prompt>")
                add(userInformation)
                mcp?.let(::add)
                add(if (subagents) source.messagingWithAgents else source.messaging)
                add(source.artifacts)
                add(source.guidelines)
                add(source.communicationStyle)
                if (subagents) {
                    val catalog = agents.sortedBy { it.first }.joinToString("") { (name, description) ->
                        "- $name: $description\n"
                    }
                    add(source.subagents.replace("{agents}", catalog))
                }
            }
            append?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }.joinToString("\n")
        val instruction = buildJsonObject {
            putJsonArray("parts") { addJsonObject { put("text", text) } }
            put("role", "user")
        }

        // With an empty board route, the process may retain list_resources and read_resource from an earlier route.
        val declarations = buildList {
            if (raw) addAll(source.rawTools) else builtinTools.forEach { add(definitions.getValue(it)) }
            if (toolNames.isNotEmpty()) addAll(source.mcpTools)
            if (!raw) add(definitions.getValue("manage_task"))
        }
        val tools = buildJsonArray { addJsonObject { put("functionDeclarations", JsonArray(declarations)) } }
        val gaps = when {
            raw -> listOf("AGY_RAW")
            board && toolNames.isEmpty() -> listOf("AGY_EMPTY_MCP")
            else -> emptyList()
        }
        return Result(instruction, tools, gaps)
    }
}
