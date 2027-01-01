package me.rerere.rikkihub.web.routes

import android.content.Context
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.response.header
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.BUILTIN_AI_ICON_KEYS
import me.rerere.rikkihub.utils.computeAIIconByName
import me.rerere.rikkihub.web.BadRequestException

fun Route.aiIconRoutes(context: Context) {
    route("/ai-icon") {
        get {
            val key = call.request.queryParameters["key"]?.trim()
            val name = call.request.queryParameters["name"]?.trim()
            val iconPath = when {
                !key.isNullOrEmpty() -> {
                    if (key !in BUILTIN_AI_ICON_KEYS) {
                        if (call.request.queryParameters["fallback"] == "none") {
                            call.respond(HttpStatusCode.NoContent)
                            return@get
                        }
                        throw BadRequestException("Invalid icon key")
                    }
                    key
                }
                !name.isNullOrEmpty() -> computeAIIconByName(name)
                else -> throw BadRequestException("Missing name or key")
            }

            if (iconPath != null) {
                val assetPath = "icons/$iconPath"
                val opened = try {
                    withContext(Dispatchers.IO) { context.assets.open(assetPath) }
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Exception) {
                    null
                }
                if (opened != null) {
                    val contentType = resolveContentType(iconPath)
                    call.response.header(HttpHeaders.CacheControl, "public, max-age=86400")
                    call.response.header(HttpHeaders.ContentType, contentType.toString())
                    try {
                        call.respondOutputStream(contentType) {
                            withContext(Dispatchers.IO) {
                                opened.use { it.copyTo(this@respondOutputStream) }
                            }
                        }
                    } catch (t: Throwable) {
                        withContext(NonCancellable + Dispatchers.IO) {
                            runCatching { opened.close() }
                        }
                        throw t
                    }
                    return@get
                }
            }

            call.response.header(HttpHeaders.CacheControl, "public, max-age=3600")
            if (call.request.queryParameters["fallback"] == "none") {
                call.respond(HttpStatusCode.NoContent)
                return@get
            }
            call.respondText(
                text = buildFallbackSvg(name ?: key ?: "A"),
                contentType = ContentType.Image.SVG,
            )
        }
    }
}

private fun resolveContentType(path: String): ContentType {
    return when (path.substringAfterLast('.').lowercase()) {
        "svg" -> ContentType.Image.SVG
        "png" -> ContentType.Image.PNG
        "jpg", "jpeg" -> ContentType.Image.JPEG
        "webp" -> ContentType("image", "webp")
        else -> ContentType.Application.OctetStream
    }
}

private fun buildFallbackSvg(name: String): String {
    val text = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "A"
    val escapedText = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    return """
        <svg xmlns="http://www.w3.org/2000/svg" width="64" height="64" viewBox="0 0 64 64">
          <rect x="0" y="0" width="64" height="64" rx="32" fill="#E9EAEE"/>
          <text x="32" y="36" font-family="system-ui, sans-serif" font-size="24" font-weight="600" text-anchor="middle" fill="#4E5969">$escapedText</text>
        </svg>
    """.trimIndent()
}
