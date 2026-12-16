package me.rerere.rikkihub.data.vault

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID

@Serializable
data class VaultVersion(
    val id: String,
    val createdAt: Long,
    val size: Long,
    val hash: String,
    val chunks: List<String>,
    val source: String,
    val label: String = "",
    val locked: Boolean = false,
    val references: Set<String> = emptySet(),
    val number: Int = 0,
    val backup: Boolean = false,
    val snapshotId: String? = null,
) {
    val protected: Boolean get() = locked || references.isNotEmpty() || snapshotId != null
    val workId: String? get() = snapshotId ?: source.takeIf { it.startsWith("document/") }?.substringAfter('/')
}

@Serializable
enum class VaultMode { COPY, ORIGINAL, TWO_WAY, ONCE, PUBLISH }

@Serializable
enum class LinkStatus { SYNCED, PENDING, MISSING, CONFLICT, REVIEW, OFFLINE }

@Serializable
data class VaultLink(
    val id: String,
    val workspaceId: String,
    val path: String,
    val mode: VaultMode,
    val identity: String,
    val base: String,
    val status: LinkStatus,
    val incoming: VaultVersion? = null,
    val propagateDelete: Boolean = false,
    val include: String = "",
    val exclude: String = "",
    val extensions: String = "",
    val folderLink: String? = null,
    val versionId: String? = null,
    val renameTo: String? = null,
) {
    val continuous get() = mode != VaultMode.COPY && mode != VaultMode.ONCE
    val readsChanges get() = mode == VaultMode.ORIGINAL || mode == VaultMode.TWO_WAY
    val pending get() = status != LinkStatus.SYNCED
    val paused get() = status == LinkStatus.REVIEW || status == LinkStatus.CONFLICT || incoming != null
}

@Serializable
data class VaultEntry(
    val id: String,
    val parentId: String?,
    val name: String,
    val folder: Boolean,
    val createdAt: Long,
    val modifiedAt: Long,
    val trashed: Boolean = false,
    val projectIds: Set<String> = emptySet(),
    val taskIds: Set<String> = emptySet(),
    val versions: List<VaultVersion> = emptyList(),
    val links: List<VaultLink> = emptyList(),
    val tags: List<String> = emptyList(),
    val pinned: Boolean = false,
    val starred: Boolean = false,
    val archived: Boolean = false,
    val documentId: String? = null,
    val detachedPaths: Map<String, String> = emptyMap(),
) {
    val attentionLinks get() = links.filter { link ->
        link.paused || !folder && link.status == LinkStatus.MISSING && link.mode != VaultMode.COPY &&
            (link.renameTo != null || version(link.versionId).hash != link.base)
    }

    fun version(versionId: String? = null) =
        if (versionId == null) versions.last() else versions.first { it.id == versionId }
    fun allVersions() = versions + links.mapNotNull { it.incoming }
    internal fun numbered(): VaultEntry {
        if (versions.none { it.number == 0 && !it.backup }) return this
        var number = versions.maxOf { it.number }
        return copy(versions = versions.map { if (it.number == 0 && !it.backup) it.copy(number = ++number) else it })
    }
}

@Serializable
enum class VaultCapability { READ, ADD, MODIFY, PROJECT, DELETE }

@Serializable
enum class VaultPolicy { DENY, ASK, FIRST, ALLOW }

@Serializable
data class VaultGrant(
    val conversationId: String?,
    val projectId: String?,
    val entryId: String,
    val policies: Map<VaultCapability, VaultPolicy>,
    val memberId: String? = null,
    val approved: Set<String> = emptySet(),
    val revision: String = "",
)

@Serializable
data class VaultState(
    val entries: List<VaultEntry> = emptyList(),
    val grants: List<VaultGrant> = emptyList(),
    val keepVersions: Int = 0,
    val keepDays: Int = 0,
    val historyMb: Long = 0L,
    val cacheMb: Long = 0L,
    val generation: String = "",
    val chatFolderId: String? = null,
    val chatScope: Set<String> = emptySet(),
    val seenDeliveries: Set<String>? = null,
    val deletedDocuments: Set<String> = emptySet(),
    val purgedEntries: Set<String> = emptySet(),
) {
    val attentionCount get() = entries.count { e -> e.attentionLinks.isNotEmpty() && visible(e) }
    internal fun scopeAt(id: String?): Set<String> = buildSet {
        for (e in ancestors(id)) {
            grants.filter { it.entryId == e.id && it.policies.values.any { p -> p != VaultPolicy.DENY } }
                .forEach { add("grant/${it.entryId}/${it.revision}") }
            e.links.filter { it.continuous }.forEach {
                add("link/${it.id}/${it.identity}/${it.mode}/${it.path}")
            }
        }
    }
    internal val chatFolder get() = chatFolderId?.let(byId::get)?.takeIf {
        it.folder && visible(it) && chatScope.containsAll(scopeAt(it.id))
    }
    internal fun locationMatches(expected: VaultState, id: String?) =
        scopeAt(id) == expected.scopeAt(id) &&
            ancestors(id).map { Triple(it.id, it.name, it.trashed) }.toList() ==
            expected.ancestors(id).map { Triple(it.id, it.name, it.trashed) }.toList()

    internal fun chatPath(label: String): String {
        chatFolder?.let { return path(it.id) }
        val names = entries.filter { it.parentId == null && !it.trashed }.mapTo(hashSetOf()) { it.name }
        var name = label
        var suffix = 2
        while (name in names) name = "$label (${suffix++})"
        return name
    }

    internal fun containsChatFolder(id: String) = ancestors(chatFolderId).any { it.id == id }
    internal fun approveChatScope(approved: Boolean): VaultState {
        val scope = scopeAt(chatFolderId)
        return if (approved || chatScope.containsAll(scope)) copy(chatScope = scope)
        else copy(chatFolderId = null, chatScope = emptySet())
    }
    internal fun unlink(link: VaultLink) = copy(entries = entries.map { e ->
        if (link !in e.links && e.links.none { it.folderLink == link.id }) e
        else e.copy(
            links = e.links.filterNot { it.id == link.id || it.folderLink == link.id },
            detachedPaths = if (link.folderLink != null && link in e.links) {
                e.detachedPaths + (link.folderLink to link.path)
            } else e.detachedPaths - link.id,
        )
    })
    internal fun numbered() = copy(entries = entries.map { it.numbered() })
    private val byId by lazy { entries.associateBy { it.id } }
    fun entry(id: String) = byId.getValue(id)
    fun ancestors(id: String?): Sequence<VaultEntry> = generateSequence(
        id?.let(byId::get),
    ) { child -> child.parentId?.let(byId::get) }
    fun path(id: String) = ancestors(id).toList().asReversed().joinToString("/") { it.name }
    fun visible(e: VaultEntry) = !e.trashed && ancestors(e.parentId).none { it.trashed }
    fun related(projectId: String? = null, taskId: String? = null) = entries.filter { e ->
        visible(e) && ancestors(e.id).any { projectId in it.projectIds || taskId in it.taskIds }
    }

    internal fun replace(e: VaultEntry) = copy(entries = entries.map { if (it.id == e.id) e else it })
    internal fun tree(id: String) = entries.filter { e -> ancestors(e.id).any { it.id == id } }
    internal fun checked() = apply {
        require(byId.size == entries.size)
        val links = entries.flatMap { it.links }
        val linkIds = links.mapTo(hashSetOf()) { it.id }
        require(linkIds.size == links.size)
        entries.forEach { entry ->
            checkName(entry.name)
            UUID.fromString(entry.id)
            require(entry.versions.isEmpty() == entry.folder)
            val versions = entry.allVersions()
            require(versions.map { it.id }.distinct().size == versions.size)
            versions.forEach {
                require(UUID.fromString(it.id).toString() == it.id)
                require(it.size >= 0 && it.chunks.size.toLong() == (it.size / BLOCK + if (it.size % BLOCK == 0L) 0 else 1))
                require(it.chunks.all(HEX::matches) && HEX.matches(it.hash))
            }
            entry.links.forEach { link ->
                UUID.fromString(link.id)
                checkPath(link.path)
                link.renameTo?.let(::checkName)
                require(link.folderLink == null || link.folderLink in linkIds)
                require(link.versionId == null || entry.versions.any { it.id == link.versionId })
                require(link.incoming == null || !entry.folder)
            }
            var up = entry.parentId
            var depth = 0
            while (up != null) {
                val parent = byId.getValue(up)
                require(parent.folder && ++depth < 256)
                up = parent.parentId
            }
        }
    }
}

internal fun newId(): String = UUID.randomUUID().toString()

internal fun checkName(name: String) {
    require(name.isNotBlank() && name != ".." && name != "." && name.toByteArray().size <= 255)
    require(name.none { it.isISOControl() || it == '/' || it == '\\' })
}

internal fun checkPath(path: String) {
    path.split('/').forEach { segment ->
        checkName(segment)
        require(!segment.trim().equals(".book", ignoreCase = true))
    }
}

internal const val PAGE_SIZE = 64 * 1024
private const val BLOCK = 1024 * 1024
private val HEX = Regex("[a-f0-9]{64}")
internal fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

data class VaultSlice(val text: String, val start: Long, val end: Long, val size: Long) {
    val truncated get() = start != 0L || end != size
}

internal class VaultBlocks(private val root: File) {
    fun file(hash: String): File {
        require(HEX.matches(hash))
        return File(root, hash)
    }

    fun put(hash: String, bytes: ByteArray) {
        val target = file(hash)
        if (target.exists() && target.length() == bytes.size.toLong() && digest(target.readBytes()) == hash) return
        check(root.isDirectory || root.mkdirs())
        val part = File.createTempFile("block", ".part", root)
        try {
            part.outputStream().use { it.write(bytes); it.fd.sync() }
            check(part.renameTo(target))
        } finally {
            part.delete()
        }
    }

    suspend fun capture(source: String, progress: (Long) -> Unit = {}, write: suspend (OutputStream) -> Unit): VaultVersion {
        val ctx = currentCoroutineContext()
        val hash = MessageDigest.getInstance("SHA-256")
        val chunks = mutableListOf<String>()
        val buffer = ByteArray(BLOCK)
        var used = 0
        var size = 0L
        fun commit() {
            if (used == 0) return
            val bytes = if (used == BLOCK) buffer else buffer.copyOf(used)
            val key = digest(bytes)
            put(key, bytes)
            chunks += key
            hash.update(bytes)
            size += used
            used = 0
            progress(size)
        }
        val stream = object : OutputStream() {
            override fun write(value: Int) {
                buffer[used++] = value.toByte()
                if (used == BLOCK) {
                    ctx.ensureActive()
                    commit()
                }
            }

            override fun write(bytes: ByteArray, off: Int, len: Int) {
                var index = off
                while (index < off + len) {
                    ctx.ensureActive()
                    val count = minOf(off + len - index, BLOCK - used)
                    bytes.copyInto(buffer, used, index, index + count)
                    used += count
                    index += count
                    if (used == BLOCK) commit()
                }
            }
        }
        write(stream)
        ctx.ensureActive()
        commit()
        return VaultVersion(newId(), System.currentTimeMillis(), size, hash.digest().toHexString(), chunks, source)
    }

    fun open(v: VaultVersion, start: Long = 0, end: Long = v.size): InputStream {
        require(start in 0..end && end <= v.size)
        if (start == end) return ByteArrayInputStream(byteArrayOf())
        val blocks = (start / BLOCK).toInt()..((end - 1) / BLOCK).toInt()
        val streams = blocks.asSequence().map { index ->
            val key = v.chunks[index]
            val source = file(key)
            val position = index.toLong() * BLOCK
            check(source.length() == minOf(BLOCK.toLong(), v.size - position))
            val bytes = source.readBytes()
            check(digest(bytes) == key)
            val from = (start - position).coerceAtLeast(0).toInt()
            val to = minOf(end - position, bytes.size.toLong()).toInt()
            ByteArrayInputStream(bytes, from, to - from)
        }.iterator()
        // SequenceInputStream.close() drains its enumeration, which would load the rest of a large file.
        return object : InputStream() {
            var block: InputStream? = null
            fun advance(): Boolean {
                if (block?.available() == 0) block = null
                if (block == null && streams.hasNext()) block = streams.next()
                return block != null
            }
            override fun read(): Int = if (advance()) block!!.read() else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int = when {
                len == 0 -> 0
                advance() -> block!!.read(b, off, len)
                else -> -1
            }
            override fun close() { block = null }
        }
    }

    fun text(v: VaultVersion): String {
        require(v.size <= me.rerere.rikkihub.data.files.FileManagerService.MAX_TEXT_BYTES)
        val bytes = open(v).use { it.readBytes() }
        check(digest(bytes) == v.hash)
        return bytes.decodeToString(throwOnInvalidSequence = true).also { require('\u0000' !in it) }
    }

    fun page(v: VaultVersion, index: Long): VaultSlice {
        val boundary = index * PAGE_SIZE
        val start = (boundary - 3).coerceAtLeast(0)
        val bytes = open(v, start, minOf(v.size, boundary + PAGE_SIZE + 1)).use { it.readBytes() }
        fun align(offset: Int): Int {
            var i = minOf(offset, bytes.size)
            while (i > 0 && i < bytes.size && bytes[i].toInt() and 0xc0 == 0x80) i--
            return i
        }
        val from = align((boundary - start).toInt())
        val to = align((boundary - start).toInt() + PAGE_SIZE)
        val text = bytes.decodeToString(from, to, throwOnInvalidSequence = true)
        require('\u0000' !in text)
        return VaultSlice(text, start + from, start + to, v.size)
    }

    fun slice(v: VaultVersion, offset: Long = 0L, limit: Int = 64 * 1024): VaultSlice {
        val start = offset.coerceIn(0L, v.size)
        val bytes = open(v, start, minOf(v.size, start + limit + 4)).use { it.readBytes() }
        var from = 0
        while (from < bytes.size && bytes[from].toInt() and 0xc0 == 0x80) from++
        require(from < 4)
        var to = minOf(from + limit, bytes.size)
        while (to > from && to < bytes.size && bytes[to].toInt() and 0xc0 == 0x80) to--
        val text = bytes.decodeToString(from, to, throwOnInvalidSequence = true)
        require('\u0000' !in text)
        return VaultSlice(text, start + from, start + to, v.size)
    }

    suspend fun splice(v: VaultVersion, range: VaultSlice, text: String, source: String) =
        capture(source) { out ->
            open(v, 0L, range.start).use { it.copyTo(out) }
            out.write(text.toByteArray())
            open(v, range.end).use { it.copyTo(out) }
        }

    fun reclaim(state: VaultState) {
        val live = state.entries.flatMap { it.allVersions() }.flatMapTo(hashSetOf()) { it.chunks }
        root.listFiles()?.filter { it.name !in live }?.forEach { it.delete() }
    }
}
