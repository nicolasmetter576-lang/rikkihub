import * as React from "react";
import { useNavigate } from "react-router";
import { useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  ArrowDown,
  ArrowUp,
  Check,
  ChevronDown,
  ChevronUp,
  ExternalLink,
  Loader2,
  RefreshCw,
  Undo2,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Input } from "~/components/ui/input";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
import { ApiError } from "~/services/api";
import { useSettingsStore } from "~/stores";
import { SettingsField } from "@overlay/components/settings/settings-ui";
import { createDistillOperationId, distillApi } from "@overlay/lib/distill";
import { DISTILL_QUERY_KEYS } from "@overlay/lib/distill-state";
import {
  BlockedActionButton,
  DistillSegmented,
  DistillSideSheet,
  PRIMARY_BTN_CLASS,
  TOUCH_BTN_CLASS,
} from "./library-surface";
import { useDistillPublication } from "./publication";
import type {
  DistillActiveMergeRequest,
  DistillConfig,
  DistillMergeAdjacentContext,
  DistillMergeAppliedItemOutcome,
  DistillMergeApplyConflictItem,
  DistillMergeApplyResult,
  DistillMergeConflictResolution,
  DistillMergeDialogProps,
  DistillMergeEntryDiff,
  DistillMergeItemAction,
  DistillMergeLayoutSlot,
  DistillMergePreview,
  DistillMergePreviewItem,
  DistillMergeSourceSpec,
  DistillMergeTargetMode,
  DistillMergeUndoResult,
  DistillMergeVersionMode,
  DistillStyleDetail,
  DistillStylesResponse,
} from "@overlay/lib/distill-types";
import type { AssistantProfile } from "@overlay/types/settings";

const NO_ASSISTANTS: readonly AssistantProfile[] = [];
const LAST_MERGE_ASSISTANT_KEY = "rikkihub:distill:last-merge-assistant";
const DEFAULT_INSERT_SENTINEL = "__default__";

const MUTATING_OUTCOMES: ReadonlySet<DistillMergeAppliedItemOutcome> = new Set([
  "added",
  "updated",
  "kept_both",
  "re_added",
]);

interface LocalItemChoice {
  followFinalized?: boolean;
  replaceEntryId?: string;
  selected: boolean;
  resolution: DistillMergeConflictResolution | null;
  literalText: boolean;
}

interface MergeSourceSnapshot {
  styleId: string;
  revision: number | null;
  finalizedVersionId: string | null;
  finalizedBlockVersionsKey: string;
}

interface MergePreviewIdentity {
  sources: DistillMergeSourceSpec[];
  sourceSnapshots: MergeSourceSnapshot[];
  targetMode: DistillMergeTargetMode;
  targetAssistantId: string | null;
  insertBeforeIdentifier: string | null;
}

interface BoundMergePreview {
  requestSeq: number;
  identityKey: string;
  preview: DistillMergePreview;
}

interface MergeItemBaseline {
  action: DistillMergeItemAction;
  currentAssistantContent: string | null;
}

interface RetainedMergeDraftItem {
  itemKey: string;
  label: string;
  renderedContent: string;
  selected: boolean;
}

function canonicalAssistantId(id: string | null | undefined): string | null {
  const normalized = id?.trim().toLowerCase();
  return normalized ? normalized : null;
}

function isMachineErrorCode(raw: string): boolean {
  return raw.length > 0 && /^[A-Z0-9_]+$/.test(raw);
}

function readSourceSnapshots(
  queryClient: ReturnType<typeof useQueryClient>,
  sources: readonly DistillMergeSourceSpec[],
): MergeSourceSnapshot[] {
  if (sources.length === 0) return [];
  const listData = queryClient.getQueryData<DistillStylesResponse>(DISTILL_QUERY_KEYS.styles());
  const byId = new Map((listData?.styles ?? []).map((item) => [item.id, item]));
  const seen = new Set<string>();
  const snapshots: MergeSourceSnapshot[] = [];
  for (const src of sources) {
    if (seen.has(src.styleId)) continue;
    seen.add(src.styleId);
    const summary = byId.get(src.styleId);
    const detail = queryClient.getQueryData<DistillStyleDetail>(DISTILL_QUERY_KEYS.style(src.styleId));
    const useDetail = Boolean(detail && (!summary || detail.revision >= summary.revision));
    const finalizedBlocks = useDetail
      ? detail?.finalizedBlockVersions
      : summary?.finalizedBlockVersions;
    const finalizedBlockVersionsKey = finalizedBlocks
      ? Object.keys(finalizedBlocks)
          .sort()
          .map((key) => `${key}=${finalizedBlocks[key]}`)
          .join(",")
      : "";
    snapshots.push({
      styleId: src.styleId,
      revision: useDetail ? (detail?.revision ?? null) : (summary?.revision ?? null),
      finalizedVersionId: useDetail
        ? (detail?.finalizedVersionId ?? null)
        : (summary?.finalizedVersionId ?? null),
      finalizedBlockVersionsKey,
    });
  }
  return snapshots;
}

function buildPreviewIdentityKey(identity: MergePreviewIdentity): string {
  return JSON.stringify({
    sources: identity.sources.map((src) => ({
      styleId: src.styleId,
      versionMode: src.versionMode,
      versionId: src.versionId ?? null,
      blockIds: src.blockIds ?? null,
    })),
    sourceSnapshots: identity.sourceSnapshots,
    targetMode: identity.targetMode,
    targetAssistantId: identity.targetAssistantId,
    insertBeforeIdentifier: identity.insertBeforeIdentifier,
  });
}

function matchesMergePreview(
  identity: MergePreviewIdentity,
  preview: DistillMergePreview,
): boolean {
  if (!preview.operationId || !preview.operationId.trim()) return false;
  if (preview.targetMode !== identity.targetMode) return false;
  if (identity.targetMode === "existing") {
    if (!identity.targetAssistantId) return false;
    if (canonicalAssistantId(preview.targetAssistantId) !== identity.targetAssistantId) {
      return false;
    }
    if (identity.insertBeforeIdentifier !== null) {
      const slotExists = preview.adjacent.layoutSlots.some(
        (slot) => slot.identifier === identity.insertBeforeIdentifier,
      );
      if (
        slotExists &&
        (preview.adjacent.insertBeforeIdentifier ?? null) !== identity.insertBeforeIdentifier
      ) {
        return false;
      }
    }
  } else if (!preview.targetAssistantId || !preview.targetAssistantId.trim()) {
    return false;
  }
  if (identity.sources.length === 0 || preview.items.length === 0) return false;
  const specsByStyle = new Map<string, DistillMergeSourceSpec[]>();
  for (const spec of identity.sources) {
    const existing = specsByStyle.get(spec.styleId);
    if (existing) existing.push(spec);
    else specsByStyle.set(spec.styleId, [spec]);
  }
  return preview.items.every((item) => {
    const specs = specsByStyle.get(item.styleId);
    if (!specs) return false;
    return specs.some(
      (spec) =>
        spec.versionMode === item.sourceVersionMode &&
        (spec.versionMode !== "version" ||
          !spec.versionId ||
          spec.versionId === item.sourceVersionId) &&
        (spec.blockIds == null || spec.blockIds.includes(item.blockId)),
    );
  });
}

function toRetainedDraftItems(
  items: readonly DistillMergePreviewItem[],
  choicesByKey?: Readonly<Record<string, LocalItemChoice>>,
): RetainedMergeDraftItem[] {
  return items.map((item) => ({
    itemKey: item.itemKey,
    label: item.entryName || item.blockTitle,
    renderedContent: item.renderedContent,
    selected: choicesByKey?.[item.itemKey]?.selected ?? item.selected,
  }));
}

function mergeOrderedItemKeys(
  nextItems: readonly DistillMergePreviewItem[],
  prevOrder: readonly string[],
): string[] {
  const nextKeys = nextItems.map((item) => item.itemKey);
  const validSet = new Set(nextKeys);
  const seen = new Set<string>();
  const merged: string[] = [];
  for (const key of prevOrder) {
    if (validSet.has(key) && !seen.has(key)) {
      seen.add(key);
      merged.push(key);
    }
  }
  for (const key of nextKeys) {
    if (!seen.has(key)) {
      seen.add(key);
      merged.push(key);
    }
  }
  return merged;
}

function mergeLocalItemChoices(
  nextItems: readonly DistillMergePreviewItem[],
  prevChoices: Readonly<Record<string, LocalItemChoice>>,
  prevBaselines: Readonly<Record<string, MergeItemBaseline>>,
  replaceableSlotIds: ReadonlySet<string>,
): Record<string, LocalItemChoice> {
  const merged: Record<string, LocalItemChoice> = {};
  for (const item of nextItems) {
    const prev = prevChoices[item.itemKey];
    const prevBaseline = prevBaselines[item.itemKey];
    if (!prev) {
      merged[item.itemKey] = {
        selected: item.selected,
        resolution: item.resolution ?? null,
        literalText: item.literalText,
      };
      continue;
    }
    const preservedFollow =
      item.sourceVersionMode === "finalized" ? prev.followFinalized : undefined;
    const preservedReplace =
      item.action === "add_new" && prev.replaceEntryId && replaceableSlotIds.has(prev.replaceEntryId)
        ? prev.replaceEntryId
        : undefined;
    if (item.action === "conflict_manual_edit") {
      const sameConflictContent =
        prevBaseline?.action === "conflict_manual_edit" &&
        prevBaseline.currentAssistantContent === (item.currentAssistantContent ?? null);
      const resolution = sameConflictContent
        ? prev.resolution && prev.resolution !== "re_add"
          ? prev.resolution
          : (item.resolution ?? null)
        : (item.resolution ?? null);
      merged[item.itemKey] = {
        selected: prev.selected,
        resolution,
        literalText: prev.literalText,
        followFinalized: preservedFollow,
      };
    } else if (item.action === "previously_deleted") {
      const explicitlyReAdded =
        prevBaseline?.action === "previously_deleted" &&
        prev.resolution === "re_add" &&
        prev.selected;
      merged[item.itemKey] = {
        selected: explicitlyReAdded,
        resolution: explicitlyReAdded ? "re_add" : null,
        literalText: prev.literalText,
        followFinalized: preservedFollow,
      };
    } else {
      merged[item.itemKey] = {
        selected: prev.selected,
        resolution: null,
        literalText: prev.literalText,
        followFinalized: preservedFollow,
        replaceEntryId: preservedReplace,
      };
    }
  }
  return merged;
}

function buildItemBaselines(
  items: readonly DistillMergePreviewItem[],
): Record<string, MergeItemBaseline> {
  return Object.fromEntries(
    items.map((item) => [
      item.itemKey,
      {
        action: item.action,
        currentAssistantContent: item.currentAssistantContent ?? null,
      },
    ]),
  );
}

function readRememberedAssistantId(): string | null {
  if (typeof window === "undefined") return null;
  try {
    return window.localStorage.getItem(LAST_MERGE_ASSISTANT_KEY) || null;
  } catch {
    return null;
  }
}

function writeRememberedAssistantId(assistantId: string | null | undefined): void {
  if (!assistantId || typeof window === "undefined") return;
  try {
    window.localStorage.setItem(LAST_MERGE_ASSISTANT_KEY, assistantId);
  } catch {
    // Restricted browser storage still keeps the current session working.
  }
}

function countMutatingAppliedItems(result: DistillMergeApplyResult): number {
  return result.appliedItems.filter((item) => MUTATING_OUTCOMES.has(item.outcome)).length;
}

function resolveNeighbors(
  adjacent: DistillMergeAdjacentContext,
  selectedAnchor: string,
): { before: string; after: string } {
  const slots = adjacent.layoutSlots;
  const effectiveAnchor =
    selectedAnchor === DEFAULT_INSERT_SENTINEL
      ? adjacent.insertBeforeIdentifier ?? null
      : selectedAnchor;

  if (effectiveAnchor === (adjacent.insertBeforeIdentifier ?? null)) {
    if (adjacent.previousEntry || adjacent.nextEntry) {
      return {
        before: adjacent.previousEntry?.name || "—",
        after: adjacent.nextEntry?.name || "—",
      };
    }
  }

  if (!effectiveAnchor) {
    return {
      before: slots[slots.length - 1]?.name || "—",
      after: "—",
    };
  }
  const index = slots.findIndex((slot) => slot.identifier === effectiveAnchor);
  if (index < 0) {
    return {
      before: adjacent.previousEntry?.name || slots[slots.length - 1]?.name || "—",
      after: adjacent.nextEntry?.name || "—",
    };
  }
  return {
    before: slots[index - 1]?.name || "—",
    after: slots[index]?.name || "—",
  };
}

function isPreviewItemLong(text: string): boolean {
  return text.length > 220 || text.split("\n").length > 4;
}

export function DistillMergeDialog({
  open,
  request,
  onOpenChange,
  onMerged,
}: DistillMergeDialogProps) {
  const { t, i18n } = useTranslation("distill");
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const assistants = useSettingsStore((state) => state.settings?.assistants) ?? NO_ASSISTANTS;
  const isZh = i18n.language.startsWith("zh");

  const [targetMode, setTargetMode] = React.useState<DistillMergeTargetMode>("existing");
  const [assistantId, setAssistantId] = React.useState<string>("");
  const [newName, setNewName] = React.useState("");
  const [newIdentity, setNewIdentity] = React.useState("");
  const newNameTouchedRef = React.useRef(false);
  const newIdentityTouchedRef = React.useRef(false);

  const [versionMode, setVersionMode] = React.useState<DistillMergeVersionMode>("current");
  const [initializedRequest, setInitializedRequest] = React.useState<DistillActiveMergeRequest | null>(null);
  const [activePreviewSeq, setActivePreviewSeq] = React.useState(0);
  const [previewReloadNonce, setPreviewReloadNonce] = React.useState(0);
  const [boundPreview, setBoundPreview] = React.useState<BoundMergePreview | null>(null);
  const [retainedAdjacent, setRetainedAdjacent] = React.useState<DistillMergeAdjacentContext | null>(null);
  const [retainedDraftItems, setRetainedDraftItems] = React.useState<RetainedMergeDraftItem[]>([]);
  const [orderedItemKeys, setOrderedItemKeys] = React.useState<string[]>([]);
  const [choicesByKey, setChoicesByKey] = React.useState<Record<string, LocalItemChoice>>({});
  const [itemBaselines, setItemBaselines] = React.useState<Record<string, MergeItemBaseline>>({});
  const [insertAnchor, setInsertAnchor] = React.useState<string>(DEFAULT_INSERT_SENTINEL);
  const [expandedKeys, setExpandedKeys] = React.useState<Record<string, boolean>>({});
  const [sourceCacheTick, setSourceCacheTick] = React.useState(0);

  const [loading, setLoading] = React.useState(false);
  const [finalizingFirst, setFinalizingFirst] = React.useState(false);
  const [committing, setCommitting] = React.useState(false);
  const [undoing, setUndoing] = React.useState(false);
  const { publish, review, reviewActive } = useDistillPublication({ inline: true });
  const [errorText, setErrorText] = React.useState<string | null>(null);
  const [commitErrorText, setCommitErrorText] = React.useState<string | null>(null);
  const [lockConflicts, setLockConflicts] = React.useState<DistillMergeApplyConflictItem[]>([]);
  const [applyResult, setApplyResult] = React.useState<DistillMergeApplyResult | null>(null);
  const [undoOpId, setUndoOpId] = React.useState<string | null>(null);
  const [undoResult, setUndoResult] = React.useState<DistillMergeUndoResult | null>(null);

  const previewReqSeqRef = React.useRef(0);
  const initSessionRef = React.useRef<DistillActiveMergeRequest | null>(null);
  const orderedItemKeysRef = React.useRef(orderedItemKeys);
  orderedItemKeysRef.current = orderedItemKeys;
  const choicesByKeyRef = React.useRef(choicesByKey);
  choicesByKeyRef.current = choicesByKey;
  const itemBaselinesRef = React.useRef(itemBaselines);
  itemBaselinesRef.current = itemBaselines;
  const newNameRef = React.useRef(newName);
  newNameRef.current = newName;
  const newIdentityRef = React.useRef(newIdentity);
  newIdentityRef.current = newIdentity;
  const committingRef = React.useRef(committing);
  committingRef.current = committing;
  const applyResultRef = React.useRef(applyResult);
  applyResultRef.current = applyResult;

  // Passively observe TanStack Query cache updates for requested styles so source edits invalidate stale previews.
  React.useEffect(() => {
    if (!open || !request || request.sources.length === 0) return;
    let prevSig = JSON.stringify(readSourceSnapshots(queryClient, request.sources));
    const unsubscribe = queryClient.getQueryCache().subscribe(() => {
      const nextSig = JSON.stringify(readSourceSnapshots(queryClient, request.sources));
      if (nextSig !== prevSig) {
        prevSig = nextSig;
        setSourceCacheTick((tick) => tick + 1);
      }
    });
    return unsubscribe;
  }, [open, queryClient, request]);

  // Determine whether all requested sources have finalized versions (whole or per-block) available.
  const canSwitchFinalized = React.useMemo(() => {
    void sourceCacheTick;
    if (!request || request.sources.length === 0) return false;
    if (request.sources.some((src) => src.versionMode === "version" && src.versionId)) {
      return false;
    }
    const listData = queryClient.getQueryData<DistillStylesResponse>(DISTILL_QUERY_KEYS.styles());
    const byId = new Map((listData?.styles ?? []).map((item) => [item.id, item]));
    return request.sources.every((src) => {
      const summary = byId.get(src.styleId);
      const detail = queryClient.getQueryData<DistillStyleDetail>(DISTILL_QUERY_KEYS.style(src.styleId));
      const useDetail = Boolean(detail && (!summary || detail.revision >= summary.revision));
      const finalizedVersionId = useDetail ? detail?.finalizedVersionId : summary?.finalizedVersionId;
      if (finalizedVersionId) return true;
      const finalizedBlocks =
        (useDetail ? detail?.finalizedBlockVersions : summary?.finalizedBlockVersions) ?? {};
      if (src.blockIds && src.blockIds.length > 0) {
        return src.blockIds.some((blockId) => Boolean(finalizedBlocks[blockId]));
      }
      return Object.keys(finalizedBlocks).length > 0;
    });
  }, [queryClient, request, sourceCacheTick]);

  const canFinalizeFirst = React.useMemo(() => {
    if (!request || request.sources.length === 0) return false;
    return !request.sources.some((src) => src.versionMode === "version" && src.versionId);
  }, [request]);

  const handleFinalizeFirst = React.useCallback(async () => {
    if (!request || finalizingFirst || committing || undoing) return;
    setFinalizingFirst(true);
    setErrorText(null);
    try {
      for (const src of request.sources) {
        const detail = await distillApi.getStyle(src.styleId);
        const alreadyCovered = Boolean(
          detail.finalizedVersionId ||
            (src.blockIds && src.blockIds.length > 0
              ? src.blockIds.every((id) => Boolean(detail.finalizedBlockVersions?.[id]))
              : Object.keys(detail.finalizedBlockVersions ?? {}).length > 0),
        );
        if (alreadyCovered) {
          queryClient.setQueryData(DISTILL_QUERY_KEYS.style(src.styleId), detail);
          continue;
        }
        const operationId = createDistillOperationId();
        const res = await publish((impactFingerprint, resolutions) =>
          distillApi.finalizeStyle(src.styleId, {
            operationId,
            impactFingerprint,
            resolutions,
            baseRevision: detail.revision,
            blockIds: src.blockIds ?? undefined,
          }),
        );
        if (!res) return;
        if (res.type !== "finalized") {
          toast.error(t("editor.saveFailed"));
          return;
        }
        queryClient.setQueryData(DISTILL_QUERY_KEYS.style(src.styleId), res.style);
        void queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.versions(src.styleId) });
      }
      await queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.styles() });
      const nextSeq = ++previewReqSeqRef.current;
      setVersionMode("finalized");
      setActivePreviewSeq(nextSeq);
      setBoundPreview(null);
      setSourceCacheTick((tick) => tick + 1);
      setPreviewReloadNonce((n) => n + 1);
      toast.success(t("editor.finalizeSuccess"));
    } catch (err) {
      toast.error(extractErrorMessage(err, t("editor.saveFailed")));
    } finally {
      setFinalizingFirst(false);
    }
  }, [committing, finalizingFirst, publish, queryClient, request, t, undoing]);
  React.useEffect(() => {
    if (!open || !request) {
      initSessionRef.current = null;
      setInitializedRequest(null);
      return;
    }
    if (initSessionRef.current === request) return;
    initSessionRef.current = request;

    const cachedConfig = queryClient.getQueryData<DistillConfig>(DISTILL_QUERY_KEYS.config());
    const candidateIds = [
      request.target?.assistantId,
      cachedConfig?.lastMergeAssistantId,
      readRememberedAssistantId(),
      assistants[0]?.id,
    ];
    const resolvedExistingId =
      candidateIds.find((id) => Boolean(id && assistants.some((item) => item.id === id))) ?? "";
    const nextSeq = ++previewReqSeqRef.current;

    setTargetMode(resolvedExistingId ? "existing" : "create_new");
    setAssistantId(resolvedExistingId);
    setNewName("");
    setNewIdentity(t("merge.defaultIdentity"));
    newNameTouchedRef.current = false;
    newIdentityTouchedRef.current = false;
    setVersionMode(canSwitchFinalized ? "finalized" : request.sources[0]?.versionMode ?? "current");
    setActivePreviewSeq(nextSeq);
    setBoundPreview(null);
    setRetainedAdjacent(null);
    setRetainedDraftItems([]);
    setOrderedItemKeys([]);
    setChoicesByKey({});
    setItemBaselines({});
    setInsertAnchor(DEFAULT_INSERT_SENTINEL);
    setExpandedKeys({});
    setLoading(Boolean(resolvedExistingId) || assistants.length === 0);
    setErrorText(null);
    setCommitErrorText(null);
    setLockConflicts([]);
    setApplyResult(null);
    setUndoOpId(null);
    setUndoResult(null);
    setInitializedRequest(request);
  }, [assistants, canSwitchFinalized, open, queryClient, request, t]);

  // Keep selected existing assistant valid if the assistants list refreshes while open.
  React.useEffect(() => {
    if (!open || initializedRequest !== request || targetMode !== "existing") return;
    if (committing || applyResult !== null) return;
    if (assistantId && assistants.some((item) => item.id === assistantId)) return;
    const fallbackId = assistants[0]?.id ?? "";
    if (fallbackId !== assistantId) {
      const nextSeq = ++previewReqSeqRef.current;
      setAssistantId(fallbackId);
      setActivePreviewSeq(nextSeq);
      setBoundPreview(null);
      setRetainedAdjacent(null);
      setInsertAnchor(DEFAULT_INSERT_SENTINEL);
      setChoicesByKey({});
      setItemBaselines({});
      setErrorText(null);
      setCommitErrorText(null);
      setLockConflicts([]);
    }
  }, [applyResult, assistantId, assistants, committing, initializedRequest, open, request, targetMode]);

  const effectiveSources = React.useMemo<DistillMergeSourceSpec[]>(() => {
    if (!request) return [];
    if (!canSwitchFinalized) return request.sources;
    return request.sources.map((src) => ({
      ...src,
      versionMode,
      versionId: versionMode === "version" ? src.versionId ?? null : null,
    }));
  }, [canSwitchFinalized, request, versionMode]);

  const sourceSnapshots = React.useMemo(() => {
    void sourceCacheTick;
    return readSourceSnapshots(queryClient, effectiveSources);
  }, [effectiveSources, queryClient, sourceCacheTick]);

  const currentIdentity = React.useMemo<MergePreviewIdentity>(
    () => ({
      sources: effectiveSources,
      sourceSnapshots,
      targetMode,
      targetAssistantId: targetMode === "existing" ? canonicalAssistantId(assistantId) : null,
      insertBeforeIdentifier:
        targetMode === "existing" && insertAnchor !== DEFAULT_INSERT_SENTINEL
          ? insertAnchor
          : null,
    }),
    [assistantId, effectiveSources, insertAnchor, sourceSnapshots, targetMode],
  );
  const currentIdentityKey = React.useMemo(
    () => buildPreviewIdentityKey(currentIdentity),
    [currentIdentity],
  );
  const currentIdentityKeyRef = React.useRef(currentIdentityKey);
  currentIdentityKeyRef.current = currentIdentityKey;

  const activePreview = React.useMemo<DistillMergePreview | null>(() => {
    if (!boundPreview) return null;
    if (boundPreview.requestSeq !== activePreviewSeq) return null;
    if (boundPreview.identityKey !== currentIdentityKey) return null;
    if (!matchesMergePreview(currentIdentity, boundPreview.preview)) return null;
    return boundPreview.preview;
  }, [activePreviewSeq, boundPreview, currentIdentity, currentIdentityKey]);

  const triggerFreshPreview = React.useCallback(() => {
    if (committing || undoing) return;
    const nextSeq = ++previewReqSeqRef.current;
    setActivePreviewSeq(nextSeq);
    setBoundPreview(null);
    setErrorText(null);
    setCommitErrorText(null);
    setLockConflicts([]);
    setApplyResult(null);
    setUndoResult(null);
    setPreviewReloadNonce((n) => n + 1);
  }, [committing, undoing]);

  const handleTargetModeChange = React.useCallback(
    (nextMode: DistillMergeTargetMode) => {
      if (committing || undoing || nextMode === targetMode) return;
      const nextSeq = ++previewReqSeqRef.current;
      const fallbackId =
        nextMode === "existing"
          ? assistantId && assistants.some((item) => item.id === assistantId)
            ? assistantId
            : (assistants[0]?.id ?? "")
          : assistantId;
      setTargetMode(nextMode);
      setAssistantId(fallbackId);
      setInsertAnchor(DEFAULT_INSERT_SENTINEL);
      setChoicesByKey({});
      setItemBaselines({});
      setRetainedAdjacent(null);
      setActivePreviewSeq(nextSeq);
      setBoundPreview(null);
      setErrorText(null);
      setCommitErrorText(null);
      setLockConflicts([]);
      setApplyResult(null);
      setUndoResult(null);
    },
    [assistantId, assistants, committing, targetMode, undoing],
  );

  const handleAssistantChange = React.useCallback(
    (nextAssistantId: string) => {
      if (committing || undoing || nextAssistantId === assistantId) return;
      const nextSeq = ++previewReqSeqRef.current;
      setAssistantId(nextAssistantId);
      setInsertAnchor(DEFAULT_INSERT_SENTINEL);
      setChoicesByKey({});
      setItemBaselines({});
      setRetainedAdjacent(null);
      setActivePreviewSeq(nextSeq);
      setBoundPreview(null);
      setErrorText(null);
      setCommitErrorText(null);
      setLockConflicts([]);
      setApplyResult(null);
      setUndoResult(null);
    },
    [assistantId, committing, undoing],
  );

  const handleVersionModeChange = React.useCallback(
    (nextVersionMode: DistillMergeVersionMode) => {
      if (committing || undoing || nextVersionMode === versionMode) return;
      const nextSeq = ++previewReqSeqRef.current;
      setVersionMode(nextVersionMode);
      setActivePreviewSeq(nextSeq);
      setBoundPreview(null);
      setErrorText(null);
      setCommitErrorText(null);
      setLockConflicts([]);
      setApplyResult(null);
      setUndoResult(null);
    },
    [committing, undoing, versionMode],
  );

  const handleInsertAnchorChange = React.useCallback(
    (nextAnchor: string) => {
      if (committing || undoing || nextAnchor === insertAnchor) return;
      const nextSeq = ++previewReqSeqRef.current;
      setInsertAnchor(nextAnchor);
      setActivePreviewSeq(nextSeq);
      setBoundPreview(null);
      setErrorText(null);
      setCommitErrorText(null);
      setLockConflicts([]);
      setApplyResult(null);
      setUndoResult(null);
    },
    [committing, insertAnchor, undoing],
  );

  // Fetch a fresh server-fixed preview whenever the canonical target/source/position identity changes or user retries.
  React.useEffect(() => {
    if (!open || !request || initializedRequest !== request) return;
    if (committingRef.current || applyResultRef.current !== null) return;

    const reqSeq = ++previewReqSeqRef.current;
    const requestIdentity = currentIdentity;
    const requestIdentityKey = currentIdentityKey;
    setActivePreviewSeq(reqSeq);
    setBoundPreview(null);
    setErrorText(null);
    setCommitErrorText(null);
    setLockConflicts([]);

    if (requestIdentity.sources.length === 0) {
      setLoading(false);
      setErrorText(t("merge.previewError"));
      return;
    }
    if (requestIdentity.targetMode === "existing" && !requestIdentity.targetAssistantId) {
      setLoading(false);
      setRetainedAdjacent(null);
      return;
    }

    const controller = new AbortController();
    setLoading(true);

    void (async () => {
      try {
        const result = await distillApi.previewMerge(
          {
            sources: requestIdentity.sources,
            target: {
              mode: requestIdentity.targetMode,
              assistantId:
                requestIdentity.targetMode === "existing" ? assistantId : null,
              newAssistantName:
                requestIdentity.targetMode === "create_new" && newNameTouchedRef.current
                  ? newNameRef.current.trim() || null
                  : null,
              newAssistantIdentityPrompt:
                requestIdentity.targetMode === "create_new" && newIdentityTouchedRef.current
                  ? newIdentityRef.current
                  : null,
            },
            insertBeforeIdentifier:
              requestIdentity.targetMode === "existing"
                ? requestIdentity.insertBeforeIdentifier
                : null,
            orderedItemKeys:
              orderedItemKeysRef.current.length > 0 ? orderedItemKeysRef.current : null,
            itemChoices: [],
            baseOperationId: null,
          },
          { signal: controller.signal },
        );

        if (controller.signal.aborted || reqSeq !== previewReqSeqRef.current) return;
        if (committingRef.current || applyResultRef.current !== null) return;
        if (currentIdentityKeyRef.current !== requestIdentityKey) return;

        if (result.type === "ready" && matchesMergePreview(requestIdentity, result.preview)) {
          const next = result.preview;
          const nextOrder = mergeOrderedItemKeys(next.items, orderedItemKeysRef.current);
          const replaceableSlotIds = new Set(
            next.adjacent.layoutSlots
              .filter((slot) => slot.replaceableContent != null)
              .map((slot) => slot.identifier),
          );
          const nextChoices = mergeLocalItemChoices(
            next.items,
            choicesByKeyRef.current,
            itemBaselinesRef.current,
            replaceableSlotIds,
          );
          const nextBaselines = buildItemBaselines(next.items);

          setBoundPreview({
            requestSeq: reqSeq,
            identityKey: requestIdentityKey,
            preview: next,
          });
          setRetainedAdjacent(next.targetMode === "existing" ? next.adjacent : null);
          setRetainedDraftItems(toRetainedDraftItems(next.items, nextChoices));
          setOrderedItemKeys(nextOrder);
          setChoicesByKey(nextChoices);
          setItemBaselines(nextBaselines);
          setErrorText(null);
          if (next.targetMode === "create_new") {
            if (!newNameTouchedRef.current) {
              setNewName(next.targetAssistantName);
            }
            if (!newIdentityTouchedRef.current) {
              setNewIdentity(next.newAssistantIdentityPrompt || t("merge.defaultIdentity"));
            }
          }
        } else {
          setBoundPreview(null);
          setErrorText(
            result.type === "invalid_request" &&
              result.reason &&
              !isMachineErrorCode(result.reason)
              ? `${t("merge.previewError")} (${result.reason})`
              : t("merge.previewError"),
          );
        }
      } catch (err) {
        if (
          controller.signal.aborted ||
          reqSeq !== previewReqSeqRef.current ||
          (err instanceof Error && err.name === "AbortError")
        ) {
          return;
        }
        if (committingRef.current || applyResultRef.current !== null) return;
        setBoundPreview(null);
        setErrorText(extractErrorMessage(err, t("merge.previewError")));
      } finally {
        if (!controller.signal.aborted && reqSeq === previewReqSeqRef.current) {
          setLoading(false);
        }
      }
    })();

    return () => {
      controller.abort();
    };
  }, [
    assistantId,
    currentIdentity,
    currentIdentityKey,
    initializedRequest,
    open,
    previewReloadNonce,
    request,
    t,
  ]);

  const itemsByKey = React.useMemo(() => {
    const map = new Map<string, DistillMergePreviewItem>();
    for (const item of activePreview?.items ?? []) {
      map.set(item.itemKey, item);
    }
    return map;
  }, [activePreview?.items]);

  const orderedItems = React.useMemo(() => {
    const result: DistillMergePreviewItem[] = [];
    for (const key of orderedItemKeys) {
      const item = itemsByKey.get(key);
      if (item) result.push(item);
    }
    return result;
  }, [itemsByKey, orderedItemKeys]);

  const updateItemChoice = React.useCallback(
    (item: DistillMergePreviewItem, patch: Partial<LocalItemChoice>) => {
      if (committing || undoing) return;
      setChoicesByKey((prev) => {
        const current = prev[item.itemKey] ?? {
          selected: item.selected,
          resolution: item.resolution ?? null,
          literalText: item.literalText,
        };
        const next: LocalItemChoice = { ...current, ...patch };
        if (item.action === "previously_deleted") {
          next.resolution = next.selected ? "re_add" : null;
        }
        const nextMap = { ...prev, [item.itemKey]: next };
        if (activePreview) {
          setRetainedDraftItems(toRetainedDraftItems(activePreview.items, nextMap));
        }
        return nextMap;
      });
      if (commitErrorText) {
        triggerFreshPreview();
      }
    },
    [activePreview, commitErrorText, committing, triggerFreshPreview, undoing],
  );

  const handleMoveItem = React.useCallback(
    (index: number, delta: -1 | 1) => {
      if (committing || undoing) return;
      setOrderedItemKeys((prev) => {
        const target = index + delta;
        if (index < 0 || target < 0 || target >= prev.length) return prev;
        const next = [...prev];
        const [moved] = next.splice(index, 1);
        next.splice(target, 0, moved);
        return next;
      });
      if (commitErrorText) {
        triggerFreshPreview();
      }
    },
    [commitErrorText, committing, triggerFreshPreview, undoing],
  );

  const handleSelectAllDefaultEligible = React.useCallback(() => {
    if (!activePreview || committing || undoing) return;
    setChoicesByKey((prev) => {
      const next = { ...prev };
      for (const item of activePreview.items) {
        if (item.action === "previously_deleted") continue;
        if (!item.blockEnabled || !item.renderedContent.trim()) continue;
        const current = next[item.itemKey] ?? {
          selected: item.selected,
          resolution: item.resolution ?? null,
          literalText: item.literalText,
        };
        next[item.itemKey] = { ...current, selected: true };
      }
      setRetainedDraftItems(toRetainedDraftItems(activePreview.items, next));
      return next;
    });
    if (commitErrorText) {
      triggerFreshPreview();
    }
  }, [activePreview, commitErrorText, committing, triggerFreshPreview, undoing]);

  const selectedCount = React.useMemo(
    () =>
      orderedItems.filter((item) => {
        const choice = choicesByKey[item.itemKey];
        return choice ? choice.selected : item.selected;
      }).length,
    [choicesByKey, orderedItems],
  );

  const unresolvedConflictCount = React.useMemo(
    () =>
      orderedItems.filter((item) => {
        const choice = choicesByKey[item.itemKey];
        const selected = choice ? choice.selected : item.selected;
        const resolution = choice ? choice.resolution : item.resolution ?? null;
        return selected && item.action === "conflict_manual_edit" && resolution === null;
      }).length,
    [choicesByKey, orderedItems],
  );

  const versionSummary = React.useMemo(() => {
    if (!activePreview || activePreview.items.length === 0) return "";
    const labels = Array.from(
      new Set(activePreview.items.map((item) => item.sourceVersionLabel).filter(Boolean)),
    );
    return labels.join(" · ");
  }, [activePreview]);

  const positionAdjacent =
    activePreview?.targetMode === "existing"
      ? activePreview.adjacent
      : targetMode === "existing"
        ? retainedAdjacent
        : null;

  const neighbors = React.useMemo(
    () => (positionAdjacent ? resolveNeighbors(positionAdjacent, insertAnchor) : null),
    [insertAnchor, positionAdjacent],
  );

  const selectedExistingAssistant = React.useMemo(
    () =>
      targetMode === "existing"
        ? assistants.find((item) => item.id === assistantId) ?? null
        : null,
    [assistantId, assistants, targetMode],
  );

  const showConversationOverrideWarn = Boolean(
    activePreview?.allowConversationSystemPrompt ??
      (targetMode === "existing" && selectedExistingAssistant?.allowConversationSystemPrompt),
  );

  const canCommit = Boolean(
    activePreview &&
      !loading &&
      !finalizingFirst &&
      !committing &&
      !undoing &&
      !errorText &&
      lockConflicts.length === 0 &&
      applyResult === null &&
      selectedCount > 0 &&
      unresolvedConflictCount === 0,
  );

  const executeUndo = React.useCallback(
    async (mergeOperationId: string, explicitUndoId?: string | null) => {
      if (undoing) return;
      const effectiveUndoId = explicitUndoId || undoOpId || createDistillOperationId();
      setUndoOpId(effectiveUndoId);
      setUndoing(true);
      try {
        const result = await distillApi.undoMerge({
          mergeOperationId,
          undoOperationId: effectiveUndoId,
        });
        setUndoResult(result);
        if (result.retainedPreview) {
          setRetainedDraftItems(toRetainedDraftItems(result.retainedPreview.items));
        }
        if (result.status === "undone" || result.status === "replayed") {
          toast.success(t("merge.undoSuccess"));
          void queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.styles() });
        } else if (
          result.status === "undone_partial" ||
          result.status === "undone_subsequently_modified"
        ) {
          const undone = result.items.filter((item) => item.status === "reverted").length;
          const kept = result.items.filter((item) => item.status === "skipped_modified").length;
          toast.info(t("merge.undoPartial", { undone, kept }));
        } else if (result.status === "stale_generation") {
          toast.error(t("merge.mergedStaleGeneration"));
        } else {
          toast.error(t("merge.undoFailed"));
        }
      } catch (err) {
        toast.error(extractErrorMessage(err, t("merge.undoFailed")));
      } finally {
        setUndoing(false);
      }
    },
    [queryClient, t, undoOpId, undoing],
  );

  const handleCommit = async () => {
    if (!canCommit || !activePreview) return;
    const verifiedPreview = activePreview;
    const verifiedReqSeq = activePreviewSeq;
    const verifiedIdentityKey = currentIdentityKey;

    setCommitting(true);
    setErrorText(null);
    setCommitErrorText(null);
    setLockConflicts([]);
    try {
      const effectiveInsertAnchor =
        verifiedPreview.targetMode === "existing"
          ? verifiedPreview.adjacent.insertBeforeIdentifier ?? null
          : null;

      const result = await distillApi.commitMerge({
        operationId: verifiedPreview.operationId,
        newAssistantName:
          verifiedPreview.targetMode === "create_new"
            ? newName.trim() || verifiedPreview.targetAssistantName
            : null,
        newAssistantIdentityPrompt:
          verifiedPreview.targetMode === "create_new" ? newIdentity : null,
        insertBeforeIdentifier: effectiveInsertAnchor,
        orderedItemKeys,
        itemChoices: orderedItemKeys.map((key) => {
          const item = itemsByKey.get(key);
          const choice = choicesByKey[key];
          const selected = choice ? choice.selected : (item?.selected ?? false);
          return {
            itemKey: key,
            selected,
            resolution:
              item?.action === "previously_deleted"
                ? selected
                  ? "re_add"
                  : null
                : (choice?.resolution ?? item?.resolution ?? null),
            literalText: choice?.literalText ?? item?.literalText ?? true,
            followFinalized: item?.sourceVersionMode === "finalized" &&
              (choice?.followFinalized ?? (!item.existingEntryId || item.followFinalized === true)),
            replaceEntryId: choice?.replaceEntryId,
          };
        }),
      });

      if (
        result.status === "applied" ||
        result.status === "replayed" ||
        result.status === "applied_subsequently_modified"
      ) {
        const nextUndoId = result.undoOperationId ?? createDistillOperationId();
        setBoundPreview(null);
        if (result.retainedPreview) {
          setRetainedDraftItems(toRetainedDraftItems(result.retainedPreview.items, choicesByKeyRef.current));
        }
        setApplyResult(result);
        setUndoOpId(nextUndoId);
        setUndoResult(null);
        writeRememberedAssistantId(result.targetAssistantId);
        // D1's DistillMergeService.apply() already persists lastMergeAssistantId; only refresh query cache.
        void queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.config() });
        onMerged?.(result);

        const appliedCount = countMutatingAppliedItems(result);
        if (result.status === "replayed") {
          toast.info(t("merge.mergedReplayed"));
        } else if (result.status === "applied_subsequently_modified") {
          toast.warning(t("merge.mergedDiverged"));
        } else {
          toast.success(
            t("merge.mergedToast", {
              name:
                (result.targetAssistantName || verifiedPreview.targetAssistantName).trim() ||
                t("common.unnamed"),
              count: appliedCount,
            }),
            result.undoOperationId
              ? {
                  duration: 7000,
                  action: {
                    label: t("merge.undoMerge"),
                    onClick: () => {
                      void executeUndo(result.operationId, result.undoOperationId);
                    },
                  },
                }
              : undefined,
          );
        }
        return;
      }

      // Any non-success commit outcome immediately revokes the spent/conflicted/expired preview ID;
      // keep only read-only draft text and user selections for inspection and fresh re-preview.
      setBoundPreview(null);
      if (result.retainedPreview) {
        setRetainedDraftItems(toRetainedDraftItems(result.retainedPreview.items, choicesByKeyRef.current));
      }

      if (result.status === "conflict") {
        setLockConflicts(result.conflicts);
        return;
      }

      if (result.status === "stale_generation") {
        setErrorText(t("merge.mergedStaleGeneration"));
        return;
      }

      const rawMessage = result.message?.trim();
      setErrorText(
        rawMessage && !isMachineErrorCode(rawMessage) ? rawMessage : t("merge.previewError"),
      );
    } catch (err) {
      const isClientReject = err instanceof ApiError && err.code >= 400 && err.code < 500;
      const stillMatchesCurrent =
        verifiedReqSeq === previewReqSeqRef.current &&
        verifiedIdentityKey === currentIdentityKeyRef.current;
      if (isClientReject || !stillMatchesCurrent) {
        setBoundPreview(null);
        setErrorText(extractErrorMessage(err, t("merge.previewError")));
      } else {
        // Transient transport/5xx failure on the exact current preview: preserve bound operationId
        // for idempotent reconnect replay unless the user changes inputs or refreshes preview.
        setCommitErrorText(extractErrorMessage(err, t("merge.previewError")));
      }
    } finally {
      setCommitting(false);
    }
  };

  const handleOpenAssistant = () => {
    const targetId = applyResult?.targetAssistantId || activePreview?.targetAssistantId;
    const destination =
      request?.target?.returnTo ||
      (targetId ? `/settings/assistants/${encodeURIComponent(targetId)}` : null);
    onOpenChange(false);
    if (destination) {
      void navigate(destination);
    }
  };

  const showReceipt = applyResult !== null;

  const commitBlockedReason = loading
    ? t("merge.previewLoading")
    : errorText
      ? errorText
      : lockConflicts.length > 0
        ? t("merge.actionConflict")
        : !activePreview
          ? targetMode === "existing" && !assistantId
            ? t("merge.noAssistants")
            : t("merge.previewError")
          : selectedCount === 0
            ? t("merge.noChangesSelected")
            : unresolvedConflictCount > 0
              ? t("merge.actionConflict")
              : null;

  return (
    <DistillSideSheet
      open={open}
      onOpenChange={(nextOpen) => {
        if (!nextOpen && (committing || undoing || finalizingFirst || reviewActive)) return;
        onOpenChange(nextOpen);
      }}
      size="lg"
      dismissDisabled={committing || undoing || finalizingFirst || reviewActive}
      title={t("merge.title")}
      description={
        request?.target?.assistantName && !showReceipt && !reviewActive
          ? t("merge.forAssistantBanner", { name: request.target.assistantName })
          : undefined
      }
      footer={
        reviewActive ? undefined : showReceipt ? (
          <>
            <Button
              type="button"
              variant="outline"
              className={TOUCH_BTN_CLASS}
              onClick={() => onOpenChange(false)}
            >
              {t("common.close")}
            </Button>
            {!undoResult?.assistantDeleted && (
              <Button
                type="button"
                className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
                onClick={handleOpenAssistant}
              >
                <ExternalLink className="size-4" />
                <span>{t("merge.openAssistant")}</span>
              </Button>
            )}
          </>
        ) : (
          <div className="flex w-full flex-wrap items-center justify-between gap-2">
            <div className="text-xs text-muted-foreground">
              {activePreview && selectedCount === 0
                ? t("merge.noChangesSelected")
                : activePreview && unresolvedConflictCount > 0
                  ? t("merge.actionConflict")
                  : null}
            </div>
            <div className="ml-auto flex items-center gap-2">
              <Button
                type="button"
                variant="outline"
                disabled={committing}
                className={TOUCH_BTN_CLASS}
                onClick={() => onOpenChange(false)}
              >
                {t("common.cancel")}
              </Button>
              <BlockedActionButton
                type="button"
                busy={committing || undoing || finalizingFirst}
                blockedReason={commitBlockedReason}
                onClick={() => void handleCommit()}
              >
                {committing ? (
                  <Loader2 className="size-4 motion-safe:animate-spin" />
                ) : (
                  <Check className="size-4" />
                )}
                <span>
                  {committing
                    ? t("merge.merging")
                    : targetMode === "create_new"
                      ? t("merge.confirmCreateAndMerge")
                      : t("merge.confirmMerge")}
                </span>
              </BlockedActionButton>
            </div>
          </div>
        )
      }
    >
      <div className="space-y-3">
        {reviewActive ? (
          review
        ) : showReceipt ? (
            <MergeReceiptPanel
              applyResult={applyResult}
              undoResult={undoResult}
              undoing={undoing}
              isZh={isZh}
              onUndo={() => void executeUndo(applyResult.operationId, undoOpId)}
              onRePreview={triggerFreshPreview}
              onOpenAssistant={handleOpenAssistant}
            />
          ) : (
            <>
              <div className="flex flex-wrap items-center justify-between gap-2">
                <DistillSegmented<DistillMergeTargetMode>
                  value={targetMode}
                  onChange={handleTargetModeChange}
                  options={[
                    { value: "existing", label: t("merge.targetModeExisting") },
                    { value: "create_new", label: t("merge.targetModeNew") },
                  ]}
                />

                {canSwitchFinalized && (
                  <DistillSegmented<DistillMergeVersionMode>
                    value={versionMode}
                    onChange={handleVersionModeChange}
                    options={[
                      { value: "current", label: t("version.currentBadge") },
                      { value: "finalized", label: t("version.finalizedBadge") },
                    ]}
                  />
                )}
              </div>

              {!canSwitchFinalized && canFinalizeFirst && (
                <div className="flex flex-wrap items-center justify-between gap-2 rounded-md border bg-muted/20 px-3 py-2 text-xs">
                  <span className="min-w-0 flex-1 text-muted-foreground">
                    {t("merge.finalizeFirstHint")}
                  </span>
                  <Button
                    type="button"
                    size="xs"
                    variant="outline"
                    disabled={finalizingFirst || committing || undoing}
                    onClick={() => void handleFinalizeFirst()}
                  >
                    {finalizingFirst && (
                      <Loader2 className="size-3.5 motion-safe:animate-spin" />
                    )}
                    <span>{t("merge.finalizeFirst")}</span>
                  </Button>
                </div>
              )}

              {targetMode === "existing" ? (
                assistants.length === 0 ? (
                  <p className="rounded-md border border-dashed px-3 py-2 text-xs text-muted-foreground">
                    {t("merge.noAssistants")}
                  </p>
                ) : (
                  <SettingsField label={t("merge.chooseAssistant")}>
                    <select
                      aria-label={t("merge.chooseAssistant")}
                      value={assistantId}
                      disabled={committing}
                      onChange={(event) => handleAssistantChange(event.target.value)}
                      className="h-9 w-full rounded-md border bg-background px-2.5 text-sm"
                    >
                      {assistants.map((assistant) => (
                        <option key={assistant.id} value={assistant.id}>
                          {assistant.name || assistant.id}
                        </option>
                      ))}
                    </select>
                  </SettingsField>
                )
              ) : (
                <div className="space-y-2.5 rounded-lg border bg-muted/20 p-3">
                  <SettingsField label={t("merge.newAssistantName")}>
                    <Input
                      value={newName}
                      disabled={committing}
                      onChange={(event) => {
                        newNameTouchedRef.current = true;
                        setNewName(event.target.value);
                        if (commitErrorText) triggerFreshPreview();
                      }}
                      placeholder={t("merge.newAssistantNamePlaceholder")}
                    />
                  </SettingsField>
                  <SettingsField label={t("merge.newAssistantIdentity")}>
                    <Textarea
                      rows={3}
                      value={newIdentity}
                      disabled={committing}
                      onChange={(event) => {
                        newIdentityTouchedRef.current = true;
                        setNewIdentity(event.target.value);
                        if (commitErrorText) triggerFreshPreview();
                      }}
                      placeholder={t("merge.newAssistantIdentityPlaceholder")}
                    />
                  </SettingsField>
                </div>
              )}

              {showConversationOverrideWarn && (
                <div
                  role="note"
                  className="flex items-start gap-2 rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-300"
                >
                  <AlertTriangle className="mt-0.5 size-3.5 shrink-0" />
                  <span>
                    {t("merge.conversationOverrideEnabled", {
                      defaultValue: isZh
                        ? "该助手允许对话单独覆盖系统提示词；已覆盖的对话仍按其各自规则生效。"
                        : "This assistant allows per-conversation system prompt overrides; overridden conversations keep their own override.",
                    })}
                  </span>
                </div>
              )}

              {positionAdjacent && positionAdjacent.layoutSlots.length > 0 && (
                <div className="space-y-1.5 rounded-lg border p-3">
                  <SettingsField label={t("merge.insertPosition")}>
                    <select
                      aria-label={t("merge.insertPosition")}
                      value={insertAnchor}
                      disabled={committing}
                      onChange={(event) => handleInsertAnchorChange(event.target.value)}
                      className="h-8 w-full rounded-md border bg-background px-2 text-xs"
                    >
                      <option value={DEFAULT_INSERT_SENTINEL}>
                        {t("merge.insertDefault")}
                      </option>
                      {positionAdjacent.layoutSlots.map((slot) => (
                        <option key={slot.identifier} value={slot.identifier}>
                          {t("merge.insertBefore", { name: slot.name })}
                        </option>
                      ))}
                    </select>
                  </SettingsField>
                  {neighbors && (
                    <p className="text-xs text-muted-foreground">
                      {t("merge.neighbors", {
                        before: neighbors.before,
                        after: neighbors.after,
                      })}
                    </p>
                  )}
                </div>
              )}

              {loading && (
                <p
                  className="flex items-center gap-2 rounded-md bg-muted/40 px-3 py-2 text-xs text-muted-foreground"
                  role="status"
                >
                  <Loader2 className="size-3.5 motion-safe:animate-spin" />
                  <span>{t("merge.previewLoading")}</span>
                </p>
              )}

              {(errorText || commitErrorText) && (
                <div
                  role="alert"
                  className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
                >
                  <span className="min-w-0 flex-1">{errorText || commitErrorText}</span>
                  <Button
                    type="button"
                    variant="outline"
                    size="xs"
                    disabled={loading || committing}
                    onClick={triggerFreshPreview}
                  >
                    <RefreshCw className="size-3.5" />
                    <span>{t("merge.previewRetry")}</span>
                  </Button>
                </div>
              )}

              {lockConflicts.length > 0 && (
                <MergeLockConflictBanner
                  conflicts={lockConflicts}
                  isZh={isZh}
                  loading={loading}
                  onRePreview={triggerFreshPreview}
                />
              )}

              {!activePreview &&
                (errorText || lockConflicts.length > 0) &&
                retainedDraftItems.length > 0 && (
                  <MergeRetainedDraftPanel items={retainedDraftItems} />
                )}

              {activePreview && (
                <div className="space-y-3">
                  <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border bg-muted/25 px-3 py-2 text-xs">
                    <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
                      <span className="font-medium text-foreground">
                        {(activePreview.targetMode === "create_new"
                          ? newName.trim() || activePreview.targetAssistantName
                          : activePreview.targetAssistantName
                        ).trim() || t("common.unnamed")}
                      </span>
                      {versionSummary && (
                        <span className="text-muted-foreground">
                          {t("merge.sourceVersionLabel")}：{versionSummary}
                        </span>
                      )}
                    </div>
                    <Button
                      type="button"
                      variant="ghost"
                      size="xs"
                      onClick={handleSelectAllDefaultEligible}
                    >
                      {t("merge.selectAll")}
                    </Button>
                  </div>

                  <div className="space-y-2">
                    <div className="flex items-center justify-between gap-2 text-xs font-medium text-muted-foreground">
                      <span>{t("merge.orderAndEntries")}</span>
                      <span className="tabular-nums">
                        {selectedCount} / {orderedItems.length}
                      </span>
                    </div>

                    <ul className="space-y-2">
                      {orderedItems.map((item, index) => {
                        const choice = choicesByKey[item.itemKey] ?? {
                          selected: item.selected,
                          resolution: item.resolution ?? null,
                          literalText: item.literalText,
                        };
                        return (
                          <MergePreviewItemRow
                            key={item.itemKey}
                            item={item}
                            choice={choice}
                            replacements={(activePreview?.adjacent.layoutSlots ?? []).filter((slot) =>
                              slot.replaceableContent != null && !orderedItems.some((other) =>
                                other.itemKey !== item.itemKey && choicesByKey[other.itemKey]?.selected &&
                                (other.existingEntryId === slot.identifier || choicesByKey[other.itemKey]?.replaceEntryId === slot.identifier),
                              ),
                            )}
                            index={index}
                            total={orderedItems.length}
                            expanded={Boolean(expandedKeys[item.itemKey])}
                            onToggleExpand={() =>
                              setExpandedKeys((prev) => ({
                                ...prev,
                                [item.itemKey]: !prev[item.itemKey],
                              }))
                            }
                            onMoveUp={() => handleMoveItem(index, -1)}
                            onMoveDown={() => handleMoveItem(index, 1)}
                            onChange={(patch) => updateItemChoice(item, patch)}
                          />
                        );
                      })}
                    </ul>
                  </div>
                </div>
              )}
            </>
          )}
        </div>
    </DistillSideSheet>
  );
}

export default DistillMergeDialog;

function MergeRetainedDraftPanel({ items }: { items: readonly RetainedMergeDraftItem[] }) {
  const visible = React.useMemo(() => {
    const selected = items.filter((item) => item.selected);
    return selected.length > 0 ? selected : items;
  }, [items]);
  if (visible.length === 0) return null;
  return (
    <div className="space-y-2 rounded-lg border bg-muted/20 p-3 text-xs">
      {visible.map((item) => (
        <div key={item.itemKey} className="space-y-1 rounded border bg-background/80 p-2">
          <div className="font-medium text-foreground">{item.label}</div>
          <pre className="max-h-36 overflow-y-auto whitespace-pre-wrap break-words font-mono text-[11px] leading-relaxed text-foreground/90">
            {item.renderedContent || "—"}
          </pre>
        </div>
      ))}
    </div>
  );
}

function actionBadgeLabel(
  action: DistillMergeItemAction,
  t: (key: string) => string,
): { label: string; tone: string } {
  switch (action) {
    case "add_new":
      return { label: t("merge.actionAdd"), tone: "border-primary/40 text-primary" };
    case "update_existing":
      return { label: t("merge.actionUpdate"), tone: "border-sky-500/40 text-sky-700 dark:text-sky-300" };
    case "conflict_manual_edit":
      return {
        label: t("merge.actionConflict"),
        tone: "border-amber-500/50 bg-amber-500/10 text-amber-800 dark:text-amber-300",
      };
    case "previously_deleted":
      return {
        label: t("merge.actionDeletedPreviously"),
        tone: "border-muted-foreground/40 text-muted-foreground",
      };
    case "unchanged":
      return { label: t("merge.actionUnchanged"), tone: "text-muted-foreground" };
  }
}

function MergePreviewItemRow({
  item,
  replacements,
  choice,
  index,
  total,
  expanded,
  onToggleExpand,
  onMoveUp,
  onMoveDown,
  onChange,
}: {
  item: DistillMergePreviewItem;
  choice: LocalItemChoice;
  replacements: DistillMergeLayoutSlot[];
  index: number;
  total: number;
  expanded: boolean;
  onToggleExpand: () => void;
  onMoveUp: () => void;
  onMoveDown: () => void;
  onChange: (patch: Partial<LocalItemChoice>) => void;
}) {
  const { t } = useTranslation("distill");
  const badge = actionBadgeLabel(item.action, t);
  const replacement = replacements.find((slot) => slot.identifier === choice.replaceEntryId);
  const longText = isPreviewItemLong(item.renderedContent);
  const showLiteralSwitch =
    choice.selected &&
    !(item.action === "conflict_manual_edit" && choice.resolution === "keep_existing");

  return (
    <li
      data-merge-item={item.itemKey}
      className={cn(
        "space-y-2 rounded-lg border p-2.5 text-xs transition-colors",
        choice.selected ? "bg-card" : "bg-muted/30 opacity-75",
        choice.selected &&
          item.action === "conflict_manual_edit" &&
          choice.resolution === null &&
          "border-amber-500/60",
      )}
    >
      <div className="flex items-start gap-2">
        <Checkbox
          className="mt-0.5"
          checked={choice.selected}
          aria-label={item.entryName}
          onCheckedChange={(checked) => onChange({ selected: checked === true })}
        />
        <div className="min-w-0 flex-1 space-y-1">
          <div className="flex flex-wrap items-center gap-1.5">
            <span className="font-medium text-foreground">{item.entryName}</span>
            {item.styleName && !item.entryName.includes(item.styleName) && (
              <span className="text-muted-foreground">· {item.styleName}</span>
            )}
            <Badge variant="outline" className={cn("text-[10px]", badge.tone)}>
              {badge.label}
            </Badge>
            {item.sourceVersionLabel && (
              <Badge variant="secondary" className="text-[10px] font-normal">
                {item.sourceVersionLabel}
              </Badge>
            )}
            {!item.blockEnabled && (
              <Badge variant="outline" className="text-[10px] text-muted-foreground">
                {t("blocks.disabledBadge")}
              </Badge>
            )}
          </div>
          {item.existingEntryName && item.existingEntryName !== item.entryName && (
            <div className="text-[11px] text-muted-foreground">
              {item.existingEntryName}
            </div>
          )}
        </div>

        <div className="flex shrink-0 items-center gap-0.5">
          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            className="size-6"
            disabled={index === 0}
            aria-label={t("template.moveUp")}
            onClick={onMoveUp}
          >
            <ArrowUp className="size-3.5" />
          </Button>
          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            className="size-6"
            disabled={index === total - 1}
            aria-label={t("template.moveDown")}
            onClick={onMoveDown}
          >
            <ArrowDown className="size-3.5" />
          </Button>
        </div>
      </div>

      {item.action === "previously_deleted" && (
        <p className="rounded bg-muted/60 px-2 py-1 text-[11px] text-muted-foreground">
          {t("merge.deletedReviveHint")}
        </p>
      )}

      {item.action === "conflict_manual_edit" && choice.selected ? (
        <div className="space-y-2 rounded-md border border-amber-500/30 bg-amber-500/5 p-2">
          <div className="grid gap-2 sm:grid-cols-2">
            <div className="space-y-1 rounded border bg-background/80 p-2">
              <div className="font-medium text-muted-foreground">{t("editor.conflictCurrent")}</div>
              <pre className="max-h-36 overflow-y-auto whitespace-pre-wrap break-words font-mono text-[11px] leading-relaxed">
                {item.currentAssistantContent || "—"}
              </pre>
            </div>
            <div className="space-y-1 rounded border bg-background/80 p-2">
              <div className="font-medium text-primary">{t("editor.conflictIncoming")}</div>
              <pre className="max-h-36 overflow-y-auto whitespace-pre-wrap break-words font-mono text-[11px] leading-relaxed">
                {item.renderedContent || "—"}
              </pre>
            </div>
          </div>

          {item.lastWrittenContent &&
            item.lastWrittenContent !== item.currentAssistantContent &&
            item.lastWrittenContent !== item.renderedContent && (
              <details className="text-[11px] text-muted-foreground">
                <summary className="cursor-pointer hover:text-foreground">
                  {t("editor.conflictBase")}
                </summary>
                <pre className="mt-1 max-h-28 overflow-y-auto rounded border bg-background/60 p-1.5 whitespace-pre-wrap break-words font-mono">
                  {item.lastWrittenContent}
                </pre>
              </details>
            )}

          <div className="flex flex-wrap gap-1.5" role="group" aria-label={t("merge.actionConflict")}>
            {(
              [
                ["keep_existing", t("merge.conflictKeep")],
                ["replace_existing", t("merge.conflictReplace")],
                ["keep_both", t("merge.conflictDuplicate")],
              ] as const
            ).map(([value, label]) => (
              <Button
                key={value}
                type="button"
                size="xs"
                variant={choice.resolution === value ? "default" : "outline"}
                aria-pressed={choice.resolution === value}
                onClick={() => onChange({ resolution: value })}
              >
                {label}
              </Button>
            ))}
          </div>
        </div>
      ) : (
        <div className="space-y-1">
          <pre
            className={cn(
              "rounded bg-muted/50 px-2.5 py-1.5 whitespace-pre-wrap break-words font-mono text-[11px] leading-relaxed text-foreground/90",
              !expanded && longText && "line-clamp-4",
            )}
          >
            {item.renderedContent || "—"}
          </pre>
          {longText && (
            <button
              type="button"
              onClick={onToggleExpand}
              className="inline-flex items-center gap-1 text-[11px] text-primary hover:underline"
            >
              {expanded ? (
                <>
                  <ChevronUp className="size-3" />
                  <span>{t("library.collapseCard")}</span>
                </>
              ) : (
                <>
                  <ChevronDown className="size-3" />
                  <span>{t("library.expandCard")}</span>
                </>
              )}
            </button>
          )}
        </div>
      )}

      {showLiteralSwitch && item.sourceVersionMode === "finalized" && (
        <label className="flex items-center justify-between gap-2">
          {t("merge.follow")}
          <Switch
            checked={choice.followFinalized ?? (!item.existingEntryId || item.followFinalized === true)}
            onCheckedChange={(followFinalized) => onChange({ followFinalized })}
          />
        </label>
      )}
      {showLiteralSwitch && item.action === "add_new" && replacements.length > 0 && (
        <div className="space-y-1">
          <label className="flex items-center justify-between gap-2">
            {t("merge.replace")}
            <select
              className="min-w-0 rounded-md border bg-background px-2 py-1"
              value={choice.replaceEntryId ?? ""}
              onChange={(event) => {
                const selected = replacements.find((slot) => slot.identifier === event.target.value);
                onChange({ replaceEntryId: selected?.identifier, literalText: selected?.literalText ?? item.literalText });
              }}
            >
              <option value="">{t("merge.actionAdd")}</option>
              {replacements.map((slot, i) => (
                <option key={slot.identifier} value={slot.identifier}>{i + 1}. {slot.name}</option>
              ))}
            </select>
          </label>
          {replacement && (
            <>
              <div className="text-muted-foreground">{t("merge.before")}</div>
              <p className="whitespace-pre-wrap break-words">{replacement.replaceableContent}</p>
            </>
          )}
        </div>
      )}
      {showLiteralSwitch && (
        <div className="flex items-start justify-between gap-2 border-t pt-2">
          <div className="min-w-0">
            <div className="font-medium text-foreground">{t("merge.literalToggle")}</div>
            <div className="text-[11px] text-muted-foreground">{t("merge.literalHint")}</div>
          </div>
          <Switch
            aria-label={`${item.entryName} · ${t("merge.literalToggle")}`}
            checked={choice.literalText}
            onCheckedChange={(checked) => onChange({ literalText: checked })}
          />
        </div>
      )}
    </li>
  );
}

function MergeLockConflictBanner({
  conflicts,
  isZh,
  loading,
  onRePreview,
}: {
  conflicts: readonly DistillMergeApplyConflictItem[];
  isZh: boolean;
  loading: boolean;
  onRePreview: () => void;
}) {
  const { t } = useTranslation("distill");
  return (
    <div
      role="alert"
      className="space-y-2 rounded-lg border border-amber-500/50 bg-amber-500/10 p-3 text-xs"
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <span className="font-medium text-amber-900 dark:text-amber-200">
          {t("merge.actionConflict")}
        </span>
        <Button type="button" size="xs" variant="outline" disabled={loading} onClick={onRePreview}>
          <RefreshCw className="size-3.5" />
          <span>{t("merge.previewRetry")}</span>
        </Button>
      </div>
      <p className="text-muted-foreground">
        {isZh
          ? "提交前目标助手条目已发生变化，已保留双方内容，请重新预览并确认处理方式。"
          : "Target assistant entries changed before commit. Both versions are preserved; refresh preview to choose how to resolve."}
      </p>
      <ul className="space-y-1.5">
        {conflicts.map((conflict) => (
          <li key={conflict.itemKey} className="rounded border bg-background/80 p-2">
            <div className="font-medium text-foreground">{conflict.blockTitle}</div>
            <div className="mt-1 grid gap-1.5 sm:grid-cols-2">
              <div>
                <div className="text-[11px] text-muted-foreground">{t("editor.conflictCurrent")}</div>
                <pre className="max-h-24 overflow-y-auto whitespace-pre-wrap break-words font-mono text-[11px]">
                  {conflict.currentAssistantContent ?? "—"}
                </pre>
              </div>
              <div>
                <div className="text-[11px] text-primary">{t("editor.conflictIncoming")}</div>
                <pre className="max-h-24 overflow-y-auto whitespace-pre-wrap break-words font-mono text-[11px]">
                  {conflict.incomingContent}
                </pre>
              </div>
            </div>
          </li>
        ))}
      </ul>
    </div>
  );
}

function MergeReceiptPanel({
  applyResult,
  undoResult,
  undoing,
  isZh,
  onUndo,
  onRePreview,
  onOpenAssistant,
}: {
  applyResult: DistillMergeApplyResult;
  undoResult: DistillMergeUndoResult | null;
  undoing: boolean;
  isZh: boolean;
  onUndo: () => void;
  onRePreview: () => void;
  onOpenAssistant: () => void;
}) {
  const { t } = useTranslation("distill");
  const appliedCount = countMutatingAppliedItems(applyResult);
  const canUndo =
    Boolean(applyResult.undoOperationId) &&
    (!undoResult ||
      undoResult.status === "stale_generation" ||
      undoResult.status === "not_found" ||
      undoResult.status === "incomplete_basis" ||
      undoResult.status === "not_applied");

  return (
    <div className="space-y-3 text-xs">
      <div
        role="status"
        className="space-y-2 rounded-lg border bg-muted/25 p-3"
      >
        <div className="flex flex-wrap items-center justify-between gap-2">
          <span className="text-sm font-medium text-foreground">
            {applyResult.status === "replayed"
              ? t("merge.mergedReplayed")
              : applyResult.status === "applied_subsequently_modified"
                ? t("merge.mergedDiverged")
                : t("merge.mergedToast", {
                    name: applyResult.targetAssistantName.trim() || t("common.unnamed"),
                    count: appliedCount,
                  })}
          </span>
          {canUndo && (
            <Button
              type="button"
              size="xs"
              variant="outline"
              disabled={undoing}
              onClick={onUndo}
            >
              {undoing ? (
                <Loader2 className="size-3.5 motion-safe:animate-spin" />
              ) : (
                <Undo2 className="size-3.5" />
              )}
              <span>{t("merge.undoMerge")}</span>
            </Button>
          )}
        </div>

        {applyResult.allowConversationSystemPrompt && (
          <p className="text-amber-700 dark:text-amber-300">
            {t("merge.conversationOverrideEnabled", {
              defaultValue: isZh
                ? "该助手允许对话单独覆盖系统提示词；已覆盖的对话仍按其各自规则生效。"
                : "This assistant allows per-conversation system prompt overrides; overridden conversations keep their own override.",
            })}
          </p>
        )}

        {applyResult.appliedItems.length > 0 && (
          <ul className="space-y-1">
            {applyResult.appliedItems
              .filter((item) => item.outcome !== "skipped")
              .map((item) => (
                <li
                  key={item.itemKey}
                  className="flex items-center justify-between gap-2 rounded bg-background/70 px-2 py-1"
                >
                  <span className="truncate font-medium">{item.entryName}</span>
                  <Badge variant="outline" className="text-[10px]">
                    {item.outcome}
                  </Badge>
                </li>
              ))}
          </ul>
        )}
      </div>

      {applyResult.subsequentDiffs.length > 0 && (
        <DiffListSection
          title={t("merge.mergedDiverged")}
          diffs={applyResult.subsequentDiffs}
          onRePreview={onRePreview}
        />
      )}

      {undoResult && (
        <div
          role="status"
          className={cn(
            "space-y-2 rounded-lg border p-3",
            undoResult.status === "undone" ||
              undoResult.status === "replayed" ||
              undoResult.status === "undone_partial" ||
              undoResult.status === "undone_subsequently_modified"
              ? "border-primary/40 bg-primary/5"
              : "border-destructive/40 bg-destructive/5 text-destructive",
          )}
        >
          <div className="font-medium">
            {undoResult.status === "undone" || undoResult.status === "replayed"
              ? t("merge.undoSuccess")
              : undoResult.status === "undone_partial" ||
                  undoResult.status === "undone_subsequently_modified"
                ? t("merge.undoPartial", {
                    undone: undoResult.items.filter((i) => i.status === "reverted").length,
                    kept: undoResult.items.filter((i) => i.status === "skipped_modified").length,
                  })
                : undoResult.status === "stale_generation"
                  ? t("merge.mergedStaleGeneration")
                  : t("merge.undoFailed")}
          </div>

          {undoResult.assistantKeptBecauseModified && (
            <p className="text-muted-foreground">
              {isZh
                ? "新建助手此后已有额外修改，已保留该助手并仅撤销未改动条目。"
                : "The new assistant was modified after creation, so it was kept and only unmodified entries were reverted."}
            </p>
          )}

          {undoResult.items.some((item) => item.status === "skipped_modified") && (
            <ul className="space-y-1">
              {undoResult.items
                .filter((item) => item.status === "skipped_modified")
                .map((item) => (
                  <li
                    key={item.itemKey}
                    className="flex items-center justify-between gap-2 rounded bg-background/70 px-2 py-1 text-foreground"
                  >
                    <span className="truncate">{item.entryName}</span>
                    <Badge variant="outline" className="text-[10px]">
                      {t("merge.conflictKeep")}
                    </Badge>
                  </li>
                ))}
            </ul>
          )}

          {undoResult.status === "stale_generation" && (
            <Button type="button" size="xs" variant="outline" onClick={onRePreview}>
              <RefreshCw className="size-3.5" />
              <span>{t("merge.previewRetry")}</span>
            </Button>
          )}
        </div>
      )}

      {!undoResult?.assistantDeleted && (
        <div className="flex justify-end">
          <Button type="button" variant="link" size="xs" onClick={onOpenAssistant}>
            {t("merge.openAssistant")}
          </Button>
        </div>
      )}
    </div>
  );
}

function DiffListSection({
  title,
  diffs,
  onRePreview,
}: {
  title: string;
  diffs: readonly DistillMergeEntryDiff[];
  onRePreview: () => void;
}) {
  const { t } = useTranslation("distill");
  return (
    <div className="space-y-2 rounded-lg border border-amber-500/40 bg-amber-500/5 p-3">
      <div className="flex items-center justify-between gap-2">
        <span className="font-medium text-amber-800 dark:text-amber-300">{title}</span>
        <Button type="button" size="xs" variant="outline" onClick={onRePreview}>
          <RefreshCw className="size-3.5" />
          <span>{t("merge.previewRetry")}</span>
        </Button>
      </div>
      <ul className="space-y-1.5">
        {diffs.map((diff) => (
          <li key={`${diff.itemKey}:${diff.entryId}`} className="rounded border bg-background/80 p-2">
            <div className="font-medium">{diff.entryName}</div>
            {(diff.expectedContent !== undefined || diff.actualContent !== undefined) && (
              <div className="mt-1 grid gap-1.5 sm:grid-cols-2">
                <div>
                  <div className="text-[11px] text-muted-foreground">{t("editor.conflictBase")}</div>
                  <pre className="max-h-24 overflow-y-auto whitespace-pre-wrap break-words font-mono text-[11px]">
                    {diff.expectedContent ?? "—"}
                  </pre>
                </div>
                <div>
                  <div className="text-[11px] text-foreground">{t("editor.conflictCurrent")}</div>
                  <pre className="max-h-24 overflow-y-auto whitespace-pre-wrap break-words font-mono text-[11px]">
                    {diff.actualContent ?? "—"}
                  </pre>
                </div>
              </div>
            )}
          </li>
        ))}
      </ul>
    </div>
  );
}
