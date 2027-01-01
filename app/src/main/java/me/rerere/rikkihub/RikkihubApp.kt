package me.rerere.rikkihub

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewTreeObserver
import me.rerere.ai.registry.ModelRegistry
import me.rerere.rikkihub.data.ai.GenerationDiagnostics
import me.rerere.rikkihub.data.ai.ModelsDevUpdater
import me.rerere.workspace.WorkspaceManager
import android.util.Log
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.runtime.Composer
import androidx.compose.runtime.tooling.ComposeStackTraceMode
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import me.rerere.rikkihub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkihub.data.ai.tools.markStaleRunningSubagentLogs
import me.rerere.rikkihub.data.cli.cliProvider
import me.rerere.rikkihub.data.files.FileFolders
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import me.rerere.ai.util.PlatformImageCodecs
import me.rerere.rikkihub.utils.AndroidImageCodec
import me.rerere.rikkihub.utils.appTempFolder
import me.rerere.rikkihub.di.appModule
import me.rerere.rikkihub.di.dataSourceModule
import me.rerere.rikkihub.di.newChildClient
import me.rerere.rikkihub.di.repositoryModule
import me.rerere.rikkihub.di.viewModelModule
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.files.ReadingFiles
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.management.runtime.ManagementStartupFences
import me.rerere.rikkihub.data.sync.BackupManager
import me.rerere.rikkihub.data.sync.LocalSnapshotScheduler
import me.rerere.rikkihub.data.sync.LocalSnapshotStore
import me.rerere.rikkihub.data.sync.PendingRestore
import me.rerere.rikkihub.data.sync.RestoreFailedException
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.service.WebServerController
import me.rerere.rikkihub.service.WebServerService
import me.rerere.rikkihub.utils.CrashHandler
import me.rerere.rikkihub.utils.EmojiData
import me.rerere.rikkihub.utils.fatalHaltMarkerFile
import me.rerere.rikkihub.utils.DatabaseUtil
import me.rerere.rikkihub.claudelife.ClaudeLifeManager
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import org.koin.android.ext.android.get
import org.koin.android.ext.android.getKoin
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.androidx.workmanager.koin.workManagerFactory
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import me.rerere.rikkihub.service.AssistiveKeepAliveCoordinator
import me.rerere.rikkihub.service.MediaCreationService
import android.content.ComponentCallbacks2
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.memory.MemoryCache
import coil3.network.cachecontrol.CacheControlCacheStrategy
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.allowRgb565
import coil3.request.crossfade
import coil3.svg.SvgDecoder
import io.pebbletemplates.pebble.PebbleEngine
import okhttp3.OkHttpClient

private const val TAG = "RikkihubApp"
private const val COIL_MEMORY_CACHE_BYTES = 40L * 1024 * 1024
private const val COIL_DISK_CACHE_BYTES = 128L * 1024 * 1024
private const val FIRST_FRAME_FALLBACK_MS = 2_000L
private const val LOW_PRIORITY_MAINTENANCE_DELAY_MS = 1_500L

const val CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID = "chat_completed"
const val CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID = "chat_live_update"
const val WEB_SERVER_NOTIFICATION_CHANNEL_ID = "web_server"
const val MEDIA_CREATION_NOTIFICATION_CHANNEL_ID = "media_creation"
const val ASSISTIVE_KEEP_ALIVE_NOTIFICATION_CHANNEL_ID = "assistive_keep_alive"
const val AUTO_TRANSLATE_NOTIFICATION_CHANNEL_ID = "auto_screen_translate"
const val MEMORY_DREAM_NOTIFICATION_CHANNEL_ID = "memory_dream"
const val WORKSPACE_TRANSFER_NOTIFICATION_CHANNEL_ID = "workspace_transfer"
const val BACKGROUND_SHELL_NOTIFICATION_CHANNEL_ID = "background_shell"
const val LAN_SYNC_NOTIFICATION_CHANNEL_ID = "lan_sync"

class RikkihubApp : Application(), SingletonImageLoader.Factory {
    internal var startupFences: ManagementStartupFences? = null
        private set

    private val firstFrameSignal = CompletableDeferred<Unit>()

    override fun onCreate() {
        super.onCreate()
        val startupWallClockMs = System.currentTimeMillis()
        val processStartMs = startupWallClockMs - (
            android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()
        )
        PlatformImageCodecs.install(AndroidImageCodec)
        // 关闭 Compose 智能选择：ColorOS 的 TextClassifier 会把长按的词异步扩成整句，
        // 之后系统浮动工具栏只剩「全选」、没有「复制」。必须在任何 Compose 内容组合前设置。
        ComposeFoundationFlags.isSmartSelectionEnabled = false
        // 「记录请求」开关（默认开启）在任何网络请求之前恢复用户的选择
        me.rerere.rikkihub.data.ai.RequestLoggingPreference.restore(this)
        DatabaseUtil.setCursorWindowSize(32 * 1024 * 1024)

        // Phase A: Constant-time NOFOLLOW probe for pending backup restore before any Koin/DB/DataStore consumer.
        val pendingBackupProbe = PendingRestore.probePending(noBackupFilesDir)
        val needsBackupStaleCleanup = when (pendingBackupProbe) {
            PendingRestore.PendingProbeResult.ROOT_ABSENT -> false
            PendingRestore.PendingProbeResult.PENDING_ABSENT -> true
            PendingRestore.PendingProbeResult.PRESENT,
            PendingRestore.PendingProbeResult.UNCERTAIN_OR_INVALID -> {
                try {
                    val restored = runBlocking(Dispatchers.IO) {
                        BackupManager.applyPendingRestore(this@RikkihubApp, JsonInstant)
                    }
                    if (restored) {
                        Log.i(TAG, "Pending backup restore committed")
                    }
                } catch (e: RestoreFailedException) {
                    Log.e(TAG, "Backup restore rolled back", e)
                }
                false
            }
        }

        // Phase B: Constant-time NOFOLLOW probe for shared-rootfs clone permission journal before Koin or PRoot.
        when (me.rerere.workspace.WorkspaceRootfsCloneRecovery.probePending(filesDir)) {
            me.rerere.workspace.WorkspaceRootfsCloneRecovery.ClonePermissionProbe.ABSENT -> {
                me.rerere.workspace.WorkspaceRootfsCloneRecovery.resetStartupDiagnosticsForFastPath()
            }
            me.rerere.workspace.WorkspaceRootfsCloneRecovery.ClonePermissionProbe.PRESENT,
            me.rerere.workspace.WorkspaceRootfsCloneRecovery.ClonePermissionProbe.INVALID_OR_ERROR -> {
                try {
                    val report = runBlocking(Dispatchers.IO) {
                        me.rerere.workspace.WorkspaceRootfsCloneRecovery.recoverIfNeeded(filesDir.canonicalFile)
                    }
                    if (report.hadPendingRecords) {
                        Log.i(
                            TAG,
                            "Clone source permission recovery: restored=${report.restoredCount}, quarantineShared=${report.quarantineShared}",
                        )
                    }
                } catch (e: Throwable) {
                    me.rerere.workspace.WorkspaceRootfsCloneRecovery.markStartupRecoveryError(e)
                    Log.e(TAG, "Clone source permission recovery failed", e)
                }
            }
        }

        // Phase C: Install lightweight fail-closed management fence admission BEFORE startKoin so
        // ordinary Settings writes are protected without pulling ManagementRuntime or Room on Main.
        startupFences = ManagementStartupFences.installBeforeKoin(
            mutationRuntime = MutationRuntime.forContext(this),
            managementRoot = File(noBackupFilesDir, "management"),
        )

        me.rerere.rikkihub.service.ContextJournal.install(this)
        // Create notification channels BEFORE startKoin so eager ChatNotificationManager never races channels.
        this.createNotificationChannel()
        CrashHandler.install(this)
        // halt() bypasses crash handlers, so toMutableStateFlow records a marker file first.
        fatalHaltMarkerFile = File(noBackupFilesDir, "fatal-flow-halt.marker")
        registerFirstFrameTrigger()

        startKoin {
            androidLogger()
            androidContext(this@RikkihubApp)
            workManagerFactory()
            modules(appModule, viewModelModule, dataSourceModule, repositoryModule)
        }
        get<SettingsStore>().onDedicatedAvatarsReleased = { removed ->
            get<FilesManager>().releaseDedicatedAvatarPaths(removed, reason = "settings-avatar-change")
        }
        me.rerere.rikkihub.service.ContextMaintenance.install(this, get<AppScope>())
        ModelRegistry.installCatalog(get<ModelsDevUpdater>()::loadInitial)
        get<AssistiveKeepAliveCoordinator>()
        // 自动本地快照调度（仅在前台窗口延迟触发）
        get<LocalSnapshotScheduler>().start()
        // Process lifecycle & network signal bridge (does NOT eagerly pull AcpSessionManager/BoardAgyHost/McpManager/CodexSockets).
        installProcessLifecycleObservers()
        startClaudeLife()
        incrementLaunchCount()

        // ---- Immediate async IO stage (tasks with explicit startup readiness / recovery contracts) ----
        startManagementRecovery()
        // Pending restore is installed before Koin or this asynchronous package prewarm.
        prewarmBuiltinSkills()
        // Sequentially ensure WorkspaceUrlOpener -> BackgroundShellManager -> WorkspaceRepository.checkIntegrity ->
        // temp cleanup -> DraftHandoffStore -> migrateSubagentDefaults -> WebServer.
        val workspaceBootstrapJob = startWorkspaceBootstrapAndWebServer()
        get<me.rerere.rikkihub.data.lansync.LanSyncManager>().start()
        // Distill Stage 1: strictly serial 9 visible-state recoveries (ALWAYS before the 4 maintenance cleanups).
        val distillRecoveryJob = startDistillVisibleRecovery()
        // 接管上次进程被杀时还没跑完的媒体生成
        resumeMediaCreations()
        // 启动时补上次没整理完的记忆库对话
        resumeMemoryConsolidationPending()

        // ---- Post-first-frame stages (with 2s fallback when launched headless without an Activity) ----
        schedulePostFirstFrameWarmups()
        scheduleLowPriorityMaintenance(
            startupWallClockMs = startupWallClockMs,
            processStartMs = processStartMs,
            needsBackupStaleCleanup = needsBackupStaleCleanup,
            workspaceBootstrapJob = workspaceBootstrapJob,
            distillRecoveryJob = distillRecoveryJob,
        )

        // Composer.setDiagnosticStackTraceMode(ComposeStackTraceMode.Auto)
    }

    private fun registerFirstFrameTrigger() {
        val completed = AtomicBoolean(false)
        val callback = object : ActivityLifecycleCallbacks {
            private fun markDrawn() {
                if (completed.compareAndSet(false, true)) {
                    unregisterActivityLifecycleCallbacks(this)
                    firstFrameSignal.complete(Unit)
                }
            }

            override fun onActivityResumed(activity: Activity) {
                val decor = activity.window?.decorView
                if (decor == null) {
                    markDrawn()
                    return
                }
                val handler = Handler(Looper.getMainLooper())
                val listener = object : ViewTreeObserver.OnDrawListener {
                    override fun onDraw() {
                        handler.post {
                            runCatching {
                                val vto = decor.viewTreeObserver
                                if (vto.isAlive) vto.removeOnDrawListener(this)
                            }
                            markDrawn()
                        }
                    }
                }
                val vto = decor.viewTreeObserver
                if (vto.isAlive) {
                    vto.addOnDrawListener(listener)
                } else {
                    markDrawn()
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        registerActivityLifecycleCallbacks(callback)
    }

    private suspend fun awaitFirstFrameOrFallback() {
        withTimeoutOrNull(FIRST_FRAME_FALLBACK_MS) {
            firstFrameSignal.await()
        }
    }

    private fun startDistillVisibleRecovery(): Job = get<AppScope>().launch(Dispatchers.IO) {
        // 9 visible-state recoveries in exact relative order; NEVER call purgeExpiredSoftDeletedStyles on startup.
        runCatching {
            get<me.rerere.rikkihub.data.distill.DistillRepository>().reconcilePublications()
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "Distill publication recovery failed", it)
        }
        runCatching {
            get<me.rerere.rikkihub.data.distill.DistillJobService>().reconcileOrphanedJobs()
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "Distill job startup reconciliation failed", it)
        }
        runCatching {
            get<me.rerere.rikkihub.data.distill.DistillSelectionService>().reconcileOrphanedWorks()
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "Distill selection startup reconciliation failed", it)
        }
        runCatching {
            get<me.rerere.rikkihub.data.distill.DistillTrialService>().reconcile()
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "Distill trial startup reconciliation failed", it)
        }
        runCatching {
            get<me.rerere.rikkihub.data.distill.DistillRefineService>().reconcileOrphanedWork()
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "Distill refine startup reconciliation failed", it)
        }
        runCatching {
            get<me.rerere.rikkihub.data.distill.DistillPdfService>().reconcileInterruptedPages()
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "Distill PDF startup reconciliation failed", it)
        }
        runCatching {
            get<me.rerere.rikkihub.data.distill.DistillAdjustmentService>().reconcileOrphanedWorks()
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "Distill adjustment startup reconciliation failed", it)
        }
        runCatching {
            get<me.rerere.rikkihub.data.distill.DistillFurnaceService>().reconcile()
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "Distill furnace startup reconciliation failed", it)
        }
        runCatching {
            get<me.rerere.rikkihub.data.distill.DistillSessionService>().reconcile()
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "Distill session startup reconciliation failed", it)
        }
    }

    private fun schedulePostFirstFrameWarmups() {
        // Single CPU prewarm after first frame so tokenizer loading does not contend with initial draw.
        get<AppScope>().launch(Dispatchers.Default) {
            awaitFirstFrameOrFallback()
            runCatching { get<me.rerere.rikkihub.data.ai.tavern.TavernRuntime>().warmUp() }
        }
        // Deferred feature startup on IO after first frame (first use also works independently).
        get<AppScope>().launch(Dispatchers.IO) {
            awaitFirstFrameOrFallback()
            runCatching { get<me.rerere.rikkihub.data.ai.QuotaTracker>().start() }
                .onFailure { Log.e(TAG, "Failed to start quota tracking", it) }
            runCatching { get<me.rerere.rikkihub.data.vault.WorkVault>() }
                .onFailure { Log.w(TAG, "Deferred WorkVault warmup failed", it) }
            runCatching {
                val settings = get<SettingsStore>().settingsFlow.first { !it.init }
                val cli = settings.cliProvider()
                val hasLeftoverDirs = File(noBackupFilesDir, "antigravity-provider").isDirectory ||
                    File(cacheDir, "cli-longtext").isDirectory
                if (cli.enabled || cli.needsBinding || hasLeftoverDirs) {
                    get<me.rerere.rikkihub.data.cli.AntigravityCliRuntime>()
                }
            }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                Log.w(TAG, "Deferred AntigravityCliRuntime warmup failed", it)
            }
        }
    }

    private fun scheduleLowPriorityMaintenance(
        startupWallClockMs: Long,
        processStartMs: Long,
        needsBackupStaleCleanup: Boolean,
        workspaceBootstrapJob: Job,
        distillRecoveryJob: Job,
    ) {
        // Strictly serial low-priority IO queue: at most 1 background maintenance write task at a time,
        // using pre-captured startup timestamps so delayed execution never drifts cutoffs.
        get<AppScope>().launch(Dispatchers.IO) {
            awaitFirstFrameOrFallback()
            delay(LOW_PRIORITY_MAINTENANCE_DELAY_MS)

            if (needsBackupStaleCleanup) {
                runCatching {
                    val backupManager = get<BackupManager>()
                    PendingRestore.cleanupStaleDirectories(
                        noBackupFilesDir = noBackupFilesDir,
                        createdBeforeMillis = startupWallClockMs,
                        canDelete = { !backupManager.isBusy && !backupManager.hasPendingRestore() },
                    )
                }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    Log.w(TAG, "Deferred pending-restore stale cleanup failed", it)
                }
            }

            runTempFilesCleanup()
            runToolOutputsAndSubagentCleanup(startupWallClockMs)

            // Distill Stage 2: 4 maintenance cleanups strictly AFTER the 9 visible-state recoveries.
            distillRecoveryJob.join()
            runDistillMaintenanceCleanups()

            runManagedStorageMaintenance(
                processStartMs = processStartMs,
                workspaceBootstrapJob = workspaceBootstrapJob,
            )
        }
    }

    private suspend fun runDistillMaintenanceCleanups() {
        val backupManager = get<BackupManager>()
        runCatching {
            val repository = get<me.rerere.rikkihub.data.distill.DistillRepository>()
            get<me.rerere.rikkihub.data.distill.DistillCoverStore>().sweepOrphans(
                collectReferencedCoverIds = repository::referencedCoverIds,
                canSweepNow = { !backupManager.isBusy && !backupManager.hasPendingRestore() },
            )
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "Distill cover orphan sweep failed", it)
        }
        runCatching {
            get<me.rerere.rikkihub.data.distill.DistillMaterialService>().cleanUp(
                canSweepNow = { !backupManager.isBusy && !backupManager.hasPendingRestore() },
            )
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "Distill material cleanup failed", it)
        }
        runCatching {
            get<me.rerere.rikkihub.data.distill.DistillMarkdownService>().cleanUpExports()
            val stalePdfTempCutoff = System.currentTimeMillis() - 60L * 60 * 1000
            File(cacheDir, "distill-pdf").listFiles().orEmpty()
                .filter { it.lastModified() < stalePdfTempCutoff }
                .forEach { it.deleteRecursively() }
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "Distill export/temp cache cleanup failed", it)
        }
        runCatching {
            if (!backupManager.isBusy && !backupManager.hasPendingRestore()) {
                get<me.rerere.rikkihub.data.distill.DistillRepository>()
                    .purgeFurnaceTrash(System.currentTimeMillis() - java.util.concurrent.TimeUnit.DAYS.toMillis(30))
            }
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "Distill furnace trash cleanup failed", it)
        }
    }

    private fun startWorkspaceBootstrapAndWebServer(): Job = get<AppScope>().launch(Dispatchers.IO) {
        // Ensure stale xdg-open URL requests are cleared and FileObserver is watching BEFORE any
        // PRoot shell, workspace command, or Web endpoint can emit a new URL handoff request.
        runCatching {
            get<me.rerere.rikkihub.data.workspace.WorkspaceUrlOpener>().ensureStarted()
        }.onFailure {
            Log.e(TAG, "WorkspaceUrlOpener startup failed", it)
        }
        // Cold-start background PRoot orphan recovery MUST run before any temp cleanup or integrity checks
        // so guest-tmp/rikkihub/background mountpoints and proc checks are never raced.
        runCatching {
            get<me.rerere.rikkihub.service.BackgroundShellManager>().recoverOnStartup()
        }.onFailure {
            Log.e(TAG, "recoverBackgroundShellOnStartup failed", it)
        }
        // Recover runtime transactions & integrity BEFORE temp directory cleanup; checkIntegrity() already
        // runs recoverTransactionsOnStartup() as step 1. Skip temp cleanup if recovery failed.
        val integrityRecovered = runCatching {
            get<WorkspaceRepository>().checkIntegrity()
        }.onFailure {
            Log.e(TAG, "checkWorkspaceIntegrity failed", it)
        }.isSuccess
        if (integrityRecovered) {
            val sharedQuarantined = me.rerere.workspace.WorkspaceRootfsCloneRecovery.lastStartupQuarantineShared
            runCatching {
                get<WorkspaceManager>().cleanupAllTempDirs(skipShared = sharedQuarantined)
                if (!sharedQuarantined) {
                    get<me.rerere.rikkihub.data.workspace.WorkspaceRuntimeManager>().cleanupSharedCliTempOnStartup()
                }
            }.onFailure {
                Log.e(TAG, "cleanupWorkspaceTempDirs failed", it)
            }
        }
        // 等着被接收的草稿要从启动起就占住附件
        get<me.rerere.rikkihub.data.repository.DraftHandoffStore>()
        runCatching {
            get<SettingsStore>().migrateSubagentDefaults(get<WorkspaceRepository>())
        }.onFailure { Log.e(TAG, "Could not migrate workspace delegation defaults", it) }
        startWebServerIfEnabled()
    }

    private fun startManagementRecovery() {
        // Phase C lightweight fence admission was already installed BEFORE startKoin.
        // Heavyweight ManagementRuntime (which pulls Room AppDatabase) is resolved off the main thread.
        get<AppScope>().launch(Dispatchers.IO) {
            // 旧专属库及面板均独立于管理链。绝不能清空共享的 management 目录。
            for (name in listOf("creator_skill", "creator_vault")) {
                val dir = File(noBackupFilesDir, name)
                if (dir.exists() && !dir.deleteRecursively()) Log.w(TAG, "Legacy data cleanup incomplete: $name")
            }
            try {
                val runtime = get<me.rerere.rikkihub.data.management.runtime.ManagementRuntime>()
                runtime.ensureStarted()
                if (File(noBackupFilesDir, "configuration-results").isDirectory) {
                    get<me.rerere.rikkihub.data.creator.CreatorSkillService>().recover()
                }
                runCatching {
                    me.rerere.rikkihub.data.db.StorageMaintenanceCoordinator.runPostRecoveryPruners(getKoin())
                }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    Log.w(TAG, "Post-recovery storage pruners failed", it)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.e(TAG, "Management startup reconciliation failed", failure)
            }
        }
    }


    private fun prewarmBuiltinSkills() {
        get<AppScope>().launch(Dispatchers.IO) {
            try {
                me.rerere.rikkihub.data.files.BuiltinSkills.ensure(this@RikkihubApp)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "Builtin skill publication failed; lazy reads will retry", failure)
            }
        }
    }

    private fun startClaudeLife() {
        get<AppScope>().launch {
            runCatching {
                get<ClaudeLifeManager>().start()
            }.onFailure {
                Log.w(TAG, "startClaudeLife failed", it)
            }
        }
    }

    private fun resumeMediaCreations() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<MediaCreationService>().resumePending()
            }.onFailure {
                Log.e(TAG, "resumeMediaCreations failed", it)
            }
        }
    }

    private fun incrementLaunchCount() {
        get<AppScope>().launch {
            runCatching {
                get<SettingsStore>().incrementLaunchCount()
            }.onFailure {
                Log.e(TAG, "incrementLaunchCount failed", it)
            }
        }
    }

    private fun checkWorkspaceIntegrity() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<WorkspaceRepository>().checkIntegrity()
            }.onFailure {
                Log.e(TAG, "checkWorkspaceIntegrity failed", it)
            }
        }
    }

    private suspend fun runTempFilesCleanup() {
        runCatching {
            val dir = appTempFolder
            if (dir.exists()) {
                dir.deleteRecursively()
            }
            BackupManager.cleanupTempDir(this@RikkihubApp)
            ReadingFiles.sweep(this@RikkihubApp)
            get<LocalSnapshotStore>().sweepIncomplete()
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "Temp files cleanup failed", it)
        }
    }

    private suspend fun runToolOutputsAndSubagentCleanup(processStartedAt: Long) {
        val work = runCatching { get<me.rerere.rikkihub.service.ChatService>().work }.getOrNull()
        runCatching { work?.awaitRecovery() }
        val hasActiveWork = work != null && work.ledger.active().isNotEmpty()
        if (!hasActiveWork) {
            runCatching {
                val dir = File(filesDir, FileFolders.TOOL_OUTPUTS)
                if (Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    dir.listFiles()?.forEach { file ->
                        if (Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                            file.lastModified() < processStartedAt
                        ) {
                            file.delete()
                        }
                    }
                }
            }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                Log.w(TAG, "cleanupToolOutputs failed", it)
            }
        }
        // 子代理日志目录不随启动清空 (重启后仍可阅读历史运行过程),
        // 只把进程被杀前仍是 running 的日志收尾为 interrupted
        runCatching {
            val dir = File(filesDir, FileFolders.SUBAGENT_RUNS)
            if (dir.exists()) {
                markStaleRunningSubagentLogs(dir, nowMillis = processStartedAt)
                if (!hasActiveWork) {
                    me.rerere.rikkihub.data.ai.tools.pruneStaleSubagentLogs(dir, nowMillis = processStartedAt)
                }
            }
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.e(TAG, "markStaleSubagentLogs failed", it)
        }
        runCatching {
            me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceEditorDraftStore(
                File(noBackupFilesDir, me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceEditorDraftStore.DIR_NAME)
            ).pruneStaleDrafts(nowMillis = processStartedAt)
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "pruneStaleDrafts failed", it)
        }
    }

    private suspend fun runManagedStorageMaintenance(
        processStartMs: Long,
        workspaceBootstrapJob: Job,
    ) {
        runCatching {
            get<FilesManager>().syncFolder()
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.e(TAG, "syncManagedFiles failed", it)
        }
        runCatching { MutationRuntime.forContext(this@RikkihubApp).deleteRetiredFiles() }
            .onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                Log.e(TAG, "deleting retired mutation files failed", it)
            }
        // Deleted conversations past their undo window are dropped for good.
        runCatching { get<ConversationRepository>().purgeExpiredDeletedConversations(cleanBefore = processStartMs) }
            .onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                Log.e(TAG, "purging deleted conversations failed", it)
            }
        runCatching {
            val dao = get<me.rerere.rikkihub.data.db.dao.ConversationDAO>()
            me.rerere.rikkihub.service.ContextJournal.sweep { dao.existsByIdIncludingDeleted(it) }
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "Context record cleanup failed", it)
        }
        // CLI history & agy profile folders of conversations gone for good (deleted-but-restorable ones keep theirs).
        runCatching {
            val history = get<me.rerere.rikkihub.data.cli.CliHistory>()
            history.load()
            val dao = get<me.rerere.rikkihub.data.db.dao.ConversationDAO>()
            history.sweep(processStartMs) { dao.existsByIdIncludingDeleted(it) }
            get<me.rerere.rikkihub.data.cli.AgyProfileStore>().sweep(processStartMs) { dao.existsByIdIncludingDeleted(it) }
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.e(TAG, "CLI history sweep failed", it)
        }
        runCatching {
            me.rerere.rikkihub.data.ai.tools.codemode.CodemodeRunLogStore.cleanupStaleTempImages(cacheDir)
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "cleanupStaleTempImages failed", it)
        }
        runCatching {
            get<ConversationRepository>().sweepOrphanCodemodeLogs()
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "sweepOrphanCodemodeLogs failed", it)
        }
        // board images whose board went with its conversation (database cascade)
        runCatching {
            get<me.rerere.rikkihub.data.repository.BoardRepository>().sweepOrphanAssets()
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "sweepOrphanAssets failed", it)
        }
        // Released attachments, orphan avatars & sandbox secrets: MUST run after DraftHandoffStore
        // is initialized, settings are loaded, and no backup/pending restore is active.
        workspaceBootstrapJob.join()
        runCatching {
            val backupManager = get<BackupManager>()
            if (!backupManager.isBusy && !backupManager.hasPendingRestore()) {
                get<SettingsStore>().settingsSnapshot() // settings references must be loaded first
                attachmentRetentionSweeper().sweep()
                sweepOrphanDedicatedAvatars(backupManager)
                get<me.rerere.rikkihub.data.workspace.WorkspaceSandboxService>().sweepOrphanSecrets {
                    !backupManager.isBusy && !backupManager.hasPendingRestore()
                }
            }
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.e(TAG, "attachment retention sweep failed", it)
        }
    }

    /**
     * 崩溃遗留的未登记专用头像补扫（仅扫描 `ai-avatar-<uuid>.png` 且已过交接租约窗口的候选，
     * 绝不触碰普通聊天上传；备份/待恢复期间跳过，删前在租约锁内复核引用与备份态）。
     */
    private suspend fun sweepOrphanDedicatedAvatars(backupManager: BackupManager) {
        if (backupManager.isBusy || backupManager.hasPendingRestore()) return
        val files = get<FilesManager>()
        val uploadDir = files.uploadDir()
        if (!uploadDir.isDirectory) return
        val now = System.currentTimeMillis()
        val cutoff = now - me.rerere.rikkihub.data.files.AttachmentLeaseRegistry.HANDOFF_MILLIS
        val candidates = uploadDir.listFiles().orEmpty()
            .filter { file ->
                file.isFile &&
                    me.rerere.ai.provider.AIAvatar.isValidFileName(file.name) &&
                    file.lastModified() in 1L..cutoff
            }
            .map { "${me.rerere.rikkihub.data.files.FileFolders.UPLOAD}/${it.name}" }
        if (candidates.isEmpty()) return

        val conversations = get<ConversationRepository>()
        val settings = get<SettingsStore>()
        val evaluator = me.rerere.rikkihub.web.routes.StorageProtectionEvaluator(
            dbHasReference = { url, relativePath -> conversations.hasStorageFileReference(url, relativePath) },
            sessionRefUrls = { get<me.rerere.rikkihub.service.ChatService>().referencedFileUrlsSnapshot() },
            settingsRefUrls = {
                me.rerere.rikkihub.web.routes.collectSettingsFileRefs(
                    settings.settingsFlow.value.takeUnless { it.init } ?: error("settings not loaded")
                )
            },
            isRetained = { relativePath -> conversations.isRetained(relativePath) },
            dbCollectReferencedUploadPaths = { paths -> conversations.collectReferencedUploadPaths(paths) },
            activeRetainedPaths = { ts -> conversations.getActiveRetainedPaths(ts) },
            restoreGeneration = { conversations.getRestoreGenerationStamp() },
        )
        val batch = evaluator.prepareBatch(candidates, now)
        for (relativePath in candidates) {
            if (backupManager.isBusy || backupManager.hasPendingRestore()) return
            val facts = me.rerere.rikkihub.web.routes.StorageProtectionFacts(
                relativePath = relativePath,
                canonicalFileUrl = "file://" + File(files.filesDir(), relativePath).absolutePath,
                leaseExpiresAt = files.attachmentLeases.leaseExpiry(relativePath),
                nowMillis = now,
            )
            var reasons = batch.evaluateProtection(facts)
            if (reasons.isEmpty() && evaluator.hasRestoreGenerationChanged(batch)) {
                reasons = evaluator.evaluateProtection(facts)
            }
            if (reasons.isEmpty()) {
                files.deleteRetainedUpload(relativePath) {
                    !backupManager.isBusy &&
                        !backupManager.hasPendingRestore() &&
                        evaluator.evaluateInMemory(
                            facts.copy(leaseExpiresAt = files.attachmentLeases.leaseExpiry(relativePath))
                        ).isEmpty()
                }
            }
        }
    }

    private fun attachmentRetentionSweeper(): me.rerere.rikkihub.data.files.AttachmentRetentionSweeper {
        val files = get<FilesManager>()
        val conversations = get<ConversationRepository>()
        val settings = get<SettingsStore>()
        val database = get<me.rerere.rikkihub.data.db.AppDatabase>()
        val evaluator = me.rerere.rikkihub.web.routes.StorageProtectionEvaluator(
            dbHasReference = { url, relativePath -> conversations.hasStorageFileReference(url, relativePath) },
            sessionRefUrls = { get<me.rerere.rikkihub.service.ChatService>().referencedFileUrlsSnapshot() },
            // Not-yet-loaded (dummy) settings throw → CHECK_FAILED → file kept.
            settingsRefUrls = {
                me.rerere.rikkihub.web.routes.collectSettingsFileRefs(
                    settings.settingsFlow.value.takeUnless { it.init } ?: error("settings not loaded"))
            },
            dbCollectReferencedUploadPaths = { candidates ->
                conversations.collectReferencedUploadPaths(candidates)
            },
            restoreGeneration = { conversations.getRestoreGenerationStamp() },
        )
        return me.rerere.rikkihub.data.files.AttachmentRetentionSweeper(
            expired = { now -> database.attachmentRetentionDao().expired(now) },
            release = { conversations.releaseRetention(it) },
            evaluator = evaluator,
            leaseExpiry = { files.attachmentLeases.leaseExpiry(it) },
            canonicalUrl = { "file://" + File(files.filesDir(), it).absolutePath },
            deleteFile = files::deleteRetainedUpload,
        )
    }

    private fun installProcessLifecycleObservers() {
        val foregroundSignal = get<AppForegroundSignal>()
        val connectivity = getSystemService(android.net.ConnectivityManager::class.java)
        connectivity.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
            private var hadDefault = false

            override fun onAvailable(network: android.net.Network) {
                if (hadDefault) GenerationDiagnostics.defaultNetworkChanged()
                hadDefault = true
                foregroundSignal.onDefaultNetworkChanged()
            }

            override fun onLost(network: android.net.Network) {
                GenerationDiagnostics.defaultNetworkChanged()
                foregroundSignal.onDefaultNetworkChanged()
            }
        })
        var idleWalCheckpointJob: Job? = null
        val processLifecycle = ProcessLifecycleOwner.get().lifecycle
        foregroundSignal.onForegroundChanged(processLifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        // 应用被切走后进程随时可能被冻结，等不到空闲计时结束，这时直接开始整理；
        // 前后台状态写入轻量 StateFlow，仅通知已创建资源，避免首次 ON_START 主线程拉起未用重型单例。
        processLifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> {
                        foregroundSignal.onForegroundChanged(true)
                        idleWalCheckpointJob?.cancel()
                        idleWalCheckpointJob = null
                        get<AppScope>().launch(Dispatchers.IO) {
                            runCatching { get<ModelsDevUpdater>().refreshIfDue() }
                            runCatching { get<MemoryConsolidationScheduler>().onAppShown() }
                        }
                    }
                    Lifecycle.Event.ON_STOP -> {
                        foregroundSignal.onForegroundChanged(false)
                        get<AppScope>().launch(Dispatchers.IO) {
                            runCatching { get<MemoryConsolidationScheduler>().onAppHidden() }
                        }
                        idleWalCheckpointJob?.cancel()
                        idleWalCheckpointJob = get<AppScope>().launch(Dispatchers.IO) {
                            delay(10_000L)
                            runCatching {
                                me.rerere.rikkihub.data.db.StorageMaintenanceCoordinator
                                    .runPassiveWalCheckpoint(getKoin())
                            }.onFailure {
                                if (it is kotlinx.coroutines.CancellationException) throw it
                                Log.w(TAG, "Passive WAL checkpoint failed", it)
                            }
                            delay(20_000L)
                            runCatching {
                                me.rerere.rikkihub.data.db.StorageMaintenanceCoordinator
                                    .runTruncateWalCheckpointIfEligible(this@RikkihubApp, getKoin())
                            }.onFailure {
                                if (it is kotlinx.coroutines.CancellationException) throw it
                                Log.w(TAG, "Truncate WAL checkpoint failed", it)
                            }
                        }
                    }
                    else -> {}
                }
            }
        )
    }

    private fun resumeMemoryConsolidationPending() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<MemoryConsolidationScheduler>().resumePending()
            }.onFailure {
                Log.e(TAG, "resumeMemoryConsolidation failed", it)
            }
        }
    }

    private fun startWebServerIfEnabled() {
        get<AppScope>().launch {
            delay(500)
            val result = get<WebServerController>().startIfEnabled()
            if (result is WebServerController.Result.Failed) {
                Log.w(TAG, "Web server startup failed: ${result.reason}")
            }
        }
    }

    private fun createNotificationChannel() {
        val notificationManager = NotificationManagerCompat.from(this)
        val chatCompletedChannel = NotificationChannelCompat
            .Builder(
                CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_HIGH
            )
            .setName(getString(R.string.notification_channel_chat_completed))
            .setVibrationEnabled(true)
            .build()
        notificationManager.createNotificationChannel(chatCompletedChannel)

        val chatLiveUpdateChannel = NotificationChannelCompat
            .Builder(
                CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_LOW
            )
            .setName(getString(R.string.notification_channel_chat_live_update))
            .setVibrationEnabled(false)
            .build()
        notificationManager.createNotificationChannel(chatLiveUpdateChannel)

        val webServerChannel = NotificationChannelCompat
            .Builder(WEB_SERVER_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.notification_channel_web_server))
            .setVibrationEnabled(false)
            .setShowBadge(false)
            .build()
        notificationManager.createNotificationChannel(webServerChannel)

        val mediaCreationChannel = NotificationChannelCompat
            .Builder(MEDIA_CREATION_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
            .setName(getString(R.string.media_creation_title))
            .build()
        notificationManager.createNotificationChannel(mediaCreationChannel)

        val memoryDreamChannel = NotificationChannelCompat
            .Builder(MEMORY_DREAM_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.memory_dream_title))
            .setShowBadge(false)
            .build()
        notificationManager.createNotificationChannel(memoryDreamChannel)

        val workspaceTransferChannel = NotificationChannelCompat
            .Builder(WORKSPACE_TRANSFER_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.notification_channel_workspace_transfer))
            .setVibrationEnabled(false)
            .setShowBadge(false)
            .build()
        notificationManager.createNotificationChannel(workspaceTransferChannel)

        val backgroundShellChannel = NotificationChannelCompat
            .Builder(BACKGROUND_SHELL_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.notification_channel_background_shell))
            .setVibrationEnabled(false)
            .setShowBadge(false)
            .build()
        notificationManager.createNotificationChannel(backgroundShellChannel)

        val lanSyncChannel = NotificationChannelCompat
            .Builder(LAN_SYNC_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.notification_channel_lan_sync))
            .setVibrationEnabled(false)
            .setShowBadge(false)
            .build()
        notificationManager.createNotificationChannel(lanSyncChannel)

        val assistiveKeepAliveChannel = NotificationChannelCompat
            .Builder(ASSISTIVE_KEEP_ALIVE_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.assistive_keep_alive_title))
            .setVibrationEnabled(false)
            .setShowBadge(false)
            .build()
        notificationManager.createNotificationChannel(assistiveKeepAliveChannel)

        val autoTranslateChannel = NotificationChannelCompat
            .Builder(AUTO_TRANSLATE_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.auto_translate_channel_name))
            .setVibrationEnabled(false)
            .setShowBadge(false)
            .build()
        notificationManager.createNotificationChannel(autoTranslateChannel)
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        return ImageLoader.Builder(context)
            .crossfade(true)
            .allowRgb565(true)
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes(COIL_MEMORY_CACHE_BYTES)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(COIL_DISK_CACHE_BYTES)
                    .build()
            }
            .components {
                add(
                    OkHttpNetworkFetcherFactory(
                        callFactory = { get<OkHttpClient>().newChildClient() },
                        cacheStrategy = { CacheControlCacheStrategy() },
                    )
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    add(AnimatedImageDecoder.Factory())
                } else {
                    add(GifDecoder.Factory())
                }
                add(SvgDecoder.Factory(scaleToDensity = true))
            }
            .build()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val koin = GlobalContext.getOrNull() ?: return
        runCatching {
            val imageLoader = SingletonImageLoader.get(this)
            val memCache = imageLoader.memoryCache
            if (memCache != null) {
                if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
                    memCache.clear()
                } else if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                    level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                    level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
                ) {
                    memCache.trimToSize(memCache.maxSize / 2)
                }
            }
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            me.rerere.rikkihub.ui.floating.clearFloatingMarkdownCache()
        }
        val scope = koin.getOrNull<AppScope>() ?: return
        // AcpSessionManager registers its own ComponentCallbacks2; do not forward a duplicate trim callback here.

        @Suppress("DEPRECATION")
        val isBackground = level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        @Suppress("DEPRECATION")
        val isRunningLow = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        if (isBackground || isRunningLow) {
            ReadingFiles.trimMemory()
            koin.getOrNull<PebbleEngine>()?.templateCache?.invalidateAll()
            me.rerere.rikkihub.ui.components.richtext.SettledMarkdownAstCache.clear()
            me.rerere.rikkihub.ui.components.richtext.CodeHighlightCache.clear()
            me.rerere.rikkihub.ui.components.richtext.MermaidSnapshotCache.clear()
            me.rerere.rikkihub.ui.components.richtext.clearLatexCaches()
            me.rerere.rikkihub.ui.components.richtext.clearSimpleHtmlCache()
            koin.getOrNull<me.rerere.rikkihub.web.dto.WebDisplayProjector>()?.clearCache()
            koin.getOrNull<me.rerere.rikkihub.data.ocr.PaddleOcrRuntime>()?.onTrimMemory()
            scope.launch(Dispatchers.Default) {
                val minIdleMs = if (isBackground) 5_000L else 30_000L
                runCatching {
                    koin.getOrNull<me.rerere.rikkihub.data.distill.DistillPdfService>()?.onTrimMemory()
                }
                runCatching {
                    koin.getOrNull<me.rerere.rikkihub.data.ai.tavern.TavernRuntime>()?.trimMemory(minIdleMs)
                }
                if (isBackground) {
                    runCatching {
                        koin.getOrNull<me.rerere.rikkihub.data.privilege.PrivilegeService>()
                            ?.trimIdleRoot(15 * 60_000L)
                    }
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        @Suppress("DEPRECATION")
        super.onLowMemory()
        onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    override fun onTerminate() {
        super.onTerminate()
        get<AppScope>().cancel()
        stopService(Intent(this, WebServerService::class.java))
    }
}

class AppScope : CoroutineScope by CoroutineScope(
    SupervisorJob()
        + Dispatchers.Main
        + CoroutineName("AppScope")
        + CoroutineExceptionHandler { _, e ->
        Log.e(TAG, "AppScope exception", e)
    }
)

/**
 * Lightweight process foreground/network state bridge so ON_START/ON_STOP never eagerly instantiate
 * unused heavy singletons (AcpSessionManager, BoardAgyHost, McpManager, CodexSockets).
 * Existing singletons still receive immediate synchronous callbacks on ON_STOP/ON_START, and newly
 * created singletons apply the current state on first construction.
 */
class AppForegroundSignal {
    private val stateLock = Any()
    private val _foreground = MutableStateFlow(false)
    val foreground: StateFlow<Boolean> = _foreground.asStateFlow()

    private val foregroundListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    private val networkResetListeners = CopyOnWriteArrayList<() -> Unit>()

    fun onForegroundChanged(inForeground: Boolean) {
        synchronized(stateLock) {
            if (_foreground.value == inForeground) return
            _foreground.value = inForeground
            for (listener in foregroundListeners) {
                runCatching { listener(inForeground) }
                    .onFailure { Log.w(TAG, "Foreground listener failed", it) }
            }
        }
    }

    fun attachForeground(listener: (Boolean) -> Unit) {
        synchronized(stateLock) {
            foregroundListeners.add(listener)
            runCatching { listener(_foreground.value) }
                .onFailure { Log.w(TAG, "Initial foreground state delivery failed", it) }
        }
    }

    fun onDefaultNetworkChanged() {
        for (listener in networkResetListeners) {
            runCatching { listener() }
                .onFailure { Log.w(TAG, "Network reset listener failed", it) }
        }
    }

    fun attachNetworkReset(listener: () -> Unit) {
        networkResetListeners.add(listener)
    }
}
