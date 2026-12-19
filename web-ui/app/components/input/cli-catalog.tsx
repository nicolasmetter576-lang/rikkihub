import * as React from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import type { CliProvider, ModelChoice } from "@overlay/types/settings";
import { cliNeedsCatalog, cliPath, choiceDetails, type CliStatus } from "~/lib/cli-models";
import { cn } from "~/lib/utils";
import api from "~/services/api";
import { useSettingsStore } from "~/stores";

const statusKey = [cliPath, "status"];
const noticeKey = "rikkihub.cli.catalog-notice";

export function saveModelSlot(slot: string, choice: ModelChoice, id?: string) {
  return api.put<void>(`${cliPath}/slots/${slot}${id ? "?id=" + encodeURIComponent(id) : ""}`,
    { modelId: choice.modelId ?? null, cliEffort: choice.cliEffort ?? null });
}

export function CliCatalog({ provider, detail = false }: { provider: CliProvider; detail?: boolean }) {
  const { t } = useTranslation("cli");
  const query = useQueryClient();
  const [notice] = React.useState(() => {
    try { return !localStorage.getItem(noticeKey); } catch { return true; }
  });
  const ensure = (provider.enabled || detail) && cliNeedsCatalog(provider);
  const status = useQuery({
    queryKey: statusKey,
    queryFn: ({ signal }) => api.get<CliStatus>(cliPath + "/status", { signal }),
    refetchInterval: q => q.state.data?.refreshing ? 1000 : false,
    retry: false,
  });
  const refresh = useMutation({
    mutationFn: (action: "ensure" | "refresh" | { hostId: string }) =>
      typeof action === "string" ? api.post<CliStatus>(cliPath + "/" + action, undefined, { timeout: 90_000 })
        : api.put<CliStatus>(cliPath + "/host", action, { retry: 0, timeout: 90_000 }),
    onSuccess: async result => {
      await query.cancelQueries({ queryKey: statusKey });
      query.setQueryData(statusKey, result);
      const { catalog, models, hostId, needsBinding, sourceRevision, refreshError } = result;
      useSettingsStore.setState(({ settings }) => !settings ? {} : { settings: { ...settings,
        providers: settings.providers.map(p => p.type === "antigravity_cli" &&
          (p.sourceRevision === provider.sourceRevision || p.sourceRevision === sourceRevision)
          ? { ...p, catalog, models, hostId, needsBinding, sourceRevision, refreshError } : p),
      } });
    },
  });
  const attempted = React.useRef(false);
  React.useEffect(() => {
    if (ensure && !attempted.current) {
      attempted.current = true;
      refresh.mutate("ensure");
    }
    try { localStorage.setItem(noticeKey, "1"); } catch { /* Private browsing. */ }
  }, [ensure]);
  const data = status.data;
  const hosts = data?.hosts ?? [];
  const current = hosts.find(h => h.id === (data?.hostId ?? provider.hostId));
  const busy = refresh.isPending || data?.refreshing;
  const problem = refresh.error?.message || status.error?.message || provider.refreshError || data?.refreshError;
  const needsPhone = !busy && data && (!hosts.length || !current?.installed || (!data.hasGeminiApiKeyOverride && !current.hasLogin));
  return (
    <div className="space-y-1.5 text-xs text-muted-foreground">
      <div className="flex flex-wrap items-center gap-2">
        {hosts.length > 0 && <select aria-label={t("environment")} className="max-w-full rounded-full border bg-background px-2 py-1 text-foreground"
          value={current?.id ?? ""} disabled={busy} onChange={e => refresh.mutate({ hostId: e.target.value })}>
          {!current && <option value="" disabled>{t("bind")}</option>}
          {hosts.map(h => <option key={h.id} value={h.id} disabled={!h.ready}>{h.isShared ? t("shared") : h.name}{!h.ready ? " · " + t("notReady") : ""}</option>)}
        </select>}
        <button type="button" className="text-primary disabled:opacity-60" disabled={busy} onClick={() => refresh.mutate("refresh")}>
          {busy ? t("waking") : needsPhone ? t("phoneDone") : t("recheck")}
        </button>
      </div>
      {(detail || notice) && <p>{t("notice")}</p>}
      {data?.hasGeminiApiKeyOverride ? <p>{t("override")} {detail && <a className="text-primary underline" href="#cli-settings">{t("view")}</a>}</p>
        : detail && current?.installed && <p>{t(current.hasLogin ? "account" : "unknownLogin")}</p>}
      {problem && <p role="status" className="break-words text-destructive">{t(problem, { defaultValue: problem })}</p>}
      {needsPhone && <p>{t(current?.installed ? "login" : "install")}</p>}
      {!busy && !problem && !needsPhone && !provider.models.length && <p>{t("empty")}</p>}
    </div>
  );
}

export function Efforts({ provider, nativeId, value, onChange, disabled }: {
  provider: CliProvider; nativeId: string; value?: string | null; disabled?: boolean;
  onChange: (id: string | null) => void;
}) {
  const { t } = useTranslation("cli");
  const efforts = provider.catalog[nativeId]?.efforts;
  if (!efforts?.length) return null;
  return <div className="flex flex-wrap items-center gap-1" role="group" aria-label={t("effort")}>
    {[{ id: null, label: t("default") }, ...efforts].map(e =>
      <button type="button" key={e.id ?? ""} disabled={disabled} aria-pressed={value !== undefined && value === e.id}
        className={cn("rounded-full border px-2 py-1 text-xs leading-tight hover:bg-accent",
          value !== undefined && value === e.id && "border-primary bg-primary/10 text-primary")}
        onClick={() => onChange(e.id)}>{e.label}</button>)}
  </div>;
}

export function CliParameters({ choice, onChange }: { choice: ModelChoice; onChange: (choice: ModelChoice) => void }) {
  const { t } = useTranslation("cli");
  const settings = useSettingsStore(s => s.settings);
  const { cli, model, info, issue } = choiceDetails(settings, choice, k => t(k, { defaultValue: k }));
  if (!cli || !model) return null;
  return <div className="min-w-0 space-y-1.5">
    {!!info?.efforts.length && <div className="flex flex-wrap items-center gap-2 text-sm">
      {t("effort")}
      <Efforts provider={cli} nativeId={model.modelId} value={choice.cliEffort ?? null}
        disabled={!!issue && issue !== "effortMissing"}
        onChange={cliEffort => onChange({ modelId: model.id, cliEffort })} />
    </div>}
    <p className="text-xs text-muted-foreground">{t("sampling")}</p>
  </div>;
}

export function saveAssistantChoice(id: string, choice: ModelChoice) {
  return saveModelSlot("assistant", choice, id).catch((error: Error) => { toast.error(error.message); });
}
