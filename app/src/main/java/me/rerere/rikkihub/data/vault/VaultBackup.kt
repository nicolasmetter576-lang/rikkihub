package me.rerere.rikkihub.data.vault

import io.ktor.client.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.sync.s3.S3Client
import me.rerere.rikkihub.data.sync.webdav.WebDavClient
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal fun VaultState.detached() = copy(
    grants = emptyList(),
    chatFolderId = null,
    chatScope = emptySet(),
    entries = entries.map { e ->
        e.copy(links = e.links.map { link ->
            if (link.continuous || link.pending) link.copy(
                status = LinkStatus.REVIEW, propagateDelete = false, identity = "", renameTo = null,
            ) else link
        })
    },
)

internal data class VaultSpace(
    val used: Long,
    val history: Long,
    val trash: Long,
    val cached: Long,
    val reclaimable: Long,
)

private fun VaultState.retained(referenced: Set<String>): VaultState {
    var historyLeft = if (historyMb == 0L) Long.MAX_VALUE else historyMb * 1024 * 1024
    var cacheLeft = if (cacheMb == 0L) Long.MAX_VALUE else cacheMb * 1024 * 1024
    val minimum = if (keepDays == 0) Long.MIN_VALUE else System.currentTimeMillis() - keepDays * 86_400_000L
    val remove = mutableSetOf<Pair<String, String>>()
    data class Candidate(val entryId: String, val version: VaultVersion, val distance: Int, val cached: Boolean)
    val all = entries.flatMap { e ->
        val old = e.versions.dropLast(1)
        old.mapIndexedNotNull { index, version ->
            if (version.protected || version.workId in referenced || e.links.any { it.base == version.hash || it.versionId == version.id || it.pending }) null
            else Candidate(e.id, version, old.size - index, e.links.isNotEmpty())
        }
    }
    for ((entryId, version, distance, cached) in all.sortedByDescending { it.version.createdAt }) {
        if (version.createdAt < minimum || (keepVersions > 0 && distance >= keepVersions) ||
            version.size > historyLeft || (cached && version.size > cacheLeft)
        ) remove += entryId to version.id else {
            historyLeft -= version.size
            if (cached) cacheLeft -= version.size
        }
    }
    return copy(entries = entries.map { e -> e.copy(versions = e.versions.filterNot { (e.id to it.id) in remove }) })
}

internal suspend fun WorkVault.space() = locked {
    val stored = File(root, "chunks").listFiles().orEmpty()
    val kept = current.retained(ledger.referencedVersions()).entries.flatMap { it.allVersions() }.flatMapTo(hashSetOf()) { it.chunks }
    VaultSpace(
        stored.sumOf { it.length() },
        current.entries.sumOf { e -> e.versions.dropLast(1).sumOf { it.size } },
        current.entries.filterNot(current::visible).sumOf { e -> e.allVersions().sumOf { it.size } },
        current.entries.filter { e -> e.links.any { it.readsChanges } }.sumOf { it.versions.lastOrNull()?.size ?: 0L },
        stored.filterNot { it.name in kept }.sumOf { it.length() },
    )
}

internal suspend fun WorkVault.retention(versions: Int, days: Int, history: Long, cache: Long) = locked {
    require(versions >= 0 && days >= 0 && history in 0..Int.MAX_VALUE.toLong() && cache in 0..Int.MAX_VALUE.toLong())
    commit(current.copy(keepVersions = versions, keepDays = days, historyMb = history, cacheMb = cache))
}

internal suspend fun WorkVault.clean() = locked {
    commit(current.retained(ledger.referencedVersions()))
    blocks.reclaim(current)
    pruneSnapshots()
}

private suspend fun writeSelection(zip: ZipOutputStream, state: VaultState, directory: File, prefix: String): Int {
    zip.putNextEntry(ZipEntry(prefix + "state.json"))
    zip.write(JsonInstant.encodeToString(state.detached()).toByteArray())
    zip.closeEntry()
    val blocks = VaultBlocks(File(directory, "chunks"))
    val keys = state.entries.flatMap { it.allVersions() }.flatMapTo(linkedSetOf()) { it.chunks }
    keys.forEach { key ->
        currentCoroutineContext().ensureActive()
        val block = blocks.file(key)
        check(block.length() in 1..1_048_576L)
        val bytes = block.readBytes()
        check(digest(bytes) == key)
        zip.putNextEntry(ZipEntry(prefix + "chunks/" + key))
        zip.write(bytes)
        zip.closeEntry()
    }
    return keys.size + 1
}

internal suspend fun backupVault(filesDir: File, zip: ZipOutputStream): Int = WorkVault.storage.withLock {
    val directory = File(filesDir, WorkVault.DIRECTORY)
    val index = File(directory, "state.json")
    if (!index.isFile) return@withLock 0
    val state = JsonInstant.decodeFromString<VaultState>(index.readText()).checked()
    writeSelection(zip, state, directory, WorkVault.DIRECTORY + "/")
}

internal fun InputStream.readVaultPart(size: Long, index: Boolean): ByteArray {
    require(size in 1..if (index) 64L * 1024 * 1024 else 1_048_576L)
    val result = ByteArray(size.toInt())
    java.io.DataInputStream(this).readFully(result)
    require(read() == -1)
    return result
}

internal fun prepareVaultRestore(filesDir: File) {
    val directory = File(filesDir, WorkVault.DIRECTORY)
    if (!directory.exists()) return
    val index = File(directory, "state.json")
    val state = JsonInstant.decodeFromString<VaultState>(index.readText()).checked().detached()
    val blocks = VaultBlocks(File(directory, "chunks"))
    blocks.verify(state)
    index.writeText(JsonInstant.encodeToString(state))
}

private fun VaultBlocks.verify(state: VaultState) {
    state.entries.flatMap { it.allVersions() }.forEach { v ->
        val sha = java.security.MessageDigest.getInstance("SHA-256")
        open(v).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                sha.update(buffer, 0, n)
            }
        }
        check(sha.digest().toHexString() == v.hash)
    }
}

internal suspend fun WorkVault.backup(
    output: OutputStream, folderId: String?, projectId: String?, history: Boolean, links: Boolean,
) = locked {
    val selection = when {
        folderId != null -> current.tree(folderId)
        projectId != null -> {
            val tasks = projects.state.value.tasks.filter { it.projectId == projectId }.map { it.id }
            current.entries.filter { e -> current.ancestors(e.id).any { a ->
                projectId in a.projectIds || a.taskIds.any { it in tasks }
            } }
        }
        else -> current.entries
    }
    val ids = selection.mapTo(hashSetOf()) { it.id }
    val linkKeys = selection.flatMap { it.links }.mapTo(hashSetOf()) { it.id }
    val snapshot = current.copy(seenDeliveries = null, deletedDocuments = emptySet(), purgedEntries = emptySet(), entries = selection.map { e ->
        e.copy(
            parentId = e.parentId?.takeIf { it in ids },
            trashed = e.trashed || e.parentId !in ids && !current.visible(e),
            documentId = null,
            detachedPaths = if (links) e.detachedPaths.filterKeys { it in linkKeys } else emptyMap(),
            versions = if (history) e.versions else e.versions.filter { v ->
                e.versions.last().id == v.id || links && e.links.any { it.versionId == v.id && it.pending }
            },
            links = if (links) e.links.map { link ->
                link.copy(
                    folderLink = link.folderLink?.takeIf { it in linkKeys },
                    versionId = link.versionId?.takeIf { history || link.pending || it == e.versions.lastOrNull()?.id },
                )
            } else emptyList(),
            projectIds = if (links) e.projectIds else emptySet(),
            taskIds = if (links) e.taskIds else emptySet(),
        )
    })
    ZipOutputStream(output.buffered()).use { writeSelection(it, snapshot, root, "") }
}

internal data class VaultRestore(
    val added: List<String>,
    val history: List<Pair<String, String>>,
    val review: Int,
    val skipped: Map<Skip, List<String>>,
) {
    enum class Skip { DELETED, IDENTITY, SHARED, PARENT }
}

private fun WorkVault.mergeBackup(saved: VaultState): VaultRestore {
    val entries = current.entries.associateByTo(linkedMapOf()) { it.id }
    val added = mutableListOf<String>()
    val history = mutableListOf<Pair<String, String>>()
    val skipped = mutableMapOf<String, VaultRestore.Skip>()
    val names = entries.values.filterNot { it.trashed }.mapTo(hashSetOf()) { it.parentId to it.name }
    val linkIds = saved.entries.flatMap { it.links }.associate { it.id to newId() }
    var review = 0
    for (item in saved.entries.sortedBy { saved.ancestors(it.id).count() }) {
        val local = entries[item.id]
        val parent = item.parentId
        val ancestors = saved.ancestors(parent)
        val reason = when {
            item.id in current.purgedEntries || local != null && (!current.visible(local) || !saved.visible(item)) -> VaultRestore.Skip.DELETED
            local != null && local.folder != item.folder -> VaultRestore.Skip.IDENTITY
            local == null && parent != null && (parent !in entries || parent in skipped) -> VaultRestore.Skip.PARENT
            else -> null
        }
        if (reason != null) {
            skipped[item.id] = reason
            continue
        }
        if (local != null) {
            val prior = local.allVersions().associateBy { it.id }
            if (item.allVersions().any { version ->
                    prior[version.id]?.let { it.hash != version.hash || it.size != version.size } == true
                }) {
                skipped[item.id] = VaultRestore.Skip.IDENTITY
                continue
            }
            val missing = item.versions.filter { it.id !in prior }
            if (missing.isEmpty()) continue
            // Additional history is readable through any existing file or directory grant.
            if (current.scopeAt(item.id).any { it.startsWith("grant/") }) {
                skipped[item.id] = VaultRestore.Skip.SHARED
                continue
            }
            val restored = missing.map { it.copy(backup = true, number = 0) }
            entries[item.id] = local.copy(versions = restored + local.versions)
            restored.forEach { history += item.id to it.id }
        } else {
            // Check the actual local ancestry. Existing folders may have moved since this backup.
            if (ancestors.any { ancestor ->
                    ancestor.id !in added && current.scopeAt(ancestor.id).isNotEmpty()
                }) {
                skipped[item.id] = VaultRestore.Skip.SHARED
                continue
            }
            var name = item.name
            var i = 2
            while (!item.trashed && !names.add(parent to name)) {
                val ext = item.name.substringAfterLast('.', "").takeIf { !item.folder && it.isNotBlank() }?.let { ".$it" }.orEmpty()
                name = item.name.removeSuffix(ext).take(72) + " (${i++})" + ext
                checkName(name)
            }
            val links = item.links.map { link ->
                if (link.status == LinkStatus.REVIEW) review++
                link.copy(
                    id = linkIds.getValue(link.id),
                    folderLink = link.folderLink?.let { linkIds[it] },
                    identity = "", propagateDelete = false, renameTo = null,
                )
            }
            entries[item.id] = item.copy(
                name = name, links = links, documentId = null,
                trashed = item.trashed || !saved.visible(item) && ancestors.none { entries[it.id]?.trashed == true },
                detachedPaths = item.detachedPaths.filterKeys { it in linkIds }.mapKeys { linkIds.getValue(it.key) },
            )
            added += item.id
        }
    }
    val included = added.flatMapTo(hashSetOf()) { id -> entries.getValue(id).links.map { it.id } }
    for (id in added) {
        val item = entries.getValue(id)
        if (item.links.any { it.folderLink != null && it.folderLink !in included }) {
            entries[id] = item.copy(links = item.links.map { it.copy(folderLink = it.folderLink?.takeIf(included::contains)) })
        }
    }
    commit(current.copy(entries = entries.values.toList()).checked())
    return VaultRestore(added, history, review, skipped.entries.groupBy({ it.value }, { saved.path(it.key) }))
}

internal suspend fun WorkVault.importBackup(input: InputStream) = withContext(Dispatchers.IO) {
    val temp = File.createTempFile("vault-", ".zip", context.cacheDir)
    try {
        temp.outputStream().use { input.copyTo(it) }
        locked {
            ZipFile(temp).use { zip ->
                val index = requireNotNull(zip.getEntry("state.json"))
                val data = zip.getInputStream(index).use { it.readVaultPart(index.size, true).decodeToString() }
                val saved = JsonInstant.decodeFromString<VaultState>(data).checked().detached()
                val chunks = saved.entries.flatMap { it.allVersions() }.flatMapTo(linkedSetOf()) { it.chunks }
                chunks.forEach { key ->
                    currentCoroutineContext().ensureActive()
                    val part = requireNotNull(zip.getEntry("chunks/$key"))
                    val bytes = zip.getInputStream(part).use { it.readVaultPart(part.size, false) }
                    check(digest(bytes) == key)
                    blocks.put(key, bytes)
                }
                blocks.verify(saved)
                mergeBackup(saved.numbered())
            }
        }
    } finally {
        temp.delete()
    }
}

internal enum class VaultCloud { WEBDAV, S3 }

internal suspend fun WorkVault.cloud(
    source: VaultCloud, restoreName: String?, save: Boolean, folderId: String?, projectId: String?,
    history: Boolean, links: Boolean, restored: ((VaultRestore) -> Unit)? = null,
): List<String> = withContext(Dispatchers.IO) {
    val settings = getKoin().get<SettingsStore>().settingsFlow.value
    val client = getKoin().get<HttpClient>()
    val dav = if (source == VaultCloud.WEBDAV) WebDavClient(settings.webDavConfig, client) else null
    val s3 = S3Client(settings.s3Config, client)
    val folder = "rikkihub-vault"
    dav?.ensureCollectionExists(folder)?.getOrThrow()
    val valid = Regex("vault-[0-9-]+[.]zip")
    if (!save && restoreName == null) {
        val names = dav?.list(folder)?.getOrThrow()?.map { it.displayName } ?:
            s3.listObjects(prefix = "$folder/").getOrThrow().objects.map { it.key.removePrefix("$folder/") }
        return@withContext names.filter(valid::matches).sortedDescending()
    }
    val temp = File.createTempFile("vault-", ".zip", context.cacheDir)
    try {
        if (restoreName != null) {
            require(valid.matches(restoreName))
            val key = "$folder/$restoreName"
            if (dav != null) dav.downloadToFile(key, temp).getOrThrow()
            else s3.downloadObjectToFile(key, temp).getOrThrow()
            val result = temp.inputStream().use { importBackup(it) }
            withContext(Dispatchers.Main) { restored?.invoke(result) }
        } else {
            temp.outputStream().use { backup(it, folderId, projectId, history, links) }
            val key = "$folder/vault-${System.currentTimeMillis()}.zip"
            if (dav != null) dav.put(key, temp, "application/zip").getOrThrow()
            else s3.putObject(key, temp, "application/zip").getOrThrow()
        }
        emptyList()
    } finally {
        temp.delete()
    }
}
