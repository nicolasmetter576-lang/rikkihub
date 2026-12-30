package me.rerere.rikkihub.ui.pages.home

import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import me.rerere.rikkihub.data.datastore.DisplaySetting
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.Avatar
import me.rerere.rikkihub.data.update.AppUpdateChecker
import me.rerere.rikkihub.data.update.UpdateCheckStatus

class ProfileVM(
    private val settingsStore: SettingsStore,
    private val filesManager: FilesManager,
    updateChecker: AppUpdateChecker,
) : ViewModel() {
    val updateStatus: StateFlow<UpdateCheckStatus> = updateChecker.status

    fun updateDisplaySetting(transform: (DisplaySetting) -> DisplaySetting) {
        viewModelScope.launch {
            var oldAvatar: Avatar? = null
            var newAvatar: Avatar? = null
            val saved = settingsStore.tryUpdate { old ->
                old.copy(displaySetting = transform(old.displaySetting)).also { new ->
                    oldAvatar = old.displaySetting.userAvatar
                    newAvatar = new.displaySetting.userAvatar
                }
            }
            val previous = oldAvatar
            if (saved && previous is Avatar.Image && previous != newAvatar) {
                filesManager.deleteChatFiles(listOf(previous.url.toUri()))
            }
        }
    }
}
