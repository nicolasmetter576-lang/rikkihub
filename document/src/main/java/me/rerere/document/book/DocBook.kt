package me.rerere.document.book

import me.rerere.document.DocErrorKind
import me.rerere.document.DocParseException
import me.rerere.document.LegacyOfficeFormat
import java.io.File

private const val MAX_BOOK_DOC_FILE_BYTES = 128L * 1024 * 1024
private const val MAX_BOOK_DOC_CHARS = 10_000_000

/**
 * Reads a legacy Word 97-2003 `.doc` book using the shared [LegacyOfficeFormat] / `DocParser` engine,
 * keeping chat attachment limits untouched while supporting multi-million-character novels with
 * bounded memory.
 */
internal fun readDocBook(file: File): BookText {
    val text = try {
        LegacyOfficeFormat.readDocForBook(file, MAX_BOOK_DOC_FILE_BYTES, MAX_BOOK_DOC_CHARS)
    } catch (error: DocParseException) {
        val failure = when (error.kind) {
            DocErrorKind.ENCRYPTED -> BookReadFailure.ENCRYPTED
            DocErrorKind.UNSUPPORTED -> BookReadFailure.UNSUPPORTED
            DocErrorKind.TOO_LARGE -> BookReadFailure.TOO_LARGE
            DocErrorKind.DAMAGED -> BookReadFailure.DAMAGED
            DocErrorKind.EMPTY -> BookReadFailure.EMPTY
        }
        throw BookReadException(failure, error.cause ?: error, error.detail)
    }
    return finishBook(
        format = BookFormat.DOC,
        text = text,
        marks = chapterMarks(text),
    )
}
