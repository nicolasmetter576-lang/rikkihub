import type { CompressStateDto } from "~/types";

/** Translation key for a compression error code (start refusal or final failure). */
export function compressErrorKey(code: string | null | undefined): string {
  switch (code) {
    case "CONVERSATION_BUSY":
      return "conversations.compress.error_busy";
    case "ALREADY_COMPRESSING":
      return "conversations.compress.error_already";
    case "NOTHING_TO_COMPRESS":
      return "conversations.compress.error_nothing";
    case "NOT_ENOUGH_MESSAGES":
      return "conversations.compress.error_not_enough";
    case "PENDING_TOOLS":
      return "conversations.compress.error_pending_tools";
    case "TOOL_CALL_RESPONSE":
      return "conversations.compress.error_tool_call";
    case "TURN_NOT_COMPRESSIBLE":
      return "conversations.compress.error_turn_not_compressible";
    case "SUMMARY_TRUNCATED":
      return "conversations.compress.error_summary_truncated";
    case "SUMMARY_BLOCKED":
      return "conversations.compress.error_summary_blocked";
    case "SUMMARY_INCOMPLETE":
      return "conversations.compress.error_summary_incomplete";
    case "REQUEST_LIMIT_EXCEEDED":
      return "conversations.compress.error_request_limit";
    case "REQUEST_TIMEOUT":
      return "conversations.compress.error_timeout";
    case "CONVERSATION_CHANGED":
      return "conversations.compress.error_changed";
    case "CLI_CONVERSATION":
      return "conversations.compress.error_cli";
    default:
      return "conversations.compress.error_failed";
  }
}

export function formatCompressResultMeta(
  state: CompressStateDto | null | undefined,
  t: (key: string, options?: Record<string, unknown>) => string,
): string | null {
  if (!state || !state.requestCount || state.requestCount <= 0) return null;
  const parts: string[] = [
    t("conversations.compress.result_summary", { count: state.requestCount }),
  ];
  if (state.chunked) parts.push(t("conversations.compress.result_chunked"));
  if (state.cacheBypassed) parts.push(t("conversations.compress.result_no_cache"));
  if (state.carriedCount && state.carriedCount > 0) {
    parts.push(t("conversations.compress.result_carried", { count: state.carriedCount }));
  }
  const totalTokens = state.totalUsage?.totalTokens;
  if (totalTokens && totalTokens > 0) {
    parts.push(t("conversations.compress.result_usage", { tokens: totalTokens.toLocaleString() }));
  }
  return parts.join(" · ");
}

export function compressionRunKey(state: CompressStateDto) {
  return JSON.stringify([state.conversationId, state.startedAt, state.cliOperationId]);
}
