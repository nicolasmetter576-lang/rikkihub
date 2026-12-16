package me.rerere.rikkihub.ui.pages.extensions

import androidx.lifecycle.ViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.datastore.replaceQuickMessage
import me.rerere.rikkihub.data.datastore.withQuickMessageEnabled
import me.rerere.rikkihub.data.model.QuickMessage
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.mutation.MutationFencedException
import kotlin.uuid.Uuid

class QuickMessagesVM(private val store: SettingsStore) : ViewModel() {
    val settings = store.settingsFlow.asStateFlow()

    @Serializable
    internal data class Target(val original: QuickMessage?, val users: Set<Uuid>, val epoch: Long) {
        constructor(settings: Settings, message: QuickMessage? = null) : this(
            message,
            if (message == null) emptySet() else settings.assistants.filter { message.id in it.quickMessageIds }.mapTo(mutableSetOf()) { it.id },
            settings.readEpoch,
        )
    }

    internal suspend fun setEnabled(assistantId: Uuid, message: QuickMessage, enabled: Boolean, epoch: Long) =
        write(epoch) { latest ->
            if (latest.getAssistantById(assistantId) == null || message !in latest.quickMessages) {
                throw MutationConflictException("Quick message or assistant changed")
            }
            latest.withQuickMessageEnabled(assistantId, message.id, enabled)
        }

    internal suspend fun save(target: Target, title: String, content: String, assistantId: Uuid?) =
        write(target.epoch) { latest ->
            val original = target.original
            if (original == null) {
                val message = QuickMessage(title = title, content = content)
                val next = latest.copy(quickMessages = latest.quickMessages + message)
                if (assistantId == null) next else {
                    if (latest.getAssistantById(assistantId) == null) throw MutationConflictException("Assistant changed")
                    next.withQuickMessageEnabled(assistantId, message.id, true)
                }
            } else {
                latest.replace(target, original.copy(title = title, content = content))
            }
        }

    internal suspend fun delete(target: Target) = write(target.epoch) { it.replace(target, null) }

    private fun Settings.replace(target: Target, replacement: QuickMessage?): Settings =
        replaceQuickMessage(target.original!!, target.users, replacement)
            ?: throw MutationConflictException("Quick message or bindings changed")

    private suspend fun write(epoch: Long, change: (Settings) -> Settings): Int? = try {
        store.update { latest ->
            if (latest.readEpoch != epoch) throw MutationConflictException("Settings were restored")
            change(latest)
        }
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: MutationConflictException) {
        R.string.quick_conflict
    } catch (_: MutationFencedException) {
        R.string.settings_write_busy
    } catch (_: IllegalArgumentException) {
        R.string.settings_write_rejected
    } catch (_: Exception) {
        R.string.settings_write_unavailable
    }
}
