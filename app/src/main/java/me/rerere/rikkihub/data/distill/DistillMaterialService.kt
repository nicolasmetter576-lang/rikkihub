package me.rerere.rikkihub.data.distill

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import me.rerere.document.book.BookIssueKind
import me.rerere.document.book.BookReader
import me.rerere.document.book.BookSection
import me.rerere.document.book.BookSectionKind
import me.rerere.document.book.BookText
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.tavern.token.TokenCounter
import java.io.File
import java.io.InputStream
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

/** The text a job sends for an active material, tied to the revision it was read from. */
data class DistillMaterialSource(
    val materialId: String,
    val revision: Long,
    val title: String,
    /** Null when the text file is gone. */
    val text: String?,
    /** True when part of the book was left out. */
    val isExcerpt: Boolean,
    val textFile: String,
    val sections: List<DistillMaterialSection>,
)

/** Imports books and keeps their contents, selection and files consistent for phone and web. */
class DistillMaterialService(
    private val database: AppDatabase,
    private val store: DistillMaterialStore,
    private val importDirectory: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val dao: DistillDao get() = database.distillDao()

    /** Every section change also updates its material row, so watching the rows is enough. */
    fun observe(styleId: String): Flow<List<DistillMaterial>> = dao.observeMaterials(styleId)
        .map { list(styleId) }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    suspend fun list(styleId: String): List<DistillMaterial> = withContext(Dispatchers.IO) {
        database.withTransaction { dao.listMaterials(styleId).map { load(it) } }
    }

    /**
     * Reads [input] and makes the result the active material of the style.
     * [materialId] is chosen by the caller, so repeating an import returns the first result.
     *
     * @throws me.rerere.document.book.BookReadException when the file cannot be used
     * @return null when the style does not exist
     */
    suspend fun import(
        styleId: String,
        materialId: String,
        fileName: String,
        input: InputStream,
    ): DistillMaterial? = withContext(Dispatchers.IO) {
        Uuid.parse(materialId)
        dao.getMaterial(materialId)?.let { existing ->
            require(existing.styleId == styleId) { "Material belongs to another style" }
            return@withContext load(existing)
        }
        importDirectory.mkdirs()
        val upload = File.createTempFile("material-", ".tmp", importDirectory)
        try {
            upload.outputStream().use { output -> copy(input, output) }
            val book = BookReader.read(upload, fileName)
            currentCoroutineContext().ensureActive()
            val sections = toSections(book)
            store.exclusive {
                val textFile = store.publishText(book.text)
                val originalFile = book.charset?.let { store.publishOriginal(upload) }
                database.withTransaction {
                    if (dao.getStyle(styleId)?.takeIf { it.deletedAt == null } == null) return@withTransaction null
                    dao.getMaterial(materialId)?.let { return@withTransaction load(it) }
                    val now = clock()
                    dao.deactivateMaterials(styleId, now)
                    val entity = DistillMaterialEntity(
                        id = materialId,
                        styleId = styleId,
                        title = book.title,
                        author = book.author,
                        fileName = fileName,
                        format = book.format.name.lowercase(),
                        charset = book.charset,
                        textFile = textFile,
                        originalFile = originalFile,
                        charLength = book.text.length,
                        orderIndex = dao.nextMaterialOrder(styleId),
                        issuesJson = encodeIssues(book),
                        createdAt = now,
                        updatedAt = now,
                    )
                    dao.insertMaterial(entity)
                    writeSections(materialId, sections)
                    load(entity)
                }
            }
        } finally {
            upload.delete()
        }
    }

    suspend fun edit(materialId: String, baseRevision: Long, edit: DistillMaterialEdit): DistillMaterialResult =
        withContext(Dispatchers.IO) {
            changing(materialId, baseRevision) { row ->
                val sections = dao.listMaterialSections(materialId).map { it.section }
                when (edit) {
                    is DistillMaterialEdit.Rename -> row.copy(title = edit.title.trim().ifEmpty { row.title })
                    is DistillMaterialEdit.Select -> {
                        val chosen = edit.sections.toSet()
                        writeSections(materialId, sections.mapIndexed { index, it -> it.copy(selected = index in chosen) })
                        row
                    }
                    is DistillMaterialEdit.RenameSection -> {
                        writeSections(
                            materialId,
                            sections.mapIndexed { index, it ->
                                if (index == edit.section) it.copy(title = edit.title.trim()) else it
                            },
                        )
                        row
                    }
                    is DistillMaterialEdit.Split -> {
                        val index = sections.indexOfFirst { edit.offset > it.start && edit.offset < it.end }
                        require(index >= 0) { "Split position is not inside a section" }
                        val old = sections[index]
                        val text = requireNotNull(read(row, old.start, old.end)) { "Material text is unavailable" }
                        val cut = DistillEditing.snapSurrogateOffset(text, edit.offset - old.start)
                        require(cut in 1 until text.length) { "Split position is not inside a section" }
                        val parts = listOf(
                            describe(text.substring(0, cut), old.copy(end = old.start + cut)),
                            describe(text.substring(cut), old.copy(title = edit.title.trim(), start = old.start + cut)),
                        )
                        writeSections(materialId, sections.take(index) + parts + sections.drop(index + 1))
                        row
                    }
                    is DistillMaterialEdit.MergeUp -> {
                        require(edit.section in 1..sections.lastIndex) { "Section cannot be merged" }
                        val first = sections[edit.section - 1]
                        val second = sections[edit.section]
                        val merged = first.copy(
                            end = second.end,
                            tokens = first.tokens + second.tokens,
                            preview = first.preview.ifEmpty { second.preview },
                            supplement = first.supplement && second.supplement,
                            // Text the user left out must not come back through a merge.
                            selected = first.selected && second.selected,
                        )
                        writeSections(
                            materialId,
                            sections.take(edit.section - 1) + merged + sections.drop(edit.section + 1),
                        )
                        row
                    }
                }
            }
        }

    /** Decodes the original file again. Contents and selection start over, because every position may move. */
    suspend fun changeCharset(materialId: String, baseRevision: Long, charset: String): DistillMaterialResult =
        withContext(Dispatchers.IO) {
            require(charset in BookReader.CHARSETS) { "Unsupported charset" }
            val row = dao.getMaterial(materialId) ?: return@withContext DistillMaterialResult.NotFound
            val original = store.resolve(row.originalFile) ?: return@withContext DistillMaterialResult.NotFound
            val book = BookReader.read(original, row.fileName, charset)
            val sections = toSections(book)
            store.exclusive {
                val textFile = store.publishText(book.text)
                changing(materialId, baseRevision) { current ->
                    writeSections(materialId, sections)
                    current.copy(
                        charset = book.charset,
                        textFile = textFile,
                        charLength = book.text.length,
                        issuesJson = encodeIssues(book),
                    )
                }
            }
        }

    /** Makes one material the source of the style, or returns to the pasted text when null. */
    suspend fun activate(styleId: String, materialId: String?): List<DistillMaterial> = withContext(Dispatchers.IO) {
        database.withTransaction {
            val now = clock()
            dao.deactivateMaterials(styleId, now)
            if (materialId != null) dao.activateMaterial(styleId, materialId, now)
            dao.listMaterials(styleId).map { load(it) }
        }
    }

    /** Hides a material; [restore] brings it back until the next app start sweeps it away. */
    suspend fun remove(materialId: String): Boolean = withContext(Dispatchers.IO) {
        dao.setMaterialDeleted(materialId, clock(), clock()) > 0
    }

    suspend fun restore(materialId: String): DistillMaterial? = withContext(Dispatchers.IO) {
        database.withTransaction {
            val row = dao.getDeletedMaterial(materialId) ?: return@withTransaction null
            if (row.active) dao.deactivateMaterials(row.styleId, clock())
            dao.setMaterialDeleted(materialId, null, clock())
            dao.getMaterial(materialId)?.let { load(it) }
        }
    }

    /** Text of `[start, end)`, or null when the material or its file is gone. */
    suspend fun readText(materialId: String, start: Int, end: Int): String? = withContext(Dispatchers.IO) {
        dao.getMaterial(materialId)?.let { read(it, start, end) }
    }

    suspend fun search(materialId: String, query: String): DistillMaterialMatches? = withContext(Dispatchers.IO) {
        val row = dao.getMaterial(materialId) ?: return@withContext null
        val text = read(row, 0, row.charLength) ?: return@withContext null
        val sections = dao.listMaterialSections(materialId).map { it.section }
        val matches = ArrayList<DistillMaterialMatch>()
        var section = 0
        var at = if (query.isBlank()) -1 else text.indexOf(query, ignoreCase = true)
        while (at >= 0 && matches.size < MAX_MATCHES) {
            while (at >= sections[section].end) section++
            val end = at + query.length
            val from = DistillEditing.snapSurrogateOffset(text, maxOf(0, at - SNIPPET_BEFORE))
            val to = DistillEditing.snapSurrogateOffset(text, minOf(text.length, end + SNIPPET_AFTER))
            matches.add(DistillMaterialMatch(section, at, end, text.substring(from, to), at - from))
            at = text.indexOf(query, end, ignoreCase = true)
        }
        DistillMaterialMatches(matches, truncated = at >= 0)
    }

    /** Selected text of the active material, or null when the style uses its pasted text. */
    suspend fun activeSource(styleId: String): DistillMaterialSource? = withContext(Dispatchers.IO) {
        val (row, sections) = database.withTransaction {
            dao.getActiveMaterial(styleId)?.let { it to dao.listMaterialSections(it.id).map { row -> row.section } }
        } ?: return@withContext null
        val ranges = selectedRanges(sections)
        val texts = store.readText(row.textFile, ranges)
        DistillMaterialSource(
            materialId = row.id,
            revision = row.revision,
            title = row.title,
            text = texts?.joinToString("\n\n") { it.trim('\n') },
            isExcerpt = sections.any { !it.selected && !it.supplement && it.end > it.start },
            textFile = row.textFile,
            sections = sections,
        )
    }

    /** Runs once at start: forgets materials removed in an earlier run and deletes unreferenced files. */
    suspend fun cleanUp(canSweepNow: () -> Boolean) = withContext(Dispatchers.IO) {
        importDirectory.listFiles().orEmpty()
            .filter { it.lastModified() < clock() - STALE_IMPORT_MILLIS }
            .forEach { it.delete() }
        if (canSweepNow()) dao.purgeDeletedMaterials()
        store.sweep({ dao.allMaterialFiles().toSet() }, canSweepNow)
    }

    private suspend fun changing(
        materialId: String,
        baseRevision: Long,
        change: suspend (DistillMaterialEntity) -> DistillMaterialEntity,
    ): DistillMaterialResult = database.withTransaction {
        val row = dao.getMaterial(materialId) ?: return@withTransaction DistillMaterialResult.NotFound
        if (row.revision != baseRevision) return@withTransaction DistillMaterialResult.Conflict(load(row))
        val next = change(row).copy(revision = row.revision + 1, updatedAt = clock())
        dao.updateMaterial(next)
        DistillMaterialResult.Updated(load(next))
    }

    private suspend fun writeSections(materialId: String, sections: List<DistillMaterialSection>) {
        dao.deleteMaterialSections(materialId)
        dao.insertMaterialSections(
            sections.mapIndexed { index, section -> DistillMaterialSectionEntity(materialId, index, section) },
        )
    }

    private suspend fun load(row: DistillMaterialEntity): DistillMaterial {
        val sections = dao.listMaterialSections(row.id).map { it.section }
        val starts = sections.mapTo(HashSet()) { it.start }
        return DistillMaterial(
            id = row.id,
            styleId = row.styleId,
            revision = row.revision,
            title = row.title,
            author = row.author,
            fileName = row.fileName,
            format = row.format,
            charset = row.charset,
            charsetChoices = if (store.resolve(row.originalFile) != null) BookReader.CHARSETS else emptyList(),
            charLength = row.charLength,
            active = row.active,
            textAvailable = store.resolve(row.textFile) != null,
            sections = sections,
            issues = JsonInstant.decodeFromString<List<DistillMaterialIssue>>(row.issuesJson)
                // An empty section that was merged away is no longer a problem.
                .filter { it.kind != DistillMaterialIssueKind.EMPTY_SECTION || it.offset in starts },
            createdAt = row.createdAt,
            updatedAt = row.updatedAt,
        )
    }

    private fun read(row: DistillMaterialEntity, start: Int, end: Int): String? =
        store.readText(row.textFile, listOf(DistillTextRange(start, end)))?.single()

    private fun toSections(book: BookText): List<DistillMaterialSection> {
        val tokens = TokenEstimate(book.text)
        return book.sections.map { section -> toSection(book, section, tokens) }
    }

    private fun toSection(book: BookText, section: BookSection, tokens: TokenEstimate): DistillMaterialSection {
        val supplement = section.kind == BookSectionKind.SUPPLEMENT
        return describe(
            text = book.text.substring(section.start, section.end),
            section = DistillMaterialSection(
                title = section.title,
                preview = "",
                level = section.level,
                start = section.start,
                end = section.end,
                tokens = 0,
                supplement = supplement,
                selected = !supplement,
            ),
            tokens = tokens.count(section.start, section.end),
        )
    }

    private fun describe(
        text: String,
        section: DistillMaterialSection,
        tokens: Int = TokenCounter.count(text),
    ): DistillMaterialSection {
        val body = text.trimStart().removePrefix(section.title).trimStart()
        val firstLine = body.substringBefore('\n')
        return section.copy(
            preview = firstLine.substring(0, DistillEditing.snapSurrogateOffset(firstLine, minOf(firstLine.length, PREVIEW_CHARS))),
            tokens = tokens,
        )
    }

    /** Exact for short texts. Counting a whole long novel takes a phone many seconds, so there evenly spread samples set the rate. */
    private class TokenEstimate(private val text: String) {
        private val rate: Double? = if (text.length <= SAMPLED_CHARS) {
            null
        } else {
            val step = text.length / SAMPLES
            val starts = (0 until SAMPLES).map { it * step }
            val tokens = starts.sumOf { TokenCounter.count(text.substring(it, it + SAMPLE_CHARS)) }
            tokens / starts.sumOf { weight(it, it + SAMPLE_CHARS) }
        }

        fun count(start: Int, end: Int): Int =
            if (rate == null) TokenCounter.count(text.substring(start, end)) else (weight(start, end) * rate).roundToInt()

        private fun weight(start: Int, end: Int): Double {
            var wide = 0
            for (index in start until end) if (text[index].code >= 0x2E80) wide++
            return wide + (end - start - wide) * NARROW_CHAR_WEIGHT
        }

        private companion object {
            const val SAMPLES = 100
            const val SAMPLE_CHARS = 1_000
            const val SAMPLED_CHARS = SAMPLES * SAMPLE_CHARS
            const val NARROW_CHAR_WEIGHT = 0.25
        }
    }

    private fun encodeIssues(book: BookText): String = JsonInstant.encodeToString(
        book.issues.map { issue ->
            DistillMaterialIssue(
                kind = when (issue.kind) {
                    BookIssueKind.MISSING_FILE -> DistillMaterialIssueKind.MISSING_FILE
                    BookIssueKind.UNREADABLE -> DistillMaterialIssueKind.UNREADABLE
                    BookIssueKind.EMPTY_SECTION -> DistillMaterialIssueKind.EMPTY_SECTION
                    BookIssueKind.GARBLED -> DistillMaterialIssueKind.GARBLED
                },
                offset = issue.offset,
                detail = issue.detail,
                count = issue.count,
            )
        },
    )

    private suspend fun copy(input: InputStream, output: java.io.OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) return
            output.write(buffer, 0, count)
        }
    }

    companion object {
        private const val MAX_MATCHES = 200
        private const val STALE_IMPORT_MILLIS = 60L * 60 * 1000
        private const val SNIPPET_BEFORE = 20
        private const val SNIPPET_AFTER = 60
        private const val PREVIEW_CHARS = 40

        /** Neighbouring selected sections form one range, so their original spacing survives. */
        internal fun selectedRanges(sections: List<DistillMaterialSection>): List<DistillTextRange> {
            val ranges = ArrayList<DistillTextRange>()
            for (section in sections) {
                if (!section.selected || section.start == section.end) continue
                val last = ranges.lastOrNull()
                if (last != null && last.end == section.start) {
                    ranges[ranges.lastIndex] = DistillTextRange(last.start, section.end)
                } else {
                    ranges.add(DistillTextRange(section.start, section.end))
                }
            }
            return ranges
        }
    }
}
