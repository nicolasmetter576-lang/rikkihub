package me.rerere.rikkihub.desktop.web

import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.desktop.storage.DesktopFileStore
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ForbiddenException
import me.rerere.rikkihub.web.NotFoundException
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Bidirectional mapper between browser-accessible `/api/files/...` URLs and canonical local
 * managed `file:///...` URIs consumed by `:ai`'s `FileEncoder`.
 *
 * - Inbound (browser -> storage / `:ai`): resolves `/api/files/id/{id}`, `/api/files/path/{rel}`,
 *   relative `upload/...`, or managed `file://...` URLs into canonical `file:///...` URIs while
 *   enforcing containment within [DesktopFileStore.filesDir]. Existing unchanged `file://` URLs
 *   from prior stored messages are preserved without blocking edits.
 * - Outbound (storage -> browser HTTP/SSE): converts local managed `file:///...` URIs under
 *   [DesktopFileStore.filesDir] into browser-accessible `/api/files/path/{relativePath}` URLs so
 *   host filesystem paths never leak to the browser.
 */
class DesktopFileUrlMapper(
    private val fileStore: DesktopFileStore,
) {
    private val canonicalFilesDir: File = runCatching { fileStore.filesDir.canonicalFile }
        .getOrElse { fileStore.filesDir.absoluteFile }
    private val canonicalFilesPath = canonicalFilesDir.toPath()

    suspend fun inboundParts(
        parts: List<UIMessagePart>,
        preservedUrls: Set<String> = emptySet(),
    ): List<UIMessagePart> = parts.map { inboundPart(it, preservedUrls) }

    private suspend fun inboundPart(
        part: UIMessagePart,
        preservedUrls: Set<String>,
    ): UIMessagePart = when (part) {
        is UIMessagePart.Image -> {
            val mapped = inboundUrl(part.url, preservedUrls)
            if (mapped == part.url) part else part.copy(url = mapped)
        }

        is UIMessagePart.Video -> {
            val mapped = inboundUrl(part.url, preservedUrls)
            if (mapped == part.url) part else part.copy(url = mapped)
        }

        is UIMessagePart.Audio -> {
            val mapped = inboundUrl(part.url, preservedUrls)
            if (mapped == part.url) part else part.copy(url = mapped)
        }

        is UIMessagePart.Document -> {
            val mapped = inboundUrl(part.url, preservedUrls)
            if (mapped == part.url) part else part.copy(url = mapped)
        }

        is UIMessagePart.Tool -> {
            if (part.output.isEmpty()) part
            else part.copy(output = inboundParts(part.output, preservedUrls))
        }

        else -> part
    }

    suspend fun inboundUrl(url: String, preservedUrls: Set<String> = emptySet()): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return trimmed
        if (trimmed.startsWith("data:", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return trimmed
        }

        val idMatch = API_FILES_ID_REGEX.matchEntire(trimmed)
        if (idMatch != null) {
            val id = idMatch.groupValues[1].toLongOrNull()
                ?: throw BadRequestException("Invalid file id")
            val (_, file) = fileStore.resolveById(id)
                ?: throw NotFoundException("File not found")
            return file.toCanonicalFileUrl()
        }

        if (trimmed.startsWith("/api/files/path/")) {
            val rel = trimmed.removePrefix("/api/files/path/").substringBefore('?').substringBefore('#')
            val (_, file) = fileStore.resolveByRelativePath(rel)
            return file.toCanonicalFileUrl()
        }

        if (trimmed.startsWith("file://", ignoreCase = true)) {
            if (trimmed in preservedUrls) {
                return trimmed
            }
            val localFile = parseFileUri(trimmed)
                ?: throw ForbiddenException("Invalid file URI")
            val canonical = runCatching { localFile.canonicalFile }.getOrNull()
                ?: throw ForbiddenException("File path escapes managed directory")
            if (!canonical.toPath().startsWith(canonicalFilesPath)) {
                throw ForbiddenException("File path escapes managed directory")
            }
            val rel = canonicalFilesPath.relativize(canonical.toPath()).toString().replace('\\', '/')
            val (_, verified) = fileStore.resolveByRelativePath(rel)
            return verified.toCanonicalFileUrl()
        }

        val relativeCandidate = trimmed.removePrefix("/").substringBefore('?').substringBefore('#')
        val (_, file) = fileStore.resolveByRelativePath(relativeCandidate)
        return file.toCanonicalFileUrl()
    }

    fun outboundMessage(message: UIMessage): UIMessage {
        val mapped = outboundParts(message.parts)
        return if (mapped === message.parts) message else message.copy(parts = mapped)
    }

    fun outboundParts(parts: List<UIMessagePart>): List<UIMessagePart> {
        var changed = false
        val out = parts.map { part ->
            val mapped = outboundPart(part)
            if (mapped !== part) changed = true
            mapped
        }
        return if (changed) out else parts
    }

    private fun outboundPart(part: UIMessagePart): UIMessagePart = when (part) {
        is UIMessagePart.Image -> {
            val mapped = outboundUrl(part.url)
            if (mapped == part.url) part else part.copy(url = mapped)
        }

        is UIMessagePart.Video -> {
            val mapped = outboundUrl(part.url)
            if (mapped == part.url) part else part.copy(url = mapped)
        }

        is UIMessagePart.Audio -> {
            val mapped = outboundUrl(part.url)
            if (mapped == part.url) part else part.copy(url = mapped)
        }

        is UIMessagePart.Document -> {
            val mapped = outboundUrl(part.url)
            if (mapped == part.url) part else part.copy(url = mapped)
        }

        is UIMessagePart.Tool -> {
            if (part.output.isEmpty()) part
            else {
                val mappedOutput = outboundParts(part.output)
                if (mappedOutput === part.output) part else part.copy(output = mappedOutput)
            }
        }

        else -> part
    }

    fun outboundUrl(url: String): String {
        val trimmed = url.trim()
        if (!trimmed.startsWith("file://", ignoreCase = true)) return url
        val localFile = parseFileUri(trimmed) ?: return url
        val normalizedPath = runCatching { localFile.canonicalFile.toPath() }
            .getOrElse { localFile.toPath().toAbsolutePath().normalize() }
        if (!normalizedPath.startsWith(canonicalFilesPath)) return url
        val rel = canonicalFilesPath.relativize(normalizedPath).toString().replace('\\', '/')
        if (rel.isEmpty() || rel.startsWith("..")) return url
        return "/api/files/path/$rel"
    }

    /** Resolves a local `file://` URL to a readable [File] strictly within [DesktopFileStore.filesDir]. */
    fun resolveManagedLocalFile(url: String): File? {
        if (!url.startsWith("file://", ignoreCase = true)) return null
        val localFile = parseFileUri(url) ?: return null
        val canonical = runCatching { localFile.canonicalFile }.getOrNull() ?: return null
        if (!canonical.toPath().startsWith(canonicalFilesPath) || !canonical.isFile) return null
        return canonical
    }

    companion object {
        private val API_FILES_ID_REGEX = Regex("""^/api/files/id/(\d+)(?:[?#].*)?$""")

        fun collectPartUrls(parts: List<UIMessagePart>): Set<String> {
            val urls = hashSetOf<String>()
            fun walk(list: List<UIMessagePart>) {
                for (part in list) {
                    when (part) {
                        is UIMessagePart.Image -> urls.add(part.url)
                        is UIMessagePart.Video -> urls.add(part.url)
                        is UIMessagePart.Audio -> urls.add(part.url)
                        is UIMessagePart.Document -> urls.add(part.url)
                        is UIMessagePart.Tool -> walk(part.output)
                        else -> Unit
                    }
                }
            }
            walk(parts)
            return urls
        }

        private fun File.toCanonicalFileUrl(): String =
            toPath().toAbsolutePath().normalize().toUri().toString()

        private fun parseFileUri(url: String): File? {
            val parsed = runCatching {
                val uri = URI(url)
                if (uri.scheme.equals("file", ignoreCase = true) && !uri.isOpaque && !uri.path.isNullOrEmpty()) {
                    File(uri.path)
                } else {
                    null
                }
            }.getOrNull()
            if (parsed != null) return parsed
            val rawPath = url.removePrefix("file://").substringBefore('?').substringBefore('#')
            if (rawPath.isEmpty()) return null
            val decoded = runCatching {
                URLDecoder.decode(rawPath.replace("+", "%2B"), StandardCharsets.UTF_8.name())
            }.getOrDefault(rawPath)
            return File(decoded)
        }
    }
}

private val ACTIVE_WEB_MIME_TYPES = setOf(
    "text/html",
    "application/xhtml+xml",
    "image/svg+xml",
    "text/xml",
    "application/xml",
    "text/javascript",
    "application/javascript",
    "text/ecmascript",
    "application/ecmascript",
    "text/php",
    "text/mhtml",
    "application/mhtml",
)

internal suspend fun ApplicationCall.respondDesktopManagedFile(file: File, managedMime: String?) {
    val resolved = managedMime?.trim()?.takeIf { it.isNotEmpty() } ?: guessDesktopFileMime(file.name)
    val parsed = runCatching { ContentType.parse(resolved) }.getOrDefault(ContentType.Application.OctetStream)
    val mime = resolved.substringBefore(';').trim().lowercase()
    val contentType = when (mime) {
        "text/javascript", "application/javascript", "text/ecmascript", "application/ecmascript",
        "text/php", "text/mhtml", "application/mhtml" -> ContentType.Text.Plain
        else -> parsed
    }
    if (mime in ACTIVE_WEB_MIME_TYPES) {
        response.header(
            "Content-Security-Policy",
            "default-src 'none'; img-src 'self' data:; media-src 'self'; style-src 'unsafe-inline'; sandbox",
        )
    }
    respond(LocalFileContent(file, contentType))
}

internal fun guessDesktopFileMime(fileName: String): String =
    when (fileName.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> ContentType.Image.JPEG.toString()
        "png" -> ContentType.Image.PNG.toString()
        "gif" -> ContentType.Image.GIF.toString()
        "webp" -> ContentType("image", "webp").toString()
        "svg" -> ContentType.Image.SVG.toString()
        "pdf" -> ContentType.Application.Pdf.toString()
        "json" -> ContentType.Application.Json.toString()
        "txt", "log", "conf", "config", "diff", "patch" -> ContentType.Text.Plain.toString()
        "md" -> ContentType("text", "markdown").toString()
        "html", "htm" -> ContentType.Text.Html.toString()
        "css" -> ContentType.Text.CSS.toString()
        "xml" -> ContentType.Text.Xml.toString()
        "csv" -> ContentType.Text.CSV.toString()
        "yml", "yaml" -> ContentType("text", "yaml").toString()
        "mp4" -> ContentType("video", "mp4").toString()
        "webm" -> ContentType("video", "webm").toString()
        "mp3" -> ContentType.Audio.MPEG.toString()
        "wav" -> ContentType("audio", "wav").toString()
        "ogg" -> ContentType("audio", "ogg").toString()
        else -> ContentType.Application.OctetStream.toString()
    }

internal object DesktopSecretMasker {
    fun secretsOf(provider: ProviderSetting): List<String> {
        val keys = when (provider) {
            is ProviderSetting.OpenAI -> listOf(provider.apiKey) + provider.apiKeys.map { it.key }
            is ProviderSetting.Google -> listOf(provider.apiKey, provider.privateKey) +
                provider.apiKeys.map { it.key } + provider.serviceAccounts.map { it.privateKey }
            is ProviderSetting.Claude -> listOf(provider.apiKey) + provider.apiKeys.map { it.key }
            else -> emptyList()
        }
        val quotaQuery = when (provider) {
            is ProviderSetting.OpenAI -> provider.quotaQuery
            is ProviderSetting.Google -> provider.quotaQuery
            is ProviderSetting.Claude -> provider.quotaQuery
            else -> null
        }
        val quotaSecrets = buildList {
            if (quotaQuery != null) {
                quotaQuery.headers.map { it.value }.filterNot { it.contains("{{") }.forEach(::add)
                extractUrlSecrets(quotaQuery.url, this)
                extractBodySecrets(quotaQuery.body, this)
            }
        }
        return (keys.flatMap { it.split(Regex("[\\s,]+")) } + provider.customHeaders.map { it.value } + quotaSecrets)
            .map { it.trim() }
            .filter { it.length >= 6 }
            .distinct()
            .sortedByDescending { it.length }
    }

    private val templatePlaceholder = Regex("""\{\{[^}]*\}\}""")
    private val leadingTemplatePlaceholder = Regex("""^\{\{[^}]*\}\}""")
    private const val TEMPLATE_SENTINEL = "__rikkihub_tpl__"

    private fun extractUrlSecrets(url: String, out: MutableList<String>) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return
        val sanitized = trimmed
            .replaceFirst(leadingTemplatePlaceholder, "https://placeholder.invalid")
            .replace(templatePlaceholder, TEMPLATE_SENTINEL)
        val uri = runCatching { URI(sanitized) }.getOrNull()
        uri?.rawUserInfo?.split(':')?.forEach { part ->
            if (part.isNotBlank() && TEMPLATE_SENTINEL !in part && "{{" !in part) out += part
        }
        val rawQuery = uri?.rawQuery
            ?: sanitized.substringAfter('?', "").substringBefore('#').takeIf { it.isNotEmpty() }
        rawQuery?.split('&')?.forEach { pair ->
            val value = pair.substringAfter('=', "")
            if (value.isNotBlank() && TEMPLATE_SENTINEL !in value && "{{" !in value) {
                out += value
                runCatching { URLDecoder.decode(value, StandardCharsets.UTF_8.name()) }
                    .getOrNull()
                    ?.takeIf { it != value && TEMPLATE_SENTINEL !in it && "{{" !in it }
                    ?.let(out::add)
            }
        }
    }

    private fun extractBodySecrets(body: String, out: MutableList<String>) {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return
        val parsed = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull()
        if (parsed != null) {
            collectJsonStringLiterals(parsed, out)
        } else if (!trimmed.contains("{{")) {
            out += trimmed
        }
    }

    private fun collectJsonStringLiterals(element: JsonElement, out: MutableList<String>) {
        when (element) {
            is JsonPrimitive -> if (element.isString && !element.content.contains("{{")) {
                out += element.content
            }
            is JsonArray -> element.forEach { collectJsonStringLiterals(it, out) }
            is JsonObject -> element.values.forEach { collectJsonStringLiterals(it, out) }
        }
    }

    fun mask(text: String, secrets: List<String>): String =
        secrets.fold(text) { acc, secret -> acc.replace(secret, "***") }
}
