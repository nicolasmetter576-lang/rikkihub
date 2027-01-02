import { AppearanceIcon } from "~/components/appearance-icon";
import * as React from "react";
import { CodexDetail } from "../input/codex-controls";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";

import {
  AlertCircle,
  Check,
  ChevronLeft,
  ChevronRight,
  Copy,
  Ellipsis,
  FileDown,
  GitFork,
  Layers,
  RefreshCw,
  Repeat,
  Quote,
  Star,
  Trash2,
  Zap,
} from "lucide-react";

import { useSettingsStore } from "~/stores";
import { ConfigurationChanges, RecordedConfiguration, type ConfigurationResult } from "./configuration-result";
import type {
  AssistantProfile,
  AttachedSendDto,
  MessageDeletionImpact,
  MessageDto,
  MessageNodeDto,
  ProviderModel,
  UIMessagePart,
  WorkspaceTarget,
} from "~/types";
import { isNoticeOnly } from "~/types/helpers";

import { toast } from "sonner";
import { agyEditableBody } from "~/lib/cli";
import { copyTextToClipboard } from "~/lib/clipboard";
import {
  buildVisiblePartsForCopy,
  contextPartKey,
  type ContextDisplayPartMark,
} from "~/lib/context-display";
import type { InsertDraft } from "~/lib/draft-insertion";
import { getImageStage, isRemoteHttpUrl, isTemporaryImagePart } from "~/lib/files";
import { stripTitleFromParts } from "~/lib/message-title";
import { downloadMarkdown, exportMessageToMarkdownAsync } from "~/lib/export-markdown";
import { hasCapability } from "~/lib/runtime-capabilities";
import { cn } from "~/lib/utils";
import { messageUsageStats, reportedTokenCount, type UsageMessage } from "~/lib/message-usage";
import { Button } from "~/components/ui/button";
import { Textarea } from "~/components/ui/textarea";
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import api from "~/services/api";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { qubaguRecordsOfParts, type QubaguPartRecord } from "@overlay/lib/qubagu";
import { activationsOfParts } from "@overlay/lib/tavern";

import { ActivationsButton } from "./chat-message-activations";
import { QubaguButton } from "./chat-message-qubagu";
import { DiceBar } from "./chat-message-dice";
import { diceResultsOfParts } from "@overlay/lib/dice";
import { scriptCounts } from "@overlay/components/tavern/tavern-scripts";
import { ChatMessageAnnotationsRow } from "./chat-message-annotations";
import { ChatMessageAvatarRow } from "./chat-message-avatar-row";
import { ChatMessageCheckpoint } from "./chat-message-checkpoint";
import { ChatMessageTranslation, TranslateActionsButton } from "./chat-message-translation";
import { CliDeliveryStatus, hasCliDeliveryStatus, stoppedReplyQuote } from "./cli-delivery-status";
import { ContextShortenedToggle } from "./context-display-blocks";
import { MessageParts } from "./message-part";
import type { ToolApprovalHandler } from "./parts/codemode-tool-part";

interface ChatMessageProps {
  linkedTavernSources?: string[];
  result?: ConfigurationResult | null;
  resultVersion?: number;
  onQuote?: (text: string) => void;
  onInsertDraft?: InsertDraft;
  expectedWorkspace?: WorkspaceTarget;
  timelineNodes?: readonly MessageNodeDto[];
  getTimelineNodes?: () => readonly MessageNodeDto[];
  conversationId?: string;
  node: MessageNodeDto;
  message: MessageDto;
  loading?: boolean;
  codexGenerating?: boolean;
  isLastMessage?: boolean;
  confirmRegeneration?: boolean;
  isCliSession?: boolean;
  attachedSend?: AttachedSendDto | null;
  onContinueAttachedSend?: (state: AttachedSendDto) => void | Promise<void>;
  onCancelAttachedSend?: (messageId: string) => void | Promise<void>;
  assistant?: AssistantProfile | null;
  model?: ProviderModel | null;
  translating?: boolean;
  onEdit?: (message: MessageDto) => void | Promise<void>;
  onRegenerate?: (messageId: string) => void | Promise<void>;
  onSelectBranch?: (
    nodeId: string, selectIndex: number, expected: { expectedCurrentId: string; expectedTargetId: string },
  ) => void | Promise<void>;
  onDelete?: (messageId: string, impact?: MessageDeletionImpact) => void | Promise<void>;
  skipDeleteConfirm?: boolean;
  onFork?: (messageId: string) => void | Promise<void>;
  onOpenContextUsage?: (messageId: string) => void;
  onToggleFavorite?: (nodeId: string) => void | Promise<void>;
  onTranslate?: (messageId: string, language: string) => void | Promise<void>;
  onClearTranslation?: (messageId: string) => void | Promise<void>;
  /** Given only for the latest user message: rolls its dice again and regenerates the reply. */
  onRerollDice?: (messageId: string) => Promise<void>;
  onToolApproval?: ToolApprovalHandler;
  toolWait?: { index: number; reason: string };
  contextMarks?: readonly ContextDisplayPartMark[] | null;
  contextPartDisplay?: Record<string, string> | null;
  expandedCollapsedPartKeys?: ReadonlySet<string>;
  onToggleCollapsedPartGroup?: (segmentKey: string, trigger?: HTMLButtonElement) => void;
  originalPartKeys?: ReadonlySet<string>;
  onToggleOriginalPart?: (partIndex: number, trigger?: HTMLButtonElement) => void;
}

const NO_QUBAGU_RECORDS: QubaguPartRecord[] = [];
const NOOP = () => {};

function hasRenderablePart(part: UIMessagePart): boolean {
  switch (part.type) {
    case "text":
      return part.text.trim().length > 0;
    case "image":
      return part.url.trim().length > 0 || getImageStage(part.metadata) === "pending";
    case "video":
    case "audio":
      return part.url.trim().length > 0;
    case "document":
      return part.url.trim().length > 0 || part.fileName.trim().length > 0;
    case "reasoning":
      return part.reasoning.trim().length > 0;
    case "tool":
    case "server_tool":
      return true;
    case "notice":
      return false;
  }
}

export function formatPartForCopy(part: UIMessagePart, t: TFunction): string | null {
  switch (part.type) {
    case "text":
      return part.text;
    case "image":
      if (isTemporaryImagePart(part.url, part.metadata)) {
        return `[${t("image.incomplete_export")}]`;
      }
      if (isRemoteHttpUrl(part.url)) {
        return `[${t("chat_message.copy_image")}] ${part.url.trim()}`;
      }
      return `[${t("chat_message.copy_image")}]`;
    case "video":
      return `[${t("chat_message.copy_video")}] ${part.url}`;
    case "audio":
      return `[${t("chat_message.copy_audio")}] ${part.url}`;
    case "document":
      return `[${t("chat_message.copy_document")}] ${part.fileName}`;
    case "reasoning":
      return part.reasoning;
    case "tool":
      return `[${t("chat_message.copy_tool")}] ${part.toolName}`;
    case "server_tool":
      return `${t("server_tool.label", { name: part.toolName })}\n${JSON.stringify({ input: part.input, output: part.output }, null, 2)}`;
    case "notice":
      return null;
  }
}

function buildCopyText(parts: UIMessagePart[], t: TFunction): string {
  return parts
    .map((part) => formatPartForCopy(part, t))
    .filter((value): value is string => Boolean(value && value.trim().length > 0))
    .join("\n\n")
    .trim();
}

export const nonBodyContent = 'button, [role="button"], [role="alert"], [hidden], [inert], script, style, .code-block-header, .katex-mathml';

// Read the rendered text without moving the user's selection. A range can span several
// text parts with tool calls in between, and either end may fall inside a Markdown node.
export function readBodyText(parts: HTMLElement[], range?: Range): string {
  let result = "";
  let separator = "";
  const append = (text: string) => {
    if (!text) return;
    result += separator + text;
    separator = "";
  };
  const visit = (node: Node) => {
    if (range && !range.intersectsNode(node)) return;
    if (node instanceof Text) {
      append(node.data.slice(
        node === range?.startContainer ? range.startOffset : 0,
        node === range?.endContainer ? range.endOffset : undefined,
      ));
      return;
    }
    if (!(node instanceof HTMLElement) || node.matches(nonBodyContent)) return;
    const style = getComputedStyle(node);
    if (style.display === "none" || style.visibility === "hidden") return;
    if (node.tagName === "BR") {
      append("\n");
      return;
    }
    const block = !style.display.startsWith("inline") && style.display !== "contents";
    if (block && result) separator = "\n";
    const clipped = range && (node.contains(range.startContainer) || node.contains(range.endContainer));
    if (node instanceof HTMLDetailsElement && !node.open) {
      const summary = node.querySelector(":scope > summary");
      if (summary) visit(summary);
    } else if (!clipped && !node.querySelector(nonBodyContent)) {
      append(node.innerText);
    } else {
      node.childNodes.forEach(visit);
    }
    if (block && result) separator = "\n";
  };
  parts.forEach(visit);
  return result;
}

function hasEditableContent(parts: UIMessagePart[]): boolean {
  return parts.some(
    (part) =>
      part.type === "text" ||
      part.type === "image" ||
      part.type === "video" ||
      part.type === "audio" ||
      part.type === "document",
  );
}

const NUMBER_FORMATTER = new Intl.NumberFormat();

function formatNumber(value: number): string {
  return NUMBER_FORMATTER.format(value);
}

interface NerdStatsItem {
  key: string;
  icon: React.ReactNode;
  label: string;
}

/**
 * 统计行：已报告累计用量与最近逻辑模型步骤的参考值分开，未知值不伪装成零。
 */
export function getNerdStats(
  message: UsageMessage,
  contextLength: number | null | undefined,
  t: TFunction,
): { items: NerdStatsItem[]; details: string } {
  const usage = message.usage;
  if (!usage) return { items: [], details: "" };
  const stats = messageUsageStats(message);
  const { steps, contextTokens, outputTokens, durationMs, tps, estimated } = stats;
  const last = contextTokens !== null ? stats.lastUsage : null;
  const unknown = t("chat_message.usage_unknown");
  const items: NerdStatsItem[] = [];

  if (steps > 1) {
    items.push({
      key: "steps",
      icon: <Repeat className="size-3" />,
      label: t("chat_message.usage_steps", { count: steps }),
    });
  }

  items.push({
    key: "context",
    icon: <AppearanceIcon slot="action/layers" fallback={Layers} className="size-3" />,
    label:
      last && last.cachedTokens > 0
        ? t("chat_message.usage_context_cached", {
            tokens: formatNumber(contextTokens!),
            cached: formatNumber(last.cachedTokens),
          })
        : t("chat_message.usage_context", { tokens: contextTokens !== null ? formatNumber(contextTokens) : unknown }),
  });

  items.push({
    key: "completion",
    icon: <AppearanceIcon slot="action/output" className="size-3" />,
    label: t("chat_message.usage_output", { tokens: outputTokens !== null ? formatNumber(outputTokens) : unknown }),
  });

  if (tps !== null) {
    items.push({
      key: "speed",
      icon: <AppearanceIcon slot="action/zap" fallback={Zap} className="size-3" />,
      label: t(estimated ? "chat_message.usage_speed_estimated" : "chat_message.tokens_per_second", { value: tps.toFixed(1) }),
    });
  }

  const status = stats.usageComplete === false
    ? t("chat_message.usage_incomplete")
    : stats.usageComplete === null ? t("chat_message.usage_legacy") : null;
  if (status) items.push({ key: "status", icon: null, label: status });

  const exact = (value: number) => value.toLocaleString();
  const reported = (value: number, supplied = stats.usageComplete) => {
    const count = reportedTokenCount(value, supplied);
    return count !== null ? exact(count) : unknown;
  };
  const lines: string[] = status ? [status] : [];
  const window = contextLength != null && Number.isFinite(contextLength) && contextLength > 0 ? contextLength : null;
  if (last && contextTokens !== null) {
    lines.push(
      window
        ? t("chat_message.usage_detail_context_window", {
            tokens: exact(contextTokens),
            window: exact(window),
            percent: Math.round((contextTokens / window) * 100),
          })
        : t("chat_message.usage_detail_context", { tokens: exact(contextTokens) }),
      t("chat_message.usage_detail_last", {
        input: exact(last.promptTokens),
        cached: reported(last.cachedTokens, last.cacheReadReported ?? stats.usageComplete),
        output: stats.usageComplete !== null ? exact(last.completionTokens) : reported(last.completionTokens),
      }),
    );
  } else {
    lines.push(t("chat_message.usage_current_unknown"));
  }
  if (steps > 1) lines.push(t("chat_message.usage_detail_steps", { count: steps }));
  lines.push(t("chat_message.usage_detail_total", {
    input: reported(usage.promptTokens),
    cached: reported(usage.cachedTokens, usage.cacheReadReported ?? stats.usageComplete),
    output: reported(usage.completionTokens),
  }));
  if (reportedTokenCount(usage.totalTokens, stats.usageComplete) !== null) {
    lines.push(t("chat_message.usage_reported_total", { tokens: exact(usage.totalTokens) }));
  }
  if (durationMs !== null) {
    lines.push(t(estimated ? "chat_message.usage_detail_duration_estimated" : "chat_message.usage_detail_duration", {
      value: (durationMs / 1000).toFixed(1),
    }));
  }
  lines.push(t("chat_message.usage_context_note"), t("chat_message.usage_timing_note"));
  return { items, details: lines.join("\n") };
}

function parseToolOutputJson(text: string): unknown {
  const trimmed = text.trim();
  if (!trimmed) return null;

  try {
    return JSON.parse(trimmed);
  } catch {
    // Some models wrap JSON in fenced blocks.
    const fenced = trimmed.match(/^```(?:json)?\s*([\s\S]*?)\s*```$/i);
    if (!fenced) return null;
    try {
      return JSON.parse(fenced[1]);
    } catch {
      return null;
    }
  }
}

function buildCitationUrlMap(parts: UIMessagePart[]): Map<string, string> {
  const map = new Map<string, string>();

  parts.forEach((part) => {
    if (part.type !== "tool" || part.toolName !== "search_web") return;
    const outputText = part.output
      .filter(
        (outputPart): outputPart is { type: "text"; text: string } => outputPart.type === "text",
      )
      .map((outputPart) => outputPart.text)
      .join("\n");
    const parsed = parseToolOutputJson(outputText);
    if (!parsed || typeof parsed !== "object") return;
    const items = (parsed as { items?: unknown }).items;
    if (!Array.isArray(items)) return;

    items.forEach((item) => {
      if (!item || typeof item !== "object") return;
      const id = String((item as { id?: unknown }).id ?? "").trim();
      const url = String((item as { url?: unknown }).url ?? "").trim();
      if (!id || !url) return;
      if (!map.has(id)) {
        map.set(id, url);
      }
    });
  });

  return map;
}

const ChatMessageActionsRow = React.memo(
  ({
    conversationId,
    node,
    message,
    loading,
    isCliSession = false,
    alignRight,
    confirmRegeneration,
    onQuote,
    onInsertDraft,
    resultVersion = -1,
    onEdit,
    onRegenerate,
    onSelectBranch,
    onDelete,
    skipDeleteConfirm = false,
    onFork,
    onToggleFavorite,
    onTranslate,
    onClearTranslation,
    onOpenContextUsage,
    copyParts,
    originalQuoteText,
  }: {
    conversationId?: string;
    node: MessageNodeDto;
    message: MessageDto;
    loading: boolean;
    isCliSession?: boolean;
    alignRight: boolean;
    confirmRegeneration?: boolean;
    onQuote?: ChatMessageProps["onQuote"];
    onInsertDraft?: InsertDraft;
    resultVersion: number;
    onEdit?: (message: MessageDto) => void | Promise<void>;
    onRegenerate?: (messageId: string) => void | Promise<void>;
    onSelectBranch?: ChatMessageProps["onSelectBranch"];
    onDelete?: ChatMessageProps["onDelete"];
    skipDeleteConfirm?: boolean;
    onFork?: (messageId: string) => void | Promise<void>;
    onToggleFavorite?: (nodeId: string) => void | Promise<void>;
    onTranslate?: (language: string) => void | Promise<void>;
    onClearTranslation?: () => void | Promise<void>;
    onOpenContextUsage?: (messageId: string) => void;
    copyParts?: UIMessagePart[];
    originalQuoteText?: string;
  }) => {
    const { t } = useTranslation("message");
    const canQubagu = useSettingsStore((state) => hasCapability(state.settings, "qubagu"));
    const canContext = useSettingsStore((state) => hasCapability(state.settings, "context"));
    const [regenerating, setRegenerating] = React.useState(false);
    const [switchingBranch, setSwitchingBranch] = React.useState(false);
    const [deleting, setDeleting] = React.useState(false);
    const [confirmDeletion, setConfirmDeletion] = React.useState<{
      remove: NonNullable<ChatMessageProps["onDelete"]>;
      related: boolean;
      impact?: MessageDeletionImpact;
    } | null>(null);
    const [forking, setForking] = React.useState(false);
    const forkAtOpen = React.useRef(onFork);
    const [favoriting, setFavoriting] = React.useState(false);
    const quoting = React.useRef(false);
    const [menuText, setMenuText] = React.useState<{ body: string; selected?: string }>({ body: "" });
    const citation = menuText.selected ?? originalQuoteText ?? menuText.body;
    const [copied, setCopied] = React.useState(false);
    const copyTimer = React.useRef(0);
    const [manualCopy, setManualCopy] = React.useState<{ title: string; text: string }>();
    const [exporting, setExporting] = React.useState(false);
    const exportingRef = React.useRef(false);
    React.useEffect(() => () => window.clearTimeout(copyTimer.current), []);

    const handleExportMarkdown = React.useCallback(
      async (includeReasoning: boolean) => {
        if (exportingRef.current) return;
        exportingRef.current = true;
        setExporting(true);
        try {
          const content = await exportMessageToMarkdownAsync(message, includeReasoning);
          downloadMarkdown(content, `message-${message.id}.md`);
        } finally {
          exportingRef.current = false;
          setExporting(false);
        }
      },
      [message],
    );

    const captureSelection = (event: React.SyntheticEvent<HTMLButtonElement>) => {
      const container = event.currentTarget.closest("[data-message-role]");
      const bubble = container?.querySelector("[data-message-bubble]");
      const parts = Array.from(bubble?.querySelectorAll<HTMLElement>(':scope > [data-part="text"]') ?? []);
      const selection = window.getSelection();
      let selected: string | undefined;
      if (selection && !selection.isCollapsed) {
        const range = selection.getRangeAt(0);
        if (container?.contains(range.commonAncestorContainer)) {
          const touchesShortened = parts.some(
            (part) => part.getAttribute?.("data-context-shortened") === "true" && range.intersectsNode(part),
          );
          if (!touchesShortened) {
            const part = parts.find(part => part.contains(range.commonAncestorContainer));
            selected = part && !part.querySelector(nonBodyContent)
              ? selection.toString()
              : readBodyText(parts, range);
          }
        }
      }
      setMenuText({ body: readBodyText(parts), selected });
    };

    const handleCopy = async (text: string, title: string) => {
      if (!text) {
        toast.info(t("chat_message.copy_empty"));
        return;
      }
      try {
        await copyTextToClipboard(text);
        window.clearTimeout(copyTimer.current);
        setCopied(true);
        copyTimer.current = window.setTimeout(() => setCopied(false), 2000);
      } catch {
        setCopied(false);
        setManualCopy({ title, text });
      }
    };

    const handleRegenerate = React.useCallback(async () => {
      if (!onRegenerate) return;

      if (confirmRegeneration ?? message.role === "USER") {
        const confirmed = window.confirm(t("chat_message.regenerate_from_user_confirm"));
        if (!confirmed) return;
      }

      setRegenerating(true);
      try {
        await onRegenerate(message.id);
      } finally {
        setRegenerating(false);
      }
    }, [confirmRegeneration, message.id, message.role, onRegenerate, t]);

    const handleSwitchBranch = React.useCallback(
      async (selectIndex: number) => {
        if (!onSelectBranch) return;
        if (selectIndex < 0 || selectIndex > node.messages.length - 1) return;
        if (selectIndex === node.selectIndex) return;

        setSwitchingBranch(true);
        try {
          await onSelectBranch(node.id, selectIndex, {
            expectedCurrentId: message.id,
            expectedTargetId: node.messages[selectIndex].id,
          });
        } catch (error) {
          const isApiError = error instanceof Error && error.name === "ApiError" && "code" in error;
          const code = isApiError ? (error as { code?: unknown }).code : undefined;
          const errorCode = isApiError ? (error as { errorCode?: unknown }).errorCode : undefined;
          const msg = error instanceof Error ? error.message.trim() : "";
          const simpleMismatch =
            !isApiError ||
            (code === 409 && (!errorCode || errorCode === "BRANCH_CHANGED" || errorCode === "HISTORY_EDIT_CHANGED"));
          toast.error(!simpleMismatch && msg ? msg : t("chat_message.branch_changed"));
        } finally {
          setSwitchingBranch(false);
        }
      },
      [node, message.id, onSelectBranch, t],
    );

    const handleDelete = React.useCallback(async () => {
      if (!onDelete) return;
      setDeleting(true);
      try {
        if (confirmDeletion) {
          setConfirmDeletion(null);
          await confirmDeletion.remove(message.id, confirmDeletion.impact);
          return;
        }
        const impactQuery = node.messages.length > 1 ? "?deletionImpact=true" : "";
        const result = canContext && conversationId && (onOpenContextUsage || impactQuery)
          ? await api.get<{ related: boolean; deletionImpact?: MessageDeletionImpact }>(
              `conversations/${conversationId}/context/related/${message.id}${impactQuery}`,
              { cache: "no-store", retry: 0 },
            ).catch(() => null)
          : null;
        if (result?.deletionImpact || (result?.related && onOpenContextUsage)) {
          setConfirmDeletion({ remove: onDelete, related: result.related, impact: result.deletionImpact });
          return;
        }
        if (!skipDeleteConfirm && !window.confirm(t("chat_message.delete_confirm"))) return;
        await onDelete(message.id);
      } finally {
        setDeleting(false);
      }
    }, [canContext, conversationId, message.id, node.messages.length, onDelete, onOpenContextUsage, skipDeleteConfirm, confirmDeletion, t]);

    const handleFork = React.useCallback(async () => {
      const fork = forkAtOpen.current;
      if (!fork || forking) return;
      setForking(true);
      try {
        await fork(message.id);
      } finally {
        setForking(false);
      }
    }, [message.id, forking]);

    const handleToggleFavorite = React.useCallback(async () => {
      if (!onToggleFavorite || favoriting) return;

      setFavoriting(true);
      try {
        await onToggleFavorite(node.id);
      } finally {
        setFavoriting(false);
      }
    }, [favoriting, node.id, onToggleFavorite]);

    const canSwitchBranch = Boolean(onSelectBranch) && node.messages.length > 1;
    const canEdit =
      Boolean(onEdit) &&
      (message.role === "USER" || message.role === "ASSISTANT") &&
      (isCliSession
        ? agyEditableBody(message) !== null
        : hasEditableContent(message.parts));
    const canTranslate = Boolean(onTranslate) && message.role === "ASSISTANT";
    const activations = React.useMemo(
      () => (message.role === "ASSISTANT" ? activationsOfParts(message.parts) : null),
      [message.role, message.parts],
    );
    const qubaguRecords = React.useMemo(
      () => (message.role === "ASSISTANT" ? qubaguRecordsOfParts(message.parts) : NO_QUBAGU_RECORDS),
      [message.role, message.parts],
    );
    const actionDisabled =
      loading || switchingBranch || regenerating || deleting || forking || favoriting;
    const canReview = message.role === "ASSISTANT" && canQubagu;
    const hasReviewActions = Boolean(activations || canReview);
    const hasReplyActions = Boolean(onToggleFavorite || onRegenerate);
    const hasResultVersion = canSwitchBranch && resultVersion >= 0;
    const rowRef = React.useRef<HTMLDivElement>(null);
    const [compact, setCompact] = React.useState(false);

    React.useLayoutEffect(() => {
      const row = rowRef.current;
      if (!row || !hasReviewActions) return;
      const groups = Array.from(row.children);
      // The review group keeps its intrinsic width even when moved out of the flex flow.
      const measure = () => {
        const gap = parseFloat(getComputedStyle(row).columnGap);
        const width = groups.reduce((sum, item) => sum + item.getBoundingClientRect().width, 0);
        setCompact(width + gap * (groups.length - 1) > row.getBoundingClientRect().width);
      };
      const observer = new ResizeObserver(measure);
      observer.observe(row);
      groups.forEach(group => observer.observe(group));
      measure();
      return () => observer.disconnect();
    }, [hasReviewActions, hasReplyActions, canSwitchBranch, hasResultVersion]);

    const reviewActions = (inMenu: boolean) => (
      <>
        {activations && (
          <ActivationsButton summary={activations} disabled={actionDisabled} alignRight={alignRight} inMenu={inMenu} />
        )}
        {canReview && (
          <QubaguButton messageId={message.id} records={qubaguRecords} disabled={actionDisabled} alignRight={alignRight} inMenu={inMenu} />
        )}
      </>
    );

    return (
      <div
        ref={rowRef}
        className={cn(
          "relative flex w-full flex-wrap items-center gap-x-2 gap-y-1",
          alignRight ? "justify-end" : "justify-start",
        )}
      >
        <span className="flex shrink-0 items-center gap-0.5 text-foreground/75">
          <Button
            aria-label={t("chat_message.copy_message")}
            disabled={actionDisabled}
            onClick={() => {
              const text = buildCopyText(stripTitleFromParts(copyParts ?? message.parts, message.role), t);
              void handleCopy(text, t("chat_message.copy_message"));
            }}
            size="icon-xs"
            title={t("chat_message.copy_message")}
            type="button"
            variant="ghost"
          >
            {copied ? <Check className="size-3.5 text-primary" /> :
              <AppearanceIcon slot="action/copy" fallback={Copy} className="size-3.5" />}
          </Button>

          {canEdit && (
            <Button
              aria-label={t("chat_message.edit_message")}
              disabled={actionDisabled}
              onClick={() => {
                void onEdit?.(message);
              }}
              size="icon-xs"
              title={t("chat_message.edit")}
              type="button"
              variant="ghost"
            >
              <AppearanceIcon slot="action/edit" className="size-3.5" />
            </Button>
          )}

          {canTranslate && onTranslate ? (
            <TranslateActionsButton
              hasTranslation={Boolean(message.translation?.trim())}
              disabled={actionDisabled}
              alignRight={alignRight}
              onTranslate={onTranslate}
              onClearTranslation={onClearTranslation ?? NOOP}
            />
          ) : null}
        </span>

        {hasReviewActions && (
          <div inert={compact} className={cn("flex w-max shrink-0 items-center gap-0.5", compact && "invisible absolute left-0")}>
            {reviewActions(false)}
          </div>
        )}

        {hasReplyActions && (
          <div className="flex shrink-0 items-center gap-0.5">
            {onToggleFavorite ? (
              <Button
                aria-label={
                  node.isFavorite ? t("chat_message.remove_favorite") : t("chat_message.add_favorite")
                }
                aria-pressed={node.isFavorite}
                disabled={actionDisabled}
                onClick={() => {
                  void handleToggleFavorite();
                }}
                size="icon-xs"
                title={
                  node.isFavorite ? t("chat_message.remove_favorite") : t("chat_message.add_favorite")
                }
                type="button"
                variant="ghost"
              >
                <Star className={cn("size-3.5", node.isFavorite && "fill-amber-400 text-amber-400")} />
              </Button>
            ) : null}

            {onRegenerate && (
              <Button
                aria-label={t("chat_message.regenerate")}
                disabled={actionDisabled}
                onClick={() => {
                  void handleRegenerate();
                }}
                size="icon-xs"
                title={t("chat_message.regenerate")}
                type="button"
                variant="ghost"
              >
                <AppearanceIcon slot="action/rotate_cw" fallback={RefreshCw} className={cn("size-3.5", regenerating && "animate-spin")} />
              </Button>
            )}
          </div>
        )}

        {canSwitchBranch && (
          <div className="flex shrink-0 items-center gap-0.5 tabular-nums">
            <Button
              aria-label={t("chat_message.previous_branch")}
              disabled={actionDisabled || node.selectIndex <= 0}
              onClick={() => {
                void handleSwitchBranch(node.selectIndex - 1);
              }}
              size="icon-xs"
              title={t("chat_message.previous_branch")}
              type="button"
              variant="ghost"
            >
              <AppearanceIcon slot="action/chevron_left" fallback={ChevronLeft} className="size-3.5" />
            </Button>
            <span className="text-[11px] text-muted-foreground">
              {node.selectIndex + 1}/{node.messages.length}
            </span>
            <Button
              aria-label={t("chat_message.next_branch")}
              disabled={actionDisabled || node.selectIndex >= node.messages.length - 1}
              onClick={() => {
                void handleSwitchBranch(node.selectIndex + 1);
              }}
              size="icon-xs"
              title={t("chat_message.next_branch")}
              type="button"
              variant="ghost"
            >
              <AppearanceIcon slot="action/chevron_right" fallback={ChevronRight} className="size-3.5" />
            </Button>
          </div>
        )}

        <DropdownMenu onOpenChange={open => { if (open) forkAtOpen.current = onFork; }}>
          <DropdownMenuTrigger asChild>
            <Button
              aria-label={t("chat_message.more_actions")}
              onPointerDownCapture={captureSelection}
              onKeyDownCapture={event => {
                if (["Enter", " ", "ArrowDown"].includes(event.key)) captureSelection(event);
              }}
              disabled={actionDisabled}
              size="icon-xs"
              title={t("chat_message.more_actions")}
              type="button"
              variant="ghost"
            >
              <AppearanceIcon slot="action/ellipsis" fallback={Ellipsis} className="size-3.5" />
            </Button>
          </DropdownMenuTrigger>
          <DropdownMenuContent align={alignRight ? "end" : "start"} onCloseAutoFocus={(event) => {
            if (quoting.current) event.preventDefault();
            quoting.current = false;
          }}>
            {onQuote && citation.trim() && (
              <DropdownMenuItem onSelect={() => {
                quoting.current = true;
                const stopped = citation === menuText.body && message.stoppedBodySlots?.length && onInsertDraft
                  ? stoppedReplyQuote(message) : null;
                if (stopped && stopped.body === citation && onInsertDraft) onInsertDraft(stopped.text, stopped.quotes);
                else onQuote(citation);
              }}>
                <Quote className="size-3.5" />
                {t(menuText.selected ? "configuration.quote_selection" : "configuration.quote_message")}
              </DropdownMenuItem>
            )}
            {menuText.body.trim() && (
              <DropdownMenuItem onSelect={() => void handleCopy(menuText.body, t("chat_message.copy_visible"))}>
                <AppearanceIcon slot="action/copy" fallback={Copy} className="size-3.5" />
                {t("chat_message.copy_visible")}
              </DropdownMenuItem>
            )}
            {compact && hasReviewActions && (
              <>
                {reviewActions(true)}
                <DropdownMenuSeparator />
              </>
            )}
            {onOpenContextUsage && <DropdownMenuItem onSelect={() => onOpenContextUsage(message.id)}>
              <AppearanceIcon slot="action/layers" fallback={Layers} className="size-3.5" />
              {t("chat_message.usage_open_breakdown")}
            </DropdownMenuItem>}
            <DropdownMenuItem
              disabled={exporting}
              onSelect={() => {
                void handleExportMarkdown(false);
              }}
            >
              <FileDown className="size-3.5" />
              {t("chat_message.export_markdown")}
            </DropdownMenuItem>
            <DropdownMenuItem
              disabled={exporting}
              onSelect={() => {
                void handleExportMarkdown(true);
              }}
            >
              <FileDown className="size-3.5" />
              {t("chat_message.export_markdown_with_reasoning")}
            </DropdownMenuItem>
            {onFork && (
              <DropdownMenuItem
                disabled={actionDisabled}
                onSelect={() => {
                  void handleFork();
                }}
              >
                <GitFork className="size-3.5" />
                {t("chat_message.create_fork")}
              </DropdownMenuItem>
            )}
            {onDelete && (
              <DropdownMenuItem
                variant="destructive"
                disabled={actionDisabled}
                onSelect={() => {
                  void handleDelete();
                }}
              >
                <Trash2 className="size-3.5" />
                {t("chat_message.delete")}
              </DropdownMenuItem>
            )}
          </DropdownMenuContent>
        </DropdownMenu>
        {manualCopy && (
          <Dialog open onOpenChange={open => { if (!open) setManualCopy(undefined); }}>
            <DialogContent className="max-h-[90dvh] overflow-y-auto">
              <DialogHeader>
                <DialogTitle>{manualCopy.title}</DialogTitle>
                <DialogDescription>{t("chat_message.copy_failed")}</DialogDescription>
              </DialogHeader>
              <Textarea
                readOnly
                aria-label={manualCopy.title}
                value={manualCopy.text}
                onFocus={event => event.currentTarget.select()}
                className="max-h-[55dvh] select-text"
              />
            </DialogContent>
          </Dialog>
        )}
        {hasResultVersion && (
          <Button type="button" size="sm" variant="ghost" className="h-auto min-h-8 max-w-full whitespace-normal text-primary" disabled={actionDisabled}
            onClick={() => void handleSwitchBranch(resultVersion)}>
            {t("configuration.view_reply", { version: resultVersion + 1 })}
          </Button>
        )}
        {confirmDeletion && (
          <Dialog open onOpenChange={open => !open && setConfirmDeletion(null)}>
            <DialogContent>
              <DialogHeader>
                <DialogTitle>
                  {t(confirmDeletion.impact ? "chat_message.delete_branch_title" : "chat_message.delete_confirm")}
                </DialogTitle>
                <DialogDescription>
                  {confirmDeletion.impact && (
                    <span className="block">{t("chat_message.delete_following", { count: confirmDeletion.impact.count })}</span>
                  )}
                  {confirmDeletion.related && t(confirmDeletion.impact
                    ? "chat_message.delete_branch_requests" : "page:context.deleteNotice")}
                </DialogDescription>
              </DialogHeader>
              <DialogFooter>
                <Button variant="ghost" onClick={() => setConfirmDeletion(null)}>{t("page:context.cancel")}</Button>
                {confirmDeletion.related && onOpenContextUsage && (
                  <Button variant="outline" onClick={() => { setConfirmDeletion(null); onOpenContextUsage(message.id); }}>
                    {t("page:context.manageRelated")}
                  </Button>
                )}
                <Button variant="destructive" onClick={() => void handleDelete()}>
                  {t(confirmDeletion.impact ? "chat_message.delete_branch_confirm" : "chat_message.delete")}
                </Button>
              </DialogFooter>
            </DialogContent>
          </Dialog>
        )}
      </div>
    );
  },
);

const ChatMessageNerdLineRow = React.memo(
  ({
    message,
    alignRight,
    contextLength,
    onOpenContextUsage,
  }: {
    message: MessageDto;
    alignRight: boolean;
    contextLength?: number | null;
    onOpenContextUsage?: (messageId: string) => void;
  }) => {
    const { t } = useTranslation("message");
    const displaySetting = useSettingsStore((state) => state.settings?.displaySetting);

    if (!displaySetting?.showTokenUsage || !message.usage) {
      return null;
    }

    const { items, details } = getNerdStats(message, contextLength, t);
    if (items.length === 0) return null;

    return (
      <div
        title={details}
        className={cn(
          "flex w-full flex-wrap items-center gap-x-3 gap-y-1 text-xs text-muted-foreground",
          alignRight ? "justify-end" : "justify-start",
        )}
      >
        {items.map((item) => (
          <div key={item.key} className="inline-flex items-center gap-1">
            {item.icon}
            <span>{item.label}</span>
          </div>
        ))}
        {onOpenContextUsage ? (
          <button
            type="button"
            onClick={() => onOpenContextUsage(message.id)}
            data-testid="nerd-line-open-context-breakdown"
            className="inline-flex items-center gap-1 underline-offset-2 hover:text-foreground hover:underline"
          >
            {t("chat_message.usage_open_breakdown")}
          </button>
        ) : null}
      </div>
    );
  },
);

export const ChatMessage = React.memo(
  ({
    conversationId,
    node,
    message,
    loading = false,
    codexGenerating = false,
    result,
    isLastMessage = false,
    confirmRegeneration,
    isCliSession = false,
    attachedSend = null,
    onContinueAttachedSend,
    onCancelAttachedSend,
    assistant,
    model,
    translating = false,
    onQuote,
    onInsertDraft,
    expectedWorkspace,
    timelineNodes,
    getTimelineNodes,
    resultVersion = -1,
    linkedTavernSources,
    onEdit,
    onRegenerate,
    onSelectBranch,
    onDelete,
    skipDeleteConfirm = false,
    onFork,
    onOpenContextUsage,
    onToggleFavorite,
    onTranslate,
    onClearTranslation,
    onRerollDice,
    onToolApproval,
    toolWait,
    contextMarks,
    contextPartDisplay,
    expandedCollapsedPartKeys,
    onToggleCollapsedPartGroup,
    originalPartKeys,
    onToggleOriginalPart,
  }: ChatMessageProps) => {
    const { t } = useTranslation("message");
    const isUser = message.role === "USER";
    const hasScriptSources = useSettingsStore((state) =>
      !!state.settings?.tavern?.scriptSources?.some((key) => linkedTavernSources?.includes(key)) ||
      scriptCounts(state.settings?.tavern?.globalScripts, true).active > 0);
    const diceResults = React.useMemo(() => (isUser ? diceResultsOfParts(message.parts) : null), [isUser, message.parts]);
    const historyStatus = message.role === "ASSISTANT" && message.cliHistoryStatus !== "action" &&
      message.cliHistoryStatus !== "stale" && message.cliHistoryStatus !== "unsent" &&
      message.cliHistoryStatus !== "manual" && message.cliHistoryStatus !== "cancelled" ? message.cliHistoryStatus : null;
    const matchingAttached = isUser && !loading && attachedSend?.messageId === message.id ? attachedSend : null;
    const cancelledUnsent = isUser && !loading && !matchingAttached && message.cliHistoryStatus === "cancelled";
    const hasDeliveryStatus = hasCliDeliveryStatus(message);
    const hasMessageContent = message.parts.some(hasRenderablePart) || Boolean(message.stopReason || historyStatus || hasDeliveryStatus || result);
    const showActions = isLastMessage ? !loading : hasMessageContent;
    const citationUrlMap = React.useMemo(() => buildCitationUrlMap(message.parts), [message.parts]);
    const handleClickCitation = React.useCallback(
      (citationId: string) => {
        const url = citationUrlMap.get(citationId.trim());
        if (!url || typeof window === "undefined") return;
        window.open(url, "_blank", "noopener,noreferrer");
      },
      [citationUrlMap],
    );
    const handleReroll = React.useMemo(
      () => (onRerollDice && !loading ? () => onRerollDice(message.id) : undefined),
      [loading, message.id, onRerollDice],
    );
    const handleTranslate = React.useMemo(
      () => (onTranslate ? (language: string) => onTranslate(message.id, language) : undefined),
      [message.id, onTranslate],
    );
    const handleClearTranslation = React.useMemo(
      () => (onClearTranslation ? () => onClearTranslation(message.id) : undefined),
      [message.id, onClearTranslation],
    );
    const singleUserShortenedIndex = React.useMemo(() => {
      if (!isUser || !contextMarks || contextMarks.length === 0) return null;
      let textIndex: number | null = null;
      for (let index = 0; index < message.parts.length; index++) {
        const mark = contextMarks[index];
        if (!mark) continue;
        if (mark.kind === "COLLAPSE") return null;
        if (mark.kind === "TEXT" && message.parts[index]?.type === "text") {
          if (textIndex !== null) return null;
          textIndex = index;
        }
      }
      return textIndex;
    }, [isUser, contextMarks, message.parts]);
    const singleUserShowingOriginal =
      singleUserShortenedIndex !== null &&
      Boolean(originalPartKeys?.has(contextPartKey(message.id, singleUserShortenedIndex)));
    const copyParts = React.useMemo(
      () =>
        contextMarks && contextMarks.length > 0
          ? buildVisiblePartsForCopy(
              message.parts,
              contextMarks,
              expandedCollapsedPartKeys,
              originalPartKeys,
              message.id,
            )
          : undefined,
      [contextMarks, expandedCollapsedPartKeys, message.id, message.parts, originalPartKeys],
    );
    const originalQuoteText = React.useMemo(() => {
      if (!contextMarks || contextMarks.length === 0) return undefined;
      const hasShortenedOrCollapsed = contextMarks.some(
        (mark) => mark.kind === "TEXT" || mark.kind === "COLLAPSE",
      );
      if (!hasShortenedOrCollapsed) return undefined;
      return stripTitleFromParts(message.parts, message.role)
        .filter((part): part is Extract<UIMessagePart, { type: "text" }> => part.type === "text")
        .map((part) => part.text)
        .filter((text) => text.trim().length > 0)
        .join("\n\n")
        .trim();
    }, [contextMarks, message.parts, message.role]);

    if (isNoticeOnly(message)) {
      return null;
    }

    if (message.isContextCheckpoint) {
      return (
        <ChatMessageCheckpoint
          message={message}
          onEdit={onEdit}
          onDelete={onDelete}
        />
      );
    }

    return (
      <div
        className={cn("flex flex-col gap-4", isUser ? "items-end" : "items-start")}
        data-message-role={message.role.toLowerCase()}
        data-message-loading={loading || undefined}
      >
        <div className="flex w-full flex-col gap-2">
          <ChatMessageAvatarRow
            message={message}
            hasMessageContent={hasMessageContent}
            loading={loading}
            assistant={assistant}
            model={model}
          />

          <div className={cn("flex w-full", isUser ? "justify-end" : "justify-start")}>
            <div
              data-message-bubble
              data-author={isUser ? "user" : "assistant"}
              className={cn(
                "flex flex-col gap-2 text-sm",
                isUser ? "max-w-[85%] rounded-xl bg-muted px-3.5 py-2.5" : "w-full",
              )}
            >
              <MessageParts
                conversationId={conversationId}
                messageId={message.id}
                parts={message.parts}
                display={message.display}
                tavernView={!!assistant?.tavernMode && (assistant.tavernScriptsEnabled || hasScriptSources)}
                charts={message.charts}
                loading={loading}
                isCliSession={isCliSession}
                role={message.role}
                onToolApproval={onToolApproval}
                toolWait={toolWait}
                expectedWorkspace={expectedWorkspace}
                onInsertDraft={onInsertDraft}
                onClickCitation={handleClickCitation}
                contextMarks={contextMarks}
                contextPartDisplay={contextPartDisplay}
                expandedCollapsedPartKeys={expandedCollapsedPartKeys}
                onToggleCollapsedPartGroup={onToggleCollapsedPartGroup}
                originalPartKeys={originalPartKeys}
                onToggleOriginalPart={onToggleOriginalPart}
                hideTextToggleForIndex={singleUserShortenedIndex}
              />

              {result && <ConfigurationChanges key={message.id} result={result} />}
              {result === null && message.role === "ASSISTANT" && <RecordedConfiguration parts={message.parts} />}

              <ChatMessageTranslation
                translation={message.translation}
                translating={translating}
                onClickCitation={handleClickCitation}
              />

              {matchingAttached && (
                <div
                  role="status"
                  data-attached-send={matchingAttached.messageId}
                  className="mt-1 flex flex-col gap-1 border-t border-border/50 pt-1.5 text-xs"
                >
                  <div className="flex flex-wrap items-center gap-x-2.5 gap-y-1">
                    <span className="font-medium text-destructive">{t("chat_message.attached_send_unsent")}</span>
                    {matchingAttached.holdReason !== "WAITING_SOURCE" && matchingAttached.canContinueWithConfirm && onContinueAttachedSend && (
                      <button
                        type="button"
                        data-testid="attached-send-continue"
                        onClick={() => void onContinueAttachedSend(matchingAttached)}
                        className="min-h-8 font-medium text-primary hover:underline"
                      >
                        {t(matchingAttached.holdReason === "HISTORY_CHOICE" ? "input:workspace.reconnect"
                          : "chat_message.attached_send_continue")}
                      </button>
                    )}
                    {onCancelAttachedSend && (
                      <button
                        type="button"
                        data-testid="attached-send-cancel"
                        onClick={() => void onCancelAttachedSend(matchingAttached.messageId)}
                        className="min-h-8 font-medium text-primary hover:underline"
                      >
                        {t("chat_message.attached_send_cancel")}
                      </button>
                    )}
                  </div>
                  {matchingAttached.holdReason === "WAITING_SOURCE" || matchingAttached.holdReason === "HISTORY_CHOICE" ? (
                    <p>{t(matchingAttached.holdReason === "WAITING_SOURCE" ? "input:workspace.history.WAITING_SOURCE"
                      : "input:workspace.history.NEEDS_CHOICE")}</p>
                  ) : matchingAttached.targetChanged && matchingAttached.canContinueWithConfirm ? (
                    <p>{t("page:conversations.cli.attached_send_target_changed")}</p>
                  ) : matchingAttached.reason ? (
                    <p className="text-[11px] text-muted-foreground">{matchingAttached.reason}</p>
                  ) : null}
                </div>
              )}

              {cancelledUnsent && (
                <div
                  role="status"
                  data-attached-send-cancelled={message.id}
                  className="mt-1 border-t border-border/40 pt-1 text-[11px] text-muted-foreground"
                >
                  {t("chat_message.attached_send_cancelled")}
                </div>
              )}

              {!loading && hasDeliveryStatus && (
                <CliDeliveryStatus
                  conversationId={conversationId}
                  message={message}
                  timelineNodes={timelineNodes ?? getTimelineNodes?.()}
                  onInsertDraft={onInsertDraft}
                  onEditMessage={onEdit}
                  onOpenContextUsage={onOpenContextUsage}
                />
              )}
              {!loading && !isUser && message.stopReason &&
                !(hasDeliveryStatus && message.stopReason === "incomplete") ? (
                <div
                  role="status"
                  data-stop-reason={message.stopReason}
                  className="mt-1 inline-flex w-fit items-center gap-1.5 rounded-md border border-amber-500/30 bg-amber-500/10 px-2.5 py-1 text-xs text-muted-foreground"
                >
                  <AlertCircle className="size-3.5 shrink-0 text-amber-600 dark:text-amber-400" />
                  <span>{t(`chat_message.stop_reason_${message.stopReason}`)}</span>
                </div>
              ) : null}
            </div>
          </div>
          {singleUserShortenedIndex !== null && onToggleOriginalPart && (
            <div className="flex w-full justify-end">
              <ContextShortenedToggle
                showingOriginal={singleUserShowingOriginal}
                onToggle={(trigger) => onToggleOriginalPart(singleUserShortenedIndex, trigger)}
              />
            </div>
          )}
        </div>

        {diceResults && diceResults.length > 0 ? (
          <DiceBar
            results={diceResults}
            onReroll={handleReroll}
          />
        ) : null}

        {showActions && (
          // Offset half the difference between the 24px button and its 14px icon.
          <div data-message-actions className={cn("w-full min-w-0 text-muted-foreground", isUser ? "-mr-1.25" : "-ml-1.25")}>
            <ChatMessageActionsRow
              conversationId={conversationId}
              node={node}
              message={message}
              loading={loading}
              isCliSession={isCliSession}
              alignRight={isUser}
              confirmRegeneration={matchingAttached ? false : confirmRegeneration}
              onQuote={onQuote}
              onInsertDraft={onInsertDraft}
              resultVersion={resultVersion}
              onEdit={onEdit}
              onRegenerate={onRegenerate}
              onSelectBranch={onSelectBranch}
              onDelete={onDelete}
              skipDeleteConfirm={skipDeleteConfirm}
              onFork={onFork}
              onToggleFavorite={onToggleFavorite}
              onOpenContextUsage={onOpenContextUsage}
              onTranslate={handleTranslate}
              onClearTranslation={handleClearTranslation}
              copyParts={copyParts}
              originalQuoteText={originalQuoteText}
            />
          </div>
        )}

        <ChatMessageAnnotationsRow annotations={message.annotations} alignRight={isUser} />

        {conversationId && message.hasCodexDetails && (
          <CodexDetail conversation={conversationId} message={message} generating={codexGenerating} />
        )}
        <ChatMessageNerdLineRow
          message={message}
          alignRight={isUser}
          contextLength={message.contextLength ?? model?.contextLength}
          onOpenContextUsage={onOpenContextUsage}
        />
      </div>
    );
  },
);
