package me.rerere.rikkihub.data.distill

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkihub.data.files.FileUtils
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Base64
import kotlin.uuid.Uuid

/** The portable schema deliberately has no fields for local identities, originals or model settings. */
@Serializable
internal data class DistillStyleFile(
    val format: String,
    val version: Int,
    val name: String,
    val blocks: List<Block>,
    val summary: String = "",
    val tags: List<String> = emptyList(),
    val sourceMeta: List<DistillSourceAttribution> = emptyList(),
    val outputFormat: DistillOutputFormat = DistillOutputFormat(),
    val cover: String? = null,
    val samples: List<Sample> = emptyList(),
) {
    @Serializable
    data class Block(
        val title: String,
        val content: String,
        val key: String? = null,
        val enabled: Boolean = true,
        val formatOverride: DistillBlockFormatOverride? = null,
    )

    @Serializable
    data class Sample(
        val title: String = "",
        val text: String,
        val isDefault: Boolean = false,
    )

    fun coverBytes(): ByteArray? = cover?.let { data ->
        val comma = data.indexOf(',')
        require(comma > 0)
        require(data.substring(0, comma).lowercase() in imagePrefixes)
        val bytes = Base64.getDecoder().decode(data.substring(comma + 1))
        require(bytes.isNotEmpty())
        require(FileUtils.validateImageBytes(bytes) != null || isIsoBmffImage(bytes))
        bytes
    }

    companion object {
        private val imagePrefixes = setOf("png", "jpeg", "jpg", "gif", "webp", "heic", "heif", "avif")
            .mapTo(hashSetOf()) { "data:image/$it;base64" }
        private val isoBmffBrands = setOf(
            "heic", "heix", "heim", "heis", "hevc", "hevx", "hevm", "hevs",
            "mif1", "msf1", "heif", "avif", "avis",
        )

        private fun isIsoBmffImage(bytes: ByteArray): Boolean {
            if (bytes.size < 12) return false
            if (bytes[4] != 'f'.code.toByte() || bytes[5] != 't'.code.toByte() ||
                bytes[6] != 'y'.code.toByte() || bytes[7] != 'p'.code.toByte()
            ) return false
            val boxSize = ((bytes[0].toLong() and 0xFFL) shl 24) or
                ((bytes[1].toLong() and 0xFFL) shl 16) or
                ((bytes[2].toLong() and 0xFFL) shl 8) or
                (bytes[3].toLong() and 0xFFL)
            if (boxSize != 1L && (boxSize < 12L || boxSize > bytes.size.toLong())) return false
            return String(bytes, 8, 4, Charsets.US_ASCII) in isoBmffBrands
        }
    }
}

@Serializable
internal data class DistillStyleFilePreview(
    val document: DistillStyleFile,
    val textOnly: Boolean,
)

@Serializable
internal data class DistillStyleExport(
    val fileName: String,
    val document: DistillStyleFile? = null,
    val markdown: String? = null,
    val index: String = "",
) {
    fun contents(): String = if (markdown != null) markdown + index else styleFileJson.encodeToString(requireNotNull(document))
}

@Serializable
internal data class DistillStyleImport(
    val operationId: String,
    val preview: DistillStyleFilePreview,
    val targetId: String? = null,
    val baseRevision: Long? = null,
)

private val styleFileJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    coerceInputValues = true
}

internal class DistillStyleFiles(
    private val repository: DistillRepository,
    private val covers: DistillCoverStore,
    private val loadSamples: suspend (String) -> List<DistillReadingSample> = { emptyList() },
) {
    class NewerVersion : IllegalArgumentException()
    class EmptyExport : IllegalArgumentException()
    class StaleStyle : IllegalStateException()
    class WrongFileType(val detectedFormat: String) : IllegalArgumentException()

    suspend fun export(
        styleId: String,
        complete: Boolean,
        blockId: String? = null,
        includeSamples: Boolean = false,
        sampleIds: Set<String>? = null,
    ): DistillStyleExport =
        withContext(Dispatchers.IO) {
            val style = repository.getStyleDetail(styleId, includeSourceText = false) ?: throw StaleStyle()
            val format = style.outputFormat ?: style.templateSnapshot?.outputFormat ?: repository.getConfig().defaultOutputFormat
            val baseTitle = style.name.ifBlank { "style" }
            val name = DistillMarkdownService.buildExportFileName(baseTitle, DistillMarkdownScope.ALL)
            if (complete) {
                val cover = covers.readCoverBytes(style.coverId)?.let {
                    "data:${it.mimeType};base64," + Base64.getEncoder().encodeToString(it.bytes)
                }
                val samples = if (includeSamples) {
                    val active = try {
                        loadSamples(styleId).filterNot { it.deleted }
                    } catch (failure: TrialFailure) {
                        if (failure.code == DistillErrorCodes.STYLE_NOT_FOUND) throw StaleStyle()
                        throw failure
                    }
                    val chosen = if (sampleIds == null) active else active.filter { it.id in sampleIds }
                    normalizeSamples(chosen.map { DistillStyleFile.Sample(it.title, it.text, it.isDefault) })
                } else {
                    emptyList()
                }
                return@withContext DistillStyleExport(
                    fileName = name.removeSuffix(".md") + ".rikkistyle.json",
                    document = DistillStyleFile(
                        format = FORMAT,
                        version = VERSION,
                        name = style.name,
                        summary = style.summary,
                        sourceMeta = style.sourceMeta,
                        tags = style.tags,
                        cover = cover,
                        outputFormat = format,
                        blocks = style.blocks.map {
                            DistillStyleFile.Block(it.title, it.content, it.key, it.enabled, it.formatOverride)
                        },
                        samples = samples,
                    ),
                )
            }

            val targetBlockId = blockId?.takeIf { it.isNotBlank() }
            val blocks = style.blocks.filter { targetBlockId == null || targetBlockId == it.id }
            if (targetBlockId != null && blocks.isEmpty()) throw StaleStyle()
            val exportName = if (targetBlockId != null && blocks.first().title.isNotBlank()) {
                DistillMarkdownService.buildExportFileName("$baseTitle-${blocks.first().title}", DistillMarkdownScope.ALL)
            } else {
                name
            }
            val preview = DistillFormatRenderer.renderAssistantPreview(
                blocks.map { it.toFormatInput() }, format, includeDisabled = targetBlockId != null,
            )
            if (preview.entries.isEmpty()) throw EmptyExport()
            // A heading may be hidden, inline, repeated, or part of the text itself. An invisible
            // position index preserves these boundaries without embedding the unformatted draft.
            val byId = blocks.associateBy { it.id }
            var end = 0
            val sections = preview.entries.map { entry ->
                val resolved = format.resolveForBlock(byId.getValue(entry.blockId).formatOverride)
                val body = DistillFormatRenderer.formatBody(entry.rawContent, resolved)
                end += entry.renderedContent.length
                val heading = entry.renderedContent.dropLast(body.length)
                val title = entry.title.takeIf { it.isNotEmpty() && it in heading }
                val section = Section(title, entry.blockKey?.takeIf { title != null }, end - body.length, end)
                end += preview.blockSeparator.length
                section
            }
            val plain = splitText(preview.combinedText, "")
            val reversible = plain.size == sections.size && plain.indices.all { i ->
                val section = sections[i]
                val block = plain[i]
                block.key == section.key && block.title == section.title.orEmpty() &&
                    block.content == preview.combinedText.substring(section.start, section.end)
            }
            if (reversible) {
                return@withContext DistillStyleExport(exportName, markdown = preview.combinedText)
            }
            val index = Index(DistillEntityCodec.sha256Hex(preview.combinedText), sections)
            val encoded = Base64.getEncoder().encodeToString(styleFileJson.encodeToString(index).encodeToByteArray())
            DistillStyleExport(exportName, markdown = preview.combinedText, index = "$FOOTER$encoded -->")
        }

    suspend fun apply(request: DistillStyleImport): String = withContext(Dispatchers.IO) {
        require(request.operationId.isNotBlank())
        require((request.targetId == null) == (request.baseRevision == null))
        val file = request.preview.document
        require(file.format == FORMAT && file.version == VERSION)
        val normalizedSamples = if (request.preview.textOnly) emptyList() else normalizeSamples(file.samples)
        val normalizedRequest = if (normalizedSamples == file.samples) {
            request
        } else {
            request.copy(preview = request.preview.copy(document = file.copy(samples = normalizedSamples)))
        }
        val hash = DistillEntityCodec.sha256Hex(styleFileJson.encodeToString(normalizedRequest))
        val owner = "style-import:${Uuid.random()}"
        try {
            val cover = if (normalizedRequest.preview.textOnly) null else file.coverBytes()?.let { covers.saveCoverFromBytes(it, owner) }
            repository.importStyleFile(normalizedRequest, hash, cover?.coverId)
        } finally {
            covers.releaseRetained(owner)
        }
    }

    @Serializable
    private data class Section(val title: String?, val key: String?, val start: Int, val end: Int)

    @Serializable
    private data class Index(val hash: String, val sections: List<Section>)

    companion object {
        const val MAX_FILE_BYTES = 20 * 1024 * 1024
        internal const val FORMAT = "rikkihub.style"
        private const val VERSION = 1
        internal const val FOOTER_MARKER = "<!-- rikkihub-style-v1 "
        private const val FOOTER = "\n\n$FOOTER_MARKER"
        private val heading = Regex("""^#{1,6}[ \t]+""")
        private val number = Regex("""^[0-9]+[.、:：)）][ \t]*""")
        private val GB18030: Charset = Charset.forName("GB18030")
        private val BIG5: Charset = Charset.forName("Big5")
        private val COMMON_CJK = (
            "的一是不了在人有我他这个们中来上大为和国地到以说时要就出会可也你对生能而子那得于着下自之年过发后作里" +
                "這個們來為國說時會對於著過發後裡麼没沒道看起她都好去还還文风句段写对白描写叙述"
            ).toHashSet()

        /**
         * Decodes imported style file bytes with UTF-8 priority and transparent fallback for legacy
         * Chinese encodings (GB18030/GBK, Big5) and UTF-16LE/BE. Rejects binary payloads.
         */
        fun decodeTextBytes(bytes: ByteArray): String {
            require(bytes.isNotEmpty() && bytes.size <= MAX_FILE_BYTES)
            detectBomCharset(bytes)?.let { bomCharset ->
                return decodeStrictOrNull(bytes, bomCharset)
                    ?.removePrefix("\uFEFF")
                    ?: throw IllegalArgumentException("Invalid encoded text")
            }
            detectUnmarkedUtf16(bytes)?.let { utf16 ->
                val decoded = decodeStrictOrNull(bytes, utf16)
                if (decoded != null && '\u0000' !in decoded) return decoded
            }
            val headLen = minOf(bytes.size, 2048)
            var nulls = 0
            for (i in 0 until headLen) {
                if (bytes[i].toInt() == 0) nulls++
            }
            require(nulls <= headLen / 50) { "Binary file" }
            decodeStrictOrNull(bytes, Charsets.UTF_8)?.let { return it }
            val candidates = listOf(GB18030, BIG5, Charsets.UTF_16LE, Charsets.UTF_16BE)
            val strictBest = candidates
                .mapNotNull { cs -> decodeStrictOrNull(bytes, cs)?.let { text -> text to scoreDecodedText(text) } }
                .maxByOrNull { it.second }
            // 只断了一两个字节的 UTF-8 文件，按 UTF-16 硬解往往也不报错，但读出来全是乱码。
            val utf8 = decodeLenient(bytes, Charsets.UTF_8)
            if (scoreDecodedText(utf8) > (strictBest?.second ?: 0.0) &&
                utf8.count { it == '\uFFFD' } * 50 <= utf8.length
            ) return utf8
            if (strictBest != null && strictBest.second >= 0.0) {
                return strictBest.first
            }
            val sample = if (bytes.size > 256 * 1024) bytes.copyOf(256 * 1024) else bytes
            val fallbackCharset = candidates.maxBy { cs -> scoreDecodedText(decodeLenient(sample, cs)) }
            val fallbackText = decodeLenient(bytes, fallbackCharset)
            val replacements = fallbackText.count { it == '\uFFFD' }
            require(fallbackText.isNotBlank() && replacements * 50 <= fallbackText.length) {
                "Unsupported text encoding"
            }
            return fallbackText
        }

        private fun detectBomCharset(bytes: ByteArray): Charset? {
            fun at(index: Int) = bytes.getOrElse(index) { 0 }.toInt() and 0xFF
            return when {
                bytes.size >= 3 && at(0) == 0xEF && at(1) == 0xBB && at(2) == 0xBF -> Charsets.UTF_8
                bytes.size >= 2 && at(0) == 0xFF && at(1) == 0xFE -> Charsets.UTF_16LE
                bytes.size >= 2 && at(0) == 0xFE && at(1) == 0xFF -> Charsets.UTF_16BE
                else -> null
            }
        }

        private fun detectUnmarkedUtf16(bytes: ByteArray): Charset? {
            val sampleLen = minOf(bytes.size, 64 * 1024) and 1.inv()
            if (sampleLen < 4) return null
            var hasZero = false
            for (i in 0 until sampleLen) {
                if (bytes[i].toInt() == 0) {
                    hasZero = true
                    break
                }
            }
            if (!hasZero) return null
            val sample = bytes.copyOf(sampleLen)
            val best = listOf(Charsets.UTF_16LE, Charsets.UTF_16BE).map { cs ->
                val text = String(sample, cs)
                val plausible = text.count {
                    it in ' '..'~' || it == '\n' || it == '\r' || it == '\t' ||
                        it in COMMON_CJK || it in "，。、“”！？：；（）"
                }.toDouble() / text.length.coerceAtLeast(1)
                cs to plausible
            }.maxBy { it.second }
            return best.first.takeIf { best.second >= 0.2 }
        }

        private fun decodeLenient(bytes: ByteArray, charset: Charset): String =
            charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
                .decode(ByteBuffer.wrap(bytes))
                .toString()

        private fun decodeStrictOrNull(bytes: ByteArray, charset: Charset): String? = try {
            charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }

        private fun scoreDecodedText(text: String): Double {
            var common = 0
            var broken = 0
            var wide = 0
            for (ch in text) {
                if (ch == '\uFFFD') broken++
                if (ch.code >= 0x80) {
                    wide++
                    if (ch in COMMON_CJK) common++
                }
            }
            return if (wide == 0) {
                if (broken == 0) 0.1 else -broken.toDouble()
            } else {
                (common - broken * 2.0) / wide
            }
        }

        private fun normalizeSamples(samples: List<DistillStyleFile.Sample>): List<DistillStyleFile.Sample> {
            var defaultAssigned = false
            return samples.map { sample ->
                require(sample.text.isNotBlank())
                val isDefault = sample.isDefault && !defaultAssigned
                if (isDefault) defaultAssigned = true
                sample.copy(isDefault = isDefault)
            }
        }

        fun preview(fileName: String, text: String, unassigned: String): DistillStyleFilePreview {
            require(text.length <= MAX_FILE_BYTES && text.toByteArray(Charsets.UTF_8).size <= MAX_FILE_BYTES)
            val raw = text.removePrefix("\uFEFF")
            require(raw.isNotBlank() && '\u0000' !in raw)
            val trimmed = raw.trimStart()
            val parsedJsonObject = if (trimmed.startsWith("{")) {
                runCatching { styleFileJson.parseToJsonElement(raw).jsonObject }.getOrNull()
            } else {
                null
            }
            val detectedFormat = (parsedJsonObject?.get("format") as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
            if (detectedFormat == DistillTemplateFiles.FORMAT || detectedFormat == DistillRecipeFiles.FORMAT) {
                throw WrongFileType(detectedFormat)
            }
            if (fileName.endsWith(".json", true) || trimmed.startsWith("{") && raw.contains(FORMAT) ||
                detectedFormat?.startsWith("rikkihub.") == true
            ) {
                val tree = parsedJsonObject ?: styleFileJson.parseToJsonElement(raw).jsonObject
                val formatEl = tree["format"] as? JsonPrimitive
                if (formatEl?.isString == true &&
                    (formatEl.content == DistillTemplateFiles.FORMAT || formatEl.content == DistillRecipeFiles.FORMAT)
                ) {
                    throw WrongFileType(formatEl.content)
                }
                require(formatEl?.isString == true && formatEl.content == FORMAT)
                val versionEl = tree["version"] as? JsonPrimitive
                require(versionEl != null && !versionEl.isString)
                val version = requireNotNull(versionEl.content.toLongOrNull())
                if (version > VERSION) throw NewerVersion()
                require(version == VERSION.toLong())
                val nameEl = tree["name"] as? JsonPrimitive
                require(nameEl?.isString == true)
                require(tree["blocks"] is JsonArray)
                val samplesEl = tree["samples"]
                if (samplesEl != null && samplesEl !is JsonNull) {
                    require(samplesEl is JsonArray)
                }
                val decoded = styleFileJson.decodeFromJsonElement(DistillStyleFile.serializer(), tree)
                val file = decoded.copy(
                    blocks = decoded.blocks.map { block ->
                        block.copy(key = block.key?.takeIf(DistillBlockKey::isBuiltIn))
                    },
                    samples = normalizeSamples(decoded.samples),
                )
                file.coverBytes()
                return DistillStyleFilePreview(file, textOnly = false)
            }
            val markerStart = raw.lastIndexOf(FOOTER_MARKER)
            val footerStart = when {
                markerStart >= 4 && raw.regionMatches(markerStart - 4, "\r\n\r\n", 0, 4) -> markerStart - 4
                markerStart >= 2 && raw.regionMatches(markerStart - 2, "\n\n", 0, 2) -> markerStart - 2
                else -> -1
            }
            val hasIndex = footerStart >= 0 && raw.trimEnd().endsWith(" -->")
            val body = if (hasIndex) raw.substring(0, footerStart) else raw
            val index = if (hasIndex) runCatching {
                val encoded = raw.substring(markerStart + FOOTER_MARKER.length).trimEnd().removeSuffix(" -->")
                val json = Base64.getDecoder().decode(encoded).decodeToString()
                styleFileJson.decodeFromString<Index>(json)
            }.getOrNull() else null
            val matchedBody = when {
                index == null -> null
                index.hash == DistillEntityCodec.sha256Hex(body) -> body
                '\r' in body -> body.replace("\r\n", "\n").takeIf { index.hash == DistillEntityCodec.sha256Hex(it) }
                else -> null
            }
            val blocks = if (index != null && matchedBody != null) {
                var previousEnd = 0
                index.sections.map {
                    require(it.start in previousEnd..matchedBody.length && it.end in it.start..matchedBody.length)
                    previousEnd = it.end
                    DistillStyleFile.Block(
                        title = it.title ?: unassigned,
                        content = matchedBody.substring(it.start, it.end),
                        key = it.key?.takeIf(DistillBlockKey::isBuiltIn),
                    )
                }
            } else {
                splitText(if (index == null) raw else body, unassigned)
            }
            require(blocks.isNotEmpty())
            return DistillStyleFilePreview(
                document = DistillStyleFile(FORMAT, VERSION, fileName.substringBeforeLast('.'), blocks),
                textOnly = true,
            )
        }

        private fun normalizeLabel(raw: String): String =
            raw.trim().removeSurrounding("**").removeSurrounding("【", "】")
                .replaceFirst(number, "").trim().trimEnd(':', '：')

        // Free-form files have no template order. A heading number alone cannot identify a block.
        private fun splitText(text: String, unassigned: String): List<DistillStyleFile.Block> = buildList {
            val titles = DistillBlockKey.BUILT_IN_TITLES.entries.associate { (key, title) -> title to key }
            var start = 0
            var key: String? = null
            var level = 0
            var fence: String? = null
            fun flush(end: Int) {
                val raw = text.substring(start, end)
                if (key == null && raw.isBlank()) return
                val content = if (end == text.length) {
                    raw
                } else {
                    when {
                        raw.endsWith("\r\n\r\n") -> raw.dropLast(4)
                        raw.endsWith("\n\n") -> raw.dropLast(2)
                        raw.endsWith("\r\n") -> raw.dropLast(2)
                        raw.endsWith("\n") -> raw.dropLast(1)
                        else -> raw
                    }
                }
                add(DistillStyleFile.Block(key?.let(DistillBlockKey::defaultTitle) ?: unassigned, content, key))
            }
            var cursor = 0
            while (cursor < text.length) {
                val end = text.indexOf('\n', cursor).let { if (it < 0) text.length else it + 1 }
                val rawLine = text.substring(cursor, end)
                val line = rawLine.trim()
                val previous = cursor
                cursor = end
                if (line.startsWith("```") || line.startsWith("~~~")) {
                    if (fence == null) fence = line.take(3) else if (line.startsWith(fence)) fence = null
                    continue
                }
                if (fence != null) continue
                val header = heading.find(line)?.value.orEmpty()
                val depth = header.trimEnd().length
                val afterHeader = line.removePrefix(header)
                var next = titles[normalizeLabel(afterHeader)]
                var nextStart: Int? = null
                if (next == null) {
                    val colonRel = afterHeader.indexOfFirst { it == '：' || it == ':' }
                    if (colonRel > 0 && colonRel < afterHeader.lastIndex) {
                        val prefix = afterHeader.substring(0, colonRel).trim()
                        val explicitMarkup = depth > 0 ||
                            (prefix.startsWith("**") && prefix.endsWith("**")) ||
                            (prefix.startsWith("【") && prefix.endsWith("】"))
                        if (explicitMarkup || level == 0) {
                            val candidate = titles[normalizeLabel(prefix)]
                            if (candidate != null) {
                                val leadingWs = rawLine.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
                                val colonPos = previous + leadingWs + header.length + colonRel
                                next = candidate
                                nextStart = colonPos + 1
                            }
                        }
                    }
                }
                if (next == null && (depth == 0 || key == null || (level != 0 && depth > level))) continue
                flush(previous)
                key = next
                level = depth
                start = when {
                    next == null -> previous
                    nextStart != null -> nextStart
                    text.startsWith("\r\n", end) -> end + 2
                    text.startsWith("\n", end) -> end + 1
                    else -> end
                }
            }
            flush(text.length)
        }
    }
}
