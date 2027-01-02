package me.rerere.rikkihub.ui.components.message.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.CodemodeMetadata
import me.rerere.ai.ui.SubagentMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.ai.tools.resolveBuiltinToolId
import me.rerere.rikkihub.ui.components.richtext.HighlightCodeBlock
import me.rerere.rikkihub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkihub.ui.components.ui.FormItem
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.data.ai.tools.FREEHAND_BASH_IMPLEMENTATION_ID
import me.rerere.rikkihub.data.ai.tools.issuedWorkspaceIdentity
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.utils.JsonInstantPretty
import me.rerere.rikkihub.utils.jsonPrimitiveOrNull

/** 打开当前对话的「上下文构成」，在那里查看、撤销或恢复工作稿。聊天页以外为 null。 */
val LocalOpenWorkingCopy = staticCompositionLocalOf<(() -> Unit)?> { null }

/** 聊天页「显示原文 / 显示整理后」切换状态，由整理卡片与上下文构成的工作稿卡片共用，仅在本次打开期间有效。 */
data class ContextDisplayToggle(
    val following: Boolean,
    val hasChanges: Boolean,
    val showingOriginal: Boolean,
    val onToggle: () -> Unit,
)

val LocalContextDisplayToggle = staticCompositionLocalOf<ContextDisplayToggle?> { null }

/**
 * 工具调用的渲染上下文, 预解析好工具入参与输出, 避免各渲染器重复解析
 */
data class ToolUIContext(
    val tool: UIMessagePart.Tool,
    /** 工具入参 ([UIMessagePart.Tool.input] 的 JSON 解析结果) */
    val arguments: JsonElement,
    /** 输出文本部件解析出的 JSON, 工具未执行时为 null */
    val content: JsonElement?,
    /** 该工具调用是否在生成中 */
    val loading: Boolean,
    /** 消息所属助手的记忆库 id，记忆库工具用来跳到文件详情 */
    val memoryId: String? = null,
    /** 可选审批回调（供 Codemode 等自带完整审查 UI 的渲染器直接触发同意/拒绝） */
    val onToolApproval: ((approved: Boolean, reason: String) -> Unit)? = null,
    /** 可选打开详情抽屉回调（供摘要卡“完整脚本”按钮直达 85% BottomSheet） */
    val onOpenPreview: (() -> Unit)? = null,
    val workspaceCwd: String? = null,
    val conversationId: kotlin.uuid.Uuid? = null,
)

/**
 * 单个工具的 UI 渲染器
 *
 * 在 [ToolUIRegistry] 注册后, 聊天消息中对应的工具调用将使用该渲染器展示;
 * 未注册的工具 fallback 到接口的默认实现 (通用标题/图标 + JSON 详情)
 */
interface ToolUIRenderer {
    /** 渲染器对应的工具名 */
    val toolName: String

    /** 渲染器已在标题/摘要里展示自身耗时时返回 true，外层步骤条不再重复渲染耗时。 */
    val rendersOwnDuration: Boolean get() = false

    /** 渲染器自带完整待审批操作区时返回 true，外层步骤条隐藏右上角 28dp 快捷勾叉以防误点盲批。 */
    val rendersOwnPendingActions: Boolean get() = false

    /** 折叠步骤的图标 */
    fun icon(context: ToolUIContext): ImageVector = HugeIcons.Tools

    /** 折叠步骤的标题 */
    @Composable
    fun title(context: ToolUIContext): String = when (val name = context.tool.toolName) {
        BuiltinToolIds.CREATOR_LIST_OBJECTS -> stringResource(R.string.configuration_find_settings)
        BuiltinToolIds.CREATOR_DESCRIBE -> stringResource(R.string.configuration_available_settings)
        BuiltinToolIds.CREATOR_PREVIEW_CHANGE -> stringResource(R.string.configuration_change_settings)
        BuiltinToolIds.CREATOR_GET_CHANGE_STATUS -> stringResource(R.string.configuration_view_changes)
        BuiltinToolIds.CREATOR_PROPOSE_UNDO -> stringResource(R.string.configuration_undo)
        BuiltinToolIds.CREATOR_READ_OBJECT -> stringResource(R.string.configuration_read_settings)
        BuiltinToolIds.CREATOR_TEST_PROVIDER -> stringResource(R.string.configuration_check_provider)
        else -> stringResource(R.string.chat_message_tool_call_generic, name)
    }

    /** 步骤展开时是否显示内联摘要 */
    fun hasSummary(context: ToolUIContext): Boolean = false

    /** 步骤展开时的内联摘要 */
    @Composable
    fun Summary(context: ToolUIContext) {
    }

    /** 点击步骤后的详情, 渲染在 BottomSheet 内 */
    @Composable
    fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        DefaultToolPreview(context = context)
    }
}

/** 未注册工具使用的默认渲染器, 全部行为来自 [ToolUIRenderer] 的默认实现 */
private object DefaultToolUIRenderer : ToolUIRenderer {
    override val toolName: String get() = ""
}

/**
 * 工具 UI 渲染器注册表, 为新工具定制渲染时在 [renderers] 中注册即可
 */
object ToolUIRegistry {
    private val renderers: Map<String, ToolUIRenderer> = listOf(
        LegacyMemoryToolUI,
        SearchWebToolUI,
        ScrapeWebToolUI,
        GetTimeInfoToolUI,
        ManageContextToolUI,
        ClipboardToolUI,
        TextToSpeechToolUI,
        GetScreenTimeToolUI,
        CalendarQueryToolUI,
        CalendarCreateToolUI,
        UseSkillToolUI,
        ConfigurationRequestToolUI(BuiltinToolIds.CREATOR_READ_OBJECT),
        ConfigurationRequestToolUI(BuiltinToolIds.CREATOR_TEST_PROVIDER),
        RecentChatsToolUI,
        ConversationSearchToolUI,
        EditFileToolUI,
        ReadFileToolUI,
        WriteFileToolUI,
        ShellToolUI,
        ShellOutputToolUI,
        ShellKillToolUI,
        PersistentBashToolUI,
        StrReplaceEditorToolUI,
        SubagentToolUI,
        CodemodeToolUI,
    ).plus(MemoryFileToolUI.all).plus(BookToolUI.all).associateBy { it.toolName }

    /** 查找工具对应的渲染器, 未注册时返回默认渲染器 */
    fun resolve(
        toolName: String,
        overrides: Map<String, ToolOverride> = emptyMap(),
    ): ToolUIRenderer {
        val id = resolveBuiltinToolId(toolName, overrides)
        if (id == BuiltinToolIds.BOARD_DISPATCH || id == "invoke_specialist" || id == "dispatch_specialist") {
            return SubagentToolUI
        }
        return renderers[id] ?: renderers[toolName]
            ?: AcpToolUI.takeIf { toolName.startsWith(me.rerere.rikkihub.data.cli.AcpParts.TOOL_PREFIX) }
            ?: DefaultToolUIRenderer
    }

    /**
     * 按工具部件查找渲染器：优先认子代理 / 看板派活与脚本编排元数据（避免 agy 的 `acp_*` 渲染器截走看板派活卡），
     * 再按工具名与 Override 解析。
     */
    fun resolve(
        tool: UIMessagePart.Tool,
        overrides: Map<String, ToolOverride> = emptyMap(),
    ): ToolUIRenderer {
        if (tool.isCommand) return CommandToolUI
        if (tool.metadataAs<SubagentMetadata>() != null) return SubagentToolUI
        if (tool.metadataAs<CodemodeMetadata>() != null) return CodemodeToolUI
        return resolve(tool.toolName, overrides)
    }
}

private val UIMessagePart.Tool.isCommand: Boolean
    get() = issuedWorkspaceIdentity?.implementationId == FREEHAND_BASH_IMPLEMENTATION_ID ||
        toolName == CommandToolUI.toolName && acpMetadata != null

internal val UIMessagePart.Tool.isRunningCommand: Boolean
    get() = !isExecuted && !isPending && startedAt != null && finishedAt == null && isCommand &&
        (acpMetadata == null || AcpParts.status(this) == "in_progress")

internal fun JsonElement?.getStringContent(key: String): String? =
    this?.jsonObjectOrNull?.get(key)?.jsonPrimitiveOrNull?.contentOrNull

/**
 * 默认工具详情: 入参与输出的 JSON 高亮展示
 *
 * @param headerActions 标题栏右侧的附加操作区
 */
@Composable
fun DefaultToolPreview(
    context: ToolUIContext,
    headerActions: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxHeight(0.8f)
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.chat_message_tool_call_title),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center
            )
            headerActions?.invoke()
        }
        FormItem(
            label = {
                Text(stringResource(R.string.chat_message_tool_call_label, context.tool.toolName))
            }
        ) {
            HighlightCodeBlock(
                code = JsonInstantPretty.encodeToString(context.arguments),
                language = "json",
                style = TextStyle(fontSize = 10.sp, lineHeight = 12.sp)
            )
        }
        if (context.tool.output.isNotEmpty()) {
            FormItem(
                label = {
                    Text(stringResource(R.string.chat_message_tool_call_result))
                }
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    context.tool.output.fastForEach { part ->
                        when (part) {
                            is UIMessagePart.Text -> HighlightCodeBlock(
                                code = runCatching {
                                    JsonInstantPretty.encodeToString(
                                        JsonInstant.parseToJsonElement(part.text)
                                    )
                                }.getOrElse { part.text },
                                language = "json",
                                style = TextStyle(fontSize = 10.sp, lineHeight = 12.sp)
                            )

                            is UIMessagePart.Image -> ZoomableAsyncImage(
                                model = part.url,
                                contentDescription = null,
                                modifier = Modifier.fillMaxWidth(),
                            )

                            else -> {}
                        }
                    }
                }
            }
        }
    }
}
