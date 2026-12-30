import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";

import { resolveFileUrl } from "~/lib/files";
import { isAgyLocalCommand } from "~/lib/cli";
import { sameTarget } from "~/lib/workspace-binding";
import api, { ApiError } from "~/services/api";
import type { HistoryChoice, HistoryRef, MessageNodeDto, UIMessagePart, WorkspaceTarget } from "~/types";
import type { ContextPreview, ContextSection } from "./context-manager";
import { Button } from "./ui/button";
import { DialogDescription, DialogHeader, DialogTitle } from "./ui/dialog";
import { WorkspaceDestination } from "./workspace-send";

function OriginalParts({ parts }: { parts: UIMessagePart[] }) {
  const { t } = useTranslation("input");
  return parts.map((part, index) => {
    switch (part.type) {
      case "text":
        return <p key={index} className="select-text whitespace-pre-wrap wrap-anywhere">{part.text}</p>;
      case "reasoning":
      case "notice":
        return null;
      case "tool":
        return <div key={index} className="pl-2">
          <strong>{part.toolName}</strong>
          <OriginalParts parts={part.output} />
        </div>;
      case "server_tool":
        return <div key={index} className="whitespace-pre-wrap wrap-anywhere">
          <strong>{part.toolName}</strong> {typeof part.output === "string" ? part.output : JSON.stringify(part.output)}
        </div>;
      case "image":
      case "audio":
      case "video":
      case "document":
        return <a key={index} className="block underline wrap-anywhere" href={resolveFileUrl(part.url)}
          target="_blank" rel="noopener noreferrer">
          {part.type === "image" && <img loading="lazy" className="max-h-36" src={resolveFileUrl(part.url)} alt="" />}
          {part.type === "document" ? part.fileName : t(`page:queue_panel.attachment_${part.type}`)}
        </a>;
    }
  });
}

export function HistorySelection({
  path, nodes, target, parts, choice, question, pending, onSubmit, cancel, previous, onCancelSend, changedItem, nextQuestion,
}: {
  path: string;
  nodes: MessageNodeDto[];
  target: WorkspaceTarget;
  parts: UIMessagePart[];
  choice?: HistoryChoice;
  question?: string;
  pending: boolean;
  nextQuestion: boolean;
  onSubmit: (choice: HistoryChoice, destination: WorkspaceTarget) => Promise<void>;
  onCancelSend?: () => Promise<void>;
  changedItem?: boolean;
  cancel: () => void;
  previous?: WorkspaceTarget | null;
}) {
  const { t } = useTranslation("input");
  const [selection, select] = React.useState<HistoryRef[]>(() => choice?.mode === "SELECTED" ? choice.selected : []);
  const [error, setError] = React.useState<string>();
  const [saving, setSaving] = React.useState(false);
  const [onlySelected, setOnlySelected] = React.useState(false);
  const [expanded, setExpanded] = React.useState(new Set<string>());
  const selected = new Set(selection.map(ref => ref.messageId));
  const previewFor = (historySelection: HistoryRef[]) => ({
    queryKey: ["context-preview", path, "history", target, historySelection, question],
    queryFn: ({ signal }: { signal: AbortSignal }) => api.post<ContextPreview>(`${path}/preview`, {
      role: "main", parts: [], expectedWorkspace: target, historySelection,
    }, { signal, cache: "no-store", retry: 0 }),
    enabled: !pending && !changedItem,
    retry: false,
    gcTime: 0,
    staleTime: Infinity,
  });
  // Keep the eligible list available while a changed selection is checked, even if it is rejected.
  const scope = useQuery(previewFor([]));
  const preview = useQuery(previewFor(selection));
  const projection = preview.data ?? scope.data;
  const confirmed = preview.data?.historyPreview;
  const verified = confirmed && sameTarget(confirmed.target, target) &&
    confirmed.selected.length === selection.length &&
    confirmed.selected.every((ref, i) => ref.messageId === selection[i].messageId && ref.nodeId === selection[i].nodeId);
  const sections = new Map<string, ContextSection>();
  for (const section of projection?.sections ?? []) {
    if (section.kind === "history" && section.messageId && section.omitted !== "reference") {
      sections.set(section.messageId, section);
    }
  }
  const excluded = new Set(projection?.policy?.excluded);
  const invalidated = new Set(projection?.policy?.invalidated);
  const current = nodes.map(node => node.messages[node.selectIndex]);
  const skipped = new Set<string>();
  const available = nodes.flatMap((node, index) => {
    const message = current[index];
    if (!projection || !message || message.id === question || message.isSynthetic ||
        message.checkpointMeta?.kind === "clear" || message.cliHistoryStatus === "cancelled" ||
        isAgyLocalCommand(message, current[index + 1])) return [];
    const section = sections.get(message.id);
    const omitted = section?.omitted;
    const reason = excluded.has(message.id) ? "excluded" : invalidated.has(message.id) ? "invalidated"
      : !section ? "unavailable"
      : omitted && omitted !== "retained" && omitted !== "limit" ? omitted
      : message.cliHistoryStatus === "unsent" && omitted !== "retained" ? "pending" : undefined;
    if (reason) {
      skipped.add(reason);
      return [];
    }
    return [{ node, message, index, section }];
  });
  const stale = available.filter(row => selected.has(row.message.id)).length !== selection.length;
  const original = question ? nodes.find(node => node.messages[node.selectIndex]?.id === question) :
    undefined;
  const currentParts = original ? original.messages[original.selectIndex].parts : parts;
  const changed = preview.error instanceof ApiError && preview.error.code === 409;
  const blocked = saving || pending || changedItem || preview.isFetching || !verified || stale || !!preview.error;
  const scopeTarget = scope.data?.historyPreview?.target;
  const currentBlocked = saving || pending || changedItem || !scopeTarget || !sameTarget(scopeTarget, target) || !!scope.error;

  async function confirm(next: HistoryChoice) {
    const destination = next.mode === "SELECTED" ? confirmed?.target : scopeTarget;
    if (!destination || (next.mode === "SELECTED" ? blocked : currentBlocked)) return;
    setSaving(true);
    setError(undefined);
    try {
      await onSubmit(next, destination);
    } catch (failure) {
      setError(failure instanceof ApiError && failure.code === 409
        ? t(failure.errorCode === "CONTEXT_CHANGED" ? "workspace.review" : "workspace.queue_changed")
        : failure instanceof Error ? failure.message : t("workspace.update_failed"));
      void preview.refetch();
    } finally {
      setSaving(false);
    }
  }

  return (
    <>
      <DialogHeader className="items-start gap-1 pr-6">
        <DialogTitle className="text-base">{t("workspace.reconnect")}</DialogTitle>
        <DialogDescription asChild>
          <div className="text-left text-xs">
            <WorkspaceDestination before={previous} target={target} />
            <p>{t("workspace.select_hint")}</p>
            {confirmed?.mayRepeat && <p>{t("workspace.may_repeat")}</p>}
          </div>
        </DialogDescription>
      </DialogHeader>
      {!!currentParts.length && (
        <details className="max-h-[18dvh] overflow-auto text-xs">
          <summary className="cursor-pointer truncate">
            {t("workspace.question")} · {currentParts.find(part => part.type === "text")?.text.slice(0, 90)
              || t("workspace.files", { count: currentParts.length })}
          </summary>
          <OriginalParts parts={currentParts} />
        </details>
      )}
      <div className="flex flex-wrap items-center gap-1 text-xs">
        <Button variant={onlySelected ? "secondary" : "outline"} size="sm" aria-pressed={onlySelected}
          disabled={!selection.length && !onlySelected} onClick={() => setOnlySelected(!onlySelected)}>
          {t(onlySelected ? "workspace.show_all" : "workspace.preview_selected", { count: selection.length })}
        </Button>
        {!!selection.length && <Button variant="ghost" size="sm" disabled={saving} onClick={() => {
          select([]); setOnlySelected(false); setError(undefined);
        }}>{t("workspace.deselect")}</Button>}
        {(pending || preview.isFetching) &&
          <span role="status">{t(pending ? "workspace.wait_preview" : "page:context.loading")}</span>}
      </div>
      <div className="min-h-0 flex-1 divide-y overflow-y-auto overscroll-contain text-sm">
        {available.map(({ node, message, index, section }) => {
          const checked = selected.has(message.id);
          if (onlySelected && !checked) return null;
          const first = message.parts.find(part => part.type === "text");
          const summary = message.isContextCheckpoint;
          const count = message.checkpointMeta?.summarizedCount;
          const title = summary ? t("page:context.groups.checkpoint") :
            t(`page:context.roles.${message.role.toLowerCase()}`, { defaultValue: message.role });
          const show = onlySelected || expanded.has(message.id);
          return (
            <div key={message.id} className="py-1">
              <div className="flex min-w-0 items-center gap-1">
                <label className="flex min-h-9 shrink-0 cursor-pointer items-center gap-2 pr-1 text-xs">
                  <input type="checkbox" checked={checked} disabled={saving} className="size-4 accent-primary"
                    onChange={() => {
                      const next = new Set(selected);
                      if (checked) next.delete(message.id); else next.add(message.id);
                      select(available.filter(item => next.has(item.message.id)).map(item => ({
                        nodeId: item.node.id, messageId: item.message.id,
                      })));
                      if (!next.size) setOnlySelected(false);
                      setError(undefined);
                    }} />
                  {index + 1} · {title}
                  {node.messages.length > 1 && ` · ${node.selectIndex + 1}/${node.messages.length}`}
                </label>
                <button type="button" className="min-h-9 min-w-0 flex-1 truncate text-left text-xs text-muted-foreground"
                  aria-expanded={show} disabled={onlySelected}
                  onClick={() => setExpanded(current => {
                    const next = new Set(current);
                    if (show) next.delete(message.id); else next.add(message.id);
                    return next;
                  })}>
                  {summary && count != null && t("workspace.summarized", { count })}
                  {first?.text.slice(0, 90) || t("workspace.original")}
                </button>
              </div>
              {show && <div className="space-y-1 px-1 py-1">
                {section?.text && (projection?.policy?.corrections?.[message.id] ||
                  projection?.policy?.temporary?.["message/" + message.id] ||
                  message.parts.some(part => part.type === "tool" || part.type === "server_tool")) ? (
                  <>
                    <p className="select-text whitespace-pre-wrap wrap-anywhere">{section.text}</p>
                    <OriginalParts parts={message.parts.filter(part => "url" in part)} />
                  </>
                ) : <OriginalParts parts={message.parts} />}
              </div>}
            </div>
          );
        })}
        {projection && !available.length && <p className="py-2 text-xs">{t("workspace.no_history")}</p>}
        {!onlySelected && !!skipped.size && <p className="py-2 text-xs text-muted-foreground">
          {t("workspace.skipped", { reasons: Array.from(skipped, reason =>
            t(`page:context.reasons.${reason}`, { defaultValue: t("page:context.reasons.unavailable") })).join(" · ") })}
        </p>}
      </div>
      {changedItem ? <p role="alert" className="text-sm">{t("workspace.item_changed")}</p> :
        (error || preview.error || stale || (preview.isSuccess && !verified)) && (
        <div role="alert" className="flex flex-wrap items-center gap-1 text-xs text-destructive">
          <span className="min-w-40 flex-1">{error ?? (changed || stale || !verified && preview.isSuccess
            ? t("workspace.review") : preview.error?.message)}</span>
          <Button variant="outline" size="sm" disabled={preview.isFetching} onClick={() => {
            if (selection.length) void scope.refetch();
            void preview.refetch();
          }}>
            {t("page:context.refresh")}
          </Button>
        </div>
      )}
      <p className="text-xs text-muted-foreground">{t("workspace.saved_materials")}</p>
      <div className="flex flex-wrap gap-1.5">
        <Button size="sm" className="grow" disabled={blocked || !selection.length} onClick={() => void confirm({
          mode: "SELECTED", selected: confirmed!.selected, selectionStamp: confirmed!.selectionStamp,
        })}>{t(nextQuestion ? "workspace.next_selected" : "workspace.include")}</Button>
        <Button size="sm" className="grow" variant="outline" disabled={currentBlocked}
          onClick={() => void confirm({ mode: "CURRENT_ONLY" })}>
          {t(nextQuestion ? "workspace.next_current" : "workspace.current_only")}
        </Button>
        {onCancelSend && !changedItem ? (
          <Button size="sm" className="grow" variant="outline" disabled={saving} onClick={async () => {
            setSaving(true);
            try { await onCancelSend(); }
            catch { setError(t("workspace.cancel_unconfirmed")); }
            finally { setSaving(false); }
          }}>{t("workspace.cancel_send")}</Button>
        ) : (
          <Button size="sm" className="grow" variant="outline" disabled={saving} onClick={cancel}>
            {t("workspace.cancel")}
          </Button>
        )}
      </div>
    </>
  );
}
