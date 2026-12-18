package me.rerere.rikkihub.service

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.core.TokenUsage
import me.rerere.common.http.await
import me.rerere.mediagen.model.ImageRole
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaGenerationOutput
import me.rerere.mediagen.model.MediaGenerationStatus
import me.rerere.mediagen.model.MediaGenerationTask
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationManager
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.mediagen.provider.capabilities
import me.rerere.mediagen.provider.providers.MediaGenerationApiException
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.BuildConfig
import me.rerere.rikkihub.MEDIA_CREATION_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.files.MaskedEdit
import me.rerere.rikkihub.data.files.MediaCreationFiles
import me.rerere.rikkihub.data.remote.RemoteFileStore
import me.rerere.rikkihub.data.model.MediaCreationAsset
import me.rerere.rikkihub.data.model.MediaCreationDraft
import me.rerere.rikkihub.data.model.MediaCreationOutput
import me.rerere.rikkihub.data.model.MediaCreationParams
import me.rerere.rikkihub.data.model.MediaCreationRecord
import me.rerere.rikkihub.data.model.MediaCreationStatus
import me.rerere.rikkihub.data.model.buildMediaGenerationRequest
import me.rerere.rikkihub.data.model.supportedBy
import me.rerere.rikkihub.data.repository.MediaCreationRepository
import me.rerere.rikkihub.utils.sendNotification
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import kotlin.uuid.Uuid

private const val TAG = "MediaCreationService"

/**
 * 一次提交的内容。[assets] 可以指向任何已有的本地文件（草稿里的素材、别的记录的输入或输出），
 * 只有同一项先前已经保存的输入可以直接复用，其他素材在提交时复制。
 *
 * [nodeId] 非空时新记录成为时间线上那一项的新版本，否则另起一项。
 */
data class MediaCreationSubmission(
    val sessionId: Uuid,
    val nodeId: Uuid? = null,
    val provider: MediaGenerationProviderSetting,
    val model: MediaGenerationModel,
    val prompt: String,
    val params: MediaCreationParams,
    val assets: List<MediaCreationAsset>,
    val inputRecordId: Uuid? = null,
)

/**
 * 媒体创作的生成任务。每条记录一个协程，互不阻塞；任务挂在应用级作用域上，离开页面后继续运行，
 * 并由 [MediaCreationForegroundService] 把进程留在前台。
 *
 * 一条记录的流程：上传素材（只有要求公网地址的接口需要）→ 提交 → 轮询到终态 → 把结果下载到本地。
 * 进度全部写进数据库，界面只需要观察记录。
 */
class MediaCreationService(
    private val context: Application,
    private val appScope: AppScope,
    private val settingsStore: SettingsStore,
    private val repository: MediaCreationRepository,
    private val manager: MediaGenerationManager,
    private val remoteFileStore: RemoteFileStore,
    private val okHttpClient: OkHttpClient,
    private val usageRecorder: UsageRecorder? = null,
) {
    private val jobs = ConcurrentHashMap<Uuid, Job>()
    // 只缓存运行中任务的最新预览，不把中间帧写入数据库或相册。
    private val previews = MutableStateFlow<Map<Uuid, Bitmap>>(emptyMap())

    internal fun observePreview(id: Uuid) = previews.map { it[id] }

    // 记录提交可挂起等待 Room。草稿此时仍能清理，两把锁互不嵌套。
    private class SessionLocks {
        val draft = Mutex()
        val inputs = Mutex()
    }
    private val sessionLocks = ConcurrentHashMap<Uuid, SessionLocks>()
    private val draftLock = Any()
    private val submittingDrafts = HashMap<Uuid, Pair<Uuid, Set<String>>>()
    private val activeVmDrafts = HashMap<Uuid, Pair<Uuid, Set<String>>>()
    private val pendingCleanupDrafts = HashMap<Uuid, MutableSet<String>>()
    private val deferredInputs = HashMap<Uuid, MutableSet<String>>()
    private val preparingSubmits = HashMap<Uuid, MutableSet<Job>>()
    private val deletingSessions = HashSet<Uuid>()

    private fun locks(sessionId: Uuid) = sessionLocks.computeIfAbsent(sessionId) { SessionLocks() }

    internal fun isSessionDraftPath(sessionId: Uuid, path: String): Boolean {
        val prefix = repository.relativePath(repository.draftDir(sessionId)) + File.separator
        return path.startsWith(prefix)
    }

    internal fun isSessionInputPath(sessionId: Uuid, path: String): Boolean {
        val prefix = "${FileFolders.MEDIA_CREATION}/$sessionId/input-"
        return path.startsWith(prefix) && INPUT_PATH.matches(path.substring(prefix.length))
    }

    suspend fun <T> withDraftCopyLock(sessionId: Uuid, block: suspend () -> T): T =
        locks(sessionId).draft.withLock { block() }

    internal suspend fun openDraft(sessionId: Uuid, vmToken: Uuid): MediaCreationDraft? =
        locks(sessionId).inputs.withLock {
            val draft = repository.getSession(sessionId)?.draft ?: return@withLock null
            updateActiveDraftPaths(sessionId, vmToken, draft.assets.mapTo(HashSet()) { it.path })
            draft
        }

    fun updateActiveDraftPaths(sessionId: Uuid, vmToken: Uuid, paths: Set<String>) {
        val draftPaths = paths.filterTo(HashSet()) { isSessionDraftPath(sessionId, it) || isSessionInputPath(sessionId, it) }
        synchronized(draftLock) {
            if (draftPaths.isEmpty()) {
                activeVmDrafts.remove(vmToken)
            } else {
                activeVmDrafts[vmToken] = sessionId to draftPaths
            }
        }
        resumeInputSweep(sessionId)
    }

    fun clearActiveDraftPaths(vmToken: Uuid) {
        val removed = synchronized(draftLock) { activeVmDrafts.remove(vmToken) } ?: return
        resumeInputSweep(removed.first)
    }

    private fun resumeInputSweep(sessionId: Uuid) {
        val released = synchronized(draftLock) {
            if (sessionId in deletingSessions) return
            val pending = deferredInputs[sessionId] ?: return
            val ready = pending.filterNotTo(HashSet()) { isDraftPathProtectedLocked(sessionId, it) }
            pending.removeAll(ready)
            if (pending.isEmpty()) deferredInputs.remove(sessionId)
            ready
        }
        if (released.isNotEmpty()) appScope.launch { pruneUnusedInputs(sessionId, released) }
    }

    /** 在共享草稿锁与保护表下扫描会话草稿目录，删除未被引用的残留文件（正在提交或活跃 VM 选用的跳过）。 */
    suspend fun pruneUnusedDraftFiles(sessionId: Uuid, keepPaths: Set<String>) {
        withContext(Dispatchers.IO) {
            locks(sessionId).draft.withLock {
                val expectedParent = repository.draftDir(sessionId)
                val files = expectedParent.listFiles() ?: return@withLock
                for (file in files) {
                    val relPath = repository.relativePath(file)
                    if (relPath in keepPaths) continue
                    synchronized(draftLock) {
                        if (!isDraftPathProtectedLocked(sessionId, relPath) && file.parentFile == expectedParent) {
                            file.delete()
                        }
                    }
                }
            }
        }
    }

    internal suspend fun saveDraft(sessionId: Uuid, draft: MediaCreationDraft) {
        val released = locks(sessionId).inputs.withLock { repository.saveDraft(sessionId, draft) }
        pruneUnusedInputs(sessionId, released)
    }

    /** 恢复时附件与数据库可分开安装。只回收本次明确释放的输入，不扫其他版本或快照的文件。 */
    private suspend fun pruneUnusedInputs(sessionId: Uuid, released: Set<String>) {
        if (released.isEmpty()) return
        withContext(Dispatchers.IO) {
            val candidates = released.filter { isSessionInputPath(sessionId, it) }
            if (candidates.isEmpty()) return@withContext
            locks(sessionId).inputs.withLock {
                try {
                    val used = repository.referencedInputs(sessionId) ?: return@withLock
                    val root = context.filesDir.canonicalFile
                    for (path in candidates) {
                        if (path in used) continue
                        val file = repository.resolve(path)
                        if (file.canonicalFile != File(root, path)) continue
                        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
                        synchronized(draftLock) {
                            if (isDraftPathProtectedLocked(sessionId, path)) {
                                deferredInputs.getOrPut(sessionId) { HashSet() }.add(path)
                            } else if (file.delete()) {
                                file.parentFile?.delete()
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Cannot verify media input references: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    /** 清理已从草稿移除的文件；若仍有提交任务正在读取该路径，记入待清理队列待提交收尾后复核删除。 */
    fun cleanupRemovedDraftFiles(sessionId: Uuid, candidatePaths: Set<String>) {
        val draftCandidates = candidatePaths.filterTo(HashSet()) { isSessionDraftPath(sessionId, it) }
        if (draftCandidates.isEmpty()) return
        appScope.launch(Dispatchers.IO) {
            cleanupDraftPathsNow(sessionId, draftCandidates)
        }
    }

    private suspend fun cleanupDraftPathsNow(sessionId: Uuid, draftCandidates: Set<String>) {
        locks(sessionId).draft.withLock {
            val expectedParent = repository.draftDir(sessionId)
            for (path in draftCandidates) {
                val file = repository.resolve(path)
                if (file.parentFile != expectedParent) continue
                synchronized(draftLock) {
                    if (isActiveInVmLocked(sessionId, path)) continue
                    if (isSubmittingLocked(sessionId, path)) {
                        pendingCleanupDrafts.getOrPut(sessionId) { HashSet() }.add(path)
                        continue
                    }
                    file.delete()
                }
            }
        }
    }

    private fun isActiveInVmLocked(sessionId: Uuid, path: String): Boolean =
        activeVmDrafts.values.any { (sid, paths) -> sid == sessionId && path in paths }

    private fun isSubmittingLocked(sessionId: Uuid, path: String): Boolean =
        submittingDrafts.values.any { (sid, paths) -> sid == sessionId && path in paths }

    private fun isDraftPathProtectedLocked(sessionId: Uuid, path: String): Boolean =
        isActiveInVmLocked(sessionId, path) || isSubmittingLocked(sessionId, path)

    internal fun submittingDraftPathsForTesting(sessionId: Uuid): Set<String> = synchronized(draftLock) {
        submittingDrafts.values.asSequence()
            .filter { it.first == sessionId }
            .flatMap { it.second.asSequence() }
            .toSet()
    }

    /**
     * 新建一条记录并开始生成。提交过程放在应用级作用域里，调用方中途被取消也不会留下半条记录，
     * 且本次提交涉及的草稿文件受应用级保护直至提交完成，不会被页面退出或重开提前删除。
     */
    suspend fun submit(submission: MediaCreationSubmission): MediaCreationRecord {
        val draftPaths = submission.assets.asSequence()
            .map { it.path }
            .filter { isSessionDraftPath(submission.sessionId, it) || isSessionInputPath(submission.sessionId, it) }
            .toSet()
        val submitToken = Uuid.random()
        val deferred = appScope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val capabilities = submission.provider.capabilities(submission.model.kind, submission.model.modelId)
                ?: error(context.getString(R.string.media_creation_error_kind_unsupported, submission.provider.name))
            submission.assets.firstOrNull { it.role.isEditLayer }?.let { layer ->
                require(capabilities.supportsImage26) { context.getString(R.string.media_image26_model_changed) }
                require(layer.role != ImageRole.MASK || submission.params.image26?.format != "gif") {
                    context.getString(R.string.media_image26_gif_mask)
                }
                val source = submission.assets.firstOrNull { it.role == ImageRole.REFERENCE }
                require(source != null && (layer.sourcePath == null || source.path == layer.sourcePath)) {
                    context.getString(R.string.media_image26_rebind)
                }
                if (layer.isolateMask) {
                    require(layer.role == ImageRole.MASK && submission.assets.size == 2 &&
                        (submission.params.count ?: 1) == 1 && submission.params.image26?.format in listOf(null, "png", "webp")
                    ) { context.getString(R.string.media_image26_local_requirements) }
                }
                require(MediaCreationFiles.validEditLayer(
                    repository.resolve(source.path), repository.resolve(layer.path), layer.role,
                )) { context.getString(R.string.media_image26_layer_error) }
            }
            val recordId = Uuid.random()
            val assets = submission.assets.supportedBy(capabilities)
            locks(submission.sessionId).inputs.withLock {
                val directory = File(repository.sessionDir(submission.sessionId), "input-$recordId")
                try {
                    val record = MediaCreationRecord(
                        id = recordId,
                        sessionId = submission.sessionId,
                        nodeId = submission.nodeId ?: Uuid.random(),
                        providerId = submission.provider.id,
                        providerName = submission.provider.name,
                        modelId = submission.model.modelId,
                        kind = submission.model.kind,
                        prompt = submission.prompt.trim(),
                        params = submission.params.supportedBy(capabilities),
                        inputs = copyInputs(submission, directory, assets),
                    )
                    // 先登记任务，避免恢复逻辑把刚写入的记录当作被中断。
                    val job = register(record.id, record.sessionId)
                        ?: error(context.getString(R.string.media_creation_error_task_exists))
                    try {
                        repository.insertRecord(record)
                    } catch (e: Throwable) {
                        job.cancel()
                        throw e
                    }
                    job.start()
                    record
                } catch (e: Throwable) {
                    // 取消可与事务提交同时发生。只回滚本次创建、且未登记的输入。
                    withContext(NonCancellable) {
                        if (directory.exists() && repository.getRecord(recordId) == null) directory.deleteRecursively()
                    }
                    throw e
                }
            }
        }
        val accepted = synchronized(draftLock) {
            if (submission.sessionId in deletingSessions) {
                false
            } else {
                if (draftPaths.isNotEmpty()) {
                    submittingDrafts[submitToken] = submission.sessionId to draftPaths
                }
                preparingSubmits.getOrPut(submission.sessionId) { LinkedHashSet() }.add(deferred)
                true
            }
        }
        if (!accepted) {
            deferred.cancel()
            throw kotlinx.coroutines.CancellationException("Media creation session is being deleted")
        }
        deferred.invokeOnCompletion {
            val readyCleanup = synchronized(draftLock) {
                preparingSubmits[submission.sessionId]?.let { set ->
                    set.remove(deferred)
                    if (set.isEmpty()) preparingSubmits.remove(submission.sessionId)
                }
                submittingDrafts.remove(submitToken)
                if (submission.sessionId in deletingSessions) {
                    emptySet()
                } else {
                    val pending = pendingCleanupDrafts[submission.sessionId]
                    if (pending == null) {
                        emptySet()
                    } else {
                        val ready = pending.filterNotTo(HashSet()) { isSubmittingLocked(submission.sessionId, it) }
                        pending.removeAll(ready)
                        if (pending.isEmpty()) pendingCleanupDrafts.remove(submission.sessionId)
                        ready
                    }
                }
            }
            if (readyCleanup.isNotEmpty()) {
                appScope.launch(Dispatchers.IO) {
                    cleanupDraftPathsNow(submission.sessionId, readyCleanup)
                }
            }
            resumeInputSweep(submission.sessionId)
        }
        deferred.start()
        return deferred.await()
    }

    /**
     * 重新执行失败或已取消的记录。服务端还有任务时接着查询，否则重新提交。
     */
    suspend fun retry(recordId: Uuid) = inAppScope {
        val sessionId = repository.getRecord(recordId)?.sessionId ?: return@inAppScope
        locks(sessionId).inputs.withLock {
            if (synchronized(draftLock) { sessionId in deletingSessions }) return@withLock
            val job = register(recordId, sessionId) ?: return@withLock
            var started = false
            try {
                val record = repository.updateRecord(recordId) { record ->
                    if (record.status == MediaCreationStatus.SUCCEEDED) record else record.copy(
                        status = if (record.taskId != null) MediaCreationStatus.RUNNING else MediaCreationStatus.PREPARING,
                        error = null,
                        outputs = emptyList(),
                    )
                }
                if (record != null && record.status != MediaCreationStatus.SUCCEEDED) started = job.start()
            } finally {
                if (!started) job.cancel()
            }
        }
    }

    // 登记和最终操作都持有 inputs。等待上传/下载退出时放锁，回来后既复核版本，也复核同一版本的新任务。
    private suspend fun <T> afterJobsStopped(
        sessionId: Uuid,
        recordIds: suspend () -> List<Uuid>,
        commit: suspend (List<Uuid>) -> T,
    ): T {
        val inputs = locks(sessionId).inputs
        while (true) {
            val pending = inputs.withLock {
                val ids = recordIds()
                val running = ids.mapNotNull { jobs[it] }
                if (running.isEmpty()) return commit(ids)
                running
            }
            pending.forEach { it.cancelAndJoin() }
        }
    }

    /**
     * 停止等待一条记录。已经提交给服务端的任务无法撤回，[MediaCreationRecord.taskId] 会保留，之后可以重试接着查询。
     */
    suspend fun cancel(recordId: Uuid) = inAppScope {
        val sessionId = repository.getRecord(recordId)?.sessionId ?: return@inAppScope null
        afterJobsStopped(sessionId, { listOf(recordId) }) {
            repository.updateRecord(recordId) { record ->
                if (record.status.isActive) record.copy(status = MediaCreationStatus.CANCELLED) else record
            }
        }
    }

    suspend fun deleteRecord(recordId: Uuid) = inAppScope {
        val record = repository.getRecord(recordId) ?: return@inAppScope
        afterJobsStopped(record.sessionId, { listOf(recordId) }) {
            repository.deleteRecord(record)
        }
        pruneUnusedInputs(record.sessionId, record.inputs.mapTo(HashSet()) { it.path })
    }

    /** 删除时间线上的若干项，连同它们的所有版本，返回删掉的记录。 */
    suspend fun deleteNodes(sessionId: Uuid, nodeIds: Collection<Uuid>): List<Uuid> = inAppScope {
        val removed = mutableListOf<Uuid>()
        val released = HashSet<String>()
        for (nodeId in nodeIds) {
            afterJobsStopped(sessionId, { repository.getVersionIds(nodeId) }) { versions ->
                released += repository.deleteNode(sessionId, nodeId, versions)
                removed += versions
            }
        }
        pruneUnusedInputs(sessionId, released)
        removed
    }

    suspend fun deleteSession(sessionId: Uuid) = inAppScope<Unit> {
        val pendingSubmits = synchronized(draftLock) {
            if (!deletingSessions.add(sessionId)) return@inAppScope
            preparingSubmits[sessionId]?.toList().orEmpty()
        }
        try {
            pendingSubmits.forEach { it.cancelAndJoin() }
            afterJobsStopped(sessionId, { repository.getRecordsOfSession(sessionId).map { it.id } }) {
                repository.deleteSession(sessionId)
            }
            sessionLocks.remove(sessionId)
        } finally {
            synchronized(draftLock) {
                deletingSessions.remove(sessionId)
                pendingCleanupDrafts.remove(sessionId)
                deferredInputs.remove(sessionId)
            }
        }
    }

    /**
     * 进程启动后接管上次没跑完的记录：有任务 ID 的接着查询，其余的在提交前就被中断了，标记为失败。
     */
    fun resumePending() {
        appScope.launch {
            runCatching {
                repository.getActiveRecords().forEach { pending ->
                    locks(pending.sessionId).inputs.withLock {
                        if (jobs.containsKey(pending.id) || synchronized(draftLock) { pending.sessionId in deletingSessions }) {
                            return@withLock
                        }
                        val record = repository.getRecord(pending.id)?.takeIf { it.status.isActive } ?: return@withLock
                        if (record.inputs.any { it.isolateMask }) {
                            withContext(Dispatchers.IO) { File(context.cacheDir, "image-edit-${record.id}").deleteRecursively() }
                        }
                        if (record.taskId != null) {
                            register(record.id, record.sessionId)?.start()
                        } else {
                            repository.updateRecord(record.id) {
                                it.copy(
                                    status = MediaCreationStatus.FAILED,
                                    error = context.getString(R.string.media_creation_error_interrupted),
                                )
                            }
                        }
                    }
                }
            }.onFailure {
                Log.e(TAG, "resumePending failed", it)
            }
        }
    }

    // 记录已有任务在跑时返回 null
    private fun register(recordId: Uuid, sessionId: Uuid): Job? {
        val job = appScope.launch(start = CoroutineStart.LAZY) {
            val foreground = MediaCreationForegroundService.acquire(context, recordId, sessionId)
            try {
                run(recordId)
            } finally {
                if (recordId in previews.value) previews.update { it - recordId }
                if (foreground) MediaCreationForegroundService.release(context, recordId)
            }
        }
        if (jobs.putIfAbsent(recordId, job) != null) {
            job.cancel()
            return null
        }
        // A lazy job can be cancelled before its body (and its finally block) ever runs.
        job.invokeOnCompletion { jobs.remove(recordId, job) }
        return job
    }

    private suspend fun run(recordId: Uuid) {
        try {
            generate(recordId)
        } catch (e: Throwable) {
            // 被取消时记录的状态由取消方负责
            currentCoroutineContext().ensureActive()
            Log.e(TAG, "Generation $recordId failed", e)
            repository.updateRecord(recordId) {
                it.copy(status = MediaCreationStatus.FAILED, error = e.toDisplayMessage())
            }
        }
        repository.getRecord(recordId)?.let(::notifyFinished)
    }

    private suspend fun generate(recordId: Uuid) {
        val record = repository.getRecord(recordId) ?: return
        val setting = settingsStore.settingsFlow.first { !it.init }
            .mediaGenerationProviders.find { it.id == record.providerId }
            ?: error(context.getString(R.string.media_creation_error_provider_deleted, record.providerName))
        val model = MediaGenerationModel(modelId = record.modelId, kind = record.kind)

        val edit = record.inputs.singleOrNull { it.isolateMask }?.let { mask ->
            val source = record.inputs.single { it.role == ImageRole.REFERENCE }
            withContext(Dispatchers.IO) {
                MaskedEdit(repository.resolve(source.path), repository.resolve(mask.path), record.params.resolution)
            }
        }
        val task = if (record.taskId != null) {
            awaitTask(setting, model, record.id, record.taskId, since = record.updateAt)
        } else {
            val created = create(setting, model, record, edit)
            if (created.isTerminal) {
                created
            } else {
                // 任务已经在服务端跑起来了：就算此刻被取消也要把任务 ID 记下来，否则再也找不回它
                withContext(NonCancellable) {
                    repository.updateRecord(record.id) {
                        it.copy(taskId = created.id, status = created.status.toCreationStatus(it.status))
                    }
                }
                delay(POLL_INTERVAL)
                awaitTask(setting, model, record.id, created.id, since = Instant.now())
            }
        }

        if (task.status != MediaGenerationStatus.SUCCEEDED) {
            // 服务端的任务已经结束，没有再查询的意义
            repository.updateRecord(record.id) {
                it.copy(status = MediaCreationStatus.FAILED, taskId = null, error = task.failureMessage(context))
            }
            return
        }

        repository.updateRecord(record.id) { it.copy(status = MediaCreationStatus.DOWNLOADING) }
        val outputs = downloadOutputs(setting, record, task, edit)
        repository.updateRecord(record.id) {
            if (outputs.isEmpty()) {
                it.copy(
                    status = MediaCreationStatus.FAILED,
                    taskId = null,
                    error = context.getString(R.string.media_creation_error_no_output),
                )
            } else {
                it.copy(status = MediaCreationStatus.SUCCEEDED, outputs = outputs, error = null)
            }
        }
    }

    private suspend fun create(
        setting: MediaGenerationProviderSetting,
        model: MediaGenerationModel,
        record: MediaCreationRecord,
        edit: MaskedEdit?,
    ): MediaGenerationTask {
        val capabilities = setting.capabilities(record.kind, record.modelId)
            ?: error(context.getString(R.string.media_creation_error_kind_unsupported, setting.name))
        if (record.params.image26 != null || record.inputs.any { it.role.isEditLayer }) {
            check(capabilities.supportsImage26) { context.getString(R.string.media_image26_model_changed) }
        }
        val temp = edit?.let { File(context.cacheDir, "image-edit-${record.id}") }
        try {
            val assets = if (edit == null) record.inputs else record.inputs.sortedBy { it.role.isEditLayer }
            val urls = when {
                edit != null -> withContext(Dispatchers.IO) { edit.prepare(checkNotNull(temp)) }
                capabilities.requiresRemoteInputs && assets.isNotEmpty() -> {
                    check(remoteFileStore.isConfigured) { context.getString(R.string.media_creation_error_upload_required) }
                    repository.updateRecord(record.id) { it.copy(status = MediaCreationStatus.PREPARING) }
                    assets.map { remoteFileStore.upload(repository.resolve(it.path)).getOrThrow().url }
                }
                else -> assets.map { repository.resolve(it.path).absolutePath }
            }
            repository.updateRecord(record.id) { it.copy(status = MediaCreationStatus.RUNNING) }
            val startedAt = System.currentTimeMillis()
            val params = if (edit == null) record.params else record.params.copy(resolution = edit.size)
            val request = buildMediaGenerationRequest(record.prompt, params, assets, urls, capabilities) { image ->
                val preview = decodePreview(image, edit)
                if (preview != null) {
                    previews.update { it + (record.id to preview) }
                    if (BuildConfig.DEBUG) Log.d(TAG, "Preview ${record.id} published after ${System.currentTimeMillis() - startedAt} ms")
                }
            }
            val tracked = if (BuildConfig.DEBUG && params.image26?.partialImages != null) {
                request.copy(onImageEvent = { event ->
                    Log.d(TAG, "Preview ${record.id} ${System.currentTimeMillis() - startedAt} ms $event")
                })
            } else request
            val task = manager.create(setting, model, tracked).getOrElse {
                currentCoroutineContext().ensureActive()
                throw it
            }
            val usage = task.usage
            if (capabilities.supportsImage26 && usage != null) {
                usageRecorder?.recordDirectUsage(
                    source = UsageSource.MEDIA_CREATION,
                    providerId = "media:${setting.id}",
                    modelId = "media:${setting.id}:${model.modelId}",
                    modelName = model.modelId,
                    startedAt = startedAt,
                    usageComplete = usage.inputTokens != null && usage.outputTokens != null && usage.totalTokens != null,
                    usage = TokenUsage(
                        promptTokens = usage.inputTokens?.toInt() ?: 0,
                        completionTokens = usage.outputTokens?.toInt() ?: 0,
                        totalTokens = usage.totalTokens?.toInt() ?: 0,
                    ),
                )
            }
            return task
        } finally {
            if (temp != null) withContext(NonCancellable + Dispatchers.IO) { temp.deleteRecursively() }
        }
    }

    private fun decodePreview(data: ByteArray, edit: MaskedEdit?): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, options)
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 768) {
            options.inSampleSize *= 2
        }
        val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size, options) ?: return null
        if (edit == null) return bitmap
        return try {
            edit.preview(bitmap)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not compose preview", e)
            null
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * 轮询到终态。网络抖动和服务端的临时错误不代表任务失败，退避后继续查询；
     * 接口明确拒绝（4xx）、连续失败太多次或等待超时才放弃，此时记录仍保留任务 ID，可以重试。
     *
     * 时限从 [since] 算起。接着查询已有任务时传记录最后一次变化的时间，而不是现在：
     * 否则进程每重启一次时限就续一次，一个始终不结束的任务会被永远查下去。
     */
    private suspend fun awaitTask(
        setting: MediaGenerationProviderSetting,
        model: MediaGenerationModel,
        recordId: Uuid,
        taskId: String,
        since: Instant,
    ): MediaGenerationTask {
        val deadline = since + MAX_WAIT.toJavaDuration()
        var failures = 0
        while (true) {
            val result = manager.query(setting, model, taskId)
            currentCoroutineContext().ensureActive()
            result.onSuccess { task ->
                failures = 0
                if (task.isTerminal) return task
                repository.updateRecord(recordId) { it.copy(status = task.status.toCreationStatus(it.status)) }
            }.onFailure { error ->
                failures++
                Log.w(TAG, "Query $taskId failed ($failures)", error)
                if (!error.isRetryable() || failures >= MAX_QUERY_FAILURES) throw error
            }
            check(Instant.now() < deadline) { context.getString(R.string.media_creation_error_timeout) }
            delay(pollDelay(failures))
        }
    }

    private suspend fun copyInputs(
        submission: MediaCreationSubmission,
        directory: File,
        assets: List<MediaCreationAsset>,
    ): List<MediaCreationAsset> {
        if (assets.isEmpty()) return emptyList()
        val previous = submission.inputRecordId?.let { repository.getRecord(it) }
            ?.takeIf { it.sessionId == submission.sessionId && it.nodeId == submission.nodeId }
        val copied = assets.mapIndexed { index, asset ->
            currentCoroutineContext().ensureActive()
            val source = repository.resolve(asset.path)
            check(source.isFile) { context.getString(R.string.media_creation_error_asset_missing) }
            val name = "in_$index.${source.extension.ifEmpty { "bin" }}"
            // 上传时文件名对服务商可见。只有原槽位、同会话登记的只读副本才能复用。
            if (previous?.inputs?.getOrNull(index)?.path == asset.path && source.name == name &&
                isSessionInputPath(submission.sessionId, asset.path) &&
                source.canonicalFile == File(context.filesDir.canonicalFile, asset.path)
            ) {
                asset
            } else {
                val target = File(directory, name)
                val partial = File(directory, name + MediaCreationFiles.PARTIAL_SUFFIX)
                source.copyTo(partial)
                check(partial.renameTo(target)) { context.getString(R.string.media_creation_error_save_failed) }
                asset.copy(path = repository.relativePath(target))
            }
        }
        val source = copied.firstOrNull { it.role == ImageRole.REFERENCE }
        return copied.map { if (it.role.isEditLayer) it.copy(sourcePath = source?.path) else it }
    }

    private suspend fun downloadOutputs(
        setting: MediaGenerationProviderSetting,
        record: MediaCreationRecord,
        task: MediaGenerationTask,
        edit: MaskedEdit?,
    ): List<MediaCreationOutput> = withContext(Dispatchers.IO) {
        val dir = repository.recordDir(record.sessionId, record.id).apply { mkdirs() }
        // 清掉上一次没下完的残留
        dir.listFiles { file -> file.name.startsWith(OUTPUT_PREFIX) }?.forEach { it.delete() }

        task.outputs.mapIndexedNotNull { index, output ->
            val isVideo = output.mimeType.startsWith("video/")
            val file = File(dir, "$OUTPUT_PREFIX$index.${output.fileExtension()}")
            val data = output.data
            val url = output.url
            when {
                data != null -> file.writeBytes(data)
                url != null -> download(setting, url, file)
                else -> return@mapIndexedNotNull null
            }

            if (isVideo) {
                val poster = File(dir, "$OUTPUT_PREFIX${index}_poster.jpg")
                    .takeIf { MediaCreationFiles.extractFrame(file, it, last = false) }
                // 尾帧只是「续写」时的捷径，下载不到就等用的时候再从视频里抽
                val lastFrame = output.lastFrameUrl?.let { lastFrameUrl ->
                    File(dir, "$OUTPUT_PREFIX${index}_last.${lastFrameUrl.urlExtension() ?: "jpg"}")
                        .takeIf { runCatching { download(setting, lastFrameUrl, it, attempts = 1) }.isSuccess }
                }
                val info = MediaCreationFiles.videoInfo(file)
                MediaCreationOutput(
                    path = repository.relativePath(file),
                    mimeType = output.mimeType,
                    width = info?.width,
                    height = info?.height,
                    durationSeconds = output.durationSeconds ?: info?.durationSeconds,
                    posterPath = poster?.let(repository::relativePath),
                    lastFramePath = lastFrame?.let(repository::relativePath),
                )
            } else {
                var cleared = false
                val merged = edit?.let {
                    val target = File(dir, "${OUTPUT_PREFIX}${index}_merged.png")
                    try {
                        cleared = it.save(file, target)
                        target
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        target.delete()
                        Log.w(TAG, "Keeping the unmerged image", e)
                        null
                    }
                }
                val info = MediaCreationFiles.imageInfo(merged ?: file)
                MediaCreationOutput(
                    path = repository.relativePath(merged ?: file),
                    patchPath = if (edit != null) repository.relativePath(file) else null,
                    selectionCleared = cleared,
                    mimeType = if (merged == null) output.mimeType else "image/png",
                    width = info?.width ?: output.resolution?.substringBefore('x')?.toIntOrNull(),
                    height = info?.height ?: output.resolution?.substringAfter('x', "")?.toIntOrNull(),
                    requestTokens = task.usage?.totalTokens?.takeIf { index == 0 && task.provider == "openai" },
                )
            }
        }
    }

    private suspend fun download(
        setting: MediaGenerationProviderSetting,
        url: String,
        target: File,
        attempts: Int = DOWNLOAD_ATTEMPTS,
    ) {
        // 个别厂商的结果地址没有签名，要带着密钥去取
        val resolved = url.toHttpUrlOrNull() ?: setting.baseUrl.toHttpUrlOrNull()?.resolve(url)
            ?: throw IOException("Invalid media download URL")
        val request = Request.Builder().url(resolved).build()
        val client = okHttpClient.newBuilder().addNetworkInterceptor { chain ->
            val hop = chain.request()
            val headers = setting.downloadHeaders(hop.url.toString())
            val next = hop.newBuilder().removeHeader("Authorization")
            for ((name, value) in headers) next.header(name, value)
            chain.proceed(next.build())
        }.build()
        var attempt = 0
        while (true) {
            attempt++
            try {
                downloadOnce(client, request, target)
                return
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (attempt >= attempts) throw e
                Log.w(TAG, "Download failed ($attempt/$attempts)", e)
                delay(POLL_INTERVAL)
            }
        }
    }

    private suspend fun downloadOnce(client: OkHttpClient, request: Request, target: File) {
        val partial = File(target.parentFile, target.name + MediaCreationFiles.PARTIAL_SUFFIX)
        val call = client.newCall(request)
        try {
            coroutineScope {
                // 断流时线程卡在 read() 里，走不到 ensureActive()：取消时关掉连接，让 read() 立刻抛出来
                val canceller = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        call.cancel()
                    }
                }
                call.await().use { response ->
                    check(response.isSuccessful) {
                        context.getString(R.string.media_creation_error_download_failed, response.code)
                    }
                    response.body.byteStream().use { input ->
                        partial.outputStream().use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                }
                canceller.cancel()
            }
            check(partial.renameTo(target)) { context.getString(R.string.media_creation_error_save_failed) }
        } finally {
            partial.delete()
        }
    }

    private fun notifyFinished(record: MediaCreationRecord) {
        if (record.status != MediaCreationStatus.SUCCEEDED && record.status != MediaCreationStatus.FAILED) return
        // 应用在前台时时间线上已经能看到结果
        if (ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val isVideo = record.kind == MediaKind.VIDEO
        val succeeded = record.status == MediaCreationStatus.SUCCEEDED
        val titleRes = when {
            isVideo && succeeded -> R.string.media_creation_notification_video_succeeded
            isVideo -> R.string.media_creation_notification_video_failed
            succeeded -> R.string.media_creation_notification_image_succeeded
            else -> R.string.media_creation_notification_image_failed
        }
        context.sendNotification(
            channelId = MEDIA_CREATION_NOTIFICATION_CHANNEL_ID,
            notificationId = record.id.hashCode(),
        ) {
            title = context.getString(titleRes)
            content = record.error?.takeIf { record.status == MediaCreationStatus.FAILED }
                ?: record.prompt.ifBlank { record.modelId }
            autoCancel = true
            useDefaults = true
            category = NotificationCompat.CATEGORY_STATUS
            contentIntent = MediaCreationForegroundService.sessionPendingIntent(context, record.sessionId.toString())
        }
    }

    private suspend fun <T> inAppScope(block: suspend () -> T): T = appScope.async { block() }.await()

    companion object {
        private val INPUT_PATH = Regex("""[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}/in_[0-9]+\.[a-zA-Z0-9]+""")
        private const val OUTPUT_PREFIX = "out_"
        private const val DOWNLOAD_ATTEMPTS = 3
        private const val MAX_QUERY_FAILURES = 20
        private val POLL_INTERVAL = 5.seconds
        private val MAX_POLL_INTERVAL = 60.seconds
        private val MAX_WAIT = 24.hours

        // 查询成功时按固定间隔轮询，连续失败时逐步放慢
        private fun pollDelay(failures: Int): Duration =
            (POLL_INTERVAL * (1 shl failures.coerceIn(0, 4))).coerceAtMost(MAX_POLL_INTERVAL)
    }
}

private fun MediaGenerationStatus.toCreationStatus(current: MediaCreationStatus): MediaCreationStatus = when (this) {
    MediaGenerationStatus.QUEUED -> MediaCreationStatus.QUEUED
    MediaGenerationStatus.RUNNING -> MediaCreationStatus.RUNNING
    // 认不出的状态当作还在进行，保持界面上原来的显示
    else -> current.takeIf { it == MediaCreationStatus.QUEUED } ?: MediaCreationStatus.RUNNING
}

private fun MediaGenerationTask.failureMessage(context: Context): String {
    val reason = error?.let { error -> listOfNotNull(error.code, error.message).joinToString("：") }
    return reason?.takeIf(String::isNotBlank) ?: when (status) {
        MediaGenerationStatus.CANCELLED -> context.getString(R.string.media_creation_error_cancelled_remotely)
        MediaGenerationStatus.EXPIRED -> context.getString(R.string.media_creation_error_expired)
        else -> context.getString(R.string.media_creation_status_failed)
    }
}

// 4xx 是接口明确拒绝（密钥错误、任务不存在等），重试没有意义；限流和超时除外
private fun Throwable.isRetryable(): Boolean =
    this !is MediaGenerationApiException || statusCode !in 400..499 || statusCode == 408 || statusCode == 429

private fun Throwable.toDisplayMessage(): String = when (this) {
    is MediaGenerationApiException -> listOfNotNull("HTTP $statusCode", code, message).joinToString(" · ")
    else -> message?.takeIf(String::isNotBlank) ?: javaClass.simpleName
}

private fun MediaGenerationOutput.fileExtension(): String = when (mimeType.lowercase()) {
    "image/png" -> "png"
    "image/jpeg" -> "jpg"
    "image/webp" -> "webp"
    "image/gif" -> "gif"
    "image/svg+xml" -> "svg"
    "video/mp4" -> "mp4"
    "video/webm" -> "webm"
    "video/quicktime" -> "mov"
    else -> url?.urlExtension() ?: if (mimeType.startsWith("video/")) "mp4" else "png"
}

// 结果地址通常带签名参数，扩展名在 path 末尾
private fun String.urlExtension(): String? =
    substringBefore('?').substringAfterLast('/').substringAfterLast('.', "")
        .lowercase()
        .takeIf { it.length in 2..4 && it.all(Char::isLetterOrDigit) }
