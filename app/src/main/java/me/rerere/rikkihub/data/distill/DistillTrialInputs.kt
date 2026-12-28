package me.rerere.rikkihub.data.distill

import android.content.Context
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.tavern.RikkihubMacros
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.ai.tavern.TurnPreparation
import me.rerere.rikkihub.data.ai.tavern.TurnRequest
import me.rerere.rikkihub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.chatEffort
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.DistillEntrySource
import me.rerere.rikkihub.data.model.defaultDistillInsertBeforeIdentifier
import me.rerere.rikkihub.data.model.newPromptTextEntry
import me.rerere.rikkihub.data.model.withEntryAdded
import me.rerere.rikkihub.data.model.withEntryEnabled
import me.rerere.rikkihub.data.model.withEntryRemoved
import me.rerere.rikkihub.data.model.withEntryUpdated
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.tavern.prompt.PromptEntryRange
import kotlin.uuid.Uuid

internal class TrialFailure(val code: String) : IllegalArgumentException(code)

@Serializable
internal data class TrialConditions(
    val model: DistillModelSelection,
    val modelName: String,
    val assistantId: String?,
    val settingsHash: String,
    val temperature: Float?,
    val topP: Float?,
    val maxTokens: Int?,
    val topK: Int?,
    val frequencyPenalty: Float?,
    val presencePenalty: Float?,
    val repetitionPenalty: Float?,
    val minP: Float?,
    val topA: Float?,
    val seed: Long?,
)

@Serializable
internal data class TrialQuestion(
    val task: DistillTrialTask,
    val messages: List<Message>,
) {
    @Serializable
    data class Part(
        val text: String = "",
        val blockId: String? = null,
        val trimStart: Boolean = false,
        val trimEnd: Boolean = false,
        val expandedFrom: String? = null,
        val literal: Boolean = true,
    )

    @Serializable
    data class Message(
        val role: MessageRole,
        val parts: List<Part>,
        val synthetic: Boolean = false,
    )

    fun input(style: DistillAssistantPreview): DistillGeneration.MessageInput {
        val rendered = style.entries.associate { it.blockId to it.renderedContent }
        val items = messages.map { message ->
            val text = message.parts.joinToString("") { part ->
                when (part.blockId) {
                    null -> part.text
                    "" -> style.combinedText
                    else -> {
                        val entry = rendered[part.blockId] ?: throw TrialFailure("trial_block_missing")
                        if (part.expandedFrom == entry) return@joinToString part.text
                        if (!part.literal && "{{" in entry) throw TrialFailure("trial_invalid_layout")
                        val start = if (part.trimStart) entry.trimStart() else entry
                        if (part.trimEnd) start.trimEnd() else start
                    }
                }
            }
            when (message.role) {
                MessageRole.SYSTEM -> UIMessage.system(text)
                MessageRole.USER -> UIMessage.user(text)
                MessageRole.ASSISTANT -> UIMessage.assistant(text)
                MessageRole.TOOL -> throw TrialFailure("trial_invalid_layout")
            }.copy(isSynthetic = message.synthetic)
        }
        val user = items.singleOrNull { it.role == MessageRole.USER && !it.isSynthetic }
            ?: throw TrialFailure("trial_invalid_layout")
        return DistillGeneration.MessageInput(items, user.id, user.toRawText())
    }

    fun preview(style: DistillAssistantPreview): DistillTrialInput {
        val request = input(style)
        return DistillTrialInput(
            questionId = task.id,
            system = request.messages.filter { it.role == MessageRole.SYSTEM }.joinToString("\n\n") { it.toRawText() },
            user = request.sourceText,
            messages = request.messages.map { DistillTrialMessage(it.role.name.lowercase(), it.toRawText()) },
        )
    }
}

internal class DistillTrialInputs(
    private val context: Context,
    runtime: TavernRuntime,
    private val templates: TemplateTransformer,
    private val engine: PebbleEngine,
) {
    private val preparation = TurnPreparation(runtime)

    fun target(
        settings: Settings,
        selection: DistillModelSelection?,
        assistant: Assistant? = null,
        configDefault: DistillModelSelection? = null,
    ): DistillResolvedTarget {
        val selected = if (assistant != null && selection?.modelId == null) {
            DistillModelSelection(
                modelId = (assistant.chatModelId ?: settings.chatModelId).toString(),
                thinkingEffort = selection?.thinkingEffort ?: settings.chatEffort(assistant) ?: assistant.reasoningLevel.effort,
                streamOverride = selection?.streamOverride ?: assistant.streamOutput,
            )
        } else selection
        val target = when (val resolution = DistillGeneration.resolveTarget(settings, selected, configDefaultSelection = configDefault)) {
            is DistillModelResolution.Ready -> resolution.target
            is DistillModelResolution.Unavailable -> throw TrialFailure(resolution.errorCode)
        }
        val headers = assistant?.customHeaders.orEmpty() + target.params.customHeaders
        val bodies = assistant?.customBodies.orEmpty() + target.params.customBody
        if ((headers + target.effectiveProvider.customHeaders).any {
                it.name.equals("X-Session-ID", true) || it.name.equals("x-opencode-session", true)
            } || bodies.any {
                it.key.substringBefore('.').lowercase() in setOf(
                    "messages", "input", "instructions", "system", "contents", "systeminstruction",
                    "system_instruction", "previous_interaction_id", "tool_config", "toolconfig",
                    "previous_response_id", "conversation", "tools", "tool_choice", "functions", "function_call",
                )
            }
        ) throw TrialFailure("trial_custom_input_conflict")
        return target.copy(params = target.params.copy(customHeaders = headers, customBody = bodies))
    }

    private fun settingsHash(target: DistillResolvedTarget) = DistillEntityCodec.sha256Hex(
        target.effectiveProvider.id.toString() + JsonInstant.encodeToString(target.params.customBody) +
            JsonInstant.encodeToString(target.params.customHeaders + target.effectiveProvider.customHeaders),
    )

    fun freeze(target: DistillResolvedTarget, assistant: Assistant?): TrialConditions = TrialConditions(
        model = target.selectionSnapshot.copy(streamOverride = target.transport != DistillTransportMode.API_NON_STREAM),
        modelName = target.model.modelId,
        assistantId = assistant?.takeIf { it.customBodies.isNotEmpty() || it.customHeaders.isNotEmpty() }?.id?.toString(),
        settingsHash = settingsHash(target),
        temperature = assistant?.temperature,
        topP = assistant?.topP,
        maxTokens = assistant?.maxTokens,
        topK = assistant?.topK,
        frequencyPenalty = assistant?.frequencyPenalty,
        presencePenalty = assistant?.presencePenalty,
        repetitionPenalty = assistant?.repetitionPenalty,
        minP = assistant?.minP,
        topA = assistant?.topA,
        seed = assistant?.seed,
    )

    fun resolve(settings: Settings, frozen: TrialConditions): DistillResolvedTarget {
        val assistant = frozen.assistantId?.let { id ->
            settings.assistants.firstOrNull { it.id.toString() == id } ?: throw TrialFailure("trial_assistant_missing")
        }
        val resolved = target(settings, frozen.model, assistant)
        if (resolved.model.modelId != frozen.modelName || resolved.selectionSnapshot.providerType != frozen.model.providerType ||
            settingsHash(resolved) != frozen.settingsHash
        ) throw TrialFailure("trial_model_changed")
        return resolved.copy(params = resolved.params.copy(
            temperature = frozen.temperature, topP = frozen.topP, maxTokens = frozen.maxTokens,
            topK = frozen.topK, frequencyPenalty = frozen.frequencyPenalty, presencePenalty = frozen.presencePenalty,
            repetitionPenalty = frozen.repetitionPenalty, minP = frozen.minP, topA = frozen.topA, seed = frozen.seed,
        ))
    }

    private fun formatTaskPrompt(task: DistillTrialTask): String = when (task.mode) {
        "free" -> task.prompt
        "rewrite" -> task.prompt + "\n\n请改写以下底稿。\n\n" + task.material
        "continue" -> task.prompt + "\n\n请接着以下前文写下去。\n\n" + task.material
        else -> throw TrialFailure("trial_invalid_mode")
    }

    suspend fun question(
        settings: Settings,
        target: DistillResolvedTarget,
        assistant: Assistant?,
        identity: String,
        task: DistillTrialTask,
        relatedStyleIds: Set<String> = emptySet(),
    ): TrialQuestion {
        if (task.id.isBlank() || task.prompt.isBlank() || (task.mode != "free" && task.material.isBlank())) {
            throw TrialFailure("trial_invalid_question")
        }
        val prompt = formatTaskPrompt(task)
        if (assistant == null) {
            val parts = buildList {
                if (identity.isNotBlank()) add(TrialQuestion.Part(identity + "\n\n"))
                add(TrialQuestion.Part(blockId = ""))
            }
            return TrialQuestion(task, listOf(
                TrialQuestion.Message(MessageRole.SYSTEM, parts, synthetic = true),
                TrialQuestion.Message(MessageRole.USER, listOf(TrialQuestion.Part(prompt))),
            ))
        }
        val layoutEntries = assistant.promptPreset.layout().entries.filter { it.marker != true }
        val enabledLayout = layoutEntries.filter { it.enabled }
        val relatedEnabledIndices = enabledLayout.indices.filter { index ->
            val source = assistant.distillEntrySources[enabledLayout[index].identifier]
            source?.styleId != null && source.styleId in relatedStyleIds
        }
        if (relatedEnabledIndices.isNotEmpty()) {
            val matchedEntries = relatedEnabledIndices.map { enabledLayout[it] }
            val distinctStyleIds = matchedEntries.mapNotNullTo(HashSet()) {
                assistant.distillEntrySources[it.identifier]?.styleId
            }
            if (distinctStyleIds.size > 1) throw TrialFailure("trial_assistant_incompatible")
            if (matchedEntries.any { assistant.distillEntrySources[it.identifier]?.literalText != true }) {
                throw TrialFailure("trial_assistant_incompatible")
            }
            val contiguous = relatedEnabledIndices.last() - relatedEnabledIndices.first() + 1 == relatedEnabledIndices.size
            val first = matchedEntries.first()
            val sameSlotShape = matchedEntries.all {
                it.role == first.role &&
                    it.injectionPosition == first.injectionPosition &&
                    it.injectionDepth == first.injectionDepth &&
                    it.injectionTrigger == first.injectionTrigger
            }
            if (!contiguous || !sameSlotShape) throw TrialFailure("trial_assistant_incompatible")
        }

        val slotId = Uuid.random().toString()
        val placeholder = "__FORGE_STYLE_SLOT_${slotId}__"
        var preset = assistant.promptPreset
        val sources = assistant.distillEntrySources.toMutableMap()
        if (relatedEnabledIndices.isNotEmpty()) {
            val first = enabledLayout[relatedEnabledIndices.first()]
            val slotEntry = newPromptTextEntry("style", placeholder, slotId).copy(
                role = first.role,
                injectionPosition = first.injectionPosition,
                injectionDepth = first.injectionDepth,
                injectionOrder = first.injectionOrder,
                injectionTrigger = first.injectionTrigger,
            )
            preset = preset.withEntryAdded(slotEntry, first.identifier)
        } else {
            val anchor = assistant.defaultDistillInsertBeforeIdentifier()
            preset = preset.withEntryAdded(newPromptTextEntry("style", placeholder, slotId), anchor)
        }
        val removeIds = layoutEntries
            .filter { assistant.distillEntrySources[it.identifier]?.styleId in relatedStyleIds }
            .map { it.identifier }
        for (id in removeIds) {
            preset = preset.withEntryRemoved(id)
            sources.remove(id)
        }
        sources[slotId] = DistillEntrySource(literalText = true)

        val temporary = assistant.copy(promptPreset = preset, distillEntrySources = sources)
        val history = listOf(UIMessage.user(prompt))
        val turn = preparation.prepare(TurnRequest(
            assistant = temporary, settings = settings, model = target.model, conversationId = null,
            metadata = JsonObject(emptyMap()), conversationLibraryEntryIds = temporary.libraryEntryIds,
            conversationLorebookIds = temporary.lorebookIds, customSystemPrompt = null, messages = history,
            dryRun = true, userName = RikkihubMacros.userName(settings), charName = RikkihubMacros.charName(temporary),
            ownMacros = RikkihubMacros.resolvers(context, settings, target.model, temporary),
        ))
        var ranges = emptyList<List<PromptEntryRange>>()
        val assembled = turn.build(history, "", setOf(slotId)) { ranges = it }
        val messages = templates.render(engine.getLiteralTemplate(temporary.messageTemplate), assembled)
        if (ranges.size != messages.size) throw TrialFailure("trial_invalid_layout")
        var slotCount = 0
        val frozen = messages.mapIndexed { index, message ->
            if (message.role == MessageRole.TOOL) throw TrialFailure("trial_invalid_layout")
            val text = message.toRawText()
            val parts = buildList {
                var offset = 0
                for (range in ranges[index]) {
                    val identifier = turn.base.layout.entries.getOrNull(range.layoutIndex)?.identifier
                    if (identifier != slotId) continue
                    if (range.start < offset || range.end > text.length) throw TrialFailure("trial_invalid_layout")
                    slotCount += 1
                    if (slotCount > 1) throw TrialFailure("trial_ambiguous_entry")
                    if (offset < range.start) add(TrialQuestion.Part(text.substring(offset, range.start)))
                    val actual = text.substring(range.start, range.end)
                    if (actual.trim() != placeholder) throw TrialFailure("trial_invalid_layout")
                    add(TrialQuestion.Part(
                        blockId = "",
                        literal = true,
                        trimStart = actual.length != placeholder.length && !placeholder.startsWith(actual),
                        trimEnd = actual.length != placeholder.length && !placeholder.endsWith(actual),
                    ))
                    offset = range.end
                }
                if (offset < text.length) add(TrialQuestion.Part(text.substring(offset)))
            }
            TrialQuestion.Message(message.role, parts, message.isSynthetic)
        }
        if (slotCount != 1) throw TrialFailure("trial_invalid_layout")
        if (frozen.count { it.role == MessageRole.USER && !it.synthetic } != 1) {
            throw TrialFailure("trial_invalid_layout")
        }
        return TrialQuestion(task, frozen)
    }

    suspend fun question(
        settings: Settings,
        target: DistillResolvedTarget,
        assistant: Assistant?,
        request: DistillTrialStart,
        task: DistillTrialTask,
        style: DistillAssistantPreview,
    ): TrialQuestion {
        val prompt = formatTaskPrompt(task)
        if (assistant == null) {
            val parts = buildList {
                if (request.identity.isNotBlank()) add(TrialQuestion.Part(request.identity + "\n\n"))
                add(TrialQuestion.Part(blockId = ""))
            }
            return TrialQuestion(task, listOf(
                TrialQuestion.Message(MessageRole.SYSTEM, parts, synthetic = true),
                TrialQuestion.Message(MessageRole.USER, listOf(TrialQuestion.Part(prompt))),
            ))
        }
        val slots = mutableMapOf<String, DistillRenderedEntry>()
        val anchor = assistant.defaultDistillInsertBeforeIdentifier()
        var preset = assistant.promptPreset
        val sources = assistant.distillEntrySources.toMutableMap()
        val present = preset.layout().entries.filter { it.marker != true }.mapTo(hashSetOf()) { it.identifier }
        for (entry in style.entries) {
            val matching = sources.filter { (id, source) ->
                id in present && source.styleId == request.styleId && source.blockId == entry.blockId
            }
            if (matching.size > 1) throw TrialFailure("trial_ambiguous_entry")
            val existing = matching.keys.singleOrNull()
            val id = existing ?: Uuid.random().toString()
            slots[id] = entry
            preset = if (existing == null) {
                preset.withEntryAdded(newPromptTextEntry(entry.entryName, entry.renderedContent, id), anchor)
            } else {
                preset.withEntryUpdated(id) { it.copy(content = entry.renderedContent) }.withEntryEnabled(id, true)
            }
            if (existing == null) sources[id] = DistillEntrySource(styleId = request.styleId, blockId = entry.blockId)
        }
        val temporary = assistant.copy(promptPreset = preset, distillEntrySources = sources)
        val history = listOf(UIMessage.user(prompt))
        val turn = preparation.prepare(TurnRequest(
            assistant = temporary, settings = settings, model = target.model, conversationId = null,
            metadata = JsonObject(emptyMap()), conversationLibraryEntryIds = temporary.libraryEntryIds,
            conversationLorebookIds = temporary.lorebookIds, customSystemPrompt = null, messages = history,
            dryRun = true, userName = RikkihubMacros.userName(settings), charName = RikkihubMacros.charName(temporary),
            ownMacros = RikkihubMacros.resolvers(context, settings, target.model, temporary),
        ))
        var ranges = emptyList<List<PromptEntryRange>>()
        val assembled = turn.build(history, "", slots.keys) { ranges = it }
        val messages = templates.render(engine.getLiteralTemplate(temporary.messageTemplate), assembled)
        val seen = mutableSetOf<String>()
        val frozen = messages.mapIndexed { index, message ->
            val text = message.toRawText()
            val parts = buildList {
                var offset = 0
                for (range in ranges[index]) {
                    val identifier = turn.base.layout.entries[range.layoutIndex].identifier
                    val entry = slots.getValue(identifier)
                    if (!seen.add(entry.blockId)) throw TrialFailure("trial_ambiguous_entry")
                    if (offset < range.start) add(TrialQuestion.Part(text.substring(offset, range.start)))
                    val actual = text.substring(range.start, range.end)
                    val raw = entry.renderedContent
                    val literal = sources.getValue(identifier).literalText
                    val expanded = !literal && (actual.trim() != raw.trim() || "{{" in raw)
                    if (literal && actual.trim() != raw.trim()) throw TrialFailure("trial_invalid_layout")
                    add(TrialQuestion.Part(
                        blockId = entry.blockId,
                        literal = literal,
                        text = if (expanded) actual else "",
                        expandedFrom = raw.takeIf { expanded },
                        trimStart = actual.length != raw.length && !raw.startsWith(actual),
                        trimEnd = actual.length != raw.length && !raw.endsWith(actual),
                    ))
                    offset = range.end
                }
                if (offset < text.length) add(TrialQuestion.Part(text.substring(offset)))
            }
            TrialQuestion.Message(message.role, parts, message.isSynthetic)
        }
        if (seen.size != slots.size) throw TrialFailure("trial_invalid_layout")
        return TrialQuestion(task, frozen)
    }
}
