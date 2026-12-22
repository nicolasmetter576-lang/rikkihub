import * as React from "react";

import { RefreshCw, Star, Trash2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { formatRelativeTime } from "~/components/conversation-search-button";
import {
  SIDEBAR_ICON_MODE_BUTTON_CLASS,
  SIDEBAR_ICON_MODE_HIDDEN_CLASS,
  SidebarIconTooltip,
} from "~/components/sidebar-icon-mode";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogTitle, DialogTrigger } from "~/components/ui/dialog";
import { usePanelDraft } from "~/hooks/use-panel-draft";
import { loadPickerResults, usePickerResults, type LoadedResults } from "~/hooks/use-picker-results";
import { cn } from "~/lib/utils";
import api from "~/services/api";
import type { FavoriteItemDto, FavoriteListResponse, FavoriteRecordDto } from "~/types";

export interface ConversationFavoritesButtonProps {
  assistantId?: string | null;
  onSelect: (id: string, nodeId?: string) => void;
}

/** Case-insensitive match on title and preview; blank query keeps everything. */
export function filterFavorites(items: FavoriteItemDto[], query: string): FavoriteItemDto[] {
  const keyword = query.trim().toLowerCase();
  if (!keyword) return items;
  return items.filter(
    (item) =>
      item.title.toLowerCase().includes(keyword) || item.preview.toLowerCase().includes(keyword),
  );
}

export function ConversationFavoritesButton({ onSelect, assistantId }: ConversationFavoritesButtonProps) {
  const { t, i18n } = useTranslation();
  const { open, setOpen, query, setQuery, viewport, onScroll, restore: restorePosition } =
    usePickerResults(`favorites/${assistantId}`);
  const [request, load] = React.useState<"open" | "more" | "refresh" | null>(null);
  const loading = request !== null;
  const [error, setError] = React.useState<string | null>(null);
  const [data, setData, isCurrent] = usePanelDraft<LoadedResults<FavoriteItemDto>>(`favoriteList/${assistantId}`);
  const [removing, setRemoving] = usePanelDraft<string[]>(`favoriteRemoving/${assistantId}`);
  const items = data?.items ?? [];
  const visible = filterFavorites(items, query);

  function changeOpen(next: boolean) {
    setOpen(next);
    load(next ? "open" : null);
  }

  React.useEffect(() => {
    if (!request) return;
    const controller = new AbortController();
    const { signal } = controller;
    setError(null);
    void loadPickerResults(data, request, signal, item => item.id, offset =>
      api.get<FavoriteListResponse>("favorites", {
        signal,
        searchParams: offset ? { offset } : {},
        retry: 0,
      }),
    ).then(
      result => {
        if (signal.aborted || !isCurrent()) return;
        load(null);
        setData(result);
      },
      error => {
        if (signal.aborted || !isCurrent()) return;
        load(null);
        setError(error instanceof Error ? error.message : t("conversation_favorites.load_failed"));
      },
    );
    // A delete or undo changes the offset. Resume the same read against the updated list.
    return () => controller.abort();
  }, [request, data, setData, t]);
  React.useLayoutEffect(() => {
    if (open && data) restorePosition();
  }, [open, data, restorePosition]);

  const restore = React.useCallback(
    async (record: FavoriteRecordDto, item: FavoriteItemDto, nextId: string | undefined) => {
      try {
        await api.post("favorites/restore", record);
        setData(current => {
          if (!current || current.items.some(other => other.id === item.id ||
            (other.conversationId === item.conversationId && other.nodeId === item.nodeId))) return current;
          const restored = [...current.items];
          const index = restored.findIndex(other => other.id === nextId || other.createdAt < item.createdAt);
          restored.splice(index < 0 ? restored.length : index, 0, item);
          return { ...current, items: restored, offset: current.offset + 1 };
        });
      } catch {
        toast.error(t("conversation_favorites.restore_failed"));
      }
    },
    [setData, t],
  );

  async function remove(item: FavoriteItemDto) {
    const nextId = items[items.indexOf(item) + 1]?.id;
    setRemoving(ids => [...(ids ?? []), item.id]);
    try {
      const record = await api.delete<FavoriteRecordDto>(
        `favorites/${encodeURIComponent(item.id)}`,
      );
      setData(current => {
        if (!current) return current;
        const remaining = current.items.filter(other => other.id !== item.id);
        if (remaining.length === current.items.length) return current;
        return { ...current, items: remaining, offset: current.offset - 1 };
      });
      toast.success(t("conversation_favorites.removed"), {
        action: {
          label: t("conversation_favorites.undo"),
          onClick: () => void restore(record, item, nextId),
        },
      });
    } catch {
      toast.error(t("conversation_favorites.remove_failed"));
    } finally {
      setRemoving(ids => ids?.filter(id => id !== item.id));
    }
  }

  return (
    <Dialog open={open} onOpenChange={changeOpen}>
      <SidebarIconTooltip label={t("conversation_favorites.title")} collapsedOnly>
        <DialogTrigger asChild>
          <Button
            variant="ghost"
            size="sm"
            className={cn("w-full justify-start", SIDEBAR_ICON_MODE_BUTTON_CLASS)}
            type="button"
            aria-label={t("conversation_favorites.title")}
          >
            <Star className="size-4" />
            <span className={SIDEBAR_ICON_MODE_HIDDEN_CLASS}>
              {t("conversation_favorites.title")}
            </span>
          </Button>
        </DialogTrigger>
      </SidebarIconTooltip>
      <DialogContent className="flex max-h-[80dvh] max-w-xl flex-col gap-1 overflow-y-auto p-0">
        <DialogTitle className="sr-only">{t("conversation_favorites.title")}</DialogTitle>

        <div className="flex items-center gap-2 border-b px-4 py-3 pr-12">
          <Star className="size-4 shrink-0 text-muted-foreground" />
          <input
            className="min-w-0 flex-1 bg-transparent text-sm outline-none placeholder:text-muted-foreground"
            value={query}
            onChange={(event) => setQuery(event.target.value)}
            placeholder={t("conversation_favorites.filter_placeholder")}
            autoFocus
          />
          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            aria-label={t("conversation_favorites.refresh")}
            title={t("conversation_favorites.refresh")}
            disabled={loading}
            onClick={() => load("refresh")}
          >
            <RefreshCw className={cn("size-4", loading && "animate-spin")} />
          </Button>
        </div>

        {data && <div className="flex shrink-0 flex-wrap items-center justify-between gap-1 px-4 text-xs text-muted-foreground">
          <span>{t("conversation_favorites.range", { count: items.length })}</span>
          {data.truncated && <Button type="button" size="xs" variant="ghost" disabled={loading}
            onClick={() => load("more")}>{t("conversation_favorites.older")}</Button>}
        </div>}
        <div ref={viewport} onScroll={onScroll} className="min-h-0 max-h-[420px] overflow-y-auto overscroll-contain">
          <div className="p-2">
            {loading && !data ? (
              <div className="px-2 py-6 text-center text-sm text-muted-foreground">
                {t("conversation_favorites.loading")}
              </div>
            ) : null}
            {error ? (
              <div className="px-2 py-6 text-center text-sm text-destructive">{error}</div>
            ) : null}
            {!error && data && items.length === 0 ? (
              <div className="px-2 py-6 text-center text-sm text-muted-foreground">
                {t("conversation_favorites.empty")}
              </div>
            ) : null}
            {!error && items.length > 0 && visible.length === 0 ? (
              <div className="px-2 py-6 text-center text-sm text-muted-foreground">
                {t(data?.truncated ? "conversation_favorites.partial" : "conversation_favorites.no_match")}
              </div>
            ) : null}
            {visible.map((item) => {
                const deleted = item.status === "conversation_deleted";
                return (
                  <div
                    key={item.id} data-result-id={item.id}
                    className="group/fav flex items-start gap-1 rounded-md transition hover:bg-muted"
                  >
                    <button
                      type="button"
                      disabled={deleted}
                      className="flex min-w-0 flex-1 items-start gap-3 px-2 py-2 text-left disabled:cursor-not-allowed disabled:opacity-60"
                      onClick={() => {
                        if (item.status === "node_missing") {
                          toast.info(t("conversation_favorites.status_node_missing"));
                          onSelect(item.conversationId);
                        } else {
                          onSelect(item.conversationId, item.nodeId);
                        }
                        changeOpen(false);
                      }}
                    >
                      <div className="min-w-0 flex-1">
                        <div className="flex items-center justify-between gap-2">
                          <span className="truncate text-sm font-medium">
                            {item.title || t("conversation_favorites.unnamed_conversation")}
                          </span>
                          <span className="shrink-0 text-xs text-muted-foreground">
                            {formatRelativeTime(item.createdAt, t, i18n.language)}
                          </span>
                        </div>
                        {item.preview ? (
                          <p className="mt-0.5 line-clamp-2 text-xs whitespace-pre-line text-muted-foreground">
                            {item.preview}
                          </p>
                        ) : null}
                        {item.status !== "ok" ? (
                          <span className="mt-1 inline-block rounded bg-muted px-1.5 py-0.5 text-[11px] text-muted-foreground">
                            {t(`conversation_favorites.status_${item.status}`)}
                          </span>
                        ) : null}
                      </div>
                    </button>
                    <Button
                      type="button"
                      variant="ghost"
                      size="icon-sm"
                      className="mt-1.5 mr-1 shrink-0 opacity-60 group-hover/fav:opacity-100"
                      aria-label={t("conversation_favorites.remove")}
                      title={t("conversation_favorites.remove")}
                      disabled={removing?.includes(item.id)}
                      onClick={() => void remove(item)}
                    >
                      <Trash2 className="size-4" />
                    </Button>
                  </div>
                );
              })}
            {data?.truncated ? (
              <Button type="button" variant="ghost" className="w-full" disabled={loading}
                onClick={() => load("more")}>
                {t(loading ? "conversation_favorites.loading" : "conversation_favorites.older")}
              </Button>
            ) : null}
          </div>
        </div>
      </DialogContent>
    </Dialog>
  );
}
