package me.rerere.rikkihub.ui.pages.assistant.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tavern.RikkihubMacros
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.EntryPlacement
import me.rerere.rikkihub.data.model.depth
import me.rerere.rikkihub.data.model.distillLiteralFlags
import me.rerere.rikkihub.data.model.isDistillLiteralEntry
import me.rerere.rikkihub.data.model.isPlainPromptEntry
import me.rerere.rikkihub.data.model.order
import me.rerere.rikkihub.data.model.placement
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.tavern.core.FixedTavernClock
import me.rerere.tavern.core.PromptRole
import me.rerere.tavern.macro.MacroEngine
import me.rerere.tavern.macro.MacroEnv
import me.rerere.tavern.macro.MacroEnvNames
import me.rerere.tavern.prompt.PromptEntry
import me.rerere.tavern.prompt.PromptMarkers
import org.koin.compose.koinInject
import java.time.ZoneId

internal fun Assistant.previewEntryContent(
    entry: PromptEntry,
    engine: MacroEngine,
    env: MacroEnv,
): String {
    val raw = entry.content.orEmpty()
    if (entry.marker == true || isDistillLiteralEntry(entry.identifier)) return raw
    return previewMacros(raw, engine, env)
}

internal fun Assistant.promptPreviewEntries(
    entries: List<PromptEntry> = visiblePromptEntries(),
): List<PromptEntry> = promptPreviewEntries(entries, transformContent = null)

internal fun Assistant.promptPreviewEntries(
    entries: List<PromptEntry> = visiblePromptEntries(),
    engine: MacroEngine,
    env: MacroEnv,
): List<PromptEntry> = promptPreviewEntries(entries) { entry ->
    previewEntryContent(entry, engine, env)
}

private fun Assistant.promptPreviewEntries(
    entries: List<PromptEntry>,
    transformContent: ((PromptEntry) -> String)?,
): List<PromptEntry> {
    val squash = !tavernMode || promptPreset.options.squashSystemMessages
    fun resolved(entry: PromptEntry): PromptEntry {
        if (transformContent == null || entry.marker == true) return entry
        return entry.copy(content = transformContent(entry))
    }
    val (inChat, relative) = entries.filter { it.enabled }.partition {
        it.marker != true && it.placement == EntryPlacement.IN_CHAT
    }
    val injections = inChat.sortedWith(
        compareByDescending<PromptEntry> { it.depth }.thenBy { it.order }.thenByDescending { it.role ?: PromptRole.SYSTEM }
    ).map(::resolved)
    val history = relative.indexOfFirst { it.identifier == PromptMarkers.CHAT_HISTORY }
    return buildList {
        val system = mutableListOf<PromptEntry>()
        fun flush() {
            if (system.isEmpty()) return
            add(system.first().copy(content = system.joinToString("\n") { it.content.orEmpty() }))
            system.clear()
        }
        relative.forEachIndexed { index, entry ->
            if (entry.isPlainPromptEntry && (entry.role ?: PromptRole.SYSTEM) == PromptRole.SYSTEM) {
                val evaluated = resolved(entry)
                if (!evaluated.content.isNullOrEmpty()) {
                    system += evaluated
                    if (!squash) flush()
                }
            } else {
                flush()
                // 用历史槽位代表最新消息，深度 0 在其后，其他深度在其前。
                if (index == history) addAll(injections.filter { it.depth > 0 })
                add(resolved(entry))
                if (index == history) addAll(injections.filter { it.depth == 0 })
            }
        }
        flush()
        if (history < 0) addAll(injections)
    }
}

internal fun previewMacros(text: String, engine: MacroEngine, env: MacroEnv): String =
    PromptMacro.replace(text) { match ->
        // 只把已知的只读宏交给引擎，变量写入等其余表达式保留原文。
        when (val name = match.value.drop(2).dropLast(2).trim().lowercase()) {
            "date", "time", "weekday", "isodate", "isotime", "model", "user", "char" ->
                engine.evaluate("{{$name}}", env)
            "datetime" -> engine.evaluate("{{date}} {{time}}", env)
            else -> match.value
        }
    }

@Composable
internal fun PromptPreview(
    assistant: Assistant,
    entries: List<PromptEntry>,
    settings: Settings,
    model: Model?,
) {
    val engine = koinInject<TavernRuntime>().macroEngine
    val user = RikkihubMacros.userName(settings)
    val char = RikkihubMacros.charName(assistant)
    val env = remember(user, char, model) {
        MacroEnv(
            content = "",
            names = MacroEnvNames.solo(user, char),
            model = model?.modelId ?: "{{model}}",
            clock = FixedTavernClock(System.currentTimeMillis(), ZoneId.systemDefault()),
        )
    }
    val literalFlags = remember(assistant.distillEntrySources, assistant.promptPreset, assistant.tavernMode) {
        assistant.distillLiteralFlags()
    }
    val blocks = remember(
        entries,
        assistant.tavernMode,
        assistant.promptPreset.options.squashSystemMessages,
        literalFlags,
        engine,
        env,
    ) {
        assistant.promptPreviewEntries(entries, engine, env)
    }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        blocks.forEach { block ->
            if (block.marker == true) {
                Row(
                    modifier = Modifier.fillMaxWidth().drawBehind {
                        drawRoundRect(
                            colors.outlineVariant,
                            cornerRadius = CornerRadius(8.dp.toPx()),
                            style = Stroke(
                                width = 1.dp.toPx(),
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())),
                            ),
                        )
                    }.padding(horizontal = AppSpacing.sm, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(entryTitle(block), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(stringResource(R.string.prompt_layout_marker), style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant)
                }
            } else {
                val role = roleLabel(block.role)
                val header = when {
                    block.placement == EntryPlacement.IN_CHAT ->
                        "$role · " + stringResource(R.string.prompt_layout_chat_depth, block.depth)
                    !block.isPlainPromptEntry || (block.role ?: PromptRole.SYSTEM) != PromptRole.SYSTEM ->
                        "$role · ${entryTitle(block)}"
                    else -> role
                }
                PreviewMessage(header, block.content.orEmpty())
            }
        }
        if (assistant.messageTemplate.trim() != DefaultMessageTemplate) {
            PreviewMessage(stringResource(R.string.assistant_page_message_template), assistant.messageTemplate)
            TemplatePreview(assistant, settings, model)
        }
        if (assistant.presetMessages.isNotEmpty()) {
            Text(stringResource(R.string.assistant_page_preset_messages), style = MaterialTheme.typography.titleSmall)
            assistant.presetMessages.forEach { message ->
                val role = when (message.role) {
                    MessageRole.SYSTEM -> roleLabel(PromptRole.SYSTEM)
                    MessageRole.USER -> roleLabel(PromptRole.USER)
                    MessageRole.ASSISTANT -> roleLabel(PromptRole.ASSISTANT)
                    MessageRole.TOOL -> message.role.name
                }
                PreviewMessage(role, message.toText())
            }
        }
    }
}

@Composable
private fun PreviewMessage(title: String, text: String) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(AppSpacing.sm), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary)
                Text(stringResource(R.string.prompt_layout_chars, text.length), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (text.isNotEmpty()) SelectionContainer { Text(text, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}
