package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.FloatingToolbarDefaults.ScreenOffset
import androidx.compose.material3.FloatingToolbarDefaults.floatingToolbarVerticalNestedScroll
import me.rerere.rikkihub.ui.components.ui.AppFloatingAction
import me.rerere.rikkihub.ui.components.ui.AppFloatingToolbar
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.Package01
import me.rerere.hugeicons.stroke.Tools
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkihub.data.datastore.mergeObjectEdits
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.context.ConfirmDetailExit
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AutoAIIcon
import me.rerere.rikkihub.ui.components.ui.PagerTab
import me.rerere.rikkihub.ui.components.ui.PagerTabs
import me.rerere.rikkihub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.setting.components.MediaGenerationProviderBasicConfigure
import me.rerere.rikkihub.ui.pages.setting.components.MediaGenerationProviderModelsConfigure
import me.rerere.rikkihub.ui.pages.setting.components.typeName
import org.koin.androidx.compose.koinViewModel
import kotlin.uuid.Uuid
import me.rerere.rikkihub.ui.theme.AppSpacing

private enum class MediaProviderDetailTab(
    override val icon: ImageVector,
    @param:StringRes private val labelRes: Int,
) : PagerTab {
    BASIC(HugeIcons.Tools, R.string.setting_provider_page_basic_settings),
    MODELS(HugeIcons.Package01, R.string.setting_media_page_models);

    override val label: String
        @Composable get() = stringResource(labelRes)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingMediaProviderDetailPage(id: Uuid, vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    val provider = settings.mediaGenerationProviders.find { it.id == id } ?: return
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val pager = rememberPagerState { MediaProviderDetailTab.entries.size }
    // 草稿放在页面这一层，各分页共用，切换分页不会丢掉没保存的修改；点保存才写回设置
    val pending = vm.mediaDraft?.takeIf { it.base.id == id }
    val draft = pending?.edited ?: provider
    val base = pending?.base ?: provider
    val scope = rememberCoroutineScope()
    val updateDraft: (MediaGenerationProviderSetting) -> Unit = { edited ->
        vm.mediaDraft = if (edited == base) null else ProviderDraft(base, edited)
    }
    ConfirmDetailExit(
        dirty = { vm.mediaDraft?.let { it.base.id == id && it.base != it.edited } == true },
        discard = { vm.mediaDraft = null },
    )
    var expanded by rememberSaveable { mutableStateOf(true) }
    var showDeleteDialog by remember { mutableStateOf(false) }

    val onSave: () -> Unit = {
        // 没填模型 ID 的行不保存
        val saved = draft.copyProvider(models = draft.models.filter { it.modelId.isNotBlank() })
        val result = vm.saveProvider { latest ->
            val current = requireNotNull(latest.mediaGenerationProviders.find { it.id == id })
            require(current::class == base::class)
            val merged = mergeObjectEdits(MediaGenerationProviderSetting.serializer(), base, saved, current)
            latest.copy(mediaGenerationProviders = latest.mediaGenerationProviders.map { if (it.id == id) merged else it })
        }
        scope.launch {
            if (result.await()) {
                if (vm.mediaDraft === pending) vm.mediaDraft = null
                toaster.show(context.getString(R.string.setting_provider_page_save_success), type = ToastType.Success)
            }
        }
    }
    val onDelete = {
        vm.mediaDraft = null
        vm.updateSettings { latest ->
            latest.copy(mediaGenerationProviders = latest.mediaGenerationProviders.filter { it.id != id })
        }
        navController.popBackStack()
    }

    val name = provider.name.ifEmpty { provider.typeName }

    Scaffold(
        containerColor = LocalFinishes.current.linen,
        topBar = {
            AppTopBar(
                navigationIcon = {
                    BackButton()
                },
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AutoAIIcon(name, modifier = Modifier.size(22.dp))
                        Text(text = name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding()
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                PagerTabs(
                    pagerState = pager,
                    tabs = MediaProviderDetailTab.entries,
                    modifier = Modifier.padding(vertical = 4.dp),
                    contentPadding = PaddingValues(horizontal = AppSpacing.sm),
                )

                HorizontalPager(
                    state = pager,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                ) { page ->
                    val pageModifier = Modifier.floatingToolbarVerticalNestedScroll(
                        expanded = expanded,
                        onExpand = { expanded = true },
                        onCollapse = { expanded = false },
                    )
                    when (MediaProviderDetailTab.entries[page]) {
                        MediaProviderDetailTab.BASIC -> MediaGenerationProviderBasicConfigure(
                            setting = draft,
                            onValueChange = updateDraft,
                            modifier = pageModifier,
                        )

                        MediaProviderDetailTab.MODELS -> MediaGenerationProviderModelsConfigure(
                            setting = draft,
                            onValueChange = updateDraft,
                            modifier = pageModifier,
                        )
                    }
                }
            }

            // 键盘弹出时收起，不然会盖住正在输入的那一行
            AnimatedVisibility(
                visible = !WindowInsets.isImeVisible,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .offset(y = -ScreenOffset),
                enter = fadeIn() + scaleIn(initialScale = 0.8f),
                exit = fadeOut() + scaleOut(targetScale = 0.8f),
            ) {
                AppFloatingToolbar(
                    expanded = expanded,
                    leadingContent = {
                        IconButton(onClick = { showDeleteDialog = true }) {
                            Icon(HugeIcons.Delete01, stringResource(R.string.delete))
                        }
                    },
                ) {
                    AppFloatingAction(
                        expanded = expanded,
                        icon = HugeIcons.FloppyDisk,
                        label = stringResource(R.string.chat_page_save),
                        onClick = onSave,
                    )
                }
            }
        }
    }

    RikkaConfirmDialog(
        show = showDeleteDialog,
        title = stringResource(R.string.confirm_delete),
        confirmText = stringResource(R.string.delete),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            showDeleteDialog = false
            onDelete()
        },
        onDismiss = { showDeleteDialog = false },
    ) {
        Text(stringResource(R.string.common_delete_confirm_message, name))
    }
}
