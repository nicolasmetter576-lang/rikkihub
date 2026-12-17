package me.rerere.rikkihub.data.board

import android.content.Context
import me.rerere.rikkihub.R

/** Resolve UI text at the point of use, including when the app language changes between turns. */
internal class CollaborationStatus(private val context: Context?) {
    fun roleChange(before: String, after: String) = context?.getString(R.string.review_role_change, before, after)
        ?: "已从${before}切换到${after}。接下来按当前职责和可用工具处理。"
    val assistantMissing get() = context?.getString(R.string.collab_status_assistant_missing)
        ?: "找不到所属助手，请重新选择。"
    val solo get() = context?.getString(R.string.collab_status_solo)
        ?: "独行模式未启用伴生会话"
    val roleMissing get() = context?.getString(R.string.collab_status_role_missing)
        ?: "专属助手已停用或不存在，请重新选择"
    val chooseModel get() = context?.getString(R.string.collab_status_choose_model)
        ?: "请先选择聊天模型"
    val modelMissing get() = context?.getString(R.string.collab_status_model_missing)
        ?: "已选模型不存在，请重新选择"
    fun providerDisabled(value: String) = context?.getString(R.string.collab_status_provider_disabled, value)
        ?: "模型「$value」的服务已停用"
    fun modelTools(value: String) = context?.getString(R.string.collab_status_model_tools, value)
        ?: "模型「$value」不能调用工具"
    val modelConflict get() = context?.getString(R.string.collab_status_model_conflict)
        ?: "模型的自定义请求与专家指令或参数冲突。"
    val directoryUnavailable get() = context?.getString(R.string.collab_status_directory_unavailable)
        ?: "专家目录暂不可用，请检查专家库和模型设置"
    val noMaterial get() = context?.getString(R.string.collab_status_no_material)
        ?: "请先选择资料"
    val textLimit get() = context?.getString(R.string.collab_status_text_limit)
        ?: "文字不能超过 512 KB，请分次投递"
    val imageCount get() = context?.getString(R.string.collab_status_image_count)
        ?: "每次最多投递 8 张图片"
    val imageLimit get() = context?.getString(R.string.collab_status_image_limit)
        ?: "图片合计不能超过 20 MB"
    val imageMissing get() = context?.getString(R.string.collab_status_image_missing)
        ?: "图片已失效，请重新选择"
    val imageRead get() = context?.getString(R.string.collab_status_image_read)
        ?: "图片无法读取，请换一张"
    val imageUnsupported get() = context?.getString(R.string.collab_status_image_unsupported)
        ?: "当前接收模型不支持图片，请先切换模型"
    val targetChanged get() = context?.getString(R.string.collab_status_target_changed)
        ?: "接收者或会话已改变，请检查后重新投递"
    val paused get() = context?.getString(R.string.collab_status_paused)
        ?: "原任务已暂停，接收者、分支或看板发生了变化"
    val failed get() = context?.getString(R.string.collab_status_failed)
        ?: "任务失败，请重试"
    val agyUnavailable get() = context?.getString(R.string.collab_status_agy_unavailable)
        ?: "内置 Antigravity 暂时无法启动，请检查 CLI 设置"
    fun agyOptions(value: String) = context?.getString(R.string.collab_status_agy_options, value)
        ?: "未能应用主会话的模型配置（$value）。本次未发送，请检查模型和选项。"
    val agyImages get() = context?.getString(R.string.collab_status_agy_images)
        ?: "当前 Antigravity 版本不接收图片，请切换支持图片的模型"
    fun apiLimit(needed: Int, available: Int) = context?.getString(R.string.review_api_limit, needed, available)
        ?: "仅本次内容就约需 $needed 个词元，当前模型可用约 $available 个。请拆分资料或切换模型。"
    val agyLimit get() = context?.getString(R.string.collab_status_agy_limit)
        ?: "消息超过 Antigravity 单轮限制，请缩短资料或额外要求"
    val revisionLimit get() = context?.getString(R.string.collab_status_revision_limit)
        ?: "原稿和审阅意见超过了 Antigravity 单轮限制"
    val revisionOptions get() = context?.getString(R.string.collab_status_revision_options)
        ?: "无法使用原回复的 Antigravity 配置，请检查模型和选项"
    val revisionStopped get() = context?.getString(R.string.collab_status_revision_stopped)
        ?: "Antigravity 未完成修订，原稿保留在上一分支"
    val incomplete get() = context?.getString(R.string.collab_status_incomplete)
        ?: "回复未完整结束，请重试"
    val agyIncomplete get() = context?.getString(R.string.collab_status_agy_incomplete)
        ?: "Antigravity 未完整结束本轮，请重试"
    val partialReply get() = context?.getString(R.string.companion_partial_reply)
        ?: "已回复，部分读取失败"
    val toolProblem get() = context?.getString(R.string.companion_tool_problem)
        ?: "部分工具调用未成功，继续前请核对已保存的改动。"
    val noAnswer get() = context?.getString(R.string.companion_no_answer)
        ?: "这次同步求助没有收到最终答复。"
    val replyFailed get() = context?.getString(R.string.collab_status_reply_failed)
        ?: "本轮未能正常结束，请检查模型、看板锁定或分支后重试。"
    val boardMissing get() = context?.getString(R.string.collab_status_board_missing)
        ?: "看板不存在，请重新选择"
    val boardLocked get() = context?.getString(R.string.collab_status_board_locked)
        ?: "看板已锁定，解锁后可重新提交"
    val boardUnavailable get() = context?.getString(R.string.collab_status_board_unavailable)
        ?: "看板不存在或已锁定，请检查后重试"
    val boardMaintainer get() = context?.getString(R.string.collab_status_board_maintainer)
        ?: "看板维护专家不可用，请在专家库中重新选择"
    val boardFixed get() = context?.getString(R.string.collab_status_board_fixed)
        ?: "看板维护专家的固定模型已失效，请重新选择"
    val boardAgy get() = context?.getString(R.string.collab_status_board_agy)
        ?: "agy 暂不可用，请检查工作区，或为看板指定维护模型"
    val boardModel get() = context?.getString(R.string.collab_status_board_model)
        ?: "请为看板选择已启用且支持工具调用的聊天模型"
    val boardConflict get() = context?.getString(R.string.collab_status_board_conflict)
        ?: "维护模型的自定义请求参数与看板工具冲突，请更换模型或调整参数"
    fun boardOk(count: Int) = context?.getString(R.string.collab_status_board_ok, count)
        ?: "已更新看板，共 $count 项改动"
    val boardUnchanged get() = context?.getString(R.string.collab_status_board_unchanged)
        ?: "看板无需改动"
    val boardStopped get() = context?.getString(R.string.collab_status_board_stopped)
        ?: "看板更新已停止"
    fun boardFailed(value: String) = context?.getString(R.string.collab_status_board_failed, value)
        ?: "看板更新失败，$value"
    val boardIncomplete get() = context?.getString(R.string.collab_status_board_incomplete)
        ?: "看板维护未完成，改动未提交。请检查模型和看板设置后重试。"
    val boardStale get() = context?.getString(R.string.collab_status_board_stale)
        ?: "会话或看板已变化，请重新更新"
    val boardTimeout get() = context?.getString(R.string.collab_status_board_timeout)
        ?: "维护会话超时，改动未提交"
    val boardCancelled get() = context?.getString(R.string.collab_status_board_cancelled)
        ?: "本轮已取消，未提交看板改动"
    val boardRejected get() = context?.getString(R.string.collab_status_board_rejected)
        ?: "部分看板操作未能完成，本轮草稿未提交。请重新更新。"
    val boardNotSaved get() = context?.getString(R.string.collab_status_board_not_saved)
        ?: "看板改动未能提交，请重新更新"
    val boardSwitched get() = context?.getString(R.string.collab_status_board_switched)
        ?: "看板已更换，改动未提交"
    val boardNowLocked get() = context?.getString(R.string.collab_status_board_now_locked)
        ?: "看板已锁定，改动未提交"
    val workspace get() = context?.getString(R.string.collab_status_workspace)
        ?: "工作区或当前目录不可用，请重新选择。"
    val codemode get() = context?.getString(R.string.collab_status_codemode)
        ?: "当前工作区只允许通过 Codemode 使用工具。"
    val cliUnsupported get() = context?.getString(R.string.review_cli_unsupported)
        ?: "要直接调用专家，请使用内置 Antigravity 或支持工具的聊天模型。"
    val raw get() = context?.getString(R.string.collab_status_raw)
        ?: "原生 RAW 没有受控专家通道，请切换到助手配置。"
    val roleDisabled get() = context?.getString(R.string.collab_status_role_disabled)
        ?: "专家已停用。"
    val roleConflict get() = context?.getString(R.string.collab_status_role_conflict)
        ?: "工作区有同名独立角色，请先解决名称冲突。"
    val workspaceAccess get() = context?.getString(R.string.collab_status_workspace_access)
        ?: "文件工具不可用，请检查工作区的工具开关和审批要求。"
    val workspaceRead get() = context?.getString(R.string.collab_status_workspace_read)
        ?: "此角色需要读取文件。请检查角色的读取权限和工作区文件工具。"
    val agyHost get() = context?.getString(R.string.collab_status_agy_host)
        ?: "Antigravity 隔离进程不可用。"
    val agyParameters get() = context?.getString(R.string.collab_status_agy_parameters)
        ?: "Antigravity 不支持此专家的独立生成参数，请指定 API 模型。"
    val roleModel get() = context?.getString(R.string.collab_status_role_model)
        ?: "专家模型或服务商不可用，请重新选择。"
    val roleTools get() = context?.getString(R.string.collab_status_role_tools)
        ?: "该模型无法调用已授权的工具，请改用支持工具的模型。"
    val toolConflict get() = context?.getString(R.string.collab_status_tool_conflict)
        ?: "自定义请求体指定了工具或调用方式，请移除相应设置后再使用协作工具"
    val accessChanged get() = context?.getString(R.string.collab_status_access_changed)
        ?: "角色、权限或会话已改变，请重新提交"
    val toolNames get() = context?.getString(R.string.collab_status_tool_names)
        ?: "专家工具重名，请修改工具名称。"
    val approval get() = context?.getString(R.string.collab_status_approval)
        ?: "后台不能代替用户审批"
    val continueRequest get() = context?.getString(R.string.review_continue_request)
        ?: "请先核对已保存的改动，再继续处理上轮未完成的任务，不要重复操作。请在这里回复。"
    val busy get() = context?.getString(R.string.collab_status_busy)
        ?: "伴生任务正在运行，请稍后再试"
    val summaryOptions get() = context?.getString(R.string.collab_status_compress_cli)
        ?: "无法采用当前 agy 的模型和选项，未写入摘要"
    val summaryIncomplete get() = context?.getString(R.string.cli_compact_incomplete)
        ?: "摘要未完整生成，原对话已保留"
    val summaryHistoryOff get() = context?.getString(R.string.cli_compact_history_off)
        ?: "请先开启「新会话附带之前的聊天」"
    val summaryNotSmaller get() = context?.getString(R.string.cli_compact_not_smaller)
        ?: "摘要未缩短上下文，保留原文"
    fun multipleSummaryCalls(count: Int) = context?.getString(R.string.cli_compact_multiple, count)
        ?: "预计需要 $count 次 agy 请求，请确认后再继续"
    val noMessages get() = context?.getString(R.string.collab_status_no_messages)
        ?: "没有可压缩的新消息"
    val emptyContext get() = context?.getString(R.string.collab_status_empty_context)
        ?: "没有可清空的上下文"
    val checkpointMissing get() = context?.getString(R.string.collab_status_checkpoint_missing)
        ?: "找不到对应的上下文检查点"
    val chatMissing get() = context?.getString(R.string.collab_status_chat_missing)
        ?: "会话不存在"
    val summaryEmpty get() = context?.getString(R.string.collab_status_summary_empty)
        ?: "压缩摘要返回为空"
}
