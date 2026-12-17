package me.rerere.rikkihub.ui.components.ai

import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.ui.graphics.SolidColor
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkihub.ui.hooks.useEditState
import me.rerere.rikkihub.ui.pages.assistant.AssistantCreationSheet
import me.rerere.rikkihub.ui.pages.assistant.AssistantVM
import org.koin.androidx.compose.koinViewModel
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.LookTop
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.ui.components.creator.LocalCreatorSkill
import me.rerere.rikkihub.ui.components.creator.visibleAssistants
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.ui.components.ui.UIAvatar
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.hooks.rememberAssistantState
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.amoledOutlineBorder
import kotlin.uuid.Uuid

@Composable
fun AssistantPicker(
    settings: Settings,
    onSelectAssistant: (Assistant) -> Unit,
    onReorderAssistants: (movedId: Uuid, targetId: Uuid) -> Unit,
    onUpdateCardAppearance: (assistantId: Uuid, note: String, cardWide: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onClickSetting: () -> Unit,
) {
    val state = rememberAssistantState(settings, onSelectAssistant)
    val defaultAssistantName = stringResource(R.string.assistant_page_default_assistant)
    var showPicker by remember { mutableStateOf(false) }

    val strong = LocalAmoledStrong.current
    Surface(
        onClick = { showPicker = true },
        modifier = modifier.height(48.dp),
        shape = MaterialTheme.shapes.small,
        color = if (strong) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = amoledOutlineBorder(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 12.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = HugeIcons.LookTop,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )

            Text(
                text = state.currentAssistant.name.ifEmpty { defaultAssistantName },
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )

            UIAvatar(
                name = state.currentAssistant.name.ifEmpty { defaultAssistantName },
                value = state.currentAssistant.avatar,
                onClick = onClickSetting,
            )
        }
    }

    if (showPicker) {
        AssistantPickerSheet(
            settings = settings,
            currentAssistant = state.currentAssistant,
            onAssistantSelected = { assistant ->
                showPicker = false
                state.setSelectAssistant(assistant)
            },
            onReorderAssistants = onReorderAssistants,
            onUpdateCardAppearance = onUpdateCardAppearance,
            onDismiss = {
                showPicker = false
            }
        )
    }
}

@Composable
private fun AssistantPickerSheet(
    settings: Settings,
    currentAssistant: Assistant,
    onAssistantSelected: (Assistant) -> Unit,
    onReorderAssistants: (movedId: Uuid, targetId: Uuid) -> Unit,
    onUpdateCardAppearance: (assistantId: Uuid, note: String, cardWide: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    val scope = rememberCoroutineScope()

    val navController = LocalNavController.current
    val vm = koinViewModel<AssistantVM>()
    val createState = useEditState<Assistant> { vm.addAssistant(it) }
    var query by remember { mutableStateOf("") }
    AssistantCreationSheet(createState)

    // 标签过滤状态
    var selectedTagIds by remember { mutableStateOf(emptySet<Uuid>()) }
    var isDraggingAny by remember { mutableStateOf(false) }
    var editingSlot by remember { mutableStateOf<Pair<Uuid, Boolean>?>(null) }

    // 停用的助手不列（正在用的除外），再按选中的标签过滤
    val creator = LocalCreatorSkill.current
    val assistants = settings.visibleAssistants()
    val skillTitle = stringResource(R.string.creator_skill_title)
    val filteredAssistants = remember(assistants, currentAssistant.id, selectedTagIds, query, skillTitle, creator) {
        assistants.map { assistant ->
            if (creator != null && CreatorAssistantDefinition.isCreator(assistant.id)) {
                assistant.copy(cardNote = listOf(skillTitle, assistant.cardNote).filter { it.isNotBlank() }.joinToString(" · "))
            } else assistant
        }.filter { assistant ->
            (assistant.enabled || assistant.id == currentAssistant.id) &&
                (query.isBlank() || assistant.name.contains(query, true) || assistant.cardNote.contains(query, true)) &&
                (selectedTagIds.isEmpty() || assistant.tags.any { tagId -> tagId in selectedTagIds })
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        // 拖动排序期间禁用下拉手势，避免向下拖卡片时把抽屉关掉
        sheetGesturesEnabled = !isDraggingAny,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.8f)
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            PickerToolbar(
                query = query,
                placeholder = stringResource(R.string.assistant_page_search_placeholder),
                onQueryChange = { query = it },
                onCreate = { createState.open(Assistant()) },
                onManage = {
                    onDismiss()
                    navController.navigate(Screen.Assistant)
                },
            )
            // 标签过滤器
            if (settings.assistantTags.isNotEmpty()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(settings.assistantTags, key = { tag -> tag.id }) { tag ->
                        val selected = tag.id in selectedTagIds
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                            contentColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            border = if (selected) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier
                                .clip(MaterialTheme.shapes.small)
                                .selectable(
                                    selected = selected,
                                    role = Role.Checkbox,
                                    onClick = {
                                        selectedTagIds = if (selected) {
                                            selectedTagIds - tag.id
                                        } else {
                                            selectedTagIds + tag.id
                                        }
                                    },
                                )
                                .heightIn(min = 28.dp),
                        ) {
                            Box(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = tag.name,
                                    style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, lineHeight = 16.sp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            // 双栏助手网格（无筛选时长按拖拽排序）
            AssistantCardGrid(
                assistants = filteredAssistants,
                selectedAssistantId = currentAssistant.id,
                dragEnabled = selectedTagIds.isEmpty() && query.isBlank(),
                showDisabledBadge = false,
                onClickAssistant = { assistant ->
                    if (creator != null && CreatorAssistantDefinition.isCreator(assistant.id)) {
                        onDismiss()
                        creator.open()
                    } else onAssistantSelected(assistant)
                },
                onOpenMenu = { slot ->
                    editingSlot = slot.assistant.id to slot.autoExpanded
                },
                onReorderAssistants = onReorderAssistants,
                onDraggingChange = { isDraggingAny = it },
                contentPadding = PaddingValues(bottom = 8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                cardContainerColor = { _, selected ->
                    if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
                },
                cardContentColor = { _, selected ->
                    if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                },
            )
        }
    }

    editingSlot?.let { (assistantId, autoExpanded) ->
        val target = settings.assistants.find { it.id == assistantId }
        if (target != null) {
            AssistantCardConfigDialog(
                assistant = target,
                autoExpanded = autoExpanded,
                onDismiss = { editingSlot = null },
                onSave = { note, cardWide ->
                    onUpdateCardAppearance(target.id, note, cardWide)
                    editingSlot = null
                },
                onOpenDetail = {
                    editingSlot = null
                    scope.launch {
                        sheetState.hide()
                        onDismiss()
                        navController.navigate(Screen.AssistantDetail(target.id.toString()))
                    }
                },
            )
        } else {
            editingSlot = null
        }
    }
}

@Composable
internal fun PickerToolbar(
    query: String,
    placeholder: String,
    onQueryChange: (String) -> Unit,
    onCreate: () -> Unit,
    onManage: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(Modifier.weight(1f), shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Row(Modifier.heightIn(min = 40.dp).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(HugeIcons.Search01, null, Modifier.size(17.dp))
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    singleLine = true,
                    decorationBox = { field ->
                        Box {
                            if (query.isEmpty()) Text(placeholder, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            field()
                        }
                    },
                )
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onQueryChange("") }, modifier = Modifier.size(36.dp)) {
                        Icon(HugeIcons.Cancel01, stringResource(R.string.setting_page_search_clear), Modifier.size(16.dp))
                    }
                }
            }
        }
        IconButton(onClick = onCreate) {
            Icon(HugeIcons.Add01, stringResource(R.string.file_manager_new))
        }
        TextButton(onClick = onManage) { Text(stringResource(R.string.extension_content_manage)) }
    }
}
