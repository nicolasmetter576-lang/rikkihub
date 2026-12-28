import * as React from "react";
import {
  AlertTriangle,
  Check,
  CheckCheck,
  Copy,
  CopyPlus,
  FileText,
  FlaskConical,
  Loader2,
  Plus,
  Scissors,
  Sparkles,
  Trash2,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import { copyTextToClipboard } from "~/lib/clipboard";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
import { createDistillOperationId, distillApi } from "@overlay/lib/distill";
import {
  applySpanEditsDescending,
  distillAdjustApi,
  extractCandidateConflict,
} from "@overlay/lib/distill-adjust";
import { resolveBlockDisplayTitle } from "@overlay/lib/distill-library";
import { readDistillLocalDraft, useBeforeUnloadGuard, writeDistillLocalDraft } from "@overlay/lib/distill-state";
import type {
  DistillAdoptConflict,
  DistillAdoptConflictKind,
  DistillAdoptItemSelection,
  DistillBlock,
  DistillCandidate,
  DistillCandidateBlockItem,
  DistillCandidateTextSpanEdit,
  DistillStyleDetail,
} from "@overlay/lib/distill-types";
import { createId } from "@overlay/lib/id";
import {
  buildStyleBlockPatches,
  extractRevisionConflictDetails,
  snapSurrogateOffset,
  type DistillFlushOutcome,
  type DistillPartialConflictResult,
  type DistillRevisionConflictContext,
  type DistillRevisionConflictDetails,
} from "./editor-buffer";
import {
  BlockedActionButton,
  DistillSideSheet,
  TOUCH_BTN_CLASS,
} from "./library-surface";

const NEW_BLOCK_TARGET = "__new_block__";

type CandidateBucket = "matched" | "duplicate" | "unclassified" | "extra_note";

interface EditableCandidateItem {
  id: string;
  /** Non-null when this row corresponds directly to a server-stored `DistillCandidateBlockItem.itemId`. */
  serverItemId: string | null;
  bucket: CandidateBucket;
  matchKind: string;
  targetBlockId: string | null;
  title: string;
  content: string;
  baseContent: string | null;
  checked: boolean;
  adopted: boolean;
  manual: boolean;
  spanEdits: DistillCandidateTextSpanEdit[];
  expandedToWholeBlock: boolean;
  dirtyEdit: boolean;
  /** Monotonic per-item local edit counter so async save only clears dirtyEdit if no newer edits arrived. */
  editSeq: number;
  /** True once the user explicitly modified selection, target, title, or text. */
  userTouched: boolean;
  /** Last server-observed content for detecting remote changes while dirtyEdit is true. */
  remoteBaselineContent: string;
  /** Incoming remote content when server changed an item that has local dirty edits. */
  remoteConflictContent?: string | null;
  /** True if server discarded/removed this item while local dirty edits exist. */
  remoteRemoved?: boolean;
}

function classifyMatchKind(matchKind: string): CandidateBucket {
  switch (matchKind) {
    case "matched":
    case "bare_text":
      return "matched";
    case "duplicate":
      return "duplicate";
    case "extra_note":
      return "extra_note";
    default:
      // Preserve unknown_heading and any unrecognized extension matchKind verbatim.
      return "unclassified";
  }
}

function resolveDefaultTargetBlockId(
  item: DistillCandidateBlockItem,
  currentBlocks: readonly DistillBlock[],
): string | null {
  if (item.targetBlockId && currentBlocks.some((b) => b.id === item.targetBlockId)) {
    return item.targetBlockId;
  }
  if (item.key) {
    const byKey = currentBlocks.filter((b) => b.key === item.key);
    if (byKey.length === 1) return byKey[0].id;
  }
  return null;
}

function buildEditableItems(
  candidate: DistillCandidate,
  currentBlocks: readonly DistillBlock[],
  baseVersionBlocks: readonly DistillBlock[] | null,
): EditableCandidateItem[] {
  const baseById = new Map((baseVersionBlocks ?? []).map((b) => [b.id, b]));
  return candidate.items
    .filter((item) => !item.discarded)
    .map((item) => {
      const bucket = classifyMatchKind(item.matchKind);
      const targetBlockId = resolveDefaultTargetBlockId(item, currentBlocks);
      const baseContent =
        item.baseContent ??
        (targetBlockId ? (baseById.get(targetBlockId)?.content ?? null) : null);
      return {
        id: item.itemId || createId(),
        serverItemId: item.itemId || null,
        bucket,
        matchKind: item.matchKind,
        targetBlockId,
        title: item.heading,
        content: item.content,
        baseContent,
        checked: bucket === "matched" && !item.adopted,
        adopted: item.adopted,
        manual: false,
        spanEdits: item.spanEdits ?? [],
        expandedToWholeBlock: Boolean(item.expandedToWholeBlock),
        dirtyEdit: false,
        editSeq: 0,
        userTouched: false,
        remoteBaselineContent: item.content,
        remoteConflictContent: null,
        remoteRemoved: false,
      };
    });
}

export interface DistillCandidatePanelProps {
  open: boolean;
  style: DistillStyleDetail;
  candidates: readonly DistillCandidate[];
  /** Optional candidate ID to pre-focus when opening the panel. */
  initialCandidateId?: string | null;
  /** True when showing raw partial output from an interrupted/truncated job without a persisted candidateId. */
  isSyntheticPartial?: boolean;
  currentBlocks: readonly DistillBlock[];
  baseVersionBlocks: readonly DistillBlock[] | null;
  onOpenChange: (open: boolean) => void;
  /** Flush pending local edits before server adoption; only `confirmed` may proceed. */
  onBeforeMutate: () => Promise<DistillFlushOutcome>;
  onStyleUpdated: (
    style: DistillStyleDetail,
    context?: { baseBlocksBeforeAction?: readonly DistillBlock[]; editSeqBeforeAction?: number },
  ) => boolean;
  onStyleCreated: (style: DistillStyleDetail) => void;
  onPartialConflict: (result: DistillPartialConflictResult) => void;
  onRevisionConflict: (
    details: DistillRevisionConflictDetails,
    context: DistillRevisionConflictContext,
  ) => Promise<void>;
  onCandidateChanged: () => void;
  onCandidateDiscarded: (candidateId: string) => void;
  onReExtractBlock: (blockId: string) => void;
  onContinueAdjustCandidate?: (candidate: DistillCandidate) => void;
  onTrialCandidate?: (candidateId: string) => void;
}

export function DistillCandidatePanel({
  open,
  style,
  candidates,
  initialCandidateId = null,
  isSyntheticPartial = false,
  currentBlocks,
  baseVersionBlocks,
  onOpenChange,
  onBeforeMutate,
  onStyleUpdated,
  onStyleCreated,
  onPartialConflict,
  onRevisionConflict,
  onCandidateChanged,
  onCandidateDiscarded,
  onReExtractBlock,
  onContinueAdjustCandidate,
  onTrialCandidate,
}: DistillCandidatePanelProps) {
  const { t, i18n } = useTranslation("distill");
  const { t: ta } = useTranslation("distillAdjust");
  const isZh = i18n.language.toLowerCase().startsWith("zh");

  const [selectedCandidateId, setSelectedCandidateId] = React.useState<string | null>(
    initialCandidateId,
  );
  React.useEffect(() => {
    if (open && initialCandidateId) {
      setSelectedCandidateId(initialCandidateId);
    }
  }, [initialCandidateId, open]);
  const candidate = React.useMemo(
    () =>
      candidates.find((c) => c.id === selectedCandidateId) ?? candidates[0] ?? null,
    [candidates, selectedCandidateId],
  );

  const [items, setItems] = React.useState<EditableCandidateItem[]>([]);
  const [adoptConflicts, setAdoptConflicts] = React.useState<DistillAdoptConflict[]>([]);
  const [conflictMergeDrafts, setConflictMergeDrafts] = React.useState<Record<string, string>>({});
  const [busy, setBusy] = React.useState(false);
  const [saveAsNewOpen, setSaveAsNewOpen] = React.useState(false);
  const [saveAsNewName, setSaveAsNewName] = React.useState("");

  // Raw output & extra-note manual slicing state.
  const [rawOpen, setRawOpen] = React.useState(false);
  const [rawSlice, setRawSlice] = React.useState<{ start: number; end: number }>({
    start: 0,
    end: 0,
  });
  const [rawTargetBlockId, setRawTargetBlockId] = React.useState<string>(NEW_BLOCK_TARGET);
  const [rawNewTitle, setRawNewTitle] = React.useState("");

  const [extraSliceById, setExtraSliceById] = React.useState<
    Record<string, { start: number; end: number }>
  >({});
  const [extraTargetById, setExtraTargetById] = React.useState<Record<string, string>>({});

  const cursorByItemRef = React.useRef<Map<string, number>>(new Map());
  const currentBlocksRef = React.useRef(currentBlocks);
  currentBlocksRef.current = currentBlocks;
  const baseVersionBlocksRef = React.useRef(baseVersionBlocks);
  baseVersionBlocksRef.current = baseVersionBlocks;
  const initializedKeyRef = React.useRef<string | null>(null);
  const lastRevisionRef = React.useRef<number | null>(null);

  // New Discovery D: Key full reset only on `${candidate.id}:${candidate.attempt}` (NOT revision).
  // When candidate.revision advances after saving or adopting one item, merge per-item by
  // serverItemId so unsaved edits and choices in other items are preserved.
  const candidateIdentityKey = candidate ? `${candidate.id}:${candidate.attempt}` : "";
  const candidateRevision = candidate?.revision ?? 1;
  const draftKey = candidateIdentityKey ? "candidate:" + style.id + ":" + candidateIdentityKey : "";
  const [loadedDraftKey, setLoadedDraftKey] = React.useState("");
  type LocalCandidateEdits = { items: EditableCandidateItem[]; name: string; rawTitle: string; merges: Record<string, string> };
  React.useEffect(() => {
    if (!open || !draftKey || loadedDraftKey !== draftKey) return;
    const changed = items.filter((item) => !item.adopted && (item.dirtyEdit || item.userTouched || item.manual));
    const hasDraft = changed.length || saveAsNewName || rawNewTitle || Object.keys(conflictMergeDrafts).length;
    writeDistillLocalDraft<LocalCandidateEdits>(draftKey, hasDraft ? {
      items: changed, name: saveAsNewName, rawTitle: rawNewTitle, merges: conflictMergeDrafts,
    } : undefined);
  }, [conflictMergeDrafts, draftKey, items, loadedDraftKey, open, rawNewTitle, saveAsNewName]);
  React.useEffect(() => {
    if (!open) {
      initializedKeyRef.current = null;
      setLoadedDraftKey("");
      lastRevisionRef.current = null;
      setSaveAsNewOpen(false);
      return;
    }
    if (!candidate) return;
    const built = buildEditableItems(
      candidate,
      currentBlocksRef.current,
      baseVersionBlocksRef.current,
    );
    if (initializedKeyRef.current !== candidateIdentityKey) {
      initializedKeyRef.current = candidateIdentityKey;
      lastRevisionRef.current = candidateRevision;
      setSelectedCandidateId(candidate.id);
      const recovered = readDistillLocalDraft<LocalCandidateEdits>(draftKey);
      setLoadedDraftKey(draftKey);
      const remaining = [...built];
      for (const local of recovered?.items ?? []) {
        const index = local.serverItemId ? remaining.findIndex((row) => row.serverItemId === local.serverItemId) : -1;
        if (index < 0) {
          remaining.push({ ...local, remoteRemoved: Boolean(local.serverItemId) });
          continue;
        }
        const remote = remaining[index];
        if (remote.adopted) {
          if (local.dirtyEdit && local.content !== remote.content) {
            remaining.push({ ...local, id: createId(), serverItemId: null, manual: true, checked: false });
          }
          continue;
        }
        remaining[index] = {
          ...local,
          content: local.dirtyEdit ? local.content : remote.content,
          remoteBaselineContent: remote.content,
          remoteConflictContent: local.dirtyEdit && local.remoteBaselineContent !== remote.content &&
            local.content !== remote.content ? remote.content : local.remoteConflictContent,
        };
      }
      setItems(remaining);
      setAdoptConflicts([]);
      setSaveAsNewName(recovered?.name ?? "");
      setConflictMergeDrafts(recovered?.merges ?? {});
      const hasEditableNonExtra = built.some((item) => item.bucket !== "extra_note");
      setRawOpen(
        Boolean(candidate.adjustmentMeta?.parsePartial) ||
          (!hasEditableNonExtra && Boolean(candidate.rawText)),
      );
      setRawSlice({ start: 0, end: 0 });
      setRawTargetBlockId(currentBlocksRef.current[0]?.id ?? NEW_BLOCK_TARGET);
      setRawNewTitle(recovered?.rawTitle ?? "");
      setExtraSliceById({});
      setExtraTargetById({});
      setSaveAsNewOpen(false);
      cursorByItemRef.current.clear();
      return;
    }

    if (lastRevisionRef.current === candidateRevision) return;
    lastRevisionRef.current = candidateRevision;
    setItems((prev) => {
      const incomingByServerId = new Map<string, EditableCandidateItem>();
      for (const row of built) {
        if (row.serverItemId) incomingByServerId.set(row.serverItemId, row);
      }
      const seenServerIds = new Set<string>();
      const merged: EditableCandidateItem[] = [];
      for (const existing of prev) {
        if (!existing.serverItemId) {
          merged.push(existing);
          continue;
        }
        seenServerIds.add(existing.serverItemId);
        const incoming = incomingByServerId.get(existing.serverItemId);
        if (!incoming) {
          if (existing.dirtyEdit) {
            merged.push({ ...existing, remoteRemoved: true });
          }
          continue;
        }
        if (!existing.dirtyEdit && !existing.userTouched) {
          merged.push({ ...incoming, id: existing.id });
          continue;
        }
        const remoteChanged =
          incoming.content !== existing.remoteBaselineContent &&
          incoming.content !== existing.content;
        merged.push({
          ...existing,
          adopted: incoming.adopted,
          checked: incoming.adopted ? false : existing.checked,
          baseContent: existing.baseContent ?? incoming.baseContent,
          remoteBaselineContent: incoming.content,
          remoteConflictContent:
            existing.dirtyEdit && remoteChanged
              ? incoming.content
              : incoming.content === existing.content
                ? null
                : existing.remoteConflictContent,
          remoteRemoved: false,
        });
      }
      for (const incoming of built) {
        if (incoming.serverItemId && !seenServerIds.has(incoming.serverItemId)) {
          merged.push(incoming);
        }
      }
      return merged;
    });
  }, [candidate, candidateIdentityKey, candidateRevision, draftKey, open]);

  useBeforeUnloadGuard(open && Boolean(saveAsNewName || rawNewTitle || Object.keys(conflictMergeDrafts).length ||
    items.some((item) => item.dirtyEdit && !item.adopted)));

  // Lazily backfill the Original column once baseVersionBlocks arrives without wiping edits or conflicts.
  React.useEffect(() => {
    if (!open || !baseVersionBlocks || baseVersionBlocks.length === 0) return;
    const baseById = new Map(baseVersionBlocks.map((b) => [b.id, b]));
    setItems((prev) => {
      let changed = false;
      const next = prev.map((item) => {
        if (item.baseContent !== null || !item.targetBlockId) return item;
        const found = baseById.get(item.targetBlockId);
        if (!found) return item;
        changed = true;
        return { ...item, baseContent: found.content };
      });
      return changed ? next : prev;
    });
  }, [baseVersionBlocks, open]);

  const currentBlockById = React.useMemo(
    () => new Map(currentBlocks.map((b) => [b.id, b])),
    [currentBlocks],
  );
  const baseBlockById = React.useMemo(
    () => new Map((baseVersionBlocks ?? []).map((b) => [b.id, b])),
    [baseVersionBlocks],
  );

  const matchedItems = React.useMemo(
    () => items.filter((item) => item.bucket === "matched"),
    [items],
  );
  const duplicateItems = React.useMemo(
    () => items.filter((item) => item.bucket === "duplicate"),
    [items],
  );
  const unclassifiedItems = React.useMemo(
    () => items.filter((item) => item.bucket === "unclassified"),
    [items],
  );
  const extraNoteItems = React.useMemo(
    () => items.filter((item) => item.bucket === "extra_note"),
    [items],
  );

  // Extra notes are NEVER auto-checked or auto-adopted by "applyAll"; user must explicitly slice/assign them.
  const checkedAdoptableItems = React.useMemo(
    () => items.filter((item) => item.bucket !== "extra_note" && item.checked && !item.adopted),
    [items],
  );
  const allUnadoptedAdoptableItems = React.useMemo(
    () => items.filter((item) => item.bucket !== "extra_note" && !item.adopted),
    [items],
  );

  const updateItem = (
    itemId: string,
    updater: (prev: EditableCandidateItem) => EditableCandidateItem,
  ) => {
    setItems((prev) => prev.map((item) => (item.id === itemId ? updater(item) : item)));
  };

  const handleSplitAtCursor = (item: EditableCandidateItem) => {
    const rawPos = cursorByItemRef.current.get(item.id) ?? Math.floor(item.content.length / 2);
    const pos = snapSurrogateOffset(item.content, rawPos, false);
    if (pos <= 0 || pos >= item.content.length) {
      toast.info(
        t("candidate.splitCursorHint", {
          defaultValue: isZh
            ? "请先将光标放在正文中间再拆分"
            : "Place the cursor inside the text before splitting",
        }),
      );
      return;
    }

    const firstHalf = item.content.slice(0, pos).trimEnd();
    const secondHalf = item.content.slice(pos).trimStart();
    if (!firstHalf || !secondHalf) return;

    const secondItem: EditableCandidateItem = {
      id: createId(),
      serverItemId: null,
      bucket: "unclassified",
      matchKind: "unknown_heading",
      targetBlockId: null,
      title: item.title || t("blocks.custom"),
      content: secondHalf,
      baseContent: null,
      checked: false,
      adopted: false,
      manual: true,
      spanEdits: [],
      expandedToWholeBlock: false,
      dirtyEdit: true,
      editSeq: 1,
      userTouched: true,
      remoteBaselineContent: "",
      remoteConflictContent: null,
      remoteRemoved: false,
    };

    setItems((prev) => {
      const idx = prev.findIndex((entry) => entry.id === item.id);
      if (idx < 0) return prev;
      const next = prev.slice();
      next[idx] = {
        ...item,
        content: firstHalf,
        dirtyEdit: true,
        editSeq: item.editSeq + 1,
        userTouched: true,
      };
      next.splice(idx + 1, 0, secondItem);
      return next;
    });
  };

  const addManualSegment = (
    sourceText: string,
    slice: { start: number; end: number } | undefined,
    targetChoice: string,
    customTitle: string,
  ) => {
    const rawStart = slice ? Math.min(slice.start, slice.end) : 0;
    const rawEnd = slice ? Math.max(slice.start, slice.end) : 0;
    const start = snapSurrogateOffset(sourceText, rawStart, false);
    const end = snapSurrogateOffset(sourceText, rawEnd, true);
    const selectedText = end > start ? sourceText.slice(start, end) : sourceText;
    if (!selectedText.trim()) return;

    const targetBlockId = targetChoice === NEW_BLOCK_TARGET ? null : targetChoice;
    const targetBlock = targetBlockId ? currentBlockById.get(targetBlockId) : null;
    const resolvedTitle = targetBlock
      ? resolveBlockDisplayTitle(targetBlock, t)
      : customTitle.trim() || t("blocks.custom");

    const newItem: EditableCandidateItem = {
      id: createId(),
      serverItemId: null,
      bucket: targetBlockId ? "matched" : "unclassified",
      matchKind: "manual",
      targetBlockId,
      title: resolvedTitle,
      content: selectedText,
      baseContent: targetBlockId ? (baseBlockById.get(targetBlockId)?.content ?? null) : null,
      checked: true,
      adopted: false,
      manual: true,
      spanEdits: [],
      expandedToWholeBlock: false,
      dirtyEdit: true,
      editSeq: 1,
      userTouched: true,
      remoteBaselineContent: "",
      remoteConflictContent: null,
      remoteRemoved: false,
    };

    setItems((prev) => [...prev, newItem]);
    setRawNewTitle("");
  };

  const handleCopyText = async (text: string) => {
    if (!text) return;
    try {
      await copyTextToClipboard(text);
      toast.success(t("common.copied"));
    } catch {
      toast.error(t("library.copyFailed"));
    }
  };

  const applyManualItemsViaStyleUpdate = async (
    baseStyle: DistillStyleDetail,
    manualItems: readonly EditableCandidateItem[],
    createBackupFirst: boolean,
  ): Promise<DistillStyleDetail | null> => {
    if (manualItems.length === 0) return baseStyle;

    const now = Date.now();
    const nextBlocks = baseStyle.blocks.map((block) => ({ ...block }));
    for (const item of manualItems) {
      if (item.targetBlockId) {
        const idx = nextBlocks.findIndex((b) => b.id === item.targetBlockId);
        if (idx >= 0) {
          nextBlocks[idx] = { ...nextBlocks[idx], content: item.content, updatedAt: now };
          continue;
        }
      }
      nextBlocks.push({
        id: createId(),
        key: null,
        title: item.title.trim() || t("blocks.custom"),
        enabled: true,
        content: item.content,
        orderIndex: nextBlocks.length,
        revision: 1,
        updatedAt: now,
      });
    }

    if (createBackupFirst) {
      try {
        await distillApi.createVersion(baseStyle.id, {
          operationId: createDistillOperationId(),
          baseRevision: baseStyle.revision,
          name: t("version.kindAuto"),
        });
      } catch (error) {
        const revisionConflict = extractRevisionConflictDetails(error);
        if (revisionConflict) {
          await onRevisionConflict(revisionConflict, {
            expectedStyle: baseStyle,
            expectedBlocks: baseStyle.blocks,
            proposedBlocks: nextBlocks,
          });
          return null;
        }
        throw error;
      }
    }

    const { blockPatches, blockOrderChange } = buildStyleBlockPatches(baseStyle.blocks, nextBlocks);
    const result = await distillApi.updateStyle(baseStyle.id, {
      operationId: createDistillOperationId(),
      styleId: baseStyle.id,
      baseRevision: baseStyle.revision,
      blockPatches,
      blockOrderChange,
    });

    if (result.type === "applied") {
      return result.style;
    }
    if (result.type === "partial_conflict") {
      onPartialConflict(result);
      return null;
    }
    toast.error(t("editor.saveFailed"));
    return null;
  };

  const applyItemsToCurrentStyle = async (
    toApply: readonly EditableCandidateItem[],
    closeAfter: boolean,
    forceOverwriteItemIds: string[] = [],
    forceContextByItemId?: Record<
      string,
      {
        overrideContent: string;
        expectedCurrentContent: string;
        expectedCurrentBlockRevision?: number | null;
      }
    >,
  ) => {
    if (!candidate || toApply.length === 0 || busy) return;
    setBusy(true);
    try {
      const flushOutcome = await onBeforeMutate();
      if (flushOutcome.status !== "confirmed") {
        if (flushOutcome.status === "failed") {
          toast.error(flushOutcome.message);
        }
        return;
      }

      let latestStyle = flushOutcome.style;
      let actionBaseBlocks: readonly DistillBlock[] = flushOutcome.confirmedBlocks;
      const actionEditSeq = flushOutcome.confirmedEditSeq;

      const serverBacked = isSyntheticPartial
        ? []
        : toApply.filter((item) => item.serverItemId !== null);
      const manualOnly = isSyntheticPartial
        ? toApply
        : toApply.filter((item) => item.serverItemId === null);

      const adoptedLocalIds = new Set<string>();
      let backupAlreadyCreated = false;
      let hasRemainingConflicts = false;

      if (serverBacked.length > 0) {
        const selections: DistillAdoptItemSelection[] = serverBacked.map((item) => {
          const forceCtx = item.serverItemId ? forceContextByItemId?.[item.serverItemId] : undefined;
          const isSpanMode = item.spanEdits.length > 0 && !item.expandedToWholeBlock && !forceCtx;
          return {
            itemId: item.serverItemId!,
            targetBlockId: item.targetBlockId ?? null,
            overrideContent: forceCtx
              ? forceCtx.overrideContent
              : isSpanMode
                ? null
                : item.content,
            overrideTitle:
              item.targetBlockId === null ? item.title.trim() || t("blocks.custom") : null,
            createNewBlock: item.targetBlockId === null,
            overrideSpanEdits: isSpanMode ? item.spanEdits : null,
            expectedCurrentContent: forceCtx?.expectedCurrentContent ?? null,
            expectedCurrentBlockRevision: forceCtx?.expectedCurrentBlockRevision ?? null,
          };
        });

        const adoptResult = await distillApi.adoptCandidate(latestStyle.id, {
          operationId: createDistillOperationId(),
          styleId: latestStyle.id,
          candidateId: candidate.id,
          selections,
          forceOverwriteItemIds:
            forceOverwriteItemIds.length > 0 ? forceOverwriteItemIds : undefined,
          createBackupVersion: true,
          expectedCandidateRevision: candidate.revision ?? null,
        });

        if (adoptResult.type === "not_found") {
          toast.error(t("common.loadFailed"));
          onCandidateChanged();
          return;
        }

        const cleanMerge = onStyleUpdated(adoptResult.style, {
          baseBlocksBeforeAction: actionBaseBlocks,
          editSeqBeforeAction: actionEditSeq,
        });
        if (!cleanMerge) {
          hasRemainingConflicts = true;
        }
        latestStyle = adoptResult.style;
        actionBaseBlocks = adoptResult.style.blocks;
        backupAlreadyCreated = Boolean(adoptResult.backupVersionId);
        onCandidateChanged();

        const adoptedServerIdSet = new Set(adoptResult.adoptedItemIds);
        for (const item of serverBacked) {
          if (item.serverItemId && adoptedServerIdSet.has(item.serverItemId)) {
            adoptedLocalIds.add(item.id);
          }
        }

        if (adoptResult.type === "partial_conflict") {
          setAdoptConflicts(adoptResult.conflicts);
          setConflictMergeDrafts((prev) => {
            const next = { ...prev };
            for (const cf of adoptResult.conflicts) {
              next[cf.itemId] = cf.candidateContent;
            }
            return next;
          });
          hasRemainingConflicts = hasRemainingConflicts || adoptResult.conflicts.length > 0;
        } else {
          setAdoptConflicts([]);
          setConflictMergeDrafts({});
        }
      }

      if (manualOnly.length > 0) {
        const updated = await applyManualItemsViaStyleUpdate(
          latestStyle,
          manualOnly,
          !backupAlreadyCreated,
        );
        if (updated) {
          const cleanMerge = onStyleUpdated(updated, {
            baseBlocksBeforeAction: actionBaseBlocks,
            editSeqBeforeAction: actionEditSeq,
          });
          if (!cleanMerge) {
            hasRemainingConflicts = true;
          }
          latestStyle = updated;
          for (const item of manualOnly) {
            adoptedLocalIds.add(item.id);
          }
        } else {
          hasRemainingConflicts = true;
        }
      }

      if (adoptedLocalIds.size > 0) {
        setItems((prev) =>
          prev.map((item) =>
            adoptedLocalIds.has(item.id)
              ? { ...item, adopted: true, checked: false }
              : item,
          ),
        );
        toast.success(t("candidate.appliedToast"));
      }

      if (closeAfter && !hasRemainingConflicts) {
        onOpenChange(false);
      }
    } catch (error) {
      const candConflict = extractCandidateConflict(error);
      if (candConflict) {
        toast.error(ta("revisionConflict"));
        onCandidateChanged();
      } else {
        toast.error(extractErrorMessage(error, t("editor.saveFailed")));
      }
    } finally {
      setBusy(false);
    }
  };

  const handleSaveCandidateItemEdit = async (
    item: EditableCandidateItem,
    expandToWholeBlock = false,
  ) => {
    if (!candidate || !item.serverItemId || isSyntheticPartial || busy) return;
    const sentEditSeq = item.editSeq;
    const sentContent = item.content;
    setBusy(true);
    try {
      const isSpanMode =
        item.spanEdits.length > 0 && !item.expandedToWholeBlock && !expandToWholeBlock;
      await distillAdjustApi.editCandidateItem(style.id, candidate.id, {
        itemId: item.serverItemId,
        targetBlockId: item.targetBlockId,
        updateTargetBlockId: true,
        content: isSpanMode ? null : sentContent,
        expectedCandidateRevision: candidate.revision ?? null,
        spanEdits: isSpanMode ? item.spanEdits : null,
        expandToWholeBlock,
      });
      updateItem(item.id, (prev) => ({
        ...prev,
        expandedToWholeBlock: prev.expandedToWholeBlock || expandToWholeBlock,
        dirtyEdit: prev.editSeq === sentEditSeq ? false : prev.dirtyEdit,
        remoteBaselineContent: sentContent,
        remoteConflictContent: prev.editSeq === sentEditSeq ? null : prev.remoteConflictContent,
      }));
      onCandidateChanged();
      toast.success(ta("editSaved"));
    } catch (error) {
      const candConflict = extractCandidateConflict(error);
      if (candConflict) {
        toast.error(ta("revisionConflict"));
        onCandidateChanged();
      } else {
        toast.error(extractErrorMessage(error, t("editor.saveFailed")));
      }
    } finally {
      setBusy(false);
    }
  };

  const handleForceAdoptConflict = async (conflict: DistillAdoptConflict) => {
    const matched = items.find((item) => item.serverItemId === conflict.itemId);
    if (!matched) return;
    const mergedText = conflictMergeDrafts[conflict.itemId] ?? conflict.candidateContent;
    await applyItemsToCurrentStyle([matched], false, [conflict.itemId], {
      [conflict.itemId]: {
        overrideContent: mergedText,
        expectedCurrentContent: conflict.currentContent,
        expectedCurrentBlockRevision: conflict.currentBlockRevision ?? null,
      },
    });
  };

  const handleKeepCurrentForConflict = (conflict: DistillAdoptConflict) => {
    setAdoptConflicts((prev) => prev.filter((item) => item.itemId !== conflict.itemId));
  };

  const handleSaveAsNewStyle = async (newName: string) => {
    if (!candidate || busy) return;
    const chosen =
      checkedAdoptableItems.length > 0 ? checkedAdoptableItems : allUnadoptedAdoptableItems;
    if (chosen.length === 0) return;

    const trimmedName =
      newName.trim() || `${style.name || t("library.untitled")} (${t("candidate.badge")})`;
    setBusy(true);
    try {
      let created: DistillStyleDetail;
      const allServerBacked = !isSyntheticPartial && chosen.every((item) => item.serverItemId);
      if (allServerBacked) {
        const overrideContents: Record<string, string> = {};
        for (const item of chosen) {
          if (item.serverItemId) overrideContents[item.serverItemId] = item.content;
        }
        created = await distillAdjustApi.saveCandidateAsNewStyle(style.id, candidate.id, {
          operationId: createDistillOperationId(),
          itemIds: chosen.map((item) => item.serverItemId!),
          newName: trimmedName,
          expectedCandidateRevision: candidate.revision ?? null,
          overrideContents,
          includeBaseBlocks: Boolean(candidate.baseBlocks && candidate.baseBlocks.length > 0),
        });
      } else {
        const now = Date.now();
        const blocksToCreate: DistillBlock[] = chosen.map((item, idx) => {
          const target = item.targetBlockId ? currentBlockById.get(item.targetBlockId) : null;
          return {
            id: createId(),
            key: target?.key ?? null,
            title: target
              ? resolveBlockDisplayTitle(target, t)
              : item.title.trim() || t("blocks.custom"),
            enabled: true,
            content: item.content,
            orderIndex: idx,
            revision: 1,
            updatedAt: now,
          };
        });
        created = await distillApi.createStyle({
          operationId: createDistillOperationId(),
          name: trimmedName,
          blocks: blocksToCreate,
        });
      }
      setSaveAsNewOpen(false);
      onOpenChange(false);
      onStyleCreated(created);
      toast.success(t("library.duplicatedToast", { name: created.name || trimmedName }));
    } catch (error) {
      const candConflict = extractCandidateConflict(error);
      if (candConflict) {
        toast.error(ta("revisionConflict"));
        onCandidateChanged();
      } else {
        toast.error(extractErrorMessage(error, t("editor.saveFailed")));
      }
    } finally {
      setBusy(false);
    }
  };

  const handleDiscard = async () => {
    if (!candidate || busy) return;
    if (isSyntheticPartial) {
      onCandidateDiscarded(candidate.id);
      onOpenChange(false);
      toast.success(t("candidate.discardedToast"));
      return;
    }

    setBusy(true);
    try {
      await distillApi.discardCandidate(style.id, candidate.id, createDistillOperationId());
      onCandidateDiscarded(candidate.id);
      if (candidates.length <= 1) {
        onOpenChange(false);
      }
      toast.success(t("candidate.discardedToast"));
    } catch (error) {
      toast.error(extractErrorMessage(error, t("editor.saveFailed")));
    } finally {
      setBusy(false);
    }
  };

  const renderEditableCard = (item: EditableCandidateItem) => {
    const targetBlock = item.targetBlockId ? currentBlockById.get(item.targetBlockId) : null;
    const currentText = targetBlock?.content ?? "";
    const originalText =
      item.baseContent ??
      (item.targetBlockId ? (baseBlockById.get(item.targetBlockId)?.content ?? null) : null);
    const currentEditedSinceBase = originalText !== null && originalText !== currentText;

    return (
      <article
        key={item.id}
        data-distill-candidate-item={item.id}
        className={cn(
          "space-y-2.5 rounded-lg border p-3",
          item.adopted && "border-dashed bg-muted/30 opacity-75",
        )}
      >
        <div className="flex flex-wrap items-center gap-2">
          <Checkbox
            checked={item.checked}
            disabled={busy || item.adopted}
            aria-label={`${t("candidate.applyBlock")} ${item.title || t("blocks.unnamed")}`}
            onCheckedChange={(checked) =>
              updateItem(item.id, (prev) => ({
                ...prev,
                checked: checked === true,
                userTouched: true,
              }))
            }
          />

          <div className="flex min-w-0 flex-1 flex-wrap items-center gap-1.5">
            <span className="truncate text-sm font-semibold">
              {item.title || t("blocks.unnamed")}
            </span>
            {item.bucket === "duplicate" && (
              <Badge variant="outline" className="text-[11px] text-amber-600 dark:text-amber-400">
                {t("candidate.duplicateTitle")}
              </Badge>
            )}
            {item.bucket === "unclassified" && (
              <Badge variant="outline" className="text-[11px]">
                {t("candidate.unclassifiedTitle")}
              </Badge>
            )}
            {item.remoteRemoved && (
              <Badge variant="destructive" className="text-[11px]">
                {isZh ? "远端已移除，本地编辑已保留" : "Removed remotely; local edit kept"}
              </Badge>
            )}
            {item.adopted && (
              <Badge variant="secondary" className="text-[11px]">
                <Check className="mr-0.5 size-3" />
                {t("common.saved")}
              </Badge>
            )}
          </div>

          <div className="flex flex-wrap items-center gap-1.5">
            <label className="flex items-center gap-1.5 text-xs text-muted-foreground">
              <span className="sr-only">{t("candidate.assignBlock")}</span>
              <select
                value={item.targetBlockId ?? NEW_BLOCK_TARGET}
                disabled={busy || item.adopted}
                aria-label={t("candidate.assignBlock")}
                onChange={(event) => {
                  const val = event.target.value;
                  const nextTargetId = val === NEW_BLOCK_TARGET ? null : val;
                  const nextTarget = nextTargetId ? currentBlockById.get(nextTargetId) : null;
                  updateItem(item.id, (prev) => ({
                    ...prev,
                    targetBlockId: nextTargetId,
                    baseContent: nextTargetId
                      ? (baseBlockById.get(nextTargetId)?.content ?? prev.baseContent)
                      : null,
                    title: nextTarget ? resolveBlockDisplayTitle(nextTarget, t) : prev.title,
                    dirtyEdit: true,
                    editSeq: prev.editSeq + 1,
                    userTouched: true,
                  }));
                }}
                className="h-9 max-w-[180px] rounded-md border bg-background px-2 text-xs text-foreground sm:h-8"
              >
                <option value={NEW_BLOCK_TARGET}>+ {t("editor.addBlock")}</option>
                {currentBlocks.map((block) => (
                  <option key={block.id} value={block.id}>
                    {resolveBlockDisplayTitle(block, t)}
                  </option>
                ))}
              </select>
            </label>

            {item.targetBlockId === null && (
              <Input
                value={item.title}
                disabled={busy || item.adopted}
                onChange={(event) =>
                  updateItem(item.id, (prev) => ({
                    ...prev,
                    title: event.target.value,
                    dirtyEdit: true,
                    editSeq: prev.editSeq + 1,
                    userTouched: true,
                  }))
                }
                placeholder={t("editor.renameBlock")}
                className="h-9 w-32 text-xs sm:h-8"
              />
            )}

            <Button
              type="button"
              variant="ghost"
              size="xs"
              disabled={busy || item.adopted || item.content.length < 2}
              onClick={() => handleSplitAtCursor(item)}
              title={t("candidate.splitSegment", {
                defaultValue: isZh ? "按光标拆分" : "Split at cursor",
              })}
            >
              <Scissors className="size-3.5" />
              <span className="hidden sm:inline">
                {t("candidate.splitSegment", {
                  defaultValue: isZh ? "拆分" : "Split",
                })}
              </span>
            </Button>

            <Button
              type="button"
              variant="ghost"
              size="icon-sm"
              className="size-7"
              onClick={() => void handleCopyText(item.content)}
              aria-label={t("common.copy")}
              title={t("common.copy")}
            >
              <Copy className="size-3.5" />
            </Button>

            <Button
              type="button"
              variant="outline"
              size="xs"
              disabled={busy || item.adopted}
              onClick={() => void applyItemsToCurrentStyle([item], false)}
            >
              <Check className="size-3.5" />
              <span>{t("candidate.applyBlock")}</span>
            </Button>
          </div>
        </div>

        {/* 3-way comparison (Original / Current / Candidate) when linked to an existing block */}
        <div
          className={cn(
            "grid gap-2",
            targetBlock
              ? originalText !== null && originalText !== currentText
                ? "lg:grid-cols-3"
                : "md:grid-cols-2"
              : "grid-cols-1",
          )}
        >
          {targetBlock && originalText !== null && originalText !== currentText && (
            <div className="flex min-w-0 flex-col rounded-md border bg-muted/35 p-2">
              <div className="mb-1 flex items-center justify-between gap-1 text-[11px] font-medium text-muted-foreground">
                <span>{t("candidate.originalCol")}</span>
                {originalText.length > 0 && (
                  <Button
                    type="button"
                    variant="ghost"
                    size="icon-sm"
                    className="size-5"
                    onClick={() => void handleCopyText(originalText)}
                    aria-label={t("common.copy")}
                  >
                    <Copy className="size-3" />
                  </Button>
                )}
              </div>
              <pre className="max-h-44 overflow-auto whitespace-pre-wrap break-words font-sans text-xs leading-relaxed text-muted-foreground">
                {originalText || "—"}
              </pre>
            </div>
          )}

          {targetBlock && (
            <div
              className={cn(
                "flex min-w-0 flex-col rounded-md border p-2",
                currentEditedSinceBase
                  ? "border-amber-500/45 bg-amber-500/5"
                  : "bg-muted/25",
              )}
            >
              <div className="mb-1 flex items-center justify-between gap-1 text-[11px] font-medium text-muted-foreground">
                <span>
                  {t("candidate.currentCol")}
                  {currentEditedSinceBase ? ` · ${t("editor.dirtyUnsaved")}` : ""}
                </span>
                {currentText.length > 0 && (
                  <Button
                    type="button"
                    variant="ghost"
                    size="icon-sm"
                    className="size-5"
                    onClick={() => void handleCopyText(currentText)}
                    aria-label={t("common.copy")}
                  >
                    <Copy className="size-3" />
                  </Button>
                )}
              </div>
              <pre className="max-h-44 overflow-auto whitespace-pre-wrap break-words font-sans text-xs leading-relaxed text-foreground">
                {currentText || "—"}
              </pre>
            </div>
          )}

          <div className="flex min-w-0 flex-col gap-1.5">
            <div className="flex flex-wrap items-center justify-between gap-1.5">
              <span className="text-[11px] font-medium text-primary">
                {item.spanEdits.length > 0 && !item.expandedToWholeBlock
                  ? ta("spanEditsTitle", { count: item.spanEdits.length })
                  : t("candidate.candidateCol")}
              </span>
              <div className="flex items-center gap-1.5">
                {item.spanEdits.length > 0 && !item.expandedToWholeBlock && !item.adopted && (
                  <Button
                    type="button"
                    variant="ghost"
                    size="xs"
                    className="h-6 px-1.5 text-[11px]"
                    disabled={busy}
                    onClick={() => {
                      updateItem(item.id, (prev) => ({
                        ...prev,
                        expandedToWholeBlock: true,
                        dirtyEdit: true,
                      }));
                      if (item.serverItemId && !isSyntheticPartial) {
                        void handleSaveCandidateItemEdit(item, true);
                      }
                    }}
                  >
                    {ta("expandBlock")}
                  </Button>
                )}
                {item.serverItemId && !isSyntheticPartial && !item.adopted && item.dirtyEdit && (
                  <Button
                    type="button"
                    variant="outline"
                    size="xs"
                    className="h-6 px-2 text-[11px]"
                    disabled={busy}
                    onClick={() => void handleSaveCandidateItemEdit(item, false)}
                  >
                    {ta("saveEdit")}
                  </Button>
                )}
              </div>
            </div>

            {item.remoteConflictContent && (
              <div
                role="alert"
                className="space-y-1.5 rounded-md border border-amber-500/45 bg-amber-500/10 p-2 text-xs"
              >
                <div className="flex flex-wrap items-center justify-between gap-1.5">
                  <span className="font-medium text-amber-800 dark:text-amber-200">
                    {isZh
                      ? "该块在手机端已有更新，已为你保留当前编辑"
                      : "This block updated remotely; your local edits were preserved"}
                  </span>
                  <div className="flex items-center gap-1">
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      onClick={() =>
                        updateItem(item.id, (prev) => ({ ...prev, remoteConflictContent: null }))
                      }
                    >
                      {t("editor.conflictKeepMine")}
                    </Button>
                    <Button
                      type="button"
                      variant="secondary"
                      size="xs"
                      onClick={() =>
                        updateItem(item.id, (prev) => ({
                          ...prev,
                          content: prev.remoteConflictContent ?? prev.content,
                          remoteConflictContent: null,
                          dirtyEdit: false,
                        }))
                      }
                    >
                      {t("editor.conflictKeepLatest")}
                    </Button>
                  </div>
                </div>
                <pre className="max-h-28 overflow-auto whitespace-pre-wrap break-words rounded border bg-background/80 p-1.5 font-sans text-[11px]">
                  {item.remoteConflictContent}
                </pre>
              </div>
            )}

            {item.spanEdits.length > 0 && !item.expandedToWholeBlock ? (
              <div className="space-y-2">
                {item.spanEdits.map((span, spanIdx) => (
                  <div
                    key={span.editId}
                    className="space-y-1.5 rounded-md border bg-background/80 p-2 text-xs"
                  >
                    <div className="flex items-center gap-1.5">
                      <span className="font-semibold text-primary">
                        #{span.partIndex > 0 ? span.partIndex : spanIdx + 1}
                      </span>
                      {(span.replacementText === "" || span.deleteExplicit) && (
                        <Badge variant="destructive" className="text-[10px]">
                          {ta("spanDeleteBadge")}
                        </Badge>
                      )}
                    </div>
                    <div className="whitespace-pre-wrap text-muted-foreground">{span.quote}</div>
                    <Textarea
                      rows={Math.min(6, Math.max(2, span.replacementText.split("\n").length + 1))}
                      value={span.replacementText}
                      disabled={busy || item.adopted}
                      onChange={(event) => {
                        const nextReplacement = event.target.value;
                        updateItem(item.id, (prev) => {
                          const nextSpans = prev.spanEdits.map((s, i) =>
                            i === spanIdx
                              ? {
                                  ...s,
                                  replacementText: nextReplacement,
                                  deleteExplicit: nextReplacement === "",
                                }
                              : s,
                          );
                          const recomputed =
                            prev.baseContent !== null
                              ? (applySpanEditsDescending(
                                  prev.baseContent,
                                  nextSpans.filter((s) => !s.discarded),
                                ) ?? prev.content)
                              : prev.content;
                          return {
                            ...prev,
                            spanEdits: nextSpans,
                            content: recomputed,
                            dirtyEdit: true,
                            editSeq: prev.editSeq + 1,
                            userTouched: true,
                          };
                        });
                      }}
                      className="text-xs leading-relaxed"
                    />
                    {span.reason && (
                      <div className="text-[11px] text-muted-foreground">
                        {ta("spanReason", { reason: span.reason })}
                      </div>
                    )}
                  </div>
                ))}
              </div>
            ) : (
              <Textarea
                rows={Math.min(10, Math.max(4, item.content.split("\n").length + 1))}
                value={item.content}
                disabled={busy || item.adopted}
                onSelect={(event) => {
                  cursorByItemRef.current.set(item.id, event.currentTarget.selectionStart ?? 0);
                }}
                onClick={(event) => {
                  cursorByItemRef.current.set(item.id, event.currentTarget.selectionStart ?? 0);
                }}
                onKeyUp={(event) => {
                  cursorByItemRef.current.set(item.id, event.currentTarget.selectionStart ?? 0);
                }}
                onChange={(event) => {
                  cursorByItemRef.current.set(item.id, event.currentTarget.selectionStart ?? 0);
                  updateItem(item.id, (prev) => ({
                    ...prev,
                    content: event.target.value,
                    dirtyEdit: true,
                    editSeq: prev.editSeq + 1,
                    userTouched: true,
                  }));
                }}
                className="text-xs leading-relaxed"
              />
            )}
          </div>
        </div>
      </article>
    );
  };

  const rawText = candidate?.rawText ?? "";
  const isIncomplete = candidate
    ? !candidate.isCompleteOutput || candidate.status === "incomplete"
    : false;
  const rawSelectionCount = Math.max(0, Math.abs(rawSlice.end - rawSlice.start));

  return (
    <DistillSideSheet
      open={open && candidate !== null}
      onOpenChange={onOpenChange}
      size="xl"
      dismissDisabled={busy}
      title={
        <>
          <span>{t("candidate.title")}</span>
          {isIncomplete ? (
            <Badge
              variant="outline"
              className="border-amber-500/50 text-amber-600 dark:text-amber-400"
            >
              <AlertTriangle className="mr-1 size-3" />
              {t("candidate.incompleteBadge")}
            </Badge>
          ) : (
            <Badge variant="secondary">{t("candidate.badge")}</Badge>
          )}
          {candidates.length > 1 && candidate && (
            <select
              value={candidate.id}
              disabled={busy}
              onChange={(event) => setSelectedCandidateId(event.target.value)}
              className="ml-auto h-8 rounded-md border bg-background px-2 text-xs font-normal"
              aria-label={t("candidate.title")}
            >
              {candidates.map((cand, idx) => (
                <option key={cand.id} value={cand.id}>
                  {isZh
                    ? `候选 #${idx + 1}（${cand.items.length} 块）`
                    : `Candidate #${idx + 1} (${cand.items.length} blocks)`}
                </option>
              ))}
            </select>
          )}
        </>
      }
      description={t("candidate.versionSavedNote")}
      footer={
        <>
          <Button
            type="button"
            variant="ghost"
            disabled={busy}
            className={cn("text-destructive hover:text-destructive", TOUCH_BTN_CLASS)}
            onClick={() => void handleDiscard()}
          >
            <Trash2 className="size-4" />
            <span>{t("candidate.discard")}</span>
          </Button>

          <BlockedActionButton
            type="button"
            variant="outline"
            busy={busy}
            blockedReason={
              allUnadoptedAdoptableItems.length === 0
                ? isZh
                  ? "没有可另存的候选内容"
                  : "No candidate blocks available to save"
                : null
            }
            className="mr-auto"
            onClick={() => {
              if (!saveAsNewName) setSaveAsNewName(
                `${style.name || t("library.untitled")} (${t("candidate.badge")})`,
              );
              setSaveAsNewOpen(true);
            }}
          >
            <CopyPlus className="size-4" />
            <span>{t("candidate.saveAsNew")}</span>
          </BlockedActionButton>

          {onContinueAdjustCandidate && candidate && !isSyntheticPartial && (
            <Button
              type="button"
              variant="outline"
              disabled={busy}
              className={TOUCH_BTN_CLASS}
              onClick={() => onContinueAdjustCandidate(candidate)}
            >
              <Sparkles className="size-4 text-primary" />
              <span>{ta("continueCandidate")}</span>
            </Button>
          )}

          {onTrialCandidate && candidate && !isSyntheticPartial && (
            <Button
              type="button"
              variant="outline"
              disabled={busy}
              className={TOUCH_BTN_CLASS}
              onClick={() => {
                const id = candidate.id;
                onOpenChange(false);
                onTrialCandidate(id);
              }}
            >
              <FlaskConical className="size-4" />
              <span>{t("candidate.trialCandidate")}</span>
            </Button>
          )}

          {allUnadoptedAdoptableItems.length > checkedAdoptableItems.length &&
            allUnadoptedAdoptableItems.length > 0 && (
              <Button
                type="button"
                variant="outline"
                disabled={busy}
                className={TOUCH_BTN_CLASS}
                onClick={() => void applyItemsToCurrentStyle(allUnadoptedAdoptableItems, true)}
              >
                <CheckCheck className="size-4" />
                <span>{t("candidate.applyAll")}</span>
              </Button>
            )}

          <BlockedActionButton
            type="button"
            busy={busy}
            blockedReason={
              checkedAdoptableItems.length === 0
                ? isZh
                  ? "请先勾选至少一条候选内容再采用"
                  : "Select at least one candidate block to apply"
                : null
            }
            onClick={() => void applyItemsToCurrentStyle(checkedAdoptableItems, true)}
          >
            {busy ? (
              <Loader2 className="size-4 motion-safe:animate-spin" />
            ) : (
              <Check className="size-4" />
            )}
            <span>
              {checkedAdoptableItems.length === allUnadoptedAdoptableItems.length &&
              checkedAdoptableItems.length > 0
                ? t("candidate.applyAll")
                : t("candidate.applySelected")}
            </span>
          </BlockedActionButton>
        </>
      }
    >
      {candidate && (
        <div className="space-y-4">
          {saveAsNewOpen && (
            <form
              onSubmit={(event) => {
                event.preventDefault();
                void handleSaveAsNewStyle(saveAsNewName);
              }}
              className="flex flex-wrap items-center gap-2 rounded-lg border border-primary/35 bg-primary/5 p-3"
            >
              <span className="text-xs font-medium text-foreground">
                {t("candidate.saveAsNew")}
              </span>
              <Input
                value={saveAsNewName}
                disabled={busy}
                onChange={(event) => setSaveAsNewName(event.target.value)}
                placeholder={t("meta.namePlaceholder")}
                className="h-9 min-w-[180px] flex-1 bg-background text-sm"
                autoFocus
              />
              <Button
                type="button"
                variant="outline"
                size="sm"
                disabled={busy}
                className={TOUCH_BTN_CLASS}
                onClick={() => setSaveAsNewOpen(false)}
              >
                {t("common.cancel")}
              </Button>
              <Button
                type="submit"
                variant="secondary"
                size="sm"
                disabled={busy}
                className={TOUCH_BTN_CLASS}
              >
                {busy && <Loader2 className="size-4 motion-safe:animate-spin" />}
                <span>{busy ? t("common.saving") : t("common.save")}</span>
              </Button>
            </form>
          )}

          {candidate.adjustmentMeta?.parsePartial && (
                <div className="flex items-center gap-2 rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200">
                  <AlertTriangle className="size-4 shrink-0" />
                  <span>{ta("parsePartial")}</span>
                </div>
              )}

              {/* Inline adoption conflict resolver (preserves hand-edited blocks & candidate text) */}
              {adoptConflicts.length > 0 && (
                <section
                  role="alert"
                  className="space-y-2.5 rounded-lg border border-amber-500/50 bg-amber-500/10 p-3"
                >
                  <div className="flex items-center gap-2 text-xs font-semibold text-amber-800 dark:text-amber-200">
                    <AlertTriangle className="size-4 shrink-0" />
                    <span>{t("editor.conflictTitle")}</span>
                  </div>
                  {adoptConflicts.map((c) => {
                    const block = currentBlockById.get(c.targetBlockId);
                    const blockTitle = block
                      ? resolveBlockDisplayTitle(block, t)
                      : c.targetBlockId;
                    const resolveKindLabel = (kind?: DistillAdoptConflictKind) => {
                      switch (kind) {
                        case "span_modified":
                          return ta("conflictSpanModified");
                        case "ambiguous_relocation":
                          return ta("conflictAmbiguous");
                        case "block_deleted":
                          return ta("conflictDeleted");
                        case "block_cleared":
                          return ta("conflictCleared");
                        case "stale_force_target":
                          return ta("conflictStaleForce");
                        default:
                          return null;
                      }
                    };
                    const kindLabel = resolveKindLabel(c.kind);
                    return (
                      <div
                        key={c.itemId}
                        className="space-y-2 rounded-md border bg-background/90 p-2.5 text-xs"
                      >
                        <div className="flex flex-wrap items-center justify-between gap-2">
                          <div className="flex flex-wrap items-center gap-2">
                            <span className="font-semibold">{blockTitle}</span>
                            {kindLabel && (
                              <Badge variant="destructive" className="text-[10px]">
                                {kindLabel}
                              </Badge>
                            )}
                          </div>
                          <div className="flex items-center gap-1.5">
                            <Button
                              type="button"
                              variant="outline"
                              size="xs"
                              disabled={busy}
                              onClick={() => handleKeepCurrentForConflict(c)}
                            >
                              {t("editor.conflictKeepLatest")}
                            </Button>
                            <Button
                              type="button"
                              size="xs"
                              disabled={busy}
                              onClick={() => void handleForceAdoptConflict(c)}
                            >
                              {ta("conflictApplyMerged")}
                            </Button>
                          </div>
                        </div>
                        {c.spanConflicts && c.spanConflicts.length > 0 && (
                          <div className="space-y-1.5">
                            {c.spanConflicts.map((sc) => (
                              <div
                                key={sc.editId}
                                className="space-y-1 rounded border bg-muted/30 p-2 text-[11px]"
                              >
                                <div className="text-muted-foreground">
                                  {t("candidate.originalCol")}: {sc.baseQuote}
                                </div>
                                <div className="text-amber-700 dark:text-amber-300">
                                  {t("candidate.currentCol")}: {sc.currentSnippet || "—"}
                                </div>
                                <div className="text-primary">
                                  {t("candidate.candidateCol")}: {sc.candidateReplacement || "—"}
                                </div>
                              </div>
                            ))}
                          </div>
                        )}
                        <div className="grid gap-2 md:grid-cols-3">
                          <div className="rounded border bg-muted/35 p-2">
                            <div className="mb-1 text-[11px] text-muted-foreground">
                              {t("candidate.originalCol")}
                            </div>
                            <pre className="max-h-32 overflow-auto whitespace-pre-wrap break-words font-sans">
                              {c.baseContent || "—"}
                            </pre>
                          </div>
                          <div className="rounded border border-amber-500/40 bg-amber-500/5 p-2">
                            <div className="mb-1 text-[11px] text-muted-foreground">
                              {t("candidate.currentCol")}
                            </div>
                            <pre className="max-h-32 overflow-auto whitespace-pre-wrap break-words font-sans">
                              {c.currentContent || "—"}
                            </pre>
                          </div>
                          <div className="rounded border border-primary/40 bg-primary/5 p-2">
                            <div className="mb-1 text-[11px] text-primary">
                              {t("candidate.candidateCol")}
                            </div>
                            <pre className="max-h-32 overflow-auto whitespace-pre-wrap break-words font-sans">
                              {c.candidateContent || "—"}
                            </pre>
                          </div>
                        </div>
                        <div className="space-y-1">
                          <label className="text-[11px] text-muted-foreground">
                            {ta("conflictMergeLabel")}
                          </label>
                          <Textarea
                            rows={3}
                            value={conflictMergeDrafts[c.itemId] ?? c.candidateContent}
                            disabled={busy}
                            onChange={(event) =>
                              setConflictMergeDrafts((prev) => ({
                                ...prev,
                                [c.itemId]: event.target.value,
                              }))
                            }
                            className="text-xs leading-relaxed"
                          />
                        </div>
                      </div>
                    );
                  })}
                </section>
              )}

              {/* Matched items */}
              {matchedItems.length > 0 && (
                <section className="space-y-2">{matchedItems.map(renderEditableCard)}</section>
              )}

              {/* Duplicate block candidates */}
              {duplicateItems.length > 0 && (
                <section className="space-y-2">
                  <h3 className="text-xs font-semibold tracking-wide text-amber-600 dark:text-amber-400">
                    {t("candidate.duplicateTitle")} ({duplicateItems.length})
                  </h3>
                  {duplicateItems.map(renderEditableCard)}
                </section>
              )}

              {/* Unclassified / unknown headings / unrecognized extension segments */}
              {unclassifiedItems.length > 0 && (
                <section className="space-y-2">
                  <h3 className="text-xs font-semibold tracking-wide text-muted-foreground">
                    {t("candidate.unclassifiedTitle")} ({unclassifiedItems.length})
                  </h3>
                  {unclassifiedItems.map(renderEditableCard)}
                </section>
              )}

              {/* Missing blocks (no auto-retry; manual jump to re-extract) */}
              {candidate.missingBlockIds.length > 0 && (
                <section className="space-y-2 rounded-lg border border-dashed p-3">
                  <h3 className="text-xs font-semibold text-muted-foreground">
                    {t("candidate.missingTitle")} ({candidate.missingBlockIds.length})
                  </h3>
                  <div className="flex flex-wrap gap-2">
                    {candidate.missingBlockIds.map((missingBlockId) => {
                      const targetBlock = currentBlockById.get(missingBlockId);
                      const label = targetBlock
                        ? resolveBlockDisplayTitle(targetBlock, t)
                        : missingBlockId;
                      return (
                        <div
                          key={missingBlockId}
                          className="flex items-center gap-1.5 rounded-md border bg-muted/40 px-2 py-1 text-xs"
                        >
                          <span>{label}</span>
                          {targetBlock && (
                            <Button
                              type="button"
                              variant="ghost"
                              size="xs"
                              className="h-6 px-1.5"
                              onClick={() => {
                                onOpenChange(false);
                                onReExtractBlock(targetBlock.id);
                              }}
                            >
                              <Sparkles className="size-3" />
                              <span>{t("editor.reExtractBlock")}</span>
                            </Button>
                          )}
                        </div>
                      );
                    })}
                  </div>
                </section>
              )}

              {/* Extra notes (verbatim, never auto-merged, copyable & manually sliceable) */}
              {extraNoteItems.length > 0 && (
                <section className="space-y-2.5 rounded-lg border bg-muted/25 p-3">
                  <div>
                    <h3 className="text-xs font-semibold">{t("candidate.extraNotesTitle")}</h3>
                    <p className="text-[11px] text-muted-foreground">
                      {t("candidate.extraNotesHint")}
                    </p>
                  </div>

                  {extraNoteItems.map((note) => {
                    const slice = extraSliceById[note.id];
                    const selCount = slice ? Math.max(0, Math.abs(slice.end - slice.start)) : 0;
                    const chosenTarget =
                      extraTargetById[note.id] ?? currentBlocks[0]?.id ?? NEW_BLOCK_TARGET;

                    return (
                      <div key={note.id} className="space-y-1.5 rounded-md border bg-background/80 p-2">
                        <div className="flex items-center justify-between gap-2">
                          <span className="truncate text-xs font-medium text-muted-foreground">
                            {note.title || t("candidate.extraNotesTitle")}
                          </span>
                          <Button
                            type="button"
                            variant="ghost"
                            size="xs"
                            onClick={() => void handleCopyText(note.content)}
                          >
                            <Copy className="size-3" />
                            <span>{t("common.copy")}</span>
                          </Button>
                        </div>

                        <Textarea
                          readOnly
                          rows={Math.min(7, Math.max(3, note.content.split("\n").length + 1))}
                          value={note.content}
                          onSelect={(event) => {
                            const start = event.currentTarget.selectionStart ?? 0;
                            const end = event.currentTarget.selectionEnd ?? 0;
                            setExtraSliceById((prev) => ({ ...prev, [note.id]: { start, end } }));
                          }}
                          className="text-xs leading-relaxed"
                        />

                        <div className="flex flex-wrap items-center gap-2">
                          <select
                            value={chosenTarget}
                            aria-label={t("candidate.assignBlock")}
                            onChange={(event) => {
                              const val = event.target.value;
                              setExtraTargetById((prev) => ({ ...prev, [note.id]: val }));
                            }}
                            className="h-8 max-w-[200px] rounded-md border bg-background px-2 text-xs"
                          >
                            <option value={NEW_BLOCK_TARGET}>+ {t("editor.addBlock")}</option>
                            {currentBlocks.map((block) => (
                              <option key={block.id} value={block.id}>
                                {resolveBlockDisplayTitle(block, t)}
                              </option>
                            ))}
                          </select>
                          <Button
                            type="button"
                            variant="outline"
                            size="xs"
                            onClick={() =>
                              addManualSegment(note.content, slice, chosenTarget, note.title)
                            }
                          >
                            <Plus className="size-3.5" />
                            <span>
                              {t("candidate.assignBlock")}
                              {selCount > 0 ? ` (${t("common.chars", { count: selCount })})` : ""}
                            </span>
                          </Button>
                        </div>
                      </div>
                    );
                  })}
                </section>
              )}

              {/* Raw output viewer & manual slicer */}
              {rawText.length > 0 && (
                <section className="space-y-2 rounded-lg border p-3">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <button
                      type="button"
                      onClick={() => setRawOpen((prev) => !prev)}
                      className="flex items-center gap-1.5 text-xs font-semibold text-foreground hover:text-primary"
                    >
                      <FileText className="size-3.5" />
                      <span>
                        {t("candidate.rawManualSplit", {
                          defaultValue: isZh
                            ? "原始返回与手动划分"
                            : "Raw output & manual split",
                        })}
                      </span>
                      <span className="font-normal text-muted-foreground">
                        ({t("common.chars", { count: rawText.length })})
                      </span>
                    </button>

                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      onClick={() => void handleCopyText(rawText)}
                    >
                      <Copy className="size-3" />
                      <span>{t("candidate.copyRaw")}</span>
                    </Button>
                  </div>

                  {rawOpen && (
                    <div className="space-y-2 pt-1">
                      <Textarea
                        readOnly
                        rows={8}
                        value={rawText}
                        onSelect={(event) => {
                          setRawSlice({
                            start: event.currentTarget.selectionStart ?? 0,
                            end: event.currentTarget.selectionEnd ?? 0,
                          });
                        }}
                        className="bg-muted/20 font-mono text-xs leading-relaxed"
                      />

                      <div className="flex flex-wrap items-center gap-2">
                        <select
                          value={rawTargetBlockId}
                          aria-label={t("candidate.assignBlock")}
                          onChange={(event) => setRawTargetBlockId(event.target.value)}
                          className="h-8 max-w-[200px] rounded-md border bg-background px-2 text-xs"
                        >
                          <option value={NEW_BLOCK_TARGET}>+ {t("editor.addBlock")}</option>
                          {currentBlocks.map((block) => (
                            <option key={block.id} value={block.id}>
                              {resolveBlockDisplayTitle(block, t)}
                            </option>
                          ))}
                        </select>

                        {rawTargetBlockId === NEW_BLOCK_TARGET && (
                          <Input
                            value={rawNewTitle}
                            onChange={(event) => setRawNewTitle(event.target.value)}
                            placeholder={t("editor.renameBlock")}
                            className="h-8 w-36 text-xs"
                          />
                        )}

                        <Button
                          type="button"
                          variant="outline"
                          size="xs"
                          onClick={() =>
                            addManualSegment(rawText, rawSlice, rawTargetBlockId, rawNewTitle)
                          }
                        >
                          <Scissors className="size-3.5" />
                          <span>
                            {t("candidate.assignBlock")}
                            {rawSelectionCount > 0
                              ? ` (${t("common.chars", { count: rawSelectionCount })})`
                              : ""}
                          </span>
                        </Button>
                      </div>
                    </div>
                  )}
                </section>
              )}
            </div>
          )}
    </DistillSideSheet>
  );
}
