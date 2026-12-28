import * as React from "react";
import { useQueryClient } from "@tanstack/react-query";
import { Loader2, Sparkles } from "lucide-react";
import { useTranslation } from "react-i18next";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Input } from "~/components/ui/input";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import api, { ApiError } from "~/services/api";
import { createDistillOperationId, triggerBlobDownload } from "@overlay/lib/distill";
import {
  ExchangeFileInvalidError,
  readUtf8ExchangeFile,
  type StyleFileSample,
} from "@overlay/lib/distill-exchange";
import { DISTILL_SPLIT_NS } from "@overlay/lib/distill-split";
import { DISTILL_QUERY_KEYS } from "@overlay/lib/distill-state";
import {
  BlockedActionButton,
  DistillSideSheet,
  TOUCH_BTN_CLASS,
} from "./library-surface";
import { TextSplitDialog } from "./text-split-dialog";
import {
  DISTILL_TRIAL_QUERY_KEYS,
  distillTrialApi,
  type DistillReadingSample,
} from "@overlay/lib/distill-trial";
import type {
  DistillBlock,
  DistillOutputFormat,
  DistillSourceAttribution,
  DistillStyleSummary,
} from "@overlay/lib/distill-types";

interface StyleFile {
  format: string;
  version: number;
  name: string;
  blocks: Pick<DistillBlock, "title" | "content" | "key" | "enabled" | "formatOverride">[];
  summary: string;
  tags: string[];
  sourceMeta: DistillSourceAttribution[];
  outputFormat: DistillOutputFormat;
  cover?: string | null;
  samples?: StyleFileSample[];
}

interface StyleExport {
  fileName: string;
  document?: StyleFile | null;
  markdown?: string | null;
  index?: string;
}

interface StyleImport {
  document: StyleFile;
  textOnly: boolean;
}

function buildSelectedStyleSamples(
  available: readonly DistillReadingSample[],
  include: boolean,
  selectedIds: ReadonlySet<string>,
  edits: Readonly<Record<string, { title: string; text: string }>>,
): StyleFileSample[] {
  if (!include || available.length === 0) return [];
  let defaultAssigned = false;
  const result: StyleFileSample[] = [];
  for (const raw of available) {
    if (!selectedIds.has(raw.id)) continue;
    const edited = edits[raw.id];
    const isDefault = raw.isDefault && !defaultAssigned;
    if (isDefault) defaultAssigned = true;
    result.push({
      title: edited?.title ?? raw.title,
      text: edited?.text ?? raw.text,
      isDefault,
    });
  }
  return result;
}

export function StyleFileDialog({
  action,
  styles,
  onClose,
  onImported,
}: {
  action: File | DistillStyleSummary;
  styles: readonly DistillStyleSummary[];
  onClose: () => void;
  onImported: (id: string) => void;
}) {
  const { t } = useTranslation("distill");
  const { t: tExchange } = useTranslation("distillExchange");
  const { t: tSplit } = useTranslation(DISTILL_SPLIT_NS);
  const queryClient = useQueryClient();
  const [mode, setMode] = React.useState("markdown");
  const [target, setTarget] = React.useState<DistillStyleSummary | null>(null);
  const [input, setInput] = React.useState<StyleImport | null>(null);
  const [originalInput, setOriginalInput] = React.useState<StyleImport | null>(null);
  const [rawImportText, setRawImportText] = React.useState<string | null>(null);
  const [splitApplied, setSplitApplied] = React.useState(false);
  const [showAiSplit, setShowAiSplit] = React.useState(false);
  const [output, setOutput] = React.useState<StyleExport | null>(null);
  const [availableSamples, setAvailableSamples] = React.useState<DistillReadingSample[]>([]);
  const [includeSamples, setIncludeSamples] = React.useState(false);
  const [selectedSampleIds, setSelectedSampleIds] = React.useState<Set<string>>(() => new Set());
  const [editedSamples, setEditedSamples] = React.useState<
    Record<string, { title: string; text: string }>
  >({});
  const [error, setError] = React.useState<string | null>(null);
  const [saving, setSaving] = React.useState(false);
  const [operationId, setOperationId] = React.useState(createDistillOperationId);
  const importing = action instanceof File;
  const document = input?.document ?? output?.document;
  const hasBlankSample = Boolean(
    output?.document?.samples?.some((sample) => sample.text.trim().length === 0),
  );

  const errorText = React.useCallback(
    (reason: unknown) => {
      if (reason instanceof ExchangeFileInvalidError) return t("styleFiles.invalid");
      switch (reason instanceof ApiError ? reason.errorCode : "") {
        case "style_file_is_template":
          return tExchange("styleSamples.wrongTemplateFile");
        case "style_file_newer":
          return t("styleFiles.newer");
        case "style_file_empty":
          return t("styleFiles.empty");
        case "style_file_stale":
          return t("styleFiles.stale");
        case "style_file_invalid":
          return t("styleFiles.invalid");
        default:
          return t("common.loadFailed");
      }
    },
    [t, tExchange],
  );

  React.useEffect(() => {
    const controller = new AbortController();
    const options = { signal: controller.signal, retry: 0, timeout: false } as const;
    setError(null);
    setAvailableSamples([]);
    setIncludeSamples(false);
    setSelectedSampleIds(new Set());
    setEditedSamples({});
    setOriginalInput(null);
    setRawImportText(null);
    setSplitApplied(false);
    setShowAiSplit(false);

    async function preview() {
      try {
        if (action instanceof File) {
          setInput(null);
          const text = await readUtf8ExchangeFile(action);
          const file = await api.post<StyleImport>(
            "distill/files/preview",
            { fileName: action.name, text, unassigned: t("styleFiles.unassigned") },
            options,
          );
          if (!controller.signal.aborted) {
            setInput(file);
            setOriginalInput(file);
            if (file.textOnly) {
              const stripped = text.replace(/^\uFEFF/, "");
              const footerMarker = "<!-- rikkihub-style-v1 ";
              const markerIdx = stripped.lastIndexOf(footerMarker);
              setRawImportText(
                markerIdx >= 0 && stripped.trimEnd().endsWith(" -->")
                  ? stripped.slice(0, markerIdx).replace(/(?:\r\n|\n)+$/, "")
                  : stripped,
              );
            }
          }
        } else {
          const isComplete = mode === "complete";
          const query = new URLSearchParams({ format: isComplete ? "complete" : "markdown" });
          if (mode.startsWith("block:")) query.set("blockId", mode.slice(6));
          const filePromise = api.get<StyleExport>(
            `distill/styles/${encodeURIComponent(action.id)}/file?${query}`,
            { ...options, cache: "no-store" },
          );
          const samplesPromise: Promise<DistillReadingSample[]> = isComplete
            ? distillTrialApi
                .getLibrary(action.id, { signal: controller.signal, retry: 0 })
                .then((lib) => lib.samples.filter((sample) => !sample.deleted))
                .catch(() => [])
            : Promise.resolve([]);
          const [file, loadedSamples] = await Promise.all([filePromise, samplesPromise]);
          if (!controller.signal.aborted) {
            setAvailableSamples(loadedSamples);
            setSelectedSampleIds(new Set(loadedSamples.map((sample) => sample.id)));
            setOutput(file);
          }
        }
      } catch (reason) {
        if (!controller.signal.aborted) setError(errorText(reason));
      }
    }
    void preview();
    return () => controller.abort();
  }, [action, mode, errorText, t]);

  function applySampleSelection(
    nextInclude: boolean,
    nextSelected: Set<string>,
    nextEdits: Record<string, { title: string; text: string }>,
  ) {
    setIncludeSamples(nextInclude);
    setSelectedSampleIds(nextSelected);
    setEditedSamples(nextEdits);
    setOutput((prev) => {
      if (!prev?.document) return prev;
      return {
        ...prev,
        document: {
          ...prev.document,
          samples: buildSelectedStyleSamples(availableSamples, nextInclude, nextSelected, nextEdits),
        },
      };
    });
  }

  function handleIncludeSamplesChange(enabled: boolean) {
    const nextSelected =
      enabled && selectedSampleIds.size === 0 && availableSamples.length > 0
        ? new Set(availableSamples.map((sample) => sample.id))
        : selectedSampleIds;
    applySampleSelection(enabled, nextSelected, editedSamples);
  }

  function handleToggleSample(sampleId: string, checked: boolean) {
    const nextSelected = new Set(selectedSampleIds);
    if (checked) nextSelected.add(sampleId);
    else nextSelected.delete(sampleId);
    applySampleSelection(includeSamples, nextSelected, editedSamples);
  }

  function handleEditSample(sampleId: string, title: string, text: string) {
    const nextEdits = { ...editedSamples, [sampleId]: { title, text } };
    applySampleSelection(includeSamples, selectedSampleIds, nextEdits);
  }

  async function submit() {
    if (output) {
      const blob =
        output.markdown != null
          ? new Blob([output.markdown, output.index ?? ""], {
              type: "text/markdown;charset=utf-8",
            })
          : new Blob([JSON.stringify(output.document)], { type: "application/json" });
      triggerBlobDownload(blob, output.fileName);
      return;
    }
    if (!input || saving) return;
    setSaving(true);
    setError(null);
    try {
      const { styleId } = await api.post<{ styleId: string }>(
        "distill/files/import",
        {
          operationId,
          preview: input,
          targetId: target?.id,
          baseRevision: target?.revision,
        },
        { retry: 0, timeout: false },
      );
      queryClient.removeQueries({ queryKey: DISTILL_QUERY_KEYS.style(styleId), exact: true });
      queryClient.removeQueries({ queryKey: DISTILL_QUERY_KEYS.versions(styleId), exact: true });
      queryClient.removeQueries({ queryKey: DISTILL_TRIAL_QUERY_KEYS.library(styleId), exact: true });
      onImported(styleId);
    } catch (reason) {
      setError(reason instanceof ApiError ? errorText(reason) : t("meta.saveFailed"));
    } finally {
      setSaving(false);
    }
  }

  const importedSamples = document?.samples ?? [];
  const splitSourceText =
    rawImportText ??
    (originalInput ?? input)?.document.blocks.map((block) => block.content).join("\n\n") ??
    "";

  const submitBlockedReason = hasBlankSample
    ? tExchange("styleSamples.emptyTextError")
    : output?.markdown?.trim() === ""
      ? t("styleFiles.empty")
      : !input && !output
        ? (error ?? t("common.loading"))
        : null;

  return (
    <>
      <DistillSideSheet
        open={!showAiSplit}
        onOpenChange={(open) => {
          if (!open && !saving && !showAiSplit) onClose();
        }}
        size="lg"
        dismissDisabled={saving}
        title={t(importing ? "styleFiles.import" : "styleFiles.export")}
        footer={
          <>
            <Button
              variant="outline"
              disabled={saving}
              onClick={onClose}
              className={TOUCH_BTN_CLASS}
            >
              {t("common.cancel")}
            </Button>
            <BlockedActionButton
              busy={saving}
              blockedReason={submitBlockedReason}
              onClick={() => void submit()}
            >
              {saving && <Loader2 className="size-4 animate-spin" />}
              {t(importing ? "styleFiles.import" : "styleFiles.download")}
            </BlockedActionButton>
          </>
        }
      >
        <div className="space-y-3">
        {action instanceof File ? (
          input && (
            <select
              className="h-10 w-full shrink-0 rounded-md border bg-background px-2 text-sm sm:h-9"
              aria-label={t("styleFiles.target")}
              value={target?.id ?? ""}
              disabled={saving}
              onChange={(event) => {
                setOperationId(createDistillOperationId());
                setTarget(styles.find((item) => item.id === event.target.value) ?? null);
                setError(null);
              }}
            >
              <option value="">{t("styleFiles.new")}</option>
              {styles.map((item, index) => (
                <option key={item.id} value={item.id}>
                  {index + 1}. {t("styleFiles.replace", { name: item.name || t("library.untitled") })}
                </option>
              ))}
            </select>
          )
        ) : (
          <select
            className="h-10 w-full shrink-0 rounded-md border bg-background px-2 text-sm sm:h-9"
            aria-label={t("styleFiles.blocks")}
            value={mode}
            onChange={(event) => {
              setOutput(null);
              setError(null);
              setMode(event.target.value);
            }}
          >
            <option value="markdown">Markdown · {t("styleFiles.all")}</option>
            <option value="complete">{t("styleFiles.complete")}</option>
            {action.blocks.map((block, index) => (
              <option key={block.id} value={`block:${block.id}`} disabled={!block.hasContent}>
                Markdown · {index + 1}. {block.title || t("blocks.unnamed")}
                {!block.enabled && ` (${t("blocks.disabled")})`}
              </option>
            ))}
          </select>
        )}
        {target && <p className="text-xs text-muted-foreground">{t("styleFiles.backup")}</p>}
        {input?.textOnly && (
          <div className="space-y-1">
            <div className="flex flex-wrap items-center gap-2">
              <Button
                type="button"
                variant="outline"
                size="sm"
                disabled={saving}
                onClick={() => setShowAiSplit(true)}
              >
                <Sparkles className="mr-1.5 size-3.5" />
                {tSplit("distill_split_entry")}
              </Button>
              {splitApplied && originalInput && (
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  disabled={saving}
                  onClick={() => {
                    setInput(originalInput);
                    setSplitApplied(false);
                    setOperationId(createDistillOperationId());
                  }}
                >
                  {tSplit("distill_split_reset_preview")}
                </Button>
              )}
            </div>
            {splitApplied && (
              <p className="text-xs text-primary">{tSplit("distill_split_applied_notice")}</p>
            )}
          </div>
        )}
        {output && (
          <p className="text-xs text-muted-foreground">
            {t("styleFiles.privacy")} {t("styleFiles.editable")}
          </p>
        )}
        {output?.document && availableSamples.length > 0 && (
          <div className="space-y-1 rounded-md border px-3 py-2">
            <div className="flex items-center justify-between gap-2">
              <label
                htmlFor="style-export-include-samples"
                className="text-sm font-medium cursor-pointer"
              >
                {tExchange("styleSamples.include")}
              </label>
              <Switch
                id="style-export-include-samples"
                size="sm"
                checked={includeSamples}
                onCheckedChange={handleIncludeSamplesChange}
              />
            </div>
            {includeSamples && (
              <p className="text-xs text-muted-foreground">{tExchange("styleSamples.hint")}</p>
            )}
          </div>
        )}
        {!error && !input && !output && <Loader2 className="mx-auto size-5 animate-spin" />}
        {output?.markdown != null && (
          <Textarea
            aria-label="Markdown"
            className="min-h-48 max-h-[58dvh] resize-y"
            value={output.markdown}
            onChange={(event) => setOutput({ ...output, markdown: event.target.value, index: "" })}
          />
        )}
        {document && (
          <div className="min-h-20 space-y-3 overflow-y-auto text-sm break-words">
            <div className="flex gap-3">
              {document.cover && (
                <img
                  src={document.cover}
                  alt={t("meta.cover")}
                  className="h-24 w-16 rounded object-cover"
                />
              )}
              <div className="min-w-0">
                <p className="font-medium">{document.name || t("library.untitled")}</p>
                <p className="whitespace-pre-wrap">{document.summary}</p>
                <p className="text-muted-foreground">{document.tags.join(" · ")}</p>
                {document.sourceMeta.map((source, i) => {
                  const line = [source.workTitle, source.author]
                    .filter((part) => part.trim().length > 0)
                    .join(" · ");
                  return line ? <p key={i}>{line}</p> : null;
                })}
              </div>
            </div>
            {document.blocks.map((block, index) => (
              <div key={index} className="space-y-1">
                <h3 className="font-medium">
                  {block.title || t("blocks.unnamed")} {!block.enabled && t("blocks.disabledBadge")}
                </h3>
                {output ? (
                  <Textarea
                    aria-label={block.title || t("blocks.unnamed")}
                    value={block.content}
                    onChange={(event) => {
                      const blocks = document.blocks.slice();
                      blocks[index] = { ...block, content: event.target.value };
                      setOutput({ ...output, document: { ...document, blocks } });
                    }}
                  />
                ) : (
                  <p className="whitespace-pre-wrap">{block.content}</p>
                )}
              </div>
            ))}
            {output && includeSamples && availableSamples.length > 0 && (
              <div className="space-y-2.5 border-t pt-3">
                <h3 className="font-medium">
                  {tExchange("styleSamples.sectionTitle", {
                    count: document.samples?.length ?? 0,
                  })}
                </h3>
                {availableSamples.map((raw, index) => {
                  const checked = selectedSampleIds.has(raw.id);
                  const edited = editedSamples[raw.id];
                  const sampleTitle = edited?.title ?? raw.title;
                  const sampleText = edited?.text ?? raw.text;
                  return (
                    <div key={raw.id} className="space-y-1.5 rounded-md border p-2.5">
                      <label className="flex items-center gap-2 cursor-pointer">
                        <Checkbox
                          checked={checked}
                          onCheckedChange={(value) => handleToggleSample(raw.id, value === true)}
                        />
                        <span className="min-w-0 flex-1 truncate font-medium">
                          {index + 1}. {sampleTitle || t("library.untitled")}
                        </span>
                        {raw.isDefault && (
                          <Badge variant="secondary" className="text-[11px]">
                            {tExchange("styleSamples.defaultBadge")}
                          </Badge>
                        )}
                      </label>
                      {checked && (
                        <div className="space-y-1.5 pt-1">
                          <Input
                            aria-label={tExchange("styleSamples.titlePlaceholder")}
                            placeholder={tExchange("styleSamples.titlePlaceholder")}
                            value={sampleTitle}
                            onChange={(event) =>
                              handleEditSample(raw.id, event.target.value, sampleText)
                            }
                          />
                          <Textarea
                            aria-label={sampleTitle || t("library.untitled")}
                            rows={4}
                            value={sampleText}
                            onChange={(event) =>
                              handleEditSample(raw.id, sampleTitle, event.target.value)
                            }
                          />
                        </div>
                      )}
                    </div>
                  );
                })}
              </div>
            )}
            {!output && importedSamples.length > 0 && (
              <div className="space-y-2 border-t pt-3">
                <h3 className="font-medium">
                  {tExchange("styleSamples.sectionTitle", { count: importedSamples.length })}
                </h3>
                {target && (
                  <p className="text-xs text-muted-foreground">
                    {tExchange("styleSamples.appendNote")}
                  </p>
                )}
                <ul className="space-y-1.5">
                  {importedSamples.map((sample, index) => (
                    <li key={index} className="space-y-0.5 rounded-md border bg-muted/20 px-2.5 py-2">
                      <div className="flex items-center gap-1.5 font-medium">
                        <span className="truncate">
                          {index + 1}. {sample.title || t("library.untitled")}
                        </span>
                        {sample.isDefault && (
                          <Badge variant="secondary" className="text-[11px]">
                            {tExchange("styleSamples.defaultBadge")}
                          </Badge>
                        )}
                      </div>
                      <p className="line-clamp-2 whitespace-pre-wrap text-xs text-muted-foreground">
                        {sample.text}
                      </p>
                    </li>
                  ))}
                </ul>
              </div>
            )}
          </div>
        )}
        {hasBlankSample && (
          <p role="alert" className="text-sm text-destructive">
            {tExchange("styleSamples.emptyTextError")}
          </p>
        )}
        {error && (
          <p role="alert" className="text-sm text-destructive">
            {error}
          </p>
        )}
        </div>
      </DistillSideSheet>
      {showAiSplit && input?.textOnly && (
        <TextSplitDialog
          text={splitSourceText}
          onDone={(parts) => {
            const nextBlocks = parts.map((part) => ({
              title: part.title || t("styleFiles.unassigned"),
              content: part.text,
              key: part.key,
              enabled: true,
              formatOverride: null,
            }));
            setInput({
              ...input,
              document: {
                ...input.document,
                blocks: nextBlocks,
              },
            });
            setSplitApplied(true);
            setOperationId(createDistillOperationId());
            setError(null);
            setShowAiSplit(false);
          }}
          onDismiss={() => setShowAiSplit(false)}
        />
      )}
    </>
  );
}
