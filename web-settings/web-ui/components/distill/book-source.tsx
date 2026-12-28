import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  ArrowDown,
  ArrowUp,
  Ban,
  BookOpen,
  ChevronDown,
  ChevronUp,
  ClipboardPaste,
  FileDown,
  FileScan,
  Languages,
  Loader2,
  MoreHorizontal,
  Pencil,
  Plus,
  RefreshCw,
  RotateCcw,
  Sparkles,
  Trash2,
  Upload,
  X,
} from "lucide-react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuSeparator,
  DropdownMenuSub,
  DropdownMenuSubContent,
  DropdownMenuSubTrigger,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { Input } from "~/components/ui/input";
import { cn } from "~/lib/utils";
import { createId } from "@overlay/lib/id";
import {
  DistillSegmented,
  PRIMARY_BTN_CLASS,
  TOUCH_BTN_CLASS,
} from "./library-surface";
import {
  distillApi,
  extractDistillErrorInfo,
  extractDistillMaterialConflict,
} from "@overlay/lib/distill";
import { resolveBlockDisplayTitle } from "@overlay/lib/distill-library";
import { DISTILL_QUERY_KEYS } from "@overlay/lib/distill-state";
import type {
  DistillBatchMode,
  DistillBatchOptions,
  DistillCapacity,
  DistillMaterial,
  DistillMaterialEdit,
  DistillMaterialIssue,
  DistillMaterialSection,
  DistillModelSelection,
  DistillSampling,
  DistillSamplingMode,
  DistillStyleDetail,
  DistillTemplateBlock,
  DistillTextRange,
} from "@overlay/lib/distill-types";
import {
  BookContentsDialog,
  findSectionIndexForOffset,
  formatCharCount,
  formatTokenCount,
  getSelectedMaterialStats,
  sectionDisplayTitle,
} from "./book-contents-dialog";
import type {
  DistillMarkdownRefineMode,
  DistillMultiMaterialMode,
} from "./distill-extension-contracts";
import {
  computeAllowedRanges,
  computeEffectiveMaterialRangesForRun,
  computeMultiMaterialSampleRanges,
  computeParticipatingMaterialsForRun,
  createRandomSamplingSeed,
  doesMaterialParticipateInAssignedMode,
  estimateMultiMaterialManualBatchCount,
  estimateTokensForRanges,
  getMaterialSampling,
  intersectRanges,
  isTaskSamplingActive,
  normalizeRanges,
  normalizeSamplingSeed,
  sortMaterialsByOrder,
  subtractRanges,
  sumRangeChars,
} from "./distill-ranges";
import { formatDistillApiError } from "./job-banner";
import { DistillMarkdownRefineDialog } from "./markdown-refine-dialog";
import { MaterialSamplingPanel, PasteMaterialDialog } from "./material-sampling-panel";
import { DistillPdfProofreadDialog } from "./pdf-proofread-dialog";

const ACCEPTED_BOOK_TYPES =
  ".epub,.txt,.md,.markdown,.html,.htm,.xhtml,.docx,.doc,.pdf,application/epub+zip,application/vnd.openxmlformats-officedocument.wordprocessingml.document,application/msword,application/pdf,text/plain,text/markdown,text/html";

const SELECT_DEBOUNCE_MS = 300;
const NO_MATERIALS: DistillMaterial[] = [];
const MIN_AUTO_BATCH_TOKENS = 2_000;

export function estimateManualBatchCount(
  sections: readonly DistillMaterialSection[],
  maxTokens: number | null | undefined,
  maxChapters: number | null | undefined,
): number | null {
  const tokenLimit = typeof maxTokens === "number" && maxTokens > 0 ? maxTokens : null;
  const chapterLimit = typeof maxChapters === "number" && maxChapters > 0 ? maxChapters : null;
  if (tokenLimit === null && chapterLimit === null) return null;

  let batches = 0;
  let openTokens = 0;
  let openChapters = 0;

  const close = () => {
    if (openChapters === 0) return;
    batches += 1;
    openTokens = 0;
    openChapters = 0;
  };

  for (const section of sections) {
    if (!section.selected || section.end <= section.start) continue;
    const tooManyTokens =
      tokenLimit !== null && openChapters > 0 && openTokens + section.tokens > tokenLimit;
    const tooManyChapters = chapterLimit !== null && openChapters >= chapterLimit;
    if (tooManyTokens || tooManyChapters) close();
    if (tokenLimit !== null && section.tokens > tokenLimit) {
      batches += Math.ceil(section.tokens / tokenLimit);
    } else {
      openTokens += section.tokens;
      openChapters += 1;
    }
  }
  close();
  return batches;
}

function stripFileExtension(fileName: string): string {
  const dot = fileName.lastIndexOf(".");
  if (dot <= 0) return fileName.trim();
  return fileName.slice(0, dot).trim() || fileName.trim();
}

function resolveBookImportError(
  t: TFunction<"distill">,
  error: unknown,
  isZh: boolean,
): { message: string; canRetrySameFile: boolean } {
  const { errorCode } = extractDistillErrorInfo(error);
  switch ((errorCode ?? "").toLowerCase()) {
    case "book_unsupported":
      return { message: t("book.errorUnsupported"), canRetrySameFile: false };
    case "book_encrypted":
      return { message: t("book.errorEncrypted"), canRetrySameFile: false };
    case "book_too_large":
      return { message: t("book.errorTooLarge"), canRetrySameFile: false };
    case "book_damaged":
      return { message: t("book.errorDamaged"), canRetrySameFile: false };
    case "book_empty":
      return { message: t("book.errorEmpty"), canRetrySameFile: false };
    default:
      return {
        message: formatDistillApiError(t, error, "book.errorImportFailed", isZh),
        canRetrySameFile: true,
      };
  }
}

function formatIssueMessage(
  issue: DistillMaterialIssue,
  material: DistillMaterial,
  t: TFunction<"distill">,
): string {
  const fallbackSectionLabel = () => {
    const idx = findSectionIndexForOffset(material.sections, issue.offset);
    const sec = material.sections[idx];
    return sec ? sectionDisplayTitle(sec, idx, t) : t("book.untitledPart", { index: idx + 1 });
  };

  switch (issue.kind) {
    case "missing_file":
      return t("book.issueMissingFile", { detail: issue.detail || material.fileName });
    case "unreadable":
      return t("book.issueUnreadable", { detail: issue.detail || material.fileName });
    case "empty_section":
      return t("book.issueEmptySection", { detail: issue.detail.trim() || fallbackSectionLabel() });
    case "garbled":
      return t("book.issueGarbled", {
        detail: issue.detail.trim() || fallbackSectionLabel(),
        count: issue.count,
      });
  }
}

function tryExtractPdfPageNumber(detail: string): number | null {
  const match = /\b(\d{1,5})\b/.exec(detail);
  if (!match) return null;
  const page = Number.parseInt(match[1], 10);
  return Number.isFinite(page) && page >= 1 ? page : null;
}

export interface BookImportEntry {
  id: string;
  fileName: string;
  file: File;
  append: boolean;
  status: "importing" | "error";
  message?: string;
  canRetrySameFile?: boolean;
}

export interface MaterialConflictNotice {
  materialId: string;
  title: string;
  revision: number;
}

export interface UseDistillMaterialsOptions {
  styleId: string | null;
  styleRevision: number | null;
  modelId: string | null;
  ensureStyleForImport: (
    autoNameIfEmpty: string,
  ) => Promise<{ style: DistillStyleDetail; autoNamed: boolean } | null>;
  onAutoNameImportedBook: (autoNameBaseline: string, bookTitle: string) => void;
}

export interface DistillMaterialsController {
  materials: DistillMaterial[];
  activeMaterials: DistillMaterial[];
  activeMaterial: DistillMaterial | null;
  loading: boolean;
  capacity: DistillCapacity | null;
  importEntries: BookImportEntry[];
  isImporting: boolean;
  busyEdit: boolean;
  switchingCharset: boolean;
  hasPendingEdits: boolean;
  conflictedMaterials: MaterialConflictNotice[];
  clearMaterialConflict: (materialId?: string) => void;
  refreshMaterials: () => Promise<DistillMaterial[]>;
  importFiles: (files: File[], options?: { append?: boolean }) => Promise<void>;
  importFile: (
    file: File,
    existingMaterialId?: string,
    options?: { append?: boolean },
  ) => Promise<void>;
  retryImportEntry: (materialId: string) => void;
  dismissImportEntry: (materialId: string) => void;
  cancelImports: () => void;
  pasteNamedMaterial: (
    title: string,
    text: string,
    existingMaterialId?: string,
  ) => Promise<DistillMaterial | null>;
  activateMaterial: (materialId: string | null) => Promise<DistillMaterial[] | null>;
  setMaterialActive: (materialId: string, active: boolean) => Promise<DistillMaterial | null>;
  moveMaterial: (materialId: string, orderIndex: number) => Promise<DistillMaterial | null>;
  setMaterialBlocks: (materialId: string, blockIds: string[]) => Promise<DistillMaterial | null>;
  applySamplingAcrossActive: (next: {
    mode: DistillSamplingMode;
    count: number;
    length: number;
    seed?: number;
  }) => Promise<void>;
  addManualSampleRange: (
    materialId: string,
    range: DistillTextRange,
  ) => Promise<DistillMaterial | null>;
  removeSampleRange: (
    materialId: string,
    range: DistillTextRange,
  ) => Promise<DistillMaterial | null>;
  addExcludedRange: (
    materialId: string,
    range: DistillTextRange,
  ) => Promise<DistillMaterial | null>;
  removeExcludedRange: (
    materialId: string,
    range: DistillTextRange,
  ) => Promise<DistillMaterial | null>;
  confirmRangesReviewed: (materialId: string) => Promise<DistillMaterial | null>;
  removeMaterial: (material: DistillMaterial) => Promise<void>;
  queueSelect: (materialId: string, selectedIndexes: number[]) => void;
  runEdit: (materialId: string, edit: DistillMaterialEdit) => Promise<DistillMaterial | null>;
  changeCharset: (materialId: string, charset: string) => Promise<DistillMaterial | null>;
  applyExternalMaterialUpdate: (updated: DistillMaterial) => void;
  flushPendingEdits: () => Promise<{
    activeMaterials: DistillMaterial[];
    activeMaterial: DistillMaterial | null;
    conflicted: boolean;
  }>;
  refreshCapacity: () => void;
}

export function useDistillMaterials({
  styleId,
  styleRevision,
  modelId,
  ensureStyleForImport,
  onAutoNameImportedBook,
}: UseDistillMaterialsOptions): DistillMaterialsController {
  const { t, i18n } = useTranslation("distill");
  const isZh = i18n.language.startsWith("zh");
  const queryClient = useQueryClient();

  const materialsQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.materials(styleId ?? ""),
    queryFn: ({ signal }) => distillApi.listMaterials(styleId!, { signal }),
    enabled: Boolean(styleId),
    retry: false,
  });

  const serverMaterials = materialsQuery.data ?? NO_MATERIALS;
  const [optimisticSelections, setOptimisticSelections] = React.useState<
    Record<string, number[]>
  >({});
  const [importEntries, setImportEntries] = React.useState<BookImportEntry[]>([]);
  const [busyEdit, setBusyEdit] = React.useState(false);
  const [switchingCharset, setSwitchingCharset] = React.useState(false);
  const [pendingCount, setPendingCount] = React.useState(0);
  const [conflictedMaterials, setConflictedMaterials] = React.useState<MaterialConflictNotice[]>(
    [],
  );

  const mountedRef = React.useRef(true);
  React.useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  const latestStyleIdRef = React.useRef(styleId);
  latestStyleIdRef.current = styleId;
  const latestMaterialsRef = React.useRef<DistillMaterial[]>(serverMaterials);
  latestMaterialsRef.current = serverMaterials;

  const editQueueRef = React.useRef<Promise<void>>(Promise.resolve());
  const pendingSelectRef = React.useRef<Map<string, number[]>>(new Map());
  const selectTimerRef = React.useRef<ReturnType<typeof setTimeout> | null>(null);
  const importAbortRef = React.useRef<AbortController | null>(null);

  // Reset optimistic state when switching to a different style.
  const prevStyleIdRef = React.useRef(styleId);
  React.useEffect(() => {
    if (prevStyleIdRef.current !== styleId) {
      const savedByImport = prevStyleIdRef.current === null && importAbortRef.current !== null;
      prevStyleIdRef.current = styleId;
      if (selectTimerRef.current !== null) {
        clearTimeout(selectTimerRef.current);
        selectTimerRef.current = null;
      }
      pendingSelectRef.current.clear();
      setPendingCount(0);
      setOptimisticSelections({});
      setConflictedMaterials([]);
      if (!savedByImport) {
        importAbortRef.current?.abort();
        setImportEntries([]);
      }
    }
  }, [styleId]);

  const updateMaterialsCache = React.useCallback(
    (targetStyleId: string, updater: (prev: DistillMaterial[]) => DistillMaterial[]) => {
      const next = sortMaterialsByOrder(
        updater(
          queryClient.getQueryData<DistillMaterial[]>(DISTILL_QUERY_KEYS.materials(targetStyleId)) ??
            latestMaterialsRef.current,
        ),
      );
      queryClient.setQueryData<DistillMaterial[]>(
        DISTILL_QUERY_KEYS.materials(targetStyleId),
        next,
      );
      if (latestStyleIdRef.current === targetStyleId) {
        latestMaterialsRef.current = next;
      }
      return next;
    },
    [queryClient],
  );

  const replaceMaterialInCache = React.useCallback(
    (updated: DistillMaterial) => {
      updateMaterialsCache(updated.styleId, (prev) => {
        const exists = prev.some((item) => item.id === updated.id);
        if (!exists) return [...prev, updated];
        return prev.map((item) => (item.id === updated.id ? updated : item));
      });
    },
    [updateMaterialsCache],
  );

  const recordMaterialConflict = React.useCallback((current: DistillMaterial) => {
    if (!mountedRef.current) return;
    setConflictedMaterials((prev) => {
      const filtered = prev.filter((item) => item.materialId !== current.id);
      return [
        ...filtered,
        {
          materialId: current.id,
          title: current.title || current.fileName,
          revision: current.revision,
        },
      ];
    });
  }, []);

  const clearMaterialConflict = React.useCallback((materialId?: string) => {
    setConflictedMaterials((prev) =>
      materialId ? prev.filter((item) => item.materialId !== materialId) : [],
    );
  }, []);

  const refreshMaterials = React.useCallback(async (): Promise<DistillMaterial[]> => {
    const targetStyleId = latestStyleIdRef.current;
    if (!targetStyleId) return [];
    const list = await distillApi.listMaterials(targetStyleId);
    return updateMaterialsCache(targetStyleId, () => list);
  }, [updateMaterialsCache]);

  const materials = React.useMemo(() => {
    const sorted = sortMaterialsByOrder(serverMaterials);
    if (Object.keys(optimisticSelections).length === 0) return sorted;
    return sorted.map((material) => {
      const override = optimisticSelections[material.id];
      if (!override) return material;
      const chosen = new Set(override);
      return {
        ...material,
        sections: material.sections.map((section, idx) => ({
          ...section,
          selected: chosen.has(idx),
        })),
      };
    });
  }, [optimisticSelections, serverMaterials]);

  const activeMaterials = React.useMemo(
    () => materials.filter((item) => item.active),
    [materials],
  );

  const activeMaterial = activeMaterials[0] ?? null;

  const capacityQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.capacity(styleId ?? "", modelId, styleRevision),
    queryFn: ({ signal }) => distillApi.getCapacity(styleId!, modelId, { signal }),
    enabled: Boolean(styleId) && activeMaterials.length > 0,
    retry: false,
  });

  const enqueueSerial = React.useCallback(<T,>(task: () => Promise<T>): Promise<T> => {
    const next = editQueueRef.current.then(task, task);
    editQueueRef.current = next.then(
      () => undefined,
      () => undefined,
    );
    return next;
  }, []);

  const clearOptimisticFor = React.useCallback((materialId: string) => {
    setOptimisticSelections((prev) => {
      if (!(materialId in prev)) return prev;
      const next = { ...prev };
      delete next[materialId];
      return next;
    });
  }, []);

  const flushSingleSelectLocked = React.useCallback(
    async (materialId: string): Promise<{ conflicted: boolean }> => {
      let conflicted = false;
      while (pendingSelectRef.current.has(materialId)) {
        const sections = pendingSelectRef.current.get(materialId)!;
        pendingSelectRef.current.delete(materialId);
        if (mountedRef.current) setPendingCount(pendingSelectRef.current.size);

        const currentMaterial = latestMaterialsRef.current.find((m) => m.id === materialId);
        if (!currentMaterial) {
          if (mountedRef.current) clearOptimisticFor(materialId);
          break;
        }

        try {
          const updated = await distillApi.editMaterial(materialId, currentMaterial.revision, {
            type: "select",
            sections,
          });
          replaceMaterialInCache(updated);
          clearMaterialConflict(materialId);
          if (!pendingSelectRef.current.has(materialId) && mountedRef.current) {
            clearOptimisticFor(materialId);
          }
        } catch (err) {
          const conflictCurrent = extractDistillMaterialConflict(err);
          if (conflictCurrent) {
            pendingSelectRef.current.delete(materialId);
            if (mountedRef.current) {
              setPendingCount(pendingSelectRef.current.size);
              clearOptimisticFor(materialId);
            }
            replaceMaterialInCache(conflictCurrent);
            recordMaterialConflict(conflictCurrent);
            toast.info(t("book.conflictRefreshed"));
            conflicted = true;
            break;
          }
          if (mountedRef.current) {
            clearOptimisticFor(materialId);
          }
          toast.error(formatDistillApiError(t, err, "common.loadFailed", isZh));
          break;
        }
      }
      return { conflicted };
    },
    [
      clearMaterialConflict,
      clearOptimisticFor,
      isZh,
      recordMaterialConflict,
      replaceMaterialInCache,
      t,
    ],
  );

  const flushPendingEdits = React.useCallback(async (): Promise<{
    activeMaterials: DistillMaterial[];
    activeMaterial: DistillMaterial | null;
    conflicted: boolean;
  }> => {
    if (selectTimerRef.current !== null) {
      clearTimeout(selectTimerRef.current);
      selectTimerRef.current = null;
    }
    return enqueueSerial(async () => {
      let conflicted = false;
      while (pendingSelectRef.current.size > 0) {
        const ids = Array.from(pendingSelectRef.current.keys());
        for (const id of ids) {
          const res = await flushSingleSelectLocked(id);
          if (res.conflicted) conflicted = true;
        }
      }
      const ordered = sortMaterialsByOrder(latestMaterialsRef.current);
      const activeList = ordered.filter((m) => m.active);
      return {
        activeMaterials: activeList,
        activeMaterial: activeList[0] ?? null,
        conflicted,
      };
    });
  }, [enqueueSerial, flushSingleSelectLocked]);

  const queueSelect = React.useCallback(
    (materialId: string, selectedIndexes: number[]) => {
      setOptimisticSelections((prev) => ({ ...prev, [materialId]: selectedIndexes }));
      pendingSelectRef.current.set(materialId, selectedIndexes);
      setPendingCount(pendingSelectRef.current.size);

      if (selectTimerRef.current !== null) {
        clearTimeout(selectTimerRef.current);
      }
      selectTimerRef.current = setTimeout(() => {
        selectTimerRef.current = null;
        void enqueueSerial(async () => {
          const ids = Array.from(pendingSelectRef.current.keys());
          for (const id of ids) {
            await flushSingleSelectLocked(id);
          }
        });
      }, SELECT_DEBOUNCE_MS);
    },
    [enqueueSerial, flushSingleSelectLocked],
  );

  const flushOnUnmountRef = React.useRef(flushPendingEdits);
  flushOnUnmountRef.current = flushPendingEdits;
  React.useEffect(() => {
    return () => {
      importAbortRef.current?.abort();
      if (selectTimerRef.current !== null) {
        clearTimeout(selectTimerRef.current);
        selectTimerRef.current = null;
      }
      if (pendingSelectRef.current.size > 0) {
        void flushOnUnmountRef.current();
      }
    };
  }, []);

  const runEdit = React.useCallback(
    async (materialId: string, edit: DistillMaterialEdit): Promise<DistillMaterial | null> => {
      if (selectTimerRef.current !== null) {
        clearTimeout(selectTimerRef.current);
        selectTimerRef.current = null;
      }
      return enqueueSerial(async () => {
        if (mountedRef.current) setBusyEdit(true);
        try {
          if (pendingSelectRef.current.has(materialId)) {
            const flushRes = await flushSingleSelectLocked(materialId);
            if (flushRes.conflicted) return null;
          }
          const current = latestMaterialsRef.current.find((m) => m.id === materialId);
          if (!current) return null;
          const updated = await distillApi.editMaterial(materialId, current.revision, edit);
          replaceMaterialInCache(updated);
          clearMaterialConflict(materialId);
          return updated;
        } catch (err) {
          const conflictCurrent = extractDistillMaterialConflict(err);
          if (conflictCurrent) {
            pendingSelectRef.current.delete(materialId);
            if (mountedRef.current) {
              setPendingCount(pendingSelectRef.current.size);
              clearOptimisticFor(materialId);
            }
            replaceMaterialInCache(conflictCurrent);
            recordMaterialConflict(conflictCurrent);
            toast.info(t("book.conflictRefreshed"));
            return null;
          }
          toast.error(formatDistillApiError(t, err, "common.loadFailed", isZh));
          return null;
        } finally {
          if (mountedRef.current) setBusyEdit(false);
        }
      });
    },
    [
      clearMaterialConflict,
      clearOptimisticFor,
      enqueueSerial,
      flushSingleSelectLocked,
      isZh,
      recordMaterialConflict,
      replaceMaterialInCache,
      t,
    ],
  );

  const changeCharset = React.useCallback(
    async (materialId: string, charset: string): Promise<DistillMaterial | null> => {
      if (selectTimerRef.current !== null) {
        clearTimeout(selectTimerRef.current);
        selectTimerRef.current = null;
      }
      pendingSelectRef.current.delete(materialId);
      setPendingCount(pendingSelectRef.current.size);
      clearOptimisticFor(materialId);

      return enqueueSerial(async () => {
        if (mountedRef.current) setSwitchingCharset(true);
        try {
          const current = latestMaterialsRef.current.find((m) => m.id === materialId);
          if (!current) return null;
          const updated = await distillApi.changeMaterialCharset(
            materialId,
            current.revision,
            charset,
          );
          replaceMaterialInCache(updated);
          clearMaterialConflict(materialId);
          return updated;
        } catch (err) {
          const conflictCurrent = extractDistillMaterialConflict(err);
          if (conflictCurrent) {
            replaceMaterialInCache(conflictCurrent);
            recordMaterialConflict(conflictCurrent);
            toast.info(t("book.conflictRefreshed"));
            return null;
          }
          toast.error(formatDistillApiError(t, err, "common.loadFailed", isZh));
          return null;
        } finally {
          if (mountedRef.current) setSwitchingCharset(false);
        }
      });
    },
    [
      clearMaterialConflict,
      clearOptimisticFor,
      enqueueSerial,
      isZh,
      recordMaterialConflict,
      replaceMaterialInCache,
      t,
    ],
  );

  const setMaterialActive = React.useCallback(
    (materialId: string, active: boolean) => runEdit(materialId, { type: "active", active }),
    [runEdit],
  );

  const moveMaterial = React.useCallback(
    async (materialId: string, orderIndex: number): Promise<DistillMaterial | null> => {
      const updated = await runEdit(materialId, { type: "move", orderIndex });
      if (updated) {
        // Refresh full list so sibling `orderIndex` values stay synchronized.
        await refreshMaterials().catch(() => undefined);
      }
      return updated;
    },
    [refreshMaterials, runEdit],
  );

  const setMaterialBlocks = React.useCallback(
    (materialId: string, blockIds: string[]) => runEdit(materialId, { type: "blocks", blockIds }),
    [runEdit],
  );

  const applySamplingAcrossActive = React.useCallback(
    async (next: {
      mode: DistillSamplingMode;
      count: number;
      length: number;
      seed?: number;
    }) => {
      await flushPendingEdits();
      const targets = sortMaterialsByOrder(latestMaterialsRef.current).filter((m) => m.active);
      if (targets.length === 0) return;

      const existingSampled = targets
        .map((m) => getMaterialSampling(m))
        .find((s) => s.mode !== "full");
      const baseSeed = existingSampled?.seed ?? getMaterialSampling(targets[0]).seed;
      const effectiveSeed =
        next.mode === "random"
          ? normalizeSamplingSeed(next.seed ?? (baseSeed > 0 ? baseSeed : createRandomSamplingSeed()))
          : (next.seed ?? baseSeed);

      const drawnByMaterialId =
        next.mode === "uniform" || next.mode === "random"
          ? computeMultiMaterialSampleRanges(
              targets,
              next.mode,
              next.count,
              next.length,
              effectiveSeed,
            )
          : null;

      for (const material of targets) {
        const existing = getMaterialSampling(material);
        const allowed = computeAllowedRanges(material);
        let ranges: DistillTextRange[];
        if (next.mode === "full") {
          ranges = [];
        } else if (drawnByMaterialId) {
          ranges = drawnByMaterialId[material.id] ?? [];
        } else {
          ranges = existing.mode === "full" ? [] : intersectRanges(existing.ranges, allowed);
        }

        const sampling: DistillSampling = {
          mode: next.mode,
          count: next.count,
          length: next.length,
          seed: next.mode === "random" ? effectiveSeed : (next.seed ?? existing.seed),
          ranges,
        };
        await runEdit(material.id, { type: "sampling", sampling });
      }
    },
    [flushPendingEdits, runEdit],
  );

  const addManualSampleRange = React.useCallback(
    async (materialId: string, range: DistillTextRange): Promise<DistillMaterial | null> => {
      await flushPendingEdits();
      const orderedActive = sortMaterialsByOrder(latestMaterialsRef.current).filter((m) => m.active);
      const material = latestMaterialsRef.current.find((m) => m.id === materialId);
      if (!material) return null;
      const existing = getMaterialSampling(material);
      const allowed = computeAllowedRanges(material);
      const cleanAdd = intersectRanges([range], allowed);
      if (cleanAdd.length === 0) {
        toast.info(t("sampling.rangeNotInAllowed"));
        return null;
      }
      const baseRanges = existing.mode === "full" ? [] : existing.ranges;
      const merged = normalizeRanges([...baseRanges, ...cleanAdd]);
      const updated = await runEdit(materialId, {
        type: "sampling",
        sampling: {
          ...existing,
          mode: "manual",
          ranges: merged,
        },
      });
      if (updated) {
        // Keep sibling active `full` books at 0 segments so selecting one passage in A never leaks B's full text.
        for (const sibling of orderedActive) {
          if (sibling.id === materialId || sibling.rangesNeedReview) continue;
          const siblingSampling = getMaterialSampling(sibling);
          if (siblingSampling.mode === "full") {
            await runEdit(sibling.id, {
              type: "sampling",
              sampling: {
                ...siblingSampling,
                mode: "manual",
                ranges: [],
              },
            });
          }
        }
      }
      return updated;
    },
    [flushPendingEdits, runEdit, t],
  );

  const removeSampleRange = React.useCallback(
    async (materialId: string, range: DistillTextRange): Promise<DistillMaterial | null> => {
      await flushPendingEdits();
      const material = latestMaterialsRef.current.find((m) => m.id === materialId);
      if (!material) return null;
      const existing = getMaterialSampling(material);
      const remaining = subtractRanges(existing.ranges, [range]);
      // Removing the last sample MUST stay in sampling mode with empty ranges; never fall back to full.
      return runEdit(materialId, {
        type: "sampling",
        sampling: {
          ...existing,
          ranges: remaining,
        },
      });
    },
    [flushPendingEdits, runEdit],
  );

  const addExcludedRange = React.useCallback(
    async (materialId: string, range: DistillTextRange): Promise<DistillMaterial | null> => {
      await flushPendingEdits();
      const material = latestMaterialsRef.current.find((m) => m.id === materialId);
      if (!material) return null;
      const merged = normalizeRanges([...(material.excluded ?? []), range]);
      return runEdit(materialId, { type: "exclude", ranges: merged });
    },
    [flushPendingEdits, runEdit],
  );

  const removeExcludedRange = React.useCallback(
    async (materialId: string, range: DistillTextRange): Promise<DistillMaterial | null> => {
      await flushPendingEdits();
      const material = latestMaterialsRef.current.find((m) => m.id === materialId);
      if (!material) return null;
      const remaining = subtractRanges(material.excluded ?? [], [range]);
      return runEdit(materialId, { type: "exclude", ranges: remaining });
    },
    [flushPendingEdits, runEdit],
  );

  const confirmRangesReviewed = React.useCallback(
    async (materialId: string): Promise<DistillMaterial | null> => {
      await flushPendingEdits();
      return runEdit(materialId, { type: "confirm_ranges" });
    },
    [flushPendingEdits, runEdit],
  );

  const activateMaterial = React.useCallback(
    async (materialId: string | null): Promise<DistillMaterial[] | null> => {
      const targetStyleId = latestStyleIdRef.current;
      if (!targetStyleId) return null;
      await flushPendingEdits();
      try {
        const list = await distillApi.activateMaterial(targetStyleId, materialId);
        return updateMaterialsCache(targetStyleId, () => list);
      } catch (err) {
        toast.error(formatDistillApiError(t, err, "common.loadFailed", isZh));
        return null;
      }
    },
    [flushPendingEdits, isZh, t, updateMaterialsCache],
  );

  const removeMaterial = React.useCallback(
    async (material: DistillMaterial) => {
      const targetStyleId = material.styleId;
      const displayTitle = material.title || material.fileName;

      pendingSelectRef.current.delete(material.id);
      setPendingCount(pendingSelectRef.current.size);
      clearOptimisticFor(material.id);

      try {
        await distillApi.deleteMaterial(material.id);
        updateMaterialsCache(targetStyleId, (prev) =>
          prev.filter((item) => item.id !== material.id),
        );
        clearMaterialConflict(material.id);
        toast.success(t("book.removedToast", { title: displayTitle }), {
          duration: 6000,
          action: {
            label: t("common.undo"),
            onClick: () => {
              // Restore ONLY this material; NEVER call exclusive `activateMaterial`.
              void distillApi
                .restoreMaterial(material.id)
                .then(async (restored) => {
                  replaceMaterialInCache(restored);
                  await queryClient.invalidateQueries({
                    queryKey: DISTILL_QUERY_KEYS.materials(targetStyleId),
                  });
                })
                .catch((undoErr) => {
                  toast.error(formatDistillApiError(t, undoErr, "book.undoRemoveFailed", isZh));
                });
            },
          },
        });
      } catch (err) {
        toast.error(formatDistillApiError(t, err, "common.loadFailed", isZh));
      }
    },
    [
      clearMaterialConflict,
      clearOptimisticFor,
      isZh,
      queryClient,
      replaceMaterialInCache,
      t,
      updateMaterialsCache,
    ],
  );

  const importFiles = React.useCallback(
    async (files: File[], options?: { append?: boolean }) => {
      if (files.length === 0) return;
      importAbortRef.current?.abort();
      const controller = new AbortController();
      importAbortRef.current = controller;

      const baseAppend = Boolean(options?.append);
      const batchEntries: BookImportEntry[] = files.map((file, idx) => ({
        id: createId(),
        fileName: file.name,
        file,
        append: baseAppend || idx > 0,
        status: "importing",
      }));

      setImportEntries((prev) => [
        ...prev.filter((entry) => entry.status === "error"),
        ...batchEntries,
      ]);

      const firstAutoName = stripFileExtension(files[0].name);
      let ensured: { style: DistillStyleDetail; autoNamed: boolean } | null = null;
      try {
        ensured = await ensureStyleForImport(firstAutoName);
      } catch {
        ensured = null;
      }

      if (controller.signal.aborted) {
        if (mountedRef.current) {
          setImportEntries((prev) => prev.filter((e) => e.status === "error"));
        }
        return;
      }

      if (!ensured) {
        if (mountedRef.current) {
          setImportEntries((prev) =>
            prev.map((entry) =>
              batchEntries.some((b) => b.id === entry.id)
                ? {
                    ...entry,
                    status: "error",
                    message: t("source.draftSaveFailed"),
                    canRetrySameFile: true,
                  }
                : entry,
            ),
          );
        }
        return;
      }

      const targetStyleId = ensured.style.id;
      let autoNamedConsumed = !ensured.autoNamed;

      for (const entry of batchEntries) {
        if (controller.signal.aborted) break;
        try {
          const imported = await distillApi.importMaterial(targetStyleId, entry.id, entry.file, {
            append: entry.append,
            signal: controller.signal,
          });
          if (controller.signal.aborted) break;

          updateMaterialsCache(targetStyleId, (prev) => {
            if (!entry.append) {
              const deactivated = prev
                .filter((item) => item.id !== imported.id)
                .map((item) => ({ ...item, active: false }));
              return [...deactivated, imported];
            }
            const exists = prev.some((item) => item.id === imported.id);
            return exists
              ? prev.map((item) => (item.id === imported.id ? imported : item))
              : [...prev, imported];
          });

          if (!autoNamedConsumed && imported.title.trim()) {
            autoNamedConsumed = true;
            onAutoNameImportedBook(firstAutoName, imported.title.trim());
          }

          if (mountedRef.current) {
            setImportEntries((prev) => prev.filter((item) => item.id !== entry.id));
          }
        } catch (err) {
          if (
            controller.signal.aborted ||
            (err instanceof Error && err.name === "AbortError")
          ) {
            if (mountedRef.current) {
              setImportEntries((prev) => prev.filter((item) => item.id !== entry.id));
            }
            break;
          }
          const resolved = resolveBookImportError(t, err, isZh);
          if (mountedRef.current) {
            setImportEntries((prev) =>
              prev.map((item) =>
                item.id === entry.id
                  ? {
                      ...item,
                      status: "error",
                      message: resolved.message,
                      canRetrySameFile: resolved.canRetrySameFile,
                    }
                  : item,
              ),
            );
          }
        }
      }

      void queryClient.invalidateQueries({
        queryKey: DISTILL_QUERY_KEYS.materials(targetStyleId),
      });

      if (importAbortRef.current === controller) {
        importAbortRef.current = null;
      }
    },
    [ensureStyleForImport, isZh, onAutoNameImportedBook, queryClient, t, updateMaterialsCache],
  );

  const importFile = React.useCallback(
    async (
      file: File,
      existingMaterialId?: string,
      options?: { append?: boolean },
    ) => {
      const materialId = existingMaterialId ?? createId();
      const append = Boolean(options?.append);
      const controller = new AbortController();
      importAbortRef.current = controller;

      const entry: BookImportEntry = {
        id: materialId,
        fileName: file.name,
        file,
        append,
        status: "importing",
      };

      setImportEntries((prev) => [...prev.filter((e) => e.id !== materialId), entry]);

      const autoNameFromFile = stripFileExtension(file.name);
      try {
        const ensured = await ensureStyleForImport(autoNameFromFile);
        if (controller.signal.aborted) {
          if (mountedRef.current) {
            setImportEntries((prev) => prev.filter((e) => e.id !== materialId));
          }
          return;
        }
        if (!ensured) {
          if (mountedRef.current) {
            setImportEntries((prev) =>
              prev.map((e) =>
                e.id === materialId
                  ? {
                      ...e,
                      status: "error",
                      message: t("source.draftSaveFailed"),
                      canRetrySameFile: true,
                    }
                  : e,
              ),
            );
          }
          return;
        }
        const targetStyleId = ensured.style.id;
        const imported = await distillApi.importMaterial(targetStyleId, materialId, file, {
          append,
          signal: controller.signal,
        });
        if (controller.signal.aborted) {
          if (mountedRef.current) {
            setImportEntries((prev) => prev.filter((e) => e.id !== materialId));
          }
          return;
        }

        updateMaterialsCache(targetStyleId, (prev) => {
          if (!append) {
            const deactivated = prev
              .filter((item) => item.id !== imported.id)
              .map((item) => ({ ...item, active: false }));
            return [...deactivated, imported];
          }
          const exists = prev.some((item) => item.id === imported.id);
          return exists
            ? prev.map((item) => (item.id === imported.id ? imported : item))
            : [...prev, imported];
        });
        void queryClient.invalidateQueries({
          queryKey: DISTILL_QUERY_KEYS.materials(targetStyleId),
        });

        if (ensured.autoNamed && imported.title.trim()) {
          onAutoNameImportedBook(autoNameFromFile, imported.title.trim());
        }

        if (mountedRef.current) {
          setImportEntries((prev) => prev.filter((e) => e.id !== materialId));
        }
      } catch (err) {
        if (
          controller.signal.aborted ||
          (err instanceof Error && err.name === "AbortError")
        ) {
          if (mountedRef.current) {
            setImportEntries((prev) => prev.filter((e) => e.id !== materialId));
          }
          return;
        }
        const resolved = resolveBookImportError(t, err, isZh);
        if (mountedRef.current) {
          setImportEntries((prev) =>
            prev.map((e) =>
              e.id === materialId
                ? {
                    ...e,
                    status: "error",
                    message: resolved.message,
                    canRetrySameFile: resolved.canRetrySameFile,
                  }
                : e,
            ),
          );
        }
      } finally {
        if (importAbortRef.current === controller) {
          importAbortRef.current = null;
        }
      }
    },
    [ensureStyleForImport, isZh, onAutoNameImportedBook, queryClient, t, updateMaterialsCache],
  );

  const retryImportEntry = React.useCallback(
    (materialId: string) => {
      const target = importEntries.find((e) => e.id === materialId && e.status === "error");
      if (!target) return;
      void importFile(target.file, target.id, { append: target.append });
    },
    [importEntries, importFile],
  );

  const dismissImportEntry = React.useCallback((materialId: string) => {
    setImportEntries((prev) => prev.filter((e) => e.id !== materialId));
  }, []);

  const cancelImports = React.useCallback(() => {
    importAbortRef.current?.abort();
    importAbortRef.current = null;
    setImportEntries((prev) => prev.filter((e) => e.status === "error"));
  }, []);

  const pasteNamedMaterial = React.useCallback(
    async (
      title: string,
      text: string,
      existingMaterialId?: string,
    ): Promise<DistillMaterial | null> => {
      if (text.trim().length === 0) {
        toast.error(t("book.errorEmpty"));
        return null;
      }
      const materialId = existingMaterialId ?? createId();
      const autoName = title.trim() || text.trim().slice(0, 24);
      const ensured = await ensureStyleForImport(autoName);
      if (!ensured) {
        toast.error(t("source.draftSaveFailed"));
        return null;
      }
      try {
        const created = await distillApi.pasteMaterial(ensured.style.id, {
          materialId,
          title: title.trim(),
          text,
        });
        replaceMaterialInCache(created);
        void queryClient.invalidateQueries({
          queryKey: DISTILL_QUERY_KEYS.materials(ensured.style.id),
        });
        toast.success(t("book.pasteMaterialAddedToast", { title: created.title || created.fileName }));
        return created;
      } catch (err) {
        const resolved = resolveBookImportError(t, err, isZh);
        toast.error(resolved.message);
        return null;
      }
    },
    [ensureStyleForImport, isZh, queryClient, replaceMaterialInCache, t],
  );

  const refreshCapacity = React.useCallback(() => {
    if (!latestStyleIdRef.current) return;
    void queryClient.invalidateQueries({
      queryKey: ["distill", "capacity", latestStyleIdRef.current],
    });
  }, [queryClient]);

  const applyExternalMaterialUpdate = React.useCallback(
    (updated: DistillMaterial) => {
      replaceMaterialInCache(updated);
      clearMaterialConflict(updated.id);
      refreshCapacity();
    },
    [clearMaterialConflict, refreshCapacity, replaceMaterialInCache],
  );

  const isImporting = importEntries.some((entry) => entry.status === "importing");

  return {
    materials,
    activeMaterials,
    activeMaterial,
    loading: materialsQuery.isLoading,
    capacity: capacityQuery.data ?? null,
    importEntries,
    isImporting,
    busyEdit,
    switchingCharset,
    hasPendingEdits: pendingCount > 0 || busyEdit,
    conflictedMaterials,
    clearMaterialConflict,
    refreshMaterials,
    importFiles,
    importFile,
    retryImportEntry,
    dismissImportEntry,
    cancelImports,
    pasteNamedMaterial,
    activateMaterial,
    setMaterialActive,
    moveMaterial,
    setMaterialBlocks,
    applySamplingAcrossActive,
    addManualSampleRange,
    removeSampleRange,
    addExcludedRange,
    removeExcludedRange,
    confirmRangesReviewed,
    removeMaterial,
    queueSelect,
    runEdit,
    changeCharset,
    applyExternalMaterialUpdate,
    flushPendingEdits,
    refreshCapacity,
  };
}

export interface BookSourceSectionProps {
  styleId: string | null;
  controller: DistillMaterialsController;
  defaultModel?: DistillModelSelection | null;
  fallbackModelName?: string | null;
  batchOptions: DistillBatchOptions;
  onBatchOptionsChange: (next: DistillBatchOptions) => void;
  materialMode: DistillMultiMaterialMode;
  onMaterialModeChange: (next: DistillMultiMaterialMode) => void;
  targetBlocks: DistillTemplateBlock[];
  legacyPasteText?: string;
  onAdoptLegacyPaste?: () => Promise<void>;
  onOpenAiSelection: () => void;
}

export function BookSourceSection({
  styleId,
  controller,
  defaultModel = null,
  fallbackModelName = null,
  batchOptions,
  onBatchOptionsChange,
  materialMode,
  onMaterialModeChange,
  targetBlocks,
  legacyPasteText = "",
  onAdoptLegacyPaste,
  onOpenAiSelection,
}: BookSourceSectionProps) {
  const { t, i18n } = useTranslation("distill");
  const isZh = i18n.language.startsWith("zh");

  const replaceFileInputRef = React.useRef<HTMLInputElement>(null);
  const appendFileInputRef = React.useRef<HTMLInputElement>(null);

  const [dragging, setDragging] = React.useState(false);
  const [expandedIssueIds, setExpandedIssueIds] = React.useState<Record<string, boolean>>({});
  const [contentsMaterialId, setContentsMaterialId] = React.useState<string | null>(null);
  const [focusSectionIndex, setFocusSectionIndex] = React.useState<number | null>(null);
  const [focusReaderRange, setFocusReaderRange] = React.useState<DistillTextRange | null>(null);
  const [renamingMaterial, setRenamingMaterial] = React.useState<DistillMaterial | null>(null);
  const [pasteDialogOpen, setPasteDialogOpen] = React.useState(false);
  const [adoptingLegacyPaste, setAdoptingLegacyPaste] = React.useState(false);

  // Host state for the two material-scoped independent dialogs.
  const [pdfDialogState, setPdfDialogState] = React.useState<{
    materialId: string;
    initialPage: number | null;
  } | null>(null);
  const [markdownRefineState, setMarkdownRefineState] = React.useState<{
    materialId: string;
    mode: DistillMarkdownRefineMode;
  } | null>(null);

  const {
    materials,
    activeMaterials,
    capacity,
    importEntries,
    isImporting,
    busyEdit,
    switchingCharset,
    conflictedMaterials,
  } = controller;

  const contentsMaterial = React.useMemo(
    () => (contentsMaterialId ? materials.find((m) => m.id === contentsMaterialId) ?? null : null),
    [contentsMaterialId, materials],
  );

  const pdfDialogMaterial = React.useMemo(
    () =>
      pdfDialogState ? materials.find((m) => m.id === pdfDialogState.materialId) ?? null : null,
    [materials, pdfDialogState],
  );

  const markdownRefineMaterial = React.useMemo(
    () =>
      markdownRefineState
        ? materials.find((m) => m.id === markdownRefineState.materialId) ?? null
        : null,
    [markdownRefineState, materials],
  );

  const markdownSelectedSectionIndices = React.useMemo(() => {
    if (!markdownRefineMaterial) return [];
    const indices: number[] = [];
    markdownRefineMaterial.sections.forEach((sec, idx) => {
      if (sec.selected) indices.push(idx);
    });
    return indices;
  }, [markdownRefineMaterial]);

  const openReplaceFilePicker = () => {
    const input = replaceFileInputRef.current;
    if (!input) return;
    input.value = "";
    input.click();
  };

  const openAppendFilePicker = () => {
    const input = appendFileInputRef.current;
    if (!input) return;
    input.value = "";
    input.click();
  };

  const handleReplaceFileChange = (event: React.ChangeEvent<HTMLInputElement>) => {
    const files = Array.from(event.target.files ?? []);
    if (files.length > 0) {
      void controller.importFiles(files, { append: false });
    }
  };

  const handleAppendFileChange = (event: React.ChangeEvent<HTMLInputElement>) => {
    const files = Array.from(event.target.files ?? []);
    if (files.length > 0) {
      void controller.importFiles(files, { append: materials.length > 0 });
    }
  };

  const handleDragOver = (event: React.DragEvent<HTMLDivElement>) => {
    event.preventDefault();
    if (!dragging) setDragging(true);
  };

  const handleDragLeave = (event: React.DragEvent<HTMLDivElement>) => {
    if (!event.currentTarget.contains(event.relatedTarget as Node | null)) {
      setDragging(false);
    }
  };

  const handleDrop = (event: React.DragEvent<HTMLDivElement>) => {
    event.preventDefault();
    setDragging(false);
    const files = Array.from(event.dataTransfer.files ?? []);
    if (files.length > 0) {
      void controller.importFiles(files, { append: materials.length > 0 });
    }
  };

  const openContents = (
    materialId: string,
    focusIndex: number | null = null,
    readerRange: DistillTextRange | null = null,
  ) => {
    setFocusSectionIndex(focusIndex);
    setFocusReaderRange(readerRange);
    setContentsMaterialId(materialId);
  };

  const handleOpenPdfProofread = async (
    material: DistillMaterial,
    initialPage: number | null = null,
  ) => {
    await controller.flushPendingEdits();
    setPdfDialogState({ materialId: material.id, initialPage });
  };

  const handleOpenMarkdownRefine = async (
    material: DistillMaterial,
    mode: DistillMarkdownRefineMode,
  ) => {
    await controller.flushPendingEdits();
    setMarkdownRefineState({ materialId: material.id, mode });
  };

  const handleConfirmRenameBook = async (nextTitle: string) => {
    if (!renamingMaterial) return;
    const trimmed = nextTitle.trim();
    if (!trimmed) return;
    const updated = await controller.runEdit(renamingMaterial.id, {
      type: "rename",
      title: trimmed,
    });
    if (updated) {
      setRenamingMaterial(null);
    }
  };

  const handleToggleAssignedBlock = (material: DistillMaterial, blockId: string) => {
    const currentIds = material.blockIds ?? [];
    const exists = currentIds.includes(blockId);
    const nextIds = exists
      ? currentIds.filter((id) => id !== blockId)
      : [...currentIds, blockId];
    void controller.setMaterialBlocks(material.id, nextIds);
  };

  const showMultiModeControls = activeMaterials.length >= 2;
  const effectiveMultiMode: DistillMultiMaterialMode = showMultiModeControls
    ? materialMode
    : "combined";
  const taskSamplingActive = React.useMemo(
    () => isTaskSamplingActive(activeMaterials),
    [activeMaterials],
  );
  const targetBlockIds = React.useMemo(
    () => targetBlocks.map((block) => block.id),
    [targetBlocks],
  );
  const targetBlockIdSet = React.useMemo(() => new Set(targetBlockIds), [targetBlockIds]);
  const participatingMaterials = React.useMemo(
    () => computeParticipatingMaterialsForRun(activeMaterials, effectiveMultiMode, targetBlockIds),
    [activeMaterials, effectiveMultiMode, targetBlockIds],
  );

  // Target blocks not covered by any participating active material with non-empty ranges in "assigned" mode.
  // Empty `blockIds` means unassigned (does NOT participate).
  const uncoveredTargetBlocks = React.useMemo(() => {
    if (!showMultiModeControls || effectiveMultiMode !== "assigned") return [];
    const coveredIds = new Set<string>();
    for (const mat of activeMaterials) {
      const assigned = mat.blockIds ?? [];
      if (assigned.length === 0) continue;
      if (sumRangeChars(computeEffectiveMaterialRangesForRun(mat, taskSamplingActive)) === 0) {
        continue;
      }
      for (const id of assigned) {
        coveredIds.add(id);
      }
    }
    return targetBlocks.filter((block) => !coveredIds.has(block.id));
  }, [activeMaterials, effectiveMultiMode, showMultiModeControls, targetBlocks, taskSamplingActive]);

  // Aggregate effective token estimates across participating active materials (consistent with actual scheduling).
  const totalEffectiveTokens = React.useMemo(
    () =>
      participatingMaterials.reduce((sum, material) => {
        const effective = computeEffectiveMaterialRangesForRun(material, taskSamplingActive);
        return sum + estimateTokensForRanges(material.sections, effective);
      }, 0),
    [participatingMaterials, taskSamplingActive],
  );

  const availableTokens = capacity?.availableTokens ?? null;
  const overTokens =
    availableTokens !== null && totalEffectiveTokens > availableTokens
      ? totalEffectiveTokens - availableTokens
      : 0;
  const modelLabel =
    capacity?.modelName?.trim() || fallbackModelName?.trim() || t("book.currentModel");

  const manualBatchEstimate = React.useMemo(
    () =>
      participatingMaterials.length > 0 && batchOptions.mode === "manual"
        ? estimateMultiMaterialManualBatchCount(
            participatingMaterials,
            batchOptions.tokensPerBatch,
            batchOptions.chaptersPerBatch,
            taskSamplingActive,
          )
        : null,
    [
      batchOptions.chaptersPerBatch,
      batchOptions.mode,
      batchOptions.tokensPerBatch,
      participatingMaterials,
      taskSamplingActive,
    ],
  );

  const manualMissingBoth =
    batchOptions.mode === "manual" &&
    !(batchOptions.tokensPerBatch && batchOptions.tokensPerBatch > 0) &&
    !(batchOptions.chaptersPerBatch && batchOptions.chaptersPerBatch > 0);

  const isSingleWarning = batchOptions.mode === "single" && overTokens > 0;
  const tokensText = formatTokenCount(totalEffectiveTokens, isZh);

  let usageMessage: string;
  if (batchOptions.mode === "single") {
    usageMessage =
      overTokens > 0
        ? t("book.tokenOverLimit", {
            tokens: tokensText,
            model: modelLabel,
            over: formatTokenCount(overTokens, isZh),
          })
        : t("book.tokenEstimate", { tokens: tokensText });
  } else if (batchOptions.mode === "manual") {
    usageMessage =
      manualBatchEstimate !== null && manualBatchEstimate > 0
        ? t("book.tokenEstimateBatched", {
            tokens: tokensText,
            count: manualBatchEstimate,
          })
        : t("book.tokenEstimate", { tokens: tokensText });
  } else if (capacity !== null && availableTokens === null) {
    usageMessage = t("book.tokenUnknownWindowAutoBatch", { tokens: tokensText });
  } else if (availableTokens !== null && totalEffectiveTokens > availableTokens) {
    const denom = availableTokens > 0 ? availableTokens : MIN_AUTO_BATCH_TOKENS;
    usageMessage = t("book.tokenEstimateBatched", {
      tokens: tokensText,
      count: Math.max(2, Math.ceil(totalEffectiveTokens / denom)),
    });
  } else {
    usageMessage = t("book.tokenEstimate", { tokens: tokensText });
  }

  const handleManualNumberChange = (
    field: "tokensPerBatch" | "chaptersPerBatch",
    raw: string,
  ) => {
    const digits = raw.replace(/\D/g, "");
    const parsed = digits ? Number.parseInt(digits, 10) : NaN;
    onBatchOptionsChange({
      ...batchOptions,
      [field]: Number.isFinite(parsed) && parsed > 0 ? parsed : null,
    });
  };

  const importingEntries = importEntries.filter((e) => e.status === "importing");
  const errorEntries = importEntries.filter((e) => e.status === "error");

  const showLegacyPasteNotice =
    legacyPasteText.trim().length > 0 && activeMaterials.length > 0 && Boolean(onAdoptLegacyPaste);

  return (
    <div
      onDragOver={handleDragOver}
      onDragLeave={handleDragLeave}
      onDrop={handleDrop}
      className={cn(
        "space-y-2.5 rounded-lg transition-colors",
        dragging && "bg-primary/5 ring-2 ring-primary/50",
      )}
    >
      {/* Hidden file inputs: replace (single) vs append (multiple) */}
      <input
        ref={replaceFileInputRef}
        type="file"
        accept={ACCEPTED_BOOK_TYPES}
        onChange={handleReplaceFileChange}
        className="hidden"
        aria-hidden="true"
        tabIndex={-1}
      />
      <input
        ref={appendFileInputRef}
        type="file"
        multiple
        accept={ACCEPTED_BOOK_TYPES}
        onChange={handleAppendFileChange}
        className="hidden"
        aria-hidden="true"
        tabIndex={-1}
      />

      {/* Cross-device material conflict alert */}
      {conflictedMaterials.length > 0 && (
        <div
          role="alert"
          className="space-y-1.5 rounded-lg border border-amber-500/45 bg-amber-500/10 px-3 py-2 text-xs text-amber-900 dark:text-amber-100"
        >
          <div className="flex items-start gap-2">
            <AlertTriangle className="mt-0.5 size-4 shrink-0" />
            <div className="min-w-0 flex-1 space-y-0.5">
              <p className="font-medium">{t("book.crossDeviceConflictTitle")}</p>
              <p>
                {t("book.crossDeviceConflictDesc", {
                  titles: conflictedMaterials.map((item) => item.title).join("、"),
                })}
              </p>
            </div>
          </div>
          <div className="flex flex-wrap items-center gap-1.5">
            <Button
              type="button"
              variant="outline"
              size="xs"
              onClick={() => {
                void controller.refreshMaterials().then(() => {
                  controller.clearMaterialConflict();
                });
              }}
            >
              <RefreshCw className="size-3" />
              <span>{t("book.conflictRefreshAndAck")}</span>
            </Button>
            <Button
              type="button"
              variant="ghost"
              size="xs"
              onClick={() => controller.clearMaterialConflict()}
            >
              <span>{t("common.close")}</span>
            </Button>
          </div>
        </div>
      )}

      {/* Legacy pasted text notice: never silently merged with materials */}
      {showLegacyPasteNotice && onAdoptLegacyPaste && (
        <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-border bg-muted/30 px-3 py-2 text-xs">
          <p className="min-w-0 flex-1 text-muted-foreground">
            {t("book.legacyPasteSeparateHint", {
              chars: formatCharCount(legacyPasteText.length, isZh),
            })}
          </p>
          <Button
            type="button"
            variant="outline"
            size="xs"
            disabled={adoptingLegacyPaste}
            onClick={() => {
              setAdoptingLegacyPaste(true);
              void onAdoptLegacyPaste().finally(() => setAdoptingLegacyPaste(false));
            }}
          >
            {adoptingLegacyPaste ? (
              <Loader2 className="size-3 motion-safe:animate-spin" />
            ) : (
              <ClipboardPaste className="size-3" />
            )}
            <span>{t("book.adoptLegacyPasteAction")}</span>
          </Button>
        </div>
      )}

      {/* Importing progress row(s) */}
      {importingEntries.length > 0 && (
        <div
          role="status"
          className="flex flex-wrap items-center justify-between gap-2 rounded-lg border bg-muted/30 px-3 py-2.5 text-sm"
        >
          <div className="flex min-w-0 flex-1 items-center gap-2">
            <Loader2 className="size-4 shrink-0 text-primary motion-safe:animate-spin" />
            <span className="truncate">
              {importingEntries.length === 1
                ? t("book.importing", { name: importingEntries[0].fileName })
                : t("book.importingMultiple", {
                    count: importingEntries.length,
                    name: importingEntries[0].fileName,
                  })}
            </span>
          </div>
          <Button type="button" variant="outline" size="xs" onClick={controller.cancelImports}>
            {t("common.cancel")}
          </Button>
        </div>
      )}

      {/* Per-file independent import failure notices */}
      {errorEntries.length > 0 && (
        <div className="space-y-1.5">
          {errorEntries.map((entry) => (
            <div
              key={entry.id}
              role="alert"
              className="flex flex-wrap items-start justify-between gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
            >
              <div className="min-w-0 flex-1 space-y-0.5">
                <p className="font-medium break-words">{entry.fileName}</p>
                <p>{entry.message}</p>
              </div>
              <div className="flex shrink-0 items-center gap-1.5">
                {entry.canRetrySameFile && (
                  <Button
                    type="button"
                    variant="outline"
                    size="xs"
                    onClick={() => controller.retryImportEntry(entry.id)}
                  >
                    <RotateCcw className="size-3" />
                    <span>{t("common.retry")}</span>
                  </Button>
                )}
                <Button
                  type="button"
                  variant="ghost"
                  size="icon-xs"
                  aria-label={t("common.close")}
                  onClick={() => controller.dismissImportEntry(entry.id)}
                >
                  <X className="size-3" />
                </Button>
              </div>
            </div>
          ))}
        </div>
      )}

      {/* Empty state: no materials yet */}
      {materials.length === 0 && !isImporting && (
        <div
          className={cn(
            "flex flex-col items-center justify-center gap-2 rounded-lg border border-dashed px-4 py-7 text-center transition-colors",
            dragging ? "border-primary bg-primary/5" : "border-border bg-muted/20",
          )}
        >
          <div className="flex flex-wrap items-center justify-center gap-2">
            <Button type="button" variant="outline" size="sm" onClick={openAppendFilePicker}>
              <Upload className="size-4" />
              <span>{t("book.chooseFiles")}</span>
            </Button>
            <Button
              type="button"
              variant="ghost"
              size="sm"
              onClick={() => setPasteDialogOpen(true)}
            >
              <ClipboardPaste className="size-4" />
              <span>{t("book.pasteNamedAction")}</span>
            </Button>
          </div>
          <p className="text-xs text-muted-foreground">{t("book.supportedFormats")}</p>
          <p className="text-[11px] text-muted-foreground/80">{t("book.dropHint")}</p>
        </div>
      )}

      {/* Materials list */}
      {materials.length > 0 && (
        <div className="space-y-2.5">
          <div className="divide-y rounded-lg border bg-background/60">
            {materials.map((material, index) => {
              const stats = getSelectedMaterialStats(material.sections);
              const displayTitle = material.title || material.fileName;
              const isPdf = material.format.toLowerCase() === "pdf";
              const canSwitchCharset = !isPdf && material.charsetChoices.length > 0;
              const excludedCount = material.excluded?.length ?? 0;
              const pendingScanPages = material.pendingScanPages ?? 0;
              const issuesOpen = Boolean(expandedIssueIds[material.id]);
              const assignedBlockIds = material.blockIds ?? [];
              const effectiveAssignedBlockIds = assignedBlockIds.filter((id) =>
                targetBlockIdSet.has(id),
              );
              const sampling = getMaterialSampling(material);
              const effectiveRanges = computeEffectiveMaterialRangesForRun(
                material,
                material.active && taskSamplingActive,
              );
              const effectiveChars = sumRangeChars(effectiveRanges);
              const isUnsampledInTask =
                material.active && taskSamplingActive && effectiveRanges.length === 0;
              const isUnassignedInAssignedMode =
                material.active &&
                showMultiModeControls &&
                effectiveMultiMode === "assigned" &&
                !doesMaterialParticipateInAssignedMode(material, targetBlockIds);

              return (
                <div
                  key={material.id}
                  className={cn(
                    "space-y-2 px-3 py-2.5 transition-colors",
                    !material.active && "bg-muted/30 opacity-75",
                  )}
                >
                  <div className="flex items-start gap-2">
                    <Checkbox
                      checked={material.active}
                      disabled={busyEdit}
                      onCheckedChange={(checked) =>
                        void controller.setMaterialActive(material.id, checked === true)
                      }
                      aria-label={t("book.toggleMaterialActive", { title: displayTitle })}
                      className="mt-1 shrink-0"
                    />

                    <button
                      type="button"
                      onClick={() => openContents(material.id)}
                      aria-label={t("book.openContents", { title: displayTitle })}
                      className="flex min-w-0 flex-1 flex-col gap-0.5 rounded-sm text-left hover:text-primary focus-visible:outline-2 focus-visible:outline-ring"
                    >
                      <div className="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1">
                        <span className="inline-flex min-w-0 items-center gap-1.5 text-sm font-medium text-foreground">
                          <BookOpen className="size-3.5 shrink-0 text-muted-foreground" />
                          <span className="truncate">{displayTitle}</span>
                        </span>
                        {material.author && (
                          <span className="truncate text-xs text-muted-foreground">
                            {material.author}
                          </span>
                        )}
                        {!material.active && (
                          <Badge variant="outline" className="px-1.5 py-0 text-[10px]">
                            {t("book.disabledBadge")}
                          </Badge>
                        )}
                        {!material.textAvailable && (
                          <Badge
                            variant="outline"
                            className="border-amber-500/50 px-1.5 py-0 text-[10px] text-amber-700 dark:text-amber-300"
                          >
                            {t("book.missingTextBadge")}
                          </Badge>
                        )}
                        {material.rangesNeedReview && (
                          <Badge
                            variant="outline"
                            className="border-amber-500/50 px-1.5 py-0 text-[10px] text-amber-700 dark:text-amber-300"
                          >
                            {t("sampling.needsReviewBadge")}
                          </Badge>
                        )}
                        {pendingScanPages > 0 && (
                          <Badge
                            variant="secondary"
                            className="px-1.5 py-0 text-[10px]"
                          >
                            {t("book.pendingScanPagesBadge", { count: pendingScanPages })}
                          </Badge>
                        )}
                        {isUnsampledInTask && (
                          <Badge
                            variant="outline"
                            className="border-amber-500/50 px-1.5 py-0 text-[10px] text-amber-700 dark:text-amber-300"
                          >
                            {t("sampling.unsampledBadge")}
                          </Badge>
                        )}
                        {isUnassignedInAssignedMode && (
                          <Badge
                            variant="outline"
                            className="px-1.5 py-0 text-[10px] text-muted-foreground"
                          >
                            {t("book.assignedUnassignedBadge")}
                          </Badge>
                        )}
                      </div>

                      <div className="flex flex-wrap items-center gap-x-2 gap-y-0.5 text-xs tabular-nums text-muted-foreground">
                        <span>
                          {t("book.bookStats", {
                            selected: stats.selectedCount,
                            total: stats.totalCount,
                            chars: formatCharCount(stats.selectedChars, isZh),
                          })}
                        </span>
                        {(sampling.mode !== "full" || (material.active && taskSamplingActive)) && (
                          <span>
                            ·{" "}
                            {t("sampling.rowEffectiveChars", {
                              chars: formatCharCount(effectiveChars, isZh),
                            })}
                          </span>
                        )}
                        {excludedCount > 0 && (
                          <span className="inline-flex items-center gap-0.5 text-destructive/80">
                            · <Ban className="size-3" />
                            {t("sampling.excludedCountBadge", { count: excludedCount })}
                          </span>
                        )}
                      </div>
                    </button>

                    <div className="flex shrink-0 items-center gap-1">
                      {/* Direct PDF proofread / OCR button for PDF materials */}
                      {isPdf && (
                        <Button
                          type="button"
                          variant={pendingScanPages > 0 ? "secondary" : "outline"}
                          size="xs"
                          onClick={() => void handleOpenPdfProofread(material, null)}
                        >
                          <FileScan className="size-3.5" />
                          <span>{t("book.pdfProofreadShort")}</span>
                        </Button>
                      )}

                      {/* Reorder buttons when multiple materials exist */}
                      {materials.length > 1 && (
                        <>
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-sm"
                            className="size-7 text-muted-foreground"
                            disabled={busyEdit || index === 0}
                            aria-label={t("book.moveUpAria", { title: displayTitle })}
                            onClick={() => void controller.moveMaterial(material.id, index - 1)}
                          >
                            <ArrowUp className="size-3.5" />
                          </Button>
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-sm"
                            className="size-7 text-muted-foreground"
                            disabled={busyEdit || index === materials.length - 1}
                            aria-label={t("book.moveDownAria", { title: displayTitle })}
                            onClick={() => void controller.moveMaterial(material.id, index + 1)}
                          >
                            <ArrowDown className="size-3.5" />
                          </Button>
                        </>
                      )}

                      <DropdownMenu>
                        <DropdownMenuTrigger asChild>
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-sm"
                            className="size-8 shrink-0 text-muted-foreground"
                            aria-label={t("book.moreActions", { title: displayTitle })}
                          >
                            <MoreHorizontal className="size-4" />
                          </Button>
                        </DropdownMenuTrigger>
                        <DropdownMenuContent align="end" className="w-48">
                          <DropdownMenuItem onSelect={() => openContents(material.id)}>
                            <BookOpen className="size-4" />
                            <span>{t("book.contentsTitle")}</span>
                          </DropdownMenuItem>
                          <DropdownMenuItem onSelect={() => setRenamingMaterial(material)}>
                            <Pencil className="size-4" />
                            <span>{t("book.renameBook")}</span>
                          </DropdownMenuItem>
                          <DropdownMenuItem
                            disabled={busyEdit}
                            onSelect={() =>
                              void controller.setMaterialActive(material.id, !material.active)
                            }
                          >
                            <span>
                              {material.active
                                ? t("book.disableMaterial")
                                : t("book.enableMaterial")}
                            </span>
                          </DropdownMenuItem>

                          {canSwitchCharset && (
                            <DropdownMenuSub>
                              <DropdownMenuSubTrigger disabled={switchingCharset}>
                                <Languages className="size-4" />
                                <span>
                                  {t("book.charsetLabel", {
                                    charset: material.charset || material.charsetChoices[0],
                                  })}
                                </span>
                              </DropdownMenuSubTrigger>
                              <DropdownMenuSubContent className="w-56">
                                <DropdownMenuLabel className="text-xs font-normal leading-snug text-muted-foreground">
                                  {t("book.charsetWarning")}
                                </DropdownMenuLabel>
                                <DropdownMenuSeparator />
                                <DropdownMenuRadioGroup
                                  value={material.charset ?? ""}
                                  onValueChange={(nextCharset) => {
                                    if (nextCharset && nextCharset !== material.charset) {
                                      void controller.changeCharset(material.id, nextCharset);
                                    }
                                  }}
                                >
                                  {material.charsetChoices.map((choice) => (
                                    <DropdownMenuRadioItem key={choice} value={choice}>
                                      {choice}
                                    </DropdownMenuRadioItem>
                                  ))}
                                </DropdownMenuRadioGroup>
                              </DropdownMenuSubContent>
                            </DropdownMenuSub>
                          )}

                          <DropdownMenuSeparator />

                          {isPdf && (
                            <DropdownMenuItem
                              onSelect={() => void handleOpenPdfProofread(material, null)}
                            >
                              <FileScan className="size-4" />
                              <span>{t("book.pdfProofreadAction")}</span>
                            </DropdownMenuItem>
                          )}
                          <DropdownMenuItem
                            onSelect={() => void handleOpenMarkdownRefine(material, "export")}
                          >
                            <FileDown className="size-4" />
                            <span>{t("book.exportMarkdownAction")}</span>
                          </DropdownMenuItem>
                          <DropdownMenuItem
                            onSelect={() => void handleOpenMarkdownRefine(material, "refine")}
                          >
                            <Sparkles className="size-4" />
                            <span>{t("book.aiRefineAction")}</span>
                          </DropdownMenuItem>

                          <DropdownMenuSeparator />

                          <DropdownMenuItem
                            variant="destructive"
                            onSelect={() => void controller.removeMaterial(material)}
                          >
                            <Trash2 className="size-4" />
                            <span>{t("book.removeBook")}</span>
                          </DropdownMenuItem>
                        </DropdownMenuContent>
                      </DropdownMenu>
                    </div>
                  </div>

                  {/* Inline rename material bar (zero centered modal) */}
                  {renamingMaterial?.id === material.id && (
                    <form
                      onSubmit={(event) => {
                        event.preventDefault();
                        const input = event.currentTarget.elements.namedItem(
                          "rename-book-input",
                        ) as HTMLInputElement | null;
                        void handleConfirmRenameBook(input?.value ?? material.title);
                      }}
                      className="flex flex-wrap items-center gap-2 rounded-md border border-primary/35 bg-primary/5 p-2"
                    >
                      <Input
                        name="rename-book-input"
                        defaultValue={material.title}
                        disabled={busyEdit}
                        placeholder={t("book.renameBookPlaceholder")}
                        className="h-9 min-w-[160px] flex-1 bg-background text-xs sm:h-8"
                        autoFocus
                      />
                      <Button
                        type="button"
                        variant="outline"
                        size="xs"
                        className={TOUCH_BTN_CLASS}
                        disabled={busyEdit}
                        onClick={() => setRenamingMaterial(null)}
                      >
                        {t("common.cancel")}
                      </Button>
                      <Button
                        type="submit"
                        size="xs"
                        className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
                        disabled={busyEdit}
                      >
                        {t("common.save")}
                      </Button>
                    </form>
                  )}

                  {/* Per-material missing text alert */}
                  {material.active && !material.textAvailable && (
                    <div
                      role="alert"
                      className="flex items-start gap-2 rounded-md border border-amber-500/40 bg-amber-500/10 px-2.5 py-1.5 text-xs text-amber-800 dark:text-amber-200"
                    >
                      <AlertTriangle className="mt-0.5 size-3.5 shrink-0" />
                      <span>{t("book.textUnavailable")}</span>
                    </div>
                  )}

                  {/* Per-material assigned blocks picker (only when >= 2 active & mode === "assigned") */}
                  {material.active && showMultiModeControls && effectiveMultiMode === "assigned" && (
                    <div className="space-y-1.5 rounded-md border border-dashed bg-muted/20 px-2.5 py-2 text-xs">
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <span className="font-medium text-muted-foreground">
                          {t("book.assignedBlocksForMaterial")}
                        </span>
                        <span
                          className={cn(
                            "text-[11px]",
                            effectiveAssignedBlockIds.length === 0
                              ? "font-medium text-amber-700 dark:text-amber-300"
                              : "text-muted-foreground",
                          )}
                        >
                          {effectiveAssignedBlockIds.length === 0
                            ? t("book.assignedUnassignedHint")
                            : targetBlockIds.length > 0 &&
                                effectiveAssignedBlockIds.length === targetBlockIds.length
                              ? t("book.assignedAllBlocks")
                              : t("multiselect.countBlocks", {
                                  count: effectiveAssignedBlockIds.length,
                                })}
                        </span>
                      </div>
                      <div className="flex flex-wrap items-center gap-1.5">
                        <Button
                          type="button"
                          size="xs"
                          disabled={busyEdit || targetBlockIds.length === 0}
                          variant={
                            targetBlockIds.length > 0 &&
                            effectiveAssignedBlockIds.length === targetBlockIds.length
                              ? "secondary"
                              : "outline"
                          }
                          onClick={() =>
                            void controller.setMaterialBlocks(material.id, targetBlockIds)
                          }
                        >
                          {t("book.assignedSelectAllBlocks")}
                        </Button>
                        <Button
                          type="button"
                          size="xs"
                          disabled={busyEdit || assignedBlockIds.length === 0}
                          variant={assignedBlockIds.length === 0 ? "secondary" : "outline"}
                          onClick={() => void controller.setMaterialBlocks(material.id, [])}
                        >
                          {t("book.assignedClearBlocks")}
                        </Button>
                        {targetBlocks.map((block) => {
                          const selected = assignedBlockIds.includes(block.id);
                          const label = resolveBlockDisplayTitle(block, t);
                          return (
                            <Button
                              key={block.id}
                              type="button"
                              size="xs"
                              disabled={busyEdit}
                              variant={selected ? "default" : "outline"}
                              aria-pressed={selected}
                              onClick={() => handleToggleAssignedBlock(material, block.id)}
                            >
                              {label}
                            </Button>
                          );
                        })}
                      </div>
                    </div>
                  )}

                  {/* Per-material collapsible issues */}
                  {material.issues.length > 0 && (
                    <div className="rounded-md border border-amber-500/35 bg-amber-500/5 text-xs">
                      <button
                        type="button"
                        aria-expanded={issuesOpen}
                        onClick={() =>
                          setExpandedIssueIds((prev) => ({
                            ...prev,
                            [material.id]: !prev[material.id],
                          }))
                        }
                        className="flex w-full items-center justify-between gap-2 px-2.5 py-1.5 text-left font-medium text-amber-800 hover:bg-amber-500/10 dark:text-amber-200"
                      >
                        <span className="flex items-center gap-1.5">
                          <AlertTriangle className="size-3.5 shrink-0" />
                          <span>
                            {t("book.issuesCount", { count: material.issues.length })}
                          </span>
                        </span>
                        {issuesOpen ? (
                          <ChevronUp className="size-3.5 shrink-0" />
                        ) : (
                          <ChevronDown className="size-3.5 shrink-0" />
                        )}
                      </button>

                      {issuesOpen && (
                        <ul className="divide-y divide-amber-500/20 border-t border-amber-500/20">
                          {material.issues.map((issue, idx) => {
                            const targetIndex = findSectionIndexForOffset(
                              material.sections,
                              issue.offset,
                            );
                            const pdfPage = isPdf ? tryExtractPdfPageNumber(issue.detail) : null;
                            return (
                              <li key={`${issue.kind}-${issue.offset}-${idx}`}>
                                <button
                                  type="button"
                                  onClick={() => {
                                    if (isPdf && (pdfPage !== null || issue.kind === "empty_section")) {
                                      void handleOpenPdfProofread(material, pdfPage);
                                    } else {
                                      openContents(material.id, targetIndex);
                                    }
                                  }}
                                  className="flex w-full items-center justify-between gap-2 px-2.5 py-1.5 text-left text-amber-900 transition-colors hover:bg-amber-500/10 dark:text-amber-100"
                                >
                                  <span className="min-w-0 flex-1 break-words">
                                    {formatIssueMessage(issue, material, t)}
                                  </span>
                                  <ChevronDown className="size-3 shrink-0 -rotate-90 text-muted-foreground" />
                                </button>
                              </li>
                            );
                          })}
                        </ul>
                      )}
                    </div>
                  )}
                </div>
              );
            })}
          </div>

          {/* Action bar: Add another (files / paste named), Replace book, and token usage */}
          <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
            <div className="flex flex-wrap items-center gap-1.5">
              <Button
                type="button"
                variant="outline"
                size="xs"
                disabled={isImporting}
                onClick={openAppendFilePicker}
              >
                <Plus className="size-3.5" />
                <span>{t("book.addAnotherFile")}</span>
              </Button>
              <Button
                type="button"
                variant="outline"
                size="xs"
                disabled={isImporting}
                onClick={() => setPasteDialogOpen(true)}
              >
                <ClipboardPaste className="size-3.5" />
                <span>{t("book.pasteNamedAction")}</span>
              </Button>
              {materials.length === 1 && (
                <Button
                  type="button"
                  variant="ghost"
                  size="xs"
                  disabled={isImporting}
                  onClick={openReplaceFilePicker}
                >
                  {t("book.chooseAnother")}
                </Button>
              )}
            </div>

            {activeMaterials.length > 0 && (
              <p
                className={cn(
                  "min-w-0",
                  isSingleWarning
                    ? "font-medium text-amber-600 dark:text-amber-400"
                    : "text-muted-foreground",
                )}
              >
                {usageMessage}
              </p>
            )}
          </div>

          {/* Multi-material processing strategy (ONLY shown when >= 2 active materials) */}
          {showMultiModeControls && (
            <div className="space-y-2 rounded-lg border bg-muted/20 px-3 py-2.5">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <span className="text-xs font-medium text-muted-foreground">
                  {t("book.multiModeLabel")}
                </span>
                <DistillSegmented<DistillMultiMaterialMode>
                  value={materialMode}
                  onChange={onMaterialModeChange}
                  options={[
                    { value: "combined", label: t("book.multiModeCombined") },
                    { value: "separate", label: t("book.multiModeSeparate") },
                    { value: "assigned", label: t("book.multiModeAssigned") },
                  ]}
                />
              </div>

              <p className="text-xs text-muted-foreground">
                {materialMode === "separate"
                  ? t("book.multiModeSeparateDesc")
                  : materialMode === "assigned"
                    ? t("book.multiModeAssignedDesc")
                    : t("book.multiModeCombinedDesc")}
              </p>

              {/* Uncovered target blocks explanation in assigned mode */}
              {materialMode === "assigned" && uncoveredTargetBlocks.length > 0 && (
                <div
                  role="status"
                  className={cn(
                    "flex items-start gap-2 rounded-md border px-2.5 py-2 text-xs",
                    uncoveredTargetBlocks.length === targetBlocks.length
                      ? "border-destructive/40 bg-destructive/5 text-destructive"
                      : "border-amber-500/40 bg-amber-500/10 text-amber-800 dark:text-amber-200",
                  )}
                >
                  <AlertTriangle className="mt-0.5 size-3.5 shrink-0" />
                  <p className="min-w-0 flex-1">
                    {uncoveredTargetBlocks.length === targetBlocks.length
                      ? t("book.assignedAllBlocksUncovered")
                      : t("book.assignedUncoveredBlocksHint", {
                          blocks: uncoveredTargetBlocks
                            .map((b) => resolveBlockDisplayTitle(b, t))
                            .join("、"),
                        })}
                  </p>
                </div>
              )}
            </div>
          )}

          {/* Reading scope & sampling controls (independent of target blocks) */}
          {activeMaterials.length > 0 && (
            <MaterialSamplingPanel
              activeMaterials={activeMaterials}
              busyEdit={busyEdit}
              onApplySampling={controller.applySamplingAcrossActive}
              onRemoveSampleRange={async (materialId, range) => {
                await controller.removeSampleRange(materialId, range);
              }}
              onOpenMaterialReader={(materialId, range) => {
                openContents(materialId, null, range ?? null);
              }}
              onConfirmRangesReviewed={async (materialId) => {
                await controller.confirmRangesReviewed(materialId);
              }}
              onOpenAiSelection={onOpenAiSelection}
            />
          )}

          {/* Batching controls (when active materials exist) */}
          {activeMaterials.length > 0 && (
            <div className="space-y-2 rounded-lg border bg-muted/20 px-3 py-2">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <span className="text-xs font-medium text-muted-foreground">
                  {t("book.batchLabel")}
                </span>
                <DistillSegmented<DistillBatchMode>
                  value={batchOptions.mode}
                  onChange={(mode) => onBatchOptionsChange({ ...batchOptions, mode })}
                  options={[
                    { value: "auto", label: t("book.batchAuto") },
                    { value: "single", label: t("book.batchSingle") },
                    { value: "manual", label: t("book.batchManual") },
                  ]}
                />
              </div>

              {batchOptions.mode === "manual" && (
                <div className="space-y-1.5">
                  <div className="grid gap-2 sm:grid-cols-2">
                    <label className="space-y-1 text-xs text-muted-foreground">
                      <span>{t("book.batchTokensLabel")}</span>
                      <Input
                        type="text"
                        inputMode="numeric"
                        value={batchOptions.tokensPerBatch ?? ""}
                        onChange={(event) =>
                          handleManualNumberChange("tokensPerBatch", event.target.value)
                        }
                        className="h-8 text-xs text-foreground"
                      />
                    </label>
                    <label className="space-y-1 text-xs text-muted-foreground">
                      <span>{t("book.batchChaptersLabel")}</span>
                      <Input
                        type="text"
                        inputMode="numeric"
                        value={batchOptions.chaptersPerBatch ?? ""}
                        onChange={(event) =>
                          handleManualNumberChange("chaptersPerBatch", event.target.value)
                        }
                        className="h-8 text-xs text-foreground"
                      />
                    </label>
                  </div>
                  {manualMissingBoth && (
                    <p className="text-[11px] text-amber-600 dark:text-amber-400">
                      {t("book.batchManualRequired")}
                    </p>
                  )}
                </div>
              )}
            </div>
          )}
        </div>
      )}

      {/* Book TOC + Reader dialog (supports exact UTF-16 manual sample & exclude + shortcuts) */}
      <BookContentsDialog
        open={contentsMaterial !== null}
        material={contentsMaterial}
        initialFocusSection={focusSectionIndex}
        initialReaderRange={focusReaderRange}
        busyEdit={busyEdit}
        onOpenChange={(nextOpen) => {
          if (!nextOpen) {
            setContentsMaterialId(null);
            setFocusSectionIndex(null);
            setFocusReaderRange(null);
          }
        }}
        onSelectSections={controller.queueSelect}
        onRenameSection={(materialId, section, title) =>
          controller.runEdit(materialId, { type: "rename_section", section, title })
        }
        onSplitSection={(materialId, offset, title) =>
          controller.runEdit(materialId, { type: "split", offset, title })
        }
        onMergeUpSection={(materialId, section) =>
          controller.runEdit(materialId, { type: "merge_up", section })
        }
        onAddSampleRange={controller.addManualSampleRange}
        onExcludeRange={controller.addExcludedRange}
        onRemoveExcludedRange={controller.removeExcludedRange}
        onConfirmRangesReviewed={controller.confirmRangesReviewed}
        onOpenPdfProofread={(mat, page) => void handleOpenPdfProofread(mat, page ?? null)}
        onOpenMarkdownRefine={(mat, mode) => void handleOpenMarkdownRefine(mat, mode)}
      />

      {/* Paste-named material dialog */}
      <PasteMaterialDialog
        open={pasteDialogOpen}
        onOpenChange={setPasteDialogOpen}
        busy={isImporting || busyEdit}
        onSubmit={async (title, text, materialId) => {
          const created = await controller.pasteNamedMaterial(title, text, materialId);
          return created !== null;
        }}
      />

      {/* Independent Component 1: PDF Proofread & Local OCR */}
      <DistillPdfProofreadDialog
        open={pdfDialogState !== null && pdfDialogMaterial !== null}
        material={pdfDialogMaterial}
        initialPage={pdfDialogState?.initialPage ?? null}
        onOpenChange={(nextOpen: boolean) => {
          if (!nextOpen) setPdfDialogState(null);
        }}
        onMaterialUpdated={controller.applyExternalMaterialUpdate}
      />

      {/* Independent Component 2: Export Markdown & AI Refine */}
      <DistillMarkdownRefineDialog
        open={markdownRefineState !== null && markdownRefineMaterial !== null}
        styleId={styleId}
        material={markdownRefineMaterial}
        selectedSectionIndices={markdownSelectedSectionIndices}
        initialMode={markdownRefineState?.mode ?? "export"}
        defaultModel={defaultModel}
        onOpenChange={(nextOpen: boolean) => {
          if (!nextOpen) setMarkdownRefineState(null);
        }}
        onMaterialUpdated={controller.applyExternalMaterialUpdate}
      />
    </div>
  );
}

export default BookSourceSection;
