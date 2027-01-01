package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.rerere.document.book.BookReadException
import me.rerere.document.book.BookReadFailure
import me.rerere.rikkihub.data.distill.ForgeBookCache
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.CodedApiException

@Serializable
private data class ForgeBookCharsetRequest(val charset: String)

@Serializable
private data class ForgeBookDeleteResponse(val deleted: Boolean)

internal fun Route.forgeBookRoutes(books: ForgeBookCache) {
    post("/forge-books") {
        var charset = call.request.queryParameters["charset"]?.trim()?.takeIf { it.isNotEmpty() }
        val multipart = call.receiveMultipart(formFieldLimit = Long.MAX_VALUE)
        while (true) {
            val part = multipart.readPart() ?: throw BadRequestException("Missing book file")
            try {
                when (part) {
                    is PartData.FormItem -> {
                        if (part.name == "charset") {
                            charset = part.value.trim().takeIf { it.isNotEmpty() }
                        }
                    }
                    is PartData.FileItem -> {
                        val safeFileName = ForgeBookCache.sanitizeFileName(part.originalFileName.orEmpty())
                        val parsed = forgeBookReading {
                            try {
                                withContext(Dispatchers.IO) {
                                    part.provider().toInputStream().use { input ->
                                        books.import(
                                            fileName = safeFileName,
                                            input = input,
                                            charset = charset,
                                        )
                                    }
                                }
                            } catch (_: IllegalArgumentException) {
                                throw BadRequestException("Invalid book import request")
                            }
                        }
                        call.respond(HttpStatusCode.Created, parsed)
                        return@post
                    }
                    else -> Unit
                }
            } finally {
                part.dispose()
            }
        }
    }

    post("/forge-books/{token}/charset") {
        val token = call.parameters["token"]?.takeIf { ForgeBookCache.isValidToken(it) }
            ?: throw BadRequestException("Invalid book token")
        val request = call.receive<ForgeBookCharsetRequest>()
        val updated = forgeBookReading {
            try {
                books.redecode(token, request.charset.trim())
            } catch (_: IllegalArgumentException) {
                throw BadRequestException("Unsupported charset")
            }
        } ?: throw CodedApiException(
            status = HttpStatusCode.NotFound,
            errorCode = "forge_book_not_found",
            message = "Temporary book cache expired",
        )
        call.respond(HttpStatusCode.OK, updated)
    }

    get("/forge-books/{token}/text") {
        val token = call.parameters["token"]?.takeIf { ForgeBookCache.isValidToken(it) }
            ?: throw BadRequestException("Invalid book token")
        val start = call.request.queryParameters["start"]?.toIntOrNull()?.takeIf { it >= 0 }
            ?: throw BadRequestException("Invalid start")
        val end = call.request.queryParameters["end"]?.toIntOrNull()
            ?.takeIf { it >= start && it - start <= ForgeBookCache.MAX_SLICE_CHARS }
            ?: throw BadRequestException("Invalid end")
        val slice = withContext(Dispatchers.IO) { books.readSlice(token, start, end) }
            ?: throw CodedApiException(
                status = HttpStatusCode.NotFound,
                errorCode = "forge_book_not_found",
                message = "Temporary book cache expired",
            )
        call.respond(HttpStatusCode.OK, slice)
    }

    post("/forge-books/{token}/delete") {
        val token = call.parameters["token"]?.takeIf { ForgeBookCache.isValidToken(it) }
            ?: throw BadRequestException("Invalid book token")
        withContext(Dispatchers.IO) { books.delete(token) }
        call.respond(HttpStatusCode.OK, ForgeBookDeleteResponse(deleted = true))
    }
}

private inline fun <T> forgeBookReading(block: () -> T): T = try {
    block()
} catch (error: BookReadException) {
    val errorCode = when (error.failure) {
        BookReadFailure.UNSUPPORTED -> "book_unsupported"
        BookReadFailure.ENCRYPTED -> "book_encrypted"
        BookReadFailure.TOO_LARGE -> "book_too_large"
        BookReadFailure.DAMAGED -> "book_damaged"
        BookReadFailure.EMPTY -> if (error.detail == ForgeBookCache.DETAIL_PDF_SCAN_ONLY) {
            "book_pdf_scan_only"
        } else {
            "book_empty"
        }
    }
    throw CodedApiException(
        status = HttpStatusCode.UnprocessableEntity,
        errorCode = errorCode,
        message = "Cannot read this book",
    )
}
