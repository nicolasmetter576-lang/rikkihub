package me.rerere.rikkihub.data.vault

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.isToolEnabled
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.workspace.WorkspaceHandleClass
import me.rerere.rikkihub.data.workspace.WorkspaceOperationKind
import me.rerere.workspace.WorkspaceConfig
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceFileSystem
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceStorageArea.FILES
import me.rerere.workspace.ssh.SshWorkspaceBackend
import java.io.File
import java.io.FilterInputStream
import java.nio.file.Files

internal data class VaultProgress(
    val path: String,
    val bytes: Long = 0,
    val paused: Boolean = false,
    val failed: Boolean = false,
)

internal enum class Resolution { LIBRARY, WORKSPACE, BOTH, MERGE }

internal class VaultTransfer(private val vault: WorkVault) {
    private val ws = vault.workspaces
    private val ssh by lazy { vault.getKoin().get<SshWorkspaceBackend>() }
    private val local = WorkspaceFileSystem(WorkspaceConfig(maxListEntries = Int.MAX_VALUE))
    private val queue = Mutex()
    private val _progress = MutableStateFlow<VaultProgress?>(null)
    val progress = _progress.asStateFlow()
    @Volatile private var running: Job? = null
    private val state get() = vault.current

    fun pause(paused: Boolean) {
        _progress.value = _progress.value?.copy(paused = paused)
    }

    fun cancel() {
        running?.cancel()
        _progress.value = null
    }

    fun submit(name: String, task: suspend () -> Unit) = vault.scope.launch {
        queue.withLock {
            running = currentCoroutineContext().job
            _progress.value = VaultProgress(name)
            try {
                task()
                _progress.value = null
            } catch (cancelled: CancellationException) {
                _progress.value = null
                throw cancelled
            } catch (_: Exception) {
                _progress.value = VaultProgress(name, failed = true)
            } finally {
                running = null
            }
        }
    }

    private fun progress(bytes: Long) {
        if (running == null) return
        while (_progress.value?.paused == true) {
            running?.ensureActive()
            Thread.sleep(80)
        }
        running?.ensureActive()
        _progress.value = _progress.value?.copy(bytes = bytes)
    }

    private suspend fun identity(workspace: WorkspaceEntity): String {
        require(!workspace.isSandbox) { "Vault sync is not supported for cloud sandbox workspaces" }
        val endpoint = if (workspace.isSsh) checkNotNull(ws.remoteSubagentTarget(workspace.id)) else null
        return digest(listOf(
            workspace.id, workspace.root, workspace.createdAt,
            workspace.previousMode?.takeIf { workspace.mode == WorkspaceMode.NORMAL && it in setOf("BOOK", "HARNESS_MINIMAL") } ?: workspace.mode,
            endpoint?.host, endpoint?.port, endpoint?.username, endpoint?.remotePath, endpoint?.trustedFingerprint,
        ).joinToString("\u0000").toByteArray())
    }

    private suspend fun <T> access(id: String, block: suspend (WorkspaceEntity) -> T): T =
        ws.runtimeGate.withOperation(
            workspaceId = id,
            kind = WorkspaceOperationKind.FILE_OPERATION,
            handleClass = WorkspaceHandleClass.FILE_OPERATION,
            waitIfSealed = false,
        ) {
            val w = requireNotNull(ws.getById(id))
            require(!w.isSandbox) { "Vault sync is not supported for cloud sandbox workspaces" }
            require(w.filesReady)
            block(w)
        }

    private fun validate(path: String) {
        checkPath(path)
        require(path.trim() == path && !WorkspaceManager.isReservedFileToolPath("/workspace/$path"))
    }

    private suspend fun contents(workspace: WorkspaceEntity, path: String): VaultVersion {
        require(!workspace.isSandbox) { "Vault sync is not supported for cloud sandbox workspaces" }
        validate(path)
        return vault.blocks.capture("workspace/${workspace.id}/$path", ::progress) {
            if (workspace.isSsh) ssh.readLinkedFile(workspace.root, path, it)
            else ws.withFilesRoot(workspace.id) { root ->
                val file = File(root.canonicalFile, path)
                require(file == file.canonicalFile && file.isFile)
                file.inputStream().use { stream -> stream.copyTo(it) }
            }
        }
    }

    suspend fun listing(id: String, path: String) = access(id) { w ->
        if (path.isNotBlank()) validate(path)
        val files = if (w.isSsh) ssh.listLinkedFolder(w.root, path) else ws.withFilesRoot(id) { root ->
            val dir = File(root.canonicalFile, path)
            require(dir.canonicalFile == dir)
            local.list(root, path).filterNot { Files.isSymbolicLink(File(dir, it.name).toPath()) }
        }
        files
    }

    private suspend fun stat(id: String, path: String): WorkspaceFileEntry? {
        validate(path)
        val workspace = checkNotNull(ws.getById(id))
        require(!workspace.isSandbox) { "Vault sync is not supported for cloud sandbox workspaces" }
        if (workspace.isSsh) return ssh.linkedEntry(workspace.root, path)
        return ws.withFilesRoot(id) { root ->
            val file = File(root.canonicalFile, path)
            require(file.canonicalFile == file && !Files.isSymbolicLink(file.toPath()))
            if (!file.exists()) null else WorkspaceFileEntry(path, file.name, file.isDirectory, file.length(), file.lastModified())
        }
    }

    private suspend fun delete(w: WorkspaceEntity, path: String, hash: String) {
        require(!w.isSandbox) { "Vault sync is not supported for cloud sandbox workspaces" }
        validate(path)
        if (w.isLocal) {
            ws.withFilesRoot(w.id) { root -> local.deleteMatchingFile(root, path, hash) }
        } else ssh.deleteMatchingFile(w.root, path, hash)
    }

    private suspend fun publish(
        w: WorkspaceEntity, path: String, version: VaultVersion, expected: String?, resumeId: String? = null,
    ) {
        require(!w.isSandbox) { "Vault sync is not supported for cloud sandbox workspaces" }
        validate(path)
        val job = currentCoroutineContext().job
        val input = object : FilterInputStream(vault.blocks.open(version)) {
            var total = 0L
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                job.ensureActive()
                val n = super.read(b, off, len)
                if (n > 0) {
                    total += n
                    progress(total)
                }
                return n
            }
        }
        input.use {
            if (w.isLocal) {
                ws.withFilesRoot(w.id) { root ->
                    local.publishFile(root, path, input, expected, version.hash)
                }
            } else {
                ssh.publishFile(w.root, path, input, expected, version.hash, version.size, resumeId)
            }
        }
    }

    private fun accepts(link: VaultLink, path: String, folder: Boolean): Boolean {
        val relative = path.removePrefix(link.path + "/")
        fun items(s: String) = s.split(',', '，').map { it.trim().trim('/') }.filter(String::isNotBlank)
        if (items(link.exclude).any { relative == it || relative.startsWith("$it/") }) return false
        val includes = items(link.include)
        if (includes.isNotEmpty() && includes.none {
                relative == it || relative.startsWith("$it/") || folder && it.startsWith("$relative/")
            }) return false
        val extensions = items(link.extensions)
        return folder || extensions.isEmpty() || extensions.any {
            path.endsWith("." + it.trimStart('*', '.'), ignoreCase = true)
        }
    }

    suspend fun collect(
        workspaceId: String, path: String, parentId: String?, mode: VaultMode,
        include: String = "", exclude: String = "", extensions: String = "",
        projectId: String? = null, taskId: String? = null, move: Boolean = false,
    ): VaultEntry = vault.locked {
        require(!move || mode == VaultMode.COPY)
        access(workspaceId) { w ->
            validate(path)
            val link = VaultLink(newId(), w.id, path, mode, identity(w), "", LinkStatus.SYNCED,
                include = include, exclude = exclude, extensions = extensions)
            val item = checkNotNull(stat(w.id, path))
            require(!move || !item.isDirectory)
            val version = if (item.isDirectory) null else contents(w, path)
            val rootLink = link.copy(base = version?.hash.orEmpty())
            val entry = vault.put(parentId, item.name, version, listOf(rootLink), projectId, taskId, renameDuplicate = true)
            if (item.isDirectory) discover(w, entry, rootLink, rootLink)
            if (move && version != null) {
                delete(w, path, version.hash)
            }
            entry
        }
    }

    private suspend fun discover(w: WorkspaceEntity, directory: VaultEntry, parent: VaultLink, root: VaultLink) {
        val listing = listing(w.id, parent.path)
        val known = state.entries.filter { it.parentId == directory.id }
        val children = known.mapNotNull { e -> e.links.find { it.folderLink == root.id }?.let { e to it } }
        for (item in listing) {
            currentCoroutineContext().ensureActive()
            if (item.name.equals(".book", true) || !accepts(root, item.path, item.isDirectory)) continue
            if (known.any { it.detachedPaths[root.id] == item.path }) continue
            val existing = children.find { it.second.path == item.path }
            if (existing != null) {
                if (item.isDirectory && existing.first.folder && state.visible(existing.first) &&
                    existing.second.status == LinkStatus.SYNCED && !existing.second.paused &&
                    existing.second.identity == root.identity
                ) {
                    discover(w, existing.first, existing.second, root)
                }
                continue
            }
            val version = if (item.isDirectory) null else contents(w, item.path)
            val renamed = children.singleOrNull { (entry, link) ->
                version != null && !entry.folder && link.status == LinkStatus.SYNCED && !link.paused &&
                    link.renameTo == null && link.identity == root.identity && link.workspaceId == w.id &&
                    link.base == version.hash && entry.version().hash == link.base && state.visible(entry) &&
                    listing.none { it.path == link.path } && state.entry(entry.id).links.contains(link)
            }
            if (renamed != null && known.none { it.name == item.name }) {
                val (entry, old) = renamed
                vault.update(entry.copy(name = item.name, links = entry.links.map {
                    if (it == old) old.copy(path = item.path) else it
                }))
                continue
            }
            val child = parent.copy(id = newId(), path = item.path, folderLink = root.id,
                base = version?.hash.orEmpty(), status = LinkStatus.SYNCED)
            val entry = vault.put(directory.id, item.name, version, listOf(child), renameDuplicate = true)
            if (entry.folder) discover(w, entry, child, root)
        }
    }

    suspend fun projectModel(
        workspace: String, path: String, entry: VaultEntry, version: VaultVersion, checkRights: () -> Unit,
    ) = access(workspace) { w ->
        validate(path)
        require(w.mode != WorkspaceMode.FREEHAND &&
            w.isToolEnabled(BuiltinToolIds.WORKSPACE_WRITE_FILE))
        require(stat(w.id, path) == null) { "Target exists. Project from the library to resolve it." }
        checkRights()
        publish(w, path, version, null)
        vault.update(entry.copy(links = entry.links + VaultLink(
            newId(), w.id, path, VaultMode.ONCE, identity(w), version.hash, LinkStatus.SYNCED,
            versionId = version.id,
        )))
    }

    suspend fun project(
        entryId: String, workspaceId: String, path: String, mode: VaultMode, versionId: String? = null,
        moveSource: List<VaultEntry>? = null, includeFuture: Boolean = false,
    ) = vault.locked {
        val entry = state.entry(entryId)
        require(state.visible(entry))
        if (moveSource != null) {
            require(mode == VaultMode.ONCE)
            require(versionId == null || !entry.folder && entry.version().id == versionId)
            require(state.tree(entryId) == moveSource) { "Source changed before transfer" }
            require(moveSource.none { e -> e.links.any { it.pending } })
        }
        access(workspaceId) { w ->
            validate(path)
            val link = VaultLink(newId(), w.id, path, mode, identity(w), "", LinkStatus.PENDING,
                versionId = if (!entry.folder && mode == VaultMode.ONCE) entry.version(versionId).id else null)
            install(w, entry, link)
            if (state.containsChatFolder(entry.id)) vault.commit(state.approveChatScope(includeFuture))
            if (moveSource != null) {
                val transferred = state.tree(entryId)
                check(transferred.none { e -> e.links.any { it.pending } })
                check(transferred.map { it.copy(links = emptyList()) } == moveSource.map { it.copy(links = emptyList()) })
                vault.update(state.entry(entryId).copy(trashed = true))
            }
        }
    }

    private suspend fun install(w: WorkspaceEntity, entry: VaultEntry, link: VaultLink) {
        val previous = entry.links.filter { it.workspaceId == w.id && it.path == link.path }
        require(previous.none { it.continuous || it.pending })
        val next = entry.copy(links = entry.links + link)
        vault.update(next)
        if (next.folder) {
            val target = stat(w.id, link.path)
            if (target == null) ws.mkdir(w.id, FILES, link.path) else require(target.isDirectory)
            setLink(next, link.copy(status = LinkStatus.SYNCED))
            projectChildren(w, next, link, link.folderLink ?: link.id)
        } else reconcile(w, next, link)
    }

    private suspend fun projectChildren(w: WorkspaceEntity, parent: VaultEntry, link: VaultLink, rootId: String) {
        for (child in state.entries.filter { it.parentId == parent.id && !it.trashed }) {
            if (rootId in child.detachedPaths) continue
            val existing = child.links.firstOrNull { it.folderLink == rootId }
            if (existing != null) {
                if (child.folder && existing.status == LinkStatus.SYNCED && !existing.paused && existing.identity == link.identity) {
                    projectChildren(w, child, existing, rootId)
                }
                continue
            }
            val path = link.path + "/" + child.name
            if (!accepts(link, path, child.folder)) continue
            val destination = link.copy(
                id = newId(), path = path, folderLink = rootId, status = LinkStatus.PENDING,
                versionId = if (link.mode == VaultMode.ONCE && !child.folder) child.version().id else null,
            )
            // A folder refresh may discover a model edit before the child had its own target.
            if (!child.folder &&
                (child.version().source.startsWith("conversation/") || child.links.any { it.paused })
            ) {
                vault.update(child.copy(links = child.links + destination.copy(status = LinkStatus.REVIEW)))
            } else install(w, child, destination)
        }
    }

    private fun setLink(entry: VaultEntry, next: VaultLink) {
        val latest = state.entry(entry.id)
        vault.update(latest.copy(links = latest.links.map { if (it.id == next.id) next else it }))
    }

    private suspend fun reconcile(w: WorkspaceEntity, entry: VaultEntry, link: VaultLink) {
        check(!link.paused)
        val local = entry.version(link.versionId)
        if (link.renameTo != null) {
            val next = (link.path.substringBeforeLast('/', "") + "/" + link.renameTo).trimStart('/')
            validate(next)
            if (stat(w.id, next) != null || stat(w.id, link.path) == null ||
                contents(w, link.path).hash != link.base
            ) {
                setLink(entry, link.copy(status = LinkStatus.REVIEW, renameTo = null))
                return
            }
            ws.moveFile(w.id, link.path, next, overwrite = false)
            val moved = link.copy(path = next, renameTo = null, status = LinkStatus.SYNCED)
            setLink(entry, moved)
            reconcile(w, state.entry(entry.id), moved)
            return
        }
        val remote = stat(w.id, link.path)
        if (remote == null) {
            if (link.base.isNotEmpty()) {
                if (link.propagateDelete && local.hash == link.base && link.readsChanges) {
                    vault.update(entry.copy(trashed = true, links = entry.links.map {
                        if (it.id == link.id) it.copy(propagateDelete = false, status = LinkStatus.MISSING) else it
                    }))
                } else setLink(entry, link.copy(status = LinkStatus.MISSING))
                return
            }
            publish(w, link.path, local, null, link.id)
            setLink(entry, link.copy(base = local.hash, status = LinkStatus.SYNCED))
            return
        }
        require(!remote.isDirectory)
        val other = contents(w, link.path)
        when {
            other.hash == local.hash -> setLink(entry, link.copy(base = local.hash, status = LinkStatus.SYNCED))
            other.hash == link.base -> {
                publish(w, link.path, local, link.base, link.id)
                setLink(entry, link.copy(base = local.hash, status = LinkStatus.SYNCED))
            }
            local.hash == link.base && link.readsChanges -> vault.addRevision(entry, other, link.id)
            else -> setLink(entry, link.copy(status = LinkStatus.CONFLICT, incoming = other))
        }
    }

    fun enqueue(id: String) {
        if (state.entries.find { it.id == id }?.links?.none { it.continuous || it.pending } != false) return
        submit(state.entry(id).name) { refresh(id) }
    }

    suspend fun refresh(id: String? = null) {
        val selected = state.entries.filter { e -> id == null || e.id == id }
        for (entry in selected) for (saved in entry.links) {
            if (saved.mode == VaultMode.COPY || saved.mode == VaultMode.ONCE && !saved.pending) continue
            if (saved.paused) continue
            if (entry.folder && saved.folderLink != null) continue
            vault.locked {
                val latest = state.entries.firstOrNull { it.id == entry.id } ?: return@locked
                val link = latest.links.find { it == saved } ?: return@locked
                if (!state.visible(latest) && (!latest.trashed || !link.propagateDelete || latest.folder)) return@locked
                if (ws.getById(link.workspaceId) == null) {
                    setLink(latest, link.copy(status = LinkStatus.MISSING))
                    return@locked
                }
                try {
                    access(link.workspaceId) { w ->
                        when {
                            identity(w) != link.identity -> setLink(latest, link.copy(status = LinkStatus.REVIEW))
                            latest.trashed -> {
                                if (contents(w, link.path).hash == link.base) {
                                    delete(w, link.path, link.base)
                                    setLink(latest, link.copy(propagateDelete = false, status = LinkStatus.MISSING))
                                } else setLink(latest, link.copy(status = LinkStatus.REVIEW))
                            }
                            latest.folder -> {
                                if (stat(w.id, link.path)?.isDirectory != true) {
                                    setLink(latest, link.copy(status = LinkStatus.MISSING))
                                } else {
                                    if (link.readsChanges) discover(w, latest, link, link)
                                    if (link.mode != VaultMode.ORIGINAL) projectChildren(w, latest, link, link.id)
                                    setLink(latest, link.copy(status = LinkStatus.SYNCED))
                                }
                            }
                            else -> reconcile(w, latest, link)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    val active = state.entry(latest.id).links.firstOrNull { it.id == link.id } ?: return@locked
                    if (active.paused) return@locked
                    val status = if (active.status == LinkStatus.PENDING) LinkStatus.PENDING else LinkStatus.OFFLINE
                    setLink(latest, active.copy(status = status))
                }
            }
        }
    }

    suspend fun resolve(
        expected: VaultEntry, link: VaultLink, choice: Resolution, merged: String? = null,
    ): VaultEntry = vault.locked {
        val entry = state.entry(expected.id)
        check(entry.version().id == expected.version().id && state.visible(entry) && link in entry.links)
        check(link.status == LinkStatus.CONFLICT)
        val other = requireNotNull(link.incoming)
        access(link.workspaceId) { w ->
            check(identity(w) == link.identity)
            val remote = contents(w, link.path)
            if (remote.hash != other.hash) {
                setLink(entry, link.copy(incoming = remote))
                error("Workspace changed during comparison")
            }
            when (choice) {
                Resolution.WORKSPACE -> vault.addRevision(entry, other, link.id)
                Resolution.BOTH -> {
                    val parent = entry.parentId?.takeIf { state.scopeAt(it).isEmpty() }
                    vault.put(parent, entry.name, other, renameDuplicate = true, separate = link)
                }
                Resolution.LIBRARY, Resolution.MERGE -> {
                    val selected = if (choice == Resolution.LIBRARY) entry.version(link.versionId) else
                        vault.blocks.capture("merge") { it.write(checkNotNull(merged).toByteArray()) }
                    val archived = entry.copy(versions = entry.versions.dropLast(1) +
                        other.copy(number = entry.versions.maxOf { it.number } + 1) + entry.version())
                    publish(w, link.path, selected, other.hash, link.id)
                    if (choice == Resolution.LIBRARY) archived.copy(links = archived.links.map {
                        if (it.id != link.id) it else link.copy(base = selected.hash, incoming = null, status = LinkStatus.SYNCED)
                    }).also(vault::update) else vault.addRevision(archived, selected, link.id)
                }
            }
        }
    }

    suspend fun unlink(id: String, linkId: String) = vault.locked {
        vault.commit(state.unlink(state.entry(id).links.first { it.id == linkId }))
    }

    suspend fun configure(expected: VaultEntry, link: VaultLink, propagate: Boolean) = vault.locked {
        val entry = state.entry(expected.id)
        require(entry == expected && link in entry.links && state.visible(entry))
        val w = checkNotNull(ws.getById(link.workspaceId))
        if (link.status == LinkStatus.REVIEW) {
            val status = if (link.incoming != null) LinkStatus.CONFLICT else LinkStatus.PENDING
            setLink(entry, link.copy(identity = identity(w), status = status, propagateDelete = false))
        } else {
            require(!link.paused && link.continuous && identity(w) == link.identity)
            setLink(entry, link.copy(propagateDelete = propagate))
        }
    }
}
