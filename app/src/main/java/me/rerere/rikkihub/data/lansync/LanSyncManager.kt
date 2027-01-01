package me.rerere.rikkihub.data.lansync

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.FileObserver
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import me.rerere.lansync.DeviceId
import me.rerere.lansync.FolderType
import me.rerere.lansync.Identity
import me.rerere.lansync.LocalDiscovery
import me.rerere.lansync.SyncEngine
import me.rerere.rikkihub.BuildConfig
import me.rerere.rikkihub.LAN_SYNC_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.db.dao.LanSyncDAO
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.LanSyncDeviceEntity
import me.rerere.rikkihub.data.db.entity.LanSyncFolderEntity
import me.rerere.rikkihub.data.db.entity.LanSyncMetaEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.service.LanSyncForegroundService
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.LanSyncVersions
import me.rerere.workspace.WorkspaceChange
import me.rerere.workspace.WorkspaceChanges
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.lanSyncFolderIo
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private const val TAG = "LanSync"

/**
 * LAN sync on the phone: feeds the paired devices and shared workspaces from Room to a [SyncEngine], and runs that
 * engine only while something needs it — an "auto" folder on Wi-Fi or Ethernet, a sync session ("scheduled" and
 * "manual" folders, or "sync now"), or a screen that wants to see nearby devices. Local changes reach the engine through
 * [WorkspaceChanges] (2 s debounce) and inotify (5 s); "scheduled" folders get a periodic [LanSyncWorker].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LanSyncManager(
    private val context: Context,
    private val dao: LanSyncDAO,
    private val workspaceDao: WorkspaceDAO,
    private val workspaceManager: WorkspaceManager,
    private val appScope: CoroutineScope,
    private val identityStore: LanSyncIdentityStore = LanSyncIdentityStore(File(context.noBackupFilesDir, "lan_sync/identity.bin")),
    private val indexRoot: File = File(context.noBackupFilesDir, "lan_sync/folders"),
) {
    enum class SyncMode(val id: String) { AUTO("auto"), SCHEDULED("scheduled"), MANUAL("manual") }

    enum class SyncNowResult { COMPLETE, SCANNED, NO_PEER, TIMEOUT, DISABLED, BUSY }

    data class PendingFolder(val deviceId: String, val deviceName: String, val folderId: String, val label: String)

    data class State(
        val deviceId: String? = null,
        val settings: LanSyncMetaEntity? = null,
        val devices: List<LanSyncDeviceEntity> = emptyList(),
        val folders: List<LanSyncFolderEntity> = emptyList(),
        val running: Boolean = false,
        val onLocalNetwork: Boolean = false,
        val missingPermission: Boolean = false,
        val engine: SyncEngine.Status = SyncEngine.Status(),
        val pendingDevices: Map<String, String> = emptyMap(),
        val pendingFolders: List<PendingFolder> = emptyList(),
        /** Folders in a sync session right now. */
        val syncing: Set<String> = emptySet(),
        /** Auto folders with more directories than inotify may watch: changes from outside the App wait for the hourly rescan. */
        val watchLimited: Set<String> = emptySet(),
    ) {
        fun folderFor(workspaceId: String) = folders.firstOrNull { it.workspaceId == workspaceId }
    }

    /** What the engine is configured from; [LanSyncFolderEntity.lastSyncedAt] left out so recording it changes nothing. */
    private data class Spec(
        val meta: LanSyncMetaEntity?,
        val devices: List<LanSyncDeviceEntity>,
        val folders: List<FolderSpec>,
    )

    private data class FolderSpec(
        val folder: LanSyncFolderEntity,
        val root: String,
        val remoteEnabled: Boolean,
        val inSession: Boolean,
    ) {
        val id get() = folder.folderId
        val paused get() = folder.paused || remoteEnabled || (folder.syncMode != SyncMode.AUTO.id && !inSession)
        val auto get() = folder.syncMode == SyncMode.AUTO.id && !folder.paused && !remoteEnabled
    }

    private data class RawData(
        val meta: LanSyncMetaEntity?,
        val devices: List<LanSyncDeviceEntity>,
        val folders: List<LanSyncFolderEntity>,
        val workspaces: List<WorkspaceEntity>,
    )

    private val identity = MutableStateFlow<Identity?>(null)
    private val identityMutex = Mutex()
    private val started = AtomicBoolean(false)
    private val workspaceObserverRegistered = AtomicBoolean(false)
    private val initialized = CompletableDeferred<Unit>()
    private val onLocalNetwork = MutableStateFlow(false)
    private val sessions = MutableStateFlow<Set<String>>(emptySet())
    private val holds = MutableStateFlow(0)
    private val engine = MutableStateFlow<SyncEngine?>(null)
    private val configuredSpec = MutableStateFlow<Pair<SyncEngine, Spec>?>(null)
    private val engineStatus = MutableStateFlow(SyncEngine.Status())
    private val ignoredDevices = MutableStateFlow<Set<String>>(emptySet())
    private val ignoredFolders = MutableStateFlow<Set<String>>(emptySet())
    private val watchLimited = MutableStateFlow<Set<String>>(emptySet())

    /** FILES directory (absolute, with trailing slash) → folder ID, for routing [WorkspaceChanges]. */
    @Volatile
    private var roots: Map<String, String> = emptyMap()
    @Volatile
    private var rootsReady: Boolean = false
    private val workspaceChangeVersion = AtomicLong(0L)
    private val touched = ConcurrentHashMap<String, MutableSet<String>>()
    private val kicks = Channel<Pair<String, Long>>(Channel.UNLIMITED)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val metaFlow: StateFlow<LanSyncMetaEntity?> = dao.observeMeta()
        .distinctUntilChanged()
        .stateIn(appScope, SharingStarted.Lazily, null)

    /**
     * Only subscribe to devices, folders and workspaceDao when LAN sync is enabled, a UI/Web
     * observer is attached, a hold is active, or a sync session is running.
     */
    private val detailsNeeded: Flow<Boolean> = combine(
        metaFlow,
        holds,
        sessions,
        _state.subscriptionCount,
    ) { meta, activeHolds, activeSessions, subscribers ->
        meta?.enabled == true || activeHolds > 0 || activeSessions.isNotEmpty() || subscribers > 0
    }.distinctUntilChanged()

    private val rawDataFlow: Flow<RawData> = detailsNeeded.flatMapLatest { active ->
        if (!active) {
            metaFlow.map { meta -> RawData(meta, emptyList(), emptyList(), emptyList()) }
        } else {
            combine(
                metaFlow,
                dao.observeDevices(),
                dao.observeFolders(),
                workspaceDao.listFlow(),
            ) { meta, devices, folders, workspaces ->
                RawData(meta, devices, folders, workspaces)
            }
        }
    }.distinctUntilChanged()

    private val rawData = MutableStateFlow<RawData?>(null)
    private val spec = MutableStateFlow<Spec?>(null)

    /** [state] with the stored rows read now, for callers that must see their own write (Web). */
    suspend fun freshState(): State {
        val current = state.value
        val id = current.deviceId ?: if (started.get()) ensureIdentity().deviceId.toString() else null
        return current.copy(
            deviceId = id,
            settings = dao.getMeta(),
            devices = dao.getDevices(),
            folders = dao.getFolders(),
        )
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        if (workspaceObserverRegistered.compareAndSet(false, true)) {
            WorkspaceChanges.addObserver(::onWorkspaceChange)
        }
        appScope.launch(Dispatchers.IO) {
            try {
                ensureIdentity()
                if (indexRoot.isDirectory) {
                    cleanupIndexes(dao.getFolders().map { it.folderId }.toSet())
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.e(TAG, "LAN sync startup identity initialization failed", e)
            } finally {
                initialized.complete(Unit)
            }
            // Single shared raw Room stream feeding both `spec` (stripping lastSyncedAt) and `state` (keeping real lastSyncedAt).
            launch { rawDataFlow.collect { rawData.value = it } }
            launch {
                combine(rawData.filterNotNull(), sessions) { raw, activeSessions ->
                    val byId = raw.workspaces.associateBy { it.id }
                    Spec(
                        meta = raw.meta,
                        devices = raw.devices,
                        folders = raw.folders.mapNotNull { folder ->
                            val ws: WorkspaceEntity = byId[folder.workspaceId] ?: return@mapNotNull null
                            FolderSpec(folder.copy(lastSyncedAt = null), ws.root, ws.remoteEnabled, folder.folderId in activeSessions)
                        },
                    )
                }.distinctUntilChanged().collect { spec.value = it }
            }
            launch {
                combine(
                    combine(identity, rawData) { id, raw -> id to raw },
                    combine(engine, engineStatus, onLocalNetwork, sessions, watchLimited) { e, status, lan, activeSessions, limited ->
                        State(running = e != null, engine = status, onLocalNetwork = lan, syncing = activeSessions, watchLimited = limited)
                    },
                    ignoredDevices,
                    ignoredFolders,
                ) { (id, raw), live, ignoredDevices, ignoredFolders ->
                    val folders = raw?.folders.orEmpty()
                    val devices = raw?.devices.orEmpty()
                    val shared = folders.map { it.folderId }.toSet()
                    State(
                        deviceId = id?.deviceId?.toString(),
                        settings = raw?.meta,
                        devices = devices,
                        folders = folders,
                        running = live.running,
                        engine = live.engine,
                        onLocalNetwork = live.onLocalNetwork,
                        missingPermission = !hasPermission(),
                        syncing = live.syncing,
                        watchLimited = live.watchLimited,
                        pendingDevices = live.engine.unknownDevices.mapKeys { it.key.toString() }.filterKeys { it !in ignoredDevices },
                        pendingFolders = live.engine.offeredFolders.flatMap { (device, offered) ->
                            val name = live.engine.connected[device]?.deviceName
                                ?: devices.firstOrNull { it.deviceId == device.toString() }?.name.orEmpty()
                            offered.filter { it.id !in shared && "$device/${it.id}" !in ignoredFolders }
                                .map { PendingFolder(device.toString(), name, it.id, it.label) }
                        },
                    )
                }.collect { _state.value = it }
            }
            launch {
                detailsNeeded.collectLatestSafely { active ->
                    if (active) watchNetworkUntilCancelled() else onLocalNetwork.value = false
                }
            }
            launch { pauseRemoteWorkspaces() }
            launch { scheduleWorkers() }
            launch { keepAliveService() }
            combine(identity.filterNotNull(), spec.filterNotNull(), onLocalNetwork, holds) { id, s, lan, h ->
                val meta = s.meta?.takeIf { it.enabled && hasPermission() }
                val wanted = meta != null && (s.folders.any { it.inSession } || lan && (h > 0 || s.folders.any { it.auto }))
                if (wanted) id to meta.deviceName.ifBlank { Build.MODEL } else null
            }.distinctUntilChanged().collectLatestSafely { wanted ->
                if (wanted != null) runEngine(wanted.first, wanted.second)
            }
        }
    }

    // ---- settings and pairing (App and Web) ----

    suspend fun setEnabled(enabled: Boolean) {
        if (enabled) pauseRemoteWorkspacesNow()
        updateMeta { it.copy(enabled = enabled) }
    }

    suspend fun setKeepAlive(keepAlive: Boolean) {
        updateMeta { it.copy(keepAlive = keepAlive) }
    }

    suspend fun setDeviceName(name: String) {
        updateMeta { it.copy(deviceName = name.trim()) }
    }

    /** Pairs [deviceId] (or renames it, changes its addresses); throws IllegalArgumentException for a malformed ID. */
    suspend fun saveDevice(deviceId: String, name: String, addresses: List<String> = listOf("dynamic")) {
        val id = DeviceId.parse(deviceId).toString()
        val localId = identity.value?.deviceId?.toString()
            ?: if (started.get()) ensureIdentity().deviceId.toString() else dao.getMeta()?.localDeviceId
        require(id != localId) { "This is this phone's own device ID" }
        val existing = dao.getDevice(id)
        dao.upsertDevice(
            LanSyncDeviceEntity(
                deviceId = id,
                name = name.trim().ifEmpty { existing?.name ?: id.take(7) },
                addresses = encode(addresses.map(String::trim).filter(String::isNotEmpty).ifEmpty { listOf("dynamic") }),
                paused = existing?.paused ?: false,
                createdAt = existing?.createdAt ?: System.currentTimeMillis(),
            ),
        )
    }

    suspend fun setDevicePaused(deviceId: String, paused: Boolean) {
        dao.getDevice(deviceId)?.let { dao.upsertDevice(it.copy(paused = paused)) }
    }

    /** Unpairs a device: it also leaves every folder it shared. */
    suspend fun removeDevice(deviceId: String) {
        for (folder in dao.getFolders()) {
            val devices = decode(folder.deviceIds)
            if (deviceId in devices) dao.upsertFolder(folder.copy(deviceIds = encode(devices - deviceId)))
        }
        dao.deleteDevice(deviceId)
    }

    fun ignoreDevice(deviceId: String) = ignoredDevices.update { it + deviceId }

    fun ignoreFolder(deviceId: String, folderId: String) = ignoredFolders.update { it + "$deviceId/$folderId" }

    /** Shares a local workspace (a new folder ID, no devices yet); returns the folder. */
    suspend fun shareWorkspace(workspaceId: String): LanSyncFolderEntity {
        dao.getFolderByWorkspace(workspaceId)?.let { return it }
        val ws = workspaceDao.getById(workspaceId) ?: error("Workspace not found: $workspaceId")
        require(!ws.remoteEnabled) { "A PC-bound workspace can't be shared over LAN sync" }
        val folder = LanSyncFolderEntity(folderId = newFolderId(), workspaceId = workspaceId, label = ws.name, createdAt = System.currentTimeMillis())
        dao.upsertFolder(folder)
        return folder
    }

    /** Accepts a folder a paired device offered into local workspace [workspaceId] (which shares nothing yet). */
    suspend fun acceptFolder(deviceId: String, folderId: String, label: String, workspaceId: String) {
        require(dao.getFolderByWorkspace(workspaceId) == null) { "This workspace already syncs another folder" }
        val ws = workspaceDao.getById(workspaceId) ?: error("Workspace not found: $workspaceId")
        require(!ws.remoteEnabled) { "A PC-bound workspace can't be shared over LAN sync" }
        dao.upsertFolder(
            LanSyncFolderEntity(
                folderId = folderId,
                workspaceId = workspaceId,
                label = label.ifBlank { ws.name },
                deviceIds = encode(listOf(DeviceId.parse(deviceId).toString())),
                createdAt = System.currentTimeMillis(),
            ),
        )
    }

    /** Changes a shared workspace's folder (devices, type, mode, interval, paused). */
    suspend fun updateFolder(workspaceId: String, change: (LanSyncFolderEntity) -> LanSyncFolderEntity) {
        pauseRemoteWorkspacesNow()
        val folder = dao.getFolderByWorkspace(workspaceId) ?: return
        val next = change(folder).copy(folderId = folder.folderId, workspaceId = folder.workspaceId, createdAt = folder.createdAt)
        require(next.syncIntervalMinutes in INTERVALS) { "Unsupported interval: ${next.syncIntervalMinutes}" }
        require(SyncMode.entries.any { it.id == next.syncMode }) { "Unsupported mode: ${next.syncMode}" }
        require(next.type in TYPES) { "Unsupported folder type: ${next.type}" }
        dao.upsertFolder(next)
    }

    /** Stops sharing a workspace: peers get a ClusterConfig without it; its index goes, its files stay. */
    suspend fun unshareWorkspace(workspaceId: String) {
        dao.getFolderByWorkspace(workspaceId)?.let { dao.deleteFolder(it.folderId) }
    }

    /** Shares the workspace's folder with paired device [deviceId], or stops sharing it with that device. */
    suspend fun setFolderDevice(workspaceId: String, deviceId: String, shared: Boolean) {
        val folder = dao.getFolderByWorkspace(workspaceId) ?: return
        val devices = decode(folder.deviceIds)
        val next = if (shared) (devices + deviceId).distinct() else devices - deviceId
        if (next != devices) dao.upsertFolder(folder.copy(deviceIds = encode(next)))
    }

    fun devicesOf(folder: LanSyncFolderEntity): List<String> = decode(folder.deviceIds)

    suspend fun hasIgnoreFile(workspaceId: String): Boolean = withContext(Dispatchers.IO) {
        val ws = workspaceDao.getById(workspaceId) ?: return@withContext false
        java.io.File(workspaceManager.filesDir(ws.root), ".stignore").isFile
    }

    fun addressesOf(device: LanSyncDeviceEntity): List<String> = decode(device.addresses)

    /** Keeps the engine running (on Wi-Fi) while a screen shows nearby devices and pairing requests. */
    fun hold(): AutoCloseable {
        holds.update { it + 1 }
        return AutoCloseable { holds.update { it - 1 } }
    }

    /**
     * "Sync now": an auto folder whose engine runs rescans and sends what changed; otherwise one sync session with its
     * devices (the engine starts for it, whatever the network, and stops after unless something else needs it).
     */
    suspend fun syncNow(workspaceId: String): SyncNowResult {
        val folder = dao.getFolderByWorkspace(workspaceId) ?: return SyncNowResult.DISABLED
        val ws = workspaceDao.getById(workspaceId) ?: return SyncNowResult.DISABLED
        val isAuto = folder.syncMode == SyncMode.AUTO.id && !folder.paused && !ws.remoteEnabled
        if (isAuto) {
            val running = engine.value?.takeIf { !it.isStopped }
            if (running != null && running.scan(folder.folderId)) {
                return SyncNowResult.SCANNED
            }
        }
        return runSession(folder.folderId)
    }

    /** One sync session of [folderId] ([LanSyncWorker], "sync now"); records [LanSyncFolderEntity.lastSyncedAt] when complete. */
    suspend fun runSession(folderId: String): SyncNowResult {
        start()
        initialized.await()
        ensureIdentity()
        pauseRemoteWorkspacesNow()
        val initialFolder = dao.getFolder(folderId) ?: return SyncNowResult.DISABLED
        val initialMeta = dao.getMeta()
        val initialWs = workspaceDao.getById(initialFolder.workspaceId)
        if (initialMeta?.enabled != true || initialFolder.paused || initialWs == null || initialWs.remoteEnabled || !hasPermission()) {
            return SyncNowResult.DISABLED
        }
        var mine = false
        sessions.update { if (folderId in it) it else it.plus(folderId).also { mine = true } }
        if (!mine) return SyncNowResult.BUSY
        try {
            val acquireDeadline = TimeSource.Monotonic.markNow() + 30.seconds
            repeat(4) {
                val folder = dao.getFolder(folderId) ?: return SyncNowResult.DISABLED
                val meta = dao.getMeta()
                val ws = workspaceDao.getById(folder.workspaceId)
                if (meta?.enabled != true || folder.paused || ws == null || ws.remoteEnabled || !hasPermission()) {
                    return SyncNowResult.DISABLED
                }
                val expectedActiveDevices = decode(folder.deviceIds).toSet() intersect
                    dao.getDevices().filter { !it.paused }.map { it.deviceId }.toSet()
                val wait = (acquireDeadline - TimeSource.Monotonic.markNow()).coerceAtLeast(Duration.ZERO)
                val e = withTimeoutOrNull(wait) {
                    configuredSpec.first { pair ->
                        pair != null &&
                            pair.first === engine.value &&
                            !pair.first.isStopped &&
                            pair.second.meta?.enabled == true &&
                            expectedActiveDevices.all { id -> pair.second.devices.any { !it.paused && it.deviceId == id } } &&
                            pair.second.folders.any { f ->
                                f.id == folderId &&
                                    f.inSession &&
                                    !f.paused &&
                                    f.folder.deviceIds == folder.deviceIds &&
                                    f.folder.type == folder.type &&
                                    f.folder.syncMode == folder.syncMode
                            }
                    }?.first
                } ?: return SyncNowResult.NO_PEER
                when (e.syncSession(folderId)) {
                    SyncEngine.SessionResult.COMPLETE -> {
                        dao.setLastSynced(folderId, System.currentTimeMillis())
                        return SyncNowResult.COMPLETE
                    }
                    SyncEngine.SessionResult.NO_PEER -> return SyncNowResult.NO_PEER
                    SyncEngine.SessionResult.TIMEOUT -> return SyncNowResult.TIMEOUT
                    SyncEngine.SessionResult.STOPPED -> Unit
                }
            }
            return SyncNowResult.NO_PEER
        } finally {
            sessions.update { it - folderId }
        }
    }

    /** Conflict copies in a workspace's FILES directory, as workspace paths. */
    suspend fun conflicts(workspaceId: String): List<String> = withContext(Dispatchers.IO) {
        val ws = workspaceDao.getById(workspaceId) ?: return@withContext emptyList()
        val files = workspaceManager.filesDir(ws.root)
        files.walkTopDown().onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }
            .filter { it.isFile && LanSyncVersions.conflictOriginal(it.name) != null }
            .map { it.relativeTo(files).invariantSeparatorsPath }.sorted().toList()
    }

    suspend fun versions(workspaceId: String): List<LanSyncVersions.Version> = withContext(Dispatchers.IO) {
        val ws = workspaceDao.getById(workspaceId) ?: return@withContext emptyList()
        LanSyncVersions.list(versionsDir(ws.root))
    }

    suspend fun withVersionContent(
        workspaceId: String,
        name: String,
        send: suspend (version: LanSyncVersions.Version, input: InputStream, revision: String) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val ws = workspaceDao.getById(workspaceId) ?: error("Workspace not found: $workspaceId")
        val (version, stream) = LanSyncVersions.open(workspaceManager.filesDir(ws.root), versionsDir(ws.root), name)
        stream.use { input ->
            // Pin the same file across a concurrent sync or prune, without holding the workspace lock for a download.
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
            input.channel.position(0)
            send(version, input, digest.digest().toHexString())
        }
    }

    suspend fun resolve(
        workspaceId: String,
        action: LanSyncVersions.Action,
        name: String,
        expectedRevision: String?,
        sourceRevision: String?,
    ): LanSyncVersions.Resolution = withContext(Dispatchers.IO) {
        val ws = workspaceDao.getById(workspaceId) ?: error("Workspace not found: $workspaceId")
        LanSyncVersions.resolve(workspaceManager.filesDir(ws.root), versionsDir(ws.root), action, name, expectedRevision, sourceRevision)
    }

    suspend fun restoreVersion(workspaceId: String, name: String) = withContext(Dispatchers.IO) {
        val ws = workspaceDao.getById(workspaceId) ?: error("Workspace not found: $workspaceId")
        LanSyncVersions.restore(workspaceManager.filesDir(ws.root), versionsDir(ws.root), name)
    }

    // ---- engine ----

    private suspend fun runEngine(identity: Identity, deviceName: String) {
        val e = SyncEngine(identity, deviceName, "v${BuildConfig.VERSION_NAME}", discovery = LocalDiscovery(identity.deviceId))
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        val multicast = runCatching { wifi?.createMulticastLock("rikkihub-lansync")?.apply { setReferenceCounted(false); acquire() } }.getOrNull()
        touched.clear()
        engine.value = e
        try {
            coroutineScope {
                launch {
                    spec.filterNotNull().conflate().collect { s ->
                        try {
                            configure(e, s)
                            configuredSpec.value = e to s
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (ex: Exception) {
                            Log.e(TAG, "LAN sync configure failed", ex)
                        }
                    }
                }
                launch { e.status.collect { engineStatus.value = it } }
                launch { debouncedScans(e) }
                launch { watchTrees() }
                launch {
                    while (true) {
                        pruneVersions()
                        delay(6.hours)
                    }
                }
                e.run()
            }
        } finally {
            rootsReady = false
            roots = emptyMap()
            touched.clear()
            while (kicks.tryReceive().isSuccess) Unit
            engine.compareAndSet(e, null)
            configuredSpec.update { if (it?.first === e) null else it }
            engineStatus.value = SyncEngine.Status()
            watchLimited.value = emptySet()
            runCatching { multicast?.release() }
        }
    }

    private suspend fun configure(e: SyncEngine, spec: Spec) {
        val versionBefore = workspaceChangeVersion.get()
        val devices = spec.devices.filter { !it.paused }.mapNotNull { d ->
            runCatching { SyncEngine.DeviceConfig(DeviceId.parse(d.deviceId), d.name, decode(d.addresses)) }.getOrNull()
        }
        val known = devices.map { it.id }.toSet()
        val folders = spec.folders.map { f ->
            val dir = workspaceManager.workspaceDir(f.root)
            val files = workspaceManager.filesDir(f.root)
            val tmp = File(dir, "sync-tmp").apply { mkdirs() }
            SyncEngine.FolderConfig(
                id = f.id,
                label = f.folder.label,
                type = folderType(f.folder.type),
                devices = decode(f.folder.deviceIds).mapNotNull { runCatching { DeviceId.parse(it) }.getOrNull() }.filter { it in known }.toSet(),
                paused = f.paused,
                io = lanSyncFolderIo(
                    filesDir = files,
                    tempDir = tmp,
                    versionsDir = versionsDir(f.root),
                    canApplyNow = { files.usableSpace >= MIN_FREE_BYTES },
                ),
                indexDir = File(indexRoot, f.id),
            )
        }
        roots = spec.folders.associate { workspaceManager.filesDir(it.root).absolutePath + "/" to it.id }
        rootsReady = true
        e.configure(devices, folders)
        cleanupIndexes(spec.folders.map { it.id }.toSet())
        // Close any gap between changes observed before `rootsReady` and the initial configure scan.
        var observedVersion = versionBefore
        var attempts = 0
        while (workspaceChangeVersion.get() != observedVersion && attempts < 3) {
            observedVersion = workspaceChangeVersion.get()
            attempts++
            for (f in spec.folders) {
                if (f.auto) runCatching { e.scan(f.id, null) }
            }
        }
    }

    /** Index directories of folders no longer shared (unshared, workspace deleted, backup restored elsewhere). */
    private fun cleanupIndexes(keep: Set<String>) {
        indexRoot.listFiles()?.filter { it.name !in keep }?.forEach { it.deleteRecursively() }
    }

    private fun pruneVersions() {
        val now = System.currentTimeMillis()
        for (f in spec.value?.folders.orEmpty()) {
            runCatching { LanSyncVersions.prune(versionsDir(f.root), now) }
        }
    }

    private fun versionsDir(root: String) = File(workspaceManager.workspaceDir(root), "sync-versions")

    // ---- local changes ----

    /** Runs inside the writer's storage-root lock: only records the path. */
    private fun onWorkspaceChange(change: WorkspaceChange) {
        when (change) {
            is WorkspaceChange.Written -> touch(change.file, APP_DEBOUNCE_MS)
            is WorkspaceChange.Created -> touch(change.file, APP_DEBOUNCE_MS)
            is WorkspaceChange.Delete -> touch(change.file, APP_DEBOUNCE_MS)
            is WorkspaceChange.Moved -> {
                touch(change.from, APP_DEBOUNCE_MS)
                touch(change.to, APP_DEBOUNCE_MS)
            }
            is WorkspaceChange.Overwrite, is WorkspaceChange.Moving -> Unit
        }
    }

    private fun touch(file: File, debounceMs: Long) {
        workspaceChangeVersion.incrementAndGet()
        if (engine.value == null || !rootsReady) return
        val path = file.absolutePath
        val (root, folderId) = roots.entries.firstOrNull { path.startsWith(it.key) } ?: return
        touched.getOrPut(folderId) { ConcurrentHashMap.newKeySet() }.add(path.removePrefix(root))
        kicks.trySend(folderId to debounceMs)
    }

    /** Scans a folder's touched paths once it has been quiet for the debounce time. */
    private suspend fun debouncedScans(e: SyncEngine) = coroutineScope {
        val due = HashMap<String, Long>()
        while (true) {
            val next = due.values.minOrNull()
            val kick = if (next == null) kicks.receive() else select<Pair<String, Long>?> {
                kicks.onReceive { it }
                onTimeout((next - System.currentTimeMillis()).coerceAtLeast(0).milliseconds) { null }
            }
            if (kick != null) due[kick.first] = System.currentTimeMillis() + kick.second
            val now = System.currentTimeMillis()
            for (folderId in due.filterValues { it <= now }.keys) {
                due.remove(folderId)
                val paths = touched.remove(folderId)?.toList() ?: continue
                if (spec.value?.folders?.firstOrNull { it.id == folderId }?.auto != true) continue
                launch { runCatching { e.scan(folderId, paths.takeIf { it.size <= MAX_TARGETED_PATHS }) } }
            }
        }
    }

    /** inotify on every directory of each auto folder, for changes from outside the App (terminal, CLI, other apps). */
    private suspend fun watchTrees() {
        spec.filterNotNull().map { s -> s.folders.filter { it.auto }.associate { it.id to workspaceManager.filesDir(it.root) } }
            .distinctUntilChanged()
            .collectLatestSafely { folders ->
                val watchers = folders.map { (id, root) -> TreeWatcher(id, root) }
                try {
                    watchLimited.value = watchers.filterNot { it.start() }.map { it.folderId }.toSet()
                    awaitCancellation()
                } finally {
                    watchers.forEach { it.stop() }
                }
            }
    }

    private inner class TreeWatcher(val folderId: String, private val root: File) {
        private val observers = ConcurrentHashMap<String, FileObserver>()

        /** False (and nothing watched) when the tree has more directories than [MAX_WATCHED_DIRS]. */
        fun start(): Boolean {
            val dirs = root.walkTopDown().onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }.filter { it.isDirectory }.take(MAX_WATCHED_DIRS + 1).toList()
            if (dirs.size > MAX_WATCHED_DIRS) return false
            dirs.forEach(::watch)
            return true
        }

        fun stop() {
            observers.values.forEach { it.stopWatching() }
            observers.clear()
        }

        @Suppress("DEPRECATION")
        private fun watch(dir: File) {
            if (observers.size >= MAX_WATCHED_DIRS) {
                watchLimited.update { it + folderId }
                return
            }
            val observer = object : FileObserver(dir.absolutePath, EVENTS) {
                override fun onEvent(event: Int, path: String?) {
                    if (event and (DELETE_SELF or MOVE_SELF) != 0) {
                        observers.remove(dir.absolutePath)?.stopWatching()
                        return
                    }
                    val target = if (path == null) dir else File(dir, path)
                    if (event and (CREATE or MOVED_TO) != 0 && target.isDirectory && !java.nio.file.Files.isSymbolicLink(target.toPath())) {
                        val remaining = (MAX_WATCHED_DIRS - observers.size + 1).coerceAtLeast(1)
                        target.walkTopDown()
                            .onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }
                            .filter { it.isDirectory }
                            .take(remaining)
                            .forEach(::watch)
                    }
                    touch(target, WATCH_DEBOUNCE_MS)
                }
            }
            observers.put(dir.absolutePath, observer)?.stopWatching()
            observer.startWatching()
        }
    }

    // ---- lifecycle helpers ----

    private suspend fun ensureIdentity(): Identity {
        identity.value?.let { return it }
        return identityMutex.withLock {
            identity.value?.let { return it }
            checkIdentity().also { identity.value = it }
        }
    }

    /** A backup restored onto another install brings pairings for an identity that isn't here: start over. */
    private suspend fun checkIdentity(): Identity {
        val stored = identityStore.load()
        val meta = dao.getMeta()
        val identity = stored ?: identityStore.create()
        val id = identity.deviceId.toString()
        when {
            meta == null -> dao.upsertMeta(LanSyncMetaEntity(localDeviceId = id))
            meta.localDeviceId != id -> {
                dao.resetForIdentity(meta.copy(localDeviceId = id))
                cleanupIndexes(emptySet())
                notifyRepairNeeded()
            }
        }
        return identity
    }

    @SuppressLint("MissingPermission")
    private fun notifyRepairNeeded() {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val notification = NotificationCompat.Builder(context, LAN_SYNC_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rikkihub)
            .setContentTitle(context.getString(R.string.lan_sync_title))
            .setContentText(context.getString(R.string.lan_sync_repair_needed))
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(REPAIR_NOTIFICATION_ID, notification) }
    }

    private suspend fun watchNetworkUntilCancelled() {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val networks = ConcurrentHashMap.newKeySet<Network>()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                networks += network
                onLocalNetwork.value = true
            }

            override fun onLost(network: Network) {
                networks -= network
                onLocalNetwork.value = networks.isNotEmpty()
            }
        }
        val registered = runCatching { cm.registerNetworkCallback(request, callback) }
            .onFailure { Log.w(TAG, "Unable to watch the network", it) }
            .isSuccess
        if (!registered) return
        try {
            awaitCancellation()
        } finally {
            runCatching { cm.unregisterNetworkCallback(callback) }
            onLocalNetwork.value = false
        }
    }

    /** Actively re-checks remote workspaces before enabling or starting a sync session. */
    private suspend fun pauseRemoteWorkspacesNow() {
        for (folder in dao.getFolders()) {
            if (folder.paused) continue
            val ws = workspaceDao.getById(folder.workspaceId) ?: continue
            if (ws.remoteEnabled) dao.pauseWorkspace(folder.workspaceId)
        }
    }

    /** A workspace bound to a PC again stops syncing until the user turns it back on. */
    private suspend fun pauseRemoteWorkspaces() {
        spec.filterNotNull().collect { s ->
            s.folders.filter { it.remoteEnabled && !it.folder.paused }.forEach { dao.pauseWorkspace(it.folder.workspaceId) }
        }
    }

    private suspend fun scheduleWorkers() {
        val work = WorkManager.getInstance(context)
        spec.filterNotNull().map { s ->
            if (s.meta?.enabled != true) emptyMap()
            else s.folders.filter { it.folder.syncMode == SyncMode.SCHEDULED.id && !it.folder.paused && !it.remoteEnabled }
                .associate { it.id to it.folder.syncIntervalMinutes }
        }.distinctUntilChanged().collect { scheduled ->
            for ((folderId, minutes) in scheduled) {
                val request = PeriodicWorkRequestBuilder<LanSyncWorker>(minutes.toLong(), TimeUnit.MINUTES)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
                    .setInputData(workDataOf(LanSyncWorker.KEY_FOLDER to folderId))
                    .addTag(WORK_TAG)
                    .addTag(workName(folderId))
                    .build()
                work.enqueueUniquePeriodicWork(workName(folderId), ExistingPeriodicWorkPolicy.UPDATE, request)
            }
            work.getWorkInfosByTagFlow(WORK_TAG).first()
                .flatMap { info -> info.tags.filter { it.startsWith(WORK_PREFIX) } }
                .map { it.removePrefix(WORK_PREFIX) }
                .filter { it !in scheduled }
                .forEach { work.cancelUniqueWork(workName(it)) }
        }
    }

    /** "Keep syncing in the background": a foreground service while auto folders run. */
    private suspend fun keepAliveService() {
        spec.filterNotNull().map { s -> s.meta?.enabled == true && s.meta.keepAlive && s.folders.any { it.auto } }
            .distinctUntilChanged()
            .collect { keep -> if (keep) LanSyncForegroundService.start(context) else LanSyncForegroundService.stop(context) }
    }

    private suspend fun updateMeta(change: (LanSyncMetaEntity) -> LanSyncMetaEntity) {
        val meta = dao.getMeta() ?: LanSyncMetaEntity(localDeviceId = ensureIdentity().deviceId.toString())
        dao.upsertMeta(change(meta))
    }

    private fun hasPermission() = Build.VERSION.SDK_INT < 37 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    /** collectLatest whose failures are logged instead of ending the collection. */
    private suspend fun <T> Flow<T>.collectLatestSafely(block: suspend (T) -> Unit) =
        collectLatest { value ->
            try {
                block(value)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "LAN sync step failed", e)
            }
        }

    companion object {
        val INTERVALS = listOf(15, 30, 60, 180, 720, 1440)
        val TYPES = listOf("send_receive", "send_only", "receive_only")

        private const val APP_DEBOUNCE_MS = 2_000L
        private const val WATCH_DEBOUNCE_MS = 5_000L
        private const val MAX_WATCHED_DIRS = 4096
        private const val MAX_TARGETED_PATHS = 1000
        private const val MIN_FREE_BYTES = 200L * 1024 * 1024
        private const val REPAIR_NOTIFICATION_ID = 2008
        private const val WORK_TAG = "lansync"
        private const val WORK_PREFIX = "lansync-folder:"
        @Suppress("DEPRECATION")
        private val EVENTS = FileObserver.CLOSE_WRITE or FileObserver.MOVED_FROM or FileObserver.MOVED_TO or
            FileObserver.CREATE or FileObserver.DELETE or FileObserver.ATTRIB or FileObserver.DELETE_SELF or FileObserver.MOVE_SELF

        private fun workName(folderId: String) = "$WORK_PREFIX$folderId"

        private fun folderType(type: String) = when (type) {
            "send_only" -> FolderType.SEND_ONLY
            "receive_only" -> FolderType.RECEIVE_ONLY
            else -> FolderType.SEND_RECEIVE
        }

        private fun newFolderId(): String {
            val alphabet = "abcdefghijklmnopqrstuvwxyz234567"
            val random = java.security.SecureRandom()
            fun part() = (1..5).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
            return "${part()}-${part()}"
        }

        private val stringList = ListSerializer(String.serializer())
        private fun encode(list: List<String>) = JsonInstant.encodeToString(stringList, list)
        private fun decode(json: String): List<String> = runCatching { JsonInstant.decodeFromString(stringList, json) }.getOrDefault(emptyList())
    }
}

/** A "scheduled" folder's periodic sync session. */
class LanSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params), KoinComponent {
    override suspend fun doWork(): Result {
        val folderId = inputData.getString(KEY_FOLDER) ?: return Result.success()
        get<LanSyncManager>().runSession(folderId)
        return Result.success()
    }

    companion object {
        const val KEY_FOLDER = "folder_id"
    }
}
