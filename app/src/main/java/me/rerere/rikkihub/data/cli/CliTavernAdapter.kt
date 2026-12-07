package me.rerere.rikkihub.data.cli

import me.rerere.rikkihub.data.ai.tavern.PreparedTurn
import me.rerere.rikkihub.data.ai.tavern.WorldInfoActivation
import me.rerere.tavern.prompt.InjectionPosition
import me.rerere.tavern.prompt.PromptMarkers
import me.rerere.tavern.worldinfo.WorldInfoPosition
import java.security.MessageDigest

/** Dynamic per-turn context injected right before the user message in `session/prompt` (never hashed into `agentProfileHash`). */
data class CliDynamicTavernInjection(
    val blockText: String?,
    val newlyInjectedWorldInfoHashes: Map<String, String>,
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

    fun buildStablePrompt(
        turn: PreparedTurn,
        rikkihubAppendix: String = "",
    ): String {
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
        var emittedBeforeWi = false
        var emittedAfterWi = false
        var emittedPersona = false
        var emittedAppendix = false

        for (entry in base.layout.entries) {
            if (!entry.enabled || entry.injectionPosition == InjectionPosition.ABSOLUTE) continue
            if (entry.marker == true) {
                when (entry.identifier) {
                    PromptMarkers.CHAR_DESCRIPTION -> base.description.trim().takeIf { it.isNotEmpty() }?.let(parts::add)
                    PromptMarkers.CHAR_PERSONALITY -> base.personality.trim().takeIf { it.isNotEmpty() }?.let(parts::add)
                    PromptMarkers.SCENARIO -> base.scenario.trim().takeIf { it.isNotEmpty() }?.let(parts::add)
                    PromptMarkers.PERSONA_DESCRIPTION -> {
                        emittedPersona = true
                        base.persona.trim().takeIf { it.isNotEmpty() }?.let(parts::add)
                    }
                    PromptMarkers.DIALOGUE_EXAMPLES -> base.mesExamples.trim().takeIf { it.isNotEmpty() }?.let(parts::add)
                    PromptMarkers.WORLD_INFO_BEFORE -> {
                        emittedBeforeWi = true
                        constantBefore.joinToString("\n\n") { it.entry.content.trim() }
                            .takeIf { it.isNotEmpty() }
                            ?.let(parts::add)
                    }
                    PromptMarkers.WORLD_INFO_AFTER -> {
                        emittedAfterWi = true
                        constantAfter.joinToString("\n\n") { it.entry.content.trim() }
                            .takeIf { it.isNotEmpty() }
                            ?.let(parts::add)
                    }
                    PromptMarkers.RIKKIHUB_CONTEXT -> {
                        emittedAppendix = true
                        rikkihubAppendix.trim().takeIf { it.isNotEmpty() }?.let(parts::add)
                    }
                    PromptMarkers.CHAT_HISTORY -> Unit
                    else -> Unit
                }
            } else {
                val raw = entry.content.orEmpty()
                val override = when (entry.identifier) {
                    PromptMarkers.MAIN -> base.systemPromptOverride?.takeIf { entry.forbidOverrides != true && it.isNotBlank() }
                    PromptMarkers.JAILBREAK -> base.jailbreakPromptOverride?.takeIf { entry.forbidOverrides != true && it.isNotBlank() }
                    else -> null
                }
                val source = if (override != null) {
                    override.replace("{{original}}", raw)
                } else {
                    raw
                }
                if (source.isNotBlank()) {
                    turn.substituteFrozen(source).trim().takeIf { it.isNotEmpty() }?.let(parts::add)
                }
            }
        }

        if (!emittedPersona) {
            base.persona.trim().takeIf { it.isNotEmpty() }?.let(parts::add)
        }
        base.charDepthPrompt.trim().takeIf { it.isNotEmpty() }?.let(parts::add)

        val remainingConstant = buildList {
            if (!emittedBeforeWi) addAll(constantBefore)
            if (!emittedAfterWi) addAll(constantAfter)
        }
        if (remainingConstant.isNotEmpty()) {
            parts += remainingConstant.joinToString("\n\n") { it.entry.content.trim() }
        }
        if (!emittedAppendix) {
            rikkihubAppendix.trim().takeIf { it.isNotEmpty() }?.let(parts::add)
        }
        return parts.joinToString("\n\n")
    }

    fun buildDynamicLayer(
        turn: PreparedTurn,
        alreadyInjectedHashes: Map<String, String>,
        userMessageCount: Int,
    ): CliDynamicTavernInjection {
        val base = turn.base
        val sections = mutableListOf<String>()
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
        for (activation in triggeredEntries) {
            val key = activationKey(activation)
            val content = activation.entry.content.trim()
            val hash = sha256(content)
            if (alreadyInjectedHashes[key] == hash) continue
            newlyInjected[key] = hash
            val header = activation.entry.comment.trim().takeIf { it.isNotEmpty() }
            freshWorldInfo += if (header != null) "[$header]\n$content" else content
        }
        if (freshWorldInfo.isNotEmpty()) {
            sections += "<world_info>\n${freshWorldInfo.joinToString("\n\n")}\n</world_info>"
        }

        // 2. Authors Note (when tavernMode == true and interval matches)
        val resolvedNote = base.authorsNote?.resolve(userMessageCount)
        if (resolvedNote != null && resolvedNote.text.isNotBlank()) {
            val evaluated = turn.substituteFrozen(resolvedNote.text).trim()
            if (evaluated.isNotEmpty()) {
                sections += "<authors_note>\n$evaluated\n</authors_note>"
            }
        }

        // 3. ABSOLUTE / AT_DEPTH prompt library & preset entries
        val absoluteEntries = base.layout.entries
            .filter {
                it.enabled &&
                    it.marker != true &&
                    it.injectionPosition == InjectionPosition.ABSOLUTE &&
                    !it.content.isNullOrBlank()
            }
            .sortedWith(compareBy<me.rerere.tavern.prompt.PromptEntry> { it.injectionDepth ?: 0 }.thenBy { it.injectionOrder ?: 0 })
            .mapNotNull { entry ->
                turn.substituteFrozen(entry.content.orEmpty()).trim().takeIf { it.isNotEmpty() }
            }
        if (absoluteEntries.isNotEmpty()) {
            sections += absoluteEntries.joinToString("\n\n")
        }

        val blockText = if (sections.isEmpty()) {
            null
        } else {
            "<context_injection>\n${sections.joinToString("\n\n")}\n</context_injection>"
        }
        return CliDynamicTavernInjection(
            blockText = blockText,
            newlyInjectedWorldInfoHashes = newlyInjected,
        )
    }

    internal fun activationKey(activation: WorldInfoActivation): String =
        "${activation.bookId}:${activation.entry.uid}"

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
