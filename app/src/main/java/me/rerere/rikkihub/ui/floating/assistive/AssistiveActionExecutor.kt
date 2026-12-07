package me.rerere.rikkihub.ui.floating.assistive

import android.app.KeyguardManager
import android.app.Application
import android.content.res.Configuration
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.assistive.AssistiveActionRef
import me.rerere.rikkihub.data.assistive.AssistivePlaceholder
import me.rerere.rikkihub.data.assistive.expandAssistiveTemplate
import me.rerere.rikkihub.data.assistive.AssistiveBuiltInAction.*
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.ConversationDAO
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.service.AssistiveBindingException
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.WebServerController
import me.rerere.rikkihub.ui.floating.TranslateOrigin
import me.rerere.rikkihub.ui.hooks.readBooleanPreference
import me.rerere.rikkihub.ui.hooks.readStringPreference
import me.rerere.rikkihub.ui.hooks.writeStringPreference
import me.rerere.rikkihub.ui.theme.ColorMode
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.uuid.Uuid

internal class AssistiveActionExecutor(
    private val app: Application,
    private val scope: AppScope,
    private val bridge: AssistiveActivityBridge,
    private val settingsStore: SettingsStore,
    private val service: Lazy<ChatService>,
    private val conversations: Lazy<ConversationDAO>,
    private val repository: Lazy<ConversationRepository>,
    private val web: Lazy<WebServerController>,
) {
    private val dateTimeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
    private var instructionJob: Job? = null

    data class DoubleTap(val menu: Any, val frozenSelectionToken: Long?)

    fun execute(
        ref: AssistiveActionRef,
        windows: AssistiveBallWindowController,
        inAppProfile: Boolean,
        doubleTap: DoubleTap? = null,
    ) {
        val action = when (ref) {
            is AssistiveActionRef.Instruction -> {
                executeInstruction(ref.id, windows, doubleTap)
                return
            }
            is AssistiveActionRef.BuiltIn -> if (ref.action == NOTE_NEW) NOTE_LIST else ref.action
        }
        val activity = windows.resumedActivity
        if (!action.available || action.inAppOnly && (!inAppProfile || activity == null)) return
        if (action == TRANSLATOR) {
            if (doubleTap != null && !windows.isOverlayCurrent(doubleTap.menu)) return
            val selections = AssistiveSelectionStore.shared
            if (app.getSystemService(KeyguardManager::class.java).isKeyguardLocked) selections.clear()
            val selected = if (doubleTap == null) selections.consumeForGesture()?.text
            else selections.consumeFrozenForGesture(doubleTap.frozenSelectionToken)?.text
            val source = selected.orEmpty()
            val origin = if (source.isNotBlank()) TranslateOrigin.SELECTION else TranslateOrigin.MANUAL
            windows.openTranslatePanel(source = source, origin = origin)
            return
        }
        if (action == SCREENSHOT_TRANSLATE) {
            if (doubleTap != null && !windows.isOverlayCurrent(doubleTap.menu)) return
            windows.startScreenshotTranslate()
            return
        }
        if (action == AUTO_SCREEN_TRANSLATE) {
            if (doubleTap != null && !windows.isOverlayCurrent(doubleTap.menu)) return
            windows.triggerAutoScreenTranslate()
            return
        }
        val chat = windows.targetChat ?: windows.tracker.currentVisit()
        val currentChat = (activity?.assistiveScreen as? Screen.Chat)?.id?.let(Uuid::parse)
        val panelWasOpen = windows.isChatPanelOpen
        if (action != SCROLL_TO_BOTTOM || !panelWasOpen) windows.closeOverlay()

        scope.launch {
            try {
                when (action) {
                    CHAT_PANEL -> {
                        val id = chat ?: recentConversation(null) ?: Uuid.random()
                        service.value.prepareAssistivePanelConversation(id)
                        windows.openChatPanel(id)
                    }
                    NEW_CHAT -> open(AssistiveRouteRequest.Chat(Uuid.random()), windows)
                    PREVIOUS_CHAT -> {
                        val excluded = currentChat ?: chat
                        val id = windows.tracker.recentVisits().firstOrNull {
                            it != excluded && conversations.value.existsById(it.toString())
                        } ?: recentConversation(excluded)
                        if (id == null) message(R.string.assistive_action_unavailable)
                        else open(AssistiveRouteRequest.Chat(id), windows)
                    }
                    HISTORY -> open(AssistiveRouteRequest.Open(Screen.History), windows)
                    SWITCH_ASSISTANT -> windows.openAssistantPicker()
                    NAV_BACK -> activity?.takeIf { it == windows.resumedActivity }
                        ?.onBackPressedDispatcher?.onBackPressed()
                    SCROLL_TO_BOTTOM -> {
                        if (panelWasOpen) windows.scrollPanelToBottom()
                        else if (currentChat != null && activity != null && activity == windows.resumedActivity) {
                            activity.acceptAssistiveRequest(AssistiveRouteRequest.Chat(currentChat, AssistiveChatCommand.SCROLL_BOTTOM))
                        } else message(R.string.assistive_action_unavailable)
                    }
                    STOP_GENERATION -> {
                        val id = chat?.takeIf { it in windows.chatActivity.generating }
                            ?: windows.chatActivity.generating.lastOrNull()
                        if (id != null) service.value.stopGeneration(id)
                        else message(R.string.assistive_action_unavailable)
                    }
                    REGENERATE -> {
                        val id = chat ?: recentConversation(null)
                        if (id == null || !service.value.regenerateLastForAssistiveBall(id)) {
                            message(R.string.assistive_regenerate_unavailable)
                        }
                    }
                    VOICE_INPUT, CAMERA_SEND -> {
                        val command = if (action == VOICE_INPUT) AssistiveChatCommand.DICTATE else AssistiveChatCommand.CAMERA
                        open(AssistiveRouteRequest.Chat(currentChat ?: chat ?: recentConversation(null) ?: Uuid.random(), command), windows)
                    }
                    TRANSLATOR, SCREENSHOT_TRANSLATE, AUTO_SCREEN_TRANSLATE -> Unit
                    MEDIA_CREATION -> open(AssistiveRouteRequest.NewMedia, windows)
                    CAPTURE_APP_SCREEN -> if (activity != null) windows.capture(activity, currentChat ?: chat)
                    TOGGLE_THEME -> toggleTheme()
                    TOGGLE_WEB_SERVER -> when (val result = web.value.toggle()) {
                        is WebServerController.Result.Running ->
                            toast(app.getString(R.string.assistive_web_running, result.url))
                        WebServerController.Result.MissingPermission -> open(AssistiveRouteRequest.Open(Screen.SettingWeb), windows)
                        WebServerController.Result.Stopped -> message(R.string.assistive_web_stopped)
                        is WebServerController.Result.Failed -> toast(result.reason ?: app.getString(R.string.assistive_web_failed))
                        WebServerController.Result.Busy -> message(R.string.assistive_web_busy)
                        WebServerController.Result.Disabled -> Unit
                    }
                    OPEN_SETTINGS -> open(AssistiveRouteRequest.Open(Screen.Setting), windows)
                    NOTE_NEW, NOTE_LIST -> windows.openNotes()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message(R.string.assistive_action_unavailable)
            }
        }
    }

    private fun executeInstruction(id: String, windows: AssistiveBallWindowController, doubleTap: DoubleTap?) {
        if (instructionJob?.isActive == true) return
        instructionJob = scope.launch {
            try {
                val settings = settingsStore.settingsFlow.first { !it.init }
                if (doubleTap != null && !windows.isOverlayCurrent(doubleTap.menu)) return@launch
                val instruction = settings.assistiveBall.quickInstructions.firstOrNull { it.id == id }
                if (instruction == null) {
                    message(R.string.assistive_action_unavailable)
                    return@launch
                }

                service.value.validateAssistiveInstruction(instruction, settings)
                val selection = if (AssistivePlaceholder.SELECTION.token in instruction.template) {
                    val selections = AssistiveSelectionStore.shared
                    if (app.getSystemService(KeyguardManager::class.java).isKeyguardLocked) selections.clear()
                    if (doubleTap == null) selections.consumeForGesture()
                    else selections.consumeFrozenForGesture(doubleTap.frozenSelectionToken)
                } else null
                val openNoteId = windows.currentNoteId()
                windows.closeOverlay()
                val expanded = expandAssistiveTemplate(instruction.template) { placeholder ->
                    when (placeholder) {
                        AssistivePlaceholder.INPUT -> windows.requestInstructionValue(input = true)
                        AssistivePlaceholder.CLIPBOARD -> windows.readInstructionClipboard()
                        AssistivePlaceholder.SELECTION -> selection?.text.also {
                            if (it == null) message(R.string.assistive_instruction_selection_missing)
                        }
                        AssistivePlaceholder.NOTE -> windows.readInstructionNote(openNoteId)
                        AssistivePlaceholder.DATE_TIME -> LocalDateTime.now().format(dateTimeFormat)
                    }
                } ?: return@launch
                if (expanded.isBlank()) {
                    message(R.string.assistive_instruction_empty)
                    return@launch
                }
                val conversationId = service.value.startAssistiveInstruction(instruction, expanded)
                windows.openChatPanel(conversationId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: AssistiveBindingException) {
                toast(e.message)
            } catch (_: Exception) {
                message(R.string.assistive_action_unavailable)
            }
        }
    }

    private suspend fun selectAssistant(assistant: Assistant): Boolean {
        val result = settingsStore.tryUpdate { current ->
            if (current.assistants.any { it.id == assistant.id && it.enabled }) current.copy(assistantId = assistant.id)
            else current
        }
        return result && settingsStore.settingsFlow.first { !it.init }.assistantId == assistant.id
    }

    /** 面板上切助手：设置写好后返回面板要显示的会话（该助手最近会话或新会话），写入失败返回 null。 */
    suspend fun switchAssistantForPanel(assistant: Assistant): Uuid? =
        if (selectAssistant(assistant)) recentConversationForAssistant(assistant.id) ?: Uuid.random() else null

    fun switchAssistant(assistant: Assistant, windows: AssistiveBallWindowController) {
        scope.launch {
            if (!selectAssistant(assistant)) return@launch
            val activity = windows.resumedActivity
            if (activity?.assistiveScreen is Screen.Chat) {
                val id = if (app.readBooleanPreference("create_new_conversation_on_start", true)) Uuid.random()
                else recentConversationForAssistant(assistant.id) ?: Uuid.random()
                activity.acceptAssistiveRequest(AssistiveRouteRequest.Chat(id))
            } else {
                windows.tracker.select(recentConversationForAssistant(assistant.id) ?: Uuid.random())
            }
        }
    }

    fun open(route: AssistiveRouteRequest, windows: AssistiveBallWindowController) =
        bridge.open(route, windows.resumedActivity)

    private suspend fun recentConversation(excluded: Uuid?): Uuid? =
        conversations.value.latestNonEmptyConversationId(excluded?.toString())?.let(Uuid::parse)

    private suspend fun recentConversationForAssistant(assistantId: Uuid): Uuid? =
        repository.value.getFirstConversationIdOfAssistant(assistantId)

    private fun toggleTheme() {
        val dark = when (app.readStringPreference("colorMode", ColorMode.SYSTEM.name)) {
            ColorMode.DARK.name -> true
            ColorMode.LIGHT.name -> false
            else -> app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        }
        app.writeStringPreference("colorMode", if (dark) ColorMode.LIGHT.name else ColorMode.DARK.name)
    }

    private fun message(id: Int) = toast(app.getString(id))
    private fun toast(message: String) = Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
}
