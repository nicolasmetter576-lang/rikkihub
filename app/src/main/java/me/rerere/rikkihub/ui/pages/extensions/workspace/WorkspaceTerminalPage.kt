package me.rerere.rikkihub.ui.pages.extensions.workspace

import me.rerere.rikkihub.ui.theme.AppIcon
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Add01
import me.rerere.rikkihub.ui.components.ui.ScrollablePageTabs
import me.rerere.rikkihub.ui.components.ui.ChoiceButton
import androidx.compose.ui.semantics.Role
import android.graphics.Typeface
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import android.view.View
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import kotlinx.coroutines.flow.flowOf
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.ColorMode
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf

@Composable
fun WorkspaceTerminalPage(id: String, command: String? = null, onBack: (() -> Unit)? = null) {
    val isStandaloneShared = id == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID
    val runtimeManager: me.rerere.rikkihub.data.workspace.WorkspaceRuntimeManager = koinInject()
    val sharedState by runtimeManager.sharedRuntimeState.collectAsStateWithLifecycle()
    val vm: WorkspaceDetailVM? = if (isStandaloneShared) null else koinViewModel(key = if (onBack == null) null else "terminal-$id", parameters = { parametersOf(id) })
    val state = vm?.state?.collectAsStateWithLifecycle()?.value
    val sessionManager: WorkspaceTerminalSessionManager = koinInject()
    val root = if (isStandaloneShared) id else state?.workspace?.root
    val terminalStateFlow = remember(root, sessionManager) {
        root?.let(sessionManager::observeWorkspace) ?: flowOf(WorkspaceTerminalTabsState())
    }
    val terminalState by terminalStateFlow.collectAsStateWithLifecycle(
        initialValue = WorkspaceTerminalTabsState(),
    )
    val toaster = LocalToaster.current
    var pendingCloseTabId by remember(root) { mutableStateOf<Long?>(null) }

    LaunchedEffect(root, terminalState.errorMessage, terminalState.tabs.isNotEmpty()) {
        val workspaceRoot = root ?: return@LaunchedEffect
        val message = terminalState.errorMessage
        if (!message.isNullOrBlank() && terminalState.tabs.isNotEmpty()) {
            toaster.show(message, type = ToastType.Error)
            sessionManager.clearError(workspaceRoot)
        }
    }

    val shellCompatibilityMode = if (isStandaloneShared) {
        sharedState.shellCompatibilityMode
    } else {
        state?.workspace?.shellCompatibilityMode ?: false
    }
    // A command opens its own tab once; otherwise make sure there is a shell.
    var commandStarted by rememberSaveable(id, command) { mutableStateOf(false) }
    LaunchedEffect(root, shellCompatibilityMode) {
        val workspaceRoot = root ?: return@LaunchedEffect
        if (command != null && !commandStarted) {
            commandStarted = true
            sessionManager.createTab(workspaceRoot, shellCompatibilityMode, initialCommand = command)
        } else {
            sessionManager.ensureSession(workspaceRoot, shellCompatibilityMode)
        }
    }

    RikkihubTheme(colorMode = ColorMode.DARK) {
        Scaffold { innerPadding ->
            WorkspaceTerminalContent(
                root = root,
                onBack = onBack,
                state = terminalState,
                contentPadding = innerPadding,
                onCreateTab = { root?.let { sessionManager.createTab(it, shellCompatibilityMode) } },
                onSelectTab = { tabId ->
                    root?.let { sessionManager.selectTab(it, tabId) }
                },
                onCloseTab = { tabId ->
                    pendingCloseTabId = tabId
                },
            )
        }

        val pendingCloseTab = terminalState.tabs.firstOrNull { it.id == pendingCloseTabId }
        if (pendingCloseTab != null) {
            AlertDialog(
                onDismissRequest = { pendingCloseTabId = null },
                title = {
                    Text(
                        stringResource(
                            R.string.workspace_terminal_close_confirm_title,
                            pendingCloseTab.number,
                        ),
                    )
                },
                text = {
                    Text(stringResource(R.string.workspace_terminal_close_confirm_message))
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            root?.let { sessionManager.closeTab(it, pendingCloseTab.id) }
                            pendingCloseTabId = null
                        },
                    ) {
                        Text(stringResource(R.string.workspace_terminal_close))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingCloseTabId = null }) {
                        Text(stringResource(R.string.common_cancel))
                    }
                },
            )
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun WorkspaceTerminalContent(
    root: String?,
    onBack: (() -> Unit)?,
    state: WorkspaceTerminalTabsState,
    contentPadding: PaddingValues,
    onCreateTab: () -> Unit,
    onSelectTab: (Long) -> Unit,
    onCloseTab: (Long) -> Unit,
) {
    val selectedIndex = state.tabs.indexOfFirst { it.id == state.selectedTabId }
        .takeIf { it >= 0 }
        ?: 0
    val selectedTab = state.tabs.getOrNull(selectedIndex)

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .consumeWindowInsets(contentPadding)
            // Resize to the final IME height at animation start so the toolbar moves immediately
            // and terminal rows stay stable instead of sending a SIGWINCH for every frame.
            .windowInsetsPadding(WindowInsets.imeAnimationTarget),
        color = Color.Black,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .background(MaterialTheme.colorScheme.surface),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onClick = onBack)
                Box(modifier = Modifier.weight(1f)) {
                    if (selectedTab != null) {
                        ScrollablePageTabs(state.tabs.size, selectedIndex) { index, tabModifier ->
                            val tab = state.tabs[index]
                            val tabDescription = stringResource(
                                R.string.workspace_terminal_tab,
                                tab.number,
                            )
                            val tabTitle = tab.title ?: tabDescription
                            val isSelected = selectedTab.id == tab.id
                            ChoiceButton(
                                role = Role.Tab,
                                height = 44.dp,
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                contentPadding = PaddingValues(0.dp),
                                selected = isSelected,
                                onClick = { onSelectTab(tab.id) },
                                modifier = tabModifier
                                    .height(48.dp)
                                    .widthIn(min = 160.dp, max = 240.dp)
                                    .semantics {
                                        contentDescription = tabTitle
                                    },
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 16.dp, end = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = tabTitle,
                                        modifier = Modifier
                                            .weight(1f)
                                            .then(
                                                if (isSelected) Modifier.basicMarquee(iterations = Int.MAX_VALUE)
                                                else Modifier,
                                            ),
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = if (isSelected) TextOverflow.Clip else TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                    val closeDescription = stringResource(
                                        R.string.workspace_terminal_close_tab,
                                        tab.number,
                                    )
                                    IconButton(
                                        onClick = { onCloseTab(tab.id) },
                                        modifier = Modifier
                                            .size(48.dp)
                                            .semantics {
                                                contentDescription = closeDescription
                                            },
                                    ) {
                                        AppIcon(HugeIcons.Cancel01, null, Modifier.size(17.dp))
                                    }
                                }
                            }
                        }
                    }
                }
                val newTabDescription = stringResource(R.string.workspace_terminal_new_tab)
                IconButton(
                    onClick = onCreateTab,
                    enabled = root != null && !state.isCreating,
                    modifier = Modifier
                        .size(48.dp)
                        .semantics { contentDescription = newTabDescription },
                ) {
                    AppIcon(HugeIcons.Add01, null, Modifier.size(20.dp))
                }
            }
            if (selectedTab != null) {
                WorkspaceTerminalTabContent(
                    tab = selectedTab,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                )
            } else {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = when {
                            root == null || state.isCreating || state.readiness == WorkspaceTerminalReadiness.Loading -> {
                                stringResource(R.string.workspace_terminal_loading)
                            }
                            state.readiness == WorkspaceTerminalReadiness.NotInstalled -> {
                                stringResource(R.string.workspace_terminal_not_installed)
                            }
                            state.readiness == WorkspaceTerminalReadiness.Unavailable -> {
                                state.errorMessage?.takeIf { it.isNotBlank() }
                                    ?: stringResource(R.string.workspace_terminal_unavailable)
                            }
                            !state.errorMessage.isNullOrBlank() -> state.errorMessage
                            else -> stringResource(R.string.workspace_terminal_no_tabs)
                        },
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.7f),
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkspaceTerminalTabContent(
    tab: WorkspaceTerminalTab,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val terminalTextSizePx = with(LocalDensity.current) { 12.sp.roundToPx() }
    val terminalTypeface = remember(context) {
        ResourcesCompat.getFont(context, R.font.jetbrains_mono) ?: Typeface.MONOSPACE
    }
    var controlDown by remember(tab.id) { mutableStateOf(false) }
    var altDown by remember(tab.id) { mutableStateOf(false) }
    val currentTab by rememberUpdatedState(tab)
    var appliedTextSizePx by remember { mutableStateOf(-1) }
    var appliedTypeface by remember { mutableStateOf<Typeface?>(null) }
    val layoutListener = remember {
        View.OnLayoutChangeListener { view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left == oldRight - oldLeft && bottom - top == oldBottom - oldTop) return@OnLayoutChangeListener
            val termView = view as? TerminalView ?: return@OnLayoutChangeListener
            val active = currentTab
            if (termView.currentSession === active.session) {
                active.client.syncEmulatorSize(active.session)
            }
        }
    }
    val viewClient = remember(tab.id) {
        WorkspaceTerminalViewClient(
            context = context,
            onEmulatorSizeChanged = {
                val active = currentTab
                val termView = active.client.terminalView
                if (termView != null && termView.currentSession === active.session) {
                    active.client.syncEmulatorSize(active.session)
                }
            },
        )
    }
    viewClient.controlDown = controlDown
    viewClient.altDown = altDown

    DisposableEffect(tab.id, viewClient) {
        onDispose {
            if (tab.client.terminalView === viewClient.terminalView) {
                tab.client.terminalView = null
            }
            viewClient.terminalView = null
        }
    }

    Column(modifier = modifier) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { viewContext ->
                    TerminalView(viewContext, null).apply {
                        isFocusable = true
                        isFocusableInTouchMode = true
                        setTerminalViewClient(viewClient)
                        tab.client.terminalView = this
                        viewClient.terminalView = this
                        attachSession(tab.session)
                        setTextSize(terminalTextSizePx)
                        setTypeface(terminalTypeface)
                        appliedTextSizePx = terminalTextSizePx
                        appliedTypeface = terminalTypeface
                        addOnLayoutChangeListener(layoutListener)
                        post {
                            val active = currentTab
                            if (currentSession === active.session) {
                                active.client.syncEmulatorSize(active.session)
                            }
                            viewClient.focusAndShowKeyboard()
                        }
                    }
                },
                update = { terminalView ->
                    terminalView.isFocusable = true
                    terminalView.isFocusableInTouchMode = true
                    // Bind client & session BEFORE textSize/typeface so updateSize() never targets a stale tab.
                    terminalView.setTerminalViewClient(viewClient)
                    tab.client.terminalView = terminalView
                    viewClient.terminalView = terminalView
                    val sessionChanged = terminalView.currentSession !== tab.session
                    if (sessionChanged) {
                        terminalView.attachSession(tab.session)
                    }
                    if (appliedTextSizePx != terminalTextSizePx) {
                        terminalView.setTextSize(terminalTextSizePx)
                        appliedTextSizePx = terminalTextSizePx
                    }
                    if (appliedTypeface !== terminalTypeface) {
                        terminalView.setTypeface(terminalTypeface)
                        appliedTypeface = terminalTypeface
                    }
                    if (sessionChanged) {
                        terminalView.post {
                            val active = currentTab
                            if (terminalView.currentSession === active.session) {
                                active.client.syncEmulatorSize(active.session)
                            }
                        }
                    }
                    terminalView.onScreenUpdated()
                },
                onRelease = { terminalView ->
                    terminalView.removeOnLayoutChangeListener(layoutListener)
                },
            )
            if (tab.finished) {
                Text(
                    text = stringResource(R.string.workspace_terminal_exited),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.7f),
                )
            }
        }
        TerminalExtraKeysBar(
            controlDown = controlDown,
            altDown = altDown,
            onControlToggle = { controlDown = !controlDown },
            onAltToggle = { altDown = !altDown },
            onSendText = { tab.session.writeText(it) },
        )
    }
}

@Composable
private fun TerminalExtraKeysBar(
    controlDown: Boolean,
    altDown: Boolean,
    onControlToggle: () -> Unit,
    onAltToggle: () -> Unit,
    onSendText: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TerminalExtraKey("ESC", Modifier.weight(1f)) { onSendText("\u001B") }
            TerminalExtraKey("TAB", Modifier.weight(1f)) { onSendText("\t") }
            TerminalExtraKey(
                "CTRL",
                Modifier.weight(1f),
                selected = controlDown,
                onClick = onControlToggle,
            )
            TerminalExtraKey(
                "ALT",
                Modifier.weight(1f),
                selected = altDown,
                onClick = onAltToggle,
            )
            TerminalExtraKey("-", Modifier.weight(1f)) { onSendText("-") }
            TerminalExtraKey("/", Modifier.weight(1f)) { onSendText("/") }
            TerminalExtraKey("|", Modifier.weight(1f)) { onSendText("|") }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TerminalExtraKey("←", Modifier.weight(1f)) { onSendText("\u001B[D") }
            TerminalExtraKey("↓", Modifier.weight(1f)) { onSendText("\u001B[B") }
            TerminalExtraKey("↑", Modifier.weight(1f)) { onSendText("\u001B[A") }
            TerminalExtraKey("→", Modifier.weight(1f)) { onSendText("\u001B[C") }
            TerminalExtraKey("HOME", Modifier.weight(1f)) { onSendText("\u001B[H") }
            TerminalExtraKey("END", Modifier.weight(1f)) { onSendText("\u001B[F") }
        }
    }
}

@Composable
private fun TerminalExtraKey(
    label: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        textAlign = TextAlign.Center,
        modifier = modifier
            .background(
                color = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
                },
                shape = RoundedCornerShape(8.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        style = MaterialTheme.typography.labelMedium,
        color = if (selected) {
            MaterialTheme.colorScheme.onPrimary
        } else {
            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.9f)
        },
    )
}

private fun TerminalSession.writeText(text: String) {
    val bytes = text.toByteArray()
    write(bytes, 0, bytes.size)
}
