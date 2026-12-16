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

private fun VaultState.retained(): VaultState {
    var historyLeft = if (historyMb == 0L) Long.MAX_VALUE else historyMb * 1024 * 1024
    var cacheLeft = if (cacheMb == 0L) Long.MAX_VALUE else cacheMb * 1024 * 1024
    val minimum = if (keepDays == 0) Long.MIN_VALUE else System.currentTimeMillis() - keepDays * 86_400_000L
    val remove = mutableSetOf<Pair<String, String>>()
    data class Candidate(val entryId: String, val version: VaultVersion, val distance: Int, val cached: Boolean)
    val all = entries.flatMap { e ->
        val old = e.versions.dropLast(1)
        old.mapIndexedNotNull { index, version ->
            if (version.protected || e.links.any { it.base == version.hash || it.versionId == version.id || it.pending }) null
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
    val kept = current.retained().entries.flatMap { it.allVersions() }.flatMapTo(hashSetOf()) { it.chunks }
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
    commit(current.retained())
    blocks.reclaim(current)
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
    val snapshot = current.copy(entries = selection.map { e ->
        e.copy(
            parentId = e.parentId?.takeIf { it in ids },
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
                val linkIds = saved.entries.flatMap { it.links }.associate { it.id to newId() }
                val ids = saved.entries.associate { it.id to newId() }
                val rootId = newId()
                val now = System.currentTimeMillis()
                val container = VaultEntry(rootId, null, "Restore-$now", true, now, now)
                val imported = saved.entries.map { e ->
                    val versions = e.versions.associate { it.id to newId() }
                    e.copy(
                        id = ids.getValue(e.id), parentId = e.parentId?.let(ids::getValue) ?: rootId,
                        versions = e.versions.map { v -> v.copy(id = versions.getValue(v.id)) },
                        links = e.links.map { link -> link.copy(
                            id = linkIds.getValue(link.id),
                            folderLink = link.folderLink?.let(linkIds::getValue),
                            versionId = link.versionId?.let(versions::getValue),
                            incoming = link.incoming?.copy(id = newId()),
                        ) },
                    )
                }
                commit(current.copy(entries = current.entries + container + imported).checked())
                container.id
            }
        }
    } finally {
        temp.delete()
    }
}

internal enum class VaultCloud { WEBDAV, S3 }

internal suspend fun WorkVault.cloud(
    source: VaultCloud, restoreName: String?, save: Boolean, folderId: String?, projectId: String?,
    history: Boolean, links: Boolean,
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
            temp.inputStream().use { importBackup(it) }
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
