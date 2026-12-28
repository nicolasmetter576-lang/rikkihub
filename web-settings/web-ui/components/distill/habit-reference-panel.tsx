import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  Check,
  ChevronDown,
  ChevronUp,
  Copy,
  Loader2,
  RefreshCw,
  Square,
  Trash2,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import i18n from "~/i18n";
import { CliParameters } from "~/components/input/cli-catalog";
import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "~/components/ui/select";
import { Switch } from "~/components/ui/switch";
import { copyTextToClipboard } from "~/lib/clipboard";
import { chatChoice, choiceDetails, isCliModel } from "~/lib/cli-models";
import { getModelDisplayName } from "~/lib/display";
import { ApiError } from "~/services/api";
import { useSettingsStore } from "~/stores";
import { ModelField } from "@overlay/components/settings/model-field";
import { distillApi } from "@overlay/lib/distill";
import { DISTILL_QUERY_KEYS } from "@overlay/lib/distill-state";
import { cn } from "~/lib/utils";
import { BlockedActionButton, TOUCH_BTN_CLASS } from "./library-surface";
import type {
  DistillConfig,
  DistillHabitConfig,
  DistillHabitProfile,
  DistillHabitPrompt,
  DistillHabitRunState,
  DistillHabitSnapshot,
  DistillModelSelection,
} from "@overlay/lib/distill-types";
import zhCN from "@overlay/locales/zh-CN/distill-habit.json";
import enUS from "@overlay/locales/en-US/distill-habit.json";
import type { ModelChoice, ProviderModel, ReasoningLevel, Settings } from "@overlay/types/settings";
import { formatDistillApiError } from "./job-banner";

const NS = "distillHabit";

if (!i18n.hasResourceBundle("zh-CN", NS)) {
  i18n.addResourceBundle("zh-CN", NS, zhCN, true, true);
}
if (!i18n.hasResourceBundle("en-US", NS)) {
  i18n.addResourceBundle("en-US", NS, enUS, true, true);
}

const REASONING_LEVELS: readonly ReasoningLevel[] = [
  "off",
  "auto",
  "low",
  "medium",
  "high",
  "xhigh",
  "max",
];

const SAMPLE_COUNT_OPTIONS = [2, 3] as const;

const EMPTY_PROFILES: Record<string, DistillHabitProfile> = {};
const EMPTY_PROMPTS: DistillHabitPrompt[] = [];

const EMPTY_HABIT_CONFIG: DistillHabitConfig = {
  enabled: false,
  activeProfileKey: null,
  selectedWritingModel: null,
  samplesPerPrompt: 2,
  profiles: EMPTY_PROFILES,
};

const IDLE_RUN: DistillHabitRunState = {
  runId: "",
  status: "idle",
  stage: "idle",
  profileKey: null,
  model: null,
  samplesPerPrompt: 2,
  totalSamples: 0,
  completedSamples: 0,
  failedSamples: 0,
  usage: { state: "unknown" },
  errorCode: null,
  errorHttpStatus: null,
  startedAt: 0,
  updatedAt: 0,
  finishedAt: null,
};

function findProviderForModel(settings: Settings | null, modelId: string | null | undefined) {
  if (!settings || !modelId) return { provider: undefined, model: undefined };
  const provider = settings.providers.find((p) => p.models.some((m) => m.id === modelId));
  const model = provider?.models.find((m) => m.id === modelId);
  return { provider, model };
}

function isSiwcModel(settings: Settings | null, model: ProviderModel): boolean {
  if (!settings) return false;
  const overwriteType = (model.providerOverwrite as { type?: unknown } | null | undefined)?.type;
  if (overwriteType === "siwc") return true;
  const provider = settings.providers.find((p) => p.models.some((m) => m.id === model.id));
  return provider?.type === "siwc";
}

function buildModelSelection(
  settings: Settings | null,
  choice: ModelChoice,
  previousStreamOverride?: boolean | null,
): DistillModelSelection | null {
  if (!choice.modelId) return null;
  const { provider, model } = findProviderForModel(settings, choice.modelId);
  const effectiveType =
    (model?.providerOverwrite as { type?: string } | null | undefined)?.type ??
    provider?.type ??
    null;
  return {
    providerId: provider?.id ?? null,
    providerType: effectiveType,
    providerName: provider?.name ?? null,
    modelId: choice.modelId,
    modelName: model ? getModelDisplayName(model.displayName, model.modelId) : null,
    thinkingEffort: choice.cliEffort ?? null,
    streamOverride: effectiveType === "antigravity_cli" ? null : (previousStreamOverride ?? null),
  };
}

function normalizeEffortToken(effort: string | null | undefined): string {
  const trimmed = effort?.trim().toLowerCase();
  return trimmed && trimmed.length > 0 ? trimmed : "default";
}

function resolveProfileKey(
  settings: Settings | null,
  selection: DistillModelSelection | null | undefined,
): string | null {
  const inherited = chatChoice(settings);
  const explicitModelId = selection?.modelId?.trim() || null;
  const effectiveModelId = explicitModelId ?? inherited.modelId;
  if (!effectiveModelId) return null;

  const { provider, model } = findProviderForModel(settings, effectiveModelId);
  if (!provider || !model) {
    return `${selection?.providerId?.trim() ?? ""}|${effectiveModelId}|${normalizeEffortToken(selection?.thinkingEffort)}`;
  }

  const effectiveType =
    (model.providerOverwrite as { type?: string } | null | undefined)?.type ?? provider.type;
  let effectiveEffort: string | null = null;
  if (effectiveType === "antigravity_cli") {
    const cliCatalog = (provider as { catalog?: Record<string, { defaultEffortId?: string | null }> })
      .catalog;
    effectiveEffort =
      selection?.thinkingEffort?.trim() ||
      (!explicitModelId ? inherited.cliEffort?.trim() : null) ||
      cliCatalog?.[model.modelId]?.defaultEffortId?.trim() ||
      null;
  } else if (selection?.thinkingEffort?.trim()) {
    effectiveEffort = selection.thinkingEffort.trim().toLowerCase();
  } else if (model.abilities?.includes("REASONING")) {
    effectiveEffort = "auto";
  }

  return `${provider.id}|${model.id}|${normalizeEffortToken(effectiveEffort)}`;
}

function formatProfileModelLabel(
  model: DistillModelSelection,
  defaultEffortLabel: string,
): string {
  const effort = model.thinkingEffort?.trim() || defaultEffortLabel;
  return [
    model.providerName?.trim(),
    model.modelName?.trim() || model.modelId?.trim(),
    effort,
  ]
    .filter((part): part is string => Boolean(part))
    .join(" · ");
}

function formatProfileBody(profile: DistillHabitProfile): string {
  const parts: string[] = [];
  if (profile.summary.trim()) {
    parts.push(profile.summary.trim());
  }
  if (profile.stats.summaryText.trim()) {
    parts.push(`用词与句式统计：\n${profile.stats.summaryText.trim()}`);
  }
  return parts.join("\n\n");
}

function isProfileUsable(profile: DistillHabitProfile | null | undefined): boolean {
  if (!profile) return false;
  return Boolean(profile.summary.trim() || profile.stats.summaryText.trim());
}

function isRunActive(status: DistillHabitRunState["status"]): boolean {
  return status === "running" || status === "stopping";
}

export interface DistillHabitReferencePanelProps {
  config: DistillConfig;
  onConfigUpdated: (next: DistillConfig) => void;
}

export function DistillHabitReferencePanel({
  config,
  onConfigUpdated,
}: DistillHabitReferencePanelProps) {
  const { t, i18n: i18nInst } = useTranslation(NS);
  const { t: tDistill } = useTranslation("distill");
  const isZh = (i18nInst.language || "").toLowerCase().startsWith("zh");
  const settings = useSettingsStore((state) => state.settings);
  const queryClient = useQueryClient();

  const [expanded, setExpanded] = React.useState(false);
  const [busy, setBusy] = React.useState(false);
  const [expandedProfileKey, setExpandedProfileKey] = React.useState<string | null>(null);
  const [showFullPreview, setShowFullPreview] = React.useState(false);
  const [showPrompts, setShowPrompts] = React.useState(false);
  const [deleteKey, setDeleteKey] = React.useState<string | null>(null);
  const [deleting, setDeleting] = React.useState(false);

  const habitQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.habitReference(),
    queryFn: ({ signal }) => distillApi.getHabitReference({ signal }),
    retry: false,
    refetchInterval: (query) => {
      const status = query.state.data?.run?.status;
      return status && isRunActive(status) ? 1500 : false;
    },
  });

  const snapshot: DistillHabitSnapshot | null = habitQuery.data ?? null;
  const habit: DistillHabitConfig =
    snapshot?.config ?? config.habitReference ?? EMPTY_HABIT_CONFIG;
  const run: DistillHabitRunState = snapshot?.run ?? IDLE_RUN;
  const prompts: DistillHabitPrompt[] = snapshot?.prompts ?? EMPTY_PROMPTS;
  const enabledReferenceText = snapshot?.enabledHabitReference ?? "";

  // Sync DistillConfig cache when an active generation finishes.
  const prevRunStatusRef = React.useRef<DistillHabitRunState["status"]>(run.status);
  React.useEffect(() => {
    const prev = prevRunStatusRef.current;
    prevRunStatusRef.current = run.status;
    if (isRunActive(prev) && run.status === "completed") {
      void queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.config() });
      if (run.profileKey) {
        setExpandedProfileKey(run.profileKey);
      }
    }
  }, [queryClient, run.profileKey, run.status]);

  const activeProfile = habit.activeProfileKey
    ? (habit.profiles[habit.activeProfileKey] ?? null)
    : null;
  const activeProfileUsable = isProfileUsable(activeProfile);
  const resolvedKey = React.useMemo(
    () => resolveProfileKey(settings, habit.selectedWritingModel),
    [habit.selectedWritingModel, settings],
  );
  const matchedProfile = resolvedKey ? (habit.profiles[resolvedKey] ?? null) : null;
  const matchedProfileUsable = isProfileUsable(matchedProfile);
  const canEnable = activeProfileUsable || matchedProfileUsable;

  const writingModelId = habit.selectedWritingModel?.modelId ?? null;
  const writingEffort = habit.selectedWritingModel?.thinkingEffort ?? null;
  const inheritedChoice = chatChoice(settings);
  const effectiveModelChoice: ModelChoice = writingModelId
    ? { modelId: writingModelId, cliEffort: writingEffort }
    : inheritedChoice;
  const { provider: effectiveProvider, model: effectiveModel } = findProviderForModel(
    settings,
    effectiveModelChoice.modelId,
  );
  const effectiveCliDetails = choiceDetails(settings, effectiveModelChoice, (key) =>
    tDistill(`cli:${key}`, { defaultValue: key }),
  );
  const effectiveIsCli = isCliModel(settings, effectiveModelChoice.modelId);
  const effectiveIsSiwc =
    effectiveProvider?.type === "siwc" ||
    Boolean(effectiveModel && isSiwcModel(settings, effectiveModel));
  const effectiveSupportsReasoning =
    !effectiveIsCli && Boolean(effectiveModel?.abilities?.includes("REASONING"));
  const effectiveMissing = Boolean(
    writingModelId &&
      (!effectiveProvider ||
        !effectiveModel ||
        (!effectiveProvider.enabled && effectiveProvider.type !== "antigravity_cli")),
  );

  const running = isRunActive(run.status);
  const canGenerate =
    Boolean(effectiveProvider && effectiveModel) &&
    !effectiveIsSiwc &&
    !effectiveMissing &&
    !running &&
    !busy;
  const samplesPerPrompt =
    habit.samplesPerPrompt >= 1 && habit.samplesPerPrompt <= 4 ? habit.samplesPerPrompt : 2;

  const sortedProfiles = React.useMemo(
    () => Object.values(habit.profiles).sort((a, b) => b.updatedAt - a.updatedAt),
    [habit.profiles],
  );

  const defaultEffortLabel = t("effortDefault");

  const applySnapshotAndConfig = React.useCallback(
    (nextSnapshot: DistillHabitSnapshot, nextConfig?: DistillConfig | null) => {
      queryClient.setQueryData(DISTILL_QUERY_KEYS.habitReference(), nextSnapshot);
      if (nextConfig) {
        onConfigUpdated(nextConfig);
      }
    },
    [onConfigUpdated, queryClient],
  );

  const handleApiError = React.useCallback(
    (err: unknown) => {
      if (err instanceof ApiError && err.errorCode === "habit_job_already_active") {
        toast.error(t("errorAlreadyActive"));
        return;
      }
      toast.error(formatDistillApiError(tDistill, err, "settings.saveFailed", isZh));
    },
    [isZh, t, tDistill],
  );

  const handleUpdateHabitConfig = React.useCallback(
    async (
      payload: Parameters<typeof distillApi.updateHabitReferenceConfig>[0],
      showToast = false,
    ) => {
      setBusy(true);
      try {
        const res = await distillApi.updateHabitReferenceConfig(payload);
        applySnapshotAndConfig(res.snapshot, res.config);
        if (showToast) toast.success(t("saved"));
      } catch (err) {
        handleApiError(err);
      } finally {
        setBusy(false);
      }
    },
    [applySnapshotAndConfig, handleApiError, t],
  );

  const handleGenerate = React.useCallback(
    async (forceRegenerate: boolean) => {
      if (!canGenerate) return;
      setBusy(true);
      try {
        const res = await distillApi.generateHabitReference({
          writingModel: habit.selectedWritingModel ?? null,
          samplesPerPrompt,
          forceRegenerate,
        });
        applySnapshotAndConfig(res.snapshot, res.config);
        if (res.reused && res.profile) {
          setExpandedProfileKey(res.profile.key);
          toast.success(t("reused"));
        } else if (res.started && res.run?.profileKey) {
          setExpandedProfileKey(res.run.profileKey);
        }
      } catch (err) {
        handleApiError(err);
      } finally {
        setBusy(false);
      }
    },
    [
      applySnapshotAndConfig,
      canGenerate,
      habit.selectedWritingModel,
      handleApiError,
      samplesPerPrompt,
      t,
    ],
  );

  const handleStop = React.useCallback(async () => {
    setBusy(true);
    try {
      const next = await distillApi.stopHabitReference();
      queryClient.setQueryData(DISTILL_QUERY_KEYS.habitReference(), next);
    } catch (err) {
      handleApiError(err);
    } finally {
      setBusy(false);
    }
  }, [handleApiError, queryClient]);

  const handleDeleteProfile = React.useCallback(async () => {
    if (!deleteKey || deleting) return;
    setDeleting(true);
    try {
      const res = await distillApi.deleteHabitReferenceProfile(deleteKey);
      applySnapshotAndConfig(res.snapshot, res.config);
      if (expandedProfileKey === deleteKey) setExpandedProfileKey(null);
      setDeleteKey(null);
      toast.success(t("deleted"));
    } catch (err) {
      handleApiError(err);
    } finally {
      setDeleting(false);
    }
  }, [applySnapshotAndConfig, deleteKey, deleting, expandedProfileKey, handleApiError, t]);

  const handleCopy = React.useCallback(
    async (text: string) => {
      if (!text) return;
      try {
        await copyTextToClipboard(text);
        toast.success(t("copied"));
      } catch {
        toast.error(t("copyFailed"));
      }
    },
    [t],
  );

  const runStageLabel = React.useMemo(() => {
    if (run.status === "stopping") return t("stageStopping");
    if (run.status !== "running") return "";
    const done = run.completedSamples + run.failedSamples;
    if (run.stage === "writing") {
      return t("stageWriting", { done, total: run.totalSamples });
    }
    if (run.stage === "analyzing") return t("stageAnalyzing");
    if (run.stage === "summarizing") return t("stageSummarizing");
    return "";
  }, [run, t]);

  const summaryLine = React.useMemo(() => {
    if (running && runStageLabel) return runStageLabel;
    if (habit.enabled && activeProfile && activeProfileUsable) {
      return t("summaryActive", {
        label: formatProfileModelLabel(activeProfile.model, defaultEffortLabel),
      });
    }
    if (activeProfile && activeProfileUsable) {
      return t("summaryReadyOff", {
        label: formatProfileModelLabel(activeProfile.model, defaultEffortLabel),
      });
    }
    return t("summaryNone");
  }, [
    activeProfile,
    activeProfileUsable,
    defaultEffortLabel,
    habit.enabled,
    runStageLabel,
    running,
    t,
  ]);

  const isEffectivelyOn = habit.enabled && activeProfileUsable;

  return (
    <section
      className="space-y-3 rounded-xl border p-3.5"
      data-testid="distill-habit-reference-section"
    >
      {/* Compact Header */}
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="min-w-0 flex-1 space-y-0.5">
          <div className="flex flex-wrap items-center gap-2">
            <h2 className="text-base font-semibold">{t("title")}</h2>
            <Badge variant={isEffectivelyOn ? "default" : "secondary"}>
              {isEffectivelyOn ? t("statusOn") : t("statusOff")}
            </Badge>
          </div>
          <p className="truncate text-xs text-muted-foreground">{summaryLine}</p>
        </div>

        <div className="flex items-center gap-2">
          <Switch
            checked={isEffectivelyOn}
            disabled={!canEnable || busy}
            aria-label={t("enableLabel")}
            onCheckedChange={(checked) => void handleUpdateHabitConfig({ enabled: checked })}
          />
          <Button
            type="button"
            variant="outline"
            size="sm"
            onClick={() => setExpanded((prev) => !prev)}
          >
            {expanded ? <ChevronUp className="size-4" /> : <ChevronDown className="size-4" />}
            <span>{expanded ? t("collapse") : t("expand")}</span>
          </Button>
        </div>
      </div>

      {habitQuery.isError && (
        <div
          role="alert"
          className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
        >
          <span>{formatDistillApiError(tDistill, habitQuery.error, "common.loadFailed", isZh)}</span>
          <Button
            type="button"
            variant="outline"
            size="xs"
            onClick={() => void habitQuery.refetch()}
          >
            <RefreshCw className="size-3" />
            <span>{tDistill("common.retry")}</span>
          </Button>
        </div>
      )}

      {expanded && (
        <div className="space-y-4 border-t pt-3">
          <p className="text-xs text-muted-foreground">{t("description")}</p>

          {/* Optional Enable Row */}
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-muted/40 px-3 py-2">
            <div className="space-y-0.5">
              <div className="text-sm font-medium">{t("enableLabel")}</div>
              {!canEnable && <p className="text-xs text-muted-foreground">{t("enableHint")}</p>}
            </div>
            <Switch
              checked={isEffectivelyOn}
              disabled={!canEnable || busy}
              aria-label={t("enableLabel")}
              onCheckedChange={(checked) => void handleUpdateHabitConfig({ enabled: checked })}
            />
          </div>

          {/* Writing Model & Thinking Effort Selector */}
          <div className="space-y-3 rounded-lg border p-3">
            <div className="text-sm font-medium">{t("writingModel")}</div>

            <ModelField
              label={t("writingModel")}
              choice={{ modelId: writingModelId, cliEffort: writingEffort }}
              inherited={inheritedChoice}
              follow={t("modelFollowAssistant")}
              allow={(model) => !isSiwcModel(settings, model)}
              onChange={(choice) =>
                void handleUpdateHabitConfig({
                  updateSelectedWritingModel: true,
                  selectedWritingModel: buildModelSelection(
                    settings,
                    choice,
                    habit.selectedWritingModel?.streamOverride,
                  ),
                })
              }
            />

            {effectiveIsCli && (
              <CliParameters
                choice={effectiveModelChoice}
                onChange={(choice) =>
                  void handleUpdateHabitConfig({
                    updateSelectedWritingModel: true,
                    selectedWritingModel: buildModelSelection(settings, choice, null),
                  })
                }
              />
            )}

            {effectiveSupportsReasoning && !effectiveIsSiwc && !effectiveMissing && (
              <div className="flex flex-wrap items-center gap-2 text-xs">
                <span className="font-medium text-muted-foreground">{t("effortLabel")}</span>
                <Select
                  value={writingEffort ?? "__follow__"}
                  onValueChange={(next) =>
                    void handleUpdateHabitConfig({
                      updateSelectedWritingModel: true,
                      selectedWritingModel: buildModelSelection(
                        settings,
                        {
                          modelId: effectiveModelChoice.modelId,
                          cliEffort: next === "__follow__" ? null : next,
                        },
                        habit.selectedWritingModel?.streamOverride,
                      ),
                    })
                  }
                >
                  <SelectTrigger className="h-8 w-40" size="sm" aria-label={t("effortLabel")}>
                    <SelectValue />
                  </SelectTrigger>
                  <SelectContent>
                    <SelectItem value="__follow__">{t("effortFollow")}</SelectItem>
                    {REASONING_LEVELS.map((level) => (
                      <SelectItem key={level} value={level}>
                        {level}
                      </SelectItem>
                    ))}
                  </SelectContent>
                </Select>
              </div>
            )}

            {effectiveProvider && effectiveModel && !effectiveIsSiwc && !effectiveMissing && (
              <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-muted-foreground">
                <span>
                  {t("providerLabel")}:{" "}
                  <strong className="font-medium text-foreground">{effectiveProvider.name}</strong>
                </span>
                <span>
                  {t("modelLabel")}:{" "}
                  <strong className="font-medium text-foreground">
                    {getModelDisplayName(effectiveModel.displayName, effectiveModel.modelId)}
                  </strong>
                </span>
                {(effectiveCliDetails.suffix || effectiveSupportsReasoning) && (
                  <span>
                    {t("effortLabel")}:{" "}
                    <strong className="font-medium text-foreground">
                      {effectiveCliDetails.suffix || writingEffort || "auto"}
                    </strong>
                  </span>
                )}
              </div>
            )}

            {effectiveIsSiwc && (
              <div
                role="alert"
                className="flex items-start gap-2 rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200"
              >
                <AlertTriangle className="mt-0.5 size-4 shrink-0" />
                <span>{t("modelSiwcBlocked")}</span>
              </div>
            )}

            {effectiveMissing && (
              <p role="alert" className="text-xs text-destructive">
                {t("modelMissing")}
              </p>
            )}

            {/* Samples per prompt */}
            <div className="flex flex-wrap items-center gap-2 text-xs">
              <span className="font-medium text-muted-foreground">{t("samplesLabel")}</span>
              <div className="flex flex-wrap gap-1.5">
                {SAMPLE_COUNT_OPTIONS.map((count) => {
                  const totalReqs = (prompts.length || 5) * count + 1;
                  return (
                    <Button
                      key={count}
                      type="button"
                      size="xs"
                      variant={samplesPerPrompt === count ? "secondary" : "outline"}
                      aria-pressed={samplesPerPrompt === count}
                      className={cn(
                        TOUCH_BTN_CLASS,
                        samplesPerPrompt === count && "border-primary/40 bg-primary/15 text-primary",
                      )}
                      disabled={running || busy}
                      onClick={() => void handleUpdateHabitConfig({ samplesPerPrompt: count })}
                    >
                      {t("samplesOption", { count, requests: totalReqs })}
                    </Button>
                  );
                })}
              </div>
            </div>

            {matchedProfileUsable && (
              <p className="rounded-md bg-secondary/50 px-2.5 py-1.5 text-xs text-secondary-foreground">
                {t("matchExists")}
              </p>
            )}

            {/* Generate / Reuse / Regenerate / Stop Actions */}
            <div className="flex flex-wrap items-center gap-2">
              {matchedProfileUsable && matchedProfile ? (
                <>
                  {habit.activeProfileKey !== matchedProfile.key && (
                    <Button
                      type="button"
                      size="sm"
                      disabled={!canGenerate}
                      onClick={() => void handleGenerate(false)}
                    >
                      <Check className="size-4" />
                      <span>{t("reuse")}</span>
                    </Button>
                  )}
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    disabled={!canGenerate}
                    onClick={() => void handleGenerate(true)}
                  >
                    <RefreshCw className="size-3.5" />
                    <span>{t("regenerate")}</span>
                  </Button>
                </>
              ) : (
                <BlockedActionButton
                  type="button"
                  variant="secondary"
                  size="sm"
                  busy={running || busy}
                  blockedReason={
                    !effectiveProvider || !effectiveModel
                      ? t("modelMissing")
                      : effectiveIsSiwc
                        ? t("modelSiwcBlocked")
                        : effectiveMissing
                          ? t("modelMissing")
                          : null
                  }
                  onClick={() => void handleGenerate(false)}
                >
                  <span>{t("generate")}</span>
                </BlockedActionButton>
              )}

              {running && (
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={run.status === "stopping" || busy}
                  onClick={() => void handleStop()}
                >
                  <Square className="size-3.5" />
                  <span>{t("stop")}</span>
                </Button>
              )}
            </div>
          </div>

          {/* Progress / Error Banner */}
          {running && (
            <div
              role="status"
              className="space-y-2 rounded-lg border border-primary/30 bg-primary/5 px-3 py-2.5 text-xs"
            >
              <div className="flex items-center gap-2 font-medium">
                <Loader2 className="size-3.5 motion-safe:animate-spin" />
                <span>{runStageLabel}</span>
              </div>
              {run.stage === "writing" && run.totalSamples > 0 && (
                <div className="h-1.5 w-full overflow-hidden rounded-full bg-muted">
                  <div
                    className="h-full bg-primary transition-all"
                    style={{
                      width: `${Math.min(
                        100,
                        Math.round(
                          ((run.completedSamples + run.failedSamples) / run.totalSamples) * 100,
                        ),
                      )}%`,
                    }}
                  />
                </div>
              )}
            </div>
          )}

          {run.status === "failed" && run.errorCode && (
            <div
              role="alert"
              className="rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
            >
              {run.errorCode === "habit_job_already_active"
                ? t("errorAlreadyActive")
                : formatDistillApiError(
                    tDistill,
                    new ApiError("Habit error", run.errorHttpStatus ?? 500, run.errorCode),
                    "settings.saveFailed",
                    isZh,
                  )}
            </div>
          )}

          {/* Saved Profiles */}
          <div className="space-y-2">
            <h3 className="text-sm font-medium">
              {t("savedProfilesTitle", { count: sortedProfiles.length })}
            </h3>

            {sortedProfiles.length === 0 ? (
              <p className="text-xs text-muted-foreground">{t("savedProfilesEmpty")}</p>
            ) : (
              <div className="space-y-2">
                {sortedProfiles.map((profile) => {
                  const isSelected = profile.key === habit.activeProfileKey;
                  const isProfileOpen = expandedProfileKey === profile.key;
                  const body = formatProfileBody(profile);
                  return (
                    <div
                      key={profile.key}
                      className={`space-y-2 rounded-lg border p-2.5 ${
                        isSelected ? "border-primary/60 bg-primary/5" : ""
                      }`}
                    >
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <div className="min-w-0 flex-1 space-y-0.5">
                          <div className="flex flex-wrap items-center gap-1.5">
                            <span className="truncate text-sm font-medium">
                              {formatProfileModelLabel(profile.model, defaultEffortLabel)}
                            </span>
                            {isSelected && <Badge variant="default">{t("inUse")}</Badge>}
                          </div>
                          <p className="text-xs text-muted-foreground">
                            {t("profileMeta", {
                              prompts: profile.promptCount,
                              samples: profile.sampleCount,
                            })}
                          </p>
                        </div>

                        <div className="flex flex-wrap items-center gap-1.5">
                          {!isSelected && (
                            <Button
                              type="button"
                              size="xs"
                              variant="outline"
                              disabled={busy}
                              onClick={() =>
                                void handleUpdateHabitConfig(
                                  { updateActiveProfileKey: true, activeProfileKey: profile.key },
                                  true,
                                )
                              }
                            >
                              {t("use")}
                            </Button>
                          )}
                          <Button
                            type="button"
                            size="xs"
                            variant="ghost"
                            onClick={() =>
                              setExpandedProfileKey(isProfileOpen ? null : profile.key)
                            }
                          >
                            {isProfileOpen ? t("hidePreview") : t("preview")}
                          </Button>
                          <Button
                            type="button"
                            size="xs"
                            variant="ghost"
                            onClick={() => void handleCopy(body)}
                          >
                            <Copy className="size-3.5" />
                            <span>{t("copy")}</span>
                          </Button>
                          <Button
                            type="button"
                            size="xs"
                            variant="ghost"
                            className="text-destructive hover:text-destructive"
                            onClick={() => setDeleteKey(profile.key)}
                          >
                            <Trash2 className="size-3.5" />
                            <span>{t("delete")}</span>
                          </Button>
                        </div>
                      </div>

                      {deleteKey === profile.key && (
                        <div
                          role="alert"
                          className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-destructive/40 bg-destructive/5 px-2.5 py-2 text-xs"
                        >
                          <div className="min-w-0 flex-1">
                            <p className="font-semibold text-destructive">{t("deleteTitle")}</p>
                            <p className="text-muted-foreground">{t("deleteDesc")}</p>
                          </div>
                          <div className="flex items-center gap-1.5">
                            <Button
                              type="button"
                              size="xs"
                              variant="outline"
                              className={TOUCH_BTN_CLASS}
                              disabled={deleting}
                              onClick={() => setDeleteKey(null)}
                            >
                              {tDistill("common.cancel")}
                            </Button>
                            <Button
                              type="button"
                              size="xs"
                              variant="destructive"
                              className={TOUCH_BTN_CLASS}
                              disabled={deleting}
                              onClick={() => void handleDeleteProfile()}
                            >
                              {deleting && <Loader2 className="size-3 motion-safe:animate-spin" />}
                              <span>{t("delete")}</span>
                            </Button>
                          </div>
                        </div>
                      )}

                      {isProfileOpen && (
                        <pre className="max-h-72 overflow-y-auto whitespace-pre-wrap rounded-md bg-background/80 p-2.5 text-xs leading-relaxed text-muted-foreground">
                          {body}
                        </pre>
                      )}
                    </div>
                  );
                })}
              </div>
            )}
          </div>

          {/* Full Attached Reference Preview when enabled */}
          {enabledReferenceText && (
            <div className="space-y-2 rounded-lg bg-muted/40 p-2.5">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <span className="text-xs font-medium">{t("fullPreviewTitle")}</span>
                <div className="flex items-center gap-1.5">
                  <Button
                    type="button"
                    size="xs"
                    variant="ghost"
                    onClick={() => void handleCopy(enabledReferenceText)}
                  >
                    <Copy className="size-3.5" />
                    <span>{t("copy")}</span>
                  </Button>
                  <Button
                    type="button"
                    size="xs"
                    variant="ghost"
                    onClick={() => setShowFullPreview((prev) => !prev)}
                  >
                    {showFullPreview ? t("hidePreview") : t("preview")}
                  </Button>
                </div>
              </div>
              {showFullPreview && (
                <pre className="max-h-72 overflow-y-auto whitespace-pre-wrap rounded-md bg-background/80 p-2.5 text-xs leading-relaxed text-muted-foreground">
                  {enabledReferenceText}
                </pre>
              )}
            </div>
          )}

          {/* Fixed Prompts Collapsible Preview */}
          {prompts.length > 0 && (
            <div className="space-y-2 rounded-lg bg-muted/30 p-2.5">
              <div className="flex items-center justify-between gap-2">
                <span className="text-xs font-medium text-muted-foreground">
                  {t("promptsToggle", { count: prompts.length })}
                </span>
                <Button
                  type="button"
                  size="xs"
                  variant="ghost"
                  onClick={() => setShowPrompts((prev) => !prev)}
                >
                  {showPrompts ? (
                    <ChevronUp className="size-3.5" />
                  ) : (
                    <ChevronDown className="size-3.5" />
                  )}
                </Button>
              </div>
              {showPrompts && (
                <ol className="space-y-2 border-t pt-2 text-xs">
                  {prompts.map((item, idx) => (
                    <li key={item.id} className="space-y-0.5">
                      <div className="font-medium">
                        {idx + 1}. {item.title} · {item.genre}
                      </div>
                      <p className="text-muted-foreground">{item.prompt}</p>
                    </li>
                  ))}
                </ol>
              )}
            </div>
          )}
        </div>
      )}
    </section>
  );
}
