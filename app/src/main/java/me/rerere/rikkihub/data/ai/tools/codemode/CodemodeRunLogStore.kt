package me.rerere.rikkihub.data.ai.tools.codemode

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.CodemodeMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkihub.data.db.entity.INLINE_NODE_BYTES
import me.rerere.rikkihub.data.db.entity.encodeStoredMessages
import me.rerere.rikkihub.data.files.FileFolders
import okio.utf8Size
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

@Serializable
data class CodemodeRunLogCallEntry(
    val id: String,
    val name: String,
    val stableId: String,
    val argsPreview: String? = null,
    val status: String,
    val durationMs: Long? = null,
    val errorPreview: String? = null,
    val diffPreview: String? = null,
    val subagentStepCount: Int? = null,
    val subagentStatus: String? = null,
    val subagentLogPath: String? = null,
)

@Serializable
data class CodemodeRunLogDocument(
    val runId: String,
    val status: String,
    val wallTimeMs: Long? = null,
    val calls: List<CodemodeRunLogCallEntry> = emptyList(),
    val callsTruncated: Boolean = false,
    val overflowOutputText: String? = null,
)

/**
 * Manages persisted Codemode run logs and recoverable overflow text under
 * `<filesDir>/codemode_runs/` (NEVER `tool_outputs/`, which is wiped on every cold start).
 */
object CodemodeRunLogStore {
    /** Larger nodes are read in slices. Compact recoverable Codemode output before taking that path. */
    const val MAX_NODE_UTF8_BYTES = INLINE_NODE_BYTES
    /** Single-card metadata soft target and hard ceiling. */
    const val CARD_METADATA_SOFT_BYTES = 96 * 1024
    const val CARD_METADATA_HARD_BYTES = 128 * 1024
    const val MAX_INLINE_CALL_SUMMARIES = 20
    const val MAX_LOG_CALL_ENTRIES = 256
    const val MAX_DIFF_PREVIEW_CHARS = 4 * 1024

    private val prettyJson = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val validFileNameRegex = Regex("""^[A-Za-z0-9][A-Za-z0-9._-]{0,120}\.(json|txt)$""")
    private val refPattern = Regex("""/codemode_runs/([A-Za-z0-9][A-Za-z0-9._-]{0,120}\.(?:json|txt))""")

    /** Active run IDs currently executing in this process (protected from any GC sweep). */
    val activeRunIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun isValidLogFileName(name: String): Boolean = validFileNameRegex.matches(name)

    fun relativePathForRun(runId: String): String = "/${FileFolders.CODEMODE_RUNS}/${sanitizeRunId(runId)}.json"

    fun relativePathForOverflow(runId: String): String = "/${FileFolders.CODEMODE_RUNS}/${sanitizeRunId(runId)}.overflow.txt"

    fun runsDir(filesDir: File): File = File(filesDir, FileFolders.CODEMODE_RUNS)

    fun writeRunLogAtomic(filesDir: File, doc: CodemodeRunLogDocument): String {
        val safeRunId = sanitizeRunId(doc.runId)
        val dir = runsDir(filesDir).apply { mkdirs() }
        val target = File(dir, "$safeRunId.json")
        atomicWriteText(target, prettyJson.encodeToString(doc))
        return "/${FileFolders.CODEMODE_RUNS}/$safeRunId.json"
    }

    fun writeOverflowOutputAtomic(filesDir: File, runId: String, text: String): String {
        val safeRunId = sanitizeRunId(runId)
        val dir = runsDir(filesDir).apply { mkdirs() }
        val target = File(dir, "$safeRunId.overflow.txt")
        atomicWriteText(target, text)
        return "/${FileFolders.CODEMODE_RUNS}/$safeRunId.overflow.txt"
    }

    fun readRunLog(filesDir: File, logPath: String): CodemodeRunLogDocument? {
        val file = resolveSafeFile(filesDir, logPath) ?: return null
        if (!file.isFile) return null
        return runCatching { prettyJson.decodeFromString<CodemodeRunLogDocument>(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun readOverflowOutput(filesDir: File, overflowPath: String): String? {
        val file = resolveSafeFile(filesDir, overflowPath) ?: return null
        if (!file.isFile) return null
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    fun extractFileNamesFromRawJson(rawMessagesJson: String): Set<String> {
        if (!rawMessagesJson.contains("/codemode_runs/")) return emptySet()
        return refPattern.findAll(rawMessagesJson).mapTo(LinkedHashSet()) { it.groupValues[1] }
    }

    fun extractFileNamesFromMessages(messages: List<UIMessage>): Set<String> {
        val out = LinkedHashSet<String>()
        for (msg in messages) {
            for (part in msg.parts) {
                if (part !is UIMessagePart.Tool) continue
                val meta = part.metadataAs<CodemodeMetadata>() ?: continue
                meta.logPath?.let { p -> refPattern.find(p)?.groupValues?.getOrNull(1)?.let(out::add) }
                meta.overflowOutputPath?.let { p -> refPattern.find(p)?.groupValues?.getOrNull(1)?.let(out::add) }
            }
        }
        return out
    }

    /**
     * Trims [CodemodeMetadata] inline call summaries so serialized size stays under
     * [CARD_METADATA_SOFT_BYTES] (hard ceiling [CARD_METADATA_HARD_BYTES]).
     */
    fun trimCardMetadataToBudget(meta: CodemodeMetadata): CodemodeMetadata {
        var current = meta.copy(
            calls = meta.calls?.takeLast(MAX_INLINE_CALL_SUMMARIES),
            callsTruncated = meta.callsTruncated == true || (meta.calls?.size ?: 0) > MAX_INLINE_CALL_SUMMARIES,
        )
        fun CodemodeMetadata.exceeds(bytes: Int) = toMetadata().toString().exceedsUtf8Budget(bytes)
        if (!current.exceeds(CARD_METADATA_SOFT_BYTES)) return current

        // Shrink argsPreview / errorPreview first, keeping newest calls.
        var calls = current.calls.orEmpty().map {
            it.copy(argsPreview = it.argsPreview?.take(80), errorPreview = it.errorPreview?.take(160))
        }
        current = current.copy(calls = calls)
        while (calls.isNotEmpty() && current.exceeds(CARD_METADATA_SOFT_BYTES)) {
            calls = calls.drop(1)
            current = current.copy(calls = calls, callsTruncated = true)
        }
        if (current.exceeds(CARD_METADATA_HARD_BYTES)) {
            // Drop optional storeWrites only as absolute last resort if still over 128 KiB.
            current = current.copy(calls = emptyList(), callsTruncated = true)
        }
        return current
    }

    // Each UTF-16 code unit takes at least one and at most three UTF-8 bytes.
    private fun String.exceedsUtf8Budget(maxBytes: Int): Boolean =
        length > maxBytes || (length > maxBytes / 3 && utf8Size() > maxBytes)

    /** Only callers with a separate, explicit size requirement impose a hard limit. */
    fun enforceNodeUtf8Budget(
        filesDir: File,
        messages: List<UIMessage>,
        maxBytes: Int? = null,
        extensions: Map<Uuid, JsonObject> = emptyMap(),
    ): Pair<List<UIMessage>, String> {
        val target = maxBytes ?: MAX_NODE_UTF8_BYTES
        val initialJson = encodeStoredMessages(messages, target, extensions = extensions)
        if (!initialJson.exceedsUtf8Budget(target)) return messages to initialJson

        var compactedAny = false
        val compacted = messages.map { msg ->
            if (!msg.hasPart<UIMessagePart.Tool>()) return@map msg
            var changed = false
            val newParts = msg.parts.map parts@{ part ->
                if (part !is UIMessagePart.Tool) return@parts part
                val cm = part.metadataAs<CodemodeMetadata>() ?: return@parts part
                val runId = cm.runId ?: return@parts part
                if (cm.codemodeStatus != "completed" || cm.overflowOutputPath != null) return@parts part
                // A single overflow file cannot reproduce interleaved text, images or separate outputs.
                val output = part.output.singleOrNull() as? UIMessagePart.Text ?: return@parts part
                if (!output.text.exceedsUtf8Budget(8 * 1024)) return@parts part
                val path = relativePathForOverflow(runId)
                runsDir(filesDir).mkdirs()
                val file = resolveSafeFile(filesDir, path) ?: return@parts part
                if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    runCatching { writeOverflowOutputAtomic(filesDir, runId, output.text) }
                }
                // A prior version may own this run ID. Keep this version inline if the contents differ.
                if (readOverflowOutput(filesDir, path) != output.text) return@parts part
                val preview = output.text.take(2048).dropLastWhile { it.isHighSurrogate() } +
                    "\n\n[Full output externalized to $path to stay within storage limit]"
                changed = true
                compactedAny = true
                part.copy(
                    output = listOf(output.copy(text = preview)),
                    metadata = JsonObject(part.metadata.orEmpty() + ("codemode_overflow_output_path" to JsonPrimitive(path))),
                )
            }
            if (changed) msg.copy(parts = newParts) else msg
        }
        val json = if (compactedAny) encodeStoredMessages(compacted, target, extensions = extensions) else initialJson
        if (maxBytes != null) check(!json.exceedsUtf8Budget(maxBytes)) {
            "Message node exceeds the requested limit of $maxBytes bytes"
        }
        return (if (compactedAny) compacted else messages) to json
    }

    /** Merges updated [CodemodeMetadata] keys over existing metadata without stripping vendor fields like `thoughtSignature`. */
    fun mergeCodemodeMetadataPreservingOthers(
        existing: JsonObject?,
        updated: CodemodeMetadata,
    ): JsonObject {
        val base = existing?.toMutableMap() ?: LinkedHashMap()
        // Remove stale codemode_* keys before writing updated keys so cleared fields disappear cleanly.
        base.keys.removeAll { it.startsWith("codemode_") }
        base.putAll(updated.toMetadata())
        return JsonObject(base)
    }

    fun cleanupStaleTempImages(cacheDir: File) {
        val dir = File(cacheDir, "codemode_tmp")
        if (!dir.exists()) return
        runCatching {
            if (!Files.isSymbolicLink(dir.toPath())) {
                dir.deleteRecursively()
            }
        }
    }

    private fun sanitizeRunId(runId: String): String =
        runId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(80).ifEmpty { "run" }

    private fun resolveSafeFile(filesDir: File, path: String): File? {
        val name = path.removePrefix("/${FileFolders.CODEMODE_RUNS}/").removePrefix("${FileFolders.CODEMODE_RUNS}/")
        if (!isValidLogFileName(name)) return null
        val dir = runsDir(filesDir)
        if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        val file = File(dir, name)
        if (Files.isSymbolicLink(file.toPath())) return null
        return file
    }

    private fun atomicWriteText(target: File, content: String) {
        val tmp = File(target.parentFile, ".tmp-${target.name}-${System.nanoTime()}")
        try {
            tmp.writeText(content, Charsets.UTF_8)
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Throwable) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }
}
