import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  BookOpen,
  ChevronDown,
  ChevronUp,
  Languages,
  Loader2,
  MoreHorizontal,
  Pencil,
  RotateCcw,
  Trash2,
  Upload,
} from "lucide-react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { Input } from "~/components/ui/input";
import { cn } from "~/lib/utils";
import { CreateNameDialog, SettingsSegmented } from "@overlay/components/settings/settings-ui";
import { createId } from "@overlay/lib/id";
import {
  distillApi,
  extractDistillErrorInfo,
  extractDistillMaterialConflict,
} from "@overlay/lib/distill";
import { DISTILL_QUERY_KEYS } from "@overlay/lib/distill-state";
import type {
  DistillBatchMode,
  DistillBatchOptions,
  DistillCapacity,
  DistillMaterial,
  DistillMaterialEdit,
  DistillMaterialIssue,
  DistillMaterialSection,
  DistillStyleDetail,
} from "@overlay/lib/distill-types";
import {
  BookContentsDialog,
  findSectionIndexForOffset,
  formatCharCount,
  formatTokenCount,
  getSelectedMaterialStats,
  sectionDisplayTitle,
} from "./book-contents-dialog";
import { formatDistillApiError } from "./job-banner";

const ACCEPTED_BOOK_TYPES =
  ".epub,.txt,.md,.markdown,.html,.htm,.xhtml,.docx,application/epub+zip,application/vnd.openxmlformats-officedocument.wordprocessingml.document,text/plain,text/markdown,text/html";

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

export type BookImportState =
  | { status: "idle" }
  | { status: "importing"; fileName: string; materialId: string }
  | {
      status: "error";
      fileName: string;
      file: File;
      materialId: string;
      message: string;
      canRetrySameFile: boolean;
    };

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
  activeMaterial: DistillMaterial | null;
  loading: boolean;
  capacity: DistillCapacity | null;
  importState: BookImportState;
  busyEdit: boolean;
  switchingCharset: boolean;
  hasPendingEdits: boolean;
  importFile: (file: File, existingMaterialId?: string) => Promise<void>;
  cancelImport: () => void;
  retryImport: () => void;
  activateMaterial: (materialId: string | null) => Promise<DistillMaterial[] | null>;
  removeMaterial: (material: DistillMaterial) => Promise<void>;
  queueSelect: (materialId: string, selectedIndexes: number[]) => void;
  runEdit: (materialId: string, edit: DistillMaterialEdit) => Promise<DistillMaterial | null>;
  changeCharset: (materialId: string, charset: string) => Promise<DistillMaterial | null>;
  flushPendingEdits: () => Promise<{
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
  const [importState, setImportState] = React.useState<BookImportState>({ status: "idle" });
  const [busyEdit, setBusyEdit] = React.useState(false);
  const [switchingCharset, setSwitchingCharset] = React.useState(false);
  const [pendingCount, setPendingCount] = React.useState(0);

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
      // Importing into an unsaved draft saves it first; the import itself is still running.
      if (!savedByImport) {
        importAbortRef.current?.abort();
        setImportState({ status: "idle" });
      }
    }
  }, [styleId]);

  const updateMaterialsCache = React.useCallback(
    (targetStyleId: string, updater: (prev: DistillMaterial[]) => DistillMaterial[]) => {
      const next = updater(
        queryClient.getQueryData<DistillMaterial[]>(DISTILL_QUERY_KEYS.materials(targetStyleId)) ??
          latestMaterialsRef.current,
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

  const materials = React.useMemo(() => {
    if (Object.keys(optimisticSelections).length === 0) return serverMaterials;
    return serverMaterials.map((material) => {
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

  const activeMaterial = React.useMemo(
    () => materials.find((item) => item.active) ?? null,
    [materials],
  );

  const capacityQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.capacity(styleId ?? "", modelId, styleRevision),
    queryFn: ({ signal }) => distillApi.getCapacity(styleId!, modelId, { signal }),
    enabled: Boolean(styleId) && activeMaterial !== null,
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
    [clearOptimisticFor, isZh, replaceMaterialInCache, t],
  );

  const flushPendingEdits = React.useCallback(async (): Promise<{
    activeMaterial: DistillMaterial | null;
    conflicted: boolean;
  }> => {
    if (selectTimerRef.current !== null) {
      clearTimeout(selectTimerRef.current);
      selectTimerRef.current = null;
    }
    const result = await enqueueSerial(async () => {
      let conflicted = false;
      while (pendingSelectRef.current.size > 0) {
        const ids = Array.from(pendingSelectRef.current.keys());
        for (const id of ids) {
          const res = await flushSingleSelectLocked(id);
          if (res.conflicted) conflicted = true;
        }
      }
      const currentActive = latestMaterialsRef.current.find((m) => m.active) ?? null;
      return { activeMaterial: currentActive, conflicted };
    });
    return result;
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

  // Flush any pending selection quietly on unmount and abort ongoing uploads.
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
    [clearOptimisticFor, enqueueSerial, flushSingleSelectLocked, isZh, replaceMaterialInCache, t],
  );

  const changeCharset = React.useCallback(
    async (materialId: string, charset: string): Promise<DistillMaterial | null> => {
      if (selectTimerRef.current !== null) {
        clearTimeout(selectTimerRef.current);
        selectTimerRef.current = null;
      }
      // Changing charset re-detects contents and resets selection.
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
          return updated;
        } catch (err) {
          const conflictCurrent = extractDistillMaterialConflict(err);
          if (conflictCurrent) {
            replaceMaterialInCache(conflictCurrent);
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
    [clearOptimisticFor, enqueueSerial, isZh, replaceMaterialInCache, t],
  );

  const activateMaterial = React.useCallback(
    async (materialId: string | null): Promise<DistillMaterial[] | null> => {
      const targetStyleId = latestStyleIdRef.current;
      if (!targetStyleId) return null;
      await flushPendingEdits();
      try {
        const list = await distillApi.activateMaterial(targetStyleId, materialId);
        updateMaterialsCache(targetStyleId, () => list);
        return list;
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
      const wasActive = material.active;
      const displayTitle = material.title || material.fileName;

      pendingSelectRef.current.delete(material.id);
      setPendingCount(pendingSelectRef.current.size);
      clearOptimisticFor(material.id);

      try {
        await distillApi.deleteMaterial(material.id);
        const remaining = updateMaterialsCache(targetStyleId, (prev) =>
          prev.filter((item) => item.id !== material.id),
        );
        if (wasActive && remaining.length > 0) {
          const activated = await distillApi
            .activateMaterial(targetStyleId, remaining[0].id)
            .catch(() => null);
          if (activated) {
            updateMaterialsCache(targetStyleId, () => activated);
          }
        }
        toast.success(t("book.removedToast", { title: displayTitle }), {
          duration: 6000,
          action: {
            label: t("common.undo"),
            onClick: () => {
              void distillApi
                .restoreMaterial(material.id)
                .then(async (restored) => {
                  if (wasActive) {
                    const list = await distillApi.activateMaterial(targetStyleId, restored.id);
                    updateMaterialsCache(targetStyleId, () => list);
                  } else {
                    await queryClient.invalidateQueries({
                      queryKey: DISTILL_QUERY_KEYS.materials(targetStyleId),
                    });
                  }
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
    [clearOptimisticFor, isZh, queryClient, t, updateMaterialsCache],
  );

  const importFile = React.useCallback(
    async (file: File, existingMaterialId?: string) => {
      importAbortRef.current?.abort();
      const controller = new AbortController();
      importAbortRef.current = controller;

      const materialId = existingMaterialId ?? createId();
      const autoNameFromFile = stripFileExtension(file.name);
      setImportState({ status: "importing", fileName: file.name, materialId });

      try {
        const ensured = await ensureStyleForImport(autoNameFromFile);
        if (controller.signal.aborted) {
          if (mountedRef.current) setImportState({ status: "idle" });
          return;
        }
        if (!ensured) {
          if (mountedRef.current) {
            setImportState({
              status: "error",
              fileName: file.name,
              file,
              materialId,
              message: t("source.draftSaveFailed"),
              canRetrySameFile: true,
            });
          }
          return;
        }
        const targetStyleId = ensured.style.id;
        const autoNamed = ensured.autoNamed;

        const imported = await distillApi.importMaterial(targetStyleId, materialId, file, {
          signal: controller.signal,
        });
        if (controller.signal.aborted) {
          if (mountedRef.current) setImportState({ status: "idle" });
          return;
        }

        updateMaterialsCache(targetStyleId, (prev) => {
          const deactivated = prev
            .filter((item) => item.id !== imported.id)
            .map((item) => ({ ...item, active: false }));
          return [...deactivated, imported];
        });
        void queryClient.invalidateQueries({
          queryKey: DISTILL_QUERY_KEYS.materials(targetStyleId),
        });

        if (autoNamed && imported.title.trim()) {
          onAutoNameImportedBook(autoNameFromFile, imported.title.trim());
        }

        if (mountedRef.current) {
          setImportState({ status: "idle" });
        }
      } catch (err) {
        if (
          controller.signal.aborted ||
          (err instanceof Error && err.name === "AbortError")
        ) {
          if (mountedRef.current) setImportState({ status: "idle" });
          return;
        }
        const resolved = resolveBookImportError(t, err, isZh);
        if (mountedRef.current) {
          setImportState({
            status: "error",
            fileName: file.name,
            file,
            materialId,
            message: resolved.message,
            canRetrySameFile: resolved.canRetrySameFile,
          });
        }
      } finally {
        if (importAbortRef.current === controller) {
          importAbortRef.current = null;
        }
      }
    },
    [ensureStyleForImport, isZh, onAutoNameImportedBook, queryClient, t, updateMaterialsCache],
  );

  const cancelImport = React.useCallback(() => {
    importAbortRef.current?.abort();
    importAbortRef.current = null;
    setImportState({ status: "idle" });
  }, []);

  const retryImport = React.useCallback(() => {
    if (importState.status !== "error") return;
    void importFile(importState.file, importState.materialId);
  }, [importFile, importState]);

  const refreshCapacity = React.useCallback(() => {
    if (!latestStyleIdRef.current) return;
    void queryClient.invalidateQueries({
      queryKey: ["distill", "capacity", latestStyleIdRef.current],
    });
  }, [queryClient]);

  return {
    materials,
    activeMaterial,
    loading: materialsQuery.isLoading,
    capacity: capacityQuery.data ?? null,
    importState,
    busyEdit,
    switchingCharset,
    hasPendingEdits: pendingCount > 0 || busyEdit,
    importFile,
    cancelImport,
    retryImport,
    activateMaterial,
    removeMaterial,
    queueSelect,
    runEdit,
    changeCharset,
    flushPendingEdits,
    refreshCapacity,
  };
}

export interface BookSourceSectionProps {
  controller: DistillMaterialsController;
  fallbackModelName?: string | null;
  batchOptions: DistillBatchOptions;
  onBatchOptionsChange: (next: DistillBatchOptions) => void;
}

export function BookSourceSection({
  controller,
  fallbackModelName = null,
  batchOptions,
  onBatchOptionsChange,
}: BookSourceSectionProps) {
  const { t, i18n } = useTranslation("distill");
  const isZh = i18n.language.startsWith("zh");

  const fileInputRef = React.useRef<HTMLInputElement>(null);
  const [dragging, setDragging] = React.useState(false);
  const [issuesExpanded, setIssuesExpanded] = React.useState(false);
  const [contentsMaterialId, setContentsMaterialId] = React.useState<string | null>(null);
  const [focusSectionIndex, setFocusSectionIndex] = React.useState<number | null>(null);
  const [renamingMaterial, setRenamingMaterial] = React.useState<DistillMaterial | null>(null);

  const { materials, activeMaterial, capacity, importState, busyEdit, switchingCharset } =
    controller;

  const contentsMaterial = React.useMemo(
    () => (contentsMaterialId ? materials.find((m) => m.id === contentsMaterialId) ?? null : null),
    [contentsMaterialId, materials],
  );

  const activeStats = React.useMemo(
    () => (activeMaterial ? getSelectedMaterialStats(activeMaterial.sections) : null),
    [activeMaterial],
  );

  React.useEffect(() => {
    setIssuesExpanded(false);
  }, [activeMaterial?.id]);

  const openFilePicker = () => {
    const input = fileInputRef.current;
    if (!input) return;
    input.value = "";
    input.click();
  };

  const handleFileChange = (event: React.ChangeEvent<HTMLInputElement>) => {
    const file = event.target.files?.[0];
    if (file) {
      void controller.importFile(file);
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
    const file = event.dataTransfer.files?.[0];
    if (file) {
      void controller.importFile(file);
    }
  };

  const openContents = (materialId: string, focusIndex: number | null = null) => {
    setFocusSectionIndex(focusIndex);
    setContentsMaterialId(materialId);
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

  const availableTokens = capacity?.availableTokens ?? null;
  const selectedTokens = activeStats?.selectedTokens ?? 0;
  const overTokens =
    availableTokens !== null && selectedTokens > availableTokens
      ? selectedTokens - availableTokens
      : 0;
  const modelLabel =
    capacity?.modelName?.trim() || fallbackModelName?.trim() || t("book.currentModel");

  const manualBatchEstimate = React.useMemo(
    () =>
      activeMaterial && batchOptions.mode === "manual"
        ? estimateManualBatchCount(
            activeMaterial.sections,
            batchOptions.tokensPerBatch,
            batchOptions.chaptersPerBatch,
          )
        : null,
    [
      activeMaterial,
      batchOptions.chaptersPerBatch,
      batchOptions.mode,
      batchOptions.tokensPerBatch,
    ],
  );

  const manualMissingBoth =
    batchOptions.mode === "manual" &&
    !(batchOptions.tokensPerBatch && batchOptions.tokensPerBatch > 0) &&
    !(batchOptions.chaptersPerBatch && batchOptions.chaptersPerBatch > 0);

  const isSingleWarning = batchOptions.mode === "single" && overTokens > 0;
  const tokensText = formatTokenCount(selectedTokens, isZh);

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
  } else if (availableTokens !== null && selectedTokens > availableTokens) {
    const denom = availableTokens > 0 ? availableTokens : MIN_AUTO_BATCH_TOKENS;
    usageMessage = t("book.tokenEstimateBatched", {
      tokens: tokensText,
      count: Math.max(2, Math.ceil(selectedTokens / denom)),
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

  return (
    <div
      onDragOver={handleDragOver}
      onDragLeave={handleDragLeave}
      onDrop={handleDrop}
      className={cn(
        "space-y-2.5 rounded-lg transition-colors",
        dragging && "ring-2 ring-primary/50 bg-primary/5",
      )}
    >
      <input
        ref={fileInputRef}
        type="file"
        accept={ACCEPTED_BOOK_TYPES}
        onChange={handleFileChange}
        className="hidden"
        aria-hidden="true"
        tabIndex={-1}
      />

      {/* Importing progress row */}
      {importState.status === "importing" && (
        <div
          role="status"
          className="flex flex-wrap items-center justify-between gap-2 rounded-lg border bg-muted/30 px-3 py-2.5 text-sm"
        >
          <div className="flex min-w-0 flex-1 items-center gap-2">
            <Loader2 className="size-4 shrink-0 text-primary motion-safe:animate-spin" />
            <span className="truncate">
              {t("book.importing", { name: importState.fileName })}
            </span>
          </div>
          <Button type="button" variant="outline" size="xs" onClick={controller.cancelImport}>
            {t("common.cancel")}
          </Button>
        </div>
      )}

      {/* Inline import failure notice */}
      {importState.status === "error" && (
        <div
          role="alert"
          className="space-y-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2.5 text-xs text-destructive"
        >
          <div className="space-y-0.5">
            <p className="font-medium break-words">{importState.fileName}</p>
            <p>{importState.message}</p>
          </div>
          <div className="flex flex-wrap items-center gap-2">
            <Button type="button" variant="outline" size="xs" onClick={openFilePicker}>
              {t("book.chooseAgain")}
            </Button>
            {importState.canRetrySameFile && (
              <Button type="button" variant="ghost" size="xs" onClick={controller.retryImport}>
                <RotateCcw className="size-3" />
                <span>{t("common.retry")}</span>
              </Button>
            )}
          </div>
        </div>
      )}

      {/* Empty state: no books yet */}
      {materials.length === 0 && importState.status !== "importing" && (
        <div
          className={cn(
            "flex flex-col items-center justify-center gap-2 rounded-lg border border-dashed px-4 py-7 text-center transition-colors",
            dragging ? "border-primary bg-primary/5" : "border-border bg-muted/20",
          )}
        >
          <Button type="button" variant="outline" size="sm" onClick={openFilePicker}>
            <Upload className="size-4" />
            <span>{t("book.chooseFile")}</span>
          </Button>
          <p className="text-xs text-muted-foreground">{t("book.supportedFormats")}</p>
          <p className="text-[11px] text-muted-foreground/80">{t("book.dropHint")}</p>
        </div>
      )}

      {/* Book list */}
      {materials.length > 0 && (
        <div className="space-y-2">
          <div className="divide-y rounded-lg border bg-background/60">
            {materials.map((material) => {
              const stats = getSelectedMaterialStats(material.sections);
              const displayTitle = material.title || material.fileName;
              return (
                <div
                  key={material.id}
                  className={cn(
                    "flex items-center gap-2 px-3 py-2.5 transition-colors",
                    material.active && materials.length > 1 && "bg-primary/[0.04]",
                  )}
                >
                  {materials.length > 1 && (
                    <input
                      type="radio"
                      name="distill-active-book"
                      checked={material.active}
                      onChange={() => void controller.activateMaterial(material.id)}
                      aria-label={t("book.selectBook", { title: displayTitle })}
                      className="size-4 shrink-0 accent-primary"
                    />
                  )}

                  <button
                    type="button"
                    onClick={() => openContents(material.id)}
                    aria-label={t("book.openContents", { title: displayTitle })}
                    className="flex min-w-0 flex-1 flex-col gap-0.5 rounded-sm text-left hover:text-primary focus-visible:outline-2 focus-visible:outline-ring"
                  >
                    <div className="flex min-w-0 flex-wrap items-baseline gap-x-2 gap-y-0.5">
                      <span className="inline-flex min-w-0 items-center gap-1.5 font-medium text-sm text-foreground">
                        <BookOpen className="size-3.5 shrink-0 text-muted-foreground" />
                        <span className="truncate">{displayTitle}</span>
                      </span>
                      {material.author && (
                        <span className="truncate text-xs text-muted-foreground">
                          {material.author}
                        </span>
                      )}
                    </div>
                    <span className="text-xs tabular-nums text-muted-foreground">
                      {t("book.bookStats", {
                        selected: stats.selectedCount,
                        total: stats.totalCount,
                        chars: formatCharCount(stats.selectedChars, isZh),
                      })}
                    </span>
                  </button>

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
                    <DropdownMenuContent align="end" className="w-40">
                      <DropdownMenuItem onSelect={() => setRenamingMaterial(material)}>
                        <Pencil className="size-4" />
                        <span>{t("book.renameBook")}</span>
                      </DropdownMenuItem>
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
              );
            })}
          </div>

          {/* Active book metadata row: token usage, charset, and switch book */}
          {activeMaterial && (
            <div className="space-y-2">
              {!activeMaterial.textAvailable && (
                <div
                  role="alert"
                  className="flex items-start gap-2 rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200"
                >
                  <AlertTriangle className="mt-0.5 size-4 shrink-0" />
                  <span>{t("book.textUnavailable")}</span>
                </div>
              )}

              {/* Token estimate & capacity warning */}
              <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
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

                <div className="flex flex-wrap items-center gap-1.5">
                  {activeMaterial.charsetChoices.length > 0 && (
                    <DropdownMenu>
                      <DropdownMenuTrigger asChild>
                        <Button
                          type="button"
                          variant="outline"
                          size="xs"
                          disabled={switchingCharset}
                        >
                          {switchingCharset ? (
                            <Loader2 className="size-3 motion-safe:animate-spin" />
                          ) : (
                            <Languages className="size-3" />
                          )}
                          <span>
                            {switchingCharset
                              ? t("book.charsetSwitching")
                              : t("book.charsetLabel", {
                                  charset:
                                    activeMaterial.charset || activeMaterial.charsetChoices[0],
                                })}
                          </span>
                        </Button>
                      </DropdownMenuTrigger>
                      <DropdownMenuContent align="end" className="w-60">
                        <DropdownMenuLabel className="text-xs font-normal leading-snug text-muted-foreground">
                          {t("book.charsetWarning")}
                        </DropdownMenuLabel>
                        <DropdownMenuSeparator />
                        <DropdownMenuRadioGroup
                          value={activeMaterial.charset ?? ""}
                          onValueChange={(nextCharset) => {
                            if (nextCharset && nextCharset !== activeMaterial.charset) {
                              void controller.changeCharset(activeMaterial.id, nextCharset);
                            }
                          }}
                        >
                          {activeMaterial.charsetChoices.map((choice) => (
                            <DropdownMenuRadioItem key={choice} value={choice}>
                              {choice}
                            </DropdownMenuRadioItem>
                          ))}
                        </DropdownMenuRadioGroup>
                      </DropdownMenuContent>
                    </DropdownMenu>
                  )}

                  <Button
                    type="button"
                    variant="outline"
                    size="xs"
                    disabled={importState.status === "importing"}
                    onClick={openFilePicker}
                  >
                    {t("book.chooseAnother")}
                  </Button>
                </div>
              </div>

              {/* Batching controls (page-scoped, only for imported books) */}
              <div className="space-y-2 rounded-lg border bg-muted/20 px-3 py-2">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <span className="text-xs font-medium text-muted-foreground">
                    {t("book.batchLabel")}
                  </span>
                  <SettingsSegmented<DistillBatchMode>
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

              {/* Issues row ("N 处需要留意") */}
              {activeMaterial.issues.length > 0 && (
                <div className="rounded-lg border border-amber-500/35 bg-amber-500/5 text-xs">
                  <button
                    type="button"
                    aria-expanded={issuesExpanded}
                    onClick={() => setIssuesExpanded((prev) => !prev)}
                    className="flex w-full items-center justify-between gap-2 px-3 py-2 text-left font-medium text-amber-800 hover:bg-amber-500/10 dark:text-amber-200"
                  >
                    <span className="flex items-center gap-1.5">
                      <AlertTriangle className="size-3.5 shrink-0" />
                      <span>
                        {t("book.issuesCount", { count: activeMaterial.issues.length })}
                      </span>
                    </span>
                    {issuesExpanded ? (
                      <ChevronUp className="size-3.5 shrink-0" />
                    ) : (
                      <ChevronDown className="size-3.5 shrink-0" />
                    )}
                  </button>

                  {issuesExpanded && (
                    <ul className="divide-y divide-amber-500/20 border-t border-amber-500/20">
                      {activeMaterial.issues.map((issue, idx) => {
                        const targetIndex = findSectionIndexForOffset(
                          activeMaterial.sections,
                          issue.offset,
                        );
                        return (
                          <li key={`${issue.kind}-${issue.offset}-${idx}`}>
                            <button
                              type="button"
                              onClick={() => openContents(activeMaterial.id, targetIndex)}
                              className="flex w-full items-center justify-between gap-2 px-3 py-1.5 text-left text-amber-900 transition-colors hover:bg-amber-500/10 dark:text-amber-100"
                            >
                              <span className="min-w-0 flex-1 break-words">
                                {formatIssueMessage(issue, activeMaterial, t)}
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
          )}

          {/* If books exist but none active (rare edge state), keep switch button visible */}
          {!activeMaterial && (
            <div className="flex justify-end">
              <Button
                type="button"
                variant="outline"
                size="xs"
                disabled={importState.status === "importing"}
                onClick={openFilePicker}
              >
                {t("book.chooseAnother")}
              </Button>
            </div>
          )}
        </div>
      )}

      <BookContentsDialog
        open={contentsMaterial !== null}
        material={contentsMaterial}
        initialFocusSection={focusSectionIndex}
        busyEdit={busyEdit}
        onOpenChange={(nextOpen) => {
          if (!nextOpen) {
            setContentsMaterialId(null);
            setFocusSectionIndex(null);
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
      />

      <CreateNameDialog
        open={renamingMaterial !== null}
        onOpenChange={(nextOpen) => {
          if (!nextOpen) setRenamingMaterial(null);
        }}
        title={t("book.renameBook")}
        initialName={renamingMaterial?.title ?? ""}
        placeholder={t("book.renameBookPlaceholder")}
        submitLabel={t("common.save")}
        loading={busyEdit}
        onSubmit={handleConfirmRenameBook}
      />
    </div>
  );
}

export default BookSourceSection;
