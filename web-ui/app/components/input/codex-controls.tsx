import * as React from "react";
import { useMutation, useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import {
  useCodexAccounts,
  type CodexAccountView,
  type CodexCapability,
} from "@overlay/components/settings/codex-accounts";
import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import { useCurrentModel } from "~/hooks/use-current-model";
import api from "~/services/api";
import type { MessageDto, ProviderModel, TokenUsage } from "~/types";
import { Button } from "~/components/ui/button";

export type CodexImageGenMode = "default" | "allow" | "off";

export type CodexDialogView = {
  account?: string | null;
  fast?: string[];
  search?: string | null;
  imageGeneration?: Record<string, boolean>;
  conflict?: string | null;
  trial?: string;
  turn?: { key: string; paused?: boolean; contextLength: number };
};
type Running = { id: string; account: string; model: string };
type Change = {
  action: string;
  attempt?: string;
  key?: string;
  model?: string;
  once?: boolean;
  normal?: boolean;
  disableImageGen?: boolean;
};

export type CodexTrialKind = "image_generation_plan" | "image_generation_model" | "legacy";

export interface ParsedCodexTrial {
  accountKey: string;
  modelUuid: string;
  reason: string;
  kind: CodexTrialKind;
}

export interface CodexImageHintResult {
  liteHint: "auto" | "soft" | "follow" | null;
  accountHint: "free" | "no_vision" | "ineligible" | null;
}

export function hasModelImageGeneration(model: ProviderModel | null | undefined): boolean {
  return (model?.tools ?? []).some((tool) => {
    const type = typeof tool === "string" ? tool : tool?.type;
    return typeof type === "string" && type.trim().toLowerCase() === "image_generation";
  });
}

export function isKnownLiteModelSlug(slug: string): boolean {
  const normalized = slug.trim().toLowerCase();
  if (!normalized) return false;
  if (normalized.startsWith("gpt-6")) return true;
  return /^gpt-5\.6-(?:sol|terra|luna)(?:$|-)/.test(normalized);
}

export function resolveCodexImageMode(
  dialog: Pick<CodexDialogView, "imageGeneration"> | null | undefined,
  modelId: string,
): CodexImageGenMode {
  const value = dialog?.imageGeneration?.[modelId];
  if (value === true) return "allow";
  if (value === false) return "off";
  return "default";
}

export function isCodexImageGenEnabled(mode: CodexImageGenMode, modelDefault: boolean): boolean {
  if (mode === "allow") return true;
  if (mode === "off") return false;
  return modelDefault;
}

export function evaluateCodexImageHints(params: {
  modelSlug: string;
  mode: CodexImageGenMode;
  modelDefault: boolean;
  reasoningLevel?: string | null;
  pinnedAccountKey?: string | null;
  entries: readonly CodexAccountView[];
  usable: readonly CodexAccountView[];
}): CodexImageHintResult {
  const { modelSlug, mode, modelDefault, reasoningLevel, pinnedAccountKey, entries, usable } =
    params;
  const enabled = isCodexImageGenEnabled(mode, modelDefault);
  if (!enabled) {
    return { liteHint: null, accountHint: null };
  }

  const targetAccounts = pinnedAccountKey
    ? entries.filter((account) => account.key === pinnedAccountKey)
    : usable;
  const matchedCaps = targetAccounts
    .map((account) => account.models.find((item) => item.slug === modelSlug))
    .filter((cap): cap is CodexCapability => cap !== undefined);

  const hasKnownLite = matchedCaps.some((cap) => cap.useResponsesLite === true);
  const allCandidatesConfirmedLite =
    targetAccounts.length > 0 &&
    matchedCaps.length === targetAccounts.length &&
    matchedCaps.every((cap) => cap.useResponsesLite === true);
  const hasKnownNonLiteOnly =
    matchedCaps.length > 0 && matchedCaps.every((cap) => cap.useResponsesLite === false);
  const isSoftLiteGuess = !hasKnownLite && !hasKnownNonLiteOnly && isKnownLiteModelSlug(modelSlug);
  const isPotentialLite = hasKnownLite || isSoftLiteGuess;

  const normalizedReasoning = reasoningLevel?.trim().toLowerCase() ?? "";
  const hasExplicitNonAutoReasoning =
    normalizedReasoning.length > 0 && normalizedReasoning !== "auto";

  let liteHint: "auto" | "soft" | "follow" | null = null;
  if (isPotentialLite) {
    if (mode === "allow") {
      liteHint = allCandidatesConfirmedLite ? "auto" : "soft";
    } else if (hasExplicitNonAutoReasoning) {
      liteHint = "follow";
    }
  }

  let accountHint: "free" | "no_vision" | "ineligible" | null = null;
  if (pinnedAccountKey) {
    const pinned = targetAccounts[0];
    if (pinned) {
      const cap = pinned.models.find((item) => item.slug === modelSlug);
      if (pinned.freePlan === true) {
        accountHint = "free";
      } else if (cap && cap.image === false) {
        accountHint = "no_vision";
      }
    }
  } else if (usable.length > 0) {
    const eligible = usable.filter((account) => {
      if (account.freePlan === true) return false;
      const cap = account.models.find((item) => item.slug === modelSlug);
      if (cap && cap.image === false) return false;
      return true;
    });
    if (eligible.length === 0) {
      const allFree = usable.every((account) => account.freePlan === true);
      const allNoVision = usable.every(
        (account) => account.models.find((item) => item.slug === modelSlug)?.image === false,
      );
      accountHint = allFree ? "free" : allNoVision ? "no_vision" : "ineligible";
    }
  }

  return { liteHint, accountHint };
}

export function parseCodexConflictCodes(conflict: string | null | undefined): string[] {
  if (!conflict) return [];
  return conflict
    .split(/[,/]+/)
    .map((part) => part.trim())
    .filter(Boolean);
}

const CONFLICT_LOCALE_KEYS: Record<string, string> = {
  image_generation_plan: "codex.conflict.image_generation_plan",
  image_generation_model: "codex.conflict.image_generation_model",
  image: "codex.conflict.image",
  model: "codex.conflict.model",
  fast: "codex.conflict.fast",
  search: "codex.conflict.search",
  audio: "codex.conflict.audio",
  original: "codex.conflict.original",
  account: "codex.conflict.account",
  relink: "codex.conflict.relink",
  interrupted: "codex.interrupted",
};

export function localizeCodexConflict(
  conflict: string | null | undefined,
  t: (key: string, options?: Record<string, unknown>) => string,
): string {
  const codes = parseCodexConflictCodes(conflict);
  if (codes.length === 0) return "";
  const seen = new Set<string>();
  const messages: string[] = [];
  for (const code of codes) {
    const normalized = code.toLowerCase();
    if (seen.has(normalized)) continue;
    seen.add(normalized);
    const key = CONFLICT_LOCALE_KEYS[normalized];
    messages.push(key ? t(key) : t("codex.conflict.unknown", { code }));
  }
  return messages.join(" ");
}

export function hasImageGenConflict(conflict: string | null | undefined): boolean {
  return parseCodexConflictCodes(conflict).some((code) => {
    const normalized = code.toLowerCase();
    return normalized === "image_generation_plan" || normalized === "image_generation_model";
  });
}

export function parseCodexTrial(trial: string | null | undefined): ParsedCodexTrial | null {
  if (!trial) return null;
  const firstSlash = trial.indexOf("/");
  if (firstSlash <= 0) {
    return { accountKey: "", modelUuid: "", reason: trial.trim(), kind: "legacy" };
  }
  const secondSlash = trial.indexOf("/", firstSlash + 1);
  const accountKey = trial.slice(0, firstSlash);
  const modelUuid = secondSlash >= 0 ? trial.slice(firstSlash + 1, secondSlash) : "";
  const reason = (secondSlash >= 0 ? trial.slice(secondSlash + 1) : "").trim();
  const parts = parseCodexConflictCodes(reason).map((part) => part.toLowerCase());
  let kind: CodexTrialKind = "legacy";
  if (parts.includes("image_generation_plan")) {
    kind = "image_generation_plan";
  } else if (parts.includes("image_generation_model")) {
    kind = "image_generation_model";
  }
  return { accountKey, modelUuid, reason, kind };
}

export function useCodexControls(conversationId?: string, disabled = false) {
  const { t } = useTranslation("settings");
  const { currentAssistant } = useCurrentAssistant();
  const { effectiveProvider, currentModel } = useCurrentModel();
  const enabled = !disabled && effectiveProvider?.type === "codex";
  const path = `codex/dialog/${conversationId}`;
  const accounts = useCodexAccounts(enabled);
  const dialogQuery = useQuery({
    queryKey: ["codex", "dialog", conversationId],
    queryFn: () => api.get<{ dialog: CodexDialogView; running?: Running[] }>(path),
    enabled: enabled && !!conversationId,
    gcTime: 0,
    refetchInterval: 2500,
    retry: false,
  });
  const change = useMutation({
    mutationFn: (command: Change) => api.post(path, command, { retry: 0 }),
    onSuccess: () => Promise.all([dialogQuery.refetch(), accounts.refetch()]),
    onError: () => toast.error(t("codex.error")),
  });
  const refreshAccounts = useMutation({
    mutationFn: async (targetKeys?: string[]) => {
      const keys = (targetKeys ?? []).filter(Boolean);
      if (keys.length > 0) {
        const results = await Promise.allSettled(
          keys.map((accountKey) =>
            api.post("codex/accounts", { action: "refresh", key: accountKey }, { retry: 0 }),
          ),
        );
        if (!results.some((result) => result.status === "fulfilled")) {
          throw (
            results.find((result) => result.status === "rejected")?.reason ??
            new Error("Codex account refresh failed")
          );
        }
      }
      await Promise.all([accounts.refetch(), dialogQuery.refetch()]);
    },
    onError: async () => {
      await Promise.all([accounts.refetch(), dialogQuery.refetch()]);
      toast.error(t("codex.error"));
    },
  });
  if (!enabled || !currentModel) return null;
  const dialog = dialogQuery.data?.dialog ?? {};
  const ready = accounts.isSuccess && dialogQuery.isSuccess;
  const entries = ready ? (accounts.data.accounts ?? []).filter((a) => a.enabled) : [];
  const usable = entries.filter(
    (a) => a.available && a.models.some((m) => m.slug === currentModel.modelId),
  );
  const capabilities = usable
    .filter((a) => !dialog.account || dialog.account === a.key)
    .flatMap((a) => a.models.filter((m) => m.slug === currentModel.modelId));
  const fast = dialog.fast?.includes(currentModel.id);
  const missing = dialog.account && !accounts.data?.accounts?.some((a) => a.key === dialog.account);
  const modelHasImageGen = hasModelImageGeneration(currentModel);
  const imageMode = resolveCodexImageMode(dialog, currentModel.id);
  const imageHints = evaluateCodexImageHints({
    modelSlug: currentModel.modelId,
    mode: imageMode,
    modelDefault: modelHasImageGen,
    reasoningLevel: currentAssistant?.reasoningLevel,
    pinnedAccountKey: dialog.account,
    entries,
    usable,
  });
  const windows = capabilities.flatMap((cap) => (cap.context ? [cap.context] : []));
  const maximums = capabilities.flatMap((cap) => (cap.maxContext ? [cap.maxContext] : []));
  const range = (values: number[]) =>
    [...new Set([Math.min(...values), Math.max(...values)])].join("–");
  const limits = [
    windows.length ? t("codex.defaultWindow") + " " + range(windows) : "",
    maximums.length ? t("codex.maxWindow") + " " + range(maximums) : "",
  ]
    .filter(Boolean)
    .join(" · ");
  return {
    t,
    ready,
    entries,
    usable,
    fast,
    missing,
    dialog,
    limits,
    modelHasImageGen,
    imageMode,
    imageHints,
    running: dialogQuery.data?.running ?? [],
    enabled: !!conversationId,
    original: capabilities.some((c) => c.original),
    canFast: capabilities.some((c) => c.fast),
    notice: entries.length > 1 && !accounts.data?.informed && !dialog.account,
    pending: change.isPending || refreshAccounts.isPending,
    change: (command: Change) => change.mutate({ ...command, model: currentModel.id }),
    refreshAccounts: () => refreshAccounts.mutate(entries.map((a) => a.key)),
    toggleFast() {
      if (fast || accounts.data?.fastInformed || window.confirm(t("codex.fastHint")))
        change.mutate({ action: "fast", model: currentModel.id });
    },
  };
}

export type CodexControls = NonNullable<ReturnType<typeof useCodexControls>>;

export function AccountPicker({ controls: c }: { controls: CodexControls }) {
  const [batch, setBatch] = React.useState(false);
  if (!c.ready) return null;
  const summary = [`${c.usable.length}/${c.entries.length} ${c.t("codex.available")}`, c.limits]
    .filter(Boolean)
    .join(" · ");
  return (
    <div className="grid gap-1.5 text-xs">
      <div className="flex items-center gap-2">
        <select
          className="bg-background min-w-0 flex-1 rounded border p-2"
          aria-label={c.t("codex.accounts")}
          value={c.dialog.account ?? ""}
          disabled={c.pending}
          onChange={(e) =>
            c.change({
              action: c.missing && batch ? "rebind" : "account",
              key: e.target.value || undefined,
            })
          }
        >
          <option value="">{c.t("codex.auto")}</option>
          {c.dialog.account && !c.entries.some((a) => a.key === c.dialog.account) && (
            <option disabled value={c.dialog.account}>
              {c.t("codex.relink")}
            </option>
          )}
          {c.entries.map((a) => (
            <option key={a.key} value={a.key}>
              {[
                a.label,
                a.freePlan === true ? c.t("codex.freePlan") : "",
                a.stale || !c.usable.includes(a) ? c.t("codex.pending") : "",
              ]
                .filter(Boolean)
                .join(" · ")}
            </option>
          ))}
        </select>
        <Button
          type="button"
          size="sm"
          variant={c.fast ? "default" : "outline"}
          disabled={c.pending || (!c.fast && !c.canFast)}
          onClick={c.toggleFast}
        >
          Fast
        </Button>
      </div>
      <div
        className="flex flex-wrap items-center gap-1.5"
        role="group"
        aria-label={c.t("codex.imageGen.label")}
      >
        <span className="text-muted-foreground mr-auto">{c.t("codex.imageGen.label")}</span>
        {(
          [
            {
              mode: "default",
              action: "image_default",
              label: c.t(
                c.modelHasImageGen ? "codex.imageGen.followOn" : "codex.imageGen.followOff",
              ),
            },
            { mode: "allow", action: "image_allow", label: c.t("codex.imageGen.allow") },
            { mode: "off", action: "image_off", label: c.t("codex.imageGen.off") },
          ] as const
        ).map((option) => (
          <Button
            key={option.mode}
            type="button"
            size="sm"
            variant={c.imageMode === option.mode ? "default" : "outline"}
            aria-pressed={c.imageMode === option.mode}
            disabled={c.pending}
            className="h-7 px-2 text-xs"
            onClick={() => c.change({ action: option.action })}
          >
            {option.label}
          </Button>
        ))}
      </div>
      {c.imageHints.liteHint && (
        <p className="text-muted-foreground" data-codex-hint="lite">
          {c.t(
            c.imageHints.liteHint === "auto"
              ? "codex.imageGen.liteAuto"
              : c.imageHints.liteHint === "soft"
                ? "codex.imageGen.liteSoft"
                : "codex.imageGen.liteFollow",
          )}
        </p>
      )}
      {c.imageHints.accountHint && (
        <p
          className="text-amber-600 dark:text-amber-400"
          data-codex-hint={c.imageHints.accountHint}
        >
          {c.t(
            c.imageHints.accountHint === "free"
              ? "codex.conflict.image_generation_plan"
              : c.imageHints.accountHint === "no_vision"
                ? "codex.conflict.image_generation_model"
                : "codex.imageGen.ineligible",
          )}
        </p>
      )}
      <span>{summary}</span>
      {c.missing && (
        <label>
          <input type="checkbox" checked={batch} onChange={(e) => setBatch(e.target.checked)} />{" "}
          {c.t("codex.rebind")}
        </label>
      )}
    </div>
  );
}

export function CodexNotice({ controls: c }: { controls: CodexControls }) {
  const [key, setKey] = React.useState("");
  const [once, setOnce] = React.useState(false);
  const [switchKey, setSwitchKey] = React.useState<string>(() => c.dialog.account ?? "");
  React.useEffect(() => {
    setSwitchKey(c.dialog.account ?? "");
  }, [c.dialog.account]);
  React.useEffect(() => {
    setKey("");
    setOnce(false);
  }, [c.dialog.conflict, c.dialog.trial, c.dialog.turn?.key]);

  const issue = c.dialog.conflict;
  if (c.notice)
    return (
      <div className="p-2 text-sm">
        {c.t("codex.rotation")}
        <Button size="sm" variant="outline" onClick={() => c.change({ action: "informed" })}>
          {c.t("common.confirm")}
        </Button>
      </div>
    );
  if (!issue || !c.ready) return null;

  const isTrial = issue === "trial";
  const parsedTrial = isTrial ? parseCodexTrial(c.dialog.trial) : null;
  const isImageTrial =
    parsedTrial?.kind === "image_generation_plan" ||
    parsedTrial?.kind === "image_generation_model";
  const codes = isTrial ? [] : parseCodexConflictCodes(issue);
  const imageConflict = isImageTrial || hasImageGenConflict(issue);
  const fastConflict = codes.some((code) => code.toLowerCase() === "fast");
  const isPaused = Boolean(c.dialog.turn?.paused);
  const trialAccount =
    parsedTrial &&
    c.entries.find(
      (a) =>
        (parsedTrial.accountKey && a.key === parsedTrial.accountKey) ||
        c.dialog.trial?.startsWith(a.key + "/"),
    )?.label;

  const messageText = isTrial
    ? parsedTrial?.kind === "image_generation_plan"
      ? `${c.t("codex.conflict.image_generation_plan")} ${c.t("codex.imageTrial.desc")}`
      : parsedTrial?.kind === "image_generation_model"
        ? `${c.t("codex.conflict.image_generation_model")} ${c.t("codex.imageTrial.desc")}`
        : c.t("codex.trial")
    : localizeCodexConflict(issue, c.t);

  const resume = (normal: boolean, disableImageGen = false) =>
    c.change({
      action: isTrial && !disableImageGen && !key ? "trial" : "resume",
      normal,
      disableImageGen: disableImageGen || undefined,
      key: key || undefined,
      once,
    });

  const availableAccounts = c.entries.filter((a) => a.available);
  const pausedSwitchTargets = availableAccounts.filter((a) => a.key !== c.dialog.turn?.key);
  const showPausedAccountSwitch = isPaused && (pausedSwitchTargets.length > 0 || !isTrial);
  const hasQuickSwitchTarget =
    availableAccounts.some((a) => a.key !== (c.dialog.account ?? "")) ||
    Boolean(c.dialog.account && c.missing);
  const showQuickAccountSwitch = !isPaused && hasQuickSwitchTarget;

  return (
    <div className="flex flex-wrap items-center gap-2 p-2 text-sm" role="status">
      <span>{messageText}</span>
      {isTrial && trialAccount && <span className="font-medium">{trialAccount}</span>}
      {!isTrial && isPaused && <small>{c.t("codex.history")}</small>}
      {isPaused &&
        c.running.map((task) => (
          <div key={task.id} className="flex w-full items-center justify-between gap-2">
            <small>
              {task.model} · {c.entries.find((a) => a.key === task.account)?.label}
            </small>
            <Button
              size="sm"
              variant="outline"
              onClick={() => c.change({ action: "stop", attempt: task.id })}
            >
              {c.t("codex.stop")}
            </Button>
          </div>
        ))}
      {showPausedAccountSwitch && (
        <>
          <select
            className="bg-background max-w-full rounded border p-1"
            value={key}
            disabled={c.pending}
            onChange={(e) => setKey(e.target.value)}
            aria-label={c.t("codex.switchAccount")}
          >
            <option value="">
              {c.entries.find((a) => a.key === c.dialog.turn?.key)?.label ?? c.t("codex.relink")}
            </option>
            {pausedSwitchTargets.map((a) => (
              <option key={a.key} value={a.key}>
                {a.label}
                {a.freePlan === true ? ` · ${c.t("codex.freePlan")}` : ""}
              </option>
            ))}
          </select>
          {key && (
            <label>
              <input type="checkbox" checked={once} onChange={(e) => setOnce(e.target.checked)} />{" "}
              {c.t("codex.once")}
            </label>
          )}
        </>
      )}
      {showQuickAccountSwitch && (
        <div className="flex flex-wrap items-center gap-1.5">
          <select
            className="bg-background max-w-full rounded border p-1 text-xs"
            value={switchKey}
            disabled={c.pending}
            onChange={(e) => setSwitchKey(e.target.value)}
            aria-label={c.t("codex.switchAccount")}
          >
            <option value="">{c.t("codex.auto")}</option>
            {availableAccounts.map((a) => (
              <option key={a.key} value={a.key}>
                {a.label}
                {a.freePlan === true ? ` · ${c.t("codex.freePlan")}` : ""}
              </option>
            ))}
          </select>
          <Button
            type="button"
            size="sm"
            variant="outline"
            disabled={c.pending || switchKey === (c.dialog.account ?? "")}
            onClick={() => c.change({ action: "account", key: switchKey || undefined })}
          >
            {c.t("codex.switchAccount")}
          </Button>
        </div>
      )}
      <Button
        type="button"
        size="sm"
        variant="outline"
        disabled={c.pending}
        onClick={() => c.refreshAccounts()}
      >
        {c.t("codex.refreshAccounts")}
      </Button>
      {imageConflict && (
        <Button
          type="button"
          size="sm"
          variant="outline"
          disabled={c.pending}
          onClick={() => resume(false, true)}
        >
          {c.t("codex.imageGen.disableAndContinue")}
        </Button>
      )}
      {fastConflict && (
        <Button
          type="button"
          size="sm"
          variant="outline"
          disabled={c.pending}
          onClick={() => resume(true)}
        >
          {c.t("codex.normal")}
        </Button>
      )}
      <Button
        type="button"
        size="sm"
        variant={isImageTrial && !key ? "outline" : "default"}
        disabled={c.pending}
        onClick={() => resume(false)}
      >
        {isTrial && !key
          ? c.t(isImageTrial ? "codex.imageTrial.action" : "common.confirm")
          : c.t("codex.resume")}
      </Button>
    </div>
  );
}

export function CodexDetail({
  conversation,
  message,
  generating,
}: {
  conversation: string;
  message: MessageDto;
  generating: boolean;
}) {
  const [open, setOpen] = React.useState(false);
  const { t } = useTranslation("settings");
  const accounts = useCodexAccounts(open && !generating);
  const { id, finishedAt, stepCount } = message;
  // While a reply is being continued with another account the last receipt can still be from the previous step.
  const request = useQuery({
    queryKey: [
      "codex",
      "detail",
      conversation,
      id,
      generating ? "active" : finishedAt,
      generating ? null : stepCount,
    ],
    queryFn: ({ signal }) =>
      api.get<{
        request: {
          account: string;
          model: string;
          effort?: string;
          imageAutoEffort?: boolean;
          fast: boolean;
          transport: string;
          fallback?: string;
          confirmedTier?: string;
          confirmedModel?: string;
        };
        usage?: TokenUsage | null;
        complete?: boolean | null;
        contextLength?: number | null;
        attribution?: "mixed" | "unknown" | null;
      }>(`codex/dialog/${conversation}/details/${id}`, { signal }),
    enabled: open && !generating,
    gcTime: 0,
    retry: false,
  });
  const detail = request.data;
  const data = detail?.request;
  const usage = detail?.usage;
  const single = stepCount === 1;
  const cached =
    !usage || (!single && usage.cachedTokens === 0)
      ? t("codex.unknown")
      : usage.cacheReadReported === false
        ? t("codex.unreported")
        : usage.cacheReadReported || usage.cachedTokens > 0
          ? usage.cachedTokens.toLocaleString()
          : t("codex.unknown");
  const count = (value: number) =>
    value > 0 || detail?.complete === true ? value.toLocaleString() : t("codex.unreported");
  return (
    <details
      className="text-muted-foreground min-w-0 text-xs wrap-anywhere"
      onToggle={(e) => setOpen(e.currentTarget.open)}
    >
      <summary className="cursor-pointer">{t("codex.details")}</summary>
      {generating ? (
        <div role="status">{t("codex.generating")}</div>
      ) : request.isError ? (
        <div role="alert">{t("codex.detailError")}</div>
      ) : (
        data && (
          <>
            <div>
              {!single && t("codex.lastAccount") + " · "}
              {accounts.data?.accounts?.find((a) => a.key === data.account)?.label ?? "—"}
            </div>
            <div>
              {[
                data.model,
                data.effort,
                data.imageAutoEffort && t("codex.imageAutoEffort"),
                data.fast && "Fast",
                data.transport,
                data.fallback,
              ]
                .filter(Boolean)
                .join(" · ")}
            </div>
            {detail.attribution ? (
              <div>{t(detail.attribution === "mixed" ? "codex.mixed" : "codex.unconfirmed")}</div>
            ) : usage ? (
              <div>
                {!single && t("codex.totals") + " · "}↑ {count(usage.promptTokens)}
                {single && !!detail.contextLength && ` / ${detail.contextLength.toLocaleString()}`}{" "}
                · ↓ {count(usage.completionTokens)}
                {" · "}
                {t("codex.cached")} {cached}
                {detail.complete === false && " · " + t("codex.incomplete")}
              </div>
            ) : (
              <div>{t("codex.usageMissing")}</div>
            )}
            <div>
              {t("codex.reported")} ·{" "}
              {[data.confirmedModel, data.confirmedTier].filter(Boolean).join(" · ") || "—"}
            </div>
          </>
        )
      )}
    </details>
  );
}
