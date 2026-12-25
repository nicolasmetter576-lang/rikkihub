package me.rerere.rikkihub.ui.pages.share.handler

import android.util.Log
import androidx.lifecycle.ViewModel
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.mutation.MutationFencedException
import kotlin.uuid.Uuid

private const val TAG = "ShareHandlerVM"

internal enum class ShareSwitchErrorKind(val retryable: Boolean) {
    STORAGE(retryable = true),
    ASSISTANT_DELETED(retryable = false),
    BUSY(retryable = true),
    CONFLICT(retryable = true),
    REJECTED(retryable = false),
    UNAVAILABLE(retryable = true),
}

internal data class ShareSwitchFailure(
    val assistantId: Uuid,
    val assistantName: String,
    val kind: ShareSwitchErrorKind,
)

internal data class ShareHandlerUiState(
    val switchingAssistantId: Uuid? = null,
    val switched: Boolean = false,
    val failure: ShareSwitchFailure? = null,
) {
    val busy: Boolean get() = switchingAssistantId != null || switched
}

internal fun visibleShareAssistants(settings: Settings): List<Assistant> =
    if (settings.init) emptyList()
    else settings.assistants.filter { it.enabled || it.id == settings.assistantId }

class ShareHandlerVM(
    text: String,
    private val settingsStore: SettingsStore,
) : ViewModel() {
    val shareText = checkNotNull(text)
    val settings: StateFlow<Settings> = settingsStore.settingsFlow

    private val _uiState = MutableStateFlow(ShareHandlerUiState())
    internal val uiState: StateFlow<ShareHandlerUiState> = _uiState.asStateFlow()

    private fun tryClaimSwitch(assistantId: Uuid): Boolean {
        while (true) {
            val current = _uiState.value
            if (current.busy) return false
            val next = ShareHandlerUiState(
                switchingAssistantId = assistantId,
                switched = false,
                failure = null,
            )
            if (_uiState.compareAndSet(current, next)) return true
        }
    }

    private fun recordFailure(
        assistantId: Uuid,
        assistantName: String,
        kind: ShareSwitchErrorKind,
    ) {
        _uiState.value = ShareHandlerUiState(
            switchingAssistantId = null,
            switched = false,
            failure = ShareSwitchFailure(
                assistantId = assistantId,
                assistantName = assistantName,
                kind = kind,
            ),
        )
    }

    fun clearFailure() {
        _uiState.update { state ->
            if (state.failure == null) state else state.copy(failure = null)
        }
    }

    suspend fun selectAssistant(assistantId: Uuid, assistantName: String): Boolean {
        if (!tryClaimSwitch(assistantId)) return false
        var succeeded = false
        return try {
            settingsStore.updateAssistant(assistantId)
            succeeded = true
            _uiState.value = ShareHandlerUiState(
                switchingAssistantId = null,
                switched = true,
                failure = null,
            )
            true
        } catch (e: CancellationException) {
            _uiState.update { state ->
                if (state.switchingAssistantId == null) state else state.copy(switchingAssistantId = null)
            }
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "Failed to persist assistant switch due to storage error", e)
            recordFailure(assistantId, assistantName, ShareSwitchErrorKind.STORAGE)
            false
        } catch (e: MutationFencedException) {
            Log.w(TAG, "Assistant switch fenced", e)
            recordFailure(assistantId, assistantName, ShareSwitchErrorKind.BUSY)
            false
        } catch (e: MutationConflictException) {
            Log.w(TAG, "Assistant switch conflict", e)
            recordFailure(assistantId, assistantName, ShareSwitchErrorKind.CONFLICT)
            false
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Assistant switch rejected", e)
            val deleted = e.message == "Unknown assistant" ||
                settingsStore.settingsFlow.value.getAssistantById(assistantId) == null
            recordFailure(
                assistantId,
                assistantName,
                if (deleted) ShareSwitchErrorKind.ASSISTANT_DELETED else ShareSwitchErrorKind.REJECTED,
            )
            false
        } catch (e: Exception) {
            Log.w(TAG, "Failed to switch assistant", e)
            recordFailure(assistantId, assistantName, ShareSwitchErrorKind.UNAVAILABLE)
            false
        } finally {
            if (!succeeded) {
                _uiState.update { state ->
                    if (state.switchingAssistantId == null) state else state.copy(switchingAssistantId = null)
                }
            }
        }
    }
}
