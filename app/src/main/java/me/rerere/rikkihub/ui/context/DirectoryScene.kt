package me.rerere.rikkihub.ui.context

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SceneStrategyScope
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.ui.pages.home.HomeDetailPlaceholder
import me.rerere.rikkihub.ui.theme.LocalFinishes

private const val DESTINATION = "rikkihub.screen"

internal fun ((NavKey) -> NavEntry<NavKey>).withDestinations(): (NavKey) -> NavEntry<NavKey> = { destination ->
    val entry = invoke(destination)
    NavEntry(destination, entry.contentKey, entry.metadata + (DESTINATION to destination)) { entry.Content() }
}

internal val Screen.results get() = this == Screen.MessageSearch || this == Screen.History || this == Screen.Favorite

internal val Screen.directory: Screen?
    get() = when (this) {
        is Screen.AssistantDetail, is Screen.AssistantBasic, is Screen.AssistantPrompt, is Screen.AssistantMemory,
        is Screen.AssistantRequest, is Screen.AssistantMcp, is Screen.AssistantLocalTool,
        is Screen.AssistantGenericSubagent, is Screen.AssistantInjections -> Screen.Assistant
        is Screen.WorkspaceDetail -> Screen.Workspaces
        is Screen.CharacterDetail -> Screen.Characters
        is Screen.SkillDetail -> Screen.Skills
        is Screen.SettingToolDetail -> Screen.SettingTools
        is Screen.SettingPromptTemplateEdit -> Screen.SettingPromptTemplates
        is Screen.SettingProviderDetail -> Screen.SettingProvider
        is Screen.SettingSearchDetail -> Screen.SettingSearch
        is Screen.SettingMediaProviderDetail -> Screen.SettingMedia
        Screen.SettingTheme, Screen.SettingPreferencesTheme, Screen.SettingAssistiveBall, Screen.SettingRootPrivilege,
        Screen.SettingPreferencesNotification, Screen.SettingPreferencesGeneral, Screen.SettingPreferencesUI,
        Screen.SettingMessageDisplay, Screen.SettingPreferencesNetwork, Screen.SettingLanSync,
        Screen.SettingPreferencesWorkspace, Screen.SettingCCDisguise, Screen.SettingCacheKeepAlive, Screen.SettingTools,
        is Screen.SettingSubagentPresets, Screen.SettingProvider, Screen.SettingModels, Screen.SettingTranslate,
        Screen.SettingAbout, Screen.SettingTuiqiao, Screen.SettingZaizao, Screen.SettingQubagu, Screen.SettingDistill,
        Screen.SettingPromptTemplates, Screen.SettingPromptPolish, Screen.SettingMemoryDream,
        Screen.SettingCompression, Screen.SettingImageSend, Screen.SettingSearch, Screen.SettingSpeech, Screen.SettingMedia, Screen.SettingMcp,
        Screen.SettingCli, Screen.SettingFiles, Screen.SettingWeb, Screen.SettingWorldInfo, Screen.SettingRegex, Screen.GlobalTavernScripts,
        Screen.GlobalMemory, Screen.Debug, Screen.QuickMessages -> Screen.Setting
        else -> null
    }

internal fun directoryIndex(stack: List<NavKey>, detail: Screen): Int {
    if (detail is Screen.Chat) return stack.lastIndex.takeIf { (stack.lastOrNull() as? Screen)?.results == true } ?: -1
    val last = stack.lastOrNull()
    if (last is Screen.Prompts && (detail is Screen.Lorebook || detail is Screen.Dice)) return stack.lastIndex
    if (detail is Screen.MemoryFile && (last == Screen.GlobalMemory || last is Screen.AssistantMemory)) return stack.lastIndex
    val parent = detail.directory ?: return -1
    if (parent == last) return stack.lastIndex
    if (parent == Screen.Assistant && last is Screen.AssistantDetail && detail !is Screen.AssistantDetail &&
        stack.getOrNull(stack.lastIndex - 1) == parent
    ) return stack.lastIndex - 1
    return -1
}

internal object DirectoryStrategy : SceneStrategy<NavKey> {
    override fun SceneStrategyScope<NavKey>.calculateScene(entries: List<NavEntry<NavKey>>): Scene<NavKey>? {
        val screens = entries.map { it.metadata[DESTINATION] as? Screen ?: return null }
        val top = screens.last()
        if (top == Screen.Home) {
            val home = entries.last()
            val prior = entries.dropLast(1)
            return object : Scene<NavKey> {
                override val key = home.contentKey
                override val previousEntries = prior
                override val entries = listOf(home)
                override val content: @Composable () -> Unit = {
                    Row(Modifier.fillMaxSize().background(LocalFinishes.current.paper)) {
                        CompositionLocalProvider(LocalDirectory provides true, LocalDetail provides null) {
                            Box(
                                Modifier.width(334.dp).fillMaxHeight().testTag("tablet_directory")
                            ) { home.Content() }
                        }
                        VerticalDivider()
                        Box(Modifier.weight(1f).fillMaxHeight().clipToBounds().testTag("tablet_detail")) {
                            HomeDetailPlaceholder()
                        }
                    }
                }
            }
        }
        val homePairedChat = top is Screen.Chat && screens.getOrNull(screens.lastIndex - 1) == Screen.Home
        val index = if (homePairedChat) screens.lastIndex - 1 else directoryIndex(screens.dropLast(1), top)
        if (index < 0 && top !is Screen.MemoryFile &&
            top !is Screen.BoardLibrary && top !is Screen.Dice && top !is Screen.Lorebook && top !is Screen.Prompts &&
            top !is Screen.WorkspaceDeviceDirectory && top !is Screen.WorkspaceLanSync && top.directory == null && top !in setOf(
                Screen.Setting, Screen.Assistant, Screen.Backup, Screen.Stats, Screen.Workspaces,
                Screen.Characters, Screen.Skills, Screen.Persona, Screen.Profile,
            ) && !top.results
        ) return null
        val list = entries.getOrNull(index)
        val detail = entries.last()
        val prior = entries.dropLast(1)
        val isForm = top.directory != null && top !is Screen.WorkspaceDetail &&
            top !is Screen.SettingPromptTemplateEdit && top !is Screen.SettingDistill
        return object : Scene<NavKey> {
            override val key = list?.contentKey ?: detail.contentKey
            override val previousEntries = prior
            override val entries = listOfNotNull(list, detail)
            override val content: @Composable () -> Unit = {
                Row(Modifier.fillMaxSize().background(LocalFinishes.current.paper)) {
                    if (list != null) {
                        CompositionLocalProvider(LocalDirectory provides true, LocalDetail provides top) {
                            Box(Modifier.width(if (top is Screen.Chat) 334.dp else 302.dp)
                                .fillMaxHeight().testTag("tablet_directory")) { list.Content() }
                        }
                        VerticalDivider()
                    }
                    Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                        val maximum = when {
                            top is Screen.Chat || top is Screen.WorkspaceDetail ||
                                top is Screen.AssistantPrompt -> Modifier
                            top is Screen.MemoryFile || top == Screen.Profile -> Modifier.widthIn(max = 760.dp)
                            isForm || top.results -> Modifier.widthIn(max = 680.dp)
                            else -> Modifier.widthIn(max = 1000.dp)
                        }
                        val entrance = remember(detail.contentKey) { Animatable(if (list == null) 1f else 0f) }
                        LaunchedEffect(entrance) {
                            entrance.animateTo(1f, tween(190, easing = FastOutSlowInEasing))
                        }
                        Box(maximum.fillMaxSize().clipToBounds().testTag("tablet_detail")) {
                            Box(Modifier.fillMaxSize().graphicsLayer {
                                translationX = 16.dp.toPx() * (1f - entrance.value)
                                alpha = .72f + .28f * entrance.value
                            }) {
                                CompositionLocalProvider(LocalHomeTwoPaneDetail provides homePairedChat) {
                                    key(detail.contentKey) { detail.Content() }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
