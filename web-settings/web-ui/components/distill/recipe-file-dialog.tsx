import * as React from "react";
import {
  AlertTriangle,
  ChevronDown,
  ChevronUp,
  Download,
  FileUp,
  Loader2,
  Lock,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import { createDistillOperationId } from "@overlay/lib/distill";
import type { FurnaceItemKind, FurnaceNoticeKind } from "@overlay/lib/distill-furnace";
import {
  DISTILL_SPLIT_NS,
  distillRecipeFileApi,
  extractApiErrorCode,
  readUtf8RecipeFile,
  RecipeFileReadInvalidError,
  saveRecipeDocumentFile,
  type RecipeFileDocument,
  type RecipeFileExport,
} from "@overlay/lib/distill-split";
import {
  BlockedActionButton,
  DistillSideSheet,
  TOUCH_BTN_CLASS,
} from "./library-surface";

export interface RecipeFileDialogProps {
  recipeId: string | null;
  onImported: (recipeId: string) => void;
  onDismiss: () => void;
  file?: File | null;
}

function itemKindKey(kind: FurnaceItemKind): string {
  switch (kind) {
    case "style":
      return "distill_recipe_file_kind_style";
    case "block":
      return "distill_recipe_file_kind_block";
    case "excerpt":
      return "distill_recipe_file_kind_excerpt";
    case "text":
      return "distill_recipe_file_kind_text";
  }
}

function noticeKey(kind: FurnaceNoticeKind): string | null {
  switch (kind) {
    case "updated":
      return "distill_recipe_file_notice_updated";
    case "source_deleted":
      return "distill_recipe_file_notice_source_deleted";
    case "not_finalized":
      return "distill_recipe_file_notice_not_finalized";
    case "block_missing":
      return "distill_recipe_file_notice_block_missing";
    case "lock_lost":
      return "distill_recipe_file_notice_lock_lost";
    case "locks_inactive":
      return null;
  }
}

export function RecipeFileDialog({
  recipeId,
  onImported,
  onDismiss,
  file = null,
}: RecipeFileDialogProps) {
  const { t } = useTranslation(DISTILL_SPLIT_NS);
  const fileInputRef = React.useRef<HTMLInputElement | null>(null);
  const importing = recipeId === null;

  const [loading, setLoading] = React.useState(false);
  const [saving, setSaving] = React.useState(false);
  const [error, setError] = React.useState<string | null>(null);
  const [exportData, setExportData] = React.useState<RecipeFileExport | null>(null);
  const [importDoc, setImportDoc] = React.useState<RecipeFileDocument | null>(null);
  const [operationId, setOperationId] = React.useState(createDistillOperationId);
  const [expandedItems, setExpandedItems] = React.useState<Record<number, boolean>>({});
  const [locksClearedParts, setLocksClearedParts] = React.useState<Record<string, boolean>>({});

  const document = importing ? importDoc : exportData?.document ?? null;

  const formatError = React.useCallback(
    (reason: unknown): string => {
      if (reason instanceof RecipeFileReadInvalidError) {
        return t("distill_recipe_file_err_invalid");
      }
      switch (extractApiErrorCode(reason)) {
        case "recipe_file_newer":
          return t("distill_recipe_file_err_newer");
        case "recipe_file_is_style":
          return t("distill_recipe_file_err_is_style");
        case "recipe_file_is_template":
          return t("distill_recipe_file_err_is_template");
        case "recipe_not_found":
          return t("distill_recipe_file_err_not_found");
        case "recipe_file_invalid":
          return t("distill_recipe_file_err_invalid");
        default:
          return t(
            importing
              ? "distill_recipe_file_err_import_failed"
              : "distill_recipe_file_err_save_failed",
          );
      }
    },
    [importing, t],
  );

  // Export mode: load resolved export preview
  React.useEffect(() => {
    if (!recipeId) return;
    const controller = new AbortController();
    setLoading(true);
    setError(null);
    setExportData(null);
    setExpandedItems({});
    setLocksClearedParts({});

    void distillRecipeFileApi
      .exportRecipe(recipeId, { signal: controller.signal })
      .then((res) => {
        if (!controller.signal.aborted) setExportData(res);
      })
      .catch((reason) => {
        if (!controller.signal.aborted) setError(formatError(reason));
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });

    return () => controller.abort();
  }, [recipeId, formatError]);

  const loadImportFile = React.useCallback(
    async (pickedFile: File, signal?: AbortSignal) => {
      setLoading(true);
      setError(null);
      setImportDoc(null);
      setExpandedItems({});
      setOperationId(createDistillOperationId());
      try {
        const text = await readUtf8RecipeFile(pickedFile);
        if (signal?.aborted) return;
        const preview = await distillRecipeFileApi.preview(text, { signal });
        if (!signal?.aborted) setImportDoc(preview);
      } catch (reason) {
        if (!signal?.aborted) setError(formatError(reason));
      } finally {
        if (!signal?.aborted) setLoading(false);
      }
    },
    [formatError],
  );

  // Import mode: if caller already passed a File, preview it immediately
  React.useEffect(() => {
    if (!importing || !file) return;
    const controller = new AbortController();
    void loadImportFile(file, controller.signal);
    return () => controller.abort();
  }, [importing, file, loadImportFile]);

  const targetTitlesById = React.useMemo(() => {
    const map = new Map<string, string>();
    if (!document) return map;
    for (const target of document.targets) {
      map.set(target.id, target.title);
    }
    return map;
  }, [document]);

  const distinctNoticeKeys = React.useMemo(() => {
    if (!exportData?.notices.length) return [];
    const seen = new Set<string>();
    const list: string[] = [];
    for (const notice of exportData.notices) {
      const key = noticeKey(notice.kind);
      if (key && !seen.has(key)) {
        seen.add(key);
        list.push(key);
      }
    }
    return list;
  }, [exportData?.notices]);

  const updateExportDoc = (updater: (doc: RecipeFileDocument) => RecipeFileDocument) => {
    setExportData((prev) => (prev ? { ...prev, document: updater(prev.document) } : prev));
  };

  const handleSaveExport = async () => {
    if (!exportData || saving) return;
    setSaving(true);
    setError(null);
    try {
      const outcome = await saveRecipeDocumentFile(exportData.fileName, exportData.document);
      if (outcome === "saved") {
        toast.success(t("distill_recipe_file_saved"));
        onDismiss();
      }
      // On "cancelled": stay open silently with all edits preserved
    } catch {
      setError(t("distill_recipe_file_err_save_failed"));
    } finally {
      setSaving(false);
    }
  };

  const handleConfirmImport = async () => {
    if (!importDoc || saving) return;
    setSaving(true);
    setError(null);
    try {
      const created = await distillRecipeFileApi.importFile(operationId, importDoc);
      toast.success(
        t("distill_recipe_file_imported", {
          name: created.name || t("distill_recipe_file_untitled"),
        }),
      );
      onImported(created.id);
    } catch (reason) {
      setError(formatError(reason));
    } finally {
      setSaving(false);
    }
  };

  return (
    <DistillSideSheet
      open
      onOpenChange={(open) => {
        if (!open && !saving) onDismiss();
      }}
      size="lg"
      dismissDisabled={saving}
      title={t(importing ? "distill_recipe_file_import_title" : "distill_recipe_file_export_title")}
      footer={
        <>
          <Button
            type="button"
            variant="outline"
            disabled={saving}
            className={TOUCH_BTN_CLASS}
            onClick={onDismiss}
          >
            {t("distill_split_cancel")}
          </Button>
          {importing ? (
            <BlockedActionButton
              type="button"
              busy={saving}
              blockedReason={
                loading
                  ? t("distill_recipe_file_pick")
                  : !importDoc
                    ? (error ?? t("distill_recipe_file_pick"))
                    : null
              }
              onBlocked={!importDoc ? () => fileInputRef.current?.click() : undefined}
              onClick={() => void handleConfirmImport()}
            >
              {saving && <Loader2 className="mr-1.5 size-3.5 animate-spin" />}
              {t("distill_recipe_file_import_action")}
            </BlockedActionButton>
          ) : (
            <BlockedActionButton
              type="button"
              busy={saving}
              blockedReason={!exportData ? (error ?? t("distill_recipe_file_err_save_failed")) : null}
              onClick={() => void handleSaveExport()}
            >
              {saving ? (
                <Loader2 className="mr-1.5 size-3.5 animate-spin" />
              ) : (
                <Download className="mr-1.5 size-3.5" />
              )}
              {t("distill_recipe_file_save")}
            </BlockedActionButton>
          )}
        </>
      }
    >
        <input
          ref={fileInputRef}
          type="file"
          accept=".json,.rikkirecipe.json,application/json"
          className="hidden"
          onChange={(event) => {
            const picked = event.target.files?.[0];
            event.target.value = "";
            if (picked) void loadImportFile(picked);
          }}
        />

        <div className="flex flex-col gap-3">
          {importing && (
            <div className="flex flex-wrap items-center gap-2">
              <Button
                type="button"
                variant="outline"
                size="sm"
                className={TOUCH_BTN_CLASS}
                disabled={loading || saving}
                onClick={() => fileInputRef.current?.click()}
              >
                <FileUp className="mr-1.5 size-3.5" />
                {t(importDoc ? "distill_recipe_file_repick" : "distill_recipe_file_pick")}
              </Button>
            </div>
          )}

          {loading && (
            <div className="flex items-center justify-center py-6">
              <Loader2 className="size-5 animate-spin text-muted-foreground" />
            </div>
          )}

          {error && (
            <div
              role="alert"
              className="flex items-start gap-2 rounded-md border border-destructive/40 bg-destructive/10 px-3 py-2 text-xs text-destructive"
            >
              <AlertTriangle className="mt-0.5 size-3.5 shrink-0" />
              <span>{error}</span>
            </div>
          )}

          {document && (
            <>
              {/* Summary & privacy / import note */}
              <div className="rounded-md border bg-muted/30 p-3 space-y-1.5 text-xs">
                <p className="font-medium text-foreground">
                  {t(
                    importing
                      ? "distill_recipe_file_import_material_count"
                      : "distill_recipe_file_material_count",
                    { count: document.items.length },
                  )}
                </p>
                <p className="text-muted-foreground">
                  {t(importing ? "distill_recipe_file_import_note" : "distill_recipe_file_privacy")}
                </p>
                {distinctNoticeKeys.map((key) => (
                  <p key={key} className="text-amber-600 dark:text-amber-400">
                    {t(key)}
                  </p>
                ))}
              </div>

              {/* Recipe metadata */}
              <div className="space-y-2 text-sm">
                {importing ? (
                  <div className="font-medium">
                    {document.name || t("distill_recipe_file_untitled")}
                  </div>
                ) : (
                  <div className="space-y-1">
                    <label className="text-xs text-muted-foreground">
                      {t("distill_recipe_file_name_label")}
                    </label>
                    <Input
                      value={document.name}
                      disabled={saving}
                      onChange={(event) =>
                        updateExportDoc((doc) => ({ ...doc, name: event.target.value }))
                      }
                    />
                  </div>
                )}

                <div className="flex flex-wrap gap-1.5">
                  <Badge variant="secondary">
                    {t(
                      document.method === "separate"
                        ? "distill_recipe_file_method_separate"
                        : "distill_recipe_file_method_together",
                    )}
                  </Badge>
                  <Badge variant="secondary">
                    {t(
                      document.weightMode === "overall"
                        ? "distill_recipe_file_weight_overall"
                        : "distill_recipe_file_weight_per_block",
                    )}
                  </Badge>
                  <Badge variant="outline">
                    {t("distill_recipe_file_targets_label", { count: document.targets.length })}
                  </Badge>
                </div>

                {importing ? (
                  document.requirement.trim().length > 0 && (
                    <div className="space-y-1">
                      <div className="text-xs text-muted-foreground">
                        {t("distill_recipe_file_requirement_label")}
                      </div>
                      <p className="text-xs whitespace-pre-wrap rounded border bg-muted/20 p-2">
                        {document.requirement}
                      </p>
                    </div>
                  )
                ) : (
                  <div className="space-y-1">
                    <label className="text-xs text-muted-foreground">
                      {t("distill_recipe_file_requirement_label")}
                    </label>
                    <Textarea
                      className="min-h-16 text-xs"
                      value={document.requirement}
                      disabled={saving}
                      onChange={(event) =>
                        updateExportDoc((doc) => ({ ...doc, requirement: event.target.value }))
                      }
                    />
                  </div>
                )}
              </div>

              {/* Expandable materials list */}
              <div className="space-y-2">
                <div className="text-xs font-medium text-muted-foreground">
                  {t("distill_recipe_file_materials_label")}
                </div>
                {document.items.map((item, itemIdx) => {
                  const isExpanded = Boolean(expandedItems[itemIdx]);
                  const title =
                    item.title.trim() ||
                    t("distill_recipe_file_item_untitled", { index: itemIdx + 1 });
                  return (
                    <div key={itemIdx} className="rounded-md border">
                      <button
                        type="button"
                        className="w-full flex items-center justify-between gap-2 px-3 py-2 text-left text-sm hover:bg-muted/30"
                        onClick={() =>
                          setExpandedItems((prev) => ({ ...prev, [itemIdx]: !prev[itemIdx] }))
                        }
                      >
                        <div className="min-w-0 flex flex-wrap items-center gap-1.5">
                          <span className="font-medium truncate">{title}</span>
                          <Badge variant="outline" className="text-[11px]">
                            {t(itemKindKey(item.kind))}
                          </Badge>
                          <span className="text-xs text-muted-foreground">
                            {t("distill_recipe_file_item_parts_count", {
                              count: item.parts.length,
                            })}
                          </span>
                          <span className="text-xs text-muted-foreground">
                            {t("distill_recipe_file_item_weight", { weight: item.overallWeight })}
                          </span>
                        </div>
                        {isExpanded ? (
                          <ChevronUp className="size-4 shrink-0 text-muted-foreground" />
                        ) : (
                          <ChevronDown className="size-4 shrink-0 text-muted-foreground" />
                        )}
                      </button>

                      {isExpanded && (
                        <div className="border-t px-3 py-2.5 space-y-2.5 bg-muted/10">
                          {importing ? (
                            item.requirement.trim().length > 0 && (
                              <div className="text-xs">
                                <span className="text-muted-foreground">
                                  {t("distill_recipe_file_item_requirement")}：
                                </span>
                                <span className="whitespace-pre-wrap">{item.requirement}</span>
                              </div>
                            )
                          ) : (
                            <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
                              <div className="space-y-1">
                                <label className="text-xs text-muted-foreground">
                                  {t("distill_recipe_file_item_title_label")}
                                </label>
                                <Input
                                  className="h-8 text-xs"
                                  value={item.title}
                                  disabled={saving}
                                  onChange={(event) => {
                                    const nextTitle = event.target.value;
                                    updateExportDoc((doc) => ({
                                      ...doc,
                                      items: doc.items.map((it, idx) =>
                                        idx === itemIdx ? { ...it, title: nextTitle } : it,
                                      ),
                                    }));
                                  }}
                                />
                              </div>
                              <div className="space-y-1">
                                <label className="text-xs text-muted-foreground">
                                  {t("distill_recipe_file_item_requirement")}
                                </label>
                                <Input
                                  className="h-8 text-xs"
                                  value={item.requirement}
                                  disabled={saving}
                                  onChange={(event) => {
                                    const nextReq = event.target.value;
                                    updateExportDoc((doc) => ({
                                      ...doc,
                                      items: doc.items.map((it, idx) =>
                                        idx === itemIdx ? { ...it, requirement: nextReq } : it,
                                      ),
                                    }));
                                  }}
                                />
                              </div>
                            </div>
                          )}

                          {item.parts.map((part, partIdx) => {
                            const partKey = `${itemIdx}:${partIdx}`;
                            const targetTitle = part.target
                              ? targetTitlesById.get(part.target) ?? part.title
                              : part.title || t("distill_split_unassigned");
                            return (
                              <div key={partIdx} className="space-y-1.5">
                                <div className="flex flex-wrap items-center gap-1.5 text-xs">
                                  <span className="font-medium">{targetTitle}</span>
                                  {part.lockWhole && (
                                    <Badge variant="secondary" className="text-[11px] gap-1">
                                      <Lock className="size-3" />
                                      {t("distill_recipe_file_part_locked")}
                                    </Badge>
                                  )}
                                  {!part.lockWhole && part.locks.length > 0 && (
                                    <Badge variant="outline" className="text-[11px] gap-1">
                                      <Lock className="size-3" />
                                      {t("distill_recipe_file_part_local_locks", {
                                        count: part.locks.length,
                                      })}
                                    </Badge>
                                  )}
                                </div>
                                {locksClearedParts[partKey] && (
                                  <p className="text-[11px] text-amber-600 dark:text-amber-400">
                                    {t("distill_recipe_file_locks_cleared_note")}
                                  </p>
                                )}
                                {importing ? (
                                  <pre className="font-sans text-xs whitespace-pre-wrap break-words rounded border bg-background p-2 max-h-48 overflow-auto">
                                    {part.text}
                                  </pre>
                                ) : (
                                  <Textarea
                                    className="min-h-24 text-xs"
                                    value={part.text}
                                    disabled={saving}
                                    onChange={(event) => {
                                      const nextText = event.target.value;
                                      const hadLocks = part.locks.length > 0;
                                      if (hadLocks) {
                                        setLocksClearedParts((prev) => ({
                                          ...prev,
                                          [partKey]: true,
                                        }));
                                      }
                                      updateExportDoc((doc) => ({
                                        ...doc,
                                        items: doc.items.map((it, idx) =>
                                          idx === itemIdx
                                            ? {
                                                ...it,
                                                parts: it.parts.map((pt, pIdx) =>
                                                  pIdx === partIdx
                                                    ? { ...pt, text: nextText, locks: [] }
                                                    : pt,
                                                ),
                                              }
                                            : it,
                                        ),
                                      }));
                                    }}
                                  />
                                )}
                              </div>
                            );
                          })}
                        </div>
                      )}
                    </div>
                  );
                })}
              </div>

              {/* Output locks */}
              {document.outputLocks.length > 0 && (
                <div className="space-y-2">
                  <div className="text-xs font-medium text-muted-foreground">
                    {t("distill_recipe_file_output_locks_label", {
                      count: document.outputLocks.length,
                    })}
                  </div>
                  {document.outputLocks.map((lock, lockIdx) => (
                    <div key={lockIdx} className="rounded-md border p-2.5 space-y-1.5">
                      <div className="text-xs font-medium">
                        {targetTitlesById.get(lock.target) ?? lock.target}
                      </div>
                      {importing ? (
                        <pre className="font-sans text-xs whitespace-pre-wrap break-words rounded bg-muted/20 p-2 max-h-40 overflow-auto">
                          {lock.text}
                        </pre>
                      ) : (
                        <Textarea
                          className="min-h-20 text-xs"
                          value={lock.text}
                          disabled={saving}
                          onChange={(event) => {
                            const nextText = event.target.value;
                            updateExportDoc((doc) => ({
                              ...doc,
                              outputLocks: doc.outputLocks.map((ol, idx) =>
                                idx === lockIdx ? { ...ol, text: nextText } : ol,
                              ),
                            }));
                          }}
                        />
                      )}
                    </div>
                  ))}
                </div>
              )}
            </>
          )}
        </div>
    </DistillSideSheet>
  );
}
