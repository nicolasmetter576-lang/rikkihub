import * as React from "react";

import { ChevronRight } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import api from "~/services/api";
import { SettingsReadStatus, reportSettingsError } from "@overlay/components/settings/settings-ui";
import { useSettingsDraft } from "@overlay/hooks/use-settings-draft";
import { useSettingsRead } from "@overlay/hooks/use-settings-read";

interface LimitState {
  limit: number | null;
  blocked: boolean;
  spent: number;
}

interface LimitResponse {
  limit?: { limit: number; since: number; blocked?: boolean } | null;
  spent?: number;
}

function toState(raw: LimitResponse): LimitState {
  return { limit: raw.limit?.limit ?? null, blocked: raw.limit?.blocked ?? false, spent: raw.spent ?? 0 };
}

function usd(value: number): string {
  return `$${Number(value.toFixed(2))}`;
}

/** Per-provider spending limit: reaching it stops the provider's models until the user lifts it here. */
export function ProviderSpendLimit({ providerId }: { providerId: string }) {
  const { t } = useTranslation("settings");
  const path = `stats/provider-limits/${providerId}`;
  const { config: state, setConfig, error, retry } = useSettingsRead(path, async () =>
    toState(await api.get<LimitResponse>(path, { retry: 0 })),
  );
  const [draft, setDraft] = useSettingsDraft<string | null>(path, null);
  const [busy, setBusy] = useSettingsDraft(`${path}/saving`, false);
  const current = state?.limit == null ? "" : String(state.limit);
  const input = draft ?? current;

  React.useEffect(() => {
    const timer = window.setInterval(() => {
      if (document.visibilityState === "visible") void retry({ cancelRefetch: false });
    }, 10_000);
    return () => window.clearInterval(timer);
  }, [retry]);

  const run = async (request: () => Promise<LimitResponse>, submitted?: string | null) => {
    setBusy(true);
    try {
      setConfig(toState(await request()));
      setDraft(latest => latest === submitted ? null : latest);
      toast.success(t("common.saved"));
    } catch (error) {
      reportSettingsError(error, t("providers.spend_limit.save_failed"));
    } finally {
      setBusy(false);
    }
  };

  const value = Number(input);
  const valid = input.trim() !== "" && Number.isFinite(value) && value > 0 && value <= 1_000_000;
  const status = !state
    ? t(error ? "common.load_failed" : "common.loading")
    : state.limit === null
      ? t("providers.spend_limit.none")
      : state.blocked
        ? t("providers.spend_limit.blocked", { limit: `$${state.limit}` })
        : t("providers.spend_limit.status", { spent: usd(state.spent), limit: `$${state.limit}` });

  return (
    <details className="space-y-2 text-sm" data-testid="provider-spend-limit">
      <summary className="cursor-pointer py-1 font-medium">
        <ChevronRight aria-hidden className="rk-disclosure size-3.5 shrink-0" />
        {t("providers.spend_limit.title")}
        <span className={state?.blocked || error ? "ml-2 text-xs text-destructive" : "ml-2 text-xs text-muted-foreground"}>
          {error && state ? t("providers.spend_limit.stale", { status }) : status}
        </span>
      </summary>
      {error ? <SettingsReadStatus error={error} retry={retry} stale={!!state} /> : null}
      <p className="text-xs text-muted-foreground">{t("providers.spend_limit.desc")}</p>
      <div className="flex flex-wrap items-center gap-2">
        <label className="flex flex-wrap items-center gap-2">
          {t("providers.spend_limit.input")}
          <Input
            className="w-32"
            inputMode="decimal"
            value={input}
            onChange={(event) => setDraft(event.target.value)}
            onBlur={() => { if (draft === current) setDraft(null); }}
            aria-invalid={input.trim() !== "" && !valid}
          />
        </label>
        <Button
          type="button"
          size="sm"
          disabled={!valid || busy}
          onClick={() => void run(() => api.put<LimitResponse>(path, { limit: value }), draft)}
        >
          {t("providers.spend_limit.save_limit")}
        </Button>
        {draft !== null && draft !== current && (
          <Button type="button" size="sm" variant="ghost" onClick={() => setDraft(null)}>
            {t("providers.spend_limit.discard")}
          </Button>
        )}
        {state?.blocked ? (
          <Button
            type="button"
            size="sm"
            variant="secondary"
            disabled={busy}
            onClick={() => void run(() => api.put<LimitResponse>(path, { lift: true }))}
          >
            {t("providers.spend_limit.lift")}
          </Button>
        ) : null}
        {state?.limit != null ? (
          <Button
            type="button"
            size="sm"
            variant="ghost"
            className="text-destructive"
            disabled={busy}
            onClick={() => void run(() => api.delete<LimitResponse>(path), draft)}
          >
            {t("providers.spend_limit.remove")}
          </Button>
        ) : null}
      </div>
    </details>
  );
}
