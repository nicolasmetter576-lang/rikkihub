package me.rerere.rikkihub.ui.pages.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.CodemodeMetadata
import me.rerere.ai.ui.displayTextOf
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isTemporaryImagePreview
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.util.encodeBase64
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.ui.components.message.normalizeReasoningSegment
import me.rerere.rikkihub.utils.JsonInstantPretty
import me.rerere.rikkihub.utils.toLocalString

// Keep the original public name and first positional argument for fork callers.
data class ImageExportOptions(
    val expandReasoning: Boolean = false,
    val includeReasoning: Boolean = true,
)

/** A view-only projection. Never edits messages, tool output, bindings or approval state. */
internal fun exportedMessageParts(parts: List<UIMessagePart>, options: ImageExportOptions): List<UIMessagePart> =
    if (parts.none { it is UIMessagePart.Notice || (!options.includeReasoning && it is UIMessagePart.Reasoning) }) {
        parts
    } else {
        parts.filterNot { it is UIMessagePart.Notice || (!options.includeReasoning && it is UIMessagePart.Reasoning) }
    }

private val EMPTY_DATA_IMAGE_URL_REGEX = Regex("^data:image/[^;]*;base64,\\s*$")

internal fun UIMessagePart.Image.isExportableFinalImage(): Boolean =
    !isTemporaryImagePreview() &&
        url.isNotBlank() &&
        !url.matches(EMPTY_DATA_IMAGE_URL_REGEX)

private fun formatExportedMarkdownImage(
    part: UIMessagePart.Image,
    alt: String,
    imageData: (UIMessagePart.Image) -> String?,
    incompleteImagePlaceholder: String,
    unavailableImagePlaceholder: String,
): String {
    if (!part.isExportableFinalImage()) return incompleteImagePlaceholder
    val encoded = imageData(part)?.takeIf {
        it.isNotBlank() && !it.startsWith("file:", ignoreCase = true)
    }
    return if (encoded != null) "![$alt]($encoded)" else unavailableImagePlaceholder
}

private fun defaultExportMessageTime(message: UIMessage): String? = runCatching {
    message.createdAt.toJavaLocalDateTime().toLocalString()
}.getOrNull()?.takeIf { it.isNotBlank() }

internal fun buildConversationMarkdown(
    title: String,
    exportedAt: String,
    messages: List<UIMessage>,
    options: ImageExportOptions = ImageExportOptions(),
    imageData: (UIMessagePart.Image) -> String? = { it.encodeBase64().getOrNull()?.base64 },
    incompleteImagePlaceholder: String = "[Image not completed]",
    unavailableImagePlaceholder: String = "[Failed to export image]",
    formatMessageTime: (UIMessage) -> String? = ::defaultExportMessageTime,
): String = buildString {
    append("# $title\n\n")
    append("*Exported on $exportedAt*\n\n")
    messages.forEach { message ->
        if (message.isNoticeOnly()) return@forEach
        val role = if (message.role == MessageRole.USER) "**User**" else "**Assistant**"
        val timestamp = formatMessageTime(message)?.trim()?.takeIf { it.isNotEmpty() }
        if (timestamp != null) {
            append("$role · *$timestamp*:\n\n")
        } else {
            append("$role:\n\n")
        }
        exportedMessageParts(message.parts, options).forEach { part ->
            when (part) {
                is UIMessagePart.Text -> appendLine(message.displayTextOf(part))
                is UIMessagePart.Image -> appendLine(
                    formatExportedMarkdownImage(
                        part = part,
                        alt = "Image",
                        imageData = imageData,
                        incompleteImagePlaceholder = incompleteImagePlaceholder,
                        unavailableImagePlaceholder = unavailableImagePlaceholder,
                    )
                )
                is UIMessagePart.Reasoning -> {
                    val cleaned = normalizeReasoningSegment(part.reasoning)
                    if (cleaned != null) {
                        appendMarkdownReasoning(cleaned)
                        appendLine()
                    }
                }
                is UIMessagePart.Tool -> {
                    val isAcp = AcpParts.isAcpTool(part) || part.toolName.startsWith(AcpParts.TOOL_PREFIX)
                    val cmMeta = part.metadataAs<CodemodeMetadata>()
                    val toolTitle = if (isAcp) AcpParts.titleOf(part) else part.toolName
                    appendLine("**Tool**: `$toolTitle`")
                    if (part.toolCallId.isNotBlank()) appendLine("- Call ID: `${part.toolCallId}`")
                    if (cmMeta != null) {
                        val stepCount = cmMeta.totalCallCount ?: cmMeta.calls?.size ?: 0
                        val status = cmMeta.codemodeStatus ?: "completed"
                        val wall = cmMeta.wallTimeMs?.let { " · ${it}ms" }.orEmpty()
                        appendLine("- Codemode: `$status` · $stepCount step(s)$wall")
                        val scriptCode = runCatching {
                            part.inputAsJson().jsonObject["code"]?.jsonPrimitive?.contentOrNull
                        }.getOrNull()
                        if (!scriptCode.isNullOrBlank()) {
                            appendLine("Script:")
                            appendLine("```javascript")
                            appendLine(scriptCode)
                            appendLine("```")
                        } else {
                            appendLine("Input:")
                            appendLine("```json")
                            appendLine(JsonInstantPretty.encodeToString(part.inputAsJson()))
                            appendLine("```")
                        }
                    } else {
                        appendLine("Input:")
                        appendLine("```json")
                        appendLine(JsonInstantPretty.encodeToString(part.inputAsJson()))
                        appendLine("```")
                    }
                    if (isAcp) {
                        AcpParts.unifiedDiffOf(part)?.let { diff ->
                            appendLine("Diff:")
                            appendLine("```diff")
                            appendLine(diff)
                            appendLine("```")
                        }
                    }
                    if (part.output.isNotEmpty()) {
                        appendLine("Output:")
                        part.output.forEach { output ->
                            when (output) {
                                is UIMessagePart.Text -> {
                                    appendLine("```text")
                                    appendLine(output.text)
                                    appendLine("```")
                                }
                                is UIMessagePart.Reasoning -> {
                                    if (options.includeReasoning) {
                                        normalizeReasoningSegment(output.reasoning)?.let { appendMarkdownReasoning(it) }
                                    }
                                }
                                is UIMessagePart.Image -> appendLine(
                                    formatExportedMarkdownImage(
                                        part = output,
                                        alt = "Tool Image",
                                        imageData = imageData,
                                        incompleteImagePlaceholder = incompleteImagePlaceholder,
                                        unavailableImagePlaceholder = unavailableImagePlaceholder,
                                    )
                                )
                                is UIMessagePart.Document -> appendLine("[Document: ${output.fileName}](${output.url})")
                                is UIMessagePart.Video -> appendLine("[Video](${output.url})")
                                is UIMessagePart.Audio -> appendLine("[Audio](${output.url})")
                                else -> Unit // Preserve the existing non-rendered part types.
                            }
                        }
                    }
                    appendLine()
                }
                else -> Unit
            }
        }
        appendLine()
        appendLine("---")
    }
}

private fun StringBuilder.appendMarkdownReasoning(reasoning: String) {
    reasoning.lineSequence().filter { it.isNotBlank() }.forEach { appendLine("> $it") }
}

/** Await the real export before feedback/dismissal; cancellation isn't a failed export toast. */
internal suspend fun performConversationExport(
    export: suspend () -> Unit,
    onSuccess: () -> Unit,
    onFailure: (Exception) -> Unit,
) {
    currentCoroutineContext().ensureActive()
    val failure = try {
        export()
        currentCoroutineContext().ensureActive()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        e
    }
    // Callback failures must not be mistaken for a second export outcome.
    if (failure == null) onSuccess() else onFailure(failure)
}
