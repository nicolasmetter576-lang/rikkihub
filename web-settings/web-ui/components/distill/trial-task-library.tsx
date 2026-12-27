import * as React from "react";
import {
  ArrowRightLeft,
  Check,
  CopyPlus,
  EyeOff,
  Loader2,
  Pencil,
  Plus,
  RotateCcw,
  Search,
  Sparkles,
  Trash2,
  X,
} from "lucide-react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import {
  Dialog,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import { cn } from "~/lib/utils";
import { useSettingsStore } from "~/stores";
import { ModelField } from "@overlay/components/settings/model-field";
import {
  SettingsDialogContent,
  SettingsField,
  SettingsSegmented,
} from "@overlay/components/settings/settings-ui";
import { createDistillOperationId } from "@overlay/lib/distill";
import { createId } from "@overlay/lib/id";
import type { DistillModelSelection } from "@overlay/lib/distill-types";
import {
  buildTrialModelSelection,
  distillTrialApi,
  formatTrialError,
  isTrialSelectionSiwc,
  trialModelSelectionToChoice,
  type DistillTrialTask,
  type DistillTrialTaskMode,
} from "@overlay/lib/distill-trial";

const MODES: readonly DistillTrialTaskMode[] = ["free", "rewrite", "continue"];

export function normalizeTrialMode(mode: string | null | undefined): DistillTrialTaskMode {
  if (mode === "rewrite" || mode === "continue") return mode;
  return "free";
}

export function validateTrialTask(
  task: Pick<DistillTrialTask, "mode" | "prompt" | "material">,
  t: TFunction<"distillTrial">,
): string | null {
  if (!task.prompt.trim()) return t("tasks.promptRequired");
  const mode = normalizeTrialMode(task.mode);
  if ((mode === "rewrite" || mode === "continue") && !task.material.trim()) {
    return t("tasks.materialRequired");
  }
  return null;
}

export interface TrialTaskFormDialogProps {
  open: boolean;
  styleId: string;
  initialTask?: DistillTrialTask | null;
  defaultScope?: "global" | "style";
  /** When true, edits a question copy for the current trial only (does not POST to task library). */
  ephemeralOnly?: boolean;
  onOpenChange: (open: boolean) => void;
  onSubmitTask: (task: DistillTrialTask) => Promise<void> | void;
}

export function TrialTaskFormDialog({
  open,
  styleId,
  initialTask = null,
  defaultScope = "global",
  ephemeralOnly = false,
  onOpenChange,
  onSubmitTask,
}: TrialTaskFormDialogProps) {
  const { t } = useTranslation("distillTrial");
  const [title, setTitle] = React.useState("");
  const [mode, setMode] = React.useState<DistillTrialTaskMode>("free");
  const [scope, setScope] = React.useState<"global" | "style">(defaultScope);
  const [focus, setFocus] = React.useState("");
  const [saving, setSaving] = React.useState(false);

  // Preserve per-mode prompt & material inputs when switching between free / rewrite / continue.
  const [modeDrafts, setModeDrafts] = React.useState<
    Record<DistillTrialTaskMode, { prompt: string; material: string }>
  >({
    free: { prompt: "", material: "" },
    rewrite: { prompt: "", material: "" },
    continue: { prompt: "", material: "" },
  });

  React.useEffect(() => {
    if (!open) return;
    const initMode = normalizeTrialMode(initialTask?.mode);
    setTitle(initialTask?.title ?? "");
    setMode(initMode);
    setScope(initialTask ? (initialTask.styleId ? "style" : "global") : defaultScope);
    setFocus(initialTask?.focus ?? "");
    setModeDrafts({
      free: {
        prompt: initMode === "free" ? (initialTask?.prompt ?? "") : "",
        material: initMode === "free" ? (initialTask?.material ?? "") : "",
      },
      rewrite: {
        prompt: initMode === "rewrite" ? (initialTask?.prompt ?? "") : "",
        material: initMode === "rewrite" ? (initialTask?.material ?? "") : "",
      },
      continue: {
        prompt: initMode === "continue" ? (initialTask?.prompt ?? "") : "",
        material: initMode === "continue" ? (initialTask?.material ?? "") : "",
      },
    });
  }, [defaultScope, initialTask, open]);

  const currentDraft = modeDrafts[mode];

  const updateCurrentDraft = (patch: Partial<{ prompt: string; material: string }>) => {
    setModeDrafts((prev) => ({
      ...prev,
      [mode]: { ...prev[mode], ...patch },
    }));
  };

  const materialLabel =
    mode === "rewrite"
      ? t("tasks.fieldMaterialRewrite")
      : mode === "continue"
        ? t("tasks.fieldMaterialContinue")
        : t("tasks.fieldMaterialFree");

  const handleSubmit = async (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (saving) return;
    const candidate: DistillTrialTask = {
      id: initialTask?.id ?? createId(),
      styleId: ephemeralOnly
        ? (initialTask?.styleId ?? null)
        : scope === "style"
          ? styleId
          : null,
      title: title.trim(),
      mode,
      prompt: currentDraft.prompt.trim(),
      material: currentDraft.material,
      focus: focus.trim(),
      revision: initialTask?.revision ?? 0,
      deleted: false,
      builtIn: initialTask?.builtIn ?? false,
    };
    const errorMsg = validateTrialTask(candidate, t);
    if (errorMsg) {
      toast.error(errorMsg);
      return;
    }
    setSaving(true);
    try {
      await onSubmitTask(candidate);
      onOpenChange(false);
    } catch (error) {
      toast.error(formatTrialError(error, t, t("common.actionFailed")));
    } finally {
      setSaving(false);
    }
  };

  return (
    <Dialog open={open} onOpenChange={(next) => !saving && onOpenChange(next)}>
      <SettingsDialogContent className="sm:max-w-2xl">
        <DialogHeader>
          <DialogTitle>
            {ephemeralOnly
              ? initialTask
                ? t("setup.editOnceTitle")
                : t("setup.addAdhoc")
              : initialTask
                ? t("tasks.editTask")
                : t("tasks.newTask")}
          </DialogTitle>
          {ephemeralOnly && <DialogDescription>{t("setup.editOnceHint")}</DialogDescription>}
        </DialogHeader>

        <form onSubmit={(event) => void handleSubmit(event)} className="space-y-3">
          <div className="flex flex-wrap items-end gap-3">
            <SettingsField label={t("tasks.fieldMode")} className="shrink-0">
              <SettingsSegmented
                value={mode}
                onChange={(next) => setMode(next)}
                options={MODES.map((m) => ({ value: m, label: t(`mode.${m}`) }))}
              />
            </SettingsField>

            {!ephemeralOnly && !initialTask?.builtIn && (
              <SettingsField label={t("tasks.fieldScope")} className="shrink-0">
                <SettingsSegmented
                  value={scope}
                  onChange={(next) => setScope(next)}
                  options={[
                    { value: "global", label: t("tasks.scopeGlobal") },
                    { value: "style", label: t("tasks.scopeStyle") },
                  ]}
                />
              </SettingsField>
            )}
          </div>

          <SettingsField label={t("tasks.fieldTitle")}>
            <Input
              value={title}
              disabled={saving}
              onChange={(event) => setTitle(event.target.value)}
              placeholder={t("tasks.fieldTitlePlaceholder")}
            />
          </SettingsField>

          <SettingsField label={t("tasks.fieldPrompt")}>
            <Textarea
              rows={4}
              value={currentDraft.prompt}
              disabled={saving}
              onChange={(event) => updateCurrentDraft({ prompt: event.target.value })}
              placeholder={t("tasks.fieldPromptPlaceholder")}
            />
          </SettingsField>

          <SettingsField label={materialLabel}>
            <Textarea
              rows={mode === "free" ? 3 : 6}
              value={currentDraft.material}
              disabled={saving}
              onChange={(event) => updateCurrentDraft({ material: event.target.value })}
              placeholder={t("tasks.fieldMaterialPlaceholder")}
              className="leading-relaxed"
            />
          </SettingsField>

          <SettingsField label={t("tasks.fieldFocus")}>
            <Input
              value={focus}
              disabled={saving}
              onChange={(event) => setFocus(event.target.value)}
              placeholder={t("tasks.fieldFocusPlaceholder")}
            />
          </SettingsField>

          <DialogFooter>
            <Button
              type="button"
              variant="ghost"
              disabled={saving}
              onClick={() => onOpenChange(false)}
            >
              {t("common.cancel")}
            </Button>
            <Button type="submit" disabled={saving}>
              {saving && <Loader2 className="size-4 motion-safe:animate-spin" />}
              <span>{saving ? t("common.saving") : t("common.save")}</span>
            </Button>
          </DialogFooter>
        </form>
      </SettingsDialogContent>
    </Dialog>
  );
}

export interface TrialAiQuestionDialogProps {
  open: boolean;
  styleId: string;
  defaultModel?: DistillModelSelection | null;
  onOpenChange: (open: boolean) => void;
  onUseDraft: (task: DistillTrialTask) => void;
  onSavedToLibrary: () => void;
}

export function TrialAiQuestionDialog({
  open,
  styleId,
  defaultModel = null,
  onOpenChange,
  onUseDraft,
  onSavedToLibrary,
}: TrialAiQuestionDialogProps) {
  const { t } = useTranslation("distillTrial");
  const settings = useSettingsStore((state) => state.settings);

  const [mode, setMode] = React.useState<DistillTrialTaskMode>("free");
  const [count, setCount] = React.useState(3);
  const [instruction, setInstruction] = React.useState("");
  const [modelOverride, setModelOverride] = React.useState<DistillModelSelection | null>(null);
  const [generating, setGenerating] = React.useState(false);
  const [drafts, setDrafts] = React.useState<DistillTrialTask[]>([]);
  const [savingDraftId, setSavingDraftId] = React.useState<string | null>(null);

  const effectiveModel = modelOverride ?? defaultModel ?? null;
  const siwcBlocked = isTrialSelectionSiwc(settings, effectiveModel);

  const handleGenerate = async () => {
    if (generating) return;
    if (!instruction.trim()) {
      toast.error(t("tasks.ai.instructionRequired"));
      return;
    }
    if (siwcBlocked) {
      toast.error(t("setup.siwcBlocked"));
      return;
    }
    setGenerating(true);
    try {
      const generated = await distillTrialApi.generateQuestions({
        styleId,
        operationId: createDistillOperationId(),
        instruction: instruction.trim(),
        mode,
        count,
        model: effectiveModel,
      });
      setDrafts(
        generated.map((item) => ({
          ...item,
          id: item.id || createId(),
          mode: normalizeTrialMode(item.mode),
        })),
      );
    } catch (error) {
      toast.error(formatTrialError(error, t, t("common.actionFailed")));
    } finally {
      setGenerating(false);
    }
  };

  const updateDraft = (id: string, patch: Partial<DistillTrialTask>) => {
    setDrafts((prev) => prev.map((item) => (item.id === id ? { ...item, ...patch } : item)));
  };

  const handleSaveDraft = async (draft: DistillTrialTask, targetScope: "global" | "style") => {
    const errorMsg = validateTrialTask(draft, t);
    if (errorMsg) {
      toast.error(errorMsg);
      return;
    }
    setSavingDraftId(draft.id);
    try {
      await distillTrialApi.saveTask({
        ...draft,
        id: createId(),
        styleId: targetScope === "style" ? styleId : null,
        revision: 0,
        deleted: false,
        builtIn: false,
      });
      toast.success(t("tasks.savedToast"));
      onSavedToLibrary();
    } catch (error) {
      toast.error(formatTrialError(error, t, t("common.actionFailed")));
    } finally {
      setSavingDraftId(null);
    }
  };

  const handleUseNow = (draft: DistillTrialTask) => {
    const errorMsg = validateTrialTask(draft, t);
    if (errorMsg) {
      toast.error(errorMsg);
      return;
    }
    onUseDraft({ ...draft, id: createId() });
    toast.success(t("tasks.selectedBadge"));
  };

  return (
    <Dialog open={open} onOpenChange={(next) => !generating && onOpenChange(next)}>
      <SettingsDialogContent className="sm:max-w-3xl">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-1.5">
            <Sparkles className="size-4 text-primary" />
            <span>{t("tasks.ai.title")}</span>
          </DialogTitle>
          <DialogDescription>{t("tasks.ai.desc")}</DialogDescription>
        </DialogHeader>

        <div className="space-y-3">
          <div className="grid gap-3 sm:grid-cols-2">
            <SettingsField label={t("tasks.fieldMode")}>
              <SettingsSegmented
                value={mode}
                onChange={setMode}
                options={MODES.map((m) => ({ value: m, label: t(`mode.${m}`) }))}
              />
            </SettingsField>

            <SettingsField label={t("tasks.ai.count")}>
              <Input
                type="number"
                min={1}
                max={8}
                value={count}
                disabled={generating}
                onChange={(event) => {
                  const parsed = Number.parseInt(event.target.value, 10);
                  if (!Number.isNaN(parsed)) {
                    setCount(Math.min(8, Math.max(1, parsed)));
                  }
                }}
              />
            </SettingsField>
          </div>

          <ModelField
            label={t("tasks.ai.model")}
            choice={trialModelSelectionToChoice(modelOverride)}
            inherited={trialModelSelectionToChoice(defaultModel)}
            onChange={(choice) =>
              setModelOverride(buildTrialModelSelection(settings, choice))
            }
          />

          {siwcBlocked && (
            <p role="alert" className="text-xs text-destructive">
              {t("setup.siwcBlocked")}
            </p>
          )}

          <SettingsField label={t("tasks.ai.instruction")}>
            <Textarea
              rows={3}
              value={instruction}
              disabled={generating}
              onChange={(event) => setInstruction(event.target.value)}
              placeholder={t("tasks.ai.instructionPlaceholder")}
            />
          </SettingsField>

          <div className="flex justify-end">
            <Button
              type="button"
              disabled={generating || siwcBlocked || !instruction.trim()}
              onClick={() => void handleGenerate()}
            >
              {generating ? (
                <Loader2 className="size-4 motion-safe:animate-spin" />
              ) : (
                <Sparkles className="size-4" />
              )}
              <span>{generating ? t("tasks.ai.generating") : t("tasks.ai.generate")}</span>
            </Button>
          </div>

          {drafts.length > 0 && (
            <div className="space-y-2.5 border-t pt-3">
              <h4 className="text-sm font-semibold">
                {t("tasks.ai.draftsTitle", { count: drafts.length })}
              </h4>
              {drafts.map((draft) => {
                const draftMode = normalizeTrialMode(draft.mode);
                const isSaving = savingDraftId === draft.id;
                return (
                  <div key={draft.id} className="space-y-2 rounded-lg border bg-card p-3">
                    <div className="flex flex-wrap items-center gap-2">
                      <Input
                        value={draft.title}
                        onChange={(event) => updateDraft(draft.id, { title: event.target.value })}
                        placeholder={t("tasks.fieldTitlePlaceholder")}
                        className="h-8 min-w-[180px] flex-1 text-sm"
                      />
                      <Badge variant="outline" className="text-[11px]">
                        {t(`mode.${draftMode}`)}
                      </Badge>
                      <Button
                        type="button"
                        variant="ghost"
                        size="icon-xs"
                        aria-label={t("tasks.ai.removeDraft")}
                        onClick={() =>
                          setDrafts((prev) => prev.filter((item) => item.id !== draft.id))
                        }
                      >
                        <X className="size-3.5" />
                      </Button>
                    </div>

                    <Textarea
                      rows={3}
                      value={draft.prompt}
                      onChange={(event) => updateDraft(draft.id, { prompt: event.target.value })}
                      placeholder={t("tasks.fieldPromptPlaceholder")}
                      className="text-xs leading-relaxed"
                    />

                    {(draftMode !== "free" || draft.material) && (
                      <Textarea
                        rows={3}
                        value={draft.material}
                        onChange={(event) =>
                          updateDraft(draft.id, { material: event.target.value })
                        }
                        placeholder={t("tasks.fieldMaterialPlaceholder")}
                        className="text-xs leading-relaxed"
                      />
                    )}

                    <Input
                      value={draft.focus}
                      onChange={(event) => updateDraft(draft.id, { focus: event.target.value })}
                      placeholder={t("tasks.fieldFocusPlaceholder")}
                      className="h-8 text-xs"
                    />

                    <div className="flex flex-wrap items-center justify-end gap-1.5 pt-1">
                      <Button
                        type="button"
                        variant="outline"
                        size="xs"
                        disabled={isSaving}
                        onClick={() => void handleSaveDraft(draft, "global")}
                      >
                        {t("tasks.ai.saveGlobal")}
                      </Button>
                      <Button
                        type="button"
                        variant="outline"
                        size="xs"
                        disabled={isSaving}
                        onClick={() => void handleSaveDraft(draft, "style")}
                      >
                        {t("tasks.ai.saveStyle")}
                      </Button>
                      <Button
                        type="button"
                        size="xs"
                        disabled={isSaving}
                        onClick={() => handleUseNow(draft)}
                      >
                        <Plus className="size-3.5" />
                        <span>{t("tasks.ai.useNow")}</span>
                      </Button>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </div>
      </SettingsDialogContent>
    </Dialog>
  );
}

export interface TrialTaskLibraryProps {
  styleId: string;
  tasks: readonly DistillTrialTask[];
  selectedTaskIds?: ReadonlySet<string>;
  defaultModel?: DistillModelSelection | null;
  onToggleSelectTask?: (task: DistillTrialTask) => void;
  onUseGeneratedDraft?: (task: DistillTrialTask) => void;
  onTasksChanged: () => void;
}

export function TrialTaskLibrary({
  styleId,
  tasks,
  selectedTaskIds,
  defaultModel = null,
  onToggleSelectTask,
  onUseGeneratedDraft,
  onTasksChanged,
}: TrialTaskLibraryProps) {
  const { t } = useTranslation("distillTrial");
  const [scope, setScope] = React.useState<"global" | "style">("global");
  const [modeFilter, setModeFilter] = React.useState<"all" | DistillTrialTaskMode>("all");
  const [search, setSearch] = React.useState("");
  const [showHidden, setShowHidden] = React.useState(false);

  const [formOpen, setFormOpen] = React.useState(false);
  const [editingTask, setEditingTask] = React.useState<DistillTrialTask | null>(null);
  const [aiOpen, setAiOpen] = React.useState(false);
  const [busyId, setBusyId] = React.useState<string | null>(null);

  const scopeTasks = React.useMemo(
    () =>
      tasks.filter((task) =>
        scope === "global" ? !task.styleId : task.styleId === styleId,
      ),
    [scope, styleId, tasks],
  );

  const hiddenCount = React.useMemo(
    () => scopeTasks.filter((task) => task.deleted).length,
    [scopeTasks],
  );

  const filteredTasks = React.useMemo(() => {
    const q = search.trim().toLowerCase();
    return scopeTasks.filter((task) => {
      if (!showHidden && task.deleted) return false;
      const normalized = normalizeTrialMode(task.mode);
      if (modeFilter !== "all" && normalized !== modeFilter) return false;
      if (!q) return true;
      return (
        task.title.toLowerCase().includes(q) ||
        task.prompt.toLowerCase().includes(q) ||
        task.material.toLowerCase().includes(q) ||
        task.focus.toLowerCase().includes(q)
      );
    });
  }, [modeFilter, scopeTasks, search, showHidden]);

  const handleSaveTask = async (task: DistillTrialTask) => {
    await distillTrialApi.saveTask(task);
    toast.success(t("tasks.savedToast"));
    onTasksChanged();
  };

  const handleDuplicate = async (task: DistillTrialTask) => {
    if (busyId) return;
    setBusyId(task.id);
    try {
      await distillTrialApi.saveTask({
        ...task,
        id: createId(),
        title: task.title ? `${task.title} (2)` : "",
        revision: 0,
        deleted: false,
        builtIn: false,
      });
      toast.success(t("tasks.duplicatedToast"));
      onTasksChanged();
    } catch (error) {
      toast.error(formatTrialError(error, t, t("common.actionFailed")));
    } finally {
      setBusyId(null);
    }
  };

  const handleMoveScope = async (task: DistillTrialTask) => {
    if (busyId || task.builtIn) return;
    setBusyId(task.id);
    try {
      await distillTrialApi.saveTask({
        ...task,
        styleId: task.styleId ? null : styleId,
      });
      toast.success(t("tasks.movedToast"));
      onTasksChanged();
    } catch (error) {
      toast.error(formatTrialError(error, t, t("common.actionFailed")));
    } finally {
      setBusyId(null);
    }
  };

  const handleDeleteOrHide = async (task: DistillTrialTask) => {
    if (busyId) return;
    setBusyId(task.id);
    try {
      const saved = await distillTrialApi.saveTask({ ...task, deleted: true });
      onTasksChanged();
      const label = task.title || task.prompt.slice(0, 24);
      toast.info(
        t(task.builtIn ? "tasks.hiddenToast" : "tasks.deletedToast", { title: label }),
        {
          action: {
            label: t("tasks.restore"),
            onClick: () => {
              void distillTrialApi
                .saveTask({ ...saved, deleted: false })
                .then(() => {
                  toast.success(t("tasks.restoredToast"));
                  onTasksChanged();
                })
                .catch((err) => toast.error(formatTrialError(err, t, t("common.actionFailed"))));
            },
          },
        },
      );
    } catch (error) {
      toast.error(formatTrialError(error, t, t("common.actionFailed")));
    } finally {
      setBusyId(null);
    }
  };

  const handleRestore = async (task: DistillTrialTask) => {
    if (busyId) return;
    setBusyId(task.id);
    try {
      await distillTrialApi.saveTask({ ...task, deleted: false });
      toast.success(t("tasks.restoredToast"));
      onTasksChanged();
    } catch (error) {
      toast.error(formatTrialError(error, t, t("common.actionFailed")));
    } finally {
      setBusyId(null);
    }
  };

  const handleResetBuiltIn = async (task: DistillTrialTask) => {
    if (busyId || !task.builtIn) return;
    setBusyId(task.id);
    try {
      await distillTrialApi.resetTask(task.id, task.revision);
      toast.success(t("tasks.resetToast"));
      onTasksChanged();
    } catch (error) {
      toast.error(formatTrialError(error, t, t("common.actionFailed")));
    } finally {
      setBusyId(null);
    }
  };

  return (
    <div className="space-y-3" data-testid="distill-trial-task-library">
      {/* Toolbar */}
      <div className="flex flex-wrap items-center gap-2">
        <SettingsSegmented
          value={scope}
          onChange={setScope}
          options={[
            { value: "global", label: t("tasks.scopeGlobal") },
            { value: "style", label: t("tasks.scopeStyle") },
          ]}
        />

        <div className="flex flex-wrap items-center gap-1">
          {(["all", ...MODES] as const).map((m) => (
            <button
              key={m}
              type="button"
              aria-pressed={modeFilter === m}
              onClick={() => setModeFilter(m)}
              className={cn(
                "rounded-full px-2.5 py-1 text-xs transition-colors",
                modeFilter === m
                  ? "bg-primary text-primary-foreground font-medium"
                  : "bg-muted text-muted-foreground hover:bg-accent hover:text-foreground",
              )}
            >
              {t(`mode.${m}`)}
            </button>
          ))}
        </div>

        <div className="ml-auto flex flex-wrap items-center gap-1.5">
          {hiddenCount > 0 && (
            <Button
              type="button"
              variant={showHidden ? "secondary" : "ghost"}
              size="xs"
              onClick={() => setShowHidden((prev) => !prev)}
            >
              <span>
                {t("tasks.showHidden")} ({hiddenCount})
              </span>
            </Button>
          )}
          <Button type="button" variant="outline" size="xs" onClick={() => setAiOpen(true)}>
            <Sparkles className="size-3.5 text-primary" />
            <span>{t("setup.openAiGenerate")}</span>
          </Button>
          <Button
            type="button"
            size="xs"
            onClick={() => {
              setEditingTask(null);
              setFormOpen(true);
            }}
          >
            <Plus className="size-3.5" />
            <span>{t("tasks.newTask")}</span>
          </Button>
        </div>
      </div>

      {/* Search */}
      <div className="relative">
        <Search className="pointer-events-none absolute top-1/2 left-2.5 size-4 -translate-y-1/2 text-muted-foreground" />
        <Input
          value={search}
          onChange={(event) => setSearch(event.target.value)}
          placeholder={t("tasks.searchPlaceholder")}
          className="h-9 pl-8 pr-8 text-sm"
        />
        {search && (
          <button
            type="button"
            onClick={() => setSearch("")}
            aria-label={t("common.close")}
            className="absolute top-1/2 right-2 -translate-y-1/2 rounded-sm p-0.5 text-muted-foreground hover:text-foreground"
          >
            <X className="size-3.5" />
          </button>
        )}
      </div>

      {/* Task cards */}
      {filteredTasks.length === 0 ? (
        <div className="rounded-lg border border-dashed px-4 py-8 text-center text-sm text-muted-foreground">
          {t("tasks.empty")}
        </div>
      ) : (
        <div className="grid gap-2.5 md:grid-cols-2">
          {filteredTasks.map((task) => {
            const taskMode = normalizeTrialMode(task.mode);
            const selected = Boolean(selectedTaskIds?.has(task.id));
            const isBusy = busyId === task.id;
            return (
              <article
                key={task.id}
                data-trial-task-id={task.id}
                className={cn(
                  "flex flex-col justify-between gap-2 rounded-lg border bg-card p-3 transition-colors",
                  selected && "border-primary bg-primary/[0.04]",
                  task.deleted && "border-dashed opacity-70",
                )}
              >
                <div className="space-y-1.5">
                  <div className="flex items-start gap-2">
                    {onToggleSelectTask && !task.deleted && (
                      <Checkbox
                        checked={selected}
                        aria-label={
                          selected ? t("tasks.unselectForTrial") : t("tasks.selectForTrial")
                        }
                        onCheckedChange={() => onToggleSelectTask(task)}
                        className="mt-0.5"
                      />
                    )}
                    <div className="min-w-0 flex-1">
                      <div className="flex flex-wrap items-center gap-1.5">
                        <span className="truncate text-sm font-semibold">
                          {task.title || task.prompt.slice(0, 32)}
                        </span>
                        <Badge variant="outline" className="text-[10px]">
                          {t(`mode.${taskMode}`)}
                        </Badge>
                        {task.builtIn && (
                          <Badge variant="secondary" className="text-[10px]">
                            {t("tasks.builtInBadge")}
                          </Badge>
                        )}
                        {task.deleted && (
                          <Badge variant="outline" className="text-[10px]">
                            {t("tasks.hiddenBadge")}
                          </Badge>
                        )}
                      </div>
                    </div>
                  </div>

                  <p className="line-clamp-3 whitespace-pre-wrap text-xs leading-relaxed text-foreground/90">
                    {task.prompt}
                  </p>

                  {task.material && (
                    <p className="line-clamp-2 rounded-md bg-muted/40 px-2 py-1 text-[11px] text-muted-foreground">
                      {task.material}
                    </p>
                  )}

                  {task.focus && (
                    <p className="text-[11px] text-muted-foreground">
                      <span className="font-medium">{t("piece.focusLabel")}: </span>
                      {task.focus}
                    </p>
                  )}
                </div>

                <div className="flex flex-wrap items-center gap-1 border-t border-border/50 pt-2">
                  {onToggleSelectTask && !task.deleted && (
                    <Button
                      type="button"
                      variant={selected ? "secondary" : "outline"}
                      size="xs"
                      onClick={() => onToggleSelectTask(task)}
                    >
                      {selected ? <Check className="size-3" /> : <Plus className="size-3" />}
                      <span>
                        {selected ? t("tasks.selectedBadge") : t("tasks.selectForTrial")}
                      </span>
                    </Button>
                  )}

                  <div className="ml-auto flex flex-wrap items-center gap-0.5">
                    {task.deleted ? (
                      <Button
                        type="button"
                        variant="outline"
                        size="xs"
                        disabled={isBusy}
                        onClick={() => void handleRestore(task)}
                      >
                        <RotateCcw className="size-3" />
                        <span>{t("tasks.restore")}</span>
                      </Button>
                    ) : (
                      <>
                        <Button
                          type="button"
                          variant="ghost"
                          size="icon-xs"
                          disabled={isBusy}
                          aria-label={t("tasks.editTask")}
                          title={t("tasks.editTask")}
                          onClick={() => {
                            setEditingTask(task);
                            setFormOpen(true);
                          }}
                        >
                          <Pencil className="size-3.5" />
                        </Button>
                        <Button
                          type="button"
                          variant="ghost"
                          size="icon-xs"
                          disabled={isBusy}
                          aria-label={t("tasks.duplicate")}
                          title={t("tasks.duplicate")}
                          onClick={() => void handleDuplicate(task)}
                        >
                          <CopyPlus className="size-3.5" />
                        </Button>
                        {!task.builtIn && (
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-xs"
                            disabled={isBusy}
                            aria-label={
                              task.styleId ? t("tasks.moveToGlobal") : t("tasks.moveToStyle")
                            }
                            title={
                              task.styleId ? t("tasks.moveToGlobal") : t("tasks.moveToStyle")
                            }
                            onClick={() => void handleMoveScope(task)}
                          >
                            <ArrowRightLeft className="size-3.5" />
                          </Button>
                        )}
                        {task.builtIn && task.revision > 0 && (
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-xs"
                            disabled={isBusy}
                            aria-label={t("tasks.resetBuiltIn")}
                            title={t("tasks.resetBuiltIn")}
                            onClick={() => void handleResetBuiltIn(task)}
                          >
                            <RotateCcw className="size-3.5" />
                          </Button>
                        )}
                        <Button
                          type="button"
                          variant="ghost"
                          size="icon-xs"
                          disabled={isBusy}
                          className="text-destructive hover:text-destructive"
                          aria-label={task.builtIn ? t("tasks.hide") : t("tasks.delete")}
                          title={task.builtIn ? t("tasks.hide") : t("tasks.delete")}
                          onClick={() => void handleDeleteOrHide(task)}
                        >
                          {task.builtIn ? (
                            <EyeOff className="size-3.5" />
                          ) : (
                            <Trash2 className="size-3.5" />
                          )}
                        </Button>
                      </>
                    )}
                  </div>
                </div>
              </article>
            );
          })}
        </div>
      )}

      <TrialTaskFormDialog
        open={formOpen}
        styleId={styleId}
        initialTask={editingTask}
        defaultScope={scope}
        onOpenChange={setFormOpen}
        onSubmitTask={handleSaveTask}
      />

      <TrialAiQuestionDialog
        open={aiOpen}
        styleId={styleId}
        defaultModel={defaultModel}
        onOpenChange={setAiOpen}
        onUseDraft={(draft) => {
          onUseGeneratedDraft?.(draft);
        }}
        onSavedToLibrary={onTasksChanged}
      />
    </div>
  );
}
