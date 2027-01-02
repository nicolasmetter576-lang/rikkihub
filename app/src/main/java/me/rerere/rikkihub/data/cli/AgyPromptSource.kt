package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.service.ContextJournal
import okio.ByteString.Companion.decodeBase64
import okio.utf8Size
import java.io.File
import java.util.IdentityHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.Uuid

/** Identifies the user draft substring inside a wrapped prompt so template bytes never count as draft bytes. */
internal data class AgyDraftSlice(
    val messageId: Uuid,
    val start: Int,
    val text: String,
    val part: Int = 0,
)

/** A live prompt owns its profile and cursor. Never reopen a cleaned profile to fill a gap. */
internal class AgyPromptSource(
    private val root: File,
    private val dataDir: File,
    private val scratch: File,
    private val fresh: Boolean,
    private val cursor: AgyProfileStore.Companion.TranscriptCursor?,
    private val conversationId: Uuid?,
    private val allowGlobalArchive: Boolean = false,
    private val transientChannel: TransientChannel? = null,
    private val currentArchiveEpoch: () -> Long? = {
        when {
            conversationId != null -> ContextJournal.archiveEpoch(conversationId)
            allowGlobalArchive -> ContextJournal.globalArchiveEpoch()
            else -> null
        }
    },
    private val inspectDelivery: (
        scratch: File,
        root: File,
        dataDir: File,
        sessionId: String,
        after: Int,
        expected: String,
        trace: List<JsonObject>?,
        allowMissingConversationId: Boolean,
        media: List<String>,
        active: () -> Boolean,
    ) -> AgyGenerationEvidence.Scan? = { s, r, d, sid, after, exp, tr, allowMissing, m, active ->
        AgyArchive.inspectDelivery(s, r, d, sid, after, exp, tr, allowMissing, m, active)
    },
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AgyPromptSource> {
        private val SYSTEM_USER_INPUT_SOURCES = setOf("SYSTEM", "SYSTEM_SDK", "USER_IMPLICIT", "SYSTEM_IMPLICIT")
        private val TERMINAL_STEP_STATUSES = setOf("DONE", "ERROR", "INVALID")
    }

    /** Verified ownership of one transient provider channel inside its active lease window. */
    internal class TransientChannel internal constructor(
        val request: String,
        val sessionId: String,
        val dataDir: File,
        private val isActive: () -> Boolean,
    ) {
        fun matches(providerRequest: String?, actualSessionId: String, actualDataDir: File): Boolean =
            providerRequest != null &&
                isValidRequestUuid(request) &&
                providerRequest == request &&
                Uuid.parseOrNull(sessionId)?.toString() == sessionId &&
                actualSessionId == sessionId &&
                actualDataDir == dataDir &&
                isActive()

        private fun isValidRequestUuid(value: String): Boolean =
            (value.length == 32 && value.all { it in '0'..'9' || it in 'a'..'f' }) ||
                Uuid.parseOrNull(value)?.toString() == value
    }

    // Transient $sid.db inspection requires active local archive authorization for this turn,
    // without persisting archive records into journal.db. Recording off or revocation stops reads
    // immediately while normal protocol execution and viewable originals remain unaffected.
    private val epoch: Long? = currentArchiveEpoch()
    @Volatile private var boundary: AgyProfileStore.Companion.TranscriptCursor? = null
    @Volatile private var transientVerified: Boolean = false
    private var initialWrite = true
    private val reader = Mutex()
    private var observedBoundary: AgyProfileStore.Companion.TranscriptCursor? = null
    private var observedDigest: String? = null
    private var observed: AgyGenerationEvidence.Scan? = null

    private fun authorized(): Boolean {
        val granted = epoch ?: return false
        return currentArchiveEpoch() == granted
    }

    fun isAuthorizedFor(sessionId: String?, providerRequest: String? = null): Boolean {
        if (!authorized()) return false
        val owned = transientChannel ?: return true
        return transientVerified && sessionId != null && owned.matches(providerRequest, sessionId, dataDir)
    }

    private fun clearObserved() {
        observedBoundary = null
        observed = null
        observedDigest = null
    }

    private fun sliceTurnSteps(steps: List<JsonObject>, expected: String, finalRead: Boolean): List<JsonObject>? {
        if (steps.isEmpty()) return null
        var userIndex = -1
        var endIndex = steps.size
        for (i in steps.indices) {
            val step = steps[i]
            val type = step.str("type")
            if (userIndex < 0) {
                when (type) {
                    "USER_INPUT" -> {
                        if (step.str("source") != "USER_EXPLICIT" || step.str("status") != "DONE") return null
                        if (!AgyGenerationEvidence.matchesUserLog(step, expected)) return null
                        userIndex = i
                    }
                    "PLANNER_RESPONSE", "ERROR_MESSAGE", "GENERIC" -> return null
                }
            } else if (type == "USER_INPUT") {
                val src = step.str("source")
                when {
                    src == "USER_EXPLICIT" -> {
                        endIndex = i
                        break
                    }
                    src in SYSTEM_USER_INPUT_SOURCES -> Unit
                    else -> return null
                }
            }
        }
        if (userIndex < 0) return null
        // Preserve leading rows (0 until userIndex) so indices stay aligned with AgyArchive.inspectDelivery's rows.position.
        val turn = steps.subList(0, endIndex)
        if (finalRead && turn.last().str("status") !in TERMINAL_STEP_STATUSES) return null
        return turn
    }

    fun beforeWrite(sessionId: String, providerRequest: String? = null) {
        if (!authorized()) {
            boundary = null
            transientVerified = false
            return
        }
        val owned = transientChannel
        if (owned != null && (!initialWrite || !owned.matches(providerRequest, sessionId, dataDir))) {
            boundary = null
            transientVerified = false
            return
        }
        val first = initialWrite
        initialWrite = false
        boundary = runCatching {
            val live = AgyProfileStore.transcriptCursor(dataDir, sessionId) ?: return@runCatching null
            val ok = when {
                owned != null -> fresh && cursor == null && live.sessionId == sessionId
                first -> (fresh || live.step >= 0) && (cursor == null || cursor == live)
                else -> live.step >= 0
            }
            live.takeIf { ok }
        }.getOrNull()
        transientVerified = owned != null && boundary != null && owned.matches(providerRequest, sessionId, dataDir)
    }

    suspend fun observe(
        expected: String,
        requireEvidence: Boolean,
        sessionId: String? = null,
        providerRequest: String? = null,
        media: List<String> = emptyList(),
        finalRead: Boolean = false,
    ): AgyGenerationEvidence.Scan? = withContext(Dispatchers.IO) {
        val before = boundary ?: return@withContext null
        if (expected.isEmpty() && media.isEmpty()) return@withContext null
        if (sessionId != null && before.sessionId != sessionId) return@withContext null
        val owned = transientChannel
        val owner = coroutineContext
        fun active() = owner.isActive && before === boundary && isAuthorizedFor(sessionId, providerRequest)
        reader.withLock {
            if (!active()) {
                clearObserved()
                return@withLock null
            }
            try {
                val trace = AgyProfileStore.transcriptSince(dataDir, before, singleInput = false)
                val turn = if (trace != null) {
                    sliceTurnSteps(trace.steps, expected, finalRead) ?: return@withLock null
                } else null
                val user = turn?.firstOrNull { it.str("type") == "USER_INPUT" && it.str("source") == "USER_EXPLICIT" }
                // A log clip triggers inspection. It cannot by itself prove clipping in the model's input.
                val inspect = requireEvidence || trace == null || turn.orEmpty().any {
                    it.str("type") == "CHECKPOINT" || it.str("type") == "ERROR_MESSAGE" || it.str("status") == "ERROR"
                } || user != null && ("truncated_fields" in user || AgyGenerationEvidence.hasClipMarker(user.str("content").orEmpty()))
                if (!inspect) return@withLock null
                if (!active()) {
                    clearObserved()
                    return@withLock null
                }
                if (observedBoundary !== before) {
                    observedBoundary = before
                    observed = null
                    observedDigest = null
                }
                if (!finalRead && trace != null && observedDigest == trace.digest) {
                    if (!active()) {
                        clearObserved()
                        return@withLock null
                    }
                    return@withLock observed
                }
                val scan = inspectDelivery(
                    File(scratch, "agy-delivery-${Uuid.random()}"), root, dataDir, before.sessionId,
                    before.step, expected, turn, owned != null, media, ::active,
                )
                if (!active()) {
                    clearObserved()
                    return@withLock null
                }
                val logLastStep = turn?.lastOrNull()?.let { row ->
                    ((row["step_index"] ?: row["stepIndex"]) as? JsonPrimitive)?.intOrNull
                }
                val dbLastStep = scan?.let {
                    it.lastStepIndex ?: listOfNotNull(it.input, it.answer?.step, it.finalModelStep, it.terminalError).maxOrNull()
                }
                val effectiveScan = if (finalRead && scan != null && logLastStep != null && dbLastStep != null && dbLastStep < logLastStep) {
                    scan.copy(
                        answer = scan.answer?.copy(answerHash = null),
                        finalModelStep = null,
                        terminalCause = null,
                    )
                } else {
                    scan
                }
                observed = effectiveScan
                observedDigest = trace?.digest?.takeIf { effectiveScan?.answer?.retained != null }
                effectiveScan
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
        }
    }
}

/** Coordinates in one serialized string. A partial escape never counts as part of the original. */
internal data class AgyTextRange(val value: String, val start: Int = 0, private val escaped: Boolean = false) {
    fun reached(limit: Int?): Boolean {
        if (limit == null) return false
        return if (escaped) limit >= start + 1 else limit >= start
    }

    fun retainedChars(limit: Int?): Int? {
        if (limit == null) return null
        val size = (limit - start).coerceAtLeast(0)
        if (size == 0) return 0
        var chars = minOf(size, value.length)
        if (escaped) {
            val quoted = JsonPrimitive(value).toString()
            if (size >= quoted.length - 2) return value.length
            var pos = 1
            chars = 0
            while (pos <= size) {
                pos += when {
                    quoted[pos] != '\\' -> 1
                    quoted[pos + 1] == 'u' -> 6
                    else -> 2
                }
                if (pos - 1 <= size) chars++
            }
        }
        if (chars in 1 until value.length && value[chars].isLowSurrogate()) chars--
        return chars
    }

    fun subRange(subStart: Int, subLength: Int): AgyTextRange? {
        if (subStart < 0 || subLength < 0 || subStart > value.length - subLength) return null
        val sub = value.substring(subStart, subStart + subLength)
        val delta = if (escaped) {
            if (subStart == 0) 0 else JsonPrimitive(value.substring(0, subStart)).toString().length - 2
        } else {
            subStart
        }
        return AgyTextRange(sub, start + delta, escaped)
    }

    companion object {
        /** Walk the actual JSON in encoding order. Repeated values have distinct source objects. */
        fun fields(json: JsonElement): Map<JsonElement, AgyTextRange> {
            val ranges = IdentityHashMap<JsonElement, AgyTextRange>()
            var offset = 0
            fun visit(item: JsonElement) {
                when (item) {
                    is JsonArray -> {
                        offset++
                        for ((index, child) in item.withIndex()) {
                            if (index != 0) offset++
                            visit(child)
                        }
                        offset++
                    }
                    is JsonObject -> {
                        offset++
                        for ((index, entry) in item.entries.withIndex()) {
                            if (index != 0) offset++
                            offset += JsonPrimitive(entry.key).toString().length + 1
                            visit(entry.value)
                        }
                        offset++
                    }
                    is JsonPrimitive -> {
                        if (item.isString) ranges[item] = AgyTextRange(item.content, offset + 1, escaped = true)
                        offset += item.toString().length
                    }
                }
            }
            visit(json)
            return ranges
        }
    }
}

internal class AgyPromptInput(
    val text: String,
    val parts: List<Part>,
    val workResourceRange: AgyTextRange? = null,
    mediaData: List<String> = emptyList(),
) {
    private val attachments by lazy {
        mediaData.map { encoded ->
            val bytes = encoded.decodeBase64()
            bytes?.sha256()?.hex().orEmpty() to (bytes?.size?.toLong() ?: 0L)
        }
    }
    val media by lazy { attachments.map { it.first } }

    data class Part(
        val range: AgyTextRange,
        val kind: String,
        val messageId: Uuid? = null,
        val part: Int? = null,
        val role: String? = null,
        val scope: String? = null,
        val path: List<Int> = emptyList(),
        val field: String? = null,
        val mediaIndex: Int? = null,
        val ownerHash: String? = null,
        val from: Int = 0,
    ) {
        fun retainedBytes(limit: Int?): Long? {
            if (mediaIndex != null || kind == "reference" || range.value.isEmpty() && !range.reached(limit)) return null
            val chars = range.retainedChars(limit) ?: return null
            return range.value.utf8Size(0, chars)
        }
    }

    fun receipts(attempt: String, scan: AgyGenerationEvidence.Scan?): List<UIMessage.CliInput> = buildList {
        val first = scan?.answer
        // Ordinary short prompts do not need a new set of unmeasured historical rows every turn.
        val sources = if (first?.retained != null || !scan?.continuations.isNullOrEmpty()) parts else parts.filter {
            it.kind != "history" || it.scope == "material" || it.scope == "current" ||
                it.messageId != null && it.role == "assistant" && it.path.isEmpty()
        }
        val material = sources.map { item ->
            val attachment = item.mediaIndex?.let { attachments[it] }
            UIMessage.CliInput(
                attempt, item.messageId, item.part, item.kind, attachment?.first ?: CliPrompts.hash(item.range.value),
                attachment?.second ?: item.range.value.utf8Size(), item.retainedBytes(first?.retained), first?.step, item.role,
                scope = item.scope, path = item.path, field = item.field,
            )
        }
        addAll(material)
        if (scan == null) return@buildList
        val tools = scan.tools.groupBy { it.answer }
        for (step in (scan.continuations.keys + tools.keys).sorted()) {
            val limit = scan.continuations[step]
            if (limit != null) {
                for ((index, row) in material.withIndex()) {
                    if (sources[index].mediaIndex != null) continue
                    add(row.copy(step = step, call = "continuation", retainedBytes = sources[index].retainedBytes(limit)))
                }
            }
            for (tool in tools[step].orEmpty()) {
                add(UIMessage.CliInput(
                    attempt, null, null, "tool", tool.sha256, tool.bytes, tool.retainedBytes, step,
                    "tool", "continuation", scope = "auxiliary", path = listOf(tool.step), field = "output",
                ))
            }
        }
    }

    companion object {
        fun projectDraftSlice(parts: List<Part>, slice: AgyDraftSlice?): List<Part> {
            if (slice == null || slice.text.isEmpty()) return parts
            val targetIndex = parts.indexOfFirst { item ->
                item.messageId == slice.messageId &&
                    item.part == slice.part &&
                    slice.start >= 0 &&
                    slice.start <= item.range.value.length - slice.text.length &&
                    item.range.value.regionMatches(slice.start, slice.text, 0, slice.text.length)
            }
            if (targetIndex < 0) return parts
            val target = parts[targetIndex]
            val draftRange = target.range.subRange(slice.start, slice.text.length) ?: return parts
            val suffixStart = slice.start + slice.text.length
            val suffixRange = if (suffixStart < target.range.value.length) {
                target.range.subRange(suffixStart, target.range.value.length - suffixStart)
            } else null
            return buildList {
                for ((index, item) in parts.withIndex()) {
                    if (index == targetIndex) {
                        add(item.copy(range = draftRange, kind = "text"))
                        suffixRange?.let { add(item.copy(range = it, kind = "request", scope = "auxiliary")) }
                    } else if (item.kind == "text") {
                        add(item.copy(kind = "request", scope = "auxiliary"))
                    } else {
                        add(item)
                    }
                }
            }
        }
        fun nativeParts(
            message: UIMessage,
            blocks: List<JsonObject>,
            origins: MutableMap<JsonObject, Part>,
            ordered: MutableList<Pair<JsonObject, Part>>? = null,
            scope: String? = null,
        ) {
            var position = 0
            val role = message.role.name.lowercase()
            for ((i, item) in message.parts.withIndex()) {
                fun put(block: JsonObject, range: AgyTextRange, kind: String) {
                    val slots = message.sourceSlots
                    val slot = if (slots == null) i else slots.getOrNull(i)
                    val source = Part(
                        range, if (i in message.referenceSlots) "reference" else kind,
                        message.id.takeIf { slot != null }, slot, role, scope,
                    )
                    origins[block] = source
                    ordered?.add(block to source)
                }
                when (item) {
                    is UIMessagePart.Text -> {
                        if (item.text.isBlank()) continue
                        val block = blocks.getOrNull(position) ?: break
                        if (block.str("type") != "text" || block.str("text") != item.text) break
                        position++
                        put(block, AgyTextRange(item.text), "text")
                    }
                    is UIMessagePart.Document -> {
                        val block = blocks.getOrNull(position) ?: break
                        val value = block.takeIf { it.str("type") == "text" }?.str("text") ?: continue
                        position++
                        val open = "<UploadFile name=\"${item.fileName}\">\n```\n"
                        val close = "\n```\n</UploadFile>"
                        if (value.startsWith(open) && value.endsWith(close) && value.length >= open.length + close.length) {
                            put(block, AgyTextRange(value.substring(open.length, value.length - close.length), open.length), "document")
                        } else {
                            put(block, AgyTextRange(value), "reference")
                        }
                    }
                    is UIMessagePart.Image -> {
                        val block = blocks.getOrNull(position) ?: break
                        if (block.str("type") == "image") {
                            position++
                            put(block, AgyTextRange(""), "image")
                        } else if (block.str("type") == "text") {
                            val value = block.str("text").orEmpty()
                            if (value.startsWith("[Image")) {
                                position++
                                put(block, AgyTextRange(value), "reference")
                            }
                        }
                    }
                    is UIMessagePart.Audio -> {
                        val block = blocks.getOrNull(position) ?: break
                        if (block.str("type") == "audio") {
                            position++
                            put(block, AgyTextRange(""), "reference")
                        } else if (block.str("type") == "text") {
                            val value = block.str("text").orEmpty()
                            if (value.startsWith("[Audio:")) {
                                position++
                                put(block, AgyTextRange(value), "reference")
                            }
                        }
                    }
                    is UIMessagePart.Video -> {
                        val block = blocks.getOrNull(position) ?: break
                        if (block.str("type") == "text") {
                            val value = block.str("text").orEmpty()
                            if (value.startsWith("[Video:")) {
                                position++
                                put(block, AgyTextRange(value), "reference")
                            }
                        }
                    }
                    else -> continue
                }
            }
        }

        fun assemble(
            blocks: List<JsonObject>,
            origins: Map<JsonObject, Part> = emptyMap(),
            orderedOrigins: List<Pair<JsonObject, Part>> = emptyList(),
            provider: List<Part> = emptyList(),
            workUri: String? = null,
            workParts: ((offset: Int, text: String) -> List<Part>)? = null,
        ): AgyPromptInput {
            val parts = mutableListOf<Part>()
            val mapped = orderedOrigins.groupByTo(
                IdentityHashMap<JsonObject, MutableList<Part>>(), { it.first }, { it.second },
            )
            val media = mutableListOf<String>()
            var workResourceRange: AgyTextRange? = null
            val text = buildString {
                var i = 0
                while (i < blocks.size) {
                    val block = blocks[i]
                    when (block.str("type")) {
                        "text" -> {
                            val value = block.str("text").orEmpty()
                            val sources = mapped[block] ?: listOfNotNull(origins[block])
                            val offset = length
                            append(value)
                            i++
                            if (sources.isEmpty()) {
                                if (value.isNotBlank() && provider.isEmpty()) {
                                    parts += Part(AgyTextRange(value, offset), "history", scope = "auxiliary")
                                }
                                continue
                            }
                            // A command split keeps the original ranges on the first block. Never
                            // relocate a missing origin by searching other blocks for identical text.
                            val end = sources.maxOf { it.range.start + it.range.value.length }
                            if (end > value.length) {
                                val tail = blocks.getOrNull(i)
                                if (tail?.str("type") == "text" && tail !in mapped && tail !in origins) {
                                    append(tail.str("text").orEmpty())
                                    i++
                                }
                            }
                            for (source in sources) {
                                val range = source.range
                                val start = offset + range.start
                                if (regionMatches(start, range.value, 0, range.value.length)) {
                                    parts += source.copy(range = range.copy(start = start))
                                }
                            }
                        }
                        "image", "audio" -> {
                            origins[block]?.let { parts += it.copy(mediaIndex = media.size) }
                            media += block.str("data").orEmpty()
                            i++
                        }
                        "resource" -> {
                            block.obj("resource")?.let { resource ->
                                val uri = resource.str("uri")
                                val value = resource.str("text").orEmpty()
                                if (isNotEmpty()) append('\n')
                                append("Content of ").append(uri).append(":\n")
                                val contentStart = length
                                when {
                                    uri != null && uri == workUri -> {
                                        workResourceRange = AgyTextRange(value, contentStart)
                                        val items = workParts?.invoke(contentStart, value).orEmpty()
                                        if (items.isEmpty()) {
                                            parts += Part(AgyTextRange(value, contentStart), "work", scope = "material")
                                        } else {
                                            items.mapTo(parts) { item ->
                                                val scope = if (item.kind == "history") "history" else "material"
                                                item.copy(scope = item.scope ?: scope)
                                            }
                                        }
                                    }
                                    provider.isNotEmpty() -> for (item in provider) {
                                        parts += item.copy(range = item.range.copy(start = contentStart + item.range.start))
                                    }
                                    else -> parts += Part(AgyTextRange(value, contentStart), "request", scope = "auxiliary")
                                }
                                append(value).append('\n')
                            }
                            i++
                        }
                        else -> i++
                    }
                }
            }
            return AgyPromptInput(text, parts, workResourceRange, media)
        }
    }
}
