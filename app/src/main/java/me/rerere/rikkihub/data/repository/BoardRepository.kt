package me.rerere.rikkihub.data.repository

import android.database.sqlite.SQLiteConstraintException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkihub.data.board.BoardEdit
import me.rerere.rikkihub.data.board.BoardKind
import me.rerere.rikkihub.data.board.BoardLayout
import me.rerere.rikkihub.data.board.BoardOp
import me.rerere.rikkihub.data.board.BoardOpException
import me.rerere.rikkihub.data.board.BoardPackCodec
import me.rerere.rikkihub.data.board.BoardPanel
import me.rerere.rikkihub.data.board.BoardRevisionRef
import me.rerere.rikkihub.data.board.BoardRevisionSource
import me.rerere.rikkihub.data.board.BoardSettings
import me.rerere.rikkihub.data.board.BoardSnapshot
import me.rerere.rikkihub.data.board.WorkerCommit
import me.rerere.rikkihub.data.board.apply
import me.rerere.rikkihub.data.board.resolveBoardRevision
import me.rerere.rikkihub.data.db.dao.BoardDAO
import me.rerere.rikkihub.data.db.entity.BoardAssistantBindingEntity
import me.rerere.rikkihub.data.db.entity.BoardBlobEntity
import me.rerere.rikkihub.data.db.entity.BoardConversationBindingEntity
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.db.entity.BoardRevisionEntity
import me.rerere.rikkihub.data.db.entity.BoardSessionEntity
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File
import java.io.IOException
import kotlin.uuid.Uuid

/** A board as one conversation sees it. */
data class BoardView(
    val board: BoardEntity,
    val settings: BoardSettings,
    val layout: BoardLayout,
    /** null while the board has never been written. */
    val revision: BoardRevisionEntity?,
    val snapshot: BoardSnapshot,
    /** Panel bodies of [snapshot] by hash. */
    val blobs: Map<String, String>,
    /** The head moved elsewhere (another conversation or a manual edit) since the user last looked. */
    val updatedElsewhere: Boolean,
    /** The path used to resolve this revision. The live conversation can already be on another branch. */
    val resolvedPath: List<String> = emptyList(),
)

sealed interface CommitOnHeadResult {
    data class Committed(val revision: BoardRevisionEntity) : CommitOnHeadResult
    data object NoOp : CommitOnHeadResult
    data object BoardNotFound : CommitOnHeadResult
    data class HeadChanged(val actualHeadRevisionId: String?) : CommitOnHeadResult
}

sealed interface BundlePublishResult {
    data class Created(val board: BoardEntity, val revision: BoardRevisionEntity?) : BundlePublishResult
    data class AlreadyBound(val existingBoardId: String) : BundlePublishResult
    data class Invalid(val reason: String) : BundlePublishResult
}

/** Effective board + `mainAware` snapshot for one conversation, used to keep API tools, transformer and cache warmer in lockstep. */
data class BoardAwarenessSnapshot(
    val boardId: String?,
    val mainAware: Boolean,
)

/** Board images live in [assetRoot]`/<boardId>/<name>`, referenced from panels as `asset:<name>`. */
class BoardRepository(private val dao: BoardDAO, private val assetRoot: File) {
    private val writeLock = Mutex()
    private var lastRevisionTimestampMs: Long = 0L

    // In-memory awareness mirror for synchronous cache-warm revalidation without DB I/O.
    private val awarenessLock = Any()
    private val convBindingCache = HashMap<String, String?>()
    private val asstBindingCache = HashMap<String, String?>()
    private val boardMainAwareCache = HashMap<String, Boolean>()
    private val _awarenessUpdates = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    val awarenessUpdates: SharedFlow<Unit> = _awarenessUpdates.asSharedFlow()

    /** Reads DB for the current effective board & `mainAware`, primes the in-memory mirror, and returns the exact snapshot. */
    suspend fun snapshotAwareness(conversationId: String, assistantId: String): BoardAwarenessSnapshot {
        val convBoard = dao.getConversationBinding(conversationId)?.boardId
        val asstBoard = dao.getAssistantBinding(assistantId)?.boardId
        val effectiveId = convBoard ?: asstBoard
        val mainAware = effectiveId?.let { dao.getBoard(it)?.decodeSettings()?.mainAware } ?: true
        synchronized(awarenessLock) {
            convBindingCache[conversationId] = convBoard
            asstBindingCache[assistantId] = asstBoard
            if (effectiveId != null) boardMainAwareCache[effectiveId] = mainAware
        }
        return BoardAwarenessSnapshot(boardId = effectiveId, mainAware = mainAware)
    }

    /** Synchronous lookup for `cacheWarmContextCheck`; returns null only if never primed or evicted. */
    fun cachedAwareness(conversationId: String, assistantId: String): BoardAwarenessSnapshot? = synchronized(awarenessLock) {
        if (!convBindingCache.containsKey(conversationId) || !asstBindingCache.containsKey(assistantId)) return@synchronized null
        val effectiveId = convBindingCache[conversationId] ?: asstBindingCache[assistantId]
        val mainAware = if (effectiveId == null) true else boardMainAwareCache[effectiveId] ?: return@synchronized null
        BoardAwarenessSnapshot(boardId = effectiveId, mainAware = mainAware)
    }

    private fun nextRevisionTimestampLocked(previous: Long = 0L): Long {
        val next = maxOf(System.currentTimeMillis(), previous + 1L, lastRevisionTimestampMs + 1L)
        lastRevisionTimestampMs = next
        return next
    }

    /** Conversation binding first, then the assistant's. */
    fun observeEffectiveBoardId(conversationId: String, assistantId: String): Flow<String?> =
        combine(
            dao.observeConversationBinding(conversationId),
            dao.observeAssistantBinding(assistantId),
        ) { own, inherited -> own?.boardId ?: inherited?.boardId }.distinctUntilChanged()

    suspend fun effectiveBoardId(conversationId: String, assistantId: String): String? =
        dao.getConversationBinding(conversationId)?.boardId ?: dao.getAssistantBinding(assistantId)?.boardId

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeView(
        conversationId: String,
        assistantId: String,
        pathMessageIds: Flow<List<String>>,
    ): Flow<BoardView?> = observeEffectiveBoardId(conversationId, assistantId).flatMapLatest { boardId ->
        if (boardId == null) return@flatMapLatest flowOf(null)
        ensureSession(boardId, conversationId)
        combine(
            dao.observeBoard(boardId),
            dao.observeSession(boardId, conversationId),
            dao.observeRevisionRefs(boardId, conversationId),
            pathMessageIds.distinctUntilChanged(),
        ) { board, session, refs, path ->
            board ?: return@combine null
            val revisionId = resolveBoardRevision(
                revisions = refs.map { BoardRevisionRef(it.id, it.conversationId, it.anchorMessageId, it.createdAt) },
                conversationId = conversationId,
                pathMessageIds = path,
                baseRevisionId = if (session != null) session.baseRevisionId else board.headRevisionId,
            )
            val revision = revisionId?.let { dao.getRevision(it) }
            val snapshot = revision?.toSnapshot() ?: BoardSnapshot()
            val head = board.headRevisionId
            BoardView(
                board = board,
                settings = board.decodeSettings(),
                layout = board.decodeLayout(),
                revision = revision,
                snapshot = snapshot,
                blobs = loadBlobs(boardId, snapshot.panels),
                resolvedPath = path,
                updatedElsewhere = head != null && head != revisionId && head != session?.seenHeadRevisionId &&
                    refs.none { it.id == head },
            )
        }
    }

    /** The revision a conversation's [pathMessageIds] resolves to, for writers that build on it. */
    suspend fun resolve(boardId: String, conversationId: String, pathMessageIds: List<String>): BoardRevisionEntity? =
        resolveLocked(boardId, conversationId, pathMessageIds)

    private suspend fun resolveLocked(
        boardId: String,
        conversationId: String,
        pathMessageIds: List<String>,
    ): BoardRevisionEntity? {
        ensureSession(boardId, conversationId)
        val session = dao.getSession(boardId, conversationId)
        val refs = dao.getRevisionRefs(boardId, conversationId)
        val id = resolveBoardRevision(
            revisions = refs.map { BoardRevisionRef(it.id, it.conversationId, it.anchorMessageId, it.createdAt) },
            conversationId = conversationId,
            pathMessageIds = pathMessageIds,
            baseRevisionId = if (session != null) session.baseRevisionId else dao.getBoard(boardId)?.headRevisionId,
        )
        return id?.let { dao.getRevision(it) }
    }

    /**
     * The writers' notes (`note` ops) on the way from revision [sinceId] to [revision], oldest first. When [sinceId]
     * is not among the last few ancestors (another branch, or no earlier note), only [revision]'s own note counts.
     */
    suspend fun notesSince(sinceId: String?, revision: BoardRevisionEntity?): List<String> {
        if (revision == null || revision.id == sinceId) return emptyList()
        val chain = mutableListOf(revision)
        while (chain.size < NOTE_CHAIN) {
            val parentId = chain.last().parentRevisionId ?: break
            if (parentId == sinceId) return chain.asReversed().map { it.note }.filter { it.isNotBlank() }
            chain += dao.getRevision(parentId) ?: break
        }
        return listOf(revision.note).filter { it.isNotBlank() }
    }

    /**
     * A chat that is not saved yet (an assistant board seen from a new chat) has no row to
     * reference; it follows the head until its first write saves it and starts the session.
     */
    private suspend fun ensureSession(boardId: String, conversationId: String) {
        if (dao.getSession(boardId, conversationId) != null) return
        val head = dao.getBoard(boardId)?.headRevisionId
        try {
            dao.insertSessionIfAbsent(BoardSessionEntity(boardId, conversationId, head, head))
        } catch (_: SQLiteConstraintException) {
        }
    }

    /**
     * Applies [ops] on top of [base] (the revision the writer saw) and makes the result the
     * board's head. Throws [me.rerere.rikkihub.data.board.BoardOpException] and writes nothing
     * when any op fails.
     */
    suspend fun commit(
        boardId: String,
        base: BoardRevisionEntity?,
        conversationId: String?,
        anchorMessageId: String?,
        source: BoardRevisionSource,
        ops: List<BoardOp>,
    ): BoardRevisionEntity = writeLock.withLock {
        val snapshot = base?.toSnapshot() ?: BoardSnapshot()
        val known = loadBlobs(boardId, snapshot.panels)
        commitLocked(boardId, base, snapshot, known, conversationId, anchorMessageId, source, ops)
    }

    /**
     * Atomically resolves this conversation branch's latest revision under [writeLock], builds/validates [ops]
     * against that live branch state, and commits in one critical section (Ruling 10-5).
     */
    suspend fun commitOnBranch(
        boardId: String,
        conversationId: String,
        pathMessageIds: List<String>,
        anchorMessageId: String?,
        source: BoardRevisionSource,
        beforeCommit: suspend () -> Unit = {},
        buildOps: (latestBase: BoardRevisionEntity?, latestSnapshot: BoardSnapshot, latestBlobs: Map<String, String>) -> List<BoardOp>,
    ): BoardRevisionEntity = writeLock.withLock {
        val latestBase = resolveLocked(boardId, conversationId, pathMessageIds)
        val latestSnapshot = latestBase?.toSnapshot() ?: BoardSnapshot()
        val latestBlobs = loadBlobs(boardId, latestSnapshot.panels)
        val ops = buildOps(latestBase, latestSnapshot, latestBlobs)
        beforeCommit()
        commitLocked(boardId, latestBase, latestSnapshot, latestBlobs, conversationId, anchorMessageId, source, ops)
    }

    /**
     * [commitOnBranch] for a board worker. Inside the same write lock the board must still be the
     * conversation's board, unlocked, and the dispatch not [withdrawn]; otherwise nothing is written.
     */
    suspend fun commitWorkerOps(
        boardId: String,
        conversationId: String,
        assistantId: String,
        pathMessageIds: List<String>,
        anchorMessageId: String?,
        withdrawn: () -> Boolean,
        stillCurrent: suspend () -> Boolean = { true },
        acceptsBase: (String?) -> Boolean = { true },
        stagedAssets: Map<String, ByteArray> = emptyMap(),
        buildOps: (latestBase: BoardRevisionEntity?, latestSnapshot: BoardSnapshot, latestBlobs: Map<String, String>) -> List<BoardOp>,
    ): WorkerCommit = writeLock.withLock {
        suspend fun refusal(): WorkerCommit.Refusal? = when {
            effectiveBoardId(conversationId, assistantId) != boardId -> WorkerCommit.Refusal.BOARD_SWITCHED
            dao.getBoard(boardId)?.locked != false -> WorkerCommit.Refusal.LOCKED
            withdrawn() -> WorkerCommit.Refusal.WITHDRAWN
            !stillCurrent() -> WorkerCommit.Refusal.STALE
            else -> null
        }
        refusal()?.let { return@withLock WorkerCommit.Refused(it) }
        val latestBase = resolveLocked(boardId, conversationId, pathMessageIds)
        if (!acceptsBase(latestBase?.id)) return@withLock WorkerCommit.Refused(WorkerCommit.Refusal.STALE)
        val latestSnapshot = latestBase?.toSnapshot() ?: BoardSnapshot()
        val latestBlobs = loadBlobs(boardId, latestSnapshot.panels)
        val ops = buildOps(latestBase, latestSnapshot, latestBlobs)
        if (ops.none { it !is BoardOp.Note }) {
            refusal()?.let { return@withLock WorkerCommit.Refused(it) }
            return@withLock WorkerCommit.NoChange
        }
        val edit = latestSnapshot.apply(ops) { latestBlobs.getValue(it) }
        val created = mutableListOf<File>()
        var published = false
        try {
            if (stagedAssets.isNotEmpty()) {
                val used = buildString {
                    append(edit.snapshot.state)
                    append(edit.snapshot.theme)
                    edit.snapshot.panels.forEach { panel ->
                        append(edit.newBlobs[panel.contentHash] ?: latestBlobs[panel.contentHash])
                        panel.dockHash?.let { append(edit.newBlobs[it] ?: latestBlobs[it]) }
                    }
                }
                withContext(Dispatchers.IO) {
                    for ((name, bytes) in stagedAssets) {
                        if ("asset:$name" in used) putAssetLocked(boardId, name, bytes)?.let(created::add)
                    }
                }
            }
            refusal()?.let { return@withLock WorkerCommit.Refused(it) }
            currentCoroutineContext().ensureActive()
            if (withdrawn()) return@withLock WorkerCommit.Refused(WorkerCommit.Refusal.WITHDRAWN)
            val revision = withContext(NonCancellable) {
                publishLocked(boardId, latestBase, conversationId, anchorMessageId, BoardRevisionSource.AGENT, edit)
            }
            published = true
            WorkerCommit.Committed(revision, latestBase?.id)
        } finally {
            if (!published && created.isNotEmpty()) withContext(NonCancellable + Dispatchers.IO) {
                // A previous revision may already refer to a once-missing asset. Keep anything still in use.
                val revisions = dao.getAllRevisions(boardId)
                val blobs = dao.getAllBlobs(boardId)
                created.forEach { file ->
                    val ref = "asset:${file.name}"
                    if (revisions.none { ref in it.state || ref in it.theme } && blobs.none { ref in it.content }) {
                        file.delete()
                    }
                }
            }
        }
    }

    /**
     * Like [commitOnBranch], except returning null or an empty list from [buildOps] skips writing a revision
     * cleanly (used for no-op, conflict, or rejected interactive saves without throwing control-flow exceptions).
     */
    suspend fun tryCommitOnBranch(
        boardId: String,
        conversationId: String,
        pathMessageIds: List<String>,
        anchorMessageId: String?,
        source: BoardRevisionSource,
        beforeCommit: suspend () -> Unit = {},
        buildOps: (latestBase: BoardRevisionEntity?, latestSnapshot: BoardSnapshot, latestBlobs: Map<String, String>) -> List<BoardOp>?,
    ): BoardRevisionEntity? = writeLock.withLock {
        val latestBase = resolveLocked(boardId, conversationId, pathMessageIds)
        val latestSnapshot = latestBase?.toSnapshot() ?: BoardSnapshot()
        val latestBlobs = loadBlobs(boardId, latestSnapshot.panels)
        val ops = buildOps(latestBase, latestSnapshot, latestBlobs)?.takeIf { it.isNotEmpty() } ?: return@withLock null
        beforeCommit()
        commitLocked(boardId, latestBase, latestSnapshot, latestBlobs, conversationId, anchorMessageId, source, ops)
    }

    /**
     * Atomically reads the board's current head revision under [writeLock], rejects when
     * [expectedHeadRevisionId] is specified and no longer matches, builds ops against the live
     * head snapshot + blobs, and commits them as the new head (never starting from an empty board).
     */
    suspend fun commitOnHead(
        boardId: String,
        source: BoardRevisionSource,
        expectedHeadRevisionId: String? = null,
        buildOps: (headRevisionId: String?, snapshot: BoardSnapshot, blobs: Map<String, String>) -> List<BoardOp>?,
    ): CommitOnHeadResult = writeLock.withLock {
        val board = dao.getBoard(boardId) ?: return@withLock CommitOnHeadResult.BoardNotFound
        val currentHeadId = board.headRevisionId
        if (expectedHeadRevisionId != null && expectedHeadRevisionId != currentHeadId) {
            return@withLock CommitOnHeadResult.HeadChanged(currentHeadId)
        }
        val headRevision = currentHeadId?.let { dao.getRevision(it) }
        val snapshot = headRevision?.toSnapshot() ?: BoardSnapshot()
        val blobs = loadBlobs(boardId, snapshot.panels)
        val ops = buildOps(currentHeadId, snapshot, blobs)?.takeIf { it.isNotEmpty() }
            ?: return@withLock CommitOnHeadResult.NoOp
        val committed = commitLocked(
            boardId = boardId,
            base = headRevision,
            snapshot = snapshot,
            known = blobs,
            conversationId = null,
            anchorMessageId = null,
            source = source,
            ops = ops,
        )
        CommitOnHeadResult.Committed(committed)
    }

    /**
     * Validates assets and ops up front, checks under [writeLock] that neither [conversationId]
     * nor [assistantId] already has an effective board, stages assets using unique temp files,
     * and publishes the board + initial revision + conversation binding in one Room transaction.
     * Any failure cleans up only the newly created board's staging directory.
     */
    suspend fun createConversationBoardFromBundle(
        conversationId: String,
        assistantId: String?,
        name: String,
        settings: BoardSettings,
        ops: List<BoardOp>,
        assets: Map<String, ByteArray>,
    ): BundlePublishResult {
        var totalAssetBytes = 0L
        for ((assetName, bytes) in assets) {
            if (!ASSET_NAME.matches(assetName)) {
                return BundlePublishResult.Invalid("invalid asset name: $assetName")
            }
            if (bytes.size > BoardPackCodec.MAX_SINGLE_ASSET_BYTES) {
                return BundlePublishResult.Invalid("asset \"$assetName\" exceeds ${BoardPackCodec.MAX_SINGLE_ASSET_BYTES / 1024} KB")
            }
            totalAssetBytes += bytes.size
            if (totalAssetBytes > BoardPackCodec.MAX_TOTAL_ASSETS_BYTES) {
                return BundlePublishResult.Invalid("total assets exceed ${BoardPackCodec.MAX_TOTAL_ASSETS_BYTES / 1024} KB")
            }
        }
        val simulatedEdit: BoardEdit? = if (ops.isNotEmpty()) {
            try {
                BoardSnapshot().apply(ops) { hash -> error("missing blob $hash") }
            } catch (e: BoardOpException) {
                return BundlePublishResult.Invalid(e.message ?: "invalid board ops")
            } catch (e: Exception) {
                return BundlePublishResult.Invalid(e.message ?: "failed to apply board ops")
            }
        } else null

        return writeLock.withLock {
            val existingOwn = dao.getConversationBinding(conversationId)?.boardId
            if (existingOwn != null) {
                return@withLock BundlePublishResult.AlreadyBound(existingOwn)
            }
            val existingInherited = assistantId?.takeIf { it.isNotBlank() }?.let { dao.getAssistantBinding(it)?.boardId }
            if (existingInherited != null) {
                return@withLock BundlePublishResult.AlreadyBound(existingInherited)
            }

            val now = nextRevisionTimestampLocked()
            val newBoardId = Uuid.random().toString()
            val targetDir = assetDir(newBoardId)
            val board = BoardEntity(
                id = newBoardId,
                name = name.trim().ifEmpty { "Board" },
                kind = BoardKind.CONVERSATION.name,
                ownerConversationId = conversationId,
                headRevisionId = null,
                settings = JsonInstant.encodeToString(BoardSettings.serializer(), settings),
                createdAt = now,
                updatedAt = now,
            )
            val revision = simulatedEdit?.let { edit ->
                BoardRevisionEntity(
                    id = Uuid.random().toString(),
                    boardId = newBoardId,
                    parentRevisionId = null,
                    conversationId = conversationId,
                    anchorMessageId = null,
                    createdAt = now,
                    source = BoardRevisionSource.USER.name,
                    panels = JsonInstant.encodeToString(PANELS, edit.snapshot.panels),
                    theme = JsonInstant.encodeToString(JsonObject.serializer(), edit.snapshot.theme),
                    state = JsonInstant.encodeToString(JsonObject.serializer(), edit.snapshot.state),
                    note = edit.notes.joinToString("\n"),
                )
            }
            val blobs = simulatedEdit?.newBlobs?.map { (hash, content) ->
                BoardBlobEntity(newBoardId, hash, content)
            }.orEmpty()
            val binding = BoardConversationBindingEntity(conversationId, newBoardId)
            val session = BoardSessionEntity(newBoardId, conversationId, revision?.id, revision?.id)

            try {
                if (assets.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        targetDir.mkdirs()
                        for ((assetName, bytes) in assets) {
                            val finalFile = File(targetDir, assetName)
                            val part = File(targetDir, ".$assetName.${Uuid.random()}.part")
                            try {
                                part.writeBytes(bytes)
                                if (!part.renameTo(finalFile) && !finalFile.exists()) {
                                    throw IOException("cannot stage board asset $assetName")
                                }
                            } finally {
                                if (part.exists()) part.delete()
                            }
                        }
                    }
                }
                dao.publishConversationBoard(
                    board = board,
                    revision = revision,
                    blobs = blobs,
                    binding = binding,
                    session = session,
                    now = now,
                )
                val publishedBoard = if (revision != null) board.copy(headRevisionId = revision.id) else board
                BundlePublishResult.Created(publishedBoard, revision)
            } catch (e: Throwable) {
                withContext(NonCancellable + Dispatchers.IO) {
                    if (targetDir.exists()) targetDir.deleteRecursively()
                }
                throw e
            }
        }
    }

    private suspend fun commitLocked(
        boardId: String,
        base: BoardRevisionEntity?,
        snapshot: BoardSnapshot,
        known: Map<String, String>,
        conversationId: String?,
        anchorMessageId: String?,
        source: BoardRevisionSource,
        ops: List<BoardOp>,
    ): BoardRevisionEntity {
        val edit: BoardEdit = snapshot.apply(ops) { hash ->
            known[hash] ?: error("missing blob $hash")
        }
        return publishLocked(boardId, base, conversationId, anchorMessageId, source, edit)
    }

    private suspend fun publishLocked(
        boardId: String,
        base: BoardRevisionEntity?,
        conversationId: String?,
        anchorMessageId: String?,
        source: BoardRevisionSource,
        edit: BoardEdit,
    ): BoardRevisionEntity {
        val now = nextRevisionTimestampLocked(base?.createdAt ?: 0L)
        val revision = BoardRevisionEntity(
            id = Uuid.random().toString(),
            boardId = boardId,
            parentRevisionId = base?.id,
            conversationId = conversationId,
            anchorMessageId = anchorMessageId,
            createdAt = now,
            source = source.name,
            panels = JsonInstant.encodeToString(PANELS, edit.snapshot.panels),
            theme = JsonInstant.encodeToString(JsonObject.serializer(), edit.snapshot.theme),
            state = JsonInstant.encodeToString(JsonObject.serializer(), edit.snapshot.state),
            note = edit.notes.joinToString("\n"),
        )
        dao.commitRevision(revision, edit.newBlobs.map { (hash, content) -> BoardBlobEntity(boardId, hash, content) }, now)
        if (conversationId != null) afterConversationWrite(boardId, conversationId, revision)
        return revision
    }

    /**
     * The conversation saw its own write, so it is not offered back as "updated elsewhere". A write
     * with no message to anchor to (an empty conversation) becomes the conversation's base instead.
     */
    private suspend fun afterConversationWrite(boardId: String, conversationId: String, revision: BoardRevisionEntity) {
        ensureSession(boardId, conversationId)
        if (revision.anchorMessageId == null) dao.setBase(boardId, conversationId, revision.id)
        dao.setSeenHead(boardId, conversationId, revision.id)
    }

    /** Copies the selected revision (an older one, or the head from elsewhere) to the end of a conversation. */
    suspend fun restore(
        revisionId: String,
        conversationId: String?,
        anchorMessageId: String?,
    ): BoardRevisionEntity = writeLock.withLock {
        val revision = dao.getRevision(revisionId) ?: throw BoardOpException("board revision no longer exists")
        val boardUpdatedAt = dao.getBoard(revision.boardId)?.updatedAt ?: 0L
        val now = nextRevisionTimestampLocked(maxOf(revision.createdAt, boardUpdatedAt))
        val copy = revision.copy(
            id = Uuid.random().toString(),
            parentRevisionId = revision.id,
            conversationId = conversationId,
            anchorMessageId = anchorMessageId,
            createdAt = now,
            source = BoardRevisionSource.USER.name,
            note = "",
        )
        dao.commitRevision(copy, emptyList(), now)
        if (conversationId != null) afterConversationWrite(copy.boardId, conversationId, copy)
        copy
    }

    suspend fun syncFromHead(boardId: String, conversationId: String, anchorMessageId: String?) {
        val head = dao.getBoard(boardId)?.headRevisionId ?: return
        restore(head, conversationId, anchorMessageId)
    }

    suspend fun dismissElsewhere(boardId: String, conversationId: String) {
        dao.setSeenHead(boardId, conversationId, dao.getBoard(boardId)?.headRevisionId)
    }

    /**
     * Gives a fork the board as it stood at the fork point ([pathMessageIds], message ids survive
     * forking). A conversation board is copied into the fork's own board, holding just that
     * revision; a shared board (persistent, or the assistant's) gets a session starting from it.
     */
    suspend fun copyForFork(
        sourceConversationId: String,
        forkConversationId: String,
        assistantId: String,
        pathMessageIds: List<String>,
    ) {
        val boardId = effectiveBoardId(sourceConversationId, assistantId) ?: return
        val board = dao.getBoard(boardId) ?: return
        val atFork = resolve(boardId, sourceConversationId, pathMessageIds)
        val boundToSource = dao.getConversationBinding(sourceConversationId)?.boardId == boardId
        if (board.boardKind == BoardKind.PERSISTENT) {
            if (boundToSource) dao.upsertConversationBinding(BoardConversationBindingEntity(forkConversationId, boardId))
            dao.insertSessionIfAbsent(BoardSessionEntity(boardId, forkConversationId, atFork?.id, board.headRevisionId))
            return
        }
        val now = System.currentTimeMillis()
        val copy = board.copy(
            id = Uuid.random().toString(),
            ownerConversationId = forkConversationId,
            headRevisionId = null,
            createdAt = now,
            updatedAt = now,
        )
        dao.insertBoard(copy)
        dao.upsertConversationBinding(BoardConversationBindingEntity(forkConversationId, copy.id))
        withContext(Dispatchers.IO) {
            val assets = listAssets(boardId)
            if (assets.isNotEmpty()) {
                val target = assetDir(copy.id).apply { mkdirs() }
                assets.forEach { it.copyTo(File(target, it.name)) }
            }
        }
        if (atFork == null) return
        val revision = atFork.copy(
            id = Uuid.random().toString(),
            boardId = copy.id,
            parentRevisionId = null,
            conversationId = forkConversationId,
            anchorMessageId = null,
            createdAt = now,
        )
        val blobs = loadBlobs(boardId, atFork.toSnapshot().panels).map { (hash, content) -> BoardBlobEntity(copy.id, hash, content) }
        dao.commitRevision(revision, blobs, now)
        dao.insertSessionIfAbsent(BoardSessionEntity(copy.id, forkConversationId, revision.id, revision.id))
    }

    fun observePersistentBoards() = dao.observePersistentBoards()

    /** How many assistants and conversations are bound to [boardId]. */
    fun observeUsage(boardId: String): Flow<Pair<Int, Int>> = combine(
        dao.observeAssistantBindingsOf(boardId),
        dao.observeConversationBindingCount(boardId),
    ) { assistants, conversations -> assistants.size to conversations }
    fun observeHistory(boardId: String, limit: Int = 200) = dao.observeHistory(boardId, limit)
    fun observeBoard(boardId: String) = dao.observeBoard(boardId)
    fun observeAssistantBinding(assistantId: String) = dao.observeAssistantBinding(assistantId)
    fun observeConversationBinding(conversationId: String) = dao.observeConversationBinding(conversationId)
    suspend fun getBoard(boardId: String) = dao.getBoard(boardId)
    suspend fun getRevision(revisionId: String) = dao.getRevision(revisionId)

    suspend fun createBoard(
        name: String,
        kind: BoardKind,
        ownerConversationId: String? = null,
        settings: BoardSettings = BoardSettings(),
    ): BoardEntity = writeLock.withLock {
        val now = System.currentTimeMillis()
        val board = BoardEntity(
            id = Uuid.random().toString(),
            name = name,
            kind = kind.name,
            ownerConversationId = ownerConversationId.takeIf { kind == BoardKind.CONVERSATION },
            settings = JsonInstant.encodeToString(BoardSettings.serializer(), settings),
            createdAt = now,
            updatedAt = now,
        )
        dao.insertBoard(board)
        synchronized(awarenessLock) {
            boardMainAwareCache[board.id] = settings.mainAware
        }
        if (kind == BoardKind.CONVERSATION && ownerConversationId != null) {
            dao.upsertConversationBinding(BoardConversationBindingEntity(ownerConversationId, board.id))
            synchronized(awarenessLock) { convBindingCache[ownerConversationId] = board.id }
            _awarenessUpdates.tryEmit(Unit)
        }
        board
    }

    suspend fun bindConversation(conversationId: String, boardId: String): Unit = writeLock.withLock {
        dao.upsertConversationBinding(BoardConversationBindingEntity(conversationId, boardId))
        val mainAware = dao.getBoard(boardId)?.decodeSettings()?.mainAware
        synchronized(awarenessLock) {
            convBindingCache[conversationId] = boardId
            if (mainAware != null) boardMainAwareCache[boardId] = mainAware else boardMainAwareCache.remove(boardId)
        }
        _awarenessUpdates.tryEmit(Unit)
    }

    suspend fun keepAndUnbind(conversationId: String, boardId: String, name: String?, instructions: String?): Unit = writeLock.withLock {
        if (dao.getConversationBinding(conversationId)?.boardId != boardId) return@withLock
        val board = dao.getBoard(boardId) ?: return@withLock
        val saved = board.copy(
            kind = BoardKind.PERSISTENT.name,
            ownerConversationId = null,
            name = name ?: board.name,
            settings = if (instructions == null) board.settings else JsonInstant.encodeToString(
                BoardSettings.serializer(), board.decodeSettings().copy(instructions = instructions),
            ),
        )
        if (saved == board) dao.deleteConversationBinding(conversationId)
        else dao.saveAndUnbind(saved.copy(updatedAt = System.currentTimeMillis()), conversationId)
        synchronized(awarenessLock) { convBindingCache[conversationId] = null }
        _awarenessUpdates.tryEmit(Unit)
    }

    /** A conversation board unbound from its own conversation would be unreachable, so it is deleted. */
    suspend fun unbindConversation(conversationId: String, expectedBoardId: String? = null): Unit = writeLock.withLock {
        val boardId = dao.getConversationBinding(conversationId)?.boardId ?: return@withLock
        if (expectedBoardId != null && boardId != expectedBoardId) return@withLock
        if (dao.getBoard(boardId)?.kind == BoardKind.CONVERSATION.name) {
            deleteLocked(boardId)
        } else {
            dao.deleteConversationBinding(conversationId)
            synchronized(awarenessLock) { convBindingCache[conversationId] = null }
            _awarenessUpdates.tryEmit(Unit)
        }
    }

    suspend fun bindAssistant(assistantId: String, boardId: String): Unit = writeLock.withLock {
        dao.upsertAssistantBinding(BoardAssistantBindingEntity(assistantId, boardId))
        val mainAware = dao.getBoard(boardId)?.decodeSettings()?.mainAware
        synchronized(awarenessLock) {
            asstBindingCache[assistantId] = boardId
            if (mainAware != null) boardMainAwareCache[boardId] = mainAware else boardMainAwareCache.remove(boardId)
        }
        _awarenessUpdates.tryEmit(Unit)
    }

    suspend fun unbindAssistant(assistantId: String): Unit = writeLock.withLock {
        dao.deleteAssistantBinding(assistantId)
        synchronized(awarenessLock) { asstBindingCache[assistantId] = null }
        _awarenessUpdates.tryEmit(Unit)
    }

    /** One way only: a persistent board may be in use elsewhere, so it never becomes a conversation board. */
    suspend fun makePersistent(boardId: String) = update(boardId) {
        it.copy(kind = BoardKind.PERSISTENT.name, ownerConversationId = null)
    }

    suspend fun rename(boardId: String, name: String) = update(boardId) { it.copy(name = name) }
    suspend fun setLocked(boardId: String, locked: Boolean) = update(boardId) { it.copy(locked = locked) }
    suspend fun updateSettings(boardId: String, change: (BoardSettings) -> BoardSettings) {
        var mainAwareChanged = false
        var nextMainAware: Boolean? = null
        update(boardId) { entity ->
            val oldSettings = entity.decodeSettings()
            val newSettings = change(oldSettings)
            mainAwareChanged = oldSettings.mainAware != newSettings.mainAware
            nextMainAware = newSettings.mainAware
            entity.copy(settings = JsonInstant.encodeToString(BoardSettings.serializer(), newSettings))
        }
        nextMainAware?.let { aware ->
            synchronized(awarenessLock) { boardMainAwareCache[boardId] = aware }
            if (mainAwareChanged) _awarenessUpdates.tryEmit(Unit)
        }
    }

    suspend fun setLayout(boardId: String, layout: BoardLayout) =
        update(boardId) { it.copy(layout = JsonInstant.encodeToString(BoardLayout.serializer(), layout)) }

    suspend fun delete(boardId: String) = writeLock.withLock { deleteLocked(boardId) }

    private suspend fun deleteLocked(boardId: String) {
        dao.deleteBoard(boardId)
        synchronized(awarenessLock) {
            boardMainAwareCache.remove(boardId)
            convBindingCache.entries.forEach { entry -> if (entry.value == boardId) entry.setValue(null) }
            asstBindingCache.entries.forEach { entry -> if (entry.value == boardId) entry.setValue(null) }
        }
        _awarenessUpdates.tryEmit(Unit)
        withContext(Dispatchers.IO) { assetDir(boardId).deleteRecursively() }
    }

    fun assetDir(boardId: String) = File(assetRoot, boardId)

    /** null for names that could leave the board's folder or do not exist. */
    fun assetFile(boardId: String, name: String): File? =
        File(assetDir(boardId), name).takeIf { ASSET_NAME.matches(name) && it.isFile }

    fun listAssets(boardId: String): List<File> =
        assetDir(boardId).listFiles().orEmpty().filter { it.isFile && !it.name.startsWith(".") }.sortedBy { it.name }

    suspend fun addAsset(boardId: String, extension: String, bytes: ByteArray): String = withContext(Dispatchers.IO) {
        val dir = assetDir(boardId).apply { mkdirs() }
        val name = generateSequence { "img-" + Uuid.random().toString().take(8) + "." + extension }
            .first { !File(dir, it).exists() }
        File(dir, name).writeBytes(bytes)
        name
    }

    /**
     * Writes [bytes] as [name] unless that file exists already; for names derived from the content. The bytes go to a
     * hidden part file first, so a write cut short never leaves a broken file under a name that is then skipped.
     */
    suspend fun putAsset(boardId: String, name: String, bytes: ByteArray): Unit = writeLock.withLock {
        withContext(Dispatchers.IO) { putAssetLocked(boardId, name, bytes) }
    }

    /** Returns only the file created by this call, so a failed commit cannot remove an older asset. */
    private fun putAssetLocked(boardId: String, name: String, bytes: ByteArray): File? {
        require(ASSET_NAME.matches(name)) { "invalid board asset name: $name" }
        val dir = assetDir(boardId).apply { mkdirs() }
        val file = File(dir, name)
        val legacyPart = File(dir, ".$name.part")
        if (file.exists()) {
            if (legacyPart.exists()) legacyPart.delete()
            return null
        }
        val part = File(dir, ".$name.${Uuid.random()}.part")
        try {
            part.writeBytes(bytes)
            if (!part.renameTo(file)) {
                if (file.exists()) return null
                throw IOException("cannot save board image $name")
            }
            if (legacyPart.exists()) legacyPart.delete()
            return file
        } finally {
            if (part.exists()) part.delete()
        }
    }

    suspend fun deleteAsset(boardId: String, name: String) = writeLock.withLock {
        withContext(Dispatchers.IO) { assetFile(boardId, name)?.delete() }
    }

    /** Folders whose board is gone (deleted along with its conversation by the database). */
    suspend fun sweepOrphanAssets() {
        val ids = dao.getBoardIds().toSet()
        withContext(Dispatchers.IO) {
            assetRoot.listFiles().orEmpty().filter { it.isDirectory && it.name !in ids }.forEach { it.deleteRecursively() }
        }
    }

    private suspend fun update(boardId: String, change: (BoardEntity) -> BoardEntity) = writeLock.withLock {
        val board = dao.getBoard(boardId) ?: return@withLock
        dao.upsertBoard(change(board).copy(updatedAt = System.currentTimeMillis()))
    }

    suspend fun loadBlobs(boardId: String, panels: List<BoardPanel>): Map<String, String> {
        val hashes = panels.flatMap { listOfNotNull(it.contentHash, it.dockHash) }.distinct()
        if (hashes.isEmpty()) return emptyMap()
        return dao.getBlobs(boardId, hashes).associate { it.hash to it.content }
    }

    companion object {
        private val PANELS = ListSerializer(BoardPanel.serializer())
        private val ASSET_NAME = Regex("[\\w-][\\w.-]{0,79}") // the runtime's asset:name pattern; no separators or dot names
        private const val NOTE_CHAIN = 20

        fun isValidAssetName(name: String): Boolean = ASSET_NAME.matches(name)
    }
}

fun BoardRevisionEntity.toSnapshot() = BoardSnapshot(
    panels = JsonInstant.decodeFromString(ListSerializer(BoardPanel.serializer()), panels),
    theme = JsonInstant.decodeFromString(JsonObject.serializer(), theme),
    state = JsonInstant.decodeFromString(JsonObject.serializer(), state),
)

fun BoardEntity.decodeSettings(): BoardSettings =
    runCatching { JsonInstant.decodeFromString(BoardSettings.serializer(), settings) }.getOrDefault(BoardSettings())

fun BoardEntity.decodeLayout(): BoardLayout =
    runCatching { JsonInstant.decodeFromString(BoardLayout.serializer(), layout) }.getOrDefault(BoardLayout())

val BoardEntity.boardKind: BoardKind get() = BoardKind.valueOf(kind)
