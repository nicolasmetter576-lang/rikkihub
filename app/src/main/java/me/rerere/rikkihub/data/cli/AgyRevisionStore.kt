package me.rerere.rikkihub.data.cli

import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import me.rerere.ai.ui.UIMessage
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceSafeDelete
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.uuid.Uuid

/** Only the conversation row can publish a completed revision to readers. */
internal class AgyRevisionStore(private val privateDir: File) {
    private fun parent(id: Uuid) = checked(checked(privateDir.canonicalFile, "agy-revisions"), id.toString())

    private fun root(id: Uuid, key: String): File {
        require(Uuid.parse(key).toString() == key)
        return checked(parent(id), key)
    }

    fun linux(id: Uuid, cli: ConversationCliSession): File =
        checked(resolve(id, cli).first, "linux").also { require(it.isDirectory) }

    fun window(id: Uuid, cli: ConversationCliSession): AgyWindow? = resolve(id, cli).second

    /** Read the proof sealed during preparation. Never mint a new baseline from a later file. */
    fun replayProof(linux: File, sid: String): String {
        val dir = revision(linux, sid)
        val file = checked(dir, "replay.sha256")
        require(regular(file).st_size in 66..80)
        val proof = file.readText()
        verifyReplay(linux, sid, proof)
        return proof
    }

    fun verifyReplay(linux: File, sid: String, proof: String): List<Pair<Boolean, String>> {
        val binding = replayBinding(linux, sid)
        val rows = AgyHistoryRewriter.replay(AgyProfileStore.cliDataDir(linux), sid)
        require(binding.matches(proof, rows))
        return rows
    }

    /** Only the sealed prefix is proven. Appended steps never become evidence for an older turn. */
    fun verifyReplayPrefix(linux: File, sid: String, proof: String): List<Pair<Boolean, String>> {
        val binding = replayBinding(linux, sid)
        val size = ReplayBinding.size(proof)
        val rows = AgyHistoryRewriter.replayPrefix(AgyProfileStore.cliDataDir(linux), sid, size)
        require(binding.matches(proof, rows))
        return rows
    }

    /** Check the sealed prefix and every later selected body only after transport failure. */
    fun deliveryHistory(
        id: Uuid,
        cli: ConversationCliSession,
        previous: List<Pair<Boolean, String>>,
        cursor: AgyProfileStore.Companion.TranscriptCursor,
    ): Pair<List<Pair<Boolean, String>>, List<Pair<Boolean, String>>> {
        val linux = linux(id, cli)
        val sid = requireNotNull(cli.acpSessionId)
        val data = AgyProfileStore.cliDataDir(linux)
        require(cursor.sessionId == sid && cursor.fileName == "transcript_full.jsonl")
        val delta = requireNotNull(AgyProfileStore.transcriptSince(data, cursor))
        require(delta.steps.size >= 2 && delta.steps.first().str("type") == "USER_INPUT" &&
            delta.steps.last().str("type") == "PLANNER_RESPONSE" &&
            (1 until delta.steps.lastIndex).all { index ->
                val step = delta.steps[index]
                step.str("type") == "ERROR_MESSAGE" ||
                    step.str("type") == "PLANNER_RESPONSE" && step.str("status") == "ERROR"
            })
        val sealed = verifyReplayPrefix(linux, sid, requireNotNull(cli.agyRevisionProof))
        require(sealed.size <= previous.size && (!cli.agyRevisionPending || sealed.size == previous.size))
        // Earlier completed retries also occupy physical log positions. Replay verifies
        // their exact ordinals and ownership before counting the public messages.
        val before = sealed + previous.drop(sealed.size)
        val after = AgyHistoryRewriter.withCopy(data, sid, SQLiteDatabase.OPEN_READONLY) {
            require(it.rowCount("steps") == cursor.step + 1 + delta.steps.size)
            it.replay(sealedSize = sealed.size, previous = before)
        }
        return before to after
    }

    /** Recover a missing public answer only. This never acknowledges a hook or authorizes execution. */
    fun completedReply(
        id: Uuid,
        cli: ConversationCliSession,
        selected: List<AgyHistoryRewriter.Entry>,
    ): String? = synchronized(lock(id)) {
        if (cli.agentId != CliAgent.AGY || cli.agyVersion != VERSION || !cli.needsHistorySeed ||
            !cli.agyRevisionPending || cli.historyLookup || cli.hostKey.isNullOrBlank() ||
            cli.agyRevision == null || selected.size < 3 || selected.size % 2 != 1
        ) return@synchronized null
        val sid = cli.acpSessionId ?: return@synchronized null
        val proof = cli.agyRevisionProof ?: return@synchronized null
        val size = selected.lastIndex
        try {
            require(ReplayBinding.size(proof) == size && window(id, cli) == null)
            val linux = linux(id, cli)
            val marker = checked(revision(linux, sid), "replay.sha256")
            require(regular(marker).st_size == proof.length.toLong() && marker.readText() == proof)
            val binding = replayBinding(linux, sid)
            selected.forEachIndexed { index, entry ->
                require(entry.assistant == (index % 2 == 1) && entry.before == entry.after && entry.before.isNotBlank())
            }
            val prior = selected.dropLast(1).map { it.assistant to it.before }
            val data = AgyProfileStore.cliDataDir(linux)
            AgyHistoryRewriter.withCopy(data, sid, SQLiteDatabase.OPEN_READONLY) { copy ->
                // Count public messages only after validating all retry diagnostics and their generation links.
                val rows = copy.replay(sealedSize = size, previous = prior)
                require(rows.size == size + 2 && binding.matches(proof, rows.subList(0, size)))
                if (prior != rows.subList(0, size)) {
                    // Older sealed user requests can carry host-injected paragraphs.
                    copy.logs.forEach(size) { index, row ->
                        if (rows[index] != prior[index]) {
                            require(!prior[index].first)
                            val (_, payload) = copy.checkedStep(index, row, index / 2)
                            val expected = prior[index].second
                            require(AgyHistoryText.replay(payload, row, false, previousUser = expected) == expected)
                        }
                    }
                }
                // The unsealed question must match in full, never by substring.
                require(rows[size] == (false to selected.last().before) && rows.last().first)
                rows.last().second.takeIf { UIMessage.assistant(it).agyNotificationPreview() != null }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun replayBinding(linux: File, sid: String): ReplayBinding {
        val dir = revision(linux, sid)
        val id = Uuid.parse(requireNotNull(dir.parentFile).name)
        require(root(id, dir.name) == dir)
        return ReplayBinding(id, dir.name, sid)
    }

    internal class ReplayBinding(private val id: Uuid, private val key: String, private val sid: String) {
        fun proof(rows: List<Pair<Boolean, String>>): String {
            val hash = MessageDigest.getInstance("SHA-256")
            fun add(value: String) {
                val bytes = value.encodeToByteArray(throwOnInvalidSequence = true)
                hash.update(AgyProto.varint(bytes.size))
                hash.update(bytes)
            }
            add("agy-public-replay-v1")
            add(id.toString())
            add(key)
            add(sid)
            hash.update(AgyProto.varint(rows.size))
            for ((assistant, text) in rows) {
                hash.update(if (assistant) 1.toByte() else 0.toByte())
                add(text)
            }
            return "${rows.size}.${hash.digest().toByteString().hex()}"
        }

        fun matches(expected: String, rows: List<Pair<Boolean, String>>): Boolean =
            expected == proof(rows)

        companion object {
            private val format = Regex("(0|[1-9][0-9]{0,8})[.][0-9a-f]{64}")
            fun size(proof: String): Int = requireNotNull(format.matchEntire(proof)).groupValues[1].toInt()
        }
    }

    private fun resolve(id: Uuid, cli: ConversationCliSession): Pair<File, AgyWindow?> {
        val key = requireNotNull(cli.agyRevision)
        val dir = root(id, key)
        val owner = checked(dir, "owner")
        require(regular(owner).st_size in 1..1024)
        val parts = owner.readLines()
        require(parts.size in 5..6)
        val window = parts.getOrNull(5)?.let(AgyWindow::decode)
        require(AgyRestoreOwnership.matches(owner, ownerText(id, key, cli, window)))
        val full = checked(dir, "full")
        require(if (window != null) full.isDirectory else absent(full))
        return dir to window
    }

    private fun ownerText(id: Uuid, key: String, cli: ConversationCliSession, window: AgyWindow?) =
        ownership(id, key, cli) + (window?.let { "\n" + it.encode() } ?: "")

    /** The deletion marker is local-only. A restored backup must not inherit the old owner. */
    fun rememberDeletion(id: Uuid, stamp: String) = synchronized(lock(id)) {
        createDirectory(checked(privateDir.canonicalFile, "agy-revisions"))
        val directory = parent(id)
        createDirectory(directory)
        AgyRestoreOwnership.write(checked(directory, "deleted"), stamp)
    }

    fun ownsDeletion(id: Uuid, stamp: String): Boolean = synchronized(lock(id)) {
        val marker = checked(parent(id), "deleted")
        !absent(marker) && regular(marker).st_size == stamp.length.toLong() && marker.readText() == stamp
    }

    fun prepareRestoredOwner(id: Uuid, cli: ConversationCliSession, binding: String) = synchronized(lock(id)) {
        val key = requireNotNull(cli.agyRevision)
        val (directory, window) = resolve(id, cli)
        AgyRestoreOwnership.stage(
            checked(directory, "owner"),
            ownerText(id, key, cli, window),
            ownerText(id, key, cli.copy(localBinding = binding), window),
        )
    }

    fun storedIds(): List<String> =
        checked(privateDir.canonicalFile, "agy-revisions").list().orEmpty().filter { name ->
            Uuid.parseOrNull(name)?.toString() == name
        }

    fun prepare(
        id: Uuid,
        cli: ConversationCliSession,
        sourceLinux: File,
        entries: List<AgyHistoryRewriter.Entry>,
    ): String = prepare(id, cli, sourceLinux, entries, 0)

    fun prepareWindow(
        id: Uuid,
        cli: ConversationCliSession,
        entries: List<AgyHistoryRewriter.Entry>,
        start: Int,
    ): String {
        require(entries.all { it.before == it.after })
        return prepare(id, cli, linux(id, cli), entries, start)
    }

    private fun prepare(
        id: Uuid,
        cli: ConversationCliSession,
        sourceLinux: File,
        entries: List<AgyHistoryRewriter.Entry>,
        start: Int,
    ): String = synchronized(lock(id)) {
        require(start in 0..entries.size)
        val sid = requireNotNull(cli.acpSessionId)
        val key = Uuid.random().toString()
        ownership(id, key, cli)
        val origin = sourceLinux.canonicalFile
        require(origin.isDirectory && !Files.isSymbolicLink(sourceLinux.toPath()))
        val archive = checked(privateDir.canonicalFile, "agy-revisions")
        val previous = cli.agyRevision?.let { resolve(id, cli) }
        fun verifySource() {
            require(sourceLinux.canonicalFile == origin)
            if (cli.agyRevision == null) require(!origin.startsWith(archive))
            else {
                val (dir, window) = resolve(id, cli)
                require(origin == checked(dir, "linux") && window?.encode() == previous?.second?.encode())
            }
        }
        verifySource()
        val from = AgyProfileStore.cliDataDir(origin)
        require(from.isDirectory && from.canonicalFile == from)
        createDirectory(archive)
        val parent = parent(id)
        createDirectory(parent)
        val staging = checked(parent, ".pending-$key")
        val destination = root(id, key)
        require(staging.mkdir())
        var moved = false
        try {
            val target = AgyProfileStore.cliDataDir(File(staging, "linux"))
            val snapshot = Snapshot(from, sid)
            val archived = previous?.second?.let { prior ->
                val original = Snapshot(checked(previous.first, "full"), sid)
                original.copy(target)
                require(original.digest() == prior.fullHash)
                val tail = File(staging, "active")
                snapshot.copy(tail)
                prior.merge(target, tail, sid, entries)
                require(WorkspaceSafeDelete.deleteTreeNoFollow(tail))
                original
            }
            if (archived == null) snapshot.copy(target)
            AgyHistoryRewriter.rewrite(target, sid, entries, 0, previousSelection = previous != null)
            val window = if (start == 0) null else {
                val whole = Snapshot(target, sid)
                whole.copy(File(staging, "full"))
                AgyHistoryRewriter.rewrite(target, sid, entries, start)
                AgyWindow.capture(target, sid, entries.size, start, whole.digest())
            }
            val public = AgyHistoryRewriter.replay(target, sid)
            require(public.size == entries.size - start)
            val proof = ReplayBinding(id, key, sid).proof(public)
            FileOutputStream(File(staging, "replay.sha256")).use {
                it.write(proof.encodeToByteArray())
                it.fd.sync()
            }
            for (relative in listOf("cache", "annotations", "brain/$sid/.system_generated/messages")) {
                require(File(target, relative).mkdirs())
            }
            FileOutputStream(File(staging, "owner")).use {
                it.write(ownerText(id, key, cli, window).encodeToByteArray())
                it.fd.sync()
            }
            staging.walkBottomUp().filter(File::isDirectory).forEach(::syncDirectory)
            verifySource()
            archived?.verify()
            snapshot.verify()
            require(destination.canonicalFile == destination && !Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS))
            Files.move(staging.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            moved = true
            syncDirectory(parent)
            key
        } catch (failure: Throwable) {
            cleanup(if (moved) destination else staging, failure)
            throw failure
        }
    }

    fun discard(id: Uuid, key: String) = synchronized(lock(id)) {
        WorkspaceSafeDelete.deleteTreeNoFollow(root(id, key))
    }

    fun delete(id: Uuid) = synchronized(lock(id)) {
        WorkspaceSafeDelete.deleteTreeNoFollow(parent(id))
    }

    private fun ownership(id: Uuid, key: String, cli: ConversationCliSession): String {
        val sid = requireNotNull(cli.acpSessionId)
        val binding = requireNotNull(cli.localBinding)
        require(Uuid.parse(sid).toString() == sid && binding.isNotBlank() && binding.length <= 128 && '\n' !in binding)
        return listOf(VERSION, id.toString(), key, sid, binding).joinToString("\n")
    }

    private data class Identity(
        val device: Long,
        val inode: Long,
        val size: Long,
        val modified: Long,
        val changed: Long,
        val modifiedNanos: Long,
        val changedNanos: Long,
    ) {
        constructor(stat: StructStat) : this(
            stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime, stat.st_ctime,
            if (Build.VERSION.SDK_INT >= 27) stat.st_mtim.tv_nsec else 0L,
            if (Build.VERSION.SDK_INT >= 27) stat.st_ctim.tv_nsec else 0L,
        )
    }

    /** The owner has stopped its CLI writer. Never open the original database with SQLite. */
    private class Snapshot(
        private val from: File,
        sid: String,
        private val allowAppendedOutputs: Boolean = false,
    ) {
        private val db = "conversations/$sid.db"
        private val wal = "$db-wal"
        private val generated = "brain/$sid/.system_generated"
        private val buffer = ByteArray(128 * 1024)
        private val hashes = mutableMapOf<String, ByteString>()
        private val files = inventory()

        fun copy(target: File) {
            for ((path, original) in files) {
                val out = File(target, path)
                requireNotNull(out.parentFile).mkdirs()
                require(out.createNewFile())
                hashes[path] = FileOutputStream(out).use { stream ->
                    read(checked(from, path), original, stream).also { stream.fd.sync() }
                }
                val copied = Identity(regular(out))
                require(copied.size == original.size && read(out, copied, null) == hashes[path])
            }
            require(files == inventory())
            if (wal in files) {
                verify()
                AgyWal.recover(checked(target, db))
            }
        }

        fun digest(): String {
            require(hashes.size == files.size && wal !in files)
            val hash = MessageDigest.getInstance("SHA-256")
            for ((path, bytes) in hashes.toSortedMap()) {
                hash.update(path.encodeToByteArray())
                hash.update(0.toByte())
                hash.update(bytes.toByteArray())
            }
            return hash.digest().toByteString().hex()
        }

        fun verify() {
            require(files == inventory())
            for ((path, original) in files) require(read(checked(from, path), original, null) == hashes[path])
            require(files == inventory())
        }

        private fun inventory(): Map<String, Identity> {
            val result = mutableMapOf<String, Identity>()
            var remaining = 256L * 1024 * 1024
            var slots = 2048
            fun visit(relative: String, depth: Int) {
                require(--slots >= 0)
                val file = checked(from, relative)
                val stat = Os.lstat(file.path)
                if (OsConstants.S_ISDIR(stat.st_mode)) {
                    require(depth > 0)
                    Files.newDirectoryStream(file.toPath()).use { children ->
                        for (entry in children) visit("$relative/${entry.fileName}", depth - 1)
                    }
                } else {
                    require(OsConstants.S_ISREG(stat.st_mode) && stat.st_nlink == 1L)
                    require(stat.st_size in 1..minOf(remaining, 64L * 1024 * 1024))
                    remaining -= stat.st_size
                    result[relative] = Identity(stat)
                }
            }
            fun walIdentity(): Identity? {
                val path = checked(from, wal)
                return if (absent(path)) null else Identity(regular(path)).takeIf { it.size != 0L }
            }
            val pending = walIdentity()
            fun requireSettled() {
                val journal = checked(from, "$db-journal")
                require(absent(journal) || AgyHistoryRewriter.emptyJournal(journal) && regular(journal).st_size == 0L)
                // The owner stopped its writer. Never import or consult the old shared-memory index.
                require(walIdentity() == pending)
                val folder = checked(from, generated)
                Files.newDirectoryStream(folder.toPath()).use { contents ->
                    require(contents.all {
                        when (it.fileName.toString()) {
                            "logs", "messages" -> true
                            "steps" -> allowAppendedOutputs
                            else -> false
                        }
                    })
                }
                val messages = checked(from, "$generated/messages")
                require(absent(messages) || messages.isDirectory &&
                    Files.newDirectoryStream(messages.toPath()).use { !it.iterator().hasNext() })
            }
            requireSettled()
            visit(db, 0)
            if (pending != null) {
                visit(wal, 0)
                require(result[wal] == pending)
            }
            visit("$generated/logs", 3)
            requireSettled()
            return result
        }

        private fun read(path: File, expected: Identity, output: FileOutputStream?): ByteString {
            val fd = Os.open(path.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
                OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
            try {
                val stat = Os.fstat(fd)
                require(OsConstants.S_ISREG(stat.st_mode) && stat.st_nlink == 1L && Identity(stat) == expected)
                val hash = MessageDigest.getInstance("SHA-256")
                var offset = 0L
                while (offset < expected.size) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val length = minOf(expected.size - offset, buffer.size.toLong()).toInt()
                    val count = Os.pread(fd, buffer, 0, length, offset)
                    require(count > 0)
                    hash.update(buffer, 0, count)
                    output?.write(buffer, 0, count)
                    offset += count
                }
                require(Identity(Os.fstat(fd)) == expected && Identity(regular(path)) == expected)
                return hash.digest().toByteString()
            } finally {
                Os.close(fd)
            }
        }
    }

    companion object {
        const val VERSION = "1.6.0"
        private val locks = Array(32) { Any() }

        private fun lock(id: Uuid) = locks[id.hashCode() and locks.lastIndex]

        // Even a read-only SQLite connection may write the shared-memory index. Keep
        // recovery and SQLite-created side files outside the guest's mounted directories.
        internal fun <T> withCommittedSnapshot(
            root: File,
            sid: String,
            allowAppendedOutputs: Boolean,
            read: (File) -> T,
        ): T {
            val source = Snapshot(root, sid, allowAppendedOutputs)
            val staging = Files.createTempDirectory(root.toPath().parent, ".agy-read-").toFile().canonicalFile
            try {
                source.copy(staging)
                val result = read(staging)
                source.verify()
                check(WorkspaceSafeDelete.deleteTreeNoFollow(staging))
                return result
            } catch (error: Throwable) {
                cleanup(staging, error)
                throw error
            }
        }

        private fun checked(parent: File, relative: String): File {
            val file = File(parent, relative)
            require(file.canonicalFile == file && !Files.isSymbolicLink(file.toPath()))
            return file
        }

        private fun absent(file: File) = try {
            Os.lstat(file.path)
            false
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.ENOENT) throw e
            true
        }

        private fun regular(file: File) = Os.lstat(file.path).also {
            require(OsConstants.S_ISREG(it.st_mode) && it.st_nlink == 1L)
        }

        private fun createDirectory(file: File) {
            if (file.mkdir()) syncDirectory(requireNotNull(file.parentFile))
            require(file.canonicalFile == file && file.isDirectory)
        }

        private fun syncDirectory(file: File) {
            val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
            try {
                require(OsConstants.S_ISDIR(Os.fstat(fd).st_mode))
                Os.fsync(fd)
            } finally {
                Os.close(fd)
            }
        }

        private fun cleanup(dir: File, failure: Throwable) {
            if (!WorkspaceSafeDelete.deleteTreeNoFollow(dir)) {
                failure.addSuppressed(IllegalStateException("Failed to remove the unpublished revision"))
            }
        }

        private fun revision(linux: File, sid: String): File {
            require(Uuid.parse(sid).toString() == sid)
            require(linux.name == "linux" && linux.isDirectory && linux.canonicalFile == linux)
            val dir = requireNotNull(linux.parentFile)
            val parent = requireNotNull(dir.parentFile)
            require(parent.parentFile?.name == "agy-revisions")
            require(Uuid.parse(parent.name).toString() == parent.name && Uuid.parse(dir.name).toString() == dir.name)
            val owner = checked(dir, "owner")
            require(regular(owner).st_size in 1..1024)
            val parts = owner.readLines()
            require(parts.size in 5..6 && parts[0] == VERSION && parts[1] == parent.name &&
                parts[2] == dir.name && parts[3] == sid && parts[4].isNotBlank())
            return dir
        }

        fun mounts(linux: File, sid: String): List<WorkspaceBindMount> {
            revision(linux, sid)
            val data = AgyProfileStore.cliDataDir(linux)
            require(data.isDirectory && data.canonicalFile == data)
            regular(checked(data, "conversations/$sid.db"))
            val dirs = listOf("brain", "conversations", "cache", "annotations")
            val files = listOf("conversation_summaries.db", "conversation_summaries.db-wal", "conversation_summaries.db-shm")
            return (dirs + files).map { name ->
                val file = checked(data, name)
                if (name in files) {
                    file.createNewFile()
                    regular(file)
                } else require(file.isDirectory)
                WorkspaceBindMount(file, "/root/.gemini/antigravity-cli/$name", required = true)
            }
        }

        fun inbox(linux: File, sid: String): File {
            val parent = revision(linux, sid)
            val events = checked(parent, "events")
            createDirectory(events)
            val generation = checked(events, Uuid.random().toString())
            require(generation.mkdir())
            try {
                val root = checked(generation, sid)
                for (dir in listOf(root, File(root, "inbox"), File(root, "notices"))) {
                    require(dir.mkdir() && dir.canonicalFile == dir)
                    Os.chmod(dir.path, 448)
                }
                return root
            } catch (failure: Throwable) {
                cleanup(generation, failure)
                throw failure
            }
        }
    }
}

/** A staged undo must not invalidate the current owner if Room rolls back or the process exits. */
internal object AgyRestoreOwnership {
    private fun read(file: File): String? {
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) || file.length() !in 1..1024) return null
        return file.readText()
    }

    private fun slot(owner: File, n: Int) = File(owner.parentFile, "${owner.name}.undo-$n")

    private fun proof(original: String, owner: String): String =
        MessageDigest.getInstance("SHA-256").digest("agy-undo-v1\u0000$original\u0000$owner".encodeToByteArray())
            .toByteString().hex()

    fun matches(owner: File, binding: String): Boolean {
        val original = read(owner) ?: return false
        return original == binding || (0..1).any { read(slot(owner, it)) == proof(original, binding) }
    }

    fun stage(owner: File, current: String, next: String) {
        val original = requireNotNull(read(owner))
        val previous = proof(original, current)
        val keep = (0..1).firstOrNull { read(slot(owner, it)) == previous }
        require(original == current || keep != null)
        write(slot(owner, if (keep == 0) 1 else 0), proof(original, next))
    }

    fun write(target: File, digest: String) {
        val parent = requireNotNull(target.parentFile)
        require(parent.canonicalFile == parent && parent.isDirectory)
        val temp = File.createTempFile(".undo-", ".tmp", parent)
        try {
            FileOutputStream(temp).use { stream ->
                stream.write(digest.encodeToByteArray())
                stream.fd.sync()
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            java.nio.channels.FileChannel.open(parent.toPath(), java.nio.file.StandardOpenOption.READ).use { it.force(true) }
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }
}
