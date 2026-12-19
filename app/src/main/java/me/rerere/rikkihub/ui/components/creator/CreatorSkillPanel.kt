package me.rerere.rikkihub.ui.components.creator

import me.rerere.rikkihub.data.datastore.chatEffort
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.ai.provider.Model
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Task01
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.creator.CreatorSkillAction
import me.rerere.rikkihub.data.creator.CreatorSkillRecord
import me.rerere.rikkihub.data.creator.CreatorSkillService
import me.rerere.rikkihub.data.creator.CreatorSkillState
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.components.ui.SwitchSize
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.chat.ChatDraftStore
import me.rerere.rikkihub.ui.theme.AppIcon
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.utils.chatScreen
import me.rerere.rikkihub.utils.getActivity
import me.rerere.rikkihub.utils.navigateToChatPage
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

internal val LocalCreatorSkill = compositionLocalOf<CreatorSkillLauncher?> { null }

@Composable
internal fun Settings.visibleAssistants(): List<Assistant> {
    val state = koinInject<CreatorSkillService>().state
    val legacyVisible by remember(state) { state.map { it.legacyVisible }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(state.value.legacyVisible)
    return remember(assistants, legacyVisible) {
        if (legacyVisible) assistants else assistants.filterNot { CreatorAssistantDefinition.isCreator(it.id) }
    }
}

private val editStates = setOf("draft", "stopped", "error")
private val resumeStates = editStates + setOf("running", "permission", "review", "recovery")

internal class CreatorSkillLauncher(
    val service: CreatorSkillService,
    private val scope: AppScope,
    val conversationId: String,
    private val source: () -> CreatorSkillAction,
    private val onOpen: () -> Unit,
    private val report: (String) -> Unit,
) {
    var visible by mutableStateOf(false)
        private set
    var history by mutableStateOf(false)
        private set
    var current by mutableStateOf<CreatorSkillAction?>(null)
        private set
    var editing by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf("")
    private var resumeId by mutableStateOf<String?>(null)
    private val changes = Mutex()
    private var debounce: Job? = null
    private var dirty = false
    private class DraftRevision(var value: Long)
    private var revision = DraftRevision(0)
    private var writes by mutableIntStateOf(0)

    fun conflicted(record: CreatorSkillRecord?): Boolean =
        editing && !busy && writes == 0 && (record?.revision ?: 0L) != current?.revision

    fun last(state: CreatorSkillState): CreatorSkillRecord? {
        if (state.records.isEmpty()) return null
        val origin = source()
        val records = state.records.asSequence().filter {
            it.conversationId == origin.conversationId && it.assistantId == origin.assistantId && it.branch == origin.branch
        }
        return records.firstOrNull { it.id == resumeId } ?: records.firstOrNull { it.status in resumeStates }
    }

    fun open(quote: String = "", fresh: Boolean = false, records: Boolean = false) {
        onOpen()
        visible = true
        if (records) {
            history = true
            return
        }
        history = false
        val origin = source()
        if (!fresh && quote.isEmpty()) {
            if (current?.branch == origin.branch && (busy || dirty || current?.id == resumeId)) return
            last(service.state.value)?.let { select(it); return }
        }
        flush()
        revision = DraftRevision(0)
        current = origin.copy(id = Uuid.random().toString(), quote = quote)
        resumeId = null
        editing = true
        error = ""
        if (quote.isNotEmpty()) update(checkNotNull(current), immediate = true)
    }

    fun select(record: CreatorSkillRecord) {
        flush()
        history = false
        revision = DraftRevision(record.revision)
        current = CreatorSkillAction(
            "save", record.id, record.revision, record.assistantId, record.conversationId, record.branch,
            record.targetId, record.modelId, record.prompt, record.quote, cliEffort = record.cliEffort,
        )
        editing = record.status in editStates
        resumeId = record.id
        error = ""
    }

    fun revise(record: CreatorSkillRecord) {
        select(record)
        update(checkNotNull(current), immediate = true)
    }

    fun keepCopy() {
        val input = current ?: return
        revision = DraftRevision(0)
        update(input.copy(id = Uuid.random().toString(), revision = 0), immediate = true)
    }

    fun dismiss() {
        flush()
        if (current?.id?.let { id -> service.state.value.records.any {
                it.id == id && it.status in setOf("answered", "finished")
            } } == true && !editing) resumeId = null
        visible = false
    }

    fun showHistory() {
        flush()
        history = true
    }

    fun closeHistory() {
        history = false
    }

    fun toggle(enabled: Boolean) {
        scope.launch {
            try {
                service.act(CreatorSkillAction(if (enabled) "enable" else "disable"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report(e.message.orEmpty())
            }
        }
    }

    fun update(input: CreatorSkillAction, immediate: Boolean = false) {
        current = input
        editing = true
        dirty = true
        resumeId = input.id
        debounce?.cancel()
        if (immediate) flush() else debounce = scope.launch {
            delay(280)
            debounce = null
            flush()
        }
    }

    fun flush() {
        if (!dirty) return
        dispatch("save")
    }

    fun dispatch(
        action: String,
        record: CreatorSkillRecord? = null,
        selected: Map<String, String> = emptyMap(),
    ) {
        val draft = current ?: return
        if (busy && action != "save") return
        debounce?.cancel()
        debounce = null
        dirty = false
        val version = revision
        val saving = action == "save"
        if (saving) writes++ else busy = true
        error = ""
        scope.launch {
            try {
                changes.withLock {
                    // Only advance the edited revision from our own saves, never from a remote refresh.
                    val expected = record?.revision ?: version.value
                    val result = service.act(draft.copy(action = action, revision = expected, selected = selected))
                    val updated = result.records.firstOrNull { it.id == draft.id }
                    if (updated != null && saving) version.value = updated.revision
                    if (revision !== version) return@withLock
                    if (action == "delete") {
                        current = null
                        resumeId = null
                        history = true
                    } else if (updated != null) {
                        if (saving) {
                            current = current?.copy(revision = updated.revision)
                        } else {
                            select(updated)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = e.message.orEmpty()
                if (draft.id == current?.id) {
                    error = message
                    if (saving || action == "send") dirty = true
                }
                if (!visible || history || draft.id != current?.id) report(message)
            } finally {
                if (saving) writes-- else busy = false
            }
        }
    }
}

@Composable
internal fun rememberCreatorSkill(
    assistant: Assistant,
    conversation: Conversation? = null,
    model: Model? = null,
    onOpen: () -> Unit = {},
): CreatorSkillLauncher {
    val settings = LocalSettings.current
    val service = koinInject<CreatorSkillService>()
    val scope = koinInject<AppScope>()
    val toaster = LocalToaster.current
    val origin by rememberUpdatedState {
        val node = conversation?.messageNodes?.lastOrNull()
        val owner = if (!CreatorAssistantDefinition.isCreator(assistant.id)) assistant
            else settings.assistants.firstOrNull { it.enabled && !CreatorAssistantDefinition.isCreator(it.id) }
        CreatorSkillAction(
            action = "save",
            assistantId = assistant.id.toString(),
            targetId = owner?.id?.toString().orEmpty(),
            conversationId = conversation?.id?.toString().orEmpty(),
            branch = conversation?.let { "${it.generation}:${node?.id ?: ""}:${node?.currentMessage?.id ?: ""}" }.orEmpty(),
            modelId = (model?.id ?: assistant.chatModelId ?: settings.chatModelId).toString(),
            cliEffort = settings.chatEffort(assistant).takeIf { model == null || model.id == (assistant.chatModelId ?: settings.chatModelId) },
        )
    }
    val open by rememberUpdatedState(onOpen)
    val launcher = remember(assistant.id, conversation?.id, conversation?.generation, service) {
        CreatorSkillLauncher(service, scope, conversation?.id?.toString().orEmpty(), { origin() }, { open() }) {
            toaster.show(it)
        }
    }
    DisposableEffect(launcher) { onDispose { launcher.flush() } }
    if (launcher.visible) CreatorSkillPanel(launcher)
    return launcher
}

@Composable
internal fun CreatorSkillIndicator(modifier: Modifier) {
    val launcher = LocalCreatorSkill.current ?: return
    val state by launcher.service.state.collectAsStateWithLifecycle()
    val record = launcher.last(state) ?: return
    if (!state.enabled || record.status == "draft") return
    val label = recordLabel(record)
    if (record.status == "running") {
        CircularProgressIndicator(modifier.size(13.dp).semantics { contentDescription = label }, strokeWidth = 2.dp)
    } else {
        AppIcon(HugeIcons.Task01, label, modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable
internal fun CreatorSkillRow(launcher: CreatorSkillLauncher, beforeOpen: () -> Unit = {}) {
    val state by launcher.service.state.collectAsStateWithLifecycle()
    val record = launcher.last(state)
    val title = stringResource(R.string.creator_skill_title)
    val scope = stringResource(R.string.tavern_vars_global)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 54.dp).testTag("creator_skill_row"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            Modifier.weight(1f).clickable(role = Role.Button) { beforeOpen(); launcher.open() }
                .padding(horizontal = 8.dp, vertical = 6.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                when {
                    !state.enabled -> stringResource(R.string.creator_skill_off)
                    record != null -> recordLabel(record)
                    else -> scope + " · " + stringResource(R.string.creator_skill_hint)
                },
                maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (record != null && state.enabled) {
            SkillLink(R.string.creator_skill_new) { beforeOpen(); launcher.open(fresh = true) }
        }
        SkillLink(R.string.creator_skill_history) { beforeOpen(); launcher.open(records = true) }
        Switch(
            checked = state.enabled, onCheckedChange = launcher::toggle, contentDescription = "$title · $scope",
            modifier = Modifier.testTag("creator_skill_toggle"),
        )
    }
}

@Composable
internal fun SkillLink(label: Int, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(
        onClick = onClick, enabled = enabled,
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
        modifier = Modifier.heightIn(min = 36.dp),
    ) {
        Text(stringResource(label), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

internal fun skillTime(time: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(time))

@Composable
private fun recordLabel(record: CreatorSkillRecord) = stringResource(
    when (record.status) {
        "draft" -> R.string.creator_status_draft
        "running" -> R.string.creator_skill_running
        "permission" -> R.string.creator_skill_waiting
        "review" -> R.string.creator_skill_review
        "answered" -> R.string.creator_skill_answered
        "stopped" -> R.string.creator_skill_stopped
        "error" -> R.string.creator_skill_error
        "recovery" -> R.string.creator_status_recovery
        else -> R.string.creator_skill_finished
    }
)

@Composable
private fun CreatorSkillPanel(launcher: CreatorSkillLauncher) {
    val state by launcher.service.state.collectAsStateWithLifecycle()
    val input = launcher.current
    val record = state.records.firstOrNull { it.id == input?.id }
    LaunchedEffect(record?.revision, launcher.busy, launcher.editing, launcher.history) {
        if (record != null && !launcher.editing && !launcher.busy && !launcher.history && record.revision != input?.revision) {
            launcher.select(record)
        }
    }
    fun back() {
        if (launcher.history && input != null) launcher.closeHistory()
        else launcher.dismiss()
    }
    val panel: @Composable ColumnScope.() -> Unit = {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(if (launcher.history) R.string.creator_skill_records else R.string.creator_skill_title),
                    style = MaterialTheme.typography.titleMedium, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = state.enabled,
                    onCheckedChange = launcher::toggle,
                    size = SwitchSize.Small,
                    contentDescription = stringResource(R.string.creator_skill_title),
                    modifier = Modifier.testTag("creator_skill_panel_toggle"),
                )
                if (launcher.history) {
                    SkillLink(R.string.creator_skill_new, !launcher.busy) { launcher.open(fresh = true) }
                } else {
                    SkillLink(R.string.creator_skill_history, !launcher.busy, launcher::showHistory)
                }
                SkillLink(R.string.floating_chat_collapse, onClick = launcher::dismiss)
            }
            if (!state.enabled) {
                Text(stringResource(R.string.creator_skill_off), style = MaterialTheme.typography.bodyMedium)
            }
            if (launcher.history) {
                SkillHistory(launcher, state)
            } else if (input != null) {
                key(input.id) {
                    SkillSession(launcher, input, record, state.enabled)
                }
            }
        }
    }
    if (LocalConfiguration.current.screenWidthDp >= 720) {
        Dialog(onDismissRequest = ::back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterEnd) {
                Spacer(Modifier.fillMaxSize().clickable(onClick = launcher::dismiss))
                Surface(color = LocalFinishes.current.paper, modifier = Modifier.width(440.dp).fillMaxHeight()) {
                    Column(
                        Modifier.safeDrawingPadding().imePadding().padding(12.dp).testTag("creator_skill_panel"),
                        content = panel,
                    )
                }
            }
        }
    } else {
        ModalBottomSheet(
            onDismissRequest = launcher::dismiss,
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            ),
        ) {
            BackHandler(enabled = launcher.history && input != null, onBack = ::back)
            Column(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 8.dp).testTag("creator_skill_panel"),
                content = panel,
            )
        }
    }
}

@Composable
private fun ColumnScope.SkillHistory(launcher: CreatorSkillLauncher, state: CreatorSkillState) {
    val settings = LocalSettings.current
    val creator = settings.assistants.firstOrNull { CreatorAssistantDefinition.isCreator(it.id) && state.legacyVisible }
    val repo = koinInject<ConversationRepository>()
    val store = koinInject<SettingsStore>()
    val drafts = koinViewModel<ChatDraftStore>(viewModelStoreOwner = LocalContext.current.getActivity() as ComponentActivity)
    val old = if (creator == null) emptyList() else remember(repo, creator.id) {
        repo.getConversationsOfAssistant(creator.id)
    }.collectAsStateWithLifecycle(initialValue = emptyList()).value
    val nav = LocalNavController.current
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    var deleting by remember { mutableStateOf<String?>(null) }
    val records = state.records
    if (launcher.error.isNotBlank()) Text(launcher.error, color = MaterialTheme.colorScheme.error)
    LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth()) {
        if (records.isEmpty()) {
            item {
                Text(stringResource(R.string.creator_skill_empty), Modifier.padding(vertical = 12.dp))
                SkillLink(R.string.creator_skill_new) { launcher.open(fresh = true) }
            }
        }
        items(records, key = { it.id }) { record ->
            val target = settings.assistants.firstOrNull { it.id.toString() == record.targetId }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(
                    Modifier.weight(1f).clickable(enabled = !launcher.busy) { launcher.select(record) }
                        .padding(vertical = 8.dp)
                ) {
                    Text(
                        record.prompt.ifBlank { record.quote }.ifBlank { stringResource(R.string.creator_status_draft) },
                        maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        listOfNotNull(target?.name?.ifBlank { null }, recordLabel(record), skillTime(record.updatedAt))
                            .joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (deleting == record.id) {
                    SkillLink(R.string.cancel) { deleting = null }
                    SkillLink(R.string.creator_skill_delete, !launcher.busy) {
                        launcher.select(record)
                        launcher.showHistory()
                        launcher.dispatch("delete", record)
                        deleting = null
                    }
                } else if (record.status !in setOf("running", "permission", "recovery", "review")) {
                    SkillLink(R.string.delete, !launcher.busy) { deleting = record.id }
                }
            }
        }
        if (creator != null) {
            item {
                Text(stringResource(R.string.creator_skill_legacy), style = MaterialTheme.typography.titleSmall)
                Row {
                    if (creator.enabled) {
                        SkillLink(R.string.creator_skill_legacy_new) {
                            scope.launch {
                                try {
                                    val id = Uuid.random()
                                    val tablet = nav.tablet
                                    if (tablet?.enabled == true) {
                                        tablet.leave(changingChat = true) {
                                            drafts.requestedAssistant = id to creator.id
                                            launcher.dismiss()
                                            nav.replace(chatScreen(id))
                                        }
                                    } else {
                                        store.updateAssistant(creator.id)
                                        launcher.dismiss()
                                        navigateToChatPage(nav, id)
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    toaster.show(e.message.orEmpty())
                                }
                            }
                        }
                    }
                    SkillLink(R.string.settings) { nav.navigate(Screen.AssistantDetail(creator.id.toString())) }
                }
            }
            items(old, key = { "legacy-${it.id}" }) { oldChat ->
                Text(
                    oldChat.title.ifBlank { creator.name },
                    modifier = Modifier.fillMaxWidth().clickable {
                        launcher.dismiss()
                        navigateToChatPage(nav, oldChat.id)
                    }.padding(vertical = 10.dp),
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
