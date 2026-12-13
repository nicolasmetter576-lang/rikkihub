package me.rerere.rikkihub.ui.hooks

import kotlin.uuid.Uuid
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.model.Assistant

@Composable
fun rememberAssistantState(
    settings: Settings,
    onSelectAssistant: (Assistant) -> Unit
): AssistantState {
    return remember(settings, onSelectAssistant) {
        AssistantState(settings, onSelectAssistant)
    }
}

class AssistantState(
    settings: Settings,
    private val onSelectAssistant: (Assistant) -> Unit
) {
    private var _currentAssistant by mutableStateOf(
        settings.getCurrentAssistant()
    )
    val currentAssistant get() = _currentAssistant

    fun setSelectAssistant(assistant: Assistant) {
        onSelectAssistant(assistant)
    }
}

internal const val NEW_CHAT_ON_ASSISTANT_SWITCH = "create_new_conversation_on_assistant_switch"

internal suspend fun assistantSwitchTarget(
    preference: (String, Boolean) -> Boolean,
    recent: suspend () -> Uuid?,
): Uuid = if (preference(NEW_CHAT_ON_ASSISTANT_SWITCH, true)) Uuid.random() else recent() ?: Uuid.random()
