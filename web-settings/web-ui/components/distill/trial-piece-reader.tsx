import * as React from "react";
import {
  AlertTriangle,
  BookmarkCheck,
  BookOpenText,
  Check,
  ChevronDown,
  ChevronUp,
  Copy,
  Languages,
  Loader2,
  MessageSquarePlus,
  Pencil,
  RefreshCw,
  RotateCcw,
  Save,
  Trash2,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Textarea } from "~/components/ui/textarea";
import { usePanelDraft } from "~/hooks/use-panel-draft";
import { isCliModel } from "~/lib/cli-models";
import { copyTextToClipboard } from "~/lib/clipboard";
import { sentenceAround, translationTarget } from "~/lib/reply-notes";
import { hasCapability } from "~/lib/runtime-capabilities";
import { cn } from "~/lib/utils";
import api from "~/services/api";
import { useSettingsStore } from "~/stores";
import { createId } from "@overlay/lib/id";
import {
  readDistillLocalDraft,
  useBeforeUnloadGuard,
  writeDistillLocalDraft,
} from "@overlay/lib/distill-state";
import {
  buildTranslatorRequest,
  classifyTranslatorError,
  COMMON_LANGUAGE_TAGS,
  discardTask,
  newTask,
  readTranslateModeId,
  streamTranslate,
} from "@overlay/lib/translator";
import {
  distillTrialApi,
  formatTrialError,
  formatTrialErrorCode,
  isTrialPieceActive,
  readPersistedOverallDraftText,
  trialOverallDraftKey,
  type DistillTrialNote,
  type DistillTrialNotes,
  type DistillTrialPiece,
  type DistillTrialResult,
  type DistillTrialTask,
  type TrialOverallDraftRecord,
} from "@overlay/lib/distill-trial";
import { snapSurrogateOffset } from "./editor-buffer";
import { normalizeTrialMode } from "./trial-task-library";

type FontSizePreset = "sm" | "base" | "lg";

const FONT_SIZE_KEY = "rikkihub:distill-trial-font-size";
const pieceScrollMemory = new Map<string, number>();

function readFontSize(): FontSizePreset {
  if (typeof window === "undefined") return "base";
  const saved = window.localStorage.getItem(FONT_SIZE_KEY);
  return saved === "sm" || saved === "lg" ? saved : "base";
}

function writeFontSize(next: FontSizePreset): void {
  if (typeof window === "undefined") return;
  try {
    window.localStorage.setItem(FONT_SIZE_KEY, next);
  } catch {
    // Ignore storage errors in private browsing.
  }
}

interface TextSelectionDraft {
  start: number;
  end: number;
  quote: string;
  sentence?: string;
}

interface ResolvedNote extends DistillTrialNote {
  resolvedStart: number;
  resolvedEnd: number;
  anchored: boolean;
}

interface TextSegment {
  start: number;
  end: number;
  text: string;
  noteIds: string[];
  hasKeep: boolean;
  hasCritique: boolean;
}

function resolveNotesAgainstText(
  text: string,
  notes: readonly DistillTrialNote[],
): ResolvedNote[] {
  return [...notes]
    .map((note) => {
      if (
        note.start >= 0 &&
        note.end > note.start &&
        note.end <= text.length &&
        (!note.quote || text.slice(note.start, note.end) === note.quote)
      ) {
        return { ...note, resolvedStart: note.start, resolvedEnd: note.end, anchored: true };
      }
      if (note.quote) {
        const first = text.indexOf(note.quote);
        if (first >= 0 && text.indexOf(note.quote, first + 1) < 0) {
          return {
            ...note,
            resolvedStart: first,
            resolvedEnd: first + note.quote.length,
            anchored: true,
          };
        }
      }
      return { ...note, resolvedStart: note.start, resolvedEnd: note.end, anchored: false };
    })
    .sort((a, b) => a.resolvedStart - b.resolvedStart || a.resolvedEnd - b.resolvedEnd);
}

function buildHighlightedSegments(
  text: string,
  resolvedNotes: readonly ResolvedNote[],
): TextSegment[] {
  if (!text) return [];
  const anchored = resolvedNotes.filter(
    (note) => note.anchored && note.resolvedEnd > note.resolvedStart,
  );
  if (anchored.length === 0) {
    return [{ start: 0, end: text.length, text, noteIds: [], hasKeep: false, hasCritique: false }];
  }

  const points = new Set<number>([0, text.length]);
  for (const note of anchored) {
    points.add(Math.max(0, Math.min(text.length, note.resolvedStart)));
    points.add(Math.max(0, Math.min(text.length, note.resolvedEnd)));
  }
  const sorted = [...points].sort((a, b) => a - b);
  const segments: TextSegment[] = [];
  for (let i = 0; i < sorted.length - 1; i += 1) {
    const start = sorted[i];
    const end = sorted[i + 1];
    if (end <= start) continue;
    const covering = anchored.filter((note) => note.resolvedStart < end && note.resolvedEnd > start);
    segments.push({
      start,
      end,
      text: text.slice(start, end),
      noteIds: covering.map((n) => n.id),
      hasKeep: covering.some((n) => n.keep),
      hasCritique: covering.some((n) => !n.keep),
    });
  }
  return segments;
}

function captureRawSelection(container: HTMLElement, rawText: string): TextSelectionDraft | null {
  const selection = window.getSelection();
  if (!selection || selection.isCollapsed || selection.rangeCount === 0) return null;
  const range = selection.getRangeAt(0);
  if (!container.contains(range.startContainer) || !container.contains(range.endContainer)) {
    return null;
  }

  const walker = document.createTreeWalker(container, NodeFilter.SHOW_TEXT);
  let offset = 0;
  let rawStart = -1;
  let rawEnd = -1;
  while (walker.nextNode()) {
    const node = walker.currentNode as Text;
    if (range.intersectsNode(node)) {
      const from = node === range.startContainer ? range.startOffset : 0;
      const to = node === range.endContainer ? range.endOffset : node.length;
      if (to > from) {
        if (rawStart < 0) rawStart = offset + from;
        rawEnd = offset + to;
      }
    }
    offset += node.length;
  }

  if (rawStart < 0 || rawEnd <= rawStart) return null;
  const safeStart = snapSurrogateOffset(rawText, Math.min(rawStart, rawText.length), false);
  const safeEnd = snapSurrogateOffset(rawText, Math.min(rawEnd, rawText.length), true);
  const rawSlice = rawText.slice(safeStart, safeEnd);
  const trimmed = rawSlice.trim();
  if (!trimmed) return null;
  const leadTrim = rawSlice.indexOf(trimmed);
  const start = safeStart + leadTrim;
  const end = start + trimmed.length;
  const around = sentenceAround(rawText, start, end);
  return {
    start,
    end,
    quote: trimmed,
    sentence: around ? rawText.slice(around[0], around[1]) : undefined,
  };
}

function TrialSelectionTranslator({
  selection,
  onClose,
}: {
  selection: TextSelectionDraft;
  onClose: () => void;
}) {
  const { t, i18n } = useTranslation("distillTrial");
  const settings = useSettingsStore((state) => state.settings);
  const model = readTranslateModeId(settings);
  const cli = isCliModel(settings, model);
  const [language, setLanguage] = React.useState(() =>
    translationTarget(selection.quote, (settings?.translateTargetLanguage as string) ?? "zh-CN"),
  );
  const [attempt, retry] = React.useReducer((n: number) => n + 1, 0);
  const [translated, setTranslated] = React.useState("");
  const [running, setRunning] = React.useState(true);
  const [error, setError] = React.useState<string | null>(null);
  const [copied, setCopied] = React.useState(false);

  const names = React.useMemo(
    () => new Intl.DisplayNames(i18n.language, { type: "language" }),
    [i18n.language],
  );

  React.useEffect(() => {
    const controller = new AbortController();
    const task = cli ? newTask("selection") : undefined;
    let done = false;
    setTranslated("");
    setError(null);
    setRunning(true);

    void streamTranslate(
      {
        ...buildTranslatorRequest(selection.quote, language, model, model),
        sentence: selection.sentence,
        ...task,
      },
      {
        onEvent: (event) => {
          if (controller.signal.aborted) return;
          if (event.type === "error") {
            const problem = classifyTranslatorError(event);
            setError(
              problem.code === "model_unavailable"
                ? t("notes.noTranslateModel")
                : t("notes.translateFailed"),
            );
          } else {
            setTranslated(event.text);
            done ||= event.type === "done";
          }
        },
        onError: (failure) => {
          const problem = classifyTranslatorError(failure);
          setError(
            problem.code === "model_unavailable"
              ? t("notes.noTranslateModel")
              : t("notes.translateFailed"),
          );
        },
        onClose: () => {
          if (!controller.signal.aborted) setRunning(false);
        },
      },
      { signal: controller.signal },
    );

    return () => {
      controller.abort();
      if (task && !done) {
        void api
          .delete(`translator/translate/${encodeURIComponent(task.taskId)}`, { keepalive: true })
          .catch(() => undefined);
      }
      if (task && done) {
        void discardTask(task.taskId);
      }
    };
  }, [attempt, cli, language, model, selection.quote, selection.sentence, t]);

  return (
    <div className="space-y-1.5 rounded-lg border bg-popover p-2.5 text-xs shadow-xs">
      <div className="flex flex-wrap items-center gap-1.5">
        <Languages className="size-3.5 text-primary" />
        <span className="font-medium">{t("notes.translationTitle")}</span>
        <select
          aria-label={t("notes.translate")}
          value={language}
          onChange={(event) => setLanguage(event.target.value)}
          className="ml-auto h-6 rounded border bg-background px-1.5 text-xs"
        >
          {[...new Set([language, ...COMMON_LANGUAGE_TAGS])].map((tag) => (
            <option key={tag} value={tag}>
              {names.of(tag)}
            </option>
          ))}
        </select>
        <Button
          type="button"
          variant="ghost"
          size="icon-xs"
          disabled={running || !translated}
          aria-label={t("common.copy")}
          onClick={() => {
            void copyTextToClipboard(translated).then(() => {
              setCopied(true);
              window.setTimeout(() => setCopied(false), 1500);
            });
          }}
        >
          {copied ? <Check className="size-3.5" /> : <Copy className="size-3.5" />}
        </Button>
        <Button
          type="button"
          variant="ghost"
          size="icon-xs"
          aria-label={t("notes.close")}
          onClick={onClose}
        >
          <X className="size-3.5" />
        </Button>
      </div>
      <div className="max-h-40 overflow-y-auto whitespace-pre-wrap leading-relaxed">
        {translated || (running ? <span className="text-muted-foreground">{t("notes.translating")}</span> : null)}
        {error && (
          <div className="flex items-center justify-between gap-2 text-destructive">
            <span>{error}</span>
            <Button type="button" variant="outline" size="xs" onClick={retry}>
              {t("common.retry")}
            </Button>
          </div>
        )}
      </div>
    </div>
  );
}

export interface TrialPieceReaderProps {
  piece: DistillTrialPiece;
  question: DistillTrialTask | null;
  roundOrdinal: number;
  reusedFromOrdinal?: number | null;
  result: DistillTrialResult | null;
  loading: boolean;
  error: unknown;
  retrying?: boolean;
  compact?: boolean;
  onRefreshPiece: () => void;
  onRetryPiece?: (confirmResend: boolean) => void;
  onNotesSaved: (updated: DistillTrialNotes) => void;
  onOverallDirtyChange?: (pieceId: string, dirty: boolean) => void;
  onSaveAsSample: (title: string, text: string) => void;
}

export function TrialPieceReader({
  piece,
  question,
  roundOrdinal,
  reusedFromOrdinal = null,
  result,
  loading,
  error,
  retrying = false,
  compact = false,
  onRefreshPiece,
  onRetryPiece,
  onNotesSaved,
  onOverallDirtyChange,
  onSaveAsSample,
}: TrialPieceReaderProps) {
  const { t } = useTranslation("distillTrial");
  const settings = useSettingsStore((state) => state.settings);
  const canTranslate = hasCapability(settings, "translator");

  const scrollBoxRef = React.useRef<HTMLDivElement>(null);
  const textBodyRef = React.useRef<HTMLDivElement>(null);

  const [fontSize, setFontSize] = React.useState<FontSizePreset>(() => readFontSize());
  const [questionExpanded, setQuestionExpanded] = React.useState(false);
  const [selection, setSelection] = React.useState<TextSelectionDraft | null>(null);
  const [translating, setTranslating] = React.useState<TextSelectionDraft | null>(null);

  const [composer, setComposer] = React.useState<{
    editingNoteId: string | null;
    start: number;
    end: number;
    quote: string;
    comment: string;
    keep: boolean;
  } | null>(null);
  const [activeNoteId, setActiveNoteId] = React.useState<string | null>(null);
  const [savingNotes, setSavingNotes] = React.useState(false);

  const review: DistillTrialNotes = result?.review ?? {
    pieceId: piece.id,
    reviewRevision: piece.reviewRevision,
    notes: [],
    overall: "",
  };
  const rawText = result?.text ?? "";

  const overallDraftKey = trialOverallDraftKey(piece.id);
  const [rawOverallDraft, setRawOverallDraft] = usePanelDraft<TrialOverallDraftRecord | string>(
    overallDraftKey,
    {
      persist: true,
    },
  );
  const overallDraft = React.useMemo(
    () =>
      rawOverallDraft ??
      readDistillLocalDraft<TrialOverallDraftRecord | string>(overallDraftKey),
    [overallDraftKey, rawOverallDraft],
  );
  const setOverallDraft = React.useCallback(
    (next: TrialOverallDraftRecord | string | undefined) => {
      setRawOverallDraft(next);
      writeDistillLocalDraft(overallDraftKey, next);
    },
    [overallDraftKey, setRawOverallDraft],
  );
  const savedDraftText = readPersistedOverallDraftText(overallDraft);
  const effectiveOverall = savedDraftText !== undefined ? savedDraftText : review.overall;
  const overallDirty = result
    ? effectiveOverall !== review.overall
    : savedDraftText !== undefined &&
      (typeof overallDraft === "string"
        ? overallDraft.length > 0
        : overallDraft !== undefined && overallDraft.text !== overallDraft.baseOverall);

  useBeforeUnloadGuard(overallDirty || Boolean(composer?.comment.trim()));

  React.useEffect(() => {
    if (result && savedDraftText !== undefined && savedDraftText === review.overall) {
      setOverallDraft(undefined);
    }
  }, [result, review.overall, savedDraftText, setOverallDraft]);

  React.useEffect(() => {
    onOverallDirtyChange?.(piece.id, overallDirty);
  }, [onOverallDirtyChange, overallDirty, piece.id]);

  // Restore scroll position per pieceId.
  React.useLayoutEffect(() => {
    const el = scrollBoxRef.current;
    if (!el) return;
    el.scrollTop = pieceScrollMemory.get(piece.id) ?? 0;
  }, [piece.id]);

  // Reset ephemeral selection/composer when switching piece.
  React.useEffect(() => {
    setSelection(null);
    setTranslating(null);
    setComposer(null);
    setActiveNoteId(null);
  }, [piece.id]);

  const resolvedNotes = React.useMemo(
    () => resolveNotesAgainstText(rawText, review.notes),
    [rawText, review.notes],
  );

  const segments = React.useMemo(
    () => buildHighlightedSegments(rawText, resolvedNotes),
    [rawText, resolvedNotes],
  );

  const presets = React.useMemo(() => {
    const custom = settings?.notePresets;
    if (custom && custom.length > 0) {
      return custom.map((item) => ({
        id: item.id,
        label: item.title?.trim() || item.content?.trim() || "",
        content: item.content?.trim() || item.title?.trim() || "",
      }));
    }
    return [
      { id: "p-keep", label: t("notes.presetKeep"), content: t("notes.presetKeep") },
      { id: "p-list", label: t("notes.presetList"), content: t("notes.presetList") },
      { id: "p-stiff", label: t("notes.presetStiff"), content: t("notes.presetStiff") },
      { id: "p-natural", label: t("notes.presetNatural"), content: t("notes.presetNatural") },
    ];
  }, [settings?.notePresets, t]);

  const handleCaptureSelection = React.useCallback(() => {
    const container = textBodyRef.current;
    if (!container || !rawText) return;
    const picked = captureRawSelection(container, rawText);
    setSelection(picked);
  }, [rawText]);

  const persistNotesUpdate = async (
    nextNotes: DistillTrialNote[],
    nextOverall: string,
    successToastKey?: string,
  ): Promise<DistillTrialNotes | null> => {
    if (savingNotes) return null;
    setSavingNotes(true);
    try {
      const saved = await distillTrialApi.saveNotes({
        pieceId: piece.id,
        reviewRevision: review.reviewRevision,
        notes: nextNotes,
        overall: nextOverall,
      });
      onNotesSaved(saved);
      if (successToastKey) toast.success(t(successToastKey));
      return saved;
    } catch (err) {
      toast.error(formatTrialError(err, t, t("common.actionFailed")));
      onRefreshPiece();
      return null;
    } finally {
      setSavingNotes(false);
    }
  };

  const handleSaveComposer = async () => {
    if (!composer || savingNotes) return;
    if (!composer.comment.trim() && !composer.keep) return;
    const commentText = composer.comment.trim() || t("notes.presetKeep");
    const nextNotes = composer.editingNoteId
      ? review.notes.map((item) =>
          item.id === composer.editingNoteId
            ? { ...item, comment: commentText, keep: composer.keep }
            : item,
        )
      : [
          ...review.notes,
          {
            id: createId(),
            start: composer.start,
            end: composer.end,
            quote: composer.quote,
            comment: commentText,
            keep: composer.keep,
          },
        ];
    const saved = await persistNotesUpdate(nextNotes, review.overall, "notes.savedToast");
    if (saved) {
      setComposer(null);
      setSelection(null);
      window.getSelection()?.removeAllRanges();
    }
  };

  const handleQuickMarkKeep = async (picked: TextSelectionDraft) => {
    const nextNotes: DistillTrialNote[] = [
      ...review.notes,
      {
        id: createId(),
        start: picked.start,
        end: picked.end,
        quote: picked.quote,
        comment: t("notes.presetKeep"),
        keep: true,
      },
    ];
    const saved = await persistNotesUpdate(nextNotes, review.overall, "notes.savedToast");
    if (saved) {
      setSelection(null);
      window.getSelection()?.removeAllRanges();
    }
  };

  const handleDeleteNote = async (target: DistillTrialNote) => {
    const nextNotes = review.notes.filter((item) => item.id !== target.id);
    const saved = await persistNotesUpdate(nextNotes, review.overall);
    if (!saved) return;
    if (activeNoteId === target.id) setActiveNoteId(null);
    toast.info(t("notes.deletedToast"), {
      action: {
        label: t("notes.undo"),
        onClick: () => {
          void distillTrialApi
            .saveNotes({
              pieceId: piece.id,
              reviewRevision: saved.reviewRevision,
              notes: [...saved.notes, target],
              overall: saved.overall,
            })
            .then((restored) => {
              onNotesSaved(restored);
              toast.success(t("notes.savedToast"));
            })
            .catch((err) => toast.error(formatTrialError(err, t, t("common.actionFailed"))));
        },
      },
    });
  };

  const handleSaveOverall = async () => {
    if (!result) return;
    const saved = await persistNotesUpdate(review.notes, effectiveOverall, "notes.overallSavedToast");
    if (saved) {
      setOverallDraft(undefined);
    }
  };

  const handleCopyFull = async () => {
    if (!rawText) return;
    try {
      await copyTextToClipboard(rawText);
      toast.success(t("common.copied"));
    } catch {
      toast.error(t("common.actionFailed"));
    }
  };

  const pieceStatus = (piece.status ?? "").toLowerCase();
  const active = isTrialPieceActive(pieceStatus);
  const questionTitle =
    question?.title?.trim() || question?.prompt?.slice(0, 28) || t("common.untitled");
  const sampleDefaultTitle = `${questionTitle} · ${t("round.label", { n: reusedFromOrdinal ?? roundOrdinal })}`;

  const receiptNotice = React.useMemo(() => {
    const status = piece.receipt?.status;
    if (!status || status === "not_applicable") return null;
    if (status === "verified_full") return { label: t("piece.receiptVerified"), warn: false };
    if (status === "partial") return { label: t("piece.receiptPartial"), warn: true };
    if (status === "zero") return { label: t("piece.receiptZero"), warn: true };
    return { label: t("piece.receiptUnverified"), warn: true };
  }, [piece.receipt?.status, t]);

  const fontSizeClass =
    fontSize === "sm"
      ? "text-sm leading-7"
      : fontSize === "lg"
        ? "text-[17px] leading-9"
        : "text-[15px] leading-8";

  return (
    <div
      className="flex min-w-0 flex-col gap-3 rounded-xl border bg-card p-3 sm:p-4"
      data-testid={`distill-trial-piece-${piece.id}`}
    >
      {/* Header strip */}
      <div className="flex flex-wrap items-center justify-between gap-2 border-b pb-2.5">
        <div className="flex min-w-0 flex-wrap items-center gap-1.5">
          <Badge variant="outline" className="text-[11px]">
            {t("round.label", { n: roundOrdinal })}
          </Badge>
          {reusedFromOrdinal !== null && reusedFromOrdinal !== roundOrdinal && (
            <Badge variant="secondary" className="text-[11px]">
              {t("round.reusedFrom", { n: reusedFromOrdinal })}
            </Badge>
          )}
          <Badge
            variant={
              pieceStatus === "completed"
                ? "secondary"
                : pieceStatus === "failed" || pieceStatus === "unconfirmed"
                  ? "destructive"
                  : "outline"
            }
            className="text-[11px]"
          >
            {active && <Loader2 className="mr-1 size-3 motion-safe:animate-spin" />}
            {t(`status.piece.${pieceStatus}`, { defaultValue: piece.status })}
          </Badge>
          {piece.usage?.totalTokens != null && piece.usage.totalTokens > 0 && (
            <span
              className="text-xs text-muted-foreground tabular-nums"
              title={
                piece.usage.promptTokens != null && piece.usage.completionTokens != null
                  ? t("piece.usageDetail", {
                      prompt: piece.usage.promptTokens,
                      completion: piece.usage.completionTokens,
                    })
                  : undefined
              }
            >
              {t("piece.usageTokens", { total: piece.usage.totalTokens })}
            </span>
          )}
          {receiptNotice && (
            <Badge
              variant="outline"
              className={cn(
                "text-[11px]",
                receiptNotice.warn && "border-amber-500/50 text-amber-700 dark:text-amber-300",
              )}
            >
              {receiptNotice.label}
            </Badge>
          )}
        </div>

        <div className="flex flex-wrap items-center gap-1">
          {/* Font size switcher */}
          <div className="flex items-center rounded-md border bg-muted/30 p-0.5 text-[11px]">
            {(["sm", "base", "lg"] as const).map((preset) => (
              <button
                key={preset}
                type="button"
                aria-pressed={fontSize === preset}
                onClick={() => {
                  setFontSize(preset);
                  writeFontSize(preset);
                }}
                className={cn(
                  "rounded px-1.5 py-0.5 transition-colors",
                  fontSize === preset
                    ? "bg-background font-medium text-foreground shadow-xs"
                    : "text-muted-foreground hover:text-foreground",
                )}
              >
                {t(
                  preset === "sm"
                    ? "piece.fontSmall"
                    : preset === "lg"
                      ? "piece.fontLarge"
                      : "piece.fontNormal",
                )}
              </button>
            ))}
          </div>

          {rawText && (
            <>
              <Button
                type="button"
                variant="ghost"
                size="xs"
                onClick={() => void handleCopyFull()}
                title={t("piece.copyText")}
              >
                <Copy className="size-3.5" />
                {!compact && <span className="hidden sm:inline">{t("piece.copyText")}</span>}
              </Button>
              <Button
                type="button"
                variant="outline"
                size="xs"
                onClick={() => onSaveAsSample(sampleDefaultTitle, rawText)}
              >
                <BookOpenText className="size-3.5" />
                <span>{t("piece.saveSample")}</span>
              </Button>
            </>
          )}
        </div>
      </div>

      {/* Collapsible question prompt, material & author-only focus */}
      {question && (
        <div className="rounded-lg border bg-muted/25 px-3 py-2 text-xs">
          <button
            type="button"
            onClick={() => setQuestionExpanded((prev) => !prev)}
            className="flex w-full items-center justify-between gap-2 text-left font-medium"
          >
            <span className="flex min-w-0 items-center gap-1.5">
              <Badge variant="outline" className="text-[10px]">
                {t(`mode.${normalizeTrialMode(question.mode)}`)}
              </Badge>
              <span className="truncate">{questionTitle}</span>
            </span>
            {questionExpanded ? (
              <ChevronUp className="size-3.5 shrink-0 text-muted-foreground" />
            ) : (
              <ChevronDown className="size-3.5 shrink-0 text-muted-foreground" />
            )}
          </button>

          {questionExpanded && (
            <div className="mt-2 space-y-2 border-t border-border/50 pt-2">
              <div>
                <div className="font-medium text-muted-foreground">{t("piece.promptLabel")}</div>
                <p className="mt-0.5 whitespace-pre-wrap text-foreground/90">{question.prompt}</p>
              </div>
              {question.material && (
                <div>
                  <div className="font-medium text-muted-foreground">
                    {t("piece.materialLabel")}
                  </div>
                  <p className="mt-0.5 max-h-40 overflow-y-auto whitespace-pre-wrap rounded border bg-background p-2 text-foreground/90">
                    {question.material}
                  </p>
                </div>
              )}
              {question.focus && (
                <div>
                  <div className="font-medium text-amber-700 dark:text-amber-300">
                    {t("piece.focusLabel")}
                  </div>
                  <p className="mt-0.5 whitespace-pre-wrap text-foreground/90">{question.focus}</p>
                </div>
              )}
            </div>
          )}
        </div>
      )}

      {/* Status alerts & retry / confirm-resend */}
      {pieceStatus === "queued" && (
        <p role="status" className="flex items-center gap-2 py-4 text-sm text-muted-foreground">
          <Loader2 className="size-4 motion-safe:animate-spin" />
          <span>{t("piece.queuedDesc")}</span>
        </p>
      )}
      {pieceStatus === "running" && (
        <p role="status" className="flex items-center gap-2 py-4 text-sm text-muted-foreground">
          <Loader2 className="size-4 motion-safe:animate-spin" />
          <span>{t("piece.runningDesc")}</span>
        </p>
      )}
      {(pieceStatus === "failed" || pieceStatus === "stopped") && (
        <div
          role="alert"
          className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
        >
          <div className="space-y-0.5">
            <p className="font-medium">
              {pieceStatus === "failed" ? t("piece.failedDesc") : t("piece.stoppedDesc")}
            </p>
            {piece.errorCode && (
              <p className="opacity-80">
                {formatTrialErrorCode(piece.errorCode, t) ?? t("common.actionFailed")}
              </p>
            )}
          </div>
          {onRetryPiece && (
            <Button
              type="button"
              variant="outline"
              size="xs"
              disabled={retrying}
              onClick={() => onRetryPiece(false)}
            >
              {retrying ? (
                <Loader2 className="size-3.5 motion-safe:animate-spin" />
              ) : (
                <RotateCcw className="size-3.5" />
              )}
              <span>{retrying ? t("piece.retrying") : t("piece.retryPiece")}</span>
            </Button>
          )}
        </div>
      )}
      {pieceStatus === "unconfirmed" && (
        <div
          role="alert"
          className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-amber-500/50 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200"
        >
          <div className="flex min-w-0 flex-1 items-start gap-2">
            <AlertTriangle className="mt-0.5 size-4 shrink-0" />
            <p>{t("piece.unconfirmedDesc")}</p>
          </div>
          {onRetryPiece && (
            <Button
              type="button"
              variant="outline"
              size="xs"
              disabled={retrying}
              onClick={() => onRetryPiece(true)}
            >
              {retrying ? (
                <Loader2 className="size-3.5 motion-safe:animate-spin" />
              ) : (
                <RotateCcw className="size-3.5" />
              )}
              <span>{retrying ? t("piece.retrying") : t("piece.confirmResend")}</span>
            </Button>
          )}
        </div>
      )}

      {Boolean(error) && (
        <div
          role="alert"
          className="flex flex-wrap items-center gap-2 rounded-md border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
        >
          <span>{formatTrialError(error, t, t("common.loadFailed"))}</span>
          <Button type="button" variant="outline" size="xs" onClick={onRefreshPiece}>
            <RefreshCw className="size-3" />
            <span>{t("common.retry")}</span>
          </Button>
        </div>
      )}

      {/* Selection action bar */}
      {selection && (
        <div
          data-testid="trial-selection-toolbar"
          className="flex flex-wrap items-center gap-1.5 rounded-lg border border-primary/40 bg-primary/5 px-2.5 py-1.5 text-xs"
        >
          <span className="max-w-52 truncate font-medium text-foreground">
            “{selection.quote}”
          </span>
          <div className="ml-auto flex flex-wrap items-center gap-1">
            <Button
              type="button"
              size="xs"
              disabled={savingNotes}
              onClick={() =>
                setComposer({
                  editingNoteId: null,
                  start: selection.start,
                  end: selection.end,
                  quote: selection.quote,
                  comment: "",
                  keep: false,
                })
              }
            >
              <MessageSquarePlus className="size-3.5" />
              <span>{t("notes.addNote")}</span>
            </Button>
            <Button
              type="button"
              variant="outline"
              size="xs"
              disabled={savingNotes}
              onClick={() => void handleQuickMarkKeep(selection)}
            >
              <BookmarkCheck className="size-3.5 text-emerald-600 dark:text-emerald-400" />
              <span>{t("notes.markKeep")}</span>
            </Button>
            {canTranslate && (
              <Button
                type="button"
                variant="outline"
                size="xs"
                onClick={() => setTranslating(selection)}
              >
                <Languages className="size-3.5" />
                <span>{t("notes.translate")}</span>
              </Button>
            )}
            <Button
              type="button"
              variant="outline"
              size="xs"
              onClick={() => onSaveAsSample(sampleDefaultTitle, selection.quote)}
            >
              <BookOpenText className="size-3.5" />
              <span>{t("piece.saveSelectionSample")}</span>
            </Button>
            <Button
              type="button"
              variant="ghost"
              size="icon-xs"
              aria-label={t("common.copy")}
              onClick={() => {
                void copyTextToClipboard(selection.quote).then(() =>
                  toast.success(t("common.copied")),
                );
              }}
            >
              <Copy className="size-3.5" />
            </Button>
            <Button
              type="button"
              variant="ghost"
              size="icon-xs"
              aria-label={t("notes.close")}
              onClick={() => setSelection(null)}
            >
              <X className="size-3.5" />
            </Button>
          </div>
        </div>
      )}

      {/* Ephemeral translation box (never writes into notes) */}
      {translating && (
        <TrialSelectionTranslator
          selection={translating}
          onClose={() => setTranslating(null)}
        />
      )}

      {/* Inline note composer */}
      {composer && (
        <div
          data-testid="trial-note-composer"
          className="space-y-2 rounded-lg border border-primary/50 bg-background p-3 shadow-xs"
        >
          <div className="flex items-start justify-between gap-2">
            <blockquote className="line-clamp-2 border-l-2 border-primary pl-2 text-xs text-muted-foreground">
              {composer.quote}
            </blockquote>
            <Button
              type="button"
              variant="ghost"
              size="icon-xs"
              onClick={() => setComposer(null)}
              aria-label={t("common.cancel")}
            >
              <X className="size-3.5" />
            </Button>
          </div>

          <Textarea
            autoFocus
            rows={2}
            value={composer.comment}
            disabled={savingNotes}
            onChange={(event) =>
              setComposer((prev) => (prev ? { ...prev, comment: event.target.value } : null))
            }
            placeholder={t("notes.commentPlaceholder")}
            className="text-sm"
          />

          <div className="flex flex-wrap items-center gap-1">
            <span className="text-[11px] text-muted-foreground">{t("notes.presetsLabel")}:</span>
            {presets.map((preset) => (
              <button
                key={preset.id}
                type="button"
                onClick={() =>
                  setComposer((prev) =>
                    prev
                      ? {
                          ...prev,
                          comment: prev.comment.trim()
                            ? `${prev.comment.trim()}；${preset.content}`
                            : preset.content,
                        }
                      : null,
                  )
                }
                className="max-w-44 truncate rounded-md border bg-muted/40 px-2 py-0.5 text-xs hover:bg-accent"
              >
                {preset.label}
              </button>
            ))}
          </div>

          <div className="flex flex-wrap items-center justify-between gap-2">
            <label className="flex cursor-pointer items-center gap-2 text-xs">
              <Checkbox
                checked={composer.keep}
                disabled={savingNotes}
                onCheckedChange={(checked) =>
                  setComposer((prev) => (prev ? { ...prev, keep: checked === true } : null))
                }
              />
              <span>{t("notes.keepToggle")}</span>
            </label>

            <div className="flex items-center gap-1.5">
              <Button
                type="button"
                variant="ghost"
                size="xs"
                disabled={savingNotes}
                onClick={() => setComposer(null)}
              >
                {t("notes.cancel")}
              </Button>
              <Button
                type="button"
                size="xs"
                disabled={savingNotes || (!composer.comment.trim() && !composer.keep)}
                onClick={() => void handleSaveComposer()}
              >
                {savingNotes && <Loader2 className="size-3.5 motion-safe:animate-spin" />}
                <span>
                  {composer.editingNoteId ? t("notes.updateNote") : t("notes.saveNote")}
                </span>
              </Button>
            </div>
          </div>
        </div>
      )}

      {/* Main bounded reading container */}
      {loading && !rawText ? (
        <p role="status" className="flex items-center gap-2 py-8 text-sm text-muted-foreground">
          <Loader2 className="size-4 motion-safe:animate-spin" />
          <span>{t("piece.loading")}</span>
        </p>
      ) : rawText ? (
        <div
          ref={scrollBoxRef}
          onScroll={(event) => {
            pieceScrollMemory.set(piece.id, event.currentTarget.scrollTop);
          }}
          className="max-h-[54dvh] overflow-y-auto rounded-lg border bg-background/70 px-4 py-3.5"
        >
          {pieceStatus !== "completed" && !active && (
            <div className="mb-2 text-[11px] font-medium text-muted-foreground">
              {t("piece.partialText")}
            </div>
          )}
          {/* Container contains ONLY raw text nodes so DOM Range offsets map 1:1 to UTF-16 rawText offsets */}
          <div
            ref={textBodyRef}
            onMouseUp={handleCaptureSelection}
            onTouchEnd={handleCaptureSelection}
            onKeyUp={handleCaptureSelection}
            data-testid="trial-piece-raw-text"
            className={cn(
              "select-text whitespace-pre-wrap [overflow-wrap:anywhere] text-foreground",
              fontSizeClass,
            )}
          >
            {segments.map((seg) => {
              if (seg.noteIds.length === 0) {
                return <span key={`${seg.start}-${seg.end}`}>{seg.text}</span>;
              }
              const isFocused = Boolean(activeNoteId && seg.noteIds.includes(activeNoteId));
              return (
                <mark
                  key={`${seg.start}-${seg.end}`}
                  onClick={(event) => {
                    if (window.getSelection()?.toString().trim()) return;
                    event.stopPropagation();
                    setActiveNoteId(seg.noteIds[0]);
                  }}
                  className={cn(
                    "cursor-pointer rounded-xs px-0.5 text-inherit transition-colors",
                    seg.hasKeep && !seg.hasCritique
                      ? "bg-emerald-500/20 underline decoration-emerald-500/70 decoration-2 underline-offset-4"
                      : "bg-amber-400/25 underline decoration-amber-500/80 decoration-2 underline-offset-4",
                    isFocused && "ring-2 ring-primary/60",
                  )}
                >
                  {seg.text}
                </mark>
              );
            })}
          </div>
        </div>
      ) : !active ? (
        <p className="py-4 text-sm text-muted-foreground">{t("piece.emptyText")}</p>
      ) : null}

      {/* Annotations & Overall review */}
      {!active && (
        <div className="space-y-3 border-t pt-3">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <h4 className="flex items-center gap-1.5 text-xs font-semibold">
              <span>{t("notes.title")}</span>
              {resolvedNotes.length > 0 && (
                <Badge variant="secondary" className="text-[11px]">
                  {t("notes.count", { count: resolvedNotes.length })}
                </Badge>
              )}
            </h4>
            {rawText && (
              <span className="text-[11px] text-muted-foreground">{t("notes.selectionHint")}</span>
            )}
          </div>

          {resolvedNotes.length === 0 ? (
            <p className="text-xs text-muted-foreground">{t("notes.empty")}</p>
          ) : (
            <ul className="space-y-1.5">
              {resolvedNotes.map((note) => {
                const isFocused = activeNoteId === note.id;
                return (
                  <li
                    key={note.id}
                    onClick={() => setActiveNoteId(note.id)}
                    className={cn(
                      "rounded-lg border p-2 text-xs transition-colors",
                      isFocused ? "border-primary bg-primary/[0.04]" : "bg-muted/20",
                    )}
                  >
                    <div className="flex items-start justify-between gap-2">
                      <div className="min-w-0 flex-1 space-y-1">
                        {note.quote && (
                          <blockquote className="line-clamp-2 border-l-2 border-primary/60 pl-2 text-[11px] text-muted-foreground">
                            {note.quote}
                          </blockquote>
                        )}
                        <div className="flex flex-wrap items-center gap-1.5">
                          {note.keep && (
                            <Badge
                              variant="outline"
                              className="border-emerald-500/50 text-[10px] text-emerald-700 dark:text-emerald-300"
                            >
                              {t("notes.keepBadge")}
                            </Badge>
                          )}
                          {!note.anchored && (
                            <Badge variant="outline" className="text-[10px] text-amber-600">
                              {t("notes.unanchored")}
                            </Badge>
                          )}
                        </div>
                        <p className="whitespace-pre-wrap text-foreground">{note.comment}</p>
                      </div>

                      <div className="flex shrink-0 items-center gap-0.5">
                        <Button
                          type="button"
                          variant="ghost"
                          size="icon-xs"
                          disabled={savingNotes}
                          aria-label={t("notes.edit")}
                          onClick={(event) => {
                            event.stopPropagation();
                            setComposer({
                              editingNoteId: note.id,
                              start: note.start,
                              end: note.end,
                              quote: note.quote,
                              comment: note.comment,
                              keep: Boolean(note.keep),
                            });
                          }}
                        >
                          <Pencil className="size-3.5" />
                        </Button>
                        <Button
                          type="button"
                          variant="ghost"
                          size="icon-xs"
                          disabled={savingNotes}
                          className="text-destructive hover:text-destructive"
                          aria-label={t("notes.delete")}
                          onClick={(event) => {
                            event.stopPropagation();
                            void handleDeleteNote(note);
                          }}
                        >
                          <Trash2 className="size-3.5" />
                        </Button>
                      </div>
                    </div>
                  </li>
                );
              })}
            </ul>
          )}

          {/* Overall review with local draft separation */}
          <div className="space-y-1.5">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <label
                htmlFor={`trial-overall-${piece.id}`}
                className="text-xs font-medium text-foreground"
              >
                {t("notes.overallLabel")}
              </label>
              <div className="flex items-center gap-1.5">
                {overallDirty && (
                  <Badge
                    variant="outline"
                    className="border-amber-500/50 text-[10px] text-amber-700 dark:text-amber-300"
                  >
                    {t("notes.overallDraftBadge")}
                  </Badge>
                )}
                <Button
                  type="button"
                  size="xs"
                  variant={overallDirty ? "default" : "outline"}
                  disabled={savingNotes || !result || !overallDirty}
                  onClick={() => void handleSaveOverall()}
                >
                  {savingNotes ? (
                    <Loader2 className="size-3 motion-safe:animate-spin" />
                  ) : (
                    <Save className="size-3" />
                  )}
                  <span>{t("notes.saveOverall")}</span>
                </Button>
              </div>
            </div>
            <Textarea
              id={`trial-overall-${piece.id}`}
              rows={compact ? 2 : 3}
              value={effectiveOverall}
              disabled={savingNotes || !result}
              onChange={(event) => {
                const next = event.target.value;
                if (next === review.overall) {
                  setOverallDraft(undefined);
                } else {
                  setOverallDraft({ text: next, baseOverall: review.overall });
                }
              }}
              placeholder={t("notes.overallPlaceholder")}
              className="text-xs leading-relaxed"
            />
          </div>
        </div>
      )}
    </div>
  );
}
