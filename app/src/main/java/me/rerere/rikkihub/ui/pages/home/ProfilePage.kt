package me.rerere.rikkihub.ui.pages.home

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Download04
import me.rerere.hugeicons.stroke.InLove
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.DisplaySetting
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.update.UpdateCheckStatus
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.components.ui.BackupReminderCard
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.CardGroupScope
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.UIAvatar
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.hooks.EditStateContent
import me.rerere.rikkihub.ui.hooks.useEditState
import me.rerere.rikkihub.ui.pages.work.WorkShortcut
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.Glyph
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.ui.theme.finish
import me.rerere.rikkihub.utils.openUrl
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel

private val ProfileFurnaceGlyph = Glyph(
    id = "profile/distill",
    label = R.string.forge_shell_title,
    physical = R.drawable.rk_object_furnace,
    line = R.drawable.rk_line_furnace,
)
private val ProfileProjectsGlyph = Glyph(
    id = "profile/projects",
    label = R.string.hub_projects,
    physical = R.drawable.rk_object_layout_dashboard,
    line = R.drawable.rk_line_layout_dashboard,
)
private val ProfileWorkspaceGlyph = Glyph(
    id = "profile/workspace",
    label = R.string.extensions_page_workspace,
    physical = R.drawable.rk_object_folder,
    line = R.drawable.rk_line_folder,
)
private val ProfileCharacterGlyph = Glyph(
    id = "profile/character",
    label = R.string.character_page_title,
    physical = R.drawable.rk_object_user_round,
    line = R.drawable.rk_line_user_round,
)
private val ProfileMemoryGlyph = Glyph(
    id = "profile/memory",
    label = R.string.global_memory_title,
    physical = R.drawable.rk_object_brain,
    line = R.drawable.rk_line_brain,
)
private val ProfileProviderGlyph = Glyph(
    id = "profile/provider",
    label = R.string.setting_page_providers,
    physical = R.drawable.rk_object_server,
    line = R.drawable.rk_line_server,
)
private val ProfileAssistantGlyph = Glyph(
    id = "profile/assistant",
    label = R.string.setting_page_assistant,
    physical = R.drawable.rk_object_bot,
    line = R.drawable.rk_line_bot,
)
private val ProfileSkillsGlyph = Glyph(
    id = "profile/skills",
    label = R.string.extensions_page_agent_skills,
    physical = R.drawable.rk_object_puzzle,
    line = R.drawable.rk_line_puzzle,
)
private val ProfileMcpGlyph = Glyph(
    id = "profile/mcp",
    label = R.string.setting_page_mcp,
    physical = R.drawable.rk_object_plug,
    line = R.drawable.rk_line_plug,
)
private val ProfileLanSyncGlyph = Glyph(
    id = "profile/lan_sync",
    label = R.string.lan_sync_title,
    physical = R.drawable.rk_object_network,
    line = R.drawable.rk_line_network,
)
private val ProfileWebGlyph = Glyph(
    id = "profile/web",
    label = R.string.setting_page_web_server,
    physical = R.drawable.rk_object_globe,
    line = R.drawable.rk_line_globe,
)
private val ProfileGuideGlyph = Glyph(
    id = "profile/guide",
    label = R.string.profile_page_guide,
    physical = R.drawable.rk_object_book_open,
    line = R.drawable.rk_line_book_open,
)

@Composable
fun ProfilePage(vm: ProfileVM = koinViewModel()) {
    val settings = LocalSettings.current
    val navController = LocalNavController.current
    val context = LocalContext.current
    val updateStatus by vm.updateStatus.collectAsStateWithLifecycle()
    val nicknameEditState = useEditState<String> { nickname ->
        vm.updateDisplaySetting { it.copy(userNickname = nickname.trim()) }
    }
    val face = LocalFinishes.current
    val activeChatId = navController.contextChat?.id

    Scaffold(
        topBar = {
            AppTopBar(
                title = { Text(stringResource(R.string.profile_page_title)) },
                navigationIcon = { BackButton() },
            )
        },
        containerColor = face.linen,
    ) { contentPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .finish(SolidColor(face.linen), grain = face.grain * 2),
            contentPadding = contentPadding + PaddingValues(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "hero") {
                ProfileHeaderCard(
                    settings = settings,
                    onEditNickname = { nicknameEditState.open(settings.displaySetting.userNickname) },
                    onUpdateDisplaySetting = vm::updateDisplaySetting,
                )
            }

            item(key = "notices") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val available = updateStatus as? UpdateCheckStatus.Available
                    if (available != null) {
                        Surface(
                            onClick = { context.openUrl(available.release.url) },
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    HugeIcons.Download04,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                                Text(
                                    text = stringResource(
                                        R.string.update_available_notification,
                                        available.release.displayVersion,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = stringResource(R.string.update_notification_action),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                    BackupReminderCard(
                        settings = settings,
                        onClick = { navController.navigate(Screen.Backup) },
                    )
                }
            }

            item(key = "quick_tools") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ProfileQuickTile(
                            labelRes = R.string.chat_page_menu_ai_translator,
                            icon = { GlyphIcon(Glyphs.Translator, size = 22.dp) },
                            onClick = { navController.navigate(Screen.Translator) },
                            modifier = Modifier.weight(1f),
                        )
                        ProfileQuickTile(
                            labelRes = R.string.media_creation_title,
                            icon = { GlyphIcon(Glyphs.Media, size = 22.dp) },
                            onClick = { navController.navigate(Screen.MediaCreationSessions) },
                            modifier = Modifier.weight(1f),
                        )
                        ProfileQuickTile(
                            labelRes = R.string.forge_shell_title,
                            icon = { GlyphIcon(ProfileFurnaceGlyph, size = 22.dp) },
                            onClick = { navController.navigate(Screen.Distill()) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ProfileQuickTile(
                            labelRes = R.string.favorite_page_title,
                            icon = { Icon(HugeIcons.InLove, contentDescription = null, modifier = Modifier.size(20.dp)) },
                            onClick = { navController.navigate(Screen.Favorite) },
                            modifier = Modifier.weight(1f),
                        )
                        ProfileQuickTile(
                            labelRes = R.string.stats_page_title,
                            icon = { GlyphIcon(Glyphs.Statistics, size = 22.dp) },
                            onClick = { navController.navigate(Screen.Stats) },
                            modifier = Modifier.weight(1f),
                        )
                        ProfileQuickTile(
                            labelRes = R.string.notes,
                            icon = { GlyphIcon(Glyphs.DrawerNotes, size = 22.dp) },
                            onClick = { navController.navigate(Screen.Notes) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            item(key = "workspace_and_history") {
                CardGroup(
                    title = { Text(stringResource(R.string.profile_page_workspace_section)) },
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                ) {
                    item(
                        onClick = { navController.navigate(Screen.Work(conversationId = activeChatId)) },
                        leadingContent = {
                            Box(modifier = Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                                WorkShortcut()
                            }
                        },
                        headlineContent = { Text(stringResource(R.string.work_access)) },
                    )
                    profileGlyphEntry(ProfileProjectsGlyph, R.string.hub_projects) {
                        navController.navigate(Screen.Work(tab = "projects", conversationId = activeChatId))
                    }
                    item(
                        onClick = { navController.navigate(Screen.History) },
                        leadingContent = {
                            Icon(HugeIcons.TransactionHistory, contentDescription = null, modifier = Modifier.size(20.dp))
                        },
                        headlineContent = { Text(stringResource(R.string.history_page_title)) },
                    )
                    profileGlyphEntry(ProfileWorkspaceGlyph, R.string.extensions_page_workspace) {
                        navController.navigate(Screen.Workspaces)
                    }
                    profileGlyphEntry(ProfileCharacterGlyph, R.string.character_page_title) {
                        navController.navigate(Screen.Characters)
                    }
                    profileGlyphEntry(ProfileMemoryGlyph, R.string.global_memory_title) {
                        navController.navigate(Screen.GlobalMemory)
                    }
                }
            }

            item(key = "config_and_extensions") {
                CardGroup(
                    title = { Text(stringResource(R.string.profile_page_tools)) },
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                ) {
                    profileGlyphEntry(ProfileProviderGlyph, R.string.setting_page_providers) {
                        navController.navigate(Screen.SettingProvider)
                    }
                    profileGlyphEntry(ProfileAssistantGlyph, R.string.setting_page_assistant) {
                        navController.navigate(Screen.Assistant)
                    }
                    profileGlyphEntry(ProfileSkillsGlyph, R.string.extensions_page_agent_skills) {
                        navController.navigate(Screen.Skills)
                    }
                    profileGlyphEntry(ProfileMcpGlyph, R.string.setting_page_mcp) {
                        navController.navigate(Screen.SettingMcp)
                    }
                    profileGlyphEntry(ProfileLanSyncGlyph, R.string.lan_sync_title) {
                        navController.navigate(Screen.SettingLanSync)
                    }
                    profileGlyphEntry(ProfileWebGlyph, R.string.setting_page_web_server) {
                        navController.navigate(Screen.SettingWeb)
                    }
                    profileGlyphEntry(ProfileGuideGlyph, R.string.profile_page_guide) {
                        navController.navigate(Screen.SkillDetail("rikkihub-guide"))
                    }
                    profileGlyphEntry(Glyphs.Settings, R.string.settings) {
                        navController.navigate(Screen.Setting)
                    }
                }
            }
        }
    }

    nicknameEditState.EditStateContent { nickname, onUpdate ->
        AlertDialog(
            onDismissRequest = { nicknameEditState.dismiss() },
            title = { Text(stringResource(R.string.profile_page_edit_nickname)) },
            text = {
                OutlinedTextField(
                    value = nickname,
                    onValueChange = onUpdate,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.placeholder_nickname)) },
                )
            },
            confirmButton = {
                TextButton(onClick = { nicknameEditState.confirm() }) {
                    Text(stringResource(R.string.chat_page_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { nicknameEditState.dismiss() }) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            },
        )
    }
}

@Composable
private fun ProfileHeaderCard(
    settings: Settings,
    onEditNickname: () -> Unit,
    onUpdateDisplaySetting: ((DisplaySetting) -> DisplaySetting) -> Unit,
) {
    val nickname = settings.displaySetting.userNickname.ifBlank { stringResource(R.string.user_default_name) }
    val face = LocalFinishes.current
    Surface(
        onClick = onEditNickname,
        shape = MaterialTheme.shapes.medium,
        color = Color.Transparent,
        modifier = Modifier
            .fillMaxWidth()
            .finish(face.group, MaterialTheme.shapes.medium, rim = face.rim, light = face.light)
            .amoledOutline(MaterialTheme.shapes.medium),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            UIAvatar(
                name = nickname,
                value = settings.displaySetting.userAvatar,
                size = 52.dp,
                onUpdate = { avatar -> onUpdateDisplaySetting { it.copy(userAvatar = avatar) } },
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = nickname,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.profile_page_edit_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                HugeIcons.PencilEdit01,
                contentDescription = stringResource(R.string.profile_page_edit_nickname),
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ProfileQuickTile(
    @StringRes labelRes: Int,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val face = LocalFinishes.current
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        color = Color.Transparent,
        modifier = modifier
            .finish(face.group, MaterialTheme.shapes.medium, rim = face.rim, light = face.light)
            .amoledOutline(MaterialTheme.shapes.medium),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(modifier = Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                icon()
            }
            Text(
                text = stringResource(labelRes),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun CardGroupScope.profileGlyphEntry(
    glyph: Glyph,
    @StringRes labelRes: Int,
    onClick: () -> Unit,
) = item(
    onClick = onClick,
    leadingContent = {
        Box(modifier = Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            GlyphIcon(glyph, size = 21.dp)
        }
    },
    headlineContent = { Text(stringResource(labelRes)) },
)
