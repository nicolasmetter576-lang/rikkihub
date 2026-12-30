package me.rerere.rikkihub.di

import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.freehand.FreehandTranscriptStore
import me.rerere.rikkihub.data.repository.NoteRepository
import android.content.Context
import android.os.Environment
import me.rerere.rikkihub.data.character.imageBytesToPng
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.files.FileManagerFolder
import me.rerere.rikkihub.data.files.FileManagerRoot
import me.rerere.rikkihub.data.files.FileManagerService
import me.rerere.rikkihub.data.files.FileManagerVirtualGroup
import me.rerere.rikkihub.data.cli.CliHistory
import me.rerere.rikkihub.data.db.dao.ConversationDAO
import me.rerere.rikkihub.R
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import me.rerere.rikkihub.ui.pages.files.FileManagerPicks
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.files.SkillManager
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.DraftHandoffStore
import me.rerere.rikkihub.data.repository.FavoriteRepository
import me.rerere.rikkihub.data.repository.FolderRepository
import me.rerere.rikkihub.data.repository.CharacterRepository
import me.rerere.rikkihub.data.repository.TranslationHistoryRepository
import me.rerere.rikkihub.data.repository.FilesRepository
import me.rerere.rikkihub.data.repository.GenMediaRepository
import me.rerere.rikkihub.data.repository.MemoryRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.files.FileManagerWorkspace
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.RoomSandboxIdStore
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteSecretStore
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteService
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteTargetResolver
import me.rerere.rikkihub.data.workspace.WorkspaceSandboxSecretStore
import me.rerere.rikkihub.data.workspace.WorkspaceSandboxService
import me.rerere.rikkihub.data.workspace.WorkspaceSandboxTargetResolver
import me.rerere.rikkihub.data.workspace.WorkspaceUrlOpener
import me.rerere.rikkihub.data.repository.SubagentPresetRepository
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.ProotShellRunner
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceDeviceDirectoryGuard
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceUrlHandoff
import me.rerere.workspace.sandbox.SandboxIdStore
import me.rerere.workspace.sandbox.SandboxSessions
import me.rerere.workspace.sandbox.SandboxWorkspaceBackend
import me.rerere.workspace.ssh.RoutingWorkspaceBackend
import me.rerere.workspace.ssh.SshConnectionPool
import me.rerere.workspace.ssh.SshWorkspaceBackend
import me.rerere.workspace.ssh.WorkspaceBackendKind
import okhttp3.OkHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import org.koin.dsl.module
import java.io.File
import me.rerere.rikkihub.data.repository.MediaCreationRepository

val repositoryModule = module {
    single {
        val root = get<Context>().noBackupFilesDir
        val koin = this
        ConversationRepository(
            get(), get(), get(), get(), get(), get(), noBackupDir = root, agyProfiles = get(),
            settingsFlow = get<me.rerere.rikkihub.data.datastore.SettingsStore>().settingsFlow,
            clearFreehand = { id ->
                FreehandTranscriptStore.clear(root, id)
            },
            stopBackgroundTasksForConversation = { id ->
                koin.get<me.rerere.rikkihub.service.BackgroundShellManager>()
                    .stopAllForConversationOrThrow(id)
            },
            purgeBackgroundTasksForConversation = { id ->
                koin.get<me.rerere.rikkihub.service.BackgroundShellManager>()
                    .purgeConversationData(id)
            },
        )
    }

    single { DraftHandoffStore(get(), get(), get()) }

    single {
        FolderRepository(get(), get())
    }

    single {
        MemoryRepository(get())
    }

    single {
        GenMediaRepository(get())
    }

    single {
        FilesRepository(get())
    }

    single {
        FavoriteRepository(get())
    }

    single {
        TranslationHistoryRepository(get())
    }

    single {
        CharacterRepository(dao = get(), root = java.io.File(get<Context>().filesDir, FileFolders.CHARACTERS))
    }

    single {
        val settingsStore = get<me.rerere.rikkihub.data.datastore.SettingsStore>()
        me.rerere.rikkihub.data.character.CharacterService(
            repository = get(),
            readSettings = { settingsStore.settingsFlow.value },
            updateSettings = { transform -> settingsStore.update(transform) },
            toPng = ::imageBytesToPng,
            boardRepository = get(),
            boardPresetRegistry = get(),
        )
    }

    single {
        MediaCreationRepository(context = get(), database = get(), dao = get(), json = get())
    }

    single {
        val context: Context = get()
        WorkspaceUrlOpener(
            context = context,
            dir = File(context.noBackupFilesDir.canonicalFile, "workspace_open_url").apply { mkdirs() },
        )
    }

    single {
        me.rerere.rikkihub.data.workspace.WorkspaceRuntimeCoordinator().apply {
            if (me.rerere.workspace.WorkspaceRootfsCloneRecovery.lastStartupQuarantineShared) {
                quarantine(me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)
            }
        }
    }

    // Monotonic topology cache: root -> (updatedAt, linuxRuntimeId); never wiped by stale Flow snapshots!
    single(qualifier = org.koin.core.qualifier.named("workspaceRuntimeTopologyCache")) {
        ConcurrentHashMap<String, Pair<Long, String?>>()
    }

    single {
        val context: Context = get()
        val filesRoot = context.filesDir.canonicalFile
        val sharedLinuxDir = File(File(filesRoot, "workspace_runtimes"), "shared")
        val runtimeTopologyCache: ConcurrentHashMap<String, Pair<Long, String?>> =
            get(qualifier = org.koin.core.qualifier.named("workspaceRuntimeTopologyCache"))
        WorkspaceManager(
            baseDir = File(filesRoot, "workspaces"),
            shellRunner = ProotShellRunner(
                nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
            ),
            // 同一份挂载表既用于 PRoot 的 -b 参数, 也用于文件工具的路径解析, 避免两处漂移
            bindMounts = listOf(
                WorkspaceBindMount(
                    source = File(filesRoot, FileFolders.SKILLS).apply { mkdirs() },
                    target = "/skills",
                ),
                WorkspaceBindMount(
                    source = me.rerere.rikkihub.data.files.BuiltinSkills.workspaceMountDescriptor(context),
                    target = "/builtin_skills",
                    required = true,
                ),
                WorkspaceBindMount(
                    source = File(filesRoot, FileFolders.TOOL_OUTPUTS).apply { mkdirs() },
                    target = "/tool_outputs",
                ),
                // 子代理日志与 /tool_outputs 共用暴露开关，不新增 DB 字段。
                WorkspaceBindMount(
                    source = File(filesRoot, FileFolders.SUBAGENT_RUNS).apply { mkdirs() },
                    target = "/subagent_runs",
                ),
                WorkspaceBindMount(
                    source = File(filesRoot, FileFolders.UPLOAD).apply { mkdirs() },
                    target = "/upload",
                ),
                // xdg-open inside the rootfs drops links here; WorkspaceUrlOpener opens them
                WorkspaceBindMount(
                    source = get<WorkspaceUrlOpener>().dir,
                    target = WorkspaceUrlHandoff.GUEST_DIR,
                ),
            ),
            linuxDirResolver = { root ->
                if (runtimeTopologyCache[root]?.second == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED) {
                    sharedLinuxDir
                } else {
                    File(File(File(filesRoot, "workspaces"), root), "linux")
                }
            },
            isSharedRuntimeResolver = { root ->
                runtimeTopologyCache[root]?.second == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED
            },
            sharedLinuxDirProvider = { sharedLinuxDir },
        )
    }

    single { RootfsInstaller(get()) }

    single { WorkspaceRemoteSecretStore(get<Context>()) }

    single { WorkspaceSandboxSecretStore(get<Context>()) }

    single<SandboxIdStore> { RoomSandboxIdStore(dao = get()) }

    single {
        // SandboxSessions derives its own hardened OkHttpClient (no logging interceptors, no redirects).
        SandboxSessions(
            http = get<OkHttpClient>(),
            store = get(),
        )
    }

    single {
        WorkspaceSandboxTargetResolver(
            workspaceDao = get(),
            sandboxConfigDao = get(),
            secretStore = get(),
            sessions = get(),
        )
    }

    single {
        WorkspaceRemoteTargetResolver(
            workspaceDao = get(),
            remoteDao = get(),
            secretStore = get(),
        )
    }

    single {
        val resolver: WorkspaceRemoteTargetResolver = get()
        SshConnectionPool(
            targetProvider = { root -> runBlocking { resolver.resolveByRoot(root) } },
        )
    }

    single {
        val context: Context = get()
        val manager: WorkspaceManager = get()
        LocalWorkspaceBackend(
            manager = manager,
            installer = get(),
            nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
            deviceGuard = runCatching {
                WorkspaceDeviceDirectoryGuard(Environment.getExternalStorageDirectory())
            }.getOrNull(),
            unavailableDeviceNote = File(context.filesDir.canonicalFile, "workspace-device-unavailable.txt"),
        )
    }

    single {
        SshWorkspaceBackend(
            pool = get(),
            localBackend = get(),
            localTempRoot = File(get<Context>().cacheDir, "ssh_tmp").apply { mkdirs() },
        )
    }

    single {
        val resolver: WorkspaceSandboxTargetResolver = get()
        SandboxWorkspaceBackend(
            sessions = get(),
            targetProvider = { root -> runBlocking { resolver.resolveByRoot(root) } },
            localBackend = get(),
            localTempRoot = File(get<Context>().cacheDir, "sandbox_tmp").apply { mkdirs() },
        )
    }

    single { me.rerere.workspace.ssh.SshFolderTransfer(pool = get(), sshBackend = get()) }

    single { ConcurrentHashMap<String, Pair<Long, WorkspaceBackendKind>>() }

    single<WorkspaceBackend> {
        val modeCache: ConcurrentHashMap<String, Pair<Long, WorkspaceBackendKind>> = get()
        val runtimeTopologyCache: ConcurrentHashMap<String, Pair<Long, String?>> =
            get(qualifier = org.koin.core.qualifier.named("workspaceRuntimeTopologyCache"))
        val workspaceDao = get<me.rerere.rikkihub.data.db.dao.WorkspaceDAO>()
        fun kindOf(ws: me.rerere.rikkihub.data.db.entity.WorkspaceEntity): WorkspaceBackendKind = ws.backendKind
        workspaceDao.listFlow()
            .onEach { list ->
                for (ws in list) {
                    val nextKind = kindOf(ws)
                    modeCache.compute(ws.root) { _, prev ->
                        if (prev != null && ws.updatedAt < prev.first) prev else ws.updatedAt to nextKind
                    }
                    val nextRuntimeId = if (ws.remoteEnabled) null else ws.linuxRuntimeId
                    runtimeTopologyCache.compute(ws.root) { _, prev ->
                        if (prev != null && ws.updatedAt < prev.first) prev else ws.updatedAt to nextRuntimeId
                    }
                }
            }
            .launchIn(get<AppScope>())

        RoutingWorkspaceBackend(
            local = get(),
            ssh = get(),
            sandbox = get(),
            selector = { root ->
                modeCache[root]?.second ?: run {
                    val ws = try {
                        runBlocking { workspaceDao.getAll().firstOrNull { it.root == root } }
                    } catch (e: Throwable) {
                        throw IllegalStateException("Failed to resolve workspace backend for root: $root", e)
                    } ?: throw IllegalStateException("Unknown workspace root: $root")
                    val resolved = kindOf(ws)
                    modeCache.compute(ws.root) { _, prev ->
                        if (prev != null && ws.updatedAt < prev.first) prev else ws.updatedAt to resolved
                    }
                    resolved
                }
            },
        )
    }

    single { NoteRepository(get(), get<AppScope>()) }

    single {
        val context = get<Context>()
        me.rerere.rikkihub.data.distill.DistillRepository(
            settingsStore = get(),
            database = get(),
            dao = getOrNull() ?: get<me.rerere.rikkihub.data.db.AppDatabase>().distillDao(),
            restoreGeneration = { me.rerere.rikkihub.data.distill.distillStorageRestoreGeneration(context) },
        )
    }

    single { BoardRepository(dao = get(), assetRoot = java.io.File(get<Context>().filesDir, FileFolders.BOARDS)) }

    single {
        val context: Context = get()
        val modeCache: ConcurrentHashMap<String, Pair<Long, WorkspaceBackendKind>> = get()
        val runtimeTopologyCache: ConcurrentHashMap<String, Pair<Long, String?>> =
            get(qualifier = org.koin.core.qualifier.named("workspaceRuntimeTopologyCache"))
        val koin = this
        WorkspaceRepository(
            dao = get(), manager = get(), settingsStore = get(),
            runtimeGate = get(), sessionInvalidation = get(),
            deviceDirectoryService = get(),
            prepareBuiltinSkillsMount = {
                me.rerere.rikkihub.data.files.BuiltinSkills.workspaceMountSource(context)
            },
            onDeleted = { id ->
                FreehandTranscriptStore.clear(context.noBackupFilesDir, workspaceId = id)
                koin.get<me.rerere.rikkihub.data.workspace.WorkspaceLocalConversion>().forget(id)
                get<WorkspaceRemoteSecretStore>().deleteSecret(id)
            },
            remoteConfigDao = get(),
            sandboxConfigDao = get(),
            sandboxBackend = get(),
            onSandboxDelete = { id, skipRemoteKill, remove ->
                koin.get<WorkspaceSandboxService>().deleteWorkspaceWithSandbox(id, skipRemoteKill, remove)
            },
            onSandboxSecretDeleted = { secretRef ->
                get<WorkspaceSandboxSecretStore>().deleteSecret(secretRef)
            },
            restoreGeneration = { me.rerere.rikkihub.data.sync.restoreGeneration(context.noBackupFilesDir) },
            directSsh = get(),
            runtimeCoordinator = get(),
            runtimeManagerProvider = { koin.get<me.rerere.rikkihub.data.workspace.WorkspaceRuntimeManager>() },
            localWorkspaceManager = get(),
            onTopologyDeleted = { root ->
                modeCache.remove(root)
                runtimeTopologyCache.remove(root)
            },
            onBackendTopologyChanged = { ws ->
                val nextKind = ws.backendKind
                modeCache.compute(ws.root) { _, prev ->
                    if (prev != null && ws.updatedAt < prev.first) prev else ws.updatedAt to nextKind
                }
                val nextRuntimeId = if (ws.remoteEnabled) null else ws.linuxRuntimeId
                runtimeTopologyCache.compute(ws.root) { _, prev ->
                    if (prev != null && ws.updatedAt < prev.first) prev else ws.updatedAt to nextRuntimeId
                }
            },
            deleteRowAndCleanReferences = { id ->
                koin.get<ConversationRepository>().deleteWorkspaceAndCleanLockedConversations(id)
            },
            normalizeLockedConversationsAfterLocal = { id ->
                koin.get<ConversationRepository>().normalizeLockedConversationsAfterLocalConversion(id)
            },
            onWorkspaceBindingsMutated = { mutations ->
                koin.get<me.rerere.rikkihub.service.ChatService>().onLockedWorkspacesMutated(mutations)
            },
            unavailableDeviceNoteFile = File(context.filesDir.canonicalFile, "workspace-device-unavailable.txt"),
            stopBackgroundTasksForWorkspace = { id, reason ->
                koin.get<me.rerere.rikkihub.service.BackgroundShellManager>()
                    .stopAllForWorkspaceOrThrow(id, reason)
            },
            purgeBackgroundTasksForWorkspace = { id ->
                koin.get<me.rerere.rikkihub.service.BackgroundShellManager>()
                    .purgeWorkspaceData(id)
            },
            activeBackgroundTaskCountForWorkspace = { id ->
                koin.get<me.rerere.rikkihub.service.BackgroundShellManager>()
                    .activeTaskCountForWorkspace(id)
            },
            hasUnconfirmedBackgroundTaskForWorkspace = { id ->
                koin.get<me.rerere.rikkihub.service.BackgroundShellManager>()
                    .hasUnconfirmedTasksForWorkspace(id)
            },
        )
    }

    single {
        WorkspaceRemoteService(
            workspaceDao = get(),
            remoteDao = get(),
            secretStore = get(),
            pool = get(),
            repository = get(),
        )
    }

    single {
        WorkspaceSandboxService(
            workspaceDao = get(),
            sandboxConfigDao = get(),
            secretStore = get(),
            sessions = get(),
            repository = get(),
        )
    }

    single {
        SubagentPresetRepository(database = get(), workspaceRepository = get())
    }

    single {
        FilesManager(get(), get(), get(),
            retentionDao = get<me.rerere.rikkihub.data.db.AppDatabase>().attachmentRetentionDao())
    }

    single {
        val manager = get<WorkspaceManager>()
        // The library lists the workspaces (folder per workspace = its files area); kept warm so the
        // service can read it on any thread without touching the database. Workspaces bound to a PC folder
        // are left out: their files live on the PC and change only through the sync.
        val workspaces = get<WorkspaceRepository>().listFlow()
            .map { list ->
                list.filter { !it.remoteEnabled }
                    .map { FileManagerWorkspace(it.name, manager.filesDir(it.root), it.updatedAt) }
            }
            .stateIn(get<AppScope>(), SharingStarted.Eagerly, emptyList())
        // CLI chat histories (one folder per conversation; deleted-but-restorable conversations are hidden).
        val history = get<CliHistory>()
        val untitled = get<Context>().getString(R.string.favorite_page_untitled_conversation)
        val histories = history.ids
            .flatMapLatest { ids ->
                if (ids.isEmpty()) flowOf(emptyList()) else get<ConversationDAO>().observeLightConversationsByIds(ids.toList())
            }
            .map { rows ->
                rows.map { row ->
                    val title = row.title.replace('/', '／').trim().ifEmpty { untitled }
                    FileManagerFolder(row.id, "$title (${row.id.take(8)})", history.filesDir(row.id), row.updateAt)
                }
            }
            .stateIn(get<AppScope>(), SharingStarted.Eagerly, emptyList())
        val context = get<Context>()
        FileManagerService.create(
            context = context,
            filesManager = get(),
            virtualGroups = listOf(
                FileManagerVirtualGroup.workspaces({ context.getString(R.string.file_manager_workspaces_folder) }) { workspaces.value },
                FileManagerVirtualGroup({ context.getString(R.string.file_manager_cli_history_folder) }) { histories.value },
            ),
        ).also { service ->
            histories.onEach { service.changed(FileManagerRoot.Library) }.launchIn(get<AppScope>())
        }
    }

    single { CliHistory(File(get<Context>().filesDir, CliHistory.DIR)) }

    single { me.rerere.rikkihub.data.cli.AgyGuardConfigStore() }

    single { me.rerere.rikkihub.data.cli.AgyProfileStore(File(get<Context>().filesDir, me.rerere.rikkihub.data.cli.AgyProfileStore.DIR)) }

    single {
        me.rerere.rikkihub.data.cli.CliCatalogStore(
            File(get<Context>().filesDir, me.rerere.rikkihub.data.cli.CliCatalogStore.FILE_NAME),
        ).also { store ->
            get<AppScope>().launch { store.ensureLoaded() }
        }
    }

    single { FileManagerPicks() }

    single {
        me.rerere.rikkihub.data.lansync.LanSyncManager(
            context = get(),
            dao = get(),
            workspaceDao = get(),
            workspaceManager = get(),
            appScope = get<AppScope>(),
        )
    }

    single {
        SkillManager(get(), get())
    }
}
