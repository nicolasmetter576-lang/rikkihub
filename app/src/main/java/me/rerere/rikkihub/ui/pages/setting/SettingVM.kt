package me.rerere.rikkihub.ui.pages.setting

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import me.rerere.ai.provider.ProviderSetting
import java.io.IOException
import kotlin.uuid.Uuid
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.CompressionConfig
import me.rerere.rikkihub.data.ai.MemoryDreamConfig
import me.rerere.rikkihub.data.ai.mcp.McpManager
import me.rerere.rikkihub.data.ai.polish.PromptPolishConfig
import me.rerere.rikkihub.data.ai.qubagu.QubaguConfig
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoConfig
import me.rerere.rikkihub.data.ai.zaizao.ZaizaoConfig
import me.rerere.rikkihub.data.assistive.AssistiveBallConfig
import me.rerere.rikkihub.data.datastore.DisplaySetting
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.applyDisplaySettingsPatch
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.mutation.MutationFencedException

internal data class ProviderDraft<T>(val base: T, val edited: T)

internal class SettingItemEdit<T>(val item: T, val isNew: Boolean, val epoch: Long) {
    var saving by mutableStateOf(false)
    var saveCopy by mutableStateOf(false)
    var error by mutableStateOf<Int?>(null)

    class Changed : Exception()
    class Full : Exception()
}

internal fun <T> mergeSettingField(base: T, edited: T, latest: T): T = when {
    edited == base -> latest
    latest == base || latest == edited -> edited
    else -> throw SettingItemEdit.Changed()
}

class SettingVM(
    private val settingsStore: SettingsStore,
    private val mcpManager: McpManager,
    private val appScope: AppScope,
) :
    ViewModel() {
    val settings: StateFlow<Settings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Lazily, Settings(init = true, providers = emptyList()))

    // These drafts can contain credentials. Keep them on their navigation entry, out of saved state.
    internal var providerDraft by mutableStateOf<ProviderDraft<ProviderSetting>?>(null)
    internal var mediaDraft by mutableStateOf<ProviderDraft<MediaGenerationProviderSetting>?>(null)

    internal class ProviderLogin {
        var version by mutableStateOf<String?>(null)
        var manualInput by mutableStateOf("")
    }
    private val logins = mutableMapOf<Uuid, ProviderLogin>()
    internal fun loginDraft(id: Uuid) = logins.getOrPut(id) { ProviderLogin() }

    internal fun saveProvider(transform: (Settings) -> Settings) = appScope.async {
        settingsStore.tryUpdate(transform)
    }

    internal fun commitItem(
        edit: SettingItemEdit<*>,
        onSaved: () -> Unit,
        onError: (Int) -> Unit = {},
        change: (Settings) -> Settings,
    ) {
        if (edit.saving) return
        edit.saving = true
        appScope.launch {
            edit.error = try {
                settingsStore.update { current ->
                    if (current.readEpoch != edit.epoch) throw MutationConflictException("Settings restored")
                    change(current)
                }
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SettingItemEdit.Changed) {
                edit.saveCopy = true
                R.string.settings_item_changed
            } catch (_: SettingItemEdit.Full) {
                R.string.settings_items_full
            } catch (_: MutationConflictException) {
                R.string.settings_write_conflict
            } catch (_: MutationFencedException) {
                R.string.settings_write_busy
            } catch (_: IllegalArgumentException) {
                R.string.settings_write_rejected
            } catch (_: IOException) {
                R.string.settings_write_storage_failed
            } catch (_: Exception) {
                R.string.settings_write_unavailable
            } finally {
                edit.saving = false
            }
            edit.error?.let(onError) ?: onSaved()
        }
    }

    internal fun updateIcon(id: String, encoded: String?): Deferred<Boolean> = appScope.async {
        settingsStore.tryUpdate { latest ->
            val current = latest.appearance.replacements
            val next = if (encoded == null) current - id else current + (id to encoded)
            latest.copy(appearance = latest.appearance.copy(replacements = next))
        }
    }

    fun updateAssistiveBall(transform: (AssistiveBallConfig) -> AssistiveBallConfig) {
        appScope.launch {
            settingsStore.tryUpdate { latest -> latest.copy(assistiveBall = transform(latest.assistiveBall)) }
        }
    }

    internal suspend fun deleteSpeechProvider(target: SpeechDeletionTarget) {
        settingsStore.update { current -> deleteSpeechProvider(current, target) }
    }

    /** Display UI submits only changed fields, never an old whole Settings snapshot. */
    fun updateDisplaySettings(previous: DisplaySetting, next: DisplaySetting) {
        appScope.launch {
            settingsStore.tryUpdate { latest ->
                latest.copy(displaySetting = applyDisplaySettingsPatch(latest.displaySetting, previous, next))
            }
        }
    }

    /** 推敲 settings change from the latest stored value, never an old whole-Settings snapshot. */
    fun updateTuiqiao(transform: (TuiqiaoConfig) -> TuiqiaoConfig) {
        appScope.launch {
            settingsStore.update { latest -> latest.copy(tuiqiao = transform(latest.tuiqiao)) }
        }
    }

    /** 再造 settings change from the latest stored value. */
    fun updateZaizao(transform: (ZaizaoConfig) -> ZaizaoConfig) {
        appScope.launch {
            settingsStore.update { latest -> latest.copy(zaizao = transform(latest.zaizao)) }
        }
    }


    fun updateQubagu(transform: (QubaguConfig) -> QubaguConfig) {
        appScope.launch {
            settingsStore.update { latest -> latest.copy(qubagu = transform(latest.qubagu)) }
        }
    }

    fun updatePromptPolish(transform: (PromptPolishConfig) -> PromptPolishConfig) {
        appScope.launch {
            settingsStore.update { latest -> latest.copy(promptPolish = transform(latest.promptPolish)) }
        }
    }

    /** 做梦设置同样在最新值上改 */
    fun updateCompression(transform: (CompressionConfig) -> CompressionConfig) {
        appScope.launch {
            settingsStore.update { latest -> latest.copy(compression = transform(latest.compression)) }
        }
    }

    fun updateMemoryDream(transform: (MemoryDreamConfig) -> MemoryDreamConfig) {
        appScope.launch {
            settingsStore.update { latest -> latest.copy(memoryDream = transform(latest.memoryDream)) }
        }
    }

    /**
     * Functional edit against the latest stored settings, never an old whole-Settings snapshot.
     * 写入必须活到 VM 销毁之后（CommitOnDoneTextField 在 onDispose 提交）
     */
    fun updateSettings(transform: (Settings) -> Settings) {
        appScope.launch {
            settingsStore.tryUpdate(transform)
        }
    }

}
