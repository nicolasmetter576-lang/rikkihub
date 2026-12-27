import * as React from "react";
import { useQueryClient } from "@tanstack/react-query";
import { Loader2 } from "lucide-react";
import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import { Dialog, DialogFooter, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { Textarea } from "~/components/ui/textarea";
import api, { ApiError } from "~/services/api";
import { SettingsDialogContent } from "@overlay/components/settings/settings-ui";
import { createDistillOperationId, triggerBlobDownload } from "@overlay/lib/distill";
import { DISTILL_QUERY_KEYS } from "@overlay/lib/distill-state";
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

const MAX_STYLE_FILE_BYTES = 20 * 1024 * 1024;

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
  const queryClient = useQueryClient();
  const [mode, setMode] = React.useState("markdown");
  const [target, setTarget] = React.useState<DistillStyleSummary | null>(null);
  const [input, setInput] = React.useState<StyleImport | null>(null);
  const [output, setOutput] = React.useState<StyleExport | null>(null);
  const [error, setError] = React.useState<string | null>(null);
  const [saving, setSaving] = React.useState(false);
  const [operationId, setOperationId] = React.useState(createDistillOperationId);
  const importing = action instanceof File;
  const document = input?.document ?? output?.document;
  const errorText = React.useCallback((reason: unknown) => {
    switch (reason instanceof ApiError ? reason.errorCode : "") {
      case "style_file_newer": return t("styleFiles.newer");
      case "style_file_empty": return t("styleFiles.empty");
      case "style_file_stale": return t("styleFiles.stale");
      case "style_file_invalid": return t("styleFiles.invalid");
      default: return t("common.loadFailed");
    }
  }, [t]);

  React.useEffect(() => {
    const controller = new AbortController();
    const options = { signal: controller.signal, retry: 0, timeout: false } as const;
    setError(null);
    async function preview() {
      try {
        if (action instanceof File) {
          setInput(null);
          if (action.size > MAX_STYLE_FILE_BYTES) {
            if (!controller.signal.aborted) setError(t("styleFiles.invalid"));
            return;
          }
          const bytes = await action.arrayBuffer();
          let text: string;
          try {
            text = new TextDecoder("utf-8", { fatal: true }).decode(bytes);
          } catch {
            if (!controller.signal.aborted) setError(t("styleFiles.invalid"));
            return;
          }
          const file = await api.post<StyleImport>("distill/files/preview", {
            fileName: action.name, text, unassigned: t("styleFiles.unassigned"),
          }, options);
          if (!controller.signal.aborted) setInput(file);
        } else {
          const query = new URLSearchParams({ format: mode === "complete" ? "complete" : "markdown" });
          if (mode.startsWith("block:")) query.set("blockId", mode.slice(6));
          const file = await api.get<StyleExport>(
            `distill/styles/${encodeURIComponent(action.id)}/file?${query}`,
            { ...options, cache: "no-store" },
          );
          if (!controller.signal.aborted) setOutput(file);
        }
      } catch (reason) {
        if (!controller.signal.aborted) setError(errorText(reason));
      }
    }
    void preview();
    return () => controller.abort();
  }, [action, mode, errorText, t]);

  async function submit() {
    if (output) {
      const blob = output.markdown != null
        ? new Blob([output.markdown, output.index ?? ""], { type: "text/markdown;charset=utf-8" })
        : new Blob([JSON.stringify(output.document)], { type: "application/json" });
      triggerBlobDownload(blob, output.fileName);
      return;
    }
    if (!input || saving) return;
    setSaving(true);
    setError(null);
    try {
      const { styleId } = await api.post<{ styleId: string }>("distill/files/import", {
        operationId, preview: input, targetId: target?.id, baseRevision: target?.revision,
      }, { retry: 0, timeout: false });
      queryClient.removeQueries({ queryKey: DISTILL_QUERY_KEYS.style(styleId), exact: true });
      queryClient.removeQueries({ queryKey: DISTILL_QUERY_KEYS.versions(styleId), exact: true });
      onImported(styleId);
    } catch (reason) {
      setError(reason instanceof ApiError ? errorText(reason) : t("meta.saveFailed"));
    } finally {
      setSaving(false);
    }
  }

  return (
    <Dialog open onOpenChange={(open) => { if (!open && !saving) onClose(); }}>
      <SettingsDialogContent className="sm:max-w-xl">
        <DialogHeader>
          <DialogTitle>{t(importing ? "styleFiles.import" : "styleFiles.export")}</DialogTitle>
        </DialogHeader>
        {action instanceof File ? (
          input && (
            <select
              className="h-9 w-full shrink-0 rounded-md border bg-background px-2 text-sm"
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
            className="h-9 w-full shrink-0 rounded-md border bg-background px-2 text-sm"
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
        {output && (
          <p className="text-xs text-muted-foreground">
            {t("styleFiles.privacy")} {t("styleFiles.editable")}
          </p>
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
              {document.cover && <img src={document.cover} alt={t("meta.cover")} className="h-24 w-16 rounded object-cover" />}
              <div className="min-w-0">
                <p className="font-medium">{document.name || t("library.untitled")}</p>
                <p className="whitespace-pre-wrap">{document.summary}</p>
                <p className="text-muted-foreground">{document.tags.join(" · ")}</p>
                {document.sourceMeta.map((source, i) => {
                  const line = [source.workTitle, source.author].filter((part) => part.trim().length > 0).join(" · ");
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
                ) : <p className="whitespace-pre-wrap">{block.content}</p>}
              </div>
            ))}
          </div>
        )}
        {error && <p role="alert" className="text-sm text-destructive">{error}</p>}
        <DialogFooter>
          <Button variant="outline" disabled={saving} onClick={onClose}>{t("common.cancel")}</Button>
          <Button disabled={saving || (!input && !output) || output?.markdown?.trim() === ""} onClick={() => void submit()}>
            {saving && <Loader2 className="size-4 animate-spin" />}
            {t(importing ? "styleFiles.import" : "styleFiles.download")}
          </Button>
        </DialogFooter>
      </SettingsDialogContent>
    </Dialog>
  );
}
