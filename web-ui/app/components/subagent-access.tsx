import { ModelPicker } from "~/components/input/model-list";
import * as React from "react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { subagentPresetModels } from "@overlay/lib/subagent-presets";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { Switch } from "~/components/ui/switch";
import { useSubagents, type CollaborationMode, type CollaborationScope, type SubagentEdit, type SubagentState, type WebSubagents } from "~/hooks/use-collaboration";
import api, { ApiError } from "~/services/api";
import { useSettingsStore } from "~/stores/settings";

interface Controls {
  mode: CollaborationMode;
  state: SubagentState;
  scope: CollaborationScope | "new";
  legacy: boolean;
  change: (edit: Extract<SubagentEdit, { action: "enabled" | "generic" }>) => void;
}

export function SubagentSwitches({ mode, state, scope, legacy, change }: Controls) {
  const { t } = useTranslation("workspace");
  const label = legacy ? t("dispatch.enabled") : mode === "SOLO" ? t("dispatch.solo")
    : mode === "TRINE" ? t("dispatch.coordinator") : state.legacyWorkspace ? t("dispatch.legacy_named") : null;
  if (!label && scope === "assistants") return null;
  return <section className="divide-y rounded-lg border px-3 text-sm">
    {label && <div className="flex min-h-10 items-center gap-2 py-2">
      <label className="flex min-w-0 flex-1 items-center justify-between gap-2">
        {label}
        <Switch checked={state.enabled} onCheckedChange={(value) => change({ action: "enabled", value })} />
      </label>
      {scope === "conversations" && (state.overrideEnabled == null ?
        <span className="shrink-0 text-xs text-muted-foreground">{t("dispatch.following")}</span> :
        <Button type="button" size="sm" variant="link" className="h-8 px-0 text-xs"
          onClick={() => change({ action: "enabled", value: null })}>{t("dispatch.follow")}</Button>)}
    </div>}
    {scope !== "assistants" && <label className="flex min-h-10 items-center justify-between gap-2 py-2">
      <span>{t("dispatch.generic")}
        <span className="block text-xs text-muted-foreground">
          {t(mode === "TRINE" ? "dispatch.generic_trine" : mode === "SOLO" && !state.enabled
            ? "dispatch.generic_paused" : "dispatch.generic_here")}
        </span>
      </span>
      <Switch checked={state.generic} onCheckedChange={(value) => change({ action: "generic", value })} />
    </label>}
  </section>;
}

export function GenericSubagentSettings({ id }: { id: string }) {
  const { t } = useTranslation("workspace");
  const [open, setOpen] = React.useState(false);
  const { query, mutation } = useAssistantSubagents(id);
  const state = query.data?.state;
  if (query.isPending) return <div role="progressbar" />;
  if (!state || query.isError) return <p role="alert" className="text-xs">
    {t("dispatch.load_failed")}
    <Button type="button" size="sm" variant="link" onClick={() => void query.refetch()}>{t("presets.retry")}</Button>
  </p>;
  return <>
    <div className="flex items-center gap-2 rounded-md border px-3 py-2">
      <label className="flex min-w-0 flex-1 items-center justify-between gap-2">
        <span className="text-sm">{t("dispatch.generic")}
          <span className="block text-xs text-muted-foreground">{t("dispatch.generic_new_chats")}</span>
        </span>
        <Switch checked={state.generic} disabled={mutation.isPending}
          onCheckedChange={(value) => mutation.mutate({ action: "generic", value })} />
      </label>
      <Dialog open={open} onOpenChange={setOpen}>
        <Button variant="outline" size="sm" type="button" disabled={mutation.isPending} onClick={() => setOpen(true)}>
          {t("dispatch.configure")}
        </Button>
        <DialogContent className="max-h-[85dvh] overflow-y-auto">
          <DialogHeader>
            <DialogTitle>{t("dispatch.advanced")}</DialogTitle>
            <DialogDescription>{t("dispatch.inherit")}</DialogDescription>
          </DialogHeader>
          {open && <GenericSubagentForm id={id} />}
        </DialogContent>
      </Dialog>
    </div>
    {mutation.isError && <p role="alert" className="text-xs text-destructive">
      {t(mutation.error instanceof ApiError && mutation.error.code === 409 ? "dispatch.stale" : "dispatch.failed")}
    </p>}
  </>;
}

type Source = "memory" | "web" | "mcp";

export function WorkerSourceAccess({ id, source }: { id: string; source: Source }) {
  const { t } = useTranslation("workspace");
  const [open, setOpen] = React.useState(false);
  const title = t(`settings:assistants.access.${source}`) + " · " + t("dispatch.sourceAccess");
  return <Dialog open={open} onOpenChange={setOpen}>
    <Button variant="outline" className="h-auto min-h-9 max-w-full self-start whitespace-normal" type="button" onClick={() => setOpen(true)}>
      {title}
    </Button>
    <DialogContent className="max-h-[85dvh] overflow-y-auto">
      <DialogHeader>
        <DialogTitle>{title}</DialogTitle>
        <DialogDescription>{t("dispatch.sourceHelp")}</DialogDescription>
        {source === "web" && <p className="text-sm text-muted-foreground">{t("dispatch.searchScope")}</p>}
      </DialogHeader>
      {open && <GenericSubagentForm id={id} source={source} />}
    </DialogContent>
  </Dialog>;
}

function useAssistantSubagents(id: string) {
  const queries = useQueryClient();
  const query = useSubagents("assistants", id);
  const state = query.data?.state;
  const mutation = useMutation({
    mutationFn: (edit: SubagentEdit) => api.put<WebSubagents>(
      `assistants/${id}/collaboration/subagents`, { ...edit, revision: state?.revision }, { retry: 0 }),
    onSuccess: async (saved, edit) => {
      const key = ["collaboration", "assistants", id, "subagents"];
      await queries.cancelQueries({ queryKey: key });
      queries.setQueryData(key, saved);
      if (edit.action === "generic") return;
      void queries.invalidateQueries({ queryKey: ["collaboration", "conversations"] });
      void queries.invalidateQueries({ queryKey: ["companion"] });
    },
    onError: () => { void query.refetch(); },
  });
  return { query, mutation };
}

function GenericSubagentForm({ id, source }: { id: string; source?: Source }) {
  const { t } = useTranslation("workspace");
  const { query, mutation } = useAssistantSubagents(id);
  const state = query.data?.state;
  const providers = useSettingsStore((store) => store.settings?.providers);
  const models = React.useMemo(() => subagentPresetModels(providers, false), [providers]);
  if (query.isPending) return <div role="progressbar" />;
  if (!state || query.isError) return <p role="alert">{t("dispatch.load_failed")}</p>;
  const { cliEffort, ...defaults } = {
    modelId: null, allowContext: false, requireApproval: false,
    webSearch: true, webRead: true, externalRead: true, memoryRead: false, memoryWrite: false,
    ...state.defaults,
  };
  const fixed = defaults.modelId;
  const disabled = mutation.isPending || !!query.data?.generating;
  if (source) {
    const sources = (state.sources ?? []).filter(({ id }) => source === "web" ? id.endsWith("_web")
      : source === "memory" ? id.startsWith("memory_") : id.startsWith("mcp:"));
    return <fieldset disabled={disabled} className="space-y-3 text-sm">
      {!sources.length && <p>{t("dispatch.unavailable")}</p>}
      {sources.map((entry) => <section key={entry.id} className="space-y-2">
        <h3 className="break-words font-medium">{entry.name}</h3>
        {!entry.available && <p className="text-muted-foreground">{t("dispatch.unavailable")}</p>}
        {entry.tools?.map((tool, index) => <div key={index} className="break-words text-xs">{tool}</div>)}
        {entry.recipients.map((recipient) => {
          const change = (value: boolean | null) => mutation.mutate({
            action: "source", source: entry.id, recipient: recipient.id, value,
          });
          return <div key={recipient.id} className="flex items-center gap-2">
            <label className="flex min-h-9 flex-1 items-center gap-3 break-words">
              <input type="checkbox" checked={recipient.selected} onChange={(event) => change(event.target.checked)} />
              <span>{recipient.name} · {recipient.key}</span>
            </label>
            {recipient.override != null && <Button type="button" variant="link" onClick={() => change(null)}>
              {t("dispatch.restoreSource")}
            </Button>}
          </div>;
        })}
      </section>)}
      {mutation.isError && <p role="alert">{t(mutation.error instanceof ApiError && mutation.error.code === 409
        ? "dispatch.stale" : "dispatch.failed")}</p>}
    </fieldset>;
  }
  return <fieldset disabled={disabled} className="space-y-1 text-sm">
    <label className="flex items-center justify-between gap-3">
      {t("dispatch.model")}
      <ModelPicker choice={{ modelId: fixed, cliEffort }} follow={t("detail.subagent_parent_model")}
        allow={m => models.some(o => o.value === m.id)} onChange={({ modelId, cliEffort: nextEffort }) => mutation.mutate({
          action: "defaults", defaults: { ...defaults, modelId: modelId ?? null, cliEffort: modelId ? nextEffort ?? null : null },
        })} />
    </label>
    {(["allowContext", "requireApproval"] as const).map((field) => (
      <label key={field} className="flex min-h-9 items-center justify-between gap-2">
        {t(`dispatch.${field}`)}
        <Switch checked={defaults[field]} onCheckedChange={(value) => {
          if (((field === "allowContext" && value) || (field === "requireApproval" && !value)) &&
            !window.confirm(t(`dispatch.confirm_${field}`))) return;
          mutation.mutate({ action: "defaults", defaults: { ...defaults, [field]: value } });
        }} />
      </label>
    ))}
    <p className="text-xs text-muted-foreground">{t("dispatch.externalRead")}</p>
    {state.legacyWorkspace && <p className="text-xs text-muted-foreground">{t("dispatch.generic_limits")}</p>}
    {mutation.isError && <p role="alert" className="text-destructive">
      {t(mutation.error instanceof ApiError && mutation.error.code === 409 ? "dispatch.stale" : "dispatch.failed")}
    </p>}
  </fieldset>;
}
