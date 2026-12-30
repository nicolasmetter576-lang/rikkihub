import * as React from "react";
import { hashKey, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { modelMatchesKeywords } from "~/components/input/model-list";
import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Input } from "~/components/ui/input";
import { panelSession } from "~/hooks/use-panel-draft";
import { getModelDisplayName } from "~/lib/display";
import { extractErrorMessage } from "~/lib/error";
import api from "~/services/api";
import { useCodexAccounts } from "@overlay/components/settings/codex-accounts";
import { useSettingsDraft } from "@overlay/hooks/use-settings-draft";
import { newProviderModel } from "@overlay/lib/settings";
import type { ProviderModel, ProviderProfile, RemoteModelsResponse } from "@overlay/types/settings";

type Catalog = {
  connection: string;
  source: string;
  fetchedAt: number;
  models: ReadonlyMap<string, ProviderModel>;
  selected: string[];
  filter: string;
};

type ImportBatch = {
  total: number;
  added: number;
  failures: { id: string; reason: string }[];
};

function catalogKey(provider: ProviderProfile, revision: number) {
  // A display origin omits paths and query strings. Compare the full projected connection in memory.
  return hashKey([{ ...provider, models: undefined, name: undefined, enabled: undefined, balanceOption: undefined, quotaQuery: undefined }, revision]);
}

function savedSource(provider: ProviderProfile) {
  if (provider.type === "google" && provider.vertexAI) return `${provider.name} · Vertex AI`;
  if (!provider.baseUrl) return provider.name;
  try {
    const url = new URL(provider.baseUrl);
    return url.host ? `${provider.name} · ${url.protocol}//${url.host}` : provider.name;
  } catch {
    return provider.name;
  }
}

export function ProviderModelCatalog({
  provider, models, dirty, revision, saveConfig, onImported, children,
}: {
  provider: ProviderProfile;
  models: ProviderModel[];
  dirty: boolean;
  revision: number;
  saveConfig: () => Promise<{ provider: ProviderProfile; revision: number } | undefined>;
  onImported: (model: ProviderModel) => void;
  children: React.ReactNode;
}) {
  const { t, i18n } = useTranslation("settings");
  const path = `providers/${provider.id}`;
  const client = useQueryClient();
  const savedKey = catalogKey(provider, revision);
  const codex = useCodexAccounts(provider.type === "codex");
  const [catalog, setCatalog] = useSettingsDraft<Catalog | null>(`${path}/catalog`, null);
  const [batch, setBatch] = useSettingsDraft<ImportBatch | null>(`${path}/import`, null);
  const [error, setError] = React.useState("");
  const [fetching, setFetching] = React.useState(false);
  const selection = React.useRef<symbol | null>(null);
  const importingRef = React.useRef(false);
  React.useLayoutEffect(() => () => { selection.current = null; }, []);

  const fetchModels = async (save?: typeof saveConfig) => {
    const session = panelSession();
    const request = Symbol();
    selection.current = request;
    const current = () => selection.current === request && session === panelSession();
    setFetching(true);
    setError("");
    try {
      const connection = save ? await save() : { provider, revision };
      if (!connection || !current()) return;
      const key = catalogKey(connection.provider, connection.revision);
      // Share only the in-flight work. Switching sources changes which result may update the editor.
      const response = await client.fetchQuery({
        queryKey: ["providers", "catalog", session, key],
        retry: false,
        staleTime: 0,
        gcTime: 0,
        networkMode: "always",
        queryFn: async ({ signal }) => {
          if (connection.provider.type === "siwc") {
            await api.post(`${path}/refresh-catalog`, {}, { retry: 0, signal });
            return null;
          }
          return api.get<RemoteModelsResponse & { source?: string }>(
            `${path}/remote-models`, { searchParams: { includeSource: true }, retry: 0, cache: "no-store", signal },
          );
        },
      });
      if (!current()) return;
      if (response === null) {
        toast.success(t("siwcRefreshed"));
        return;
      }
      const source = response.source || savedSource(connection.provider);
      if (response.error) {
        setError(`${source} · ${response.error}`);
        return;
      }
      const byId = new Map<string, ProviderModel>();
      for (const model of response.models ?? []) {
        if (!byId.has(model.modelId)) byId.set(model.modelId, model);
      }
      const fetchedAt = Date.now();
      setCatalog(previous => {
        const same = previous?.connection === key && previous.source === source;
        return {
          connection: key, source, fetchedAt, models: byId,
          selected: same ? previous.selected.filter(id => byId.has(id)) : [],
          filter: same ? previous.filter : "",
        };
      });
      setBatch(current => current === batch && !importing ? null : current);
    } catch (cause) {
      if (current()) setError(extractErrorMessage(cause, t("common.load_failed")));
    } finally {
      if (current()) setFetching(false);
    }
  };

  const local = new Set(models.map(model => model.modelId));
  const remote = catalog ? [...catalog.models.values()] : [];
  const allAdded = remote.every(model => local.has(model.modelId));
  const selected = new Set(catalog?.selected);
  const chosen = catalog ? catalog.selected.filter(id => !local.has(id)).map(id => catalog.models.get(id)!) : [];
  const visible = catalog?.filter ? remote.filter(model => modelMatchesKeywords(model, catalog.filter)) : remote;
  const done = batch ? batch.added + batch.failures.length : 0;
  const importing = !!batch && done < batch.total;

  const importModels = async () => {
    if (importingRef.current || !chosen.length) return;
    importingRef.current = true;
    const session = panelSession();
    try {
      let progress: ImportBatch = { total: chosen.length, added: 0, failures: [] };
      setBatch(progress);
      // The batch is a snapshot. Checkboxes and filters remain live for the next import.
      for (const model of chosen) {
        if (session !== panelSession()) return;
        try {
          const saved = await api.post<ProviderModel>(`${path}/models`, {
            ...newProviderModel(),
            modelId: model.modelId,
            displayName: model.displayName || model.modelId,
            type: model.type ?? "CHAT",
            inputModalities: model.inputModalities ?? ["TEXT"],
            outputModalities: model.outputModalities ?? ["TEXT"],
            abilities: model.abilities ?? [],
            tools: model.tools ?? [],
            ...(model.contextLength ? { contextLength: model.contextLength } : {}),
            ...(provider.type === "codex" ? { codexManualContext: false } : {}),
          });
          if (session !== panelSession()) return;
          onImported(saved);
          progress = { ...progress, added: progress.added + 1 };
          setCatalog(current => current && current.connection === catalog?.connection ? {
            ...current, selected: current.selected.filter(id => id !== model.modelId),
          } : current);
        } catch (cause) {
          const failure = { id: model.modelId, reason: extractErrorMessage(cause, t("common.create_failed")) };
          progress = { ...progress, failures: [...progress.failures, failure] };
        }
        setBatch(progress);
      }
    } finally {
      importingRef.current = false;
    }
  };

  return (
    <>
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h2 className="text-lg font-semibold">{t("providers.models_title")}</h2>
        <div className="flex flex-wrap gap-2">
          {dirty && provider.type !== "siwc" && (
            <Button type="button" variant="outline" onClick={() => void fetchModels(saveConfig)}>
              {t("providers.save_fetch")}
            </Button>
          )}
          <Button type="button" variant="outline" onClick={() => void fetchModels()}>
            {t(dirty && provider.type !== "siwc" ? "providers.fetch_saved" : "providers.fetch_remote")}
          </Button>
          {children}
        </div>
      </div>
      {fetching && <p role="status" className="text-sm text-muted-foreground">{t("providers.fetching_remote")}</p>}
      {error && (
        <p role="alert" className="text-sm text-destructive [overflow-wrap:anywhere]">
          {t("providers.remote_error", { error })}
          {catalog && " " + t("providers.kept_catalog")}
        </p>
      )}
      {catalog && (
        <section className="space-y-2 text-sm">
          <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
            {t("providers.catalog_source", {
              source: catalog.source,
              time: new Date(catalog.fetchedAt).toLocaleTimeString(i18n.language),
            })}
            {catalog.connection !== savedKey || catalog.source !== savedSource(provider) ? " · " + t("providers.catalog_older")
              : dirty && " · " + t("providers.catalog_saved_only")}
          </p>
          {catalog.models.size === 0 ? (
            <p role="status">{t("providers.no_remote_models")}</p>
          ) : (
            <>
              <div className="flex flex-wrap items-center gap-2">
                {(catalog.models.size > 8 || catalog.filter) && (
                  <Input type="search" className="h-8 min-w-32 flex-1" value={catalog.filter}
                    placeholder={t("providers.filter_models")} aria-label={t("providers.filter_models")}
                    onChange={event => {
                      const filter = event.target.value;
                      setCatalog(current => current && { ...current, filter });
                    }} />
                )}
                {allAdded ? <span role="status">{t("providers.all_added")}</span> : (
                  <>
                    <span role="status">{t("providers.selected_count", { count: chosen.length })}</span>
                    <Button type="button" size="sm" disabled={!chosen.length || importing}
                      onClick={() => void importModels()}>
                      {t("providers.import_selected")}
                    </Button>
                  </>
                )}
              </div>
              {batch && (
                <div role="status" className="text-sm">
                  {importing
                    ? t("providers.import_progress", { done, total: batch.total })
                    : t("providers.import_result", { added: batch.added, failed: batch.failures.length })}
                </div>
              )}
              <div className="max-h-[min(45svh,22rem)] overflow-y-auto px-1">
                {!visible.length && <p className="py-2 text-muted-foreground">{t("providers.no_matching_model")}</p>}
                {visible.map(model => {
                  const id = model.modelId;
                  const imported = local.has(id);
                  const name = getModelDisplayName(model.displayName, id);
                  return (
                    <label key={id} className="flex min-h-9 items-center gap-2 py-1">
                      <Checkbox checked={!imported && selected.has(id)} disabled={imported}
                        onCheckedChange={value => setCatalog(current => current && current.models === catalog.models ? {
                          ...current,
                          selected: value === true ? [...current.selected, id] : current.selected.filter(item => item !== id),
                        } : current)} />
                      <span className="min-w-0 flex-1 [overflow-wrap:anywhere]">
                        {name}
                        {name !== id && <span className="ml-2 text-xs text-muted-foreground">{id}</span>}
                      </span>
                      {provider.type === "codex" && codex.data && (
                        <Badge variant="secondary">
                          {(codex.data.accounts ?? []).filter(a => a.available && a.models.some(m => m.slug === id)).length}/
                          {(codex.data.accounts ?? []).filter(a => a.enabled).length} {t("codex.available")}
                        </Badge>
                      )}
                      {imported && <Badge variant="outline">{t("providers.already_added")}</Badge>}
                    </label>
                  );
                })}
              </div>
            </>
          )}
        </section>
      )}
      {batch && batch.failures.length > 0 && (
        <ul className="max-h-40 overflow-y-auto text-sm text-destructive [overflow-wrap:anywhere]">
          {batch.failures.map(({ id, reason }) => <li key={id}>{id} · {reason}</li>)}
        </ul>
      )}
    </>
  );
}
