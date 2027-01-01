package me.rerere.rikkihub.di

import com.google.firebase.Firebase
import com.google.firebase.analytics.analytics
import com.google.firebase.crashlytics.crashlytics
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.serialization.json.Json
import android.content.Context
import me.rerere.rikkihub.AppForegroundSignal
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.RikkihubApp
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.fonts.FontDownloadService
import me.rerere.rikkihub.data.fonts.okHttpFontFetcher
import java.io.File
import me.rerere.rikkihub.claudelife.ClaudeLifeManager
import me.rerere.rikkihub.data.cli.AcpSessionManager
import me.rerere.rikkihub.data.ai.tools.local.LocalTools
import me.rerere.rikkihub.data.ai.tools.ChatToolFactory
import me.rerere.rikkihub.data.ai.qubagu.Qubagu
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.creator.definition.AssistantRegistry
import me.rerere.rikkihub.data.creator.runtime.CreatorToolSurface
import me.rerere.rikkihub.data.creator.storage.CreatorReadDomain
import me.rerere.rikkihub.data.event.AppEventBus
import me.rerere.rikkihub.data.workspace.WorkspaceLegacySessionInvalidation
import me.rerere.rikkihub.data.workspace.AndroidWorkspaceDeviceStorage
import me.rerere.rikkihub.data.workspace.WorkspaceDeviceDirectoryService
import me.rerere.rikkihub.data.workspace.WorkspaceDeviceStorage
import me.rerere.rikkihub.data.workspace.WorkspaceDeviceUsage
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.rikkihub.data.workspace.WorkspaceEnvSetupService
import me.rerere.rikkihub.data.workspace.WorkspaceRootfsInstallService
import me.rerere.rikkihub.data.workspace.WorkspaceLocalConversion
import me.rerere.rikkihub.service.workspaceTransferKeepAlive
import me.rerere.rikkihub.service.WebServerController
import me.rerere.rikkihub.data.privilege.PrivilegeLocalStore
import me.rerere.rikkihub.data.privilege.PrivilegeService
import me.rerere.rikkihub.service.AssistiveKeepAliveCoordinator
import me.rerere.rikkihub.ui.floating.assistive.AssistiveActivityBridge
import me.rerere.rikkihub.ui.floating.assistive.AssistiveActionExecutor
import me.rerere.rikkihub.ui.floating.assistive.AssistiveBallWindowController
import me.rerere.rikkihub.ui.floating.assistive.AssistiveChatTargetTracker
import me.rerere.rikkihub.service.ChatNotificationManager
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceTerminalSessionManager
import me.rerere.rikkihub.ui.pages.translator.TranslatorDraftStore
import me.rerere.rikkihub.web.routes.WebWorkspaceTerminalManager
import me.rerere.rikkihub.utils.EmojiData
import me.rerere.rikkihub.utils.EmojiUtils
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.SoundEffectPlayer
import me.rerere.rikkihub.web.WebServerManager
import me.rerere.tts.provider.TTSManager
import org.koin.dsl.module
import me.rerere.rikkihub.service.MediaCreationService

val appModule = module {
    single<Json> { JsonInstant }

    single { WorkspaceLegacySessionInvalidation() }
    single<WorkspaceDeviceStorage> { AndroidWorkspaceDeviceStorage(context = get()) }
    single {
        WorkspaceDeviceDirectoryService(
            storage = get(),
            mountDao = get(),
            workspaceDao = get(),
            gate = get(),
            sessionInvalidation = get(),
            usage = get(),
        )
    }

    // 设备目录 busy 探针桥：ChatService 注册「已派发未准入生成 + 无 job 待审批」，
    // WorkspaceDeviceDirectoryService.rejectIfBusy 在 admissionMutex 内消费。
    single { WorkspaceDeviceUsage() }

    single {
        AppEventBus()
    }

    single {
        LocalTools(get(), get(), get(), get())
    }

    single {
        AppScope()
    }

    single {
        AppForegroundSignal()
    }

    single {
        TranslatorDraftStore(
            context = get(),
            appScope = get(),
        )
    }

    single<EmojiData> {
        EmojiUtils.loadEmoji(get())
    }

    single {
        TTSManager(get(), get())
    }

    single {
        Firebase.crashlytics
    }

    single {
        Firebase.analytics
    }

    single {
        SoundEffectPlayer(get())
    }

    single {
        WorkspaceTerminalSessionManager(get(), get(), workspaceRepository = get())
    }

    single {
        AcpSessionManager(get(), get(), get(), get(), get(), get()).also { manager ->
            get<AppForegroundSignal>().attachForeground { inForeground ->
                manager.onAppBackgroundChanged(!inForeground)
            }
        }
    }

    single {
        WebWorkspaceTerminalManager(get(), get())
    }

    single {
        val koin = this
        me.rerere.rikkihub.service.BackgroundShellManager(
            context = get(),
            appScope = get(),
            workspaceRepositoryProvider = { koin.get() },
            receiptDaoProvider = { koin.get<me.rerere.rikkihub.data.db.AppDatabase>().operationReceiptDao() },
            conversationDaoProvider = { koin.get() },
        )
    }

    single {
        val context: Context = get()
        val appTerminals = get<WorkspaceTerminalSessionManager>()
        val webTerminals = get<WebWorkspaceTerminalManager>()
        val cliSessions = get<AcpSessionManager>()
        val runtimeTopologyCache: java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String?>> =
            get(qualifier = org.koin.core.qualifier.named("workspaceRuntimeTopologyCache"))
        val koin = this
        me.rerere.rikkihub.data.workspace.WorkspaceRuntimeManager(
            filesRoot = context.filesDir.canonicalFile,
            cacheDir = context.cacheDir.canonicalFile,
            workspaceManager = get(),
            installer = get(),
            dao = get(),
            runtimeGate = get(),
            coordinator = get(),
            scope = get<AppScope>(),
            onTopologyChanged = { ws ->
                val nextRuntimeId = if (ws.remoteEnabled) null else ws.linuxRuntimeId
                runtimeTopologyCache.compute(ws.root) { _, prev ->
                    if (prev != null && ws.updatedAt < prev.first) prev else ws.updatedAt to nextRuntimeId
                }
            },
            closeRuntimeSessions = { runtimeKey, participants ->
                koin.get<WorkspaceEnvSetupService>().cancelRunningAndAwait(runtimeKey)
                for ((wsId, root) in participants) {
                    koin.get<me.rerere.rikkihub.service.BackgroundShellManager>()
                        .stopAllForWorkspaceOrThrow(wsId, me.rerere.rikkihub.service.BackgroundShellManager.REASON_RUNTIME_REVOKED)
                    appTerminals.closeWorkspace(root)
                    webTerminals.closeWorkspace(wsId)
                    cliSessions.closeWorkspace(wsId)
                    if (root != wsId) {
                        webTerminals.closeWorkspace(root)
                        cliSessions.closeWorkspace(root)
                    }
                }
            },
            nativeLibraryDir = java.io.File(context.applicationInfo.nativeLibraryDir),
            urlHandoffDir = get<me.rerere.rikkihub.data.workspace.WorkspaceUrlOpener>().dir,
        )
    }

    // Rootfs 安装改为服务级任务（App 工作区页与 Web 共用，离开页面不中断）
    single {
        val appTerminals = get<WorkspaceTerminalSessionManager>()
        val webTerminals = get<WebWorkspaceTerminalManager>()
        val cliSessions = get<AcpSessionManager>()
        val koin = this
        WorkspaceRootfsInstallService(
            repository = get(),
            scope = get<AppScope>(),
            closeSessions = { workspaceId, root ->
                koin.get<WorkspaceEnvSetupService>().cancelRunningAndAwait(workspaceId)
                koin.get<me.rerere.rikkihub.service.BackgroundShellManager>()
                    .stopAllForWorkspaceOrThrow(workspaceId, me.rerere.rikkihub.service.BackgroundShellManager.REASON_RUNTIME_REVOKED)
                appTerminals.closeWorkspace(root)
                webTerminals.closeWorkspace(workspaceId)
                cliSessions.closeWorkspace(workspaceId)
            },
            runtimeManager = get(),
            onRuntimeChanged = { key ->
                koin.get<WorkspaceEnvSetupService>().invalidateEnvStatus(key)
            },
        )
    }

    // 远程工作区「转为本地」与「同步回电脑」（服务级任务，App 与 Web 共用）
    single {
        val context = get<Context>()
        WorkspaceLocalConversion(
            repository = get(),
            storedTarget = get<me.rerere.rikkihub.data.workspace.WorkspaceRemoteTargetResolver>()::resolveStored,
            pool = get(),
            transfer = get(),
            manager = get(),
            scope = get<AppScope>(),
            asideName = { name -> context.getString(me.rerere.rikkihub.R.string.workspace_convert_aside_name, name) },
            keepAlive = workspaceTransferKeepAlive(context),
        )
    }

    // 工作区基础环境一键配置（服务级任务，离开页面不中断；支持 0 工作区共享环境）
    single {
        WorkspaceEnvSetupService(
            repository = get(),
            rootfsInstallService = get(),
            scope = get<AppScope>(),
            prefs = get<Context>().getSharedPreferences("workspace_env", Context.MODE_PRIVATE),
            runtimeManager = get(),
            nativeLibraryDir = File(get<Context>().applicationInfo.nativeLibraryDir),
        )
    }

    // 编辑器/聊天可选字体按需下载（服务级任务，App 与 Web 共用）
    single {
        FontDownloadService(
            fontsRoot = File(get<Context>().filesDir, FileFolders.FONTS),
            scope = get<AppScope>(),
            fetcher = okHttpFontFetcher(get()),
        )
    }

    // 生成通知与业务解耦：ChatService 只发事件，通知由这里消费；
    // createdAtStart 保证进程启动即订阅，否则后台生成的事件会因无订阅者而丢失
    single(createdAtStart = true) {
        ChatNotificationManager(
            context = get(),
            appScope = get(),
            eventBus = get(),
            settingsStore = get(),
        )
    }

    single { WebServerController(get(), get(), get(), lazy { get<WebServerManager>() }) }
    single { PrivilegeLocalStore(get<Context>()) }
    single { PrivilegeService(get(), get()) }
    single {
        me.rerere.rikkihub.data.ocr.PaddleOcrRuntime(
            context = get<Context>(),
            okHttpClient = get(),
            runtimeScope = get<AppScope>(),
        )
    }
    single { me.rerere.rikkihub.service.capture.AccessibilityScreenshotScheduler.createDefault() }
    single {
        me.rerere.rikkihub.service.capture.ScreenCaptureManager(
            context = get(),
            accessibilityScheduler = get(),
            privilegeLocalStore = get(),
            privilegeService = get(),
        )
    }
    single {
        me.rerere.rikkihub.service.autotranslate.AutoScreenTranslateController(
            app = get(),
            scope = get(),
            settingsStore = get(),
            privilegeLocal = get(),
            accessibilityScheduler = get(),
            screenCaptureManager = get(),
            ocrRuntime = get(),
            lazyTranslationHandler = lazy { get() },
        )
    }
    single { AssistiveKeepAliveCoordinator(get(), get(), get(), get(), get(), get()) }
    single { AssistiveActivityBridge(get(), get()) }
    single { AssistiveChatTargetTracker() }
    single {
        AssistiveActionExecutor(
            app = get(),
            scope = get(),
            bridge = get(),
            settingsStore = get(),
            service = lazy { get() },
            conversations = lazy { get() },
            repository = lazy { get() },
            web = lazy { get() },
        )
    }
    single(createdAtStart = true) {
        AssistiveBallWindowController(
            app = get(),
            scope = get(),
            settingsStore = get(),
            privilegeLocal = get(),
            lazyChatService = lazy { get() },
            tracker = get(),
            actions = get(),
            lazyNotes = lazy { get() },
            lazyTranslationRunner = lazy { get() },
            lazyOcrRuntime = lazy { get() },
            lazyScreenCapture = lazy { get() },
            lazyAutoTranslate = lazy { get() },
        )
    }

    single { me.rerere.rikkihub.data.projects.ProjectStore(get(), get(), get(), get<AppScope>()) }
    single { me.rerere.rikkihub.data.board.WorkLedger(get()) }
    single { me.rerere.rikkihub.data.vault.WorkVault(get(), get(), get()) }
    single { get<ChatToolFactory>().approvals }
    single {
        ChatToolFactory(
            projects = get(),
            workVault = get(),
            memoryRepository = get(),
            conversationRepository = get(),
            localTools = get(),
            mcpManager = get(),
            skillManager = get(),
            workspaceRepository = get(),
            context = get(),
            settingsStore = get(),
            generationLoop = get(),
            qubagu = Qubagu(get<TavernRuntime>().regexFactory),
            creatorSkill = get(),
            filesManager = get(),
            agyHost = get(),
            subagentPresetRepository = get(),
            usageRecorder = get(),
            boards = get(),
            boardWorker = get(),
            backgroundShellManager = get(),
        )
    }

    // ---- 创造域 ----

    single { AssistantRegistry() }
    single {
        me.rerere.rikkihub.data.creator.CreatorSkillService(
            context = get(), scope = get(), settings = get(), conversations = get(), surface = get(),
            management = lazy { get() }, characters = get(), chat = lazy { get() },
        )
    }

    single {
        CreatorToolSurface(
            readDomain = get(),
            bridge = get(),
            providerTester = me.rerere.rikkihub.data.creator.runtime.CreatorProviderTester(
                settingsProvider = { get<me.rerere.rikkihub.data.datastore.SettingsStore>().settingsFlow.value },
                client = me.rerere.rikkihub.data.creator.runtime.CreatorProviderTester.ManagerClient(get()),
            ),
        )
    }

    single {
        val conversations = get<me.rerere.rikkihub.data.repository.ConversationRepository>()
        CreatorReadDomain(
            json = get(),
            settingsProvider = {
                get<me.rerere.rikkihub.data.datastore.SettingsStore>().settingsFlow.value
            },
            assistantRegistry = get(),
            managementRead = { get<me.rerere.rikkihub.data.management.runtime.ManagementRuntime>().readPort },
            boardAssetPort = get(),
            boards = get(),
            conversationLister = { filter, offset, limit ->
                conversations.managedConversationPage(
                    me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition.ID, filter, offset, limit,
                ).map {
                    me.rerere.rikkihub.data.creator.storage.CreatorConversationRow(
                        id = it.id, assistantId = it.assistantId, title = it.title,
                        updateAtMillis = it.updateAt, pinned = it.isPinned, deleted = it.deletedAt != null,
                    )
                }
            },
        )
    }

    // ---- 管理链：提案/原生批准/协调器/三存储网关 ----
    single {
        val context = get<android.content.Context>()
        val mutationRuntime = me.rerere.rikkihub.data.mutation.MutationRuntime.forContext(context)
        val startupFences = (context.applicationContext as? RikkihubApp)?.startupFences
        val scope = this
        me.rerere.rikkihub.data.management.runtime.ManagementRuntime(
            root = java.io.File(context.noBackupFilesDir, "management"),
            settingsStore = get(),
            mutationRuntime = mutationRuntime,
            roomBackend = me.rerere.rikkihub.data.management.runtime.AppRoomManagementBackend(
                chatService = { scope.get<me.rerere.rikkihub.service.ChatService>() },
                conversations = get(),
                subagents = get(),
                workspaces = get(),
                mutationRuntime = mutationRuntime,
                characters = get(),
            ),
            skillsBackend = me.rerere.rikkihub.data.management.runtime.AppSkillsBackend(
                filesRoot = context.filesDir,
                receiptsDir = java.io.File(context.noBackupFilesDir, "management/receipts/files"),
                mutationRuntime = mutationRuntime,
            ),
            boardAssetPort = get(),
            cipher = me.rerere.rikkihub.data.management.recovery.AesGcmPayloadCipher.android(),
            mutationAccepted = { me.rerere.rikkihub.data.management.runtime.ManagementReadiness.mutationBaseAccepted },
            definitionVersion = { me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition.DEFINITION_VERSION },
            sharedFenceStore = startupFences?.fenceStore,
            sharedFences = startupFences?.fences,
        )
    }

    single {
        me.rerere.rikkihub.data.creator.runtime.CreatorManagementBridge(
            runtime = { get<me.rerere.rikkihub.data.management.runtime.ManagementRuntime>() },
            json = me.rerere.rikkihub.utils.JsonInstant,
        )
    }

    // claudelife（缓存保活）：Koin single。全局配置读取、各会话 warmer 创建、
    // 经 ProviderManager 的 provider 流式适配器重放。ChatService 构造注入。
    single {
        ClaudeLifeManager(
            appScope = get(),
            settingsStore = get(),
            providerManager = get(),
            usageRecorder = get(),
        )
    }

    // 酒馆引擎：宏、JS 正则（QuickJS）与分词，进程内共享一份
    single { me.rerere.rikkihub.data.ai.tavern.TavernRuntime() }

    single {
        val context = get<android.content.Context>()
        val mutationRuntime = me.rerere.rikkihub.data.mutation.MutationRuntime.forContext(context)
        me.rerere.rikkihub.data.management.ports.BoardAssetManagementPort(
            presetRegistry = get(),
            receiptsDir = java.io.File(context.noBackupFilesDir, "management/receipts/board_assets"),
            epochProvider = { mutationRuntime.epochs.epoch(me.rerere.rikkihub.data.mutation.MutationDomain.SKILLS_FILES) },
        )
    }

    single<me.rerere.rikkihub.data.board.BoardSnapshotRenderer> {
        me.rerere.rikkihub.ui.pages.chat.board.BoardOffscreenRenderer(
            context = get(),
            repository = get(),
            presetRegistry = get(),
        )
    }

    single {
        me.rerere.rikkihub.data.board.BoardMediaGenCoordinator(
            repository = get(),
            settingsStore = get(),
            mediaGenerationManager = get(),
            providerManager = get(),
            okHttpClient = get(),
            appScope = get(),
        )
    }

    single {
        val context = get<Context>()
        me.rerere.rikkihub.data.board.BoardWorker(
            statusContext = context,
            readGuide = { context.assets.open("board/guide.md").bufferedReader().use { it.readText() } },
            settingsStore = get(),
            repository = get(),
            templates = get(),
            agent = me.rerere.rikkihub.data.board.BoardAgent(get()),
            agyHost = get(),
            usageRecorder = get(),
            presetRegistry = get(),
            snapshotRenderer = get(),
        )
    }

    single {
        me.rerere.rikkihub.data.board.CompanionEngine(
            filesDir = get<Context>().filesDir,
            settingsStore = get(),
            dao = get(),
            boards = get(),
            generationLoop = get(),
            worker = get(),
            templates = get(),
            appScope = get(),
            library = get(),
            chatTools = get(),
            materialize = { id -> get<ChatService>().materializeConversation(id) },
            pendingChats = { get<me.rerere.rikkihub.data.db.dao.ConversationDAO>().getConversationsWithCompanionInbox() },
            submitWork = { row -> get<ChatService>().work?.submitInbox(row) == true },
            workLedger = get(),
            statusContext = get<Context>(),
            // Resolved at call time: ChatService itself depends on the companion.
            mainChat = { id -> get<ChatService>().boardStewardView(id) },
            agyHost = get(),
            agyTarget = { conversation -> get<ChatService>().boardAgyTarget(conversation) },
            mainProblem = { chat, assistant, model -> get<ChatService>().collaborationMainProblem(chat, assistant, model) },
            usageRecorder = get(),
        )
    }

    single {
        me.rerere.rikkihub.data.board.BoardAgyHost(
            context = get(),
            manager = get(),
            stewards = get(),
            work = get<me.rerere.rikkihub.data.db.AppDatabase>().workDao(),
            appScope = get(),
        ).also { host ->
            get<AppForegroundSignal>().attachForeground { inForeground ->
                host.onAppBackgroundChanged(!inForeground)
            }
        }
    }

    single { me.rerere.rikkihub.data.board.BoardTemplates(get()) }
    single { me.rerere.rikkihub.data.board.BoardPresetRegistry(get()) }
    single { me.rerere.rikkihub.data.board.BoardPackCodec(get()) }

    single {
        ChatService(
            projects = get(),
            context = get(),
            appScope = get(),
            appEventBus = get(),
            settingsStore = get(),
            conversationRepo = get(),
            memoryRepository = get(),
            memoryConsolidationScheduler = get(),
            generationLoop = get(),
            translationHandler = get(),
            templateTransformer = get(),
            providerManager = get(),
            chatToolFactory = get(),
            mcpManager = get(),
            filesManager = get(),
            workspaceRepository = get(),
            folderRepository = get(),
            claudeLifeManager = get(),
            workspaceDeviceUsage = get(),
            tavernRuntime = get(),
            characterRepository = get(),
            usageRecorder = get(),
            fileManager = get(),
            acpSessionManager = get(),
            skillManager = get(),
            noteRepository = get(),
            boardRepository = get(),
            boardSteward = get(),
            agyGuardConfigStore = get(),
            agyProfileStore = get(),
            ledger = get(),
            backgroundShellManager = get(),
        )
    }

    single {
        MediaCreationService(
            context = get(),
            appScope = get(),
            settingsStore = get(),
            repository = get(),
            manager = get(),
            remoteFileStore = get(),
            okHttpClient = get(),
            usageRecorder = get(),
        )
    }

    // ---- 提炼域 ----

    single {
        me.rerere.rikkihub.data.distill.DistillTemplateLoader(context = get<Context>())
    }

    single {
        me.rerere.rikkihub.data.distill.DistillMaterialService(
            database = get(),
            store = get(),
            importDirectory = java.io.File(get<Context>().cacheDir, "distill-import"),
        )
    }

    single {
        me.rerere.rikkihub.data.distill.DistillJobService(
            context = get(),
            appScope = get<AppScope>(),
            database = get(),
            settingsStore = get(),
            providerManager = get(),
            usageRecorder = get(),
            materials = get(),
            materialStore = get(),
            templateLoader = get(),
        )
    }

    single {
        me.rerere.rikkihub.data.distill.DistillMergeService(
            context = get(),
            database = get(),
            settingsStore = get(),
        )
    }

    single {
        me.rerere.rikkihub.data.distill.DistillMarkdownService(
            database = get(),
            store = get(),
            exportDirectory = java.io.File(
                get<Context>().cacheDir,
                me.rerere.rikkihub.data.distill.DistillMarkdownService.EXPORT_DIR_NAME,
            ),
        )
    }

    single {
        val context = get<Context>()
        me.rerere.rikkihub.data.distill.DistillPdfService(
            context = context,
            appScope = get<AppScope>(),
            database = get(),
            materials = get(),
            materialStore = get(),
            ocrRuntime = get(),
            importDirectory = java.io.File(context.cacheDir, "distill-pdf"),
        )
    }

    single {
        me.rerere.rikkihub.data.distill.DistillTrialService(
            context = get(),
            appScope = get<AppScope>(),
            database = get(),
            repository = get(),
            settingsStore = get(),
            providerManager = get(),
            usageRecorder = get(),
            runtime = get(),
            templates = get(),
            engine = get(),
        )
    }

    single {
        me.rerere.rikkihub.data.distill.DistillRefineService(
            context = get(),
            appScope = get<AppScope>(),
            database = get(),
            settingsStore = get(),
            providerManager = get(),
            usageRecorder = get(),
            materials = get(),
            materialStore = get(),
        )
    }

    single {
        me.rerere.rikkihub.data.distill.DistillSelectionService(
            context = get(),
            appScope = get<AppScope>(),
            database = get(),
            settingsStore = get(),
            providerManager = get(),
            usageRecorder = get(),
            materials = get(),
            materialStore = get(),
            jobService = get(),
            templateLoader = get(),
        )
    }

    single {
        me.rerere.rikkihub.data.distill.DistillAdjustmentService(
            context = get(),
            appScope = get<AppScope>(),
            database = get(),
            repository = get(),
            settingsStore = get(),
            providerManager = get(),
            usageRecorder = get(),
            materialStore = get(),
        )
    }

    single {
        me.rerere.rikkihub.data.distill.DistillHabitService(
            context = get(),
            appScope = get<AppScope>(),
            repository = get(),
            settingsStore = get(),
            providerManager = get(),
            usageRecorder = get(),
        )
    }

    single {
        me.rerere.rikkihub.data.distill.DistillFurnaceService(
            context = get(),
            appScope = get<AppScope>(),
            database = get(),
            repository = get(),
            settingsStore = get(),
            providerManager = get(),
            usageRecorder = get(),
            templateLoader = get(),
        )
    }

    single {
        me.rerere.rikkihub.data.distill.DistillTextSplitService(
            context = get(),
            appScope = get<AppScope>(),
            repository = get(),
            settingsStore = get(),
            providerManager = get(),
            usageRecorder = get(),
        )
    }

    single {
        me.rerere.rikkihub.data.distill.DistillTrialInputs(
            context = get(),
            runtime = get(),
            templates = get(),
            engine = get(),
        )
    }

    single {
        me.rerere.rikkihub.data.distill.DistillSessionService(
            context = get(),
            appScope = get<AppScope>(),
            database = get(),
            repository = get(),
            settingsStore = get(),
            providerManager = get(),
            usageRecorder = get(),
            templateLoader = get(),
            trialInputs = get(),
            materialStore = get(),
        )
    }

    single {
        WebServerManager(
            context = get(),
            appScope = get(),
            chatService = get(),
            conversationRepo = get(),
            folderRepo = get(),
            settingsStore = get(),
            filesManager = get(),
            memoryRepo = get(),
            providerManager = get(),
            workspaceRepository = get(),
            terminalManager = get(),
            favoriteRepo = get(),
            translationHandler = get(),
            deviceService = get(),
            deviceStorage = get(),
            subagentPresetRepository = get(),
            skillManager = get(),
            rootfsInstallService = get(),
            fontDownloadService = get(),
            translationHistoryRepo = get(),
            memoryScheduler = get(),
            tavernRuntime = get(),
            creatorSkill = get(),
            characterRepository = get(),
            characterService = get(),
            usageStats = me.rerere.rikkihub.web.routes.WebUsageStats(
                recorder = get(),
                service = get(),
                quotaTracker = get(),
                usageDao = get(),
                conversationDao = get(),
                messageNodeDao = get(),
            ),
            fileManager = get(),
            remoteService = get(),
            sandboxService = get(),
            backgroundShellManager = get(),
            acpSessionManager = get(),
            envSetupService = get(),
            localConversion = get(),
            lanSync = get(),
            modelsDevUpdater = get(),
            codexOAuth = get(),
            boardServices = me.rerere.rikkihub.web.routes.WebBoardServices(
                context = get(), templates = get(), registry = get(), codec = get(), renderer = get(), worker = get(),
            ),
            boardMediaGenCoordinator = get(),
            draftHandoffs = get(),
            distillServices = run {
                val backupManager = get<me.rerere.rikkihub.data.sync.BackupManager>()
                me.rerere.rikkihub.web.routes.WebDistillServices(
                    repository = get(),
                    coverStore = get(),
                    materials = get(),
                    templateLoader = get(),
                    jobService = get(),
                    mergeService = get(),
                    appScope = get<AppScope>(),
                    canSweepCovers = { !backupManager.isBusy && !backupManager.hasPendingRestore() },
                    selectionService = get(),
                    refineService = get(),
                    trialService = get(),
                    markdownService = get(),
                    pdfService = get(),
                    habitService = get(),
                    adjustmentService = get(),
                    furnaceService = get(),
                    splitService = get(),
                    sessionService = get(),
                )
            },
            boardChanges = merge(
                get<me.rerere.rikkihub.data.db.AppDatabase>().invalidationTracker.createFlow(
                    "board",
                    "board_revision",
                    "board_conversation_binding",
                    "board_assistant_binding",
                    "board_session",
                    "board_steward",
                ).map { },
                get<me.rerere.rikkihub.data.board.BoardPresetRegistry>().catalog.map { },
            ),
        )
    }
}
