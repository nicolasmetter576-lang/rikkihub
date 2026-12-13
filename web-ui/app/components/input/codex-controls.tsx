import * as React from "react";
import { useMutation, useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { useCodexAccounts } from "@overlay/components/settings/codex-accounts";
import { useCurrentModel } from "~/hooks/use-current-model";
import api from "~/services/api";
import { Button } from "~/components/ui/button";

type Dialog = {
  account?: string | null;
  fast?: string[];
  search?: string | null;
  conflict?: string | null;
  trial?: string;
  turn?: { key: string; paused?: boolean; contextLength: number };
};
type Running = { id: string; account: string; model: string };
type Change = { action: string; attempt?: string; key?: string; model?: string; once?: boolean; normal?: boolean };

export function useCodexControls(conversationId?: string, disabled = false) {
  const { t } = useTranslation("settings");
  const { currentProvider, currentModel } = useCurrentModel();
  const enabled = !disabled && currentProvider?.type === "codex";
  const path = `codex/dialog/${conversationId}`;
  const accounts = useCodexAccounts(enabled);
  const dialogQuery = useQuery({
    queryKey: ["codex", "dialog", conversationId],
    queryFn: () => api.get<{ allowed: boolean; dialog: Dialog; running?: Running[] }>(path),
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
  if (!enabled || !currentModel) return null;
  const dialog = dialogQuery.data?.dialog ?? {};
  const admin = !accounts.isError && !dialogQuery.isError && accounts.data?.allowed && dialogQuery.data?.allowed;
  const entries = admin ? (accounts.data?.accounts ?? []).filter((a) => a.enabled) : [];
  const usable = entries.filter((a) => a.available && a.models.some((m) => m.slug === currentModel.modelId));
  const capabilities = usable.filter((a) => !dialog.account || dialog.account === a.key)
    .flatMap((a) => a.models.filter((m) => m.slug === currentModel.modelId));
  const fast = dialog.fast?.includes(currentModel.id);
  const missing = dialog.account && !accounts.data?.accounts?.some((a) => a.key === dialog.account);
  const windows = capabilities.flatMap((cap) => cap.context ? [cap.context] : []);
  const limits = windows.length ? [...new Set([Math.min(...windows), Math.max(...windows)])].join("–") : "";
  return {
    t, admin, entries, usable, fast, missing, dialog, limits, running: dialogQuery.data?.running ?? [],
    enabled: !!conversationId,
    original: capabilities.some((c) => c.original),
    canFast: capabilities.some((c) => c.fast),
    notice: entries.length > 1 && !accounts.data?.informed && !dialog.account,
    pending: change.isPending,
    change: (command: Change) => change.mutate({ ...command, model: currentModel.id }),
    toggleFast() {
      if (fast || accounts.data?.fastInformed || window.confirm(t("codex.fastHint"))) change.mutate({ action: "fast", model: currentModel.id });
    },
  };
}

export type CodexControls = NonNullable<ReturnType<typeof useCodexControls>>;

export function AccountPicker({ controls: c }: { controls: CodexControls }) {
  const [batch, setBatch] = React.useState(false);
  if (!c.admin) return null;
  return (
    <div className="grid gap-1.5 text-xs">
      <div className="flex items-center gap-2">
        <select className="bg-background min-w-0 flex-1 rounded border p-2"
          aria-label={c.t("codex.accounts")} value={c.dialog.account ?? ""} disabled={c.pending}
          onChange={(e) => c.change({ action: c.missing && batch ? "rebind" : "account", key: e.target.value || undefined })}>
          <option value="">{c.t("codex.auto")}</option>
          {c.dialog.account && !c.entries.some((a) => a.key === c.dialog.account) &&
            <option disabled value={c.dialog.account}>{c.t("codex.relink")}</option>}
          {c.entries.map((a) => <option key={a.key} value={a.key}>
            {a.label}{a.stale || !c.usable.includes(a) ? " · " + c.t("codex.pending") : ""}
          </option>)}
        </select>
        <Button type="button" size="sm" variant={c.fast ? "default" : "outline"}
          disabled={c.pending || (!c.fast && !c.canFast)} onClick={c.toggleFast}>Fast</Button>
      </div>
      <span>{c.usable.length}/{c.entries.length} {c.t("codex.available")} · {c.limits}</span>
      {c.missing && <label><input type="checkbox" checked={batch} onChange={(e) => setBatch(e.target.checked)} /> {c.t("codex.rebind")}</label>}
    </div>
  );
}

export function CodexNotice({ controls: c }: { controls: CodexControls }) {
  const [key, setKey] = React.useState("");
  const [once, setOnce] = React.useState(false);
  const issue = c.dialog.conflict;
  if (c.notice) return <div className="p-2 text-sm">{c.t("codex.rotation")}
    <Button size="sm" variant="outline" onClick={() => c.change({ action: "informed" })}>{c.t("common.confirm")}</Button>
  </div>;
  if (!issue) return null;
  if (!c.admin) return <p className="p-2 text-sm">{c.t("codex.restricted")}</p>;
  const trial = issue === "trial";
  const resume = (normal: boolean) => c.change({
    action: trial ? "trial" : "resume", normal, key: key || undefined, once,
  });
  return <div className="flex flex-wrap items-center gap-2 p-2 text-sm" role="status">
    <span>{trial ? c.t("codex.trial") : issue === "interrupted" ? c.t("codex.interrupted") : issue}</span>
    {trial && c.entries.find((a) => c.dialog.trial?.startsWith(a.key + "/"))?.label}
    {!trial && c.dialog.turn?.paused && <>
      <small>{c.t("codex.history")}</small>
      {c.running.map(task => <div key={task.id} className="flex w-full items-center justify-between gap-2">
        <small>{task.model} · {c.entries.find(a => a.key === task.account)?.label}</small>
        <Button size="sm" variant="outline" onClick={() => c.change({ action: "stop", attempt: task.id })}>
          {c.t("codex.stop")}
        </Button>
      </div>)}
      <select className="bg-background max-w-full rounded border p-1" value={key}
        onChange={(e) => setKey(e.target.value)} aria-label={c.t("codex.accounts")}>
        <option value="">{c.entries.find((a) => a.key === c.dialog.turn?.key)?.label ?? c.t("codex.relink")}</option>
        {c.entries.filter((a) => a.available && a.key !== c.dialog.turn?.key)
          .map((a) => <option key={a.key} value={a.key}>{a.label}</option>)}
      </select>
      {key && <label><input type="checkbox" checked={once} onChange={(e) => setOnce(e.target.checked)} /> {c.t("codex.once")}</label>}
    </>}
    {issue.includes("Fast") && <Button size="sm" variant="outline" disabled={c.pending} onClick={() => resume(true)}>{c.t("codex.normal")}</Button>}
    <Button size="sm" disabled={c.pending} onClick={() => resume(false)}>{c.t(trial ? "common.confirm" : "codex.resume")}</Button>
  </div>;
}

export function CodexDetail({ conversation, id }: { conversation: string; id: string }) {
  const [open, setOpen] = React.useState(false);
  const { t } = useTranslation("settings");
  const accounts = useCodexAccounts();
  const allowed = accounts.data?.allowed && !accounts.isError;
  const request = useQuery({
    queryKey: ["codex", "detail", conversation, id],
    queryFn: () => api.get<{
      request: {
        account: string; model: string; effort?: string; fast: boolean; transport: string;
        fallback?: string; confirmedTier?: string; confirmedModel?: string;
      };
      usage?: { promptTokens: number; completionTokens: number; cachedTokens: number };
      complete?: boolean;
      contextLength?: number;
    }>(`codex/dialog/${conversation}/details/${id}`),
    enabled: open && allowed,
    gcTime: 0,
    retry: false,
  });
  if (!allowed) return null;
  const data = request.data?.request;
  const usage = request.data?.usage;
  return <details className="text-muted-foreground text-xs" onToggle={(e) => setOpen(e.currentTarget.open)}>
    <summary className="cursor-pointer">{t("codex.details")}</summary>
    {data && <>
      <div>{accounts.data?.accounts?.find((a) => a.key === data.account)?.label ?? "—"}</div>
      <div>{[data.model, data.effort, data.fast && "Fast", data.transport, data.fallback].filter(Boolean).join(" · ")}</div>
      {usage && <div>↑ {usage.promptTokens} / {request.data?.contextLength ?? "—"} · ↓ {usage.completionTokens} · {t("codex.cached")} {usage.cachedTokens} {request.data?.complete === false && t("codex.pending")}</div>}
      <div>{t("codex.reported")} · {[data.confirmedModel, data.confirmedTier].filter(Boolean).join(" · ") || "—"}</div>
    </>}
  </details>;
}
