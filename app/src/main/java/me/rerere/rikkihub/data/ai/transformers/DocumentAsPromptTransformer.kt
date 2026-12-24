package me.rerere.rikkihub.data.ai.transformers

import androidx.collection.LruCache
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.document.DocxParser
import me.rerere.document.EpubParser
import me.rerere.document.LegacyOfficeFormat
import me.rerere.document.PdfParser
import me.rerere.document.PptxParser
import me.rerere.document.XlsxParser
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.cli.AntigravityCliInput
import me.rerere.rikkihub.data.workspace.resolveCliGuestPath
import me.rerere.rikkihub.data.workspace.workspacePath
import java.io.DataInputStream
import java.io.File
import java.io.InputStreamReader
import kotlin.uuid.Uuid

object DocumentAsPromptTransformer : InputMessageTransformer {
    // 小文档仍可缓存 32 份，大文档按正文长度计费，最多保留约 8 MiB UTF-16 文本。
    private const val MAX_CACHE_CHARS = 4 * 1024 * 1024
    private val parseCache = object : LruCache<String, String>(MAX_CACHE_CHARS) {
        override fun sizeOf(key: String, value: String) = maxOf(value.length, MAX_CACHE_CHARS / 32)
    }

    internal fun forMessage(messageId: Uuid, onUnavailable: (String) -> Unit): InputMessageTransformer =
        object : InputMessageTransformer {
            private val reported = mutableSetOf<String>()

            override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>): List<UIMessage> {
                val blocked = linkedSetOf<String>()
                val originals = mutableMapOf<String, String>()
                val result = withDocuments(ctx, messages) { message, document, path ->
                    if (message.id == messageId) {
                        if (path == null) blocked.add(document.fileName)
                        else originals[document.url] = document.fileName
                    }
                }
                check(blocked.isEmpty()) {
                    ctx.context.getString(R.string.chat_document_text_unavailable, blocked.joinToString())
                }
                originals.forEach { (url, name) -> if (reported.add(url)) onUnavailable(name) }
                return result
            }
        }

    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>) =
        withDocuments(ctx, messages) { _, _, _ -> }

    private suspend fun withDocuments(
        ctx: TransformerContext,
        messages: List<UIMessage>,
        onUnavailable: (UIMessage, UIMessagePart.Document, String?) -> Unit,
    ): List<UIMessage> = withContext(Dispatchers.IO) {
        val exposeUpload = ctx.workspaceCapabilities?.let { "/upload" in it.exposedTargets } ?: ctx.exposeUpload
        val origins = coroutineContext[AntigravityCliInput.Origins]
        var updated: MutableList<UIMessage>? = null
        messages.forEachIndexed { index, message ->
            if (message.parts.none { it is UIMessagePart.Document || (it is UIMessagePart.Image && (origins != null || it.workspacePath != null)) }) {
                return@forEachIndexed
            }
            val parts = origins?.mark(message) ?: message.parts.toMutableList()
            for ((slot, document) in message.parts.withIndex()) {
                if (document !is UIMessagePart.Document) continue
                var unavailable = false
                val content = readDocumentContent(document) { unavailable = true }
                val path = if (unavailable) {
                    ctx.workspaceCapabilities?.takeIf { it.hasReadbackTool }?.let {
                        resolveCliGuestPath(document, it.filesScope, exposeUpload)
                    }
                } else {
                    document.workspacePath ?: resolveWorkspacePath(document, exposeUpload)
                }
                if (unavailable) onUnavailable(message, document, path)
                val pathAttr = path?.let { " path=\"$it\"" } ?: ""
                if (origins != null) {
                    // trimMargin 会改写正文中的行首竖线和换行，原文区间要在加包装时确定。
                    val prefix = "<UploadFile name=\"${document.fileName}\"$pathAttr>\n```\n"
                    val prompt = "$prefix$content\n```\n</UploadFile>"
                    parts.add(0, origins.document(message.id, slot, prompt, prefix.length, content.length, unavailable))
                    continue
                }
                val prompt = """
                                  <UploadFile name="${document.fileName}"$pathAttr>
                                  ```
                                  $content
                                  ```
                                  </UploadFile>
                                  """.trimMargin()
                parts.add(0, UIMessagePart.Text(prompt))
            }
            for ((slot, image) in message.parts.withIndex()) {
                if (image !is UIMessagePart.Image) continue
                val path = image.workspacePath ?: continue
                val prompt = "<UploadFile kind=\"image\" path=\"$path\" />"
                parts.add(0, origins?.caption(message.id, slot, prompt) ?: UIMessagePart.Text(prompt))
            }
            val result = updated ?: messages.toMutableList().also { updated = it }
            result[index] = message.copy(parts = parts)
        }
        updated ?: messages
    }

    // 上传文件保存在 filesDir/upload 下, 默认工作区通过 proot 挂载到 /upload。
    // Harness 极简工作区不挂 /upload, 因此不把这条路径告诉模型。
    private fun resolveWorkspacePath(
        document: UIMessagePart.Document,
        exposeUpload: Boolean,
    ): String? {
        if (!exposeUpload) return null
        val file = runCatching { document.url.toUri().toFile() }.getOrNull() ?: return null
        if (file.parentFile?.name != "upload") return null
        return "/upload/${file.name}"
    }

    internal fun readDocumentContent(
        document: UIMessagePart.Document,
        maxChars: Int = Int.MAX_VALUE,
        file: File? = runCatching { document.url.toUri().toFile() }.getOrNull(),
        onUnavailable: (String) -> Unit = {},
    ): String {
        val limit = maxChars.coerceAtLeast(0)
        if (file == null || !file.isFile) {
            onUnavailable(document.fileName)
            return boundDocumentText("[ERROR, file not found: ${document.fileName}]", limit)
        }
        val mime = document.mime.substringBefore(';').trim().lowercase()
        val cacheKey = "${document.url}#$mime:${file.lastModified()}:${file.length()}"
        parseCache.get(cacheKey)?.let { return boundDocumentText(it, limit) }
        var omitted = 0L
        val content = try {
            val header = if (file.length() >= 8) DataInputStream(file.inputStream()).use { it.readLong() } else 0L
            when {
                header == 0xD0CF11E0A1B11AE1uL.toLong() -> LegacyOfficeFormat.parse(file)
                mime == "application/pdf" -> PdfParser.parsePdf(file)
                mime == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> DocxParser.parse(file)
                mime == "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> PptxParser.parse(file)
                mime == "application/epub+zip" -> EpubParser.parse(file)
                header ushr 32 == 0x504B0304L ||
                    mime == "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> XlsxParser.parse(file)
                // Android may label plain CSV as Excel. Accept valid text independently of its MIME.
                limit < Int.MAX_VALUE -> {
                    // 校验完整文件，保留与 String.take 相同的 UTF-16 位置和省略字数。
                    val prefix = StringBuilder(minOf(limit, DEFAULT_BUFFER_SIZE))
                    val buffer = CharArray(DEFAULT_BUFFER_SIZE)
                    var binary = false
                    InputStreamReader(file.inputStream(), Charsets.UTF_8.newDecoder()).use { reader ->
                        while (true) {
                            val count = reader.read(buffer)
                            if (count < 0) break
                            for (i in 0 until count) {
                                if (buffer[i] == '\u0000') binary = true
                            }
                            val keep = minOf(count, limit - prefix.length)
                            prefix.append(buffer, 0, keep)
                            omitted += count - keep
                        }
                    }
                    if (binary) null else prefix.toString()
                }
                else -> InputStreamReader(file.inputStream(), Charsets.UTF_8.newDecoder()).use { it.readText() }
                    .takeUnless { '\u0000' in it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (content == null) {
            onUnavailable(document.fileName)
            return boundDocumentText(
                "[ERROR, document text unavailable: ${document.fileName}. Use the original file if accessible.]",
                limit,
            )
        }
        if (omitted == 0L && content.length <= MAX_CACHE_CHARS) parseCache.put(cacheKey, content)
        return boundDocumentText(content, limit, content.length + omitted)
    }

}

/** 读取文档文本并限制最大字符数（复用 [DocumentAsPromptTransformer] 的解析与缓存）。 */
internal suspend fun readBoundedDocumentText(
    document: UIMessagePart.Document,
    maxChars: Int = 32_000,
    onUnavailable: (String) -> Unit = {},
): String = withContext(Dispatchers.IO) {
    DocumentAsPromptTransformer.readDocumentContent(document, maxChars, onUnavailable = onUnavailable)
}

internal fun boundDocumentText(text: String, maxChars: Int = 32_000, totalChars: Long = text.length.toLong()): String {
    val limit = maxChars.coerceAtLeast(0)
    if (totalChars <= limit) return text
    val omitted = totalChars - limit
    return "${text.take(limit)}\n\n[truncated: $omitted more characters omitted]"
}
