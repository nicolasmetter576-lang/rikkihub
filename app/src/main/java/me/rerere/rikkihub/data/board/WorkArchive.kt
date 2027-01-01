package me.rerere.rikkihub.data.board

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.db.AppDatabase
import java.io.OutputStream
import java.security.MessageDigest
import kotlin.uuid.Uuid

/** The manifest pins its blocks before staging. Only the publishing transaction makes it readable. */
internal class WorkArchive(private val db: AppDatabase) {
    private val dao = db.workDao()

    companion object {
        // Fits comfortably within Android's 2 MiB CursorWindow even for 3-byte/char CJK blocks (<= 96 KiB/block).
        private const val READ_BATCH_BLOCKS = 16
        private const val COPY_BUFFER_BYTES = 1L shl 20

        // A different writer may have staged new work in this process before startup recovery runs.
        private val openedAt = System.currentTimeMillis()
        suspend fun fingerprint(text: String): Pair<String, Long> = withContext(Dispatchers.Default) {
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            encode(text) { _, bytes ->
                digest.update(bytes)
                size += bytes.size
            }
            digest.digest().toHexString() to size
        }

        /** Bound individual SQLite rows and keep code points intact for incremental rendering. */
        private inline fun encode(text: String, consume: (Int, ByteArray) -> Unit) {
            var start = 0
            var index = 0
            while (start < text.length) {
                var end = start + minOf(32 * 1024, text.length - start)
                if (end < text.length && text[end - 1].isHighSurrogate()) end--
                consume(index++, text.encodeToByteArray(start, end, throwOnInvalidSequence = true))
                start = end
            }
        }
    }

    suspend fun stage(
        conversationId: String,
        taskId: String?,
        label: String,
        text: String,
        fingerprint: Pair<String, Long>? = null,
        id: String = Uuid.random().toString(),
    ): WorkVersion = withContext(Dispatchers.Default) {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        val chunks = ArrayList<ByteArray>()
        encode(text) { _, bytes ->
            digest.update(bytes)
            size += bytes.size
            chunks += bytes
        }
        val hash = digest.digest().toHexString()
        if (fingerprint != null) {
            check(fingerprint.first == hash && fingerprint.second == size) {
                "Invalid work content for $id"
            }
        }
        val staged = WorkVersion(
            id = id, documentId = id, version = 1, conversationId = conversationId,
            taskId = taskId, label = label, createdAt = System.currentTimeMillis(),
            kind = "STAGING", sha256 = hash, bytes = size,
        )
        val blocks = chunks.mapIndexed { position, bytes -> WorkBlock(staged.sha256, position, bytes) }
        try {
            db.withTransaction {
                dao.insert(staged)
                if (blocks.isNotEmpty()) {
                    val inserted = dao.insertBlocks(blocks)
                    // Only re-read when IGNORE skipped a pre-existing block so corrupt duplicates cannot slip through.
                    if (inserted.any { it == -1L }) read(staged) {}
                }
            }
        } catch (error: Throwable) {
            abandon(staged, error)
            throw error
        }
        staged
    }

    suspend fun abandon(staged: WorkVersion, cause: Throwable) = withContext(NonCancellable) {
        try {
            db.withTransaction {
                if (dao.version(staged.id) == null) discard(staged)
            }
        } catch (cleanup: Exception) {
            cause.addSuppressed(cleanup)
        }
    }

    suspend fun discardAbandoned() {
        for (version in dao.unpublishedBefore(openedAt)) discard(version)
    }

    suspend fun publish(staged: WorkVersion, kind: String, previousId: String? = null): WorkVersion {
        val version = if (previousId == null) staged.copy(kind = kind) else {
            val previous = checkNotNull(dao.version(previousId))
            check(previous.kind == "DOCUMENT" || previous.kind == "VAULT" && kind == "VAULT")
            check(previous.conversationId == staged.conversationId || dao.accessible(staged.conversationId, previousId))
            staged.copy(
                kind = kind,
                previousId = previous.id,
                documentId = previous.documentId,
                version = checkNotNull(dao.latest(previous.documentId)) + 1,
            )
        }
        check(dao.update(version) == 1) { "Missing staged content" }
        return version
    }

    suspend fun discard(version: WorkVersion) {
        dao.removeVersion(version.id)
        dao.release(version.sha256)
    }

    suspend fun forget(conversationId: String, deleteVersions: Boolean) = db.withTransaction {
        dao.deleteTasks(conversationId)
        dao.clearReferences(conversationId)
        for (version in dao.ownedVersions(conversationId)) {
            val owner = when {
                version.kind != "DOCUMENT" -> null
                !deleteVersions -> ""
                else -> dao.firstRecipient(version.id)
            }
            // A later import can re-use the deleted conversation id.
            if (owner == null) discard(version) else dao.update(version.copy(conversationId = owner))
        }
    }

    /** Runs inside the message deletion transaction. A direct inbox item can share the chat anchor. */
    suspend fun forgetMessages(conversationId: String, deleted: Set<Uuid>, retain: Boolean = false): Set<WorkTask> {
        val tasks = dao.list(conversationId).associateBy { it.id }
        if (tasks.isEmpty()) return emptySet()
        val anchors = deleted.mapTo(hashSetOf()) { it.toString() }
        val children = tasks.values.groupBy { it.parentId }
        val anchored = children[null].orEmpty().filter { it.role == "main" && it.anchor in anchors }
        val retained = anchored.filterTo(mutableSetOf()) {
            retain || it.backend.startsWith("AGY") && (it.draftId != null || it.waitIds.isNotEmpty() ||
                it.questionId != null || dao.pending(it.id).isNotEmpty() ||
                dao.operations(it.id).any { record -> record.name == "REDIRECT" && record.stage == WorkStage.PROCESSED } ||
                dao.inbox(it.id, it.attempt).any { event -> event.receivedAt == null && event.stage != WorkStage.PROCESSED })
        }
        val queue = ArrayDeque(anchored.filterNot { it in retained })
        val removed = mutableSetOf<String>()
        while (queue.isNotEmpty()) {
            val task = queue.removeFirst()
            removed += task.id
            queue.addAll(children[task.id].orEmpty())
        }
        for (id in removed) dao.deleteTask(id)

        val invalidated = retained
        for (task in tasks.values) {
            if (task.id in removed || task in retained || task.status in setOf(WorkStatus.COMPLETED, WorkStatus.STOPPED)) continue
            val dependent = retain && task.controlParentId != null && task.anchor in anchors
            val boundReply = task.role == "main" && dao.operations(task.id).any {
                it.internalRecord && it.name in setOf("WAIT", "APPROVAL", "REPLY") && it.scope in anchors
            }
            if (dependent || boundReply) invalidated += task
        }
        val ids = anchors.map { "\"id\":\"$it\"" }
        for (version in dao.ownedVersions(conversationId)) {
            if (version.kind == "DOCUMENT") continue
            if (version.taskId in removed) {
                discard(version)
            } else if (version.kind == "HISTORY") {
                // Later turns can retain earlier messages. Match serialized UUIDs even across block boundaries.
                var suffix = ""
                var found = false
                read(version) { bytes ->
                    if (!found) {
                        val block = suffix + bytes.decodeToString()
                        found = ids.any(block::contains)
                        suffix = block.takeLast(ids.first().length - 1)
                    }
                }
                if (!found) continue
                val owner = tasks[version.taskId]
                if (owner != null) {
                    invalidated += owner
                    if (retain) continue
                    for (attempt in dao.attempts(owner.id)) {
                        if (attempt.historyId == version.id) dao.update(attempt.copy(historyId = null))
                    }
                }
                if (!retain) discard(version)
            }
        }
        return invalidated
    }

    suspend fun verifyContents() {
        for (version in dao.storedContents()) read(version) {}
    }

    suspend fun text(id: String): String = withContext(Dispatchers.Default) {
        val value = StringBuilder()
        read(checkNotNull(dao.version(id))) { value.append(it.decodeToString(throwOnInvalidSequence = true)) }
        value.toString()
    }

    suspend fun copyTo(id: String, output: OutputStream) = withContext(Dispatchers.IO) {
        val version = checkNotNull(dao.version(id))
        // Reject a damaged version before exposing any bytes to an export or another chat.
        if (version.bytes <= COPY_BUFFER_BYTES) {
            val chunks = ArrayList<ByteArray>()
            read(version) { chunks += it }
            for (chunk in chunks) output.write(chunk)
        } else {
            read(version) {}
            read(version) { output.write(it) }
        }
    }

    private suspend inline fun read(version: WorkVersion, consume: (ByteArray) -> Unit) {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        var position = 0
        while (size < version.bytes) {
            val batch = dao.blocksRange(version.sha256, position, position + READ_BATCH_BLOCKS)
            if (batch.isEmpty()) error("Missing work block at byte $size")
            for (block in batch) {
                if (block.position != position) error("Missing work block at byte $size")
                val bytes = block.body
                digest.update(bytes)
                consume(bytes)
                size += bytes.size
                position++
                if (size >= version.bytes) break
            }
        }
        check(size == version.bytes && digest.digest().toHexString() == version.sha256) {
            "Invalid work content for ${version.id}"
        }
    }
}
