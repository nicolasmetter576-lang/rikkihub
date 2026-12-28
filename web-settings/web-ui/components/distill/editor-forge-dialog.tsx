import * as React from "react";
import {
  AlertTriangle,
  Check,
  Loader2,
  RefreshCw,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { cn } from "~/lib/utils";
import { createDistillOperationId } from "@overlay/lib/distill";
import { snapUtf16Boundary } from "@overlay/lib/distill-furnace";
import { resolveBlockDisplayTitle } from "@overlay/lib/distill-library";
import {
  bindForgeClientScope,
  createEmptyForgeDraft,
  getBoundForgeInstanceId,
  getForgeWriteEpoch,
  isForgeCapabilityUnsupportedError,
  extractForgeErrorCode,
  forgeApi,
  formatForgeError,
  hasMeaningfulForgeDraft,
  isForgeRestoreGenerationError,
  isForgeUnsupportedError,
  isNetworkTransportError,
  type ForgeDraft,
  type ForgeMethod,
  type ForgeSource,
  type ForgeSpan,
  type ForgeSummary,
} from "@overlay/lib/distill-session";
import type { DistillBlock } from "@overlay/lib/distill-types";
import { forgeMethodName } from "@overlay/routes/DistillForgeGrid";
import type { DistillBlockSelection } from "./editor-buffer";
import {
  BlockedActionButton,
  DistillSegmented,
  DistillSideSheet,
  FurnaceGlyph,
  TOUCH_BTN_CLASS,
} from "./library-surface";

export type EditorForgeScope = "style" | "blocks" | "selection";

export interface EditorForgePreparedMaterial {
  source: ForgeSource;
  title: string;
  blockIdMap?: ReadonlyMap<string, string>;
}

export type EditorForgePrepareResult =
  | { ok: true; material: EditorForgePreparedMaterial }
  | {
      ok: false;
      reason: "conflict" | "empty" | "superseded" | "error";
      message?: string;
    };

interface MethodOption {
  id: ForgeMethod;
  zhHint: string;
  enHint: string;
}

const CORE_FORGE_METHODS: readonly MethodOption[] = [
  { id: "blend", zhHint: "融入新写法", enHint: "Blend craft" },
  { id: "condense", zhHint: "删繁排版", enHint: "Trim & format" },
  { id: "generalize", zhHint: "去背景留笔法", enHint: "Lift setting" },
  { id: "branch", zhHint: "开新分支", enHint: "Create branch" },
  { id: "feedback", zhHint: "批注调校", enHint: "Revise by notes" },
  { id: "compare", zhHint: "多稿对照", enHint: "Compare styles" },
  { id: "temper", zhHint: "多题检验", enHint: "Stress-test" },
];

const EXTRACT_FORGE_METHOD: MethodOption = {
  id: "extract",
  zhHint: "查原句依据",
  enHint: "Find quotes",
};

const MULTI_SOURCE_METHODS = new Set<ForgeMethod>(["blend", "compare"]);

type TargetDeliveryMode = "new" | "append" | "replace_primary" | "replace";

interface PendingForgeDeliveryOperation {
  operationId: string;
  fingerprint: string;
  restoreGeneration: string;
  method: ForgeMethod;
  targetSessionId: string | null;
  baseRevision?: number;
  draft: ForgeDraft;
}

function tx(isZh: boolean, zh: string, en: string): string {
  return isZh ? zh : en;
}

export function extractSelectionForgeSpans(
  blocks: readonly DistillBlock[],
  selection: DistillBlockSelection | null,
): { blockIds: string[]; spans: ForgeSpan[] } {
  if (!selection || blocks.length === 0) {
    return { blockIds: [], spans: [] };
  }
  if (
    selection.anchor.blockId === selection.focus.blockId &&
    selection.anchor.offset === selection.focus.offset
  ) {
    return { blockIds: [], spans: [] };
  }

  const anchorIdx = blocks.findIndex((b) => b.id === selection.anchor.blockId);
  const focusIdx = blocks.findIndex((b) => b.id === selection.focus.blockId);
  if (anchorIdx < 0 || focusIdx < 0) {
    return { blockIds: [], spans: [] };
  }

  const isForward =
    anchorIdx < focusIdx ||
    (anchorIdx === focusIdx && selection.anchor.offset <= selection.focus.offset);
  const startIdx = isForward ? anchorIdx : focusIdx;
  const endIdx = isForward ? focusIdx : anchorIdx;
  const startOff = isForward ? selection.anchor.offset : selection.focus.offset;
  const endOff = isForward ? selection.focus.offset : selection.anchor.offset;

  const blockIds: string[] = [];
  const spans: ForgeSpan[] = [];
  for (let idx = startIdx; idx <= endIdx; idx += 1) {
    const blk = blocks[idx];
    if (!blk || !blk.enabled || !blk.content) continue;
    const clampedStart = Math.max(0, Math.min(idx === startIdx ? startOff : 0, blk.content.length));
    const clampedEnd = Math.max(
      clampedStart,
      Math.min(idx === endIdx ? endOff : blk.content.length, blk.content.length),
    );
    const snappedStart = snapUtf16Boundary(blk.content, clampedStart, false);
    const snappedEnd = snapUtf16Boundary(blk.content, clampedEnd, true);
    if (snappedEnd <= snappedStart) continue;

    const rawSlice = blk.content.slice(snappedStart, snappedEnd);
    const trimmed = rawSlice.trim();
    if (!trimmed) continue;

    const lead = rawSlice.indexOf(trimmed);
    const s = snappedStart + lead;
    const e = s + trimmed.length;
    if (s < 0 || e <= s || e > blk.content.length || blk.content.slice(s, e) !== trimmed) {
      continue;
    }

    if (!blockIds.includes(blk.id)) {
      blockIds.push(blk.id);
    }
    spans.push({
      blockId: blk.id,
      start: s,
      end: e,
      quote: trimmed,
      kind: "keep",
    });
  }

  return { blockIds, spans };
}

export function buildEditorForgeTitle(
  styleName: string,
  scope: EditorForgeScope,
  selectedBlocks: readonly DistillBlock[],
  spans: readonly ForgeSpan[],
  isZh: boolean,
): string {
  const base = styleName.trim();
  if (scope === "style") {
    return base.slice(0, 48);
  }
  if (scope === "blocks") {
    if (selectedBlocks.length === 1) {
      const blkTitle = selectedBlocks[0].title.trim();
      const joined = base && blkTitle ? `${base} · ${blkTitle}` : base || blkTitle;
      return joined.slice(0, 48);
    }
    const label = base
      ? tx(isZh, `${base}（${selectedBlocks.length} 块）`, `${base} (${selectedBlocks.length} blocks)`)
      : tx(isZh, `已选 ${selectedBlocks.length} 块`, `${selectedBlocks.length} blocks`);
    return label.slice(0, 48);
  }
  const firstQuote = (spans[0]?.quote ?? "").replace(/\s+/g, " ").trim().slice(0, 20);
  const joined = base && firstQuote ? `${base} · ${firstQuote}` : base || firstQuote;
  return joined.slice(0, 48);
}

export interface DistillEditorForgeDialogProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  blocks: readonly DistillBlock[];
  styleName: string;
  hasUnsavedChanges: boolean;
  hasActiveConflict: boolean;
  allowExtract: boolean;
  initialScope: EditorForgeScope;
  initialBlockIds: readonly string[];
  capturedSelectionSpans: readonly ForgeSpan[];
  onOpenConflict: () => void;
  onRefreshStyle: () => Promise<void>;
  onPrepareSource: (
    scope: EditorForgeScope,
    blockIds: readonly string[],
    capturedSpans: readonly ForgeSpan[],
  ) => Promise<EditorForgePrepareResult>;
  onSessionCreated: (method: ForgeMethod, sessionId: string) => void;
}

export function DistillEditorForgeDialog({
  open,
  onOpenChange,
  blocks,
  styleName,
  hasUnsavedChanges,
  hasActiveConflict,
  allowExtract,
  initialScope,
  initialBlockIds,
  capturedSelectionSpans,
  onOpenConflict,
  onRefreshStyle,
  onPrepareSource,
  onSessionCreated,
}: DistillEditorForgeDialogProps) {
  const { t: td, i18n } = useTranslation("distill");
  const { t: tForge } = useTranslation("distillForge");
  const isZh = (i18n.resolvedLanguage ?? i18n.language ?? "").toLowerCase().startsWith("zh");

  const methodOptions = React.useMemo(
    () => (allowExtract ? [...CORE_FORGE_METHODS, EXTRACT_FORGE_METHOD] : CORE_FORGE_METHODS),
    [allowExtract],
  );

  const [scope, setScope] = React.useState<EditorForgeScope>("style");
  const [selectedBlockIds, setSelectedBlockIds] = React.useState<string[]>([]);
  const [method, setMethod] = React.useState<ForgeMethod>("blend");
  const [targetMode, setTargetMode] = React.useState<TargetDeliveryMode>("new");
  const [targetSessionId, setTargetSessionId] = React.useState<string>("");
  const [methodSessions, setMethodSessions] = React.useState<ForgeSummary[]>([]);
  const [sessionsLoading, setSessionsLoading] = React.useState(false);
  const [sessionsError, setSessionsError] = React.useState<string | null>(null);
  const [sessionsReloadTick, setSessionsReloadTick] = React.useState(0);
  const [submitting, setSubmitting] = React.useState(false);
  const [refreshingGen, setRefreshingGen] = React.useState(false);
  const [errorText, setErrorText] = React.useState<string | null>(null);
  const [restoreGenStale, setRestoreGenStale] = React.useState(false);
  const [unsupportedForge, setUnsupportedForge] = React.useState(false);
  const [lostOp, setLostOp] = React.useState<PendingForgeDeliveryOperation | null>(null);

  const mountedRef = React.useRef(true);
  const openRef = React.useRef(open);
  openRef.current = open;
  const submittingRef = React.useRef(false);
  const boundRestoreGenRef = React.useRef<string | null>(null);
  const loginEpoch = React.useRef(getForgeWriteEpoch());
  const restoreGenPromiseRef = React.useRef<Promise<string | null> | null>(null);
  const pendingOpRef = React.useRef<PendingForgeDeliveryOperation | null>(null);

  const isMultiSourceMethod = MULTI_SOURCE_METHODS.has(method);

  React.useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  // Initialize local selection state when opening the panel.
  // Never creates any record or sends any model request on open/toggle/switch.
  React.useEffect(() => {
    if (!open) return;

    const validBlockIds = new Set(
      blocks.filter((b) => b.enabled && b.content.trim().length > 0).map((b) => b.id),
    );
    const hasSpans = capturedSelectionSpans.length > 0;
    const nextScope: EditorForgeScope =
      initialScope === "selection" && !hasSpans ? "style" : initialScope;

    setScope(nextScope);
    setSelectedBlockIds(initialBlockIds.filter((id) => validBlockIds.has(id)));
    setMethod("blend");
    setTargetMode("new");
    setTargetSessionId("");
    setErrorText(null);
    setRestoreGenStale(false);
    setUnsupportedForge(false);
    setLostOp(null);
    pendingOpRef.current = null;
    boundRestoreGenRef.current = null;
    // Intentionally initialize only when opening the sheet.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open]);

  // Fetch existing live sessions & current restoreGeneration whenever open or method changes.
  // Surfaces load errors explicitly instead of hiding existing sessions as an empty list.
  React.useEffect(() => {
    if (!open) return;
    const controller = new AbortController();
    setSessionsLoading(true);
    setSessionsError(null);

    const fetchPromise = forgeApi.clientContext({ signal: controller.signal })
      .catch((err) => {
        if (isForgeCapabilityUnsupportedError(err, true) && !getBoundForgeInstanceId()) return null;
        throw err;
      })
      .then(async (context) => {
        if (controller.signal.aborted || loginEpoch.current !== getForgeWriteEpoch()) return null;
        if (getBoundForgeInstanceId() && context?.storageScopeId !== getBoundForgeInstanceId()) {
          setSessionsLoading(false);
          setSessionsError(tForge("errors.forge_instance_changed"));
          return null;
        }
        if (context) bindForgeClientScope(context.storageScopeId, context.restoreGeneration);
        const list = await forgeApi.library({ method, deleted: false }, { signal: controller.signal });
        if (controller.signal.aborted) return null;
        if (context && list.restoreGeneration !== context.restoreGeneration) {
          setSessionsLoading(false);
          setRestoreGenStale(true);
          return null;
        }
        return list;
      })
      .then((lib) => {
        if (!lib || controller.signal.aborted || !mountedRef.current || !openRef.current) return null;
        boundRestoreGenRef.current = lib.restoreGeneration;
        setMethodSessions(lib.sessions);
        setTargetSessionId((prev) => {
          if (prev && lib.sessions.some((s) => s.id === prev)) return prev;
          return lib.sessions[0]?.id ?? "";
        });
        setTargetMode((prev) => {
          if (lib.sessions.length === 0) return "new";
          if (MULTI_SOURCE_METHODS.has(method) && prev === "replace") return "append";
          if (!MULTI_SOURCE_METHODS.has(method) && (prev === "append" || prev === "replace_primary")) {
            return "replace";
          }
          return prev;
        });
        setSessionsLoading(false);
        return lib.restoreGeneration;
      })
      .catch((err) => {
        if (controller.signal.aborted || !mountedRef.current || !openRef.current) return null;
        setSessionsLoading(false);
        setMethodSessions([]);
        if (isForgeUnsupportedError(err)) {
          setUnsupportedForge(true);
          return null;
        }
        setSessionsError(formatForgeError(err, tForge));
        return null;
      });
    restoreGenPromiseRef.current = fetchPromise;

    return () => {
      controller.abort();
      if (restoreGenPromiseRef.current === fetchPromise) {
        restoreGenPromiseRef.current = null;
      }
    };
  }, [method, open, sessionsReloadTick, tForge]);

  const enabledNonEmptyBlocks = React.useMemo(
    () => blocks.filter((b) => b.enabled && b.content.trim().length > 0),
    [blocks],
  );
  const disabledBlocksCount = React.useMemo(
    () => blocks.filter((b) => !b.enabled).length,
    [blocks],
  );
  const hasSelectionSpans = capturedSelectionSpans.length > 0;

  const selectedEnabledBlocksCount = React.useMemo(() => {
    const valid = new Set(enabledNonEmptyBlocks.map((b) => b.id));
    return selectedBlockIds.filter((id) => valid.has(id)).length;
  }, [enabledNonEmptyBlocks, selectedBlockIds]);

  const hasValidLocalMaterial = React.useMemo(() => {
    if (scope === "style") return enabledNonEmptyBlocks.length > 0;
    if (scope === "blocks") return selectedEnabledBlocksCount > 0;
    return hasSelectionSpans;
  }, [enabledNonEmptyBlocks.length, hasSelectionSpans, scope, selectedEnabledBlocksCount]);

  const scopeOptions = React.useMemo(() => {
    const list: Array<{ value: EditorForgeScope; label: string }> = [
      { value: "style", label: tx(isZh, "整份文风", "Whole style") },
      { value: "blocks", label: tx(isZh, "指定类块", "Blocks") },
    ];
    if (hasSelectionSpans) {
      list.push({ value: "selection", label: tx(isZh, "当前选段", "Selection") });
    }
    return list;
  }, [hasSelectionSpans, isZh]);

  const toggleBlock = React.useCallback((blockId: string) => {
    setErrorText(null);
    setSelectedBlockIds((prev) =>
      prev.includes(blockId) ? prev.filter((id) => id !== blockId) : [...prev, blockId],
    );
  }, []);

  const ensureRestoreGeneration = React.useCallback(async (targetMethod: ForgeMethod): Promise<string | null> => {
    if (boundRestoreGenRef.current !== null) {
      return boundRestoreGenRef.current;
    }
    if (restoreGenPromiseRef.current) {
      const awaited = await restoreGenPromiseRef.current;
      if (awaited !== null) {
        boundRestoreGenRef.current = awaited;
        return awaited;
      }
      if (boundRestoreGenRef.current !== null) {
        return boundRestoreGenRef.current;
      }
    }
    const lib = await forgeApi.library({ method: targetMethod, deleted: false });
    boundRestoreGenRef.current = lib.restoreGeneration;
    return lib.restoreGeneration;
  }, []);

  const executeDeliveryWithOp = React.useCallback(
    async (op: PendingForgeDeliveryOperation) => {
      if (getForgeWriteEpoch() !== loginEpoch.current || !mountedRef.current || !openRef.current) return;
      try {
        const receipt = op.targetSessionId
          ? await forgeApi.mutate(op.targetSessionId, "draft", {
              operationId: op.operationId,
              restoreGeneration: op.restoreGeneration,
              baseRevision: op.baseRevision,
              draft: op.draft,
            })
          : await forgeApi.create({
              operationId: op.operationId,
              restoreGeneration: op.restoreGeneration,
              method: op.method,
              draft: op.draft,
            });
        if (!mountedRef.current || !openRef.current) return;
        pendingOpRef.current = null;
        setLostOp(null);
        setErrorText(null);
        if (receipt.replayed) {
          toast.info(tForge("run.replayedNotice"));
        }
        onSessionCreated(op.method, receipt.sessionId || op.targetSessionId || "");
      } catch (err) {
        if (!mountedRef.current || !openRef.current) return;
        if (isForgeUnsupportedError(err)) {
          pendingOpRef.current = null;
          setLostOp(null);
          setUnsupportedForge(true);
          return;
        }
        if (isForgeRestoreGenerationError(err)) {
          pendingOpRef.current = null;
          setLostOp(null);
          setRestoreGenStale(true);
          setErrorText(formatForgeError(err, tForge));
          return;
        }
        if (isNetworkTransportError(err)) {
          // Response may have dropped after server accepted: probe exact operationId first.
          try {
            const recovered = await forgeApi.operation(op.operationId, op.restoreGeneration);
            if (!mountedRef.current || !openRef.current) return;
            if (recovered?.sessionId) {
              pendingOpRef.current = null;
              setLostOp(null);
              setErrorText(null);
              toast.success(tForge("run.opFoundToast"));
              onSessionCreated(op.method, recovered.sessionId);
              return;
            }
          } catch (recErr) {
            if (!mountedRef.current || !openRef.current) return;
            if (isForgeRestoreGenerationError(recErr)) {
              pendingOpRef.current = null;
              setLostOp(null);
              setRestoreGenStale(true);
              setErrorText(formatForgeError(recErr, tForge));
              return;
            }
          }
          setLostOp(op);
          setErrorText(
            tx(
              isZh,
              "可能已发出，但连接中断了。请先查回结果。",
              "The request may have been sent before the connection dropped. Check the status before starting a new request.",
            ),
          );
          return;
        }
        if (extractForgeErrorCode(err) === "operation_conflict") {
          pendingOpRef.current = null;
          setLostOp(null);
        }
        setErrorText(formatForgeError(err, tForge));
      }
    },
    [isZh, onSessionCreated, tForge],
  );

  const handleSubmit = React.useCallback(async () => {
    if (submittingRef.current || unsupportedForge || restoreGenStale || getForgeWriteEpoch() !== loginEpoch.current) return;
    if (sessionsLoading || sessionsError || lostOp) {
      setErrorText(lostOp ? tForge("run.opLostDesc") : sessionsError ?? tForge("history.loadingContent"));
      return;
    }
    if (hasActiveConflict) {
      onOpenChange(false);
      onOpenConflict();
      return;
    }
    if (!hasValidLocalMaterial) {
      setErrorText(
        tx(
          isZh,
          "当前所选范围没有可送去炼的已启用内容，请先调整选择。",
          "No enabled non-empty content in the chosen scope.",
        ),
      );
      return;
    }
    if (targetMode !== "new" && !targetSessionId) {
      setErrorText(
        tx(isZh, "请先选择要送入的已有炼制记录。", "Choose an existing Forge session first."),
      );
      return;
    }

    submittingRef.current = true;
    setSubmitting(true);
    setErrorText(null);
    try {
      const prepared = await onPrepareSource(scope, selectedBlockIds, capturedSelectionSpans);
      if (!mountedRef.current || !openRef.current) return;
      if (!prepared.ok) {
        if (prepared.reason === "conflict") {
          onOpenChange(false);
          onOpenConflict();
          return;
        }
        if (prepared.message) {
          setErrorText(prepared.message);
        }
        return;
      }

      if (prepared.material.blockIdMap && prepared.material.blockIdMap.size > 0) {
        const idMap = prepared.material.blockIdMap;
        setSelectedBlockIds((prev) => prev.map((id) => idMap.get(id) ?? id));
      }

      if (targetMode !== "new") {
        let existing;
        try {
          existing = await forgeApi.get(targetSessionId);
        } catch (err) {
          if (!mountedRef.current || !openRef.current) return;
          if (isForgeUnsupportedError(err)) {
            setUnsupportedForge(true);
            return;
          }
          setErrorText(formatForgeError(err, tForge));
          return;
        }
        if (!mountedRef.current || !openRef.current) return;
        if (existing.restoreGeneration !== boundRestoreGenRef.current) {
          setRestoreGenStale(true);
          return;
        }
        if (existing.summary.activeRunId) {
          setErrorText(
            tx(
              isZh,
              "这条记录正在运行中，请等它停下来或改选新建记录。",
              "That session is currently running. Wait for it to finish or create a new session.",
            ),
          );
          return;
        }

        const prevSources = existing.draft.sources ?? [];
        const nextSources: ForgeSource[] =
          targetMode === "append"
            ? [...prevSources, prepared.material.source]
            : targetMode === "replace_primary"
              ? [prepared.material.source, ...prevSources.slice(1)]
              : [prepared.material.source];

        const nextDraft: ForgeDraft = {
          ...existing.draft,
          title: existing.draft.title || prepared.material.title,
          sources: nextSources,
        };
        const fingerprint = JSON.stringify({
          method,
          targetSessionId: existing.summary.id,
          baseRevision: existing.summary.revision,
          restoreGeneration: existing.restoreGeneration,
          draft: nextDraft,
        });
        const op: PendingForgeDeliveryOperation =
          pendingOpRef.current && pendingOpRef.current.fingerprint === fingerprint
            ? pendingOpRef.current
            : {
                operationId: createDistillOperationId(),
                fingerprint,
                restoreGeneration: existing.restoreGeneration,
                method,
                targetSessionId: existing.summary.id,
                baseRevision: existing.summary.revision,
                draft: nextDraft,
              };
        pendingOpRef.current = op;
        await executeDeliveryWithOp(op);
        return;
      }

      let activeRestoreGen: string | null;
      try {
        activeRestoreGen = await ensureRestoreGeneration(method);
      } catch (err) {
        if (!mountedRef.current || !openRef.current) return;
        if (isForgeUnsupportedError(err)) {
          setUnsupportedForge(true);
          return;
        }
        setErrorText(formatForgeError(err, tForge));
        return;
      }
      if (!mountedRef.current || !openRef.current) return;
      if (activeRestoreGen === null) {
        setErrorText(
          tx(
            isZh,
            "无法连接手机端炼丹炉，请检查连接后重试。",
            "Unable to connect to Style Forge on the phone. Check your connection and retry.",
          ),
        );
        return;
      }

      const draft = createEmptyForgeDraft({
        title: prepared.material.title,
        sources: [prepared.material.source],
      });
      if (!hasMeaningfulForgeDraft(draft) || draft.sources.length === 0) {
        setErrorText(
          tx(isZh, "材料为空，未创建新炼制记录。", "Material is empty; no session was created."),
        );
        return;
      }

      const fingerprint = JSON.stringify({
        method,
        targetSessionId: null,
        restoreGeneration: activeRestoreGen,
        draft,
      });
      const op: PendingForgeDeliveryOperation =
        pendingOpRef.current && pendingOpRef.current.fingerprint === fingerprint
          ? pendingOpRef.current
          : {
              operationId: createDistillOperationId(),
              fingerprint,
              restoreGeneration: activeRestoreGen,
              method,
              targetSessionId: null,
              draft,
            };
      pendingOpRef.current = op;

      await executeDeliveryWithOp(op);
    } finally {
      submittingRef.current = false;
      if (mountedRef.current) {
        setSubmitting(false);
      }
    }
  }, [
    capturedSelectionSpans,
    lostOp,
    sessionsError,
    sessionsLoading,
    ensureRestoreGeneration,
    executeDeliveryWithOp,
    hasActiveConflict,
    hasValidLocalMaterial,
    isZh,
    method,
    onOpenChange,
    onOpenConflict,
    onPrepareSource,
    restoreGenStale,
    scope,
    selectedBlockIds,
    tForge,
    targetMode,
    targetSessionId,
    unsupportedForge,
  ]);

  const handleCheckLostOperation = React.useCallback(async () => {
    if (!lostOp || submittingRef.current) return;
    submittingRef.current = true;
    setSubmitting(true);
    setErrorText(null);
    try {
      const recovered = await forgeApi.operation(lostOp.operationId, lostOp.restoreGeneration);
      if (!mountedRef.current || !openRef.current) return;
      if (recovered?.sessionId) {
        pendingOpRef.current = null;
        setLostOp(null);
        toast.success(tForge("run.opFoundToast"));
        onSessionCreated(lostOp.method, recovered.sessionId);
      } else {
        setErrorText(
          tx(
            isZh,
            "还没查到回执，请稍后再查。",
            "No receipt found yet. Check again shortly.",
          ),
        );
      }
    } catch (err) {
      if (!mountedRef.current || !openRef.current) return;
      if (isForgeRestoreGenerationError(err)) {
        pendingOpRef.current = null;
        setLostOp(null);
        setRestoreGenStale(true);
      }
      setErrorText(formatForgeError(err, tForge));
    } finally {
      submittingRef.current = false;
      if (mountedRef.current) setSubmitting(false);
    }
  }, [isZh, lostOp, onSessionCreated, tForge]);

  const handleRefreshGeneration = React.useCallback(async () => {
    if (refreshingGen || submittingRef.current) return;
    setRefreshingGen(true);
    setErrorText(null);
    try {
      const lib = await forgeApi.library({ method, deleted: false });
      await onRefreshStyle();
      if (!mountedRef.current || !openRef.current) return;
      boundRestoreGenRef.current = lib.restoreGeneration;
      pendingOpRef.current = null;
      setLostOp(null);
      setRestoreGenStale(false);
      setUnsupportedForge(false);
    } catch (err) {
      if (!mountedRef.current || !openRef.current) return;
      if (isForgeUnsupportedError(err)) {
        setUnsupportedForge(true);
      } else {
        setErrorText(formatForgeError(err, tForge));
      }
    } finally {
      if (mountedRef.current) setRefreshingGen(false);
    }
  }, [method, onRefreshStyle, refreshingGen, tForge]);

  const selectionPreviewText = React.useMemo(
    () => capturedSelectionSpans.map((s) => s.quote).join(" … "),
    [capturedSelectionSpans],
  );
  const selectionTotalChars = React.useMemo(
    () => capturedSelectionSpans.reduce((acc, s) => acc + s.quote.length, 0),
    [capturedSelectionSpans],
  );

  const deliveryOptions = React.useMemo<Array<{ value: TargetDeliveryMode; label: string }>>(() => {
    if (methodSessions.length === 0) {
      return [{ value: "new", label: tx(isZh, "新建记录", "New session") }];
    }
    if (isMultiSourceMethod) {
      return [
        { value: "new", label: tx(isZh, "新建记录", "New session") },
        { value: "append", label: tx(isZh, "追加进已有记录", "Append") },
        { value: "replace_primary", label: tx(isZh, "设为已有记录主稿", "Set primary") },
      ];
    }
    return [
      { value: "new", label: tx(isZh, "新建记录", "New session") },
      { value: "replace", label: tx(isZh, "替换已有记录材料", "Replace material") },
    ];
  }, [isMultiSourceMethod, isZh, methodSessions.length]);

  const submitBlockedReason = unsupportedForge
    ? tx(
        isZh,
        "当前连接的手机版本暂不支持九法炼丹炉，请先升级手机端或改用自由融合。",
        "The connected phone version does not support Style Forge sessions yet.",
      )
    : restoreGenStale
      ? tx(isZh, "数据刚恢复过，请先刷新并核对文风。", "Data was just restored. Refresh first.")
      : hasActiveConflict
        ? tx(
            isZh,
            "当前文风存在未解决的编辑冲突，请先处理冲突。",
            "Resolve the active editor conflict first.",
          )
        : !hasValidLocalMaterial
          ? tx(
              isZh,
              "请先选择至少一个已启用且有内容的类块。",
              "Select at least one enabled non-empty block first.",
            )
          : targetMode !== "new" && !targetSessionId
            ? tx(isZh, "请先选择要送入的已有记录。", "Choose a target session first.")
            : null;

  const submitLabel = submitting
    ? tx(isZh, "正在核对并送去炼…", "Saving & sending…")
    : targetMode === "new"
      ? tx(
          isZh,
          `新建「${forgeMethodName(method, true)}」记录`,
          `Create ${forgeMethodName(method, false)} session`,
        )
      : targetMode === "append"
        ? tx(
            isZh,
            `追加进「${forgeMethodName(method, true)}」`,
            `Append to ${forgeMethodName(method, false)}`,
          )
        : targetMode === "replace_primary"
          ? tx(
              isZh,
              `设为「${forgeMethodName(method, true)}」主稿`,
              `Set primary in ${forgeMethodName(method, false)}`,
            )
          : tx(
              isZh,
              `替换「${forgeMethodName(method, true)}」材料`,
              `Replace in ${forgeMethodName(method, false)}`,
            );

  return (
    <DistillSideSheet
      open={open}
      onOpenChange={(next) => {
        if (!submitting) onOpenChange(next);
      }}
      size="md"
      dismissDisabled={submitting}
      title={
        <>
          <FurnaceGlyph className="size-4 text-primary" />
          <span>{tx(isZh, "送去炼", "Send to Forge")}</span>
        </>
      }
      description={tx(
        isZh,
        "带稿送入所选炼法，可新建记录或送进已有记录，不会自动调用模型。",
        "Send the selected material into a new or existing Forge session without automatically running a model.",
      )}
      footer={
        <>
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={submitting}
            className={TOUCH_BTN_CLASS}
            onClick={() => onOpenChange(false)}
          >
            {tx(isZh, "取消", "Cancel")}
          </Button>
          <BlockedActionButton
            type="button"
            size="sm"
            busy={submitting}
            blockedReason={submitBlockedReason}
            onBlocked={
              hasActiveConflict
                ? () => {
                    onOpenChange(false);
                    onOpenConflict();
                  }
                : undefined
            }
            onClick={() => void handleSubmit()}
          >
            {submitting ? (
              <Loader2 className="size-3.5 motion-safe:animate-spin" />
            ) : (
              <FurnaceGlyph className="size-3.5" />
            )}
            <span>{submitLabel}</span>
          </BlockedActionButton>
        </>
      }
    >
        <div className="space-y-3 text-xs">
          {/* Active editor conflict guard */}
          {hasActiveConflict && (
            <div
              role="alert"
              className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-amber-500/50 bg-amber-500/10 px-3 py-2 text-amber-900 dark:text-amber-200"
            >
              <span className="flex items-center gap-1.5">
                <AlertTriangle className="size-3.5 shrink-0" />
                <span>
                  {tx(
                    isZh,
                    "当前文风存在未解决的编辑冲突，请先处理后再送去炼，以免误读旧稿。",
                    "Resolve the active editor conflict first so your local edits are not skipped.",
                  )}
                </span>
              </span>
              <Button
                type="button"
                variant="outline"
                size="xs"
                onClick={() => {
                  onOpenChange(false);
                  onOpenConflict();
                }}
              >
                {td("editor.conflictTitle")}
              </Button>
            </div>
          )}

          {/* Unsupported legacy host notice */}
          {unsupportedForge && (
            <div
              role="alert"
              className="rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-amber-900 dark:text-amber-200"
            >
              {tx(
                isZh,
                "当前连接的手机版本暂不支持九法炼丹炉接口；请继续使用工具栏中的「加入自由融合」。",
                "The connected phone version does not support Style Forge sessions yet. Please continue using Add to Free Blend.",
              )}
            </div>
          )}

          {/* Scope selector */}
          <div className="space-y-1.5">
            <div className="flex flex-wrap items-center justify-between gap-1.5">
              <span className="font-medium text-foreground">
                {tx(isZh, "带入范围", "Material scope")}
              </span>
              {styleName.trim() && (
                <span className="max-w-[60%] truncate text-[11px] text-muted-foreground">
                  {styleName.trim()}
                </span>
              )}
            </div>

            <DistillSegmented
              value={scope}
              onChange={(next) => {
                setScope(next);
                setErrorText(null);
              }}
              options={scopeOptions}
            />

            {scope === "style" && (
              <div className="rounded-md border bg-muted/25 px-2.5 py-2 text-muted-foreground">
                <div className="flex flex-wrap items-center justify-between gap-1">
                  <span>
                    {tx(
                      isZh,
                      `将带入全部已启用且非空的类块（${enabledNonEmptyBlocks.length} 块）`,
                      `All enabled non-empty blocks (${enabledNonEmptyBlocks.length})`,
                    )}
                  </span>
                  {disabledBlocksCount > 0 && (
                    <Badge variant="outline" className="text-[10px]">
                      {tx(
                        isZh,
                        `跳过 ${disabledBlocksCount} 个已停用块`,
                        `${disabledBlocksCount} disabled skipped`,
                      )}
                    </Badge>
                  )}
                </div>
              </div>
            )}

            {scope === "blocks" && (
              <div className="max-h-40 space-y-1 overflow-y-auto rounded-md border bg-muted/20 p-1.5">
                {blocks.map((block) => {
                  const displayTitle = resolveBlockDisplayTitle(block, td);
                  const selectable = block.enabled && block.content.trim().length > 0;
                  const checked = selectable && selectedBlockIds.includes(block.id);
                  return (
                    <label
                      key={block.id}
                      className={cn(
                        "flex items-center justify-between gap-2 rounded px-2 py-1.5",
                        selectable
                          ? "cursor-pointer hover:bg-muted/50"
                          : "cursor-not-allowed opacity-55",
                      )}
                    >
                      <span className="flex min-w-0 flex-1 items-center gap-2">
                        <Checkbox
                          checked={checked}
                          disabled={!selectable || submitting}
                          onCheckedChange={() => {
                            if (selectable) toggleBlock(block.id);
                          }}
                        />
                        <span className="truncate font-medium text-foreground">{displayTitle}</span>
                      </span>
                      <span className="shrink-0 text-[11px] text-muted-foreground">
                        {!block.enabled
                          ? tx(isZh, "已停用", "Disabled")
                          : block.content.trim().length === 0
                            ? tx(isZh, "空", "Empty")
                            : tx(isZh, `${block.content.length} 字`, `${block.content.length} ch`)}
                      </span>
                    </label>
                  );
                })}
              </div>
            )}

            {scope === "selection" && hasSelectionSpans && (
              <div className="space-y-1 rounded-md border bg-muted/25 px-2.5 py-2">
                <div className="flex items-center justify-between gap-2 text-[11px] text-muted-foreground">
                  <span>
                    {tx(
                      isZh,
                      `已框选 ${capturedSelectionSpans.length} 处片段`,
                      `${capturedSelectionSpans.length} selected span(s)`,
                    )}
                  </span>
                  <span>
                    {tx(isZh, `${selectionTotalChars} 字`, `${selectionTotalChars} chars`)}
                  </span>
                </div>
                <p className="line-clamp-3 break-words text-foreground/90">
                  {selectionPreviewText}
                </p>
              </div>
            )}
          </div>

          {/* Applicable Forge method selector */}
          <div className="space-y-1.5">
            <span className="font-medium text-foreground">
              {tx(isZh, "目标炼法", "Target Forge method")}
            </span>
            <div
              role="radiogroup"
              aria-label={tx(isZh, "选择目标炼法", "Choose target Forge method")}
              className="grid grid-cols-2 gap-1.5 sm:grid-cols-3"
            >
              {methodOptions.map((item) => {
                const selected = method === item.id;
                return (
                  <button
                    key={item.id}
                    type="button"
                    role="radio"
                    aria-checked={selected}
                    disabled={submitting}
                    onClick={() => {
                      setMethod(item.id);
                      setErrorText(null);
                    }}
                    className={cn(
                      "flex flex-col items-start gap-0.5 rounded-lg border px-2.5 py-2 text-left transition-colors",
                      selected
                        ? "border-primary bg-primary/10 text-foreground"
                        : "border-border bg-card/60 text-foreground hover:bg-muted/50",
                    )}
                  >
                    <span className="flex w-full items-center justify-between gap-1 text-xs font-semibold">
                      <span className="truncate">{forgeMethodName(item.id, isZh)}</span>
                      {selected && <Check className="size-3.5 shrink-0 text-primary" />}
                    </span>
                    <span className="line-clamp-1 text-[11px] text-muted-foreground">
                      {tx(isZh, item.zhHint, item.enHint)}
                    </span>
                  </button>
                );
              })}
            </div>
          </div>

          {/* Delivery mode: new vs append / replace existing session */}
          {!unsupportedForge && (
            <div className="space-y-2 rounded-lg border bg-muted/20 p-2.5">
              <div className="flex items-center justify-between gap-2">
                <span className="font-medium text-foreground">
                  {tx(isZh, "放入方式", "Target session")}
                </span>
                {sessionsLoading && (
                  <span className="inline-flex items-center gap-1 text-[11px] text-muted-foreground">
                    <Loader2 className="size-3 motion-safe:animate-spin" />
                    <span>{tx(isZh, "读取已有记录…", "Loading sessions…")}</span>
                  </span>
                )}
              </div>

              {sessionsError ? (
                <div
                  role="alert"
                  className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-destructive/30 bg-destructive/5 px-2.5 py-1.5 text-destructive"
                >
                  <span className="min-w-0 flex-1 break-words">{sessionsError}</span>
                  <Button
                    type="button"
                    variant="outline"
                    size="xs"
                    onClick={() => setSessionsReloadTick((n) => n + 1)}
                  >
                    <RefreshCw className="size-3" />
                    <span>{tx(isZh, "重试", "Retry")}</span>
                  </Button>
                </div>
              ) : (
                <>
                  <DistillSegmented
                    value={targetMode}
                    onChange={(next) => {
                      setTargetMode(next);
                      setErrorText(null);
                    }}
                    options={deliveryOptions}
                  />
                  {targetMode !== "new" && methodSessions.length > 0 && (
                    <select
                      aria-label={tx(isZh, "选择已有炼制记录", "Choose existing session")}
                      value={targetSessionId}
                      disabled={submitting}
                      onChange={(event) => {
                        setTargetSessionId(event.target.value);
                        setErrorText(null);
                      }}
                      className="h-10 w-full rounded-md border bg-background px-2.5 text-xs text-foreground sm:h-9"
                    >
                      {methodSessions.map((session) => (
                        <option key={session.id} value={session.id}>
                          {session.title?.trim() ||
                            tx(
                              isZh,
                              `未命名${forgeMethodName(method, true)}`,
                              `Untitled ${forgeMethodName(method, false)}`,
                            )}
                          {session.activeRunId
                            ? tx(isZh, "（运行中）", " (running)")
                            : ""}
                        </option>
                      ))}
                    </select>
                  )}
                </>
              )}
            </div>
          )}

          {hasUnsavedChanges && !hasActiveConflict && (
            <p className="text-[11px] text-muted-foreground">
              {tx(
                isZh,
                "点击确认后会先保存当前未落盘改动并核对最新版本，再送入所选炼法。",
                "Confirming will save your pending edits and verify the latest revision first.",
              )}
            </p>
          )}

          {/* Error & restore-generation recovery */}
          {errorText && (
            <div
              role="alert"
              className="space-y-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-destructive"
            >
              <p className="break-words">{errorText}</p>
              {restoreGenStale && (
                <div className="flex flex-wrap gap-1.5">
                  <Button
                    type="button"
                    variant="outline"
                    size="xs"
                    disabled={refreshingGen}
                    onClick={() => void handleRefreshGeneration()}
                  >
                    {refreshingGen ? (
                      <Loader2 className="size-3 motion-safe:animate-spin" />
                    ) : (
                      <RefreshCw className="size-3" />
                    )}
                    <span>{tx(isZh, "刷新并核对文风", "Refresh & check style")}</span>
                  </Button>
                </div>
              )}
            </div>
          )}

          {/* Unconfirmed dropped-response recovery (preserved across scope/method toggles) */}
          {lostOp && !restoreGenStale && (
            <div
              role="alert"
              className="space-y-2 rounded-lg border border-amber-500/50 bg-amber-500/10 px-3 py-2 text-amber-900 dark:text-amber-200"
            >
              <p className="break-words">
                {tx(
                  isZh,
                  `上次送入「${forgeMethodName(lostOp.method, true)}」可能已发出但回包中断，请先查回结果，避免重复建档。`,
                  `The previous send to ${forgeMethodName(lostOp.method, false)} may have been received before the connection dropped. Check the status before starting a new request.`,
                )}
              </p>
              <div className="flex flex-wrap gap-1.5">
                <Button
                  type="button"
                  variant="outline"
                  size="xs"
                  disabled={submitting}
                  onClick={() => void handleCheckLostOperation()}
                >
                  {tx(isZh, "查回结果", "Check status")}
                </Button>
                <Button
                  type="button"
                  variant="ghost"
                  size="xs"
                  disabled={submitting}
                  onClick={() => setLostOp(null)}
                >
                  {tx(isZh, "忽略", "Dismiss")}
                </Button>
              </div>
            </div>
          )}
        </div>
    </DistillSideSheet>
  );
}
