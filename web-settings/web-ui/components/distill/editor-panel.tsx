import * as React from "react";
import { useSearchParams } from "react-router";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  Check,
  CheckCircle2,
  Copy,
  CopyPlus,
  Flame,
  FlaskConical,
  History,
  Loader2,
  MoreHorizontal,
  Redo2,
  RefreshCw,
  Save,
  Sparkles,
  Undo2,
  XCircle,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { PublicationConflictsBanner, useDistillPublication } from "./publication";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { Input } from "~/components/ui/input";
import { panelSession, setPanelDraft, usePanelDraft } from "~/hooks/use-panel-draft";
import { copyTextToClipboard } from "~/lib/clipboard";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
import { SettingsField } from "@overlay/components/settings/settings-ui";
import {
  createDistillOperationId,
  distillApi,
  isDistillJobActive,
} from "@overlay/lib/distill";
import { formatStylePlainText } from "@overlay/lib/distill-library";
import {
  clearDistillLocalDraft,
  DISTILL_QUERY_KEYS,
  readDistillLocalDraft,
  useBeforeUnloadGuard,
  writeDistillLocalDraft,
} from "@overlay/lib/distill-state";
import {
  DISTILL_BUILTIN_BLOCK_KEYS,
  type DistillBlock,
  type DistillCandidate,
  type DistillEditorPaneProps,
  type DistillMetadataPatch,
  type DistillStyleDetail,
  type DistillTemplate,
} from "@overlay/lib/distill-types";
import { createId } from "@overlay/lib/id";
import {
  acceptMonotonicAdjustmentWork,
  distillAdjustApi,
  isAdjustmentWorkActive,
  type DistillAdjustmentWork,
} from "@overlay/lib/distill-adjust";
import type {
  DistillCandidateScopeMode,
} from "@overlay/lib/distill-types";
import { snapUtf16Boundary, type FurnaceInput } from "@overlay/lib/distill-furnace";
import {
  FORGE_QUERY_KEYS,
  writeLastDistillSurface,
  type ForgeMethod,
  type ForgeSource,
  type ForgeSpan,
} from "@overlay/lib/distill-session";
import { DistillAdjustBanner, DistillAdjustDialog } from "./adjust-dialog";
import { DistillCandidatePanel } from "./candidate-panel";
import { DistillBlocksEditor } from "./editor-blocks";
import {
  DistillEditorForgeDialog,
  buildEditorForgeTitle,
  extractSelectionForgeSpans,
  type EditorForgePrepareResult,
  type EditorForgeScope,
} from "./editor-forge-dialog";
import {
  DistillEditHistory,
  blocksEqual,
  buildRevisionConflictState,
  buildStyleBlockPatches,
  computeThreeWayBlockMerge,
  extractRevisionConflictDetails,
  extractStyleAlreadyExistsDetails,
  normalizePartialConflict,
  reconcileNewDraftBlocksOntoExisting,
  type DistillBlockSelection,
  type DistillEditorConflictState,
  type DistillFlushOutcome,
  type DistillPartialConflictResult,
  type DistillRevisionConflictContext,
  type DistillRevisionConflictDetails,
} from "./editor-buffer";
import { DistillWholeEditor } from "./editor-codemirror";
import { DistillConflictDialog } from "./editor-conflict";
import {
  BlockedActionButton,
  DistillSegmented,
  FurnaceGlyph,
  PRIMARY_BTN_CLASS,
  TOUCH_BTN_CLASS,
  TOUCH_ICON_CLASS,
} from "./library-surface";
import { DistillVersionPanel } from "./version-panel";

type EditorViewMode = "whole" | "blocks";
type SaveStatus = "idle" | "dirty" | "saving" | "saved" | "error" | "conflict";

interface PersistedEditorDraft {
  styleId: string | null;
  draftId?: string | null;
  baseRevision: number;
  baseBlocks: DistillBlock[];
  draftBlocks: DistillBlock[];
  name: string;
  viewMode: EditorViewMode;
  selection: DistillBlockSelection | null;
}

interface ServerBaseline {
  styleId: string | null;
  revision: number;
  name: string;
  blocks: DistillBlock[];
  hasServerBlocks: boolean;
}

function remapSelectionBlockIds(
  selection: DistillBlockSelection | null,
  idMap: ReadonlyMap<string, string>,
): DistillBlockSelection | null {
  if (!selection || idMap.size === 0) return selection;
  const anchorId = idMap.get(selection.anchor.blockId) ?? selection.anchor.blockId;
  const focusId = idMap.get(selection.focus.blockId) ?? selection.focus.blockId;
  if (anchorId === selection.anchor.blockId && focusId === selection.focus.blockId) {
    return selection;
  }
  return {
    anchor: { ...selection.anchor, blockId: anchorId },
    focus: { ...selection.focus, blockId: focusId },
  };
}

function matchesPersistedSession(
  draft: PersistedEditorDraft | undefined,
  styleId: string | null,
  effectiveDraftId: string | null,
): draft is PersistedEditorDraft {
  if (!draft || draft.draftBlocks.length === 0) return false;
  if (styleId !== null && draft.styleId === styleId) return true;
  if (effectiveDraftId !== null && draft.draftId === effectiveDraftId) return true;
  if (styleId === null && effectiveDraftId === null && draft.styleId === null && !draft.draftId) {
    return true;
  }
  return false;
}

const AUTOSAVE_DEBOUNCE_MS = 750;

function createInitialBlocks(
  style: DistillStyleDetail | null,
  templates: readonly DistillTemplate[],
  t: (key: string) => string,
): DistillBlock[] {
  if (style && style.blocks.length > 0) {
    return style.blocks;
  }

  const now = Date.now();
  const template =
    style?.templateSnapshot ??
    (style?.templateId ? templates.find((item) => item.id === style.templateId) : undefined) ??
    templates.find((item) => item.builtIn && item.tier === "brief") ??
    templates[0];

  if (template && template.blocks.length > 0) {
    return template.blocks.map((block, index) => ({
      id: createId(),
      key: block.key ?? null,
      title: block.title,
      enabled: block.enabled,
      content: "",
      orderIndex: index,
      formatOverride: block.formatOverride ?? null,
      revision: 1,
      updatedAt: now,
    }));
  }

  return DISTILL_BUILTIN_BLOCK_KEYS.map((key, index) => ({
    id: createId(),
    key,
    title: t(`blocks.${key}`),
    enabled: true,
    content: "",
    orderIndex: index,
    revision: 1,
    updatedAt: now,
  }));
}

function hasMeaningfulDraft(name: string, blocks: readonly DistillBlock[]): boolean {
  if (name.trim().length > 0) return true;
  return blocks.some((block) => block.content.trim().length > 0);
}

function remapDraftBlocksOntoCreated(
  createdBlocks: readonly DistillBlock[],
  sentBlocks: readonly DistillBlock[],
  liveBlocks: readonly DistillBlock[],
): { blocks: DistillBlock[]; idMap: Map<string, string> } {
  const sentIdToCreatedId = new Map<string, string>();
  for (let i = 0; i < Math.min(sentBlocks.length, createdBlocks.length); i += 1) {
    sentIdToCreatedId.set(sentBlocks[i].id, createdBlocks[i].id);
  }
  if (blocksEqual(sentBlocks, liveBlocks)) {
    return { blocks: createdBlocks.slice(), idMap: sentIdToCreatedId };
  }
  const createdById = new Map(createdBlocks.map((b) => [b.id, b]));
  const blocks = liveBlocks.map((live, idx) => {
    const mappedId = sentIdToCreatedId.get(live.id) ?? live.id;
    const serverBlock = createdById.get(mappedId);
    return serverBlock
      ? { ...serverBlock, ...live, id: mappedId, orderIndex: idx }
      : { ...live, orderIndex: idx };
  });
  return { blocks, idMap: sentIdToCreatedId };
}

export function DistillEditorPanel({
  style,
  draftId,
  activeJob,
  templates,
  onStyleCreated,
  onStyleUpdated,
  onOpenSourceTab,
  onOpenTrialTab,
  onRefreshStyle,
  onAddToFurnace,
}: DistillEditorPaneProps & {
  onAddToFurnace?: (inputs: FurnaceInput[]) => Promise<void> | void;
}) {
  const { t, i18n } = useTranslation("distill");
  const { t: tf } = useTranslation("distillFurnace");
  const { publish, review } = useDistillPublication();
  const isZh = i18n.language.toLowerCase().startsWith("zh");
  const queryClient = useQueryClient();
  const [, setSearchParams] = useSearchParams();

  const styleId = style?.id ?? null;
  const normalizedDraftId = draftId && draftId.trim().length > 0 ? draftId.trim() : null;
  const effectiveDraftId = styleId ?? normalizedDraftId;
  const draftKey = effectiveDraftId ? `distill:editor:${effectiveDraftId}` : "distill:editor:new";
  const [rawPersistedDraft, setRawPersistedDraft] = usePanelDraft<PersistedEditorDraft>(draftKey, {
    persist: true,
  });
  const persistedDraft = React.useMemo(
    () => rawPersistedDraft ?? readDistillLocalDraft<PersistedEditorDraft>(draftKey),
    [draftKey, rawPersistedDraft],
  );
  const setPersistedDraft = React.useCallback(
    (next: PersistedEditorDraft | undefined) => {
      setRawPersistedDraft(next);
      writeDistillLocalDraft(draftKeyRef.current, next);
    },
    [setRawPersistedDraft],
  );

  const initialBlocksRef = React.useRef<DistillBlock[] | null>(null);
  if (initialBlocksRef.current === null) {
    initialBlocksRef.current = matchesPersistedSession(persistedDraft, styleId, effectiveDraftId)
      ? persistedDraft.draftBlocks
      : createInitialBlocks(style, templates, t);
  }

  const [viewMode, setViewMode] = React.useState<EditorViewMode>(
    () => (matchesPersistedSession(persistedDraft, styleId, effectiveDraftId) ? persistedDraft.viewMode : "whole"),
  );
  const [styleName, setStyleName] = React.useState<string>(
    () =>
      matchesPersistedSession(persistedDraft, styleId, effectiveDraftId)
        ? persistedDraft.name
        : (style?.name ?? ""),
  );
  const [blocks, setBlocks] = React.useState<DistillBlock[]>(() => initialBlocksRef.current!);
  const [selection, setSelection] = React.useState<DistillBlockSelection | null>(
    () =>
      matchesPersistedSession(persistedDraft, styleId, effectiveDraftId)
        ? persistedDraft.selection
        : null,
  );
  const [selectionSyncVersion, setSelectionSyncVersion] = React.useState(0);

  const historyRef = React.useRef<DistillEditHistory>(new DistillEditHistory());
  const [historyState, setHistoryState] = React.useState({ canUndo: false, canRedo: false });

  const [saveStatus, setSaveStatus] = React.useState<SaveStatus>("idle");
  const [saveErrorText, setSaveErrorText] = React.useState<string | null>(null);
  const [conflict, setConflict] = React.useState<DistillEditorConflictState | null>(null);
  const [conflictDialogOpen, setConflictDialogOpen] = React.useState(false);
  const [conflictBusy, setConflictBusy] = React.useState(false);

  const [versionsOpen, setVersionsOpen] = React.useState(false);
  const [candidateOpen, setCandidateOpen] = React.useState(false);
  const [focusedCandidateId, setFocusedCandidateId] = React.useState<string | null>(null);
  const [adjustDialogState, setAdjustDialogState] = React.useState<{
    open: boolean;
    scopeMode: DistillCandidateScopeMode;
    targetBlockIds?: string[];
    sourceCandidate?: DistillCandidate | null;
  }>({ open: false, scopeMode: "full" });
  const [activeAdjustWork, setActiveAdjustWork] = React.useState<DistillAdjustmentWork | null>(null);
  const [dismissedAdjustWorkId, setDismissedAdjustWorkId] = React.useState<string | null>(null);
  const [finalizing, setFinalizing] = React.useState(false);
  const [dismissedPartialKey, setDismissedPartialKey] = React.useState<string | null>(null);
  const [forgeDialogState, setForgeDialogState] = React.useState<{
    open: boolean;
    initialScope: EditorForgeScope;
    initialBlockIds: string[];
    capturedSpans: ForgeSpan[];
    capturedBlocks: DistillBlock[];
  }>({
    open: false,
    initialScope: "style",
    initialBlockIds: [],
    capturedSpans: [],
    capturedBlocks: [],
  });

  const serverBaselineRef = React.useRef<ServerBaseline>({
    styleId,
    revision: style?.revision ?? 0,
    name: style?.name ?? "",
    blocks: style && style.blocks.length > 0 ? style.blocks : initialBlocksRef.current!,
    hasServerBlocks: Boolean(style && style.blocks.length > 0),
  });

  const confirmedStyleRef = React.useRef<DistillStyleDetail | null>(style);
  const trailingNewDraftNameRef = React.useRef<string | null>(null);
  const editSeqRef = React.useRef(0);
  const sessionEpochRef = React.useRef(0);
  const activeSessionIdRef = React.useRef<string | null>(effectiveDraftId);
  const draftKeyRef = React.useRef(draftKey);
  draftKeyRef.current = draftKey;
  const effectiveDraftIdRef = React.useRef<string | null>(effectiveDraftId);
  effectiveDraftIdRef.current = effectiveDraftId;

  const blocksRef = React.useRef(blocks);
  blocksRef.current = blocks;
  const styleNameRef = React.useRef(styleName);
  styleNameRef.current = styleName;
  const styleRef = React.useRef(style);
  styleRef.current = style;
  const selectionRef = React.useRef(selection);
  selectionRef.current = selection;
  const viewModeRef = React.useRef(viewMode);
  viewModeRef.current = viewMode;
  const conflictRef = React.useRef(conflict);
  conflictRef.current = conflict;
  const isComposingRef = React.useRef(false);

  const debounceTimerRef = React.useRef<ReturnType<typeof setTimeout> | null>(null);
  const inFlightSaveRef = React.useRef<Promise<DistillFlushOutcome> | null>(null);
  const pendingOpRef = React.useRef<{ id: string; fingerprint: string } | null>(null);

  const isDirtyNow = React.useCallback(
    (candidateBlocks = blocksRef.current, candidateName = styleNameRef.current): boolean => {
      const base = serverBaselineRef.current;
      if (!base.styleId) {
        return hasMeaningfulDraft(candidateName, candidateBlocks);
      }
      if (
        trailingNewDraftNameRef.current !== null &&
        trailingNewDraftNameRef.current !== base.name
      ) {
        return true;
      }
      return !blocksEqual(candidateBlocks, base.blocks);
    },
    [],
  );

  const persistDraftState = React.useCallback(
    (
      nextBlocks: DistillBlock[],
      nextName: string,
      nextViewMode: EditorViewMode,
      nextSelection: DistillBlockSelection | null,
    ) => {
      const base = serverBaselineRef.current;
      const dirty = base.styleId
        ? !blocksEqual(nextBlocks, base.blocks) ||
          (trailingNewDraftNameRef.current !== null &&
            trailingNewDraftNameRef.current !== base.name)
        : hasMeaningfulDraft(nextName, nextBlocks);
      if (!dirty) {
        setPersistedDraft(undefined);
        return;
      }
      setPersistedDraft({
        styleId: base.styleId,
        draftId: effectiveDraftIdRef.current,
        baseRevision: base.revision,
        baseBlocks: base.blocks,
        draftBlocks: nextBlocks,
        name: nextName,
        viewMode: nextViewMode,
        selection: nextSelection,
      });
    },
    [setPersistedDraft],
  );

  const clearDebounce = React.useCallback(() => {
    if (debounceTimerRef.current !== null) {
      clearTimeout(debounceTimerRef.current);
      debounceTimerRef.current = null;
    }
  }, []);

  const adoptConfirmedStyleRef = React.useCallback((incoming: DistillStyleDetail) => {
    const prev = confirmedStyleRef.current;
    if (!prev || prev.id !== incoming.id || incoming.revision >= prev.revision) {
      confirmedStyleRef.current = incoming;
    }
  }, []);

  // Reconcile when switching sessions (style/draftId), when a shared draftId promotes to a
  // server-created style, OR when an external server snapshot updates the active style.
  React.useEffect(() => {
    const incomingSessionId = effectiveDraftId;
    const incomingStyleId = style?.id ?? null;

    if (incomingSessionId !== activeSessionIdRef.current) {
      clearDebounce();
      sessionEpochRef.current += 1;
      activeSessionIdRef.current = incomingSessionId;
      pendingOpRef.current = null;
      trailingNewDraftNameRef.current = null;
      confirmedStyleRef.current = style;
      historyRef.current.clear();
      setHistoryState({ canUndo: false, canRedo: false });
      conflictRef.current = null;
      setConflict(null);
      setConflictDialogOpen(false);
      setForgeDialogState((prev) => (prev.open ? { ...prev, open: false } : prev));
      setSaveErrorText(null);

      const serverBlocks = createInitialBlocks(style, templates, t);
      serverBaselineRef.current = {
        styleId: incomingStyleId,
        revision: style?.revision ?? 0,
        name: style?.name ?? "",
        blocks: serverBlocks,
        hasServerBlocks: Boolean(style && style.blocks.length > 0),
      };

      if (matchesPersistedSession(persistedDraft, incomingStyleId, incomingSessionId)) {
        if (incomingStyleId && style && style.revision > persistedDraft.baseRevision) {
          const merged = computeThreeWayBlockMerge(
            persistedDraft.baseBlocks,
            serverBlocks,
            persistedDraft.draftBlocks,
          );
          blocksRef.current = merged.mergedBlocks;
          setBlocks(merged.mergedBlocks);
          styleNameRef.current = style.name;
          setStyleName(style.name);
          setViewMode(persistedDraft.viewMode);
          setSelection(persistedDraft.selection);
          setSelectionSyncVersion((v) => v + 1);
          if (merged.conflicts.length > 0) {
            const nextConflict: DistillEditorConflictState = {
              currentRevision: style.revision,
              currentStyle: style,
              mergedBlocks: merged.mergedBlocks,
              localDraftBlocks: persistedDraft.draftBlocks,
              mergedFields: merged.serverChangedBlockIds,
              conflicts: merged.conflicts,
            };
            conflictRef.current = nextConflict;
            setConflict(nextConflict);
            setSaveStatus("conflict");
          } else {
            setSaveStatus(blocksEqual(merged.mergedBlocks, serverBlocks) ? "idle" : "dirty");
          }
        } else {
          blocksRef.current = persistedDraft.draftBlocks;
          setBlocks(persistedDraft.draftBlocks);
          styleNameRef.current = persistedDraft.name;
          setStyleName(persistedDraft.name);
          setViewMode(persistedDraft.viewMode);
          setSelection(persistedDraft.selection);
          setSelectionSyncVersion((v) => v + 1);
          setSaveStatus(
            incomingStyleId && blocksEqual(persistedDraft.draftBlocks, serverBlocks)
              ? "idle"
              : "dirty",
          );
        }
      } else {
        blocksRef.current = serverBlocks;
        setBlocks(serverBlocks);
        styleNameRef.current = style?.name ?? "";
        setStyleName(style?.name ?? "");
        setSelection(null);
        setSelectionSyncVersion((v) => v + 1);
        setSaveStatus("idle");
      }
      return;
    }

    if (!style) return;
    adoptConfirmedStyleRef(style);
    const baseline = serverBaselineRef.current;

    // Shared draftId was created by another tab (e.g. Source tab) while this Style tab was open.
    if (baseline.styleId === null) {
      const incomingBlocks = style.blocks.length > 0 ? style.blocks : baseline.blocks;
      const hadLocalDraft = hasMeaningfulDraft(styleNameRef.current, blocksRef.current);
      if (!hadLocalDraft) {
        serverBaselineRef.current = {
          styleId: style.id,
          revision: style.revision,
          name: style.name,
          blocks: incomingBlocks,
          hasServerBlocks: style.blocks.length > 0,
        };
        blocksRef.current = incomingBlocks;
        setBlocks(incomingBlocks);
        styleNameRef.current = style.name;
        setStyleName(style.name);
        setSelectionSyncVersion((v) => v + 1);
        setSaveStatus("idle");
        return;
      }

      const reconciled = reconcileNewDraftBlocksOntoExisting(
        incomingBlocks,
        blocksRef.current,
        baseline.blocks,
      );
      const remappedSel = remapSelectionBlockIds(selectionRef.current, reconciled.idMap);
      serverBaselineRef.current = {
        styleId: style.id,
        revision: style.revision,
        name: style.name,
        blocks: incomingBlocks,
        hasServerBlocks: style.blocks.length > 0,
      };
      const localTrimmedName = styleNameRef.current.trim();
      if (localTrimmedName.length > 0 && localTrimmedName !== style.name) {
        trailingNewDraftNameRef.current = localTrimmedName;
      }
      blocksRef.current = reconciled.mergedBlocks;
      setBlocks(reconciled.mergedBlocks);
      setSelection(remappedSel);
      setSelectionSyncVersion((v) => v + 1);
      persistDraftState(
        reconciled.mergedBlocks,
        styleNameRef.current,
        viewModeRef.current,
        remappedSel,
      );
      if (reconciled.conflicts.length > 0) {
        const nextConflict: DistillEditorConflictState = {
          currentRevision: style.revision,
          currentStyle: style,
          mergedBlocks: reconciled.mergedBlocks,
          localDraftBlocks: reconciled.mergedBlocks.slice(),
          mergedFields: [],
          conflicts: reconciled.conflicts,
        };
        conflictRef.current = nextConflict;
        setConflict(nextConflict);
        setConflictDialogOpen(true);
        setSaveStatus("conflict");
      } else {
        setSaveStatus(
          blocksEqual(reconciled.mergedBlocks, incomingBlocks) &&
            trailingNewDraftNameRef.current === null
            ? "idle"
            : "dirty",
        );
      }
      return;
    }

    // Never clobber an active unresolved conflict with the same or older server revision.
    if (conflictRef.current) {
      if (style.revision <= conflictRef.current.currentRevision) {
        return;
      }
      const nextConflict = buildRevisionConflictState(
        baseline.blocks,
        style,
        blocksRef.current,
      );
      if (nextConflict) {
        conflictRef.current = nextConflict;
        setConflict(nextConflict);
      }
      return;
    }

    if (style.revision <= baseline.revision && blocksEqual(style.blocks, baseline.blocks)) {
      return;
    }

    const incomingBlocks = style.blocks.length > 0 ? style.blocks : baseline.blocks;
    const localDirty = isDirtyNow(blocksRef.current, styleNameRef.current);

    if (!localDirty) {
      serverBaselineRef.current = {
        styleId: style.id,
        revision: style.revision,
        name: style.name,
        blocks: incomingBlocks,
        hasServerBlocks: style.blocks.length > 0,
      };
      blocksRef.current = incomingBlocks;
      setBlocks(incomingBlocks);
      styleNameRef.current = style.name;
      setStyleName(style.name);
      setSelectionSyncVersion((v) => v + 1);
      setSaveStatus("idle");
      return;
    }

    if (style.revision > baseline.revision) {
      const merged = computeThreeWayBlockMerge(
        baseline.blocks,
        incomingBlocks,
        blocksRef.current,
      );
      if (merged.conflicts.length === 0) {
        serverBaselineRef.current = {
          styleId: style.id,
          revision: style.revision,
          name: style.name,
          blocks: incomingBlocks,
          hasServerBlocks: style.blocks.length > 0,
        };
        blocksRef.current = merged.mergedBlocks;
        setBlocks(merged.mergedBlocks);
        styleNameRef.current = style.name;
        setStyleName(style.name);
        persistDraftState(
          merged.mergedBlocks,
          style.name,
          viewModeRef.current,
          selectionRef.current,
        );
        if (blocksEqual(merged.mergedBlocks, incomingBlocks)) {
          setSaveStatus("saved");
        }
      } else {
        const nextConflict: DistillEditorConflictState = {
          currentRevision: style.revision,
          currentStyle: style,
          mergedBlocks: merged.mergedBlocks,
          localDraftBlocks: blocksRef.current.slice(),
          mergedFields: merged.serverChangedBlockIds,
          conflicts: merged.conflicts,
        };
        conflictRef.current = nextConflict;
        setConflict(nextConflict);
        setSaveStatus("conflict");
      }
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [effectiveDraftId, style]);

  const flushSave = React.useCallback(async (): Promise<DistillFlushOutcome> => {
    clearDebounce();
    const capturedEpoch = sessionEpochRef.current;
    const capturedDraftKey = draftKeyRef.current;
    const capturedDraftId = effectiveDraftIdRef.current;
    const targetEditSeq = editSeqRef.current;

    while (inFlightSaveRef.current) {
      await inFlightSaveRef.current;
      if (sessionEpochRef.current !== capturedEpoch) {
        return { status: "superseded" };
      }
    }

    if (conflictRef.current) {
      return { status: "conflict", conflict: conflictRef.current };
    }

    const run = async (): Promise<DistillFlushOutcome> => {
      let safetyIterations = 0;
      while (safetyIterations++ < 8) {
        if (sessionEpochRef.current !== capturedEpoch) {
          return { status: "superseded" };
        }
        if (conflictRef.current) {
          return { status: "conflict", conflict: conflictRef.current };
        }

        const liveStyle = confirmedStyleRef.current ?? styleRef.current;
        const baseline = serverBaselineRef.current;
        const sentEditSeq = editSeqRef.current;
        const sentBlocks = blocksRef.current.map((b, idx) => ({ ...b, orderIndex: idx }));
        const sentName = styleNameRef.current;

        if (!liveStyle) {
          if (!hasMeaningfulDraft(sentName, sentBlocks)) {
            setSaveStatus("idle");
            return { status: "empty" };
          }
          const fingerprint = JSON.stringify({
            mode: "create",
            styleId: capturedDraftId,
            name: sentName,
            blocks: sentBlocks,
          });
          const opId =
            pendingOpRef.current?.fingerprint === fingerprint
              ? pendingOpRef.current.id
              : createDistillOperationId();
          pendingOpRef.current = { id: opId, fingerprint };

          setSaveStatus("saving");
          setSaveErrorText(null);
          try {
            const created = await distillApi.createStyle({
              operationId: opId,
              ...(capturedDraftId ? { styleId: capturedDraftId } : {}),
              name: sentName.trim() || undefined,
              blocks: sentBlocks,
            });
            pendingOpRef.current = null;
            onStyleCreated(created);

            if (sessionEpochRef.current !== capturedEpoch) {
              setPanelDraft<PersistedEditorDraft>(capturedDraftKey, undefined, {
                persist: true,
                expectedSession: panelSession(),
              });
              clearDistillLocalDraft(capturedDraftKey);
              return { status: "superseded" };
            }

            activeSessionIdRef.current = created.id;
            effectiveDraftIdRef.current = created.id;
            adoptConfirmedStyleRef(created);
            const serverBlocks = created.blocks.length > 0 ? created.blocks : sentBlocks;
            serverBaselineRef.current = {
              styleId: created.id,
              revision: created.revision,
              name: created.name,
              blocks: serverBlocks,
              hasServerBlocks: created.blocks.length > 0,
            };

            const { blocks: remappedLive, idMap } = remapDraftBlocksOntoCreated(
              serverBlocks,
              sentBlocks,
              blocksRef.current,
            );
            const remappedSel = remapSelectionBlockIds(selectionRef.current, idMap);
            blocksRef.current = remappedLive;
            setBlocks(remappedLive);
            setSelection(remappedSel);

            const nameEditedDuringFlight = styleNameRef.current !== sentName;
            if (nameEditedDuringFlight) {
              const nextTrimmed = styleNameRef.current.trim();
              trailingNewDraftNameRef.current =
                nextTrimmed.length > 0 && nextTrimmed !== created.name ? nextTrimmed : null;
            } else {
              trailingNewDraftNameRef.current = null;
              styleNameRef.current = created.name;
              setStyleName(created.name);
            }

            const hasRemainingDiff =
              !blocksEqual(remappedLive, serverBlocks) ||
              editSeqRef.current !== sentEditSeq ||
              (trailingNewDraftNameRef.current !== null &&
                trailingNewDraftNameRef.current !== created.name);

            if (hasRemainingDiff) {
              persistDraftState(
                remappedLive,
                styleNameRef.current,
                viewModeRef.current,
                remappedSel,
              );
              setSaveStatus("dirty");
              continue;
            }

            setPersistedDraft(undefined);
            setSaveStatus("saved");
            return {
              status: "confirmed",
              style: created,
              confirmedEditSeq: sentEditSeq,
              confirmedBlocks: serverBlocks,
            };
          } catch (error) {
            const existsDetails = extractStyleAlreadyExistsDetails(error);
            if (existsDetails && sessionEpochRef.current === capturedEpoch) {
              pendingOpRef.current = null;
              if (existsDetails.deleted) {
                const msg = extractErrorMessage(error, t("editor.saveFailed"));
                setSaveErrorText(msg);
                setSaveStatus("error");
                return { status: "failed", message: msg };
              }
              const targetId = existsDetails.styleId ?? capturedDraftId;
              let existing = existsDetails.currentStyle;
              if (!existing && targetId) {
                try {
                  existing = await distillApi.getStyle(targetId);
                } catch {
                  existing = null;
                }
              }
              if (existing && sessionEpochRef.current === capturedEpoch) {
                activeSessionIdRef.current = existing.id;
                effectiveDraftIdRef.current = existing.id;
                adoptConfirmedStyleRef(existing);
                const existingBlocks =
                  existing.blocks.length > 0 ? existing.blocks : baseline.blocks;
                const reconciled = reconcileNewDraftBlocksOntoExisting(
                  existingBlocks,
                  blocksRef.current,
                  baseline.blocks,
                );
                const remappedSel = remapSelectionBlockIds(selectionRef.current, reconciled.idMap);
                serverBaselineRef.current = {
                  styleId: existing.id,
                  revision: existing.revision,
                  name: existing.name,
                  blocks: existingBlocks,
                  hasServerBlocks: existing.blocks.length > 0,
                };
                const localTrimmed = styleNameRef.current.trim();
                if (localTrimmed.length > 0 && localTrimmed !== existing.name) {
                  trailingNewDraftNameRef.current = localTrimmed;
                }
                blocksRef.current = reconciled.mergedBlocks;
                setBlocks(reconciled.mergedBlocks);
                setSelection(remappedSel);
                onStyleCreated(existing);

                if (reconciled.conflicts.length > 0) {
                  const nextConflict: DistillEditorConflictState = {
                    currentRevision: existing.revision,
                    currentStyle: existing,
                    mergedBlocks: reconciled.mergedBlocks,
                    localDraftBlocks: reconciled.mergedBlocks.slice(),
                    mergedFields: [],
                    conflicts: reconciled.conflicts,
                  };
                  conflictRef.current = nextConflict;
                  setConflict(nextConflict);
                  setConflictDialogOpen(true);
                  setSaveStatus("conflict");
                  persistDraftState(
                    reconciled.mergedBlocks,
                    styleNameRef.current,
                    viewModeRef.current,
                    remappedSel,
                  );
                  return { status: "conflict", conflict: nextConflict };
                }

                persistDraftState(
                  reconciled.mergedBlocks,
                  styleNameRef.current,
                  viewModeRef.current,
                  remappedSel,
                );
                // Never treat the pre-existing row as confirmation that this tab's edits saved:
                // continue the serial loop so our unwritten delta submits via updateStyle.
                continue;
              }
            }

            const msg = extractErrorMessage(error, t("editor.saveFailed"));
            if (sessionEpochRef.current === capturedEpoch) {
              persistDraftState(
                blocksRef.current,
                styleNameRef.current,
                viewModeRef.current,
                selectionRef.current,
              );
              setSaveErrorText(msg);
              setSaveStatus("error");
            }
            return { status: "failed", message: msg };
          }
        }

        const trailingName =
          trailingNewDraftNameRef.current !== null &&
          trailingNewDraftNameRef.current !== baseline.name
            ? trailingNewDraftNameRef.current
            : null;
        const blocksUnchanged = blocksEqual(sentBlocks, baseline.blocks);

        if (blocksUnchanged && trailingName === null) {
          if (editSeqRef.current !== sentEditSeq) {
            continue;
          }
          setPersistedDraft(undefined);
          setSaveStatus((prev) => (prev === "idle" ? "idle" : "saved"));
          return {
            status: "confirmed",
            style: liveStyle,
            confirmedEditSeq: sentEditSeq,
            confirmedBlocks: baseline.blocks,
          };
        }

        const patchBase = baseline.hasServerBlocks ? baseline.blocks : [];
        const { blockPatches, blockOrderChange } = blocksUnchanged
          ? { blockPatches: [], blockOrderChange: undefined }
          : buildStyleBlockPatches(patchBase, sentBlocks);
        const metadataPatch: DistillMetadataPatch | undefined =
          trailingName !== null
            ? { name: { base: baseline.name, next: trailingName } }
            : undefined;

        const fingerprint = JSON.stringify({
          mode: "update",
          id: liveStyle.id,
          rev: baseline.revision,
          metadataPatch,
          blockPatches,
          blockOrderChange,
        });
        const opId =
          pendingOpRef.current?.fingerprint === fingerprint
            ? pendingOpRef.current.id
            : createDistillOperationId();
        pendingOpRef.current = { id: opId, fingerprint };

        setSaveStatus("saving");
        setSaveErrorText(null);
        try {
          const result = await distillApi.updateStyle(liveStyle.id, {
            operationId: opId,
            styleId: liveStyle.id,
            baseRevision: baseline.revision,
            metadataPatch,
            blockPatches,
            blockOrderChange,
          });
          pendingOpRef.current = null;

          if (result.type === "applied") {
            const updated = result.style;
            onStyleUpdated(updated);

            if (sessionEpochRef.current !== capturedEpoch) {
              setPanelDraft<PersistedEditorDraft>(capturedDraftKey, undefined, {
                persist: true,
                expectedSession: panelSession(),
              });
              clearDistillLocalDraft(capturedDraftKey);
              return { status: "superseded" };
            }

            adoptConfirmedStyleRef(updated);
            if (trailingName !== null && trailingNewDraftNameRef.current === trailingName) {
              trailingNewDraftNameRef.current = null;
            }
            const nextServerBlocks = updated.blocks.length > 0 ? updated.blocks : sentBlocks;
            serverBaselineRef.current = {
              styleId: updated.id,
              revision: updated.revision,
              name: updated.name,
              blocks: nextServerBlocks,
              hasServerBlocks: updated.blocks.length > 0,
            };

            const unchangedSinceSend =
              editSeqRef.current === sentEditSeq && blocksEqual(blocksRef.current, sentBlocks);

            if (unchangedSinceSend) {
              blocksRef.current = nextServerBlocks;
              setBlocks(nextServerBlocks);
              setPersistedDraft(undefined);
              setSaveStatus("saved");
              return {
                status: "confirmed",
                style: updated,
                confirmedEditSeq: sentEditSeq,
                confirmedBlocks: nextServerBlocks,
              };
            }

            // User typed more while the request was in flight: preserve subsequent typing verbatim
            // while keeping any unrelated remote changes merged into `nextServerBlocks`.
            const merged = computeThreeWayBlockMerge(
              sentBlocks,
              nextServerBlocks,
              blocksRef.current,
            );
            blocksRef.current = merged.mergedBlocks;
            setBlocks(merged.mergedBlocks);
            persistDraftState(
              merged.mergedBlocks,
              styleNameRef.current,
              viewModeRef.current,
              selectionRef.current,
            );
            setSaveStatus("dirty");
            continue;
          }

          if (result.type === "partial_conflict") {
            onStyleUpdated(result.style);
            if (sessionEpochRef.current !== capturedEpoch) {
              return { status: "superseded" };
            }
            adoptConfirmedStyleRef(result.style);
            const normalized = normalizePartialConflict(result, baseline.blocks, blocksRef.current);
            conflictRef.current = normalized;
            setConflict(normalized);
            setConflictDialogOpen(true);
            setSaveStatus("conflict");
            persistDraftState(
              blocksRef.current,
              styleNameRef.current,
              viewModeRef.current,
              selectionRef.current,
            );
            return { status: "conflict", conflict: normalized };
          }

          const msg = t("editor.saveFailed");
          if (sessionEpochRef.current === capturedEpoch) {
            persistDraftState(
              blocksRef.current,
              styleNameRef.current,
              viewModeRef.current,
              selectionRef.current,
            );
            setSaveErrorText(msg);
            setSaveStatus("error");
          }
          return { status: "failed", message: msg };
        } catch (error) {
          const msg = extractErrorMessage(error, t("editor.saveFailed"));
          if (sessionEpochRef.current === capturedEpoch) {
            persistDraftState(
              blocksRef.current,
              styleNameRef.current,
              viewModeRef.current,
              selectionRef.current,
            );
            setSaveErrorText(msg);
            setSaveStatus("error");
          }
          return { status: "failed", message: msg };
        }
      }

      return { status: "superseded" };
    };

    const promise = run().finally(() => {
      if (inFlightSaveRef.current === promise) {
        inFlightSaveRef.current = null;
      }
    });
    inFlightSaveRef.current = promise;

    const outcome = await promise;
    if (outcome.status === "confirmed") {
      if (sessionEpochRef.current !== capturedEpoch || outcome.confirmedEditSeq < targetEditSeq) {
        return { status: "superseded" };
      }
    }
    return outcome;
  }, [
    adoptConfirmedStyleRef,
    clearDebounce,
    onStyleCreated,
    onStyleUpdated,
    persistDraftState,
    setPersistedDraft,
    t,
  ]);

  const scheduleAutosave = React.useCallback(() => {
    clearDebounce();
    if (conflictRef.current || isComposingRef.current) return;
    debounceTimerRef.current = setTimeout(() => {
      debounceTimerRef.current = null;
      if (!isComposingRef.current && !conflictRef.current) {
        void flushSave();
      }
    }, AUTOSAVE_DEBOUNCE_MS);
  }, [clearDebounce, flushSave]);

  // Persist & flush on leave / background / tab switch.
  React.useEffect(() => {
    const handleVisibilityOrHide = () => {
      if (document.visibilityState === "hidden") {
        persistDraftState(
          blocksRef.current,
          styleNameRef.current,
          viewModeRef.current,
          selectionRef.current,
        );
        if (isDirtyNow() && !conflictRef.current && !isComposingRef.current) {
          void flushSave();
        }
      }
    };
    const handlePageHide = () => {
      persistDraftState(
        blocksRef.current,
        styleNameRef.current,
        viewModeRef.current,
        selectionRef.current,
      );
      if (isDirtyNow() && !conflictRef.current && !isComposingRef.current) {
        void flushSave();
      }
    };
    document.addEventListener("visibilitychange", handleVisibilityOrHide);
    window.addEventListener("pagehide", handlePageHide);
    return () => {
      document.removeEventListener("visibilitychange", handleVisibilityOrHide);
      window.removeEventListener("pagehide", handlePageHide);
      clearDebounce();
      if (isDirtyNow() && !conflictRef.current) {
        persistDraftState(
          blocksRef.current,
          styleNameRef.current,
          viewModeRef.current,
          selectionRef.current,
        );
        void flushSave();
      }
    };
  }, [clearDebounce, flushSave, isDirtyNow, persistDraftState]);

  const commitLocalEdit = React.useCallback(
    (
      nextBlocks: DistillBlock[],
      selectionBefore: DistillBlockSelection | null,
      selectionAfter: DistillBlockSelection | null,
      groupKey: string | null,
      syncSelectionToEditor = false,
    ) => {
      const prevBlocks = blocksRef.current;
      editSeqRef.current += 1;
      historyRef.current.record(
        prevBlocks,
        nextBlocks,
        selectionBefore,
        selectionAfter,
        groupKey,
      );
      setHistoryState({
        canUndo: historyRef.current.canUndo,
        canRedo: historyRef.current.canRedo,
      });
      blocksRef.current = nextBlocks;
      setBlocks(nextBlocks);
      if (selectionAfter !== undefined) {
        setSelection(selectionAfter);
      }
      if (syncSelectionToEditor) {
        setSelectionSyncVersion((v) => v + 1);
      }
      persistDraftState(nextBlocks, styleNameRef.current, viewModeRef.current, selectionAfter);
      if (!conflictRef.current) {
        setSaveStatus(isDirtyNow(nextBlocks, styleNameRef.current) ? "dirty" : "idle");
        setSaveErrorText(null);
        scheduleAutosave();
      }
    },
    [isDirtyNow, persistDraftState, scheduleAutosave],
  );

  const handleUndo = React.useCallback(() => {
    const result = historyRef.current.undo(blocksRef.current);
    if (!result) return;
    editSeqRef.current += 1;
    setHistoryState({ canUndo: result.canUndo, canRedo: result.canRedo });
    blocksRef.current = result.blocks;
    setBlocks(result.blocks);
    setSelection(result.selection);
    setSelectionSyncVersion((v) => v + 1);
    persistDraftState(result.blocks, styleNameRef.current, viewModeRef.current, result.selection);
    if (!conflictRef.current) {
      setSaveStatus(isDirtyNow(result.blocks, styleNameRef.current) ? "dirty" : "idle");
      scheduleAutosave();
    }
  }, [isDirtyNow, persistDraftState, scheduleAutosave]);

  const handleRedo = React.useCallback(() => {
    const result = historyRef.current.redo(blocksRef.current);
    if (!result) return;
    editSeqRef.current += 1;
    setHistoryState({ canUndo: result.canUndo, canRedo: result.canRedo });
    blocksRef.current = result.blocks;
    setBlocks(result.blocks);
    setSelection(result.selection);
    setSelectionSyncVersion((v) => v + 1);
    persistDraftState(result.blocks, styleNameRef.current, viewModeRef.current, result.selection);
    if (!conflictRef.current) {
      setSaveStatus(isDirtyNow(result.blocks, styleNameRef.current) ? "dirty" : "idle");
      scheduleAutosave();
    }
  }, [isDirtyNow, persistDraftState, scheduleAutosave]);

  const handleComposingChange = React.useCallback(
    (composing: boolean) => {
      isComposingRef.current = composing;
      if (!composing && isDirtyNow() && !conflictRef.current) {
        scheduleAutosave();
      }
    },
    [isDirtyNow, scheduleAutosave],
  );

  const handleViewModeChange = (nextMode: EditorViewMode) => {
    if (nextMode === viewMode) return;
    setViewMode(nextMode);
    setSelectionSyncVersion((v) => v + 1);
    persistDraftState(blocksRef.current, styleNameRef.current, nextMode, selectionRef.current);
  };

  // Block View mutations
  const handleBlockContentChange = React.useCallback(
    (
      blockId: string,
      nextContent: string,
      selectionBefore: DistillBlockSelection | null,
      selectionAfter: DistillBlockSelection | null,
      groupKey: string | null,
    ) => {
      const nextBlocks = blocksRef.current.map((block) =>
        block.id === blockId ? { ...block, content: nextContent } : block,
      );
      commitLocalEdit(nextBlocks, selectionBefore, selectionAfter, groupKey, false);
    },
    [commitLocalEdit],
  );

  const handleBlockTitleChange = React.useCallback(
    (blockId: string, nextTitle: string) => {
      const nextBlocks = blocksRef.current.map((block) =>
        block.id === blockId ? { ...block, title: nextTitle } : block,
      );
      commitLocalEdit(nextBlocks, selectionRef.current, selectionRef.current, `title:${blockId}`);
    },
    [commitLocalEdit],
  );

  const handleBlockToggleEnabled = React.useCallback(
    (blockId: string, enabled: boolean) => {
      const nextBlocks = blocksRef.current.map((block) =>
        block.id === blockId ? { ...block, enabled } : block,
      );
      commitLocalEdit(nextBlocks, selectionRef.current, selectionRef.current, null);
    },
    [commitLocalEdit],
  );

  const handleBlockMove = React.useCallback(
    (blockId: string, direction: "up" | "down") => {
      const list = blocksRef.current.slice();
      const idx = list.findIndex((b) => b.id === blockId);
      if (idx < 0) return;
      const targetIdx = direction === "up" ? idx - 1 : idx + 1;
      if (targetIdx < 0 || targetIdx >= list.length) return;
      const [moved] = list.splice(idx, 1);
      list.splice(targetIdx, 0, moved);
      const reindexed = list.map((b, i) => ({ ...b, orderIndex: i }));
      commitLocalEdit(reindexed, selectionRef.current, selectionRef.current, null, true);
    },
    [commitLocalEdit],
  );

  const handleBlockAdd = React.useCallback(() => {
    const newBlock: DistillBlock = {
      id: createId(),
      key: null,
      title: t("blocks.custom"),
      enabled: true,
      content: "",
      orderIndex: blocksRef.current.length,
      revision: 1,
      updatedAt: Date.now(),
    };
    const nextBlocks = [...blocksRef.current, newBlock];
    const nextSel: DistillBlockSelection = {
      anchor: { blockId: newBlock.id, offset: 0 },
      focus: { blockId: newBlock.id, offset: 0 },
    };
    commitLocalEdit(nextBlocks, selectionRef.current, nextSel, null, true);
  }, [commitLocalEdit, t]);

  const handleBlockDelete = React.useCallback(
    (blockId: string) => {
      if (blocksRef.current.length <= 1) return;
      const idx = blocksRef.current.findIndex((b) => b.id === blockId);
      if (idx < 0) return;
      const nextBlocks = blocksRef.current
        .filter((b) => b.id !== blockId)
        .map((b, i) => ({ ...b, orderIndex: i }));
      const fallback = nextBlocks[Math.min(idx, nextBlocks.length - 1)];
      const nextSel: DistillBlockSelection | null = fallback
        ? {
            anchor: { blockId: fallback.id, offset: 0 },
            focus: { blockId: fallback.id, offset: 0 },
          }
        : null;
      commitLocalEdit(nextBlocks, selectionRef.current, nextSel, null, true);
    },
    [commitLocalEdit],
  );

  const applyExternalStyleResult = React.useCallback(
    (
      updated: DistillStyleDetail,
      context?: { baseBlocksBeforeAction?: readonly DistillBlock[]; editSeqBeforeAction?: number },
    ): boolean => {
      adoptConfirmedStyleRef(updated);
      const nextServerBlocks = updated.blocks.length > 0 ? updated.blocks : blocksRef.current;
      const typedAfterAction =
        context?.editSeqBeforeAction !== undefined &&
        editSeqRef.current !== context.editSeqBeforeAction &&
        context.baseBlocksBeforeAction !== undefined;

      serverBaselineRef.current = {
        styleId: updated.id,
        revision: updated.revision,
        name: updated.name,
        blocks: nextServerBlocks,
        hasServerBlocks: updated.blocks.length > 0,
      };
      onStyleUpdated(updated);

      if (!typedAfterAction) {
        blocksRef.current = nextServerBlocks;
        setBlocks(nextServerBlocks);
        setPersistedDraft(undefined);
        setSelectionSyncVersion((v) => v + 1);
        setSaveStatus("saved");
        return true;
      }

      const merged = computeThreeWayBlockMerge(
        context.baseBlocksBeforeAction!,
        nextServerBlocks,
        blocksRef.current,
      );
      if (merged.conflicts.length === 0) {
        blocksRef.current = merged.mergedBlocks;
        setBlocks(merged.mergedBlocks);
        persistDraftState(
          merged.mergedBlocks,
          styleNameRef.current,
          viewModeRef.current,
          selectionRef.current,
        );
        setSaveStatus(blocksEqual(merged.mergedBlocks, nextServerBlocks) ? "saved" : "dirty");
        if (!blocksEqual(merged.mergedBlocks, nextServerBlocks)) {
          scheduleAutosave();
        }
        return true;
      }

      const nextConflict: DistillEditorConflictState = {
        currentRevision: updated.revision,
        currentStyle: updated,
        mergedBlocks: merged.mergedBlocks,
        localDraftBlocks: blocksRef.current.slice(),
        mergedFields: merged.serverChangedBlockIds,
        conflicts: merged.conflicts,
      };
      conflictRef.current = nextConflict;
      setConflict(nextConflict);
      setConflictDialogOpen(true);
      setSaveStatus("conflict");
      persistDraftState(
        blocksRef.current,
        styleNameRef.current,
        viewModeRef.current,
        selectionRef.current,
      );
      return false;
    },
    [
      adoptConfirmedStyleRef,
      onStyleUpdated,
      persistDraftState,
      scheduleAutosave,
      setPersistedDraft,
    ],
  );

  const handleRevisionConflict = React.useCallback(
    async (
      details: DistillRevisionConflictDetails,
      context: DistillRevisionConflictContext,
    ) => {
      let remoteStyle = details.currentStyle;
      if (!remoteStyle) {
        try {
          remoteStyle = await distillApi.getStyle(context.expectedStyle.id);
        } catch {
          remoteStyle = null;
        }
      }
      if (!remoteStyle) {
        void onRefreshStyle();
        toast.error(t("editor.conflictTitle"));
        return;
      }

      adoptConfirmedStyleRef(remoteStyle);
      const effectiveProposedBlocks = context.proposedBlocks
        ? !blocksEqual(blocksRef.current, context.expectedBlocks)
          ? computeThreeWayBlockMerge(
              context.expectedBlocks,
              context.proposedBlocks,
              blocksRef.current,
            ).mergedBlocks
          : context.proposedBlocks
        : blocksRef.current;

      const scopeIds =
        context.targetBlockIds && context.targetBlockIds.length > 0
          ? context.targetBlockIds
          : details.conflictedBlockIds.length > 0
            ? details.conflictedBlockIds
            : undefined;

      const conflictState = buildRevisionConflictState(
        context.expectedBlocks,
        remoteStyle,
        effectiveProposedBlocks,
        scopeIds,
      );

      if (conflictState) {
        conflictRef.current = conflictState;
        setConflict(conflictState);
        setConflictDialogOpen(true);
        setSaveStatus("conflict");
        persistDraftState(
          blocksRef.current,
          styleNameRef.current,
          viewModeRef.current,
          selectionRef.current,
        );
        onStyleUpdated(remoteStyle);
        await queryClient.invalidateQueries({
          queryKey: DISTILL_QUERY_KEYS.versions(remoteStyle.id),
        });
        return;
      }

      // Only non-block metadata or finalization state changed remotely; sync revision without
      // overwriting any newer local edits, then let the user inspect and retry.
      const remoteBlocks =
        remoteStyle.blocks.length > 0 ? remoteStyle.blocks : serverBaselineRef.current.blocks;
      const localDirty = isDirtyNow(blocksRef.current, styleNameRef.current);
      serverBaselineRef.current = {
        styleId: remoteStyle.id,
        revision: remoteStyle.revision,
        name: remoteStyle.name,
        blocks: remoteBlocks,
        hasServerBlocks: remoteStyle.blocks.length > 0,
      };
      if (!localDirty) {
        blocksRef.current = remoteBlocks;
        setBlocks(remoteBlocks);
      }
      onStyleUpdated(remoteStyle);
      await queryClient.invalidateQueries({
        queryKey: DISTILL_QUERY_KEYS.versions(remoteStyle.id),
      });
      toast.info(t("editor.conflictDesc"));
    },
    [
      adoptConfirmedStyleRef,
      isDirtyNow,
      onRefreshStyle,
      onStyleUpdated,
      persistDraftState,
      queryClient,
      t,
    ],
  );

  const handleReExtractBlock = React.useCallback(
    async (blockId?: string) => {
      const outcome = await flushSave();
      if (outcome.status === "confirmed" && blockId) {
        const latest = outcome.style;
        try {
          const result = await distillApi.updateStyle(latest.id, {
            operationId: createDistillOperationId(),
            styleId: latest.id,
            baseRevision: latest.revision,
            metadataPatch: {
              extractTargetMode: { base: latest.extractTargetMode, next: "partial" },
              selectedBlockIds: { base: latest.selectedBlockIds ?? null, next: [blockId] },
            },
          });
          if (result.type === "applied") {
            adoptConfirmedStyleRef(result.style);
            serverBaselineRef.current = {
              ...serverBaselineRef.current,
              revision: result.style.revision,
            };
            onStyleUpdated(result.style);
          }
        } catch {
          // Best-effort hint: still navigate to Source tab.
        }
        onOpenSourceTab(blockId);
        return;
      }

      if (blockId) {
        if (outcome.status === "conflict") {
          setConflictDialogOpen(true);
          return;
        }
        if (outcome.status === "failed") {
          toast.error(outcome.message);
          return;
        }
      }
      onOpenSourceTab(blockId);
    },
    [adoptConfirmedStyleRef, flushSave, onOpenSourceTab, onStyleUpdated],
  );

  // Finalize & undo finalize
  const handleUndoFinalize = React.useCallback(
    async (previousState?: {
      previousFinalizedVersionId?: string | null;
      previousFinalizedBlockVersions?: Record<string, string> | null;
    }) => {
      if (finalizing) return;
      const capturedEpoch = sessionEpochRef.current;
      setFinalizing(true);
      try {
        while (inFlightSaveRef.current) {
          await inFlightSaveRef.current;
          if (sessionEpochRef.current !== capturedEpoch) return;
        }
        const currentStyle = confirmedStyleRef.current ?? styleRef.current;
        if (!currentStyle) return;
        const operationId = createDistillOperationId();
        const updated = await publish((impactFingerprint, resolutions) => distillApi.undoFinalizeStyle(currentStyle.id, {
          impactFingerprint,
          resolutions,
          operationId,
          baseRevision: currentStyle.revision,
          clearFinalization: previousState === undefined,
          ...(previousState?.previousFinalizedVersionId !== undefined
            ? { previousFinalizedVersionId: previousState.previousFinalizedVersionId }
            : {}),
          ...(previousState?.previousFinalizedBlockVersions !== undefined
            ? { previousFinalizedBlockVersions: previousState.previousFinalizedBlockVersions }
            : {}),
        }));
        if (!updated) return;
        if (sessionEpochRef.current !== capturedEpoch) {
          onStyleUpdated(updated);
          return;
        }
        adoptConfirmedStyleRef(updated);
        if (!conflictRef.current) {
          serverBaselineRef.current = {
            ...serverBaselineRef.current,
            revision: updated.revision,
          };
        }
        onStyleUpdated(updated);
        await queryClient.invalidateQueries({
          queryKey: DISTILL_QUERY_KEYS.versions(currentStyle.id),
        });
        toast.success(t("editor.unfinalizeSuccess"));
      } catch (error) {
        const revisionConflict = extractRevisionConflictDetails(error);
        const currentStyle = confirmedStyleRef.current ?? styleRef.current;
        if (revisionConflict && currentStyle) {
          await handleRevisionConflict(revisionConflict, {
            expectedStyle: currentStyle,
            expectedBlocks: serverBaselineRef.current.blocks,
          });
          return;
        }
        toast.error(extractErrorMessage(error, t("editor.saveFailed")));
      } finally {
        setFinalizing(false);
      }
    },
    [adoptConfirmedStyleRef, finalizing, handleRevisionConflict, onStyleUpdated, publish, queryClient, t],
  );

  const handleFinalize = React.useCallback(
    async (blockIds?: string[]) => {
      if (finalizing) return;
      const capturedEpoch = sessionEpochRef.current;
      setFinalizing(true);
      try {
        const outcome = await flushSave();
        if (sessionEpochRef.current !== capturedEpoch) return;
        if (outcome.status !== "confirmed") {
          if (outcome.status === "conflict") {
            setConflictDialogOpen(true);
          } else if (outcome.status === "failed") {
            toast.error(outcome.message);
          }
          return;
        }
        const latest = outcome.style;
        const operationId = createDistillOperationId();
        const result = await publish((impactFingerprint, resolutions) => distillApi.finalizeStyle(latest.id, {
          impactFingerprint,
          resolutions,
          operationId,
          baseRevision: latest.revision,
          blockIds,
        }));
        if (!result) return;
        if (result.type !== "finalized") {
          toast.error(t("editor.saveFailed"));
          return;
        }
        const updated = result.style;
        onStyleUpdated(updated);
        if (sessionEpochRef.current !== capturedEpoch) return;
        adoptConfirmedStyleRef(updated);
        serverBaselineRef.current = {
          ...serverBaselineRef.current,
          revision: updated.revision,
          blocks: updated.blocks.length > 0 ? updated.blocks : serverBaselineRef.current.blocks,
        };
        await queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.versions(latest.id) });
        const undoSnapshot = {
          previousFinalizedVersionId: result.previousFinalizedVersionId ?? null,
          previousFinalizedBlockVersions: result.previousFinalizedBlockVersions ?? null,
        };
        toast.success(t("editor.finalizeSuccess"), {
          duration: 6000,
          action: {
            label: t("editor.unfinalize"),
            onClick: () => {
              void handleUndoFinalize(undoSnapshot);
            },
          },
        });
      } catch (error) {
        const revisionConflict = extractRevisionConflictDetails(error);
        const expected = confirmedStyleRef.current ?? styleRef.current;
        if (revisionConflict && expected) {
          await handleRevisionConflict(revisionConflict, {
            expectedStyle: expected,
            expectedBlocks: serverBaselineRef.current.blocks,
            targetBlockIds: blockIds,
          });
          return;
        }
        toast.error(extractErrorMessage(error, t("editor.saveFailed")));
      } finally {
        setFinalizing(false);
      }
    },
    [
      adoptConfirmedStyleRef,
      finalizing,
      flushSave,
      handleRevisionConflict,
      handleUndoFinalize,
      publish,
      onStyleUpdated,
      queryClient,
      t,
    ],
  );

  // Conflict resolution handlers
  const handleResolveConflict = async (
    resolvedBlocks: DistillBlock[],
    forceOverwriteBlockIds: string[],
    forceOverwriteFields: string[],
  ) => {
    const liveStyle = confirmedStyleRef.current ?? styleRef.current;
    const activeConflict = conflictRef.current;
    if (!liveStyle || !activeConflict || conflictBusy) return;
    const capturedEpoch = sessionEpochRef.current;
    const sentEditSeq = editSeqRef.current;
    setConflictBusy(true);
    try {
      const serverBaseBlocks =
        activeConflict.currentStyle?.blocks ?? serverBaselineRef.current.blocks;

      // Preserve any edits the user made to non-conflicting blocks after the conflict was raised.
      const conflictedBlockIds = new Set(
        activeConflict.conflicts.map((item) => item.blockId).filter((id): id is string => Boolean(id)),
      );
      const localEditedSinceConflict = computeThreeWayBlockMerge(
        activeConflict.localDraftBlocks,
        resolvedBlocks,
        blocksRef.current,
      );
      const finalResolvedBlocks = resolvedBlocks.map((resolved) => {
        if (conflictedBlockIds.has(resolved.id)) return resolved;
        const liveMerged = localEditedSinceConflict.mergedBlocks.find((b) => b.id === resolved.id);
        return liveMerged ?? resolved;
      });
      for (const liveBlock of localEditedSinceConflict.mergedBlocks) {
        if (
          !conflictedBlockIds.has(liveBlock.id) &&
          !finalResolvedBlocks.some((b) => b.id === liveBlock.id)
        ) {
          finalResolvedBlocks.push({ ...liveBlock, orderIndex: finalResolvedBlocks.length });
        }
      }

      const { blockPatches, blockOrderChange } = buildStyleBlockPatches(
        serverBaseBlocks,
        finalResolvedBlocks,
      );

      // User chose "Use latest" on every conflict with no remaining local changes: adopt directly.
      if (blockPatches.length === 0 && !blockOrderChange && activeConflict.currentStyle) {
        const adopted = activeConflict.currentStyle;
        const nextBlocks = adopted.blocks.length > 0 ? adopted.blocks : finalResolvedBlocks;
        adoptConfirmedStyleRef(adopted);
        serverBaselineRef.current = {
          styleId: adopted.id,
          revision: adopted.revision,
          name: adopted.name,
          blocks: nextBlocks,
          hasServerBlocks: adopted.blocks.length > 0,
        };
        blocksRef.current = nextBlocks;
        setBlocks(nextBlocks);
        conflictRef.current = null;
        setConflict(null);
        setConflictDialogOpen(false);
        setPersistedDraft(undefined);
        setSelectionSyncVersion((v) => v + 1);
        setSaveStatus("saved");
        onStyleUpdated(adopted);
        toast.success(t("editor.saved"));
        return;
      }

      const result = await distillApi.updateStyle(liveStyle.id, {
        operationId: createDistillOperationId(),
        styleId: liveStyle.id,
        baseRevision: activeConflict.currentRevision,
        blockPatches,
        blockOrderChange,
        forceOverwriteBlockIds:
          forceOverwriteBlockIds.length > 0 ? forceOverwriteBlockIds : undefined,
        forceOverwriteFields:
          forceOverwriteFields.length > 0 ? forceOverwriteFields : undefined,
      });

      if (sessionEpochRef.current !== capturedEpoch) {
        if (result.type === "applied" || result.type === "partial_conflict") {
          onStyleUpdated(result.style);
        }
        return;
      }

      if (result.type === "applied") {
        const updated = result.style;
        const nextServerBlocks = updated.blocks.length > 0 ? updated.blocks : finalResolvedBlocks;
        adoptConfirmedStyleRef(updated);
        serverBaselineRef.current = {
          styleId: updated.id,
          revision: updated.revision,
          name: updated.name,
          blocks: nextServerBlocks,
          hasServerBlocks: updated.blocks.length > 0,
        };
        conflictRef.current = null;
        setConflict(null);
        setConflictDialogOpen(false);
        onStyleUpdated(updated);

        if (editSeqRef.current === sentEditSeq) {
          blocksRef.current = nextServerBlocks;
          setBlocks(nextServerBlocks);
          setPersistedDraft(undefined);
          setSelectionSyncVersion((v) => v + 1);
          setSaveStatus("saved");
        } else {
          const merged = computeThreeWayBlockMerge(
            finalResolvedBlocks,
            nextServerBlocks,
            blocksRef.current,
          );
          blocksRef.current = merged.mergedBlocks;
          setBlocks(merged.mergedBlocks);
          persistDraftState(
            merged.mergedBlocks,
            styleNameRef.current,
            viewModeRef.current,
            selectionRef.current,
          );
          setSaveStatus("dirty");
          scheduleAutosave();
        }
        toast.success(t("editor.saved"));
      } else if (result.type === "partial_conflict") {
        adoptConfirmedStyleRef(result.style);
        const nextConflict = normalizePartialConflict(
          result,
          serverBaseBlocks,
          finalResolvedBlocks,
        );
        conflictRef.current = nextConflict;
        setConflict(nextConflict);
        onStyleUpdated(result.style);
      } else {
        toast.error(t("editor.saveFailed"));
      }
    } catch (error) {
      toast.error(extractErrorMessage(error, t("editor.saveFailed")));
    } finally {
      setConflictBusy(false);
    }
  };

  const handleSaveDraftAsCopy = async (sourceBlocks?: readonly DistillBlock[]) => {
    if (conflictBusy) return;
    const blocksToCopy = sourceBlocks ?? blocksRef.current;
    if (blocksToCopy.length === 0) return;
    setConflictBusy(true);
    try {
      const baseTitle =
        styleRef.current?.name.trim() || styleNameRef.current.trim() || t("library.untitled");
      const copyName = t("template.duplicateName", { name: baseTitle });
      const now = Date.now();
      const created = await distillApi.createStyle({
        operationId: createDistillOperationId(),
        name: copyName,
        blocks: blocksToCopy.map((block, idx) => ({
          ...block,
          id: createId(),
          orderIndex: idx,
          revision: 1,
          updatedAt: now,
        })),
      });
      conflictRef.current = null;
      setConflict(null);
      setConflictDialogOpen(false);
      setForgeDialogState((prev) => (prev.open ? { ...prev, open: false } : prev));
      setSaveErrorText(null);
      setPersistedDraft(undefined);
      onStyleCreated(created);
      toast.success(t("library.duplicatedToast", { name: created.name || copyName }));
    } catch (error) {
      toast.error(extractErrorMessage(error, t("editor.saveFailed")));
    } finally {
      setConflictBusy(false);
    }
  };

  const handleSaveConflictCopy = async () => {
    const liveBlocks = blocksRef.current.length > 0
      ? blocksRef.current
      : conflictRef.current?.localDraftBlocks;
    if (!liveBlocks) return;
    await handleSaveDraftAsCopy(liveBlocks);
  };

  const handlePartialConflictResult = React.useCallback(
    (result: DistillPartialConflictResult) => {
      adoptConfirmedStyleRef(result.style);
      const nextConflict = normalizePartialConflict(
        result,
        serverBaselineRef.current.blocks,
        blocksRef.current,
      );
      conflictRef.current = nextConflict;
      setConflict(nextConflict);
      setConflictDialogOpen(true);
      setSaveStatus("conflict");
      onStyleUpdated(result.style);
    },
    [adoptConfirmedStyleRef, onStyleUpdated],
  );

  const handleCopyAll = async () => {
    const text = formatStylePlainText(blocks, false) || formatStylePlainText(blocks, true);
    if (!text) return;
    try {
      await copyTextToClipboard(text);
      toast.success(t("library.copiedToast"));
    } catch {
      toast.error(t("library.copyFailed"));
    }
  };

  // Query persisted pending candidates when style reports pending candidates or a job finished.
  const shouldFetchCandidates = Boolean(
    style?.id &&
      (style.pendingCandidateCount > 0 ||
        Boolean(activeJob?.candidateId) ||
        Boolean(activeJob && activeJob.styleId === style.id && !isDistillJobActive(activeJob.status))),
  );

  const candidatesQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.candidates(style?.id ?? ""),
    queryFn: ({ signal }) => distillApi.listCandidates(style!.id, { signal }),
    enabled: shouldFetchCandidates,
    retry: false,
  });

  const activePersistedCandidates = React.useMemo(() => {
    const raw = candidatesQuery.data ?? [];
    return raw.filter((c) => c.status !== "adopted" && c.status !== "discarded");
  }, [candidatesQuery.data]);

  const resolvedCandidates = React.useMemo<{
    candidates: DistillCandidate[];
    isSyntheticPartial: boolean;
  } | null>(() => {
    if (!style) return null;
    if (activePersistedCandidates.length > 0) {
      return { candidates: activePersistedCandidates, isSyntheticPartial: false };
    }
    // Only offer recovery for unfinished output that has no persisted candidate of its own.
    if (
      !activeJob || activeJob.styleId !== style.id || isDistillJobActive(activeJob.status) ||
      activeJob.status === "completed" || activeJob.outputConfirmed ||
      activeJob.appliedToStyle || activeJob.candidateId
    ) return null;
    const rawPartial = activeJob.outputText || activeJob.streamingPreviewText || "";
    if (rawPartial.trim().length > 0) {
      const partialKey = `${activeJob.id}:${activeJob.attempt}`;
      if (dismissedPartialKey === partialKey) return null;
      const synthetic: DistillCandidate = {
        id: `partial:${partialKey}`,
        styleId: style.id,
        jobId: activeJob.id,
        attempt: activeJob.attempt,
        baseStyleRevision: activeJob.targetStyleRevision || style.revision,
        status: "incomplete",
        isCompleteOutput: false,
        rawText: rawPartial,
        items: [
          {
            itemId: `partial-seg:${partialKey}`,
            targetBlockId: null,
            key: null,
            heading: t("candidate.incompleteBadge"),
            content: rawPartial,
            baseContent: null,
            matchKind: "unknown_heading",
            adopted: false,
            discarded: false,
          },
        ],
        missingBlockIds: [],
        createdAt: activeJob.updatedAt,
        updatedAt: activeJob.updatedAt,
      };
      return { candidates: [synthetic], isSyntheticPartial: true };
    }
    return null;
  }, [activeJob, activePersistedCandidates, dismissedPartialKey, style, t]);

  // Fetch versions lazily when candidate dialog opens to supply Original column when baseContent is absent.
  const candidateBaseVersionsQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.versions(style?.id ?? ""),
    queryFn: ({ signal }) => distillApi.listVersions(style!.id, { signal }),
    enabled: Boolean(style?.id && candidateOpen && resolvedCandidates),
    retry: false,
    staleTime: 15_000,
  });

  const matchingBaseVersionId = React.useMemo(() => {
    const list = candidateBaseVersionsQuery.data;
    if (!list || list.length === 0) return null;
    const latestBeforeAdopt = [...list]
      .sort((a, b) => b.createdAt - a.createdAt || b.versionNumber - a.versionNumber)
      .find((v) => v.kind === "before_adopt" || v.kind === "manual" || v.kind === "finalized");
    return (latestBeforeAdopt ?? list[0])?.id ?? null;
  }, [candidateBaseVersionsQuery.data]);

  const baseVersionDetailQuery = useQuery({
    queryKey: ["distill", "version", style?.id ?? "", matchingBaseVersionId ?? ""],
    queryFn: ({ signal }) =>
      distillApi.getVersion(style!.id, matchingBaseVersionId!, { signal }),
    enabled: Boolean(style?.id && candidateOpen && matchingBaseVersionId),
    retry: false,
    staleTime: 15_000,
  });

  const hasDisabledBlocks = React.useMemo(
    () => blocks.some((block) => !block.enabled),
    [blocks],
  );
  const dirty = isDirtyNow(blocks, styleName);
  useBeforeUnloadGuard(dirty || saveStatus === "error" || saveStatus === "conflict");
  const isFinalizedClean = Boolean(
    style?.finalizedVersionId && !style.hasUnfinalizedChanges && !dirty,
  );
  const isFinalizedDirty = Boolean(
    style?.finalizedVersionId && (style.hasUnfinalizedChanges || dirty),
  );

  // Load latest active/recent adjustment work for current style and poll monotonically while active.
  React.useEffect(() => {
    setActiveAdjustWork(null);
    setDismissedAdjustWorkId(null);
    if (!styleId) return;
    let cancelled = false;
    void distillAdjustApi
      .listAdjustments(styleId)
      .then((works) => {
        if (cancelled) return;
        const newest = works.find((w) => isAdjustmentWorkActive(w.status)) ?? null;
        if (newest) setActiveAdjustWork(newest);
      })
      .catch(() => {});
    return () => {
      cancelled = true;
    };
  }, [styleId]);

  React.useEffect(() => {
    if (!activeAdjustWork || !isAdjustmentWorkActive(activeAdjustWork.status)) return;
    let cancelled = false;
    const timer = setInterval(() => {
      void distillAdjustApi
        .getWork(activeAdjustWork.workId)
        .then((next) => {
          if (cancelled) return;
          setActiveAdjustWork((prev) => acceptMonotonicAdjustmentWork(prev, next));
          if (next.status === "completed" && styleId) {
            void queryClient.invalidateQueries({
              queryKey: DISTILL_QUERY_KEYS.candidates(styleId),
            });
          }
        })
        .catch(() => {});
    }, 1500);
    return () => {
      cancelled = true;
      clearInterval(timer);
    };
  }, [activeAdjustWork, queryClient, styleId]);

  const hasNonEmptySelection = Boolean(
    selection &&
      (selection.anchor.blockId !== selection.focus.blockId ||
        selection.anchor.offset !== selection.focus.offset),
  );

  const openAdjustFlow = React.useCallback(
    async (
      scopeMode: DistillCandidateScopeMode,
      targetBlockIds?: string[],
      sourceCandidate?: DistillCandidate | null,
    ) => {
      const outcome = await flushSave();
      if (outcome.status === "failed") {
        toast.error(outcome.message);
        return;
      }
      if (outcome.status === "conflict") return;
      setAdjustDialogState({
        open: true,
        scopeMode,
        targetBlockIds,
        sourceCandidate: sourceCandidate ?? null,
      });
    },
    [flushSave],
  );

  const handleAddToFurnaceFromEditor = React.useCallback(
    async (mode: "selection" | "style" | "block", targetBlockId?: string) => {
      if (!onAddToFurnace) return;
      const capturedSel = selectionRef.current;
      const capturedBlocks = blocksRef.current;
      const preFlushStyleId = serverBaselineRef.current.styleId;

      // Always flush unsaved draft first before referencing style/block/offsets on server.
      const outcome = await flushSave();
      if (outcome.status === "conflict") {
        setConflictDialogOpen(true);
        return;
      }
      if (outcome.status === "failed") {
        toast.error(outcome.message);
        return;
      }
      if (outcome.status !== "confirmed") {
        return;
      }

      const confirmedStyle = outcome.style;
      const confirmedBlocks = outcome.confirmedBlocks;
      // Only map temporary client-side block IDs by position when a brand-new draft was just created.
      const resolveBlock = (oldId: string) => {
        const direct = confirmedBlocks.find((b) => b.id === oldId);
        if (direct) return direct;
        if (!preFlushStyleId && capturedBlocks.length === confirmedBlocks.length) {
          const oldIdx = capturedBlocks.findIndex((b) => b.id === oldId);
          return oldIdx >= 0 ? confirmedBlocks[oldIdx] : undefined;
        }
        return undefined;
      };

      if (mode === "style") {
        await onAddToFurnace([{ kind: "style", styleId: confirmedStyle.id }]);
        return;
      }

      if (mode === "block" && targetBlockId) {
        const resolved = resolveBlock(targetBlockId);
        if (!resolved || !resolved.content.trim()) return;
        await onAddToFurnace([
          { kind: "block", styleId: confirmedStyle.id, blockId: resolved.id },
        ]);
        return;
      }

      if (mode === "selection" && capturedSel) {
        const anchorBlock = resolveBlock(capturedSel.anchor.blockId);
        const focusBlock = resolveBlock(capturedSel.focus.blockId);
        if (!anchorBlock || !focusBlock) return;
        const anchorIdx = confirmedBlocks.findIndex((b) => b.id === anchorBlock.id);
        const focusIdx = confirmedBlocks.findIndex((b) => b.id === focusBlock.id);
        if (anchorIdx < 0 || focusIdx < 0) return;

        const isForward =
          anchorIdx < focusIdx ||
          (anchorIdx === focusIdx && capturedSel.anchor.offset <= capturedSel.focus.offset);
        const startIdx = isForward ? anchorIdx : focusIdx;
        const endIdx = isForward ? focusIdx : anchorIdx;
        const startOff = isForward ? capturedSel.anchor.offset : capturedSel.focus.offset;
        const endOff = isForward ? capturedSel.focus.offset : capturedSel.anchor.offset;

        const inputs: FurnaceInput[] = [];
        for (let idx = startIdx; idx <= endIdx; idx += 1) {
          const blk = confirmedBlocks[idx];
          if (!blk || !blk.content) continue;
          const rawStart = idx === startIdx ? startOff : 0;
          const rawEnd = idx === endIdx ? endOff : blk.content.length;
          const s = snapUtf16Boundary(blk.content, rawStart, false);
          const e = snapUtf16Boundary(blk.content, rawEnd, true);
          if (e <= s) continue;
          const quote = blk.content.slice(s, e);
          if (!quote.trim()) continue;
          inputs.push({
            kind: "excerpt",
            styleId: confirmedStyle.id,
            blockId: blk.id,
            start: s,
            end: e,
            quote,
          });
        }
        if (inputs.length > 0) {
          await onAddToFurnace(inputs);
        }
      }
    },
    [flushSave, onAddToFurnace],
  );

  const isUnfiled = Boolean(style?.unfiled);
  const hasAnyBlockContent = React.useMemo(
    () => blocks.some((block) => block.content.trim().length > 0),
    [blocks],
  );
  const hasEnabledBlockContent = React.useMemo(
    () => blocks.some((block) => block.enabled && block.content.trim().length > 0),
    [blocks],
  );
  const liveSelectionSpans = React.useMemo(
    () => extractSelectionForgeSpans(blocks, selection),
    [blocks, selection],
  );
  const hasSendableSelection = liveSelectionSpans.spans.length > 0;

  const openForgeDialogFromToolbar = React.useCallback((forceWholeStyle = false) => {
    const currentBlocks = blocksRef.current;
    const currentSel = selectionRef.current;
    const extracted = forceWholeStyle
      ? { blockIds: [], spans: [] }
      : extractSelectionForgeSpans(currentBlocks, currentSel);
    const initialScope: EditorForgeScope =
      !forceWholeStyle && extracted.spans.length > 0 ? "selection" : "style";
    const focusedId = currentSel?.focus.blockId ?? null;
    const focusedBlock = focusedId
      ? currentBlocks.find(
          (b) => b.id === focusedId && b.enabled && b.content.trim().length > 0,
        )
      : null;
    setForgeDialogState({
      open: true,
      initialScope,
      initialBlockIds: focusedBlock ? [focusedBlock.id] : [],
      capturedSpans: extracted.spans,
      capturedBlocks: currentBlocks,
    });
  }, []);

  const handleCopySelection = React.useCallback(async () => {
    const sel = selectionRef.current;
    const curBlocks = blocksRef.current;
    if (!sel) return;
    const anchorIdx = curBlocks.findIndex((b) => b.id === sel.anchor.blockId);
    const focusIdx = curBlocks.findIndex((b) => b.id === sel.focus.blockId);
    if (anchorIdx < 0 || focusIdx < 0) return;
    const isForward =
      anchorIdx < focusIdx ||
      (anchorIdx === focusIdx && sel.anchor.offset <= sel.focus.offset);
    const startIdx = isForward ? anchorIdx : focusIdx;
    const endIdx = isForward ? focusIdx : anchorIdx;
    const startOff = isForward ? sel.anchor.offset : sel.focus.offset;
    const endOff = isForward ? sel.focus.offset : sel.anchor.offset;
    const parts: string[] = [];
    for (let idx = startIdx; idx <= endIdx; idx += 1) {
      const blk = curBlocks[idx];
      if (!blk || !blk.content) continue;
      const s = snapUtf16Boundary(blk.content, idx === startIdx ? startOff : 0, false);
      const e = snapUtf16Boundary(blk.content, idx === endIdx ? endOff : blk.content.length, true);
      if (e > s) parts.push(blk.content.slice(s, e));
    }
    const text = parts.join("\n\n").trim();
    if (!text) return;
    try {
      await copyTextToClipboard(text);
      toast.success(t("common.copied"));
    } catch {
      toast.error(t("library.copyFailed"));
    }
  }, [t]);

  const openForgeDialogForBlock = React.useCallback((blockId: string) => {
    const currentBlocks = blocksRef.current;
    const target = currentBlocks.find(
      (b) => b.id === blockId && b.enabled && b.content.trim().length > 0,
    );
    if (!target) return;
    const extracted = extractSelectionForgeSpans(currentBlocks, selectionRef.current);
    setForgeDialogState({
      open: true,
      initialScope: "blocks",
      initialBlockIds: [target.id],
      capturedSpans: extracted.spans,
      capturedBlocks: currentBlocks,
    });
  }, []);

  const prepareForgeSource = React.useCallback(
    async (
      scope: EditorForgeScope,
      requestedBlockIds: readonly string[],
      capturedSpans: readonly ForgeSpan[],
    ): Promise<EditorForgePrepareResult> => {
      const capturedEpoch = sessionEpochRef.current;
      const preFlushStyleId = serverBaselineRef.current.styleId;
      const preFlushBlocks =
        forgeDialogState.capturedBlocks.length > 0
          ? forgeDialogState.capturedBlocks
          : blocksRef.current;

      const outcome = await flushSave();
      if (sessionEpochRef.current !== capturedEpoch) {
        return { ok: false, reason: "superseded" };
      }
      if (outcome.status === "conflict") {
        return { ok: false, reason: "conflict" };
      }
      if (outcome.status === "failed") {
        return { ok: false, reason: "error", message: outcome.message };
      }
      if (outcome.status === "empty") {
        return {
          ok: false,
          reason: "empty",
          message: isZh
            ? "当前文风内容为空，无法送去炼。"
            : "Current style is empty and cannot be sent to Forge.",
        };
      }
      if (outcome.status !== "confirmed") {
        return { ok: false, reason: "superseded" };
      }

      const confirmedStyle = outcome.style;
      const confirmedBlocks = outcome.confirmedBlocks;
      // Only map temporary client-side block IDs by array index when a brand-new draft
      // was just created; existing styles must match strictly by stable block.id.
      const blockIdMap = new Map<string, string>();
      if (!preFlushStyleId && preFlushBlocks.length === confirmedBlocks.length) {
        for (let i = 0; i < preFlushBlocks.length; i += 1) {
          if (preFlushBlocks[i].id !== confirmedBlocks[i].id) {
            blockIdMap.set(preFlushBlocks[i].id, confirmedBlocks[i].id);
          }
        }
      }
      if (blockIdMap.size > 0) {
        setForgeDialogState((prev) => ({
          ...prev,
          capturedBlocks: confirmedBlocks,
          initialBlockIds: prev.initialBlockIds.map((id) => blockIdMap.get(id) ?? id),
          capturedSpans: prev.capturedSpans.map((span) => ({
            ...span,
            blockId: blockIdMap.get(span.blockId) ?? span.blockId,
          })),
        }));
      }
      const resolveBlock = (oldId: string): DistillBlock | undefined => {
        const direct = confirmedBlocks.find((b) => b.id === oldId);
        if (direct) return direct;
        const mappedId = blockIdMap.get(oldId);
        return mappedId ? confirmedBlocks.find((b) => b.id === mappedId) : undefined;
      };

      const baseSource = {
        kind: "style",
        styleId: confirmedStyle.id,
        revision: confirmedStyle.revision,
        versionId: null,
        candidateId: null,
        name: confirmedStyle.name,
      } as const;

      if (scope === "style") {
        const enabledNonEmpty = confirmedBlocks.filter(
          (b) => b.enabled && b.content.trim().length > 0,
        );
        if (enabledNonEmpty.length === 0) {
          return {
            ok: false,
            reason: "empty",
            message: isZh
              ? "没有已启用且含内容的类块，请先启用或补充内容。"
              : "No enabled blocks with content to send.",
          };
        }
        const source: ForgeSource = {
          ...baseSource,
          blockIds: null,
          ranges: [],
        };
        return {
          ok: true,
          material: {
            source,
            title: buildEditorForgeTitle(confirmedStyle.name, "style", enabledNonEmpty, [], isZh),
            blockIdMap: blockIdMap.size > 0 ? blockIdMap : undefined,
          },
        };
      }

      if (scope === "blocks") {
        const resolved: DistillBlock[] = [];
        const seen = new Set<string>();
        for (const rawId of requestedBlockIds) {
          const blk = resolveBlock(rawId);
          if (!blk || !blk.enabled || blk.content.trim().length === 0) continue;
          if (seen.has(blk.id)) continue;
          seen.add(blk.id);
          resolved.push(blk);
        }
        if (resolved.length === 0) {
          return {
            ok: false,
            reason: "empty",
            message: isZh
              ? "请至少选择一个已启用且非空的类块。"
              : "Select at least one enabled, non-empty block.",
          };
        }
        const source: ForgeSource = {
          ...baseSource,
          blockIds: resolved.map((b) => b.id),
          ranges: [],
        };
        return {
          ok: true,
          material: {
            source,
            title: buildEditorForgeTitle(confirmedStyle.name, "blocks", resolved, [], isZh),
            blockIdMap: blockIdMap.size > 0 ? blockIdMap : undefined,
          },
        };
      }

      const verifiedSpans: ForgeSpan[] = [];
      const spanBlockIds: string[] = [];
      const seenBlockIds = new Set<string>();
      for (const span of capturedSpans) {
        const blk = resolveBlock(span.blockId);
        if (!blk || !blk.enabled) {
          return {
            ok: false,
            reason: "error",
            message: isZh
              ? "所选类块状态已变化，请关闭后重新选段。"
              : "A selected block changed during save; please re-select the passage.",
          };
        }
        if (
          span.start < 0 ||
          span.end <= span.start ||
          span.end > blk.content.length ||
          blk.content.slice(span.start, span.end) !== span.quote
        ) {
          return {
            ok: false,
            reason: "error",
            message: isZh
              ? "保存同步后选段内容已变化，请关闭后重新框选再送入。"
              : "The selected text changed after syncing; please re-select before sending.",
          };
        }
        if (!seenBlockIds.has(blk.id)) {
          seenBlockIds.add(blk.id);
          spanBlockIds.push(blk.id);
        }
        verifiedSpans.push({
          ...span,
          blockId: blk.id,
        });
      }
      if (verifiedSpans.length === 0) {
        return {
          ok: false,
          reason: "empty",
          message: isZh
            ? "当前选段为空或位于已停用类块中。"
            : "Selection is empty or inside a disabled block.",
        };
      }
      const source: ForgeSource = {
        ...baseSource,
        blockIds: spanBlockIds,
        ranges: verifiedSpans,
      };
      return {
        ok: true,
        material: {
          source,
          title: buildEditorForgeTitle(confirmedStyle.name, "selection", [], verifiedSpans, isZh),
          blockIdMap: blockIdMap.size > 0 ? blockIdMap : undefined,
        },
      };
    },
    [flushSave, forgeDialogState.capturedBlocks, isZh],
  );

  const handleForgeSessionCreated = React.useCallback(
    (method: ForgeMethod, sessionId: string) => {
      setForgeDialogState((prev) => ({ ...prev, open: false }));
      void queryClient.invalidateQueries({
        queryKey: FORGE_QUERY_KEYS.library(method, false),
      });
      writeLastDistillSurface({ view: "forge", method, sessionId });
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          next.delete("view");
          next.delete("furnace");
          next.delete("run");
          next.delete("style");
          next.delete("draft");
          next.delete("tab");
          next.delete("group");
          next.delete("round");
          next.delete("piece");
          next.delete("trialCandidate");
          next.delete("trialVersion");
          next.delete("step");
          next.set("method", method);
          next.set("session", sessionId);
          return next;
        },
        { replace: false },
      );
    },
    [queryClient, setSearchParams],
  );

  return (
    <div className="space-y-3" data-testid="distill-editor-panel">
      {review}
      <PublicationConflictsBanner styleId={style?.id} />
      {/* Name input for brand-new manual styles not saved yet */}
      {!style && (
        <SettingsField label={t("source.nameLabel")} hint={t("source.emptyInputHint")}>
          <Input
            value={styleName}
            onChange={(event) => {
              const nextName = event.target.value;
              editSeqRef.current += 1;
              styleNameRef.current = nextName;
              setStyleName(nextName);
              persistDraftState(
                blocksRef.current,
                nextName,
                viewModeRef.current,
                selectionRef.current,
              );
              if (hasMeaningfulDraft(nextName, blocksRef.current)) {
                setSaveStatus("dirty");
                scheduleAutosave();
              } else {
                setSaveStatus("idle");
              }
            }}
            placeholder={t("source.namePlaceholder")}
          />
        </SettingsField>
      )}

      {/* Compact single-row editor toolbar */}
      <div className="flex flex-wrap items-center gap-2 rounded-lg border bg-card/70 px-2.5 py-2">
        <DistillSegmented
          value={viewMode}
          onChange={handleViewModeChange}
          ariaLabel={isZh ? "编辑视图" : "Editor view"}
          options={[
            { value: "whole", label: t("editor.viewWhole") },
            { value: "blocks", label: t("editor.viewBlocks") },
          ]}
        />

        <div className="flex items-center gap-0.5">
          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            className={TOUCH_ICON_CLASS}
            disabled={!historyState.canUndo}
            onClick={handleUndo}
            aria-label={t("editor.undo")}
            title={`${t("editor.undo")} (Ctrl+Z)`}
          >
            <Undo2 className="size-4" />
          </Button>
          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            className={TOUCH_ICON_CLASS}
            disabled={!historyState.canRedo}
            onClick={handleRedo}
            aria-label={t("editor.redo")}
            title={`${t("editor.redo")} (Ctrl+Shift+Z)`}
          >
            <Redo2 className="size-4" />
          </Button>
        </div>

        {/* Fixed-height save status slot so saving/saved transitions never shift layout */}
        <div
          className="flex min-h-8 min-w-[76px] items-center gap-1.5 text-xs text-muted-foreground"
          role="status"
          aria-live="polite"
        >
          {saveStatus === "saving" && (
            <span className="inline-flex items-center gap-1">
              <Loader2 className="size-3.5 motion-safe:animate-spin" />
              <span>{t("editor.saving")}</span>
            </span>
          )}
          {saveStatus === "saved" && !dirty && (
            <span className="inline-flex items-center gap-1 text-emerald-600 dark:text-emerald-400">
              <Check className="size-3.5" />
              <span>{t("editor.saved")}</span>
            </span>
          )}
          {saveStatus === "dirty" && (
            <Button
              type="button"
              variant="ghost"
              size="xs"
              onClick={() => void flushSave()}
              className="h-7 px-2 text-xs"
            >
              <Save className="size-3.5" />
              <span>{t("editor.dirtyUnsaved")}</span>
            </Button>
          )}
          {saveStatus === "error" && (
            <Button
              type="button"
              variant="destructive"
              size="xs"
              onClick={() => void flushSave()}
              className="h-7 px-2 text-xs"
            >
              <RefreshCw className="size-3.5" />
              <span>{t("editor.retrySave")}</span>
            </Button>
          )}
          {saveStatus === "conflict" && conflict && (
            <Button
              type="button"
              variant="outline"
              size="xs"
              onClick={() => setConflictDialogOpen(true)}
              className="h-7 border-amber-500/60 px-2 text-xs text-amber-700 dark:text-amber-300"
            >
              <AlertTriangle className="size-3.5" />
              <span>{t("editor.conflictTitle")}</span>
            </Button>
          )}
        </div>

        <div className="ml-auto flex items-center gap-1.5">
          {isFinalizedClean && (
            <Badge variant="secondary" className="text-[11px] text-primary">
              <CheckCircle2 className="mr-0.5 size-3" />
              {t("editor.finalizedBadge")}
            </Badge>
          )}
          {isFinalizedDirty && (
            <Badge
              variant="outline"
              className="border-amber-500/50 text-[11px] text-amber-700 dark:text-amber-300"
            >
              {t("editor.unfinalizedBadge")}
            </Badge>
          )}

          {resolvedCandidates && (
            <Button
              type="button"
              variant="secondary"
              size="xs"
              className={TOUCH_BTN_CLASS}
              onClick={() => setCandidateOpen(true)}
            >
              <Sparkles className="size-3.5 text-primary" />
              <span>{t("editor.candidates")}</span>
            </Button>
          )}
        </div>
      </div>

      {/* Dedicated selection action bar (appears only when text is selected; never mutates bottom bar) */}
      {hasNonEmptySelection && (
        <div
          data-testid="distill-selection-bar"
          className="flex items-center gap-1.5 overflow-x-auto rounded-lg border border-primary/25 bg-primary/5 px-2.5 py-1.5"
        >
          <span className="shrink-0 text-xs font-medium text-primary">
            {isZh ? "选段操作" : "Selection"}
          </span>
          <Button
            type="button"
            variant="ghost"
            size="xs"
            className={cn("shrink-0", TOUCH_BTN_CLASS)}
            onMouseDown={(event) => event.preventDefault()}
            onClick={() => void handleCopySelection()}
          >
            <Copy className="size-3.5" />
            <span>{isZh ? "复制选段" : "Copy selection"}</span>
          </Button>
          {style && (
            <Button
              type="button"
              variant="outline"
              size="xs"
              className={cn("shrink-0", TOUCH_BTN_CLASS)}
              onMouseDown={(event) => event.preventDefault()}
              onClick={() => void openAdjustFlow("selection")}
            >
              <Sparkles className="size-3.5 text-primary" />
              <span>{isZh ? "AI 调整选段" : "AI Adjust selection"}</span>
            </Button>
          )}
          {hasSendableSelection && (
            <Button
              type="button"
              variant="outline"
              size="xs"
              className={cn("shrink-0", TOUCH_BTN_CLASS)}
              onMouseDown={(event) => event.preventDefault()}
              onClick={() => openForgeDialogFromToolbar(false)}
            >
              <FurnaceGlyph className="size-3.5" />
              <span>{isZh ? "选段送去炼" : "Send selection to Forge"}</span>
            </Button>
          )}
          {onAddToFurnace && (
            <Button
              type="button"
              variant="ghost"
              size="xs"
              className={cn("shrink-0", TOUCH_BTN_CLASS)}
              onMouseDown={(event) => event.preventDefault()}
              onClick={() => void handleAddToFurnaceFromEditor("selection")}
            >
              <Flame className="size-3.5" />
              <span>{tf("entry.addSelectionToFurnace")}</span>
            </Button>
          )}
        </div>
      )}

      {/* Save error banner with retained local draft, retry, refresh, and save-as-copy */}
      {saveStatus === "error" && saveErrorText && (
        <div
          role="alert"
          className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
        >
          <span>{saveErrorText}</span>
          <div className="flex flex-wrap items-center gap-1.5">
            <Button
              type="button"
              variant="outline"
              size="xs"
              disabled={conflictBusy}
              onClick={() => void handleSaveDraftAsCopy()}
            >
              <CopyPlus className="size-3" />
              <span>{t("editor.conflictSaveCopy")}</span>
            </Button>
            <Button type="button" variant="outline" size="xs" onClick={() => void onRefreshStyle()}>
              {t("common.refresh")}
            </Button>
            <Button type="button" variant="destructive" size="xs" onClick={() => void flushSave()}>
              <RefreshCw className="size-3" />
              <span>{t("editor.retrySave")}</span>
            </Button>
          </div>
        </div>
      )}

      {/* Concurrent conflict banner (kept visible whenever unresolved) */}
      {conflict && (
        <div
          role="alert"
          className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-amber-500/50 bg-amber-500/10 px-3 py-2 text-xs"
        >
          <div className="flex items-center gap-2">
            <AlertTriangle className="size-4 shrink-0 text-amber-600 dark:text-amber-400" />
            <span>{t("editor.conflictDesc")}</span>
          </div>
          <Button
            type="button"
            variant="outline"
            size="xs"
            onClick={() => setConflictDialogOpen(true)}
          >
            {t("editor.conflictTitle")}
          </Button>
        </div>
      )}

      {/* Active AI adjustment banner */}
      {activeAdjustWork && activeAdjustWork.workId !== dismissedAdjustWorkId && (
        <DistillAdjustBanner
          work={activeAdjustWork}
          onOpenCandidate={(candId) => {
            setFocusedCandidateId(candId);
            setDismissedAdjustWorkId(activeAdjustWork.workId);
            setCandidateOpen(true);
            if (styleId) {
              void queryClient.invalidateQueries({
                queryKey: DISTILL_QUERY_KEYS.candidates(styleId),
              });
            }
          }}
          onStop={(wid) => {
            void distillAdjustApi
              .stopWork(wid)
              .then((next) =>
                setActiveAdjustWork((prev) => acceptMonotonicAdjustmentWork(prev, next)),
              )
              .catch((err) => toast.error(extractErrorMessage(err, t("editor.saveFailed"))));
          }}
          onRetry={(wid, nonStream) => {
            void distillAdjustApi
              .retryWork(wid, nonStream ? false : undefined)
              .then((next) =>
                setActiveAdjustWork((prev) => acceptMonotonicAdjustmentWork(prev, next)),
              )
              .catch((err) => toast.error(extractErrorMessage(err, t("editor.saveFailed"))));
          }}
          onDismiss={() => setDismissedAdjustWorkId(activeAdjustWork.workId)}
        />
      )}

      {/* Pending candidate notice bar (zero idle footprint when no candidate exists) */}
      {resolvedCandidates && (
        <div
          data-testid="distill-candidate-banner"
          className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-primary/40 bg-primary/5 px-3 py-2 text-xs"
        >
          <div className="flex flex-wrap items-center gap-2">
            <Sparkles className="size-4 shrink-0 text-primary" />
            <span className="font-medium text-foreground">
              {!resolvedCandidates.candidates[0].isCompleteOutput
                ? t("candidate.incompleteBadge")
                : t("candidate.title")}
            </span>
            <span className="text-muted-foreground">{t("candidate.versionSavedNote")}</span>
          </div>
          <Button type="button" size="xs" onClick={() => setCandidateOpen(true)}>
            <span>{t("job.viewCandidate")}</span>
          </Button>
        </div>
      )}

      {/* Subtle note in whole view ONLY when disabled blocks exist */}
      {viewMode === "whole" && hasDisabledBlocks && (
        <p className="px-1 text-xs text-muted-foreground">{t("editor.disabledInWholeNote")}</p>
      )}

      {/* Primary editor surface */}
      {viewMode === "whole" ? (
        <DistillWholeEditor
          blocks={blocks}
          selection={selection}
          selectionSyncVersion={selectionSyncVersion}
          onDocEdit={(nextBlocks, selBefore, selAfter, groupKey) =>
            commitLocalEdit(nextBlocks, selBefore, selAfter, groupKey, false)
          }
          onSelectionChange={(nextSel) => {
            setSelection(nextSel);
          }}
          onComposingChange={handleComposingChange}
          onUndo={handleUndo}
          onRedo={handleRedo}
        />
      ) : (
        <DistillBlocksEditor
          blocks={blocks}
          selection={selection}
          selectionSyncVersion={selectionSyncVersion}
          canFinalizeBlock={Boolean(style && !isUnfiled)}
          onBlockContentChange={handleBlockContentChange}
          onBlockTitleChange={handleBlockTitleChange}
          onBlockToggleEnabled={handleBlockToggleEnabled}
          onBlockMove={handleBlockMove}
          onBlockAdd={handleBlockAdd}
          onBlockDelete={handleBlockDelete}
          onAdjustBlock={style ? (blockId) => void openAdjustFlow("block", [blockId]) : undefined}
          onAddBlockToFurnace={
            onAddToFurnace
              ? (blockId) => void handleAddToFurnaceFromEditor("block", blockId)
              : undefined
          }
          onSendBlockToForge={openForgeDialogForBlock}
          onReExtractBlock={(blockId) => void handleReExtractBlock(blockId)}
          onFinalizeBlock={(blockId) => void handleFinalize([blockId])}
          onSelectionChange={(nextSel) => {
            setSelection(nextSel);
          }}
          onComposingChange={handleComposingChange}
          onUndo={handleUndo}
          onRedo={handleRedo}
        />
      )}

      {/* Fixed sticky bottom action bar (labels & order never mutate when text is selected) */}
      <div
        data-testid="distill-editor-bottom-bar"
        className="sticky bottom-0 z-10 flex flex-wrap items-center gap-1.5 border-t bg-background/95 py-2.5 backdrop-blur"
      >
        <Button
          type="button"
          variant="outline"
          size="sm"
          className={TOUCH_BTN_CLASS}
          onClick={() => void handleCopyAll()}
        >
          <Copy className="size-4" />
          <span>{t("editor.copyAll")}</span>
        </Button>

        {style && (
          <Button
            type="button"
            variant="outline"
            size="sm"
            className={TOUCH_BTN_CLASS}
            onClick={() => void openAdjustFlow("full")}
          >
            <Sparkles className="size-4 text-primary" />
            <span>{isZh ? "AI 调整" : "AI Adjust"}</span>
          </Button>
        )}

        <BlockedActionButton
          type="button"
          variant="outline"
          size="sm"
          blockedReason={
            !hasEnabledBlockContent
              ? isZh
                ? "请先写入至少一块已启用内容再送去炼"
                : "Write at least one enabled block before sending to Forge"
              : null
          }
          onClick={() => openForgeDialogFromToolbar(true)}
        >
          <FurnaceGlyph className="size-4" />
          <span>{t("library.sendToForge")}</span>
        </BlockedActionButton>

        {style && (
          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <Button
                type="button"
                variant="outline"
                size="sm"
                className={TOUCH_BTN_CLASS}
                aria-label={t("library.more")}
              >
                <MoreHorizontal className="size-4" />
                <span>{t("library.more")}</span>
              </Button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="start">
              <DropdownMenuItem onSelect={() => setVersionsOpen(true)}>
                <History className="size-4" />
                <span>{t("editor.versions")}</span>
              </DropdownMenuItem>
              {onOpenTrialTab && (
                <DropdownMenuItem
                  onSelect={() => {
                    void flushSave().then((outcome) => {
                      if (outcome.status === "failed") {
                        toast.error(outcome.message);
                        return;
                      }
                      if (outcome.status !== "conflict") {
                        onOpenTrialTab();
                      }
                    });
                  }}
                >
                  <FlaskConical className="size-4" />
                  <span>{t("editor.trial")}</span>
                </DropdownMenuItem>
              )}
              {onAddToFurnace && hasAnyBlockContent && (
                <DropdownMenuItem
                  onSelect={() => void handleAddToFurnaceFromEditor("style")}
                >
                  <Flame className="size-4" />
                  <span>{tf("entry.addToFurnace")}</span>
                </DropdownMenuItem>
              )}
              {!isUnfiled && (
                <DropdownMenuItem onSelect={() => void handleReExtractBlock()}>
                  <Sparkles className="size-4" />
                  <span>{t("editor.reExtractAll")}</span>
                </DropdownMenuItem>
              )}
              {style.finalizedVersionId && !isUnfiled && (
                <>
                  <DropdownMenuSeparator />
                  <DropdownMenuItem
                    disabled={finalizing}
                    onSelect={() => void handleUndoFinalize()}
                  >
                    <XCircle className="size-4" />
                    <span>{t("editor.unfinalize")}</span>
                  </DropdownMenuItem>
                </>
              )}
            </DropdownMenuContent>
          </DropdownMenu>
        )}

        <div className="ml-auto flex items-center gap-2">
          {!style ? (
            <>
              <span className="hidden text-xs text-muted-foreground sm:inline">
                {t("editor.manualCreateHint", {
                  defaultValue: isZh
                    ? "有输入后自动保存，空白返回不留空项。"
                    : "Saves automatically once you enter content; leaving blank creates nothing.",
                })}
              </span>
              <BlockedActionButton
                type="button"
                size="sm"
                busy={saveStatus === "saving"}
                blockedReason={
                  !hasMeaningfulDraft(styleName, blocks)
                    ? isZh
                      ? "先填文风名称或任意正文，再保存"
                      : "Enter a style name or some content before saving"
                    : null
                }
                onClick={() => void flushSave()}
              >
                {saveStatus === "saving" ? (
                  <Loader2 className="size-4 motion-safe:animate-spin" />
                ) : (
                  <Save className="size-4" />
                )}
                <span>{saveStatus === "saving" ? t("editor.saving") : t("common.save")}</span>
              </BlockedActionButton>
            </>
          ) : (
            !isUnfiled && (
              <Button
                type="button"
                variant={isFinalizedClean ? "outline" : "default"}
                size="sm"
                disabled={finalizing}
                className={cn(
                  !isFinalizedClean && PRIMARY_BTN_CLASS,
                  TOUCH_BTN_CLASS,
                )}
                onClick={() => void handleFinalize()}
              >
                {finalizing ? (
                  <Loader2 className="size-4 motion-safe:animate-spin" />
                ) : (
                  <CheckCircle2 className="size-4" />
                )}
                <span>{t("editor.finalize")}</span>
              </Button>
            )
          )}
        </div>
      </div>

      {/* Send Style / Blocks / Selection to Forge Dialog */}
      <DistillEditorForgeDialog
        open={forgeDialogState.open}
        onOpenChange={(open) => setForgeDialogState((prev) => ({ ...prev, open }))}
        blocks={blocks}
        styleName={style?.name ?? styleName}
        hasUnsavedChanges={dirty}
        hasActiveConflict={conflict !== null}
        allowExtract={Boolean(style && !isUnfiled)}
        initialScope={forgeDialogState.initialScope}
        initialBlockIds={forgeDialogState.initialBlockIds}
        capturedSelectionSpans={forgeDialogState.capturedSpans}
        onOpenConflict={() => setConflictDialogOpen(true)}
        onRefreshStyle={onRefreshStyle}
        onPrepareSource={prepareForgeSource}
        onSessionCreated={handleForgeSessionCreated}
      />

      {/* Conflict Resolution Dialog */}
      <DistillConflictDialog
        open={conflictDialogOpen}
        conflict={conflict}
        busy={conflictBusy}
        onOpenChange={setConflictDialogOpen}
        onResolve={handleResolveConflict}
        onSaveCopy={handleSaveConflictCopy}
      />

      {/* Version History & Diff Dialog */}
      {style && (
        <DistillVersionPanel
          open={versionsOpen}
          style={style}
          currentBlocks={blocks}
          onOpenChange={setVersionsOpen}
          onBeforeMutate={flushSave}
          onStyleUpdated={applyExternalStyleResult}
          onStyleCreated={onStyleCreated}
          onRevisionConflict={handleRevisionConflict}
          onTrialVersion={
            onOpenTrialTab ? (versionId) => onOpenTrialTab({ versionId }) : undefined
          }
        />
      )}

      {/* AI Adjustment Dialog */}
      {style && (
        <DistillAdjustDialog
          open={adjustDialogState.open}
          style={style}
          initialScopeMode={adjustDialogState.scopeMode}
          initialSelection={selection}
          initialTargetBlockIds={adjustDialogState.targetBlockIds}
          sourceCandidate={adjustDialogState.sourceCandidate ?? null}
          onOpenChange={(open) =>
            setAdjustDialogState((prev) => ({ ...prev, open }))
          }
          onOpenSourceTab={() => onOpenSourceTab()}
          onWorkStarted={(work) => {
            setDismissedAdjustWorkId(null);
            setActiveAdjustWork(work);
          }}
        />
      )}

      {/* Candidate Review, Manual Split & Item-by-Item Adoption Dialog */}
      {style && resolvedCandidates && (
        <DistillCandidatePanel
          open={candidateOpen}
          style={style}
          candidates={resolvedCandidates.candidates}
          initialCandidateId={focusedCandidateId}
          isSyntheticPartial={resolvedCandidates.isSyntheticPartial}
          currentBlocks={blocks}
          baseVersionBlocks={baseVersionDetailQuery.data?.snapshot.blocks ?? null}
          onOpenChange={setCandidateOpen}
          onBeforeMutate={flushSave}
          onStyleUpdated={(updated, context) => {
            const clean = applyExternalStyleResult(updated, context);
            void queryClient.invalidateQueries({
              queryKey: DISTILL_QUERY_KEYS.versions(updated.id),
            });
            return clean;
          }}
          onStyleCreated={onStyleCreated}
          onPartialConflict={handlePartialConflictResult}
          onRevisionConflict={handleRevisionConflict}
          onCandidateChanged={() => {
            void queryClient.invalidateQueries({
              queryKey: DISTILL_QUERY_KEYS.candidates(style.id),
            });
          }}
          onCandidateDiscarded={() => {
            if (resolvedCandidates.isSyntheticPartial && activeJob) {
              setDismissedPartialKey(`${activeJob.id}:${activeJob.attempt}`);
            } else {
              void queryClient.invalidateQueries({
                queryKey: DISTILL_QUERY_KEYS.candidates(style.id),
              });
              void onRefreshStyle();
            }
          }}
          onReExtractBlock={(blockId) => void handleReExtractBlock(blockId)}
          onContinueAdjustCandidate={(cand) => {
            setCandidateOpen(false);
            void openAdjustFlow("full", undefined, cand);
          }}
          onTrialCandidate={
            onOpenTrialTab ? (candidateId) => onOpenTrialTab({ candidateId }) : undefined
          }
        />
      )}
    </div>
  );
}

export default DistillEditorPanel;
