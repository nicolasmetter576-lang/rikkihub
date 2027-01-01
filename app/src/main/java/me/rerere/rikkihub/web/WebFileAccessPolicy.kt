package me.rerere.rikkihub.web

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.files.FileFolders
import java.io.File

class WebFileForbiddenException : ApiException(
    message = "File path is not a managed web resource",
    status = HttpStatusCode.Forbidden,
    errorCode = WEB_ERROR_FILE_FORBIDDEN,
)

class WebFileSymlinkDeniedException : ApiException(
    message = "File path resolves through a link",
    status = HttpStatusCode.Forbidden,
    errorCode = WEB_ERROR_FILE_SYMLINK_DENIED,
)

class WebFileNotFoundException : ApiException(
    message = "File not found",
    status = HttpStatusCode.NotFound,
    errorCode = WEB_ERROR_FILE_NOT_FOUND,
)

val WEB_FILE_ALLOWED_DIRS = setOf(
    FileFolders.UPLOAD,
    FileFolders.FONTS,
    "images",
    FileFolders.SUBAGENT_RUNS,
    FileFolders.TOOL_OUTPUTS,
    FileFolders.CODEMODE_RUNS,
)

/**
 * Resolve a client-supplied relative path to a regular file inside `filesDir`,
 * enforcing the managed-subtree allowlist and rejecting symlink/alias escapes
 * (both the leaf and the directory itself must not resolve through links).
 *
 * The returned path is the normalized `dir/name` relative path (suitable for
 * managed-file DB lookup); the file is canonicalized.
 *
 * @throws WebFileForbiddenException outside the allowlist / malformed
 * @throws WebFileSymlinkDeniedException resolved through a symlink
 * @throws WebFileNotFoundException does not exist or is not a regular file
 */
fun resolveManagedWebFile(filesDir: File, relativePath: String): Pair<String, File> {
    // Reject absolute/rooted inputs BEFORE separator normalization — a
    // leading '/' or '\\' must not be silently rewritten into a managed
    // relative path (e.g. "/upload/x", "\\upload\\x", "//host/share").
    val trimmed = relativePath.trim()
    if (trimmed.isEmpty() || trimmed.startsWith('/') || trimmed.startsWith('\\')) {
        throw WebFileForbiddenException()
    }
    val normalized = trimmed.replace('\\', '/').trim('/')
    if (normalized.isEmpty() || normalized.contains('\u0000')) throw WebFileForbiddenException()

    val segments = normalized.split('/')
    if (segments.size < 2 || segments.first() !in WEB_FILE_ALLOWED_DIRS ||
        segments.any { it.isEmpty() || it.startsWith('.') || it.any(Char::isISOControl) }
    ) {
        throw WebFileForbiddenException()
    }

    val canonicalFilesDir = runCatching { filesDir.canonicalFile }.getOrNull()
        ?: throw WebFileForbiddenException()
    val leaf = File(canonicalFilesDir, normalized)
    val canonicalLeaf = runCatching { leaf.canonicalFile }.getOrNull()
        ?: throw WebFileSymlinkDeniedException()
    if (canonicalLeaf != leaf.absoluteFile) throw WebFileSymlinkDeniedException()
    if (!canonicalLeaf.isFile) throw WebFileNotFoundException()
    return normalized to canonicalLeaf
}

private val ACTIVE_WEB_MIME_TYPES = setOf(
    "text/html", "application/xhtml+xml", "image/svg+xml", "text/xml", "application/xml",
    "text/javascript", "application/javascript", "text/ecmascript", "application/ecmascript",
    "text/php", "text/mhtml", "application/mhtml",
)

data class WebFileServePlan(val contentType: ContentType, val sandboxed: Boolean)

fun webFileServePlan(fileName: String, managedMime: String?): WebFileServePlan {
    val resolved = managedMime?.trim()?.takeIf { it.isNotEmpty() } ?: guessWebFileMime(fileName)
    val parsed = runCatching { ContentType.parse(resolved) }.getOrDefault(ContentType.Application.OctetStream)
    val mime = resolved.substringBefore(';').trim().lowercase()
    val type = when (mime) {
        "text/javascript", "application/javascript", "text/ecmascript", "application/ecmascript",
        "text/php", "text/mhtml", "application/mhtml" -> ContentType.Text.Plain
        else -> parsed
    }
    return WebFileServePlan(type, mime in ACTIVE_WEB_MIME_TYPES)
}

suspend fun ApplicationCall.respondManagedWebFile(file: File, managedMime: String?) {
    val plan = webFileServePlan(file.name, managedMime)
    if (plan.sandboxed) {
        response.header("Content-Security-Policy", "default-src 'none'; img-src 'self' data:; media-src 'self'; style-src 'unsafe-inline'; sandbox")
    }
    val content = withContext(Dispatchers.IO) { LocalFileContent(file, plan.contentType) }
    respond(content)
}

/** Extension-based mime fallback for files without a managed DB row. */
fun guessWebFileMime(fileName: String): String =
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
        "ini", "toml", "env" -> ContentType.Text.Plain.toString()
        "go", "py", "rs", "java", "kt", "c", "cpp", "h", "cs", "rb", "php",
        "swift", "dart", "scala", "sh", "bash", "zsh", "js", "ts", "tsx",
        "jsx", "vue", "scss", "less", "sql", "graphql", "proto" -> ContentType.Text.Plain.toString()
        "mp4" -> ContentType("video", "mp4").toString()
        "webm" -> ContentType("video", "webm").toString()
        "mp3" -> ContentType.Audio.MPEG.toString()
        "wav" -> ContentType("audio", "wav").toString()
        "ogg" -> ContentType("audio", "ogg").toString()
        else -> ContentType.Application.OctetStream.toString()
    }
