import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Copy,
  Download,
  FolderOpen,
  Loader2,
  Pencil,
  RefreshCw,
  Save,
  Trash2,
  Upload,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { cn } from "~/lib/utils";
import { createDistillOperationId } from "@overlay/lib/distill";
import { formatEpochMillis } from "@overlay/lib/storage-utils";
import {
  DISTILL_FURNACE_QUERY_KEYS,
  distillFurnaceApi,
  extractFurnaceErrorCode,
  formatFurnaceError,
  type Furnace,
  type FurnaceLoaded,
  type RecipeSummary,
} from "@overlay/lib/distill-furnace";
import {
  DistillSideSheet,
  PRIMARY_BTN_CLASS,
  TOUCH_BTN_CLASS,
} from "./library-surface";
import { RecipeFileDialog } from "./recipe-file-dialog";

const NO_RECIPES: readonly RecipeSummary[] = [];

export interface RecipeDialogProps {
  open: boolean;
  furnace?: Furnace | null;
  onBeforeSaveCurrent?: () => Promise<Furnace | null>;
  onOpenChange: (open: boolean) => void;
  onLoaded: (loaded: FurnaceLoaded, recipeName: string) => void;
  onFurnaceSavedAsRecipe?: (recipeId: string) => void;
}

type NameModalState =
  | { kind: "saveNew" }
  | { kind: "rename"; recipe: RecipeSummary }
  | { kind: "duplicate"; recipe: RecipeSummary }
  | null;

export function RecipeDialog({
  open,
  furnace = null,
  onBeforeSaveCurrent,
  onOpenChange,
  onLoaded,
  onFurnaceSavedAsRecipe,
}: RecipeDialogProps) {
  const { t, i18n } = useTranslation("distillFurnace");
  const { t: td } = useTranslation("distill");
  const queryClient = useQueryClient();

  const [busyId, setBusyId] = React.useState<string | null>(null);
  const [nameModal, setNameModal] = React.useState<NameModalState>(null);
  const [nameInput, setNameInput] = React.useState("");
  const [nameSubmitting, setNameSubmitting] = React.useState(false);
  const [fileDialog, setFileDialog] = React.useState<{ open: boolean; recipeId: string | null }>({
    open: false,
    recipeId: null,
  });

  const openInlineNameModal = (next: Exclude<NameModalState, null>, initialName: string) => {
    setNameInput(initialName);
    setNameModal(next);
  };

  // Preserve operationId across retries of the same save/duplicate submission.
  const pendingOpRef = React.useRef<{ key: string; operationId: string } | null>(null);
  const getOpId = (key: string) => {
    if (pendingOpRef.current?.key === key) return pendingOpRef.current.operationId;
    const id = createDistillOperationId();
    pendingOpRef.current = { key, operationId: id };
    return id;
  };
  const clearOpId = () => {
    pendingOpRef.current = null;
  };

  const recipesQuery = useQuery({
    queryKey: DISTILL_FURNACE_QUERY_KEYS.recipes(),
    queryFn: ({ signal }) => distillFurnaceApi.listRecipes({ signal }),
    enabled: open,
    retry: false,
  });

  const recipes = recipesQuery.data ?? NO_RECIPES;
  const linkedRecipe = React.useMemo(
    () => (furnace?.recipeId ? recipes.find((r) => r.id === furnace.recipeId) ?? null : null),
    [furnace?.recipeId, recipes],
  );
  const canSaveCurrent = Boolean(furnace && furnace.recipe.items.length > 0);

  const refreshRecipes = React.useCallback(async () => {
    await queryClient.invalidateQueries({ queryKey: DISTILL_FURNACE_QUERY_KEYS.recipes() });
  }, [queryClient]);

  const handleUpdateLinked = async () => {
    if (!furnace || !linkedRecipe || busyId) return;
    setBusyId("update-linked");
    try {
      const latest = onBeforeSaveCurrent ? await onBeforeSaveCurrent() : furnace;
      if (!latest) return;
      const opId = getOpId(`update:${latest.id}:${linkedRecipe.id}:${linkedRecipe.revision}`);
      const detail = await distillFurnaceApi.saveRecipe({
        operationId: opId,
        furnaceId: latest.id,
        name: linkedRecipe.name,
        recipeId: linkedRecipe.id,
        baseRevision: linkedRecipe.revision,
      });
      clearOpId();
      toast.success(t("toast.recipeUpdated", { name: detail.name }));
      await refreshRecipes();
      onFurnaceSavedAsRecipe?.(detail.id);
    } catch (err) {
      if (extractFurnaceErrorCode(err) === "recipe_revision_conflict") {
        clearOpId();
        toast.error(t("recipes.updateConflict"));
        void refreshRecipes();
      } else {
        toast.error(formatFurnaceError(err, t));
      }
    } finally {
      setBusyId(null);
    }
  };

  const handleLoadRecipe = async (recipe: RecipeSummary) => {
    if (busyId) return;
    setBusyId(`load:${recipe.id}`);
    try {
      const loaded = await distillFurnaceApi.loadRecipe(recipe.id);
      queryClient.setQueryData(DISTILL_FURNACE_QUERY_KEYS.detail(loaded.furnace.id), loaded.furnace);
      queryClient.setQueryData(DISTILL_FURNACE_QUERY_KEYS.current(), { furnace: loaded.furnace });
      void queryClient.invalidateQueries({ queryKey: DISTILL_FURNACE_QUERY_KEYS.list() });
      toast.success(t("toast.recipeLoaded", { name: recipe.name }));
      onOpenChange(false);
      onLoaded(loaded, recipe.name);
    } catch (err) {
      toast.error(formatFurnaceError(err, t));
    } finally {
      setBusyId(null);
    }
  };

  const handleDeleteRecipe = async (recipe: RecipeSummary) => {
    if (busyId) return;
    setBusyId(`delete:${recipe.id}`);
    try {
      await distillFurnaceApi.deleteRecipe(recipe.id);
      await refreshRecipes();
      toast.success(t("toast.recipeDeleted", { name: recipe.name }), {
        duration: 6000,
        action: {
          label: t("toast.undo"),
          onClick: () => {
            void distillFurnaceApi
              .restoreRecipe(recipe.id)
              .then(async (restored) => {
                await refreshRecipes();
                toast.success(t("toast.recipeRestored", { name: restored.name }));
              })
              .catch((undoErr) => {
                toast.error(formatFurnaceError(undoErr, t));
              });
          },
        },
      });
    } catch (err) {
      toast.error(formatFurnaceError(err, t));
    } finally {
      setBusyId(null);
    }
  };

  const handleNameSubmit = async (rawName: string) => {
    const trimmed = rawName.trim();
    if (!trimmed || !nameModal || nameSubmitting) return;
    setNameSubmitting(true);
    try {
      if (nameModal.kind === "saveNew") {
        if (!furnace) return;
        const latest = onBeforeSaveCurrent ? await onBeforeSaveCurrent() : furnace;
        if (!latest) return;
        const opId = getOpId(`save:${latest.id}:${latest.revision}:${trimmed}`);
        const detail = await distillFurnaceApi.saveRecipe({
          operationId: opId,
          furnaceId: latest.id,
          name: trimmed,
        });
        clearOpId();
        toast.success(t("toast.recipeSaved", { name: detail.name }));
        setNameModal(null);
        await refreshRecipes();
        onFurnaceSavedAsRecipe?.(detail.id);
      } else if (nameModal.kind === "rename") {
        const detail = await distillFurnaceApi.renameRecipe(nameModal.recipe.id, {
          baseRevision: nameModal.recipe.revision,
          name: trimmed,
        });
        toast.success(t("toast.recipeRenamed", { name: detail.name }));
        setNameModal(null);
        await refreshRecipes();
      } else if (nameModal.kind === "duplicate") {
        const opId = getOpId(`dup:${nameModal.recipe.id}:${trimmed}`);
        const detail = await distillFurnaceApi.duplicateRecipe(nameModal.recipe.id, {
          name: trimmed,
          operationId: opId,
        });
        clearOpId();
        toast.success(t("toast.recipeDuplicated", { name: detail.name }));
        setNameModal(null);
        await refreshRecipes();
      }
    } catch (err) {
      if (extractFurnaceErrorCode(err) === "recipe_revision_conflict") {
        void refreshRecipes();
      }
      toast.error(formatFurnaceError(err, t));
    } finally {
      setNameSubmitting(false);
    }
  };

  const nameDialogMeta = React.useMemo(() => {
    if (!nameModal) return null;
    if (nameModal.kind === "saveNew") {
      return {
        title: linkedRecipe ? t("recipes.saveAsDialogTitle") : t("recipes.saveDialogTitle"),
        initialName:
          furnace?.name.trim() || t("recipes.defaultName", { index: recipes.length + 1 }),
      };
    }
    if (nameModal.kind === "rename") {
      return {
        title: t("recipes.renameDialogTitle"),
        initialName: nameModal.recipe.name,
      };
    }
    return {
      title: t("recipes.duplicateDialogTitle"),
      initialName: t("recipes.copySuffix", { name: nameModal.recipe.name }),
    };
  }, [furnace?.name, linkedRecipe, nameModal, recipes.length, t]);

  return (
    <>
      <DistillSideSheet
        open={open && !fileDialog.open}
        onOpenChange={(next) => {
          if (!next && !fileDialog.open && !nameSubmitting) onOpenChange(false);
        }}
        size="md"
        dismissDisabled={nameSubmitting}
        title={t("recipes.title")}
        footer={
          <Button
            type="button"
            variant="outline"
            className={TOUCH_BTN_CLASS}
            onClick={() => onOpenChange(false)}
          >
            {td("common.close")}
          </Button>
        }
      >
        <div className="space-y-3">
          {/* Inline naming strip for save / rename / duplicate (zero nested dialogs) */}
          {nameDialogMeta && nameModal && (
            <form
              onSubmit={(event) => {
                event.preventDefault();
                void handleNameSubmit(nameInput);
              }}
              className="space-y-2 rounded-lg border border-primary/35 bg-primary/5 p-3"
            >
              <p className="text-xs font-semibold text-foreground">{nameDialogMeta.title}</p>
              <div className="flex flex-wrap items-center gap-2">
                <Input
                  value={nameInput}
                  disabled={nameSubmitting}
                  onChange={(event) => setNameInput(event.target.value)}
                  placeholder={t("recipes.namePlaceholder")}
                  className="h-9 min-w-[160px] flex-1 bg-background text-sm"
                  autoFocus
                />
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  className={TOUCH_BTN_CLASS}
                  disabled={nameSubmitting}
                  onClick={() => {
                    clearOpId();
                    setNameModal(null);
                  }}
                >
                  {td("common.cancel")}
                </Button>
                <Button
                  type="submit"
                  size="sm"
                  className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
                  disabled={nameSubmitting || !nameInput.trim()}
                >
                  {nameSubmitting && <Loader2 className="size-4 motion-safe:animate-spin" />}
                  <span>{nameSubmitting ? td("common.saving") : td("common.save")}</span>
                </Button>
              </div>
            </form>
          )}

          {/* Top action strip: save / update / save as / import */}
          <div className="flex flex-wrap items-center gap-2">
            {canSaveCurrent && linkedRecipe && (
              <Button
                type="button"
                size="sm"
                className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
                disabled={busyId !== null}
                onClick={() => void handleUpdateLinked()}
              >
                {busyId === "update-linked" ? (
                  <Loader2 className="size-4 motion-safe:animate-spin" />
                ) : (
                  <Save className="size-4" />
                )}
                <span className="max-w-48 truncate">
                  {t("recipes.updateCurrent", { name: linkedRecipe.name })}
                </span>
              </Button>
            )}
            {canSaveCurrent && (
              <Button
                type="button"
                variant={linkedRecipe ? "outline" : "default"}
                size="sm"
                className={cn(!linkedRecipe && PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
                disabled={busyId !== null}
                onClick={() =>
                  openInlineNameModal(
                    { kind: "saveNew" },
                    furnace?.name.trim() ||
                      t("recipes.defaultName", { index: recipes.length + 1 }),
                  )
                }
              >
                <Save className="size-4" />
                <span>{linkedRecipe ? t("recipes.saveAsNew") : t("recipes.saveCurrent")}</span>
              </Button>
            )}
            <Button
              type="button"
              variant="outline"
              size="sm"
              className={TOUCH_BTN_CLASS}
              disabled={busyId !== null}
              onClick={() => setFileDialog({ open: true, recipeId: null })}
            >
              <Upload className="size-4" />
              <span>{t("recipes.importFile")}</span>
            </Button>
          </div>

          {/* Error state */}
          {recipesQuery.isError && (
            <div
              role="alert"
              className="flex flex-wrap items-center gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
            >
              <span>{formatFurnaceError(recipesQuery.error, t)}</span>
              <Button
                type="button"
                variant="outline"
                size="xs"
                onClick={() => void recipesQuery.refetch()}
              >
                <RefreshCw className="size-3" />
                <span>{td("common.retry")}</span>
              </Button>
            </div>
          )}

          {/* Recipe list (never disguise load error as empty state) */}
          {recipesQuery.isLoading && recipes.length === 0 ? (
            <p className="flex items-center justify-center gap-2 py-8 text-sm text-muted-foreground" role="status">
              <Loader2 className="size-4 motion-safe:animate-spin" />
              <span>{td("common.loading")}</span>
            </p>
          ) : recipesQuery.isError && recipes.length === 0 ? null : recipes.length === 0 ? (
            <div className="space-y-1.5 py-8 text-center">
              <p className="text-sm font-medium">{t("recipes.emptyTitle")}</p>
              <p className="text-xs text-muted-foreground">{t("recipes.emptyDesc")}</p>
            </div>
          ) : (
            <div className="space-y-2">
              {recipes.map((recipe) => {
                const isLoadingThis = busyId === `load:${recipe.id}`;
                const titlesLine = recipe.itemTitles.filter(Boolean).slice(0, 4).join("、");
                return (
                  <div
                    key={recipe.id}
                    className="space-y-2 rounded-lg border bg-card/60 p-2.5"
                  >
                    <div className="flex items-start justify-between gap-2">
                      <div className="min-w-0 flex-1 space-y-0.5">
                        <div className="flex flex-wrap items-center gap-1.5">
                          <span className="truncate text-sm font-semibold text-foreground">
                            {recipe.name}
                          </span>
                          <Badge variant="secondary" className="h-4.5 px-1.5 text-[10px] font-normal">
                            {t("recipes.itemsCount", { count: recipe.itemTitles.length })}
                          </Badge>
                          {recipe.followCount > 0 && (
                            <Badge variant="outline" className="h-4.5 px-1.5 text-[10px] font-normal text-primary">
                              {t("recipes.followCount", { count: recipe.followCount })}
                            </Badge>
                          )}
                        </div>
                        {titlesLine && (
                          <p className="line-clamp-1 text-xs text-muted-foreground">{titlesLine}</p>
                        )}
                        {recipe.updatedAt > 0 && (
                          <p className="text-[11px] text-muted-foreground tabular-nums">
                            {formatEpochMillis(recipe.updatedAt, i18n.language)}
                          </p>
                        )}
                      </div>

                      <Button
                        type="button"
                        variant="secondary"
                        size="xs"
                        className={TOUCH_BTN_CLASS}
                        disabled={busyId !== null}
                        onClick={() => void handleLoadRecipe(recipe)}
                      >
                        {isLoadingThis ? (
                          <Loader2 className="size-3.5 motion-safe:animate-spin" />
                        ) : (
                          <FolderOpen className="size-3.5" />
                        )}
                        <span>{t("recipes.load")}</span>
                      </Button>
                    </div>

                    <div className="flex flex-wrap items-center gap-1 border-t border-border/50 pt-1.5">
                      <Button
                        type="button"
                        variant="ghost"
                        size="xs"
                        className={TOUCH_BTN_CLASS}
                        disabled={busyId !== null}
                        onClick={() => openInlineNameModal({ kind: "rename", recipe }, recipe.name)}
                      >
                        <Pencil className="size-3" />
                        <span>{t("recipes.rename")}</span>
                      </Button>
                      <Button
                        type="button"
                        variant="ghost"
                        size="xs"
                        className={TOUCH_BTN_CLASS}
                        disabled={busyId !== null}
                        onClick={() =>
                          openInlineNameModal(
                            { kind: "duplicate", recipe },
                            t("recipes.copySuffix", { name: recipe.name }),
                          )
                        }
                      >
                        <Copy className="size-3" />
                        <span>{t("recipes.duplicate")}</span>
                      </Button>
                      <Button
                        type="button"
                        variant="ghost"
                        size="xs"
                        className={TOUCH_BTN_CLASS}
                        disabled={busyId !== null}
                        onClick={() => setFileDialog({ open: true, recipeId: recipe.id })}
                      >
                        <Download className="size-3" />
                        <span>{t("recipes.exportFile")}</span>
                      </Button>
                      <Button
                        type="button"
                        variant="ghost"
                        size="xs"
                        disabled={busyId !== null}
                        className={cn("ml-auto text-muted-foreground hover:text-destructive", TOUCH_BTN_CLASS)}
                        onClick={() => void handleDeleteRecipe(recipe)}
                      >
                        <Trash2 className="size-3" />
                        <span>{t("recipes.delete")}</span>
                      </Button>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </div>
      </DistillSideSheet>

      {fileDialog.open && (
        <RecipeFileDialog
          recipeId={fileDialog.recipeId}
          onImported={() => {
            setFileDialog({ open: false, recipeId: null });
            void refreshRecipes();
          }}
          onDismiss={() => setFileDialog({ open: false, recipeId: null })}
        />
      )}
    </>
  );
}
