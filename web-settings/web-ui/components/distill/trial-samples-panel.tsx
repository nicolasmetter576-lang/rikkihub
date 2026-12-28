import * as React from "react";
import {
  ArrowDown,
  ArrowUp,
  BookOpenText,
  Check,
  Copy,
  Loader2,
  Pencil,
  Plus,
  RefreshCw,
  RotateCcw,
  Star,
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
import { cn } from "~/lib/utils";
import { SettingsField } from "@overlay/components/settings/settings-ui";
import { createId } from "@overlay/lib/id";
import { useBeforeUnloadGuard } from "@overlay/lib/distill-state";
import {
  distillTrialApi,
  formatTrialError,
  type DistillReadingSample,
} from "@overlay/lib/distill-trial";
import {
  BlockedActionButton,
  DistillSideSheet,
  PRIMARY_BTN_CLASS,
  TOUCH_BTN_CLASS,
} from "./library-surface";

export function sortReadingSamples(
  samples: readonly DistillReadingSample[],
): DistillReadingSample[] {
  return [...samples].sort((a, b) => {
    if (a.deleted !== b.deleted) return a.deleted ? 1 : -1;
    if (a.orderIndex !== b.orderIndex) return a.orderIndex - b.orderIndex;
    return a.title.localeCompare(b.title);
  });
}

export interface TrialSaveSampleDialogProps {
  open: boolean;
  styleId: string;
  initialSample?: DistillReadingSample | null;
  initialTitle?: string;
  initialText?: string;
  nextOrderIndex?: number;
  hasExistingDefault?: boolean;
  onOpenChange: (open: boolean) => void;
  onSaved: (sample: DistillReadingSample) => void;
}

export function TrialSaveSampleDialog({
  open,
  styleId,
  initialSample = null,
  initialTitle = "",
  initialText = "",
  nextOrderIndex = 0,
  hasExistingDefault = false,
  onOpenChange,
  onSaved,
}: TrialSaveSampleDialogProps) {
  const { t } = useTranslation("distillTrial");
  const [title, setTitle] = React.useState("");
  const [text, setText] = React.useState("");
  const [isDefault, setIsDefault] = React.useState(false);
  const [saving, setSaving] = React.useState(false);

  React.useEffect(() => {
    if (!open) return;
    if (initialSample) {
      setTitle(initialSample.title);
      setText(initialSample.text);
      setIsDefault(initialSample.isDefault);
    } else {
      setTitle(initialTitle);
      setText(initialText);
      setIsDefault(!hasExistingDefault);
    }
  }, [hasExistingDefault, initialSample, initialText, initialTitle, open]);

  const handleSubmit = async (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (saving) return;
    if (!text.trim()) {
      toast.error(t("samples.textRequired"));
      return;
    }
    setSaving(true);
    try {
      const payload: DistillReadingSample = initialSample
        ? {
            ...initialSample,
            title: title.trim() || t("common.untitled"),
            text,
            isDefault,
            deleted: false,
          }
        : {
            id: createId(),
            styleId,
            title: title.trim() || t("common.untitled"),
            text,
            orderIndex: nextOrderIndex,
            isDefault,
            deleted: false,
            revision: 0,
          };
      const saved = await distillTrialApi.saveSample(payload);
      onSaved(saved);
      onOpenChange(false);
      toast.success(t("samples.savedToast"));
    } catch (error) {
      toast.error(formatTrialError(error, t, t("common.actionFailed")));
    } finally {
      setSaving(false);
    }
  };

  const formId = React.useId();
  useBeforeUnloadGuard(open && text.trim().length > 0 && text !== (initialSample?.text ?? initialText));

  return (
    <DistillSideSheet
      open={open}
      onOpenChange={(next) => !saving && onOpenChange(next)}
      size="md"
      dismissDisabled={saving}
      title={initialSample ? t("samples.dialogTitleEdit") : t("samples.dialogTitleCreate")}
      description={t("samples.subtitle")}
      footer={
        <>
          <Button
            type="button"
            variant="ghost"
            className={TOUCH_BTN_CLASS}
            disabled={saving}
            onClick={() => onOpenChange(false)}
          >
            {t("common.cancel")}
          </Button>
          <BlockedActionButton
            type="submit"
            form={formId}
            busy={saving}
            blockedReason={!text.trim() ? t("samples.textRequired") : null}
          >
            {saving && <Loader2 className="size-4 motion-safe:animate-spin" />}
            <span>{saving ? t("samples.saving") : t("samples.save")}</span>
          </BlockedActionButton>
        </>
      }
    >
      <form id={formId} onSubmit={(event) => void handleSubmit(event)} className="space-y-3">
        <SettingsField label={t("samples.fieldTitle")}>
          <Input
            value={title}
            disabled={saving}
            onChange={(event) => setTitle(event.target.value)}
            placeholder={t("samples.fieldTitlePlaceholder")}
          />
        </SettingsField>

        <SettingsField label={t("samples.fieldText")}>
          <Textarea
            rows={9}
            value={text}
            disabled={saving}
            onChange={(event) => setText(event.target.value)}
            placeholder={t("samples.fieldTextPlaceholder")}
            className="leading-relaxed"
          />
        </SettingsField>

        <label className="flex cursor-pointer items-center gap-2 text-sm">
          <Checkbox
            checked={isDefault}
            disabled={saving}
            onCheckedChange={(checked) => setIsDefault(checked === true)}
          />
          <span>{t("samples.fieldDefault")}</span>
        </label>
      </form>
    </DistillSideSheet>
  );
}

export interface TrialSamplesPanelProps {
  styleId: string;
  samples: readonly DistillReadingSample[];
  loading?: boolean;
  error?: unknown;
  onRetry?: () => void;
  readOnly?: boolean;
  onSamplesChanged?: () => void;
}

export function TrialSamplesPanel({
  styleId,
  samples,
  loading = false,
  error = null,
  onRetry,
  readOnly = false,
  onSamplesChanged,
}: TrialSamplesPanelProps) {
  const { t } = useTranslation("distillTrial");
  const [showDeleted, setShowDeleted] = React.useState(false);
  const [selectedId, setSelectedId] = React.useState<string | null>(null);
  const [dialogOpen, setDialogOpen] = React.useState(false);
  const [editingSample, setEditingSample] = React.useState<DistillReadingSample | null>(null);
  const [busyId, setBusyId] = React.useState<string | null>(null);
  const [copiedId, setCopiedId] = React.useState<string | null>(null);

  const activeSamples = React.useMemo(
    () => sortReadingSamples(samples.filter((s) => !s.deleted)),
    [samples],
  );
  const deletedSamples = React.useMemo(
    () => sortReadingSamples(samples.filter((s) => s.deleted)),
    [samples],
  );
  const visibleSamples = showDeleted ? [...activeSamples, ...deletedSamples] : activeSamples;

  React.useEffect(() => {
    if (visibleSamples.length === 0) {
      setSelectedId(null);
      return;
    }
    if (selectedId && visibleSamples.some((s) => s.id === selectedId)) return;
    const defaultOne = activeSamples.find((s) => s.isDefault) ?? visibleSamples[0];
    setSelectedId(defaultOne?.id ?? null);
  }, [activeSamples, selectedId, visibleSamples]);

  const selectedSample = React.useMemo(
    () => visibleSamples.find((s) => s.id === selectedId) ?? visibleSamples[0] ?? null,
    [selectedId, visibleSamples],
  );

  const nextOrderIndex = React.useMemo(
    () => activeSamples.reduce((max, item) => Math.max(max, item.orderIndex + 1), 0),
    [activeSamples],
  );

  const handleSetDefault = async (sample: DistillReadingSample) => {
    if (busyId || sample.deleted || sample.isDefault) return;
    setBusyId(sample.id);
    try {
      await distillTrialApi.saveSample({ ...sample, isDefault: true });
      toast.success(t("samples.defaultToast"));
      onSamplesChanged?.();
    } catch (error) {
      toast.error(formatTrialError(error, t, t("common.actionFailed")));
    } finally {
      setBusyId(null);
    }
  };

  const handleMove = async (sample: DistillReadingSample, direction: "up" | "down") => {
    const idx = activeSamples.findIndex((item) => item.id === sample.id);
    const swapIdx = direction === "up" ? idx - 1 : idx + 1;
    if (busyId || idx < 0 || swapIdx < 0 || swapIdx >= activeSamples.length) return;
    const target = activeSamples[swapIdx];
    const first = direction === "up" ? target : sample;
    const second = direction === "up" ? sample : target;
    setBusyId(sample.id);
    try {
      await distillTrialApi.swapSamples({
        styleId,
        firstId: first.id,
        firstRevision: first.revision,
        secondId: second.id,
        secondRevision: second.revision,
      });
      onSamplesChanged?.();
    } catch (error) {
      toast.error(formatTrialError(error, t, t("common.actionFailed")));
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (sample: DistillReadingSample) => {
    if (busyId) return;
    setBusyId(sample.id);
    try {
      const saved = await distillTrialApi.saveSample({
        ...sample,
        deleted: true,
        isDefault: false,
      });
      onSamplesChanged?.();
      toast.info(t("samples.deletedToast", { title: sample.title || t("common.untitled") }), {
        action: {
          label: t("samples.undo"),
          onClick: () => {
            void distillTrialApi
              .saveSample({ ...saved, deleted: false })
              .then(() => {
                toast.success(t("samples.restoredToast"));
                onSamplesChanged?.();
              })
              .catch((err) => toast.error(formatTrialError(err, t, t("common.actionFailed"))));
          },
        },
      });
    } catch (error) {
      toast.error(formatTrialError(error, t, t("common.actionFailed")));
    } finally {
      setBusyId(null);
    }
  };

  const handleRestore = async (sample: DistillReadingSample) => {
    if (busyId) return;
    setBusyId(sample.id);
    try {
      await distillTrialApi.saveSample({ ...sample, deleted: false });
      toast.success(t("samples.restoredToast"));
      onSamplesChanged?.();
    } catch (error) {
      toast.error(formatTrialError(error, t, t("common.actionFailed")));
    } finally {
      setBusyId(null);
    }
  };

  const handleCopy = async (sample: DistillReadingSample) => {
    if (!sample.text) return;
    try {
      await copyTextToClipboard(sample.text);
      setCopiedId(sample.id);
      toast.success(t("common.copied"));
      window.setTimeout(() => setCopiedId((curr) => (curr === sample.id ? null : curr)), 1500);
    } catch {
      toast.error(t("common.actionFailed"));
    }
  };

  return (
    <div className="space-y-3" data-testid="distill-trial-samples-panel">
      {!readOnly && (
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="min-w-0">
            <h3 className="flex items-center gap-1.5 text-sm font-semibold">
              <BookOpenText className="size-4 text-primary" />
              <span>{t("samples.title")}</span>
              <Badge variant="secondary" className="text-[11px]">
                {activeSamples.length}
              </Badge>
            </h3>
            <p className="mt-0.5 text-xs text-muted-foreground">{t("samples.subtitle")}</p>
          </div>
          <div className="flex flex-wrap items-center gap-1.5">
            {deletedSamples.length > 0 && (
              <Button
                type="button"
                variant={showDeleted ? "secondary" : "ghost"}
                size="xs"
                onClick={() => setShowDeleted((prev) => !prev)}
              >
                <span>
                  {t("samples.showDeleted")} ({deletedSamples.length})
                </span>
              </Button>
            )}
            <Button
              type="button"
              size="sm"
              className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
              onClick={() => {
                setEditingSample(null);
                setDialogOpen(true);
              }}
            >
              <Plus className="size-4" />
              <span>{t("samples.addManual")}</span>
            </Button>
          </div>
        </div>
      )}

      {loading && visibleSamples.length === 0 ? (
        <p role="status" className="flex items-center justify-center gap-2 py-8 text-sm text-muted-foreground">
          <Loader2 className="size-4 motion-safe:animate-spin" />
          <span>{t("common.loading")}</span>
        </p>
      ) : Boolean(error) && visibleSamples.length === 0 ? (
        <div
          role="alert"
          className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-3 text-xs text-destructive"
        >
          <span>{formatTrialError(error, t, t("common.loadFailed"))}</span>
          {onRetry && (
            <Button type="button" variant="outline" size="xs" onClick={onRetry}>
              <RefreshCw className="size-3" />
              <span>{t("common.retry")}</span>
            </Button>
          )}
        </div>
      ) : visibleSamples.length === 0 ? (
        <div className="rounded-lg border border-dashed px-4 py-10 text-center text-sm text-muted-foreground">
          {t("samples.empty")}
        </div>
      ) : (
        <div className={cn("grid gap-3", readOnly ? "grid-cols-1" : "lg:grid-cols-[280px_1fr]")}>
          {/* Sample list / switcher */}
          <div
            className={cn(
              readOnly
                ? "flex flex-wrap gap-1.5"
                : "space-y-1.5 rounded-lg border bg-card/60 p-2",
            )}
          >
            {visibleSamples.map((sample) => {
              const isSelected = selectedSample?.id === sample.id;
              const activeIdx = activeSamples.findIndex((item) => item.id === sample.id);
              const isBusy = busyId === sample.id;
              if (readOnly) {
                return (
                  <button
                    key={sample.id}
                    type="button"
                    onClick={() => setSelectedId(sample.id)}
                    className={cn(
                      "inline-flex items-center gap-1.5 rounded-full border px-3 py-1 text-xs transition-colors",
                      isSelected
                        ? "border-primary bg-primary/10 font-medium text-primary"
                        : "bg-background text-muted-foreground hover:bg-accent hover:text-foreground",
                    )}
                  >
                    {sample.isDefault && <Star className="size-3 fill-current text-amber-500" />}
                    <span className="max-w-44 truncate">
                      {sample.title || t("common.untitled")}
                    </span>
                  </button>
                );
              }
              return (
                <div
                  key={sample.id}
                  className={cn(
                    "rounded-md border p-2 transition-colors",
                    isSelected ? "border-primary bg-primary/[0.05]" : "bg-background hover:bg-accent/40",
                    sample.deleted && "border-dashed opacity-70",
                  )}
                >
                  <button
                    type="button"
                    onClick={() => setSelectedId(sample.id)}
                    className="w-full text-left"
                  >
                    <div className="flex items-center gap-1.5">
                      {sample.isDefault && (
                        <Star className="size-3.5 shrink-0 fill-amber-500 text-amber-500" />
                      )}
                      <span className="min-w-0 flex-1 truncate text-sm font-medium">
                        {sample.title || t("common.untitled")}
                      </span>
                      {sample.deleted && (
                        <Badge variant="outline" className="text-[10px]">
                          {t("samples.deletedBadge")}
                        </Badge>
                      )}
                    </div>
                    <p className="mt-1 line-clamp-2 text-xs text-muted-foreground">
                      {sample.text}
                    </p>
                  </button>
                  <div className="mt-1.5 flex flex-wrap items-center gap-1 border-t border-border/50 pt-1.5">
                    {sample.deleted ? (
                      <Button
                        type="button"
                        variant="outline"
                        size="xs"
                        disabled={isBusy}
                        onClick={() => void handleRestore(sample)}
                      >
                        <RotateCcw className="size-3" />
                        <span>{t("samples.restore")}</span>
                      </Button>
                    ) : (
                      <>
                        {!sample.isDefault && (
                          <Button
                            type="button"
                            variant="ghost"
                            size="xs"
                            disabled={isBusy}
                            onClick={() => void handleSetDefault(sample)}
                          >
                            <Star className="size-3" />
                            <span>{t("samples.setDefault")}</span>
                          </Button>
                        )}
                        <Button
                          type="button"
                          variant="ghost"
                          size="icon-xs"
                          disabled={isBusy || activeIdx <= 0}
                          aria-label={t("samples.moveUp")}
                          title={t("samples.moveUp")}
                          onClick={() => void handleMove(sample, "up")}
                        >
                          <ArrowUp className="size-3.5" />
                        </Button>
                        <Button
                          type="button"
                          variant="ghost"
                          size="icon-xs"
                          disabled={isBusy || activeIdx < 0 || activeIdx >= activeSamples.length - 1}
                          aria-label={t("samples.moveDown")}
                          title={t("samples.moveDown")}
                          onClick={() => void handleMove(sample, "down")}
                        >
                          <ArrowDown className="size-3.5" />
                        </Button>
                        <Button
                          type="button"
                          variant="ghost"
                          size="icon-xs"
                          disabled={isBusy}
                          aria-label={t("samples.edit")}
                          title={t("samples.edit")}
                          onClick={() => {
                            setEditingSample(sample);
                            setDialogOpen(true);
                          }}
                        >
                          <Pencil className="size-3.5" />
                        </Button>
                        <Button
                          type="button"
                          variant="ghost"
                          size="icon-xs"
                          disabled={isBusy}
                          className="ml-auto text-destructive hover:text-destructive"
                          aria-label={t("samples.delete")}
                          title={t("samples.delete")}
                          onClick={() => void handleDelete(sample)}
                        >
                          <Trash2 className="size-3.5" />
                        </Button>
                      </>
                    )}
                  </div>
                </div>
              );
            })}
          </div>

          {/* Reading view for selected sample */}
          {selectedSample && (
            <article className="space-y-3 rounded-lg border bg-card p-4">
              <div className="flex flex-wrap items-center justify-between gap-2 border-b pb-2.5">
                <div className="flex min-w-0 flex-wrap items-center gap-1.5">
                  <h4 className="truncate text-base font-semibold">
                    {selectedSample.title || t("common.untitled")}
                  </h4>
                  {selectedSample.isDefault && (
                    <Badge variant="secondary" className="text-[11px]">
                      <Star className="mr-0.5 size-3 fill-amber-500 text-amber-500" />
                      {t("samples.defaultBadge")}
                    </Badge>
                  )}
                  <span className="text-xs text-muted-foreground">
                    {t("common.chars", { count: selectedSample.text.length })}
                  </span>
                </div>
                <div className="flex items-center gap-1.5">
                  <Button
                    type="button"
                    variant="outline"
                    size="xs"
                    onClick={() => void handleCopy(selectedSample)}
                  >
                    {copiedId === selectedSample.id ? (
                      <Check className="size-3.5" />
                    ) : (
                      <Copy className="size-3.5" />
                    )}
                    <span>{copiedId === selectedSample.id ? t("common.copied") : t("samples.copy")}</span>
                  </Button>
                  {!readOnly && !selectedSample.deleted && (
                    <Button
                      type="button"
                      variant="ghost"
                      size="xs"
                      onClick={() => {
                        setEditingSample(selectedSample);
                        setDialogOpen(true);
                      }}
                    >
                      <Pencil className="size-3.5" />
                      <span>{t("samples.edit")}</span>
                    </Button>
                  )}
                </div>
              </div>

              <div className="select-text whitespace-pre-wrap text-[15px] leading-8 [overflow-wrap:anywhere]">
                {selectedSample.text}
              </div>
            </article>
          )}
        </div>
      )}

      {!readOnly && (
        <TrialSaveSampleDialog
          open={dialogOpen}
          styleId={styleId}
          initialSample={editingSample}
          nextOrderIndex={nextOrderIndex}
          hasExistingDefault={activeSamples.some((item) => item.isDefault)}
          onOpenChange={setDialogOpen}
          onSaved={() => onSamplesChanged?.()}
        />
      )}
    </div>
  );
}
