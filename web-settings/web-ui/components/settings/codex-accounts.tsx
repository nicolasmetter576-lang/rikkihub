import { formatEpochMillis } from "@overlay/lib/storage-utils";
import { useQuery, useMutation } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Button } from "~/components/ui/button";
import { Switch } from "~/components/ui/switch";
import api from "~/services/api";

type WindowReading = { usedPercent: number; windowMinutes?: number; resetsAt?: number };
export type CodexCapability = {
  slug: string;
  fast?: boolean;
  image?: boolean;
  audio?: boolean;
  original?: boolean;
  useResponsesLite?: boolean | null;
  context?: number;
  maxContext?: number;
};
export type CodexAccountView = {
  key: string;
  label: string;
  enabled: boolean;
  available: boolean;
  freePlan?: boolean | null;
  models: CodexCapability[];
  catalogAt: number;
  stale: boolean;
  status: string;
  usage?: { primary?: WindowReading; secondary?: WindowReading; updatedAt: number };
};
type Login = { phase: string; attempt: string; identity?: string; target?: string; userCode?: string };
type Accounts = {
  accounts?: CodexAccountView[];
  login?: Login;
  version: string;
  checked: string;
  transport: string;
  informed?: boolean;
  fastInformed?: boolean;
};
const busyPhases = new Set(["waiting", "device", "phone", "saving", "confirm"]);

export function useCodexAccounts(enabled = true) {
  return useQuery({
    queryKey: ["codex", "accounts"],
    queryFn: () => api.get<Accounts>("codex/accounts"),
    enabled,
    gcTime: 0,
    retry: false,
    refetchInterval: (query) =>
      busyPhases.has(query.state.data?.login?.phase ?? "") ? 1500 : 15000,
  });
}

export function CodexAccounts() {
  const { t, i18n } = useTranslation("settings");
  const query = useCodexAccounts();
  const login = query.data?.login;
  const action = useMutation({
    mutationFn: (command: { action: string; key?: string; attempt?: string }) =>
      api.post("codex/accounts", command, { retry: 0 }),
    onSuccess: () => query.refetch(),
    onError: () => toast.error(t("codex.error")),
  });
  if (query.isLoading) return <p>{t("codex.waiting")}</p>;
  if (query.isError || !query.data)
    return <p className="text-muted-foreground text-sm">{t("codex.error")}</p>;
  const accounts = query.data.accounts ?? [];
  const busy = action.isPending || busyPhases.has(login?.phase ?? "");
  const buttons = (key?: string) => (
    <>
      {(["device", "phone"] as const).map((method) => (
        <Button type="button" size="sm" variant="outline" key={method} disabled={busy}
          onClick={() => action.mutate({ action: method, key })}>{t(`codex.${method}`)}</Button>
      ))}
    </>
  );
  return (
    <section className="divide-y rounded-lg border text-sm">
      <div className="flex flex-wrap items-center gap-2 p-3">
        <strong className="mr-auto">{t("codex.accounts")} · {accounts.length}</strong>
        {buttons()}
      </div>
      <div className="flex flex-wrap items-center gap-2 p-3">
        <label className="flex items-center gap-2">{t("codex.transport")}
          <select className="bg-background rounded border p-1.5"
            value={query.data.transport ?? "auto"}
            onChange={(event) => action.mutate({ action: event.target.value })}>
            <option value="auto">{t("codex.autoMode")}</option>
            <option value="http">{t("codex.http")}</option>
            <option value="websocket">{t("codex.websocket")}</option>
          </select>
        </label>
        <span className="text-muted-foreground text-xs">Codex {query.data.version} · {query.data.checked}</span>
      </div>
      {login && login.phase !== "idle" && (
        <div className="bg-muted flex flex-wrap items-center gap-2 p-3" role="status">
          {login.target && <span>{accounts.find((a) => a.key === login.target)?.label}</span>}
          {login.userCode ? (
            <>
              <code className="select-all text-lg">{login.userCode}</code>
              <a className="underline" href="https://auth.openai.com/codex/device" target="_blank"
                rel="noopener noreferrer">{t("codex.open")}</a>
              <small>{t("codex.notice")}</small>
            </>
          ) : (
            <span>{t(`codex.${login.phase === "phone" ? "onPhone" : login.phase === "saving" ? "waiting" :
                ["confirm", "success", "expired", "partial", "waiting"].includes(login.phase) ? login.phase : "error"}`)}</span>
          )}
          {login.identity && <strong>{login.identity}</strong>}
          {login.phase === "confirm" && (
            <Button size="sm" onClick={() => action.mutate({ action: "confirm", attempt: login.attempt })}>
              {t("common.confirm")}
            </Button>
          )}
          {login.phase !== "saving" && <Button variant="outline" size="sm"
            onClick={() => action.mutate({ action: "cancel", attempt: login.attempt })}>
            {t(busy ? "common.cancel" : "common.confirm")}
          </Button>}
        </div>
      )}
      {accounts.map(({ key, label, status, enabled, freePlan, usage, stale, catalogAt }) => (
        <div key={key} className="grid gap-2 p-3">
          <div className="flex flex-wrap items-center gap-2">
            <strong className="break-all">{label}</strong>
            {freePlan === true && (
              <span className="rounded border px-1.5 py-0.5 text-[11px] text-muted-foreground">
                {t("codex.freePlan")}
              </span>
            )}
            <span className="text-muted-foreground">{t(`codex.${status}`)}</span>
            {stale && <span>{t("codex.pending")} {catalogAt ? formatEpochMillis(catalogAt, i18n.language) : ""}</span>}
            <Switch className="ml-auto" checked={enabled} disabled={action.isPending} aria-label={label}
              onCheckedChange={(checked) => action.mutate({ action: checked ? "enable" : "disable", key })}/>
          </div>
          {usage && <div className="text-muted-foreground flex flex-wrap gap-3 text-xs">
            {[usage.primary, usage.secondary].map((reading, index) => reading && (
              <span key={index}>{reading.windowMinutes && `${reading.windowMinutes / 60}h · `}
                {t("codex.remaining")} {Math.round(100 - reading.usedPercent)}%
                {reading.resetsAt && ` ↻ ${formatEpochMillis(reading.resetsAt * 1000, i18n.language)}`}</span>
            ))}
            <span>{t("codex.updated")} {formatEpochMillis(usage.updatedAt, i18n.language)}</span>
          </div>}
          <div className="flex flex-wrap gap-2">
            <Button variant="outline" size="sm" disabled={action.isPending}
              onClick={() => action.mutate({ action: "refresh", key })}>{t("codex.refresh")}</Button>
            {buttons(key)}
            <Button variant="ghost" size="sm" disabled={busy} className="ml-auto text-destructive"
              onClick={() => { if (window.confirm(t("codex.remove"))) action.mutate({ action: "delete", key }); }}>
              {t("common.delete")}
            </Button>
          </div>
        </div>
      ))}
    </section>
  );
}
