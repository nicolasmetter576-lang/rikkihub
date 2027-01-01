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
import me.rerere.rikkihub.data.board.SafeApplyPlan
import me.rerere.rikkihub.data.board.WorkerCommit
import me.rerere.rikkihub.data.board.apply
import me.rerere.rikkihub.data.board.boardContentHash
import me.rerere.rikkihub.data.board.resolveBoardRevision
import me.rerere.rikkihub.data.db.dao.BoardBindingRow
import me.rerere.rikkihub.data.db.dao.BoardDAO
import me.rerere.rikkihub.data.db.dao.BoardRevisionRefRow
import me.rerere.rikkihub.data.db.entity.BoardAssistantBindingEntity
import me.rerere.rikkihub.data.db.entity.BoardBlobEntity
import me.rerere.rikkihub.data.db.entity.BoardConversationBindingEntity
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.db.entity.BoardRevisionEntity
import me.rerere.rikkihub.data.db.entity.BoardSessionEntity
import me.rerere.rikkihub.data.files.runAtomicFileReplace
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.service.attachmentDigest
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
    val inherited: Boolean = false,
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

/** Lightweight authoritative DB stamp for tool snapshot reuse validation (2-3 indexed PK lookups). */
data class BoardToolStamp(
    val effectiveBoardId: String?,
    val inherited: Boolean,
    val boardKind: String?,
    val headRevisionId: String?,
    val locked: Boolean,
    val settingsJson: String?,
    val updatedAt: Long,
)

/** Board images live in [assetRoot]`/<boardId>/<name>`, referenced from panels as `asset:<name>`. */
class BoardRepository(private val dao: BoardDAO, private val assetRoot: File) {
    private val writeLock = Mutex()
    private val preparingBoards = mutableSetOf<String>()
    private var lastRevisionTimestampMs: Long = 0L

    // In-memory awareness mirror for synchronous cache-warm revalidation without DB I/O.
    private val awarenessLock = Any()
    private val convBindingCache = HashMap<String, String?>()
    private val asstBindingCache = HashMap<String, String?>()
    private val boardMainAwareCache = HashMap<String, Boolean>()
    private val _awarenessUpdates = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    val awarenessUpdates: SharedFlow<Unit> = _awarenessUpdates.asSharedFlow()

    /** Reads DB for the current effective board & `mainAware`, primes the in-memory mirror, and returns the exact snapshot. */
    suspend fun snapshotAwareness(conversationId: String, assistantId: String): BoardAwarenessSnapshot = writeLock.withLock {
        val convBoard = dao.getConversationBinding(conversationId)?.boardId
        val asstBoard = dao.getAssistantBinding(assistantId)?.boardId
        val effectiveId = convBoard ?: asstBoard
        val mainAware = effectiveId?.let { dao.getBoard(it)?.decodeSettings()?.mainAware } ?: true
        synchronized(awarenessLock) {
            convBindingCache[conversationId] = convBoard
            asstBindingCache[assistantId] = asstBoard
            if (effectiveId != null) boardMainAwareCache[effectiveId] = mainAware
        }
        BoardAwarenessSnapshot(boardId = effectiveId, mainAware = mainAware)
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
    private fun observeSource(conversationId: String, assistantId: String) =
        combine(
            dao.observeConversationBinding(conversationId),
            dao.observeAssistantBinding(assistantId),
        ) { own, inherited -> (own?.boardId ?: inherited?.boardId) to (own == null) }.distinctUntilChanged()

    fun observeEffectiveBoardId(conversationId: String, assistantId: String): Flow<String?> =
        observeSource(conversationId, assistantId).map { it.first }.distinctUntilChanged()

    suspend fun effectiveBoardId(conversationId: String, assistantId: String): String? =
        dao.getConversationBinding(conversationId)?.boardId ?: dao.getAssistantBinding(assistantId)?.boardId

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeView(
        conversationId: String,
        assistantId: String,
        pathMessageIds: Flow<List<String>>,
    ): Flow<BoardView?> = observeSource(conversationId, assistantId).flatMapLatest { (boardId, inherited) ->
        if (boardId == null) return@flatMapLatest flowOf(null)
        ensureSession(boardId, conversationId)
        var hasCachedRevision = false
        var cachedRevisionId: String? = null
        var cachedRevision: BoardRevisionEntity? = null
        var cachedSnapshot = BoardSnapshot()
        var cachedBlobs: Map<String, String> = emptyMap()
        var cachedSettingsJson: String? = null
        var cachedSettings: BoardSettings? = null
        var cachedLayoutJson: String? = null
        var cachedLayout: BoardLayout? = null
        var cachedRefRows: List<BoardRevisionRefRow>? = null
        var cachedRefs: List<BoardRevisionRef> = emptyList()
        combine(
            dao.observeBoard(boardId),
            dao.observeSession(boardId, conversationId),
            dao.observeRevisionRefs(boardId, conversationId),
            pathMessageIds.distinctUntilChanged(),
        ) { board, session, refs, path ->
            board ?: return@combine null
            if (refs !== cachedRefRows) {
                cachedRefRows = refs
                cachedRefs = refs.map { BoardRevisionRef(it.id, it.conversationId, it.anchorMessageId, it.createdAt) }
            }
            val revisionId = resolveBoardRevision(
                revisions = cachedRefs,
                conversationId = conversationId,
                pathMessageIds = path,
                baseRevisionId = if (session != null) session.baseRevisionId else board.headRevisionId,
            )
            if (!hasCachedRevision || revisionId != cachedRevisionId) {
                val loadedRevision = revisionId?.let { dao.getRevision(it) }
                val loadedSnapshot = loadedRevision?.toSnapshot() ?: BoardSnapshot()
                val loadedBlobs = loadBlobs(boardId, loadedSnapshot.panels)
                cachedRevisionId = revisionId
                cachedRevision = loadedRevision
                cachedSnapshot = loadedSnapshot
                cachedBlobs = loadedBlobs
                hasCachedRevision = revisionId == null || loadedRevision != null
            }
            val settings = if (cachedSettings != null && cachedSettingsJson == board.settings) {
                cachedSettings!!
            } else {
                board.decodeSettings().also {
                    cachedSettingsJson = board.settings
                    cachedSettings = it
                }
            }
            val layout = if (cachedLayout != null && cachedLayoutJson == board.layout) {
                cachedLayout!!
            } else {
                board.decodeLayout().also {
                    cachedLayoutJson = board.layout
                    cachedLayout = it
                }
            }
            val head = board.headRevisionId
            BoardView(
                board = board,
                settings = settings,
                layout = layout,
                revision = cachedRevision,
                snapshot = cachedSnapshot,
                blobs = cachedBlobs,
                resolvedPath = path,
                inherited = inherited,
                updatedElsewhere = head != null && head != revisionId && head != session?.seenHeadRevisionId &&
                    refs.none { it.id == head },
            )
        }.distinctUntilChanged()
    }

    /**
     * Read-only point-in-time snapshot of one conversation's effective board.
     * Never writes to `board_session` or opens Room Flow subscriptions.
     */
    suspend fun getView(
        conversationId: String,
        assistantId: String,
        pathMessageIds: List<String>,
    ): BoardView? {
        val own = dao.getConversationBinding(conversationId)?.boardId
        val boardId = own ?: dao.getAssistantBinding(assistantId)?.boardId ?: return null
        val inherited = own == null
        val board = dao.getBoard(boardId) ?: return null
        val session = dao.getSession(boardId, conversationId)
        val refs = dao.getRevisionRefs(boardId, conversationId)
        val revisionId = resolveBoardRevision(
            revisions = refs.map { BoardRevisionRef(it.id, it.conversationId, it.anchorMessageId, it.createdAt) },
            conversationId = conversationId,
            pathMessageIds = pathMessageIds,
            baseRevisionId = if (session != null) session.baseRevisionId else board.headRevisionId,
        )
        val revision = revisionId?.let { dao.getRevision(it) }
        val snapshot = revision?.toSnapshot() ?: BoardSnapshot()
        val head = board.headRevisionId
        return BoardView(
            board = board,
            settings = board.decodeSettings(),
            layout = board.decodeLayout(),
            revision = revision,
            snapshot = snapshot,
            blobs = loadBlobs(boardId, snapshot.panels),
            resolvedPath = pathMessageIds,
            inherited = inherited,
            updatedElsewhere = head != null && head != revisionId && head != session?.seenHeadRevisionId &&
                refs.none { it.id == head },
        )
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
        return resolvedRevisionId(boardId, conversationId, pathMessageIds)?.let { dao.getRevision(it) }
    }

    private suspend fun resolvedRevisionId(
        boardId: String,
        conversationId: String,
        pathMessageIds: List<String>,
    ): String? {
        val session = dao.getSession(boardId, conversationId)
        val refs = dao.getRevisionRefs(boardId, conversationId)
        return resolveBoardRevision(
            revisions = refs.map { BoardRevisionRef(it.id, it.conversationId, it.anchorMessageId, it.createdAt) },
            conversationId = conversationId,
            pathMessageIds = pathMessageIds,
            baseRevisionId = if (session != null) session.baseRevisionId else dao.getBoard(boardId)?.headRevisionId,
        )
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
        assets: Map<String, ByteArray> = emptyMap(),
        beforeCommit: suspend () -> Unit = {},
        buildOps: (latestBase: BoardRevisionEntity?, latestSnapshot: BoardSnapshot, latestBlobs: Map<String, String>) -> List<BoardOp>,
    ): BoardRevisionEntity = writeLock.withLock {
        val latestBase = resolveLocked(boardId, conversationId, pathMessageIds)
        val latestSnapshot = latestBase?.toSnapshot() ?: BoardSnapshot()
        val latestBlobs = loadBlobs(boardId, latestSnapshot.panels)
        val ops = buildOps(latestBase, latestSnapshot, latestBlobs)
        withAssetsLocked(boardId, assets) {
            beforeCommit()
            commitLocked(boardId, latestBase, latestSnapshot, latestBlobs, conversationId, anchorMessageId, source, ops)
        }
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
        checkHead: Boolean = expectedHeadRevisionId != null,
        assets: Map<String, ByteArray> = emptyMap(),
        buildOps: (headRevisionId: String?, snapshot: BoardSnapshot, blobs: Map<String, String>) -> List<BoardOp>?,
    ): CommitOnHeadResult = writeLock.withLock {
        val board = dao.getBoard(boardId) ?: return@withLock CommitOnHeadResult.BoardNotFound
        val currentHeadId = board.headRevisionId
        if (checkHead && expectedHeadRevisionId != currentHeadId) {
            return@withLock CommitOnHeadResult.HeadChanged(currentHeadId)
        }
        val headRevision = currentHeadId?.let { dao.getRevision(it) }
        val snapshot = headRevision?.toSnapshot() ?: BoardSnapshot()
        val blobs = loadBlobs(boardId, snapshot.panels)
        val ops = buildOps(currentHeadId, snapshot, blobs)?.takeIf { it.isNotEmpty() }
            ?: return@withLock CommitOnHeadResult.NoOp
        val committed = withAssetsLocked(boardId, assets) {
            commitLocked(boardId, headRevision, snapshot, blobs, null, null, source, ops)
        }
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
            val board = initialBoard(name, settings, conversationId, now)
            val revision = simulatedEdit?.asRevision(board.id, null, conversationId, null, BoardRevisionSource.USER, now)
            withAssetsLocked(board.id, assets) {
                dao.publishConversationBoard(
                    board, revision, simulatedEdit.blobRows(board.id),
                    BoardConversationBindingEntity(conversationId, board.id),
                    BoardSessionEntity(board.id, conversationId, revision?.id, revision?.id),
                    now,
                )
                notifySwitch(conversationId, board, removed = null)
                BundlePublishResult.Created(board.copy(headRevisionId = revision?.id), revision)
            }
        }
    }

    private fun initialBoard(name: String, settings: BoardSettings, owner: String?, now: Long) = BoardEntity(
        id = Uuid.random().toString(),
        name = name.trim().ifEmpty { "Board" },
        kind = if (owner == null) BoardKind.PERSISTENT.name else BoardKind.CONVERSATION.name,
        ownerConversationId = owner,
        settings = JsonInstant.encodeToString(BoardSettings.serializer(), settings),
        createdAt = now,
        updatedAt = now,
    )

    private fun SafeApplyPlan.startingEdit(): BoardEdit? {
        if (requiresNewBoard) throw BoardOpException(conflictReasons.joinToString("\n"))
        return ops.takeIf { it.isNotEmpty() }?.let { BoardSnapshot().apply(it) { hash -> error("missing blob $hash") } }
    }

    suspend fun createPersistentBoard(name: String, settings: BoardSettings, plan: SafeApplyPlan): BoardEntity {
        val edit = plan.startingEdit()
        return writeLock.withLock {
            val now = nextRevisionTimestampLocked()
            val board = initialBoard(name, settings, null, now)
            val revision = edit?.asRevision(board.id, null, null, null, BoardRevisionSource.USER, now)
            withAssetsLocked(board.id, plan.assets) {
                dao.publishBoard(board, revision, edit.blobRows(board.id), now)
                board.copy(headRevisionId = revision?.id)
            }
        }
    }

    internal sealed interface Destination {
        data class Existing(val board: BoardEntity) : Destination
        data class New(val name: String, val settings: BoardSettings, val plan: SafeApplyPlan) : Destination
    }

    internal class SourceChanged : Exception()
    class AssetConflict : IOException()

    internal suspend fun switchConversationBoard(
        conversationId: String,
        assistantId: String,
        path: List<String>,
        expected: BoardView?,
        destination: Destination,
        keepCurrent: Boolean,
        name: String?,
        instructions: String?,
        stillCurrent: () -> Boolean,
    ): String {
        val fresh = destination as? Destination.New
        val edit = fresh?.plan?.startingEdit()
        return writeLock.withLock {
            val previous = expected?.board
            val now = nextRevisionTimestampLocked(previous?.updatedAt ?: 0L)
            val target = when (destination) {
                is Destination.Existing -> destination.board.also {
                    if (it.kind != BoardKind.PERSISTENT.name || it.ownerConversationId != null) throw SourceChanged()
                }
                is Destination.New -> initialBoard(destination.name, destination.settings, conversationId, now)
            }
            if (target.id == previous?.id) return@withLock target.id
            val next = edit?.asRevision(target.id, null, conversationId, path.lastOrNull(), BoardRevisionSource.USER, now)
            val retained = previous?.let { old ->
                if (old.kind == BoardKind.CONVERSATION.name && old.ownerConversationId != conversationId) throw SourceChanged()
                when {
                    !keepCurrent && old.kind == BoardKind.CONVERSATION.name -> null
                    old.kind == BoardKind.PERSISTENT.name && name == null && instructions == null -> old
                    else -> old.asPersistent(name, instructions).copy(updatedAt = now)
                }
            }
            withAssetsLocked(target.id, fresh?.plan?.assets.orEmpty()) {
                if (expected != null && (expected.resolvedPath != path ||
                        resolveLocked(expected.board.id, conversationId, path)?.id != expected.revision?.id)
                ) throw SourceChanged()
                if (!stillCurrent()) throw SourceChanged()
                val published = dao.switchConversationBoard(
                    target, next, edit.blobRows(target.id), conversationId, assistantId, previous,
                    inherited = expected?.inherited == true, retained = retained, now = now,
                )
                if (!published) throw SourceChanged()
                notifySwitch(conversationId, target, removed = previous?.id?.takeIf { retained == null })
            }
            if (previous != null && retained == null) {
                withContext(NonCancellable + Dispatchers.IO) { assetDir(previous.id).deleteRecursively() }
            }
            target.id
        }
    }

    private fun notifySwitch(conversationId: String, board: BoardEntity, removed: String?) {
        val aware = board.decodeSettings().mainAware
        synchronized(awarenessLock) {
            if (removed != null) {
                boardMainAwareCache.remove(removed)
                convBindingCache.entries.forEach { if (it.value == removed) it.setValue(null) }
                asstBindingCache.entries.forEach { if (it.value == removed) it.setValue(null) }
            }
            convBindingCache[conversationId] = board.id
            boardMainAwareCache[board.id] = aware
        }
        _awarenessUpdates.tryEmit(Unit)
    }

    // Roll back only new files. Never replace a file still used by an earlier version.
    private suspend fun <T> withAssetsLocked(
        boardId: String,
        assets: Map<String, ByteArray>,
        publish: suspend () -> T,
    ): T {
        if (assets.isEmpty()) return publish()
        val created = mutableListOf<File>()
        var published = false
        try {
            withContext(Dispatchers.IO) {
                for ((name, bytes) in assets) {
                    val existing = assetFile(boardId, name)
                    if (existing != null) {
                        if (existing.length() != bytes.size.toLong() || !existing.readBytes().contentEquals(bytes)) {
                            throw AssetConflict()
                        }
                    } else {
                        putAssetLocked(boardId, name, bytes)?.let(created::add)
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            return withContext(NonCancellable) { publish().also { published = true } }
        } finally {
            if (!published) withContext(NonCancellable + Dispatchers.IO) {
                created.forEach { it.delete() }
                assetDir(boardId).delete()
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
        val revision = edit.asRevision(boardId, base?.id, conversationId, anchorMessageId, source, now)
        dao.commitRevision(revision, edit.blobRows(boardId), now)
        return revision
    }

    private fun BoardEdit?.blobRows(boardId: String) =
        this?.newBlobs?.map { (hash, content) -> BoardBlobEntity(boardId, hash, content) }.orEmpty()

    private fun BoardEdit.asRevision(
        boardId: String,
        parentId: String?,
        conversationId: String?,
        anchorMessageId: String?,
        source: BoardRevisionSource,
        now: Long,
    ) = BoardRevisionEntity(
        id = Uuid.random().toString(),
        boardId = boardId,
        parentRevisionId = parentId,
        conversationId = conversationId,
        anchorMessageId = anchorMessageId,
        createdAt = now,
        source = source.name,
        panels = JsonInstant.encodeToString(PANELS, snapshot.panels),
        theme = JsonInstant.encodeToString(JsonObject.serializer(), snapshot.theme),
        state = JsonInstant.encodeToString(JsonObject.serializer(), snapshot.state),
        note = notes.joinToString("\n"),
    )

    /** Copies the selected revision (an older one, or the head from elsewhere) to the end of a conversation. */
    suspend fun restore(
        revisionId: String,
        conversationId: String?,
        anchorMessageId: String?,
        beforeRestore: suspend (BoardRevisionEntity) -> Unit = {},
    ): BoardRevisionEntity = writeLock.withLock {
        val revision = dao.getRevision(revisionId) ?: throw BoardOpException("board revision no longer exists")
        val boardUpdatedAt = dao.getBoard(revision.boardId)?.updatedAt ?: 0L
        beforeRestore(revision)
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
        copy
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
        val prepared = prepareFork(sourceConversationId, forkConversationId, assistantId, pathMessageIds)
        try {
            prepared.write()
        } finally {
            prepared.discard()
        }
    }

    internal inner class PreparedFork(
        private val stagedId: String?,
        val write: suspend () -> Unit,
    ) {
        // Room may have committed before cancellation reached the caller.
        suspend fun discard() {
            val id = stagedId ?: return
            withContext(NonCancellable + Dispatchers.IO) {
                writeLock.withLock {
                    preparingBoards.remove(id)
                    // A failed lookup leaves the directory for the next orphan sweep.
                    if (runCatching { dao.getBoard(id) == null }.getOrDefault(false)) {
                        assetDir(id).deleteRecursively()
                    }
                }
            }
        }
    }

    internal suspend fun prepareFork(
        sourceConversationId: String,
        forkConversationId: String,
        assistantId: String,
        pathMessageIds: List<String>,
    ): PreparedFork {
        val own = dao.getConversationBinding(sourceConversationId)?.boardId
        val boardId = own ?: dao.getAssistantBinding(assistantId)?.boardId
        val board = boardId?.let { dao.getBoard(it) ?: throw SourceChanged() }
        val atFork = boardId?.let { resolvedRevisionId(it, sourceConversationId, pathMessageIds) }
        suspend fun verifySource(): BoardEntity? {
            val binding = dao.getConversationBinding(sourceConversationId)?.boardId
            val current = binding ?: dao.getAssistantBinding(assistantId)?.boardId
            if (binding != own || current != boardId) throw MutationConflictException("FORK_PREFIX_CHANGED")
            if (board == null) return null
            val latest = dao.getBoard(board.id)
            if (latest == null || latest.kind != board.kind || latest.ownerConversationId != board.ownerConversationId ||
                resolvedRevisionId(board.id, sourceConversationId, pathMessageIds) != atFork
            ) throw MutationConflictException("FORK_PREFIX_CHANGED")
            return latest
        }
        if (board == null || board.boardKind == BoardKind.PERSISTENT) return PreparedFork(null) {
            val latest = verifySource() ?: return@PreparedFork
            if (own != null) dao.upsertConversationBinding(BoardConversationBindingEntity(forkConversationId, latest.id))
            dao.insertSessionIfAbsent(BoardSessionEntity(latest.id, forkConversationId, atFork, latest.headRevisionId))
        }

        val now = System.currentTimeMillis()
        val id = Uuid.random().toString()
        val revision = atFork?.let {
            val source = dao.getRevision(it)?.takeIf { row -> row.boardId == board.id } ?: throw SourceChanged()
            source.copy(
                id = Uuid.random().toString(), boardId = id, parentRevisionId = null,
                conversationId = forkConversationId, anchorMessageId = null, createdAt = now,
            )
        }
        val panels = revision?.toSnapshot()?.panels.orEmpty()
        val contents = loadBlobs(board.id, panels)
        val blobs = panels.flatMap { listOfNotNull(it.contentHash, it.dockHash) }.distinct().map { hash ->
            val content = contents[hash]?.takeIf { boardContentHash(it) == hash } ?: throw SourceChanged()
            BoardBlobEntity(id, hash, content)
        }
        val prepared = PreparedFork(id) {
            val latest = verifySource() ?: throw MutationConflictException("FORK_PREFIX_CHANGED")
            dao.publishConversationBoard(
                latest.copy(id = id, ownerConversationId = forkConversationId, headRevisionId = null, createdAt = now, updatedAt = now),
                revision, blobs, BoardConversationBindingEntity(forkConversationId, id),
                BoardSessionEntity(id, forkConversationId, revision?.id, revision?.id), now,
            )
        }
        try {
            writeLock.withLock { preparingBoards.add(id) }
            withContext(Dispatchers.IO) {
                for (source in listAssets(board.id)) {
                    currentCoroutineContext().ensureActive()
                    val target = File(assetDir(id), source.name)
                    source.copyTo(target)
                    if (target.attachmentDigest() != source.attachmentDigest()) throw SourceChanged()
                }
            }
            return prepared
        } catch (e: Throwable) {
            prepared.discard()
            throw e
        }
    }

    fun observePersistentBoards() = dao.observePersistentBoards()

    internal suspend fun boardBindings(boardId: String) = dao.boardBindings(boardId)

    internal suspend fun templateUsage(): Map<String, List<String>> = withContext(Dispatchers.IO) {
        dao.getBoardIds().mapNotNull { boardId ->
            val board = dao.getBoard(boardId) ?: return@mapNotNull null
            board.decodeSettings().templateId?.let { it to board.name }
        }.groupBy({ it.first }, { it.second })
    }

    suspend fun templateUsers(id: String): List<String> = templateUsage()[id].orEmpty()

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

    private fun BoardEntity.asPersistent(newName: String?, instructions: String?) = copy(
        kind = BoardKind.PERSISTENT.name,
        ownerConversationId = null,
        name = newName ?: name,
        settings = if (instructions == null) settings else JsonInstant.encodeToString(
            BoardSettings.serializer(), decodeSettings().copy(instructions = instructions),
        ),
    )

    suspend fun keepAndUnbind(
        conversationId: String,
        boardId: String,
        name: String?,
        instructions: String?,
        beforeUnbind: suspend () -> Unit = {},
    ): Unit = writeLock.withLock {
        beforeUnbind()
        if (dao.getConversationBinding(conversationId)?.boardId != boardId) return@withLock
        val board = dao.getBoard(boardId) ?: return@withLock
        val saved = board.asPersistent(name, instructions)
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
        configureBoard(boardId) { change(it) }
    }

    internal suspend fun configureBoard(
        boardId: String,
        name: String? = null,
        locked: Boolean? = null,
        persistent: Boolean = false,
        change: suspend (BoardSettings) -> BoardSettings,
    ): Boolean = writeLock.withLock {
        val board = dao.getBoard(boardId) ?: return@withLock false
        val previous = board.decodeSettings()
        val next = change(previous)
        val updated = if (persistent) board.asPersistent(name, null) else board
        dao.upsertBoard(updated.copy(
            name = name ?: updated.name,
            locked = locked ?: updated.locked,
            settings = JsonInstant.encodeToString(BoardSettings.serializer(), next),
            updatedAt = System.currentTimeMillis(),
        ))
        synchronized(awarenessLock) { boardMainAwareCache[boardId] = next.mainAware }
        if (previous.mainAware != next.mainAware) _awarenessUpdates.tryEmit(Unit)
        true
    }

    suspend fun updateLayout(boardId: String, change: (BoardLayout) -> BoardLayout) =
        update(boardId) { it.copy(layout = JsonInstant.encodeToString(BoardLayout.serializer(), change(it.decodeLayout()))) }

    suspend fun delete(boardId: String) = writeLock.withLock { deleteLocked(boardId) }

    internal suspend fun deleteIfUnchanged(expected: BoardEntity, bindings: List<BoardBindingRow>): Boolean =
        writeLock.withLock {
            if (!dao.deleteIfUnchanged(expected, bindings)) return@withLock false
            afterDeletion(expected.id)
            true
        }

    private suspend fun deleteLocked(boardId: String) {
        dao.deleteBoard(boardId)
        afterDeletion(boardId)
    }

    private suspend fun afterDeletion(boardId: String) {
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

    suspend fun addAsset(boardId: String, extension: String, bytes: ByteArray): String = writeLock.withLock {
        if (dao.getBoard(boardId) == null) throw SourceChanged()
        withContext(Dispatchers.IO) {
            generateSequence { "img-" + Uuid.random().toString().take(8) + "." + extension }
                .first { putAssetLocked(boardId, it, bytes) != null }
        }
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

    suspend fun deleteAsset(boardId: String, name: String): Boolean = writeLock.withLock {
        withContext(Dispatchers.IO) { assetFile(boardId, name)?.delete() != false }
    }

    suspend fun referencesAsset(boardId: String, name: String) = dao.referencesAsset(boardId, name)

    internal fun editorDraftKey(owner: String, path: List<String>): String =
        "$owner-${path.size}-${boardContentHash(path.joinToString(","))}"

    internal suspend fun saveEditorDraft(
        boardId: String, key: String, prior: String, encode: () -> String?,
    ): Boolean = writeLock.withLock {
        if (dao.getBoard(boardId) == null) return@withLock false
        withContext(Dispatchers.IO) {
            val directory = File(assetDir(boardId), ".drafts")
            val file = File(directory, "$key.json")
            val contents = encode()
            val saved = if (contents == null) !file.exists() || file.delete()
                else runAtomicFileReplace(file) { it.writeText(contents) }
            if (saved && prior != key) File(directory, "$prior.json").delete()
            saved
        }
    }

    // An earlier reply can change while the last message stays the same. Match the whole saved prefix.
    internal suspend fun loadEditorDraft(
        boardId: String, owner: String, path: List<String>,
    ): Pair<String, String>? = writeLock.withLock {
        withContext(Dispatchers.IO) {
            val directory = File(assetDir(boardId), ".drafts")
            val files = directory.list()?.toSet() ?: return@withContext null
            val key = files.asSequence()
                .filter { it.startsWith("$owner-") && it.endsWith(".json") }
                .mapNotNull { it.removePrefix("$owner-").substringBefore('-').toIntOrNull() }
                .filter { it in 0..path.size }
                .distinct()
                .sortedDescending()
                .map { editorDraftKey(owner, path.subList(0, it)) }
                .firstOrNull { "$it.json" in files } ?: return@withContext null
            key to File(directory, "$key.json").readText()
        }
    }

    /** Folders whose board is gone (deleted along with its conversation by the database). */
    suspend fun sweepOrphanAssets(): Unit = writeLock.withLock {
        val ids = dao.getBoardIds().toSet() + preparingBoards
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

    /** Read-only lightweight PK stamp for tool snapshot reuse validation. */
    suspend fun toolStamp(conversationId: String, assistantId: String): BoardToolStamp {
        val convBoard = dao.getConversationBinding(conversationId)?.boardId
        val effectiveId = convBoard ?: dao.getAssistantBinding(assistantId)?.boardId
        val board = effectiveId?.let { dao.getBoard(it) }
        return BoardToolStamp(
            effectiveBoardId = effectiveId,
            inherited = convBoard == null && effectiveId != null,
            boardKind = board?.kind,
            headRevisionId = board?.headRevisionId,
            locked = board?.locked ?: false,
            settingsJson = board?.settings,
            updatedAt = board?.updatedAt ?: 0L,
        )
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
