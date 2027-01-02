import * as React from "react";
import { WorkContactContext } from "~/hooks/use-work";
import { useQuery } from "@tanstack/react-query";
import api from "~/services/api";
import { useChatInputStore, useSettingsStore } from "~/stores";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import {
  AudioLines,
  BookHeart,
  BookOpen,
  BookX,
  Bot,
  Check,
  ChevronRight,
  Circle,
  CircleDot,
  Clipboard,
  ClipboardPaste,
  Clock3,
  FilePen,
  FilePlus,
  FileText,
  Globe,
  ListTodo,
  Loader2,
  MessageCircleQuestion,
  Search,
  Send,
  Square,
  SquareCheck,
  Terminal,
  Video,
  Wrench,
  X,
} from "lucide-react";

import Markdown from "~/components/markdown/markdown";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import {
  Drawer,
  DrawerContent,
  DrawerDescription,
  DrawerHeader,
  DrawerTitle,
} from "~/components/ui/drawer";
import { useIsMobile } from "~/hooks/use-mobile";
import { usePanelDraft } from "~/hooks/use-panel-draft";
import { useSubmitKey } from "~/hooks/use-submit-key";
import {
  extractAcpDiffs,
  getAcpToolTitle,
  isAcpToolPart,
  parseAcpMetadata,
  type AcpToolMetadata,
  type ParsedAcpDiff,
} from "~/lib/cli";
import { copyTextToClipboard } from "~/lib/clipboard";
import { resolveFileUrl } from "~/lib/files";
import { parsePartialJsonObject } from "~/lib/partial-json";
import { TOOL_DURATION_MIN_MS, formatToolDuration, toolDurationMs } from "~/lib/tool-duration";
import { serverNow } from "~/lib/utils";
import {
  formatElapsedSeconds,
  formatTokenCount,
  hasSubagentMetadataShape,
  isSubagentLogPath,
  isSubagentRunningStatus,
  mergeSubagentMetadata,
  parseSubagentMetadata,
  parseSubagentRunLog,
  resolveSubagentLogUrl,
  subagentElapsedMs,
  type SubagentLogMessage,
  type SubagentMetadata,
  type SubagentRunLog,
  type SubagentTranscriptEntry,
} from "~/lib/subagent-log";
import {
  extractCodemodeCode,
  isCodemodeToolPart,
  parseCodemodeMetadata,
} from "~/lib/codemode-log";
import type { TextPart as UITextPart, ToolPart as UIToolPart, UIMessagePart, WorkspaceTarget } from "~/types";
import { ToolResultPanel } from "./tool-result-panel";

import { InlineBackgroundTaskBlock } from "~/components/background-tasks-panel";
import { ControlledChainOfThoughtStep } from "../chain-of-thought";
import { ContextShortenedToggle } from "../context-display-blocks";
import { AudioPart as AudioPartRenderer } from "./audio-part";
import {
  CodemodeCardBody,
  CodemodeCardLabel,
  CodemodeDrawerBody,
  CodemodeInlineApprovalBar,
  type CodemodeDrawerTab,
  type ToolApprovalHandler,
} from "./codemode-tool-part";
import { ImagePart as ImagePartRenderer } from "./image-part";
import { VideoPart as VideoPartRenderer } from "./video-part";

interface ToolPartProps {
  conversationId?: string;
  messageId?: string;
  partIndex?: number;
  tool: UIToolPart;
  expectedWorkspace?: WorkspaceTarget;
  onInsertDraft?: (text: string) => boolean;
  loading?: boolean;
  onToolApproval?: ToolApprovalHandler;
  waitReason?: string;
  isFirst?: boolean;
  isLast?: boolean;
  contextOutput?: string | null;
  showOriginalContextOutput?: boolean;
  onToggleOriginalContextOutput?: (trigger: HTMLButtonElement) => void;
}

const TOOL_NAMES = {
  MEMORY: "memory_tool",
  SEARCH_WEB: "search_web",
  SCRAPE_WEB: "scrape_web",
  GET_TIME_INFO: "get_time_info",
  CLIPBOARD: "clipboard_tool",
  ASK_USER: "ask_user",
  SUBAGENT: "subagent",
  WRITE_FILE: "workspace_write_file",
  ACP_PLAN: "acp_plan",
  ACP_ASK_QUESTION: "acp_ask_question",
} as const;

// Exported so the message-part dispatcher can route to AskUserToolPart before hooks run.
export const ASK_USER_TOOL_NAME = TOOL_NAMES.ASK_USER;

// 记忆库工具（2.23.0 起）；旧对话里的 memory_tool 仍按 action 显示
const MEMORY_FILE_TOOLS = {
  READ: "memory_read",
  WRITE: "memory_write",
  STR_REPLACE: "memory_str_replace",
  APPEND: "memory_append",
  DELETE: "memory_delete",
  LIST: "memory_list",
} as const;

const MEMORY_FILE_EDIT_TOOLS: ReadonlySet<string> = new Set([
  MEMORY_FILE_TOOLS.WRITE,
  MEMORY_FILE_TOOLS.STR_REPLACE,
  MEMORY_FILE_TOOLS.APPEND,
]);

const MEMORY_ACTIONS = {
  CREATE: "create",
  EDIT: "edit",
  DELETE: "delete",
} as const;

const CLIPBOARD_ACTIONS = {
  READ: "read",
  WRITE: "write",
} as const;

function safeJsonParse(input: string): unknown {
  if (!input.trim()) return {};
  try {
    return JSON.parse(input);
  } catch {
    return {};
  }
}

function toJsonString(value: unknown): string {
  return JSON.stringify(value ?? {}, null, 2);
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

function getStringField(data: unknown, key: string): string | undefined {
  if (!isRecord(data)) return undefined;
  const value = data[key];
  return typeof value === "string" ? value : undefined;
}

function getArrayField(data: unknown, key: string): unknown[] {
  if (!isRecord(data)) return [];
  const value = data[key];
  return Array.isArray(value) ? value : [];
}

function isSubagentToolName(toolName: string): boolean {
  return toolName === TOOL_NAMES.SUBAGENT;
}

function getAcpToolIcon(toolName: string, acp: AcpToolMetadata | null) {
  if (toolName === TOOL_NAMES.ACP_ASK_QUESTION) return MessageCircleQuestion;
  switch (typeof acp?.kind === "string" ? acp.kind : "") {
    case "execute":
      return Terminal;
    case "edit":
    case "delete":
    case "move":
      return FilePen;
    case "read":
      return FileText;
    case "search":
      return Search;
    case "fetch":
      return Globe;
    case "plan":
      return ListTodo;
    default:
      return Wrench;
  }
}

function getToolIcon(toolName: string, action?: string) {
  if (toolName === MEMORY_FILE_TOOLS.READ || toolName === MEMORY_FILE_TOOLS.LIST) return BookOpen;
  if (toolName === MEMORY_FILE_TOOLS.DELETE) return BookX;
  if (MEMORY_FILE_EDIT_TOOLS.has(toolName)) return BookHeart;

  if (toolName === TOOL_NAMES.MEMORY) {
    if (action === MEMORY_ACTIONS.CREATE || action === MEMORY_ACTIONS.EDIT) {
      return BookHeart;
    }
    if (action === MEMORY_ACTIONS.DELETE) {
      return BookX;
    }
    return Wrench;
  }

  if (toolName === TOOL_NAMES.SEARCH_WEB) return Search;
  if (toolName === TOOL_NAMES.SCRAPE_WEB) return Globe;
  if (toolName === TOOL_NAMES.GET_TIME_INFO) return Clock3;

  if (toolName === TOOL_NAMES.CLIPBOARD) {
    if (action === CLIPBOARD_ACTIONS.WRITE) return ClipboardPaste;
    return Clipboard;
  }

  if (toolName === TOOL_NAMES.ASK_USER) return MessageCircleQuestion;
  if (toolName === TOOL_NAMES.SUBAGENT) return Bot;
  if (toolName === TOOL_NAMES.WRITE_FILE) return FilePlus;
  if (
    toolName === "workspace_shell" ||
    toolName === "workspace_shell_output" ||
    toolName === "workspace_shell_kill"
  ) {
    return Terminal;
  }

  return Wrench;
}

const SHELL_TITLE_MAX_CHARS = 40;

function isWorkspaceShellTool(tool: UIToolPart): boolean {
  const issuedIdentity = isRecord(tool.metadata) ? tool.metadata.workspaceToolIdentity : undefined;
  const stableId = isRecord(issuedIdentity) && typeof issuedIdentity.stableId === "string"
    ? issuedIdentity.stableId
    : undefined;
  const implId = isRecord(issuedIdentity) && typeof issuedIdentity.implementationId === "string"
    ? issuedIdentity.implementationId
    : undefined;
  return (
    tool.toolName === "workspace_shell" ||
    tool.localBinding?.identity.implementationId === "workspace_shell" ||
    stableId === "workspace_shell" ||
    implId === "extra_freehand_shell"
  );
}

const WORKSPACE_AND_SUBAGENT_TOOL_NAMES = new Set([
  "workspace_list_files",
  "workspace_search",
  "workspace_read_file",
  "workspace_write_file",
  "workspace_edit_file",
  "workspace_shell",
  "workspace_shell_output",
  "workspace_shell_kill",
  "bash",
  "freehand_bash",
  "codemode",
  "subagent",
]);

function isRoutedWorkspaceLabel(label: string): boolean {
  const idx = label.lastIndexOf("#");
  if (idx <= 0) return false;
  const suffix = label.slice(idx + 1);
  return suffix.length >= 6 && /^[0-9a-fA-F-]+$/.test(suffix);
}

function extractWorkspaceDisplayName(label: string): string {
  if (!isRoutedWorkspaceLabel(label)) return label.trim();
  const idx = label.lastIndexOf("#");
  return label.slice(0, idx).trim() || label.trim();
}

function getMultiWorkspaceName(tool: UIToolPart, args: unknown): string | undefined {
  const metaLabel =
    isRecord(tool.metadata) && typeof tool.metadata.workspaceToolLabel === "string"
      ? tool.metadata.workspaceToolLabel.trim()
      : "";
  if (metaLabel) {
    const name = extractWorkspaceDisplayName(metaLabel);
    return name || undefined;
  }
  const hasWorkspaceIdentity =
    (isRecord(tool.metadata) && isRecord(tool.metadata.workspaceToolIdentity)) ||
    Boolean(tool.localBinding?.identity);
  const isWorkspaceOrSubagent =
    hasWorkspaceIdentity || WORKSPACE_AND_SUBAGENT_TOOL_NAMES.has(tool.toolName);
  if (!isWorkspaceOrSubagent) return undefined;
  const argLabel = getStringField(args, "workspace")?.trim() ?? "";
  if (!argLabel || !isRoutedWorkspaceLabel(argLabel)) return undefined;
  const name = extractWorkspaceDisplayName(argLabel);
  return name || undefined;
}

function withWorkspacePrefix(text: string, workspaceName?: string): string {
  return workspaceName ? `${workspaceName} · ${text}` : text;
}

function getShellDescription(isWorkspaceShell: boolean, args: unknown): string | undefined {
  if (!isWorkspaceShell) return undefined;
  const raw = getStringField(args, "description")?.replace(/[\r\n]+/g, " ").trim();
  return raw ? raw : undefined;
}

function getToolTitle(
  toolName: string,
  args: unknown,
  t: TFunction,
  isWorkspaceShell = toolName === "workspace_shell",
): string {
  const action = getStringField(args, "action");

  if (toolName === MEMORY_FILE_TOOLS.READ) return t("tool_part.memory_read");
  if (toolName === MEMORY_FILE_TOOLS.LIST) return t("tool_part.memory_list");
  if (toolName === MEMORY_FILE_TOOLS.DELETE) return t("tool_part.memory_delete");
  if (toolName === MEMORY_FILE_TOOLS.WRITE && getStringField(args, "if_version") === "new") {
    return t("tool_part.memory_create");
  }
  if (MEMORY_FILE_EDIT_TOOLS.has(toolName)) return t("tool_part.memory_edit");

  if (toolName === TOOL_NAMES.MEMORY) {
    if (action === MEMORY_ACTIONS.CREATE) return t("tool_part.memory_create");
    if (action === MEMORY_ACTIONS.EDIT) return t("tool_part.memory_edit");
    if (action === MEMORY_ACTIONS.DELETE) return t("tool_part.memory_delete");
  }

  if (toolName === TOOL_NAMES.SEARCH_WEB) {
    const query = getStringField(args, "query") ?? "";
    return query ? t("tool_part.search_web_with_query", { query }) : t("tool_part.search_web");
  }

  if (toolName === TOOL_NAMES.SCRAPE_WEB) return t("tool_part.scrape_web");
  if (toolName === TOOL_NAMES.GET_TIME_INFO) return t("tool_part.get_time_info");
  if (isWorkspaceShell) {
    const description = getShellDescription(true, args);
    if (description) return description;
    const command = getStringField(args, "command")?.replace(/[\r\n]+/g, " ").trim();
    if (command) {
      return command.length > SHELL_TITLE_MAX_CHARS
        ? `${command.slice(0, SHELL_TITLE_MAX_CHARS)}…`
        : command;
    }
    return t("tool_part.command");
  }
  switch (toolName) {
    case "text_to_speech":
    case "recent_chats":
    case "conversation_search":
    case "get_screen_time":
    case "calendar_query":
    case "calendar_create":
    case "workspace_list_files":
    case "workspace_search":
    case "workspace_read_file":
    case "workspace_edit_file":
    case "workspace_shell_output":
    case "workspace_shell_kill":
    case "use_skill":
    case "chart_display":
    case "eval_javascript":
    case "invoke_specialist":
    case "dispatch_specialist":
    case "companion_request":
    case "board_request":
    case "board_dispatch":
      return t(`tool_part.builtin.${toolName}`);
  }
  if (toolName === "creator_list_objects") return t("configuration.list_title");
  if (toolName === "creator_describe") return t("configuration.describe_title");
  if (toolName === "creator_preview_change") return t("configuration.apply_title");
  if (toolName === "creator_get_change_status") return t("configuration.status_title");
  if (toolName === "creator_propose_undo") return t("configuration.undo");
  if (toolName === "creator_read_object") return t("configuration.read_title");
  if (toolName === "creator_test_provider") return t("configuration.test_title");

  if (toolName === TOOL_NAMES.CLIPBOARD) {
    if (action === CLIPBOARD_ACTIONS.READ) return t("tool_part.clipboard_read");
    if (action === CLIPBOARD_ACTIONS.WRITE) return t("tool_part.clipboard_write");
  }

  if (toolName === TOOL_NAMES.ASK_USER) return t("tool_part.ask_user_title");
  if (toolName === TOOL_NAMES.SUBAGENT) {
    const title = getStringField(args, "description") ?? getStringField(args, "prompt") ?? "";
    return title ? t("tool_part.subagent_with_title", { title }) : t("tool_part.subagent");
  }

  if (toolName === TOOL_NAMES.WRITE_FILE) {
    const path = getStringField(args, "path");
    return path ? t("tool_part.write_file", { path }) : t("tool_part.write_file_default");
  }

  return t("tool_part.tool_call_with_name", { toolName });
}

/** Opens the context view of the current chat, where the working copy can be undone or dropped. */
export const OpenWorkingCopyContext = React.createContext<(() => void) | undefined>(undefined);

export interface ContextDisplayToggleValue {
  following?: boolean;
  hasChanges: boolean;
  showOriginal: boolean;
  toggleShowOriginal: () => void;
}

/** Shared transient toggle ("显示原文 / 显示整理后") for the active conversation visit. */
export const ContextDisplayToggleContext = React.createContext<ContextDisplayToggleValue | undefined>(undefined);

function getContextEditReason(output: unknown, metadata: Record<string, unknown> | null | undefined) {
  return getStringField(metadata?.freehand_dropped_edit, "detail") || getStringField(output, "error");
}

function ContextEditDetail({ output, reason }: { output: unknown; reason?: string }) {
  const { t } = useTranslation("message");
  const open = React.useContext(OpenWorkingCopyContext);
  const contextToggle = React.useContext(ContextDisplayToggleContext);
  if (reason) {
    return (
      <p className="select-text text-xs text-muted-foreground wrap-anywhere">
        {t("tool_part.context_edit_reason", { reason, interpolation: { escapeValue: false } })}
      </p>
    );
  }
  if (!isRecord(output)) return null;
  const following = Boolean(contextToggle?.hasChanges);
  return (
    <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
      <span className="tabular-nums">
        {t(following ? "tool_part.context_edit_tokens_following" : "tool_part.context_edit_tokens", {
          before: Number(output.estimated_tokens_before).toLocaleString(),
          after: Number(output.estimated_tokens_after).toLocaleString(),
        })}
      </span>
      <div className="flex flex-wrap items-center gap-1.5">
        {following && contextToggle && (
          <Button
            type="button"
            size="xs"
            variant="outline"
            data-testid="context-edit-toggle-original"
            onClick={(event) => {
              event.stopPropagation();
              contextToggle.toggleShowOriginal();
            }}
          >
            {t(
              contextToggle.showOriginal
                ? "context_display.show_organized"
                : "context_display.show_original",
            )}
          </Button>
        )}
        {open && (
          <Button type="button" size="xs" variant="outline" onClick={(event) => { event.stopPropagation(); open(); }}>
            {t("tool_part.context_edit_open")}
          </Button>
        )}
      </div>
    </div>
  );
}

/** The model API can still reject an edit after the tool reported it as loaded. */
function getContextEditTitle(output: unknown, metadata: Record<string, unknown> | null | undefined, t: TFunction) {
  const status = getStringField(output, "status");
  if (!status) return t("tool_part.builtin.manage_context");
  if (status === "unchanged") return t("tool_part.builtin.manage_context_unchanged");
  if (status !== "loaded" || !isRecord(output) || metadata?.freehand_dropped_edit) {
    return t("tool_part.builtin.manage_context_failed");
  }
  return t("tool_part.builtin.manage_context_loaded", { before: output.messages_before, after: output.messages_after });
}

const FILE_SUMMARY_MAX_LINES = 10;
const ACP_SUMMARY_MAX_LINES = 8;
const WRITING_OPERATIONS: ReadonlySet<string> = new Set(["write", "create", "edit", "append"]);

interface ToolReviewMeta {
  operation: string;
  recipient?: string;
  tool?: string;
  path?: string;
  scope?: string;
  count?: number;
  diff?: string;
  excerpt: boolean;
  decisionId?: string;
  refreshed: boolean;
  verified: boolean;
  changeId?: string;
  runInBackground?: boolean;
}

interface ToolChangeResult {
  status: string;
  diff?: string | null;
  path?: string | null;
}

function parseToolReview(tool: UIToolPart): ToolReviewMeta | null {
  if (!isRecord(tool.metadata)) return null;
  const raw = tool.metadata.agy_approval;
  if (!isRecord(raw) || typeof raw.operation !== "string" || !raw.operation) return null;
  return {
    operation: raw.operation,
    recipient: typeof raw.recipient === "string" && raw.recipient ? raw.recipient : undefined,
    tool: typeof raw.tool === "string" && raw.tool ? raw.tool : undefined,
    path: typeof raw.path === "string" && raw.path ? raw.path : undefined,
    scope: typeof raw.scope === "string" && raw.scope ? raw.scope : undefined,
    count: typeof raw.count === "number" ? raw.count : undefined,
    diff: typeof raw.diff === "string" && raw.diff.trim() ? raw.diff : undefined,
    excerpt: raw.excerpt === true,
    decisionId: typeof raw.decisionId === "string" && raw.decisionId ? raw.decisionId : undefined,
    refreshed: raw.refreshed === true,
    verified: raw.verified === true,
    changeId: typeof raw.changeId === "string" && raw.changeId ? raw.changeId : undefined,
    runInBackground: raw.runInBackground === true,
  };
}

function toolReviewTitle(review: ToolReviewMeta, t: TFunction): string | null {
  const file = review.path?.replace(/\/+$/, "").split("/").pop() || review.path;
  switch (review.operation) {
    case "edit":
      if (!file) return null;
      return review.count != null && review.count > 0
        ? t("tool_part.agy_approval.title_edit_count", { file, count: review.count })
        : t("tool_part.agy_approval.title_edit_search", { file });
    case "create":
      return file ? t("tool_part.agy_approval.title_create", { file }) : null;
    case "write":
      return file ? t("tool_part.agy_approval.title_write", { file }) : null;
    case "append":
      return file ? t("tool_part.agy_approval.title_append", { file }) : null;
    case "read":
      return file ? t("tool_part.agy_approval.title_read", { file }) : null;
    case "mcp":
      return review.tool ? t("tool_part.agy_approval.title_mcp", { tool: review.tool }) : null;
    default:
      return null;
  }
}

function ToolReviewMetaBlock({
  review,
  isPending,
  showPath = true,
}: {
  review: ToolReviewMeta;
  isPending: boolean;
  showPath?: boolean;
}) {
  const { t } = useTranslation("message");
  return (
    <div className="space-y-0.5 text-xs select-text wrap-anywhere">
      {review.runInBackground && (
        <div className="font-medium text-primary">
          {t("tool_part.agy_approval.run_in_background")}
        </div>
      )}
      {review.operation === "stop_background" && (
        <div className="font-medium text-primary">
          {t("tool_part.agy_approval.stop_background")}
        </div>
      )}
      {isPending && review.refreshed && (
        <div className="font-medium text-destructive">
          {t("tool_part.agy_approval.target_changed")}
        </div>
      )}
      {review.recipient && (
        <div className="text-muted-foreground">
          {t("tool_part.agy_approval.recipient", { recipient: review.recipient })}
        </div>
      )}
      {showPath && review.path && (
        <div className="font-mono text-muted-foreground">
          {t("tool_part.agy_approval.path", { path: review.path })}
        </div>
      )}
      {review.scope && (
        <div className="text-muted-foreground">
          {t("tool_part.agy_approval.scope_dir", { scope: review.scope })}
        </div>
      )}
      {isPending && (
        <div className="text-primary">
          {t("tool_part.agy_approval.scope_once")}
        </div>
      )}
    </div>
  );
}

function ToolReviewChangeSection({
  review,
  result,
  busy,
  attempted,
  showExternalDiff,
  onToggleExternalDiff,
  onUndo,
  onSaveCopy,
  full,
}: {
  review: ToolReviewMeta;
  result: ToolChangeResult | null;
  busy: boolean;
  attempted: boolean;
  showExternalDiff: boolean;
  onToggleExternalDiff: () => void;
  onUndo: () => void;
  onSaveCopy: () => void;
  full: boolean;
}) {
  const { t } = useTranslation("message");
  return (
    <div className="space-y-1.5 pt-0.5 text-xs" onClick={(e) => e.stopPropagation()}>
      <div className={review.verified ? "text-primary" : "text-muted-foreground"}>
        {review.verified
          ? t("tool_part.agy_approval.verified")
          : t("tool_part.agy_approval.unverified")}
      </div>
      {result?.status === "ready" && (
        <div>
          <Button type="button" size="sm" variant="outline" disabled={busy} onClick={onUndo}>
            {t("tool_part.agy_approval.undo")}
          </Button>
        </div>
      )}
      {result?.status === "changed" && (
        <div className="space-y-1.5">
          <div className="text-destructive">
            {t("tool_part.agy_approval.external_changed")}
          </div>
          <div className="flex flex-wrap items-center gap-2">
            {result.diff ? (
              <Button type="button" size="sm" variant="ghost" onClick={onToggleExternalDiff}>
                {showExternalDiff
                  ? t("tool_part.agy_approval.hide_diff")
                  : t("tool_part.agy_approval.view_diff")}
              </Button>
            ) : null}
            <Button type="button" size="sm" variant="outline" disabled={busy} onClick={onSaveCopy}>
              {t("tool_part.agy_approval.save_copy")}
            </Button>
          </div>
          {showExternalDiff && result.diff ? (
            <AcpDiffView
              diffs={[{ path: review.path ?? "", diff: result.diff }]}
              maxLines={full ? undefined : 12}
            />
          ) : null}
        </div>
      )}
      {result?.status === "undone" && (
        <div className="text-primary">{t("tool_part.agy_approval.undone")}</div>
      )}
      {result?.status === "copied" && (
        <div className="text-primary select-text wrap-anywhere">
          {t("tool_part.agy_approval.copied", { path: result.path ?? "" })}
        </div>
      )}
      {result?.status === "unknown" && (
        <div className="text-destructive">{t("tool_part.agy_approval.change_unknown")}</div>
      )}
      {result?.status === "unavailable" && attempted && (
        <div className="text-muted-foreground">{t("tool_part.agy_approval.undo_unavailable")}</div>
      )}
    </div>
  );
}

function AcpDiffView({ diffs, maxLines }: { diffs: ParsedAcpDiff[]; maxLines?: number }) {
  const { t } = useTranslation("message");
  const allLines = React.useMemo(
    () => diffs.flatMap((entry) => entry.diff.split("\n")),
    [diffs],
  );
  const shownLines = maxLines !== undefined ? allLines.slice(0, maxLines) : allLines;
  const hiddenCount = allLines.length - shownLines.length;

  return (
    <div
      data-acp-diff
      className="overflow-x-auto rounded-md border bg-muted/30 py-1.5 font-mono text-[11px] leading-4"
    >
      {shownLines.map((line, index) => {
        const lineClass =
          line.startsWith("---") || line.startsWith("+++")
            ? "font-medium text-muted-foreground"
            : line.startsWith("@@")
              ? "bg-primary/5 text-primary"
              : line.startsWith("+")
                ? "bg-emerald-500/12 text-emerald-700 dark:text-emerald-400"
                : line.startsWith("-")
                  ? "bg-red-500/12 text-red-700 dark:text-red-400"
                  : "text-foreground/85";
        return (
          <div key={index} className={`whitespace-pre px-2.5 ${lineClass}`}>
            {line.length > 0 ? line : " "}
          </div>
        );
      })}
      {hiddenCount > 0 ? (
        <div className="px-2.5 pt-1 text-muted-foreground">
          {t("tool_part.acp_diff_more_lines", { count: hiddenCount })}
        </div>
      ) : null}
    </div>
  );
}

/** Head of the file being written; while the model is still writing the arguments, its newest lines and a running count. */
function FileContentSummary({ text, streaming }: { text: string; streaming: boolean }) {
  const { t } = useTranslation("message");
  const lines = text.split("\n");
  const shown = streaming ? lines.slice(-FILE_SUMMARY_MAX_LINES) : lines.slice(0, FILE_SUMMARY_MAX_LINES);
  return (
    <>
      {streaming && (
        <div className="text-muted-foreground text-xs">
          {t("tool_part.streaming_chars", { count: text.length })}
        </div>
      )}
      <pre className="max-h-48 overflow-hidden whitespace-pre-wrap break-words rounded-md border bg-muted/30 p-2 font-mono text-xs">
        {shown.join("\n")}
      </pre>
    </>
  );
}

function JsonBlock({ value }: { value: unknown }) {
  return (
    <pre className="max-h-64 overflow-auto rounded-md border bg-muted/30 p-3 text-xs">
      {toJsonString(value)}
    </pre>
  );
}

function SearchWebPreview({ args, content }: { args: unknown; content: unknown }) {
  const { t } = useTranslation("message");
  const query = getStringField(args, "query") ?? "";
  const answer = getStringField(content, "answer");
  const items = getArrayField(content, "items");

  return (
    <div className="space-y-3">
      <div className="text-sm">
        {t("tool_part.search_query_label", { query: query || t("tool_part.empty") })}
      </div>
      {answer && (
        <div className="rounded-lg border bg-primary/5 p-3">
          <Markdown content={answer} className="text-sm" />
        </div>
      )}

      {items.length > 0 ? (
        <div className="space-y-2">
          {items.map((item, index) => {
            if (!item || typeof item !== "object" || Array.isArray(item)) {
              return null;
            }

            const record = item as Record<string, unknown>;
            const url = typeof record.url === "string" ? record.url : "";
            const title = typeof record.title === "string" ? record.title : "";
            const text = typeof record.text === "string" ? record.text : "";

            if (!url) return null;

            return (
              <a
                key={`${url}-${index}`}
                className="block rounded-lg border border-muted bg-card p-3 hover:bg-muted/40"
                href={url}
                rel="noreferrer"
                target="_blank"
              >
                <div className="line-clamp-1 font-medium text-sm">{title || url}</div>
                {text && (
                  <div className="mt-1 line-clamp-3 text-muted-foreground text-xs">{text}</div>
                )}
                <div className="mt-2 line-clamp-1 text-primary text-xs">{url}</div>
              </a>
            );
          })}
        </div>
      ) : (
        <JsonBlock value={content} />
      )}
    </div>
  );
}

const SUBAGENT_LOG_POLL_MS = 800;

function useSubagentStatusText(status: string | undefined): string | undefined {
  const { t } = useTranslation("message");
  if (!status) return undefined;
  const key = `tool_part.subagent_statuses.${status}`;
  const translated = t(key);
  return translated === key ? status : translated;
}

/** Run time of one tool call, ticking while it runs. Nothing for untimed calls or sub-100 ms runs. */
function ToolDuration({ tool, loading }: { tool: UIToolPart; loading: boolean }) {
  const running = loading && !!tool.startedAt && !tool.finishedAt;
  const [now, setNow] = React.useState(() => serverNow());

  React.useEffect(() => {
    setNow(serverNow());
    if (!running) return;
    const timer = window.setInterval(() => setNow(serverNow()), 100);
    return () => window.clearInterval(timer);
  }, [running]);

  const ms = toolDurationMs(tool, now, running);
  if (ms === null || ms < TOOL_DURATION_MIN_MS) return null;
  return (
    <span className="text-muted-foreground text-xs tabular-nums" data-tool-duration>
      {formatToolDuration(ms)}
    </span>
  );
}

/** Live ticking elapsed seconds — mounted only for subagent steps (never on generic tools). */
function useSubagentNow(meta: SubagentMetadata | undefined, enabled: boolean): number {
  const [now, setNow] = React.useState(() => Date.now());
  const running =
    enabled &&
    meta?.status === "running" &&
    meta.startedAtEpochMs !== undefined &&
    meta.completedAtEpochMs === undefined;

  React.useEffect(() => {
    setNow(Date.now());
    if (!running) return;
    const timer = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, [running]);

  return now;
}

function SubagentStatsLine({
  meta,
  now,
  running,
  className,
}: {
  meta: SubagentMetadata | undefined;
  now: number;
  running: boolean;
  className?: string;
}) {
  const { t } = useTranslation("message");
  const model = meta?.modelId ?? "—";
  const steps =
    meta?.stepCount !== undefined ? t("tool_part.subagent_steps", { count: meta.stepCount }) : "—";
  const elapsed = formatElapsedSeconds(subagentElapsedMs(meta, now, running));
  const tokens = formatTokenCount(meta?.totalTokens);
  return <span className={className}>{[model, steps, elapsed, tokens].join(" · ")}</span>;
}

/** Card label: `任务名 · 模型id · 步数 · x s · xx k tok`. Title truncates, stats stay. */
function SubagentLabel({
  meta,
  title,
  running,
}: {
  meta: SubagentMetadata | undefined;
  title: string;
  running: boolean;
}) {
  const now = useSubagentNow(meta, running);
  return (
    <span className="text-sm [overflow-wrap:anywhere]">
      {meta?.presetName || meta?.presetKey ? (
        <span data-subagent-role className="mr-2 rounded border px-1 text-xs font-normal text-muted-foreground" title={meta.presetKey}>
          {meta.presetName || meta.presetKey}
        </span>
      ) : null}
      <span className="font-medium text-foreground" title={title}>
        {title.length > 28 ? `${title.slice(0, 28)}…` : title}
      </span>
      <span className="font-normal text-muted-foreground text-xs">
        {" · "}
        <SubagentStatsLine meta={meta} now={now} running={running} />
      </span>
    </span>
  );
}

function SubagentSummary({
  args,
  meta,
  running,
}: {
  args: unknown;
  meta: SubagentMetadata | undefined;
  running: boolean;
}) {
  const { t } = useTranslation("message");
  const status = useSubagentStatusText(
    !running && meta?.status === "running" ? "interrupted" : meta?.status,
  );
  const summary = meta?.summary ?? getStringField(args, "prompt") ?? "";
  return (
    <div className="space-y-1">
      {status || running ? (
        <div className="text-muted-foreground text-xs">
          {status
            ? t("tool_part.subagent_status", { status })
            : t("tool_part.subagent_status", {
                status: t("tool_part.subagent_statuses.running"),
              })}
        </div>
      ) : null}
      {summary ? <div className="line-clamp-3 text-muted-foreground text-xs">{summary}</div> : null}
      {meta?.truncated === true ? (
        <div className="text-muted-foreground text-xs">{t("tool_part.subagent_truncated")}</div>
      ) : null}
      {meta?.error ? (
        <div className="line-clamp-2 text-destructive text-xs">{meta.error}</div>
      ) : null}
    </div>
  );
}

interface SubagentLogState {
  path?: string;
  log: SubagentRunLog | null;
  /** A fetch/parse was attempted and produced no usable log. */
  failed: boolean;
}

/**
 * Fetches the persisted run log only while the drawer is open. Polls while the
 * log itself reports `running` (backend rewrites it ~every 400 ms), refreshes
 * once more after terminal state, and never clears an already-loaded log on
 * transient fetch failures.
 */
function useSubagentLog(
  logPath: string | undefined,
  enabled: boolean,
  running: boolean,
  completedAt: number | undefined,
): SubagentLogState {
  const [state, setState] = React.useState<SubagentLogState>({ log: null, failed: false });

  React.useEffect(() => {
    if (!enabled) return;
    if (!logPath || !isSubagentLogPath(logPath)) {
      setState({ path: logPath, log: null, failed: true });
      return;
    }
    const url = resolveSubagentLogUrl(logPath);
    if (!url) return;

    let disposed = false;
    let controller: AbortController | null = null;
    let timer: number | undefined;

    const load = async () => {
      controller?.abort();
      const current = new AbortController();
      controller = current;
      let scheduleNext = running;
      const failed = () =>
        setState((prev) => ({
          path: logPath,
          log: prev.path === logPath ? prev.log : null,
          failed: true,
        }));
      try {
        const response = await fetch(url, { signal: current.signal, cache: "no-store" });
        if (response.ok) {
          const parsed = parseSubagentRunLog(await response.json());
          if (!disposed && parsed) {
            setState({ path: logPath, log: parsed, failed: false });
            scheduleNext = running && (!parsed.status || isSubagentRunningStatus(parsed.status));
          } else if (!disposed) {
            failed();
          }
        } else if (!disposed) {
          failed();
        }
      } catch {
        if (!disposed) failed();
      }
      if (!disposed && scheduleNext) {
        timer = window.setTimeout(() => void load(), SUBAGENT_LOG_POLL_MS);
      }
    };

    void load();
    return () => {
      disposed = true;
      controller?.abort();
      if (timer !== undefined) window.clearTimeout(timer);
    };
  }, [logPath, enabled, running, completedAt]);

  return state.path === logPath ? state : { path: logPath, log: null, failed: false };
}

function CollapsibleSection({
  label,
  defaultOpen = false,
  children,
}: {
  label: React.ReactNode;
  defaultOpen?: boolean;
  children: React.ReactNode;
}) {
  const [expanded, setExpanded] = React.useState(defaultOpen);
  return (
    <details
      open={expanded}
      onToggle={(event) => setExpanded(event.currentTarget.open)}
      className="group rounded-md border bg-muted/20 text-xs"
    >
      <summary className="flex cursor-pointer list-none items-center gap-1 px-2 py-1.5 font-medium text-muted-foreground [&::-webkit-details-marker]:hidden">
        <ChevronRight className="h-3 w-3 transition-transform group-open:rotate-90" />
        {label}
      </summary>
      {expanded && <div className="border-t px-2 py-2">{children}</div>}
    </details>
  );
}

function JsonOrTextBlock({ text }: { text: string }) {
  const trimmed = text.trim();
  if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
    try {
      return <JsonBlock value={JSON.parse(trimmed)} />;
    } catch {
      // fall through to plain text
    }
  }
  return (
    <pre className="max-h-64 overflow-auto rounded-md border bg-muted/30 p-3 text-xs whitespace-pre-wrap break-words">
      {text}
    </pre>
  );
}

/** One tool call inside the subagent transcript — grouped input/output, collapsed by default. */
function SubagentToolEntry({ part }: { part: Extract<UIMessagePart, { type: "tool" }> }) {
  const outputText = part.output
    .filter((output): output is UITextPart => output.type === "text")
    .map((output) => output.text)
    .join("\n");
  const mediaOutputs = part.output.filter(
    (output) => output.type === "image" || output.type === "video" || output.type === "audio",
  );
  return (
    <SubagentToolCall name={part.toolName} input={part.input} output={outputText}>
      {mediaOutputs.length > 0 && (
        <div className="flex flex-wrap gap-1">
          {mediaOutputs.map((output, index) =>
            output.type === "image" ? (
              <img
                key={index}
                alt=""
                className="h-16 w-auto rounded border border-muted object-contain"
                src={resolveFileUrl(output.url)}
              />
            ) : (
              <span
                key={index}
                className="inline-flex items-center rounded border border-muted bg-muted/30 px-2 py-1 text-muted-foreground"
              >
                {output.type}
              </span>
            ),
          )}
        </div>
      )}
    </SubagentToolCall>
  );
}

export function SubagentToolCall({ name, input, output, children, defaultOpen }: {
  name?: string;
  input?: string;
  output?: string;
  children?: React.ReactNode;
  defaultOpen?: boolean;
}) {
  const { t } = useTranslation("message");
  return (
    <CollapsibleSection label={name || t("tool_part.subagent_log_tool")} defaultOpen={defaultOpen}>
      <div className="space-y-2">
        {input !== undefined && <div>
          <div className="mb-1 text-muted-foreground">{t("tool_part.subagent_log_input")}</div>
          <JsonOrTextBlock text={input} />
        </div>}
        {output ? (
          <div>
            <div className="mb-1 text-muted-foreground">{t("tool_part.subagent_log_output")}</div>
            <JsonOrTextBlock text={output} />
          </div>
        ) : null}
        {children}
      </div>
    </CollapsibleSection>
  );
}

/** Renders a v2 `messages[]` UIMessage — Markdown text, collapsible reasoning + tool IO. */
function SubagentLogMessageView({ message }: { message: SubagentLogMessage }) {
  const { t } = useTranslation("message");
  const roleLabel =
    message.role === "user"
      ? t("tool_part.subagent_log_role_user")
      : message.role === "assistant"
        ? t("tool_part.subagent_log_role_assistant")
        : message.role;
  return (
    <div className="space-y-1.5">
      <div className="flex items-baseline gap-2">
        <span className="font-medium text-muted-foreground text-xs">{roleLabel}</span>
        {message.usage ? (
          <span className="text-muted-foreground/70 text-xs">
            {formatTokenCount(message.usage.totalTokens)}
          </span>
        ) : null}
      </div>
      {message.parts.map((part, index) => {
        switch (part.type) {
          case "text":
            return part.text.trim() ? (
              <Markdown key={index} content={part.text} className="text-sm" />
            ) : null;
          case "reasoning":
            return part.reasoning.trim() ? (
              <CollapsibleSection key={index} label={t("tool_part.subagent_log_reasoning")}>
                <div className="whitespace-pre-wrap break-words text-muted-foreground">
                  {part.reasoning}
                </div>
              </CollapsibleSection>
            ) : null;
          case "tool":
            return <SubagentToolEntry key={part.toolCallId || index} part={part} />;
          case "image":
            return (
              <img
                key={index}
                alt=""
                className="max-h-40 w-auto rounded border border-muted object-contain"
                src={resolveFileUrl(part.url)}
              />
            );
          default:
            return null;
        }
      })}
    </div>
  );
}

function SubagentTranscriptEntryView({ entry }: { entry: SubagentTranscriptEntry }) {
  const { t } = useTranslation("message");
  return (
    <div className="space-y-1.5">
      <div className="font-medium text-muted-foreground text-xs">{entry.role}</div>
      {entry.reasoning ? (
        <CollapsibleSection label={t("tool_part.subagent_log_reasoning")}>
          <div className="whitespace-pre-wrap break-words text-muted-foreground">
            {entry.reasoning}
          </div>
        </CollapsibleSection>
      ) : null}
      {entry.text.trim() ? <Markdown content={entry.text} className="text-sm" /> : null}
      {entry.tools.map((tool, index) => (
        <SubagentToolCall key={index} {...tool} />
      ))}
    </div>
  );
}

export function SubagentPreview({
  args,
  meta,
  open,
  running,
  outputContent,
}: {
  args: unknown;
  meta: SubagentMetadata | undefined;
  open: boolean;
  running: boolean;
  outputContent: unknown;
}) {
  const { t } = useTranslation("message");
  const { log, failed } = useSubagentLog(meta?.logPath, open, running, meta?.completedAtEpochMs);
  const detailMeta = mergeSubagentMetadata(meta, parseSubagentMetadata(log));
  const statusText = useSubagentStatusText(detailMeta?.status);
  const detailRunning = running && (!detailMeta?.status || detailMeta.status === "running");
  const now = useSubagentNow(detailMeta, open && detailRunning);

  const prompt = log?.prompt ?? getStringField(args, "prompt");
  const context = log?.context ?? getStringField(args, "context");
  const summary = log?.summary || meta?.summary;
  const tools = meta?.toolsUsed.length ? meta.toolsUsed : (log?.toolsUsed ?? []);
  const paths = meta?.editedPaths.length ? meta.editedPaths : (log?.editedPaths ?? []);

  return (
    <div className="space-y-4">
      {detailMeta?.presetName || detailMeta?.presetKey ? (
        <div data-subagent-role className="text-sm font-medium">
          {detailMeta.presetName || detailMeta.presetKey}
          {detailMeta.presetKey ? <span className="ml-2 font-mono text-xs text-muted-foreground">{detailMeta.presetKey}</span> : null}
          {detailMeta.presetRevision != null ? <span className="ml-2 text-xs text-muted-foreground">r{detailMeta.presetRevision}</span> : null}
        </div>
      ) : null}
      <SubagentStatsLine
        meta={detailMeta}
        now={now}
        running={detailRunning}
        className="block text-xs text-muted-foreground [overflow-wrap:anywhere]"
      />
      {prompt ? (
        <CollapsibleSection label={t("tool_part.subagent_task_label")}>
          <div className="text-sm whitespace-pre-wrap break-words">{prompt}</div>
        </CollapsibleSection>
      ) : null}

      {context ? (
        <CollapsibleSection label={t("tool_part.subagent_context_label")}>
          <div className="whitespace-pre-wrap break-words text-muted-foreground">{context}</div>
        </CollapsibleSection>
      ) : null}

      {statusText || detailMeta?.error ? (
        <div className="text-sm">
          {statusText ? t("tool_part.subagent_status", { status: statusText }) : null}
          {detailMeta?.error ? (
            <div className="text-destructive text-xs">{detailMeta.error}</div>
          ) : null}
        </div>
      ) : null}

      {summary ? (
        <div>
          <div className="mb-1 text-muted-foreground text-xs">
            {t("tool_part.subagent_report_label")}
          </div>
          <Markdown content={summary} className="text-sm" />
          {meta?.truncated === true ? (
            <div className="mt-1 text-muted-foreground text-xs">
              {t("tool_part.subagent_truncated")}
            </div>
          ) : null}
        </div>
      ) : null}

      {tools.length > 0 ? (
        <div className="text-xs">
          {t("tool_part.subagent_tools")}: {tools.join(", ")}
        </div>
      ) : null}
      {paths.length > 0 ? (
        <div className="text-xs break-all">
          {t("tool_part.subagent_paths")}: {paths.join(", ")}
        </div>
      ) : null}

      {log && log.messages.length > 0 ? (
        <div className="space-y-3">
          <div className="text-muted-foreground text-xs">{t("tool_part.subagent_log")}</div>
          {log.messages
            .filter((message) => message.role.toLowerCase() !== "user")
            .map((message, index) =>
              message.role.toLowerCase() === "system" ? (
                <CollapsibleSection key={index} label={message.role}>
                  <SubagentLogMessageView message={message} />
                </CollapsibleSection>
              ) : (
                <SubagentLogMessageView key={index} message={message} />
              ),
            )}
        </div>
      ) : log && log.transcript.length > 0 ? (
        <div className="space-y-3">
          <div className="text-muted-foreground text-xs">{t("tool_part.subagent_log")}</div>
          {log.transcript
            .filter((entry) => entry.role.toLowerCase() !== "user")
            .map((entry, index) => (
              <SubagentTranscriptEntryView key={index} entry={entry} />
            ))}
        </div>
      ) : (
        <div className="space-y-2">
          <div className="text-muted-foreground text-xs">
            {meta?.logPath
              ? failed
                ? t("tool_part.subagent_log_unavailable")
                : t("tool_part.subagent_log_loading")
              : t("tool_part.subagent_log_unavailable")}
          </div>
          {!meta?.logPath && outputContent !== undefined && outputContent !== null ? (
            <CollapsibleSection label={t("tool_part.result")}>
              <JsonBlock value={outputContent} />
            </CollapsibleSection>
          ) : null}
        </div>
      )}
    </div>
  );
}

function ScrapeWebPreview({ content }: { content: unknown }) {
  const urls = getArrayField(content, "urls");

  if (urls.length === 0) {
    return <JsonBlock value={content} />;
  }

  return (
    <div className="space-y-3">
      {urls.map((item, index) => {
        if (!item || typeof item !== "object" || Array.isArray(item)) {
          return null;
        }

        const record = item as Record<string, unknown>;
        const url = typeof record.url === "string" ? record.url : "";
        const text = typeof record.content === "string" ? record.content : "";

        return (
          <div key={`${url}-${index}`} className="space-y-2 rounded-lg border p-3">
            <div className="line-clamp-1 text-muted-foreground text-xs">{url}</div>
            <div className="rounded-md border bg-muted/20 p-2">
              <Markdown content={text} className="text-sm" />
            </div>
          </div>
        );
      })}
    </div>
  );
}

interface AskUserQuestion {
  id: string;
  question: string;
  options: string[];
  selectionType: "text" | "single" | "multi";
}

function parseAskUserQuestions(args: unknown): AskUserQuestion[] {
  try {
    const questions = getArrayField(args, "questions");
    return questions
      .map((q) => {
        if (!q || typeof q !== "object" || Array.isArray(q)) return null;
        const record = q as Record<string, unknown>;
        const id = typeof record.id === "string" ? record.id : "";
        const question = typeof record.question === "string" ? record.question : "";
        if (!id || !question) return null;
        const rawOptions = Array.isArray(record.options) ? record.options : [];
        const options = rawOptions.filter((o): o is string => typeof o === "string");
        const selectionType: AskUserQuestion["selectionType"] =
          record.selection_type === "single" || record.selection_type === "multi"
            ? record.selection_type
            : "text";
        return { id, question, options, selectionType } satisfies AskUserQuestion;
      })
      .filter((q): q is AskUserQuestion => q !== null);
  } catch {
    return [];
  }
}

export function AskUserToolPart({ tool, loading, conversationId, messageId, partIndex, onToolApproval, isFirst, isLast }: ToolPartProps) {
  const { t } = useTranslation("message");
  const [expanded, setExpanded] = React.useState(true);

  const questions = React.useMemo(() => parseAskUserQuestions(safeJsonParse(tool.input)), [tool.input]);
  // Some providers reuse or omit tool call IDs, including within a single reply.
  const draftKey = React.useMemo(() =>
    "ask-user:" + JSON.stringify([conversationId, messageId, partIndex, tool.toolCallId, questions]),
    [conversationId, messageId, partIndex, tool.toolCallId, questions]);
  const draft = useChatInputStore(state => state.drafts[draftKey]?.text);
  const answers = React.useMemo(() =>
    new Map<string, { text: string; selected: string[] }>(draft ? JSON.parse(draft) : []), [draft]);
  const [submittedAnswers, setSubmittedAnswers] = usePanelDraft<Record<string, string>>(draftKey);
  const submitting = submittedAnswers !== undefined;
  const submittingRef = React.useRef(false);
  const [copiedId, setCopiedId] = React.useState<string | null>(null);
  const copyTimer = React.useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  React.useEffect(() => () => clearTimeout(copyTimer.current), []);

  const copyDraft = async (id: string, value: string) => {
    try {
      await copyTextToClipboard(value);
      clearTimeout(copyTimer.current);
      setCopiedId(id);
      copyTimer.current = setTimeout(() => setCopiedId(prev => (prev === id ? null : prev)), 2000);
    } catch {
      toast.error(t("chat_message.copy_failed"));
    }
  };

  const isPending = tool.output.length === 0 && tool.approvalState.type === "pending";
  const isAnswered = tool.approvalState.type === "answered";

  const firstQuestion = questions[0]?.question ?? "...";
  const title =
    questions.length <= 1
      ? firstQuestion
      : t("tool_part.ask_user_questions_count", { count: questions.length });

  const setAnswer = (id: string, text: string, selected: string[]) => {
    const next = new Map(answers);
    if (text || selected.length) next.set(id, { text, selected });
    else next.delete(id);
    const store = useChatInputStore.getState();
    if (next.size) store.setText(draftKey, JSON.stringify([...next]));
    else store.clearDraft(draftKey);
  };

  const fields = questions.map(q => {
    const { text = "", selected = [] } = answers.get(q.id) ?? {};
    const multi = q.selectionType === "multi";
    const value = multi ? [...selected, ...(text.trim() ? [text] : [])].join(", ") : text;
    return { ...q, multi, text, selected, value };
  });
  const allAnswered = fields.length > 0 && fields.every(q => q.value.trim());

  const handleSubmit = async () => {
    if (!isPending || !onToolApproval || submittingRef.current || submitting || !allAnswered) return;
    const snapshot = Object.fromEntries(fields.map(q => [q.id, q.value]));
    const payload = JSON.stringify({ answers: snapshot });
    submittingRef.current = true;
    setSubmittedAnswers(snapshot);
    try {
      await onToolApproval(tool.toolCallId, true, "", payload, { messageId, partIndex });
    } finally {
      submittingRef.current = false;
      setSubmittedAnswers(undefined);
    }
  };
  const submitKey = useSubmitKey(handleSubmit);

  // Parse answered state for display
  const answeredValues = React.useMemo(() => {
    if (tool.approvalState.type !== "answered") return {};
    try {
      const parsed = JSON.parse(tool.approvalState.answer) as { answers?: Record<string, string> };
      return parsed.answers ?? {};
    } catch {
      return {};
    }
  }, [tool.approvalState]);

  // The approval callback also resolves on failures. Only the recorded answer confirms the draft.
  const recorded = isAnswered && allAnswered && fields.every(q => answeredValues[q.id] === q.value);
  React.useEffect(() => {
    const store = useChatInputStore.getState();
    if (recorded && store.drafts[draftKey]?.text === draft) store.clearDraft(draftKey);
  }, [recorded, draft, draftKey]);

  return (
    <ControlledChainOfThoughtStep
      expanded={expanded}
      onExpandedChange={setExpanded}
      isFirst={isFirst}
      isLast={isLast}
      icon={
        loading ? (
          <Loader2 className="h-4 w-4 animate-spin text-primary" />
        ) : (
          <MessageCircleQuestion className="h-4 w-4 text-primary" />
        )
      }
      label={<span className={`text-foreground text-sm font-medium whitespace-pre-wrap wrap-anywhere ${expanded ? "" : "line-clamp-2"}`}>{title}</span>}
    >
      <div className="space-y-3 w-full">
        {fields.map((q) => {
          const submittedValue = submittedAnswers?.[q.id];
          const hasUnsentDraftWhileSubmitting =
            submitting && submittedValue !== undefined && q.value.length > 0 && q.value !== submittedValue;
          return (
            <div key={q.id} className="space-y-1.5 wrap-anywhere">
              {fields.length > 1 && <div className="text-sm whitespace-pre-wrap text-foreground">{q.question}</div>}

              {isPending && onToolApproval ? (
                <>
                  {submitting && submittedValue !== undefined && (
                    <div
                      data-testid="ask-user-submitted-snapshot"
                      className="space-y-0.5 rounded-md border border-primary/20 bg-primary/5 px-2.5 py-1.5"
                    >
                      <div className="flex items-center gap-1.5 text-xs text-muted-foreground">
                        <Loader2 className="size-3 animate-spin" />
                        <span>{t("tool_part.ask_user_submit")}</span>
                      </div>
                      <div className="select-text text-sm whitespace-pre-wrap text-primary">{submittedValue}</div>
                    </div>
                  )}
                  {hasUnsentDraftWhileSubmitting && (
                    <div className="flex items-center justify-between gap-2 text-xs text-muted-foreground">
                      <span>{t("tool_part.ask_user_draft")}</span>
                      <Button
                        type="button"
                        size="xs"
                        variant="ghost"
                        onClick={() => void copyDraft(q.id, q.value)}
                      >
                        {copiedId === q.id ? <Check className="size-3" /> : <Clipboard className="size-3" />}
                        {t("common:appearance.copy")}
                      </Button>
                    </div>
                  )}
                  {q.options.length > 0 && (
                    <div className="flex flex-wrap items-center gap-1.5" role="group" aria-label={q.question}>
                      <span className="text-xs text-muted-foreground">
                        {t(q.multi ? "tool_part.ask_user_multi" : "tool_part.ask_user_single")}
                      </span>
                      {q.options.map((option) => {
                        const checked = q.multi ? q.selected.includes(option) : q.text === option;
                        const Indicator = q.multi ? (checked ? SquareCheck : Square) : (checked ? CircleDot : Circle);
                        return (
                          <button
                            key={option}
                            type="button"
                            aria-pressed={checked}
                            onClick={() => {
                              if (!q.multi) setAnswer(q.id, option, []);
                              else setAnswer(q.id, q.text, checked
                                ? q.selected.filter(value => value !== option)
                                : [...q.selected, option]);
                            }}
                            className="inline-flex max-w-full items-center gap-1.5 rounded-md border border-muted-foreground/30 px-2 py-1 text-left text-xs text-muted-foreground transition-colors hover:border-primary/50 aria-pressed:border-primary aria-pressed:bg-primary/10 aria-pressed:text-primary"
                          >
                            <Indicator aria-hidden className="size-3.5 shrink-0" />
                            {option}
                          </button>
                        );
                      })}
                    </div>
                  )}
                  <Input
                    aria-label={q.question}
                    value={q.text}
                    onChange={(e) => setAnswer(q.id, e.target.value, q.selected)}
                    placeholder={t(q.multi && q.options.length ? "tool_part.ask_user_note" : "tool_part.ask_user_input")}
                    className="text-sm"
                    {...submitKey}
                  />
                </>
              ) : isAnswered ? (
                <div className="text-sm whitespace-pre-wrap text-primary">{answeredValues[q.id] ?? ""}</div>
              ) : null}
              {!isPending && q.value && q.value !== answeredValues[q.id] && (
                <div className="space-y-1 text-xs text-muted-foreground">
                  <div className="flex items-center justify-between gap-2">
                    <span>{t("tool_part.ask_user_draft")}</span>
                    <Button
                      type="button"
                      size="xs"
                      variant="ghost"
                      onClick={() => void copyDraft(q.id, q.value)}
                    >
                      {copiedId === q.id ? <Check className="size-3" /> : <Clipboard className="size-3" />}
                      {t("common:appearance.copy")}
                    </Button>
                  </div>
                  <Textarea
                    readOnly
                    aria-label={t("tool_part.ask_user_draft")}
                    value={q.value}
                    onFocus={event => event.currentTarget.select()}
                    className="max-h-40 min-h-9 text-sm text-foreground"
                  />
                </div>
              )}
            </div>
          );
        })}

        {isPending && onToolApproval && (
          <div className="flex justify-end">
            <Button type="button" size="sm" variant="secondary" disabled={!allAnswered || submitting} onClick={handleSubmit}>
              {submitting ? <Loader2 className="size-3.5 animate-spin" /> : <Send className="size-3.5" />}
              {t("tool_part.ask_user_submit")}
            </Button>
          </div>
        )}
      </div>
    </ControlledChainOfThoughtStep>
  );
}

function ConfigurationRequest({ read, args, pending, submit }: {
  read: boolean;
  args: unknown;
  pending: boolean;
  submit: (approved: boolean, reason: string) => Promise<void>;
}) {
  const { t } = useTranslation("message");
  const id = getStringField(args, "id");
  const { data } = useQuery({
    queryKey: ["conversation-title", id],
    queryFn: ({ signal }) => api.get<{ title: string }>(`conversations/${encodeURIComponent(id!)}/title`, { signal }),
    enabled: read && !!id,
    retry: false,
  });
  const count = isRecord(args) ? Number(args.lastMessages) : 0;
  const providerId = getStringField(args, "providerId");
  const provider = useSettingsStore((state) => state.settings?.providers.find((item) => item.id === providerId));
  const model = getStringField(args, "model");
  const target = provider?.models.find((item) => item.id === model)?.modelId ?? model;
  return (
    <div className="select-text text-sm wrap-anywhere">
      {read ? t("configuration.read_scope", { name: data?.title || id, count }) : (
        <>
          {t("configuration.test_target", {
            provider: provider?.name || providerId, model: target || t("configuration.first_model"),
          })}
          <p className="max-h-36 overflow-auto whitespace-pre-wrap">{getStringField(args, "message")}</p>
        </>
      )}
      <div className="flex flex-wrap justify-end gap-2 pt-1">
        <Button type="button" variant="outline" disabled={pending} size="sm" onClick={() => void submit(false, "")}>
          {t(read ? "configuration.skip_read" : "configuration.skip_test")}
        </Button>
        <Button type="button" disabled={pending} size="sm" onClick={() => void submit(true, "")}>
          {read ? t("configuration.read", { count }) : t("configuration.test")}
        </Button>
      </div>
    </div>
  );
}

export function ToolPart({
  conversationId,
  messageId,
  partIndex,
  expectedWorkspace,
  onInsertDraft,
  waitReason,
  tool,
  loading = false,
  onToolApproval,
  isFirst,
  isLast,
  contextOutput,
  showOriginalContextOutput = false,
  onToggleOriginalContextOutput,
}: ToolPartProps) {
  const { t } = useTranslation("message");
  const isMobile = useIsMobile();
  const [expanded, setExpanded] = React.useState(true);
  const [drawerOpen, setDrawerOpen] = React.useState(false);
  const [codemodeTab, setCodemodeTab] = React.useState<CodemodeDrawerTab>("steps");
  const [submittingApproval, setSubmittingApproval] = React.useState(false);
  const [submittedDecision, setSubmittedDecision] = React.useState<string>();
  const [inlineDenyOpen, setInlineDenyOpen] = React.useState(false);
  const [inlineDenyReason, setInlineDenyReason] = React.useState("");
  const [changeResult, setChangeResult] = React.useState<ToolChangeResult | null>(null);
  const [changeBusy, setChangeBusy] = React.useState(false);
  const [changeAttempted, setChangeAttempted] = React.useState(false);
  const [showExternalDiff, setShowExternalDiff] = React.useState(false);

  const isExecuted = tool.output.length > 0;
  const isCodemode = React.useMemo(() => isCodemodeToolPart(tool), [tool]);
  const codemodeMeta = React.useMemo(
    () => (isCodemode ? parseCodemodeMetadata(tool.metadata) : null),
    [isCodemode, tool.metadata],
  );
  const codemodeCode = React.useMemo(
    () => (isCodemode ? extractCodemodeCode(tool.input, loading && !isExecuted) : ""),
    [isCodemode, tool.input, loading, isExecuted],
  );
  const isWriteFile = !isCodemode && tool.toolName === TOOL_NAMES.WRITE_FILE;
  // Arguments still being generated: the write-file card shows what has arrived (display only)
  const streamingArgs = isWriteFile && loading && !isExecuted;
  const args = React.useMemo(
    () => (streamingArgs ? parsePartialJsonObject(tool.input) : safeJsonParse(tool.input)),
    [streamingArgs, tool.input],
  );
  const fileText = isWriteFile ? getStringField(args, "text") : undefined;

  const outputText = React.useMemo(
    () =>
      tool.output
        .filter((part): part is UITextPart => part.type === "text")
        .map((part) => part.text)
        .join("\n"),
    [tool.output],
  );

  const outputContent = React.useMemo(() => safeJsonParse(outputText), [outputText]);

  const hasMediaOutput = React.useMemo(
    () => tool.output.some((p) => p.type === "image" || p.type === "video" || p.type === "audio"),
    [tool.output],
  );

  const { t: workLabel } = useTranslation("page", { keyPrefix: "work" });
  const work = React.useContext(WorkContactContext);
  const contact = React.useMemo(() => {
    let inner = args;
    if (tool.toolName !== "coordinate") {
      if (!isRecord(args) || !["acp_call_mcp_tool", "call_mcp_tool"].includes(tool.toolName)) return;
      const server = getStringField(args, "ServerName") ?? getStringField(args, "serverName") ?? getStringField(args, "server_name");
      const name = args.ToolName ?? args.toolName ?? args.tool_name;
      if (name !== "rk__coordinate" || !(server === "rikkihub-mcp" ||
        server?.startsWith("rikkihub-steward-") || server?.startsWith("rikkihub-specialist-"))) return;
      inner = args.Arguments ?? args.arguments;
      if (typeof inner === "string") inner = safeJsonParse(inner);
    }
    const action = getStringField(inner, "action");
    if (!action || !["ask", "reply", "wait", "status", "message", "wake"].includes(action)) return;
    return { action, text: getStringField(inner, "text"), error: getStringField(outputContent, "error") };
  }, [tool.toolName, args, outputContent]);
  const sender = contact?.action === "ask" ? work?.live.find(task => !!task.questionId &&
    task.conversationId === work.conversationId && task.questionId === outputText.trim().replace(/^"|"$/g, "")) : null;
  const memoryAction = getStringField(args, "action");
  const acpMeta = React.useMemo(() => parseAcpMetadata(tool), [tool]);
  const toolReview = React.useMemo(() => parseToolReview(tool), [tool]);
  const isReviewWriting = toolReview !== null && WRITING_OPERATIONS.has(toolReview.operation);
  const isAcp = isAcpToolPart(tool);
  const isBash = tool.localBinding?.identity.implementationId === "freehand_bash" ||
    (isRecord(tool.metadata) && isRecord(tool.metadata.workspaceToolIdentity) && tool.metadata.workspaceToolIdentity.implementationId === "freehand_bash") ||
    tool.toolName === "freehand_bash";
  const isWorkspaceShell = isWorkspaceShellTool(tool);
  const multiWorkspaceName = React.useMemo(
    () => getMultiWorkspaceName(tool, args),
    [tool, args],
  );
  const result = tool.metadata?.tool_result;
  const receipt = isRecord(result) && result.v === 1 && typeof result.receiptId === "string" ? result : null;
  const isCommand = isBash || tool.toolName === "acp_run_command" || acpMeta?.name === "run_command" || receipt?.kind === "command";
  const command = isCommand && (getStringField(args, "CommandLine") ?? getStringField(args, "command"));
  const shellDescription = React.useMemo(
    () => getShellDescription(isWorkspaceShell, args),
    [isWorkspaceShell, args],
  );
  const shellCommand = React.useMemo(() => {
    if (!isWorkspaceShell) return undefined;
    const raw = getStringField(args, "command")?.trim();
    return raw ? raw : undefined;
  }, [isWorkspaceShell, args]);
  const shellBackgroundTaskId = React.useMemo(() => {
    if (!isWorkspaceShell) return undefined;
    const id = getStringField(outputContent, "taskId")?.trim();
    return id || undefined;
  }, [isWorkspaceShell, outputContent]);
  const shellCommandPreview = shellDescription ? shellCommand : undefined;
  const commandStatus = isCommand ? (acpMeta?.status ?? getStringField(outputContent, "status")) : undefined;
  const readFailed = acpMeta?.status === "failed" &&
    (acpMeta.name === "read_file" || acpMeta.name === "view_file" || tool.toolName === "acp_read_file" || tool.toolName === "acp_view_file");
  const uncertain = commandStatus === "interrupted_unconfirmed" || commandStatus === "outcome_unknown";
  const background = commandStatus === "background";
  const taskId = acpMeta?.backgroundTaskId ?? acpMeta?.taskId;
  const exitCode = acpMeta?.exitCode ?? (isBash && isRecord(outputContent) ? outputContent.exit_code : undefined);
  const nativeAgent = isAcp && ["acp_invoke_subagent", "acp_manage_subagents", "acp_send_message"].includes(tool.toolName);
  const isAcpLocal = acpMeta?.local === true;
  const acpDiffs = React.useMemo(
    () => (isAcp ? extractAcpDiffs(acpMeta) : []),
    [acpMeta, isAcp],
  );
  const title = React.useMemo(() => {
    if (contact) return workLabel("contact." + contact.action);
    const base = (() => {
      if (isCommand) return shellDescription || command || acpMeta?.title || t("tool_part.command");
      if (isWorkspaceShell && shellDescription) return shellDescription;
      if (toolReview) {
        const reviewedTitle = toolReviewTitle(toolReview, t);
        if (reviewedTitle) return reviewedTitle;
      }
      if (tool.toolName === "manage_context") return getContextEditTitle(outputContent, tool.metadata, t);
      if (!isAcp) return getToolTitle(tool.toolName, args, t, isWorkspaceShell);
      if (tool.toolName === "acp_call_mcp_tool" || tool.toolName === "call_mcp_tool") {
        const server = getStringField(args, "ServerName") ?? getStringField(args, "serverName") ?? getStringField(args, "server_name");
        const name = getStringField(args, "ToolName") ?? getStringField(args, "toolName") ?? getStringField(args, "tool_name");
        if (server === "rikkihub-mcp" || server?.startsWith("rikkihub-steward-") ||
            server?.startsWith("rikkihub-board-") || server?.startsWith("rikkihub-specialist-")) {
          if (name === "rk__wait_for_task") return t("tool_part.acp_task_wait");
          if (name === "rk__tool_info" || name === "rk__read_result") {
            const input = args as Record<string, unknown>;
            const params = input.Arguments ?? input.arguments;
            if (name === "rk__read_result") {
              const page = (params as Record<string, unknown> | undefined)?.page;
              if (typeof page === "number" && Number.isInteger(page)) return t("tool_part.acp_read_result", { page });
            } else {
              const target = getStringField(params, "name");
              if (target) return t("tool_part.acp_tool_info", { name: target });
            }
          }
        }
      }
      const hasMetaTitle =
        typeof acpMeta?.title === "string" && acpMeta.title.replace(/[\r\n]+/g, " ").trim().length > 0;
      if (hasMetaTitle) return getAcpToolTitle(tool, acpMeta);
      if (tool.toolName === TOOL_NAMES.ACP_PLAN) return t("tool_part.acp_plan");
      if (tool.toolName === TOOL_NAMES.ACP_ASK_QUESTION) return t("tool_part.acp_ask_question");
      return getAcpToolTitle(tool, acpMeta);
    })();
    return withWorkspacePrefix(base, multiWorkspaceName);
  }, [acpMeta, args, command, isAcp, isCommand, isWorkspaceShell, multiWorkspaceName, outputContent, shellDescription, t, tool, toolReview, contact, workLabel]);
  const approvalDecisionId = toolReview?.decisionId || tool.toolCallId;
  const received = !isExecuted && submittedDecision === approvalDecisionId &&
    (tool.approvalState.type === "pending" || (loading && tool.approvalState.type === "approved"));
  const isPending = !received && !uncertain && !background && !isExecuted && tool.approvalState.type === "pending";
  const isDenied = tool.approvalState.type === "denied";
  const isNormallyExecuted = isExecuted && !isDenied;
  const nonCommandReview = !isCommand ? toolReview : null;
  const reviewControlsAcpDiff =
    isAcp &&
    !isNormallyExecuted &&
    nonCommandReview !== null &&
    (Boolean(nonCommandReview.diff) || nonCommandReview.refreshed);
  const effectiveAcpDiffs = reviewControlsAcpDiff ? [] : acpDiffs;
  const showReviewDiff = Boolean(
    nonCommandReview?.diff && !(isAcp && effectiveAcpDiffs.length > 0),
  );
  const showReviewEditUnlocated = Boolean(
    nonCommandReview &&
      isPending &&
      nonCommandReview.operation === "edit" &&
      !nonCommandReview.diff &&
      !(isAcp && effectiveAcpDiffs.length > 0),
  );
  const readRequest = tool.toolName === "creator_read_object";
  const configurationRequest = isPending && (readRequest || tool.toolName === "creator_test_provider");
  const reviewProvidesPendingActions =
    isPending && toolReview !== null && !configurationRequest && !isCodemode && !isCommand && Boolean(onToolApproval);
  const acpChangeReady = !isAcp || (acpMeta?.status === "completed" && acpDiffs.length > 0);
  const inspectableChangeId =
    conversationId && isReviewWriting && toolReview?.verified && toolReview.changeId && isExecuted && !isDenied && acpChangeReady
      ? toolReview.changeId
      : null;

  React.useEffect(() => {
    if (!conversationId || !inspectableChangeId) {
      setChangeResult(null);
      return;
    }
    let cancelled = false;
    void api
      .post<ToolChangeResult>(`conversations/${conversationId}/tool-change`, {
        changeId: inspectableChangeId,
        action: "inspect",
      })
      .then((res) => {
        if (!cancelled) setChangeResult(res);
      })
      .catch(() => {});
    return () => {
      cancelled = true;
    };
  }, [conversationId, inspectableChangeId]);

  const handleToolChangeAction = React.useCallback(
    async (action: "undo" | "copy") => {
      const changeId = toolReview?.changeId;
      if (!conversationId || !changeId || changeBusy) return;
      setChangeBusy(true);
      setChangeAttempted(true);
      try {
        const res = await api.post<ToolChangeResult>(`conversations/${conversationId}/tool-change`, {
          changeId,
          action,
        });
        setChangeResult(res);
        if (res.status === "changed") setShowExternalDiff(true);
      } catch {
        setChangeResult({ status: "unknown" });
      } finally {
        setChangeBusy(false);
      }
    },
    [conversationId, toolReview?.changeId, changeBusy],
  );
  const deniedReason =
    tool.approvalState.type === "denied" ? (tool.approvalState.reason ?? "") : "";
  const commandResult = isCommand && (
    <>
      {isDenied ? <span className="block text-sm">{t("tool_part.command_denied")}</span>
        : uncertain ? <span className="block text-sm text-amber-800 dark:text-amber-300">{t("tool_part.command_unknown")}</span>
        : background ? <span className="inline-block rounded bg-primary/10 px-1.5 py-0.5 text-xs text-primary wrap-anywhere">
          {t("tool_part.command_background")}{taskId && ` · ${taskId}`}
        </span> : typeof exitCode === "number" ? <span className="block text-xs text-muted-foreground">
          {t("tool_part.command_exit", { code: exitCode })}
        </span> : null}
      {!isDenied && (acpMeta?.previewOnly === true || receipt?.preview === "ends" || receipt?.preview === "prefix") && <span className="block text-xs text-muted-foreground">
        {t(receipt?.verified !== true ? "tool_part.command_preview" :
          receipt?.preview === "ends" ? "tool_result.ends" : receipt?.preview === "prefix" ? "tool_result.prefix" : "tool_part.command_preview")}
      </span>}
    </>
  );
  const acpVisibleOutput = isAcp && !isDenied ? outputText.trim() : "";

  // Subagent metadata: live values on tool.metadata, terminal copy on the output
  // text part's metadata and inside the output JSON (snake_case). Tool name may
  // be overridden, so metadata shape is accepted as a fallback signal.
  const subagentMeta = React.useMemo(
    () =>
      mergeSubagentMetadata(
        parseSubagentMetadata(outputContent),
        parseSubagentMetadata(tool.output[0]?.metadata),
        parseSubagentMetadata(tool.metadata),
      ),
    [outputContent, tool.output, tool.metadata],
  );
  const isSubagent =
    isSubagentToolName(tool.toolName) ||
    hasSubagentMetadataShape(tool.metadata) ||
    hasSubagentMetadataShape(tool.output[0]?.metadata) ||
    hasSubagentMetadataShape(outputContent);
  const subagentRunning =
    isSubagent &&
    !isDenied &&
    !isPending &&
    loading &&
    !isExecuted &&
    (!subagentMeta?.status || isSubagentRunningStatus(subagentMeta.status));
  const subagentTitle = React.useMemo(() => {
    if (!isSubagent) return title;
    const metaTitle = subagentMeta?.title?.trim();
    if (metaTitle) return withWorkspacePrefix(metaTitle, multiWorkspaceName);
    const argTitle = (getStringField(args, "description") ?? getStringField(args, "prompt"))
      ?.replace(/\n/g, " ")
      .trim();
    return withWorkspacePrefix(argTitle || t("tool_part.subagent"), multiWorkspaceName);
  }, [isSubagent, multiWorkspaceName, subagentMeta, args, title, t]);

  const isContextEdit = tool.toolName === "manage_context" && isExecuted && !isDenied;
  const contextEditReason = isContextEdit ? getContextEditReason(outputContent, tool.metadata) : undefined;
  const showContextEdit = Boolean(contextEditReason) ||
    (isContextEdit && !tool.metadata?.freehand_dropped_edit && getStringField(outputContent, "status") === "loaded");
  const hasShortenedOutput = contextOutput !== undefined;
  const showingShortenedOutput = hasShortenedOutput && !showOriginalContextOutput;
  const hasBuiltinInlineOutputPreview =
    (tool.toolName === TOOL_NAMES.MEMORY &&
      (memoryAction === MEMORY_ACTIONS.CREATE || memoryAction === MEMORY_ACTIONS.EDIT) &&
      Boolean(getStringField(outputContent, "content"))) ||
    (tool.toolName === TOOL_NAMES.SEARCH_WEB &&
      (Boolean(getStringField(outputContent, "answer")) ||
        getArrayField(outputContent, "items").length > 0)) ||
    fileText !== undefined ||
    (isAcp && (effectiveAcpDiffs.length > 0 || acpVisibleOutput.length > 0)) ||
    isCodemode ||
    isSubagent;
  const showPendingShellCommand = isWorkspaceShell && isPending && !isCommand;
  const hasExtraContent =
    hasShortenedOutput ||
    !!waitReason || received || readFailed || showContextEdit ||
    !!contact?.text || !!contact?.error ||
    (tool.toolName === TOOL_NAMES.MEMORY &&
      (memoryAction === MEMORY_ACTIONS.CREATE || memoryAction === MEMORY_ACTIONS.EDIT) &&
      Boolean(getStringField(outputContent, "content"))) ||
    (tool.toolName === TOOL_NAMES.SEARCH_WEB &&
      (Boolean(getStringField(outputContent, "answer")) ||
        getArrayField(outputContent, "items").length > 0)) ||
    (tool.toolName === TOOL_NAMES.SCRAPE_WEB && Boolean(getStringField(args, "url"))) ||
    showPendingShellCommand ||
    Boolean(shellCommandPreview && !(isPending && (isCommand || isWorkspaceShell))) ||
    fileText !== undefined ||
    toolReview !== null ||
    (isAcp && (effectiveAcpDiffs.length > 0 || acpVisibleOutput.length > 0)) ||
    isCodemode ||
    isSubagent ||
    isDenied ||
    configurationRequest ||
    (isPending && (inlineDenyOpen || isCommand)) ||
    hasMediaOutput;

  // Running subagents and Codemode cards expose live progress / script review.
  const canOpenDrawer = receipt !== null || isCommand || isPending || isExecuted || isSubagent || isCodemode || nativeAgent || toolReview !== null || (isAcp && effectiveAcpDiffs.length > 0);
  const Icon = isCodemode || isCommand || isWorkspaceShell
    ? Terminal
    : isAcp
      ? getAcpToolIcon(tool.toolName, acpMeta)
      : getToolIcon(tool.toolName, memoryAction);

  const approvalTargetOptions = React.useMemo(
    () => ({
      messageId,
      partIndex,
      expectedScriptSha256:
        codemodeMeta?.pendingSnapshot?.scriptSha256 ?? codemodeMeta?.scriptSha256,
    }),
    [messageId, partIndex, codemodeMeta?.pendingSnapshot?.scriptSha256, codemodeMeta?.scriptSha256],
  );

  const submitApproval = React.useCallback(
    async (approved: boolean, reason: string) => {
      if (!onToolApproval || submittingApproval) return;
      setSubmittingApproval(true);
      try {
        if (await onToolApproval(approvalDecisionId, approved, reason, undefined, approvalTargetOptions)) {
          setSubmittedDecision(approvalDecisionId);
        }
        setInlineDenyOpen(false);
        setInlineDenyReason("");
      } finally {
        setSubmittingApproval(false);
      }
    },
    [onToolApproval, submittingApproval, approvalDecisionId, approvalTargetOptions],
  );

  const handleApprove = async (event: React.MouseEvent<HTMLButtonElement>) => {
    event.stopPropagation();
    await submitApproval(true, "");
  };

  const handleDenyClick = (event: React.MouseEvent<HTMLButtonElement>) => {
    event.stopPropagation();
    setInlineDenyOpen((prev) => !prev);
  };

  return (
    <>
      <ControlledChainOfThoughtStep
        expanded={expanded}
        onExpandedChange={setExpanded}
        contentVisible={isPending && (isCommand || isWorkspaceShell) ? true : undefined}
        isFirst={isFirst}
        isLast={isLast}
        icon={
          loading && !uncertain && !background && !isDenied ? (
            <Loader2 className="h-4 w-4 animate-spin text-primary" />
          ) : (
            <Icon className="h-4 w-4 text-primary" />
          )
        }
        label={
          isCodemode ? (
            <CodemodeCardLabel
              meta={codemodeMeta}
              loading={loading}
              isPending={isPending}
              isDenied={isDenied}
            />
          ) : isCommand ? (
            <span className="block text-sm font-medium">
              <span className="block truncate">{title}</span>
              {commandResult}
            </span>
          ) : isSubagent ? (
            <SubagentLabel meta={subagentMeta} title={subagentTitle} running={subagentRunning} />
          ) : (
            <span className="text-foreground line-clamp-2 text-sm font-medium" title={tool.toolName}>
              {isAcpLocal ? (
                <span
                  data-acp-local
                  title={t("tool_part.acp_local_hint")}
                  className="mr-1.5 inline-flex items-center rounded border border-border/80 bg-muted px-1.5 py-0.5 font-mono text-[11px] font-normal text-muted-foreground"
                >
                  {t("tool_part.acp_local_tag")}
                </span>
              ) : null}
              {acpMeta?.status === "cancelled" && `${t("tool_part.acp_cancelled")} · `}
              {title}
            </span>
          )
        }
        extra={
          isPending && !configurationRequest && !isCodemode && !isCommand && !(reviewProvidesPendingActions && expanded) && onToolApproval ? (
            <div className="flex items-center gap-1">
              <Button aria-label={t("tool_part.codemode_deny")} onClick={handleDenyClick} size="icon-xs" type="button" variant="secondary" disabled={submittingApproval}>
                <X className="h-3.5 w-3.5" />
              </Button>
              <Button aria-label={t("tool_part.agy_approval.allow_once")} onClick={handleApprove} size="icon-xs" type="button" variant="secondary" disabled={submittingApproval}>
                <Check className="h-3.5 w-3.5" />
              </Button>
            </div>
          ) : isSubagent || isCodemode ? undefined : (
            <ToolDuration tool={tool} loading={loading && !uncertain && !background && !isDenied} />
          )
        }
        onClick={
          canOpenDrawer
            ? () => {
                if (isCodemode) setCodemodeTab(isPending ? "script" : "steps");
                setDrawerOpen(true);
              }
            : undefined
        }
      >
        {hasExtraContent && (
          <div className="space-y-1">
            {readFailed && !isDenied && <p role="status" className="text-xs text-destructive">{t("tool_result.read_failed")}</p>}
            {(waitReason || received) && <p role="status" className="text-xs text-muted-foreground">
              {t(waitReason === "write" ? "page:queue_panel.wait.write"
                : received || tool.approvalState.type === "approved" ? "tool_part.decision_received"
                : "page:queue_panel.wait.approval")}
            </p>}
            {configurationRequest && onToolApproval && (
              <ConfigurationRequest read={readRequest} args={args} pending={submittingApproval} submit={submitApproval} />
            )}
            {toolReview && (
              <ToolReviewMetaBlock review={toolReview} isPending={isPending} showPath={!isCommand} />
            )}
            {showReviewDiff && nonCommandReview?.diff && (
              <div className="space-y-1">
                <AcpDiffView diffs={[{ path: nonCommandReview.path ?? "", diff: nonCommandReview.diff }]} maxLines={10} />
                {nonCommandReview.excerpt && (
                  <div className="text-muted-foreground text-xs">
                    {t("tool_part.agy_approval.diff_excerpt")}
                  </div>
                )}
              </div>
            )}
            {showReviewEditUnlocated && (
              <div className="text-muted-foreground text-xs">
                {t("tool_part.agy_approval.edit_unlocated")}
              </div>
            )}
            {isCommand && isPending && (
              <>
                <pre className="max-h-48 select-text overflow-auto whitespace-pre-wrap rounded bg-muted/40 p-2 text-xs wrap-anywhere">
                  {command || tool.input}
                </pre>
                {onToolApproval && <div className="flex flex-wrap justify-end gap-2">
                  <Button onClick={handleDenyClick} size="sm" type="button" variant="outline" disabled={submittingApproval}>
                    {t("tool_part.codemode_deny")}
                  </Button>
                  <Button onClick={handleApprove} size="sm" type="button" disabled={submittingApproval}>
                    {t("tool_part.command_approve")}
                  </Button>
                </div>}
              </>
            )}
            {showPendingShellCommand && (
              <pre className="max-h-48 select-text overflow-auto whitespace-pre-wrap rounded bg-muted/40 p-2 font-mono text-xs wrap-anywhere">
                {shellCommand || tool.input}
              </pre>
            )}
            {shellCommandPreview && !(isPending && (isCommand || isWorkspaceShell)) && (
              <pre className="line-clamp-3 select-text overflow-hidden whitespace-pre-wrap break-words font-mono text-xs text-muted-foreground">
                {shellCommandPreview}
              </pre>
            )}
            {shellBackgroundTaskId && conversationId && !isPending && !isDenied && (
              <InlineBackgroundTaskBlock
                conversationId={conversationId}
                taskId={shellBackgroundTaskId}
                expanded={expanded && !drawerOpen}
              />
            )}
            {showContextEdit && <ContextEditDetail output={outputContent} reason={contextEditReason} />}
            {contact && <div className="space-y-1 whitespace-pre-wrap break-words select-text">
              {contact.text && <p>{contact.text}</p>}
              {contact.error && <p className="text-destructive">{contact.error}</p>}
              {sender && <Button size="sm" variant="outline" onClick={event => {
                event.stopPropagation();
                work?.inspect(sender);
              }}>{workLabel("replyWaiting")}</Button>}
            </div>}
            {showingShortenedOutput && (
              <pre
                data-testid="tool-shortened-output"
                className="select-text whitespace-pre-wrap break-words rounded-md bg-muted/40 px-2 py-1.5 font-mono text-xs text-muted-foreground [overflow-wrap:anywhere]"
              >
                {contextOutput || t("tool_part.empty")}
              </pre>
            )}
            {hasShortenedOutput && showOriginalContextOutput && !hasBuiltinInlineOutputPreview && outputText.trim().length > 0 && (
              <pre
                data-testid="tool-original-output-preview"
                className="max-h-48 select-text overflow-auto whitespace-pre-wrap break-words rounded-md border bg-muted/30 p-2 font-mono text-xs text-muted-foreground [overflow-wrap:anywhere]"
              >
                {outputText}
              </pre>
            )}
            {!showingShortenedOutput && tool.toolName === TOOL_NAMES.MEMORY &&
              (memoryAction === MEMORY_ACTIONS.CREATE || memoryAction === MEMORY_ACTIONS.EDIT) && (
                <div className="line-clamp-3 text-muted-foreground text-xs">
                  {getStringField(outputContent, "content")}
                </div>
              )}

            {!showingShortenedOutput && tool.toolName === TOOL_NAMES.SEARCH_WEB && getStringField(outputContent, "answer") && (
              <div className="line-clamp-3 text-muted-foreground text-xs">
                {getStringField(outputContent, "answer")}
              </div>
            )}

            {!showingShortenedOutput && tool.toolName === TOOL_NAMES.SEARCH_WEB &&
              getArrayField(outputContent, "items").length > 0 && (
                <div className="text-muted-foreground text-xs">
                  {t("tool_part.search_results_count", {
                    count: getArrayField(outputContent, "items").length,
                  })}
                </div>
              )}

            {tool.toolName === TOOL_NAMES.SCRAPE_WEB && getStringField(args, "url") && (
              <div className="line-clamp-2 text-muted-foreground text-xs">
                {getStringField(args, "url")}
              </div>
            )}

            {!showingShortenedOutput && fileText !== undefined && !(toolReview?.diff && !isExecuted) && (
              <FileContentSummary text={fileText} streaming={streamingArgs} />
            )}

            {!showingShortenedOutput && isAcp && effectiveAcpDiffs.length > 0 && (
              <AcpDiffView diffs={effectiveAcpDiffs} maxLines={ACP_SUMMARY_MAX_LINES} />
            )}

            {!showingShortenedOutput && !contact && isAcp && effectiveAcpDiffs.length === 0 && acpVisibleOutput.length > 0 && (
              <pre
                data-acp-output
                className="max-h-40 overflow-hidden whitespace-pre-wrap break-words rounded-md border bg-muted/30 p-2 font-mono text-xs"
              >
                {acpVisibleOutput.split("\n").slice(0, ACP_SUMMARY_MAX_LINES).join("\n")}
              </pre>
            )}

            {isCodemode && (
              <CodemodeCardBody
                meta={codemodeMeta}
                code={codemodeCode}
                loading={loading}
                isPending={isPending}
                isExecuted={isExecuted}
                onApprove={onToolApproval ? () => submitApproval(true, "") : undefined}
                onDeny={onToolApproval ? (reason) => submitApproval(false, reason) : undefined}
                onOpenFullScript={() => {
                  setCodemodeTab("script");
                  setDrawerOpen(true);
                }}
                submitting={submittingApproval}
              />
            )}

            {reviewProvidesPendingActions && (
              <div
                className="flex flex-wrap justify-end gap-2 pt-1"
                onClick={(e) => e.stopPropagation()}
              >
                <Button onClick={handleDenyClick} size="sm" type="button" variant="outline" disabled={submittingApproval}>
                  {t("tool_part.codemode_deny")}
                </Button>
                <Button onClick={handleApprove} size="sm" type="button" disabled={submittingApproval}>
                  {t("tool_part.agy_approval.allow_once")}
                </Button>
              </div>
            )}

            {isPending && !isCodemode && inlineDenyOpen && onToolApproval && (
              <div
                className="flex flex-wrap items-center gap-2 pt-1"
                onClick={(e) => e.stopPropagation()}
              >
                <Input
                  value={inlineDenyReason}
                  onChange={(e) => setInlineDenyReason(e.target.value)}
                  placeholder={t("tool_part.deny_reason_prompt")}
                  className="h-8 min-w-[160px] flex-1 text-xs"
                  autoFocus
                  onKeyDown={(e) => {
                    if (e.nativeEvent.isComposing) return;
                    if (e.key === "Enter") {
                      e.preventDefault();
                      void submitApproval(false, inlineDenyReason.trim());
                    } else if (e.key === "Escape") {
                      setInlineDenyOpen(false);
                    }
                  }}
                />
                <Button
                  type="button"
                  size="sm"
                  variant="destructive"
                  disabled={submittingApproval}
                  onClick={() => void submitApproval(false, inlineDenyReason.trim())}
                >
                  {t("tool_part.codemode_confirm_deny")}
                </Button>
                <Button
                  type="button"
                  size="sm"
                  variant="ghost"
                  onClick={() => setInlineDenyOpen(false)}
                >
                  {t("tool_part.codemode_cancel")}
                </Button>
              </div>
            )}

            {!showingShortenedOutput && isSubagent && (
              <SubagentSummary args={args} meta={subagentMeta} running={subagentRunning} />
            )}

            {hasShortenedOutput && onToggleOriginalContextOutput && (
              <ContextShortenedToggle
                showingOriginal={showOriginalContextOutput}
                onToggle={onToggleOriginalContextOutput}
                stopPropagation
              />
            )}

            {toolReview && isReviewWriting && isExecuted && !isDenied && (
              <ToolReviewChangeSection
                review={toolReview}
                result={changeResult}
                busy={changeBusy}
                attempted={changeAttempted}
                showExternalDiff={showExternalDiff}
                onToggleExternalDiff={() => setShowExternalDiff((prev) => !prev)}
                onUndo={() => void handleToolChangeAction("undo")}
                onSaveCopy={() => void handleToolChangeAction("copy")}
                full={false}
              />
            )}

            {isDenied && (!isCommand || deniedReason) && (
              <div className="text-destructive text-xs">
                {deniedReason
                  ? t("tool_part.denied_with_reason", { reason: deniedReason })
                  : t("tool_part.denied")}
              </div>
            )}

            {hasMediaOutput && (
              <div className="flex flex-wrap gap-1">
                {tool.output.map((part, i) => {
                  if (part.type === "image") {
                    return (
                      <img
                        key={i}
                        alt=""
                        className="h-16 w-auto rounded border border-muted object-contain"
                        src={resolveFileUrl(part.url)}
                      />
                    );
                  }
                  if (part.type === "video") {
                    return (
                      <span
                        key={i}
                        className="inline-flex items-center gap-1 rounded border border-muted bg-muted/30 px-2 py-1 text-muted-foreground text-xs"
                      >
                        <Video className="h-3 w-3" />
                        {t("chat_message.copy_video")}
                      </span>
                    );
                  }
                  if (part.type === "audio") {
                    return (
                      <span
                        key={i}
                        className="inline-flex items-center gap-1 rounded border border-muted bg-muted/30 px-2 py-1 text-muted-foreground text-xs"
                      >
                        <AudioLines className="h-3 w-3" />
                        {t("chat_message.copy_audio")}
                      </span>
                    );
                  }
                  return null;
                })}
              </div>
            )}
          </div>
        )}
      </ControlledChainOfThoughtStep>

      <Drawer
        direction={isMobile ? "bottom" : "right"}
        open={drawerOpen}
        onOpenChange={setDrawerOpen}
      >
        <DrawerContent>
          <DrawerHeader>
            <DrawerTitle>
              {isCodemode
                ? t("tool_part.codemode_title")
                : isCommand
                  ? withWorkspacePrefix(shellDescription || t("tool_part.command"), multiWorkspaceName)
                  : isSubagent
                    ? subagentTitle
                    : title}
            </DrawerTitle>
            <DrawerDescription>
              {isAcpLocal ? `${t("tool_part.acp_local_tag")} · ` : ""}
              {isCommand ? commandResult : t("tool_part.tool_name_label", { toolName: tool.toolName })}
              {nativeAgent && <span className="mt-1 block">{t("tool_part.native_limits")}</span>}
            </DrawerDescription>
          </DrawerHeader>

          <div className="flex-1 min-h-0 space-y-4 overflow-y-auto px-4 pb-6">
            {drawerOpen && receipt && typeof receipt.receiptId === "string" && !isDenied && !isPending &&
              (receipt.kind === "read" || receipt.kind === "write" || receipt.kind === "command") &&
              conversationId && messageId && partIndex != null && expectedWorkspace && (
                <ToolResultPanel key={JSON.stringify([receipt.receiptId, expectedWorkspace])}
                  conversationId={conversationId} messageId={messageId} partIndex={partIndex}
                  toolCallId={tool.toolCallId} expectedWorkspace={expectedWorkspace}
                  receiptId={receipt.receiptId} kind={receipt.kind} verified={receipt.verified === true}
                  firstLine={typeof receipt.firstLine === "number" ? receipt.firstLine : undefined}
                  lastLine={typeof receipt.lastLine === "number" ? receipt.lastLine : undefined}
                  onInsertDraft={onInsertDraft} />
              )}
            {toolReview && (
              <div className="space-y-3">
                <ToolReviewMetaBlock review={toolReview} isPending={isPending} showPath={!isCommand} />
                {showReviewDiff && nonCommandReview?.diff && (
                  <div className="space-y-1">
                    <AcpDiffView diffs={[{ path: nonCommandReview.path ?? "", diff: nonCommandReview.diff }]} />
                    {nonCommandReview.excerpt && (
                      <div className="text-muted-foreground text-xs">
                        {t("tool_part.agy_approval.diff_excerpt")}
                      </div>
                    )}
                  </div>
                )}
                {showReviewEditUnlocated && (
                  <div className="text-muted-foreground text-xs">
                    {t("tool_part.agy_approval.edit_unlocated")}
                  </div>
                )}
                {isReviewWriting && isExecuted && !isDenied && (
                  <ToolReviewChangeSection
                    review={toolReview}
                    result={changeResult}
                    busy={changeBusy}
                    attempted={changeAttempted}
                    showExternalDiff={showExternalDiff}
                    onToggleExternalDiff={() => setShowExternalDiff((prev) => !prev)}
                    onUndo={() => void handleToolChangeAction("undo")}
                    onSaveCopy={() => void handleToolChangeAction("copy")}
                    full
                  />
                )}
              </div>
            )}
            {shellBackgroundTaskId && conversationId && !isPending && !isDenied && (
              <InlineBackgroundTaskBlock
                conversationId={conversationId}
                taskId={shellBackgroundTaskId}
                expanded={drawerOpen}
              />
            )}
            {isCommand && (
              <div className="space-y-2">
                <pre className="select-text whitespace-pre-wrap rounded-md border bg-muted/30 p-3 text-xs wrap-anywhere">
                  {command || tool.input}
                </pre>
                {command && isRecord(args) && Object.keys(args).length > 1 && (
                  <details className="text-xs">
                    <summary className="cursor-pointer py-1.5">{t("tool_part.parameters")}</summary>
                    <JsonBlock value={args} />
                  </details>
                )}
              </div>
            )}
            {isCodemode ? (
              <CodemodeDrawerBody
                conversationId={conversationId}
                tool={tool}
                meta={codemodeMeta}
                code={codemodeCode}
                outputText={outputText}
                open={drawerOpen}
                activeTab={codemodeTab}
                onTabChange={setCodemodeTab}
              />
            ) : tool.toolName === TOOL_NAMES.SEARCH_WEB && isExecuted ? (
              <SearchWebPreview args={args} content={outputContent} />
            ) : tool.toolName === TOOL_NAMES.SCRAPE_WEB && isExecuted ? (
              <ScrapeWebPreview content={outputContent} />
            ) : isSubagent ? (
              <SubagentPreview
                args={args}
                meta={subagentMeta}
                open={drawerOpen}
                running={subagentRunning}
                outputContent={outputContent}
              />
            ) : isAcp && !nativeAgent && (effectiveAcpDiffs.length > 0 || acpVisibleOutput.length > 0) ? (
              <div className="space-y-3">
                {effectiveAcpDiffs.length > 0 ? <AcpDiffView diffs={effectiveAcpDiffs} /> : null}
                {acpVisibleOutput.length > 0 ? (
                  <pre className="max-h-96 overflow-auto whitespace-pre-wrap break-words rounded-md border bg-muted/30 p-3 font-mono text-xs">
                    {acpVisibleOutput}
                  </pre>
                ) : null}
              </div>
            ) : isAcp && !nativeAgent && showReviewDiff && !hasMediaOutput ? null : (
              <div className="space-y-3">
                {!isCommand && <div>
                  {fileText !== undefined ? (
                    <>
                      <div className="mb-1 break-all text-muted-foreground text-xs">
                        {getStringField(args, "path") ?? t("tool_part.write_file_default")}
                      </div>
                      <pre className="overflow-auto whitespace-pre-wrap break-words rounded-md border bg-muted/30 p-3 font-mono text-xs">
                        {fileText}
                      </pre>
                    </>
                  ) : (
                    <>
                      <div className="mb-1 text-muted-foreground text-xs">
                        {t("tool_part.parameters")}
                      </div>
                      <JsonBlock value={args} />
                    </>
                  )}
                </div>}
                {isExecuted && (
                  <div className="space-y-2">
                    <div className="mb-1 text-muted-foreground text-xs">
                      {t("tool_part.result")}
                    </div>
                    {tool.output.map((part, i) => {
                      if (part.type === "text") {
                        if (!part.text.trim()) {
                          return (
                            <div key={i} className="text-muted-foreground text-xs">
                              {t("tool_part.acp_no_output")}
                            </div>
                          );
                        }
                        let parsed: unknown;
                        try {
                          parsed = JSON.parse(part.text);
                        } catch {
                          parsed = part.text;
                        }
                        return <JsonBlock key={i} value={parsed} />;
                      }
                      if (part.type === "image")
                        return <ImagePartRenderer key={i} url={part.url} />;
                      if (part.type === "video")
                        return <VideoPartRenderer key={i} url={part.url} />;
                      if (part.type === "audio")
                        return <AudioPartRenderer key={i} url={part.url} />;
                      return null;
                    })}
                  </div>
                )}
                {!isCommand && !isExecuted && (
                  <div className="text-muted-foreground text-sm">{t("tool_part.not_executed")}</div>
                )}
              </div>
            )}
          </div>
          {isCodemode && isPending && onToolApproval ? (
            <div className="shrink-0 border-t bg-background px-4 py-3">
              <CodemodeInlineApprovalBar
                onApprove={async () => {
                  await submitApproval(true, "");
                  setDrawerOpen(false);
                }}
                onDeny={async (reason) => {
                  await submitApproval(false, reason);
                  setDrawerOpen(false);
                }}
                submitting={submittingApproval}
                compact
              />
            </div>
          ) : reviewProvidesPendingActions ? (
            <div className="shrink-0 border-t bg-background px-4 py-3">
              <div className="flex flex-wrap justify-end gap-2">
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={submittingApproval}
                  onClick={async () => {
                    await submitApproval(false, "");
                    setDrawerOpen(false);
                  }}
                >
                  {t("tool_part.codemode_deny")}
                </Button>
                <Button
                  type="button"
                  size="sm"
                  disabled={submittingApproval}
                  onClick={async () => {
                    await submitApproval(true, "");
                    setDrawerOpen(false);
                  }}
                >
                  {t("tool_part.agy_approval.allow_once")}
                </Button>
              </div>
            </div>
          ) : null}
        </DrawerContent>
      </Drawer>
    </>
  );
}
