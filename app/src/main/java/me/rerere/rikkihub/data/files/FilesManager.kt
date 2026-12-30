package me.rerere.rikkihub.data.files

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.core.net.toFile
import androidx.core.net.toUri
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.DigestInputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.AIAvatar
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isTemporaryImagePreview
import me.rerere.ai.ui.withoutImageStageMetadata
import me.rerere.rikkihub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.common.android.Logging
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.db.entity.ManagedFileEntity
import me.rerere.rikkihub.data.repository.FilesRepository
import me.rerere.rikkihub.data.workspace.resolveSafeLocalFile
import me.rerere.rikkihub.data.workspace.workspacePath
import me.rerere.rikkihub.service.agyFileDigest
import me.rerere.rikkihub.service.agyFileUrl
import me.rerere.rikkihub.service.attachmentDigest
import me.rerere.rikkihub.service.identifiedFile
import me.rerere.rikkihub.utils.exportImage
import me.rerere.rikkihub.utils.isAllowedFileType
import me.rerere.rikkihub.utils.exportImageFile
import me.rerere.rikkihub.utils.getActivity
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.uuid.Uuid

class FilesManager(
    private val context: Context,
    private val repository: FilesRepository,
    private val appScope: AppScope,
    /** Durable retention for released attachments; null only in detached tests. */
    private val retentionDao: me.rerere.rikkihub.data.db.dao.AttachmentRetentionDAO? = null,
) {
    companion object {
        private const val TAG = "FilesManager"
        /** Same bounded window as conversation-command releases. */
        const val RELEASE_RETENTION_MILLIS: Long = 24L * 60 * 60 * 1000
        private const val SYNC_SQL_CHUNK_SIZE = 500
    }

    /**
     * Sweep step for one expired retention entry whose references were re-checked by
     * the caller: deletes the file and managed row (canonical-checked, under the same
     * mutex as [deleteManagedUpload]); true when nothing is left on disk.
     *
     * [stillFree] is the caller's last in-memory reference check. It runs under the lease
     * lock together with the lease check and the disk delete (as the storage page does),
     * so a reference or lease added after the caller's batch snapshot keeps the file.
     */
    suspend fun deleteRetainedUpload(relativePath: String, stillFree: () -> Boolean): Boolean =
        deleteManagedMutex.withLock {
            withContext(Dispatchers.IO) {
                val entity = repository.getByPath(relativePath)
                val file = if (entity != null) {
                    if (entity.folder != FileFolders.UPLOAD) return@withContext false
                    resolveUploadFile(entity) ?: return@withContext false
                } else {
                    File(context.filesDir, relativePath)
                        .takeIf { it.canonicalFile.parentFile == uploadDir().canonicalFile }
                        ?: return@withContext false
                }
                val outcome = attachmentLeases.withLeaseLock {
                    if (stillFree()) attachmentLeases.guardedDeleteIfUnleased(relativePath, file) else null
                }
                if (outcome !is LeaseDeleteResult.Deleted) return@withContext false
                // The file is gone: finish the row even if the sweep is being cancelled.
                entity?.let { withContext(NonCancellable) { repository.deleteById(it.id) } }
                true
            }
        }

    val attachmentLeases = AttachmentLeaseRegistry()

    /** filesDir 根（canonical 校验用，不暴露具体业务目录）。 */
    fun filesDir(): File = context.filesDir

    internal val pendingMaterials get() = context.cacheDir.resolve("companion-incoming")

    /** UPLOAD 目录（canonical 校验用）。 */
    fun uploadDir(): File = context.filesDir.resolve(FileFolders.UPLOAD)

    /**
     * 按 managed id 解析 UPLOAD 实体并做 canonical 归属校验。
     * 返回 null 表示 id 不存在、不属于 upload、或路径越出 upload 目录。
     */
    suspend fun resolveUploadEntity(id: Long): Pair<ManagedFileEntity, File>? =
        withContext(Dispatchers.IO) {
            val entity = repository.getById(id)
                ?.takeIf { it.folder == FileFolders.UPLOAD }
                ?: return@withContext null
            val file = resolveUploadFile(entity) ?: return@withContext null
            entity to file
        }

    /**
     * 实体 → 盘上文件的 canonical 校验：必须是 upload 目录的直接子文件
     * （单层文件名、无 ..、canonical 父目录就是 upload dir），防止 symlink/越界。
     */
    fun resolveUploadFile(entity: ManagedFileEntity): File? {
        if (entity.folder != FileFolders.UPLOAD) return null
        if (!entity.relativePath.startsWith("${entity.folder}/")) return null
        val name = entity.relativePath.removePrefix("${entity.folder}/")
        // canonical 直接子文件 + 拒绝 symlink 别名（alias 指向 upload 内也算拒绝）
        return FileUtils.resolveChildWithin(uploadDir(), name)
    }

    /**
     * 草稿附件续租：token 可为 managed id（纯数字）、file: URL 或 upload/<name>
     * 相对路径；只有解析到 managed_files 且 folder=upload 的目标才续租，
     * 其余记入 rejected，绝不接受任意 URL。登记与存在性校验在租约锁内完成。
     */
    suspend fun renewUploadLeases(tokens: List<String>, owner: String? = null): UploadLeaseRenewal = withContext(Dispatchers.IO) {
        val retained = mutableSetOf<String>()
        val renewed = mutableListOf<Long>()
        val rejected = mutableListOf<String>()
        tokens.map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { token ->
            val resolved = if (owner == null) runCatching { resolveUploadRef(token) }.getOrNull()
                else resolveUploadRef(token)
            if (resolved != null) {
                val (entity, file) = resolved
                val ok = attachmentLeases.renew(entity.relativePath, owner = owner ?: "legacy") { file.exists() }
                if (ok) {
                    retained += entity.relativePath
                    renewed += entity.id
                } else {
                    rejected += token
                }
            } else {
                rejected += token
            }
        }
        if (owner != null) attachmentLeases.releaseExcept(owner, retained)
        UploadLeaseRenewal(
            renewedIds = renewed,
            rejected = rejected,
            leaseTtlMillis = attachmentLeases.defaultTtlMillis,
        )
    }

    /** 草稿里的附件还没进对话，靠续租保护，免得被清理。取消后放手。 */
    internal suspend fun holdDraftAttachments(attachments: Flow<List<String>>) {
        val owner = "app:${Uuid.random()}"
        try {
            attachments.collectLatest { urls ->
                // Android may return a local attachment before its managed file row is committed.
                val paths = urls.mapNotNull(::extractUploadRelativePath).toSet()
                if (paths.isEmpty()) {
                    attachmentLeases.releaseExcept(owner, emptySet())
                    return@collectLatest
                }
                while (true) {
                    attachmentLeases.withLeaseLock {
                        paths.forEach { attachmentLeases.renew(it, owner = owner) }
                        attachmentLeases.releaseExcept(owner, paths)
                    }
                    delay(3 * 60 * 1000L)
                }
            }
        } finally {
            attachmentLeases.releaseExcept(owner, emptySet())
        }
    }

    internal suspend fun resolveUploadRef(token: String): Pair<ManagedFileEntity, File>? {
        val id = token.toLongOrNull()
        if (id != null) {
            return resolveUploadEntity(id)
        }
        val relativePath = extractUploadRelativePath(token) ?: return null
        val entity = repository.getByPath(relativePath)
            ?.takeIf { it.folder == FileFolders.UPLOAD }
            ?: return null
        val file = resolveUploadFile(entity) ?: return null
        return entity to file
    }

    /** 仅删 managed_files 行（盘上删除由调用方在租约锁内先行完成）。 */
    suspend fun deleteManagedRow(id: Long): Boolean = repository.deleteById(id) > 0

    /**
     * Upload-managed delete（I1 修复）：DB 行与盘上文件在同一 mutex 临界区内
     * 完成 canonical 归属复核后再删除——`resolveUploadEntity` 的 check-then-act
     * 竞态被消除：若 id 在复核后被改写为非 upload 行或指向越界路径，整次
     * 删除 fail-closed。leases 同步释放，杜绝已删文件被续租。
     */
    suspend fun deleteManagedUpload(id: Long): Boolean = deleteManagedMutex.withLock {
        withContext(Dispatchers.IO) {
            val entity = repository.getById(id)
                ?.takeIf { it.folder == FileFolders.UPLOAD }
                ?: return@withContext false
            if (AIAvatar.isDedicatedAvatarPrefix(entity.relativePath)) {
                return@withContext false
            }
            // canonical 复核必须在锁内：拒绝 symlink/越界 alias（即使它指回 upload 内）
            val file = resolveUploadFile(entity) ?: return@withContext false
            runCatching { if (file.exists()) file.delete() }
            attachmentLeases.release(entity.relativePath)
            repository.deleteById(id) > 0
        }
    }

    suspend fun saveManagedFromUri(
        folder: String,
        uri: Uri,
        displayName: String? = null,
        mimeType: String? = null,
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val resolvedName = displayName ?: getFileNameFromUri(uri) ?: "file"
        val resolvedMime = mimeType ?: getFileMimeType(uri) ?: "application/octet-stream"
        val target = createTargetFile(folder, resolvedName, resolvedMime)
        context.contentResolver.openInputStream(uri)?.use { input ->
            target.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = resolvedName,
            mimeType = resolvedMime,
        ).also { trackUploadLeaseIfNeeded(folder, it.relativePath) }
    }

    internal suspend fun saveManagedUpload(
        displayName: String,
        mimeType: String,
        write: suspend (java.io.OutputStream) -> Unit,
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val target = createTargetFile(FileFolders.UPLOAD, displayName, mimeType)
        try {
            target.outputStream().use { write(it) }
        } catch (failure: Throwable) {
            runCatching { target.delete() }
            throw failure
        }
        val callerContext = currentCoroutineContext()
        if (!callerContext.isActive) {
            runCatching { target.delete() }
            callerContext.ensureActive()
        }
        var inserted: ManagedFileEntity? = null
        try {
            val entity = withContext(NonCancellable) {
                val created = createManagedFileEntity(FileFolders.UPLOAD, target, displayName, mimeType)
                inserted = created
                trackUploadLeaseIfNeeded(FileFolders.UPLOAD, created.relativePath)
                created
            }
            callerContext.ensureActive()
            entity
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                inserted?.let { entity ->
                    runCatching { attachmentLeases.release(entity.relativePath) }
                    runCatching { repository.deleteById(entity.id) }
                }
                runCatching { target.delete() }
            }
            throw failure
        }
    }

    /**
     * 原子写入供应商/模型专用头像 PNG：`upload/ai-avatar-<uuid>.png`。
     * 临时文件位于 `upload/` 目录之外，同盘原子移入，旧文件永不覆盖；
     * 复用受管文件建行与交接租约，失败/取消时完整回滚。
     */
    internal suspend fun saveDedicatedAvatarFromTempPng(tempPng: File): ManagedFileEntity =
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val dir = uploadDir()
            if (!dir.exists()) dir.mkdirs()
            val fileName = "${AIAvatar.FILE_PREFIX}${Uuid.random()}.png"
            val target = File(dir, fileName)
            try {
                try {
                    Files.move(tempPng.toPath(), target.toPath(), ATOMIC_MOVE)
                } catch (_: Exception) {
                    check(tempPng.renameTo(target)) { "Failed to move avatar file into upload dir" }
                }
            } catch (failure: Throwable) {
                runCatching { target.delete() }
                throw failure
            }
            val callerContext = currentCoroutineContext()
            if (!callerContext.isActive) {
                runCatching { target.delete() }
                callerContext.ensureActive()
            }
            var inserted: ManagedFileEntity? = null
            try {
                val entity = withContext(NonCancellable) {
                    val created = createManagedFileEntity(
                        folder = FileFolders.UPLOAD,
                        file = target,
                        displayName = AIAvatarFiles.DISPLAY_NAME,
                        mimeType = AIAvatarFiles.MIME_TYPE,
                    )
                    inserted = created
                    trackUploadLeaseIfNeeded(FileFolders.UPLOAD, created.relativePath)
                    created
                }
                callerContext.ensureActive()
                entity
            } catch (failure: Throwable) {
                withContext(NonCancellable) {
                    inserted?.let { entity ->
                        runCatching { attachmentLeases.release(entity.relativePath) }
                        runCatching { repository.deleteById(entity.id) }
                    }
                    runCatching { target.delete() }
                }
                throw failure
            }
        }

    /**
     * 登记被配置/消息释放的专用头像路径进入延迟清理队列（与聊天附件一致的 24h 保留窗口），
     * 绝不在此处直接删盘。无 retentionDao（仅脱离环境的单测）时不做盲删。
     */
    fun releaseDedicatedAvatarPaths(relativePaths: Collection<String>, reason: String = "released") {
        val valid = relativePaths.filter { AIAvatar.isValidImagePath(it) }.distinct()
        if (valid.isEmpty() || retentionDao == null) return
        val now = System.currentTimeMillis()
        appScope.launch(Dispatchers.IO) {
            runCatching {
                retentionDao.upsertAll(valid.map { rel ->
                    me.rerere.rikkihub.data.db.entity.AttachmentRetentionEntity(
                        relativePath = rel,
                        conversationId = "",
                        sourceUrl = "file://" + File(context.filesDir, rel).absolutePath,
                        reason = reason,
                        createdAt = now,
                        expiresAt = now + RELEASE_RETENTION_MILLIS,
                    )
                })
            }.onFailure { Log.w(TAG, "dedicated avatar retention record failed; files kept", it) }
        }
    }

    suspend fun saveDedicatedAvatarFromRawBytes(rawBytes: ByteArray): ManagedFileEntity =
        AIAvatarFiles.saveFromRawBytes(context, this, rawBytes)

    suspend fun saveManagedFromBytes(
        folder: String,
        bytes: ByteArray,
        displayName: String,
        mimeType: String = "application/octet-stream",
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val target = createTargetFile(folder, displayName, mimeType)
        target.writeBytes(bytes)
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = displayName,
            mimeType = mimeType,
        ).also { trackUploadLeaseIfNeeded(folder, it.relativePath) }
    }

    suspend fun saveManagedText(
        folder: String,
        text: String,
        displayName: String = "pasted_text.txt",
        mimeType: String = "text/plain",
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val target = createTargetFile(folder, displayName, mimeType)
        target.writeText(text)
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = displayName,
            mimeType = mimeType,
        ).also { trackUploadLeaseIfNeeded(folder, it.relativePath) }
    }

    suspend fun createChatMarkdownAttachments(notes: List<Pair<String, String>>): List<LocalAttachment> {
        val attachments = mutableListOf<LocalAttachment>()
        try {
            withContext(Dispatchers.IO) {
                for ((name, content) in notes) {
                    currentCoroutineContext().ensureActive()
                    // A completed insert must be recorded for rollback even if cancellation arrives during Room IO.
                    withContext(NonCancellable) {
                        val mime = "text/markdown"
                        val file = createTargetFile(FileFolders.UPLOAD, name, mime)
                        val entity = try {
                            file.writeText(content)
                            createManagedFileEntity(FileFolders.UPLOAD, file, name, mime)
                        } catch (error: Exception) {
                            file.delete()
                            throw error
                        }
                        trackUploadLeaseIfNeeded(FileFolders.UPLOAD, entity.relativePath)
                        attachments += LocalAttachment(
                            UIMessagePart.Document(url = file.toUri().toString(), fileName = name, mime = mime),
                            entity,
                        )
                    }
                }
            }
            return attachments
        } catch (error: Exception) {
            withContext(NonCancellable + Dispatchers.IO) {
                for (attachment in attachments) {
                    try {
                        deleteManagedUpload(attachment.file.id)
                    } catch (cleanup: Exception) {
                        error.addSuppressed(cleanup)
                    }
                }
            }
            throw error
        }
    }

    fun observe(folder: String = FileFolders.UPLOAD): Flow<List<ManagedFileEntity>> =
        repository.listByFolder(folder)

    suspend fun list(folder: String = FileFolders.UPLOAD): List<ManagedFileEntity> =
        repository.listByFolder(folder).first()

    suspend fun get(id: Long): ManagedFileEntity? = repository.getById(id)

    suspend fun getByRelativePath(relativePath: String): ManagedFileEntity? = repository.getByPath(relativePath)

    fun getFile(entity: ManagedFileEntity): File =
        File(context.filesDir, entity.relativePath)

    internal suspend fun copyForkPart(part: UIMessagePart, copies: MutableMap<String, String>): UIMessagePart {
        if (part is UIMessagePart.Tool) {
            return part.copy(output = part.output.map { copyForkPart(it, copies) })
        }
        val url = part.agyFileUrl ?: return part
        if (!url.startsWith("file:") && !url.startsWith("content:")) return part
        val uri = url.toUri()
        val name = (part as? UIMessagePart.Document)?.fileName ?: part.workspacePath?.substringAfterLast('/')
            ?: uri.lastPathSegment ?: "file"
        val expected = part.agyFileDigest
        // A missing slot still carries its name and saved digest, never a live URL into the source.
        fun missing(): UIMessagePart {
            val leaf = name.substringAfterLast('/').takeUnless { it.isBlank() || it == "." || it == ".." } ?: "file"
            return part.identifiedFile(expected, File(context.cacheDir, "missing-${Uuid.random()}/$leaf").toUri().toString())
        }
        val source = if (uri.scheme == "content") null else {
            val file = resolveSafeLocalFile(url, listOf(
                uploadDir(), context.filesDir.resolve("images"), context.filesDir.resolve(FileFolders.MEDIA_CREATION),
                context.filesDir.resolve(FileFolders.COMPANION_MATERIALS), context.filesDir.resolve(FileFolders.LIBRARY),
            )) ?: return missing()
            val relative = getRelativePathInFilesDir(file) ?: return missing()
            if (!attachmentLeases.track(relative) { file.isFile }) return missing()
            file
        }
        val temp = File.createTempFile("fork-", null, context.cacheDir)
        try {
            val input = try {
                source?.inputStream() ?: context.contentResolver.openInputStream(uri) ?: return missing()
            } catch (_: IOException) {
                return missing()
            } catch (_: SecurityException) {
                return missing()
            }
            val hash = MessageDigest.getInstance("SHA-256")
            DigestInputStream(input, hash).use { stream ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = stream.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                }
            }
            val digest = hash.digest().toHexString()
            if (expected != null && expected != digest) return missing()
            val mime = (part as? UIMessagePart.Document)?.mime ?: getFileMimeType(uri) ?: guessMimeType(temp, name)
            val copy = copies.getOrPut("${part::class.simpleName}:$digest:$mime:$name") {
                if (temp.attachmentDigest() != digest) throw IOException("Attachment changed during copy")
                currentCoroutineContext().ensureActive()
                val target = createTargetFile(FileFolders.UPLOAD, source?.name ?: name, mime)
                val path = buildRelativePath(FileFolders.UPLOAD, target)
                attachmentLeases.track(path)
                Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE)
                try {
                    withContext(NonCancellable) { createManagedFileEntity(FileFolders.UPLOAD, target, name, mime) }
                } catch (failure: Throwable) {
                    attachmentLeases.release(path)
                    target.delete()
                    throw failure
                }
                target.toUri().toString()
            }
            return part.identifiedFile(digest, copy)
        } finally {
            temp.delete()
        }
    }

    fun createChatFilesByContents(uris: List<Uri>): List<Uri> {
        val newUris = mutableListOf<Uri>()
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        uris.forEach { uri ->
            runCatching {
                val sourceName = getFileNameFromUri(uri) ?: uri.lastPathSegment ?: "file"
                val sourceMime = getFileMimeType(uri)
                val fileName = buildUuidFileName(displayName = sourceName, mimeType = sourceMime)
                val file = dir.resolve(fileName)
                if (!file.exists()) {
                    file.createNewFile()
                }
                val inputStream = context.contentResolver.openInputStream(uri)
                    ?: error("Failed to open input stream for $uri")
                inputStream.use { input ->
                    file.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                val guessedMime = sourceMime ?: guessMimeType(file, sourceName)
                trackManagedFile(
                    folder = FileFolders.UPLOAD,
                    file = file,
                    displayName = sourceName,
                    mimeType = guessedMime
                )
                // 租约登记必须先于把 URI 交给调用方（草稿可能被挂很久）
                trackUploadLeaseIfNeeded(FileFolders.UPLOAD, "${FileFolders.UPLOAD}/${file.name}")
                newUris.add(file.toUri())
            }.onFailure {
                it.printStackTrace()
                Log.e(TAG, "createChatFilesByContents: Failed to save file from $uri", it)
                Logging.log(
                    TAG,
                    "createChatFilesByContents: Failed to save file from $uri ${it.message} | ${it.stackTraceToString()}"
                )
            }
        }
        return newUris
    }

    /** Result of [createChatPartsFromLocalFiles]; [unsupported] lists names no part type accepts. */
    data class LocalAttachments(val attachments: List<LocalAttachment>, val unsupported: List<String>, val failed: List<String>)

    data class LocalAttachment(val part: UIMessagePart, val file: ManagedFileEntity)

    /** Uploads (file names) copied from the file manager library in this process. */
    private val libraryCopies = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Whether `upload/<fileName>` was made from a library file (so it is not collected back). */
    fun isLibraryCopy(fileName: String): Boolean = fileName in libraryCopies

    /**
     * Chat attachments from files the app can read directly (file manager). Each file is copied
     * into `upload`, so renaming or deleting the original later never touches the chat.
     * Types follow the share-to-chat rules: image / video / audio by MIME, other files as
     * documents if their type is known or the document reader can decode their contents.
     */
    suspend fun createChatPartsFromLocalFiles(files: List<File>): LocalAttachments = withContext(Dispatchers.IO) {
        val dir = uploadDir().apply { mkdirs() }
        val attachments = mutableListOf<LocalAttachment>()
        val unsupported = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for (source in files) {
            val mime = guessMimeType(source, source.name)
            val part: (url: String) -> UIMessagePart = when {
                mime.startsWith("image/") && mime != "image/svg+xml" -> { url -> UIMessagePart.Image(url) }
                mime.startsWith("video/") -> { url -> UIMessagePart.Video(url) }
                mime.startsWith("audio/") -> { url -> UIMessagePart.Audio(url) }
                else -> {
                    val original = UIMessagePart.Document(source.toUri().toString(), source.name, mime)
                    if (!isAllowedFileType(source.name, mime)) {
                        var decoded = true
                        // The reader validates the whole stream. No preview is needed during import.
                        DocumentAsPromptTransformer.readDocumentContent(original, maxChars = 0, file = source) { decoded = false }
                        if (!decoded || source.length() == 0L) {
                            unsupported += source.name
                            continue
                        }
                    }
                    val document: (String) -> UIMessagePart = { url -> original.copy(url = url) }
                    document
                }
            }
            val file = dir.resolve(buildUuidFileName(displayName = source.name, mimeType = mime))
            try {
                source.copyTo(file)
                if (source.canonicalPath.startsWith(File(context.filesDir, FileFolders.LIBRARY).canonicalPath + File.separator)) {
                    libraryCopies += file.name
                }
                val entity = createManagedFileEntity(FileFolders.UPLOAD, file, source.name, mime)
                trackUploadLeaseIfNeeded(FileFolders.UPLOAD, entity.relativePath)
                attachments += LocalAttachment(part(file.toUri().toString()), entity)
            } catch (error: Exception) {
                Log.e(TAG, "createChatPartsFromLocalFiles: Failed to attach ${source.name}", error)
                file.delete()
                failed += source.name
            }
        }
        LocalAttachments(attachments, unsupported, failed)
    }

    fun createChatFilesByByteArrays(
        byteArrays: List<ByteArray>,
        displayName: String = "image.png",
        mimeType: String = "image/png",
    ): List<Uri> = writeChatFilesByByteArrays(byteArrays, displayName, mimeType).map { it.toUri() }

    private fun writeChatFilesByByteArrays(
        byteArrays: List<ByteArray>,
        displayName: String = "image.png",
        mimeType: String = "image/png",
    ): List<File> {
        val savedFiles = mutableListOf<File>()
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        byteArrays.forEach { byteArray ->
            val fileName = buildUuidFileName(displayName = displayName, mimeType = mimeType)
            val file = dir.resolve(fileName)
            if (!file.exists()) {
                file.createNewFile()
            }
            file.outputStream().use { outputStream ->
                outputStream.write(byteArray)
            }
            trackManagedFile(
                folder = FileFolders.UPLOAD,
                file = file,
                displayName = displayName,
                mimeType = mimeType
            )
            trackUploadLeaseIfNeeded(FileFolders.UPLOAD, "${FileFolders.UPLOAD}/${file.name}")
            savedFiles.add(file)
        }
        return savedFiles
    }

    suspend fun saveBase64ImagePart(part: UIMessagePart.Image): Result<UIMessagePart.Image> =
        saveBase64ImagePart(
            part = part,
            validator = null,
            fallbackTranscoder = ::transcodeNonStandardImageBytes,
        )

    @OptIn(ExperimentalEncodingApi::class)
    internal suspend fun saveBase64ImagePart(
        part: UIMessagePart.Image,
        validator: ((ByteArray) -> Boolean)? = null,
        fallbackTranscoder: (ByteArray) -> Triple<ByteArray, String, String>? = ::transcodeNonStandardImageBytes,
    ): Result<UIMessagePart.Image> = saveBase64ImagePartInternal(
        part = part,
        validator = validator,
        fallbackTranscoder = fallbackTranscoder,
        allowCompatFallback = false,
    )

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun saveBase64ImagePartInternal(
        part: UIMessagePart.Image,
        validator: ((ByteArray) -> Boolean)?,
        fallbackTranscoder: (ByteArray) -> Triple<ByteArray, String, String>?,
        allowCompatFallback: Boolean,
    ): Result<UIMessagePart.Image> = withContext(Dispatchers.IO) {
        if (!part.url.startsWith("data:")) {
            return@withContext Result.success(part.withoutImageStageMetadata())
        }
        if (!part.url.startsWith("data:image")) {
            return@withContext Result.failure(IllegalArgumentException("Unsupported image data URI"))
        }
        val encoded = part.url.substringAfter("base64,", missingDelimiterValue = "")
        if (encoded.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Empty base64 image payload"))
        }
        val sourceByteArray = runCatching {
            Base64.Mime.decode(encoded.toByteArray())
        }.getOrElse { e ->
            Log.w(TAG, "saveBase64ImagePart: invalid base64 payload", e)
            return@withContext Result.failure(IllegalArgumentException("Invalid base64 image payload", e))
        }
        val validated = FileUtils.validateImageBytes(sourceByteArray, platformDecoder = validator)
        val (bytesToWrite, mime, ext) = if (validated != null) {
            Triple(sourceByteArray, validated.first, validated.second)
        } else if (allowCompatFallback) {
            // 既有 Google / ChatCompletions 等链路无单图失败收口，先尝试转码，再回退原魔数嗅探以保持改前兼容，
            // 避免把裸 data: 留在消息里撞上 ConversationRepository 的 hasBase64Part() 断言。
            val transcoded = runCatching { fallbackTranscoder(sourceByteArray) }.getOrNull()
            transcoded ?: FileUtils.sniffImageFormat(sourceByteArray)?.let {
                Triple(sourceByteArray, it.first, it.second)
            } ?: run {
                Log.w(TAG, "convertBase64ImagePartToLocalFile: failed to decode image bytes")
                return@withContext Result.failure(IllegalArgumentException("Invalid or corrupted image bytes"))
            }
        } else {
            // 严格模式（Codex/Responses 流式落盘）：魔数命中标准格式但结构/解码校验失败说明数据截断或损坏，
            // 拒绝回落转码以免落盘成坏图；非标准格式（如 BMP/HEIC）仍走既有 fallback 转码。
            val transcoded = if (FileUtils.sniffImageFormat(sourceByteArray) == null) {
                fallbackTranscoder(sourceByteArray)
            } else {
                null
            }
            transcoded ?: run {
                Log.w(TAG, "saveBase64ImagePart: failed to validate or decode image bytes")
                return@withContext Result.failure(IllegalArgumentException("Invalid or corrupted image bytes"))
            }
        }
        try {
            val entity = saveManagedUpload(
                displayName = "image.$ext",
                mimeType = mime,
            ) { output ->
                output.write(bytesToWrite)
            }
            val savedFile = File(context.filesDir, entity.relativePath)
            val urlString = runCatching { savedFile.toUri().toString() }
                .getOrElse { savedFile.toPath().toUri().toString() }
            Result.success(part.withoutImageStageMetadata().copy(url = urlString))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            Log.w(TAG, "saveBase64ImagePart: failed to persist image (${error.javaClass.simpleName})")
            Result.failure(error)
        }
    }

    suspend fun convertBase64ImagePartToLocalFile(message: UIMessage): UIMessage =
        convertBase64ImagePartToLocalFile(
            message = message,
            validator = null,
            fallbackTranscoder = ::transcodeNonStandardImageBytes,
        )

    internal suspend fun convertBase64ImagePartToLocalFile(
        message: UIMessage,
        fallbackTranscoder: (ByteArray) -> Triple<ByteArray, String, String>?,
    ): UIMessage = convertBase64ImagePartToLocalFile(
        message = message,
        validator = null,
        fallbackTranscoder = fallbackTranscoder,
    )

    internal suspend fun convertBase64ImagePartToLocalFile(
        message: UIMessage,
        validator: ((ByteArray) -> Boolean)?,
        fallbackTranscoder: (ByteArray) -> Triple<ByteArray, String, String>?,
    ): UIMessage = withContext(Dispatchers.IO) {
        message.copy(
            parts = message.parts.map { part ->
                when (part) {
                    is UIMessagePart.Image -> {
                        if (part.url.startsWith("data:image") && !part.isTemporaryImagePreview()) {
                            saveBase64ImagePartInternal(
                                part = part,
                                validator = validator,
                                fallbackTranscoder = fallbackTranscoder,
                                allowCompatFallback = true,
                            ).getOrDefault(part)
                        } else {
                            part
                        }
                    }

                    else -> part
                }
            }
        )
    }

    private fun transcodeNonStandardImageBytes(sourceByteArray: ByteArray): Triple<ByteArray, String, String>? {
        val bitmap = BitmapFactory.decodeByteArray(sourceByteArray, 0, sourceByteArray.size) ?: return null
        return try {
            if (!bitmap.hasAlpha()) {
                Triple(FileUtils.compressBitmapLossyWebp(bitmap, quality = 90), "image/webp", "webp")
            } else {
                Triple(FileUtils.compressBitmapToPng(bitmap), "image/png", "png")
            }
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Releases attachments that a caller stopped referencing. Managed upload files are
     * NOT deleted here: they enter the durable `attachment_retention` window and the
     * startup sweep deletes them only after re-checking every reference source. This
     * keeps shared/branch/queued references and Undo intact. Other locations are owned
     * by their respective libraries, boards, workspaces or tools.
     */
    fun deleteChatFiles(uris: List<Uri>) {
        val relativePaths = mutableSetOf<String>()
        val retained = mutableMapOf<String, String>()
        uris.filter { it.toString().startsWith("file:") }.forEach { uri ->
            val file = uri.toFile()
            val relative = getRelativePathInFilesDir(file) ?: return@forEach
            if (!relative.startsWith("${FileFolders.UPLOAD}/")) return@forEach
            if (retentionDao != null) {
                retained[relative] = uri.toString()
                return@forEach
            }
            relativePaths.add(relative)
            if (file.exists()) {
                file.delete()
            }
        }
        if (retained.isNotEmpty()) {
            val now = System.currentTimeMillis()
            appScope.launch(Dispatchers.IO) {
                runCatching {
                    retentionDao?.upsertAll(retained.map { (rel, url) ->
                        me.rerere.rikkihub.data.db.entity.AttachmentRetentionEntity(
                            relativePath = rel,
                            conversationId = "",
                            sourceUrl = url,
                            reason = "released",
                            createdAt = now,
                            expiresAt = now + RELEASE_RETENTION_MILLIS,
                        )
                    })
                }.onFailure { Log.w(TAG, "retention record failed; files kept", it) }
            }
        }
        if (relativePaths.isNotEmpty()) {
            appScope.launch(Dispatchers.IO) {
                relativePaths.forEach { path ->
                    repository.deleteByPath(path)
                }
            }
        }
    }

    suspend fun countChatFiles(): Pair<Int, Long> = withContext(Dispatchers.IO) {
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            return@withContext Pair(0, 0)
        }
        val files = dir.listFiles() ?: return@withContext Pair(0, 0)
        val count = files.size
        val size = files.sumOf { it.length() }
        Pair(count, size)
    }

    fun createChatTextFile(text: String): UIMessagePart.Document {
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val fileName = buildUuidFileName(displayName = "pasted_text.txt", mimeType = "text/plain")
        val file = dir.resolve(fileName)
        file.writeText(text)
        trackManagedFile(
            folder = FileFolders.UPLOAD,
            file = file,
            displayName = "pasted_text.txt",
            mimeType = "text/plain"
        )
        trackUploadLeaseIfNeeded(FileFolders.UPLOAD, "${FileFolders.UPLOAD}/${file.name}")
        return UIMessagePart.Document(
            url = file.toUri().toString(),
            fileName = "pasted_text.txt",
            mime = "text/plain"
        )
    }

    fun getImagesDir(): File {
        val dir = context.filesDir.resolve("images")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun createImageFileFromBase64(base64Data: String, filePath: String): File {
        val data = if (base64Data.startsWith("data:image")) {
            base64Data.substringAfter("base64,")
        } else {
            base64Data
        }

        val byteArray = Base64.Mime.decode(data.toByteArray())
        val file = File(filePath)
        file.parentFile?.mkdirs()
        file.writeBytes(byteArray)
        return file
    }

    fun listImageFiles(): List<File> {
        val imagesDir = getImagesDir()
        return imagesDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in listOf("png", "jpg", "jpeg", "webp") }
            ?.toList()
            ?: emptyList()
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun saveMessageImage(activityContext: Context, image: String) = withContext(Dispatchers.IO) {
        val activity = requireNotNull(activityContext.getActivity()) { "Activity not found" }
        when {
            image.startsWith("data:image") -> {
                val byteArray = Base64.Mime.decode(image.substringAfter("base64,").toByteArray())
                val bitmap = BitmapFactory.decodeByteArray(byteArray, 0, byteArray.size)
                activityContext.exportImage(activity, bitmap)
            }

            image.startsWith("file:") -> {
                val file = image.toUri().toFile()
                activityContext.exportImageFile(activity, file)
            }

            image.startsWith("/") -> {
                activityContext.exportImageFile(activity, File(image))
            }

            image.startsWith("http") -> {
                runCatching {
                    val url = URL(image)
                    val connection = url.openConnection() as HttpURLConnection
                    connection.connect()

                    if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                        val bitmap = BitmapFactory.decodeStream(connection.inputStream)
                        activityContext.exportImage(activity, bitmap)
                    } else {
                        Log.e(
                            TAG,
                            "saveMessageImage: Failed to download image from $image, response code: ${connection.responseCode}"
                        )
                    }
                }.getOrNull()
            }

            else -> error("Invalid image format")
        }
    }

    suspend fun syncFolder(folder: String = FileFolders.UPLOAD): SyncResult = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, folder)
        val diskFiles = if (dir.exists()) {
            dir.listFiles()?.filter { it.isFile }
                ?: return@withContext SyncResult(inserted = 0, removed = 0)
        } else {
            emptyList()
        }

        val existingEntities = repository.getAllByFolder(folder)
        val existingByPath = existingEntities.associateBy { it.relativePath }

        // 磁盘 -> 数据库：批量补录尚未登记的文件（IGNORE 冲突，保护并发新上传文件的 displayName 与主键 id）
        val diskRelativePaths = HashSet<String>(diskFiles.size * 2)
        val toInsert = mutableListOf<ManagedFileEntity>()
        val now = System.currentTimeMillis()
        for (file in diskFiles) {
            val relativePath = "$folder/${file.name}"
            diskRelativePaths.add(relativePath)
            if (!existingByPath.containsKey(relativePath)) {
                val displayName = file.name
                val mimeType = guessMimeType(file, displayName)
                toInsert.add(
                    ManagedFileEntity(
                        folder = folder,
                        relativePath = relativePath,
                        displayName = displayName,
                        mimeType = mimeType,
                        sizeBytes = file.length(),
                        createdAt = file.lastModified().takeIf { it > 0 } ?: now,
                        updatedAt = now,
                    )
                )
            }
        }
        var inserted = 0
        toInsert.chunked(SYNC_SQL_CHUNK_SIZE).forEach { chunk ->
            inserted += repository.insertAll(chunk).count { it != -1L }
        }

        // 数据库 -> 磁盘：批量清理文件已不存在的孤儿记录
        val orphanIds = existingEntities
            .filter { entity -> entity.relativePath !in diskRelativePaths && !getFile(entity).isFile }
            .map { it.id }
        var removed = 0
        orphanIds.chunked(SYNC_SQL_CHUNK_SIZE).forEach { chunk ->
            removed += repository.deleteByIds(chunk)
        }

        SyncResult(inserted = inserted, removed = removed)
    }

    /**
     * Managed-file delete. For UPLOAD rows this goes through
     * [deleteManagedUpload]'s locked canonical re-check; other folders keep the
     * historical best-effort semantics (disk delete + row delete).
     */
    suspend fun delete(id: Long, deleteFromDisk: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        val entity = repository.getById(id) ?: return@withContext false
        if (entity.folder == FileFolders.UPLOAD) {
            return@withContext if (deleteFromDisk) {
                deleteManagedUpload(id)
            } else {
                repository.deleteById(id) > 0
            }
        }
        if (deleteFromDisk) {
            // Re-resolve under canonical ownership — never delete a managed row
            // whose path escapes its folder or resolves through a symlink
            // (same invariant as resolveUploadFile, multi-segment aware).
            val file = resolveManagedFileWithinFolder(entity) ?: return@withContext false
            runCatching { file.delete() }
        }
        repository.deleteById(id) > 0
    }

    /**
     * Canonical re-check for a managed row before a destructive disk op
     * (delegates to FileUtils.resolveManagedWithin — JVM-testable core).
     */
    private fun resolveManagedFileWithinFolder(entity: ManagedFileEntity): File? =
        FileUtils.resolveManagedWithin(context.filesDir, entity.folder, entity.relativePath)

    suspend fun deleteAll(folder: String = FileFolders.UPLOAD): Boolean = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, folder)
        val entries = dir.listFiles()
        if (dir.exists() && entries == null) {
            return@withContext false
        }

        var allTargetDeleted = true
        var skippedProtected = false
        entries.orEmpty().forEach { entry ->
            if (folder == FileFolders.UPLOAD && AIAvatar.isDedicatedAvatarPrefix(entry.name)) {
                skippedProtected = true
                return@forEach
            }
            if (!runCatching { entry.deleteRecursively() }.getOrDefault(false)) {
                allTargetDeleted = false
            }
        }

        if (allTargetDeleted && !skippedProtected) {
            repository.deleteByFolder(folder)
            return@withContext true
        }

        repository.listByFolder(folder).first().forEach { entity ->
            if (folder == FileFolders.UPLOAD && AIAvatar.isDedicatedAvatarPrefix(entity.relativePath)) {
                return@forEach
            }
            if (!getFile(entity).exists()) {
                repository.deleteById(entity.id)
            }
        }
        allTargetDeleted
    }

    suspend fun deleteOlderThan(
        folder: String = FileFolders.UPLOAD,
        cutoffMillis: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        var allDeleted = true
        repository.listByFolder(folder).first()
            .filter {
                it.createdAt < cutoffMillis &&
                    !(folder == FileFolders.UPLOAD && AIAvatar.isDedicatedAvatarPrefix(it.relativePath))
            }
            .forEach { entity ->
                val file = getFile(entity)
                val deletedFromDisk = !file.exists() || runCatching {
                    file.deleteRecursively()
                }.getOrDefault(false)

                if (deletedFromDisk) {
                    if (repository.deleteById(entity.id) == 0) {
                        allDeleted = false
                    }
                } else {
                    allDeleted = false
                }
            }
        allDeleted
    }

    /** Serializes managed-delete canonical re-checks against concurrent writes. */
    private val deleteManagedMutex = Mutex()

    private fun trackUploadLeaseIfNeeded(folder: String, relativePath: String) {
        if (folder != FileFolders.UPLOAD) return
        attachmentLeases.track(relativePath, AttachmentLeaseRegistry.HANDOFF_MILLIS)
    }

    private fun createTargetFile(folder: String, displayName: String, mimeType: String?): File {
        val dir = File(context.filesDir, folder)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return File(dir, FileUtils.buildUuidFileName(displayName = displayName, mimeType = mimeType))
    }

    private fun buildUuidFileName(displayName: String?, mimeType: String?): String =
        FileUtils.buildUuidFileName(displayName, mimeType)

    private suspend fun createManagedFileEntity(
        folder: String,
        file: File,
        displayName: String,
        mimeType: String,
    ): ManagedFileEntity {
        val now = System.currentTimeMillis()
        return repository.insert(
            ManagedFileEntity(
                folder = folder,
                relativePath = buildRelativePath(folder, file),
                displayName = displayName,
                mimeType = mimeType,
                sizeBytes = file.length(),
                createdAt = now,
                updatedAt = now,
            )
        )
    }

    private fun trackManagedFile(folder: String, file: File, displayName: String, mimeType: String) {
        val relativePath = buildRelativePath(folder, file)
        appScope.launch(Dispatchers.IO) {
            runCatching {
                val existing = repository.getByPath(relativePath)
                if (existing != null) {
                    return@runCatching
                }
                val now = System.currentTimeMillis()
                repository.insert(
                    ManagedFileEntity(
                        folder = folder,
                        relativePath = relativePath,
                        displayName = displayName,
                        mimeType = mimeType,
                        sizeBytes = file.length(),
                        createdAt = now,
                        updatedAt = now,
                    )
                )
            }.onFailure {
                Log.e(TAG, "trackManagedFile: Failed to track file ${file.absolutePath}", it)
                Logging.log(
                    TAG,
                    "trackManagedFile: Failed to track file ${file.absolutePath} ${it.message} | ${it.stackTraceToString()}"
                )
            }
        }
    }

    private fun buildRelativePath(folder: String, file: File): String =
        FileUtils.buildRelativePath(folder, file)

    private fun getRelativePathInFilesDir(file: File): String? =
        FileUtils.getRelativePathInFilesDir(context.filesDir, file)

    fun getFileNameFromUri(uri: Uri): String? =
        FileUtils.getFileNameFromUri(context, uri)

    fun getFileMimeType(uri: Uri): String? =
        FileUtils.getFileMimeType(context, uri)

    private fun guessMimeType(file: File, fileName: String): String =
        FileUtils.guessMimeType(file, fileName)
}

data class SyncResult(
    val inserted: Int,
    val removed: Int,
)

/** 续租结果：解析成功并登记的 managed id 与无法解析/校验失败的原始 token。 */
data class UploadLeaseRenewal(
    val renewedIds: List<Long>,
    val rejected: List<String>,
    val leaseTtlMillis: Long,
)

private val UPLOAD_NAME_REGEX = Regex("[A-Za-z0-9._-]{1,160}")
private val API_FILE_PATH_PREFIX = "/api/files/path/"

/**
 * 从草稿附件引用（file: URL / 绝对路径 / upload 相对路径 / /api/files/path/…）
 * 提取 `upload/<name>` 相对路径；非 upload 或非法形态返回 null。
 * 纯函数，不触碰文件系统，可单测。
 */
internal fun extractUploadRelativePath(ref: String): String? {
    val trimmed = ref.trim()
    if (trimmed.isEmpty()) return null
    val path = when {
        trimmed.startsWith("file://") -> {
            // file:///data/.../files/upload/x 或 file://host/path
            var p = trimmed.removePrefix("file://")
            if (!p.startsWith("/")) p = p.substringAfter('/', "")
            p
        }
        trimmed.startsWith("file:") -> trimmed.removePrefix("file:")
        trimmed.startsWith(API_FILE_PATH_PREFIX) -> trimmed.removePrefix(API_FILE_PATH_PREFIX)
        // 带 scheme 的任意 URL（http/https 等）不接受
        else -> if (trimmed.contains("://")) return null else trimmed
    }
    val rel = when {
        path.startsWith("${FileFolders.UPLOAD}/") -> path
        else -> {
            val idx = path.lastIndexOf("/files/")
            if (idx >= 0) path.substring(idx + "/files/".length) else null
        }
    }?.takeIf { it.startsWith("${FileFolders.UPLOAD}/") } ?: return null
    val name = rel.removePrefix("${FileFolders.UPLOAD}/")
    if (name.contains("..") || !name.matches(UPLOAD_NAME_REGEX)) return null
    return rel
}

object FileFolders {
    const val UPLOAD = "upload"
    const val SKILLS = "skills"
    const val BUILTIN_SKILLS = "builtin_skills"
    const val FONTS = "fonts"
    const val TOOL_OUTPUTS = "tool_outputs"
    const val MEDIA_CREATION = "media_creation"

    /** 角色卡的头像与 CHARX 资源，每个角色一个子目录；随备份走。 */
    const val CHARACTERS = "characters"

    /** 文件管理器的文件库：用户自己的目录结构，和 upload 互不共用文件（发送、收录都是复制）。 */
    const val LIBRARY = "library"

    /** 看板的图片：每块看板一个子目录，面板里用 `asset:名字` 引用；随备份走。 */
    const val BOARDS = "boards"
    const val COMPANION_MATERIALS = "companion_materials"
    const val READING_BACKGROUNDS = "reading_backgrounds"

    /** 提炼文风封面：应用生成的唯一文件名，随备份走。 */
    const val DISTILL_COVERS = "distill_covers"

    /** 提炼导入的书籍正文与原文件：应用生成的唯一文件名，随备份走。 */
    const val DISTILL_MATERIALS = "distill_materials"

    /** 子代理运行日志专用持久目录: 不在启动时清空, 重启后仍可读历史运行过程 */
    const val SUBAGENT_RUNS = "subagent_runs"

    /** Codemode 脚本运行明细与 1.2 MiB 防爆外置正文目录: 不在启动时盲清, 按消息引用计数管理 */
    const val CODEMODE_RUNS = "codemode_runs"
}

suspend fun FilesManager.saveUploadFromUri(
    uri: Uri,
    displayName: String? = null,
    mimeType: String? = null,
): ManagedFileEntity = saveManagedFromUri(
    folder = FileFolders.UPLOAD,
    uri = uri,
    displayName = displayName,
    mimeType = mimeType,
)

suspend fun FilesManager.saveUploadFromBytes(
    bytes: ByteArray,
    displayName: String,
    mimeType: String = "application/octet-stream",
): ManagedFileEntity = saveManagedFromBytes(
    folder = FileFolders.UPLOAD,
    bytes = bytes,
    displayName = displayName,
    mimeType = mimeType,
)

suspend fun FilesManager.saveUploadText(
    text: String,
    displayName: String = "pasted_text.txt",
    mimeType: String = "text/plain",
): ManagedFileEntity = saveManagedText(
    folder = FileFolders.UPLOAD,
    text = text,
    displayName = displayName,
    mimeType = mimeType,
)
