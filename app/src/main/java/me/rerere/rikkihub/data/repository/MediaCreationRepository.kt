package me.rerere.rikkihub.data.repository

import java.util.concurrent.ConcurrentHashMap
import android.content.Context
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.map
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import me.rerere.mediagen.model.MediaKind
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.dao.MediaCreationDAO
import me.rerere.rikkihub.data.db.entity.MediaCreationNodeEntity
import me.rerere.rikkihub.data.db.entity.MediaCreationRecordEntity
import me.rerere.rikkihub.data.db.entity.MediaCreationSessionEntity
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.model.MediaCreationAsset
import me.rerere.rikkihub.data.model.MediaCreationDraft
import me.rerere.rikkihub.data.model.MediaCreationNode
import me.rerere.rikkihub.data.model.MediaCreationOutput
import me.rerere.rikkihub.data.model.MediaCreationParams
import me.rerere.rikkihub.data.model.MediaCreationRecord
import me.rerere.rikkihub.data.model.MediaCreationSession
import me.rerere.rikkihub.data.model.MediaCreationStatus
import me.rerere.rikkihub.data.model.deriveMediaCreationTitle
import java.io.File
import java.time.Instant
import kotlin.uuid.Uuid

/**
 * 媒体创作的会话、生成记录以及它们在磁盘上的文件。
 *
 * 时间线由「项」组成，每一项下面是一条或多条记录（版本），其中一条被选中显示。
 *
 * 会话内的 `{记录}/` 存放输出和旧版本输入，`draft/` 存放尚未提交的草稿文件。
 * 新输入放在 `input-{记录}/`，后续版本可引用它，独立于任一版本的输出目录。
 */
class MediaCreationRepository(
    private val context: Context,
    private val database: AppDatabase,
    private val dao: MediaCreationDAO,
    private val json: Json,
) {
    private val activeStatuses = MediaCreationStatus.ACTIVE.map { it.name }

    // ---- 文件 ----

    fun resolve(path: String): File = File(context.filesDir, path)

    fun relativePath(file: File): String = file.relativeTo(context.filesDir).path

    fun sessionDir(sessionId: Uuid): File = File(context.filesDir, "${FileFolders.MEDIA_CREATION}/$sessionId")

    fun recordDir(sessionId: Uuid, recordId: Uuid): File = File(sessionDir(sessionId), recordId.toString())

    fun draftDir(sessionId: Uuid): File = File(sessionDir(sessionId), DRAFT_DIR)

    // ---- 会话 ----

    fun observeSessions(): Flow<List<MediaCreationSession>> =
        dao.observeSessions(activeStatuses, MediaCreationStatus.SUCCEEDED.name).map { sessions ->
            sessions.map {
                it.session.toSession().copy(
                    nodeCount = it.nodeCount,
                    activeCount = it.activeCount,
                    cover = it.coverOutputs
                        ?.let { outputs -> decodeOrDefault<List<MediaCreationOutput>>(outputs, emptyList()) }
                        ?.firstOrNull(),
                )
            }
        }

    fun observeSession(id: Uuid): Flow<MediaCreationSession?> =
        dao.observeSession(id.toString()).map { it?.toSession() }

    suspend fun getSession(id: Uuid): MediaCreationSession? = dao.getSession(id.toString())?.toSession()

    suspend fun getLatestSession(): MediaCreationSession? = dao.getLatestSession()?.toSession()

    // 输入有防抖，退出时的最后一次保存也可能还在排队。
    private val editingDrafts = ConcurrentHashMap<Uuid, Uuid>()

    internal fun trackDraft(token: Uuid, sessionId: Uuid?) {
        if (sessionId == null) editingDrafts.remove(token) else editingDrafts[token] = sessionId
    }

    suspend fun getOrCreateEmptySession(draft: MediaCreationDraft): MediaCreationSession = database.withTransaction {
        dao.untitledSessionsWithoutRecords().firstOrNull { candidate ->
            !editingDrafts.containsValue(Uuid.parse(candidate.id)) &&
                runCatching { json.decodeFromString<MediaCreationDraft>(candidate.draft).isEmpty }.getOrDefault(false)
        }?.toSession() ?: MediaCreationSession(draft = draft).also {
            dao.insertSession(it.toEntity())
        }
    }

    /** 准备一个空会话，模型沿用最近那个会话选中的。 */
    suspend fun newSession(): MediaCreationSession =
        getOrCreateEmptySession(MediaCreationDraft(modelId = getLatestSession()?.draft?.modelId))

    suspend fun renameSession(id: Uuid, title: String) {
        val token = Uuid.random()
        trackDraft(token, id)
        try {
            dao.renameSession(id.toString(), title)
        } finally {
            trackDraft(token, null)
        }
    }

    /** 其他窗口可能已经改写过草稿。只返回本次真正从持久草稿释放的素材。 */
    suspend fun saveDraft(id: Uuid, draft: MediaCreationDraft): Set<String> = database.withTransaction {
        val previous = dao.getSession(id.toString()) ?: return@withTransaction emptySet()
        dao.updateDraft(previous.id, json.encodeToString(draft))
        val old = decodeOrDefault(previous.draft, MediaCreationDraft())
        old.assets.mapTo(HashSet()) { it.path } - draft.assets.map { it.path }
    }

    /** 清理前必须完整读到所有引用，不能把损坏的素材或草稿 JSON 当作空列表。 */
    internal suspend fun referencedInputs(sessionId: Uuid): Set<String>? {
        val session = dao.getSession(sessionId.toString()) ?: return null
        val draft = json.decodeFromString<MediaCreationDraft>(session.draft)
        return buildSet {
            draft.assets.mapTo(this) { it.path }
            for (inputs in dao.getSessionInputs(session.id)) {
                json.decodeFromString<List<MediaCreationAsset>>(inputs).mapTo(this) { it.path }
            }
        }
    }

    suspend fun deleteSession(id: Uuid) {
        dao.deleteSession(id.toString())
        withContext(Dispatchers.IO) { sessionDir(id).deleteRecursively() }
    }

    // ---- 时间线 ----

    /**
     * 会话的时间线，最新的一项排在最前。开启占位后第 0 项始终是最新的那一项，界面可以可靠地滚回底部。
     */
    fun observeNodes(sessionId: Uuid): Flow<PagingData<MediaCreationNode>> =
        Pager(PagingConfig(pageSize = PAGE_SIZE, enablePlaceholders = true)) {
            dao.nodePagingSource(sessionId.toString())
        }.flow.map { page ->
            page.map { MediaCreationNode(it.record.toRecord(), it.versionIndex, it.versionCount) }
        }

    /** 一项在 [observeNodes] 里的位置。 */
    suspend fun getNodePosition(id: Uuid): Int = dao.getNodePosition(id.toString())

    suspend fun hasNode(id: Uuid): Boolean = dao.getNode(id.toString()) != null

    /** 时间线上每一项当前显示的版本，从最早的一项排起。 */
    suspend fun getSelectedRecordsOfSession(sessionId: Uuid): List<MediaCreationRecord> =
        dao.getSelectedRecordsOfSession(sessionId.toString()).map { it.toRecord() }

    /** 一项的所有版本，按创建顺序。 */
    suspend fun getVersionIds(nodeId: Uuid): List<Uuid> = dao.getVersionIds(nodeId.toString()).map { Uuid.parse(it) }

    /** 调用方持有会话输入锁，并已确认 [versions] 上的任务全部退出。 */
    suspend fun deleteNode(sessionId: Uuid, nodeId: Uuid, versions: List<Uuid>): Set<String> {
        val removedInputs = database.withTransaction {
            val inputs = dao.getNodeInputs(sessionId.toString(), nodeId.toString())
            dao.deleteNode(nodeId.toString())
            inputs
        }
        return withContext(Dispatchers.IO) {
            versions.forEach { recordDir(sessionId, it).deleteRecursively() }
            buildSet {
                for (inputs in removedInputs) {
                    decodeOrDefault<List<MediaCreationAsset>>(inputs, emptyList()).mapTo(this) { it.path }
                }
            }
        }
    }

    /**
     * 让一项改为显示相邻的版本，[offset] 为 -1 是上一个、1 是下一个；已经到头时不变。
     */
    suspend fun switchVersion(nodeId: Uuid, offset: Int) = database.withTransaction {
        val node = dao.getNode(nodeId.toString()) ?: return@withTransaction
        val versions = dao.getVersionIds(node.id)
        val target = versions.getOrNull(versions.indexOf(node.selectedRecordId) + offset) ?: return@withTransaction
        dao.selectRecord(node.id, target)
    }

    // ---- 记录 ----

    suspend fun getRecord(id: Uuid): MediaCreationRecord? = dao.getRecord(id.toString())?.toRecord()

    internal fun observeRecord(id: Uuid): Flow<MediaCreationRecord?> =
        dao.observeRecord(id.toString()).distinctUntilChanged().map { it?.toRecord() }

    suspend fun getRecordsOfSession(sessionId: Uuid): List<MediaCreationRecord> =
        dao.getRecordsOfSession(sessionId.toString()).map { it.toRecord() }

    suspend fun getActiveRecords(): List<MediaCreationRecord> =
        dao.getRecordsByStatus(activeStatuses).map { it.toRecord() }

    fun observeRecentSucceededRecords(limit: Int): Flow<List<MediaCreationRecord>> =
        dao.observeRecentRecords(MediaCreationStatus.SUCCEEDED.name, limit).map { records ->
            records.map { it.toRecord() }
        }

    suspend fun getLatestRecordOfKind(kind: MediaKind): MediaCreationRecord? =
        dao.getLatestRecordOfKind(kind.name)?.toRecord()

    /**
     * 把 [record] 写进时间线并选中它：[MediaCreationRecord.nodeId] 对应的项已经存在时成为它的新版本，
     * 否则在时间线末尾另起一项。
     */
    suspend fun insertRecord(record: MediaCreationRecord) = database.withTransaction {
        val entity = record.toEntity()
        if (dao.getNode(entity.nodeId) == null) {
            dao.insertNode(
                MediaCreationNodeEntity(
                    id = entity.nodeId,
                    sessionId = entity.sessionId,
                    selectedRecordId = entity.id,
                    createAt = entity.createAt,
                )
            )
            dao.insertRecord(entity)
        } else {
            dao.insertRecord(entity)
            dao.selectRecord(entity.nodeId, entity.id)
        }
        dao.getSession(entity.sessionId)?.let { session ->
            dao.updateSession(session.copy(
                title = session.title.ifBlank { deriveMediaCreationTitle(record.prompt) },
                updateAt = System.currentTimeMillis(),
            ))
        }
    }

    /**
     * 原子地修改一条记录，返回修改后的记录；记录已被删除时返回 null。
     */
    suspend fun updateRecord(
        id: Uuid,
        transform: (MediaCreationRecord) -> MediaCreationRecord,
    ): MediaCreationRecord? = database.withTransaction {
        val stored = dao.getRecord(id.toString()) ?: return@withTransaction null
        val current = stored.toRecord()
        val updated = transform(current)
        if (updated != current) {
            val entity = updated.copy(updateAt = Instant.now()).toEntity()
            dao.updateRecord(if (updated.inputs === current.inputs) entity.copy(inputs = stored.inputs) else entity)
        }
        updated
    }

    /**
     * 删除一个版本。它是所在项的最后一个版本时这一项也随之消失；删掉的是正在显示的版本时，
     * 改为显示它前面的那个，没有的话显示后面的。
     */
    suspend fun deleteRecord(record: MediaCreationRecord) {
        database.withTransaction {
            val id = record.id.toString()
            val nodeId = record.nodeId.toString()
            val versions = dao.getVersionIds(nodeId)
            dao.deleteRecord(id)
            val node = dao.getNode(nodeId) ?: return@withTransaction
            val remaining = versions - id
            when {
                remaining.isEmpty() -> dao.deleteNode(nodeId)
                node.selectedRecordId == id ->
                    dao.selectRecord(nodeId, remaining[(versions.indexOf(id) - 1).coerceIn(remaining.indices)])
            }
        }
        withContext(Dispatchers.IO) { recordDir(record.sessionId, record.id).deleteRecursively() }
    }

    // ---- 映射 ----

    private fun MediaCreationSessionEntity.toSession() = MediaCreationSession(
        id = Uuid.parse(id),
        title = title,
        draft = decodeOrDefault(draft, MediaCreationDraft()),
        createAt = Instant.ofEpochMilli(createAt),
        updateAt = Instant.ofEpochMilli(updateAt),
    )

    private fun MediaCreationSession.toEntity() = MediaCreationSessionEntity(
        id = id.toString(),
        title = title,
        draft = json.encodeToString(draft),
        createAt = createAt.toEpochMilli(),
        updateAt = updateAt.toEpochMilli(),
    )

    private fun MediaCreationRecordEntity.toRecord() = MediaCreationRecord(
        id = Uuid.parse(id),
        sessionId = Uuid.parse(sessionId),
        nodeId = Uuid.parse(nodeId),
        providerId = Uuid.parse(providerId),
        providerName = providerName,
        modelId = modelId,
        kind = MediaKind.valueOf(kind),
        prompt = prompt,
        params = decodeOrDefault(params, MediaCreationParams()),
        inputs = decodeOrDefault(inputs, emptyList()),
        status = MediaCreationStatus.valueOf(status),
        taskId = taskId,
        error = error,
        outputs = decodeOrDefault(outputs, emptyList()),
        createAt = Instant.ofEpochMilli(createAt),
        updateAt = Instant.ofEpochMilli(updateAt),
    )

    private fun MediaCreationRecord.toEntity() = MediaCreationRecordEntity(
        id = id.toString(),
        sessionId = sessionId.toString(),
        nodeId = nodeId.toString(),
        providerId = providerId.toString(),
        providerName = providerName,
        modelId = modelId,
        kind = kind.name,
        prompt = prompt,
        params = json.encodeToString(params),
        inputs = json.encodeToString(inputs),
        status = status.name,
        taskId = taskId,
        error = error,
        outputs = json.encodeToString(outputs),
        createAt = createAt.toEpochMilli(),
        updateAt = updateAt.toEpochMilli(),
    )

    private inline fun <reified T> decodeOrDefault(text: String, default: T): T =
        runCatching { json.decodeFromString<T>(text) }.getOrDefault(default)

    companion object {
        private const val DRAFT_DIR = "draft"
        private const val PAGE_SIZE = 20
    }
}
