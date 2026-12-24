package me.rerere.rikkihub.ui.pages.extensions

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Edit01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.ai.assistantNameFallback
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.CardGroupDivider
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.rememberDraftSheetState
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.components.ui.cardGroupItemShape
import me.rerere.rikkihub.ui.pages.extensions.QuickMessagesVM.Target
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.panelEntrance
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel

private val targetSaver = Saver<Target?, String>(
    save = { value -> value?.let { JsonInstant.encodeToString(it) } },
    restore = { JsonInstant.decodeFromString<Target>(it) },
)

@Composable
fun QuickMessagesPage(vm: QuickMessagesVM = koinViewModel()) {
    QuickMessageLibrary(vm, assistant = null)
}

@Composable
internal fun QuickMessagesSheet(assistant: Assistant, create: Boolean = false, onDismiss: () -> Unit) {
    QuickMessageLibrary(koinViewModel(), assistant, create, onDismiss)
}

@Composable
private fun QuickMessageLibrary(
    vm: QuickMessagesVM,
    assistant: Assistant?,
    create: Boolean = false,
    onDismiss: () -> Unit = {},
) {
    val settings = vm.settings.collectAsStateWithLifecycle().value
    val ownerId = assistant?.id
    val current = ownerId?.let { settings.getAssistantById(it) }
    val ownerName = current?.name?.ifBlank { stringResource(assistantNameFallback(ownerId)) }
    val scope = rememberCoroutineScope()
    val scroll = rememberLazyListState()
    var editing by rememberSaveable(ownerId, stateSaver = targetSaver) {
        mutableStateOf(if (create) Target(settings) else null)
    }
    var deleting by rememberSaveable(ownerId, stateSaver = targetSaver) { mutableStateOf<Target?>(null) }
    var busy by remember(ownerId) { mutableStateOf(false) }
    var failure by rememberSaveable(ownerId) { mutableStateOf<Int?>(null) }
    val canChange = !busy && !settings.init && (assistant == null || current != null)

    fun commit(action: suspend () -> Int?) {
        if (busy) return
        busy = true
        failure = null
        scope.launch {
            try {
                failure = action()
                if (failure == null) {
                    editing = null
                    deleting = null
                }
            } finally {
                busy = false
            }
        }
    }

    fun add() {
        failure = null
        editing = Target(settings)
    }

    val list: @Composable (Modifier, PaddingValues) -> Unit = { modifier, padding ->
        LazyColumn(modifier, state = scroll, contentPadding = padding) {
            if (settings.quickMessages.isEmpty()) {
                item {
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = if (assistant == null) 48.dp else 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (assistant == null) {
                            GlyphIcon(Glyphs.QuickMessages, null, size = 40.dp)
                            Text(stringResource(R.string.quick_messages_page_empty_title), style = MaterialTheme.typography.bodyLarge)
                        }
                        Text(
                            stringResource(if (assistant == null) R.string.quick_messages_page_empty_hint else R.string.quick_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else if (current != null && current.quickMessageIds.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.quick_none_enabled),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
            }
            itemsIndexed(settings.quickMessages, key = { _, message -> message.id }) { index, message ->
                val title = message.title.ifBlank { stringResource(R.string.quick_messages_page_untitled) }
                val edit = {
                    failure = null
                    editing = Target(settings, message)
                }
                Card(
                    modifier = Modifier.fillMaxWidth().animateItem(),
                    shape = cardGroupItemShape(index, settings.quickMessages.size),
                    colors = CustomColors.cardColorsOnSurfaceContainer,
                ) {
                    if (index > 0) CardGroupDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (assistant == null) GlyphIcon(Glyphs.QuickMessages, null, size = 19.dp)
                        Column(
                            Modifier.weight(1f).clickable(enabled = canChange, role = Role.Button,
                                onClickLabel = stringResource(R.string.edit), onClick = edit)
                                .heightIn(min = 48.dp).padding(horizontal = 6.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(title, style = MaterialTheme.typography.titleSmallEmphasized,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                message.content.ifBlank { stringResource(R.string.quick_messages_page_empty_content) },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = if (assistant == null) 2 else 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (current != null) Switch(
                            checked = message.id in current.quickMessageIds,
                            enabled = canChange,
                            onCheckedChange = { enabled ->
                                commit { vm.setEnabled(current.id, message, enabled, settings.readEpoch) }
                            },
                            contentDescription = title,
                            modifier = Modifier.testTag("quick_toggle_${message.id}"),
                        )
                        IconButton(onClick = edit, enabled = canChange, modifier = Modifier.size(38.dp)) {
                            Icon(HugeIcons.Edit01, stringResource(R.string.edit) + " · " + title, Modifier.size(18.dp))
                        }
                        IconButton(
                            enabled = canChange,
                            onClick = {
                                failure = null
                                deleting = Target(settings, message)
                            },
                            modifier = Modifier.size(38.dp),
                        ) {
                            Icon(HugeIcons.Delete01, stringResource(R.string.delete) + " · " + title,
                                Modifier.size(18.dp), MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }

    if (assistant == null) {
        Scaffold(
            topBar = {
                AppTopBar(
                    title = { Text(stringResource(R.string.assistant_page_quick_messages)) },
                    navigationIcon = { BackButton() },
                )
            },
            floatingActionButton = {
                Button(onClick = ::add, enabled = canChange, modifier = Modifier.size(48.dp), contentPadding = PaddingValues(0.dp)) {
                    Icon(HugeIcons.Add01, stringResource(R.string.quick_messages_page_add_title))
                }
            },
            containerColor = LocalFinishes.current.linen,
        ) { innerPadding ->
            list(Modifier.fillMaxSize(), innerPadding + PaddingValues(start = AppSpacing.sm, end = AppSpacing.sm,
                top = AppSpacing.sm, bottom = 76.dp))
        }
    }
    val target = editing
    if (assistant != null || target != null) {
        val original = target?.original
        var title by rememberSaveable(ownerId, target) { mutableStateOf(original?.title.orEmpty()) }
        var content by rememberSaveable(ownerId, target) { mutableStateOf(original?.content.orEmpty()) }
        val dismiss = { editing = null; onDismiss() }
        ModalBottomSheet(
            onDismissRequest = { if (!busy) dismiss() },
            sheetState = rememberDraftSheetState(
                dirty = title != original?.title.orEmpty() || content != original?.content.orEmpty(),
                saving = busy,
                onDiscard = dismiss,
            ),
            sheetGesturesEnabled = !busy && target == null,
            modifier = Modifier.testTag("quick_messages_sheet"),
        ) {
            Column(Modifier.fillMaxWidth().imePadding().padding(horizontal = 12.dp).panelEntrance(target != null)) {
                if (target == null) {
                    Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.assistant_page_quick_messages), style = MaterialTheme.typography.titleMediumEmphasized)
                            Text(
                                if (ownerName == null) stringResource(R.string.quick_missing)
                                else stringResource(R.string.quick_enabled_for, ownerName),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Button(
                            onClick = ::add, enabled = canChange, modifier = Modifier.testTag("quick_new"),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Icon(HugeIcons.Add01, null, Modifier.size(17.dp))
                            Text(stringResource(R.string.quick_new))
                        }
                        IconButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.size(38.dp)) {
                            Icon(HugeIcons.Cancel01, stringResource(R.string.workspace_terminal_close), Modifier.size(18.dp))
                        }
                    }
                    if (deleting == null) QuickFailure(failure)
                    list(Modifier.weight(1f, fill = false), PaddingValues(bottom = 12.dp))
                } else {
                    QuickMessageEditor(
                        target, ownerName, busy, canChange, failure,
                        title = title,
                        content = content,
                        onTitleChange = { title = it },
                        onContentChange = { content = it },
                        onCancel = { editing = null; failure = null },
                        onSave = { title, content, copy ->
                            val base = if (copy) Target(settings) else target
                            commit { vm.save(base, title, content, ownerId) }
                        },
                    )
                }
            }
        }
    }

    deleting?.let { target ->
        val title = target.original!!.title.ifBlank { stringResource(R.string.quick_messages_page_untitled) }
        val cancel = { if (!busy) { deleting = null; failure = null } }
        AlertDialog(
            onDismissRequest = cancel,
            title = { Text(stringResource(R.string.quick_messages_page_delete_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.quick_delete_scope, title, target.users.size))
                    QuickFailure(failure)
                }
            },
            dismissButton = {
                TextButton(onClick = cancel, enabled = !busy) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                TextButton(onClick = { commit { vm.delete(target) } }, enabled = canChange && failure != R.string.quick_conflict) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            },
        )
    }
}

@Composable
private fun QuickFailure(error: Int?) {
    if (error != null) Text(
        stringResource(error),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.padding(vertical = 4.dp),
    )
}

@Composable
private fun QuickMessageEditor(
    target: Target,
    ownerName: String?,
    busy: Boolean,
    canChange: Boolean,
    failure: Int?,
    title: String,
    content: String,
    onTitleChange: (String) -> Unit,
    onContentChange: (String) -> Unit,
    onCancel: () -> Unit,
    onSave: (String, String, Boolean) -> Unit,
) {
    val original = target.original
    val saveCopy = failure == R.string.quick_conflict
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(if (original == null) R.string.quick_messages_page_add_title else R.string.quick_messages_page_edit_title),
            modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMediumEmphasized,
        )
        TextButton(enabled = !busy, onClick = onCancel) { Text(stringResource(R.string.cancel)) }
        Button(
            onClick = { onSave(title.trim(), content.trim(), saveCopy) },
            enabled = canChange && title.isNotBlank() && content.isNotBlank(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            modifier = Modifier.testTag("quick_save"),
        ) {
            Text(stringResource(if (saveCopy) R.string.quick_save_copy else R.string.common_save))
        }
    }
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        QuickFailure(failure)
        if (original != null && !saveCopy) Text(
            stringResource(R.string.quick_edit_scope, target.users.size),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        ) else if (ownerName != null) Text(
            stringResource(R.string.quick_new_for, ownerName),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = title, onValueChange = onTitleChange, readOnly = busy,
            modifier = Modifier.fillMaxWidth().testTag("quick_title"),
            label = { Text(stringResource(R.string.assistant_page_quick_message_title)) },
            singleLine = true,
        )
        OutlinedTextField(
            value = content, onValueChange = onContentChange, readOnly = busy,
            modifier = Modifier.fillMaxWidth().testTag("quick_content"),
            label = { Text(stringResource(R.string.assistant_page_quick_message_content)) },
            minLines = 3, maxLines = 8,
        )
    }
}
