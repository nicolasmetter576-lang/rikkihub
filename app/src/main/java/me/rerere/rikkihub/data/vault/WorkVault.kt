package me.rerere.rikkihub.data.vault

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.core.Tool
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.board.WorkVersion
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.files.FileManagerRoot
import me.rerere.rikkihub.data.files.FileManagerService
import me.rerere.rikkihub.data.projects.ProjectStore
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.sync.restoreGeneration
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.utils.JsonInstant
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.File
import java.io.InputStream
import java.io.OutputStream

class WorkVault(
    internal val context: Context,
    internal val workspaces: WorkspaceRepository,
    internal val ledger: WorkLedger,
) : KoinComponent {
    internal val projects by inject<ProjectStore>()
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val root = File(context.filesDir, DIRECTORY)
    internal val blocks = VaultBlocks(File(root, "chunks"))
    internal val transfer = VaultTransfer(this)
    private val index = AtomicFile(File(root, "state.json"))
    private val _state = MutableStateFlow(VaultState())
    val state = _state.asStateFlow()
    private val _failure = MutableStateFlow(false)
    val failure = _failure.asStateFlow()
    internal val current get() = _state.value
    private val access by lazy { VaultAccess(this) }
    private val loaded = scope.async {
        val generation = restoreGeneration(context.noBackupFilesDir)
        storage.withLock {
            val saved = try {
                JsonInstant.decodeFromString<VaultState>(index.readFully().decodeToString()).checked().numbered()
            } catch (e: java.io.FileNotFoundException) {
                if (index.baseFile.exists() || File(root, "state.json.bak").exists()) throw e
                VaultState(generation = generation)
            }
            if (saved.generation == generation) _state.value = saved
            else commit(saved.detached().copy(generation = generation))
        }
    }

    private val maintenance = VaultMaintenanceController(
        scope = scope,
        stateFlow = _state,
        onRefresh = { transfer.refresh() },
        onClean = { clean() },
    )

    init {
        scope.launch {
            while (true) {
                try {
                    loaded.await()
                    ledger.observeVersions().conflate().collect { versions -> reconcile(versions) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (loaded.isCancelled) break
                    Log.w("WorkVault", "Chat documents remain available in the ledger", error)
                    delay(15_000)
                }
            }
        }
        scope.launch {
            try {
                loaded.await()
                maintenance.start()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _failure.value = true
                Log.e("WorkVault", "Cannot start vault synchronization", error)
            }
        }
    }

    internal suspend fun <T> locked(action: suspend () -> T): T = withContext(Dispatchers.IO) {
        loaded.await()
        storage.withLock { action() }
    }

    internal fun commit(next: VaultState) {
        if (next == current) return
        check(root.isDirectory || root.mkdirs())
        val stream = index.startWrite()
        try {
            stream.write(JsonInstant.encodeToString(next).toByteArray())
            index.finishWrite(stream)
        } catch (error: Throwable) {
            index.failWrite(stream)
            throw error
        }
        _state.value = next
    }

    internal fun update(entry: VaultEntry) = commit(current.replace(entry))

    internal fun put(
        parentId: String?,
        name: String,
        version: VaultVersion?,
        links: List<VaultLink> = emptyList(),
        projectId: String? = null,
        taskId: String? = null,
        renameDuplicate: Boolean = false,
        documentId: String? = null,
        separate: VaultLink? = null,
    ): VaultEntry {
        checkName(name)
        if (parentId != null) require(current.entry(parentId).let { it.folder && current.visible(it) })
        val names = current.entries.filter { it.parentId == parentId && !it.trashed }.mapTo(hashSetOf()) { it.name }
        var actualName = name
        if (renameDuplicate && name in names) {
            val extension = name.substringAfterLast('.', "").takeIf { it.isNotBlank() && version != null }?.let { ".$it" }.orEmpty()
            val base = name.removeSuffix(extension)
            var i = 2
            while (actualName in names) actualName = "$base (${i++})$extension"
            checkName(actualName)
        }
        require(actualName !in names)
        val now = System.currentTimeMillis()
        val entry = VaultEntry(
            newId(), parentId, actualName, version == null, now, now,
            versions = listOfNotNull(version), links = links,
            taskIds = setOfNotNull(taskId), projectIds = setOfNotNull(projectId), documentId = documentId,
            detachedPaths = separate?.folderLink?.let { mapOf(it to separate.path) }.orEmpty(),
        ).numbered()
        val before = separate?.let(current::unlink) ?: current
        commit(before.copy(entries = before.entries + entry))
        return entry
    }

    suspend fun create(
        parentId: String?, name: String, text: String?, projectId: String? = null, taskId: String? = null,
    ) = locked {
        val version = text?.let { blocks.capture("user") { out -> out.write(it.toByteArray()) } }
        put(parentId, name, version, projectId = projectId, taskId = taskId)
    }

    suspend fun importFile(
        parentId: String?, name: String, source: String, input: InputStream,
        projectId: String? = null, taskId: String? = null,
    ) = locked {
        val version = blocks.capture(source) { input.copyTo(it) }
        put(parentId, name, version, projectId = projectId, taskId = taskId, renameDuplicate = true)
    }

    internal suspend fun collectSelection(
        service: FileManagerService, source: FileManagerRoot, paths: Set<String>,
    ): List<String> {
        val failed = mutableListOf<String>()
        val seen = hashSetOf<String>()
        suspend fun add(path: String, parentId: String?): Unit = try {
            currentCoroutineContext().ensureActive()
            checkPath(path)
            val file = service.file(source, path)
            val name = path.substringAfterLast('/')
            if (file.isDirectory) {
                require(seen.add(file.canonicalPath))
                val dir = locked { put(parentId, name, null, renameDuplicate = true) }
                service.list(source, path).forEach { child -> add(child.path, dir.id) }
            } else {
                require(file.isFile)
                file.inputStream().use { importFile(parentId, name, "device", it) }
            }
            Unit
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed += path
        }
        paths.forEach { add(it, null) }
        return failed
    }

    private suspend fun reconcile(versions: List<WorkVersion>) = locked {
        val deliveries = versions.filter { it.taskId != null }
        val known = current.seenDeliveries
        if (known == null) {
            // A pre-upgrade version without an exact match may have been deliberately kept private.
            val byId = versions.associateBy { it.id }
            val references = ledger.referencedVersions()
            val primary = mutableMapOf<String, String>()
            val linked = current.entries.sortedBy { it.createdAt }.associate { entry ->
                val matches = entry.versions.mapNotNull { v ->
                    byId[v.workId]?.takeIf { it.sha256 == v.hash && it.bytes == v.size }
                }
                val chain = matches.firstOrNull()?.documentId
                if (chain != null) primary.putIfAbsent(chain, entry.id)
                val referenced = matches.map { it.id }.filter { it in references }
                entry.id to entry.copy(
                    documentId = chain?.takeIf { primary[it] == entry.id },
                    versions = entry.versions.map { v ->
                        if (v.workId in referenced) v.copy(snapshotId = v.workId) else v
                    },
                )
            }
            val entries = current.entries.map { linked.getValue(it.id) }
            commit(current.copy(entries = entries, seenDeliveries = deliveries.mapTo(mutableSetOf()) { it.id }))
            return@locked
        }
        for (work in deliveries.asReversed()) {
            if (work.id in known || work.documentId in current.deletedDocuments) continue
            val target = current.entries.filter { it.documentId == work.documentId }.minByOrNull { it.createdAt }
            if (target != null) {
                if (!current.visible(target) || target.versions.any { it.workId == work.id }) continue
                if (!current.chatScope.containsAll(current.scopeAt(target.id))) continue
                if (target.version().workId != work.previousId) continue
            }
            collectLocked(work, target)
        }
        val seen = deliveries.mapTo(mutableSetOf()) { it.id }
        if (seen != known) commit(current.copy(seenDeliveries = seen))
    }

    private fun chatFolder(): String {
        current.chatFolder?.let { return it.id }
        val created = put(null, current.chatPath(context.getString(R.string.vault_legacy)), null)
        commit(current.copy(chatFolderId = created.id, chatScope = emptySet()))
        return created.id
    }

    private suspend fun collectLocked(
        saved: WorkVersion, target: VaultEntry?, source: WorkLedger = ledger,
    ): VaultEntry {
        val version = blocks.capture("document/${saved.id}") { source.copyTo(saved.id, it) }
        check(version.hash == saved.sha256 && version.size == saved.bytes)
        val primary = saved.documentId.takeUnless { chain ->
            chain in current.deletedDocuments || current.entries.any { it.documentId == chain && it.id != target?.id }
        }
        if (target != null) {
            val next = addRevision(target.copy(documentId = target.documentId ?: primary), version)
            transfer.enqueue(next.id)
            return next
        }
        val member = projects.state.value.member(saved.conversationId)
        return put(chatFolder(), documentName(saved.label), version, taskId = member?.taskId,
            renameDuplicate = true, documentId = primary)
    }

    internal suspend fun collectDocument(
        versionId: String, expected: VaultState, target: VaultEntry? = null, source: WorkLedger = ledger,
    ): VaultEntry = locked {
        val saved = checkNotNull(source.version(versionId))
        current.entries.firstOrNull { e ->
            current.visible(e) && e.versions.any { it.workId == saved.id && it.hash == saved.sha256 && it.size == saved.bytes }
        }?.let { return@locked it }
        if (target == null) {
            val label = context.getString(R.string.vault_legacy)
            check(current.chatFolderId == expected.chatFolderId && current.chatScope == expected.chatScope &&
                current.chatPath(label) == expected.chatPath(label) && current.locationMatches(expected, current.chatFolderId))
            return@locked collectLocked(saved, null, source)
        }
        check(current.entry(target.id) == target && current.locationMatches(expected, target.id))
        val entry = if (!target.trashed) target else {
            check(current.entries.none { !it.trashed && it.name == target.name && it.parentId == target.parentId })
            check(current.ancestors(target.parentId).none { it.trashed })
            target.copy(trashed = false)
        }
        collectLocked(saved, entry, source)
    }

    internal suspend fun saveChat(
        conversation: String, label: String, text: String, target: VaultEntry?,
    ): WorkVersion {
        val previous = target?.version()?.let { v ->
            v.workId?.let { ledger.version(it) }?.takeIf { prior ->
                prior.kind == "DOCUMENT" && prior.sha256 == v.hash && prior.bytes == v.size &&
                    ledger.canContinue(conversation, prior)
            }
        }
        return ledger.save(conversation, label, text, previousId = previous?.id, requireCurrent = true)
    }

    internal suspend fun editDocument(
        previous: WorkVersion, text: String, expected: VaultState,
    ): WorkVersion = locked {
        val target = current.entries.filter { e -> e.versions.any { it.workId == previous.id && it.hash == previous.sha256 } }
            .minByOrNull { it.createdAt }
        if (target != null) {
            check(current.visible(target) && target.version().workId == previous.id && current.locationMatches(expected, target.id))
        } else check(previous.kind != "VAULT")
        val saved = ledger.save(previous.conversationId, previous.label, text, previousId = previous.id,
            requireCurrent = true, libraryOnly = previous.conversationId.isEmpty() && target != null)
        if (target != null) {
            try {
                collectLocked(saved, target)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (saved.kind == "VAULT") ledger.discardSnapshot(saved)
                throw failure
            }
        }
        saved
    }

    internal suspend fun canSend(v: VaultVersion) = withContext(Dispatchers.IO) {
        if (v.workId?.let { ledger.version(it) }?.let { it.kind in setOf("DOCUMENT", "VAULT") && it.sha256 == v.hash && it.bytes == v.size } == true) {
            true
        } else if (v.size > FileManagerService.MAX_TEXT_BYTES) false
        else try {
            blocks.text(v)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    internal suspend fun snapshot(entryId: String, versionId: String): WorkVersion = locked {
        val entry = current.entry(entryId)
        check(current.visible(entry))
        val version = entry.version(versionId)
        val match = version.workId?.let { ledger.version(it) }?.takeIf {
            it.kind in setOf("DOCUMENT", "VAULT") && it.sha256 == version.hash && it.bytes == version.size
        }
        // A library-only snapshot has no chat owner. Only an explicit send creates a chat reference.
        val work = match ?: ledger.snapshot(entryId, version.id, version.hash, entry.name, blocks.text(version))
        update(entry.copy(versions = entry.versions.map { v ->
            if (v.id == versionId) v.copy(snapshotId = work.id) else v
        }))
        work
    }

    suspend fun exportFile(entryId: String, versionId: String?, out: OutputStream) = locked {
        val entry = current.entry(entryId)
        check(current.visible(entry))
        val ctx = currentCoroutineContext()
        blocks.open(entry.version(versionId)).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                ctx.ensureActive()
                val size = input.read(buf)
                if (size < 0) break
                out.write(buf, 0, size)
            }
        }
    }

    internal suspend fun slice(v: VaultVersion, offset: Long = 0) =
        withContext(Dispatchers.IO) { blocks.slice(v, offset) }

    internal suspend fun findText(version: VaultVersion, query: String): Long? = withContext(Dispatchers.IO) {
        var offset = 0L
        var tail = ""
        try {
            while (offset < version.size) {
                currentCoroutineContext().ensureActive()
                val slice = blocks.slice(version, offset, 1024 * 1024 - 4)
                val value = tail + slice.text
                val match = value.indexOf(query, ignoreCase = true)
                if (match >= 0) return@withContext slice.start - tail.toByteArray().size + value.take(match).toByteArray().size
                tail = value.takeLast(query.length)
                offset = slice.end
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Binary content and unavailable blocks still participate in name searches.
        }
        null
    }

    suspend fun search(query: String): List<VaultEntry> = withContext(Dispatchers.IO) {
        if (_failure.value) return@withContext emptyList()
        loaded.await()
        val snapshot = current
        snapshot.entries.filter { e ->
            currentCoroutineContext().ensureActive()
            snapshot.visible(e) && (snapshot.path(e.id).contains(query, ignoreCase = true) ||
                !e.folder && findText(e.version(), query) != null)
        }
    }

    suspend fun organize(id: String, pinned: Boolean, starred: Boolean, archived: Boolean, tags: List<String>) = locked {
        update(current.entry(id).copy(pinned = pinned, starred = starred, archived = archived, tags = tags))
    }

    suspend fun attach(entryId: String, projectId: String? = null, taskId: String? = null) = locked {
        val entry = current.entry(entryId)
        update(entry.copy(projectIds = entry.projectIds + setOfNotNull(projectId), taskIds = entry.taskIds + setOfNotNull(taskId)))
    }

    internal suspend fun associate(id: String, projectIds: Set<String>, taskIds: Set<String>) = locked {
        update(current.entry(id).copy(projectIds = projectIds, taskIds = taskIds))
    }

    internal suspend fun editVersion(entryId: String, versionId: String, change: (VaultVersion) -> VaultVersion) = locked {
        val entry = current.entry(entryId)
        entry.version(versionId)
        update(entry.copy(versions = entry.versions.map { if (it.id == versionId) change(it) else it }))
    }

    suspend fun protect(entryId: String, versionId: String, reference: String) =
        editVersion(entryId, versionId) { it.copy(references = it.references + reference) }

    internal fun addRevision(entry: VaultEntry, version: VaultVersion, sourceLink: String? = null): VaultEntry {
        require(current.visible(entry))
        val next = entry.copy(
            versions = entry.versions + version.copy(number = (entry.versions.maxOfOrNull { it.number } ?: 0) + 1),
            modifiedAt = System.currentTimeMillis(),
            links = entry.links.map { link ->
                when {
                    link.id == sourceLink -> link.copy(base = version.hash, status = LinkStatus.SYNCED, incoming = null)
                    link.continuous && link.status in listOf(LinkStatus.SYNCED, LinkStatus.OFFLINE) ->
                        link.copy(status = LinkStatus.PENDING)
                    else -> link
                }
            },
        )
        update(next)
        return next
    }

    internal suspend fun save(id: String, versionId: String, range: VaultSlice, text: String) {
        locked {
            val entry = current.entry(id)
            require(entry.version().id == versionId)
            addRevision(entry, blocks.splice(entry.version(), range, text, "user"))
        }
        transfer.enqueue(id)
    }

    internal suspend fun restore(id: String, versionId: String, expected: String) {
        locked {
            val entry = current.entry(id)
            require(entry.version().id == expected)
            val old = entry.version(versionId)
            addRevision(entry, old.copy(
                id = newId(), createdAt = System.currentTimeMillis(), source = "restore/$versionId",
                label = "", locked = false, references = emptySet(), snapshotId = null, backup = false,
            ))
        }
        transfer.enqueue(id)
    }

    internal suspend fun move(id: String, parent: String?, name: String, includeFuture: Boolean) = locked {
        checkName(name)
        val entry = current.entry(id)
        if (parent != null) {
            require(current.entry(parent).let { it.folder && current.visible(it) })
            require(current.ancestors(parent).none { it.id == id })
        }
        require(current.entries.none { it.id != id && !it.trashed && it.parentId == parent && it.name == name })
        val links = entry.links.map { link ->
            when {
                link.folderLink == null -> link
                parent != entry.parentId -> link.copy(folderLink = null, renameTo = null)
                !entry.folder && link.continuous && name != entry.name && link.status == LinkStatus.SYNCED ->
                    link.copy(renameTo = name, status = LinkStatus.PENDING)
                else -> link
            }
        }
        val moved = entry.copy(parentId = parent, name = name, links = links, modifiedAt = System.currentTimeMillis())
        commit(current.replace(moved).approveChatScope(includeFuture && current.containsChatFolder(id)))
        if (links.any { it.renameTo != null }) transfer.enqueue(id)
    }

    internal suspend fun trash(id: String, deleted: Boolean) {
        locked {
            val entry = current.entry(id)
            if (!deleted) require(current.entries.none {
                it.id != id && !it.trashed && it.parentId == entry.parentId && it.name == entry.name
            })
            update(entry.copy(trashed = deleted, modifiedAt = System.currentTimeMillis()))
        }
        if (deleted) transfer.enqueue(id)
    }

    internal suspend fun purge(id: String, expected: List<VaultEntry>) = locked {
        val tree = current.tree(id)
        require(current.entry(id).trashed && expected.toSet() == tree.toSet())
        val removed = tree.mapTo(hashSetOf()) { it.id }
        val links = tree.flatMap { it.links }.mapTo(hashSetOf()) { it.id }
        val deleted = tree.mapNotNull { it.documentId }.toSet().filter { chain ->
            current.entries.filter { it.documentId == chain }.minBy { it.createdAt }.id in removed
        }
        commit(current.copy(
            entries = current.entries.filterNot { it.id in removed }.map { e ->
                if (e.links.none { it.folderLink in links }) e
                else e.copy(links = e.links.filterNot { it.folderLink in links })
            },
            grants = current.grants.filterNot { it.entryId in removed },
            deletedDocuments = current.deletedDocuments + deleted,
            purgedEntries = current.purgedEntries + removed,
            chatFolderId = current.chatFolderId?.takeUnless { it in removed },
        ))
        blocks.reclaim(current)
        pruneSnapshots()
    }

    internal suspend fun pruneSnapshots() {
        val live = buildMap<String, Pair<String, Long>> {
            for (entry in current.entries) for (v in entry.versions) {
                v.workId?.let { put(it, v.hash to v.size) }
            }
        }
        ledger.pruneSnapshots(live)
    }

    suspend fun readable(conversationId: String, entryId: String): Boolean {
        loaded.await()
        return access.allowed(conversationId, entryId, VaultCapability.READ)
    }

    suspend fun tools(conversationId: String): List<Tool> = try {
        loaded.await()
        access.tools(conversationId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w("WorkVault", "Vault unavailable; withholding tools", error)
        emptyList()
    }

    internal suspend fun grant(grant: VaultGrant, remove: Boolean = false, includeFuture: Boolean = false) = locked {
        require(grant.conversationId != null || grant.projectId != null)
        val others = current.grants.filterNot {
            it.entryId == grant.entryId && it.conversationId == grant.conversationId && it.projectId == grant.projectId
        }
        val changed = current.copy(grants = if (remove) others else others + grant.copy(revision = newId()))
        commit(changed.approveChatScope(includeFuture && current.containsChatFolder(grant.entryId)))
    }

    internal fun projectionStamp(conversationId: String): String {
        val project = projects.state.value
        val actor = project.member(conversationId) ?: return ""
        val projectId = project.tasks.find { it.id == actor.taskId }?.projectId ?: return ""
        val snapshot = current
        val grants = snapshot.grants.filter {
            if (it.conversationId == null) it.projectId == projectId
            else it.conversationId == conversationId && it.memberId == actor.id
        }
        if (grants.isEmpty()) return ""
        val scopeIds = grants.mapTo(hashSetOf()) { it.entryId }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        fun add(value: String) {
            val bytes = value.toByteArray()
            digest.update(bytes.size.toString().toByteArray())
            digest.update(0.toByte())
            digest.update(bytes)
        }
        add(actor.id)
        add(actor.taskId)
        add(projectId)
        ContextJournal.overrides().filter { it.conversationId.toString() == conversationId && it.key.startsWith("vault/${actor.id}/") }
            .forEach { change ->
                add(change.role)
                add(change.key)
                add(JsonInstant.encodeToString(change.rule))
            }
        grants.forEach { rule ->
            add(rule.entryId)
            add(rule.revision)
            add(rule.memberId.orEmpty())
            VaultCapability.entries.forEach { add((rule.policies[it] ?: VaultPolicy.DENY).name) }
        }
        for (entry in snapshot.entries) {
            if (snapshot.ancestors(entry.id).none { it.id in scopeIds }) continue
            add(entry.id)
            add(entry.parentId.orEmpty())
            add(entry.name)
            add(snapshot.visible(entry).toString())
            entry.versions.forEach { add(it.id); add(it.hash) }
        }
        return digest.digest().toHexString()
    }

    internal companion object {
        const val DIRECTORY = "work-vault"
        internal const val REFRESH_INTERVAL_MS = 45_000L
        internal const val INITIAL_CLEAN_DELAY_MS = 45_000L
        internal const val CLEAN_INTERVAL_MS = 3_600_000L
        val storage = Mutex()

        fun documentName(label: String): String {
            val name = label.substringAfterLast('/').map { if (it.isISOControl() || it == '\\') '_' else it }
                .joinToString("").take(72).trim().takeUnless { it.isBlank() || it == "." || it == ".." } ?: "document"
            return if ('.' in name) name else "$name.md"
        }
    }
}

/** True when at least one continuous link is eligible for periodic background refresh. */
internal fun VaultState.hasEligibleContinuousLinks(): Boolean = entries.any { entry ->
    entry.links.any { link ->
        link.continuous &&
            !link.paused &&
            !(entry.folder && link.folderLink != null) &&
            (visible(entry) || (entry.trashed && link.propagateDelete && !entry.folder))
    }
}

/** True when at least one ONCE link still has pending work left from an earlier run. */
internal fun VaultState.hasPendingOnceLinks(): Boolean = entries.any { entry ->
    entry.links.any { link ->
        link.mode == VaultMode.ONCE &&
            link.pending &&
            !link.paused &&
            !(entry.folder && link.folderLink != null) &&
            (visible(entry) || (entry.trashed && link.propagateDelete && !entry.folder))
    }
}

/**
 * Emits a tick every [intervalMs] ONLY while [stateFlow] contains at least one eligible continuous link;
 * emits [emptyFlow] otherwise so empty/local-only vaults schedule zero 45s timers.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun continuousRefreshTicker(
    stateFlow: Flow<VaultState>,
    intervalMs: Long = WorkVault.REFRESH_INTERVAL_MS,
    delayFn: suspend (Long) -> Unit = { delay(it) },
): Flow<Unit> = stateFlow
    .map { it.hasEligibleContinuousLinks() }
    .distinctUntilChanged()
    .flatMapLatest { eligible ->
        if (!eligible) {
            emptyFlow()
        } else {
            flow {
                while (true) {
                    delayFn(intervalMs)
                    emit(Unit)
                }
            }
        }
    }

/**
 * On-demand background scheduler for [WorkVault]:
 * 1. Recovers pending `ONCE` links once on startup without polling them every 45s.
 * 2. Runs 45s refresh ticks ONLY while eligible `continuous` links exist, executing [onRefresh]
 *    in a downstream conflated collector so stopping the ticker never aborts an in-flight commit.
 * 3. Runs [onClean] via an independent content-gated due timer (first due after 45s when non-empty,
 *    then at most hourly; cancelled when the vault becomes empty; coalesced across writes without
 *    pushing back the due deadline).
 */
internal class VaultMaintenanceController(
    private val scope: CoroutineScope,
    private val stateFlow: StateFlow<VaultState>,
    private val onRefresh: suspend () -> Unit,
    private val onClean: suspend () -> Unit,
    private val refreshIntervalMs: Long = WorkVault.REFRESH_INTERVAL_MS,
    private val initialCleanDelayMs: Long = WorkVault.INITIAL_CLEAN_DELAY_MS,
    private val cleanIntervalMs: Long = WorkVault.CLEAN_INTERVAL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
) {
    private val cleanLock = Any()
    private var lastCleanAtMs: Long? = null
    private var cleanJob: Job? = null
    private var refreshLoopJob: Job? = null
    private var cleanObserverJob: Job? = null

    fun start() {
        if (refreshLoopJob?.isActive == true) return
        refreshLoopJob = scope.launch {
            if (stateFlow.value.hasPendingOnceLinks()) {
                runRefreshSafely()
            }
            continuousRefreshTicker(stateFlow, refreshIntervalMs, delayFn)
                .conflate()
                .collect {
                    runRefreshSafely()
                }
        }
        cleanObserverJob = scope.launch {
            stateFlow
                .map { it.entries.isNotEmpty() }
                .distinctUntilChanged()
                .collect { hasEntries ->
                    updateCleanSchedule(hasEntries)
                }
        }
    }

    fun stop() {
        refreshLoopJob?.cancel()
        refreshLoopJob = null
        cleanObserverJob?.cancel()
        cleanObserverJob = null
        synchronized(cleanLock) {
            cleanJob?.cancel()
            cleanJob = null
        }
    }

    private suspend fun runRefreshSafely() {
        try {
            onRefresh()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
        } catch (e: Exception) {
            runCatching { Log.w("WorkVault", "Deferred vault maintenance", e) }
        }
    }

    private fun updateCleanSchedule(hasEntries: Boolean) {
        synchronized(cleanLock) {
            if (!hasEntries) {
                cleanJob?.cancel()
                cleanJob = null
                return
            }
            if (cleanJob?.isActive == true) {
                // Coalesce subsequent writes without pushing back the active deadline.
                return
            }
            val now = clock()
            val last = lastCleanAtMs
            val targetDeadline = if (last == null) {
                now + initialCleanDelayMs
            } else {
                maxOf(now + initialCleanDelayMs, last + cleanIntervalMs)
            }
            val initialWait = (targetDeadline - now).coerceAtLeast(0L)
            cleanJob = scope.launch {
                if (initialWait > 0L) delayFn(initialWait)
                while (stateFlow.value.entries.isNotEmpty()) {
                    try {
                        onClean()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        runCatching { Log.w("WorkVault", "Deferred vault clean", e) }
                    }
                    val finishedAt = clock()
                    synchronized(cleanLock) {
                        lastCleanAtMs = finishedAt
                    }
                    if (stateFlow.value.entries.isEmpty()) break
                    delayFn(cleanIntervalMs)
                }
                val self = currentCoroutineContext()[Job]
                synchronized(cleanLock) {
                    if (cleanJob === self) cleanJob = null
                }
            }
        }
    }
}
