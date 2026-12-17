package me.rerere.rikkihub.data.ai.tools.codemode

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.CodemodeMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkihub.data.db.entity.MessageNodeJson
import me.rerere.rikkihub.data.db.entity.encodeStoredMessages
import me.rerere.rikkihub.data.files.FileFolders
import okio.utf8Size
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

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
 * Manages persisted Codemode run logs and 1.2 MiB whole-node overflow blobs under
 * `<filesDir>/codemode_runs/` (NEVER `tool_outputs/`, which is wiped on every cold start).
 */
object CodemodeRunLogStore {
    /** Hard whole-node UTF-8 budget well below Android SQLite 2 MiB CursorWindow ceiling. */
    const val MAX_NODE_UTF8_BYTES = 1_200_000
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

    /**
     * Enforces Android 2 MiB SQLite CursorWindow protection at whole-node granularity
     * ([MAX_NODE_UTF8_BYTES] = 1.2 MiB) BEFORE writing [MessageNodeEntity.messages].
     *
     * When a node exceeds 1.2 MiB (e.g., 6 regenerated branches), externalizes recoverable
     * Codemode inline calls and large text outputs to `filesDir/codemode_runs/` leaving bounded
     * references (`overflowOutputPath`). Throws [IllegalStateException] if still oversized.
     */
    fun enforceNodeUtf8Budget(
        filesDir: File,
        messages: List<UIMessage>,
        maxBytes: Int = MAX_NODE_UTF8_BYTES,
    ): Pair<List<UIMessage>, String> {
        val initialJson = MessageNodeJson.encodeToString(messages)
        if (!initialJson.exceedsUtf8Budget(maxBytes)) {
            return messages to initialJson
        }
        // Pass 1: drop inline Codemode call lists (full list already lives in `logPath`) & externalize large Codemode outputs.
        var counter = 0
        val compacted = messages.map { msg ->
            var changed = false
            val newParts = msg.parts.map { part ->
                if (part !is UIMessagePart.Tool) return@map part
                val cm = part.metadataAs<CodemodeMetadata>() ?: return@map part
                val runId = cm.runId ?: "overflow_${msg.id}_${++counter}"
                var partChanged = false
                var updatedMeta = cm
                var updatedOutput = part.output
                if (!cm.calls.isNullOrEmpty()) {
                    updatedMeta = updatedMeta.copy(calls = emptyList(), callsTruncated = true)
                    partChanged = true
                }
                val combinedText = part.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                if (combinedText.exceedsUtf8Budget(8 * 1024)) {
                    val overflowPath = cm.overflowOutputPath ?: runCatching {
                        writeOverflowOutputAtomic(filesDir, runId, combinedText)
                    }.getOrNull()
                    if (overflowPath != null) {
                        updatedMeta = updatedMeta.copy(overflowOutputPath = overflowPath)
                        val shortPreview = combinedText.take(2048) +
                            "\n\n[Full output externalized to $overflowPath to stay within storage limit]"
                        val nonText = part.output.filterNot { it is UIMessagePart.Text }
                        updatedOutput = listOf(UIMessagePart.Text(shortPreview)) + nonText
                        partChanged = true
                    }
                }
                if (partChanged) {
                    changed = true
                    val mergedMeta = mergeCodemodeMetadataPreservingOthers(part.metadata, updatedMeta)
                    part.copy(output = updatedOutput, metadata = mergedMeta)
                } else {
                    part
                }
            }
            if (changed) msg.copy(parts = newParts) else msg
        }
        val compactedJson = encodeStoredMessages(compacted, maxBytes)
        val finalSize = compactedJson.utf8Size()
        if (finalSize > maxBytes) {
            throw IllegalStateException(
                "Message node serialized size ($finalSize bytes) exceeds safe CursorWindow budget ($maxBytes bytes). " +
                    "Please clear old branches or start a new conversation."
            )
        }
        return compacted to compactedJson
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
