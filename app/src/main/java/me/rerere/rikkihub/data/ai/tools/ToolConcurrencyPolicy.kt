package me.rerere.rikkihub.data.ai.tools

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolConcurrency
import me.rerere.rikkihub.data.ai.mcp.McpTool

/** 同时运行的工具调用上限（设置可在 1..此值之间调）。 */
const val MAX_PARALLEL_TOOL_CALLS = 10

/**
 * 工具执行配置（`Settings.toolExecution`）：并行执行和 Freehand 的上下文选项。独立于 `toolOverrides`：改它不应
 * 触发工具改名那套失效逻辑（会停掉缓存保活）。
 */
@Serializable
data class ToolExecutionConfig(
    /** 总开关；关闭 = 逐个执行（旧行为）。 */
    val parallel: Boolean = true,
    /** 同一段里最多同时运行的调用数，1..[MAX_PARALLEL_TOOL_CALLS]。 */
    val maxParallel: Int = MAX_PARALLEL_TOOL_CALLS,
    /** 内置工具稳定 id → 是否可并行；缺键 = 默认分类（[ToolConcurrencyDefaults]）。 */
    val parallelOverrides: Map<String, Boolean> = emptyMap(),
    /** Freehand 工作区里是否把当前上下文大小和模型窗口上限告诉模型。 */
    val freehandContextUsage: Boolean = true,
    /** Freehand 工作区里是否让模型通过 transcript.json 整理上下文。关闭后已有的工作稿继续生效。 */
    val freehandContextEditing: Boolean = true,
) {
    /** 生成循环实际使用的同时运行数：关闭并行为 1，越界值夹到合法范围。 */
    fun effectiveLimit(): Int = if (!parallel) 1 else maxParallel.coerceIn(1, MAX_PARALLEL_TOOL_CALLS)
}

/** 内置工具的默认并行分类。未列出的一律独占（有副作用、需要交互或无法判断）。 */
object ToolConcurrencyDefaults {
    val PARALLEL_BY_DEFAULT: Set<String> = setOf(
        BuiltinToolIds.WORKSPACE_READ_FILE,
        BuiltinToolIds.WORKSPACE_LIST_FILES,
        BuiltinToolIds.WORKSPACE_SEARCH,
        BuiltinToolIds.WORKSPACE_SHELL_OUTPUT,
        BuiltinToolIds.SUBAGENT,
        BuiltinToolIds.INVOKE_SPECIALIST,
        BuiltinToolIds.DISPATCH_SPECIALIST,
        BuiltinToolIds.SEARCH_WEB,
        BuiltinToolIds.SCRAPE_WEB,
        BuiltinToolIds.MEMORY_READ,
        BuiltinToolIds.MEMORY_LIST,
        BuiltinToolIds.RECENT_CHATS,
        BuiltinToolIds.CONVERSATION_SEARCH,
        BuiltinToolIds.GET_TIME_INFO,
        BuiltinToolIds.GET_SCREEN_TIME,
        BuiltinToolIds.CALENDAR_QUERY,
        BuiltinToolIds.CHART_DISPLAY,
        BuiltinToolIds.USE_SKILL,
        BuiltinToolIds.QUBAGU_RULES_READ,
        BuiltinToolIds.CREATOR_LIST_OBJECTS,
        BuiltinToolIds.CREATOR_READ_OBJECT,
        BuiltinToolIds.CREATOR_DESCRIBE,
        BuiltinToolIds.CREATOR_GET_CHANGE_STATUS,
    )

    /** 任务等待和回复按调用顺序登记，整理上下文接着上一次的结果改，都不能与同批操作并行。 */
    val exclusiveIds = setOf(BuiltinToolIds.CODEMODE, BuiltinToolIds.COORDINATE, BuiltinToolIds.MANAGE_CONTEXT)

    fun configurableIds(): List<String> = BuiltinToolCatalog.all
        .filter { it.isTool && it.id !in exclusiveIds }
        .map { it.id }
}

/** 内置工具 [id] 当前是否可并行。 */
fun ToolExecutionConfig.isBuiltinParallel(id: String): Boolean =
    id !in ToolConcurrencyDefaults.exclusiveIds && (parallelOverrides[id] ?: (id in ToolConcurrencyDefaults.PARALLEL_BY_DEFAULT))

internal fun ToolExecutionConfig.specialistDispatchLimit(): Int =
    if (isBuiltinParallel(BuiltinToolIds.DISPATCH_SPECIALIST)) effectiveLimit() else 1

/** 内置工具 [id] 的最终调度策略。 */
fun ToolExecutionConfig.builtinConcurrency(id: String): ToolConcurrency {
    if (!isBuiltinParallel(id)) return ToolConcurrency.Exclusive
    return ToolConcurrency.Parallel
}

/** MCP 工具默认跟随服务器的只读声明，用户覆盖优先。 */
val McpTool.isParallel: Boolean get() = parallel ?: (readOnlyHint == true)

/**
 * 给内置工具写入调度策略。必须在 ToolOverride 改名**之前**调用（此时 name 就是稳定
 * id）；工作区工具按 [Tool.workspaceIdentity] 的稳定 id 识别。非内置工具（MCP、测试
 * 工具）保持自身策略不变。
 */
internal fun List<Tool>.applyBuiltinConcurrency(config: ToolExecutionConfig): List<Tool> =
    map { it.withBuiltinConcurrency(config) }

internal fun Tool.withBuiltinConcurrency(config: ToolExecutionConfig): Tool {
    val id = workspaceIdentity?.stableId ?: name
    return if (id in BuiltinToolCatalog.ids) copy(concurrency = config.builtinConcurrency(id)) else this
}
