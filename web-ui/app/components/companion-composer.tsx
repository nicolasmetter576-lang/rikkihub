import * as React from "react";
import { ArrowUp, FileText, ImagePlus, LoaderCircle, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { cliCompactInput } from "~/lib/cli";
import { formatBytes } from "@overlay/lib/storage-utils";
import { QuickMessageButton } from "~/components/input/quick-message-button";
import { Button } from "~/components/ui/button";
import {
  companionImageLimit, companionTextLimit, type CompanionController, type CompanionSnapshot,
} from "~/hooks/use-companion";

interface MaterialDocument {
  name: string;
  size: number;
  block: string;
}

export interface CompanionDraft {
  material: boolean;
  text: string;
  instructions: string;
  images: File[];
  documents: MaterialDocument[];
  recipient?: { identity: string; role: string };
  reading?: boolean;
  problem?: string;
}

export const emptyDraft: CompanionDraft = { material: false, text: "", instructions: "", images: [], documents: [] };

const textExtensions = [
  ".txt", ".md", ".markdown", ".mdx", ".rst", ".csv", ".tsv", ".json", ".jsonl", ".xml", ".yaml",
  ".yml", ".log", ".ini", ".toml", ".html", ".htm", ".css", ".js", ".ts", ".jsx", ".tsx", ".sql",
  ".py", ".kt", ".kts", ".java", ".c", ".cpp", ".h", ".go", ".rs", ".sh", ".tex", ".srt", ".vtt",
];

export function CompanionComposer({ c, assistantId, data, draft, update, onSent }: {
  assistantId?: string;
  c: CompanionController;
  data: CompanionSnapshot;
  draft: CompanionDraft;
  update: (draft: CompanionDraft, expected?: CompanionDraft) => void;
  onSent: () => void;
}) {
  const { t } = useTranslation("page");
  const textInput = React.useRef<HTMLTextAreaElement>(null);
  const imageInput = React.useRef<HTMLInputElement>(null);
  const documentInput = React.useRef<HTMLInputElement>(null);
  const picker = React.useRef<string | null>(null);

  const { material, images, documents, reading, problem } = draft;
  const documentText = React.useMemo(() => documents.map((doc) => doc.block).join("\n\n"), [documents]);
  const text = React.useMemo(() => material
    ? [draft.instructions, draft.text, documentText].filter((value) => value.trim()).join("\n\n")
    : draft.text, [material, draft.text, draft.instructions, documentText]);
  const compact = !material && data.compactControl && data.canCompress ? cliCompactInput(text) : null;
  const byteLength = React.useMemo(() => new TextEncoder().encode(text).length, [text]);
  const imageBytes = images.reduce((total, file) => total + file.size, 0);
  const attachments = documents.length + images.length;
  const materialOnly = !!(attachments || draft.instructions.trim());
  const changed = draft.recipient && draft.recipient.identity !== data.identity;
  const busy = c.busy || reading;
  const warning = byteLength > companionTextLimit ? t("companion.textLimit")
    : images.length && !data.acceptsImages ? t("companion.imagesUnavailable") : undefined;
  const canSend = !busy && !c.error && !changed && !warning && !!data.model && !!(text.trim() || images.length);
  const recipient = { identity: data.identity, role: data.model ? `${c.role} · ${data.model}` : c.role };

  function change(patch: Partial<CompanionDraft>) {
    const next = { ...draft, ...patch, reading: false, problem: undefined };
    const hasContent = next.text || next.instructions || next.images.length || next.documents.length;
    next.recipient = hasContent ? next.recipient ?? recipient : undefined;
    update(next);
  }

  function selectFiles(input: HTMLInputElement | null) {
    picker.current = data.identity;
    input?.click();
  }

  function selectedFiles(input: HTMLInputElement) {
    const files = Array.from(input.files ?? []);
    input.value = "";
    if (busy) return [];
    if (picker.current !== data.identity) {
      update({ ...draft, problem: t("companion.changed") });
      return [];
    }
    return files;
  }

  async function addDocuments(files: File[]) {
    if (!files.length) return;
    // The panel can remount mid-read. Only this pending draft may receive the result.
    const pending = { ...draft, recipient: draft.recipient ?? recipient, reading: true, problem: undefined };
    update(pending);
    const fail = (problem: string) => update({ ...draft, problem }, pending);
    const decoder = new TextDecoder("utf-8", { fatal: true });
    const encoder = new TextEncoder();
    let size = material || draft.text.trim() ? byteLength : 0;
    const added: MaterialDocument[] = [];
    let name = "";
    try {
      for (const file of files) {
        name = file.name.split(/[\\/]/).pop()!.replace(/[\r\n]/g, " ");
        if (!file.size || !(file.type.startsWith("text/") ||
          textExtensions.some((extension) => name.toLowerCase().endsWith(extension)))) {
          return fail(t("companion.invalidDocument", { name }));
        }
        if (file.size > companionTextLimit) {
          return fail(t("companion.textLimit"));
        }
        const bytes = new Uint8Array(await file.arrayBuffer());
        const content = decoder.decode(bytes);
        if (!content.trim() || content.includes("\uFFFD") ||
          bytes.some((code) => code < 32 && code !== 9 && code !== 10 && code !== 13)) {
          return fail(t("companion.invalidDocument", { name }));
        }
        const block = `${name}\n${content}`;
        size += (size ? 2 : 0) + encoder.encode(block).length;
        if (size > companionTextLimit) {
          return fail(t("companion.textLimit"));
        }
        added.push({ name, size: file.size, block });
      }
      update({ ...pending, reading: false, material: true, documents: [...documents, ...added] }, pending);
    } catch {
      fail(t("companion.invalidDocument", { name }));
    }
  }

  async function send(continueAfter = false) {
    if (!canSend) return;
    if (compact === "" || continueAfter) {
      if (!await c.submit({ action: "compress" })) return;
      if (continueAfter && compact && !await c.submit({ action: "message", text: compact })) {
        update({ ...draft, text: compact }, draft);
        return;
      }
    } else {
      const accepted = material ? await c.submit({ action: "material", text }, images)
        : await c.submit({ action: "message", text });
      if (!accepted) return;
    }
    update({ ...emptyDraft, material }, draft);
    onSent();
  }

  return (
    <form className="max-h-[55%] shrink-0 space-y-2 overflow-y-auto overscroll-contain border-t p-3"
      onSubmit={(event) => { event.preventDefault(); void send(); }}>
      <div className="flex items-center gap-1">
        <div role="group" aria-label={t("companion.delivery")} className="flex shrink-0 gap-1 rounded-md bg-muted p-0.5">
          {([false, true] as const).map((mode) => (
            <Button type="button" key={String(mode)} size="sm" className="h-7 px-2 text-xs"
              variant={mode === material ? "default" : "ghost"} aria-pressed={mode === material}
              disabled={busy || (!mode && materialOnly)} onClick={() => change({ material: mode })}>
              {t(mode ? "companion.material" : "companion.chat")}
            </Button>
          ))}
        </div>
        <QuickMessageButton key={`${data.identity}:${assistantId}`} assistantId={assistantId} disabled={busy || changed} value={draft.text}
          inputRef={textInput} onChange={text => change({ text })} />
        <span className="ml-auto min-w-0 text-right text-xs text-muted-foreground">
          {t(material ? "companion.materialPrivacy" : "companion.private")}
        </span>
      </div>
      {changed && <div className="rounded-md border border-amber-500/40 bg-amber-500/10 p-2 text-xs">
        <p role="status">{t("companion.draftChanged", { role: draft.recipient?.role })}</p>
        <div className="mt-1 flex flex-wrap gap-1">
          <Button type="button" size="sm" variant="outline" className="max-w-full" disabled={busy || c.error || !data.model}
            onClick={() => change({ recipient })}>
            <span className="truncate" title={recipient.role}>{t("companion.keepDraft", { role: recipient.role })}</span>
          </Button>
          <Button type="button" size="sm" variant="ghost" disabled={busy} onClick={() => {
            if (window.confirm(t("companion.discardDraft"))) update(emptyDraft);
          }}>{t("companion.clearDraft")}</Button>
        </div>
      </div>}
      {attachments > 0 && <div className="max-h-28 space-y-1 overflow-y-auto">
        {[...documents, ...images].map((file, index) => {
          const doc = index < documents.length;
          return <div className="flex min-w-0 items-center gap-2 rounded-md bg-muted px-2 text-xs" key={index}>
            {doc ? <FileText className="size-3.5 shrink-0" /> : <ImagePlus className="size-3.5 shrink-0" />}
            <span className="min-w-0 flex-1 truncate" title={file.name}>{file.name}</span>
            <span className="shrink-0 tabular-nums text-muted-foreground">{formatBytes(file.size)}</span>
            <Button type="button" size="icon-sm" variant="ghost" disabled={busy}
              aria-label={t("companion.removeFile", { name: file.name })} onClick={() => change(doc
                ? { documents: documents.filter((_, i) => i !== index) }
                : { images: images.filter((_, i) => i !== index - documents.length) })}>
              <X className="size-3.5" />
            </Button>
          </div>;
        })}
      </div>}
      {documents.length > 0 && <details className="text-xs text-muted-foreground">
        <summary className="cursor-pointer">{t("companion.documentPreview")}</summary>
        <pre className="mt-1 max-h-32 overflow-auto whitespace-pre-wrap break-all rounded-md bg-muted p-2">
          {documentText.slice(0, 800)}
        </pre>
      </details>}
      <textarea ref={textInput} rows={2} className="block max-h-40 w-full resize-y rounded-lg border bg-background p-2 text-sm"
        value={draft.text} placeholder={t(material ? "companion.materialPlaceholder" : "companion.placeholder", { role: c.role })}
        disabled={busy} onChange={(event) => change({ text: event.target.value })}
        onKeyDown={(event) => {
          if (event.key === "Enter" && !event.shiftKey && !event.nativeEvent.isComposing && !material) {
            event.preventDefault();
            void send();
          }
        }} />
      {material && <>
        <textarea rows={1} className="block max-h-24 w-full resize-y rounded-lg border bg-background p-2 text-sm"
          value={draft.instructions} placeholder={t("companion.instructions")} disabled={busy}
          onChange={(event) => change({ instructions: event.target.value })} />
        <p className="text-xs text-muted-foreground">
          {t("companion.documentLimit", { size: formatBytes(byteLength) })}
          {materialOnly && ` ${t("companion.materialOnly")}`}
        </p>
      </>}
      {compact !== null && <div className="flex flex-wrap items-center gap-1 text-xs text-muted-foreground">
        <span>{t(data.agy ? "companion.temporarySummary" : "companion.compress")}</span>
        {compact && <>
          <Button type="button" size="xs" disabled={!canSend} onClick={() => void send(true)}>
            {t("input:chat.cli_continue")}
          </Button>
          <Button type="button" variant="outline" size="xs" disabled={!canSend} onClick={() => void send()}>
            {t("input:chat.cli_text")}
          </Button>
        </>}
      </div>}
      {(warning || problem) && <p role="alert" className="break-words text-xs text-destructive">{warning || problem}</p>}
      <div className="flex items-center gap-2">
        <input type="file" multiple className="hidden" accept={["text/*", ...textExtensions].join(",")}
          ref={documentInput} onChange={(event) => void addDocuments(selectedFiles(event.currentTarget))} />
        <input type="file" multiple className="hidden" accept="image/*" ref={imageInput} onChange={(event) => {
          const files = selectedFiles(event.currentTarget);
          if (!files.length) return;
          if (images.length + files.length > 8 || files.some((file) => !file.type.startsWith("image/") || !file.size) ||
            files.reduce((total, file) => total + file.size, imageBytes) > companionImageLimit) {
            update({ ...draft, problem: t("companion.imagesUnavailable") });
          } else change({ material: true, images: [...images, ...files] });
        }} />
        <Button type="button" size={c.materialTarget === data.identity ? "sm" : "icon-sm"}
          variant={c.materialTarget === data.identity ? "default" : "outline"} disabled={busy}
          title={t("companion.document")} aria-label={t("companion.document")} onClick={() => {
            c.setMaterialTarget(undefined);
            selectFiles(documentInput.current);
          }}>
          {reading ? <LoaderCircle className="size-4 animate-spin" /> : <FileText className="size-4" />}
          {c.materialTarget === data.identity && t("companion.document")}
        </Button>
        <Button type="button" size="icon-sm" variant="outline" onClick={() => selectFiles(imageInput.current)}
          disabled={busy || !data.acceptsImages} title={t("companion.image")} aria-label={t("companion.image")}>
          <ImagePlus className="size-4" />
        </Button>
        <span className="min-w-0 flex-1 text-xs text-muted-foreground">
          {!data.acceptsImages ? t("companion.textOnly") : material ? t("companion.imageLimit", {
            count: images.length, size: formatBytes(imageBytes),
          }) : t("companion.attachmentMode")}
        </span>
        <Button size="sm" type="submit" disabled={!canSend}>
          <ArrowUp className="size-4" />{t(material ? "companion.deliver" : "companion.send")}
        </Button>
      </div>
    </form>
  );
}
