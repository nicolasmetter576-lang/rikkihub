package me.rerere.lansync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Syncs folders with paired devices over BEP: keeps one connection per device (dialling known and discovered
 * addresses, accepting on [listenPort]), exchanges ClusterConfig and indexes, serves block requests and runs one
 * scan/pull loop per folder. Behaviour follows Syncthing 2.1.7 `lib/model` (`model.go`, `indexhandler.go`).
 *
 * Call [configure] with the devices and folders, then [run] until sync should stop.
 */
@OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
class SyncEngine(
    private val identity: Identity,
    private val deviceName: String,
    private val clientVersion: String,
    private val listenPort: Int = 22000,
    private val listenAddress: InetAddress? = null,
    private val discovery: LocalDiscovery? = null,
    private val pingInterval: Duration = BepConnection.PING_INTERVAL,
    private val receiveTimeout: Duration = BepConnection.RECEIVE_TIMEOUT,
    private val dialInterval: Duration = 30.seconds,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    /** A paired device. Addresses are `tcp://host:port`, or `dynamic` for what local discovery finds. */
    data class DeviceConfig(val id: DeviceId, val name: String, val addresses: List<String> = listOf("dynamic"))

    class FolderConfig(
        val id: String,
        val label: String,
        val type: FolderType,
        val devices: Set<DeviceId>,
        val paused: Boolean,
        val io: FolderIo,
        /** Where the folder's index lives; outside the folder. */
        val indexDir: File,
    )

    enum class FolderState { IDLE, SCANNING, SYNCING, PAUSED, ERROR }

    data class FolderStatus(
        val state: FolderState,
        val needFiles: Int,
        val needBytes: Long,
        val localFiles: Int,
        val localBytes: Long,
        val failed: Map<String, String>,
        val deferred: Set<String>,
        val error: String?,
        /** Connected devices exchanging this folder with us right now. */
        val activePeers: Set<DeviceId>,
    )

    data class Status(
        val connected: Map<DeviceId, Hello> = emptyMap(),
        val folders: Map<String, FolderStatus> = emptyMap(),
        /** Devices that tried to connect but aren't paired, with the name they gave. */
        val unknownDevices: Map<DeviceId, String> = emptyMap(),
        /** Folders a paired device shares that we don't have, by device. */
        val offeredFolders: Map<DeviceId, List<Folder>> = emptyMap(),
        /** Why we can't accept connections (the port is taken); we still dial out. */
        val listenError: String? = null,
    )

    enum class SessionResult { COMPLETE, NO_PEER, TIMEOUT, STOPPED }

    /** Sees every ClusterConfig, Index and IndexUpdate sent (`true`) or received; for tests. */
    internal var trace: ((peer: DeviceId, message: BepMessage, sent: Boolean) -> Unit)? = null

    private val me = identity.deviceId
    private val myShort = me.shortId
    private val status_ = MutableStateFlow(Status())
    val status: StateFlow<Status> = status_.asStateFlow()

    private val configLock = Mutex()
    @Volatile private var devices: Map<DeviceId, DeviceConfig> = emptyMap()
    private val folders = ConcurrentHashMap<String, FolderRun>()
    private val connections = ConcurrentHashMap<DeviceId, Conn>()
    private val connectionLock = Mutex()
    private val dialNow = Channel<Unit>(Channel.CONFLATED)
    private val stopped = CompletableDeferred<Unit>()
    @Volatile private var scope: CoroutineScope? = null

    /** True once [run] has begun shutting down or exited. */
    val isStopped: Boolean get() = stopped.isCompleted

    private class FolderStoppedException : Exception("SyncEngine folder stopped")

    // Uploads hold at most this many bytes in memory at once, in 1 MiB units.
    private val uploadBudget = Semaphore(UPLOAD_BUDGET_MIB)
    private val uploadAcquire = Mutex()

    private inner class FolderRun(var config: FolderConfig) {
        val index: FolderIndex = FolderIndex.open(config.indexDir, config.id)
        val mutex = Mutex()
        /** Serializes disk flushes of [index] outside [mutex]; lock order is always [saveMutex] -> [mutex]. */
        val saveMutex = Mutex()
        @Volatile var indexDirty = false
        /** Our highest saved sequence: index senders never go past it. */
        val persisted = MutableStateFlow(index.savedSequence)
        val work = Channel<Work>(Channel.UNLIMITED)
        @Volatile var ignores: Ignores = Ignores.NONE
        @Volatile var state = FolderState.IDLE
        @Volatile var failed: Map<String, String> = emptyMap()
        @Volatile var deferred: Set<String> = emptySet()
        /** Why the last scan failed. */
        @Volatile var error: String? = null
        /** Why a peer's share of this folder was refused. */
        @Volatile var shareError: String? = null
        @Volatile var pullQueued = false
        /** Removed, or replaced by a new generation for another root or index: must not touch anything any more. */
        @Volatile var retired = false
        var job: Job? = null

        fun scanner() = Scanner(config.io.root, myShort, config.type == FolderType.RECEIVE_ONLY, nowMillis)

        fun queuePull() {
            if (!pullQueued) {
                pullQueued = true
                work.trySend(Work.Pull)
            }
        }
    }

    private sealed interface Work {
        class Scan(val paths: Collection<String>?, val done: CompletableDeferred<Unit>?) : Work
        data object Pull : Work
    }

    private class EarlyIndex(val folder: String, val files: List<FileInfo>, val full: Boolean)

    /** One connection and what we know of the peer on it. */
    private inner class Conn(val connection: BepConnection, val dialedByUs: Boolean) {
        val peer get() = connection.peerId
        @Volatile var peerConfig: ClusterConfig? = null
        /** Index senders by folder. */
        val senders = ConcurrentHashMap<String, Job>()
        /** Folders both sides run and may exchange on this connection: indexes, requests and blocks only for these. */
        val eligible: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /** Index messages that arrived before the peer's non-secondary ClusterConfig (simultaneous dial promotion). */
        val earlyIndexes = ArrayDeque<EarlyIndex>()
        /** Serialises ClusterConfig handling, ours and the peer's. */
        val configMutex = Mutex()
        /** The session's scope: senders and request handlers end with the connection. */
        @Volatile var scope: CoroutineScope? = null
        lateinit var job: Job
    }

    /** Replaces the paired devices and folders; folders keep their index and loop when their ID stays. */
    suspend fun configure(devices: List<DeviceConfig>, folders: List<FolderConfig>) {
        configLock.withLock {
            this.devices = devices.associateBy { it.id }
            val wanted = folders.associateBy { it.id }
            for ((id, run) in this.folders) {
                val next = wanted[id]
                // Another root or index is another folder as far as history goes: start a new generation.
                if (next == null || next.io.root != run.config.io.root || next.indexDir != run.config.indexDir) {
                    run.retired = true
                    run.job?.cancelAndJoin()
                    closeFolderWork(run)
                    this.folders.remove(id)
                }
            }
            for ((id, config) in wanted) {
                val existing = this.folders[id]
                if (existing == null) {
                    val run = FolderRun(config)
                    if (config.paused) run.state = FolderState.PAUSED
                    this.folders[id] = run
                    if (!stopped.isCompleted) scope?.let { startFolder(it, run) }
                } else {
                    existing.config = config
                    existing.state = if (config.paused) FolderState.PAUSED else FolderState.IDLE
                }
                // A device no longer sharing the folder no longer has a say in it.
                val run = this.folders.getValue(id)
                var removedPeers = false
                run.mutex.withLock {
                    val gone = run.index.peerDevices() - config.devices
                    if (gone.isNotEmpty()) {
                        gone.forEach(run.index::forgetPeer)
                        run.indexDirty = true
                        removedPeers = true
                    }
                }
                if (removedPeers) saveIndex(run)
            }
            for (conn in connections.values) {
                if (conn.peer !in this.devices) conn.connection.close("device removed") else refreshConnection(conn)
            }
        }
        dialNow.trySend(Unit)
        publish()
    }

    /** Runs until cancelled. */
    suspend fun run() {
        try {
            coroutineScope {
                configLock.withLock {
                    scope = this
                    folders.values.forEach { startFolder(this, it) }
                }
                try {
                    launch(Dispatchers.IO) { acceptLoop() }
                    launch { dialLoop() }
                    discovery?.let { d -> launch { d.run { listOf("tcp://:$listenPort") } } }
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                    scope = null
                    connections.values.forEach { it.connection.closeNow("shutting down") }
                    connections.clear()
                    folders.values.forEach(::closeFolderWork)
                }
            }
        } finally {
            stopped.complete(Unit)
            folders.values.forEach(::closeFolderWork)
        }
    }

    private fun closeFolderWork(run: FolderRun) {
        run.work.close()
        while (true) {
            val pending = run.work.tryReceive().getOrNull() ?: break
            if (pending is Work.Scan) pending.done?.completeExceptionally(FolderStoppedException())
        }
    }

    /** Scans [paths] (or all) of a folder and waits for the result to be stored; returns false if stopped or missing. */
    suspend fun scan(folderId: String, paths: Collection<String>? = null): Boolean {
        val run = folders[folderId] ?: return false
        if (run.retired || stopped.isCompleted) return false
        val done = CompletableDeferred<Unit>()
        if (!run.work.trySend(Work.Scan(paths, done)).isSuccess) return false
        return try {
            done.await()
            true
        } catch (_: FolderStoppedException) {
            false
        }
    }

    /** Pauses or resumes a folder, telling connected peers (a full ClusterConfig each). */
    suspend fun setPaused(folderId: String, paused: Boolean) = updatePaused(folderId, paused, notify = true)

    private suspend fun updatePaused(folderId: String, paused: Boolean, notify: Boolean) {
        configLock.withLock {
            val run = folders[folderId] ?: return
            val c = run.config
            run.config = FolderConfig(c.id, c.label, c.type, c.devices, paused, c.io, c.indexDir)
            run.state = if (paused) FolderState.PAUSED else FolderState.IDLE
            if (notify) {
                connections.values.filter { it.peer in c.devices }.forEach { refreshConnection(it) }
            }
        }
        if (!paused) folders[folderId]?.queuePull()
        publish()
    }

    /**
     * Syncs a paused folder once: resumes it, reconnects its peers so their ClusterConfig tells where their indexes
     * end, waits until both sides have each other's changes, then pauses it again. Peers that don't connect within
     * [connectWait] are left out; [timeout] bounds the whole session.
     */
    suspend fun syncSession(folderId: String, timeout: Duration = 10.minutes, connectWait: Duration = 15.seconds): SessionResult {
        val run = folders[folderId] ?: return if (stopped.isCompleted) SessionResult.STOPPED else SessionResult.NO_PEER
        if (stopped.isCompleted || run.retired) return SessionResult.STOPPED
        updatePaused(folderId, paused = false, notify = false)
        try {
            val startMark = TimeSource.Monotonic.markNow()
            fun remaining() = (timeout - startMark.elapsedNow()).coerceAtLeast(Duration.ZERO)
            fun stoppedOrRetired() = stopped.isCompleted || run.retired

            connections.values.filter { it.peer in run.config.devices }.forEach { it.connection.close("resync") }
            dialNow.trySend(Unit)
            val scanned = withTimeoutOrNull(remaining()) { scan(folderId) }
            if (stoppedOrRetired()) return SessionResult.STOPPED
            if (scanned == null) return SessionResult.TIMEOUT
            if (!scanned) return SessionResult.STOPPED

            val active = {
                val peers = run.config.devices
                connections.values.filter { it.peer in peers && it.connection.closed.isActive && it.peerConfig != null }
            }
            var lastDial = TimeSource.Monotonic.markNow()
            withTimeoutOrNull(minOf(connectWait, remaining())) {
                while (!stoppedOrRetired() && active().isEmpty()) {
                    if (lastDial.elapsedNow() >= 2.seconds) {
                        dialNow.trySend(Unit)
                        lastDial = TimeSource.Monotonic.markNow()
                    }
                    delay(200)
                }
            }
            if (stoppedOrRetired()) return SessionResult.STOPPED
            if (active().isEmpty()) return SessionResult.NO_PEER

            val outcome = withTimeoutOrNull(remaining()) {
                while (true) {
                    if (stoppedOrRetired()) return@withTimeoutOrNull SessionResult.STOPPED
                    val now = active()
                    if (now.isEmpty()) return@withTimeoutOrNull SessionResult.NO_PEER
                    if (run.work.isEmpty && !run.pullQueued && run.state != FolderState.SYNCING && converged(run, now)) {
                        return@withTimeoutOrNull SessionResult.COMPLETE
                    }
                    delay(500)
                }
                @Suppress("UNREACHABLE_CODE")
                SessionResult.NO_PEER
            }
            return outcome ?: if (stoppedOrRetired()) SessionResult.STOPPED else SessionResult.TIMEOUT
        } finally {
            withContext(NonCancellable) {
                if (!stopped.isCompleted && !run.retired) setPaused(folderId, true)
            }
        }
    }

    /**
     * Both directions done for [active] peers: we have every index row the peer announced in its ClusterConfig and
     * need nothing, and each peer that takes changes holds every valid record of ours at our version or newer.
     */
    private suspend fun converged(run: FolderRun, active: List<Conn>): Boolean =
        run.mutex.withLock {
            if (run.error != null || run.indexDirty || run.index.hasNeeded()) return@withLock false
            active.all { conn ->
                if (run.config.id !in conn.eligible) return@all false
                val offer = conn.peerConfig?.folders?.firstOrNull { it.id == run.config.id } ?: return@all false
                val announced = offer.devices.firstOrNull { it.id == conn.peer }?.maxSequence ?: 0
                val peerIndex = run.index.peer(conn.peer) ?: return@all false
                if (peerIndex.maxSequence < announced) return@all false
                if (offer.type == FolderType.SEND_ONLY) return@all true
                run.index.localRecords().all { mine ->
                    if (mine.isInvalid) return@all true
                    val theirs = peerIndex.files[mine.file.name] ?: return@all mine.file.deleted
                    val order = theirs.version.compare(mine.file.version)
                    order == Vector.Ordering.EQUAL || order == Vector.Ordering.GREATER
                }
            }
        }

    // ---- folders ----

    private fun startFolder(scope: CoroutineScope, run: FolderRun) {
        if (run.job != null) return
        run.job = scope.launch(Dispatchers.IO) { folderLoop(run) }
    }

    private suspend fun folderLoop(run: FolderRun) {
        try {
            doScan(run, null)
            run.queuePull()
            while (true) {
                val work = select {
                    run.work.onReceive { it }
                    onTimeout(RESCAN_INTERVAL) { Work.Scan(null, null) }
                }
                when (work) {
                    is Work.Scan -> {
                        val paths = mutableListOf<String>()
                        var all = work.paths == null
                        work.paths?.let(paths::addAll)
                        val waiting = listOfNotNull(work.done).toMutableList()
                        // Fold queued scans into one.
                        while (true) {
                            val next = run.work.tryReceive().getOrNull() ?: break
                            when (next) {
                                is Work.Scan -> {
                                    if (next.paths == null) all = true else paths += next.paths
                                    next.done?.let(waiting::add)
                                }
                                Work.Pull -> {
                                    // Keep it for after this scan.
                                    run.work.trySend(Work.Pull)
                                    break
                                }
                            }
                        }
                        var completed = false
                        try {
                            doScan(run, if (all) null else paths)
                            completed = true
                        } finally {
                            if (completed) {
                                waiting.forEach { it.complete(Unit) }
                            } else {
                                waiting.forEach { it.completeExceptionally(FolderStoppedException()) }
                            }
                        }
                    }
                    Work.Pull -> {
                        run.pullQueued = false
                        if (!run.config.paused) pullRounds(run)
                    }
                }
            }
        } catch (_: ClosedReceiveChannelException) {
            // Engine or folder stopped.
        } finally {
            closeFolderWork(run)
        }
    }

    /** Snapshots [run]'s index under [FolderRun.mutex] and flushes to disk outside it. */
    private suspend fun saveIndex(run: FolderRun) {
        run.saveMutex.withLock {
            val snapshot = run.mutex.withLock {
                if (!run.indexDirty) return
                run.indexDirty = false
                run.index.snapshot()
            }
            withContext(Dispatchers.IO) {
                try {
                    run.index.writeSnapshot(snapshot)
                } catch (e: Throwable) {
                    run.indexDirty = true
                    throw e
                }
            }
            run.persisted.value = run.index.savedSequence
        }
    }

    private suspend fun flushDirtyIndexes(dirty: MutableSet<FolderRun>) {
        if (dirty.isEmpty()) return
        val pending = dirty.toList()
        dirty.clear()
        for (run in pending) {
            saveIndex(run)
            run.queuePull()
        }
        publish()
    }

    private suspend fun doScan(run: FolderRun, paths: Collection<String>?) {
        run.state = FolderState.SCANNING
        publish()
        try {
            run.ignores = withContext(Dispatchers.IO) { Ignores.load(run.config.io.root) }
            val changed = run.mutex.withLock {
                run.scanner().scan(run.index, run.ignores, paths).also {
                    if (it.isNotEmpty()) run.indexDirty = true
                }
            }
            if (changed.isNotEmpty()) saveIndex(run)
            run.persisted.value = run.index.savedSequence
            run.error = null
            if (changed.isNotEmpty()) run.queuePull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            run.error = e.message ?: e.javaClass.simpleName
            scope?.launch {
                delay(RETRY_INTERVAL)
                run.work.trySend(Work.Scan(null, null))
            }
        }
        run.state = when {
            run.error != null -> FolderState.ERROR
            run.config.paused -> FolderState.PAUSED
            else -> FolderState.IDLE
        }
        publish()
    }

    private suspend fun pullRounds(run: FolderRun) {
        // Never pull into a folder the last scan couldn't see: a recreated root would look emptied out.
        if (run.error != null) return
        run.state = FolderState.SYNCING
        publish()
        var failed: Map<String, String> = emptyMap()
        val blockCache = Puller.LocalBlockCache()
        for (round in 0 until MAX_PULL_ROUNDS) {
            val result = Puller(
                index = run.index,
                mutex = run.mutex,
                io = run.config.io,
                myShort = myShort,
                type = run.config.type,
                request = { device, file, block, blockNo -> fetchBlock(device, run.config.id, file, block, blockNo) },
                running = { !run.config.paused && !run.retired },
                nowMillis = nowMillis,
                localBlocks = blockCache,
            ).pull(run.ignores)
            if (result.changed.isNotEmpty()) {
                run.mutex.withLock { run.indexDirty = true }
                saveIndex(run)
            }
            failed = result.failed
            run.failed = failed
            run.deferred = result.deferred
            val toScan = result.rescan + result.created
            if (toScan.isNotEmpty()) doScan(run, toScan)
            publish()
            if (toScan.isEmpty() && !result.retry && result.changed.isEmpty()) break
        }
        run.state = if (run.config.paused) FolderState.PAUSED else if (run.error != null) FolderState.ERROR else FolderState.IDLE
        publish()
        if (failed.isNotEmpty() || run.deferred.isNotEmpty()) {
            scope?.launch {
                delay(RETRY_INTERVAL)
                run.queuePull()
            }
        }
    }

    private suspend fun fetchBlock(device: DeviceId, folder: String, file: FileInfo, block: BlockInfo, blockNo: Int): ByteArray? {
        val conn = connections[device]?.takeIf { folder in it.eligible } ?: return null
        return try {
            val response = withTimeoutOrNull(REQUEST_TIMEOUT) {
                conn.connection.request(folder, file.name, block.offset, block.size, block.hash, blockNo)
            } ?: return null
            response.data.takeIf { response.code == ErrorCode.NO_ERROR }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    // ---- connections ----

    private fun hello() = Hello(deviceName, CLIENT_NAME, clientVersion, 1, nowMillis() * 1_000_000)

    private suspend fun acceptLoop() {
        // The port may be taken (Syncthing on the same phone): we still dial out, and try the port again later.
        val server = run {
            while (true) {
                try {
                    return@run BepConnection.listen(identity, listenPort, listenAddress).also { status_.update { it.copy(listenError = null) } }
                } catch (e: IOException) {
                    status_.update { it.copy(listenError = e.message ?: e.javaClass.simpleName) }
                    delay(dialInterval)
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
        try {
            coroutineScope {
                launch {
                    try {
                        awaitCancellation()
                    } finally {
                        server.close()
                    }
                }
                while (true) {
                    val pending = try {
                        BepConnection.accept(server, identity, hello())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (server.isClosed) return@coroutineScope
                        continue
                    }
                    if (pending.peerId !in devices) {
                        pending.reject()
                        status_.update { it.copy(unknownDevices = it.unknownDevices + (pending.peerId to pending.peerHello.deviceName)) }
                        continue
                    }
                    val connection = try {
                        pending.start(pingInterval, receiveTimeout)
                    } catch (e: Throwable) {
                        pending.reject()
                        throw e
                    }
                    adopt(connection, dialedByUs = false)
                }
            }
        } finally {
            server.close()
        }
    }

    private suspend fun dialLoop() {
        while (true) {
            for (device in devices.values) {
                if (connections[device.id]?.connection?.closed?.isActive == true) continue
                for (address in device.addresses.flatMap { if (it == "dynamic") discovery?.lookup(device.id).orEmpty() else listOf(it) }) {
                    val target = parseAddress(address) ?: continue
                    val connection = try {
                        BepConnection.dial(target, identity, hello(), device.id, pingInterval, receiveTimeout)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        continue
                    }
                    adopt(connection, dialedByUs = true)
                    break
                }
            }
            withTimeoutOrNull(dialInterval) { dialNow.receive() }
        }
    }

    /**
     * Keeps one connection per device. Against Syncthing the one we already have stays; between two RikkiHubs both
     * keep the one dialled by the smaller device ID, so simultaneous dials don't close each other's.
     */
    private suspend fun adopt(connection: BepConnection, dialedByUs: Boolean) {
        var owned = true
        var rejectReason = "not adopted"
        try {
            val scope = scope ?: run {
                rejectReason = "shutting down"
                return
            }
            val conn = Conn(connection, dialedByUs)
            val replaced = connectionLock.withLock {
                if (this.scope == null || !scope.isActive) {
                    rejectReason = "shutting down"
                    return
                }
                val existing = connections[connection.peerId]?.takeIf { it.connection.closed.isActive }
                if (existing != null) {
                    val keepNew = connection.peerHello.clientName == CLIENT_NAME &&
                        dialer(conn).toString() < dialer(existing).toString()
                    if (!keepNew) {
                        rejectReason = "already connected"
                        return
                    }
                }
                connections[connection.peerId] = conn
                conn.job = scope.launch(start = CoroutineStart.ATOMIC) { session(conn) }
                owned = false
                existing
            }
            replaced?.connection?.close("replaced by a new connection")
            status_.update { it.copy(unknownDevices = it.unknownDevices - connection.peerId) }
            publish()
        } finally {
            if (owned) connection.closeNow(rejectReason)
        }
    }

    private fun dialer(conn: Conn) = if (conn.dialedByUs) me else conn.peer

    private suspend fun session(conn: Conn) {
        try {
            coroutineScope {
                conn.scope = this
                conn.configMutex.withLock { sendClusterConfig(conn) }
                val dirtyFolders = LinkedHashSet<FolderRun>()
                var coalesced = 0
                var next: BepMessage? = conn.connection.incoming.receiveCatching().getOrNull()
                while (next != null) {
                    val message = next
                    trace?.invoke(conn.peer, message, false)
                    when (message) {
                        is ClusterConfig -> {
                            flushDirtyIndexes(dirtyFolders)
                            coalesced = 0
                            onClusterConfig(conn, message)
                        }
                        is Index -> {
                            onIndex(conn, message.folder, message.files, full = true, dirtyFolders)
                            coalesced++
                        }
                        is IndexUpdate -> {
                            onIndex(conn, message.folder, message.files, full = false, dirtyFolders)
                            coalesced++
                        }
                        is Request -> launch(Dispatchers.IO) { serve(conn, message) }
                        else -> Unit
                    }
                    if (coalesced >= MAX_COALESCED_INDEX_UPDATES) {
                        flushDirtyIndexes(dirtyFolders)
                        coalesced = 0
                    }
                    val peeked = conn.connection.incoming.tryReceive()
                    if (peeked.isSuccess) {
                        next = peeked.getOrNull()
                    } else {
                        flushDirtyIndexes(dirtyFolders)
                        coalesced = 0
                        if (peeked.isClosed) break
                        next = conn.connection.incoming.receiveCatching().getOrNull()
                    }
                }
                flushDirtyIndexes(dirtyFolders)
                coroutineContext.cancelChildren()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Closed below.
        } finally {
            conn.senders.values.forEach { it.cancel() }
            connections.remove(conn.peer, conn)
            withContext(NonCancellable) {
                conn.connection.close("connection ended")
                publish()
            }
        }
    }

    private suspend fun clusterConfigFor(peer: DeviceId): ClusterConfig {
        val shared = folders.values.filter { peer in it.config.devices }
        return ClusterConfig(shared.map { run ->
            if (run.indexDirty) saveIndex(run)
            val (sequence, indexId, peerIndex) = run.mutex.withLock {
                Triple(run.persisted.value, run.index.indexId, run.index.peer(peer)?.let { it.indexId to it.maxSequence })
            }
            Folder(
                id = run.config.id,
                label = run.config.label,
                type = run.config.type,
                stopReason = if (run.config.paused) FolderStopReason.PAUSED else FolderStopReason.RUNNING,
                devices = listOf(
                    device(me, deviceName, sequence, indexId),
                    device(peer, devices[peer]?.name.orEmpty(), peerIndex?.second ?: 0, peerIndex?.first ?: 0),
                ),
            )
        })
    }

    private fun device(id: DeviceId, name: String, maxSequence: Long, indexId: Long) = Device(
        id = id, name = name, addresses = listOf("dynamic"), compression = Compression.METADATA, certName = "",
        maxSequence = maxSequence, introducer = false, indexId = indexId, skipIntroductionRemovals = false,
    )

    private suspend fun sendClusterConfig(conn: Conn) {
        val config = clusterConfigFor(conn.peer)
        conn.connection.send(config)
        trace?.invoke(conn.peer, config, true)
    }

    /** After a config change: a full ClusterConfig, then the senders it allows. */
    private suspend fun refreshConnection(conn: Conn) {
        if (!conn.connection.closed.isActive) return
        conn.configMutex.withLock {
            runCatching { sendClusterConfig(conn) }
            conn.peerConfig?.let { applyPeerConfig(conn, it) }
        }
    }

    private suspend fun onClusterConfig(conn: Conn, config: ClusterConfig) {
        if (config.secondary) return
        conn.configMutex.withLock { applyPeerConfig(conn, config) }
        val dirtyFolders = LinkedHashSet<FolderRun>()
        while (conn.earlyIndexes.isNotEmpty()) {
            val early = conn.earlyIndexes.removeFirst()
            onIndex(conn, early.folder, early.files, early.full, dirtyFolders)
        }
        flushDirtyIndexes(dirtyFolders)
    }

    private suspend fun applyPeerConfig(conn: Conn, config: ClusterConfig) {
        conn.peerConfig = config
        val ours = folders.values.filter { conn.peer in it.config.devices }.map { it.config.id }.toSet()
        val offered = config.folders.filter { !folders.containsKey(it.id) && it.stopReason == FolderStopReason.RUNNING }
        status_.update { it.copy(offeredFolders = if (offered.isEmpty()) it.offeredFolders - conn.peer else it.offeredFolders + (conn.peer to offered)) }
        // Folders no longer shared with this device, or gone: stop exchanging them.
        for (id in conn.senders.keys + conn.eligible) {
            if (id !in ours) {
                conn.eligible.remove(id)
                conn.senders.remove(id)?.cancel()
            }
        }
        for (run in folders.values) {
            val id = run.config.id
            if (id !in ours) continue
            val offer = config.folders.firstOrNull { it.id == id }
            val usable = !run.config.paused && offer != null && offer.stopReason == FolderStopReason.RUNNING
            val encrypted = run.config.type == FolderType.RECEIVE_ENCRYPTED || (offer != null &&
                (offer.type == FolderType.RECEIVE_ENCRYPTED || offer.devices.any { it.encryptionPasswordToken.isNotEmpty() }))
            run.shareError = if (encrypted) "encrypted folders are not supported" else null
            if (!usable || encrypted) {
                conn.eligible.remove(id)
                conn.senders.remove(id)?.cancel()
                continue
            }
            val remote = offer.devices.firstOrNull { it.id == conn.peer }
            val local = offer.devices.firstOrNull { it.id == me }
            var resetPeer = false
            val start = run.mutex.withLock {
                val stored = run.index.peer(conn.peer)
                if (remote != null && (stored == null || stored.indexId != remote.indexId)) {
                    // A new index from the peer: what we had of its old one is meaningless.
                    run.index.resetPeer(conn.peer, remote.indexId)
                    run.indexDirty = true
                    resetPeer = true
                }
                // The peer's own cursor, even when its ClusterConfig is older than what we sent since: sending rows
                // again is harmless, skipping some is not.
                local?.takeIf { it.indexId == run.index.indexId && it.maxSequence <= run.persisted.value }?.maxSequence ?: 0
            }
            if (resetPeer) saveIndex(run)
            conn.eligible += id
            val sessionScope = conn.scope ?: continue
            if (conn.senders[id]?.isActive != true) {
                conn.senders[id] = sessionScope.launch { sendIndexes(conn, run, start) }
            }
        }
        publish()
        folders.values.filter { it.config.id in ours }.forEach { it.queuePull() }
    }

    /** `indexHandler.sendIndexBatch`: a full Index first when starting from zero, then updates as we change. */
    private suspend fun sendIndexes(conn: Conn, run: FolderRun, start: Long) {
        var sent = start
        var initial = start == 0L
        try {
            while (true) {
                val limit = run.persisted.value
                val pending = run.mutex.withLock { run.index.localSince(sent).filter { it.sequence <= limit } }
                for (batch in batches(pending)) {
                    val last = batch.last().sequence
                    val message = if (initial) Index(run.config.id, batch, last) else IndexUpdate(run.config.id, batch, last, sent)
                    conn.connection.send(message)
                    trace?.invoke(conn.peer, message, true)
                    initial = false
                    sent = last
                }
                sent = maxOf(sent, limit)
                run.persisted.first { it > sent }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The connection's session notices and cleans up.
        }
    }

    private suspend fun onIndex(
        conn: Conn,
        folderId: String,
        files: List<FileInfo>,
        full: Boolean,
        dirtyFolders: MutableSet<FolderRun>,
    ) {
        val run = folders[folderId]
        if (run == null || conn.peer !in run.config.devices) {
            conn.connection.close("index for a folder that isn't shared")
            return
        }
        // Simultaneous dial with Syncthing: it may start sending indexes after receiving our ClusterConfig while its
        // own connection is still secondary (before promotion delivers its primary ClusterConfig). Buffer until then.
        if (conn.peerConfig == null && !run.config.paused) {
            conn.earlyIndexes.addLast(EarlyIndex(folderId, files, full))
            return
        }
        // Sent before the peer saw our pause (or a refusal): it sends again from our cursor when we resume.
        if (run.config.paused || folderId !in conn.eligible) return
        run.mutex.withLock {
            if (full) run.index.clearPeerFiles(conn.peer)
            run.index.mergePeer(conn.peer, files)
            run.indexDirty = true
        }
        dirtyFolders += run
    }

    /** `model.Request`: same checks, order and error codes. */
    private suspend fun serve(conn: Conn, request: Request) {
        val units = ((request.size.toLong() + MIB - 1) / MIB).toInt().coerceIn(1, UPLOAD_BUDGET_MIB)
        var held = 0
        try {
            uploadAcquire.withLock {
                repeat(units) {
                    uploadBudget.acquire()
                    held++
                }
            }
            val (code, data) = answer(conn, request)
            runCatching { conn.connection.send(Response(request.id, data, code)) }
        } finally {
            repeat(held) { uploadBudget.release() }
        }
    }

    private suspend fun answer(conn: Conn, request: Request): Pair<ErrorCode, ByteArray> {
        val none = ByteArray(0)
        if (request.size < 0 || request.offset < 0) return ErrorCode.INVALID_FILE to none
        val run = folders[request.folder] ?: return ErrorCode.GENERIC to none
        if (conn.peer !in run.config.devices || run.config.paused || request.folder !in conn.eligible) return ErrorCode.GENERIC to none
        val name = request.name
        if (Scanner.reserved(name) || run.ignores.isIgnored(name)) return ErrorCode.INVALID_FILE to none
        val root = run.config.io.root.toPath()
        val parts = name.split('/')
        for (i in 1 until parts.size) {
            if (Files.isSymbolicLink(root.resolve(parts.take(i).joinToString("/")))) return ErrorCode.NO_SUCH_FILE to none
        }
        val path = root.resolve(name)
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return ErrorCode.NO_SUCH_FILE to none
        val data = try {
            RandomAccessFile(path.toFile(), "r").use { file ->
                val buffer = ByteArray(request.size)
                file.seek(request.offset)
                var n = 0
                while (n < buffer.size) {
                    val read = file.read(buffer, n, buffer.size - n)
                    if (read < 0) break
                    n += read
                }
                if (n == buffer.size) buffer else buffer.copyOf(n)
            }
        } catch (_: IOException) {
            return ErrorCode.GENERIC to none
        }
        if (!sha256.get()!!.apply { reset() }.digest(data).contentEquals(request.hash)) {
            run.work.trySend(Work.Scan(listOf(name), null))
            return ErrorCode.NO_SUCH_FILE to none
        }
        return ErrorCode.NO_ERROR to data
    }

    // ---- status ----

    private suspend fun publish() {
        val folderStatus = folders.values.associate { run ->
            val counts = run.mutex.withLock {
                var needFiles = 0
                var needBytes = 0L
                for (global in run.index.neededFiles()) {
                    needFiles++
                    if (!global.deleted) needBytes += global.size
                }
                val live = run.index.localRecords().filter { !it.file.deleted && !it.isInvalid }
                listOf(needFiles.toLong(), needBytes, live.size.toLong(), live.sumOf { it.file.size })
            }
            run.config.id to FolderStatus(
                state = run.state,
                needFiles = counts[0].toInt(),
                needBytes = counts[1],
                localFiles = counts[2].toInt(),
                localBytes = counts[3],
                failed = run.failed,
                deferred = run.deferred,
                error = run.error ?: run.shareError,
                activePeers = connections.values.filter { it.senders[run.config.id]?.isActive == true }.map { it.peer }.toSet(),
            )
        }
        status_.update { s ->
            s.copy(
                connected = connections.values.filter { it.connection.closed.isActive }.associate { it.peer to it.connection.peerHello },
                folders = folderStatus,
            )
        }
    }

    companion object {
        const val CLIENT_NAME = "rikkihub"
        private const val MIB = 1L shl 20
        private const val UPLOAD_BUDGET_MIB = 64
        private const val MAX_PULL_ROUNDS = 10
        private const val MAX_COALESCED_INDEX_UPDATES = 64
        private const val MAX_BATCH_FILES = 1000
        private const val MAX_BATCH_BLOCKS = 5000
        private val RETRY_INTERVAL = 60.seconds
        private val RESCAN_INTERVAL = 60.minutes
        private val REQUEST_TIMEOUT = 60.seconds
        private val sha256 = object : ThreadLocal<MessageDigest>() {
            override fun initialValue(): MessageDigest = MessageDigest.getInstance("SHA-256")
        }

        /** `tcp://host:port`, `tcp4://`, `tcp6://`; Syncthing's default port when none is given. */
        fun parseAddress(address: String): InetSocketAddress? {
            val rest = Regex("^tcp[46]?://(.+)$").find(address)?.groupValues?.get(1)?.trimEnd('/') ?: return null
            val (host, port) = when {
                rest.startsWith("[") -> rest.substringAfter('[').substringBefore(']') to rest.substringAfter("]:", "22000")
                rest.count { it == ':' } == 1 -> rest.substringBefore(':') to rest.substringAfter(':')
                else -> rest to "22000"
            }
            if (host.isEmpty()) return null
            return InetSocketAddress(host, port.toIntOrNull() ?: return null)
        }

        /**
         * Index batches (`fileinfobatch.go`): at most 1000 files and 5000 blocks, except that a deletion may follow a
         * full batch so a rename's add and delete arrive together.
         */
        internal fun batches(files: List<FileInfo>): List<List<FileInfo>> {
            val out = ArrayList<List<FileInfo>>()
            var current = ArrayList<FileInfo>()
            var blocks = 0
            var previousWasDelete = false
            for (f in files) {
                val full = current.size >= MAX_BATCH_FILES || blocks >= MAX_BATCH_BLOCKS
                if (full && (!f.deleted || previousWasDelete)) {
                    out += current
                    current = ArrayList()
                    blocks = 0
                }
                current += f
                blocks += f.blocks.size
                previousWasDelete = f.deleted
            }
            if (current.isNotEmpty()) out += current
            return out
        }
    }
}
