package me.rerere.rikkihub.service

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.markedAsStepStart
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.ai.AutoCompressMode
import me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot
import me.rerere.rikkihub.data.ai.tools.WORKSPACE_TOOL_IDENTITY
import me.rerere.rikkihub.data.ai.tools.matchesApprovalTarget
import me.rerere.rikkihub.data.ai.tools.review
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.lastContextTokens
import me.rerere.rikkihub.data.model.withMainPromptText
import java.util.UUID

@Serializable
internal data class ContextPolicy(
    val prompt: String? = null,
    val variables: JsonObject = JsonObject(emptyMap()),
    val disabledTools: Set<String> = emptySet(),
    val excluded: Set<String> = emptySet(),
    val corrections: Map<String, String> = emptyMap(),
    val compressionHint: Int? = null,
    val invalidated: Set<String> = emptySet(),
    val temporary: Map<String, TemporaryContext> = emptyMap(),
) {
    fun applyTemporary(key: String, text: String): String {
        if (text.isBlank()) return text
        val rule = temporary[key] ?: return text
        ContextJournal.observedSource(this, key, rule, text)
        return rule.replacement.orEmpty()
    }

    fun disabledNativeTools(mode: AgyProfileMode?, replaceBody: Boolean): Set<String> {
        if (mode == AgyProfileMode.RAW_AGY) return emptySet()
        return disabledTools.mapNotNullTo(hashSetOf()) { if (it.startsWith("agy:")) it.removePrefix("agy:") else null }
    }

    fun assistant(original: Assistant): Assistant =
        prompt?.let { original.withMainPromptText(it).copy(allowConversationSystemPrompt = false) } ?: original

    fun instructions(default: String): String = applyTemporary("role/prompt", buildString {
        append(prompt ?: default)
        if (variables.isNotEmpty()) append("\n\n").append(variables)
    })

    internal fun selectedExclusions(conversation: Conversation, previous: Conversation? = null): ContextPolicy {
        if (conversation.cliSession?.agentId != CliAgent.AGY || excluded.isEmpty()) return this
        val current = excluded.toMutableSet()
        val toolKeys = excluded.filter { "/tool/" in it }.groupBy { it.substringBefore('/') }
        val old = previous?.messageNodes?.associateBy { it.id }.orEmpty()
        for (node in conversation.messageNodes) {
            val prior = old[node.id]
            val versions = prior?.messages ?: node.messages
            val next = node.currentMessage
            if (node.id !in conversation.replyAnchorIds && versions.any { it.id.toString() in excluded }) {
                for (message in versions) current.remove(message.id.toString())
                current.add(next.id.toString())
            } else if (prior != null && prior.currentMessage.id.toString() in excluded &&
                versions.none { it.id == next.id } && node.messages.any { it.id == prior.currentMessage.id }
            ) {
                // A local edit adds a version to the same tail. Keep the rule on the original as well.
                current.add(next.id.toString())
            }
            if (toolKeys.isEmpty()) continue
            for (message in versions) {
                if (message.id == next.id || message.cliToolScope != next.cliToolScope) continue
                for (key in toolKeys[message.id.toString()].orEmpty()) {
                    val original = message.toolGroups()[key] ?: continue
                    val selected = next.toolGroups().entries.singleOrNull { (_, candidate) ->
                        candidate.count() == original.count() && original.all { index ->
                            val oldPart = message.parts[index]
                            val newPart = next.parts[candidate.first + (index - original.first)]
                            oldPart.sameToolCall(newPart)
                        }
                    } ?: continue
                    current.remove(key)
                    current.add(selected.key)
                }
            }
        }
        return if (excluded == current) this else copy(excluded = current)
    }

    fun project(conversation: Conversation): Conversation {
        val agy = conversation.cliSession?.agentId == CliAgent.AGY
        val summaries = agy && conversation.messageNodes.any { it.currentMessage.isContextCheckpoint }
        if (excluded.isEmpty() && corrections.isEmpty() && invalidated.isEmpty() &&
            temporary.keys.none { it.startsWith("message/") } && conversation.messageNodes.none {
                (it.currentMessage.isContextCheckpoint && (it.currentMessage.cliHistoryStatus == "stale" ||
                    agy && it.currentMessage.agySummarySource != null)) ||
                    it.currentMessage.isCancelledUnsent
            }
        ) return conversation
        val history = conversation.messageNodes
        val effective = if (agy) selectedExclusions(conversation) else this
        fun local(index: Int): Boolean {
            val node = history.getOrNull(index) ?: return false
            return AcpParts.isLocalRecord(node.currentMessage, history.getOrNull(index + 1)?.currentMessage)
        }
        val nodes = history.mapIndexedNotNull { index, node ->
            val message = node.currentMessage
            if ((message.isContextCheckpoint && message.cliHistoryStatus == "stale" &&
                    (!agy || message.agySummarySource == null)) || message.isCancelledUnsent) {
                return@mapIndexedNotNull null
            }
            if (message.isClearContextCheckpoint) return@mapIndexedNotNull node
            val id = message.id.toString()
            val paired = when {
                !local(index) -> null
                message.role == MessageRole.USER && local(index + 1) -> index + 1
                history.getOrNull(index - 1)?.role == MessageRole.USER && local(index - 1) -> index - 1
                else -> index
            }
            if (id in effective.excluded || id in invalidated ||
                paired != null && history.getOrNull(paired)?.currentMessage?.id?.toString() in effective.excluded
            ) return@mapIndexedNotNull null
            if (paired != null) return@mapIndexedNotNull node
            val projected = message.projectTemporary(this)?.projectTools(effective) ?: return@mapIndexedNotNull null
            val note = corrections[id]?.takeIf(String::isNotBlank)
            if (projected === message && note == null) return@mapIndexedNotNull node
            val messages = node.messages.toMutableList()
            messages[node.selectIndex] = if (note == null) projected else {
                val slots = projected.sourceSlots
                projected.copy(
                    parts = projected.parts + UIMessagePart.Text("\n\n[Correction] $note"),
                    sourceSlots = List(projected.parts.size + 1) { index ->
                        when {
                            index == projected.parts.size -> null
                            slots == null -> index
                            else -> slots.getOrNull(index)
                        }
                    },
                )
            }
            node.copy(messages = messages)
        }
        return conversation.copy(messageNodes = if (summaries) conversation.validAgySummaries(nodes) else nodes)
    }

    fun filter(snapshot: ChatToolSnapshot): ChatToolSnapshot {
        if (disabledTools.isEmpty()) return snapshot
        val tools = snapshot.tools.filterNot { it.name in disabledTools }
        val kept = tools.mapTo(hashSetOf()) { it.name }
        return snapshot.copy(
            tools = tools,
            bindings = snapshot.bindings.filter { (name, tool) -> name !in disabledTools && tool.name !in disabledTools },
            toolCategories = snapshot.toolCategories - disabledTools,
            collaborationIdentities = snapshot.collaborationIdentities - disabledTools,
            wirePolicy = snapshot.wirePolicy?.copy(
                freehandCommandName = snapshot.wirePolicy.freehandCommandName?.takeIf { it in kept },
                freehandToolNames = snapshot.wirePolicy.freehandToolNames?.filterTo(linkedSetOf()) { it in kept },
            ),
            pseudoIo = snapshot.pseudoIo?.takeUnless { pair ->
                snapshot.tools.any { it.name in disabledTools && (it.name == pair.read || it.name == pair.write) }
            },
        )
    }

}

@Serializable
internal data class ContextMeter(
    val used: Int? = null,
    val window: Int? = null,
    val threshold: Int? = null,
    val basis: String = "unknown",
    val estimated: Boolean = false,
    val model: String = "",
)

@Serializable
internal data class ContextSegment(
    val kind: String,
    val label: String = "",
    val text: String,
    val source: String = "",
    val origin: String? = null,
)

@Serializable
internal data class ContextSection(
    val kind: String,
    val title: String,
    val text: String,
    val source: String = "",
    val messageId: String? = null,
    val tokens: Int? = null,
    val omitted: String? = null,
    val delivery: String? = null,
    val origin: String? = null,
    val temporaryKey: String? = null,
    val segments: List<ContextSegment> = emptyList(),
)

@Serializable
internal data class ContextPreview(
    val role: String,
    val meter: ContextMeter,
    val policy: ContextPolicy,
    val sections: List<ContextSection>,
    val tools: List<String>,
    val token: String? = null,
    val cli: Boolean = false,
    val rebuild: Boolean = false,
    val freehand: me.rerere.rikkihub.data.freehand.FreehandMemorySummary? = null,
    val scriptChanges: ScriptChanges? = null,
    val historyPreview: HistoryPreview? = null,
) {
    @Serializable
    data class ScriptChanges(val added: Int, val removed: Int, val edited: Int, val history: List<HistoryEdit>)

    @Serializable
    data class HistoryEdit(val floor: Int, val before: Int, val after: Int?)
}

@Serializable
internal data class HistoryPreview(
    val selectionStamp: String,
    val selected: List<HistoryRef>,
    val target: WorkspaceTarget,
    val mayRepeat: Boolean,
)

@Serializable
internal data class ContextPreferences(
    val enabled: Boolean = false,
    val optedOut: Boolean = false,
    val capacityMiB: Int = 512,
    val usedBytes: Long = 0,
    val failure: String? = null,
    val archive: Boolean = false,
)

@Serializable
internal data class ContextEntry(
    val sequence: Long,
    val kind: String,
    val title: String,
    val source: String,
    val bytes: Long,
    val digest: String,
    val failed: Boolean,
) {
    val partialRequest: Boolean get() = kind == "request_delta" || kind == "request_part"
}

@Serializable
internal data class ContextRecord(
    val id: String,
    val group: String,
    val role: String,
    val source: String,
    val anchor: String,
    val createdAt: Long,
    val locked: Boolean,
    val failed: Boolean,
    val finished: Boolean,
    val entries: List<ContextEntry>,
)

@Serializable
internal data class ContextPage(
    val preferences: ContextPreferences,
    val records: List<ContextRecord>,
    val more: Boolean,
)

@Serializable
internal data class ContextEdit(
    val role: String = "main",
    val policy: ContextPolicy,
    val previous: ContextPolicy,
    val alsoApplyTo: Set<String> = emptySet(),
    val selectedTemporaryKey: String? = null,
)

internal fun agyCompressionPoint(model: String): Int? {
    val normalized = model.lowercase().filter { it.isLetterOrDigit() }
    return when {
        "gemini4neon" in normalized || "gemini4carbon" in normalized -> 512_000
        "gemini4hydrogen" in normalized || "gemini4argon" in normalized ||
            "gemini31pro" in normalized || "gemini38flash" in normalized ||
            "gemini37flash" in normalized || "gemini36flash" in normalized -> 256_000
        else -> null
    }
}

internal fun contextMeter(
    conversation: Conversation,
    settings: Settings,
    assistant: Assistant,
    model: Model?,
    role: String = "main",
    agy: Boolean = conversation.cliSession != null,
): ContextMeter {
    val policy = ContextJournal.policy(conversation.id, role)
    val companion = role == "companion"
    val lastReply = conversation.messageNodes.lastOrNull { it.currentMessage.role == MessageRole.ASSISTANT }?.currentMessage
    val reported = if (companion && (agy || model == null || lastReply?.modelId != model.id)) null
        else conversation.lastContextTokens()
    if (agy) {
        val latest = ContextJournal.meter(conversation.id, role)
        val cli = conversation.cliSession
        val reply = lastReply.takeUnless { companion }
        val stale = cli?.needsHistorySeed == true || cli != null && cli.acpSessionId == null
        val name = cli?.modelId ?: cli?.configValues?.get("model") ?: latest?.model?.takeIf { it.isNotBlank() }
            ?: reply?.modelSnapshot?.modelId.orEmpty()
        val point = latest?.threshold?.takeIf { !stale && name == latest.model } ?: agyCompressionPoint(name)
        return ContextMeter(
            used = when {
                stale -> null
                latest != null && name == latest.model -> latest.used
                cli?.lastPromptModel != null && cli.lastPromptModel != name -> null
                else -> reported
            },
            window = latest?.window ?: reply?.contextLength,
            threshold = policy.compressionHint ?: point,
            basis = when {
                policy.compressionHint != null -> "manual"
                point != null -> "model"
                else -> "unknown"
            },
            model = name,
        )
    }
    val config = settings.compression.resolvedFor(conversation.compression)
    val budget = model?.let { compressionInputBudget(it, assistant.maxTokens) }
    val mode = if (role == "companion" && config.mode == AutoCompressMode.NOTIFY) AutoCompressMode.OFF else config.mode
    val threshold = budget?.takeUnless { mode == AutoCompressMode.OFF }?.let {
        ((it.toLong() * config.triggerPercent + 99) / 100).toInt()
    }
    return ContextMeter(
        used = reported,
        window = model?.contextLength?.takeIf { it > 0 },
        threshold = policy.compressionHint ?: threshold,
        basis = when {
            policy.compressionHint != null -> "manual"
            mode == AutoCompressMode.OFF -> "off"
            threshold == null -> "unknown"
            mode == AutoCompressMode.NOTIFY -> "notify"
            else -> "auto"
        },
        model = model?.modelId.orEmpty(),
    )
}

internal fun List<UIMessage>.afterContextClear(): List<UIMessage> {
    val first = indexOfLast { it.isClearContextCheckpoint } + 1
    return if (first == 0) this else subList(first, size)
}

// Call IDs may repeat across attempts. Only an edit retaining the same calls can inherit a group exclusion.
private fun UIMessagePart.sameToolCall(other: UIMessagePart): Boolean = when {
    this === other -> true
    this is UIMessagePart.Tool && other is UIMessagePart.Tool ->
        toolCallId == other.toolCallId && toolName == other.toolName && input == other.input &&
            startedAt == other.startedAt && approvalState == other.approvalState &&
            metadata?.get(WORKSPACE_TOOL_IDENTITY) == other.metadata?.get(WORKSPACE_TOOL_IDENTITY) &&
            (metadata?.get(AcpParts.META_KEY) as? JsonObject)?.get("commandOrigin") ==
            (other.metadata?.get(AcpParts.META_KEY) as? JsonObject)?.get("commandOrigin") &&
            (review?.matchesApprovalTarget(other.review) ?: (other.review == null))
    this is UIMessagePart.ServerTool && other is UIMessagePart.ServerTool ->
        toolCallId == other.toolCallId && toolName == other.toolName && input == other.input
    else -> false
}

// Part positions belong to the stored version. Do not shift approval indices or split legacy call/result pairs.
@Suppress("DEPRECATION")
internal fun UIMessage.toolGroups(): Map<String, IntRange> {
    if (role != MessageRole.ASSISTANT || parts.any {
            when (it) {
                is UIMessagePart.Tool -> !it.isExecuted || AcpParts.isLocalCommand(it)
                is UIMessagePart.ServerTool -> !it.isFinished
                is UIMessagePart.ToolCall, is UIMessagePart.ToolResult -> true
                else -> false
            }
        }
    ) return emptyMap()
    return buildMap {
        var index = 0
        while (index < parts.size) {
            val start = index
            val part = parts[index++]
            val callId = when (part) {
                is UIMessagePart.Tool -> {
                    // Gemini can sign the first call on behalf of the entire parallel batch.
                    val metadata = part.metadata
                    if (metadata?.get("thoughtSignature") != null || metadata?.get("interactions_signature") != null) {
                        while (index < parts.size) {
                            val next = parts[index] as? UIMessagePart.Tool ?: break
                            if (next.startsStep) break
                            index++
                        }
                    }
                    part.toolCallId
                }
                is UIMessagePart.ServerTool -> part.toolCallId
                else -> continue
            }
            val hash = UUID.nameUUIDFromBytes(callId.toByteArray())
            val slots = sourceSlots
            val slot = if (slots == null) start else slots.getOrNull(start) ?: continue
            put("$id/tool/$slot/$hash", start until index)
        }
    }
}

internal fun UIMessage.projectTools(policy: ContextPolicy): UIMessage? {
    if (policy.excluded.isEmpty()) return this
    val prefix = "$id/tool/"
    if (policy.excluded.none { it.startsWith(prefix) }) return this
    val removed = toolGroups().filterKeys { it in policy.excluded }.values.flatten().toSet()
    if (removed.isEmpty()) return this
    var boundary = false
    val original = sourceSlots
    val slots = mutableListOf<Int?>()
    val references = linkedSetOf<Int>()
    val kept = parts.mapIndexedNotNull { index, part ->
        if (index in removed) {
            if (part !is UIMessagePart.Tool || part.startsStep) boundary = true
            return@mapIndexedNotNull null
        }
        if (index in referenceSlots) references += slots.size
        slots += if (original == null) index else original.getOrNull(index)
        val retained = if (boundary && part is UIMessagePart.Tool && !part.startsStep) part.markedAsStepStart() else part
        boundary = false
        retained
    }
    if (policy.corrections[id.toString()].isNullOrBlank() &&
        kept.all { it is UIMessagePart.Reasoning || it is UIMessagePart.Text && it.text.isBlank() }
    ) return null
    return copy(parts = kept, sourceSlots = slots, referenceSlots = references)
}

internal fun UIMessage.toolSections(policy: ContextPolicy, parentOmitted: String? = null): List<ContextSection> =
    toolGroups().map { (key, indices) ->
        val names = indices.joinToString(" + ") { index ->
            when (val part = parts[index]) {
                is UIMessagePart.Tool -> part.toolName
                is UIMessagePart.ServerTool -> part.toolName
                else -> error("Not a tool")
            }
        }
        ContextSection(
            kind = "tool_group",
            title = "#${indices.first + 1} · $names",
            text = indices.joinToString("\n\n") { parts[it].inspectionText() },
            source = id.toString().take(8),
            messageId = key,
            omitted = if (key in policy.excluded || id.toString() in policy.excluded) "excluded" else parentOmitted,
        )
    }

internal fun UIMessage.inspectionText(): String = parts.joinToString("\n") { it.inspectionText() }

private fun UIMessagePart.inspectionText(): String =
    when (val part = this) {
        is UIMessagePart.Text -> part.text
        is UIMessagePart.Document -> part.fileName
        is UIMessagePart.Image -> "[Image]"
        is UIMessagePart.Audio -> "[Audio]"
        is UIMessagePart.Video -> "[Video]"
        is UIMessagePart.Tool -> buildString {
            appendLine(part.toolName)
            appendLine(part.input)
            for (output in part.output) {
                if (output is UIMessagePart.Text) appendLine(output.text)
                else appendLine(output.javaClass.simpleName)
            }
        }
        is UIMessagePart.ServerTool -> listOfNotNull(part.input, part.output).joinToString("\n")
        else -> ""
    }
