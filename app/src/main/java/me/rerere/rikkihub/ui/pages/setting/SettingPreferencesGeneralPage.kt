package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.hooks.NEW_CHAT_ON_ASSISTANT_SWITCH
import android.os.Build
import me.rerere.rikkihub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkihub.ui.components.ui.permission.PermissionNotification
import me.rerere.rikkihub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.theme.AppSpacing
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Scaffold
import me.rerere.rikkihub.ui.components.ui.Slider
import me.rerere.rikkihub.ui.components.ui.Switch
import androidx.compose.material3.Text
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.ChatScrollMode
import me.rerere.rikkihub.data.datastore.DisplaySetting
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.hooks.rememberSharedPreferenceBoolean
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel
import kotlin.math.roundToInt

@Composable
fun SettingPreferencesGeneralPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    var displaySetting by remember(settings) { mutableStateOf(settings.displaySetting) }
    var ttsPlaybackSpeed by remember(settings.defaultTTSPlaybackSpeed) {
        mutableFloatStateOf(settings.defaultTTSPlaybackSpeed)
    }

    fun updateDisplaySetting(setting: DisplaySetting) {
        val previous = displaySetting
        displaySetting = setting
        // 只写改动的字段，在最新值上合并
        vm.updateDisplaySettings(previous, setting)
    }

    val permissionState = rememberPermissionState(
        permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setOf(
            PermissionNotification
        ) else emptySet(),
    )
    PermissionManager(permissionState = permissionState)

    Scaffold(
        topBar = {
            AppTopBar(
                title = {
                    Text(stringResource(R.string.setting_page_preferences_general))
                },
                navigationIcon = {
                    BackButton()
                },
            )
        },
        containerColor = LocalFinishes.current.linen
    ) { contentPadding ->
        LazyColumn(
            state = rememberSettingSearchListState(Screen.SettingPreferencesGeneral),
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                var createNewConversationOnStart by rememberSharedPreferenceBoolean(
                    "create_new_conversation_on_start",
                    true
                )
                var createNewConversationOnAssistantSwitch by rememberSharedPreferenceBoolean(
                    NEW_CHAT_ON_ASSISTANT_SWITCH,
                    true
                )
                val navController = LocalNavController.current
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                ) {
                    switchItem(
                        headlineContent = { Text(stringResource(R.string.setting_page_im_mode)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_im_mode_desc)) },
                        checked = navController.isImMode,
                        onCheckedChange = { navController.setImMode(it) },
                        searchKey = R.string.setting_page_im_mode,
                    )
                    switchItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_create_new_conversation_on_start_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_create_new_conversation_on_start_desc)) },
                        checked = createNewConversationOnStart,
                        onCheckedChange = { createNewConversationOnStart = it },
                        searchKey = R.string.setting_display_page_create_new_conversation_on_start_title,
                    )
                    switchItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_create_new_conversation_on_assistant_switch_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_create_new_conversation_on_assistant_switch_desc)) },
                        checked = createNewConversationOnAssistantSwitch,
                        onCheckedChange = { createNewConversationOnAssistantSwitch = it },
                        searchKey = R.string.setting_display_page_create_new_conversation_on_assistant_switch_title,
                    )
                    switchItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_send_on_enter_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_send_on_enter_desc)) },
                        checked = displaySetting.sendOnEnter,
                        onCheckedChange = {
                            updateDisplaySetting(displaySetting.copy(sendOnEnter = it))
                        },
                        searchKey = R.string.setting_display_page_send_on_enter_title,
                    )
                    switchItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_show_message_jumper_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_message_jumper_desc)) },
                        checked = displaySetting.showMessageJumper,
                        onCheckedChange = {
                            updateDisplaySetting(displaySetting.copy(showMessageJumper = it))
                        },
                        searchKey = R.string.setting_display_page_show_message_jumper_title,
                    )
                    if (displaySetting.showMessageJumper) {
                        switchItem(
                            headlineContent = { Text(stringResource(R.string.setting_display_page_message_jumper_position_title)) },
                            supportingContent = { Text(stringResource(R.string.setting_display_page_message_jumper_position_desc)) },
                            checked = displaySetting.messageJumperOnLeft,
                            onCheckedChange = {
                                updateDisplaySetting(displaySetting.copy(messageJumperOnLeft = it))
                            },
                            searchKey = R.string.setting_display_page_message_jumper_position_title,
                        )
                    }
                    formItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_chat_scroll_mode_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_chat_scroll_mode_desc)) },
                        searchKey = R.string.setting_display_page_chat_scroll_mode_title,
                    ) {
                        val scrollModes = ChatScrollMode.entries
                        val selectedScrollMode = displaySetting.resolvedChatScrollMode()
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            scrollModes.forEachIndexed { index, mode ->
                                SegmentedButton(
                                    shape = segmentShape(index = index, count = scrollModes.size),
                                    selected = selectedScrollMode == mode,
                                    onClick = {
                                        updateDisplaySetting(displaySetting.withChatScrollMode(mode))
                                    },
                                ) {
                                    Text(
                                        text = when (mode) {
                                            ChatScrollMode.FOLLOW_REPLY -> stringResource(
                                                R.string.setting_display_page_chat_scroll_mode_follow
                                            )
                                            ChatScrollMode.PIN_MESSAGE -> stringResource(
                                                R.string.setting_display_page_chat_scroll_mode_pin
                                            )
                                            ChatScrollMode.MANUAL -> stringResource(
                                                R.string.setting_display_page_chat_scroll_mode_manual
                                            )
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    switchItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_use_app_icon_style_loading_indicator_title)) },
                        supportingContent = {
                            Text(stringResource(R.string.setting_display_page_use_app_icon_style_loading_indicator_desc))
                        },
                        checked = displaySetting.useAppIconStyleLoadingIndicator,
                        onCheckedChange = {
                            updateDisplaySetting(displaySetting.copy(useAppIconStyleLoadingIndicator = it))
                        },
                        searchKey = R.string.setting_display_page_use_app_icon_style_loading_indicator_title,
                    )
                    switchItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_enable_blur_effect_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_enable_blur_effect_desc)) },
                        checked = displaySetting.enableBlurEffect,
                        onCheckedChange = {
                            updateDisplaySetting(displaySetting.copy(enableBlurEffect = it))
                        },
                        searchKey = R.string.setting_display_page_enable_blur_effect_title,
                    )
                    switchItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_enable_message_generation_haptic_effect_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_enable_message_generation_haptic_effect_desc)) },
                        checked = displaySetting.enableMessageGenerationHapticEffect,
                        onCheckedChange = {
                            updateDisplaySetting(displaySetting.copy(enableMessageGenerationHapticEffect = it))
                        },
                        searchKey = R.string.setting_display_page_enable_message_generation_haptic_effect_title,
                    )
                    switchItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_skip_crop_image_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_skip_crop_image_desc)) },
                        checked = displaySetting.skipCropImage,
                        onCheckedChange = {
                            updateDisplaySetting(displaySetting.copy(skipCropImage = it))
                        },
                        searchKey = R.string.setting_display_page_skip_crop_image_title,
                    )
                    switchItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_paste_long_text_as_file_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_paste_long_text_as_file_desc)) },
                        checked = displaySetting.pasteLongTextAsFile,
                        onCheckedChange = {
                            updateDisplaySetting(displaySetting.copy(pasteLongTextAsFile = it))
                        },
                        searchKey = R.string.setting_display_page_paste_long_text_as_file_title,
                    )
                    if (displaySetting.pasteLongTextAsFile) {
                        item(
                            headlineContent = { Text(stringResource(R.string.setting_display_page_paste_long_text_threshold_title)) },
                            supportingContent = {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Slider(
                                        value = displaySetting.pasteLongTextThreshold.toFloat(),
                                        onValueChange = {
                                            updateDisplaySetting(displaySetting.copy(pasteLongTextThreshold = it.toInt()))
                                        },
                                        valueRange = 100f..10000f,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(text = "${displaySetting.pasteLongTextThreshold}")
                                }
                            },
                            searchKey = R.string.setting_display_page_paste_long_text_threshold_title,
                        )
                    }
                    switchItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_volume_key_scroll_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_volume_key_scroll_desc)) },
                        checked = displaySetting.enableVolumeKeyScroll,
                        onCheckedChange = {
                            updateDisplaySetting(displaySetting.copy(enableVolumeKeyScroll = it))
                        },
                        searchKey = R.string.setting_display_page_volume_key_scroll_title,
                    )
                    if (displaySetting.enableVolumeKeyScroll) {
                        item(
                            headlineContent = { Text(stringResource(R.string.setting_display_page_volume_key_scroll_ratio)) },
                            supportingContent = {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Slider(
                                        value = displaySetting.volumeKeyScrollRatio,
                                        onValueChange = {
                                            updateDisplaySetting(displaySetting.copy(volumeKeyScrollRatio = it))
                                        },
                                        valueRange = 0.25f..1.0f,
                                        steps = 2,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(text = "${(displaySetting.volumeKeyScrollRatio * 100).toInt()}%")
                                }
                            },
                            searchKey = R.string.setting_display_page_volume_key_scroll_ratio,
                        )
                    }
                }
            }

            item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.setting_page_preferences_notification)) },
                ) {
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_notification_message_generated)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_notification_message_generated_desc)) },
                        trailingContent = {
                            Switch(
                                contentDescription = stringResource(R.string.setting_display_page_notification_message_generated),
                                checked = displaySetting.enableNotificationOnMessageGeneration,
                                onCheckedChange = {
                                    if (it && !permissionState.allPermissionsGranted) {
                                        permissionState.requestPermissions()
                                    }
                                    updateDisplaySetting(displaySetting.copy(enableNotificationOnMessageGeneration = it))
                                }
                            )
                        },
                        searchKey = R.string.setting_display_page_notification_message_generated,
                    )
                    if (displaySetting.enableNotificationOnMessageGeneration) {
                        switchItem(
                            headlineContent = { Text(stringResource(R.string.setting_display_page_live_update_notification)) },
                            supportingContent = { Text(stringResource(R.string.setting_display_page_live_update_notification_desc)) },
                            checked = displaySetting.enableLiveUpdateNotification,
                            onCheckedChange = {
                                updateDisplaySetting(displaySetting.copy(enableLiveUpdateNotification = it))
                            },
                            searchKey = R.string.setting_display_page_live_update_notification,
                        )
                    }
                }
            }

            item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.setting_page_tts_settings)) },
                ) {
                    item(
                        headlineContent = {
                            Text(stringResource(R.string.setting_tts_page_default_playback_speed))
                        },
                        supportingContent = {
                            Column {
                                Text(stringResource(R.string.setting_tts_page_default_playback_speed_description))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Slider(
                                        value = ttsPlaybackSpeed,
                                        onValueChange = {
                                            ttsPlaybackSpeed = (it * 10).roundToInt() / 10f
                                        },
                                        onValueChangeFinished = {
                                            vm.updateSettings { latest -> latest.copy(defaultTTSPlaybackSpeed = ttsPlaybackSpeed) }
                                        },
                                        valueRange = 0.5f..2.0f,
                                        steps = 14,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(text = "x${"%.1f".format(ttsPlaybackSpeed)}")
                                }
                            }
                        },
                        searchKey = R.string.setting_tts_page_default_playback_speed,
                    )
                    switchItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_tts_only_read_quoted_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_tts_only_read_quoted_desc)) },
                        checked = displaySetting.ttsOnlyReadQuoted,
                        onCheckedChange = {
                            updateDisplaySetting(displaySetting.copy(ttsOnlyReadQuoted = it))
                        },
                        searchKey = R.string.setting_display_page_tts_only_read_quoted_title,
                    )
                    switchItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_tts_read_outside_brackets_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_tts_read_outside_brackets_desc)) },
                        checked = displaySetting.ttsOnlyReadOutsideBrackets,
                        onCheckedChange = {
                            updateDisplaySetting(displaySetting.copy(ttsOnlyReadOutsideBrackets = it))
                        },
                        searchKey = R.string.setting_display_page_tts_read_outside_brackets_title,
                    )
                    switchItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_auto_play_tts_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_auto_play_tts_desc)) },
                        checked = displaySetting.autoPlayTTSAfterGeneration,
                        onCheckedChange = {
                            updateDisplaySetting(displaySetting.copy(autoPlayTTSAfterGeneration = it))
                        },
                        searchKey = R.string.setting_display_page_auto_play_tts_title,
                    )
                    switchItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_voice_listen_while_replying_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_voice_listen_while_replying_desc)) },
                        checked = displaySetting.voiceModeListenWhileReplying,
                        onCheckedChange = {
                            updateDisplaySetting(displaySetting.copy(voiceModeListenWhileReplying = it))
                        },
                        searchKey = R.string.setting_display_page_voice_listen_while_replying_title,
                    )
                }
            }
        }
    }
}
