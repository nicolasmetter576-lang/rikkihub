import { AppearanceIcon } from "~/components/appearance-icon";
import * as React from "react";
import { CodexDetail } from "../input/codex-controls";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";

import {
  AlertCircle,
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
  MessageDto,
  MessageNodeDto,
  ProviderModel,
  UIMessagePart,
} from "~/types";

import { toast } from "sonner";
import { agyEditableBody } from "~/lib/cli";
import { copyTextToClipboard } from "~/lib/clipboard";
import { stripTitleFromParts } from "~/lib/message-title";
import { convertMessageToMarkdown, downloadMarkdown } from "~/lib/export-markdown";
import { cn } from "~/lib/utils";
import { messageUsageStats, reportedTokenCount, type UsageMessage } from "~/lib/message-usage";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import api from "~/services/api";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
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
import { MessageParts } from "./message-part";

interface ChatMessageProps {
  linkedTavernSources?: string[];
  result?: ConfigurationResult | null;
  resultVersion?: number;
  onQuote?: (text: string) => void;
  conversationId?: string;
  node: MessageNodeDto;
  message: MessageDto;
  loading?: boolean;
  codexGenerating?: boolean;
  isLastMessage?: boolean;
  confirmRegeneration?: boolean;
  isCliSession?: boolean;
  canEditAgyHistory?: boolean;
  assistant?: AssistantProfile | null;
  model?: ProviderModel | null;
  translating?: boolean;
  onEdit?: (message: MessageDto) => void | Promise<void>;
  onRegenerate?: (messageId: string) => void | Promise<void>;
  onSelectBranch?: (
    nodeId: string, selectIndex: number, expected: { expectedCurrentId: string; expectedTargetId: string },
  ) => void | Promise<void>;
  onDelete?: (messageId: string) => void | Promise<void>;
  skipDeleteConfirm?: boolean;
  onFork?: (messageId: string) => void | Promise<void>;
  onOpenContextUsage?: (messageId: string) => void;
  onToggleFavorite?: (nodeId: string) => void | Promise<void>;
  onTranslate?: (messageId: string, language: string) => void | Promise<void>;
  onClearTranslation?: (messageId: string) => void | Promise<void>;
  /** Given only for the latest user message: rolls its dice again and regenerates the reply. */
  onRerollDice?: (messageId: string) => Promise<void>;
  onToolApproval?: (
    toolCallId: string,
    approved: boolean,
    reason: string,
    answer?: string,
    options?: { messageId?: string; partIndex?: number; expectedScriptSha256?: string },
  ) => void | Promise<void>;
}

const NO_QUBAGU_RECORDS: QubaguPartRecord[] = [];

function hasRenderablePart(part: UIMessagePart): boolean {
  switch (part.type) {
    case "text":
      return part.text.trim().length > 0;
    case "image":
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
  }
}

function formatPartForCopy(part: UIMessagePart, t: TFunction): string | null {
  switch (part.type) {
    case "text":
      return part.text;
    case "image":
      return `[${t("chat_message.copy_image")}] ${part.url}`;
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
  }
}

function buildCopyText(parts: UIMessagePart[], t: TFunction): string {
  return parts
    .map((part) => formatPartForCopy(part, t))
    .filter((value): value is string => Boolean(value && value.trim().length > 0))
    .join("\n\n")
    .trim();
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
    canEditAgyHistory = false,
    alignRight,
    confirmRegeneration,
    onQuote,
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
  }: {
    conversationId?: string;
    node: MessageNodeDto;
    message: MessageDto;
    loading: boolean;
    isCliSession?: boolean;
    canEditAgyHistory?: boolean;
    alignRight: boolean;
    confirmRegeneration?: boolean;
    onQuote?: ChatMessageProps["onQuote"];
    resultVersion: number;
    onEdit?: (message: MessageDto) => void | Promise<void>;
    onRegenerate?: (messageId: string) => void | Promise<void>;
    onSelectBranch?: ChatMessageProps["onSelectBranch"];
    onDelete?: (messageId: string) => void | Promise<void>;
    skipDeleteConfirm?: boolean;
    onFork?: (messageId: string) => void | Promise<void>;
    onToggleFavorite?: (nodeId: string) => void | Promise<void>;
    onTranslate?: (language: string) => void | Promise<void>;
    onClearTranslation?: () => void | Promise<void>;
    onOpenContextUsage?: (messageId: string) => void;
  }) => {
    const { t } = useTranslation("message");
    const [regenerating, setRegenerating] = React.useState(false);
    const [switchingBranch, setSwitchingBranch] = React.useState(false);
    const [deleting, setDeleting] = React.useState(false);
    const [confirmRelated, setConfirmRelated] = React.useState(false);
    const [forking, setForking] = React.useState(false);
    const [favoriting, setFavoriting] = React.useState(false);
    const quoting = React.useRef(false);
    const [citation, setCitation] = React.useState<{ text: string; selected: boolean } | null>(null);

    const captureSelection = (event: React.SyntheticEvent<HTMLButtonElement>) => {
      if (!onQuote) return;
      const selection = window.getSelection();
      const bubble = event.currentTarget.closest("[data-message-role]")?.querySelector("[data-message-bubble]");
      const parts = Array.from(bubble?.querySelectorAll<HTMLElement>(':scope > [data-part="text"]') ?? []);
      if (selection && !selection.isCollapsed && parts.some(part =>
        part.contains(selection.anchorNode) && part.contains(selection.focusNode))) {
        const text = selection.toString();
        setCitation(text.trim() ? { text, selected: true } : null);
        return;
      }
      const text = parts.map(part => part.innerText).join("\n");
      setCitation(text.trim() ? { text, selected: false } : null);
    };

    const handleCopy = React.useCallback(async () => {
      const text = buildCopyText(stripTitleFromParts(message.parts, message.role), t);
      if (!text) return;

      try {
        await copyTextToClipboard(text);
      } catch {
        // Ignore copy failures to keep action row interaction uninterrupted.
      }
    }, [message.parts, t]);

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
        } catch {
          toast.error(t("chat_message.branch_changed"));
        } finally {
          setSwitchingBranch(false);
        }
      },
      [node, message.id, onSelectBranch, t],
    );

    const handleDelete = React.useCallback(async (confirmed = false) => {
      if (!onDelete) return;
      setDeleting(true);
      try {
        if (!confirmed && conversationId && onOpenContextUsage) {
          const result = await api.get<{ related: boolean }>(
            `conversations/${conversationId}/context/related/${message.id}`,
            { cache: "no-store", retry: 0 },
          ).catch(() => null);
          if (result?.related) {
            setConfirmRelated(true);
            return;
          }
        }
        if (!confirmed && !skipDeleteConfirm && !window.confirm(t("chat_message.delete_confirm"))) return;
        await onDelete(message.id);
      } finally {
        setDeleting(false);
      }
    }, [conversationId, message.id, onDelete, onOpenContextUsage, skipDeleteConfirm, t]);

    const handleFork = React.useCallback(async () => {
      if (!onFork) return;

      setForking(true);
      try {
        await onFork(message.id);
      } finally {
        setForking(false);
      }
    }, [message.id, onFork]);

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
        ? canEditAgyHistory && agyEditableBody(message) !== null
        : hasEditableContent(message.parts));
    const canTranslate = Boolean(onTranslate) && message.role === "ASSISTANT";
    const activations = React.useMemo(
      () => (message.role === "ASSISTANT" ? activationsOfParts(message.parts) : null),
      [message.role, message.parts],
    );
    const qubaguRecords = React.useMemo(
      () => (!isCliSession && message.role === "ASSISTANT" ? qubaguRecordsOfParts(message.parts) : NO_QUBAGU_RECORDS),
      [isCliSession, message.role, message.parts],
    );
    const actionDisabled =
      loading || switchingBranch || regenerating || deleting || forking || favoriting;

    return (
      <div
        className={cn(
          "flex w-full items-center gap-1",
          resultVersion >= 0 && "flex-wrap",
          alignRight ? "justify-end" : "justify-start",
        )}
      >
        <Button
          aria-label={t("chat_message.copy_message")}
          disabled={actionDisabled}
          onClick={() => {
            void handleCopy();
          }}
          size="icon-xs"
          title={t("chat_message.copy")}
          type="button"
          variant="ghost"
        >
          <AppearanceIcon slot="action/copy" fallback={Copy} className="size-3.5" />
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
            onClearTranslation={onClearTranslation ?? (() => {})}
          />
        ) : null}

        {activations ? <ActivationsButton summary={activations} disabled={actionDisabled} alignRight={alignRight} /> : null}

        {!isCliSession && message.role === "ASSISTANT" ? (
          <QubaguButton messageId={message.id} records={qubaguRecords} disabled={actionDisabled} alignRight={alignRight} />
        ) : null}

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

        {canSwitchBranch && (
          <>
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
          </>
        )}

        <DropdownMenu>
          <DropdownMenuTrigger asChild>
            <Button
              aria-label={t("chat_message.more_actions")}
              onPointerDownCapture={captureSelection}
              onKeyDownCapture={captureSelection}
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
            {onQuote && citation && (
              <DropdownMenuItem onSelect={() => { quoting.current = true; onQuote(citation.text); }}>
                <Quote className="size-3.5" />
                {t(citation.selected ? "configuration.quote_selection" : "configuration.quote_message")}
              </DropdownMenuItem>
            )}
            {onOpenContextUsage && <DropdownMenuItem onSelect={() => onOpenContextUsage(message.id)}>
              <AppearanceIcon slot="action/layers" fallback={Layers} className="size-3.5" />
              {t("chat_message.usage_open_breakdown")}
            </DropdownMenuItem>}
            <DropdownMenuItem
              onSelect={() => {
                const content = convertMessageToMarkdown(message, false);
                downloadMarkdown(content, `message-${message.id}.md`);
              }}
            >
              <FileDown className="size-3.5" />
              {t("chat_message.export_markdown")}
            </DropdownMenuItem>
            <DropdownMenuItem
              onSelect={() => {
                const content = convertMessageToMarkdown(message, true);
                downloadMarkdown(content, `message-${message.id}.md`);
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
        {canSwitchBranch && resultVersion >= 0 && (
          <Button type="button" size="sm" variant="ghost" className="text-primary" disabled={actionDisabled}
            onClick={() => void handleSwitchBranch(resultVersion)}>
            {t("configuration.view_reply", { version: resultVersion + 1 })}
          </Button>
        )}
        {confirmRelated && onOpenContextUsage && (
          <Dialog open onOpenChange={setConfirmRelated}>
            <DialogContent>
              <DialogHeader>
                <DialogTitle>{t("chat_message.delete_confirm")}</DialogTitle>
                <DialogDescription>{t("page:context.deleteNotice")}</DialogDescription>
              </DialogHeader>
              <DialogFooter>
                <Button variant="ghost" onClick={() => setConfirmRelated(false)}>{t("page:context.cancel")}</Button>
                <Button variant="outline" onClick={() => { setConfirmRelated(false); onOpenContextUsage(message.id); }}>
                  {t("page:context.manageRelated")}
                </Button>
                <Button variant="destructive" onClick={() => { setConfirmRelated(false); void handleDelete(true); }}>
                  {t("chat_message.delete")}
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
    canEditAgyHistory = false,
    assistant,
    model,
    translating = false,
    onQuote,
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
  }: ChatMessageProps) => {
    const { t } = useTranslation("message");
    const isUser = message.role === "USER";
    const hasScriptSources = useSettingsStore((state) =>
      !!state.settings?.tavern?.scriptSources?.some((key) => linkedTavernSources?.includes(key)) ||
      scriptCounts(state.settings?.tavern?.globalScripts, true).active > 0);
    const diceResults = React.useMemo(() => (isUser ? diceResultsOfParts(message.parts) : null), [isUser, message.parts]);
    const historyStatus = message.role === "ASSISTANT" && message.cliHistoryStatus !== "action" &&
      message.cliHistoryStatus !== "stale" && message.cliHistoryStatus !== "unsent" ? message.cliHistoryStatus : null;
    const hasMessageContent = message.parts.some(hasRenderablePart) || Boolean(message.stopReason || historyStatus || result);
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

    if (message.isContextCheckpoint) {
      return (
        <ChatMessageCheckpoint
          message={message}
          onEdit={isCliSession && !canEditAgyHistory ? undefined : onEdit}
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
                onClickCitation={handleClickCitation}
              />

              {result && <ConfigurationChanges key={message.id} result={result} />}
              {result === null && message.role === "ASSISTANT" && <RecordedConfiguration parts={message.parts} />}

              <ChatMessageTranslation
                translation={message.translation}
                translating={translating}
                onClickCitation={handleClickCitation}
              />

              {!loading && message.role === "ASSISTANT" && historyStatus && (
                <div
                  role="status"
                  data-cli-history={historyStatus}
                  className={cn("flex flex-wrap items-center gap-x-2 text-xs",
                    historyStatus === "uncertain" ? "text-destructive" : "text-muted-foreground")}
                >
                  <span>{t(`chat_message.cli_history_${historyStatus}`)}</span>
                  {onOpenContextUsage && (
                    <button
                      type="button"
                      className="inline-flex items-center py-1 underline-offset-2 hover:text-foreground hover:underline"
                      onClick={() => onOpenContextUsage(message.id)}
                    >
                      {t("chat_message.usage_open_breakdown")}
                      <ChevronRight className="size-3" />
                    </button>
                  )}
                </div>
              )}
              {!loading && !isUser && message.stopReason &&
                !(historyStatus === "uncertain" && message.stopReason === "incomplete") ? (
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
        </div>

        {diceResults && diceResults.length > 0 ? (
          <DiceBar
            results={diceResults}
            onReroll={onRerollDice && !loading ? () => onRerollDice(message.id) : undefined}
          />
        ) : null}

        {showActions && (
          // Offset half the difference between the 24px button and its 14px icon.
          <div data-message-actions className={isUser ? "-mr-1.25" : "-ml-1.25"}>
            <ChatMessageActionsRow
              conversationId={conversationId}
              node={node}
              message={message}
              loading={loading}
              isCliSession={isCliSession}
              canEditAgyHistory={canEditAgyHistory}
              alignRight={isUser}
              confirmRegeneration={confirmRegeneration}
              onQuote={onQuote}
              resultVersion={resultVersion}
              onEdit={onEdit}
              onRegenerate={onRegenerate}
              onSelectBranch={onSelectBranch}
              onDelete={onDelete}
              skipDeleteConfirm={skipDeleteConfirm}
              onFork={onFork}
              onToggleFavorite={onToggleFavorite}
              onOpenContextUsage={onOpenContextUsage}
              onTranslate={
                onTranslate ? (language) => onTranslate(message.id, language) : undefined
              }
              onClearTranslation={
                onClearTranslation ? () => onClearTranslation(message.id) : undefined
              }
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
          contextLength={model?.contextLength ?? message.contextLength}
          onOpenContextUsage={onOpenContextUsage}
        />
      </div>
    );
  },
);
