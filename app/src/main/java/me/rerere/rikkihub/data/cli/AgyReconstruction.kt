package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Snapshot only the inputs needed by the journal. Never retain a channel, bridge, URL or headers. */
internal class AgyReconstruction(channel: AcpSession.Channel) {
    val version = channel.agent.version
    val sessionId = channel.sessionId
    private val cwd = channel.cwd
    private val append = channel.systemAppend
    private val serverName = channel.mcpName
    private val reopened = channel.reopened
    private val profile = channel.recordedProfile
    val board = profile?.board == true
    private val modelChoice = channel.runtime.value.let { runtime ->
        val model = runtime.configOptions.firstOrNull { it.category == "model" }?.currentValue
        val level = runtime.configOptions.firstOrNull { it.id == "thought_level" }?.currentValue
        when {
            model == null -> runtime.currentModelId
            level.isNullOrBlank() || model.endsWith("-$level") -> model
            else -> "$model-$level"
        }
    }

    class Profile(
        val agentBody: String?,
        val builtinTools: List<String>,
        val toolNames: List<String>,
        val agents: List<Pair<String, String>> = emptyList(),
        val board: Boolean = false,
        val unsupported: Boolean = false,
    ) {
        companion object {
            fun main(prepared: PreparedAgyProfile?, tools: List<String>): Profile {
                val raw = prepared?.effectiveMode == AgyProfileMode.RAW_AGY
                val preview = prepared?.preview
                return Profile(
                    agentBody = prepared?.agentBody,
                    builtinTools = if (raw) emptyList() else preview?.allowedBuiltinTools.orEmpty(),
                    toolNames = tools,
                    agents = prepared?.subagentDescriptions.orEmpty(),
                    unsupported = preview == null || prepared.effectiveMode == AgyProfileMode.FREEHAND || !raw && (prepared.agentBody == null ||
                        prepared.usesWorkspaceAgentOwnBody || preview.nativeSkills.isNotEmpty()),
                )
            }
        }
    }

    class Prompt {
        val steps = mutableListOf<JsonObject>()
        private var prompt: JsonObject? = null
        private val updates = mutableListOf<JsonObject>()
        private val blocks get() = prompt?.get("prompt") as? JsonArray

        fun accept(kind: String, value: JsonObject) {
            when (kind) {
                "acp" -> prompt = value
                "history" -> steps += value
                "tool" -> updates += value
            }
        }

        var archiveGap: String? = null
        var forkPrefix = false
            private set
        var archive: AgyArchive.Result? = null
            private set

        fun attach(result: AgyArchive.Result, fork: Boolean) {
            archiveGap = result.gap
            forkPrefix = fork && result.previous != null
            archive = result
            enrich(JsonObject(result.steps.mapKeys { it.key.toString() }))
        }

        fun enrich(items: JsonObject) {
            for ((i, step) in steps.withIndex()) {
                val saved = items[step.index.toString()] as? JsonObject ?: continue
                steps[i] = JsonObject(step + ("_evidence" to saved))
            }
        }

        fun matches(sessionId: String, after: Int, count: Int): Boolean =
            prompt?.str("sessionId") == sessionId && blocks != null && steps.size == count &&
                steps.withIndex().all { (i, step) -> step.index == after + 1 + i }

        fun annotated(): List<JsonObject> = steps.map { step ->
            if (step.str("type") != "USER_INPUT") step else buildJsonObject {
                step.forEach { (key, value) -> put(key, value) }
                put("_blocks", blocks!!)
                put("_toolUpdates", JsonArray(updates))
            }
        }

        fun reconstruct(sessionId: String, history: List<JsonObject>, after: Int, version: String) =
            AgyContents.reconstruct(sessionId, history + steps, after, blocks!!, updates, version)
    }

    private val template by lazy {
        if (profile == null) AgyPromptTemplate.Result(null, null, listOf("AGY_PROFILE"))
        else AgyPromptTemplate.reconstruct(
            version, sessionId, cwd, profile.agentBody, append, profile.builtinTools,
            serverName, profile.toolNames, profile.board, profile.unsupported, profile.agents,
        )
    }

    fun snapshot(
        step: AgyContents.Step?, current: Prompt?, gap: String? = null, metadataOnly: Boolean = false,
    ): JsonObject {
        val event = current?.steps?.firstOrNull { it.index == step?.stepIndex }
        val saved = event?.obj("_evidence")
        val generation = current?.archive?.takeIf { step != null && it.generationIndex == step.stepIndex }?.generation
        val model = if (step == null) null else event?.str("model") ?: saved?.str("model")
            ?: current?.steps?.firstOrNull { it.str("type") == "PLANNER_RESPONSE" && (it.index ?: -1) > step.stepIndex }
                ?.str("model") ?: modelChoice
        val predicted = model?.takeIf { version == AgyPromptTemplate.VERSION }?.let { generationConfig(it, step?.type == "CHECKPOINT") }
        val limit = generation?.get("maxOutputTokens")
        val config = if (limit == null) predicted else JsonObject(predicted.orEmpty() + ("maxOutputTokens" to limit))
        val modelSession = generation?.str("sessionId") ?: saved?.str("modelSessionId")
        val recordedInputs = generation?.get("contents") as? JsonArray
        val archivedInputs = recordedInputs?.takeIf { it == step?.contents }
        val archivedSystem = generation?.get("systemInstruction")
        val archivedTools = generation?.get("tools")
        val evidence = buildSet {
            if (metadataOnly) return@buildSet
            if (archivedSystem != null) add("GEN_SYSTEM")
            if (archivedTools != null) add("GEN_TOOLS")
            if (archivedInputs != null) add("GEN_CONTENTS")
            if (generation?.str("sessionId") != null) add("GEN_SESSION")
            if (limit != null) add("GEN_LIMIT")
            if (saved?.str("modelSessionId") != null) add("STEP_SESSION")
            if (current?.forkPrefix == true) add("FORK_PREFIX")
            addAll(step?.evidence.orEmpty())
        }
        val gaps = buildSet {
            if (archivedSystem == null || archivedTools == null) addAll(template.gaps)
            if (reopened && append == null && archivedSystem == null) add("UNVERIFIED_SESSION")
            if (step != null && predicted == null) add("GENERATION_CONFIG")
            addAll(step?.gaps.orEmpty())
            if (gap != null) add(gap)
            current?.archiveGap?.let(::add)
            if (recordedInputs != null && archivedInputs == null) add("ARCHIVE_CONFLICT")
        }
        if ("ARCHIVE_CONFLICT" in gaps) {
            me.rerere.rikkihub.service.ContextMaintenance.observed(version, mismatch = true)
        }
        // Stable prefixes let the journal share chunks between adjacent steps.
        return buildJsonObject {
            put("basis", "offline")
            put("systemInstruction", if (metadataOnly) JsonNull else archivedSystem ?: template.systemInstruction ?: JsonNull)
            put("tools", if (metadataOnly) JsonNull else archivedTools ?: template.tools ?: JsonNull)
            put("contents", if (metadataOnly) JsonArray(emptyList()) else archivedInputs ?: step?.contents ?: JsonArray(emptyList()))
            put("generationConfig", config ?: JsonNull)
            put("version", version)
            if (template.systemInstruction != null || template.tools != null) put("templateVersion", version)
            put("stepIndex", JsonPrimitive(step?.stepIndex))
            put("type", step?.type ?: "UNKNOWN")
            put("model", JsonPrimitive(model))
            if (modelSession != null) put("sessionId", modelSession)
            if (archivedInputs != null && !metadataOnly) generation["contentSteps"]?.let { put("contentSteps", it) }
            generation?.get("compressionThreshold")?.let { put("compressionThreshold", it) }
            event?.get("attempt")?.let { put("attempt", it) }
            if (evidence.isNotEmpty()) put("evidence", JsonArray(evidence.map(::JsonPrimitive)))
            if (!metadataOnly && step != null && step.inferredSignatures.isNotEmpty()) {
                put("inferredSignatures", step.inferredSignatures)
            }
            put("gaps", JsonArray(gaps.map(::JsonPrimitive)))
        }
    }

    private companion object {
        val JsonObject.index get() = ((this["step_index"] ?: this["stepIndex"]) as? JsonPrimitive)?.intOrNull
        val levelModel = Regex("""gemini-(4-(neon|carbon|hydrogen|argon)|3\.[678]-flash)-(low|medium|high)""")

        fun generationConfig(model: String, checkpoint: Boolean): JsonObject? {
            val budget = when (model) {
                "gemini-3.1-pro-low" -> 1024
                "gemini-3.1-pro-preview-customtools", "gemini-3.1-pro-high" -> -1
                "gemini-4-neon-xhigh", "gemini-4-hydrogen-xhigh" -> null
                else -> if (levelModel.matches(model)) null else return null
            }
            val limit = when {
                checkpoint && (model.startsWith("gemini-4-neon-") || model.startsWith("gemini-4-carbon-")) -> 32768
                checkpoint -> 16384
                budget != null -> 65535
                else -> 65536
            }
            return buildJsonObject {
                put("maxOutputTokens", limit)
                putJsonObject("thinkingConfig") {
                    put("includeThoughts", true)
                    if (budget != null) put("thinkingBudget", budget)
                    else put("thinkingLevel", model.substringAfterLast('-').uppercase())
                }
            }
        }
    }
}
