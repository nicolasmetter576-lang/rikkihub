package me.rerere.rikkihub.data.ai.transformers

import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.cache.CacheEntry
import me.rerere.common.cache.CacheStore
import me.rerere.common.cache.LruCache
import me.rerere.document.DocxParser
import me.rerere.document.EpubParser
import me.rerere.document.LegacyOfficeFormat
import me.rerere.document.PdfParser
import me.rerere.document.PptxParser
import me.rerere.document.XlsxParser
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.workspace.resolveCliGuestPath
import me.rerere.rikkihub.data.workspace.workspacePath
import java.io.DataInputStream
import java.io.File
import kotlin.uuid.Uuid

object DocumentAsPromptTransformer : InputMessageTransformer {
    // 解析结果按 (url, mime, mtime, size) 缓存：同一次生成多次重试、分支重发不必重复解析 PDF/Office 文档。
    private val parseCache = LruCache<String, String>(
        capacity = 32,
        store = NoopCacheStore,
    )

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
        messages.map { message ->
            val parts = message.parts.toMutableList()
            message.parts.filterIsInstance<UIMessagePart.Document>().forEach { document ->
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
                val prompt = """
                                  <UploadFile name="${document.fileName}"$pathAttr>
                                  ```
                                  $content
                                  ```
                                  </UploadFile>
                                  """.trimMargin()
                parts.add(0, UIMessagePart.Text(prompt))
            }
            message.parts.filterIsInstance<UIMessagePart.Image>().mapNotNull { it.workspacePath }.forEach { path ->
                parts.add(0, UIMessagePart.Text("<UploadFile kind=\"image\" path=\"$path\" />"))
            }
            message.copy(parts = parts)
        }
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
        onUnavailable: (String) -> Unit = {},
    ): String {
        val file = runCatching { document.url.toUri().toFile() }.getOrNull()
        if (file == null || !file.isFile) {
            onUnavailable(document.fileName)
            return "[ERROR, file not found: ${document.fileName}]"
        }
        val mime = document.mime.substringBefore(';').trim().lowercase()
        val cacheKey = "${document.url}#$mime:${file.lastModified()}:${file.length()}"
        parseCache.get(cacheKey)?.let { return it }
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
                else -> file.readBytes().decodeToString(throwOnInvalidSequence = true).takeUnless { '\u0000' in it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (content == null) {
            onUnavailable(document.fileName)
            return "[ERROR, document text unavailable: ${document.fileName}. Use the original file if accessible.]"
        }
        parseCache.put(cacheKey, content)
        return content
    }

}

private object NoopCacheStore : CacheStore<String, String> {
    override fun loadEntry(key: String): CacheEntry<String>? = null
    override fun saveEntry(key: String, entry: CacheEntry<String>) = Unit
    override fun remove(key: String) = Unit
    override fun clear() = Unit
    override fun loadAllEntries(): Map<String, CacheEntry<String>> = emptyMap()
    override fun keys(): Set<String> = emptySet()
}

/** 读取文档文本并限制最大字符数（复用 [DocumentAsPromptTransformer] 的解析与缓存）。 */
internal suspend fun readBoundedDocumentText(
    document: UIMessagePart.Document,
    maxChars: Int = 32_000,
    onUnavailable: (String) -> Unit = {},
): String = withContext(Dispatchers.IO) {
    boundDocumentText(DocumentAsPromptTransformer.readDocumentContent(document, onUnavailable), maxChars)
}

internal fun boundDocumentText(text: String, maxChars: Int = 32_000): String {
    val limit = maxChars.coerceAtLeast(0)
    if (text.length <= limit) return text
    val omitted = text.length - limit
    return "${text.take(limit)}\n\n[truncated: $omitted more characters omitted]"
}
