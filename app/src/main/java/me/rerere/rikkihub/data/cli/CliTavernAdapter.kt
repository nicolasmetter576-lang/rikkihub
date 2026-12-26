package me.rerere.rikkihub.data.cli

import me.rerere.rikkihub.data.ai.tavern.PreparedTurn
import me.rerere.rikkihub.data.ai.tavern.WorldInfoActivation
import me.rerere.tavern.core.PromptRole
import me.rerere.tavern.prompt.InjectionPosition
import me.rerere.tavern.prompt.PromptMarkers
import me.rerere.tavern.worldinfo.WorldInfoPosition
import java.security.MessageDigest

private const val AGY_FREEHAND_COMMANDS = "你可以通过 `run_command` 在工作区执行命令。每条命令在新的进程中运行，工作区里的文件会保留。超过等待时间的命令会转到后台，结束时由 Antigravity 通知你。"

internal const val AGY_FREEHAND_RUNTIME_PROMPT = """你运行在 Antigravity 的工作区中。如何着手处理任务、如何使用上下文，都由你自己掌握。你的目标是尽你所能，高效、准确地完成任务。

$AGY_FREEHAND_COMMANDS

Antigravity 管理当前对话的上下文。清除无关信息能让你更加专注，把工作做得更好。

任务完成后，直接回复，不再调用工具。请说明你完成了什么，成果放在哪里。"""

/** Dynamic per-turn context injected right before the user message in `session/prompt` (never hashed into `agentProfileHash`). */
data class CliDynamicTavernInjection(
    val blockText: String?,
    val newlyInjectedWorldInfoHashes: Map<String, String>,
    val candidateWorldInfoCount: Int = 0,
    val skippedByDedupCount: Int = 0,
    val sections: List<CliPrompts.PromptSection> = emptyList(),
)

/**
 * Splits a [PreparedTurn] into two cache-preserving layers for stateful CLI/ACP sessions:
 * 1. **Session Stable Layer** ([buildStablePrompt]): preset text entries + relative prompt library +
 *    character card fields (`description`, `personality`, `scenario`, `mesExamples`, `systemPromptOverride`,
 *    `charDepthPrompt`) + active Persona (when `tavernMode == true`) + constant WorldInfo entries
 *    (`entry.constant == true`) + RikkiHub appendix. Hashed into `agentProfileHash`; locked across turns.
 * 2. **Per-Turn Dynamic Layer** ([buildDynamicLayer]): newly triggered non-constant WorldInfo entries
 *    (deduplicated per live ACP session via `bookId:uid -> contentHash`), `authorsNote` (respecting interval),
 *    and `ABSOLUTE` / `AT_DEPTH` prompt entries. Delivered as `<context_injection>` before the user prompt,
 *    never invalidating `agentProfileHash` or Gemini prefix cache.
 */
object CliTavernAdapter {

    fun freehandPrompt(commands: Boolean): String =
        if (commands) AGY_FREEHAND_RUNTIME_PROMPT else AGY_FREEHAND_RUNTIME_PROMPT.replace(
            AGY_FREEHAND_COMMANDS, "当前会话未提供工作区命令。请按收到的资料和本轮可用工具处理。",
        )

    fun buildFreehandStablePromptDetailed(
        turn: PreparedTurn,
        runtimePrompt: String = AGY_FREEHAND_RUNTIME_PROMPT,
    ): Pair<String, List<CliPrompts.PromptSection>> {
        val runtime = CliPrompts.PromptSection("freehand_runtime", "Antigravity · Freehand", runtimePrompt)
        val sections = buildList {
            turn.base.layout.entries.forEachIndexed { index, entry ->
                if (!entry.enabled || entry.injectionPosition == InjectionPosition.ABSOLUTE) return@forEachIndexed
                if (entry.marker == true) {
                    if (entry.identifier == PromptMarkers.RIKKIHUB_CONTEXT && runtime !in this) add(runtime)
                } else {
                    val text = turn.entryText(index, entry)
                    if (text.isBlank()) return@forEachIndexed
                    val name = entry.name.orEmpty().ifBlank { entry.identifier }
                    check(entry.role == null || entry.role == PromptRole.SYSTEM) {
                        "Antigravity 无法保留「$name」的独立消息角色，请调整该条目或改用普通对话。"
                    }
                    add(CliPrompts.PromptSection("preset:${entry.identifier}", name, text))
                }
            }
            if (runtime !in this) add(runtime)
        }
        return sections.joinToString("\n") { it.content } to sections
    }

    fun buildStablePrompt(
        turn: PreparedTurn,
        rikkihubAppendix: String = "",
    ): String = buildStablePromptDetailed(turn, rikkihubAppendix).first

    /** Byte-exact same output as [buildStablePrompt], returning ordered sections captured at the real splice points. */
    fun buildStablePromptDetailed(
        turn: PreparedTurn,
        rikkihubAppendix: String = "",
        appendixSections: List<CliPrompts.PromptSection> = emptyList(),
    ): Pair<String, List<CliPrompts.PromptSection>> {
        val base = turn.base
        val constantActivations = turn.activations.filter {
            activationKey(it) in turn.constantWorldInfoKeys &&
                it.entry.position != WorldInfoPosition.OUTLET &&
                it.entry.content.isNotBlank()
        }
        val constantBefore = constantActivations
            .filter { it.entry.position == WorldInfoPosition.BEFORE }
            .sortedBy { it.entry.order }
        val constantAfter = constantActivations
            .filter { it.entry.position != WorldInfoPosition.BEFORE }
            .sortedBy { it.entry.order }

        val parts = mutableListOf<String>()
        val sections = mutableListOf<CliPrompts.PromptSection>()
        fun emit(key: String, label: String, text: String) {
            parts += text
            sections += CliPrompts.PromptSection(key = key, label = label, content = text)
        }
        fun emitAppendix() {
            val trimmed = rikkihubAppendix.trim()
            if (trimmed.isEmpty()) return
            parts += trimmed
            if (appendixSections.isNotEmpty()) {
                sections += appendixSections
            } else {
                sections += CliPrompts.PromptSection("rikkihub_appendix", "RikkiHub context", trimmed)
            }
        }

        var emittedBeforeWi = false
        var emittedAfterWi = false
        var emittedPersona = false
        var emittedAppendix = false

        base.layout.entries.forEachIndexed { index, entry ->
            if (!entry.enabled || entry.injectionPosition == InjectionPosition.ABSOLUTE) return@forEachIndexed
            if (entry.marker == true) {
                when (entry.identifier) {
                    PromptMarkers.CHAR_DESCRIPTION -> base.description.trim().takeIf { it.isNotEmpty() }?.let {
                        emit("char_description", "Character description", it)
                    }
                    PromptMarkers.CHAR_PERSONALITY -> base.personality.trim().takeIf { it.isNotEmpty() }?.let {
                        emit("char_personality", "Character personality", it)
                    }
                    PromptMarkers.SCENARIO -> base.scenario.trim().takeIf { it.isNotEmpty() }?.let {
                        emit("scenario", "Scenario", it)
                    }
                    PromptMarkers.PERSONA_DESCRIPTION -> {
                        emittedPersona = true
                        base.persona.trim().takeIf { it.isNotEmpty() }?.let {
                            emit("persona", "Persona", it)
                        }
                    }
                    PromptMarkers.DIALOGUE_EXAMPLES -> base.mesExamples.trim().takeIf { it.isNotEmpty() }?.let {
                        emit("dialogue_examples", "Dialogue examples", it)
                    }
                    PromptMarkers.WORLD_INFO_BEFORE -> {
                        emittedBeforeWi = true
                        constantBefore.joinToString("\n\n") { it.entry.content.trim() }
                            .takeIf { it.isNotEmpty() }
                            ?.let { emit("world_info_before", "Constant WorldInfo (before)", it) }
                    }
                    PromptMarkers.WORLD_INFO_AFTER -> {
                        emittedAfterWi = true
                        constantAfter.joinToString("\n\n") { it.entry.content.trim() }
                            .takeIf { it.isNotEmpty() }
                            ?.let { emit("world_info_after", "Constant WorldInfo (after)", it) }
                    }
                    PromptMarkers.RIKKIHUB_CONTEXT -> {
                        emittedAppendix = true
                        emitAppendix()
                    }
                    PromptMarkers.CHAT_HISTORY -> Unit
                    else -> Unit
                }
            } else {
                turn.entryText(index, entry).trim().takeIf { it.isNotEmpty() }?.let {
                    val label = entry.name?.trim().orEmpty().ifEmpty { entry.identifier.ifBlank { "Prompt entry" } }
                    emit("preset:${entry.identifier}", label, it)
                }
            }
        }

        if (!emittedPersona) {
            base.persona.trim().takeIf { it.isNotEmpty() }?.let { emit("persona", "Persona", it) }
        }
        base.charDepthPrompt.trim().takeIf { it.isNotEmpty() }?.let { emit("char_depth_prompt", "Character depth prompt", it) }

        val remainingConstant = buildList {
            if (!emittedBeforeWi) addAll(constantBefore)
            if (!emittedAfterWi) addAll(constantAfter)
        }
        if (remainingConstant.isNotEmpty()) {
            emit(
                "world_info_constant",
                "Constant WorldInfo",
                remainingConstant.joinToString("\n\n") { it.entry.content.trim() },
            )
        }
        if (!emittedAppendix) {
            emitAppendix()
        }
        return parts.joinToString("\n\n") to sections
    }

    fun buildDynamicLayer(
        turn: PreparedTurn,
        alreadyInjectedHashes: Map<String, String>,
        userMessageCount: Int,
    ): CliDynamicTavernInjection {
        val base = turn.base
        val sections = mutableListOf<String>()
        val sectionMeta = mutableListOf<CliPrompts.PromptSection>()
        val newlyInjected = LinkedHashMap<String, String>()

        // 1. Non-constant triggered WorldInfo entries (deduplicated per live ACP session by bookId:uid -> sha256(content))
        val triggeredEntries = turn.activations
            .filter {
                activationKey(it) !in turn.constantWorldInfoKeys &&
                    it.entry.position != WorldInfoPosition.OUTLET &&
                    it.entry.content.isNotBlank()
            }
            .sortedWith(compareBy<WorldInfoActivation> { it.entry.depth }.thenBy { it.entry.order })
        val freshWorldInfo = mutableListOf<String>()
        var skippedByDedup = 0
        for (activation in triggeredEntries) {
            val key = activationKey(activation)
            val content = activation.entry.content.trim()
            val hash = sha256(content)
            if (alreadyInjectedHashes[key] == hash) {
                skippedByDedup++
                continue
            }
            newlyInjected[key] = hash
            val header = activation.entry.comment.trim().takeIf { it.isNotEmpty() }
            freshWorldInfo += if (header != null) "[$header]\n$content" else content
        }
        if (freshWorldInfo.isNotEmpty()) {
            val block = "<world_info>\n${freshWorldInfo.joinToString("\n\n")}\n</world_info>"
            sections += block
            sectionMeta += CliPrompts.PromptSection("dynamic_world_info", "Triggered WorldInfo (${freshWorldInfo.size})", block)
        }

        // 2. Authors Note (when tavernMode == true and interval matches)
        val resolvedNote = base.authorsNote?.resolve(userMessageCount)
        if (resolvedNote != null && resolvedNote.text.isNotBlank()) {
            val evaluated = turn.substituteFrozen(resolvedNote.text).trim()
            if (evaluated.isNotEmpty()) {
                val block = "<authors_note>\n$evaluated\n</authors_note>"
                sections += block
                sectionMeta += CliPrompts.PromptSection("authors_note", "Author's Note", block)
            }
        }

        // 3. ABSOLUTE / AT_DEPTH prompt library & preset entries
        val absoluteEntries = base.layout.entries
            .withIndex()
            .filter { (_, entry) ->
                entry.enabled &&
                    entry.marker != true &&
                    entry.injectionPosition == InjectionPosition.ABSOLUTE
            }
            .sortedWith(
                compareBy<IndexedValue<me.rerere.tavern.prompt.PromptEntry>> { it.value.injectionDepth ?: 0 }
                    .thenBy { it.value.injectionOrder ?: 0 }
            )
            .mapNotNull { (index, entry) ->
                turn.absoluteEntryText(index, entry).let { if (turn.freehandMode) it else it.trim() }.takeIf { it.isNotBlank() }
            }
        if (absoluteEntries.isNotEmpty()) {
            val block = absoluteEntries.joinToString("\n\n")
            sections += block
            val label = if (turn.freehandMode) "随本轮发送" else "Depth / absolute prompts (${absoluteEntries.size})"
            sectionMeta += CliPrompts.PromptSection("absolute_entries", label, block)
        }

        val blockText = if (sections.isEmpty()) {
            null
        } else {
            "<context_injection>\n${sections.joinToString("\n\n")}\n</context_injection>"
        }
        return CliDynamicTavernInjection(
            blockText = blockText,
            newlyInjectedWorldInfoHashes = newlyInjected,
            candidateWorldInfoCount = triggeredEntries.size,
            skippedByDedupCount = skippedByDedup,
            sections = sectionMeta,
        )
    }

    internal fun activationKey(activation: WorldInfoActivation): String =
        "${activation.bookId}:${activation.entry.uid}"

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
