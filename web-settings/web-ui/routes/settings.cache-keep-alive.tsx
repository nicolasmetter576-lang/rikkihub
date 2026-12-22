import { useSettingsRead } from "@overlay/hooks/use-settings-read";
import { useSettingsDraft, queueSetting } from "@overlay/hooks/use-settings-draft";
import { SettingsReadStatus } from "@overlay/components/settings/settings-ui";
import * as React from "react";

import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { Switch } from "~/components/ui/switch";
import { extractErrorMessage } from "~/lib/error";
import {
  SettingsField,
  SettingsPageHeader,
} from "@overlay/components/settings/settings-ui";
import {
  fetchCacheKeepAlive,
  parsePositiveInt,
  updateCacheKeepAlive,
  validateCacheKeepAlive,
} from "@overlay/lib/cache-keep-alive";
import type { CacheKeepAliveConfig } from "@overlay/types/settings";

export type CacheKeepAliveTimingError = "interval" | "max" | "max_le_interval";

export type CacheKeepAliveTimingPatchResult =
  | { ok: true; patch: Pick<Partial<CacheKeepAliveConfig>, "intervalSeconds" | "maxDurationMinutes"> }
  | { ok: false; error: CacheKeepAliveTimingError | "unchanged" };

const TIMING_ERROR_KEYS: Record<CacheKeepAliveTimingError, string> = {
  interval: "cache_keep_alive.error_interval",
  max: "cache_keep_alive.error_max_duration",
  max_le_interval: "cache_keep_alive.error_max_le_interval",
};

/**
 * Resolve the PUT payload for timing fields only (never includes `enabled`).
 * When `config` is unknown, both timing fields must be explicitly provided so
 * defaults are never silently written over unknown saved values.
 */
export function resolveCacheKeepAliveTimingPatch({
  config,
  intervalDraft,
  durationDraft,
}: {
  config: CacheKeepAliveConfig | undefined;
  intervalDraft: string | undefined;
  durationDraft: string | undefined;
}): CacheKeepAliveTimingPatchResult {
  const intervalText = intervalDraft ?? (config ? String(config.intervalSeconds) : "");
  const maxDurationText = durationDraft ?? (config ? String(config.maxDurationMinutes) : "");

  const intervalSeconds = parsePositiveInt(intervalText);
  if (intervalSeconds === null) return { ok: false, error: "interval" };

  const maxDurationMinutes = parsePositiveInt(maxDurationText);
  if (maxDurationMinutes === null) return { ok: false, error: "max" };

  const invalid = validateCacheKeepAlive(intervalSeconds, maxDurationMinutes);
  if (invalid !== null) return { ok: false, error: invalid };

  if (!config) {
    return { ok: true, patch: { intervalSeconds, maxDurationMinutes } };
  }

  const patch: Pick<Partial<CacheKeepAliveConfig>, "intervalSeconds" | "maxDurationMinutes"> = {
    ...(intervalDraft !== undefined && { intervalSeconds }),
    ...(durationDraft !== undefined && { maxDurationMinutes }),
  };
  if (patch.intervalSeconds === undefined && patch.maxDurationMinutes === undefined) {
    return { ok: false, error: "unchanged" };
  }
  return { ok: true, patch };
}

export default function SettingsCacheKeepAlivePage() {
  const { t } = useTranslation("settings");
  const { config, setConfig, error, retry } = useSettingsRead("cache-keep-alive", fetchCacheKeepAlive);
  const [interval, setIntervalText] = useSettingsDraft<string | undefined>("cache-interval", undefined);
  const [duration, setMaxDurationText] = useSettingsDraft<string | undefined>("cache-duration", undefined);
  const [readFailed, setReadFailed] = React.useState(false);
  const [saving, setSaving] = React.useState(false);
  const [timingError, setTimingError] = React.useState<CacheKeepAliveTimingError | null>(null);
  const [switchDraft, setSwitchDraft] = React.useState<boolean>();

  React.useEffect(() => {
    if (config) setReadFailed(false);
    else if (error) setReadFailed(true);
  }, [config, error]);

  const unknown = !config && (Boolean(error) || readFailed || interval !== undefined || duration !== undefined);
  const intervalText = interval ?? (config ? String(config.intervalSeconds) : "");
  const maxDurationText = duration ?? (config ? String(config.maxDurationMinutes) : "");
  const hasDraftDiff = Boolean(
    config &&
      ((interval !== undefined && interval !== String(config.intervalSeconds)) ||
        (duration !== undefined && duration !== String(config.maxDurationMinutes))),
  );

  const handleRetry = React.useCallback(() => {
    void retry();
  }, [retry]);

  const handleEnabledChange = (enabled: boolean) => {
    const fromUnknown = !config;
    setSwitchDraft(enabled);
    void queueSetting("cache", () => updateCacheKeepAlive({ enabled }))
      .then((next) => {
        setConfig(next);
        if (fromUnknown) toast.success(t("cache_keep_alive.saved"));
      })
      .catch((reason) => toast.error(extractErrorMessage(reason, t("common.save_failed"))))
      .finally(() => setSwitchDraft((current) => (current === enabled ? undefined : current)));
  };

  const handleSave = React.useCallback(async () => {
    const result = resolveCacheKeepAliveTimingPatch({
      config,
      intervalDraft: interval,
      durationDraft: duration,
    });
    if (!result.ok) {
      if (result.error !== "unchanged") {
        setTimingError(result.error);
        toast.error(t(TIMING_ERROR_KEYS[result.error]));
      }
      return;
    }

    const submittedInterval = interval;
    const submittedDuration = duration;
    setTimingError(null);
    setSaving(true);
    try {
      setConfig(await queueSetting("cache", () => updateCacheKeepAlive(result.patch)));
      setIntervalText((current) => (current === submittedInterval ? undefined : current));
      setMaxDurationText((current) => (current === submittedDuration ? undefined : current));
      toast.success(t("cache_keep_alive.saved"));
    } catch (reason) {
      toast.error(extractErrorMessage(reason, String(reason)));
    } finally {
      setSaving(false);
    }
  }, [config, interval, duration, setConfig, setIntervalText, setMaxDurationText, t]);

  if (!config && !unknown) {
    return (
      <div className="space-y-6">
        <SettingsPageHeader title={t("cache_keep_alive.title")} />
        <SettingsReadStatus error={error} retry={handleRetry} />
      </div>
    );
  }

  return (
    <div className="space-y-6">
      <SettingsPageHeader title={t("cache_keep_alive.title")} />
      {config ? (
        <SettingsReadStatus error={error} retry={handleRetry} stale />
      ) : (
        <div className="space-y-1.5">
          <p className="text-sm font-medium">{t("cache_keep_alive.unknown")}</p>
          <SettingsReadStatus error={error} retry={handleRetry} />
        </div>
      )}

      <div className="space-y-4 rounded-xl border p-3">
        {config ? (
          <div className="flex items-center justify-between gap-3">
            <div className="space-y-0.5">
              <label className="cursor-pointer text-sm" htmlFor="cache-keep-alive">{t("cache_keep_alive.enable")}</label>
              <p className="text-xs text-muted-foreground">{t("cache_keep_alive.enable_desc")}</p>
            </div>
            <Switch
              id="cache-keep-alive"
              aria-label={t("cache_keep_alive.enable")}
              checked={switchDraft ?? config.enabled}
              onCheckedChange={handleEnabledChange}
            />
          </div>
        ) : (
          <div className="space-y-2 border-b pb-3">
            <div className="space-y-0.5">
              <div className="flex flex-wrap items-center gap-2">
                <span className="text-sm font-medium">{t("cache_keep_alive.enable")}</span>
                <Badge variant="secondary">{t("cache_keep_alive.status_unknown")}</Badge>
              </div>
              <p className="text-xs text-muted-foreground">{t("cache_keep_alive.enable_desc")}</p>
            </div>
            <div className="flex flex-wrap items-center gap-2">
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={switchDraft === true}
                onClick={() => handleEnabledChange(true)}
              >
                {switchDraft === true ? t("common.saving") : t("cache_keep_alive.turn_on")}
              </Button>
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={switchDraft === false}
                onClick={() => handleEnabledChange(false)}
              >
                {switchDraft === false ? t("common.saving") : t("cache_keep_alive.turn_off")}
              </Button>
            </div>
            <p className="text-xs text-muted-foreground">{t("cache_keep_alive.switch_only_hint")}</p>
          </div>
        )}

        <div className="space-y-3">
          {!config ? (
            <p className="text-xs text-muted-foreground">{t("cache_keep_alive.timing_unknown_hint")}</p>
          ) : null}

          <div className="grid gap-3 md:grid-cols-2">
            <SettingsField
              label={t("cache_keep_alive.interval")}
              hint={
                config && interval !== undefined && interval !== String(config.intervalSeconds)
                  ? `${t("cache_keep_alive.saved_interval", { value: config.intervalSeconds })} · ${t("cache_keep_alive.interval_desc")}`
                  : t("cache_keep_alive.interval_desc")
              }
            >
              <Input
                type="number"
                min={1}
                placeholder={!config ? t("cache_keep_alive.interval_placeholder") : undefined}
                aria-invalid={timingError === "interval" || timingError === "max_le_interval"}
                value={intervalText}
                onChange={(event) => {
                  const next = event.target.value;
                  setIntervalText(!config && next === "" ? undefined : next);
                  setTimingError(null);
                }}
              />
            </SettingsField>
            <SettingsField
              label={t("cache_keep_alive.max_duration")}
              hint={
                config && duration !== undefined && duration !== String(config.maxDurationMinutes)
                  ? `${t("cache_keep_alive.saved_max_duration", { value: config.maxDurationMinutes })} · ${t("cache_keep_alive.max_duration_desc")}`
                  : t("cache_keep_alive.max_duration_desc")
              }
            >
              <Input
                type="number"
                min={1}
                placeholder={!config ? t("cache_keep_alive.max_duration_placeholder") : undefined}
                aria-invalid={timingError === "max" || timingError === "max_le_interval"}
                value={maxDurationText}
                onChange={(event) => {
                  const next = event.target.value;
                  setMaxDurationText(!config && next === "" ? undefined : next);
                  setTimingError(null);
                }}
              />
            </SettingsField>
          </div>

          {timingError ? (
            <p role="alert" className="text-xs text-destructive">{t(TIMING_ERROR_KEYS[timingError])}</p>
          ) : null}

          <div className="flex flex-wrap items-center gap-2">
            <Button
              type="button"
              size="sm"
              disabled={saving || (interval === undefined && duration === undefined)}
              onClick={() => {
                void handleSave();
              }}
            >
              {saving ? t("common.saving") : t("cache_keep_alive.save_times")}
            </Button>
            {hasDraftDiff ? (
              <Button
                type="button"
                size="sm"
                variant="ghost"
                disabled={saving}
                onClick={() => {
                  setIntervalText(undefined);
                  setMaxDurationText(undefined);
                  setTimingError(null);
                }}
              >
                {t("cache_keep_alive.reset_draft")}
              </Button>
            ) : null}
          </div>
        </div>
      </div>

      <p className="text-xs text-muted-foreground">{t("cache_keep_alive.note")}</p>
    </div>
  );
}
