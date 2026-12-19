package me.rerere.rikkihub.data.assistive

import me.rerere.rikkihub.data.datastore.acceptsSavedSelection
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.model.Assistant
import kotlin.uuid.Uuid

internal fun Settings.assistiveAssistant(id: String?): Assistant? =
    (if (id == null) getCurrentAssistant() else Uuid.parseOrNull(id)?.let { getAssistantById(it) })
        ?.takeIf { it.enabled }

internal fun Settings.assistiveChatModel(id: Uuid): Model? =
    providers.asSequence().filter { it.acceptsSavedSelection }.flatMap { it.models.asSequence() }
        .firstOrNull { it.id == id && it.type == ModelType.CHAT }

internal enum class AssistivePlaceholder(val token: String) {
    INPUT("{输入}"),
    CLIPBOARD("{剪贴板}"),
    SELECTION("{选中文字}"),
    NOTE("{当前便签}"),
    DATE_TIME("{日期时间}"),
}

private val placeholdersByToken = AssistivePlaceholder.entries.associateBy { it.token }
private val assistivePlaceholderPattern = Regex(placeholdersByToken.keys.joinToString("|", transform = { Regex.escape(it) }))

internal suspend fun expandAssistiveTemplate(
    template: String,
    resolve: suspend (AssistivePlaceholder) -> String?,
): String? {
    require(template.length <= MAX_ASSISTIVE_TEMPLATE_LENGTH)
    val matches = assistivePlaceholderPattern.findAll(template).toList()
    if (matches.isEmpty()) return template
    val needed = matches.mapTo(hashSetOf()) { placeholdersByToken.getValue(it.value) }
    val values = mutableMapOf<AssistivePlaceholder, String>()
    for (placeholder in AssistivePlaceholder.entries) {
        if (placeholder in needed) values[placeholder] = resolve(placeholder) ?: return null
    }
    return buildString {
        var start = 0
        for (match in matches) {
            append(template, start, match.range.first)
            append(values.getValue(placeholdersByToken.getValue(match.value)))
            start = match.range.last + 1
        }
        append(template, start, template.length)
    }
}
