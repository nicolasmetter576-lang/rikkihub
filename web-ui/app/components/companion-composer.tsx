import * as React from "react";
import { v4 as uuidv4 } from "uuid";
import { ArrowUp, FileText, ImagePlus, LoaderCircle, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { useSettingsStore } from "~/stores";
import { sendOnEnterSetting, useSubmitKey } from "~/hooks/use-submit-key";
import { cliCompactInput } from "~/lib/cli";
import { formatBytes } from "@overlay/lib/storage-utils";
import { workspaceApi, workspaceFileUrl } from "@overlay/lib/workspace";
import type { WorkspaceFileEntry } from "@overlay/types/workspace";
import { QuickMessageButton } from "~/components/input/quick-message-button";
import { Button } from "~/components/ui/button";
import {
  type CompanionController, type CompanionSnapshot,
} from "~/hooks/use-companion";

interface MaterialDocument {
  name: string;
  size: number;
  block: string;
}

interface DraftBody {
  material: boolean;
  text: string;
  instructions: string;
  images: File[];
  documents: MaterialDocument[];
  rejected?: { name: string; reason: string; image?: boolean }[];
  recipient?: { identity: string; role: string };
  reading?: boolean;
  operationId?: string;
  selection?: [number, number];
  instructionsSelection?: [number, number];
  scrollTop?: number;
  instructionsScrollTop?: number;
  problem?: string;
}

export interface CompanionDraft extends DraftBody {
  sending?: DraftBody;
  saved?: DraftBody[];
}

export type UpdateCompanionDraft = (
  value: CompanionDraft | ((current: CompanionDraft) => CompanionDraft), expected?: CompanionDraft,
) => void;

export const emptyDraft: CompanionDraft = { material: false, text: "", instructions: "", images: [], documents: [] };

export function hasDraftBody(draft: DraftBody) {
  return !!(draft.text || draft.instructions || draft.images.length || draft.documents.length || draft.rejected?.length);
}

export function companionDraftSnapshot({ saved, sending, ...body }: CompanionDraft): DraftBody {
  return body;
}

// An acknowledged request owns only its frozen copy. Unsent attachments, failed batches and
// a new draft stay separate, even if their text or recipient happens to be identical.
export function finishCompanionSend(current: CompanionDraft, sent: DraftBody, remaining?: DraftBody): CompanionDraft {
  if (current.sending !== sent) return current;
  const { sending, ...next } = current;
  if (!remaining || !hasDraftBody(remaining)) return next;
  if (!hasDraftBody(next)) return { ...remaining, saved: next.saved };
  return { ...next, saved: [remaining, ...next.saved ?? []] };
}

export function recoverCompanionDraft(current: CompanionDraft, index: number): CompanionDraft {
  const chosen = current.saved?.[index];
  if (!chosen || current.sending || current.reading) return current;
  const saved = current.saved!.filter((_, i) => i !== index);
  if (hasDraftBody(current)) saved.unshift(companionDraftSnapshot(current));
  return { ...chosen, saved };
}

export function restoreCompanionDrafts(loaded: Record<string, CompanionDraft>, current: Record<string, CompanionDraft>) {
  const result = { ...current };
  // Older builds stored a material draft at the recipient's chat key. Prefer a newer,
  // explicitly keyed draft and keep both if the user already started a replacement.
  const entries = Object.entries(loaded).sort(([a], [b]) => b.split("/").length - a.split("/").length);
  for (const [key, value] of entries) {
    const base = key.replace(/\/material$/, "");
    const owner = !base.includes("/") && value.recipient?.identity.startsWith(base + "/") ? value.recipient.identity : base;
    const target = value.material ? owner + "/material" : owner;
    if (target !== key) result[key] ??= emptyDraft;
    const { sending, ...draft } = value;
    const saved = [...(sending ? [sending] : []), ...draft.saved ?? []];
    const active = result[target];
    if (active && (hasDraftBody(active) || active.sending || active.saved?.length)) {
      if (hasDraftBody(draft)) saved.unshift(companionDraftSnapshot(draft));
      result[target] = { ...active, saved: [...active.saved ?? [], ...saved] };
    } else result[target] = { ...draft, reading: false, saved };
  }
  return result;
}

export function CompanionComposer({ c, assistantId, data, draft, chatDraft, update, onSent, switchDraft }: {
  switchDraft?: (material: boolean) => void;
  chatDraft?: CompanionDraft;
  assistantId?: string;
  c: CompanionController;
  data: CompanionSnapshot;
  draft: CompanionDraft;
  update: UpdateCompanionDraft;
  onSent: () => void;
}) {
  const { t } = useTranslation("page");
  const sendOnEnter = useSettingsStore(state => sendOnEnterSetting(state.settings));
  const submitKey = useSubmitKey(() => void send(), sendOnEnter);
  const textInput = React.useRef<HTMLTextAreaElement>(null);
  const instructionsInput = React.useRef<HTMLTextAreaElement>(null);
  const imageInput = React.useRef<HTMLInputElement>(null);
  const documentInput = React.useRef<HTMLInputElement>(null);
  const attachmentNote = React.useId();
  const picker = React.useRef<string | null>(null);
  const replacing = React.useRef<number | undefined>(undefined);
  const [directory, selectDirectory] = React.useState<string>();
  const [filter, setFilter] = React.useState("");
  const [loadFailed, setLoadFailed] = React.useState(false);
  const [retryDirectory, setRetryDirectory] = React.useState(0);
  const list = React.useRef<HTMLElement>(null);
  const folders = React.useRef(new Map<string, { filter: string; offset: number }>());
  function setDirectory(next?: string) {
    if (directory !== undefined) folders.current.set(directory, { filter, offset: list.current?.scrollTop ?? 0 });
    if (next === directory) return;
    setLoadFailed(false);
    setEntries(undefined);
    setFilter(next === undefined ? "" : folders.current.get(next)?.filter ?? "");
    selectDirectory(next);
  }
  const [entries, setEntries] = React.useState<WorkspaceFileEntry[]>();
  const [chosen, setChosen] = React.useState<WorkspaceFileEntry[]>([]);
  const [reviewing, setReviewing] = React.useState(false);
  const [preview, setPreview] = React.useState<MaterialDocument>();
  const matches = entries?.filter(entry => entry.name.toLowerCase().includes(filter.toLowerCase()));
  const root = data.workspaceRoot ?? "";
  React.useEffect(() => {
    if (!data.workspaceId || directory === undefined) return;
    let active = true;
    setLoadFailed(false);
    setEntries(undefined);
    workspaceApi.listFiles(data.workspaceId, "FILES", directory, { noWake: true })
      .then(page => { if (active) setEntries(page.entries); })
      .catch(() => { if (active) setLoadFailed(true); });
    return () => { active = false; };
  }, [directory, data.workspaceId, retryDirectory]);
  React.useLayoutEffect(() => {
    if (entries && directory !== undefined && list.current) list.current.scrollTop = folders.current.get(directory)?.offset ?? 0;
  }, [entries, directory]);

  const { material, images, documents, reading, problem, rejected = [] } = draft;
  const documentText = React.useMemo(() => documents.map((doc) => doc.block).join("\n\n"), [documents]);
  const text = React.useMemo(() => material
    ? [draft.instructions, draft.text, documentText].filter((value) => value.trim()).join("\n\n")
    : draft.text, [material, draft.text, draft.instructions, documentText]);
  const compact = !material && data.compactControl && data.canCompress ? cliCompactInput(text) : null;
  const byteLength = React.useMemo(() => new TextEncoder().encode(text).length, [text]);
  const imageBytes = images.reduce((total, file) => total + file.size, 0);
  const attachments = documents.length + images.length;
  const materialOnly = !!(attachments || rejected.length || draft.instructions.trim());
  const changed = draft.recipient && draft.recipient.identity !== (data.draftOwner ?? data.identity);
  const busy = c.busy || !!draft.sending || reading;
  const warning = images.length && !data.acceptsImages ? t("companion.imagesUnavailable") : undefined;
  const validImages = data.acceptsImages ? images : [];
  const heldImages = data.acceptsImages ? [] : images;
  const canSend = !busy && !c.error && !changed && !!data.model && !!(text.trim() || validImages.length);
  const recipient = { identity: data.draftOwner ?? data.identity, role: data.model ? `${c.role} · ${data.model}` : c.role };
  const chatText = chatDraft?.text ?? "";

  React.useLayoutEffect(() => {
    const restore = (area: HTMLTextAreaElement | null, selection?: [number, number], scrollTop = 0) => {
      if (!area || document.activeElement === area) return;
      if (selection) area.setSelectionRange(...selection);
      area.scrollTop = scrollTop;
    };
    restore(textInput.current, draft.selection, draft.scrollTop);
    restore(instructionsInput.current, draft.instructionsSelection, draft.instructionsScrollTop);
  }, [material, data.draftOwner, draft.selection, draft.instructionsSelection, draft.scrollTop, draft.instructionsScrollTop]);

  function change(patch: Partial<CompanionDraft>) {
    const next = { ...draft, ...patch, operationId: uuidv4(), reading: false, problem: undefined };
    const hasContent = next.text || next.instructions || next.images.length || next.documents.length || next.rejected?.length;
    next.recipient = hasContent ? next.recipient ?? recipient : undefined;
    update(next);
  }

  function selectFiles(input: HTMLInputElement | null, index?: number) {
    replacing.current = index;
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
    const failures = rejected.filter((_, index) => index !== replacing.current);
    const added: MaterialDocument[] = [];
    const decoder = new TextDecoder("utf-8", { fatal: true });
    for (const file of files) {
      const name = file.name.split(/[\\/]/).pop()!.replace(/[\r\n]/g, " ");
      try {
        const content = decoder.decode(await file.arrayBuffer());
        if (content.trim() && !content.includes("\0")) {
          added.push({ name, size: file.size, block: `${name}\n${content}` });
          continue;
        }
      } catch (error) {
        if (error instanceof DOMException) {
          failures.push({ name, reason: t("companion.missingDocument", { name }) });
          continue;
        }
      }
      failures.push({ name, reason: t(file.size ? "companion.invalidDocument" : "companion.emptyDocument", { name }) });
    }
    update({ ...pending, operationId: uuidv4(), reading: false, material: true, documents: [...documents, ...added], rejected: failures }, pending);
  }

  async function attachSelected() {
    if (!data.workspaceId || !chosen.length || busy) return;
    const pending = { ...draft, reading: true, recipient: draft.recipient ?? recipient };
    update(pending);
    const next = { ...pending, operationId: uuidv4(), rejected: [...rejected], reading: false, material: true,
      documents: [...documents], images: [...images] };
    setDirectory(undefined);
    setChosen([]);
    setReviewing(false);
    for (const entry of chosen) {
      try {
        const response = await fetch(workspaceFileUrl(data.workspaceId, "FILES", entry.path));
        if (!response.ok) throw new Error();
        const blob = await response.blob();
        if (!blob.size) {
          next.rejected.push({ name: entry.path, reason: t("companion.emptyDocument", { name: entry.path }) });
        } else if (blob.type.startsWith("image/")) {
          next.images.push(new File([blob], entry.name, { type: blob.type }));
        } else {
          const body = new TextDecoder("utf-8", { fatal: true }).decode(await blob.arrayBuffer());
          if (!body.trim() || body.includes("\0")) throw new TypeError();
          next.documents.push({ name: entry.path, size: blob.size, block: entry.path + "\n" + body });
        }
      } catch (error) {
        next.rejected.push({ name: entry.path, reason: t(error instanceof TypeError ? "companion.invalidDocument" : "companion.missingDocument", { name: entry.path }) });
      }
    }
    update(next, pending);
  }

  async function send(continueAfter = false) {
    if (!canSend) return;
    const sent = { ...companionDraftSnapshot(draft), recipient, operationId: draft.operationId ?? uuidv4() };
    update({ ...emptyDraft, material, saved: draft.saved, sending: sent }, draft);
    let remaining: DraftBody | undefined = sent;
    try {
      if (compact === "" || continueAfter) {
        if (!await c.submit({ action: "compress" })) return;
        if (continueAfter && compact) {
          remaining = { ...sent, text: compact, selection: undefined };
          if (!await c.submit({ action: "message", text: compact, operationId: sent.operationId })) return;
        }
      } else {
        const accepted = material ? await c.submit({ action: "material", text, operationId: sent.operationId }, validImages)
          : await c.submit({ action: "message", text, operationId: sent.operationId });
        if (!accepted) return;
      }
      remaining = rejected.length || heldImages.length
        ? { ...emptyDraft, material, images: heldImages, rejected, recipient } : undefined;
      onSent();
    } finally {
      update(current => finishCompanionSend(current, sent, remaining));
    }
  }

  return (
    <form className="flex min-h-0 max-h-[60%] shrink-0 flex-col gap-2 border-t px-3 py-2"
      onSubmit={(event) => { event.preventDefault(); void send(); }}>
      <div className="min-h-0 space-y-2 overflow-y-auto overscroll-contain">
      <div className="flex items-center gap-1">
        <div role="group" aria-label={t("companion.delivery")} className="flex shrink-0 gap-1 rounded-md bg-muted p-0.5">
          {([false, true] as const).map((mode) => (
            <Button type="button" key={String(mode)} size="sm" className="h-7 px-2 text-xs"
              variant={mode === material ? "default" : "ghost"} aria-pressed={mode === material}
              disabled={reading || (!switchDraft && (busy || !mode && materialOnly))} onClick={() => switchDraft ? switchDraft(mode) : change({ material: mode })}>
              {t(mode ? "companion.material" : "companion.chat")}
            </Button>
          ))}
        </div>
        <QuickMessageButton key={`${data.identity}:${assistantId}`} assistantId={assistantId} disabled={reading || changed} value={draft.text}
          inputRef={textInput} onChange={text => change({ text })} />
        <span className="ml-auto min-w-0 text-right text-xs text-muted-foreground">
          {t(material ? "companion.materialPrivacy" : "companion.private")}
        </span>
      </div>
      {material && switchDraft && chatText.trim() && <div className="flex flex-wrap items-center gap-1 text-xs">
        <span className="text-muted-foreground">{t("companion.chatKept")}</span>
        {draft.text === chatText || draft.text.endsWith("\n\n" + chatText) ? <span role="status">{t("companion.chatIncluded")}</span> :
          <Button type="button" size="xs" variant="outline" disabled={reading} onClick={() => {
            const text = draft.text ? draft.text + "\n\n" + chatText : chatText;
            change({ text, selection: [text.length, text.length] });
          }}>{t("companion.includeChat")}</Button>}
        <Button type="button" size="xs" variant="ghost" onClick={() => switchDraft(false)}>{t("companion.returnChat")}</Button>
      </div>}
      {draft.sending && <p role="status" className="text-xs text-muted-foreground">
        {t("companion.draftingNext", { role: draft.sending.recipient?.role || c.role })}
      </p>}
      {draft.saved?.map((saved, index) => <div key={index} className="rounded-md border p-2 text-xs">
        <p className="truncate">{t("companion.savedBatch", { role: saved.recipient?.role || c.role })}</p>
        <p className="line-clamp-2 break-all">{saved.text || saved.instructions || saved.documents[0]?.name ||
          saved.images[0]?.name || saved.rejected?.[0]?.name}</p>
        <div className="flex flex-wrap gap-1">
          <Button type="button" size="xs" variant="outline" disabled={busy}
            onClick={() => update(recoverCompanionDraft(draft, index))}>
            {t(hasDraftBody(draft) ? "companion.switchBatch" : "companion.restoreBatch")}
          </Button>
          <Button type="button" size="xs" variant="ghost" disabled={busy} onClick={() => {
            if (window.confirm(t("companion.discardDraft"))) update({ ...draft, saved: draft.saved?.filter((_, i) => i !== index) });
          }}>{t("companion.clearDraft")}</Button>
        </div>
      </div>)}
      {changed && <div className="rounded-md border border-amber-500/40 bg-amber-500/10 p-2 text-xs">
        <p role="status">{t("companion.draftChanged", { role: draft.recipient?.role })}</p>
        <div className="mt-1 flex flex-wrap gap-1">
          <Button type="button" size="sm" variant="outline" className="max-w-full" disabled={busy || c.error || !data.model}
            onClick={() => change({ recipient })}>
            <span className="truncate" title={recipient.role}>{t("companion.keepDraft", { role: recipient.role })}</span>
          </Button>
          <Button type="button" size="sm" variant="ghost" disabled={busy} onClick={() => {
            if (window.confirm(t("companion.discardDraft"))) update({ ...emptyDraft, material, saved: draft.saved });
          }}>{t("companion.clearDraft")}</Button>
        </div>
      </div>}
      {directory !== undefined && <section ref={list} className="max-h-60 overflow-y-auto text-sm">
        <div className="sticky top-0 bg-background">
        <div className="flex flex-wrap items-center gap-1">
          <Button type="button" size="xs" variant="ghost" disabled={directory === root}
            aria-label={t("companion.upFolder")} onClick={() => setDirectory(directory.split("/").slice(0, -1).join("/"))}>↑</Button>
          <span className="min-w-0 flex-1 truncate" title={directory}>{directory || t("companion.workspace")}</span>
          <Button type="button" size="xs" variant="ghost" onClick={() => setDirectory(undefined)}>{t("companion.closePicker")}</Button>
          {!!chosen.length && <Button type="button" variant="outline" size="xs" aria-expanded={reviewing}
            onClick={() => {
              setReviewing(!reviewing);
              if (list.current) list.current.scrollTop = 0;
            }}>{t("companion.chosen", { count: chosen.length })}</Button>}
          <Button type="button" size="xs" disabled={!chosen.length || busy} onClick={() => void attachSelected()}>{t("companion.addChosen")}</Button>
        </div>
        <input type="search" className="my-1 w-full rounded border px-2 py-1" aria-label={t("companion.filterFiles")}
          value={filter} placeholder={t("companion.filterFiles")} onKeyDown={(event) => {
            if (event.key === "Enter") event.preventDefault();
          }} onChange={(event) => { setFilter(event.target.value); if (list.current) list.current.scrollTop = 0; }} />
        </div>
        {reviewing && !!chosen.length && <ul className="mb-1 divide-y rounded-md bg-muted px-2 text-xs">
          {chosen.map(file => <li className="flex items-center gap-1" key={file.path}>
            <span className="min-w-0 flex-1 break-all">{file.path}</span>
            <Button type="button" variant="ghost" size="icon-sm" aria-label={t("companion.removeFile", { name: file.path })}
              onClick={() => setChosen(chosen.filter(item => item.path !== file.path))}><X /></Button>
          </li>)}
        </ul>}
        {loadFailed ? <div role="alert">{t("companion.missingDocument", { name: directory || t("companion.workspace") })}
          <Button type="button" size="xs" variant="outline" onClick={() => setRetryDirectory(n => n + 1)}>{t("companion.retryFiles")}</Button></div>
          : !entries ? <LoaderCircle className="size-4 animate-spin" aria-label={t("work.loading")} />
          : !entries.length ? <p role="status">{t("companion.emptyFolder")}</p>
          : !matches?.length && <p role="status">{t("companion.noMatches")}
            <Button type="button" size="xs" variant="link" onClick={() => {
              setFilter("");
              if (list.current) list.current.scrollTop = 0;
            }}>{t("companion.clearFilter")}</Button>
          </p>}
        {matches?.map((entry) => {
          const checked = chosen.some(item => item.path === entry.path);
          return <button key={entry.path} type="button" className="block min-h-9 w-full truncate text-left hover:bg-muted"
            aria-pressed={entry.isDirectory ? undefined : checked} title={entry.path} onClick={() => entry.isDirectory ?
              setDirectory(entry.path) : setChosen(checked ? chosen.filter(item => item.path !== entry.path) : [...chosen, entry])}>
            {entry.isDirectory ? "› " : checked ? "✓ " : "□ "}{entry.name}
          </button>;
        })}
      </section>}
      {rejected.map((file, i) => <div className="flex items-center gap-1 text-xs text-destructive" key={i}>
        <span role="alert" className="min-w-0 flex-1 break-words">{file.reason}</span>
        <Button type="button" size="xs" variant="outline" disabled={busy} onClick={() => selectFiles(file.image ? imageInput.current : documentInput.current, i)}>{t("companion.reselect")}</Button>
        <Button type="button" size="icon-sm" variant="ghost" aria-label={t("companion.removeFile", { name: file.name })} disabled={busy}
          onClick={() => change({ rejected: rejected.filter((_, index) => index !== i) })}><X className="size-3.5" /></Button>
      </div>)}
      {attachments > 0 && <div className="max-h-28 space-y-1 overflow-y-auto">
        {[...documents, ...images].map((file, index) => {
          const doc = documents[index];
          return <div className="flex min-w-0 items-center gap-2 rounded-md bg-muted px-2 text-xs" key={index}>
            {doc ? <button type="button" className="flex min-w-0 flex-1 items-center gap-1.5 text-primary hover:underline"
              aria-expanded={preview === doc} aria-label={t("companion.documentPreview", { name: doc.name })}
              onClick={() => setPreview(preview === doc ? undefined : doc)}>
              <FileText className="size-3.5 shrink-0" />
              <span className="truncate" title={doc.name}>{doc.name}</span>
              <span className="shrink-0">{t(preview === doc ? "companion.collapse" : "companion.previewFile")}</span>
            </button> : <>
              <ImagePlus className="size-3.5 shrink-0" />
              <span className="min-w-0 flex-1 truncate" title={file.name}>{file.name}</span>
            </>}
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
      {preview && documents.includes(preview) && <pre tabIndex={0}
        aria-label={t("companion.documentPreview", { name: preview.name })}
        className="max-h-40 overflow-auto whitespace-pre-wrap break-all rounded-md bg-muted p-2 text-xs">{preview.block}</pre>}
      <textarea ref={textInput} rows={2} className="block max-h-40 w-full resize-y rounded-lg border bg-background p-2 text-sm"
        value={draft.text} placeholder={t(material ? "companion.materialPlaceholder" : "companion.placeholder", { role: c.role })}
        disabled={reading} onChange={(event) => change({ text: event.target.value, selection: [event.target.selectionStart, event.target.selectionEnd] })}
        onScroll={({ currentTarget }) => {
          if (!reading && draft.scrollTop !== currentTarget.scrollTop) update({ ...draft, scrollTop: currentTarget.scrollTop });
        }}
        onSelect={(event) => {
          const { selectionStart: start, selectionEnd: end } = event.currentTarget;
          if (!reading && (draft.selection?.[0] !== start || draft.selection?.[1] !== end)) update({ ...draft, selection: [start, end] });
        }}
        {...(!material && submitKey)} />
      {material && <>
        <textarea ref={instructionsInput} rows={1} className="block max-h-24 w-full resize-y rounded-lg border bg-background p-2 text-sm"
          value={draft.instructions} placeholder={t("companion.instructions")} disabled={reading}
          onChange={({ currentTarget }) => change({ instructions: currentTarget.value,
            instructionsSelection: [currentTarget.selectionStart, currentTarget.selectionEnd] })}
          onScroll={({ currentTarget }) => {
            if (!reading && draft.instructionsScrollTop !== currentTarget.scrollTop) update({ ...draft, instructionsScrollTop: currentTarget.scrollTop });
          }}
          onSelect={({ currentTarget }) => {
            const { selectionStart: start, selectionEnd: end } = currentTarget;
            if (!reading && (draft.instructionsSelection?.[0] !== start || draft.instructionsSelection?.[1] !== end)) {
              update({ ...draft, instructionsSelection: [start, end] });
            }
          }} />
        <p className="text-xs text-muted-foreground">
          {t("companion.documentLimit", { size: formatBytes(byteLength) })}
          {!switchDraft && materialOnly && ` ${t("companion.materialOnly")}`}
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
      </div>
      {c.transfer && <div className="flex shrink-0 items-center gap-2 text-xs">
        <span role="status" className="min-w-0 flex-1">{t("companion.uploadProgress", {
          done: formatBytes(c.transfer.done), total: formatBytes(c.transfer.total),
        })}</span>
        <Button size="sm" type="button" variant="outline" onClick={() => c.transfer?.controller.abort()}>{t("companion.pauseUpload")}</Button>
      </div>}
      <div className="flex shrink-0 flex-wrap items-center gap-1">
        <input type="file" multiple className="hidden" data-testid="companion-documents"
          ref={documentInput} onChange={(event) => void addDocuments(selectedFiles(event.currentTarget))} />
        <input type="file" multiple className="hidden" accept="image/*" ref={imageInput} onChange={(event) => {
          const files = selectedFiles(event.currentTarget);
          if (!files.length) return;
          const good = files.filter((file) => file.type.startsWith("image/") && file.size);
          change({ material: true, images: [...images, ...good], rejected: [...rejected.filter((_, i) => i !== replacing.current), ...files.filter((file) => !good.includes(file))
            .map(file => ({ name: file.name, image: true, reason: file.name + " · " + t("companion.imagesUnavailable") }))] });
        }} />
        {data.workspaceId && <Button type="button" variant="outline" size="xs" disabled={busy} onClick={() => setDirectory(root)}>{t("companion.workspace")}</Button>}
        <Button type="button" size={c.materialTarget === data.identity ? "sm" : "icon-sm"}
          variant={c.materialTarget === data.identity ? "default" : "outline"} disabled={busy}
          title={t("companion.document")} aria-label={t("companion.document")} aria-describedby={attachmentNote} onClick={() => {
            c.setMaterialTarget(undefined);
            selectFiles(documentInput.current);
          }}>
          {reading ? <LoaderCircle className="size-4 animate-spin" /> : <FileText className="size-4" />}
          {c.materialTarget === data.identity && t("companion.document")}
        </Button>
        <Button type="button" size="icon-sm" variant="outline" onClick={() => selectFiles(imageInput.current)}
          disabled={busy || !data.acceptsImages} title={t("companion.image")} aria-label={t("companion.image")} aria-describedby={attachmentNote}>
          <ImagePlus className="size-4" />
        </Button>
        <span id={attachmentNote} className="min-w-0 flex-1 basis-24 text-xs text-muted-foreground">
          {!data.acceptsImages && <span className="block">{t("companion.textOnly")}</span>}
          {!material ? t(draft.text.trim() ? "companion.attachmentKeepChat" : "companion.attachmentMode")
            : data.acceptsImages && t("companion.imageLimit", { count: images.length, size: formatBytes(imageBytes) })}
        </span>
        <Button size="sm" className="ml-auto h-auto min-h-8 max-w-full whitespace-normal break-words px-2" type="submit" disabled={!canSend}>
          <ArrowUp className="size-4 max-sm:hidden" />{t(rejected.length || heldImages.length ? "companion.sendValid" : material ? "companion.deliver" : "companion.send")}
        </Button>
      </div>
    </form>
  );
}
