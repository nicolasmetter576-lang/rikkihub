import i18n from "i18next";

// Older generation events carry only the app's own message. Leave provider diagnostics intact.
const workspaceErrors = new Map([
  ["Antigravity 未回放原会话的消息，本轮未发送。请稍后重试。", "replay_empty"],
  ["Antigravity 返回的会话或目录不一致，本轮未发送。", "session_mismatch"],
  ["Antigravity 返回的工作目录不一致，本轮未发送。", "session_mismatch"],
  ["原会话已关闭，本轮未发送。", "session_closed"],
  ["Antigravity 原会话已关闭，本轮未发送。", "session_closed"],
  ["原会话仍在使用，请等待当前操作完成。", "session_busy"],
  ["原会话仍在使用，请稍后重试。", "session_busy"],
  ["Antigravity 暂不支持恢复原会话，本轮未发送。", "resume_unavailable"],
  ["暂时无法确认 Antigravity 登录状态。", "login_unknown"],
  ["原来的 Antigravity 安装暂不可用。", "install_unavailable"],
  ["本次内容无法放入模型的上下文，未收到答复。请精简前文或减少本次材料后再试。", "input_too_large"],
  ["工作区工具暂不可用。", "tools_unavailable"],
]);

export function workspaceErrorText(message: string, code?: string | null) {
  switch (code) {
    case "HISTORY_REPLY_PENDING_SAVE": return i18n.t("page:conversations.errors.reply_pending_save");
    case "HISTORY_REPLY_MEMORY_ONLY": return i18n.t("page:conversations.errors.reply_memory_only");
    case "WORKSPACE_CHANGED": return i18n.t("input:workspace.changed");
    case "WORKSPACE_CWD_CHANGED": return i18n.t("input:workspace.cwd_changed");
    case "ATTACHED_SEND_CHANGED": return i18n.t("page:conversations.cli.attached_send_target_changed");
    case "ATTACHED_SEND_STALE": return i18n.t("input:workspace.queue_changed");
    case "ATTACHED_SEND_EXCLUDE_FAILED": return i18n.t("page:conversations.cli.attached_send_cannot_exclude");
  }
  const reason = code?.startsWith("WORKSPACE_") ? code.slice("WORKSPACE_".length).toLowerCase() : workspaceErrors.get(message);
  return reason ? i18n.t(`input:workspace.errors.${reason}`, { defaultValue: message }) : message;
}

export function extractErrorMessage(error: unknown, fallback: string): string {
  if (error instanceof Error) return error.message;
  if (typeof error === "string") return error;
  return fallback;
}
