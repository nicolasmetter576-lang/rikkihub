import * as React from "react";
import { Link } from "react-router";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  ArrowLeft,
  BookMarked,
  ChevronDown,
  Flame,
  FolderOpen,
  Loader2,
  MoreHorizontal,
  PenLine,
  Plus,
  RefreshCw,
  Save,
  Settings,
  SlidersHorizontal,
  Trash2,
  Upload,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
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
import { Textarea } from "~/components/ui/textarea";
import { cn } from "~/lib/utils";
import { useSettingsStore } from "~/stores";
import { ModelField } from "@overlay/components/settings/model-field";
import { SettingsField } from "@overlay/components/settings/settings-ui";
import { createDistillOperationId, distillApi } from "@overlay/lib/distill";
import {
  BlockedActionButton,
  DistillSegmented,
  PRIMARY_BTN_CLASS,
  TOUCH_BTN_CLASS,
  TOUCH_ICON_CLASS,
} from "./library-surface";
import { createId } from "@overlay/lib/id";
import { DISTILL_QUERY_KEYS } from "@overlay/lib/distill-state";
import {
  buildTrialModelSelection,
  describeTrialModel,
  isTrialSelectionSiwc,
  trialModelSelectionToChoice,
} from "@overlay/lib/distill-trial";
import type {
  DistillConfig,
  DistillMergeSourceSpec,
  DistillStyleDetail,
  DistillStyleSummary,
  DistillTemplate,
  DistillWorkspaceTab,
} from "@overlay/lib/distill-types";
import {
  acceptMonotonicFurnace,
  computeLocalFurnacePreview,
  DISTILL_FURNACE_QUERY_KEYS,
  distillFurnaceApi,
  formatFurnaceError,
  formatFurnaceErrorCode,
  isFurnaceRunActive,
  useFurnaceRecipeSync,
  useFurnaceRunPolling,
  type Furnace,
  type FurnaceInput,
  type FurnaceItem,
  type FurnaceLoaded,
  type FurnaceNotice,
  type FurnaceOutputLock,
  type FurnaceTarget,
  type RecipeSummary,
} from "@overlay/lib/distill-furnace";
import { FurnaceAddMaterialDialog, FurnaceItemsList } from "./furnace-items";
import { FurnaceRunPanel } from "./furnace-run";
import { RecipeDialog } from "./recipe-dialog";
import { RecipeFileDialog } from "./recipe-file-dialog";
import { DistillOutputFormatEditor, normalizeOutputFormat } from "./template-format";
import { DistillTrialPanel } from "./trial-panel";

const NO_FURNACES: readonly RecipeSummary[] = [];
const NO_NOTICES: readonly FurnaceNotice[] = [];

export type FurnacePanelTab = "materials" | "run" | "trial";

export interface FurnacePanelProps {
  furnaceId: string;
  runId: string | null;
  tab: FurnacePanelTab | null;
  trialGroupId?: string | null;
  trialRoundId?: string | null;
  trialPieceId?: string | null;
  trialCandidateId?: string | null;
  styles: readonly DistillStyleSummary[];
  templates: DistillTemplate[];
  config: DistillConfig | null;
  initialNotices?: readonly FurnaceNotice[];
  onConsumeInitialNotices?: () => void;
  onUrlChange: (next: {
    furnaceId?: string;
    runId?: string | null;
    tab?: FurnacePanelTab | null;
    trialCandidate?: string | null;
    group?: string | null;
    round?: string | null;
    piece?: string | null;
    replace?: boolean;
  }) => void;
  onBackToLibrary: () => void;
  onOpenStyle: (styleId: string, tab?: DistillWorkspaceTab) => void;
  onOpenMerge: (sources: DistillMergeSourceSpec[]) => void;
  onStyleUpdated: (style: DistillStyleDetail) => void;
  onRefreshLibrary: () => Promise<void>;
}

type StreamChoice = "follow" | "on" | "off";

export function FurnacePanel({
  furnaceId,
  runId,
  tab,
  trialGroupId = null,
  trialRoundId = null,
  trialPieceId = null,
  trialCandidateId = null,
  styles,
  templates,
  config,
  initialNotices = NO_NOTICES,
  onConsumeInitialNotices,
  onUrlChange,
  onBackToLibrary,
  onOpenStyle,
  onOpenMerge,
  onStyleUpdated,
  onRefreshLibrary,
}: FurnacePanelProps) {
  const { t } = useTranslation("distillFurnace");
  const { t: td } = useTranslation("distill");
  const settings = useSettingsStore((state) => state.settings);
  const queryClient = useQueryClient();

  const isBlankNew = furnaceId === "new";

  const furnaceQuery = useQuery({
    queryKey: DISTILL_FURNACE_QUERY_KEYS.detail(furnaceId),
    queryFn: ({ signal }) => distillFurnaceApi.getFurnace(furnaceId, { signal }),
    enabled: !isBlankNew,
    retry: false,
  });

  const furnacesListQuery = useQuery({
    queryKey: DISTILL_FURNACE_QUERY_KEYS.list(),
    queryFn: ({ signal }) => distillFurnaceApi.listFurnaces({ signal }),
    retry: false,
  });
  const recentFurnaces = furnacesListQuery.data ?? NO_FURNACES;

  const serverFurnace =
    !isBlankNew && furnaceQuery.data?.id === furnaceId ? furnaceQuery.data : null;

  const updateFurnaceCache = React.useCallback(
    (updated: Furnace) => {
      queryClient.setQueryData<Furnace | undefined>(
        DISTILL_FURNACE_QUERY_KEYS.detail(updated.id),
        (prev) => acceptMonotonicFurnace(prev, updated),
      );
      queryClient.setQueryData(DISTILL_FURNACE_QUERY_KEYS.current(), { furnace: updated });
      void queryClient.invalidateQueries({ queryKey: DISTILL_FURNACE_QUERY_KEYS.list() });
    },
    [queryClient],
  );

  const sync = useFurnaceRecipeSync(serverFurnace, updateFurnaceCache);
  const recipe = sync.recipe;

  const previewQuery = useQuery({
    queryKey: [
      ...DISTILL_FURNACE_QUERY_KEYS.preview(serverFurnace?.id ?? ""),
      serverFurnace?.revision ?? 0,
    ],
    queryFn: ({ signal }) => distillFurnaceApi.previewFurnace(serverFurnace!.id, { signal }),
    enabled: Boolean(serverFurnace && serverFurnace.recipe.items.length > 0),
    retry: false,
  });
  const serverPreview =
    serverFurnace &&
    previewQuery.data &&
    previewQuery.data.furnaceId === serverFurnace.id &&
    previewQuery.data.revision === serverFurnace.revision &&
    !sync.hasPendingEdits
      ? previewQuery.data
      : null;

  const localPreview = React.useMemo(() => computeLocalFurnacePreview(recipe), [recipe]);
  const effectiveRequestCount = serverPreview ? serverPreview.requestCount : localPreview.requestCount;
  const effectiveBlockingCode = serverPreview ? serverPreview.blockingCode : localPreview.blockingCode;
  const effectiveModelError = serverPreview ? serverPreview.modelErrorCode : null;

  // Notices from recipe load + preview notices
  const [loadNotices, setLoadNotices] = React.useState<FurnaceNotice[]>(() =>
    initialNotices.slice(),
  );
  React.useEffect(() => {
    if (initialNotices.length > 0) {
      setLoadNotices(initialNotices.slice());
      onConsumeInitialNotices?.();
    }
  }, [initialNotices, onConsumeInitialNotices]);

  const combinedNotices = React.useMemo(() => {
    const seen = new Set<string>();
    const out: FurnaceNotice[] = [];
    for (const notice of [...loadNotices, ...(serverPreview?.notices ?? NO_NOTICES)]) {
      const k = `${notice.itemId}:${notice.kind}:${notice.lockId ?? ""}`;
      if (!seen.has(k)) {
        seen.add(k);
        out.push(notice);
      }
    }
    return out;
  }, [loadNotices, serverPreview?.notices]);

  // Dialogs & local action states
  const [addDialog, setAddDialog] = React.useState<{
    open: boolean;
    tab: "library" | "paste";
  }>({ open: false, tab: "library" });
  const [addingItems, setAddingItems] = React.useState(false);
  const [recipeDialogOpen, setRecipeDialogOpen] = React.useState(false);
  const [importFileOpen, setImportFileOpen] = React.useState(false);
  const [followBusyItemId, setFollowBusyItemId] = React.useState<string | null>(null);
  const [templateBusy, setTemplateBusy] = React.useState(false);
  const [customTargetInput, setCustomTargetInput] = React.useState("");
  const [startingBrew, setStartingBrew] = React.useState(false);
  const [rebrewBusy, setRebrewBusy] = React.useState(false);

  // Idempotent start operationId: preserved on failure retries so network reconnect never double-brews.
  const pendingStartOpRef = React.useRef<{ signature: string; operationId: string } | null>(null);
  const [retryingSameOpNotice, setRetryingSameOpNotice] = React.useState(false);

  const allocateStartOperationId = (signature: string): string => {
    if (pendingStartOpRef.current?.signature === signature) {
      return pendingStartOpRef.current.operationId;
    }
    const id = createDistillOperationId();
    pendingStartOpRef.current = { signature, operationId: id };
    setRetryingSameOpNotice(false);
    return id;
  };

  // Selected run & 1-second monotonic polling
  const effectiveRunId = runId ?? serverFurnace?.runs[0]?.runId ?? null;
  const selectedRunSummary = React.useMemo(
    () =>
      effectiveRunId && serverFurnace
        ? serverFurnace.runs.find((r) => r.runId === effectiveRunId) ?? null
        : null,
    [effectiveRunId, serverFurnace],
  );

  const refreshFurnace = React.useCallback(async () => {
    if (isBlankNew) return;
    await queryClient.invalidateQueries({ queryKey: DISTILL_FURNACE_QUERY_KEYS.detail(furnaceId) });
    await queryClient.invalidateQueries({ queryKey: DISTILL_FURNACE_QUERY_KEYS.current() });
  }, [furnaceId, isBlankNew, queryClient]);

  const runPolling = useFurnaceRunPolling({
    enabled: Boolean(!isBlankNew && effectiveRunId),
    runId: effectiveRunId,
    initialStatus: selectedRunSummary?.status ?? null,
    onTerminal: (finishedRun) => {
      void refreshFurnace();
      if (!finishedRun.summary.styleDeleted) {
        void queryClient.invalidateQueries({
          queryKey: DISTILL_QUERY_KEYS.style(finishedRun.summary.styleId),
        });
      }
    },
    onReconnect: () => {
      void refreshFurnace();
    },
  });

  // Fetch style detail for Trial tab when ?tab=trial is active
  const activeRun = runPolling.run;
  const trialStyleId =
    tab === "trial" && activeRun && !activeRun.summary.styleDeleted
      ? activeRun.summary.styleId
      : null;
  const trialStyleQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.style(trialStyleId ?? ""),
    queryFn: ({ signal }) => distillApi.getStyle(trialStyleId!, { signal }),
    enabled: Boolean(trialStyleId),
    retry: false,
  });
  const trialStyle =
    trialStyleId && trialStyleQuery.data?.id === trialStyleId ? trialStyleQuery.data : null;

  // Flush pending edits when hiding tab / leaving
  React.useEffect(() => {
    const flushIfNeeded = () => {
      if (sync.hasPendingEdits) void sync.flushNow();
    };
    const onVis = () => {
      if (document.visibilityState === "hidden") flushIfNeeded();
    };
    document.addEventListener("visibilitychange", onVis);
    window.addEventListener("pagehide", flushIfNeeded);
    return () => {
      document.removeEventListener("visibilitychange", onVis);
      window.removeEventListener("pagehide", flushIfNeeded);
    };
  }, [sync]);

  const handleAddInputs = async (inputs: FurnaceInput[]) => {
    if (inputs.length === 0 || addingItems) return;
    setAddingItems(true);
    try {
      const latest = serverFurnace ? await saveBeforeAction() : null;
      if (serverFurnace && !latest) return;
      const added = await distillFurnaceApi.addItems({
        operationId: createDistillOperationId(),
        furnaceId: latest?.id ?? null,
        inputs,
        newFurnace: isBlankNew,
      });
      sync.syncFromServer(added.furnace);
      if (isBlankNew || added.furnace.id !== furnaceId) {
        onUrlChange({ furnaceId: added.furnace.id, replace: true });
      }
      toast.success(
        added.itemIds.length === 1
          ? t("toast.addedOne", {
              name:
                added.furnace.recipe.items.find((i) => i.id === added.itemIds[0])?.title ||
                t("items.kindText"),
            })
          : t("toast.addedMany", { count: added.itemIds.length }),
        {
          duration: 6000,
          action: {
            label: t("toast.undo"),
            onClick: () => {
              void distillFurnaceApi
                .removeItems(added.furnace.id, added.itemIds)
                .then((after) => {
                  sync.syncFromServer(after);
                  toast.success(t("toast.undone"));
                })
                .catch((undoErr) => {
                  toast.error(formatFurnaceError(undoErr, t, t("toast.undoFailed")));
                });
            },
          },
        },
      );
    } catch (err) {
      toast.error(formatFurnaceError(err, t, t("toast.addFailed")));
    } finally {
      setAddingItems(false);
    }
  };

  const handleRemoveItem = async (item: FurnaceItem) => {
    if (!serverFurnace) return;
    const latest = await saveBeforeAction();
    if (!latest) return;
    const removedSnapshot = item;
    try {
      const updated = await distillFurnaceApi.removeItems(latest.id, [item.id]);
      sync.syncFromServer(updated);
      toast.success(t("toast.itemRemoved", { name: item.title || item.parts[0]?.title || "" }), {
        duration: 6000,
        action: {
          label: t("toast.undo"),
          onClick: () => {
            sync.enqueueEdit(
              (current) =>
                current.items.some((it) => it.id === removedSnapshot.id)
                  ? current
                  : { ...current, items: [...current.items, removedSnapshot] },
              true,
            );
          },
        },
      });
    } catch (err) {
      toast.error(formatFurnaceError(err, t));
    }
  };

  // 改动没存上时不能接着用旧的投料往下做，否则会漏掉用户刚改的内容。
  const saveBeforeAction = async (): Promise<Furnace | null> => {
    const latest = await sync.flushNow();
    if (!latest) toast.error(t("modes.saveFailed"));
    return latest;
  };

  const handleToggleFollow = async (itemId: string, follow: boolean) => {
    if (!serverFurnace || followBusyItemId) return;
    setFollowBusyItemId(itemId);
    try {
      const latest = await saveBeforeAction();
      if (!latest) return;
      const updated = await distillFurnaceApi.setFollow(latest.id, {
        baseRevision: latest.revision,
        itemId,
        follow,
      });
      sync.syncFromServer(updated);
      toast.success(follow ? t("toast.followEnabled") : t("toast.followDisabled"));
    } catch (err) {
      toast.error(formatFurnaceError(err, t));
    } finally {
      setFollowBusyItemId(null);
    }
  };

  const handleTemplateChange = async (templateId: string) => {
    if (!serverFurnace || !templateId || templateBusy) return;
    setTemplateBusy(true);
    try {
      const latest = await saveBeforeAction();
      if (!latest) return;
      const updated = await distillFurnaceApi.setTemplate(latest.id, {
        baseRevision: latest.revision,
        templateId,
      });
      sync.syncFromServer(updated);
      toast.success(t("toast.templateChanged"));
    } catch (err) {
      toast.error(formatFurnaceError(err, t));
    } finally {
      setTemplateBusy(false);
    }
  };

  const handleStartBrew = async (options?: {
    fromRunId?: string | null;
    outputLocks?: FurnaceOutputLock[];
  }) => {
    if (!serverFurnace || startingBrew || rebrewBusy) return;
    const isRebrew = Boolean(options?.fromRunId);
    if (isRebrew) setRebrewBusy(true);
    else setStartingBrew(true);

    try {
      const latest = await saveBeforeAction();
      if (!latest) return;
      const locksToSend = options?.outputLocks ?? latest.recipe.outputLocks;
      const sig = JSON.stringify({
        furnaceId: latest.id,
        rev: latest.revision,
        fromRunId: options?.fromRunId ?? null,
        locks: locksToSend.map((l) => `${l.id}:${l.targetId}`),
      });
      const operationId = allocateStartOperationId(sig);

      const started = await distillFurnaceApi.startRun({
        operationId,
        furnaceId: latest.id,
        baseRevision: latest.revision,
        fromRunId: options?.fromRunId ?? null,
        outputLocks: locksToSend,
      });
      pendingStartOpRef.current = null;
      setRetryingSameOpNotice(false);
      runPolling.applyRunSnapshot(started);
      await refreshFurnace();
      onUrlChange({
        furnaceId: latest.id,
        runId: started.summary.runId,
        tab: "run",
        replace: true,
      });
    } catch (err) {
      setRetryingSameOpNotice(true);
      toast.error(formatFurnaceError(err, t));
      void refreshFurnace();
    } finally {
      setStartingBrew(false);
      setRebrewBusy(false);
    }
  };

  const handleLockOutput = async (targetRunId: string, targetId: string) => {
    if (!serverFurnace) return false;
    const latest = await saveBeforeAction();
    if (!latest) return false;
    const updated = await distillFurnaceApi.lockOutput(latest.id, {
      baseRevision: latest.revision,
      runId: targetRunId,
      targetId,
    });
    sync.syncFromServer(updated);
    return true;
  };

  const handleUnlockOutput = (targetRunId: string, targetId: string) => {
    if (!serverFurnace) return;
    sync.enqueueEdit(
      (current) => ({
        ...current,
        outputLocks: current.outputLocks.filter(
          (l) => !(l.targetId === targetId && l.runId === targetRunId),
        ),
      }),
      true,
    );
  };

  const handleLoadRunMaterials = async (targetRunId: string) => {
    if (!serverFurnace) return;
    const latest = await saveBeforeAction();
    if (!latest) return;
    const targetOrdinal =
      latest.runs.find((r) => r.runId === targetRunId)?.ordinal ??
      activeRun?.summary.ordinal ??
      1;
    try {
      const updated = await distillFurnaceApi.loadRun(latest.id, {
        baseRevision: latest.revision,
        runId: targetRunId,
      });
      sync.syncFromServer(updated);
      onUrlChange({ tab: "materials", replace: true });
      toast.success(t("toast.runLoadedToMaterials", { ordinal: targetOrdinal }));
    } catch (err) {
      toast.error(formatFurnaceError(err, t));
    }
  };

  const handleDiscardFurnace = async () => {
    if (!serverFurnace) return;
    const targetId = serverFurnace.id;
    try {
      await distillFurnaceApi.discardFurnace(targetId);
      void queryClient.invalidateQueries({ queryKey: DISTILL_FURNACE_QUERY_KEYS.list() });
      void queryClient.invalidateQueries({ queryKey: DISTILL_FURNACE_QUERY_KEYS.current() });
      onUrlChange({ furnaceId: "new", runId: null, tab: null, replace: true });
      toast.success(t("toast.furnaceDiscarded"), {
        duration: 6000,
        action: {
          label: t("toast.undo"),
          onClick: () => {
            void distillFurnaceApi
              .restoreFurnace(targetId)
              .then((restored) => {
                updateFurnaceCache(restored);
                onUrlChange({ furnaceId: restored.id, replace: true });
                toast.success(t("toast.furnaceRestored"));
              })
              .catch((undoErr) => {
                toast.error(formatFurnaceError(undoErr, t));
              });
          },
        },
      });
    } catch (err) {
      toast.error(formatFurnaceError(err, t));
    }
  };

  const handleRecipeLoaded = (loaded: FurnaceLoaded) => {
    sync.syncFromServer(loaded.furnace);
    setLoadNotices(loaded.notices);
    onUrlChange({
      furnaceId: loaded.furnace.id,
      runId: loaded.furnace.runs[0]?.runId ?? null,
      tab: "materials",
      replace: false,
    });
  };

  const handleAddCustomTarget = () => {
    const trimmed = customTargetInput.trim();
    if (!trimmed) return;
    const newTarget: FurnaceTarget = {
      id: createId(),
      key: null,
      title: trimmed,
      enabled: true,
      formatOverride: null,
      keepLockId: null,
      keepAllLocks: false,
    };
    sync.enqueueEdit(
      (current) => ({ ...current, targets: [...current.targets, newTarget] }),
      true,
    );
    setCustomTargetInput("");
  };

  const effectiveModelSelection = recipe.model ?? serverPreview?.model ?? config?.defaultModel ?? null;
  const ownModelChoice = React.useMemo(
    () => trialModelSelectionToChoice(recipe.model),
    [recipe.model],
  );
  const inheritedModelChoice = React.useMemo(
    () => trialModelSelectionToChoice(serverPreview?.model ?? config?.defaultModel ?? null),
    [config?.defaultModel, serverPreview?.model],
  );
  const streamChoice: StreamChoice =
    recipe.model?.streamOverride === true
      ? "on"
      : recipe.model?.streamOverride === false
        ? "off"
        : "follow";
  const isSiwc = isTrialSelectionSiwc(settings, effectiveModelSelection);

  const hasActiveRun = Boolean(
    serverFurnace?.runs.some((r) => isFurnaceRunActive(r.status)) ||
      (activeRun && isFurnaceRunActive(activeRun.summary.status)),
  );
  const canBrewNow =
    Boolean(serverFurnace) &&
    !hasActiveRun &&
    !startingBrew &&
    !effectiveBlockingCode &&
    !(effectiveRequestCount > 0 && (effectiveModelError || isSiwc));

  const blockingMessage = React.useMemo(() => {
    if (hasActiveRun) return t("errors.furnace_busy");
    if (effectiveBlockingCode) {
      return formatFurnaceErrorCode(effectiveBlockingCode, t) ?? t("errors.generic");
    }
    if (effectiveRequestCount > 0 && isSiwc) {
      return t("config.siwcUnsupported");
    }
    if (effectiveRequestCount > 0 && effectiveModelError) {
      return formatFurnaceErrorCode(effectiveModelError, t) ?? t("errors.generic");
    }
    return null;
  }, [effectiveBlockingCode, effectiveModelError, effectiveRequestCount, hasActiveRun, isSiwc, t]);

  const activeMobileTab: "materials" | "run" = tab === "run" ? "run" : "materials";
  const runsCount = serverFurnace?.runs.length ?? 0;

  return (
    <div className="rk-management flex h-dvh flex-col overflow-hidden" data-testid="furnace-panel">
      {/* Top Header: single row at 360px (Back, Title switcher, More) */}
      <header className="rk-tool-bar shrink-0 border-b">
        <div className="mx-auto flex min-h-12 w-full max-w-[1440px] flex-nowrap items-center gap-1.5 px-3 py-1 sm:px-4">
          <Button
            type="button"
            variant="ghost"
            size="sm"
            className={cn("shrink-0", TOUCH_BTN_CLASS)}
            onClick={onBackToLibrary}
          >
            <ArrowLeft className="size-4" />
            <span className="hidden sm:inline">{t("nav.backToLibrary")}</span>
          </Button>

          {/* Furnace title + recent furnaces switcher */}
          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <button
                type="button"
                className="mr-auto flex min-h-10 min-w-0 items-center gap-1 rounded-md px-1.5 py-1 text-left text-sm font-semibold hover:bg-accent sm:min-h-8"
                aria-label={t("nav.switchFurnace")}
              >
                <Flame className="size-4 shrink-0 text-primary" />
                <span className="truncate sm:max-w-60">
                  {serverFurnace?.name.trim() || t("nav.title")}
                </span>
                <ChevronDown className="size-3.5 shrink-0 text-muted-foreground" />
              </button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="start" className="w-64">
              <DropdownMenuItem
                onSelect={() => {
                  void sync.flushNow().then(() =>
                    onUrlChange({ furnaceId: "new", runId: null, tab: "materials", replace: false }),
                  );
                }}
              >
                <Plus className="size-4" />
                <span>{t("nav.newEmptyFurnace")}</span>
              </DropdownMenuItem>
              {recentFurnaces.length > 0 && <DropdownMenuSeparator />}
              {recentFurnaces.map((item) => (
                <DropdownMenuItem
                  key={item.id}
                  onSelect={() => {
                    if (item.id === furnaceId) return;
                    void sync.flushNow().then(() =>
                      onUrlChange({ furnaceId: item.id, runId: null, tab: null, replace: false }),
                    );
                  }}
                >
                  <FolderOpen className="size-4 shrink-0" />
                  <span className="min-w-0 flex-1 truncate">
                    {item.name || t("nav.title")}
                  </span>
                  {item.id === furnaceId && (
                    <Badge variant="secondary" className="h-4 px-1 text-[10px]">
                      {t("nav.currentFurnace")}
                    </Badge>
                  )}
                </DropdownMenuItem>
              ))}
            </DropdownMenuContent>
          </DropdownMenu>

          <Button
            type="button"
            variant="outline"
            size="sm"
            className="hidden sm:inline-flex"
            onClick={() => setRecipeDialogOpen(true)}
          >
            <BookMarked className="size-4" />
            <span>{t("nav.recipes")}</span>
          </Button>

          {serverFurnace && recipe.items.length > 0 && (
            <Button
              type="button"
              variant="ghost"
              size="sm"
              className="hidden md:inline-flex"
              onClick={() => setRecipeDialogOpen(true)}
            >
              <Save className="size-4" />
              <span>{t("nav.saveRecipe")}</span>
            </Button>
          )}

          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <Button
                type="button"
                variant="ghost"
                size="icon-sm"
                className={cn("shrink-0", TOUCH_ICON_CLASS)}
                aria-label={t("nav.moreActions")}
              >
                <MoreHorizontal className="size-4" />
              </Button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="end">
              <DropdownMenuItem onSelect={() => setRecipeDialogOpen(true)}>
                <BookMarked className="size-4" />
                <span>{t("nav.recipes")}</span>
              </DropdownMenuItem>
              {serverFurnace && recipe.items.length > 0 && (
                <DropdownMenuItem onSelect={() => setRecipeDialogOpen(true)}>
                  <Save className="size-4" />
                  <span>{t("nav.saveRecipe")}</span>
                </DropdownMenuItem>
              )}
              <DropdownMenuItem onSelect={() => setImportFileOpen(true)}>
                <Upload className="size-4" />
                <span>{t("nav.importRecipe")}</span>
              </DropdownMenuItem>
              <DropdownMenuItem asChild>
                <Link to="/settings/distill">
                  <Settings className="size-4" />
                  <span>{td("nav.settings")}</span>
                </Link>
              </DropdownMenuItem>
              {serverFurnace && (
                <>
                  <DropdownMenuSeparator />
                  <DropdownMenuItem
                    variant="destructive"
                    onSelect={() => void handleDiscardFurnace()}
                  >
                    <Trash2 className="size-4" />
                    <span>{t("nav.discardFurnace")}</span>
                  </DropdownMenuItem>
                </>
              )}
            </DropdownMenuContent>
          </DropdownMenu>
        </div>
      </header>

      {/* Narrow-screen Materials / Output switcher (hidden on lg+ where side-by-side is active, and hidden during Trial) */}
      {tab !== "trial" && serverFurnace && (
        <div className="shrink-0 border-b bg-background px-3 py-1.5 lg:hidden">
          <div className="mx-auto flex max-w-[1440px] items-center justify-between gap-2">
            <DistillSegmented
              value={activeMobileTab}
              onChange={(nextTab) => onUrlChange({ tab: nextTab, replace: true })}
              options={[
                { value: "materials", label: t("nav.tabMaterials") },
                {
                  value: "run",
                  label:
                    runsCount > 0
                      ? t("nav.tabRunWithCount", { count: runsCount })
                      : t("nav.tabRun"),
                },
              ]}
            />
            {sync.saveState === "saving" && (
              <span className="text-[11px] text-muted-foreground">{t("modes.savingChanges")}</span>
            )}
            {sync.saveState === "replaying" && (
              <span className="text-[11px] text-amber-700 dark:text-amber-300">
                {t("modes.saveConflictReplaying")}
              </span>
            )}
          </div>
        </div>
      )}

      {/* Main Content */}
      {tab === "trial" && effectiveRunId ? (
        <main className="min-h-0 flex-1 overflow-y-auto px-3 py-3 sm:px-4">
          <div className="mx-auto max-w-[1160px] space-y-3">
            <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border bg-primary/5 px-3 py-2 text-xs">
              <span className="font-semibold text-primary">
                {activeRun
                  ? t("nav.trialHeader", { ordinal: activeRun.summary.ordinal })
                  : t("nav.tabTrial")}
              </span>
              <Button
                type="button"
                variant="outline"
                size="xs"
                onClick={() =>
                  onUrlChange({
                    tab: "run",
                    trialCandidate: null,
                    group: null,
                    round: null,
                    piece: null,
                    replace: true,
                  })
                }
              >
                <ArrowLeft className="size-3.5" />
                <span>{t("nav.backToRun")}</span>
              </Button>
            </div>

            {(!activeRun || (trialStyleQuery.isLoading && !trialStyle)) ? (
              <p className="flex items-center gap-2 py-10 text-sm text-muted-foreground" role="status">
                <Loader2 className="size-4 motion-safe:animate-spin" />
                <span>{td("common.loading")}</span>
              </p>
            ) : activeRun.summary.styleDeleted ? (
              <p className="rounded-lg border bg-muted/40 p-4 text-sm text-muted-foreground">
                {t("run.styleDeletedNote")}
              </p>
            ) : (
              <DistillTrialPanel
                style={trialStyle}
                config={config}
                initialGroupId={trialGroupId}
                initialRoundId={trialRoundId}
                initialPieceId={trialPieceId}
                initialCandidateId={trialCandidateId}
                onUrlStateChange={(next) =>
                  onUrlChange({
                    group: next.group,
                    round: next.round,
                    piece: next.piece,
                    ...(next.clearInitialSource ? { trialCandidate: null } : {}),
                    replace: true,
                  })
                }
                onOpenStyleTab={() =>
                  onUrlChange({
                    tab: "run",
                    trialCandidate: null,
                    group: null,
                    round: null,
                    piece: null,
                    replace: true,
                  })
                }
                onStyleUpdated={(updated) => {
                  queryClient.setQueryData(DISTILL_QUERY_KEYS.style(updated.id), updated);
                  onStyleUpdated(updated);
                }}
                onStyleCreated={(created) => {
                  void onRefreshLibrary();
                  onOpenStyle(created.id, "style");
                }}
                onRefreshStyle={async () => {
                  if (trialStyleId) {
                    await queryClient.invalidateQueries({
                      queryKey: DISTILL_QUERY_KEYS.style(trialStyleId),
                    });
                  }
                }}
              />
            )}
          </div>
        </main>
      ) : !isBlankNew && furnaceQuery.isLoading && !serverFurnace ? (
        <main className="flex flex-1 items-center justify-center p-8">
          <p className="flex items-center gap-2 text-sm text-muted-foreground" role="status">
            <Loader2 className="size-4 motion-safe:animate-spin" />
            <span>{td("common.loading")}</span>
          </p>
        </main>
      ) : !isBlankNew && furnaceQuery.isError && !serverFurnace ? (
        <main className="mx-auto flex max-w-md flex-1 flex-col items-center justify-center gap-3 p-8 text-center">
          <p role="alert" className="text-sm text-destructive">
            {formatFurnaceError(furnaceQuery.error, t)}
          </p>
          <div className="flex flex-wrap justify-center gap-2">
            <Button type="button" variant="outline" size="sm" onClick={() => void furnaceQuery.refetch()}>
              <RefreshCw className="size-4" />
              <span>{td("common.retry")}</span>
            </Button>
            <Button
              type="button"
              size="sm"
              onClick={() => onUrlChange({ furnaceId: "new", runId: null, tab: null, replace: true })}
            >
              <Plus className="size-4" />
              <span>{t("nav.newEmptyFurnace")}</span>
            </Button>
          </div>
        </main>
      ) : !serverFurnace || (recipe.items.length === 0 && serverFurnace.runs.length === 0) ? (
        /* Empty furnace onboarding screen */
        <main className="min-h-0 flex-1 overflow-y-auto px-3 py-8 sm:px-4">
          <div className="mx-auto max-w-lg space-y-5 text-center">
            <div className="mx-auto flex size-12 items-center justify-center rounded-2xl bg-primary/10 text-primary">
              <Flame className="size-6" />
            </div>
            <div className="space-y-1.5">
              <h1 className="text-base font-semibold text-foreground">{t("empty.title")}</h1>
              <p className="text-sm text-muted-foreground">{t("empty.desc")}</p>
            </div>
            <div className="flex flex-wrap justify-center gap-2">
              <Button
                type="button"
                size="sm"
                className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
                onClick={() => setAddDialog({ open: true, tab: "library" })}
              >
                <Plus className="size-4" />
                <span>{t("empty.pickFromLibrary")}</span>
              </Button>
              <Button
                type="button"
                variant="outline"
                size="sm"
                className={TOUCH_BTN_CLASS}
                onClick={() => setAddDialog({ open: true, tab: "paste" })}
              >
                <PenLine className="size-4" />
                <span>{t("empty.pastePrompt")}</span>
              </Button>
              <Button
                type="button"
                variant="outline"
                size="sm"
                className={TOUCH_BTN_CLASS}
                onClick={() => setRecipeDialogOpen(true)}
              >
                <BookMarked className="size-4" />
                <span>{t("empty.openRecipes")}</span>
              </Button>
            </div>
          </div>
        </main>
      ) : (
        /* Active Furnace: side-by-side on wide screen (lg+), tabbed single column on narrow (360px) */
        <main className="min-h-0 flex-1 overflow-y-auto px-3 py-3 sm:px-4">
          <div className="mx-auto max-w-[1440px] space-y-3">
            {/* Recipe load / preview notices banner */}
            {combinedNotices.length > 0 && (
              <div
                role="status"
                className="flex flex-wrap items-start justify-between gap-2 rounded-lg border border-amber-500/50 bg-amber-500/10 px-3 py-2 text-xs"
              >
                <div className="min-w-0 flex-1 space-y-1">
                  <p className="flex items-center gap-1.5 font-semibold text-amber-900 dark:text-amber-200">
                    <AlertTriangle className="size-3.5 shrink-0" />
                    <span>{t("notices.bannerTitle", { count: combinedNotices.length })}</span>
                  </p>
                  <ul className="space-y-0.5 text-amber-900/90 dark:text-amber-200/90">
                    {combinedNotices.map((notice, idx) => {
                      const itemTitle =
                        recipe.items.find((i) => i.id === notice.itemId)?.title || "";
                      return (
                        <li key={`${notice.itemId}-${notice.kind}-${idx}`}>
                          {itemTitle ? `「${itemTitle}」：` : ""}
                          {t(`notices.${notice.kind}`)}
                        </li>
                      );
                    })}
                  </ul>
                </div>
                {loadNotices.length > 0 && (
                  <Button
                    type="button"
                    variant="ghost"
                    size="xs"
                    onClick={() => setLoadNotices([])}
                  >
                    <X className="size-3.5" />
                    <span>{t("notices.dismiss")}</span>
                  </Button>
                )}
              </div>
            )}

            {sync.recoveryConflict && (
              <div role="alert" className="flex flex-wrap items-center gap-2 bg-muted p-3 text-sm">
                <span>{t("modes.recoveryConflict")}</span>
                <Button type="button" variant="outline" onClick={() => sync.resolveRecovery(false)}>
                  {t("modes.useServer")}
                </Button>
                <Button type="button" variant="outline" onClick={() => sync.resolveRecovery(true)}>
                  {t("modes.useLocal")}
                </Button>
              </div>
            )}
            {/* Save error / conflict sync banner */}
            {sync.saveState === "error" && Boolean(sync.saveError) && (
              <div
                role="alert"
                className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
              >
                <span>
                  {t("modes.saveFailed")}：{formatFurnaceError(sync.saveError, t)}
                </span>
                <Button
                  type="button"
                  variant="outline"
                  size="xs"
                  onClick={() => void sync.flushNow()}
                >
                  <RefreshCw className="size-3" />
                  <span>{t("modes.retrySave")}</span>
                </Button>
              </div>
            )}

            <div className="grid grid-cols-1 items-start gap-4 lg:grid-cols-[minmax(0,1.08fr)_minmax(0,1fr)]">
              {/* LEFT COLUMN: Materials + Mode Switches + Secondary Config + Brew Bar */}
              <div
                className={cn(
                  "min-w-0 space-y-3",
                  activeMobileTab !== "materials" && "hidden lg:block",
                )}
              >
                {/* In-place Weight Mode & Brew Method switches (preserves both weight sets) */}
                <div className="flex flex-wrap items-center gap-x-4 gap-y-2 rounded-lg border bg-card/70 px-3 py-2">
                  <div className="flex flex-wrap items-center gap-2">
                    <span className="text-xs font-medium text-muted-foreground">
                      {t("modes.methodLabel")}
                    </span>
                    <DistillSegmented
                      value={recipe.method}
                      onChange={(method) =>
                        sync.enqueueEdit((current) => ({ ...current, method }), true)
                      }
                      options={[
                        { value: "together", label: t("modes.methodTogether") },
                        { value: "separate", label: t("modes.methodSeparate") },
                      ]}
                    />
                  </div>

                  <div className="flex flex-wrap items-center gap-2">
                    <span className="text-xs font-medium text-muted-foreground">
                      {t("modes.weightModeLabel")}
                    </span>
                    <DistillSegmented
                      value={recipe.weightMode}
                      onChange={(weightMode) =>
                        sync.enqueueEdit((current) => ({ ...current, weightMode }), true)
                      }
                      options={[
                        { value: "per_block", label: t("modes.weightPerBlock") },
                        { value: "overall", label: t("modes.weightOverall") },
                      ]}
                    />
                  </div>

                  <div className="ml-auto hidden items-center gap-1.5 text-[11px] text-muted-foreground lg:flex">
                    {sync.saveState === "saving" && (
                      <>
                        <Loader2 className="size-3 motion-safe:animate-spin" />
                        <span>{t("modes.savingChanges")}</span>
                      </>
                    )}
                    {sync.saveState === "replaying" && (
                      <span className="text-amber-700 dark:text-amber-300">
                        {t("modes.saveConflictReplaying")}
                      </span>
                    )}
                  </div>
                </div>

                {/* Materials List */}
                <FurnaceItemsList
                  recipe={recipe}
                  preview={serverPreview}
                  localPreview={localPreview}
                  notices={combinedNotices}
                  disabled={startingBrew || rebrewBusy}
                  followBusyItemId={followBusyItemId}
                  onEditRecipe={sync.enqueueEdit}
                  onToggleFollow={(itemId, follow) => void handleToggleFollow(itemId, follow)}
                  onRemoveItem={(item) => void handleRemoveItem(item)}
                  onOpenAddDialog={(initialTab) =>
                    setAddDialog({ open: true, tab: initialTab ?? "library" })
                  }
                  onOpenOriginStyle={(styleId) => onOpenStyle(styleId, "style")}
                />

                {/* Secondary Config Collapsible Section */}
                <details className="rounded-lg border bg-card/50 p-3">
                  <summary className="flex cursor-pointer flex-wrap items-center justify-between gap-2 text-sm font-medium text-foreground">
                    <span className="inline-flex items-center gap-1.5">
                      <SlidersHorizontal className="size-3.5 text-muted-foreground" />
                      <span>{t("config.sectionTitle")}</span>
                    </span>
                    <span className="truncate text-xs font-normal text-muted-foreground">
                      {describeTrialModel(effectiveModelSelection, settings, t("config.modelDefault"))}
                    </span>
                  </summary>

                  <div className="mt-3 space-y-4 border-t border-border/60 pt-3">
                    {/* Overall requirement */}
                    <SettingsField label={t("config.requirementLabel")}>
                      <Textarea
                        rows={2}
                        value={recipe.requirement}
                        placeholder={t("config.requirementPlaceholder")}
                        onChange={(event) => {
                          const nextReq = event.target.value;
                          sync.enqueueEdit((current) => ({ ...current, requirement: nextReq }));
                        }}
                        className="text-sm"
                      />
                    </SettingsField>

                    {/* Output targets */}
                    <div className="space-y-2">
                      <div>
                        <span className="text-sm font-medium">{t("config.targetsLabel")}</span>
                        <p className="text-xs text-muted-foreground">{t("config.targetsHint")}</p>
                      </div>
                      <div className="space-y-1.5">
                        {recipe.targets.map((target) => {
                          const modeVal =
                            target.enabled === null ? "auto" : target.enabled ? "on" : "off";
                          return (
                            <div
                              key={target.id}
                              className="flex flex-wrap items-center justify-between gap-2 rounded-md border bg-background px-2.5 py-1.5 text-xs"
                            >
                              <span className="font-medium text-foreground">{target.title}</span>
                              <DistillSegmented<"auto" | "on" | "off">
                                value={modeVal}
                                onChange={(val) => {
                                  const enabled = val === "auto" ? null : val === "on";
                                  sync.enqueueEdit(
                                    (current) => ({
                                      ...current,
                                      targets: current.targets.map((tg) =>
                                        tg.id === target.id ? { ...tg, enabled } : tg,
                                      ),
                                    }),
                                    true,
                                  );
                                }}
                                options={[
                                  { value: "auto", label: t("config.targetAuto") },
                                  { value: "on", label: t("config.targetOn") },
                                  { value: "off", label: t("config.targetOff") },
                                ]}
                              />
                            </div>
                          );
                        })}
                      </div>

                      <div className="flex items-center gap-1.5">
                        <Input
                          value={customTargetInput}
                          onChange={(event) => setCustomTargetInput(event.target.value)}
                          placeholder={t("config.customTargetPlaceholder")}
                          aria-label={t("config.addCustomTarget")}
                          onKeyDown={(event) => {
                            if (event.key === "Enter" && !event.nativeEvent.isComposing) {
                              event.preventDefault();
                              handleAddCustomTarget();
                            }
                          }}
                          className="h-8 flex-1 text-xs"
                        />
                        <Button
                          type="button"
                          variant="outline"
                          size="xs"
                          disabled={!customTargetInput.trim()}
                          onClick={handleAddCustomTarget}
                        >
                          <Plus className="size-3.5" />
                          <span>{t("config.addCustomTarget")}</span>
                        </Button>
                      </div>
                    </div>

                    {/* Template selector */}
                    {templates.length > 0 && (
                      <SettingsField label={t("config.templateLabel")}>
                        <select
                          aria-label={t("config.templateLabel")}
                          disabled={templateBusy}
                          value={recipe.templateId ?? ""}
                          onChange={(event) => {
                            if (event.target.value) void handleTemplateChange(event.target.value);
                          }}
                          className="h-9 w-full rounded-md border bg-background px-2 text-sm"
                        >
                          <option value="">{t("config.templateDefault")}</option>
                          {templates.map((tpl) => (
                            <option key={tpl.id} value={tpl.id}>
                              {tpl.name}
                            </option>
                          ))}
                        </select>
                      </SettingsField>
                    )}

                    {/* Output format editor (reusing existing DistillOutputFormatEditor) */}
                    <div className="space-y-1.5">
                      <span className="text-sm font-medium">{t("config.outputFormatLabel")}</span>
                      <div className="rounded-md border bg-background p-2.5">
                        <DistillOutputFormatEditor
                          value={normalizeOutputFormat(recipe.outputFormat)}
                          onChange={(nextFormat) =>
                            sync.enqueueEdit((current) => ({
                              ...current,
                              outputFormat: nextFormat,
                            }))
                          }
                        />
                      </div>
                    </div>

                    {/* Model picker (reusing existing ModelField) */}
                    <div className="space-y-2">
                      <ModelField
                        label={t("config.modelLabel")}
                        follow={t("config.modelDefault")}
                        choice={ownModelChoice}
                        inherited={inheritedModelChoice}
                        onChange={(choice) => {
                          const nextSelection = buildTrialModelSelection(
                            settings,
                            choice,
                            recipe.model?.streamOverride ?? null,
                          );
                          sync.enqueueEdit(
                            (current) => ({ ...current, model: nextSelection }),
                            true,
                          );
                        }}
                      />
                      {isSiwc && (
                        <p role="alert" className="text-xs text-destructive">
                          {t("config.siwcUnsupported")}
                        </p>
                      )}
                      {effectiveModelSelection?.providerType !== "antigravity_cli" && (
                        <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
                          <span className="font-medium text-muted-foreground">
                            {t("config.streamLabel")}
                          </span>
                          <DistillSegmented<StreamChoice>
                            value={streamChoice}
                            onChange={(nextStream) => {
                              const override =
                                nextStream === "follow" ? null : nextStream === "on";
                              sync.enqueueEdit(
                                (current) => ({
                                  ...current,
                                  model: buildTrialModelSelection(
                                    settings,
                                    trialModelSelectionToChoice(current.model),
                                    override,
                                  ),
                                }),
                                true,
                              );
                            }}
                            options={[
                              { value: "follow", label: t("config.streamFollow") },
                              { value: "on", label: t("config.streamOn") },
                              { value: "off", label: t("config.streamOff") },
                            ]}
                          />
                        </div>
                      )}
                    </div>
                  </div>
                </details>

                {/* Primary Brew Action Bar */}
                <div className="sticky bottom-0 z-10 space-y-2 rounded-xl border bg-background/95 p-3 shadow-sm backdrop-blur supports-[backdrop-filter]:bg-background/85">
                  {effectiveRequestCount === 0 && !blockingMessage && (
                    <p className="text-xs text-muted-foreground">{t("brew.zeroRequestsHint")}</p>
                  )}

                  {blockingMessage && (
                    <div
                      role="status"
                      className="flex flex-wrap items-center justify-between gap-2 text-xs text-amber-700 dark:text-amber-300"
                    >
                      <span>
                        {t("brew.blockedPrefix")}
                        {blockingMessage}
                      </span>
                      {effectiveModelError === "no_model" && (
                        <Button variant="outline" size="xs" asChild>
                          <Link to="/settings/distill">{t("brew.goSettings")}</Link>
                        </Button>
                      )}
                    </div>
                  )}

                  {retryingSameOpNotice && (
                    <p className="text-[11px] text-muted-foreground">{t("brew.retryingSameOp")}</p>
                  )}

                  <div className="flex flex-wrap items-center gap-2">
                    <BlockedActionButton
                      type="button"
                      variant="outline"
                      size="sm"
                      blockedReason={
                        recipe.items.length === 0 ? t("errors.furnace_empty") : null
                      }
                      onClick={() => setRecipeDialogOpen(true)}
                      className="shrink-0"
                    >
                      <Save className="size-4" />
                      <span>{t("nav.saveRecipe")}</span>
                    </BlockedActionButton>

                    <BlockedActionButton
                      type="button"
                      size="sm"
                      busy={startingBrew}
                      blockedReason={
                        !canBrewNow ? (blockingMessage ?? t("errors.furnace_empty")) : null
                      }
                      onClick={() => void handleStartBrew()}
                      className="min-w-0 flex-1"
                    >
                      {startingBrew ? (
                        <Loader2 className="size-4 motion-safe:animate-spin" />
                      ) : (
                        <Flame className="size-4" />
                      )}
                      <span className="truncate">
                        {startingBrew
                          ? t("brew.starting")
                          : effectiveRequestCount === 0
                            ? t("brew.startZeroRequests")
                            : t("brew.startWithRequests", { count: effectiveRequestCount })}
                      </span>
                    </BlockedActionButton>
                  </div>
                </div>
              </div>

              {/* RIGHT COLUMN: Run Output Panel */}
              <div
                className={cn(
                  "min-w-0",
                  activeMobileTab !== "run" && "hidden lg:block",
                )}
              >
                <FurnaceRunPanel
                  furnace={serverFurnace}
                  selectedRunId={effectiveRunId}
                  run={activeRun}
                  runLoading={runPolling.loading}
                  runError={runPolling.error}
                  isPolling={runPolling.isPolling}
                  reconnecting={runPolling.reconnecting}
                  rebrewBusy={rebrewBusy}
                  onSelectRun={(nextRunId) =>
                    onUrlChange({ runId: nextRunId, tab: "run", replace: true })
                  }
                  onRunSnapshot={runPolling.applyRunSnapshot}
                  onRefreshFurnace={refreshFurnace}
                  onOpenTrial={(targetRunId, options) =>
                    onUrlChange({
                      runId: targetRunId,
                      tab: "trial",
                      trialCandidate: options?.candidateId ?? null,
                      replace: false,
                    })
                  }
                  onLockOutput={handleLockOutput}
                  onUnlockOutput={handleUnlockOutput}
                  onRebrewSameMaterials={(fromRunId) => handleStartBrew({ fromRunId })}
                  onLoadRunMaterials={handleLoadRunMaterials}
                  onOpenFiledStyle={(styleId) => onOpenStyle(styleId, "style")}
                  onOpenMerge={onOpenMerge}
                  onStyleUpdated={onStyleUpdated}
                  onRefreshLibrary={onRefreshLibrary}
                />
              </div>
            </div>
          </div>
        </main>
      )}

      {/* Dialogs rendered at root in stack order so Esc closes innermost layer first */}
      <FurnaceAddMaterialDialog
        open={addDialog.open}
        initialTab={addDialog.tab}
        styles={styles}
        targets={recipe.targets}
        busy={addingItems}
        onOpenChange={(open) => setAddDialog((prev) => ({ ...prev, open }))}
        onAddInputs={handleAddInputs}
      />

      <RecipeDialog
        open={recipeDialogOpen}
        furnace={serverFurnace}
        onBeforeSaveCurrent={saveBeforeAction}
        onOpenChange={setRecipeDialogOpen}
        onLoaded={handleRecipeLoaded}
        onFurnaceSavedAsRecipe={() => {
          void refreshFurnace();
        }}
      />

      {importFileOpen && (
        <RecipeFileDialog
          recipeId={null}
          onImported={() => {
            setImportFileOpen(false);
            void queryClient.invalidateQueries({ queryKey: DISTILL_FURNACE_QUERY_KEYS.recipes() });
            setRecipeDialogOpen(true);
          }}
          onDismiss={() => setImportFileOpen(false)}
        />
      )}
    </div>
  );
}
