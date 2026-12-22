package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.encodeBase64
import me.rerere.rikkihub.data.cli.AcpLocalBridge.Companion.definition
import me.rerere.rikkihub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkihub.service.cliPromptBytes
import me.rerere.rikkihub.service.cliTextBlock
import kotlin.io.encoding.Base64

class CliInputTooLargeException(val actualBytes: Long, val limitBytes: Int) :
    IllegalArgumentException("当前材料共 $actualBytes 字节，超出本机 CLI 单轮上限 $limitBytes 字节")

class CliImageException : IllegalArgumentException("图片未完整读取或当前型号不支持识图，原图已保留")

internal data class AntigravityCliInput(val system: String, val blocks: List<JsonObject>, val images: Int, val bytes: Long) {
    companion object {
        private val agent = CliAgent.BUILT_IN.first { it.id == CliAgent.AGY }
        private const val GUIDE = "Respond to the current request in the embedded messages. Earlier messages and tool results are context. Image numbers refer to the accompanying images in order."

        @Suppress("DEPRECATION")
        fun prepare(
            messages: List<UIMessage>,
            server: String,
            tools: Map<String, BridgeTool>,
            recentOnly: Boolean,
        ): AntigravityCliInput {
            val leading = messages.takeWhile { it.role == MessageRole.SYSTEM && it.parts.all { part -> part is UIMessagePart.Text } }
            val sheet = AcpLocalBridge.buildToolCheatSheet(tools, server, managed = true)
            val system = (leading.map { it.toRawText() } + listOfNotNull(sheet.takeIf { it.isNotBlank() })).joinToString("\n\n")
            val systemBytes = JsonPrimitive(system).toString().encodeToByteArray().size +
                tools.entries.sumOf { (name, tool) -> tool.definition(name).toString().encodeToByteArray().size }
            val rest = messages.drop(leading.size)
            val current = rest.indexOfLast { it.role == MessageRole.USER }.coerceAtLeast(0)
            val limit = agent.maxMessageBytes?.takeIf { it > 0 }

            val documents = mutableMapOf<UIMessagePart.Document, String?>()
            fun mediaName(url: String) = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
                .takeUnless { url.startsWith("data:") }.orEmpty()

            fun encode(first: Int, measureOnly: Boolean = false): Pair<AntigravityCliInput, Long> {
                val images = mutableListOf<UIMessagePart.Image>()
                fun part(value: UIMessagePart): JsonObject = buildJsonObject {
                    when (value) {
                        is UIMessagePart.Text -> put("text", value.text)
                        is UIMessagePart.Reasoning -> put("reasoning", value.reasoning)
                        is UIMessagePart.Image -> {
                            images += value
                            put("image", images.size)
                        }
                        is UIMessagePart.Tool -> {
                            put("tool", value.toolName)
                            put("call", value.toolCallId)
                            put("arguments", value.input)
                            when (val approval = value.approvalState) {
                                is ToolApprovalState.Denied -> put("denied", approval.reason)
                                is ToolApprovalState.Answered -> put("answer", approval.answer)
                                else -> if (!value.isExecuted) put("resultUnknown", true)
                            }
                            put("results", JsonArray(value.output.map(::part)))
                        }
                        is UIMessagePart.ToolCall -> {
                            put("tool", value.toolName)
                            put("call", value.toolCallId)
                            put("arguments", value.arguments)
                        }
                        is UIMessagePart.ToolResult -> {
                            put("tool", value.toolName)
                            put("call", value.toolCallId)
                            put("arguments", value.arguments)
                            put("result", value.content)
                        }
                        is UIMessagePart.ServerTool -> {
                            put("serverTool", value.toolName)
                            put("call", value.toolCallId)
                            put("status", value.status.name)
                            value.input?.let { put("input", it) }
                            value.output?.let { put("output", it) }
                        }
                        is UIMessagePart.Document -> {
                            put("document", value.fileName)
                            if (value !in documents) {
                                var unavailable = false
                                val text = DocumentAsPromptTransformer.readDocumentContent(value, Int.MAX_VALUE) { unavailable = true }
                                documents[value] = text.takeUnless { unavailable }
                            }
                            val text = documents[value]
                            if (text != null) put("text", text) else put("mime", value.mime)
                        }
                        is UIMessagePart.Audio -> put("audio", mediaName(value.url))
                        is UIMessagePart.Video -> put("video", mediaName(value.url))
                        UIMessagePart.Search -> put("search", true)
                    }
                }
                val material = JsonArray((first until rest.size).map { index ->
                    val message = rest[index]
                    buildJsonObject {
                        put("position", index + leading.size)
                        put("role", if (message.role == MessageRole.SYSTEM) "user" else message.role.name.lowercase())
                        if (index == current) put("current", true)
                        put("parts", JsonArray(message.parts.map(::part)))
                    }
                })
                val blocks = CliInput.neutralizeAgyContext(listOf(cliTextBlock(GUIDE), buildJsonObject {
                    put("type", "resource")
                    putJsonObject("resource") {
                        put("uri", "rikkihub://request/messages.json")
                        put("mimeType", "application/json")
                        put("text", material.toString())
                    }
                }))
                val bytes = cliPromptBytes(blocks) + systemBytes
                val encoded = if (!measureOnly && (limit == null || bytes <= limit)) images.map { image ->
                    if (!image.url.startsWith("file://") && !image.url.startsWith("data:image/")) throw CliImageException()
                    val data = image.encodeBase64(withPrefix = false, preserve = true).getOrNull() ?: throw CliImageException()
                    if (!data.mimeType.startsWith("image/") || data.base64.isBlank() ||
                        runCatching { Base64.decode(data.base64).isEmpty() }.getOrDefault(true)
                    ) throw CliImageException()
                    buildJsonObject {
                        put("type", "image")
                        put("mimeType", data.mimeType)
                        put("data", data.base64)
                    }
                } else emptyList()
                return AntigravityCliInput(system, blocks + encoded, images.size, bytes) to bytes
            }

            val input = if (limit == null) {
                encode(0).first
            } else {
                val starts = if (recentOnly) listOf(0) + (1..current).filter { rest[it].role == MessageRole.USER } else listOf(0)
                var low = 0
                var high = starts.lastIndex
                while (low < high) {
                    val mid = (low + high) / 2
                    if (encode(starts[mid], measureOnly = true).second <= limit) high = mid else low = mid + 1
                }
                val (prepared, bytes) = encode(starts[low])
                if (bytes > limit) throw CliInputTooLargeException(bytes, limit)
                prepared
            }
            if (input.blocks.count { it.str("type") == "image" } != input.images) throw CliImageException()
            return input
        }
    }
}
