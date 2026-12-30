package me.rerere.rikkihub.ui.context

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import me.rerere.rikkihub.ui.components.ui.SettingSearchTarget
import androidx.navigation3.runtime.NavKey
import kotlin.uuid.Uuid
import me.rerere.rikkihub.utils.chatScreen
import me.rerere.rikkihub.Screen

class Navigator(private val backStack: MutableList<NavKey>) {
    internal var settingSearch by mutableStateOf<SettingSearchTarget?>(null)
    internal var assistantId: String? = null
    internal var tablet: TabletState? = null
    internal var classicStartChat: (() -> Screen.Chat)? = null
    internal var persistImMode: ((Boolean) -> Unit)? = null

    /** IM 模式下 [Screen.Home] 固定在栈底；运行态与开关均由栈底派生。 */
    val isImMode: Boolean get() = backStack.firstOrNull() == Screen.Home

    /** 当前栈顶聊天页（若存在）。 */
    val currentChat: Screen.Chat? get() = backStack.lastOrNull() as? Screen.Chat

    /** 当前聊天上下文（允许跨过顶层 Profile 页追溯其背后的活动会话）。 */
    internal val contextChat: Screen.Chat?
        get() = backStack.dropLastWhile { it == Screen.Profile }.lastOrNull() as? Screen.Chat

    private fun change(screen: Screen?, action: () -> Unit) {
        val host = tablet
        when {
            host == null || !host.enabled && host.beforeDetailLeave == null -> action()
            host.activeChatId != null || host.browsingResults || host.beforeDetailLeave != null -> {
                host.leave(changingChat = screen is Screen.Chat || screen == null) { action() }
            }
            else -> {
                action()
                if (host.session.loaded) host.activeChatId?.let(host.session::activate)
            }
        }
    }

    fun navigate(screen: Screen, builder: NavigateOptionsBuilder.() -> Unit = {}) {
        if (screen == Screen.Profile && !isImMode) return
        val options = NavigateOptionsBuilder().apply(builder)

        val host = tablet
        if ((host?.wide == true || options.launchSingleTop) && options.popUpToScreen == null &&
            backStack.lastOrNull() == screen
        ) {
            settingSearch = options.settingSearch
            return
        }
        if (host != null && host.enabled && host.activeChatId != null && screen == Screen.Notes) {
            host.openNotes()
            return
        }
        if (host != null && screen is Screen.WorkspaceReader && host.rightVisible && !host.session.comparing) {
            val file = host.page as? MaterialPage.File
            val source = host.editor?.source
            if (file != null && source != null && file.workspace == screen.id && file.path == screen.path &&
                file.area.name == screen.area
            ) {
                host.open(MaterialPage.Reader(file, source))
                return
            }
        }
        change(screen) { push(screen, options) }
    }

    private fun push(screen: Screen, options: NavigateOptionsBuilder) {
        settingSearch = options.settingSearch
        val pane = tablet
        if (screen is Screen.WorkspaceFileEditor && pane?.enabled == true &&
            pane.page == MaterialPage.File(screen.id, me.rerere.workspace.WorkspaceStorageArea.valueOf(screen.area), screen.path)
        ) {
            val chat = backStack.indexOfLast { it is Screen.Chat }
            if (chat >= 0 && pane.editor != null) {
                while (backStack.lastIndex > chat) backStack.removeAt(backStack.lastIndex)
                pane.session.right = true
                pane.session.expanded = true
                return
            }
        }
        options.popUpToScreen?.let { target ->
            val targetIndex = backStack.indexOfLast { it == target }
            if (targetIndex != -1) {
                val removeFromIndex = if (options.popUpToInclusive) targetIndex else targetIndex + 1
                repeat(backStack.size - removeFromIndex) {
                    backStack.removeLastOrNull()
                }
            }
        }

        val wide = tablet?.wide == true
        if ((options.launchSingleTop || wide) && backStack.lastOrNull() == screen) return
        if (wide && backStack.size > 1) {
            val current = backStack.last() as Screen
            val parent = directoryIndex(backStack.dropLast(1), current)
            if (parent >= 0 && directoryIndex(backStack.take(parent + 1), screen) == parent &&
                !(current is Screen.AssistantDetail && screen !is Screen.AssistantDetail)
            ) {
                while (backStack.lastIndex > parent) backStack.removeAt(backStack.lastIndex)
            }
        }
        backStack.add(screen)
        if (wide) {
            if (screen.results) tablet?.session?.right = false
            when (screen) {
                Screen.Setting -> backStack.add(Screen.SettingPreferencesTheme)
                Screen.Assistant -> assistantId?.let { backStack.add(Screen.AssistantDetail(it)) }
                else -> Unit
            }
        }
    }

    internal fun result(
        id: Uuid,
        node: Uuid? = null,
        message: String? = null,
        matchText: String = "",
        matchOffset: Int = 0,
    ) {
        val host = tablet
        val jump = node?.let { TabletSession.Jump(id, it, message, matchText, matchOffset) }
        if (host?.enabled != true) {
            if (isImMode) {
                val target = chatScreen(id, nodeId = node)
                change(target) {
                    val directory = backStack.indexOfLast { (it as? Screen)?.results == true }
                    if (directory < 0) {
                        replace(target, jump)
                        return@change
                    }
                    val current = backStack.lastOrNull() as? Screen.Chat
                    if (current?.id != target.id) {
                        while (backStack.lastIndex > directory) backStack.removeAt(backStack.lastIndex)
                        val previous = backStack.indexOfLast { it is Screen.Chat && it.id == target.id }
                        val entry = if (previous >= 0) backStack.removeAt(previous) as Screen.Chat else target
                        if (previous >= 0) {
                            host?.session?.movedChat = entry
                            host?.session?.movedChatIndex = previous
                        }
                        backStack.add(entry)
                    }
                    host?.session?.jump = jump
                }
            } else if (jump != null) {
                openChatJump(chatScreen(id, nodeId = node), jump, clearBackStack = true)
            } else {
                clearAndNavigate(chatScreen(id, nodeId = node))
            }
            return
        }
        val target = chatScreen(id)
        change(target) {
            val directory = backStack.indexOfLast { (it as? Screen)?.results == true }
            if (directory < 0) return@change
            val current = backStack.lastOrNull() as? Screen.Chat
            if (current?.id != target.id) {
                while (backStack.lastIndex > directory) backStack.removeAt(backStack.lastIndex)
                // Move the original entry, including one-shot arguments, back above its results.
                val previous = backStack.indexOfLast { it is Screen.Chat && it.id == target.id }
                val entry = if (previous >= 0) backStack.removeAt(previous) as Screen.Chat else target
                if (previous >= 0) {
                    host.session.movedChat = entry
                    host.session.movedChatIndex = previous
                }
                backStack.add(entry)
            }
            host.session.jump = jump
            host.showChat()
        }
    }

    internal fun openChatJump(
        screen: Screen.Chat,
        jump: TabletSession.Jump,
        clearBackStack: Boolean,
    ) {
        val host = tablet
        if (clearBackStack && (backStack.lastOrNull() as? Screen.Chat)?.id == screen.id) {
            change(screen) {
                settingSearch = null
                if (isImMode) {
                    while (backStack.size > 2) backStack.removeAt(1)
                } else {
                    while (backStack.size > 1) backStack.removeAt(0)
                }
                host?.closeDrawer?.invoke()
                host?.session?.jump = jump
                host?.showChat()
            }
            return
        }
        change(screen) {
            if (clearBackStack) {
                replace(screen, jump)
            } else {
                push(screen, NavigateOptionsBuilder())
                host?.session?.jump = jump
            }
            host?.showChat()
        }
    }

    internal fun openNotificationChat(target: Screen.Chat) {
        if (!isImMode) {
            if (backStack.lastOrNull() != target) navigate(target)
            return
        }
        val noPayload = target.text == null && target.files.isEmpty() && target.nodeId == null &&
            target.characterId == null && target.assistantId == null
        if (noPayload && backStack.size == 2 && (backStack.lastOrNull() as? Screen.Chat)?.id == target.id) {
            tablet?.showChat()
            return
        }
        if (noPayload && backStack.any { it is Screen.Chat && it.id == target.id }) {
            change(target) {
                settingSearch = null
                tablet?.session?.movedChat = null
                tablet?.session?.movedChatIndex = null
                val existingIndex = backStack.indexOfLast { it is Screen.Chat && it.id == target.id }
                if (existingIndex > 0) {
                    while (backStack.size > existingIndex + 1) backStack.removeAt(backStack.lastIndex)
                    while (backStack.size > 2) backStack.removeAt(1)
                    tablet?.showChat()
                } else {
                    replace(target)
                    tablet?.showChat()
                }
            }
            return
        }
        change(target) {
            replace(target)
            tablet?.showChat()
        }
    }

    fun setImMode(enabled: Boolean) {
        if (enabled == isImMode || tablet?.leaving == true) return
        val sourceTop = backStack.lastOrNull()
        val guardTarget: Screen? = if (tablet?.activeChatId != null) null else (sourceTop as? Screen)
        change(guardTarget) {
            if (enabled == isImMode || backStack.lastOrNull() != sourceTop) return@change
            persistImMode?.invoke(enabled)
            if (enabled) {
                val oldMovedIndex = tablet?.session?.movedChatIndex
                var removedBeforeMoved = 0
                val iter = backStack.listIterator()
                var idx = 0
                while (iter.hasNext()) {
                    if (iter.next() == Screen.Home) {
                        if (oldMovedIndex != null && idx < oldMovedIndex) removedBeforeMoved++
                        iter.remove()
                    }
                    idx++
                }
                backStack.add(0, Screen.Home)
                if (oldMovedIndex != null) {
                    tablet?.session?.movedChatIndex = (oldMovedIndex - removedBeforeMoved + 1).coerceAtLeast(1)
                }
            } else {
                val oldMovedIndex = tablet?.session?.movedChatIndex
                var removedBeforeMoved = 0
                val iter = backStack.listIterator()
                var idx = 0
                while (iter.hasNext()) {
                    val entry = iter.next()
                    if (entry == Screen.Home || entry == Screen.Profile) {
                        if (oldMovedIndex != null && idx < oldMovedIndex) removedBeforeMoved++
                        iter.remove()
                    }
                    idx++
                }
                if (oldMovedIndex != null) {
                    tablet?.session?.movedChatIndex = (oldMovedIndex - removedBeforeMoved).coerceAtLeast(0)
                }
                if (backStack.isEmpty()) {
                    tablet?.session?.movedChat = null
                    tablet?.session?.movedChatIndex = null
                    backStack.add(classicStartChat?.invoke() ?: Screen.Chat(id = Uuid.random().toString()))
                    return@change
                }
                val hasMovedRoot = tablet?.session?.movedChat != null && (backStack.firstOrNull() as? Screen)?.results == true
                if (!hasMovedRoot && backStack.firstOrNull() !is Screen.Chat) {
                    val fallback = classicStartChat?.invoke() ?: Screen.Chat(id = Uuid.random().toString())
                    val existingIndex = backStack.indexOfLast { it is Screen.Chat && it.id == fallback.id }
                    if (existingIndex >= 0 && (backStack.getOrNull(existingIndex - 1) as? Screen)?.results == true) {
                        tablet?.session?.movedChat = backStack[existingIndex] as Screen.Chat
                        tablet?.session?.movedChatIndex = 0
                    } else if (existingIndex >= 0) {
                        backStack.add(0, Screen.Chat(id = Uuid.random().toString()))
                        tablet?.session?.movedChatIndex?.let { tablet?.session?.movedChatIndex = it + 1 }
                    } else {
                        backStack.add(0, fallback)
                        tablet?.session?.movedChatIndex?.let { tablet?.session?.movedChatIndex = it + 1 }
                    }
                }
            }
        }
    }

    fun clearAndNavigate(screen: Screen) = change(screen) { replace(screen) }

    internal fun replace(screen: Screen, jump: TabletSession.Jump? = null) {
        settingSearch = null
        tablet?.session?.movedChat = null
        tablet?.session?.movedChatIndex = null
        tablet?.session?.jump = jump
        if (isImMode) {
            while (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
            if (screen != Screen.Home) {
                backStack.add(screen)
            }
        } else {
            backStack.clear()
            backStack.add(screen)
        }
    }

    internal fun closeDirectory() {
        val detail = backStack.lastOrNull() as? Screen ?: return
        val index = directoryIndex(backStack.dropLast(1), detail)
        if (index < 0) return popBackStack()
        change(null) {
            settingSearch = null
            val moved = tablet?.session?.movedChat?.takeIf { (backStack[index] as Screen).results }
            if (moved != null) {
                val restoreAt = tablet?.session?.movedChatIndex
                if (index == 0) {
                    while (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
                    backStack[0] = moved
                } else {
                    while (backStack.size > index) backStack.removeAt(backStack.lastIndex)
                    backStack.add((restoreAt ?: backStack.size).coerceIn(0, backStack.size), moved)
                }
                tablet?.session?.movedChat = null
                tablet?.session?.movedChatIndex = null
            } else {
                while (backStack.size > index.coerceAtLeast(1)) backStack.removeAt(backStack.lastIndex)
            }
        }
    }

    fun popBackStack() {
        change(null) {
            settingSearch = null
            val target = backStack.getOrNull(backStack.lastIndex - 1)
            backStack.popKeepingLast()
            if ((target as? Screen)?.results == true) tablet?.session?.movedChat?.let { original ->
                val restoreAt = (tablet?.session?.movedChatIndex ?: backStack.lastIndex)
                    .coerceIn(0, backStack.lastIndex)
                backStack.add(restoreAt, original)
                tablet?.session?.movedChat = null
                tablet?.session?.movedChatIndex = null
            }
        }
    }
}

/**
 * 返回栈只剩一项时不再弹出。同一帧里连按返回时，NavDisplay 的返回状态还没更新，会多回调一次，
 * 栈被弹空后 NavDisplay 直接抛异常，应用闪退。
 */
internal fun MutableList<*>.popKeepingLast() {
    if (size > 1) removeLastOrNull()
}

class NavigateOptionsBuilder {
    internal var settingSearch: SettingSearchTarget? = null
    internal var popUpToScreen: Screen? = null
    internal var popUpToInclusive: Boolean = false
    var launchSingleTop: Boolean = false

    fun popUpTo(screen: Screen, builder: PopUpToBuilder.() -> Unit = {}) {
        val options = PopUpToBuilder().apply(builder)
        popUpToScreen = screen
        popUpToInclusive = options.inclusive
    }
}

class PopUpToBuilder {
    var inclusive: Boolean = false
}

val LocalNavController = compositionLocalOf<Navigator> {
    error("No Navigator provided")
}
