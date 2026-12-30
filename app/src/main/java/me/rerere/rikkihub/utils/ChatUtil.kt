package me.rerere.rikkihub.utils

import android.content.Context
import android.net.Uri
import android.util.Log
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.context.TabletSession
import kotlin.uuid.Uuid

private const val TAG = "ChatUtil"

fun navigateToChatPage(
    navigator: Navigator,
    chatId: Uuid = Uuid.random(),
    initText: String? = null,
    initFiles: List<Uri> = emptyList(),
    nodeId: Uuid? = null,
    characterId: Uuid? = null,
    messageId: Uuid? = null,
    matchText: String = "",
    matchOffset: Int = 0,
    assistantId: Uuid? = null,
) {
    Log.i(TAG, "navigateToChatPage: navigate to $chatId")
    val screen = chatScreen(chatId, initText, initFiles, nodeId, characterId, assistantId)
    if (nodeId != null) {
        navigator.openChatJump(
            screen = screen,
            jump = TabletSession.Jump(
                chat = chatId,
                node = nodeId,
                message = messageId?.toString(),
                matchText = matchText,
                matchOffset = matchOffset,
            ),
            clearBackStack = true,
        )
    } else {
        navigator.clearAndNavigate(screen)
    }
}

/** 聊天页的路由；[characterId] 与 [assistantId] 只在会话还不存在时生效（新建会话）。 */
internal fun chatScreen(
    chatId: Uuid,
    initText: String? = null,
    initFiles: List<Uri> = emptyList(),
    nodeId: Uuid? = null,
    characterId: Uuid? = null,
    assistantId: Uuid? = null,
) = Screen.Chat(
    id = chatId.toString(),
    text = initText,
    files = initFiles.map { it.toString() },
    nodeId = nodeId?.toString(),
    characterId = characterId?.toString(),
    assistantId = assistantId?.toString(),
)

fun Context.copyMessageToClipboard(message: UIMessage) {
    this.writeClipboardText(message.toText())
}

private val ALLOWED_MIME_TYPES = setOf(
    "text/plain", "text/html", "text/css", "text/javascript", "text/csv", "text/xml",
    "application/json", "application/javascript", "application/pdf",
    "application/msword",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.ms-excel",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "application/vnd.ms-powerpoint",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "application/epub+zip"
)

private val ALLOWED_FILE_EXTENSIONS = setOf(
    "txt", "md", "csv", "json", "js", "jsx", "mjs", "cjs",
    "html", "css", "vue", "svelte", "xml", "agc",
    "py", "rb", "lua", "sql", "java", "kt", "ts", "tsx",
    "dart", "php", "swift", "go",
    "bat", "cmd", "ps1", "psm1", "sh", "bash", "zsh", "fish",
    "c", "h", "cpp", "cc", "cxx", "hpp", "hh", "hxx",
    "rs", "cs", "markdown", "mdx",
    "toml", "ini", "env", "gradle", "kts", "properties",
    "proto", "graphql", "gql", "yml", "yaml"
)

fun isAllowedFileType(fileName: String, mime: String): Boolean {
    if (mime in ALLOWED_MIME_TYPES || mime.startsWith("text/")) return true
    val extension = fileName.substringAfterLast('.', "").lowercase()
    return extension in ALLOWED_FILE_EXTENSIONS
}
