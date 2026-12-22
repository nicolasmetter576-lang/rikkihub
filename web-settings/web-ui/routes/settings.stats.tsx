import { formatEpochMillis } from "@overlay/lib/storage-utils";
import * as React from "react";

import { ChevronDown, ChevronRight, RefreshCw, Trash2 } from "lucide-react";
import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import { Spinner } from "~/components/ui/spinner";
import { cn } from "~/lib/utils";
import { useSettingsStore } from "~/stores";
import { ConfirmDeleteDialog, SettingsPageHeader, SettingsReadStatus, reportSettingsError } from "@overlay/components/settings/settings-ui";
import {
  USAGE_RANGES,
  cacheHitRate,
  buildHeatmapWeeks,
  formatCost,
  formatCount,
  formatPercent,
  formatTokens,
  isFullyPriced,
  quotaLeft,
  statsApi,
  type QuotaEstimate,
  type StatsResponse,
  type UsageAmount,
  type UsageModelStat,
  type UsageProviderStat,
  type UsageRange,
  type UsageStatsReport,
} from "@overlay/lib/stats";

/** 与 UsageStatsService.MIN_DROP_FOR_ESTIMATE 一致 */
const MIN_DROP_FOR_ESTIMATE = 0.05;

export default function StatsPage() {
  const { t } = useTranslation("settings");
  const [range, setRange] = React.useState<UsageRange>("D30");
  const [trendPinned, setTrendPinned] = React.useState<string>();
  const [data, setData] = React.useState<StatsResponse | null>(null);
  const [loading, setLoading] = React.useState(true);
  const [readError, setReadError] = React.useState<unknown>();
  const pending = React.useRef<AbortController | null>(null);
  const providers = useSettingsStore((state) => state.settings?.providers);

  const load = React.useCallback(
    async (next: UsageRange, refreshQuota = true) => {
      pending.current?.abort();
      const controller = new AbortController();
      pending.current = controller;
      setLoading(true);
      try {
        const result = await statsApi.get(next, controller.signal, refreshQuota);
        if (!controller.signal.aborted) { setData(result); setReadError(undefined); }
      } catch (error) {
        if (!controller.signal.aborted) setReadError(error);
      } finally {
        if (!controller.signal.aborted) setLoading(false);
      }
    },
    [],
  );

  React.useEffect(() => {
    void load(range);
    const timer = window.setInterval(() => {
      if (document.visibilityState === "visible") void load(range, false);
    }, 15_000);
    return () => {
      window.clearInterval(timer);
      pending.current?.abort();
    };
  }, [load, range, providers]);

  const [deletion, setDeletion] = React.useState<StatsDeletion | null>(null);
  const [deleting, setDeleting] = React.useState(false);
  const confirmDeletion = async () => {
    if (!deletion) return;
    setDeleting(true);
    try {
      if (deletion.kind === "model") await statsApi.deleteModel(deletion.key);
      else await statsApi.deleteProvider(deletion.providerId);
      setDeletion(null);
      await load(range);
    } catch (error) {
      reportSettingsError(error, t("stats.delete_failed"));
    } finally {
      setDeleting(false);
    }
  };

  const report = data?.report.range === range ? data.report : null;

  return (
    <div className="space-y-4">
      <SettingsPageHeader
        title={t("stats.title")}
        description={t("stats.description")}
        actions={
          <Button variant="outline" size="sm" onClick={() => void load(range)} disabled={loading}>
            {loading ? <Spinner className="size-4" /> : <RefreshCw className="size-4" />}
            {t("stats.refresh")}
          </Button>
        }
      />

      <div className="grid grid-cols-4 gap-1 rounded-lg border p-1" role="tablist">
        {USAGE_RANGES.map((option) => (
          <button
            key={option.value}
            type="button"
            role="tab"
            aria-selected={range === option.value}
            onClick={() => setRange(option.value)}
            className={cn(
              "rounded-md px-2 py-1.5 text-sm transition",
              range === option.value
                ? "bg-primary text-primary-foreground"
                : "text-muted-foreground hover:bg-accent hover:text-foreground",
            )}
          >
            {t(`stats.range.${option.value}`)}
          </button>
        ))}
      </div>

      {readError ? <SettingsReadStatus error={readError} retry={() => void load(range)} stale={!!report} /> : null}
      {!report ? loading ? (
        <div className="flex justify-center py-12">
          <Spinner />
        </div>
      ) : null : (
        <>
          <SummaryCard report={report} />
          <TrendCard report={report} pinned={trendPinned} onPin={setTrendPinned} />
          {report.providers.length > 0 ? <ProvidersCard report={report} onDelete={setDeletion} /> : null}
          {report.models.length > 0 ? <ModelsCard report={report} onDelete={setDeletion} /> : null}
          {report.sources.length > 0 ? <SourcesCard report={report} /> : null}
          {data ? <HeatmapCard requestsPerDay={data.overview.requestsPerDay} /> : null}
          {data ? (
            <div className="grid grid-cols-3 gap-2">
              <OverviewCell label={t("stats.conversations")} value={formatCount(data.overview.conversations)} />
              <OverviewCell label={t("stats.messages")} value={formatCount(data.overview.messages)} />
              <OverviewCell label={t("stats.launches")} value={formatCount(data.overview.launchCount)} />
            </div>
          ) : null}
        </>
      )}
      <ConfirmDeleteDialog
        open={deletion !== null}
        onOpenChange={(open) => {
          if (!open) setDeletion(null);
        }}
        title={t("stats.delete_usage")}
        description={t(deletion?.kind === "provider" ? "stats.delete_provider_confirm" : "stats.delete_model_confirm", {
          name: deletion?.name ?? "",
        })}
        loading={deleting}
        onConfirm={confirmDeletion}
      />
    </div>
  );
}

/** A deletion waiting for the user's confirmation: every usage record of one model row or one provider. */
type StatsDeletion =
  | { kind: "model"; key: string; name: string }
  | { kind: "provider"; providerId: string | null; name: string };

function DeleteUsageButton({ onClick }: { onClick: () => void }) {
  const { t } = useTranslation("settings");
  return (
    <Button
      type="button"
      variant="ghost"
      size="icon"
      className="size-7 shrink-0 text-muted-foreground"
      aria-label={t("stats.delete_usage")}
      onClick={onClick}
    >
      <Trash2 className="size-4" />
    </Button>
  );
}

function Section({ title, children }: { title?: string; children: React.ReactNode }) {
  return (
    <section className="space-y-3 rounded-xl border bg-card p-3">
      {title ? <h2 className="text-base font-semibold">{title}</h2> : null}
      {children}
    </section>
  );
}

function SummaryCard({ report }: { report: UsageStatsReport }) {
  const { t } = useTranslation("settings");
  const total = report.total;
  const apiAmount = { ...total };
  for (const { kind, amount } of report.providers) {
    if (kind !== "CLI") continue;
    apiAmount.totalTokens -= amount.totalTokens;
    apiAmount.promptTokens -= amount.promptTokens;
    apiAmount.completionTokens -= amount.completionTokens;
  }
  let costNote = t("stats.cost");
  if (!apiAmount.totalTokens && total.totalTokens) costNote = t("cli:noBill");
  else if (apiAmount.totalTokens > 0 && total.pricedTokens === 0) costNote = t("stats.cost_none");
  else if (apiAmount.totalTokens > 0 && !isFullyPriced(apiAmount)) {
    costNote = t("stats.cost_partial", { percent: formatPercent(total.pricedTokens / (apiAmount.promptTokens + apiAmount.completionTokens)) });
  }
  return (
    <Section>
      <div className="text-sm text-muted-foreground">{t("stats.total_tokens")}</div>
      <div className="text-4xl font-semibold tabular-nums" data-testid="stats-total-tokens">
        {formatTokens(total.totalTokens)}
      </div>
      <div>
        <div className="text-xl font-semibold text-primary" data-testid="stats-total-cost">
          {total.pricedTokens > 0 ? formatCost(total.cost) : "—"}
        </div>
        <div className="text-xs text-muted-foreground">{costNote}</div>
      </div>
      <div className="grid grid-cols-3 gap-3 border-t pt-3">
        <Cell label={t("stats.requests")} value={formatCount(total.requests)} />
        <Cell label={t("stats.input")} value={formatTokens(total.promptTokens)} />
        <Cell label={t("stats.output")} value={formatTokens(total.completionTokens)} />
        <Cell label={t("stats.cached")} value={formatTokens(total.cachedTokens)} />
        <Cell label={t("stats.cache_hit_rate")} value={formatPercent(cacheHitRate(total))} />
      </div>
    </Section>
  );
}

function Cell({ label, value }: { label: string; value: string }) {
  return (
    <div className="min-w-0">
      <div className="truncate text-base font-medium tabular-nums">{value}</div>
      <div className="truncate text-xs text-muted-foreground">{label}</div>
    </div>
  );
}

function OverviewCell({ label, value }: { label: string; value: string }) {
  return (
    <div className="rounded-xl border bg-card p-3">
      <div className="text-lg font-semibold tabular-nums">{value}</div>
      <div className="text-xs text-muted-foreground">{label}</div>
    </div>
  );
}

const DAY_BUCKET_RE = /^(\d{4})-(\d{2})-(\d{2})$/;
const MONTH_BUCKET_RE = /^(\d{4})-(\d{2})$/;

function parseBucketSpan(bucket: string): [number, number] | null {
  const day = DAY_BUCKET_RE.exec(bucket);
  if (day) {
    const year = Number(day[1]);
    const month = Number(day[2]);
    const date = Number(day[3]);
    const ms = Date.UTC(year, month - 1, date);
    const check = new Date(ms);
    if (check.getUTCFullYear() !== year || check.getUTCMonth() !== month - 1 || check.getUTCDate() !== date) {
      return null;
    }
    return [ms, ms];
  }
  const monthMatch = MONTH_BUCKET_RE.exec(bucket);
  if (monthMatch) {
    const year = Number(monthMatch[1]);
    const month = Number(monthMatch[2]);
    if (month < 1 || month > 12) return null;
    return [Date.UTC(year, month - 1, 1), Date.UTC(year, month, 0)];
  }
  return null;
}

export function resolveActiveDate(dates: readonly string[], pinned?: string): string | undefined {
  if (dates.length === 0) return undefined;
  if (!pinned) return dates[dates.length - 1];
  if (dates.includes(pinned)) return pinned;

  const target = parseBucketSpan(pinned);
  if (!target) return dates[dates.length - 1];

  let bestDate: string | undefined;
  let bestDistance = Infinity;
  let bestEnd = -Infinity;
  for (const date of dates) {
    const span = parseBucketSpan(date);
    if (!span) continue;
    const distance =
      target[1] < span[0] ? span[0] - target[1] :
      span[1] < target[0] ? target[0] - span[1] :
      0;
    if (distance < bestDistance || (distance === bestDistance && span[1] > bestEnd)) {
      bestDistance = distance;
      bestEnd = span[1];
      bestDate = date;
    }
  }
  return bestDate ?? dates[dates.length - 1];
}

function useDateSelection(
  dates: string[],
  columns: number,
  controlled?: { pinned?: string; onPin: (date: string) => void },
) {
  const [localPinned, setLocalPinned] = React.useState<string>();
  const rangeKey = `${dates.length}:${dates[0] ?? ""}:${dates[dates.length - 1] ?? ""}`;
  const [preview, setPreview] = React.useState<{ key: string; date: string }>();
  const pinned = controlled ? controlled.pinned : localPinned;
  const setPinned = controlled ? controlled.onPin : setLocalPinned;
  const active = resolveActiveDate(dates, pinned);
  const activePreview = preview && preview.key === rangeKey && dates.includes(preview.date) ? preview.date : undefined;
  const selected = activePreview ?? active;
  const buttons = React.useRef(new Map<string, HTMLButtonElement>());
  const props = (date: string) => ({
    ref: (button: HTMLButtonElement | null) => {
      if (button) buttons.current.set(date, button);
      else buttons.current.delete(date);
    },
    tabIndex: date === active ? 0 : -1,
    "aria-pressed": date === active,
    onClick: () => { setPreview(undefined); setPinned(date); },
    onPointerEnter: (event: React.PointerEvent) => { if (event.pointerType === "mouse") setPreview({ key: rangeKey, date }); },
    onPointerLeave: () => setPreview((current) => (current?.date === date ? undefined : current)),
    onKeyDown: (event: React.KeyboardEvent) => {
      const index = dates.indexOf(date);
      if (index < 0) return;
      const targets: Record<string, number> = {
        ArrowLeft: index - columns, ArrowRight: index + columns,
        ArrowUp: index - 1, ArrowDown: index + 1,
        Home: 0, End: dates.length - 1,
      };
      const next = targets[event.key];
      if (next === undefined) return;
      event.preventDefault();
      const target = dates[Math.min(dates.length - 1, Math.max(0, next))];
      setPreview(undefined);
      setPinned(target);
      buttons.current.get(target)?.focus();
    },
  });
  return { selected, props };
}

function TrendCard({
  report,
  pinned,
  onPin,
}: {
  report: UsageStatsReport;
  pinned?: string;
  onPin: (date: string) => void;
}) {
  const { t } = useTranslation("settings");
  const buckets = report.trend;
  const { selected, props } = useDateSelection(buckets.map((item) => item.bucket), 1, { pinned, onPin });
  const max = Math.max(0, ...buckets.map((b) => b.amount.totalTokens));
  const current = buckets.find(item => item.bucket === selected);
  return (
    <Section title={t("stats.trend")}>
      {max === 0 ? (
        <p className="text-sm text-muted-foreground">{t("stats.trend_empty")}</p>
      ) : (
        <>
          {current ? (
            <div role="status" className="flex items-baseline justify-between gap-2 text-sm">
              <span className="text-muted-foreground">{current.bucket}</span>
              <span className="font-medium tabular-nums">
                {formatTokens(current.amount.totalTokens)}
                {current.amount.pricedTokens > 0 ? ` · ${formatCost(current.amount.cost)}` : ""}
                {` · ${t("stats.requests_count", { count: formatCount(current.amount.requests) })}`}
              </span>
            </div>
          ) : null}
          <div className="flex h-32 items-end gap-px" data-testid="stats-trend">
            {buckets.map(bucket => {
              const value = bucket.amount.totalTokens;
              const height = value > 0 ? Math.max(2, (value / max) * 100) : 0;
              return (
                <button
                  key={bucket.bucket}
                  type="button"
                  title={`${bucket.bucket}: ${formatTokens(value)}`}
                  aria-label={`${bucket.bucket} · ${formatTokens(value)}`}
                  {...props(bucket.bucket)}
                  className="flex h-full min-w-0 flex-1 items-end rounded-sm bg-muted"
                >
                  <span
                    className={cn("block w-full rounded-sm", bucket.bucket === selected ? "bg-primary" : "bg-primary/40")}
                    style={{ height: `${height}%` }}
                  />
                </button>
              );
            })}
          </div>
          <div className="flex justify-between text-xs text-muted-foreground">
            <span>{buckets[0]?.bucket}</span>
            <span>{buckets[buckets.length - 1]?.bucket}</span>
          </div>
        </>
      )}
    </Section>
  );
}

function Bar({ value, max }: { value: number; max: number }) {
  return (
    <div className="h-1 w-full overflow-hidden rounded-full bg-muted">
      <div className="h-full rounded-full bg-primary" style={{ width: `${Math.min(100, (value / Math.max(1, max)) * 100)}%` }} />
    </div>
  );
}

function AmountText({ amount, local }: { amount: UsageAmount; local?: boolean }) {
  const { t } = useTranslation("cli");
  if (local) return <div className="text-right text-xs tabular-nums">
    <p>{t("steps", { count: amount.requests })} · {t("tokens", { amount: formatTokens(amount.totalTokens) })}</p>
    {(!!amount.incompleteRequests || !amount.totalTokens) && <p className="text-muted-foreground">{t("unreported")}</p>}
  </div>;
  return (
    <div className="shrink-0 text-right">
      <div className="text-sm tabular-nums">{formatTokens(amount.totalTokens)}</div>
      {amount.pricedTokens > 0 ? (
        <div className="text-xs text-primary tabular-nums">{formatCost(amount.cost)}</div>
      ) : null}
    </div>
  );
}

function ProvidersCard({ report, onDelete }: { report: UsageStatsReport; onDelete: (deletion: StatsDeletion) => void }) {
  const { t } = useTranslation("settings");
  const max = Math.max(1, ...report.providers.map((p) => p.amount.totalTokens));
  return (
    <Section title={t("stats.providers")}>
      <div className="divide-y">
        {report.providers.map((provider) => (
          <ProviderRow
            key={provider.providerId ?? `${provider.kind}`}
            provider={provider}
            max={max}
            onDelete={() => onDelete({ kind: "provider", providerId: provider.providerId, name: providerLabel(provider, t) })}
          />
        ))}
      </div>
    </Section>
  );
}

function providerLabel(provider: UsageProviderStat, t: (key: string) => string): string {
  if (provider.kind === "UNKNOWN") return t("stats.provider_unknown");
  if (provider.kind === "DELETED") return t("stats.provider_deleted");
  return provider.kind === "CLI" ? provider.name + " · " + t("cli:tag") : provider.name;
}

function ProviderRow({ provider, max, onDelete }: { provider: UsageProviderStat; max: number; onDelete: () => void }) {
  const { t } = useTranslation("settings");
  // 订阅类提供商默认展开，额度一眼能看到
  const [open, setOpen] = React.useState(provider.quotas.length > 0);
  return (
    <div className="space-y-2 py-2" data-testid="stats-provider">
      <div className="flex w-full items-center gap-1">
        <button type="button" className="flex min-w-0 flex-1 items-center gap-2 text-left" onClick={() => setOpen(!open)}>
          {open ? <ChevronDown className="size-4 shrink-0" /> : <ChevronRight className="size-4 shrink-0" />}
          <span className="min-w-0 flex-1 truncate font-medium">{providerLabel(provider, t)}</span>
          <AmountText amount={provider.amount} local={provider.kind === "CLI"} />
        </button>
        <DeleteUsageButton onClick={onDelete} />
      </div>
      <Bar value={provider.amount.totalTokens} max={max} />
      {open ? (
        <div className="space-y-2 pl-6">
          {provider.quotas.map((quota) => (
            <QuotaBlock key={`${quota.window}-${quota.models.join(",")}`} quota={quota} />
          ))}
          {provider.quotas.length > 0 ? (
            <p className="text-xs text-muted-foreground">{t("stats.quota_note")}</p>
          ) : null}
          {provider.models.map((model) => (
            <ModelLine key={model.key || model.name} model={model} local={provider.kind === "CLI"} showProvider={false} />
          ))}
        </div>
      ) : null}
    </div>
  );
}

function quotaTitle(quota: QuotaEstimate, t: (key: string, options?: Record<string, unknown>) => string): string {
  if (quota.models.length > 0) return t("stats.quota_models", { models: quota.models.join("、") });
  if (quota.window === "daily") return t("stats.quota_daily");
  if (quota.window === "weekly" || quota.window === "secondary") return t("stats.quota_weekly");
  if (quota.window === "primary") return t("stats.quota_primary");
  return quota.window;
}

function QuotaBlock({ quota }: { quota: QuotaEstimate }) {
  const { t, i18n } = useTranslation("settings");
  const meta = [t("stats.quota_remaining", { percent: formatPercent(quota.remaining) })];
  if (quota.stale) meta.push(t("stats.quota_stale"));
  if (quota.resetAt) meta.push(t("stats.quota_reset", { time: formatEpochMillis(quota.resetAt, i18n.language) }));
  if (quota.accounts > 1) meta.push(t("stats.quota_accounts", { count: quota.accounts }));

  const full: string[] = [];
  if (quota.tokens) full.push(`${formatTokens(quota.tokens.perFull)} Token`);
  if (quota.cost) full.push(formatCost(quota.cost.perFull));
  if (quota.requests) full.push(t("stats.requests_count", { count: formatCount(quota.requests.perFull) }));
  const left: string[] = [];
  const leftTokens = quotaLeft(quota, quota.tokens);
  const leftCost = quotaLeft(quota, quota.cost);
  if (leftTokens != null) left.push(`${formatTokens(leftTokens)} Token`);
  if (leftCost != null) left.push(formatCost(leftCost));

  const likely = quota.likelyUnit ? quota[quota.likelyUnit] : null;

  return (
    <div className="space-y-1.5 rounded-lg border bg-muted/30 p-3" data-testid="stats-quota">
      <div className="text-sm font-medium">{quotaTitle(quota, t)}</div>
      {quota.boundaryUncertain ? <p className="text-xs text-muted-foreground">{t("stats.quota_boundary")}</p> : null}
      <div className="h-1.5 w-full overflow-hidden rounded-full bg-muted">
        <div className="h-full rounded-full bg-primary" style={{ width: `${Math.min(100, quota.remaining * 100)}%` }} />
      </div>
      <div className="text-xs text-muted-foreground">{meta.join(" · ")}</div>
      {!quota.enoughData ? (
        <p className="text-sm">
          {t("stats.quota_insufficient", {
            drop: formatPercent(quota.observedDrop),
            needed: formatPercent(MIN_DROP_FOR_ESTIMATE),
          })}
        </p>
      ) : (
        <>
          <p className="text-sm" data-testid="stats-quota-full">
            {t("stats.quota_full", { value: full.join(" ≈ ") })}
          </p>
          {left.length > 0 ? <p className="text-sm">{t("stats.quota_left", { value: left.join(" ≈ ") })}</p> : null}
          {likely && likely.variation != null && quota.likelyUnit ? (
            <p className="text-xs text-muted-foreground">
              {t("stats.quota_likely", {
                unit: t(`stats.quota_unit_${quota.likelyUnit}`),
                variation: formatPercent(likely.variation),
              })}
            </p>
          ) : null}
          <p className="text-xs text-muted-foreground">
            {t("stats.quota_based", { segments: quota.segments, drop: formatPercent(quota.observedDrop) })}
          </p>
        </>
      )}
    </div>
  );
}

function ModelLine({ model, showProvider, local, onDelete }: { local?: boolean; model: UsageModelStat; showProvider: boolean; onDelete?: () => void }) {
  const { t } = useTranslation("settings");
  const sub = [
    showProvider ? model.providerName : null,
    local ? t("cli:tag") : t("stats.requests_count", { count: formatCount(model.amount.requests) }),
    local || model.priced ? null : t("stats.no_price"),
  ].filter(Boolean);
  return (
    <div className="flex items-center gap-2">
      <div className="min-w-0 flex-1">
        <div className="truncate text-sm">{model.name || t("stats.model_unknown")}</div>
        <div className="truncate text-xs text-muted-foreground">{sub.join(" · ")}</div>
      </div>
      <AmountText amount={model.amount} local={local} />
      {onDelete ? <DeleteUsageButton onClick={onDelete} /> : null}
    </div>
  );
}

function ModelsCard({ report, onDelete }: { report: UsageStatsReport; onDelete: (deletion: StatsDeletion) => void }) {
  const localKeys = new Set(report.providers.filter(p => p.kind === "CLI").flatMap(p => p.models.map(m => m.key)));
  const { t } = useTranslation("settings");
  const [showAll, setShowAll] = React.useState(false);
  const max = Math.max(1, ...report.models.map((m) => m.amount.totalTokens));
  const models = showAll ? report.models : report.models.slice(0, 8);
  return (
    <Section title={t("stats.models")}>
      {models.map((model) => (
        <div key={model.key || model.name} className="space-y-1">
          <ModelLine
            model={model} local={localKeys.has(model.key)}
            showProvider
            onDelete={() => onDelete({ kind: "model", key: model.key, name: model.name || t("stats.model_unknown") })}
          />
          <Bar value={model.amount.totalTokens} max={max} />
        </div>
      ))}
      {report.models.length > 8 ? (
        <Button variant="ghost" size="sm" onClick={() => setShowAll(!showAll)}>
          {showAll ? t("stats.show_less") : t("stats.show_all", { count: report.models.length })}
        </Button>
      ) : null}
    </Section>
  );
}

function SourcesCard({ report }: { report: UsageStatsReport }) {
  const { t } = useTranslation("settings");
  const max = Math.max(1, ...report.sources.map((s) => s.amount.totalTokens));
  return (
    <Section title={t("stats.sources")}>
      {report.sources.map((source) => (
        <div key={source.source} className="space-y-1">
          <div className="flex items-center gap-2">
            <div className="min-w-0 flex-1">
              <div className="text-sm">{t(`stats.source.${source.source}`, { defaultValue: source.source })}</div>
              <div className="text-xs text-muted-foreground">
                {t("stats.requests_count", { count: formatCount(source.amount.requests) })}
              </div>
            </div>
            <AmountText amount={source.amount} />
          </div>
          <Bar value={source.amount.totalTokens} max={max} />
        </div>
      ))}
    </Section>
  );
}

function HeatmapCard({ requestsPerDay }: { requestsPerDay: Record<string, number> }) {
  const { t } = useTranslation("settings");
  const weeks = React.useMemo(() => buildHeatmapWeeks(new Date()), []);
  const { selected, props } = useDateSelection(weeks.flat().filter(day => !day.future).map(day => day.key), 7);
  const counts = Object.values(requestsPerDay).filter((c) => c > 0).sort((a, b) => a - b);
  const q = (p: number, fallback: number) => counts[Math.floor(counts.length * p)] ?? fallback;
  const [q1, q2, q3] = [q(0.25, 1), q(0.5, 2), q(0.75, 3)];
  const level = (count: number) => (count === 0 ? 0 : count <= q1 ? 1 : count <= q2 ? 2 : count <= q3 ? 3 : 4);
  const scrollRef = React.useRef<HTMLDivElement>(null);
  React.useEffect(() => {
    scrollRef.current?.scrollTo({ left: scrollRef.current.scrollWidth });
  }, []);
  return (
    <Section title={t("stats.heatmap")}>
      {selected && <div role="status" className="text-sm tabular-nums">
        {selected} · {t("stats.requests_count", { count: formatCount(requestsPerDay[selected] ?? 0) })}
      </div>}
      <div ref={scrollRef} tabIndex={-1} className="overflow-x-auto py-1">
        <div className="flex gap-[2px]">
          {weeks.map((week, wi) => (
            <div key={wi} className="flex flex-col gap-[2px]">
              {week.map((day) => {
                const count = day.future ? 0 : (requestsPerDay[day.key] ?? 0);
                const lv = day.future ? -1 : level(count);
                return (
                  <button
                    type="button"
                    key={day.key}
                    disabled={day.future}
                    aria-label={day.future ? undefined : `${day.key} · ${t("stats.requests_count", { count: formatCount(count) })}`}
                    {...(day.future ? {} : props(day.key))}
                    title={day.future ? undefined : `${day.key}: ${count}`}
                    className={cn(
                      "size-[11px] rounded-[2px]",
                      day.key === selected && "ring-1 ring-foreground",
                      lv < 0 && "bg-muted/30",
                      lv === 0 && "bg-muted",
                      lv === 1 && "bg-primary/25",
                      lv === 2 && "bg-primary/50",
                      lv === 3 && "bg-primary/75",
                      lv === 4 && "bg-primary",
                    )}
                  />
                );
              })}
            </div>
          ))}
        </div>
      </div>
    </Section>
  );
}