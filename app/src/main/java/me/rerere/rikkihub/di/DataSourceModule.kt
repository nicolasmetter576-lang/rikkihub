package me.rerere.rikkihub.di

import me.rerere.rikkihub.data.ai.ModelsDevUpdater
import me.rerere.rikkihub.data.ai.QuotaTracker
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.update.AppUpdateChecker
import android.content.Context
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.HttpHeaders
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.GenerationTrace.Companion.generationCalls
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextRequestCapture
import me.rerere.common.http.AcceptLanguageBuilder
import me.rerere.rikkihub.ui.hooks.readBooleanPreference
import me.rerere.rikkihub.utils.fromAndroid
import me.rerere.rikkihub.AppForegroundSignal
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.cli.AntigravityCliProvider
import me.rerere.rikkihub.data.cli.AntigravityCliRuntime
import me.rerere.rikkihub.BuildConfig
import me.rerere.rikkihub.data.ai.AIRequestInterceptor
import me.rerere.rikkihub.data.ai.RequestLoggingInterceptor
import me.rerere.rikkihub.data.ai.SENSITIVE_HEADER_NAMES
import me.rerere.rikkihub.data.ai.SENSITIVE_QUERY_PARAMS
import me.rerere.rikkihub.data.ai.transformers.AssistantTemplateLoader
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import me.rerere.rikkihub.data.ai.GenerationLoop
import me.rerere.rikkihub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkihub.data.ai.MemoryConsolidator
import me.rerere.rikkihub.data.ai.generationLoopDreamRunner
import me.rerere.rikkihub.service.memoryDreamKeepAlive
import me.rerere.rikkihub.data.ai.TranslationHandler
import me.rerere.rikkihub.data.ai.TranslationRunner
import me.rerere.rikkihub.data.ai.polish.PromptPolishHandler
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoHandler
import me.rerere.rikkihub.data.ai.zaizao.ZaizaoHandler
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceTuiqiaoCache
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceZaizaoCache
import me.rerere.rikkihub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkihub.data.codex.CodexAccountRepository
import me.rerere.rikkihub.data.codex.CodexSockets
import me.rerere.rikkihub.data.codex.CodexCredentialStore
import me.rerere.rikkihub.data.codex.CodexOAuthManager
import me.rerere.rikkihub.data.codex.CodexProvider
import me.rerere.rikkihub.data.siwc.SiwcAccounts
import me.rerere.rikkihub.data.siwc.SiwcProvider
import me.rerere.ai.provider.providers.antigravity.AntigravityChatApi
import me.rerere.ai.provider.providers.devin.DevinChatApi
import me.rerere.rikkihub.data.antigravity.AntigravityAccountRepository
import me.rerere.rikkihub.data.antigravity.AntigravityCredentialStore
import me.rerere.rikkihub.data.antigravity.AntigravityOAuthManager
import me.rerere.rikkihub.data.antigravity.AntigravityProvider
import me.rerere.rikkihub.data.devin.DevinAccountRepository
import me.rerere.rikkihub.data.devin.DevinCredentialStore
import me.rerere.rikkihub.data.devin.DevinOAuthManager
import me.rerere.rikkihub.data.devin.DevinProvider
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.sync.BackupDeviceStateStore
import me.rerere.rikkihub.data.sync.BackupManager
import me.rerere.rikkihub.data.sync.BackupPasswordStore
import me.rerere.rikkihub.data.sync.LocalSnapshotScheduler
import me.rerere.rikkihub.data.sync.LocalSnapshotService
import me.rerere.rikkihub.data.sync.LocalSnapshotSkipReason
import me.rerere.rikkihub.data.sync.LocalSnapshotStore
import me.rerere.rikkihub.data.db.AppDatabaseFactory
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.distill.DistillCoverStore
import me.rerere.rikkihub.data.distill.DistillMaterialStore
import me.rerere.rikkihub.data.db.fts.MessageFtsManager
import me.rerere.rikkihub.data.ai.mcp.McpManager
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.web.WebServerManager
import me.rerere.rikkihub.data.network.SettingsProxySelector
import me.rerere.rikkihub.data.network.SettingsProxyAuthenticator
import me.rerere.rikkihub.data.network.SettingsSocks5Authenticator
import me.rerere.rikkihub.data.sync.webdav.WebDavSync
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.search.SearchService
import me.rerere.rikkihub.data.sync.S3Sync
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.logging.HttpLoggingInterceptor
import org.koin.core.qualifier.named
import org.koin.dsl.module
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import me.rerere.mediagen.provider.MediaGenerationManager
import me.rerere.rikkihub.data.remote.RemoteFileStore

const val FORCE_HTTP1_PREFERENCE = "network_force_http1"

internal fun OkHttpClient.Builder.applyForceHttp1(forceHttp1: Boolean): OkHttpClient.Builder = apply {
    if (forceHttp1) {
        protocols(listOf(Protocol.HTTP_1_1))
    }
}

val dataSourceModule = module {
    single {
        SettingsStore(context = get(), scope = get())
    }

    single {
        val context: Context = get()
        AppDatabaseFactory.create(context)
    }

    single {
        AssistantTemplateLoader(settingsStore = get())
    }

    single {
        PebbleEngine.Builder()
            .loader(get<AssistantTemplateLoader>())
            .defaultLocale(Locale.getDefault())
            .autoEscaping(false)
            .build()
    }

    single { TemplateTransformer(engine = get(), settingsStore = get()) }

    single {
        get<AppDatabase>().conversationDao()
    }

    single {
        get<AppDatabase>().memoryDao()
    }

    single {
        get<AppDatabase>().memoryConsolidationDao()
    }

    single {
        get<AppDatabase>().genMediaDao()
    }

    single {
        get<AppDatabase>().messageNodeDao()
    }

    single {
        get<AppDatabase>().managedFileDao()
    }

    single {
        get<AppDatabase>().noteDao()
    }

    single {
        get<AppDatabase>().favoriteDao()
    }

    single {
        get<AppDatabase>().workspaceDao()
    }

    single {
        get<AppDatabase>().lanSyncDao()
    }

    single {
        get<AppDatabase>().boardDao()
    }

    single {
        get<AppDatabase>().boardStewardDao()
    }

    single {
        get<AppDatabase>().workspaceDeviceMountDao()
    }

    single {
        get<AppDatabase>().workspaceRemoteConfigDao()
    }

    single {
        get<AppDatabase>().workspaceSandboxConfigDao()
    }

    single {
        get<AppDatabase>().subagentPresetLibraryDao()
    }

    single {
        get<AppDatabase>().folderDao()
    }

    single {
        get<AppDatabase>().translationHistoryDao()
    }

    single {
        get<AppDatabase>().mediaCreationDao()
    }

    single {
        get<AppDatabase>().characterDao()
    }

    single {
        get<AppDatabase>().usageRecordDao()
    }

    single {
        get<AppDatabase>().distillDao()
    }

    single {
        val koin = this
        UsageRecorder(
            dao = get(),
            scope = get<AppScope>(),
            onAccountUsage = { key ->
                koin.get<QuotaTracker>().onAccountUsage(key)
            },
            spendGuard = me.rerere.rikkihub.data.ai.ProviderSpendGuard(
                context = get(),
                settingsStore = get(),
                stats = get(),
                eventBus = get(),
            ),
            quotaDispatcher = kotlinx.coroutines.Dispatchers.IO,
        ).apply {
            onQuotaReadingsSuspend = { readings ->
                koin.get<QuotaTracker>().onRequestQuotaSync(readings)
            }
        }
    }

    single {
        val koin = this
        me.rerere.rikkihub.data.ai.UsageStatsService(
            dao = get(),
            currentSnapshots = { koin.get<QuotaTracker>().currentSnapshots() },
        )
    }

    single {
        QuotaTracker(
            dao = get(),
            scope = get<AppScope>(),
            devin = get(),
            antigravity = get(),
            codex = get(),
        )
    }

    single {
        RemoteFileStore(
            settingsStore = get(),
            httpClient = get(),
            scope = get<AppScope>()
        )
    }

    // 图像接口同步返回，一张高质量图可能要几分钟；共用的客户端读超时 10 分钟
    single {
        MediaGenerationManager(client = get())
    }

    single {
        MessageFtsManager(get())
    }

    single {
        McpManager(
            settingsStore = get(),
            appScope = get(),
            filesManager = get(),
            baseOkHttpClient = get<OkHttpClient>().newChildClient(),
            hasActiveExternalWork = {
                getOrNull<ChatService>()?.hasActiveGenerationOrCompression() == true ||
                    (WebServerManager.hasCreatedInstance &&
                        getOrNull<WebServerManager>()?.state?.value?.isRunning == true)
            },
        ).also { manager ->
            get<AppForegroundSignal>().attachForeground { inForeground ->
                manager.onAppForegroundChanged(inForeground)
            }
        }
    }

    // T0 公共运行准入：workspace 级 gate/epoch/登记/cancel+join（纯内存，无 Context/DB）
    single { WorkspaceRuntimeGate() }

    single {
        val filesManager: me.rerere.rikkihub.data.files.FilesManager = get()
        GenerationLoop(
            context = get(),
            providerManager = get(),
            json = get(),
            usageRecorder = get(),
            persistGeneratedImage = filesManager::saveBase64ImagePart,
        )
    }

    single {
        MemoryConsolidator(
            runner = generationLoopDreamRunner(get()),
            memoryRepository = get(),
            conversationRepo = get(),
            consolidationDao = get(),
            settingsStore = get(),
        )
    }

    single {
        val settingsStore = get<SettingsStore>()
        MemoryConsolidationScheduler(
            scope = get<AppScope>(),
            worker = get<MemoryConsolidator>(),
            keepAlive = memoryDreamKeepAlive(get<Context>()),
            isAppVisible = { ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
            config = { settingsStore.settingsFlow.value.memoryDream },
        )
    }

    single {
        TranslationHandler(providerManager = get(), usageRecorder = get())
    }

    single {
        TranslationRunner(
            settingsStore = get(),
            translationHandler = get(),
            historyRepository = get(),
        )
    }

    single {
        TuiqiaoHandler(providerManager = get(), usageRecorder = get())
    }

    single {
        PromptPolishHandler(providerManager = get(), usageRecorder = get())
    }

    single {
        val handler = get<TuiqiaoHandler>()
        val settingsStore = get<SettingsStore>()
        WorkspaceTuiqiaoCache(scope = get<AppScope>()) { prepared -> handler.events(settingsStore.settingsFlow.value, prepared) }
    }

    single {
        ZaizaoHandler(providerManager = get(), usageRecorder = get())
    }

    single {
        val handler = get<ZaizaoHandler>()
        val settingsStore = get<SettingsStore>()
        val scope = get<AppScope>()
        WorkspaceZaizaoCache(
            scope = scope,
            settings = { settingsStore.settingsFlow.value },
            generate = handler::generate,
            remember = { requirement ->
                scope.launch { settingsStore.update { it.copy(zaizao = it.zaizao.remember(requirement)) } }
            },
        )
    }

    single { ModelsDevUpdater(get()) { get<OkHttpClient>().newChildClient() } }

    single {
        val context = get<Context>()
        val prefs = context.getSharedPreferences("app_update", Context.MODE_PRIVATE)
        val settingsStore = get<SettingsStore>()
        AppUpdateChecker(
            createClient = { get<OkHttpClient>().newChildClient() },
            isAutoCheckEnabled = { settingsStore.settingsSnapshot().displaySetting.autoCheckUpdate },
            readLastCheckedDay = { prefs.getLong("last_checked_day", Long.MIN_VALUE) },
            writeLastCheckedDay = { day -> prefs.edit().putLong("last_checked_day", day).apply() },
        )
    }

    single(named("generation")) { GenerationTrace.newPool() }

    single<OkHttpClient> {
        val generationPool = get<ConnectionPool>(named("generation"))
        val settingsStore: SettingsStore = get()
        val acceptLang = AcceptLanguageBuilder.fromAndroid(get())
            .build()
        java.net.Authenticator.setDefault(SettingsSocks5Authenticator(settingsStore))
        val initialNetworkSetting = settingsStore.settingsFlow.value.networkSetting
        val appliedProxySetting = AtomicReference(
            Triple(
                initialNetworkSetting.proxyUrl,
                initialNetworkSetting.proxyUsername,
                initialNetworkSetting.proxyPassword,
            )
        )
        lateinit var client: OkHttpClient
        client = OkHttpClient.Builder()
            .proxySelector(SettingsProxySelector(settingsStore))
            .proxyAuthenticator(SettingsProxyAuthenticator(settingsStore))
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.MINUTES)
            .writeTimeout(120, TimeUnit.SECONDS)
            .followSslRedirects(true)
            .followRedirects(true)
            .retryOnConnectionFailure(true)
            .applyForceHttp1(get<Context>().readBooleanPreference(FORCE_HTTP1_PREFERENCE, false))
            .addInterceptor { chain ->
                val networkSetting = settingsStore.settingsFlow.value.networkSetting
                val currentProxySetting = Triple(
                    networkSetting.proxyUrl,
                    networkSetting.proxyUsername,
                    networkSetting.proxyPassword,
                )
                if (appliedProxySetting.getAndSet(currentProxySetting) != currentProxySetting) {
                    client.connectionPool.evictAll()
                    generationPool.evictAll()
                }

                val originalRequest = chain.request()
                val requestBuilder = originalRequest.newBuilder()
                    .addHeader(HttpHeaders.AcceptLanguage, acceptLang)

                if (originalRequest.header(HttpHeaders.UserAgent) == null) {
                    val userAgent = settingsStore.settingsFlow.value.networkSetting.userAgent
                        .trim()
                        .ifEmpty { "Rikkihub-Android/${BuildConfig.VERSION_NAME}" }
                    requestBuilder.addHeader(HttpHeaders.UserAgent, userAgent)
                }

                chain.proceed(requestBuilder.build())
            }
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val contentTypeHeader = request.header("Content-Type")
                if (
                    contentTypeHeader != null &&
                    contentTypeHeader.contains(";") &&
                    contentTypeHeader.substringBefore(";").trim().equals("application/json", ignoreCase = true)
                ) {
                    chain.proceed(
                        request.newBuilder()
                            .header("Content-Type", contentTypeHeader.substringBefore(";").trim())
                            .build()
                    )
                } else {
                    chain.proceed(request)
                }
            }
            .addNetworkInterceptor(TextRequestCapture)
            .addNetworkInterceptor(RequestLoggingInterceptor())
            .addInterceptor(AIRequestInterceptor())
            .apply {
                if (BuildConfig.DEBUG) {
                    addInterceptor(HttpLoggingInterceptor().apply {
                        SENSITIVE_HEADER_NAMES.forEach(::redactHeader)
                        redactQueryParams(*SENSITIVE_QUERY_PARAMS.toTypedArray())
                        level = HttpLoggingInterceptor.Level.HEADERS
                    })
                }
            }
            .build()
        client.also { SearchService.init(it, get()) }
    }

    single { SiwcAccounts.create(get(), get()) }
    single<OkHttpClient>(named("codex")) {
        // Derived from the main client so it inherits SettingsProxySelector and timeouts,
        // without the request/HTTP logging interceptors.
        get<OkHttpClient>().newChildClient()
    }

    single {
        val scope = get<AppScope>()
        val accounts = get<CodexAccountRepository>()
        val sockets = CodexSockets(get<OkHttpClient>(named("codex")).newBuilder()
            .followRedirects(false).retryOnConnectionFailure(false).build(), scope)
        val settings = get<SettingsStore>()
        val generationPool = get<ConnectionPool>(named("generation"))
        scope.launch(kotlinx.coroutines.Dispatchers.Default) {
            settings.settingsFlow.map { it.networkSetting.enableModelHeartbeat }.distinctUntilChanged().drop(1).collect {
                sockets.clearIdle()
                generationPool.evictAll()
            }
        }
        scope.launch(kotlinx.coroutines.Dispatchers.Default) {
            accounts.accounts.collect { sockets.accountsChanged(it) }
        }
        val signal = get<AppForegroundSignal>()
        signal.attachForeground { inForeground -> sockets.foreground(inForeground) }
        signal.attachNetworkReset { sockets.clearIdle() }
        sockets
    }

    single { me.rerere.rikkihub.data.codex.CodexSessions(get<AppDatabase>().codexDialogDao()) }

    single {
        CodexAccountRepository(
            store = CodexCredentialStore(context = get(), json = get()),
            client = get(named("codex")),
            json = get(),
        )
    }

    single {
        CodexOAuthManager(
            onConnected = {
                val current = get<SettingsStore>().settingsFlow.value.providers.filterIsInstance<me.rerere.ai.provider.ProviderSetting.Codex>().first()
                get<ProviderManager>().getProviderByType(current).listModels(current)
            },
            context = get(),
            scope = get<AppScope>(),
            client = get(named("codex")),
            repository = get(),
        )
    }

    single<OkHttpClient>(named("devin")) {
        get<OkHttpClient>().newChildClient()
    }

    single {
        DevinChatApi(get(named("devin")), generationPool = get(named("generation")))
    }

    single {
        DevinAccountRepository(
            store = DevinCredentialStore(context = get(), json = get()),
            client = get(named("devin")),
            chatApi = get(),
            json = get(),
        )
    }

    single {
        DevinOAuthManager(
            context = get(),
            scope = get<AppScope>(),
            client = get(named("devin")),
            repository = get(),
            json = get(),
        )
    }

    single<OkHttpClient>(named("antigravity")) {
        // 官方客户端只走 HTTP/1.1（CPA 同样禁用 h2）
        get<OkHttpClient>().newChildClient().newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .build()
    }

    single {
        AntigravityChatApi(get(named("antigravity")), generationPool = get(named("generation")))
    }

    single {
        AntigravityAccountRepository(
            store = AntigravityCredentialStore(context = get(), json = get()),
            api = get(),
        )
    }

    single {
        AntigravityOAuthManager(
            context = get(),
            scope = get<AppScope>(),
            api = get(),
            repository = get(),
        )
    }

    single { AntigravityCliRuntime(get(), get(), get(), get(), get<AppScope>()) }

    single {
        val codexRepository: CodexAccountRepository = get()
        val devinChatApi: DevinChatApi = get()
        val devinRepository: DevinAccountRepository = get()
        val settingsStore: me.rerere.rikkihub.data.datastore.SettingsStore = get()
        val client = get<OkHttpClient>()
        val generationPool = get<ConnectionPool>(named("generation"))
        val context: Context = get()
        ProviderManager(
            client = client,
            cacheDir = context.cacheDir,
            identityDir = context.filesDir,
            generationCalls = client.generationCalls(generationPool),
            ccDisguiseConfigProvider = { settingsStore.settingsFlow.value.ccDisguiseConfig },
        ).also { pm ->
            pm.registerProvider("antigravity_cli", AntigravityCliProvider(get()))
            pm.registerProvider("siwc", SiwcProvider(get()))
            pm.registerProvider(
                "codex",
                CodexProvider(
                    client = get(named("codex")),
                    repository = codexRepository,
                    generationPool = generationPool,
                    sessions = get(),
                    sockets = get(),
                    json = get(),
                    scope = get(),
                )
            )
            pm.registerProvider(
                "devin",
                DevinProvider(
                    chatApi = devinChatApi,
                    repository = devinRepository,
                )
            )
            pm.registerProvider(
                "antigravity",
                AntigravityProvider(
                    api = get(),
                    repository = get(),
                    scope = get(),
                )
            )
        }
    }

    single { BackupDeviceStateStore(BackupDeviceStateStore.stateDir(get()), get()) }

    single { BackupPasswordStore(context = get()) }

    single { LocalSnapshotStore(LocalSnapshotStore.directory(get()), get()) }

    single { DistillCoverStore(context = get()) }

    single { DistillMaterialStore(context = get()) }

    single {
        BackupManager(
            context = get(),
            database = get(),
            settingsStore = get(),
            json = get(),
            distillCovers = get(),
            distillMaterials = get(),
        )
    }

    single {
        val koin = this
        LocalSnapshotService(
            context = get(),
            backupManager = get(),
            store = get(),
            stateStore = get(),
            isBusy = {
                when {
                    get<BackupManager>().isBusy -> LocalSnapshotSkipReason.BUSY
                    koin.get<me.rerere.rikkihub.service.ChatService>().hasActiveGenerationOrCompression() ->
                        LocalSnapshotSkipReason.GENERATING
                    else -> null
                }
            },
        )
    }

    single {
        LocalSnapshotScheduler(
            appScope = get(),
            service = get(),
            stateStore = get(),
            eventBus = get(),
            context = get(),
        )
    }

    single {
        WebDavSync(
            backupManager = get(),
            context = get(),
            httpClient = get(),
            deviceStateStore = get(),
        )
    }

    single<HttpClient> {
        HttpClient(OkHttp) {
            engine {
                preconfigured = get<OkHttpClient>().newChildClient()
            }
        }
    }

    single {
        S3Sync(
            backupManager = get(),
            context = get(),
            httpClient = get(),
            deviceStateStore = get(),
        )
    }
}

/** Shares the main client's proxy selector/authenticator, timeouts and connection pool. */
internal fun OkHttpClient.newChildClient(): OkHttpClient =
    newBuilder()
        .apply {
            interceptors().removeAll { it is HttpLoggingInterceptor }
            networkInterceptors().removeAll { it is RequestLoggingInterceptor }
        }
        .build()
