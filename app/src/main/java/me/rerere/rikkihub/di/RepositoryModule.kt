package me.rerere.rikkihub.di

import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.freehand.FreehandTranscriptStore
import me.rerere.rikkihub.data.repository.NoteRepository
import android.content.Context
import android.os.Environment
import me.rerere.rikkihub.data.book.BookReplacer
import me.rerere.rikkihub.data.book.BookStore
import me.rerere.rikkihub.data.book.history.BookHistory
import me.rerere.rikkihub.data.book.history.BookHistoryActions
import me.rerere.rikkihub.data.book.transfer.BookImporter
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
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteSecretStore
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteService
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteTargetResolver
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
import me.rerere.workspace.ssh.RoutingWorkspaceBackend
import me.rerere.workspace.ssh.SshConnectionPool
import me.rerere.workspace.ssh.SshWorkspaceBackend
import me.rerere.workspace.ssh.SyncedBookSshBackend
import me.rerere.workspace.ssh.WorkspaceBackendKind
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
        ConversationRepository(get(), get(), get(), get(), get(), get(), noBackupDir = root, agyProfiles = get()) { id ->
            FreehandTranscriptStore.clear(root, id)
        }
    }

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

    single { me.rerere.rikkihub.data.workspace.WorkspaceRuntimeCoordinator() }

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
        val synced = SyncedBookSshBackend(
            localBackend = get(),
            sshBackend = get(),
            pool = get(),
        )
        val workspaceDao = get<me.rerere.rikkihub.data.db.dao.WorkspaceDAO>()
        val scope = get<AppScope>()
        val history = get<BookHistory>()
        synced.onRemotePulled = { root ->
            scope.launch(Dispatchers.IO) {
                runCatching {
                    val wsId = workspaceDao.getAll().firstOrNull { it.root == root }?.id
                    if (wsId != null) history.scanBooks(setOf(wsId))
                }
            }
        }
        // 拉取要删掉或覆盖的手写稿：动手前按现在的内容留一版（只写进进程、还没存成对象的也补上）
        synced.beforePullReplaces = history::beforeExternalWrite
        synced
    }

    single { me.rerere.workspace.ssh.SshFolderTransfer(pool = get(), sshBackend = get()) }

    single { ConcurrentHashMap<String, Pair<Long, WorkspaceBackendKind>>() }

    single<WorkspaceBackend> {
        val modeCache: ConcurrentHashMap<String, Pair<Long, WorkspaceBackendKind>> = get()
        val runtimeTopologyCache: ConcurrentHashMap<String, Pair<Long, String?>> =
            get(qualifier = org.koin.core.qualifier.named("workspaceRuntimeTopologyCache"))
        val workspaceDao = get<me.rerere.rikkihub.data.db.dao.WorkspaceDAO>()
        fun kindOf(ws: me.rerere.rikkihub.data.db.entity.WorkspaceEntity): WorkspaceBackendKind = when {
            !ws.remoteEnabled -> WorkspaceBackendKind.LOCAL
            ws.bookMode -> WorkspaceBackendKind.SSH_SYNCED_BOOK
            else -> WorkspaceBackendKind.SSH_DIRECT
        }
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
            syncedBook = get(),
            selector = { root ->
                modeCache[root]?.second ?: runCatching {
                    runBlocking { workspaceDao.getAll().firstOrNull { it.root == root }?.let(::kindOf) }
                }.getOrNull() ?: WorkspaceBackendKind.LOCAL
            },
        )
    }

    single { NoteRepository(get(), get<AppScope>()) }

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
            bookHistory = get(),
            prepareBuiltinSkillsMount = {
                me.rerere.rikkihub.data.files.BuiltinSkills.workspaceMountSource(context)
            },
            onDeleted = { id ->
                FreehandTranscriptStore.clear(context.noBackupFilesDir, workspaceId = id)
                koin.get<me.rerere.rikkihub.data.workspace.WorkspaceLocalConversion>().forget(id)
                get<BookStore>().forget(id)
                get<BookReplacer>().forget(id)
                get<BookHistory>().forget(id)
                get<WorkspaceRemoteSecretStore>().deleteSecret(id)
            },
            syncedBookBackend = get(),
            remoteConfigDao = get(),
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
                val nextKind = when {
                    !ws.remoteEnabled -> WorkspaceBackendKind.LOCAL
                    ws.bookMode -> WorkspaceBackendKind.SSH_SYNCED_BOOK
                    else -> WorkspaceBackendKind.SSH_DIRECT
                }
                modeCache.compute(ws.root) { _, prev ->
                    if (prev != null && ws.updatedAt < prev.first) prev else ws.updatedAt to nextKind
                }
                val nextRuntimeId = if (ws.remoteEnabled) null else ws.linuxRuntimeId
                runtimeTopologyCache.compute(ws.root) { _, prev ->
                    if (prev != null && ws.updatedAt < prev.first) prev else ws.updatedAt to nextRuntimeId
                }
                // 绑定或解除电脑目录后书稿换了目录（镜像 / 手机本地稿），文件索引缓存按新目录重量
                runCatching { get<BookStore>().forget(ws.id) }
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
        BookStore(
            repository = get(),
            cacheDir = File(get<Context>().cacheDir, "book_index"),
        )
    }

    single { BookImporter(store = get()) }

    single {
        BookReplacer(
            store = get(),
            undoDir = File(get<Context>().noBackupFilesDir, "book_undo"),
            history = get(),
            runtimeGate = get(),
        )
    }

    // Started in RikkihubApp (write observer, book list, foreground scans).
    single { BookHistory(scope = get<AppScope>(), monotonic = android.os.SystemClock::elapsedRealtime) }

    single {
        me.rerere.rikkihub.data.lansync.LanSyncManager(
            context = get(),
            dao = get(),
            workspaceDao = get(),
            workspaceManager = get(),
            bookHistory = get(),
            appScope = get<AppScope>(),
        )
    }

    single { BookHistoryActions(store = get(), history = get()) }
    single { me.rerere.rikkihub.data.book.history.TurnReviewActions(store = get(), history = get()) }
    single {
        me.rerere.rikkihub.data.book.history.BookBranchActions(
            store = get(),
            history = get(),
            replacer = get(),
            runtimeGate = get(),
        )
    }

    single {
        SkillManager(get(), get())
    }
}
