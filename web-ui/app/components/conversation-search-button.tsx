import * as React from "react";

import dayjs from "dayjs";
import { ArrowDownUp, Check, Search } from "lucide-react";
import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogTitle, DialogTrigger } from "~/components/ui/dialog";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { usePanelDraft } from "~/hooks/use-panel-draft";
import { loadPickerResults, usePickerResults, type LoadedResults } from "~/hooks/use-picker-results";
import { ToggleGroup, ToggleGroupItem } from "~/components/ui/toggle-group";
import {
  SIDEBAR_ICON_MODE_BUTTON_CLASS,
  SIDEBAR_ICON_MODE_HIDDEN_CLASS,
  SidebarIconTooltip,
} from "~/components/sidebar-icon-mode";
import { cn } from "~/lib/utils";
import api from "~/services/api";
import type { MessageSearchResultDto } from "~/types";

export type ConversationSearchScope = "current" | "all";
export type ConversationSearchSort = "RELEVANCE" | "NEWEST_FIRST" | "OLDEST_FIRST";

const SORT_OPTIONS: Array<{ value: ConversationSearchSort; labelKey: string }> = [
  { value: "RELEVANCE", labelKey: "conversation_search.sort_relevance" },
  { value: "NEWEST_FIRST", labelKey: "conversation_search.sort_newest" },
  { value: "OLDEST_FIRST", labelKey: "conversation_search.sort_oldest" },
];

export interface ConversationSearchButtonProps {
  onSelect: (id: string, nodeId?: string, messageId?: string, query?: string, matchOffset?: number) => void;
  /**
   * Assistant whose conversations the "current assistant" scope searches.
   * When omitted, that scope is unavailable.
   */
  assistantId?: string | null;
}

function resultId(item: MessageSearchResultDto) {
  return JSON.stringify([item.conversationId, item.nodeId, item.messageId]);
}

function resolveMatchQuery(item: MessageSearchResultDto, fallback: string): string {
  if (item.matchText && item.matchText.trim().length > 0) return item.matchText;
  const start = item.snippet.indexOf("[");
  if (start >= 0) {
    const end = item.snippet.indexOf("]", start + 1);
    if (end > start + 1) {
      const highlighted = item.snippet.substring(start + 1, end);
      if (highlighted.trim().length > 0) return highlighted;
    }
  }
  return fallback;
}

function SnippetText({ snippet }: { snippet: string }) {
  const parts: React.ReactNode[] = [];
  let index = 0;
  let keyIdx = 0;
  while (index < snippet.length) {
    const start = snippet.indexOf("[", index);
    if (start === -1) {
      parts.push(snippet.substring(index));
      break;
    }
    if (start > index) {
      parts.push(snippet.substring(index, start));
    }
    const end = snippet.indexOf("]", start + 1);
    if (end === -1) {
      parts.push(snippet.substring(start));
      break;
    }
    const matched = snippet.substring(start + 1, end);
    parts.push(
      <mark key={keyIdx++} className="bg-transparent font-semibold text-foreground not-italic">
        {matched}
      </mark>,
    );
    index = end + 1;
  }
  return <>{parts}</>;
}

export function formatRelativeTime(updateAt: number, t: (key: string) => string, locale: string): string {
  const date = dayjs(updateAt);
  const today = dayjs().startOf("day");
  const yesterday = today.subtract(1, "day");
  if (date.isSame(today, "day")) return t("conversation_sidebar.today");
  if (date.isSame(yesterday, "day")) return t("conversation_sidebar.yesterday");
  const sameYear = date.year() === today.year();
  const native = date.toDate();
  return new Intl.DateTimeFormat(locale, {
    month: "short",
    day: "numeric",
    ...(sameYear ? {} : { year: "numeric" }),
  }).format(native);
}

export function ConversationSearchButton({
  onSelect,
  assistantId = null,
}: ConversationSearchButtonProps) {
  const { t, i18n } = useTranslation();
  const { open, setOpen, query, setQuery, viewport, onScroll, restore } =
    usePickerResults(`messages/${assistantId}`);
  const [saved, saveFilters] = usePanelDraft<{ scope: ConversationSearchScope; sort: ConversationSearchSort }>(
    `searchFilters/${assistantId}`,
  );
  const [scope, setScope] = React.useState<ConversationSearchScope>(
    saved?.scope ?? (assistantId ? "current" : "all"),
  );
  const [sort, setSort] = React.useState<ConversationSearchSort>(saved?.sort ?? "RELEVANCE");
  const [searching, setSearching] = React.useState(false);
  const [error, setError] = React.useState<string | null>(null);
  const [page, setPage] = usePanelDraft<LoadedResults<MessageSearchResultDto> & { key: string }>(
    `matches/${assistantId}`,
  );
  const [request, setRequest] = React.useState<{ more?: typeof page }>();
  const canScopeCurrent = Boolean(assistantId);
  const keyword = query.trim();
  const key = JSON.stringify([keyword, scope, sort, assistantId]);
  const current = page?.key === key ? page : undefined;
  const results = current?.items ?? [];
  const latest = React.useRef(current);
  latest.current = current;
  const close = (value: boolean) => {
    if (!value) {
      saveFilters({ scope, sort });
      setRequest(undefined);
    }
    setOpen(value);
  };
  function reset(value: string) {
    setRequest(undefined);
    setQuery(value);
  }
  React.useLayoutEffect(() => {
    if (open && current) restore();
  }, [open, current, restore]);

  React.useEffect(() => {
    setError(null);
    if (!open || !keyword || (scope === "current" && !canScopeCurrent)) {
      setSearching(false);
      return;
    }
    const source = request?.more?.key === key ? request.more : undefined;
    const cached = source ?? latest.current;
    const controller = new AbortController();
    const { signal } = controller;
    setSearching(true);
    const timer = window.setTimeout(async () => {
      try {
        const data = await loadPickerResults(cached, source ? "more" : "open", signal, resultId, async offset => {
          const items = await api.get<MessageSearchResultDto[]>("conversations/search", {
            signal,
            retry: 0,
            searchParams: {
              query: keyword,
              sort,
              ...(offset ? { offset } : {}),
              ...(scope === "current" && assistantId ? { assistantId } : {}),
            },
          });
          return { items, truncated: items.length === 50 };
        });
        if (!signal.aborted) setPage({ ...data, key });
      } catch (error) {
        if (!signal.aborted) setError(error instanceof Error ? error.message : t("conversation_search.search_failed"));
      } finally {
        if (!signal.aborted) setSearching(false);
      }
    }, source ? 0 : 250);

    return () => {
      controller.abort();
      window.clearTimeout(timer);
    };
  }, [open, key, keyword, scope, sort, assistantId, canScopeCurrent, t, request, setPage]);

  function loadMore() {
    setRequest({ more: current });
  }

  return (
    <Dialog open={open} onOpenChange={close}>
      <SidebarIconTooltip label={t("conversation_search.search_conversations")} collapsedOnly>
        <DialogTrigger asChild>
          <Button
            variant="ghost"
            size="sm"
            className={cn("w-full justify-start", SIDEBAR_ICON_MODE_BUTTON_CLASS)}
            type="button"
            aria-label={t("conversation_search.search_conversations")}
          >
            <Search className="size-4" />
            <span className={SIDEBAR_ICON_MODE_HIDDEN_CLASS}>
              {t("conversation_search.search_conversations")}
            </span>
          </Button>
        </DialogTrigger>
      </SidebarIconTooltip>
      <DialogContent className="flex max-h-[80dvh] max-w-xl flex-col gap-1 overflow-y-auto p-0">
        <DialogTitle className="sr-only">
          {t("conversation_search.search_conversations")}
        </DialogTitle>

        <div className="flex items-center gap-2 border-b px-4 py-3">
          <Search className="size-4 shrink-0 text-muted-foreground" />
          <input
            className="min-w-0 flex-1 bg-transparent text-sm outline-none placeholder:text-muted-foreground"
            value={query}
            onChange={(event) => {
              reset(event.target.value);
            }}
            placeholder={t("conversation_search.input_placeholder")}
            autoFocus
          />
        </div>

        <div className="flex shrink-0 flex-wrap items-center justify-between gap-2 border-b px-4 py-2">
          <ToggleGroup
            type="single"
            variant="outline"
            size="sm"
            value={scope}
            onValueChange={(value) => {
              if (value === "current" || value === "all") {
                if (scope !== value) reset(query);
                setScope(value);
              }
            }}
            className="shrink-0"
          >
            <ToggleGroupItem
              value="current"
              disabled={!canScopeCurrent}
              className="h-7 px-2.5 text-xs"
            >
              {t("conversation_search.scope_current_assistant")}
            </ToggleGroupItem>
            <ToggleGroupItem value="all" className="h-7 px-2.5 text-xs">
              {t("conversation_search.scope_all_assistants")}
            </ToggleGroupItem>
          </ToggleGroup>

          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <Button
                type="button"
                variant="ghost"
                size="sm"
                className="h-7 gap-1 px-2 text-xs text-muted-foreground"
              >
                <ArrowDownUp className="size-3.5" />
                {t(SORT_OPTIONS.find((option) => option.value === sort)?.labelKey ?? "")}
              </Button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="end" className="w-44">
              {SORT_OPTIONS.map((option) => (
                <DropdownMenuItem key={option.value} onClick={() => { if (option.value !== sort) reset(query); setSort(option.value); }}>
                  <span className="flex-1">{t(option.labelKey)}</span>
                  <Check className={option.value === sort ? "size-4" : "size-4 opacity-0"} />
                </DropdownMenuItem>
              ))}
            </DropdownMenuContent>
          </DropdownMenu>
        </div>

        {!!results.length && <div className="flex shrink-0 flex-wrap items-center justify-between px-4 text-xs text-muted-foreground">
          <span>{t("conversation_search.range", { count: results.length })}</span>
          {current?.truncated && <Button size="xs" variant="ghost" disabled={searching}
            onClick={loadMore}>{t("conversation_search.more")}</Button>}
        </div>}
        <div ref={viewport} className="min-h-0 max-h-[420px] overflow-y-auto overscroll-contain" onScroll={onScroll}>
          <div className="p-2">
            {searching && !results.length ? (
              <div className="px-2 py-6 text-center text-sm text-muted-foreground">
                {t("conversation_search.searching")}
              </div>
            ) : null}

            {!searching && error ? (
              <div role="alert" className="px-2 py-3 text-center text-sm text-destructive">{error}
                <Button size="sm" variant="ghost" onClick={() => setRequest({ ...request })}>{t("workbench.retry")}</Button>
              </div>
            ) : null}

            {!searching && !error && query.trim().length === 0 ? (
              <div className="px-2 py-6 text-center text-sm text-muted-foreground">
                {t("conversation_search.type_to_start")}
              </div>
            ) : null}

            {!searching && !error && current && results.length === 0 ? (
              <div className="space-y-1 px-2 py-6 text-center text-sm text-muted-foreground">
                <div>{t("conversation_search.no_results")}</div>
                <p className="text-xs">{t("conversation_search.no_results_scope")}</p>
              </div>
            ) : null}

            {results.map((item) => {
              const id = resultId(item);
              return (
                <button
                  key={id} data-result-id={id}
                  type="button"
                  className="flex w-full items-start gap-3 rounded-md px-2 py-2 text-left transition hover:bg-muted"
                  onClick={() => {
                    close(false);
                    const matchQuery = resolveMatchQuery(item, query.trim());
                    onSelect(item.conversationId, item.nodeId, item.messageId, matchQuery, item.matchOffset);
                  }}
                >
                  <div className="min-w-0 flex-1">
                    <div className="flex items-center justify-between gap-2">
                      <span className="truncate text-sm font-medium">
                        {item.title || t("conversation_search.unnamed_conversation")}
                      </span>
                      <span className="shrink-0 text-xs text-muted-foreground">
                        {formatRelativeTime(item.updateAt, t, i18n.language)}
                      </span>
                    </div>
                    <p className="mt-0.5 line-clamp-2 text-xs text-muted-foreground">
                      <SnippetText snippet={item.snippet} />
                    </p>
                  </div>
                </button>
              );
            })}
            {current?.truncated && <Button variant="ghost" className="w-full" disabled={searching} onClick={loadMore}>
              {t(searching ? "conversation_search.searching" : "conversation_search.more")}
            </Button>}
          </div>
        </div>
      </DialogContent>
    </Dialog>
  );
}
