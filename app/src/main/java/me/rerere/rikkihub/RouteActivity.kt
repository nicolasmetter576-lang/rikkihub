package me.rerere.rikkihub

import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.rikkihub.ui.pages.chat.ChatNoteReceiver
import me.rerere.rikkihub.ui.pages.notes.NotePage
import me.rerere.rikkihub.utils.base64Encode
import me.rerere.rikkihub.ui.floating.assistive.AssistiveActivityBridge
import me.rerere.rikkihub.ui.floating.assistive.AssistiveBallWindowController
import me.rerere.rikkihub.ui.floating.assistive.PendingAssistiveChatCommand
import me.rerere.rikkihub.ui.floating.assistive.AssistiveRouteRequest
import me.rerere.rikkihub.ui.components.ui.toast.ToastAction
import me.rerere.rikkihub.ui.components.ui.toast.ToasterState
import me.rerere.rikkihub.ui.pages.setting.SettingAssistiveBallPage
import me.rerere.rikkihub.ui.pages.setting.SettingRootPrivilegePage
import me.rerere.rikkihub.utils.navigateToChatPage
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.core.content.IntentCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.viewmodel.compose.viewModel
import me.rerere.rikkihub.ui.context.TabletLayout
import me.rerere.rikkihub.ui.context.TabletSession
import me.rerere.rikkihub.ui.context.TabletState
import me.rerere.rikkihub.ui.context.DirectoryStrategy
import me.rerere.rikkihub.ui.context.rememberSafeUriHandler
import me.rerere.rikkihub.ui.context.withDestinations
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import coil3.ImageLoader
import coil3.compose.setSingletonImageLoaderFactory
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.network.cachecontrol.CacheControlCacheStrategy
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import coil3.svg.SvgDecoder
import me.rerere.rikkihub.ui.components.ui.toast.Toaster
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.datastore.DEFAULT_ANTIGRAVITY_PROVIDER_ID
import me.rerere.rikkihub.data.datastore.DEFAULT_CODEX_PROVIDER_ID
import me.rerere.rikkihub.data.datastore.DEFAULT_DEVIN_PROVIDER_ID
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.DatabaseMigrationTracker
import me.rerere.rikkihub.data.db.MigrationState
import me.rerere.rikkihub.data.event.AppEvent
import me.rerere.rikkihub.data.event.AppEventBus
import me.rerere.rikkihub.data.sync.BackupDeviceStateStore
import me.rerere.rikkihub.data.sync.BackupManager
import me.rerere.rikkihub.data.sync.LocalSnapshotService
import me.rerere.rikkihub.data.sync.RestoreOutcome
import me.rerere.rikkihub.data.sync.RestoreReceipt
import me.rerere.rikkihub.data.sync.RestoreSource
import me.rerere.rikkihub.data.update.AppUpdateChecker
import me.rerere.rikkihub.ui.activity.SafeModeActivity
import me.rerere.rikkihub.ui.components.ui.TTSController
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.pages.backup.components.BackupDialog
import me.rerere.rikkihub.ui.pages.backup.components.RestoreReceiptDialog
import me.rerere.rikkihub.ui.components.richtext.LocalTableExport
import me.rerere.rikkihub.ui.components.richtext.rememberTableExporter
import me.rerere.rikkihub.ui.context.LocalASRState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalSharedTransitionScope
import me.rerere.rikkihub.ui.context.LocalTTSState
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.context.popKeepingLast
import me.rerere.rikkihub.ui.hooks.readBooleanPreference
import me.rerere.rikkihub.ui.hooks.readStringPreference
import me.rerere.rikkihub.ui.hooks.rememberCustomAsrState
import me.rerere.rikkihub.ui.hooks.rememberCustomTtsState
import me.rerere.rikkihub.ui.hooks.writeBooleanPreference
import me.rerere.rikkihub.ui.pages.home.HomePage
import me.rerere.rikkihub.ui.pages.home.ProfilePage
import me.rerere.rikkihub.ui.pages.assistant.AssistantPage
import me.rerere.rikkihub.ui.pages.assistant.detail.AssistantBasicPage
import me.rerere.rikkihub.ui.pages.assistant.detail.AssistantDetailPage
import me.rerere.rikkihub.ui.pages.assistant.detail.AssistantExtensionsPage
import me.rerere.rikkihub.ui.pages.assistant.detail.AssistantLocalToolPage
import me.rerere.rikkihub.ui.pages.assistant.detail.AssistantGenericSubagentPage
import me.rerere.rikkihub.ui.pages.assistant.detail.AssistantMcpPage
import me.rerere.rikkihub.ui.pages.assistant.detail.AssistantMemoryPage
import me.rerere.rikkihub.ui.pages.assistant.detail.AssistantPromptPage
import me.rerere.rikkihub.ui.pages.assistant.detail.AssistantRequestPage
import me.rerere.rikkihub.ui.pages.backup.BackupPage
import me.rerere.rikkihub.ui.pages.chat.ChatPage
import me.rerere.rikkihub.ui.pages.debug.DebugPage
import me.rerere.rikkihub.ui.pages.distill.DistillPage
import me.rerere.rikkihub.ui.pages.distill.DistillSettingsPage
import me.rerere.rikkihub.ui.pages.extensions.LorebookDetailPage
import me.rerere.rikkihub.ui.pages.extensions.DiceDetailPage
import me.rerere.rikkihub.ui.pages.extensions.PromptPage
import me.rerere.rikkihub.ui.pages.character.CharacterDetailPage
import me.rerere.rikkihub.ui.pages.character.CharacterListPage
import me.rerere.rikkihub.ui.pages.character.PersonaPage
import me.rerere.rikkihub.ui.pages.chat.board.BoardLibraryPage
import me.rerere.rikkihub.ui.pages.extensions.SettingRegexPage
import me.rerere.rikkihub.ui.pages.extensions.SettingWorldInfoPage
import me.rerere.rikkihub.ui.pages.extensions.QuickMessagesPage
import me.rerere.rikkihub.ui.pages.extensions.skills.SkillDetailPage
import me.rerere.rikkihub.ui.pages.extensions.skills.SkillsPage
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspacePage
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceDetailPage
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceDeviceDirectoryPage
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceLanSyncPage
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceFileEditorPage
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceReaderPage
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceTerminalPage
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.rikkihub.ui.pages.favorite.FavoritePage
import me.rerere.rikkihub.ui.pages.history.HistoryPage
import me.rerere.rikkihub.ui.pages.imggen.ImageGenPage
import me.rerere.rikkihub.ui.pages.log.LogPage
import me.rerere.rikkihub.ui.pages.search.SearchPage
import me.rerere.rikkihub.ui.pages.setting.SettingPromptPolishPage
import me.rerere.rikkihub.ui.pages.setting.SettingMemoryDreamPage
import me.rerere.rikkihub.ui.pages.setting.SettingCompressionPage
import me.rerere.rikkihub.ui.pages.setting.SettingImageSendPage
import me.rerere.rikkihub.ui.pages.memory.GlobalMemoryPage
import me.rerere.rikkihub.ui.pages.memory.MemoryFilePage
import me.rerere.rikkihub.ui.pages.setting.SettingPromptTemplateEditPage
import me.rerere.rikkihub.ui.pages.setting.SettingPromptTemplatesPage
import me.rerere.rikkihub.ui.pages.setting.SettingQubaguPage
import me.rerere.rikkihub.ui.pages.setting.SettingTuiqiaoPage
import me.rerere.rikkihub.ui.pages.setting.SettingZaizaoPage
import me.rerere.rikkihub.ui.pages.setting.SettingPreferencesThemePage
import me.rerere.rikkihub.ui.pages.setting.SettingPreferencesGeneralPage
import me.rerere.rikkihub.ui.pages.setting.SettingCCDisguisePage
import me.rerere.rikkihub.ui.pages.setting.SettingCacheKeepAlivePage
import me.rerere.rikkihub.ui.pages.setting.SettingPreferencesNetworkPage
import me.rerere.rikkihub.ui.pages.setting.SettingLanSyncPage
import me.rerere.rikkihub.ui.pages.setting.SettingPreferencesWorkspacePage
import me.rerere.rikkihub.ui.pages.setting.SettingMessageDisplayPage
import me.rerere.rikkihub.ui.pages.setting.SettingToolDetailPage
import me.rerere.rikkihub.ui.pages.setting.subagent.SubagentLibraryPage
import me.rerere.rikkihub.ui.pages.setting.SettingToolsPage
import me.rerere.rikkihub.ui.pages.setting.SettingFilesPage
import me.rerere.rikkihub.ui.pages.files.FileManagerEditorPage
import me.rerere.rikkihub.ui.pages.files.FileManagerPage
import me.rerere.rikkihub.data.files.FileManagerRoot
import me.rerere.rikkihub.ui.pages.setting.SettingAboutPage
import me.rerere.rikkihub.ui.pages.setting.SettingCliPage
import me.rerere.rikkihub.ui.pages.setting.SettingMcpPage
import me.rerere.rikkihub.ui.pages.setting.SettingModelPage
import me.rerere.rikkihub.ui.pages.setting.SettingPage
import me.rerere.rikkihub.ui.pages.setting.SettingProviderDetailPage
import me.rerere.rikkihub.ui.pages.setting.SettingProviderPage
import me.rerere.rikkihub.ui.pages.setting.SettingSearchDetailPage
import me.rerere.rikkihub.ui.pages.setting.SettingSearchPage
import me.rerere.rikkihub.ui.pages.setting.SettingSpeechPage
import me.rerere.rikkihub.ui.pages.setting.SettingTranslatePage
import me.rerere.rikkihub.ui.pages.setting.SettingWebPage
import me.rerere.rikkihub.ui.pages.share.handler.ShareHandlerPage
import me.rerere.rikkihub.ui.pages.stats.StatsPage
import me.rerere.rikkihub.ui.pages.translator.TranslatorPage
import me.rerere.rikkihub.ui.pages.webview.WebViewPage
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import me.rerere.rikkihub.utils.CrashHandler
import me.rerere.rikkihub.utils.openUrl
import me.rerere.rikkihub.utils.openUsageAccessSettings
import okhttp3.OkHttpClient
import org.koin.android.ext.android.inject
import org.koin.compose.koinInject
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.lifecycle.lifecycleScope
import me.rerere.rikkihub.ui.pages.setting.SettingMediaPage
import me.rerere.rikkihub.ui.pages.setting.SettingMediaProviderDetailPage
import me.rerere.rikkihub.ui.pages.mediacreation.MediaCreationSessionsPage
import me.rerere.rikkihub.ui.pages.mediacreation.MediaCreationPage
import me.rerere.rikkihub.service.AssistiveKeepAliveCoordinator
import me.rerere.rikkihub.service.MediaCreationForegroundService
import me.rerere.rikkihub.data.repository.MediaCreationRepository

private const val TAG = "RouteActivity"
private const val ACTION_TRANSLATE = "me.rerere.rikkihub.action.TRANSLATE"
private const val ACTION_IMAGE_GEN = "me.rerere.rikkihub.action.IMAGE_GEN"
private const val ACTION_MEDIA_CREATION = "me.rerere.rikkihub.action.MEDIA_CREATION"
private const val EXTRA_CONVERSATION_ID = "conversationId"
const val IM_MODE_PREFERENCE = "im_mode"

/** 打开指定会话的聊天页 */
fun conversationIntent(context: Context, conversationId: String): Intent =
    Intent(context, RouteActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        putExtra(EXTRA_CONVERSATION_ID, conversationId)
    }

class RouteActivity : ComponentActivity() {
    companion object {
        const val EXTRA_OPEN_CODEX_SETTINGS = "open_codex_settings"
        const val EXTRA_OPEN_DEVIN_SETTINGS = "open_devin_settings"
        const val EXTRA_OPEN_ANTIGRAVITY_SETTINGS = "open_antigravity_settings"
    }

    private val okHttpClient by inject<OkHttpClient>()
    private val settingsStore by inject<SettingsStore>()
    private val mediaCreationRepository by inject<MediaCreationRepository>()
    private lateinit var rootNavigator: Navigator
    private var navStack: MutableList<NavKey>? = null
    private val pendingIntents = ArrayDeque<Intent>()

    private val assistiveBalls by inject<AssistiveBallWindowController>()
    private val assistiveKeepAlive by inject<AssistiveKeepAliveCoordinator>()
    private val assistiveBridge by inject<AssistiveActivityBridge>()
    private var readyForAssistiveRequests = false
    private val assistiveTokens = ArrayDeque<String>()
    internal val assistiveCommands = MutableStateFlow<PendingAssistiveChatCommand?>(null)
    internal val noteInputs = mutableStateMapOf<Uuid, ChatNoteReceiver>()

    private var assistiveToaster: ToasterState? = null
    internal var assistiveScreen: Screen? = null
        private set
    internal var assistiveDeviceEditing = false
        private set
    private var chatInputTop: Pair<Uuid, Int>? = null
    private var lastReportedImeTop: Int? = null

    internal fun reportAssistiveDeviceEditing(editing: Boolean) {
        if (assistiveDeviceEditing == editing) return
        assistiveDeviceEditing = editing
        assistiveBalls.activityLayoutChanged(this)
    }

    internal fun reportAssistiveInputTop(id: Uuid, screenY: Int) {
        if (assistiveScreen is Screen.Chat && (assistiveScreen as Screen.Chat).id == id.toString() &&
            chatInputTop != (id to screenY)
        ) {
            chatInputTop = id to screenY
            syncAssistiveImeTop()
        }
    }

    private fun syncAssistiveImeTop() {
        val decor = window.decorView
        val insets = ViewCompat.getRootWindowInsets(decor)
        val next = if (insets != null && insets.isVisible(WindowInsetsCompat.Type.ime())) assistiveImeTop() else null
        if (next != lastReportedImeTop) {
            lastReportedImeTop = next
            assistiveBalls.activityLayoutChanged(this)
        }
    }

    internal fun assistiveImeTop(): Int? {
        val decor = window.decorView
        val insets = ViewCompat.getRootWindowInsets(decor) ?: return null
        val ime = WindowInsetsCompat.Type.ime()
        if (!insets.isVisible(ime)) return null
        val origin = IntArray(2).also(decor::getLocationOnScreen)
        val imeTop = if (Build.VERSION.SDK_INT >= 30) {
            windowManager.currentWindowMetrics.bounds.bottom - insets.getInsets(ime).bottom
        } else {
            android.graphics.Rect().also(decor::getWindowVisibleDisplayFrame).bottom
        }
        if (imeTop <= origin[1]) return null
        val chatId = (assistiveScreen as? Screen.Chat)?.id
        return chatInputTop?.takeIf { it.first.toString() == chatId && it.second in origin[1]..imeTop }
            ?.second ?: imeTop
    }

    internal fun acceptAssistiveRequest(request: AssistiveRouteRequest): Boolean {
        if (!readyForAssistiveRequests) return false
        val stack = navStack ?: return false
        val navigator = rootNavigator
        when (request) {
            is AssistiveRouteRequest.Open -> navigator.navigate(request.screen) { launchSingleTop = true }
            is AssistiveRouteRequest.Chat -> {
                val tablet = navigator.tablet
                if (tablet?.rightBack == true || tablet?.leaving == true) return false
                val command = request.command?.let { PendingAssistiveChatCommand(request.conversationId, it) }
                if ((stack.lastOrNull() as? Screen.Chat)?.id == request.conversationId.toString()) {
                    assistiveCommands.value = command
                } else {
                    val open = {
                        navigator.replace(me.rerere.rikkihub.utils.chatScreen(
                            request.conversationId, initText = request.initialText?.base64Encode(),
                        ))
                        assistiveCommands.value = command
                    }
                    if (tablet?.enabled == true) tablet.leave(changingChat = true) { open() } else open()
                }
            }
            AssistiveRouteRequest.NewMedia -> openNewMediaCreation(stack)
        }
        return true
    }

    internal fun takeAssistiveCommand(request: PendingAssistiveChatCommand): Boolean {
        if ((navStack?.lastOrNull() as? Screen.Chat)?.id != request.conversationId.toString() ||
            !readyForAssistiveRequests || rootNavigator.tablet?.rightBack == true
        ) return false
        return assistiveCommands.compareAndSet(request, null) && android.os.SystemClock.elapsedRealtime() < request.expiresAt
    }

    internal fun showAssistiveMessage(@StringRes message: Int) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    internal fun showAssistiveCapture(uri: android.net.Uri, album: Boolean, conversationId: Uuid?) {
        val target = conversationId ?: Uuid.random()
        assistiveToaster?.show(
            message = getString(if (album) R.string.assistive_capture_saved else R.string.assistive_capture_cached),
            action = ToastAction(getString(R.string.assistive_capture_attach)) {
                val stack = navStack ?: return@ToastAction
                if ((stack.lastOrNull() as? Screen.Chat)?.id == target.toString()) {
                    if (rootNavigator.tablet?.rightBack == true) {
                        showAssistiveMessage(R.string.tablet_switch_chat)
                    } else assistiveCaptureAttachment.value = target to uri
                } else {
                    navigateToChatPage(rootNavigator, target, initFiles = listOf(uri))
                }
            },
        )
    }

    internal val assistiveCaptureAttachment = MutableStateFlow<Pair<Uuid, android.net.Uri>?>(null)

    private fun consumeAssistiveTokens() {
        if (!readyForAssistiveRequests || navStack == null) return
        while (assistiveTokens.isNotEmpty()) assistiveBridge.routeActivityReady(this, assistiveTokens.removeFirst())
    }

    override fun onPostResume() {
        super.onPostResume()
        assistiveKeepAlive.activityResumed()
        readyForAssistiveRequests = true
        consumeAssistiveTokens()
    }

    override fun onPause() {
        readyForAssistiveRequests = false
        super.onPause()
    }

    // Volume key listener registry — last registered handler wins
    internal val volumeKeyListeners = mutableListOf<(isVolumeUp: Boolean) -> Boolean>()

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        assistiveBalls.onActivityTouch(ev)
        return super.dispatchTouchEvent(ev)
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val isVolumeUp = when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> true
                KeyEvent.KEYCODE_VOLUME_DOWN -> false
                else -> return super.dispatchKeyEvent(event)
            }
            if (::rootNavigator.isInitialized) {
                val tablet = rootNavigator.tablet
                if (tablet?.rightBack == true && tablet.page !is me.rerere.rikkihub.ui.context.MaterialPage.Reader) {
                    return super.dispatchKeyEvent(event)
                }
            }
            if (volumeKeyListeners.lastOrNull()?.invoke(isVolumeUp) == true) return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        disableNavigationBarContrast()
        super.onCreate(savedInstanceState)
        if (CrashHandler.hasCrashed(this)) {
            startActivity(Intent(this, SafeModeActivity::class.java))
            finish()
            return
        }
        if (savedInstanceState == null || intent.hasExtra(AssistiveActivityBridge.EXTRA_ASSISTIVE_TOKEN)) {
            handleIntent(intent)
        }
        window.decorView.viewTreeObserver.addOnGlobalLayoutListener(::syncAssistiveImeTop)
        setContent {
            RikkihubTheme {
                AppRoutes()
            }
        }
    }

    private fun disableNavigationBarContrast() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        if (intent.hasExtra(AssistiveActivityBridge.EXTRA_ASSISTIVE_TOKEN)) {
            val token = intent.getStringExtra(AssistiveActivityBridge.EXTRA_ASSISTIVE_TOKEN)
            intent.removeExtra(AssistiveActivityBridge.EXTRA_ASSISTIVE_TOKEN)
            if (token != null) assistiveTokens.addLast(token)
            consumeAssistiveTokens()
            return
        }
        val backStack = navStack ?: run {
            // Compose 尚未创建导航栈，待就绪后处理。
            pendingIntents.addLast(intent)
            return
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_CODEX_SETTINGS, false)) {
            intent.removeExtra(EXTRA_OPEN_CODEX_SETTINGS)
            val codexDestination = Screen.SettingProviderDetail(DEFAULT_CODEX_PROVIDER_ID.toString())
            if (backStack.lastOrNull() != codexDestination) {
                rootNavigator.navigate(codexDestination)
            }
            return
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_DEVIN_SETTINGS, false)) {
            intent.removeExtra(EXTRA_OPEN_DEVIN_SETTINGS)
            val devinDestination = Screen.SettingProviderDetail(DEFAULT_DEVIN_PROVIDER_ID.toString())
            if (backStack.lastOrNull() != devinDestination) {
                rootNavigator.navigate(devinDestination)
            }
            return
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_ANTIGRAVITY_SETTINGS, false)) {
            intent.removeExtra(EXTRA_OPEN_ANTIGRAVITY_SETTINGS)
            val antigravityDestination =
                Screen.SettingProviderDetail(DEFAULT_ANTIGRAVITY_PROVIDER_ID.toString())
            if (backStack.lastOrNull() != antigravityDestination) {
                rootNavigator.navigate(antigravityDestination)
            }
            return
        }
        val destination = when (intent.action) {
            ACTION_TRANSLATE -> Screen.Translator
            ACTION_IMAGE_GEN -> Screen.ImageGen
            ACTION_MEDIA_CREATION -> {
                openNewMediaCreation(backStack)
                null
            }
            Intent.ACTION_SEND -> Screen.ShareHandler(
                text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty(),
                streamUri = extractShareStreamUri(intent),
            )
            Intent.ACTION_PROCESS_TEXT -> Screen.ShareHandler(
                text = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty(),
            )
            else -> mediaCreationDestination(intent)
                ?: parseConversationDestination(intent.getStringExtra(EXTRA_CONVERSATION_ID))
        }
        if (destination is Screen.Chat && rootNavigator.isImMode) {
            rootNavigator.openNotificationChat(destination)
        } else if (destination != null && backStack.lastOrNull() != destination) {
            rootNavigator.navigate(destination)
        }
    }

    private fun classicStartChat(): Screen.Chat = Screen.Chat(
        id = if (readBooleanPreference("create_new_conversation_on_start", true)) {
            Uuid.random().toString()
        } else {
            readStringPreference("lastConversationId", null)
                ?.let(Uuid::parseOrNull)
                ?.toString()
                ?: Uuid.random().toString()
        }
    )

    private fun extractShareStreamUri(intent: Intent): String? =
        runCatching { IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.toString() }
            .getOrNull()
            ?: intent.getStringExtra(Intent.EXTRA_STREAM)

    // 快捷方式没有指定会话，打开一个空会话
    private fun openNewMediaCreation(backStack: MutableList<NavKey>) {
        val create: suspend () -> Unit = {
            val destination = Screen.MediaCreation(mediaCreationRepository.newSession().id.toString())
            if (backStack.lastOrNull() != destination) backStack.add(destination)
        }
        val tablet = rootNavigator.tablet
        if (tablet?.enabled == true) tablet.leave(action = create) else lifecycleScope.launch { create() }
    }

    // 媒体创作的通知带着会话 ID，点击后直接打开那个会话
    private fun mediaCreationDestination(intent: Intent): Screen? =
        parseMediaCreationDestination(intent.getStringExtra(MediaCreationForegroundService.EXTRA_MEDIA_SESSION_ID))

    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    fun AppRoutes() {
        val toastState = rememberToasterState()
        val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
        val tts = rememberCustomTtsState()
        val asr = rememberCustomAsrState()
        val eventBus = koinInject<AppEventBus>()
        val deviceStateStore = koinInject<BackupDeviceStateStore>()
        val snapshotService = koinInject<LocalSnapshotService>()
        val backupManager = koinInject<BackupManager>()
        val appScope = koinInject<AppScope>()
        val updateChecker = koinInject<AppUpdateChecker>()
        val lifecycleOwner = LocalLifecycleOwner.current
        val context = androidx.compose.ui.platform.LocalContext.current
        val appUiScope = rememberCoroutineScope()
        var pendingReceipt by remember { mutableStateOf<RestoreReceipt?>(null) }
        var canUndoPendingReceipt by remember { mutableStateOf(false) }
        var showUndoRestartDialog by remember { mutableStateOf(false) }

        DisposableEffect(lifecycleOwner, updateChecker) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_START) {
                    appScope.launch(Dispatchers.IO) {
                        updateChecker.checkIfDue()
                    }
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
        LaunchedEffect(lifecycleOwner, updateChecker) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                updateChecker.pendingPrompt.collect { release ->
                    if (release != null) {
                        updateChecker.consumePrompt(release)
                        val openRelease = { context.openUrl(release.url) }
                        toastState.show(
                            message = context.getString(R.string.update_available_notification, release.displayVersion),
                            type = ToastType.Info,
                            duration = 8.seconds,
                            action = ToastAction(
                                label = context.getString(R.string.update_notification_action),
                                onClick = openRelease,
                            ),
                            onClick = openRelease,
                        )
                    }
                }
            }
        }

        LaunchedEffect(deviceStateStore) {
            val receipt = deviceStateStore.reloadReceipt()
            if (receipt != null && !receipt.acknowledged) {
                val undoId = receipt.preRestoreSnapshotId
                canUndoPendingReceipt = receipt.outcome == RestoreOutcome.COMMITTED &&
                    receipt.source != RestoreSource.UNDO &&
                    !undoId.isNullOrBlank() &&
                    snapshotService.findById(undoId) != null
                pendingReceipt = receipt
            }
        }
        LaunchedEffect(settingsStore) {
            settingsStore.writeFailures.collect { failure ->
                toastState.show(message = context.getString(failure.message), type = me.rerere.rikkihub.ui.components.ui.toast.ToastType.Error)
            }
        }
        LaunchedEffect(tts) {
            eventBus.events.collect { event ->
                when (event) {
                    is AppEvent.Speak -> tts.speak(event.text)
                    is AppEvent.OpenUsageAccessSettings -> this@RouteActivity.openUsageAccessSettings()
                    is AppEvent.ProviderSpendLimitReached -> toastState.show(
                        message = event.message,
                        type = me.rerere.rikkihub.ui.components.ui.toast.ToastType.Warning,
                    )
                    is AppEvent.ChatGenerationUpdate -> Unit // 由 ChatNotificationManager 消费
                    is AppEvent.ChatGenerationEnded -> Unit // 由 ChatNotificationManager 消费
                    is AppEvent.BackupNotice -> toastState.show(
                        message = event.message,
                        type = if (event.isError) ToastType.Error else ToastType.Info,
                    )
                }
            }
        }
        val migrationState by DatabaseMigrationTracker.state.collectAsStateWithLifecycle()

        val initialImMode = remember { readBooleanPreference(IM_MODE_PREFERENCE, false) }
        val startScreen: Screen = remember {
            if (initialImMode) Screen.Home else classicStartChat()
        }

        val backStack = rememberNavBackStack(startScreen)
        remember(backStack) {
            sanitizeRestoredNavBackStack(backStack) { startScreen }
            reconcileRestoredImModeRoot(backStack, initialImMode, ::classicStartChat)
            true
        }
        val tabletSession: TabletSession = viewModel()
        val layoutScope = rememberCoroutineScope()
        val tablet = remember(backStack) { TabletState(tabletSession, backStack, layoutScope) }
        val navigator = remember(backStack) {
            Navigator(backStack).also {
                it.tablet = tablet
                it.classicStartChat = ::classicStartChat
                it.persistImMode = { enabled -> writeBooleanPreference(IM_MODE_PREFERENCE, enabled) }
            }
        }
        SideEffect {
            navigator.assistantId = settings.assistantId.toString()
            rootNavigator = navigator
            navStack = backStack
            assistiveToaster = toastState
            consumeAssistiveTokens()
            while (!tablet.leaving && pendingIntents.isNotEmpty()) {
                handleIntent(pendingIntents.removeFirst())
            }
        }

        LaunchedEffect(backStack) {
            snapshotFlow {
                (backStack.lastOrNull() as? Screen)?.takeUnless {
                    it is Screen.Chat && (!tablet.chatVisible || tablet.rightBack)
                }
            }.collect { screen ->
                if (screen != assistiveScreen) chatInputTop = null
                assistiveScreen = screen
                if (screen !is Screen.WorkspaceDeviceDirectory) assistiveDeviceEditing = false
                assistiveBalls.activityLayoutChanged(this@RouteActivity)
            }
        }

        val rootUriHandler = rememberSafeUriHandler(toaster = toastState)
        val tableExporter = rememberTableExporter(toaster = toastState)
        SharedTransitionLayout {
            CompositionLocalProvider(
                LocalNavController provides navigator,
                LocalSharedTransitionScope provides this,
                LocalSettings provides settings,
                LocalToaster provides toastState,
                LocalUriHandler provides rootUriHandler,
                LocalTTSState provides tts,
                LocalASRState provides asr,
                LocalTableExport provides tableExporter,
            ) {
                TTSController()
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .semantics { testTagsAsResourceId = true }
                        .background(MaterialTheme.colorScheme.background)
                ) {
                    val destinations = entryProvider<NavKey> {
                        entry<Screen.Home>(
                            metadata = NavDisplay.transitionSpec { fadeIn() togetherWith fadeOut() }
                                + NavDisplay.popTransitionSpec { fadeIn() togetherWith fadeOut() }
                        ) {
                            HomePage()
                        }

                        entry<Screen.Profile> {
                            ProfilePage()
                        }

                        entry<Screen.Chat>(
                            metadata = NavDisplay.transitionSpec { fadeIn() togetherWith fadeOut() }
                                + NavDisplay.popTransitionSpec { fadeIn() togetherWith fadeOut() }
                        ) { key ->
                            ChatPage(
                                id = Uuid.parse(key.id),
                                text = key.text,
                                files = key.files.map { it.toUri() },
                                nodeId = key.nodeId?.let { Uuid.parse(it) },
                                characterId = key.characterId?.let { runCatching { Uuid.parse(it) }.getOrNull() },
                                assistantId = key.assistantId?.let { runCatching { Uuid.parse(it) }.getOrNull() },
                            )
                        }

                        entry<Screen.Notes> { NotePage() }

                        entry<Screen.ShareHandler> { key ->
                            ShareHandlerPage(
                                text = key.text,
                                image = key.streamUri
                            )
                        }

                        entry<Screen.Work> { key ->
                            me.rerere.rikkihub.ui.pages.work.WorkPage(key)
                        }

                        entry<Screen.History> {
                            HistoryPage()
                        }

                        entry<Screen.Favorite> {
                            FavoritePage()
                        }

                        entry<Screen.Assistant> {
                            AssistantPage()
                        }

                        entry<Screen.AssistantDetail> { key ->
                            AssistantDetailPage(key.id)
                        }

                        entry<Screen.AssistantBasic> { key ->
                            AssistantBasicPage(key.id)
                        }

                        entry<Screen.AssistantPrompt> { key ->
                            AssistantPromptPage(key.id)
                        }

                        entry<Screen.AssistantMemory> { key ->
                            AssistantMemoryPage(key.id)
                        }

                        entry<Screen.MemoryFile> { key ->
                            MemoryFilePage(memoryId = key.memoryId, path = key.path)
                        }

                        entry<Screen.GlobalMemory> {
                            GlobalMemoryPage()
                        }

                        entry<Screen.AssistantRequest> { key ->
                            AssistantRequestPage(key.id)
                        }

                        entry<Screen.AssistantMcp> { key ->
                            AssistantMcpPage(key.id)
                        }

                        entry<Screen.AssistantLocalTool> { key ->
                            AssistantLocalToolPage(key.id)
                        }

                        entry<Screen.AssistantGenericSubagent> { key ->
                            AssistantGenericSubagentPage(key.id)
                        }

                        entry<Screen.AssistantInjections> { key ->
                            AssistantExtensionsPage(key.id)
                        }

                        entry<Screen.Translator> {
                            TranslatorPage()
                        }

                        entry<Screen.Distill> { key ->
                            DistillPage(
                                initialStyleId = key.styleId,
                                initialTab = key.tab,
                                targetAssistantId = key.targetAssistantId,
                                targetEntryId = key.targetEntryId,
                                initialJobId = key.jobId,
                                initialMethod = key.method,
                                initialSessionId = key.sessionId,
                            )
                        }

                        entry<Screen.SettingDistill> {
                            DistillSettingsPage()
                        }

                        entry<Screen.Setting> {
                            SettingPage()
                        }

                        entry<Screen.Backup> {
                            BackupPage()
                        }

                        entry<Screen.ImageGen> {
                            ImageGenPage()
                        }

                        entry<Screen.MediaCreationSessions> {
                            MediaCreationSessionsPage()
                        }

                        // 从会话列表展开（容器变换），页面本身只做淡入淡出，避免和平移打架
                        entry<Screen.MediaCreation>(
                            metadata = NavDisplay.transitionSpec { fadeIn() togetherWith fadeOut() }
                                + NavDisplay.popTransitionSpec { fadeIn() togetherWith fadeOut() }
                                + NavDisplay.predictivePopTransitionSpec { fadeIn() togetherWith fadeOut() }
                        ) { key ->
                            MediaCreationPage(key.id)
                        }

                        entry<Screen.WebView> { key ->
                            WebViewPage(key.url, key.contentId)
                        }

                        entry<Screen.SettingTheme> {
                            SettingPreferencesThemePage()
                        }

                        entry<Screen.SettingPreferencesTheme> {
                            SettingPreferencesThemePage()
                        }

                        entry<Screen.SettingAssistiveBall> {
                            SettingAssistiveBallPage()
                        }

                        entry<Screen.SettingRootPrivilege> {
                            SettingRootPrivilegePage()
                        }

                        entry<Screen.SettingPreferencesNotification> {
                            SettingPreferencesGeneralPage()
                        }

                        entry<Screen.SettingPreferencesGeneral> {
                            SettingPreferencesGeneralPage()
                        }

                        entry<Screen.SettingPreferencesUI> {
                            SettingMessageDisplayPage()
                        }

                        entry<Screen.SettingMessageDisplay> {
                            SettingMessageDisplayPage()
                        }

                        entry<Screen.SettingPreferencesNetwork> {
                            SettingPreferencesNetworkPage()
                        }

                        entry<Screen.SettingLanSync> {
                            SettingLanSyncPage()
                        }

                        entry<Screen.SettingPreferencesWorkspace> {
                            SettingPreferencesWorkspacePage()
                        }

                        entry<Screen.SettingCCDisguise> {
                            SettingCCDisguisePage()
                        }

                        entry<Screen.SettingCacheKeepAlive> {
                            SettingCacheKeepAlivePage()
                        }

                        entry<Screen.SettingTools> {
                            SettingToolsPage()
                        }

                        entry<Screen.SettingSubagentPresets> { key ->
                            SubagentLibraryPage(presetId = key.presetId)
                        }

                        entry<Screen.SettingToolDetail> { key ->
                            SettingToolDetailPage(id = key.id)
                        }

                        entry<Screen.SettingProvider> {
                            SettingProviderPage()
                        }

                        entry<Screen.SettingProviderDetail> { key ->
                            val id = Uuid.parse(key.providerId)
                            SettingProviderDetailPage(id = id, openModels = key.openModels)
                        }

                        entry<Screen.SettingModels> {
                            SettingModelPage()
                        }

                        entry<Screen.SettingTranslate> {
                            SettingTranslatePage()
                        }

                        entry<Screen.SettingAbout> {
                            SettingAboutPage()
                        }

                        entry<Screen.SettingTuiqiao> {
                            SettingTuiqiaoPage()
                        }

                        entry<Screen.SettingBook> {
                            SettingPage()
                        }

                        entry<Screen.SettingZaizao> {
                            SettingZaizaoPage()
                        }

                        entry<Screen.SettingQubagu> {
                            SettingQubaguPage()
                        }

                        entry<Screen.SettingPromptTemplates> {
                            SettingPromptTemplatesPage()
                        }

                        entry<Screen.SettingPromptTemplateEdit> { key ->
                            SettingPromptTemplateEditPage(id = key.id)
                        }

                        entry<Screen.SettingPromptPolish> {
                            SettingPromptPolishPage()
                        }

                        entry<Screen.SettingMemoryDream> {
                            SettingMemoryDreamPage()
                        }

                        entry<Screen.SettingImageSend> {
                            SettingImageSendPage()
                        }

                        entry<Screen.SettingCompression> {
                            SettingCompressionPage()
                        }

                        entry<Screen.SettingSearch> {
                            SettingSearchPage()
                        }

                        entry<Screen.SettingSearchDetail> { key ->
                            val id = Uuid.parse(key.serviceId)
                            SettingSearchDetailPage(id)
                        }

                        entry<Screen.SettingSpeech> {
                            SettingSpeechPage()
                        }

                        entry<Screen.SettingMedia> {
                            SettingMediaPage()
                        }

                        entry<Screen.SettingMediaProviderDetail> { key ->
                            SettingMediaProviderDetailPage(id = Uuid.parse(key.providerId))
                        }

                        entry<Screen.SettingMcp> {
                            SettingMcpPage()
                        }

                        entry<Screen.SettingCli> {
                            SettingCliPage()
                        }

                        entry<Screen.SettingFiles> {
                            SettingFilesPage()
                        }

                        entry<Screen.FileManager> { key ->
                            FileManagerPage(pickRequest = key.pickRequest, importToWorkspace = key.importToWorkspace)
                        }

                        entry<Screen.FileManagerEditor> { key ->
                            FileManagerEditorPage(root = key.root, path = key.path)
                        }

                        entry<Screen.SettingWeb> {
                            SettingWebPage()
                        }

                        entry<Screen.Debug> {
                            DebugPage()
                        }

                        entry<Screen.Log> {
                            LogPage()
                        }

                        entry<Screen.QuickMessages> {
                            QuickMessagesPage()
                        }

                        entry<Screen.Prompts> { key ->
                            PromptPage(initialTab = key.tab)
                        }

                        entry<Screen.Lorebook> { key ->
                            LorebookDetailPage(id = key.id)
                        }

                        entry<Screen.Dice> { key ->
                            DiceDetailPage(id = key.id)
                        }

                        entry<Screen.Characters> {
                            CharacterListPage()
                        }

                        entry<Screen.Persona> {
                            PersonaPage()
                        }

                        entry<Screen.CharacterDetail> { key ->
                            CharacterDetailPage(id = key.id)
                        }

                        entry<Screen.SettingWorldInfo> {
                            SettingWorldInfoPage()
                        }

                        entry<Screen.GlobalTavernScripts> {
                            me.rerere.rikkihub.ui.components.ai.TavernScriptSheet(null, onDismiss = { navigator.popBackStack() })
                        }

                        entry<Screen.SettingRegex> {
                            SettingRegexPage()
                        }

                        entry<Screen.BoardLibrary> { key ->
                            BoardLibraryPage(assistantId = key.assistantId)
                        }

                        entry<Screen.Skills> {
                            SkillsPage()
                        }

                        entry<Screen.Workspaces> {
                            WorkspacePage()
                        }

                        entry<Screen.BookHistory> { key ->
                            WorkspaceFileEditorPage(key.workspaceId, WorkspaceStorageArea.FILES, key.path)
                        }
                        entry<Screen.BookImport> { key -> RetiredWorkspacePage(key.workspaceId) }
                        entry<Screen.BookOutline> { key -> RetiredWorkspacePage(key.workspaceId) }
                        entry<Screen.ChapterOutline> { key -> RetiredWorkspacePage(key.workspaceId) }
                        entry<Screen.BookBranchMerge> { key -> RetiredWorkspacePage(key.workspaceId) }
                        entry<Screen.BookTurnReview> { key -> RetiredWorkspacePage(key.workspaceId) }
                        entry<Screen.BookTrash> { key -> RetiredWorkspacePage(key.workspaceId) }
                        entry<Screen.BookReplace> { key -> RetiredWorkspacePage(key.workspaceId) }

                        entry<Screen.WorkspaceDetail> { key ->
                            WorkspaceDetailPage(key.id)
                        }

                        entry<Screen.WorkspaceTerminal> { key ->
                            WorkspaceTerminalPage(key.id, key.command)
                        }

                        entry<Screen.WorkspaceFileEditor> { key ->
                            WorkspaceFileEditorPage(
                                id = key.id,
                                area = WorkspaceStorageArea.valueOf(key.area),
                                path = key.path,
                                reveal = key.reveal,
                            )
                        }

                        entry<Screen.WorkspaceReader> { key ->
                            WorkspaceReaderPage(
                                id = key.id,
                                area = WorkspaceStorageArea.valueOf(key.area),
                                path = key.path,
                            )
                        }

                        entry<Screen.WorkspaceDeviceDirectory> { key ->
                            WorkspaceDeviceDirectoryPage(key.id, onEditingChanged = ::reportAssistiveDeviceEditing)
                        }

                        entry<Screen.WorkspaceLanSync> { key ->
                            WorkspaceLanSyncPage(key.id)
                        }

                        entry<Screen.SkillDetail> { key ->
                            SkillDetailPage(skillName = key.skillName)
                        }

                        entry<Screen.MessageSearch> {
                            SearchPage()
                        }

                        entry<Screen.Stats> {
                            StatsPage()
                        }
                    }.withDestinations()
                    TabletLayout(tablet) {
                        NavDisplay(
                            backStack = backStack,
                            sceneStrategies = if (tablet.wide && !tablet.shown) {
                                listOf(DirectoryStrategy)
                            } else emptyList(),
                            entryDecorators = listOf(
                                rememberSaveableStateHolderNavEntryDecorator(),
                                rememberViewModelStoreNavEntryDecorator(),
                            ),
                            modifier = Modifier.fillMaxSize(),
                            onBack = navigator::popBackStack,
                            transitionSpec = {
                                if (tablet.enabled) {
                                    slideInHorizontally(androidx.compose.animation.core.tween(200)) { it / 30 } +
                                        fadeIn(androidx.compose.animation.core.tween(160)) togetherWith
                                        fadeOut(androidx.compose.animation.core.tween(180))
                                } else if (backStack.size == 1) fadeIn() togetherWith fadeOut()
                                else {
                                    slideInHorizontally { it } togetherWith
                                        slideOutHorizontally { -it / 2 } + scaleOut(targetScale = 0.7f) + fadeOut()
                                }
                            },
                            popTransitionSpec = {
                                if (tablet.enabled) {
                                    fadeIn(androidx.compose.animation.core.tween(190)) togetherWith
                                        slideOutHorizontally(androidx.compose.animation.core.tween(190)) { it / 28 } +
                                        fadeOut(androidx.compose.animation.core.tween(180))
                                } else slideInHorizontally { -it / 2 } + scaleIn(initialScale = 0.7f) + fadeIn() togetherWith
                                    slideOutHorizontally { it }
                            },
                            predictivePopTransitionSpec = {
                                slideInHorizontally { -it / 2 } + scaleIn(initialScale = 0.7f) + fadeIn() togetherWith
                                    slideOutHorizontally { it }
                            },
                            entryProvider = destinations,
                        )
                    }
                    if (pendingReceipt == null && !showUndoRestartDialog && migrationState !is MigrationState.Migrating) {
                        org.koin.compose.koinInject<me.rerere.rikkihub.service.ChatService>().work?.let {
                            me.rerere.rikkihub.ui.pages.chat.WorkRecoveryDialog(it)
                        }
                    }
                    if (BuildConfig.DEBUG) {
                        Text(
                            text = "[开发模式]",
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 4.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error.copy(alpha = 0.7f)
                        )
                    }
                    AnimatedVisibility(
                        visible = migrationState is MigrationState.Migrating,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        val state = migrationState as? MigrationState.Migrating
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.95f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                CircularProgressIndicator()
                                Text(
                                    text = stringResource(R.string.db_migrating),
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                if (state != null) {
                                    Text(
                                        text = "v${state.from} → v${state.to}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                    // 直接画在根布局最上层：toast 以外的区域不拦截触摸（sonner 用全屏 Popup 盖住页面，
                    // 显示期间输入框、手势和弹窗里的点击都会异常）
                    Toaster(
                        state = toastState,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                }
            }

            pendingReceipt?.let { receipt ->
                RestoreReceiptDialog(
                    receipt = receipt,
                    canUndo = canUndoPendingReceipt,
                    onDismiss = {
                        pendingReceipt = null
                        appUiScope.launch { deviceStateStore.acknowledgeReceipt() }
                    },
                    onUndo = { snapshotId ->
                        pendingReceipt = null
                        appUiScope.launch {
                            runCatching {
                                check(!backupManager.hasPendingRestore()) {
                                    context.getString(R.string.backup_page_pending_restore_exists)
                                }
                                snapshotService.stageUndoRestore(snapshotId)
                                deviceStateStore.acknowledgeReceipt()
                                showUndoRestartDialog = true
                            }.onFailure { err ->
                                toastState.show(
                                    message = err.message ?: context.getString(R.string.backup_page_unknown_error),
                                    type = ToastType.Error,
                                )
                            }
                        }
                    },
                )
            }

            if (showUndoRestartDialog) {
                BackupDialog()
            }
        }
    }
}

sealed interface Screen : NavKey {
    @Serializable
    data object Home : Screen

    @Serializable
    data object Profile : Screen

    @Serializable
    data class Chat(
        val id: String,
        val text: String? = null,
        val files: List<String> = emptyList(),
        val nodeId: String? = null,
        // 新会话要聊的角色（会话已存在时忽略）
        val characterId: String? = null,
        // 新会话指定的助手（已存会话及有效原草稿仍按自身归属打开）
        val assistantId: String? = null,
    ) : Screen

    @Serializable
    data class ShareHandler(val text: String, val streamUri: String? = null) : Screen

    @Serializable
    data class Work(
        val tab: String = "home",
        val conversationId: String? = null,
        val target: String? = null,
        val id: String? = null,
        val extra: String? = null,
        val query: String = "",
    ) : Screen

    @Serializable
    data object History : Screen

    @Serializable
    data object Notes : Screen

    @Serializable
    data object Favorite : Screen

    @Serializable
    data object Assistant : Screen

    @Serializable
    data class AssistantDetail(val id: String) : Screen

    @Serializable
    data class AssistantBasic(val id: String) : Screen

    @Serializable
    data class AssistantPrompt(val id: String) : Screen

    @Serializable
    data class AssistantMemory(val id: String) : Screen

    /** 记忆库 [memoryId] 里的一个文件，[path] 为 null 时新建 */
    @Serializable
    data class MemoryFile(val memoryId: String, val path: String? = null) : Screen

    @Serializable
    data object GlobalMemory : Screen

    @Serializable
    data class AssistantRequest(val id: String) : Screen

    @Serializable
    data class AssistantMcp(val id: String) : Screen

    @Serializable
    data class AssistantLocalTool(val id: String) : Screen

    @Serializable
    data class AssistantGenericSubagent(val id: String) : Screen

    @Serializable
    data class AssistantInjections(val id: String) : Screen

    @Serializable
    data object Translator : Screen

    @Serializable
    data class Distill(
        val styleId: String? = null,
        val tab: String? = null,
        val targetAssistantId: String? = null,
        val targetEntryId: String? = null,
        val jobId: String? = null,
        val method: String? = null,
        val sessionId: String? = null,
    ) : Screen

    @Serializable
    data object SettingDistill : Screen

    @Serializable
    data object Setting : Screen

    @Serializable
    data object Backup : Screen

    @Serializable
    data object ImageGen : Screen

    @Serializable
    data object MediaCreationSessions : Screen

    @Serializable
    data class MediaCreation(val id: String) : Screen

    @Serializable
    data class WebView(val url: String = "", val contentId: String = "") : Screen

    @Serializable
    data object SettingTheme : Screen

    @Serializable
    data object SettingPreferencesTheme : Screen

    @Serializable
    data object SettingAssistiveBall : Screen

    @Serializable
    data object SettingRootPrivilege : Screen

    @Serializable
    data object SettingPreferencesNotification : Screen

    @Serializable
    data object SettingPreferencesGeneral : Screen

    @Serializable
    data object SettingPreferencesUI : Screen

    @Serializable
    data object SettingMessageDisplay : Screen

    @Serializable
    data object SettingPreferencesNetwork : Screen

    @Serializable
    data object SettingLanSync : Screen

    @Serializable
    data object SettingPreferencesWorkspace : Screen

    @Serializable
    data object SettingCCDisguise : Screen

    @Serializable
    data object SettingCacheKeepAlive : Screen

    @Serializable
    data object SettingTools : Screen

    @Serializable
    data class SettingSubagentPresets(val presetId: String? = null) : Screen

    @Serializable
    data class SettingToolDetail(val id: String) : Screen

    @Serializable
    data object SettingProvider : Screen

    @Serializable
    data class SettingProviderDetail(val providerId: String, val openModels: Boolean = false) : Screen

    @Serializable
    data object SettingModels : Screen

    @Serializable
    data object SettingTranslate : Screen

    @Serializable
    data object SettingAbout : Screen

    @Serializable
    data object SettingTuiqiao : Screen

    @Serializable
    data object SettingZaizao : Screen

    @Serializable
    data object SettingBook : Screen

    @Serializable
    data object SettingQubagu : Screen

    @Serializable
    data object SettingPromptTemplates : Screen

    @Serializable
    data class SettingPromptTemplateEdit(val id: String) : Screen

    @Serializable
    data object SettingPromptPolish : Screen

    @Serializable
    data object SettingMemoryDream : Screen

    @Serializable
    data object SettingImageSend : Screen

    @Serializable
    data object SettingCompression : Screen

    @Serializable
    data object SettingSearch : Screen

    @Serializable
    data class SettingSearchDetail(val serviceId: String) : Screen

    @Serializable
    data object SettingSpeech : Screen

    @Serializable
    data object SettingMedia : Screen

    @Serializable
    data class SettingMediaProviderDetail(val providerId: String) : Screen

    @Serializable
    data object SettingMcp : Screen

    @Serializable
    data object SettingCli : Screen

    @Serializable
    data object SettingFiles : Screen

    @Serializable
    data object SettingWeb : Screen

    @Serializable
    data object Debug : Screen

    @Serializable
    data object Log : Screen

    @Serializable
    data object QuickMessages : Screen

    @Serializable
    data class Prompts(val tab: Int = 0) : Screen

    @Serializable
    data class Lorebook(val id: String) : Screen

    @Serializable
    data class Dice(val id: String) : Screen

    @Serializable
    data object Characters : Screen

    @Serializable
    data object Persona : Screen

    @Serializable
    data class CharacterDetail(val id: String) : Screen

    @Serializable
    data object SettingWorldInfo : Screen

    @Serializable
    data object SettingRegex : Screen

    @Serializable
    data object GlobalTavernScripts : Screen

    @Serializable
    data class BoardLibrary(val assistantId: String? = null) : Screen

    @Serializable
    data object Skills : Screen

    @Serializable
    data object Workspaces : Screen

    @Serializable
    data class WorkspaceDetail(val id: String) : Screen

    @Serializable
    data class BookReplace(val workspaceId: String) : Screen

    @Serializable
    data class BookOutline(val workspaceId: String) : Screen

    @Serializable
    data class ChapterOutline(val workspaceId: String, val chapterId: String) : Screen

    @Serializable
    data class BookImport(val workspaceId: String) : Screen

    @Serializable
    data class BookHistory(val workspaceId: String, val path: String, val noticeId: String? = null) : Screen

    @Serializable
    data class BookBranchMerge(val workspaceId: String, val branchId: String) : Screen

    @Serializable
    data class BookTurnReview(val workspaceId: String, val conversationId: String, val messageId: String) : Screen

    @Serializable
    data class BookTrash(val workspaceId: String) : Screen

    /** [command] runs in a new tab (CLI install/login from a chat). */
    @Serializable
    data class WorkspaceTerminal(val id: String, val command: String? = null) : Screen

    @Serializable
    /** [reveal]: select the first place this text occurs when the file opens; empty = the end of the file. */
    data class WorkspaceFileEditor(val id: String, val area: String, val path: String, val reveal: String = "") : Screen

    @Serializable
    data class WorkspaceReader(val id: String, val area: String, val path: String) : Screen

    @Serializable
    data class WorkspaceDeviceDirectory(val id: String) : Screen

    @Serializable
    data class WorkspaceLanSync(val id: String) : Screen

    @Serializable
    /** [importToWorkspace]: the pick returns files and folders to copy into a workspace, not chat attachments. */
    data class FileManager(val pickRequest: String? = null, val importToWorkspace: Boolean = false) : Screen

    @Serializable
    data class FileManagerEditor(val root: FileManagerRoot, val path: String) : Screen

    @Serializable
    data class SkillDetail(val skillName: String) : Screen

    @Serializable
    data object MessageSearch : Screen

    @Serializable
    data object Stats : Screen
}

internal fun parseConversationDestination(conversationId: String?): Screen.Chat? =
    conversationId?.let(Uuid::parseOrNull)?.let { Screen.Chat(it.toString()) }

internal fun parseMediaCreationDestination(sessionId: String?): Screen.MediaCreation? =
    sessionId?.let(Uuid::parseOrNull)?.let { Screen.MediaCreation(it.toString()) }

internal fun sanitizeRestoredNavBackStack(
    backStack: MutableList<NavKey>,
    fallbackStart: () -> Screen,
) {
    var i = 0
    while (i < backStack.size) {
        when (val entry = backStack[i]) {
            is Screen.Chat -> {
                val parsedId = Uuid.parseOrNull(entry.id)
                if (parsedId == null) {
                    backStack.removeAt(i)
                    continue
                }
                val canonicalId = parsedId.toString()
                val canonicalNodeId = entry.nodeId?.let(Uuid::parseOrNull)?.toString()
                val canonicalCharacterId = entry.characterId?.let(Uuid::parseOrNull)?.toString()
                val canonicalAssistantId = entry.assistantId?.let(Uuid::parseOrNull)?.toString()
                if (canonicalId != entry.id ||
                    canonicalNodeId != entry.nodeId ||
                    canonicalCharacterId != entry.characterId ||
                    canonicalAssistantId != entry.assistantId
                ) {
                    backStack[i] = entry.copy(
                        id = canonicalId,
                        nodeId = canonicalNodeId,
                        characterId = canonicalCharacterId,
                        assistantId = canonicalAssistantId,
                    )
                }
            }
            is Screen.MediaCreation -> {
                val parsedId = Uuid.parseOrNull(entry.id)
                if (parsedId == null) {
                    backStack.removeAt(i)
                    continue
                }
                val canonicalId = parsedId.toString()
                if (canonicalId != entry.id) {
                    backStack[i] = entry.copy(id = canonicalId)
                }
            }
            else -> Unit
        }
        i++
    }
    if (backStack.isEmpty()) {
        backStack.add(fallbackStart())
    }
}

internal fun reconcileRestoredImModeRoot(
    backStack: MutableList<NavKey>,
    imMode: Boolean,
    classicStartChat: () -> Screen.Chat,
) {
    if (imMode) {
        if (backStack.firstOrNull() == Screen.Home) {
            for (index in backStack.lastIndex downTo 1) {
                if (backStack[index] == Screen.Home) backStack.removeAt(index)
            }
        } else {
            backStack.removeAll { it == Screen.Home }
            backStack.add(0, Screen.Home)
        }
    } else {
        backStack.removeAll { it == Screen.Home || it == Screen.Profile }
        if (backStack.isEmpty()) {
            backStack.add(classicStartChat())
        } else if (backStack.firstOrNull() !is Screen.Chat) {
            val fallback = classicStartChat()
            val candidate = if (backStack.any { it is Screen.Chat && it.id == fallback.id }) {
                Screen.Chat(id = Uuid.random().toString())
            } else {
                fallback
            }
            backStack.add(0, candidate)
        }
    }
}


@Composable
private fun RetiredWorkspacePage(workspaceId: String) {
    val toaster = LocalToaster.current
    val text = androidx.compose.ui.res.stringResource(R.string.workspace_legacy_book_files)
    LaunchedEffect(workspaceId) { toaster.show(text, type = ToastType.Info) }
    WorkspaceDetailPage(workspaceId, showFiles = true)
}
