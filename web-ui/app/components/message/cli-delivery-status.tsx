import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import { ChevronRight, Copy } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import { scrollToConversationMessage } from "~/components/conversation-quick-jump";
import {
  readWorkVersion,
  WorkContactContext,
  type WorkDeliveryItem,
  type WorkSupplementTarget,
} from "~/hooks/use-work";
import { copyTextToClipboard } from "~/lib/clipboard";
import { extractMissingRanges, extractMissingSuffix, type InsertDraft, type StoppedQuote } from "~/lib/draft-insertion";
import { stripMessageTitle } from "~/lib/message-title";
import { cn } from "~/lib/utils";
import api from "~/services/api";
import type { CliInputDto, MessageDto, MessageNodeDto, UIMessagePart } from "~/types";

const NON_DISPLAY_CLI_HISTORY = new Set(["action", "stale", "unsent", "manual", "cancelled"]);
const KNOWN_CLI_HISTORY = new Set([
  "restored",
  "partial",
  "disabled",
  "lost",
  "lost_partial",
  "lost_restored",
  "uncertain",
  "compressed",
  "input_partial",
]);

type DeliveryState = "full" | "partial" | "missing" | "reference" | "unknown";

interface TurnWorkDeliveryResponse {
  matched: boolean;
  matchedInputIndices?: number[];
  taskId?: string | null;
  attempt?: number | null;
  items?: WorkDeliveryItem[];
  supplement?: WorkSupplementTarget | null;
}

interface ExtractedClip {
  text: string;
  exactMissing: boolean;
}

interface DisplayDeliveryRow {
  key: string;
  kind: string;
  labelDetail: string | null;
  callContinuation: boolean;
  state: DeliveryState;
  retainedBytes: number | null;
  totalBytes: number;
  isGap: boolean;
  isWork: boolean;
  workItem?: WorkDeliveryItem;
  messageClip?: ExtractedClip | null;
  clipStamp?: string;
  inputIndex?: number;
  scope?: string;
  sourceId?: string;
  stoppedQuote?: ReturnType<typeof stoppedReplyQuote>;
  coveredBy?: "full" | "partial";
  unlocatableSource: boolean;
  canInsert: boolean;
}

function normalizeStatus(status?: string | null): DeliveryState {
  switch (status) {
    case "full": return "full";
    case "partial": return "partial";
    case "missing": return "missing";
    case "reference": return "reference";
    default: return "unknown";
  }
}

function isCurrentQuestionItem(item: CliInputDto): boolean {
  return (!item.scope || item.scope === "current") && item.kind === "text" && Boolean(item.messageId) && (item.role == null || item.role === "user");
}

export function hasCliDeliveryStatus(message: MessageDto): boolean {
  if (message.stoppedBodySlots || message.cliNotices?.length) return true;
  if (message.role !== "ASSISTANT" && !message.cliInput?.length) return false;
  const status = message.cliHistoryStatus;
  if (message.role === "ASSISTANT" && status && !NON_DISPLAY_CLI_HISTORY.has(status)) return true;
  return Boolean(
    message.cliInput?.some((item) => {
      const state = normalizeStatus(item.status);
      return state === "partial" || state === "missing";
    }),
  );
}

function findMessageById(nodes: readonly MessageNodeDto[] | undefined, id?: string | null): MessageDto | undefined {
  if (!nodes?.length || !id) return undefined;
  for (const node of nodes) {
    const selected = node.messages[node.selectIndex] ?? node.messages[0];
    if (selected?.id === id) return selected;
  }
  return undefined;
}

/**
 * Finds the immediately preceding user message for this assistant turn without ever crossing
 * an earlier assistant reply (so work deliveries or multi-reply turns never steal an earlier question).
 */
function findAdjacentUserMessage(
  nodes: readonly MessageNodeDto[] | undefined,
  assistantId: string,
): MessageDto | undefined {
  if (!nodes?.length) return undefined;
  const index = nodes.findIndex((node) => node.messages.some((msg) => msg.id === assistantId));
  if (index <= 0) return undefined;
  for (let i = index - 1; i >= 0; i--) {
    const node = nodes[i];
    const msg = node.messages[node.selectIndex] ?? node.messages[0];
    if (!msg || msg.isContextCheckpoint) continue;
    return msg.role === "USER" ? msg : undefined;
  }
  return undefined;
}

function rawBodyText(message?: MessageDto): string {
  if (!message) return "";
  return message.parts
    .filter((part): part is Extract<UIMessagePart, { type: "text" }> => part.type === "text")
    .map((part) => part.text)
    .join("\n");
}

export function stoppedReplyQuote(message: MessageDto, heading?: string) {
  const quotes: StoppedQuote[] = [];
  let body = "";
  let text = heading ? heading + "\n> " : "> ";
  for (const slot of message.stoppedBodySlots ?? []) {
    const part = message.parts[slot];
    if (part?.type !== "text") continue;
    const value = stripMessageTitle(message.display?.[slot] ?? part.text, true);
    if (!value) continue;
    // A CRLF split across two slots still renders as a single quoted line break.
    const split = body.endsWith("\r") && value.startsWith("\n");
    const start = text.length - (split ? 3 : 0);
    body += value;
    text += (split ? value.slice(1) : value).replace(/\r\n?|\n/g, "\n> ");
    quotes.push({
      sourceId: message.id, slot, start, end: text.length,
      ...(value.includes("\r") && { lineEndings: value.match(/\r\n?|\n/g) ?? [] }),
    });
  }
  return { body, text: text + "\n\n", quotes };
}

function hasToolParts(message: MessageDto): boolean {
  return message.parts.some((part) => part.type === "tool" || part.type === "server_tool");
}

function formatBytes(bytes: number): string {
  return `${bytes.toLocaleString()} B`;
}

function kindKey(kind: string): string {
  switch (kind) {
    case "text":
    case "document":
    case "history":
    case "work":
    case "tool":
    case "reference":
    case "request":
      return kind;
    default:
      return "other";
  }
}

function extractWorkItemClip(item: WorkDeliveryItem, rawText: string): ExtractedClip | null {
  if (!rawText) return null;
  const actualBytes = new TextEncoder().encode(rawText).length;
  const matchesBytes = item.totalBytes <= 0 || actualBytes === item.totalBytes;
  if (item.delivered === "missing") {
    return { text: rawText, exactMissing: matchesBytes };
  }
  if (item.delivered !== "partial") {
    return { text: rawText, exactMissing: false };
  }
  if (!matchesBytes) {
    return { text: rawText, exactMissing: false };
  }
  if (item.missingRanges && item.missingRanges.length > 0) {
    const slice = extractMissingRanges(rawText, item.missingRanges);
    if (slice) return { text: slice, exactMissing: true };
    return { text: rawText, exactMissing: false };
  }
  if (item.missingStartBytes != null) {
    const slice = extractMissingSuffix(rawText, item.missingStartBytes);
    if (slice) return { text: slice, exactMissing: true };
    return { text: rawText, exactMissing: false };
  }
  return { text: rawText, exactMissing: false };
}

function blockedSupplementKey(mode?: string | null): string {
  switch (mode) {
    case "blocked_redirected": return "work.supplementRedirected";
    case "blocked_revoked": return "work.supplementRevoked";
    case "blocked_target_missing": return "work.supplementTargetMissing";
    case "blocked_unconfirmed": return "work.supplementUnconfirmed";
    default: return "work.supplementUnavailable";
  }
}

export interface CliDeliveryStatusProps {
  conversationId?: string;
  message: MessageDto;
  timelineNodes?: readonly MessageNodeDto[];
  onInsertDraft?: InsertDraft;
  onEditMessage?: (message: MessageDto) => void | Promise<void>;
  onOpenContextUsage?: (messageId: string) => void;
}

export function CliDeliveryStatus({
  conversationId,
  message,
  timelineNodes,
  onInsertDraft,
  onEditMessage,
  onOpenContextUsage,
}: CliDeliveryStatusProps) {
  const { t } = useTranslation("message");
  const { t: tPage } = useTranslation("page");
  const { t: tCommon } = useTranslation("common");
  const workContact = React.useContext(WorkContactContext);
  const [expanded, setExpanded] = React.useState(false);
  const [showOriginal, setShowOriginal] = React.useState(false);
  const [openItemKey, setOpenItemKey] = React.useState<string | null>(null);
  const [clips, setClips] = React.useState<Record<string, ExtractedClip | null>>({});
  const [loadingKeys, setLoadingKeys] = React.useState<Record<string, boolean>>({});
  const [busyAction, setBusyAction] = React.useState(false);
  const [clipError, setClipError] = React.useState<string | null>(null);
  const requests = React.useRef(new Set<AbortController>());

  React.useEffect(() => {
    setShowOriginal(false);
    setOpenItemKey(null);
    setClips({});
    setLoadingKeys({});
    setClipError(null);
    const pending = requests.current;
    return () => { for (const request of pending) request.abort(); };
  }, [conversationId, message.id]);

  const inputs = message.cliInput;
  const rawGapItems = React.useMemo(
    () =>
      inputs?.filter((item) => {
        const state = normalizeStatus(item.status);
        return state === "partial" || state === "missing";
      }) ?? [],
    [inputs],
  );

  const historyStatus =
    message.cliHistoryStatus && !NON_DISPLAY_CLI_HISTORY.has(message.cliHistoryStatus)
      ? message.cliHistoryStatus
      : null;
  const uncertain = historyStatus === "uncertain";

  const stopped = message.stoppedBodySlots;
  const stoppedQuote = React.useMemo(
    () => expanded && stopped?.length ? stoppedReplyQuote(message, t("cli_delivery.unfinished_quote")) : null,
    [expanded, message, stopped, t],
  );
  const notices = React.useMemo(() => {
    const keys = new Set<string>();
    const facts = (message.cliNotices ?? []).flatMap(({ kind, call }) => {
      if (!["no_answer_request", "budget_error", "current_summary", "history_summary", "compacted"].includes(kind)) return [];
      const key = kind === "compacted" || kind === "history_summary" ? "chat_message.cli_history_compressed"
        : "cli_delivery." + kind;
      const id = call + "/" + key;
      if (keys.has(id)) return [];
      keys.add(id);
      return [{ id, key, call }];
    });
    if (historyStatus === "compressed" && !facts.some(item => item.key === "chat_message.cli_history_compressed")) {
      facts.push({ id: "compressed", key: "chat_message.cli_history_compressed", call: "initial" });
    }
    return facts;
  }, [historyStatus, message.cliNotices]);

  const headlineKey = React.useMemo(() => {
    if (uncertain) {
      return hasToolParts(message) ? "cli_delivery.tool_interrupted" : "chat_message.cli_history_uncertain";
    }
    const error = notices.find(item => item.key === "cli_delivery.budget_error" || item.key === "cli_delivery.no_answer_request");
    if (error) return error.key;
    const summarized = notices.some(item => item.key === "cli_delivery.current_summary");
    if (!summarized && inputs?.some((item) => isCurrentQuestionItem(item) && normalizeStatus(item.status) === "missing")) {
      return "cli_delivery.question_missing";
    }
    if (inputs?.some((item) => isCurrentQuestionItem(item) && normalizeStatus(item.status) === "partial")) {
      return "cli_delivery.text_partial";
    }
    if (rawGapItems.length > 0 && (!summarized || rawGapItems.some(item => !isCurrentQuestionItem(item)))) {
      return "cli_delivery.material_partial";
    }
    if (stopped) return stopped.length ? "cli_delivery.stopped" : "cli_delivery.stopped_empty";
    if (summarized) return "cli_delivery.current_summary";
    if (notices.length) return notices[0].key;
    if (historyStatus && KNOWN_CLI_HISTORY.has(historyStatus)) {
      return `chat_message.cli_history_${historyStatus}`;
    }
    return historyStatus ? "cli_delivery.status_generic" : null;
  }, [historyStatus, inputs, message, rawGapItems, uncertain, stopped, notices]);

  const primaryUserMessage = React.useMemo(() => {
    if (message.role === "USER") return message;
    const explicitId = inputs?.find(
      (item) =>
        (!item.scope || item.scope === "current") && (item.kind === "text" || item.kind === "document") &&
        Boolean(item.messageId) &&
        (item.role == null || item.role === "user"),
    )?.messageId;
    if (explicitId) {
      const found = findMessageById(timelineNodes, explicitId);
      return found?.role === "USER" ? found : undefined;
    }
    if (!inputs?.length) {
      return findAdjacentUserMessage(timelineNodes, message.id);
    }
    return undefined;
  }, [inputs, message, timelineNodes]);

  const mayHaveWork = Boolean(inputs?.some(item =>
    item.kind === "work" || (item.kind === "reference" && !item.messageId)));

  const turnWork = useQuery({
    queryKey: ["work-turn-delivery", conversationId, message.id, inputs],
    enabled: expanded && Boolean(conversationId && mayHaveWork),
    queryFn: ({ signal }) =>
      api.get<TurnWorkDeliveryResponse>(
        `work/turn-delivery?conversationId=${encodeURIComponent(conversationId!)}&messageId=${encodeURIComponent(message.id)}`,
        { signal, cache: "no-store", retry: 0 },
      ),
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: false,
  });

  const related = useQuery({
    queryKey: ["context-related", conversationId, message.id],
    enabled: expanded && Boolean(conversationId && onOpenContextUsage),
    queryFn: ({ signal }) =>
      api.get<{ related: boolean }>(`conversations/${conversationId}/context/related/${message.id}`, {
        signal,
        cache: "no-store",
        retry: 0,
      }),
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: false,
  });

  const waitingTurnWork = Boolean(expanded && conversationId && mayHaveWork && turnWork.isFetching && !turnWork.data);
  const matchedWork = turnWork.data?.matched ? turnWork.data : null;
  const matchedWorkTask = React.useMemo(() => {
    const taskId = matchedWork?.taskId;
    if (!taskId || !workContact) return undefined;
    return workContact.tasks.find((task) => task.id === taskId)
      ?? workContact.live.find((task) => task.id === taskId);
  }, [matchedWork?.taskId, workContact]);
  const workSupplement = matchedWork?.supplement ?? null;
  const canInsertWorkIntoMain = Boolean(
    workSupplement?.mode === "main_chat_draft" &&
      workSupplement.conversationId &&
      workSupplement.conversationId === conversationId &&
      onInsertDraft,
  );

  const displayRows = React.useMemo<DisplayDeliveryRow[]>(() => {
    if (!inputs?.length || !expanded) return [];
    const bySource = new Map<string, number>();
    inputs.forEach((item, index) => {
      const key = item.sourceKey;
      if (!key || !["full", "partial", "missing"].includes(item.status)) return;
      const previous = bySource.get(key);
      if (previous == null || (item.retainedBytes ?? 0) > (inputs[previous].retainedBytes ?? 0)) bySource.set(key, index);
    });
    const shownReplies = new Set<string>();
    const buildMessageRow = (item: CliInputDto, index: number): DisplayDeliveryRow | null => {
      const state = normalizeStatus(item.status);
      const best = bySource.get(item.sourceKey ?? "");
      const covered = (state === "partial" || state === "missing") && best != null && best !== index;
      const isGap = !covered && (state === "partial" || state === "missing");
      const source = findMessageById(timelineNodes, item.messageId);
      const part = item.part != null ? source?.parts[item.part] : source?.parts.length === 1 ? source.parts[0] : undefined;
      if (item.kind === "history" && item.scope === "history" && item.role === "assistant" && item.messageId &&
          (source?.stoppedBodySlots || (!source && historyStatus === "partial"))) {
        const slot = item.part != null && source?.stoppedBodySlots?.includes(item.part) && part?.type === "text" ? part : null;
        // A complete head or tail receipt cannot locate the missing interval of the original reply.
        if (!slot || new TextEncoder().encode(slot.text).length !== item.totalBytes) {
          if (shownReplies.has(item.messageId)) return null;
          shownReplies.add(item.messageId);
          const quote = slot && source ? stoppedReplyQuote(source, t("cli_delivery.unfinished_quote")) : undefined;
          return {
            key: `stopped:${item.messageId}`, inputIndex: index, sourceId: source?.id, scope: item.scope,
            kind: item.kind, labelDetail: null, callContinuation: item.call === "continuation", state: "unknown",
            retainedBytes: null, totalBytes: item.totalBytes, isGap: true, isWork: false,
            stoppedQuote: quote, messageClip: quote?.body ? { text: quote.body, exactMissing: false } : null,
            unlocatableSource: !quote?.body, canInsert: false,
          };
        }
      }
      const docName = part?.type === "document" && (item.kind === "document" || item.kind === "reference")
        ? part.fileName?.trim() || null : null;
      const clipStamp = isGap && conversationId && item.kind !== "work" ? item.clipStamp ?? undefined : undefined;
      const key = `msg:${index}:${clipStamp ?? item.messageId ?? item.kind}`;
      // Legacy receipts cannot prove which bytes were omitted. Show the source for manual review.
      const legacy = !clipStamp && isGap && source && item.kind !== "work" && part?.type === "text" ? rawBodyText(source) : null;
      const messageClip = clipStamp ? clips[key] : legacy ? { text: legacy, exactMissing: false } : null;
      return {
        key, clipStamp, inputIndex: index, scope: item.scope ?? undefined, sourceId: source?.id,
        coveredBy: covered ? inputs[best].status === "full" ? "full" : "partial" : undefined,
        kind: item.kind,
        labelDetail: docName,
        callContinuation: item.call === "continuation",
        state,
        retainedBytes: item.retainedBytes ?? null,
        totalBytes: item.totalBytes,
        isGap,
        isWork: item.kind === "work",
        messageClip,
        unlocatableSource: isGap && !clipStamp && !messageClip?.text && !(waitingTurnWork && (item.kind === "work" || !item.messageId)),
        canInsert: !!(clipStamp && onInsertDraft && messageClip?.exactMissing !== false),
      };
    };

    const workItems = matchedWork?.items?.filter(item =>
      matchedWork.attempt == null || item.attempt === matchedWork.attempt);
    if (matchedWork && workItems?.length) {
      const rows: DisplayDeliveryRow[] = [];
      const matched = matchedWork.matchedInputIndices && new Set(matchedWork.matchedInputIndices);
      // The ledger expands every envelope of the matched request into one set of delivery items.
      inputs.forEach((item, index) => {
        if (item.kind === "work" && (!matched || matched.has(index))) return;
        if (!item.messageId && item.kind === "reference" && (!matched || matched.has(index))) return;
        const row = buildMessageRow(item, index);
        if (row) rows.push(row);
      });
      for (const wItem of workItems) {
        const state = normalizeStatus(wItem.delivered);
        const isGap = Boolean(wItem.incoming && !wItem.discarded && (state === "partial" || state === "missing"));
        const cached = clips[wItem.key];
        const loadedMissing = wItem.key in clips && (!cached || !cached.text);
        rows.push({
          key: `work:${wItem.key}`,
          kind: "work",
          labelDetail: wItem.label && wItem.label !== "INSTRUCTION" ? wItem.label : null,
          callContinuation: false,
          state,
          retainedBytes: wItem.retainedBytes ?? null,
          totalBytes: wItem.totalBytes,
          isGap,
          isWork: true,
          workItem: wItem,
          messageClip: cached,
          unlocatableSource: isGap && loadedMissing,
          canInsert: isGap && canInsertWorkIntoMain && !loadedMissing,
        });
      }
      return rows;
    }

    return inputs.map(buildMessageRow).filter(row => row != null);
  }, [canInsertWorkIntoMain, conversationId, expanded, inputs, matchedWork, onInsertDraft, timelineNodes, waitingTurnWork, clips, historyStatus, t]);

  const gapRows = React.useMemo(() => displayRows.filter((row) => row.isGap), [displayRows]);
  const legacyClip = React.useMemo<ExtractedClip | null>(() => {
    if (!expanded || inputs?.length || notices.length || stopped) return null;
    const text = rawBodyText(primaryUserMessage);
    return text ? { text, exactMissing: false } : null;
  }, [expanded, inputs?.length, primaryUserMessage, notices.length, stopped]);

  const loadRowClip = React.useCallback(async (row: DisplayDeliveryRow, recheck = false): Promise<ExtractedClip | null> => {
    const item = row.workItem;
    const key = item?.key ?? row.key;
    if (!item && !row.clipStamp) return row.messageClip ?? null;
    if (!recheck && clips[key]) return clips[key];
    const controller = new AbortController();
    requests.current.add(controller);
    setClipError(null);
    setLoadingKeys(prev => ({ ...prev, [key]: true }));
    try {
      const clip = item ? extractWorkItemClip(item, (await readWorkVersion(item.versionId, controller.signal)).text)
        : await api.get<ExtractedClip>(`conversations/${conversationId}/context/delivery/${message.id}/${row.inputIndex}`, {
          searchParams: { expectedStamp: row.clipStamp! }, cache: "no-store", retry: 0, signal: controller.signal,
        });
      if (controller.signal.aborted) return null;
      setClips(prev => ({ ...prev, [key]: clip }));
      if (!clip?.text || (recheck && !item && !clip.exactMissing)) {
        if (clip?.text) setShowOriginal(true);
        else setClipError(t("cli_delivery.source_missing_hint"));
        return null;
      }
      return clip;
    } catch {
      if (controller.signal.aborted) return null;
      setClipError(t("cli_delivery.source_missing_hint"));
      setClips(prev => ({ ...prev, [key]: null }));
      return null;
    } finally {
      requests.current.delete(controller);
      setLoadingKeys(prev => ({ ...prev, [key]: false }));
    }
  }, [conversationId, message.id, clips, t]);

  const verifyWorkMainDraft = React.useCallback(async (items: WorkDeliveryItem[]): Promise<boolean> => {
    if (!conversationId || !matchedWork) {
      toast.error(tPage("work.supplementUnavailable"));
      return false;
    }
    try {
      const fresh = await api.get<TurnWorkDeliveryResponse>(
        `work/turn-delivery?conversationId=${encodeURIComponent(conversationId)}&messageId=${encodeURIComponent(message.id)}`,
        { cache: "no-store", retry: 0 },
      );
      if (
        fresh.matched &&
        fresh.taskId === matchedWork.taskId && fresh.attempt === matchedWork.attempt &&
        items.every(item => fresh.items?.some(current =>
          current.key === item.key && current.versionId === item.versionId && current.attempt === item.attempt &&
          current.incoming && !current.discarded && current.delivered === item.delivered)) &&
        fresh.supplement?.mode === "main_chat_draft" &&
        fresh.supplement.conversationId === conversationId
      ) {
        return true;
      }
      toast.error(tPage(blockedSupplementKey(fresh.supplement?.mode)));
      return false;
    } catch {
      toast.error(tPage("work.supplementUnavailable"));
      return false;
    }
  }, [conversationId, matchedWork, message.id, tPage]);

  const handleInsert = React.useCallback(async (rows: DisplayDeliveryRow[]) => {
    if (!onInsertDraft || busyAction) return;
    setBusyAction(true);
    try {
      const segments: string[] = [];
      const workItems: WorkDeliveryItem[] = [];
      for (const row of rows) {
        const clip = await loadRowClip(row, true);
        if (!clip?.text) return;
        segments.push(clip.text);
        if (row.workItem) workItems.push(row.workItem);
      }
      if (workItems.length && !await verifyWorkMainDraft(workItems)) return;
      if (segments.length) onInsertDraft(segments.join("\n\n"));
    } finally {
      setBusyAction(false);
    }
  }, [busyAction, loadRowClip, onInsertDraft, verifyWorkMainDraft]);

  const handleToggleCombinedOriginal = async () => {
    setShowOriginal(!showOriginal);
    if (showOriginal) return;
    setBusyAction(true);
    try {
      for (const row of gapRows) {
        if (!row.unlocatableSource && !await loadRowClip(row)) break;
      }
    } finally {
      setBusyAction(false);
    }
  };

  if (!headlineKey) return null;

  const statusTag = historyStatus ?? (stopped ? "stopped" : rawGapItems.length ? "input_partial" : message.cliNotices?.[0]?.kind);
  const effectiveHasGaps = rawGapItems.length > 0 || gapRows.length > 0;
  const isWarning = uncertain || effectiveHasGaps || historyStatus === "input_partial" ||
    notices.some(item => item.key === "cli_delivery.no_answer_request" || item.key === "cli_delivery.budget_error");
  const readyGapClips = gapRows
    .map((row) => (row.workItem ? clips[row.workItem.key] : row.messageClip))
    .filter((clip): clip is ExtractedClip => Boolean(clip?.text));
  const combinedLoadedClip: ExtractedClip | null =
    readyGapClips.length > 0
      ? {
          text: readyGapClips.map((c) => c.text).join("\n\n"),
          exactMissing: readyGapClips.every((c) => c.exactMissing),
        }
      : !inputs?.length
        ? legacyClip
        : null;

  const hasPotentialClip =
    gapRows.some(row => !!row.clipStamp || !!(row.workItem && !row.unlocatableSource) || !!row.messageClip?.text) ||
    Boolean(!inputs?.length && legacyClip?.text);
  const combinedLikelyExact =
    gapRows.length > 0 &&
    gapRows.every((row) => {
      if (row.workItem) {
        const loaded = clips[row.workItem.key];
        if (loaded) return loaded.exactMissing;
        return (
          row.workItem.delivered === "missing" ||
          Boolean(row.workItem.missingRanges?.length) ||
          row.workItem.missingStartBytes != null
        );
      }
      return row.messageClip?.exactMissing ?? !!row.clipStamp;
    });
  const canInsertCombined =
    !uncertain &&
    Boolean(onInsertDraft) &&
    gapRows.length > 0 && gapRows.every(row => row.canInsert);

  const showPerItemActions = gapRows.length > 1;

  const hasUnpinnedGap =
    readyGapClips.some((clip) => !clip.exactMissing) ||
    gapRows.some(
      (row) =>
        row.workItem &&
        row.workItem.delivered === "partial" &&
        !row.workItem.missingRanges?.length &&
        row.workItem.missingStartBytes == null,
    );
  const hasUnlocatableGap = !waitingTurnWork && gapRows.some((row) => row.unlocatableSource);
  const hasWorkGaps = gapRows.some((row) => row.isWork);

  const destinationChatTitle =
    workSupplement?.conversationTitle?.trim() ||
    tCommon("conversation_sidebar.unnamed_conversation");

  return (
    <div className="w-full">
      <button
        type="button"
        aria-expanded={expanded}
        data-cli-history={statusTag}
        onClick={() => setExpanded((prev) => !prev)}
        className={cn(
          "flex w-full items-center justify-between gap-2 rounded-md py-1 text-left text-xs font-medium transition-colors hover:bg-muted/50",
          uncertain
            ? "text-destructive"
            : isWarning
              ? "text-amber-700 dark:text-amber-300"
              : "text-muted-foreground",
        )}
      >
        <span className="min-w-0 flex-1 break-words">{t(headlineKey)}</span>
        <ChevronRight
          className={cn("size-3.5 shrink-0 transition-transform", expanded && "rotate-90")}
          aria-hidden="true"
        />
      </button>

      {expanded && (
        <div
          data-cli-delivery-panel={message.id}
          className="mt-1 space-y-2 border-y border-border/70 py-2 text-xs"
        >
          {uncertain && effectiveHasGaps && (
            <p className="text-amber-700 dark:text-amber-300">{t("cli_delivery.material_partial")}</p>
          )}
          {notices.filter(fact => fact.key !== headlineKey || fact.call === "continuation" || notices.length > 1).map(fact => (
            <p key={fact.id} className="text-muted-foreground">
              {t(fact.call === "continuation" ? "cli_delivery.call_continuation" : "cli_delivery.call_initial")} · {t(fact.key)}
            </p>
          ))}
          {historyStatus && historyStatus !== "compressed" && historyStatus !== "input_partial" && !uncertain &&
            KNOWN_CLI_HISTORY.has(historyStatus) && headlineKey !== `chat_message.cli_history_${historyStatus}` &&
            <p>{t(`chat_message.cli_history_${historyStatus}`)}</p>}
          {historyStatus !== "partial" && gapRows.some(row => row.stoppedQuote) &&
            <p>{t("chat_message.cli_history_partial")}</p>}
          {stopped && !headlineKey.startsWith("cli_delivery.stopped") && (
            <p>{t(stopped.length ? "cli_delivery.stopped" : "cli_delivery.stopped_empty")}</p>
          )}
          {message.stopReason === "incomplete" && !stopped && !uncertain && (
            <p>{t("chat_message.stop_reason_incomplete")}</p>
          )}
          {stoppedQuote?.body && onInsertDraft && (
            <Button size="xs" variant="outline" onClick={() => onInsertDraft(stoppedQuote.text, stoppedQuote.quotes)}>
              {t("cli_delivery.quote_stopped")}
            </Button>
          )}
          {clipError && <p role="alert" className="text-destructive">{clipError}</p>}
          {uncertain && (
            <p className="text-muted-foreground">{t("cli_delivery.uncertain_hint")}</p>
          )}

          {displayRows.length > 0 ? (
            <div className="space-y-1.5">
              {displayRows.map((row, index) => {
                const label = [
                  `${index + 1}  ${t(`cli_delivery.kind.${kindKey(row.kind)}`)}`,
                  row.scope && ["current", "material", "history", "auxiliary"].includes(row.scope)
                    ? t(`cli_delivery.scope.${row.scope}`) : null,
                  row.labelDetail,
                  row.callContinuation ? t("cli_delivery.call_continuation") : null,
                ]
                  .filter(Boolean)
                  .join(" · ");
                const detail =
                  row.state === "partial" && row.retainedBytes != null && row.totalBytes > 0
                    ? t("cli_delivery.bytes_ratio", {
                        retained: formatBytes(row.retainedBytes),
                        total: formatBytes(row.totalBytes),
                      })
                    : t(`cli_delivery.state.${row.state}`);
                const isItemOpen = openItemKey === row.key;
                const itemClip = row.workItem ? clips[row.workItem.key] : row.messageClip;
                const isItemLoading = loadingKeys[row.workItem?.key ?? row.key];
                const rowHasClip = !!row.clipStamp || Boolean(row.workItem && !row.unlocatableSource) || Boolean(row.messageClip?.text);
                const rowLikelyExact = row.workItem
                  ? itemClip
                    ? itemClip.exactMissing && row.state === "partial"
                    : row.state === "partial" &&
                      (Boolean(row.workItem.missingRanges?.length) || row.workItem.missingStartBytes != null)
                  : Boolean(row.messageClip?.exactMissing && row.state === "partial");

                return (
                  <div key={row.key} className="space-y-1 py-0.5">
                    <div className="flex items-center justify-between gap-2">
                      <span className="min-w-0 flex-1 break-words text-foreground">{label}</span>
                      <span
                        className={cn(
                          "shrink-0 tabular-nums",
                          row.state === "full"
                            ? "text-emerald-700 dark:text-emerald-300"
                            : row.state === "partial" || row.state === "missing"
                              ? "text-amber-700 dark:text-amber-300"
                              : "text-muted-foreground",
                        )}
                      >
                        {detail}
                      </span>
                    </div>
                    {row.coveredBy && <p className="text-muted-foreground">
                      {t(row.coveredBy === "full" ? "cli_delivery.also_full" : "cli_delivery.shared_gap")}
                    </p>}
                    {row.isGap && row.sourceId && row.sourceId !== message.id && (
                      <Button size="xs" variant="link" onClick={() => scrollToConversationMessage(row.sourceId!)}>
                        {t("cli_delivery.locate_source")}
                      </Button>
                    )}
                    {row.stoppedQuote?.body && onInsertDraft && (
                      <Button size="xs" variant="outline" onClick={() => onInsertDraft(row.stoppedQuote!.text, row.stoppedQuote!.quotes)}>
                        {t("cli_delivery.quote_stopped")}
                      </Button>
                    )}
                    {showPerItemActions && row.isGap && rowHasClip && (
                      <div className="flex flex-wrap items-center gap-1">
                        <Button
                          type="button"
                          size="xs"
                          variant="ghost"
                          data-testid={`cli-delivery-item-view-${index}`}
                          onClick={() => {
                            if (isItemOpen) {
                              setOpenItemKey(null);
                              return;
                            }
                            setOpenItemKey(row.key);
                            void loadRowClip(row);
                          }}
                        >
                          {t(
                            isItemOpen
                              ? "cli_delivery.hide_original"
                              : rowLikelyExact
                                ? "cli_delivery.view_missing"
                                : "cli_delivery.view_original",
                          )}
                        </Button>
                        {!uncertain && row.canInsert && onInsertDraft && (
                          <Button
                            type="button"
                            size="xs"
                            variant="outline"
                            disabled={busyAction}
                            data-testid={`cli-delivery-item-insert-${index}`}
                            onClick={() => void handleInsert([row])}
                          >
                            {t("cli_delivery.insert_draft")}
                          </Button>
                        )}
                        {isItemOpen && itemClip?.text && (
                          <Button
                            type="button"
                            size="xs"
                            variant="ghost"
                            onClick={() =>
                              void copyTextToClipboard(itemClip.text).then(
                                () => toast.success(t("cli_delivery.copied")),
                                () => toast.error(t("cli_delivery.copy_failed")),
                              )
                            }
                          >
                            <Copy className="size-3" />
                            {t("cli_delivery.copy")}
                          </Button>
                        )}
                      </div>
                    )}
                    {isItemOpen && (
                      isItemLoading && !itemClip ? (
                        <p role="status" className="text-muted-foreground">{tPage("work.loading")}</p>
                      ) : itemClip?.text ? (
                        <pre
                          tabIndex={0}
                          data-testid={`cli-delivery-item-clip-${index}`}
                          className="max-h-32 select-text overflow-auto rounded-md bg-muted/60 px-2.5 py-2 font-mono text-xs leading-relaxed whitespace-pre-wrap [overflow-wrap:anywhere] text-foreground"
                        >
                          {itemClip.text}
                        </pre>
                      ) : null
                    )}
                  </div>
                );
              })}
            </div>
          ) : legacyClip ? (
            <p className="text-muted-foreground">{t("cli_delivery.legacy_hint")}</p>
          ) : null}

          <div className="flex flex-wrap items-center gap-1.5 pt-0.5">
            {hasPotentialClip && (
              <Button
                type="button"
                size="xs"
                variant="outline"
                disabled={busyAction}
                data-testid="cli-delivery-toggle-original"
                onClick={() => void handleToggleCombinedOriginal()}
              >
                {t(
                  showOriginal
                    ? "cli_delivery.hide_original"
                    : combinedLikelyExact
                      ? "cli_delivery.view_missing"
                      : "cli_delivery.view_original",
                )}
              </Button>
            )}
            {canInsertCombined && (
              <Button
                type="button"
                size="xs"
                variant="secondary"
                disabled={busyAction}
                data-testid="cli-delivery-insert-draft"
                onClick={() => void handleInsert(gapRows)}
              >
                {t("cli_delivery.insert_draft")}
              </Button>
            )}
            {showOriginal && combinedLoadedClip?.text && (
              <Button
                type="button"
                size="xs"
                variant="ghost"
                onClick={() =>
                  void copyTextToClipboard(combinedLoadedClip.text).then(
                    () => toast.success(t("cli_delivery.copied")),
                    () => toast.error(t("cli_delivery.copy_failed")),
                  )
                }
              >
                <Copy className="size-3" />
                {t("cli_delivery.copy")}
              </Button>
            )}
            {matchedWork?.taskId && workContact && (
              <Button
                type="button"
                size="xs"
                variant="ghost"
                data-testid="cli-delivery-open-work"
                onClick={() => {
                  if (matchedWorkTask) workContact.inspect(matchedWorkTask);
                  else workContact.open("current");
                }}
              >
                {t("cli_delivery.open_work")}
              </Button>
            )}
            {primaryUserMessage && onEditMessage && (
              <Button
                type="button"
                size="xs"
                variant="ghost"
                onClick={() => void onEditMessage(primaryUserMessage)}
              >
                {t("cli_delivery.edit_original")}
              </Button>
            )}
            {related.data?.related === true && onOpenContextUsage && (
              <Button
                type="button"
                size="xs"
                variant="ghost"
                data-testid="cli-delivery-open-records"
                onClick={() => onOpenContextUsage(message.id)}
              >
                {t("chat_message.usage_open_breakdown")}
              </Button>
            )}
          </div>

          {showOriginal && (
            busyAction && !combinedLoadedClip?.text ? (
              <p role="status" className="text-muted-foreground">{tPage("work.loading")}</p>
            ) : combinedLoadedClip?.text ? (
              <pre
                tabIndex={0}
                data-testid="cli-delivery-clip"
                className="max-h-36 select-text overflow-auto rounded-md bg-muted/60 px-2.5 py-2 font-mono text-xs leading-relaxed whitespace-pre-wrap [overflow-wrap:anywhere] text-foreground"
              >
                {combinedLoadedClip.text}
              </pre>
            ) : null
          )}

          {hasUnpinnedGap && (
            <p className="text-muted-foreground">{t("cli_delivery.unpinned_hint")}</p>
          )}
          {hasUnlocatableGap && (
            <p className="text-muted-foreground">{t("cli_delivery.source_missing_hint")}</p>
          )}

          {matchedWork && hasWorkGaps && workSupplement ? (
            workSupplement.mode === "task_draft" ? (
              <p className="text-muted-foreground">{tPage("work.supplementTaskHint")}</p>
            ) : workSupplement.mode === "main_chat_draft" && workSupplement.conversationId === conversationId ? (
              <p className="text-muted-foreground">
                {tPage("work.supplementMainHint", { title: destinationChatTitle })}
              </p>
            ) : workSupplement.mode === "main_chat_draft" ? (
              <p className="text-amber-700 dark:text-amber-300">{tPage("work.supplementTargetMissing")}</p>
            ) : (
              <p className="text-amber-700 dark:text-amber-300">
                {tPage(blockedSupplementKey(workSupplement.mode))}
              </p>
            )
          ) : canInsertCombined ? (
            <p className="text-muted-foreground">{t("cli_delivery.insert_hint")}</p>
          ) : null}
        </div>
      )}
    </div>
  );
}
