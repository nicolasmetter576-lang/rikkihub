import * as React from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { copyTextToClipboard } from "~/lib/clipboard";
import api, { ApiError } from "~/services/api";
import type { WorkspaceTarget } from "~/types";

interface ToolResultProps {
  conversationId: string;
  messageId: string;
  partIndex: number;
  toolCallId: string;
  receiptId: string;
  expectedWorkspace: WorkspaceTarget;
  kind: "read" | "write" | "command";
  verified: boolean;
  firstLine?: number;
  lastLine?: number;
  onInsertDraft?: (text: string) => boolean;
}

interface ResultRange {
  start: number;
  endExclusive: number;
}

interface ResultQuery {
  action: "inspect" | "page" | "find";
  stream?: string;
  offset?: number;
  needle?: string;
}

interface ResultPage {
  status: string;
  available?: boolean;
  streams?: string[];
  reason?: string | null;
  start?: number | null;
  endExclusive?: number | null;
  nextOffset?: number | null;
  total?: number | null;
  match?: number | null;
  text?: string | null;
  coverage?: {
    version: string;
    complete: boolean;
    lines: ResultRange[];
    partial: ResultRange[];
    gaps: ResultRange[];
    bytes: number;
    total?: number | null;
    nextOffset?: number | null;
    unit: string;
  } | null;
}

function describeRanges(ranges: ResultRange[]) {
  return ranges.map(({ start, endExclusive }) => endExclusive === start + 1
    ? start : `${start}–${endExclusive - 1}`).join(", ");
}

export function ToolResultPanel({
  conversationId, messageId, partIndex, toolCallId, receiptId, expectedWorkspace,
  kind, verified, firstLine, lastLine, onInsertDraft,
}: ToolResultProps) {
  const { t } = useTranslation("message");
  const command = kind === "command";
  const [page, setPage] = React.useState<ResultPage & { needle?: string }>();
  const [busy, setBusy] = React.useState(false);
  const [error, setError] = React.useState<string>();
  const [previous, setPrevious] = React.useState<number[]>([]);
  const [query, setQuery] = React.useState("");
  const [matchQuery, setMatchQuery] = React.useState("");
  const [selection, setSelection] = React.useState("");
  const output = React.useRef<HTMLPreElement>(null);
  const request = React.useRef<AbortController | null>(null);
  const [target] = React.useState(expectedWorkspace);
  const [streams, setStreams] = React.useState<string[]>([]);
  const [stream, setStream] = React.useState<string>();
  const retry = React.useRef<ResultQuery>({ action: "inspect" });
  const shown = React.useRef(retry.current);

  const load = React.useCallback(async (
    query: ResultQuery,
    insert?: { page: ResultPage; selection: string; apply: (text: string) => boolean },
  ) => {
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    setBusy(true);
    setError(undefined);
    // Only a reload after the page was cleared repeats the last request.
    const reloading = query === retry.current;
    try {
      const fetchPage = (params: ResultQuery) => {
        retry.current = params;
        return api.post<ResultPage>(`conversations/${conversationId}/tool-result`, {
          messageId, partIndex, toolCallId, receiptId, expectedWorkspace: target, ...params,
        }, { signal: controller.signal, cache: "no-store", retry: 0 });
      };
      let result = await fetchPage(query);
      if (controller.signal.aborted) return;
      if (command && query.action === "inspect" && result.available) {
        setStreams(result.streams ?? []);
        const first = query.stream ?? result.streams?.[0];
        setStream(first);
        if (result.reason !== "empty") result = await fetchPage({ action: "page", stream: first });
        if (controller.signal.aborted) return;
      }
      if (result.reason === "not_found") {
        retry.current = shown.current;
        setMatchQuery("");
        setError(t("tool_result.not_found"));
        if (!reloading) return;
        query = shown.current;
        result = await fetchPage(query);
        if (controller.signal.aborted) return;
      }
      if (insert) {
        if (result.text && result.text === insert.page.text && result.start === insert.page.start) {
          insert.apply(insert.selection);
          return;
        }
        setPage(undefined);
        setSelection("");
        setError(t("tool_result.changed"));
        return;
      }
      if (query.action === "find") setPrevious([]);
      shown.current = retry.current;
      setMatchQuery(query.needle ?? "");
      setSelection("");
      setPage({ ...result, needle: query.needle });
    } catch (cause) {
      if (controller.signal.aborted) return;
      setPage(undefined);
      setSelection("");
      setError(t(cause instanceof ApiError && cause.code === 409 ? "tool_result.changed" : "tool_result.unavailable"));
    } finally {
      if (!controller.signal.aborted) setBusy(false);
    }
  }, [conversationId, messageId, partIndex, toolCallId, receiptId, target, command, t]);

  React.useEffect(() => {
    void load({ action: "inspect" });
    if (!command) return () => request.current?.abort();
    const refresh = () => {
      if (document.hidden) {
        request.current?.abort();
        setPage(undefined);
        setSelection("");
      } else void load(retry.current);
    };
    document.addEventListener("visibilitychange", refresh);
    return () => {
      request.current?.abort();
      document.removeEventListener("visibilitychange", refresh);
    };
  }, [command, load]);

  React.useLayoutEffect(() => {
    const pre = output.current;
    const text = pre?.firstChild;
    if (!pre || !text || !page?.text) return;
    pre.scrollTop = 0;
    const readSelection = () => {
      const current = window.getSelection();
      if (current && pre.contains(current.anchorNode) && pre.contains(current.focusNode)) {
        setSelection(current.toString());
      }
    };
    document.addEventListener("selectionchange", readSelection);
    if (page.match != null && page.start != null && page.needle) {
      const prefix = new TextEncoder().encode(page.text).subarray(0, page.match - page.start);
      const start = new TextDecoder("utf-8", { ignoreBOM: true }).decode(prefix).length;
      const range = document.createRange();
      if (page.text.startsWith(page.needle, start)) {
        range.setStart(text, start);
        range.setEnd(text, start + page.needle.length);
        const current = window.getSelection();
        current?.removeAllRanges();
        current?.addRange(range);
        readSelection();
        pre.scrollTop = range.getBoundingClientRect().top - pre.getBoundingClientRect().top - pre.clientHeight / 2;
      }
    }
    return () => document.removeEventListener("selectionchange", readSelection);
  }, [page]);

  const coverage = page?.coverage;
  const nextMatch = !!query && query === matchQuery && page?.match != null;
  const location = firstLine != null && lastLine != null
    ? describeRanges([{ start: firstLine, endExclusive: lastLine + 1 }]) : null;
  return (
    <section className="min-w-0 space-y-2 text-xs wrap-anywhere" aria-busy={busy}>
      <p className="font-medium">{t(command ? "tool_result.original"
        : kind === "write" ? verified ? "tool_result.written" : "tool_result.write_unconfirmed"
          : "tool_result.coverage")}</p>
      {location && <p>{t("tool_result.this_read", { lines: location })}</p>}
      {coverage && <div className="space-y-1">
        {coverage.complete && <p>{t("tool_result.complete")}</p>}
        {!!coverage.lines.length && <p>{t("tool_result.lines", { lines: describeRanges(coverage.lines) })}</p>}
        {!!coverage.partial.length && <p>{t("tool_result.partial", { lines: describeRanges(coverage.partial) })}</p>}
        <details>
          <summary className="cursor-pointer">{t("tool_result.details")}</summary>
          <p>{t("tool_result.version", { version: coverage.version })}</p>
          <p>{t("tool_result.bytes", { bytes: coverage.bytes, total: coverage.total ?? "—" })}</p>
          {!!coverage.gaps.length && <p>{t("tool_result.gaps", { ranges: describeRanges(coverage.gaps) })}</p>}
          {coverage.nextOffset != null && <p>{t("tool_result.offset", { start: coverage.nextOffset, unit: coverage.unit })}</p>}
        </details>
      </div>}
      {streams.length > 1 && <div className="flex flex-wrap gap-1">
        {streams.map(name => <Button key={name} type="button" size="xs" disabled={busy} aria-pressed={stream === name}
          variant={stream === name ? "secondary" : "outline"} onClick={() => {
            if (name === stream) return;
            setPage(undefined);
            setQuery("");
            setMatchQuery("");
            setPrevious([]);
            setSelection("");
            setStream(name);
            void load({ action: "page", stream: name });
          }}>{name === "stdout" || name === "stderr" ? t(`tool_result.${name}`) : name}</Button>)}
      </div>}
      {command && page?.status === "partial" && <p>{t("tool_result.incomplete")}</p>}
      {page?.reason === "empty" ? <p>{t("tool_result.empty")}</p>
        : page && !coverage && !page.text && <p>{t(page.status === "expired" ? "tool_result.expired"
          : page.status === "preview" ? "tool_result.preview_only" : "tool_result.unavailable")}</p>}
      {error && <p role="alert" className="text-destructive">{error}</p>}
      {busy && <p role="status">{t("page:work.loading")}</p>}
      {!page && error && <Button size="xs" variant="outline" onClick={() => void load(retry.current)}>
        {t("tool_result.retry")}
      </Button>}
      {command && page?.text && <>
        <form className="flex min-w-0 gap-1" onSubmit={event => {
          event.preventDefault();
          if (!query || busy) return;
          void load({ action: "find", stream, offset: nextMatch ? page.match! + new TextEncoder().encode(query).length : 0, needle: query });
        }}>
          <Input className="min-w-0 flex-1" aria-label={t("tool_result.find")} placeholder={t("tool_result.find")}
            autoComplete="off" maxLength={4096} value={query} onChange={event => setQuery(event.target.value)} />
          <Button type="submit" size="sm" disabled={!query || busy}>{t(nextMatch ? "tool_result.find_next" : "tool_result.search")}</Button>
        </form>
        <pre ref={output} tabIndex={0} data-vaul-no-drag
          className="max-h-[38dvh] select-text overflow-auto rounded bg-muted p-2 whitespace-pre-wrap wrap-anywhere">{page.text}</pre>
        <div className="flex flex-wrap items-center gap-1">
          <span className="mr-auto tabular-nums">{page.start}–{page.endExclusive} / {page.total ?? "—"} B</span>
          <Button size="xs" variant="outline" disabled={busy || !page.start} onClick={() => {
            void load({ action: "page", stream, offset: previous.at(-1) ?? 0 });
            setPrevious(previous.slice(0, -1));
          }}>{t(previous.length ? "tool_result.previous" : "tool_result.first")}</Button>
          <Button size="xs" variant="outline" disabled={busy || page.nextOffset == null} onClick={() => {
            setPrevious([...previous, page.start ?? 0]);
            void load({ action: "page", stream, offset: page.nextOffset! });
          }}>{t("tool_result.next")}</Button>
        </div>
        <div className="flex flex-wrap gap-1">
          <Button size="xs" variant="outline" disabled={!selection || busy} onClick={() => void copyTextToClipboard(selection).then(
            () => toast.success(t("cli_delivery.copied")), () => toast.error(t("cli_delivery.copy_failed")),
          )}>{t("tool_result.copy_selection")}</Button>
          {onInsertDraft && <Button size="xs" disabled={!selection || busy}
            onClick={() => void load({ action: "page", stream, offset: page.start ?? 0 }, { page, selection, apply: onInsertDraft })}>
            {t("tool_result.insert_selection")}
          </Button>}
        </div>
      </>}
    </section>
  );
}
