package me.rerere.rikkihub.di

import me.rerere.rikkihub.data.repository.CharacterRepository
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.ui.pages.memory.GlobalMemoryVM
import me.rerere.rikkihub.ui.pages.memory.MemoryFileVM
import me.rerere.rikkihub.ui.pages.assistant.AssistantVM
import me.rerere.rikkihub.ui.pages.assistant.detail.AssistantDetailVM
import me.rerere.rikkihub.ui.pages.backup.BackupVM
import me.rerere.rikkihub.ui.pages.chat.ChatDraftStore
import me.rerere.rikkihub.ui.pages.chat.ChatDrawerVM
import me.rerere.rikkihub.ui.pages.character.CharacterVM
import me.rerere.rikkihub.ui.pages.chat.ChatVM
import me.rerere.rikkihub.ui.pages.debug.DebugVM
import me.rerere.rikkihub.ui.pages.distill.DistillFurnaceVM
import me.rerere.rikkihub.ui.pages.distill.DistillVM
import me.rerere.rikkihub.ui.pages.favorite.FavoriteVM
import me.rerere.rikkihub.ui.pages.search.SearchVM
import me.rerere.rikkihub.ui.pages.history.HistoryVM
import me.rerere.rikkihub.ui.pages.home.HomeVM
import me.rerere.rikkihub.ui.pages.home.ProfileVM
import me.rerere.rikkihub.ui.pages.stats.StatsVM
import me.rerere.rikkihub.ui.pages.imggen.ImgGenVM
import me.rerere.rikkihub.ui.pages.extensions.PromptVM
import me.rerere.rikkihub.ui.pages.extensions.QuickMessagesVM
import me.rerere.rikkihub.ui.pages.extensions.skills.SkillDetailVM
import me.rerere.rikkihub.ui.pages.extensions.skills.SkillsVM
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceDetailVM
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceVM
import me.rerere.rikkihub.ui.pages.setting.SettingVM
import me.rerere.rikkihub.ui.pages.setting.subagent.SubagentLibraryVM
import me.rerere.rikkihub.ui.pages.share.handler.ShareHandlerVM
import me.rerere.rikkihub.ui.pages.translator.TranslatorVM
import org.koin.core.module.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import me.rerere.rikkihub.ui.pages.files.FileManagerVM
import org.koin.dsl.module
import kotlin.uuid.Uuid
import me.rerere.rikkihub.ui.pages.mediacreation.MediaCreationVM
import me.rerere.rikkihub.ui.pages.mediacreation.MediaCreationSessionsVM

val viewModelModule = module {
    viewModelOf(::ChatDraftStore)
    viewModel<ChatVM> { params ->
        ChatVM(
            id = params.get(),
            characterId = params.values.getOrNull(1) as? Uuid,
            routeAssistantId = params.values.getOrNull(3) as? Uuid,
            drafts = params.get<ChatDraftStore>(),
            context = get(),
            settingsStore = get(),
            conversationRepo = get(),
            chatService = get(),
            analytics = get(),
            filesManager = get(),
            favoriteRepository = get(),
            promptPolishHandler = get(),
            characterRepository = get(),
        )
    }
    viewModelOf(::ChatDrawerVM)
    viewModelOf(::HomeVM)
    viewModelOf(::ProfileVM)
    viewModelOf(::CharacterVM)
    viewModelOf(::SettingVM)
    viewModelOf(::SubagentLibraryVM)
    viewModelOf(::DebugVM)
    viewModelOf(::FileManagerVM)
    viewModelOf(::HistoryVM)
    viewModelOf(::AssistantVM)
    viewModel<AssistantDetailVM> {
        AssistantDetailVM(
            id = it.get(),
            settingsStore = get(),
            memoryRepository = get(),
            memoryConsolidationScheduler = get(),
            filesManager = get(),
            skillManager = get(),
            workspaceRepository = get(),
            appScope = get(),
        )
    }
    viewModelOf(::GlobalMemoryVM)
    viewModel<MemoryFileVM> {
        MemoryFileVM(
            memoryId = it[0],
            path = it[1],
            memoryRepository = get(),
        )
    }
    viewModel {
        TranslatorVM(
            settingsStore = get(),
            translationRunner = get(),
            historyRepository = get(),
            draftStore = get(),
        )
    }
    viewModelOf(::MediaCreationSessionsVM)
    viewModel<MediaCreationVM> {
        MediaCreationVM(
            id = it.get(),
            context = get(),
            settingsStore = get(),
            repository = get(),
            service = get(),
            remoteFileStore = get(),
            appScope = get(),
        )
    }
    viewModel<ShareHandlerVM> {
        ShareHandlerVM(
            text = it.get(),
            settingsStore = get(),
        )
    }
    viewModelOf(::BackupVM)
    viewModelOf(::ImgGenVM)
    viewModelOf(::PromptVM)
    viewModelOf(::QuickMessagesVM)
    viewModelOf(::SkillsVM)
    // SkillDetailVM 的 io/result dispatcher 是带默认值的 CoroutineDispatcher 参数，
    // viewModelOf 会对全部参数做 DI 解析并直接炸 NoDefinitionFoundException —— 显式构造
    viewModel { SkillDetailVM(skillManager = get()) }
    viewModelOf(::WorkspaceVM)
    viewModel<WorkspaceDetailVM> {
        WorkspaceDetailVM(
            id = it.get(),
            repository = get(),
            subagentPresetRepository = get(),
            rootfsInstallService = get(),
            envSetupService = get(),
            context = get(),
            remoteService = get(),
            localConversion = get(),
            sandboxService = get(),
        )
    }
    viewModelOf(::FavoriteVM)
    viewModelOf(::SearchVM)
    viewModelOf(::StatsVM)
    viewModel {
        DistillVM(
            savedStateHandle = get(),
            context = get(),
            repository = get(),
            settingsStore = get(),
            templateLoader = get(),
            coverStore = get(),
            jobService = get(),
            materialService = get(),
            adjustmentService = get(),
            appScope = get(),
        )
    }
    viewModel {
        DistillFurnaceVM(
            savedStateHandle = get(),
            context = get(),
            furnaceService = get(),
            repository = get(),
            adjustmentService = get(),
            appScope = get(),
        )
    }
}
