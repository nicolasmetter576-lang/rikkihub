package me.rerere.rikkihub.desktop.storage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.util.ImageFacts
import me.rerere.ai.util.ImageOverLimit
import me.rerere.ai.util.ImageSend
import me.rerere.ai.util.ImageSendSetting
import me.rerere.ai.util.imageFacts
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ForbiddenException
import me.rerere.rikkihub.web.NotFoundException
import java.io.File
import java.io.OutputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlin.uuid.Uuid

data class DesktopManagedFile(
    val id: Long,
    val folder: String,
    val relativePath: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val sha256: String,
    val createdAt: Long,
    val updatedAt: Long,
)

data class DesktopUploadedImageInfo(
    val send: ImageSend?,
    val original: ImageSend,
    val compressed: ImageSend,
    val before: ImageFacts?,
    val after: ImageFacts?,
)

data class DesktopUploadedFile(
    val entity: DesktopManagedFile,
    val file: File,
    val url: String,
    val apiPathUrl: String,
    val image: DesktopUploadedImageInfo?,
)

data class DesktopLeaseRenewalResult(
    val renewedIds: List<Long>,
    val rejected: List<String>,
    val leaseTtlMillis: Long,
)

sealed interface DesktopDeleteFileResult {
    data object NotFound : DesktopDeleteFileResult
    data class Deleted(val id: Long, val relativePath: String) : DesktopDeleteFileResult
    data class DeferredRetention(val id: Long, val relativePath: String, val deleteAfter: Long) : DesktopDeleteFileResult
}

/**
 * Managed local file storage for `:desktop` under `<dataDir>/files/upload/`.
 *
 * Tracks SHA-256 digests in `managed_files`, probes image dimensions/send plans via `:ai`'s
 * [ImageSendSetting] & `PlatformImageCodecs` (including pure-Kotlin `.webp` probing),
 * enforces in-memory upload handoff (3 min) & draft (24 h) leases plus active conversation &
 * `desktop_drafts` reference checks before physical deletion (deferring to `attachment_retention`
 * when still referenced), and strictly guards against path traversal and symlink escapes.
 */
class DesktopFileStore(
    private val database: DesktopDatabase,
    dataDir: Path,
    private val conversationReferencedPaths: suspend () -> Set<String> = { emptySet() },
    private val conversationReferencedIds: suspend () -> Set<Long> = { emptySet() },
    private val draftReferencedPaths: suspend () -> Set<String> = { emptySet() },
    private val draftReferencedIds: suspend () -> Set<Long> = { emptySet() },
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val UPLOAD_FOLDER: String = "upload"
        const val HANDOFF_LEASE_MILLIS: Long = 3L * 60 * 1000
        const val DRAFT_LEASE_TTL_MILLIS: Long = 24L * 60 * 60 * 1000
        const val RELEASE_RETENTION_MILLIS: Long = 24L * 60 * 60 * 1000

        private val ALLOWED_FOLDERS = setOf(UPLOAD_FOLDER, "images", "fonts")
        private val CONTROL_CHAR_REGEX = Regex("[\\u0000-\\u001F\\u007F]")
        private val SAFE_EXT_REGEX = Regex("[a-z0-9]{1,12}")

        internal fun sanitizeDisplayName(fileName: String): String {
            val leaf = fileName.substringAfterLast('/').substringAfterLast('\\')
            return leaf.replace(CONTROL_CHAR_REGEX, "").trim().ifBlank { "file" }
        }

        internal fun resolveExtension(displayName: String, mimeType: String): String {
            val fromName = displayName.substringAfterLast('.', "").lowercase()
            if (fromName.isNotEmpty() && SAFE_EXT_REGEX.matches(fromName)) {
                return fromName
            }
            return when (mimeType.substringBefore(';').trim().lowercase()) {
                "image/png" -> "png"
                "image/jpeg" -> "jpg"
                "image/gif" -> "gif"
                "image/webp" -> "webp"
                "image/svg+xml" -> "svg"
                "application/pdf" -> "pdf"
                "text/plain" -> "txt"
                "text/markdown" -> "md"
                "application/json" -> "json"
                "video/mp4" -> "mp4"
                "video/webm" -> "webm"
                "audio/mpeg" -> "mp3"
                "audio/wav" -> "wav"
                "audio/ogg" -> "ogg"
                else -> ""
            }
        }

        internal fun File.toStandardFileUrl(): String = toPath().toAbsolutePath().normalize().toUri().toString()
    }

    private class LeaseRegistry(private val nowMillis: () -> Long) {
        private val lock = Any()
        private val leases = mutableMapOf<String, MutableMap<String, Long>>()

        fun trackHandoff(relativePath: String, ttlMillis: Long = HANDOFF_LEASE_MILLIS) {
            synchronized(lock) {
                val holders = leases.getOrPut(relativePath) { mutableMapOf() }
                holders[""] = nowMillis() + ttlMillis
            }
        }

        fun renew(relativePath: String, owner: String, ttlMillis: Long = DRAFT_LEASE_TTL_MILLIS, stillValid: () -> Boolean): Boolean =
            synchronized(lock) {
                if (!stillValid()) return@synchronized false
                val holders = leases.getOrPut(relativePath) { mutableMapOf() }
                if (owner.isNotEmpty()) holders.remove("")
                holders[owner] = nowMillis() + ttlMillis
                true
            }

        fun releaseExcept(owner: String, retained: Set<String>) {
            synchronized(lock) {
                leases.entries.removeAll { (path, holders) ->
                    if (path !in retained) holders.remove(owner)
                    holders.isEmpty()
                }
            }
        }

        fun isLeased(relativePath: String): Boolean = synchronized(lock) {
            val holders = leases[relativePath] ?: return@synchronized false
            val now = nowMillis()
            holders.values.removeAll { it <= now }
            if (holders.isEmpty()) {
                leases.remove(relativePath)
                false
            } else {
                true
            }
        }

        fun hasNamedOwnerLease(relativePath: String): Boolean = synchronized(lock) {
            val holders = leases[relativePath] ?: return@synchronized false
            val now = nowMillis()
            holders.values.removeAll { it <= now }
            if (holders.isEmpty()) {
                leases.remove(relativePath)
                false
            } else {
                holders.keys.any { it.isNotEmpty() }
            }
        }

        fun release(relativePath: String) {
            synchronized(lock) { leases.remove(relativePath) }
        }
    }

    val filesDir: File = dataDir.toAbsolutePath().normalize().resolve("files").toFile()
    val uploadDir: File = File(filesDir, UPLOAD_FOLDER)

    private val leaseRegistry = LeaseRegistry(nowMillis)
    private val deleteMutex = Mutex()

    init {
        Files.createDirectories(uploadDir.toPath())
    }

    suspend fun saveUploadBytes(
        bytes: ByteArray,
        displayName: String,
        mimeType: String,
        imageSend: ImageSendSetting = ImageSendSetting(),
    ): DesktopUploadedFile = saveUpload(displayName, mimeType, imageSend) { out ->
        out.write(bytes)
    }

    suspend fun saveUpload(
        displayName: String,
        mimeType: String,
        imageSend: ImageSendSetting = ImageSendSetting(),
        writer: (OutputStream) -> Unit,
    ): DesktopUploadedFile = withContext(Dispatchers.IO) {
        Files.createDirectories(uploadDir.toPath())
        val safeDisplayName = sanitizeDisplayName(displayName)
        val cleanMime = mimeType.trim().ifBlank { "application/octet-stream" }
        val ext = resolveExtension(safeDisplayName, cleanMime)
        val fileName = if (ext.isNotEmpty()) "${Uuid.random()}.$ext" else Uuid.random().toString()
        val target = File(uploadDir, fileName)
        val relativePath = "$UPLOAD_FOLDER/$fileName"

        val digest = MessageDigest.getInstance("SHA-256")
        var writtenBytes = 0L
        try {
            target.outputStream().buffered().use { fileOut ->
                val countingOut = object : OutputStream() {
                    override fun write(b: Int) {
                        fileOut.write(b)
                        writtenBytes++
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        fileOut.write(b, off, len)
                        writtenBytes += len
                    }

                    override fun flush() {
                        fileOut.flush()
                    }
                }
                DigestOutputStream(countingOut, digest).use { digestOut ->
                    writer(digestOut)
                    digestOut.flush()
                }
            }
            if (writtenBytes <= 0L) {
                runCatching { target.delete() }
                throw BadRequestException("Uploaded file is empty")
            }
        } catch (t: Throwable) {
            runCatching { target.delete() }
            throw t
        }

        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        val now = nowMillis()
        val entity = try {
            database.writeTransaction { conn ->
                conn.prepareStatement(
                    """
                    INSERT INTO managed_files(
                        folder, relative_path, display_name, mime_type,
                        size_bytes, sha256, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, UPLOAD_FOLDER)
                    ps.setString(2, relativePath)
                    ps.setString(3, safeDisplayName)
                    ps.setString(4, cleanMime)
                    ps.setLong(5, writtenBytes)
                    ps.setString(6, sha256)
                    ps.setLong(7, now)
                    ps.setLong(8, now)
                    ps.executeUpdate()
                }
                val id = conn.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT last_insert_rowid()").use { rs ->
                        check(rs.next()) { "Failed to retrieve inserted managed_files id" }
                        rs.getLong(1)
                    }
                }
                DesktopManagedFile(
                    id = id,
                    folder = UPLOAD_FOLDER,
                    relativePath = relativePath,
                    displayName = safeDisplayName,
                    mimeType = cleanMime,
                    sizeBytes = writtenBytes,
                    sha256 = sha256,
                    createdAt = now,
                    updatedAt = now,
                )
            }
        } catch (t: Throwable) {
            runCatching { target.delete() }
            throw t
        }

        leaseRegistry.trackHandoff(entity.relativePath, HANDOFF_LEASE_MILLIS)

        val imageInfo = if (cleanMime.startsWith("image/", ignoreCase = true) &&
            !cleanMime.startsWith("image/svg", ignoreCase = true)
        ) {
            probeUploadedImage(target, imageSend)
        } else {
            null
        }

        DesktopUploadedFile(
            entity = entity,
            file = target,
            url = target.toStandardFileUrl(),
            apiPathUrl = "/api/files/path/${entity.relativePath}",
            image = imageInfo,
        )
    }

    suspend fun resolveById(id: Long): Pair<DesktopManagedFile, File>? = withContext(Dispatchers.IO) {
        val entity = database.read { conn -> loadManagedFileByIdInTx(conn, id) } ?: return@withContext null
        val file = resolveCanonicalManagedChild(entity.relativePath) ?: return@withContext null
        if (!file.isFile) return@withContext null
        entity to file
    }

    /**
     * Resolves a managed file by relative path (e.g. `upload/xxx.webp` or `upload/测试图片.png`),
     * enforcing containment within `<dataDir>/files/<allowedFolder>` and blocking traversal or symlink escapes.
     */
    suspend fun resolveByRelativePath(relativePath: String): Pair<DesktopManagedFile?, File> =
        withContext(Dispatchers.IO) {
            val normalized = normalizeAndValidateRelativePath(relativePath)
            val canonicalFilesDir = runCatching { filesDir.canonicalFile }.getOrNull()
                ?: throw ForbiddenException("Managed files directory unavailable")
            val leaf = File(canonicalFilesDir, normalized)
            val canonicalLeaf = runCatching { leaf.canonicalFile }.getOrNull()
                ?: throw ForbiddenException("File path resolves through an invalid link")

            if (!canonicalLeaf.toPath().startsWith(canonicalFilesDir.toPath()) ||
                canonicalLeaf != leaf.absoluteFile
            ) {
                throw ForbiddenException("File path escapes managed directory")
            }
            if (!canonicalLeaf.isFile) {
                throw NotFoundException("File not found")
            }
            val entity = database.read { conn -> loadManagedFileByPathInTx(conn, normalized) }
            entity to canonicalLeaf
        }

    suspend fun getByRelativePath(relativePath: String): DesktopManagedFile? {
        val normalized = runCatching { normalizeAndValidateRelativePath(relativePath) }.getOrNull() ?: return null
        return database.read { conn -> loadManagedFileByPathInTx(conn, normalized) }
    }

    /**
     * Renews 24-hour draft leases for the given URLs / relative paths / managed IDs under [owner],
     * releasing any previously held leases for [owner] that are no longer in the list.
     */
    suspend fun renewLeases(
        urls: List<String>,
        owner: String = "desktop",
        ttlMillis: Long = DRAFT_LEASE_TTL_MILLIS,
    ): DesktopLeaseRenewalResult = withContext(Dispatchers.IO) {
        val retained = mutableSetOf<String>()
        val renewedIds = mutableListOf<Long>()
        val rejected = mutableListOf<String>()

        urls.map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { token ->
            val resolved = resolveUploadToken(token)
            if (resolved != null) {
                val (entity, file) = resolved
                val ok = leaseRegistry.renew(entity.relativePath, owner = owner, ttlMillis = ttlMillis) { file.isFile }
                if (ok) {
                    retained.add(entity.relativePath)
                    renewedIds.add(entity.id)
                } else {
                    rejected.add(token)
                }
            } else {
                rejected.add(token)
            }
        }
        leaseRegistry.releaseExcept(owner, retained)
        DesktopLeaseRenewalResult(
            renewedIds = renewedIds,
            rejected = rejected,
            leaseTtlMillis = ttlMillis,
        )
    }

    fun isLeased(relativePath: String): Boolean = leaseRegistry.isLeased(relativePath)

    /**
     * Deletes a managed upload by ID, or defers it into `attachment_retention` if it is still
     * referenced by any active conversation message, `desktop_drafts` entry, or active draft lease.
     */
    suspend fun deleteFile(id: Long): DesktopDeleteFileResult = deleteMutex.withLock {
        withContext(Dispatchers.IO) {
            val entity = database.read { conn -> loadManagedFileByIdInTx(conn, id) }
                ?.takeIf { it.folder == UPLOAD_FOLDER }
                ?: return@withContext DesktopDeleteFileResult.NotFound
            val file = resolveCanonicalManagedChild(entity.relativePath)
                ?: return@withContext DesktopDeleteFileResult.NotFound

            val isStillReferenced = isReferencedOrDraftLeased(entity)
            if (isStillReferenced) {
                val deleteAfter = nowMillis() + RELEASE_RETENTION_MILLIS
                database.writeTransaction { conn ->
                    conn.prepareStatement(
                        """
                        INSERT INTO attachment_retention(relative_path, delete_after)
                        VALUES (?, ?)
                        ON CONFLICT(relative_path) DO UPDATE SET delete_after = MAX(delete_after, excluded.delete_after)
                        """.trimIndent(),
                    ).use { ps ->
                        ps.setString(1, entity.relativePath)
                        ps.setLong(2, deleteAfter)
                        ps.executeUpdate()
                    }
                }
                return@withContext DesktopDeleteFileResult.DeferredRetention(
                    id = entity.id,
                    relativePath = entity.relativePath,
                    deleteAfter = deleteAfter,
                )
            }

            runCatching { if (file.exists()) file.delete() }
            leaseRegistry.release(entity.relativePath)
            database.writeTransaction { conn ->
                conn.prepareStatement("DELETE FROM attachment_retention WHERE relative_path = ?").use { ps ->
                    ps.setString(1, entity.relativePath)
                    ps.executeUpdate()
                }
                conn.prepareStatement("DELETE FROM managed_files WHERE id = ?").use { ps ->
                    ps.setLong(1, entity.id)
                    ps.executeUpdate()
                }
            }
            DesktopDeleteFileResult.Deleted(id = entity.id, relativePath = entity.relativePath)
        }
    }

    /**
     * Sweeps expired `attachment_retention` rows whose files are no longer referenced by any
     * active conversation, persisted draft, or active in-memory lease.
     */
    suspend fun sweepExpiredRetention(): Int = deleteMutex.withLock {
        withContext(Dispatchers.IO) {
            val now = nowMillis()
            val candidates = database.read { conn ->
                buildList {
                    conn.prepareStatement(
                        "SELECT relative_path FROM attachment_retention WHERE delete_after <= ?",
                    ).use { ps ->
                        ps.setLong(1, now)
                        ps.executeQuery().use { rs ->
                            while (rs.next()) add(rs.getString(1))
                        }
                    }
                }
            }
            if (candidates.isEmpty()) return@withContext 0

            val convPaths = conversationReferencedPaths()
            val convIds = conversationReferencedIds()
            val draftPaths = draftReferencedPaths()
            val draftIds = draftReferencedIds()

            var deletedCount = 0
            for (relPath in candidates) {
                val entity = database.read { conn -> loadManagedFileByPathInTx(conn, relPath) }
                val referenced = relPath in convPaths ||
                    relPath in draftPaths ||
                    leaseRegistry.isLeased(relPath) ||
                    (entity != null && (entity.id in convIds || entity.id in draftIds))
                if (referenced) continue

                val file = resolveCanonicalManagedChild(relPath)
                if (file != null && file.exists()) {
                    if (!runCatching { file.delete() }.getOrDefault(false)) continue
                }
                leaseRegistry.release(relPath)
                database.writeTransaction { conn ->
                    conn.prepareStatement("DELETE FROM attachment_retention WHERE relative_path = ?").use { ps ->
                        ps.setString(1, relPath)
                        ps.executeUpdate()
                    }
                    if (entity != null) {
                        conn.prepareStatement("DELETE FROM managed_files WHERE id = ?").use { ps ->
                            ps.setLong(1, entity.id)
                            ps.executeUpdate()
                        }
                    }
                }
                deletedCount++
            }
            deletedCount
        }
    }

    suspend fun listRetentionEntries(): Map<String, Long> = database.read { conn ->
        buildMap {
            conn.prepareStatement("SELECT relative_path, delete_after FROM attachment_retention").use { ps ->
                ps.executeQuery().use { rs ->
                    while (rs.next()) put(rs.getString(1), rs.getLong(2))
                }
            }
        }
    }

    // ---------- Internal helpers ----------

    private suspend fun isReferencedOrDraftLeased(entity: DesktopManagedFile): Boolean {
        if (leaseRegistry.hasNamedOwnerLease(entity.relativePath)) return true
        val draftPaths = draftReferencedPaths()
        if (entity.relativePath in draftPaths) return true
        val draftIds = draftReferencedIds()
        if (entity.id in draftIds) return true
        val convPaths = conversationReferencedPaths()
        if (entity.relativePath in convPaths) return true
        val convIds = conversationReferencedIds()
        if (entity.id in convIds) return true
        return false
    }

    private suspend fun resolveUploadToken(token: String): Pair<DesktopManagedFile, File>? {
        val numericId = token.toLongOrNull()
        if (numericId != null) {
            return resolveById(numericId)?.takeIf { it.first.folder == UPLOAD_FOLDER }
        }
        val apiIdMatch = Regex("""^/api/files/id/(\d+)$""").matchEntire(token)
        if (apiIdMatch != null) {
            val id = apiIdMatch.groupValues[1].toLongOrNull() ?: return null
            return resolveById(id)?.takeIf { it.first.folder == UPLOAD_FOLDER }
        }
        val relativePath = extractUploadRelativePath(token) ?: return null
        val entity = database.read { conn -> loadManagedFileByPathInTx(conn, relativePath) }
            ?.takeIf { it.folder == UPLOAD_FOLDER }
            ?: return null
        val file = resolveCanonicalManagedChild(entity.relativePath) ?: return null
        return entity to file
    }

    private fun extractUploadRelativePath(token: String): String? {
        val trimmed = token.trim()
        val candidate = when {
            trimmed.startsWith("/api/files/path/") -> trimmed.removePrefix("/api/files/path/")
            trimmed.startsWith("file://") -> {
                val path = runCatching { URI(trimmed).path }.getOrNull()
                    ?: trimmed.removePrefix("file://").substringBefore('?').substringBefore('#')
                val idx = path.indexOf("/files/")
                if (idx >= 0) path.substring(idx + "/files/".length) else return null
            }

            else -> trimmed
        }
        return DesktopDraftStore.normalizeManagedUploadPath(candidate)
    }

    private fun normalizeAndValidateRelativePath(relativePath: String): String {
        val trimmed = relativePath.trim()
        if (trimmed.isEmpty() || trimmed.startsWith('/') || trimmed.startsWith('\\')) {
            throw ForbiddenException("File path is not a managed resource")
        }
        val decoded = runCatching {
            URLDecoder.decode(trimmed.replace("+", "%2B"), StandardCharsets.UTF_8.name())
        }.getOrDefault(trimmed)
        if (decoded.startsWith('/') || decoded.startsWith('\\') || decoded.contains('\u0000')) {
            throw ForbiddenException("File path is not a managed resource")
        }
        val normalized = decoded.replace('\\', '/').trim('/')
        if (normalized.isEmpty()) throw ForbiddenException("File path is not a managed resource")
        val segments = normalized.split('/')
        if (segments.size < 2 || segments.first() !in ALLOWED_FOLDERS) {
            throw ForbiddenException("File path is outside managed folders")
        }
        if (segments.any { it.isEmpty() || it == "." || it == ".." || it.startsWith('.') || it.any(Char::isISOControl) }) {
            throw ForbiddenException("File path contains forbidden segment")
        }
        return normalized
    }

    private fun resolveCanonicalManagedChild(relativePath: String): File? {
        val normalized = runCatching { normalizeAndValidateRelativePath(relativePath) }.getOrNull() ?: return null
        val canonicalFilesDir = runCatching { filesDir.canonicalFile }.getOrNull() ?: return null
        val leaf = File(canonicalFilesDir, normalized)
        val canonicalLeaf = runCatching { leaf.canonicalFile }.getOrNull() ?: return null
        if (!canonicalLeaf.toPath().startsWith(canonicalFilesDir.toPath()) || canonicalLeaf != leaf.absoluteFile) {
            return null
        }
        return canonicalLeaf
    }

    private fun probeUploadedImage(file: File, setting: ImageSendSetting): DesktopUploadedImageInfo? =
        runCatching {
            if (file.imageFacts() == null) return@runCatching null
            val before = setting.overLimit(file)
            val asking = before != null && setting.overLimit == ImageOverLimit.ASK
            val after = if (asking) runCatching { file.imageFacts(setting.compressed) }.getOrNull() else null
            val effectiveSend = when {
                asking && after != null -> null
                before != null && setting.overLimit == ImageOverLimit.COMPRESS -> {
                    if (runCatching { file.imageFacts(setting.compressed) }.getOrNull() != null) {
                        setting.compressed
                    } else {
                        setting.original
                    }
                }

                else -> setting.original
            }
            DesktopUploadedImageInfo(
                send = effectiveSend,
                original = setting.original,
                compressed = setting.compressed,
                before = before,
                after = after,
            )
        }.getOrNull()

    private fun loadManagedFileByIdInTx(conn: java.sql.Connection, id: Long): DesktopManagedFile? =
        conn.prepareStatement(
            """
            SELECT id, folder, relative_path, display_name, mime_type, size_bytes, sha256, created_at, updated_at
            FROM managed_files
            WHERE id = ?
            """.trimIndent(),
        ).use { ps ->
            ps.setLong(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) readManagedFile(rs) else null }
        }

    private fun loadManagedFileByPathInTx(conn: java.sql.Connection, relativePath: String): DesktopManagedFile? =
        conn.prepareStatement(
            """
            SELECT id, folder, relative_path, display_name, mime_type, size_bytes, sha256, created_at, updated_at
            FROM managed_files
            WHERE relative_path = ?
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, relativePath)
            ps.executeQuery().use { rs -> if (rs.next()) readManagedFile(rs) else null }
        }

    private fun readManagedFile(rs: java.sql.ResultSet): DesktopManagedFile = DesktopManagedFile(
        id = rs.getLong(1),
        folder = rs.getString(2),
        relativePath = rs.getString(3),
        displayName = rs.getString(4),
        mimeType = rs.getString(5),
        sizeBytes = rs.getLong(6),
        sha256 = rs.getString(7),
        createdAt = rs.getLong(8),
        updatedAt = rs.getLong(9),
    )
}
