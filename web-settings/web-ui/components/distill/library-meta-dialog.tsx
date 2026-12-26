import * as React from "react";
import { ImagePlus, Loader2, Trash2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import { Dialog, DialogFooter, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import { extractErrorMessage } from "~/lib/error";
import { SettingsDialogContent, SettingsField } from "@overlay/components/settings/settings-ui";
import { createDistillOperationId, distillApi, distillCoverUrl } from "@overlay/lib/distill";
import { parseTagsInput } from "@overlay/lib/distill-library";
import type {
  DistillSourceAttribution,
  DistillStyleDetail,
  DistillStyleSummary,
} from "@overlay/lib/distill-types";

export interface LibraryMetaDialogProps {
  style: DistillStyleSummary | null;
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onUpdated: (updated: DistillStyleDetail) => void;
}

export function LibraryMetaDialog({
  style,
  open,
  onOpenChange,
  onUpdated,
}: LibraryMetaDialogProps) {
  const { t } = useTranslation("distill");
  const fileInputRef = React.useRef<HTMLInputElement>(null);

  const [name, setName] = React.useState("");
  const [summary, setSummary] = React.useState("");
  const [sourceTitle, setSourceTitle] = React.useState("");
  const [sourceAuthor, setSourceAuthor] = React.useState("");
  const [tagsInput, setTagsInput] = React.useState("");
  const [coverId, setCoverId] = React.useState<string | null>(null);
  const [coverBroken, setCoverBroken] = React.useState(false);
  const [saving, setSaving] = React.useState(false);
  const [coverBusy, setCoverBusy] = React.useState(false);
  const [errorText, setErrorText] = React.useState<string | null>(null);

  React.useEffect(() => {
    if (!open || !style) return;
    const primarySource = style.sourceMeta[0];
    setName(style.name);
    setSummary(style.summary);
    setSourceTitle(primarySource?.workTitle ?? "");
    setSourceAuthor(primarySource?.author ?? "");
    setTagsInput(style.tags.join(", "));
    setCoverId(style.coverId ?? null);
    setCoverBroken(false);
    setErrorText(null);
  }, [open, style]);

  const handleSave = async (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!style || saving) return;
    setSaving(true);
    setErrorText(null);
    try {
      const nextTags = parseTagsInput(tagsInput);
      const nextSourceMeta: DistillSourceAttribution[] = (() => {
        const rest = style.sourceMeta.slice(1);
        if (sourceTitle.trim() || sourceAuthor.trim()) {
          return [{ workTitle: sourceTitle.trim(), author: sourceAuthor.trim() }, ...rest];
        }
        return rest;
      })();

      const result = await distillApi.updateStyle(style.id, {
        operationId: createDistillOperationId(),
        styleId: style.id,
        baseRevision: style.revision,
        metadataPatch: {
          name: { base: style.name, next: name },
          summary: { base: style.summary, next: summary },
          sourceMeta: { base: style.sourceMeta, next: nextSourceMeta },
          tags: { base: style.tags, next: nextTags },
        },
      });
      if (result.type === "applied") {
        toast.success(t("meta.saved"));
        onUpdated(result.style);
        onOpenChange(false);
      } else if (result.type === "partial_conflict") {
        onUpdated(result.style);
        setErrorText(t("editor.conflictDesc"));
      } else {
        setErrorText(t("meta.saveFailed"));
      }
    } catch (error) {
      setErrorText(extractErrorMessage(error, t("meta.saveFailed")));
    } finally {
      setSaving(false);
    }
  };

  const handleCoverPick = async (event: React.ChangeEvent<HTMLInputElement>) => {
    const file = event.target.files?.[0];
    event.target.value = "";
    if (!file || !style || coverBusy) return;
    setCoverBusy(true);
    setErrorText(null);
    try {
      const updated = await distillApi.uploadCover(style.id, file);
      setCoverId(updated.coverId ?? null);
      setCoverBroken(false);
      onUpdated(updated);
      toast.success(t("meta.coverSaved"));
    } catch (error) {
      toast.error(extractErrorMessage(error, t("meta.coverSaveFailed")));
    } finally {
      setCoverBusy(false);
    }
  };

  const handleCoverRemove = async () => {
    if (!style || !coverId || coverBusy) return;
    setCoverBusy(true);
    setErrorText(null);
    try {
      const updated = await distillApi.removeCover(style.id);
      setCoverId(null);
      setCoverBroken(false);
      onUpdated(updated);
      toast.success(t("meta.coverRemoved"));
    } catch (error) {
      toast.error(extractErrorMessage(error, t("meta.coverSaveFailed")));
    } finally {
      setCoverBusy(false);
    }
  };

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <SettingsDialogContent className="sm:max-w-lg">
        <DialogHeader>
          <DialogTitle>{t("meta.title")}</DialogTitle>
        </DialogHeader>

        <form className="space-y-3" onSubmit={(event) => void handleSave(event)}>
          <div className="space-y-1.5">
            <span className="text-sm font-medium">{t("meta.cover")}</span>
            <div className="flex items-start gap-3">
              {coverId && !coverBroken ? (
                <div className="w-[74px] shrink-0 overflow-hidden rounded-md border bg-muted aspect-[3/4.25]">
                  <img
                    src={distillCoverUrl(coverId)}
                    alt={t("library.coverAlt", { name: name || t("library.untitled") })}
                    className="size-full object-cover"
                    onError={() => setCoverBroken(true)}
                  />
                </div>
              ) : (
                <p className="py-1 text-xs text-muted-foreground">{t("meta.coverNone")}</p>
              )}

              <div className="flex flex-wrap items-center gap-2">
                <input
                  ref={fileInputRef}
                  type="file"
                  accept="image/png,image/jpeg,image/webp"
                  className="hidden"
                  onChange={(event) => void handleCoverPick(event)}
                />
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  disabled={coverBusy}
                  onClick={() => fileInputRef.current?.click()}
                >
                  {coverBusy ? (
                    <Loader2 className="size-4 motion-safe:animate-spin" />
                  ) : (
                    <ImagePlus className="size-4" />
                  )}
                  <span>
                    {coverBusy
                      ? t("meta.coverSaving")
                      : coverId
                        ? t("meta.coverReplace")
                        : t("meta.coverPick")}
                  </span>
                </Button>
                {coverId && (
                  <Button
                    type="button"
                    variant="ghost"
                    size="sm"
                    disabled={coverBusy}
                    onClick={() => void handleCoverRemove()}
                  >
                    <Trash2 className="size-4" />
                    <span>{t("meta.coverRemove")}</span>
                  </Button>
                )}
              </div>
            </div>
          </div>

          <SettingsField label={t("meta.name")}>
            <Input
              value={name}
              onChange={(event) => setName(event.target.value)}
              placeholder={t("meta.namePlaceholder")}
            />
          </SettingsField>

          <SettingsField label={t("meta.summary")} hint={t("meta.summaryHint")}>
            <Textarea
              rows={3}
              value={summary}
              onChange={(event) => setSummary(event.target.value)}
              placeholder={t("meta.summaryPlaceholder")}
            />
          </SettingsField>

          <div className="grid gap-3 sm:grid-cols-2">
            <SettingsField label={t("meta.sourceWork")}>
              <Input
                value={sourceTitle}
                onChange={(event) => setSourceTitle(event.target.value)}
                placeholder={t("meta.sourceWorkPlaceholder")}
              />
            </SettingsField>
            <SettingsField label={t("meta.author")}>
              <Input
                value={sourceAuthor}
                onChange={(event) => setSourceAuthor(event.target.value)}
                placeholder={t("meta.authorPlaceholder")}
              />
            </SettingsField>
          </div>

          <SettingsField label={t("meta.tags")} hint={t("meta.tagsHint")}>
            <Input
              value={tagsInput}
              onChange={(event) => setTagsInput(event.target.value)}
              placeholder={t("meta.tagsPlaceholder")}
            />
          </SettingsField>

          {errorText && (
            <p role="alert" className="text-xs text-destructive">
              {errorText}
            </p>
          )}

          <DialogFooter>
            <Button
              type="button"
              variant="outline"
              onClick={() => onOpenChange(false)}
              disabled={saving}
            >
              {t("meta.cancel")}
            </Button>
            <Button type="submit" disabled={saving}>
              {saving ? t("meta.saving") : t("meta.save")}
            </Button>
          </DialogFooter>
        </form>
      </SettingsDialogContent>
    </Dialog>
  );
}
