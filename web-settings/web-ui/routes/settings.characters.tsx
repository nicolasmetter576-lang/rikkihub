import * as React from "react";

import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Plus, Search, Star, Upload, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Link, useNavigate } from "react-router";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { Input } from "~/components/ui/input";
import { cn } from "~/lib/utils";
import { extractErrorMessage } from "~/lib/error";
import {
  CreateNameDialog,
  SettingsPageHeader,
  SettingsReadStatus,
  reportSettingsError,
} from "@overlay/components/settings/settings-ui";
import { CharacterAvatar } from "@overlay/components/tavern/character-avatar";
import { queueSetting, useSettingsDraft } from "@overlay/hooks/use-settings-draft";
import {
  charactersApi,
  charactersQueryKey,
  publishCharacter,
  sortCharacters,
} from "@overlay/lib/characters";
import type { CharacterImportResult, CharacterSummary } from "@overlay/types/character";

/** The character library: import cards, create blank ones, favourite, open one to edit or chat with. */
export default function SettingsCharactersPage() {
  const { t } = useTranslation("tavern");
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [query, setQuery] = useSettingsDraft("characters:search", "");
  const [selected, setSelected] = useSettingsDraft<{ id: string; top: number } | null>("characters:selected", null);
  const [searching, setSearching] = React.useState(query !== "");
  const [debounced, setDebounced] = React.useState(query);
  const searchButton = React.useRef<HTMLButtonElement>(null);
  const selectedRow = React.useRef<HTMLAnchorElement>(null);
  const restore = React.useRef(selected);
  const [createOpen, setCreateOpen] = React.useState(false);
  const [creating, setCreating] = React.useState(false);
  const [importing, setImporting] = React.useState(false);
  const [report, setReport] = React.useState<CharacterImportResult | null>(null);
  const fileInput = React.useRef<HTMLInputElement>(null);

  React.useEffect(() => {
    const timer = setTimeout(() => setDebounced(query), 250);
    return () => clearTimeout(timer);
  }, [query]);

  const list = useQuery({
    queryKey: [...charactersQueryKey, "list", debounced],
    queryFn: () => charactersApi.list(debounced),
    retry: false,
  });
  const characters = React.useMemo(() => sortCharacters(list.data ?? []), [list.data]);

  React.useEffect(() => {
    if (!list.data || !restore.current) return;
    const { top } = restore.current;
    const row = selectedRow.current;
    if (!row) return;
    const frame = requestAnimationFrame(() => {
      restore.current = null;
      row.focus({ preventScroll: true });
      const offset = Math.max(56, Math.min(top, window.innerHeight - row.offsetHeight));
      window.scrollBy(0, row.getBoundingClientRect().top - offset);
    });
    return () => cancelAnimationFrame(frame);
  }, [list.data]);

  const closeSearch = () => {
    setSearching(false);
    setSelected(null);
    setQuery("");
    setDebounced("");
    searchButton.current?.focus();
  };

  const favorite = useMutation({
    mutationFn: (character: CharacterSummary) =>
      queueSetting(`character:${character.id}:fav`, () => charactersApi.patch(character.id, { fav: !character.fav })),
    onSuccess: (detail) => publishCharacter(queryClient, detail),
    onError: (error) => reportSettingsError(error, t("common.saveFailed")),
  });

  const importFile = async (file: File) => {
    if (file.size === 0) {
      toast.error(t("characters.fileEmpty"));
      return;
    }
    setImporting(true);
    try {
      const result = await charactersApi.import(file);
      void queryClient.invalidateQueries({ queryKey: charactersQueryKey });
      setReport(result);
    } catch (error) {
      toast.error(t("characters.importFailed", { message: extractErrorMessage(error, "") }));
    } finally {
      setImporting(false);
    }
  };

  return (
    <div className="space-y-3">
      <SettingsPageHeader
        title={t("characters.title")}
        actions={
          <>
            <Button
              ref={searchButton}
              type="button"
              size="icon-sm"
              variant="ghost"
              aria-expanded={searching}
              aria-label={t(searching ? "common.closeSearch" : "characters.search")}
              onClick={() => searching ? closeSearch() : setSearching(true)}
            >
              {searching ? <X /> : <Search />}
            </Button>
            <input
              ref={fileInput}
              type="file"
              accept=".png,.json,.charx,image/png,application/json"
              className="hidden"
              onChange={(event) => {
                const file = event.target.files?.[0];
                event.target.value = "";
                if (file) void importFile(file);
              }}
            />
            <Button type="button" size="sm" variant="outline" disabled={importing} onClick={() => fileInput.current?.click()}>
              <Upload className="size-4" />
              {importing ? t("characters.importing") : t("characters.import")}
            </Button>
            <Button type="button" size="sm" onClick={() => setCreateOpen(true)}>
              <Plus className="size-4" />
              {t("characters.new")}
            </Button>
          </>
        }
      />

      {searching ? (
        <Input
          type="search"
          autoFocus={!restore.current}
          value={query}
          onChange={(event) => {
            setQuery(event.target.value);
            setSelected(null);
          }}
          onKeyDown={(event) => {
            if (event.key === "Escape" && !event.nativeEvent.isComposing) closeSearch();
          }}
          placeholder={t("characters.search")}
          aria-label={t("characters.search")}
        />
      ) : null}

      <SettingsReadStatus error={list.error} retry={list.refetch} stale={list.data !== undefined} />
      {characters.length === 0 && list.isSuccess ? (
        <p className="rounded-xl border border-dashed px-4 py-10 text-center text-sm text-muted-foreground">
          {debounced.trim() ? t("characters.noMatch") : t("characters.empty")}
        </p>
      ) : characters.length > 0 ? (
        <div className="divide-y overflow-hidden rounded-xl border">
          {characters.map((character) => (
            <div
              key={character.id}
              className={cn("flex items-center gap-3 px-3 py-2 transition hover:bg-accent/30", selected?.id === character.id && "bg-accent/50")}
            >
              <Link
                to={`/settings/characters/${character.id}`}
                aria-current={selected?.id === character.id ? "location" : undefined}
                ref={selected?.id === character.id ? selectedRow : undefined}
                className="flex min-w-0 flex-1 items-center gap-3 rounded text-left focus-visible:outline-primary"
                onClick={(event) => {
                  setSelected({ id: character.id, top: event.currentTarget.getBoundingClientRect().top });
                }}
              >
                <CharacterAvatar name={character.name} avatarUrl={character.avatarUrl} size="lg" />
                <span className="min-w-0">
                  <span className="block truncate font-medium">{character.name || t("characters.fieldName")}</span>
                  {character.tags.length > 0 ? (
                    <span className="block truncate text-xs text-muted-foreground">
                      {character.tags.slice(0, 4).join(" · ")}
                    </span>
                  ) : null}
                </span>
              </Link>
              <Button
                type="button"
                size="icon-sm"
                variant="ghost"
                aria-label={`${t(character.fav ? "characters.unfavorite" : "characters.favorite")} ${character.name || t("characters.fieldName")}`}
                aria-pressed={character.fav}
                disabled={favorite.isPending && favorite.variables.id === character.id}
                onClick={() => favorite.mutate(character)}
              >
                <Star className={cn("size-4", character.fav ? "fill-primary text-primary" : "text-muted-foreground")} />
              </Button>
            </div>
          ))}
        </div>
      ) : null}

      <CreateNameDialog
        open={createOpen}
        onOpenChange={setCreateOpen}
        title={t("characters.new")}
        placeholder={t("characters.newName")}
        submitInHeader
        submitLabel={t("characters.new")}
        loading={creating}
        onSubmit={async (name) => {
          setCreating(true);
          try {
            const created = await charactersApi.create(name.trim());
            void queryClient.invalidateQueries({ queryKey: charactersQueryKey });
            setCreateOpen(false);
            void navigate(`/settings/characters/${created.id}`);
          } catch (error) {
            reportSettingsError(error, t("common.saveFailed"));
          } finally {
            setCreating(false);
          }
        }}
      />

      <ImportReportDialog
        result={report}
        onClose={() => setReport(null)}
        onOpen={(id) => {
          setReport(null);
          void navigate(`/settings/characters/${id}`);
        }}
        onAllowed={() => void queryClient.invalidateQueries({ queryKey: charactersQueryKey })}
      />
    </div>
  );
}

/** What the card brought along; scripts only run once the user allows them, and this is the first chance to. */
function ImportReportDialog({
  result,
  onClose,
  onOpen,
  onAllowed,
}: {
  result: CharacterImportResult | null;
  onClose: () => void;
  onOpen: (id: string) => void;
  onAllowed: () => void;
}) {
  const { t } = useTranslation("tavern");
  const [allowing, setAllowing] = React.useState(false);
  const report = result?.report;
  return (
    <Dialog open={result !== null} onOpenChange={(open) => (open ? undefined : onClose())}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>{t("characters.reportTitle", { name: result?.name ?? "" })}</DialogTitle>
          <DialogDescription>{report ? `${report.cardFormat.toUpperCase()} · ${report.container}` : ""}</DialogDescription>
        </DialogHeader>
        {report ? (
          <ul className="list-disc space-y-1 pl-5 text-sm">
            {report.greetings > 0 ? <li>{t("characters.reportGreetings", { count: report.greetings })}</li> : null}
            {report.book?.outcome === "created" ? (
              <li>{t("characters.reportBookCreated", { name: report.book.name, count: report.book.entries ?? 0 })}</li>
            ) : null}
            {report.book?.outcome === "reused" ? (
              <li>{t("characters.reportBookReused", { name: report.book.name })}</li>
            ) : null}
            {report.regexScripts > 0 ? <li>{t("characters.reportRegex", { count: report.regexScripts })}</li> : null}
            {report.assets > 0 ? <li>{t("characters.assets", { count: report.assets })}</li> : null}
          </ul>
        ) : null}
        <DialogFooter>
          {report && report.regexScripts > 0 && result ? (
            <Button
              type="button"
              variant="outline"
              disabled={allowing}
              onClick={async () => {
                setAllowing(true);
                try {
                  await charactersApi.setRegexAllowed(result.id, true);
                  onAllowed();
                  onClose();
                } catch (error) {
                  reportSettingsError(error, t("common.saveFailed"));
                } finally {
                  setAllowing(false);
                }
              }}
            >
              {t("characters.reportAllow")}
            </Button>
          ) : null}
          <Button type="button" onClick={() => (result ? onOpen(result.id) : onClose())}>
            {t("characters.reportOk")}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
