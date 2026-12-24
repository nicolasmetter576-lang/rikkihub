import { SettingsPending } from "~/components/settings-pending";
import { useSettingsDraft, queueSetting } from "@overlay/hooks/use-settings-draft";
import { Input } from "~/components/ui/input";
import * as React from "react";
import { create } from "zustand";

import { useNavigate, useSearchParams } from "react-router";
import { ChevronDown, ChevronUp, Plus, Search, Upload, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import {
  CreateNameDialog,
  SettingsList,
  SettingsListCard,
  ListPosition,
  SettingsPageHeader,
  reportSettingsError,
} from "@overlay/components/settings/settings-ui";
import { getAssistantDisplayName } from "~/lib/display";
import { hasCapability } from "~/lib/runtime-capabilities";
import { isDefaultAssistant } from "@overlay/lib/settings";
import { promptPreviewText } from "@overlay/lib/tavern";
import { createId } from "@overlay/lib/id";
import { ScriptManager, scriptCounts } from "@overlay/components/tavern/tavern-scripts";
import { presetApi } from "@overlay/lib/characters";
import { extractErrorMessage } from "~/lib/error";
import api, { ApiError } from "~/services/api";
import { useSettingsStore } from "~/stores";
import type { AssistantProfile } from "@overlay/types/settings";

/** A fixed fallback: a fresh `[]` in the selector makes the store hook re-render forever while settings are still loading. */
const NO_ASSISTANTS: AssistantProfile[] = [];

type Receipt = {
  name: string;
  id: string;
  count: number;
  active: number;
  enabled: boolean;
  used?: boolean;
  error?: string;
};

type Transfer = {
  operation?: string;
  file?: File;
  controller?: AbortController;
  progress?: number;
  checking?: boolean;
  receipt?: Receipt;
  stopped?: boolean;
  failure?: string;
};

// A settings route can unmount while its transfer continues. Only the operation
// number is needed to check a committed import after a full page reload.
const useTransfer = create<Transfer>(() => ({}));
const receiptKey = "rikkihub-preset-receipt";
function rememberOperation(id?: string) {
  try {
    if (id) sessionStorage.setItem(receiptKey, id);
    else sessionStorage.removeItem(receiptKey);
  } catch {
    /* Keep the in-memory transfer in private browsing. */
  }
}
function setReceipt(change: (old: Receipt | undefined) => Receipt | undefined) {
  const current = useTransfer.getState();
  const receipt = change(current.receipt);
  if (receipt === current.receipt) return;
  if (!receipt) rememberOperation();
  useTransfer.setState(receipt ? { operation: receipt.id, receipt } : {}, true);
}

async function checkImport(operation: string) {
  const pending = useTransfer.getState();
  if (
    pending.controller ||
    pending.checking ||
    pending.receipt ||
    pending.failure ||
    pending.operation !== operation
  )
    return;
  useTransfer.setState({ checking: true });
  const checking = useTransfer.getState();
  const saved = await api
    .get<Receipt & { undone: boolean }>("assistants/import-preset/" + operation, { retry: 0 })
    .catch(() => undefined);
  if (useTransfer.getState() !== checking) return;
  if (saved?.undone) {
    rememberOperation();
    useTransfer.setState({}, true);
  } else if (saved?.id === operation) setReceipt(() => saved);
  else useTransfer.setState({ checking: false });
}

export default function SettingsAssistantsPage() {
  const { t } = useTranslation("settings");
  const navigate = useNavigate();
  const settings = useSettingsStore(state => state.settings);
  const stored = settings?.assistants;
  const canTavern = hasCapability(settings, "tavern");
  const [order, setOrder] = useSettingsDraft<string[] | undefined>("assistant-order", undefined);
  const [query, setQuery] = useSettingsDraft<string | null>("assistant-search", null);
  const saved = stored ?? NO_ASSISTANTS;
  const byId = new Map(saved.map(item => [item.id, item]));
  const assistants = order ? [...order.flatMap(id => byId.get(id) ?? []), ...saved.filter(item => !order.includes(item.id))] : saved;
  const filter = query?.trim().toLocaleLowerCase();
  const visible = !filter ? assistants : assistants.filter(item =>
    getAssistantDisplayName(item).toLocaleLowerCase().includes(filter));
  const [params, setParams] = useSearchParams();
  const [createOpen, setCreateOpen] = React.useState(() => params.get("new") === "1");
  React.useEffect(() => {
    if (params.get("new") !== "1") return;
    setCreateOpen(true);
    const next = new URLSearchParams(params);
    next.delete("new");
    setParams(next, { replace: true });
  }, [params, setParams]);
  const [creating, setCreating] = React.useState(false);
  const { t: tv } = useTranslation("tavern");
  const { operation, file, controller, checking, progress, receipt, stopped, failure } =
    useTransfer();
  const [scripts, setScripts] = React.useState(false);
  const presetInput = React.useRef<HTMLInputElement>(null);
  const searchButton = React.useRef<HTMLButtonElement>(null);
  const searchInput = React.useRef<HTMLInputElement>(null);
  const closeSearch = () => {
    setQuery(null);
    searchButton.current?.focus();
  };
  const importing = !!controller;
  React.useEffect(() => {
    if (!canTavern) return;
    const check = () => {
      let id = useTransfer.getState().operation;
      if (!id) {
        try {
          id = sessionStorage.getItem(receiptKey) ?? undefined;
        } catch {
          return;
        }
        if (id) useTransfer.setState({ operation: id });
      }
      if (id) void checkImport(id);
    };
    check();
    window.addEventListener("online", check);
    return () => window.removeEventListener("online", check);
  }, [canTavern]);
  const present = operation && assistants.some((a) => a.id === operation);
  React.useEffect(() => {
    if (canTavern && present && operation && !importing && !receipt) void checkImport(operation);
  }, [canTavern, present, operation, importing, receipt]);

  const importPreset = async (file: File, id = createId()) => {
    const job = new AbortController();
    rememberOperation(id);
    setScripts(false);
    useTransfer.setState({ operation: id, file, controller: job, progress: 0 }, true);
    const current = () => useTransfer.getState().controller === job;
    try {
      const { assistant, report } = await presetApi.import(file, id, job.signal, (percent) => {
        if (current()) useTransfer.setState({ progress: percent });
      });
      if (!current()) return;
      setReceipt(() => ({
        id: assistant.id,
        name: assistant.name,
        count: report.scriptCount ?? 0,
        active: report.enabledScripts ?? 0,
        enabled: assistant.tavernScriptsEnabled === true,
      }));
      toast.success(
        t("assistants.preset_imported", {
          prompts: report.promptCount,
          regex: report.regexScriptsDisabled,
          skipped: report.connectionKeysSkipped.length,
        }),
      );
    } catch (error) {
      if (!current()) return;
      if (error instanceof ApiError && error.code === 400) {
        rememberOperation();
        useTransfer.setState({
          controller: undefined,
          failure: extractErrorMessage(error, t("assistants.import_preset_failed")),
        });
        return;
      }
      useTransfer.setState({ controller: undefined, stopped: job.signal.aborted });
      await checkImport(id);
      const latest = useTransfer.getState();
      if (!job.signal.aborted && latest.operation === id && !latest.receipt && !latest.controller)
        toast.error(extractErrorMessage(error, t("assistants.import_preset_failed")));
    }
  };

  const move = async (index: number, target: number) => {
    const ids = assistants.map(item => item.id);
    ids.splice(target, 0, ...ids.splice(index, 1));
    setOrder(ids);
    try {
      await queueSetting("assistant-order", () => api.put("assistants/order", { ids }));
      useSettingsStore.setState(state => {
        if (!state.settings) return state;
        const current = new Map(state.settings.assistants.map(item => [item.id, item]));
        if (current.size !== ids.length || ids.some(id => !current.has(id))) return state;
        return { settings: { ...state.settings, assistants: ids.map(id => current.get(id)!) } };
      });
    } catch (error) {
      reportSettingsError(error, t("common.save_failed"));
    } finally {
      setOrder(current => current === ids ? undefined : current);
    }
  };

  return (
    <div className="space-y-6">
      <SettingsPageHeader
        title={t("assistants.title")}
        description={t("assistants.description")}
        actions={
          <>
            <Button
              ref={searchButton}
              type="button"
              size="icon-sm"
              variant="ghost"
              aria-label={query === null ? t("assistants.search") : tv("common.closeSearch")}
              aria-expanded={query !== null}
              onClick={() => {
                if (query !== null) return closeSearch();
                setQuery("");
                requestAnimationFrame(() => searchInput.current?.focus());
              }}
            >
              {query === null ? <Search /> : <X />}
            </Button>
            {canTavern ? (
              <>
                <input
                  ref={presetInput}
                  type="file"
                  accept=".json,application/json"
                  className="hidden"
                  onChange={(event) => {
                    const file = event.target.files?.[0];
                    event.target.value = "";
                    if (file) void importPreset(file);
                  }}
                />
                <Button
                  type="button"
                  variant="outline"
                  disabled={importing}
                  onClick={() => presetInput.current?.click()}
                >
                  <Upload className="size-4" />
                  {importing ? t("assistants.importing_preset") : t("assistants.import_preset")}
                </Button>
              </>
            ) : null}
            <Button type="button" onClick={() => setCreateOpen(true)}>
              <Plus className="size-4" />
              {t("assistants.new")}
            </Button>
          </>
        }
      />

      {operation && !receipt && (
        <div className="flex flex-wrap items-center gap-2 text-sm" role="status">
          <span className="min-w-0 break-all">{file?.name}</span>
          {controller ? (
            <>
              {progress === 100 ? (
                tv("scripts.savingPreset")
              ) : (
                <>
                  <progress max={100} value={progress} className="w-24" />
                  {progress}%
                </>
              )}
              <Button type="button" variant="outline" onClick={() => controller.abort()}>
                {tv("scripts.cancel")}
              </Button>
            </>
          ) : failure ? (
            <>
              <span role="alert" className="text-destructive">
                {failure}
              </span>
              <Button type="button" onClick={() => presetInput.current?.click()}>
                {tv("scripts.selectAgain")}
              </Button>
              <Button variant="ghost" onClick={() => useTransfer.setState({}, true)}>
                {tv("scripts.back")}
              </Button>
            </>
          ) : checking ? (
            tv("scripts.checkPreset")
          ) : (
            <>
              <span>{tv(stopped ? "scripts.stoppedPreset" : "scripts.unknownPreset")}</span>
              <Button type="button" variant="outline" onClick={() => void checkImport(operation)}>
                {tv("scripts.checkReceipt")}
              </Button>
              {file && (
                <Button type="button" onClick={() => void importPreset(file, operation)}>
                  {tv("scripts.retry")}
                </Button>
              )}
              <Button
                variant="ghost"
                onClick={() => {
                  rememberOperation();
                  useTransfer.setState({}, true);
                }}
              >
                {tv("scripts.back")}
              </Button>
            </>
          )}
        </div>
      )}
      {receipt && (
        <div
          role="status"
          className="sticky top-0 z-10 flex flex-wrap items-center gap-2 bg-background py-2"
        >
          <span className="min-w-0 flex-1 break-words text-sm">{receipt.name}</span>
          <Button
            size="sm"
            onClick={async () => {
              try {
                await api.post("settings/assistant", { assistantId: receipt.id });
                void navigate("/");
              } catch (e) {
                reportSettingsError(e, t("common.save_failed"));
              }
            }}
          >
            {tv("scripts.start")}
          </Button>
          {receipt.count > 0 && (
            <Button size="sm" variant="outline" onClick={() => setScripts(true)}>
              {tv("scripts.title")} {receipt.active}/{receipt.count}
            </Button>
          )}
          {!receipt.used && (
            <Button
              size="sm"
              variant="ghost"
              onClick={async () => {
                const id = receipt.id;
                try {
                  await api.delete("assistants/import-preset/" + id);
                  setReceipt((old) => (old?.id === id ? undefined : old));
                } catch (e) {
                  const used = e instanceof ApiError && e.errorCode === "IMPORT_IN_USE";
                  setReceipt((old) =>
                    old?.id === id
                      ? {
                          ...old,
                          used,
                          error: used ? undefined : extractErrorMessage(e, t("common.save_failed")),
                        }
                      : old,
                  );
                }
              }}
            >
              {receipt.error ? tv("scripts.retry") : tv("scripts.undo")}
            </Button>
          )}
          {receipt.used && receipt.count > 0 && (
            <Button
              size="sm"
              variant="ghost"
              onClick={async () => {
                const id = receipt.id;
                try {
                  const latest = await api.put<{ rows: unknown[]; enabled: boolean }>(
                    "assistants/" + id + "/scripts",
                    { source: "preset", enabled: !receipt.enabled },
                  );
                  setReceipt((old) =>
                    old?.id === id
                      ? { ...old, ...scriptCounts(latest.rows, latest.enabled), error: undefined }
                      : old,
                  );
                } catch (e) {
                  reportSettingsError(e, t("common.save_failed"));
                }
              }}
            >
              {tv(receipt.enabled ? "scripts.off" : "scripts.on")}
            </Button>
          )}
          <Button size="sm" variant="ghost" onClick={() => setReceipt(() => undefined)}>
            {tv("scripts.back")}
          </Button>
          {receipt.error && (
            <p className="w-full text-xs text-destructive" role="alert">
              {receipt.error}
            </p>
          )}
          {(receipt.used || receipt.count > 0) && (
            <p className="w-full text-xs text-muted-foreground">
              {tv(receipt.used ? "scripts.kept" : "scripts.note")}
            </p>
          )}
          {scripts && (
            <ScriptManager
              key={receipt.id}
              assistantId={receipt.id}
              onClose={() => setScripts(false)}
              onChange={(s) => {
                if (s.source === "preset")
                  setReceipt((old) =>
                    old?.id === receipt.id ? { ...old, ...scriptCounts(s.rows, s.enabled) } : old,
                  );
              }}
            />
          )}
        </div>
      )}
      {query !== null && <Input ref={searchInput} id="assistant-search" type="search" autoFocus={!query} value={query}
        placeholder={t("assistants.search")} aria-label={t("assistants.search")} onChange={event => setQuery(event.target.value)}
        onKeyDown={event => { if (event.key === "Escape" && !event.nativeEvent.isComposing) closeSearch(); }} />}
      {!stored ? <SettingsPending /> : visible.length === 0 ? (
        <p className="rounded-xl border border-dashed px-4 py-10 text-center text-sm text-muted-foreground">
          {t(filter ? "assistants.no_match" : "assistants.empty")}
        </p>
      ) : (
        <SettingsList>
          {visible.map((assistant, index) => (
            <SettingsListCard
              key={assistant.id}
              href={`/settings/assistants/${assistant.id}`}
              title={getAssistantDisplayName(assistant)}
              description={promptPreviewText(assistant.promptPreset).trim() || undefined}
              badges={
                <>
                  {isDefaultAssistant(assistant.id) ? (
                    <Badge variant="secondary">{t("assistants.default_badge")}</Badge>
                  ) : null}
                  {assistant.enabled === false ? (
                    <Badge variant="outline">{t("assistants.disabled_badge")}</Badge>
                  ) : null}
                </>
              }
              actions={!filter && (
                <>
                  <ListPosition name={getAssistantDisplayName(assistant)} count={assistants.length} index={index} move={target => void move(index, target)} />
                  <Button
                    type="button"
                    size="icon-sm"
                    variant="ghost"
                    disabled={index === 0}
                    aria-label={t("assistants.move_up")}
                    onClick={(event) => {
                      event.preventDefault();
                      event.stopPropagation();
                      void move(index, index - 1);
                    }}
                  >
                    <ChevronUp className="size-4" />
                  </Button>
                  <Button
                    type="button"
                    size="icon-sm"
                    variant="ghost"
                    disabled={index === assistants.length - 1}
                    aria-label={t("assistants.move_down")}
                    onClick={(event) => {
                      event.preventDefault();
                      event.stopPropagation();
                      void move(index, index + 1);
                    }}
                  >
                    <ChevronDown className="size-4" />
                  </Button>
                </>
              )}
            />
          ))}
        </SettingsList>
      )}

      <CreateNameDialog
        open={createOpen}
        onOpenChange={setCreateOpen}
        title={t("assistants.new")}
        placeholder={t("assistants.create_name_placeholder")}
        submitInHeader
        submitLabel={t("common.save")}
        loading={creating}
        onSubmit={async (name) => {
          setCreating(true);
          try {
            await api.post<AssistantProfile>("assistants", {
              name: name.trim() || undefined,
            });
            toast.success(t("common.created"));
            setCreateOpen(false);
          } catch (error) {
            reportSettingsError(error, t("common.create_failed"));
          } finally {
            setCreating(false);
          }
        }}
      />
    </div>
  );
}
