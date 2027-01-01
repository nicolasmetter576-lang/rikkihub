package me.rerere.rikkihub.data.management.persistence

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.management.audit.AuditCapacityError
import me.rerere.rikkihub.data.management.audit.AuditEvent
import me.rerere.rikkihub.data.management.audit.ManagementAuditLog
import me.rerere.rikkihub.data.management.common.sha256Hex
import me.rerere.rikkihub.data.management.proposal.Proposal
import me.rerere.rikkihub.data.management.ports.ParticipationRecord
import me.rerere.rikkihub.data.management.ports.ParticipationPhase
import me.rerere.rikkihub.data.management.ports.StoreKind
import me.rerere.rikkihub.data.management.recovery.ManagementRetentionPolicy
import me.rerere.rikkihub.data.management.recovery.NoopPayloadCipher
import me.rerere.rikkihub.data.management.recovery.PayloadCipher
import me.rerere.rikkihub.data.management.recovery.RecyclePayloadMeta
import me.rerere.rikkihub.data.management.recovery.RecycleStore
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.encoding.Base64

/**
 * Lightweight standalone fence store for `noBackupFilesDir/management/fences/fences.json`.
 *
 * Constructed before Koin / Room / Keystore during cold start so Phase C admission and
 * [ManagementRuntime] share the exact same lock and file handle without any replacement window.
 */
class FileBackedFenceStore(
    val rootDir: File,
) : FenceStore {
    private val io = AtomicFileIO()
    private val fencesDir = File(rootDir, "fences")
    internal val fencesFile = File(fencesDir, "fences.json")
    private val fenceMutex = Mutex()

    enum class StartupFenceProbe {
        ABSENT,
        PRESENT,
        INVALID_OR_ERROR,
    }

    /**
     * Constant-time O(1) NOFOLLOW probe for `management/fences/fences.json`.
     * Symlinks, non-directories on parents, non-regular files, or I/O errors return [INVALID_OR_ERROR]
     * so startup stays fail-closed.
     */
    fun probeStartupFences(): StartupFenceProbe {
        for (dir in listOf(rootDir, fencesDir)) {
            try {
                val attrs = Files.readAttributes(
                    dir.toPath(),
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )
                if (attrs.isSymbolicLink || !attrs.isDirectory) {
                    return StartupFenceProbe.INVALID_OR_ERROR
                }
            } catch (_: NoSuchFileException) {
                return StartupFenceProbe.ABSENT
            } catch (_: Throwable) {
                return StartupFenceProbe.INVALID_OR_ERROR
            }
        }
        return try {
            val attrs = Files.readAttributes(
                fencesFile.toPath(),
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
            if (attrs.isRegularFile && !attrs.isSymbolicLink) {
                StartupFenceProbe.PRESENT
            } else {
                StartupFenceProbe.INVALID_OR_ERROR
            }
        } catch (_: NoSuchFileException) {
            StartupFenceProbe.ABSENT
        } catch (_: Throwable) {
            StartupFenceProbe.INVALID_OR_ERROR
        }
    }

    /** Synchronous strict read for cold-start slow path when [fencesFile] exists. */
    fun readStartupFencesSync(): List<FenceEntry> = readFenceListStrictSync()?.entries.orEmpty()

    private fun readFenceListStrictSync(): FenceList? {
        return when (probeStartupFences()) {
            StartupFenceProbe.ABSENT -> null
            StartupFenceProbe.INVALID_OR_ERROR -> throw IOException("Invalid or unreadable fences file: $fencesFile")
            StartupFenceProbe.PRESENT -> {
                val text = String(Files.readAllBytes(fencesFile.toPath()), StandardCharsets.UTF_8)
                JsonInstant.decodeFromString(FenceList.serializer(), text)
            }
        }
    }

    private suspend fun readFenceListStrict(): FenceList? = withContext(Dispatchers.IO) {
        readFenceListStrictSync()
    }

    override suspend fun install(entries: List<FenceEntry>) {
        fenceMutex.withLock {
            val existing = readFenceListStrict()?.entries.orEmpty()
            entries.forEach { entry ->
                require(existing.none { it.ref == entry.ref && it.proposalId != entry.proposalId }) {
                    "Fence is owned by another proposal"
                }
            }
            val merged = (existing + entries).distinctBy { it.ref }
            if (merged.isEmpty()) {
                withContext(Dispatchers.IO) {
                    Files.deleteIfExists(fencesFile.toPath())
                }
            } else {
                io.writeAtomic(fencesFile, FenceList.serializer(), FenceList(merged))
            }
        }
    }

    override suspend fun release(proposalId: String) {
        fenceMutex.withLock {
            val existing = readFenceListStrict()?.entries.orEmpty()
            val remaining = existing.filterNot { it.proposalId == proposalId }
            if (remaining.isEmpty()) {
                withContext(Dispatchers.IO) {
                    Files.deleteIfExists(fencesFile.toPath())
                }
            } else {
                io.writeAtomic(fencesFile, FenceList.serializer(), FenceList(remaining))
            }
        }
    }

    override suspend fun allFences(): List<FenceEntry> = fenceMutex.withLock {
        readFenceListStrict()?.entries.orEmpty()
    }

    /**
     * Deletes an empty legacy `fences.json` (`{"entries":[]}`) atomically inside [fenceMutex]
     * so future cold starts can take the O(1) absent fast-path.
     */
    suspend fun deleteFencesFileIfEmpty(): Boolean = fenceMutex.withLock {
        val existing = readFenceListStrict()?.entries ?: return@withLock false
        if (existing.isEmpty()) {
            withContext(Dispatchers.IO) {
                Files.deleteIfExists(fencesFile.toPath())
            }
        } else {
            false
        }
    }

    @kotlinx.serialization.Serializable
    private data class FenceList(val entries: List<FenceEntry>)
}

/**
 * `noBackupFilesDir/management/` 聚合后端。
 *
 * 布局：proposals/、journal/、audit/、participation/、fences/、recycle/。
 * 全部原子写（tmp+force+rename）或 append+force；读容忍尾部截断。
 */
class FileBackedManagementStore(
    private val rootDir: File,
    private val cipher: PayloadCipher = NoopPayloadCipher(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val fenceStore: FileBackedFenceStore = FileBackedFenceStore(rootDir),
) : ManagementProposalStore, ManagementJournal, ManagementAuditLog,
    ParticipationStore, FenceStore, RecycleStore {

    private val io = AtomicFileIO()
    private val proposalsDir = File(rootDir, "proposals")
    private val journalFile = File(rootDir, "journal/journal.log")
    private val auditFile = File(rootDir, "audit/audit.log")
    private val participationDir = File(rootDir, "participation")
    private val recycleDir = File(rootDir, "recycle")

    private val proposalMutex = Mutex()
    private val auditCapacityMutex = Mutex()
    private val participationMutex = Mutex()
    private val recycleMutex = Mutex()

    private val journalLedger = NdjsonLedger(journalFile, JournalEntry.serializer(), io)
    private val auditLedger = NdjsonLedger(auditFile, AuditEvent.serializer(), io)

    // ---------- ManagementProposalStore ----------

    private fun proposalFile(proposalId: String): File {
        require(proposalId.isNotBlank() && proposalId.none { it == '/' || it == '\\' }) {
            "unsafe proposal id"
        }
        return File(proposalsDir, "$proposalId.json")
    }

    // Keep existing encrypted skill envelopes and the older plain JSON readable during migration.
    private suspend fun writeProposal(proposal: Proposal) {
        val file = proposalFile(proposal.proposalId)
        val prefix = when {
            proposal.runId?.startsWith("config:") == true -> "config:1:"
            proposal.runId?.startsWith("skill:") == true -> "skill:1:"
            else -> return io.writeAtomic(file, Proposal.serializer(), proposal)
        }
        check(cipher.available) { "Encrypted review storage unavailable" }
        val bytes = cipher.encrypt(JsonInstant.encodeToString(proposal).encodeToByteArray())
        io.writeAtomicText(file, prefix + Base64.encode(bytes))
    }

    private suspend fun readProposal(file: File): Proposal? = withContext(Dispatchers.IO) {
        if (!file.isFile) return@withContext null
        val text = file.readText()
        val decoded = if (text.startsWith("skill:1:") || text.startsWith("config:1:")) {
            cipher.decrypt(Base64.decode(text.substringAfter(":1:"))).decodeToString()
        } else text
        JsonInstant.decodeFromString<Proposal>(decoded).also { require(it.proposalId == file.nameWithoutExtension) }
    }

    override suspend fun get(proposalId: String): Proposal? = proposalMutex.withLock {
        readProposal(proposalFile(proposalId))
    }

    override suspend fun put(proposal: Proposal) {
        proposalMutex.withLock {
            writeProposal(proposal)
        }
    }

    override suspend fun listAll(): List<Proposal> = proposalMutex.withLock {
        proposalsDir.listFiles { f -> f.extension == "json" }
            ?.mapNotNull { readProposal(it) }
            ?: emptyList()
    }

    override suspend fun deleteProposal(proposalId: String) {
        proposalMutex.withLock { proposalFile(proposalId).delete() }
    }

    /** 仅在启动对账后使用。提案最后删，中断后仍能按原归属核对并继续清理。 */
    internal suspend fun removeRetiredRecords(proposalIds: Set<String>, operationIds: Set<String>, extraPayloads: List<String>) =
        withContext(Dispatchers.IO) {
            val hashes = operationIds.mapTo(hashSetOf()) { sha256Hex(it) }
            val payloads = proposalIds + extraPayloads + hashes.map { "settings-$it" }
            recycleMutex.withLock {
                for (key in payloads) {
                    Files.deleteIfExists(recycleMetaFile(key).toPath())
                    Files.deleteIfExists(recycleBodyFile(key).toPath())
                }
            }
            participationMutex.withLock {
                for (hash in hashes) {
                    for (kind in StoreKind.entries) Files.deleteIfExists(File(participationDir, "${kind.name}-$hash.json").toPath())
                    Files.deleteIfExists(File(rootDir, "receipts/files/$hash.json").toPath())
                    Files.deleteIfExists(File(rootDir, "receipts/board_assets/$hash.json").toPath())
                }
            }
            journalLedger.rewrite { it.proposalId !in proposalIds }
            auditCapacityMutex.withLock {
                cachedAuditCount = auditLedger.rewrite { it.proposalId !in proposalIds }
            }
            proposalMutex.withLock {
                for (id in proposalIds) Files.deleteIfExists(proposalFile(id).toPath())
            }
        }

    /** 锁内读-改-写（状态机转移需要原子比较当前状态）。 */
    override suspend fun updateProposal(
        proposalId: String,
        block: (Proposal?) -> Proposal,
    ): Proposal = proposalMutex.withLock {
        val current = readProposal(proposalFile(proposalId))
        val next = block(current)
        writeProposal(next)
        next
    }

    // ---------- ManagementJournal ----------

    override suspend fun append(entry: JournalEntry) = journalLedger.appendEntry(entry)

    override suspend fun entriesForProposal(proposalId: String): List<JournalEntry> =
        journalLedger.readAll().filter { it.proposalId == proposalId }

    override suspend fun tail(limit: Int): List<JournalEntry> = journalLedger.readTail(limit)

    override suspend fun allJournalEntries(): List<JournalEntry> = journalLedger.readAll()

    // ---------- ManagementAuditLog ----------

    // 受 auditCapacityMutex 保护的内存条数缓存，消除每次 append 全文件读取与全量 JSON 解析
    private var cachedAuditCount: Int = -1

    override suspend fun append(event: AuditEvent) = auditCapacityMutex.withLock {
        // 容量上限：拒绝新写并提示，不默默删除恢复依据
        val size = if (cachedAuditCount >= 0) {
            cachedAuditCount
        } else {
            auditLedger.countNonBlankLines().also { cachedAuditCount = it }
        }
        if (size >= ManagementRetentionPolicy.AUDIT_MAX_ENTRIES) {
            throw AuditCapacityError(
                "audit log capacity ${ManagementRetentionPolicy.AUDIT_MAX_ENTRIES} reached"
            )
        }
        auditLedger.appendEntry(event)
        cachedAuditCount = size + 1
    }

    override suspend fun list(proposalId: String?, limit: Int): List<AuditEvent> =
        auditLedger.readAll()
            .let { if (proposalId == null) it else it.filter { e -> e.proposalId == proposalId } }
            .takeLast(limit)

    override suspend fun byId(auditEventId: String): AuditEvent? =
        auditLedger.readAll().find { it.auditEventId == auditEventId }

    override suspend fun allAuditEntries(): List<AuditEvent> = auditLedger.readAll()

    override suspend fun pruneBefore(cutoffMillis: Long, protectedProposalIds: Set<String>): Int =
        auditCapacityMutex.withLock {
            var removed = 0
            val keptCount = auditLedger.rewrite { e ->
                val keep = e.atMillis >= cutoffMillis || e.proposalId in protectedProposalIds
                if (!keep) removed++
                keep
            }
            cachedAuditCount = keptCount
            removed
        }

    // ---------- ParticipationStore ----------

    private fun participationFile(store: StoreKind, operationId: String): File {
        require(operationId.isNotBlank() && operationId.length <= 512)
        val safe = sha256Hex(operationId)
        return File(participationDir, "${store.name}-$safe.json")
    }

    override suspend fun write(store: StoreKind, record: ParticipationRecord) {
        participationMutex.withLock {
            io.writeAtomic(
                participationFile(store, record.operationId),
                ParticipationRecord.serializer(), record,
            )
        }
    }

    override suspend fun read(store: StoreKind, operationId: String): ParticipationRecord? =
        participationMutex.withLock {
            io.readJson(participationFile(store, operationId), ParticipationRecord.serializer())
        }

    override suspend fun allRecords(): List<ParticipationRecord> = participationMutex.withLock {
        participationDir.listFiles { f -> f.extension == "json" }
            ?.mapNotNull { io.readJson(it, ParticipationRecord.serializer()) }
            ?: emptyList()
    }

    override suspend fun pending(): List<ParticipationRecord> =
        allRecords().filter { it.phase == ParticipationPhase.INTENT || it.fenceHeld }

    // ---------- FenceStore ----------

    override suspend fun install(entries: List<FenceEntry>) = fenceStore.install(entries)

    override suspend fun release(proposalId: String) = fenceStore.release(proposalId)

    override suspend fun allFences(): List<FenceEntry> = fenceStore.allFences()

    internal suspend fun deleteFencesFileIfEmpty(): Boolean = fenceStore.deleteFencesFileIfEmpty()

    // ---------- RecycleStore ----------

    private fun recycleMetaFile(proposalId: String): File {
        proposalFile(proposalId) // identical safe identifier validation
        return File(recycleDir, "$proposalId.meta.json")
    }
    private fun recycleBodyFile(proposalId: String): File {
        proposalFile(proposalId)
        return File(recycleDir, "$proposalId.bin")
    }

    override suspend fun store(
        proposalId: String,
        payload: ByteArray,
        containsSecrets: Boolean,
    ): RecyclePayloadMeta = recycleMutex.withLock {
        val incomplete = containsSecrets && !cipher.available
        // 容量上限：超限拒绝而不是静默丢恢复依据
        val used = recycleDir.listFiles { f -> f.extension == "bin" }
            ?.sumOf { it.length() } ?: 0L
        if (used + payload.size > ManagementRetentionPolicy.RECYCLE_MAX_BYTES) {
            throw IllegalStateException("recycle store capacity reached")
        }
        recycleDir.mkdirs()
        val encrypted = containsSecrets && cipher.available
        if (!incomplete) {
            val bytes = if (encrypted) cipher.encrypt(payload) else payload
            io.writeAtomicText(
                recycleBodyFile(proposalId),
                java.util.Base64.getEncoder().encodeToString(bytes),
            )
        }
        val meta = RecyclePayloadMeta(
            proposalId = proposalId,
            createdAtMillis = nowMillis(),
            expiresAtMillis = nowMillis() +
                ManagementRetentionPolicy.RECYCLE_DAYS * 24L * 3600 * 1000,
            incomplete = incomplete,
            encrypted = encrypted,
            contentSha256 = sha256Hex(payload),
            sizeBytes = payload.size.toLong(),
        )
        io.writeAtomic(recycleMetaFile(proposalId), RecyclePayloadMeta.serializer(), meta)
        meta
    }

    override suspend fun load(proposalId: String): ByteArray? = recycleMutex.withLock {
        val meta = io.readJson(recycleMetaFile(proposalId), RecyclePayloadMeta.serializer())
            ?: return@withLock null
        if (meta.incomplete) return@withLock null
        val body = recycleBodyFile(proposalId)
        if (!body.isFile) return@withLock null
        if (meta.expiresAtMillis <= nowMillis()) return@withLock null
        val bytes = java.util.Base64.getDecoder().decode(body.readText(Charsets.UTF_8))
        val plain = if (meta.encrypted) cipher.decrypt(bytes) else bytes
        check(plain.size.toLong() == meta.sizeBytes && sha256Hex(plain) == meta.contentSha256) {
            "Recycle payload integrity mismatch"
        }
        plain
    }

    override suspend fun meta(proposalId: String): RecyclePayloadMeta? = recycleMutex.withLock {
        io.readJson(recycleMetaFile(proposalId), RecyclePayloadMeta.serializer())
    }

    override suspend fun listMetas(): List<RecyclePayloadMeta> = recycleMutex.withLock {
        recycleDir.listFiles { f -> f.name.endsWith(".meta.json") }
            ?.mapNotNull { io.readJson(it, RecyclePayloadMeta.serializer()) }
            ?: emptyList()
    }

    override suspend fun deletePayload(proposalId: String) {
        recycleMutex.withLock {
            recycleMetaFile(proposalId).delete()
            recycleBodyFile(proposalId).delete()
        }
    }

    /**
     * 清扫到期且不在 [protectedProposalIds] 保护集内的回收载荷，以及超过 24h 的孤儿 `.bin`/`.tmp`。
     */
    suspend fun pruneExpiredRecyclePayloads(
        nowMillis: Long = this.nowMillis(),
        protectedProposalIds: Set<String> = emptySet(),
    ): Int = recycleMutex.withLock {
        withContext(Dispatchers.IO) {
            if (!recycleDir.isDirectory) return@withContext 0
            val initialFiles = recycleDir.listFiles().orEmpty()
            var removed = 0
            val retainedPrefixes = HashSet<String>()
            val orphanCutoff = nowMillis - ORPHAN_RECYCLE_GRACE_MILLIS

            for (file in initialFiles) {
                if (!file.isFile || !file.name.endsWith(".meta.json")) continue
                val fileProposalId = file.name.removeSuffix(".meta.json")
                if (fileProposalId in protectedProposalIds) {
                    retainedPrefixes += fileProposalId
                    continue
                }
                val meta = runCatching {
                    io.readJson(file, RecyclePayloadMeta.serializer())
                }.getOrNull()
                if (meta == null) {
                    if (file.lastModified() < orphanCutoff) {
                        val metaDeleted = file.delete()
                        val bodyDeleted = File(recycleDir, "$fileProposalId.bin").delete()
                        if (metaDeleted || bodyDeleted) removed++
                    } else {
                        retainedPrefixes += fileProposalId
                    }
                    continue
                }
                if (meta.proposalId in protectedProposalIds || meta.expiresAtMillis > nowMillis) {
                    retainedPrefixes += fileProposalId
                    retainedPrefixes += meta.proposalId
                    continue
                }
                val bodyDeleted = File(recycleDir, "${meta.proposalId}.bin").delete()
                val metaDeleted = file.delete()
                if (metaDeleted || bodyDeleted) removed++
            }

            for (file in recycleDir.listFiles().orEmpty()) {
                if (!file.isFile) continue
                val name = file.name
                if (name.endsWith(".meta.json")) continue
                val prefix = when {
                    ".meta.json.tmp-" in name -> name.substringBefore(".meta.json.tmp-")
                    ".bin.tmp-" in name -> name.substringBefore(".bin.tmp-")
                    name.endsWith(".bin") -> name.removeSuffix(".bin")
                    name.contains(".tmp") -> name.substringBefore(".tmp")
                    else -> continue
                }
                if (prefix in protectedProposalIds || prefix in retainedPrefixes) continue
                if (file.lastModified() < orphanCutoff && file.delete()) {
                    removed++
                }
            }
            removed
        }
    }

    private companion object {
        const val ORPHAN_RECYCLE_GRACE_MILLIS = 24L * 60 * 60 * 1000L
    }
}
