import * as React from "react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { subagentPresetModels } from "@overlay/lib/subagent-presets";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { Switch } from "~/components/ui/switch";
import { useSubagents, type CollaborationMode, type SubagentEdit, type SubagentState, type WebSubagents } from "~/hooks/use-collaboration";
import api, { ApiError } from "~/services/api";
import { useSettingsStore } from "~/stores/settings";

interface Controls {
  mode: CollaborationMode;
  state: SubagentState;
  assistant: boolean;
  change: (edit: SubagentEdit) => void;
}

export function SubagentSwitches({ mode, state, assistant, change }: Controls) {
  const { t } = useTranslation("workspace");
  if (mode === "FUSION" && !state.legacyWorkspace) return null;
  const label = mode === "SOLO" ? t("dispatch.enabled")
    : mode === "TRINE" ? t("dispatch.coordinator") : t("dispatch.legacy_named");
  return <section className="flex min-h-10 items-center gap-2 rounded-lg border px-3 py-2 text-sm">
    <label className="flex min-w-0 flex-1 items-center justify-between gap-2">
      {label}
      <Switch checked={state.enabled} onCheckedChange={(value) => change({ action: "enabled", value })} />
    </label>
    {!assistant && (state.overrideEnabled == null ?
      <span className="shrink-0 text-xs text-muted-foreground">{t("dispatch.following")}</span> :
      <Button type="button" size="sm" variant="link" className="h-8 px-0 text-xs"
        onClick={() => change({ action: "enabled", value: null })}>{t("dispatch.follow")}</Button>)}
  </section>;
}

export function GenericSubagentSettings({ id }: { id: string }) {
  const { t } = useTranslation("workspace");
  const [open, setOpen] = React.useState(false);
  return <Dialog open={open} onOpenChange={setOpen}>
    <Button variant="outline" className="self-start" type="button" onClick={() => setOpen(true)}>
      {t("dispatch.generic")}
    </Button>
    <DialogContent className="max-h-[85dvh] overflow-y-auto">
      <DialogHeader>
        <DialogTitle>{t("dispatch.advanced")}</DialogTitle>
        <DialogDescription>{t("dispatch.inherit")}</DialogDescription>
      </DialogHeader>
      {open && <GenericSubagentForm id={id} />}
    </DialogContent>
  </Dialog>;
}

function GenericSubagentForm({ id }: { id: string }) {
  const { t } = useTranslation("workspace");
  const queries = useQueryClient();
  const query = useSubagents("assistants", id);
  const state = query.data?.state;
  const providers = useSettingsStore((store) => store.settings?.providers);
  const models = React.useMemo(() => subagentPresetModels(providers, false), [providers]);
  const mutation = useMutation({
    mutationFn: (edit: SubagentEdit) => api.put<WebSubagents>(
      `assistants/${id}/collaboration/subagents`, { ...edit, revision: state?.revision }, { retry: 0 }),
    onSuccess: async (saved) => {
      const key = ["collaboration", "assistants", id, "subagents"];
      await queries.cancelQueries({ queryKey: key });
      queries.setQueryData(key, saved);
      void queries.invalidateQueries({ queryKey: ["collaboration", "conversations"] });
      void queries.invalidateQueries({ queryKey: ["companion"] });
    },
    onError: () => { void query.refetch(); },
  });
  if (query.isPending) return <div role="progressbar" />;
  if (!state || query.isError) return <p role="alert">{t("dispatch.load_failed")}</p>;
  const defaults = {
    modelId: null, allowContext: false, requireApproval: false,
    webSearch: true, webRead: true, externalRead: true, memoryRead: false, memoryWrite: false,
    ...state.defaults,
  };
  const fixed = defaults.modelId;
  const disabled = mutation.isPending || !!query.data?.generating;
  return <fieldset disabled={disabled} className="space-y-1 text-sm">
    <label className="flex min-h-9 items-center justify-between gap-2">
      {t("dispatch.generic")}
      <Switch checked={state.generic} onCheckedChange={(value) => mutation.mutate({ action: "generic", value })} />
    </label>
    <label className="flex items-center justify-between gap-3">
      {t("dispatch.model")}
      <select className="h-9 min-w-0 max-w-[60%] truncate rounded-md border bg-background px-3"
        value={fixed ?? ""} onChange={(event) => mutation.mutate({
          action: "defaults", defaults: { ...defaults, modelId: event.target.value || null },
        })}>
        <option value="">{t("detail.subagent_parent_model")}</option>
        {fixed && !models.some((model) => model.value === fixed) &&
          <option value={fixed} disabled>{t("presets.unavailable_model")}</option>}
        {models.map((model) => <option key={model.value} value={model.value}>{model.label}</option>)}
      </select>
    </label>
    {(["allowContext", "requireApproval", "webSearch", "webRead", "externalRead", "memoryRead", "memoryWrite"] as const).map((field) => (
      <label key={field} className="flex min-h-9 items-center justify-between gap-2">
        {t(`dispatch.${field}`)}
        <Switch checked={defaults[field]} onCheckedChange={(value) => {
          if (((field === "allowContext" && value) || (field === "requireApproval" && !value)) &&
            !window.confirm(t(`dispatch.confirm_${field}`))) return;
          mutation.mutate({ action: "defaults", defaults: { ...defaults, [field]: value } });
        }} />
      </label>
    ))}
    {state.legacyWorkspace && <p className="text-xs text-muted-foreground">{t("dispatch.generic_limits")}</p>}
    {mutation.isError && <p role="alert" className="text-destructive">
      {t(mutation.error instanceof ApiError && mutation.error.code === 409 ? "dispatch.stale" : "dispatch.failed")}
    </p>}
  </fieldset>;
}
