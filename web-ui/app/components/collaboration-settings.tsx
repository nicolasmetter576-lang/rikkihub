import { ModelPicker } from "~/components/input/model-list";
import * as React from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Check, RotateCcw, UsersRound } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Link } from "react-router";
import { toast } from "sonner";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { SubagentSwitches } from "~/components/subagent-access";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import { useCollaboration, useSpecialistPreview, useSubagents, type WebSubagents, type SubagentEdit, type CollaborationConfig, type CollaborationScope, type CollaborationState } from "~/hooks/use-collaboration";
import { usePanelDraft } from "~/hooks/use-panel-draft";
import { copyTextToClipboard } from "~/lib/clipboard";
import api, { ApiError } from "~/services/api";
import { useSettingsStore } from "~/stores/settings";
import { useSubagentPresetUpdates } from "@overlay/hooks/use-subagent-preset-updates";
import { subagentPresetLibraryApi, subagentPresetLibraryQueryKey } from "@overlay/lib/subagent-preset-library";
import { subagentPresetModels } from "@overlay/lib/subagent-presets";
import { specialistCategories } from "@overlay/types/subagent-preset";

const selectClass = "h-9 min-w-0 w-[60%] truncate rounded-md border bg-background px-2 text-sm";

interface Props {
  scope: CollaborationScope;
  id: string;
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onMaterials?: () => void;
}

export function CollaborationSettingsDialog(props: Props) {
  return props.open ? <Editor key={props.scope + props.id} {...props} /> : null;
}

export function NewConversationDelegation({ assistantId, start }: {
  assistantId: string;
  start: (edit: { action: "enabled" | "generic"; value: boolean; revision: string }) => Promise<void>;
}) {
  const { t } = useTranslation("workspace");
  const settings = useCollaboration("assistants", assistantId);
  const dispatch = useSubagents("assistants", assistantId);
  const refresh = () => Promise.all([settings.refetch(), dispatch.refetch()]);
  const save = useMutation({ mutationFn: start, retry: false, onError: refresh });
  if (settings.isError || dispatch.isError) return <p role="alert" className="text-xs">
    {t("dispatch.load_failed")}
    <Button type="button" variant="link" size="sm" onClick={() => void refresh()}>{t("presets.retry")}</Button>
  </p>;
  if (!settings.data || !dispatch.data) return <p role="status">{t("list.loading")}</p>;
  const { boardId, config, effective } = settings.data;
  const { state } = dispatch.data;
  const legacy = !!boardId && (!config || !!config.overrideFields && !config.overrideFields.includes("mode"));
  return <fieldset disabled={save.isPending} className="space-y-2">
    <legend className="text-sm font-medium">{t("collaboration.title")} · {t(`collaboration.modes.${effective.mode}`)}</legend>
    <p className="text-xs text-muted-foreground">{t("dispatch.new_conversation")}</p>
    <SubagentSwitches mode={effective.mode} legacy={legacy} state={state} scope="new"
      change={({ action, value }) => {
        if (value !== null && value !== state[action]) save.mutate({ action, value, revision: state.revision });
      }} />
    {save.isError && <p role="alert" className="text-xs text-destructive">
      {t(save.error instanceof ApiError && save.error.code === 409 ? "dispatch.stale" : "dispatch.failed")}
    </p>}
  </fieldset>;
}

function Editor({ scope, id, onOpenChange, onMaterials }: Props) {
  const { t } = useTranslation("workspace");
  const { t: page } = useTranslation("page");
  const queries = useQueryClient();
  const query = useCollaboration(scope, id);
  const dispatch = useSubagents(scope, id);
  const state = dispatch.isSuccess ? dispatch.data.state : undefined;
  const generating = !!dispatch.data?.generating;
  const modelSelect = React.useRef<HTMLDivElement>(null);
  const roleSelect = React.useRef<HTMLSelectElement>(null);
  const pool = React.useRef<HTMLDetailsElement>(null);
  const [notice, setNotice] = React.useState<string>();
  useSubagentPresetUpdates();
  const library = useQuery({ queryKey: subagentPresetLibraryQueryKey, queryFn: subagentPresetLibraryApi.list });
  const providers = useSettingsStore((state) => state.settings?.providers);
  const chatModelId = useSettingsStore((state) => state.settings?.chatModelId);
  const models = React.useMemo(() => subagentPresetModels(providers, false), [providers]);
  const draftKey = `collaboration/${scope}/${id}`;
  const [instructions, setInstructions] = usePanelDraft<{
    value: string; original: string;
  }>(draftKey + "/instructions");
  const [specialists, setSpecialists] = usePanelDraft<{
    value: string[] | null; original: string[] | null;
  }>(draftKey + "/specialists");
  const draft = !!instructions || !!specialists;
  const [error, setError] = React.useState<string>();
  const [conflict, setConflict] = React.useState(false);
  const [saving, setSaving] = React.useState(false);
  const [showScope, setShowScope] = React.useState(false);
  const inFlight = React.useRef(false);
  const base = query.data;
  const config = base && {
    ...base.effective,
    instructions: instructions?.value ?? base.effective.instructions,
    enabledSpecialistIds: specialists ? specialists.value : base.effective.enabledSpecialistIds,
  };
  const owner = useSettingsStore((store) => store.settings?.assistants.find((item) => item.id === base?.assistantId));
  const roles = (library.data?.presets ?? []).filter((preset) => !preset.builtinKind);
  const boardSpecialist = library.data?.presets?.find((preset) => preset.builtinKind === "BOARD_MAINTAINER");
  const enabled = roles.filter((role) => role.enabled);
  const selected = config?.enabledSpecialistIds ?? enabled.map((role) => role.id);
  const missing = selected.filter((roleId) => !roles.some((role) => role.id === roleId));
  const scopeIsAssistant = scope === "assistants";
  const dispatching = state?.enabled !== false && state?.specialistsEnabled !== false;
  const inactiveSolo = config?.mode === "SOLO" && state?.enabled === false;
  const legacy = !!base?.legacyBoard;
  const versions = Object.fromEntries((library.data?.presets ?? []).map((role) => [role.id, role.version]));
  const settingsKey = JSON.stringify([state?.revision, chatModelId, models.map((entry) => entry.value)]);
  const key = !scopeIsAssistant && !inactiveSolo && library.data?.presets ? base?.previewKey ?? undefined : undefined;
  const previewQuery = useSpecialistPreview(id, key, versions, settingsKey);
  const preview = previewQuery.isSuccess ? previewQuery.data : undefined;
  const needsAll = showScope && config?.mode !== "FUSION" && (legacy || base?.effective.enabledSpecialistIds != null);
  const allRolesQuery = useSpecialistPreview(id, needsAll ? key : undefined, versions, settingsKey, true);
  const directory = needsAll ? allRolesQuery.data : preview;
  const scopeEdited = !!specialists && JSON.stringify(base?.effective.enabledSpecialistIds) !== JSON.stringify(specialists.value);
  const changedElsewhere = base && (
    instructions && instructions.original !== base.effective.instructions && instructions.value !== base.effective.instructions ||
    scopeEdited && JSON.stringify(specialists?.original) !== JSON.stringify(base.effective.enabledSpecialistIds)
  );
  const blocked = preview?.problems["*"] ?? preview?.problems.workspace ??
    (config?.mode === "SOLO" ? preview?.problems.main ?? preview?.problems.agy : undefined);
  const companionIssue = config?.mode !== "SOLO" ? preview?.problems.companion ?? preview?.problems.agy : undefined;
  const reason = (code: string) => t(`collaboration.reason.${code}`, { defaultValue: t("collaboration.reason.unavailable") });
  const draftText = (values?: CollaborationConfig) => {
    const ids = values ? values.enabledSpecialistIds : specialists?.value;
    return [
      instructions && t("collaboration.instructions") + "\n" + (values?.instructions ?? instructions.value),
      specialists && page("companion.specialists") + "\n" + (ids == null ? t("collaboration.use_library")
        : ids.length ? ids.map(id => roles.find(role => role.id === id)?.name ?? id).join("\n") : t("collaboration.none")),
    ].filter(Boolean).join("\n\n");
  };

  // Switches use the server's resolved settings. Keep unsubmitted text and multi-select
  // edits local even when another switch is saved while the editor is open.
  const save = async (next: CollaborationConfig | null, keepDraft = false, chooseMode = false) => {
    if (!base || inFlight.current) return;
    inFlight.current = true;
    setSaving(true);
    setNotice(undefined);
    setError(undefined);
    try {
      const saved = await api.put<CollaborationState>(`${scope}/${id}/collaboration`, { config: next, expected: base, chooseMode }, { retry: 0 });
      await queries.cancelQueries({ queryKey: ["collaboration", scope, id] });
      queries.setQueryData(["collaboration", scope, id], saved);
      if (!keepDraft) {
        setInstructions(current => current && current !== instructions && current.value !== saved.effective.instructions
          ? { ...current, original: saved.effective.instructions } : undefined);
        const selection = saved.effective.enabledSpecialistIds;
        setSpecialists(current => current && current !== specialists && JSON.stringify(current.value) !== JSON.stringify(selection)
          ? { ...current, original: selection } : undefined);
      }
      setConflict(false);
      setNotice(page(keepDraft || !next ? "companion.applied" : "companion.editsSaved"));
      void dispatch.refetch();
      if (scopeIsAssistant) void queries.invalidateQueries({ queryKey: ["collaboration", "conversations"] });
    } catch (failure) {
      const stale = failure instanceof ApiError && failure.code === 409;
      setConflict(stale);
      if (stale) void refresh();
      else setError(t("collaboration.save_failed"));
    } finally {
      inFlight.current = false;
      setSaving(false);
    }
  };
  const refresh = async () => {
    await Promise.all([query.refetch(), dispatch.refetch(), library.refetch()]);
    await queries.invalidateQueries({ queryKey: ["specialist-preview", id] });
    if (scopeIsAssistant) void queries.invalidateQueries({ queryKey: ["collaboration", "conversations"] });
    void queries.invalidateQueries({ queryKey: scopeIsAssistant ? ["companion"] : ["companion", id] });
  };
  const change = async (action: SubagentEdit) => {
    if (!state || !base || inFlight.current) return;
    inFlight.current = true;
    setSaving(true);
    setNotice(undefined);
    setError(undefined);
    const path = `${scope}/${id}/collaboration/subagents`;
    try {
      const saved = await api.put<WebSubagents>(path, { ...action, revision: state.revision }, { retry: 0 });
      const key = ["collaboration", scope, id, "subagents"];
      await queries.cancelQueries({ queryKey: key });
      queries.setQueryData(key, saved);
      setNotice(t("dispatch.updated"));
    } catch (failure) {
      setError(t(failure instanceof ApiError && failure.code === 409 ? "dispatch.stale" : "dispatch.failed"));
    } finally {
      await refresh();
      inFlight.current = false;
      setSaving(false);
    }
  };
  const apply = (patch: Partial<CollaborationConfig>) => {
    if (base) void save({ ...base.effective, ...patch }, true, "mode" in patch);
  };
  const selectSpecialists = (value: string[] | null) => {
    const current = base!.effective.enabledSpecialistIds;
    setSpecialists(!saving && JSON.stringify(current) === JSON.stringify(value) ? undefined
      : { value, original: specialists ? specialists.original : current });
    setNotice(undefined);
  };
  function toggle(field: "autoFollow" | "allowRedispatch" | "companionSubagents") {
    return <label className="flex min-h-9 items-center justify-between gap-3 text-sm">
      <span>{t(`collaboration.${field}`)}</span>
      <Switch disabled={saving} checked={config?.[field] ?? false} onCheckedChange={(value) => apply({ [field]: value })} />
    </label>;
  }
  const specialistId = config?.fusionSpecialistId ?? base?.defaultFusionId;
  const currentRole = enabled.find((role) => role.id === specialistId);
  const storedRole = library.data?.presets?.find((role) => role.id === specialistId);
  const modelAvailable = !config?.stewardModelId || models.some((model) => model.value === config.stewardModelId);
  const fusion = config?.mode === "FUSION";
  const boardOff = !fusion && boardSpecialist?.enabled === false;
  const items = fusion ? preview?.tools ?? [] :
    roles.filter((role) => preview?.available.includes(role.id)).map((role) => roles.some(r => r.id !== role.id && r.name === role.name) ? `${role.name} · ${role.key}` : role.name);
  const followingModel = scopeIsAssistant
    ? models.find((model) => model.value === (owner?.chatModelId || chatModelId))?.label
    : preview?.defaultModel;
  const otherCount = !fusion && preview ? preview.count - items.length : 0;
  return <Dialog open onOpenChange={onOpenChange}>
    <DialogContent className="flex max-h-[90dvh] flex-col gap-3 overflow-y-auto p-4 sm:max-w-xl sm:p-6">
      <DialogHeader>
        <DialogTitle>{t("collaboration.title")}</DialogTitle>
        <DialogDescription>{t(scopeIsAssistant ? "collaboration.assistant_hint" : "collaboration.chat_hint")}{" "}
          {page("companion.immediate")}
        </DialogDescription>
      </DialogHeader>
      {query.isPending ? <p role="status">{t("list.loading")}</p> : null}
      {query.isError ? <Button variant="outline" onClick={() => void query.refetch()}>{t("presets.retry")}</Button> : null}
      {generating && <p role="status" className="text-xs text-muted-foreground">{t("dispatch.generating")}</p>}
      {base && config ? <div className="min-h-24 min-w-0 space-y-2 overflow-y-auto px-1 pb-1">
        <div className="grid grid-cols-3 gap-1 rounded-lg bg-muted p-1">
          {(["SOLO", "FUSION", "TRINE"] as const).map((mode) => <Button type="button" size="sm"
            key={mode} disabled={saving} aria-pressed={config.mode === mode} variant={config.mode === mode ? "default" : "ghost"}
            onClick={() => apply({ mode })}>
            {config.mode === mode ? <Check className="size-3.5" /> : null}{t(`collaboration.modes.${mode}`)}
          </Button>)}
        </div>
        <div className="space-y-1 text-sm">
          <p>{t(legacy ? "collaboration.legacy" : inactiveSolo ? "collaboration.solo_off" : `collaboration.hint.${config.mode}`)}</p>
          {base.boardLocked ? <p>{t("collaboration.locked")}</p> :
            base.boardId && !legacy && (fusion || dispatching) && !boardOff ? <p>{t(`collaboration.board.${config.mode}`)}</p> : null}
          {base.boardId && dispatching && !fusion && library.data?.presets && !boardSpecialist?.enabled ?
            <p role="status" className="text-xs text-muted-foreground">{t(boardSpecialist ? "collaboration.disabled_board" : "collaboration.missing_board")}</p> : null}
          <p className="text-xs text-muted-foreground">{t(base.config ? "collaboration.explicit" :
            scopeIsAssistant ? "collaboration.automatic" : "collaboration.following")}</p>
        </div>
        {state ? <fieldset disabled={generating || saving}>
          <SubagentSwitches mode={config.mode} legacy={legacy} state={state} scope={scope} change={change} />
        </fieldset> :
          dispatch.isError ? <p className="text-xs" role="status">
            {t("dispatch.load_failed")}
            <Button size="sm" variant="link" onClick={() => void dispatch.refetch()}>{t("presets.retry")}</Button>
          </p> : <p className="text-xs" role="status">{t("list.loading")}</p>}
        {library.isError || library.data?.corrupt ? <p role="alert" className="text-sm text-destructive">
          {t(library.data?.corrupt ? "library.corrupt" : "presets.load_failed")}
          <Button variant="link" onClick={() => void library.refetch()}>{t("presets.retry")}</Button>
        </p> : null}
        {library.data?.presets && (fusion || dispatching) && !enabled.length ? <p role="status" className="text-sm text-muted-foreground">
          {t("collaboration.no_roles")}
        </p> : null}
        {config.mode === "FUSION" ? <div><label className="flex min-h-9 items-center justify-between gap-3 text-sm">{t("collaboration.specialist")}
          <select ref={roleSelect} className={selectClass} disabled={saving || !library.data?.presets} value={config.fusionSpecialistId ?? ""}
            onChange={(event) => apply({ fusionSpecialistId: event.target.value || null })}>
            <option value="">{t("collaboration.default_role")}</option>
            {!currentRole && config.fusionSpecialistId ? <option disabled value={config.fusionSpecialistId}>
              {storedRole?.name ?? config.fusionSpecialistId} · {t("collaboration.unavailable")}
            </option> : null}
            {enabled.map((role) => <option value={role.id} key={role.id}>
              {role.name}{preview?.unavailable[role.id] ? ` · ${reason(preview.unavailable[role.id])}` : ""}
            </option>)}
          </select>
        </label>
          {library.data?.presets && !currentRole && <span className="text-xs text-destructive">
            {t(storedRole?.builtinKind ? "collaboration.board_only" : "collaboration.unavailable")}
          </span>}
          {!currentRole && library.data?.presets && (enabled.length ?
            <Button type="button" size="sm" variant="link" onClick={() => { roleSelect.current?.focus(); roleSelect.current?.showPicker?.(); }}>{t("dispatch.repair")}</Button> :
            <Button asChild size="sm" variant="link"><Link target="_blank" rel="noopener" to="/settings/subagent-presets">{t("dispatch.repair")}</Link></Button>)}
        </div> : null}
        {config.mode !== "SOLO" ? <>
          <div ref={modelSelect} className="flex min-h-9 items-center justify-between gap-3 text-sm">{t("collaboration.model")}
            <ModelPicker disabled={saving} choice={{ modelId: config.stewardModelId, cliEffort: config.stewardCliEffort }}
              follow={[t("collaboration.model_chat"), followingModel].filter(Boolean).join(" · ")}
              allow={m => models.some(o => o.value === m.id)}
              onChange={({ modelId, cliEffort }) => apply({ stewardModelId: modelId ?? null, stewardCliEffort: cliEffort })} />
          </div>
          {!modelAvailable ? <p className="text-xs text-destructive">{t("presets.invalid_model_help")}</p> :
            companionIssue && companionIssue !== "missing" ? <p className="text-xs text-destructive">{reason(companionIssue)}</p> : null}
          {(!modelAvailable || companionIssue && companionIssue !== "missing") && <div className="flex flex-wrap gap-1">
            {config.stewardModelId && followingModel && <Button size="sm" variant="outline" type="button"
              onClick={() => apply({ stewardModelId: null, stewardCliEffort: null })}>{t("dispatch.follow_model", { model: followingModel })}</Button>}
            {models.length ? <Button type="button" size="sm" variant="link"
              onClick={() => { modelSelect.current?.querySelector("button")?.click(); }}>{t("dispatch.repair")}</Button> :
              <Button size="sm" variant="link" asChild><Link target="_blank" rel="noopener" to="/settings/providers">{t("dispatch.repair")}</Link></Button>}
          </div>}
          {toggle("autoFollow")}
          {preview?.problems.main && <p className="text-xs text-destructive">
            {reason(preview.problems.main)}
            <Button asChild size="sm" variant="link"><Link target="_blank" rel="noopener" to={`/settings/assistants/${base.assistantId}`}>{t("dispatch.repair")}</Link></Button>
          </p>}
        </> : null}
        {state && !legacy && (config.mode !== "SOLO" || dispatching) && <details className="border-t pt-2 text-sm">
          <summary className="cursor-pointer font-medium">{t("collaboration.controls")}</summary>
          {config.mode !== "SOLO" && toggle("companionSubagents")}
          {toggle("allowRedispatch")}
        </details>}
        {key && previewQuery.isPending ? <p role="status" className="text-xs text-muted-foreground">{t("collaboration.loading")}</p> : null}
        {key && previewQuery.isError ? <p role="status" className="text-xs text-muted-foreground">
          {t("collaboration.preview_failed")}
          <Button type="button" size="sm" variant="link" onClick={() => {
            if (previewQuery.error instanceof ApiError && previewQuery.error.code === 409) {
              void refresh();
            } else void previewQuery.refetch();
          }}>{t("presets.retry")}</Button>
        </p> : null}
        {preview && (fusion || dispatching) && !legacy && !companionIssue && (!blocked || items.length > 0) ?
          <details className="rounded-lg bg-muted/60 px-3 py-2 text-sm">
            <summary className="cursor-pointer font-medium">
              {t(fusion ? "collaboration.tools" : "collaboration.available", { count: fusion ? items.length : preview.count })}
              {scopeEdited && !fusion ? <span className="text-xs text-muted-foreground"> · {t("collaboration.saved")}</span> : null}
            </summary>
            <div className="mt-2 space-y-1 break-words text-xs text-muted-foreground">
              {items.length ? <p>{items.join(" · ")}</p> : fusion ? <p>{t("collaboration.no_tools")}</p> :
                !otherCount ? <p>{t("collaboration.adjust_scope")}</p> : null}
              {otherCount > 0 ? <p>{t("collaboration.other", { count: otherCount })}</p> : null}
            </div>
          </details> : null}
        {blocked && (fusion || dispatching) ? <p role="status" className="text-xs text-destructive">
          {reason(blocked)}
          {["changed", "unavailable"].includes(blocked) ?
            <Button size="sm" type="button" variant="link" onClick={() => void refresh()}>{t("dispatch.repair")}</Button> :
            <Button asChild size="sm" variant="link"><Link target="_blank" rel="noopener" to={
              owner?.workspaceId && ["codemode", "workspace"].includes(blocked) ? `/workspaces/${owner.workspaceId}` :
                `/settings/assistants/${base.assistantId}`
            }>{t("dispatch.repair")}</Link></Button>}
        </p> : null}
        {!fusion && dispatching && !legacy && preview && roles.filter((role) =>
          selected.includes(role.id) && preview.unavailable[role.id]
        ).map((role) => <div className="text-xs text-destructive" key={role.id}>
          {role.name} · {reason(preview.unavailable[role.id])}
          <Button variant="link" size="sm" type="button" onClick={() => {
            setShowScope(true);
            pool.current?.scrollIntoView({ block: "nearest" });
          }}>{t("dispatch.repair")}</Button>
          <Button asChild size="sm" variant="link">
            <Link target="_blank" rel="noopener" to={`/settings/subagent-presets?edit=${encodeURIComponent(role.id)}`}>{t("library.edit_global")}</Link>
          </Button>
        </div>)}
        {!fusion && dispatching ? <details ref={pool} className="rounded-lg border p-3" open={showScope}
          onToggle={(event) => setShowScope(event.currentTarget.open)}>
          <summary className="cursor-pointer text-sm font-medium">
            {legacy ? t("collaboration.activate") :
              t(config.enabledSpecialistIds == null ? "collaboration.library" : "collaboration.selected",
                { count: enabled.filter((role) => selected.includes(role.id)).length })}
          </summary>
          <p className="mt-2 text-xs text-muted-foreground">{t("collaboration.directory_hint")}</p>
          {config.mode === "TRINE" ? <p className="mt-1 text-xs text-muted-foreground">{t("collaboration.board_role")}</p> : null}
          <div className="my-2 flex flex-wrap gap-2">
            <Button variant={config.enabledSpecialistIds == null ? "secondary" : "outline"} size="sm"
              onClick={() => selectSpecialists(null)}>{t("collaboration.use_library")}</Button>
            <Button variant={config.enabledSpecialistIds?.length === 0 ? "secondary" : "outline"} size="sm"
              onClick={() => selectSpecialists([])}>{t("collaboration.none")}</Button>
          </div>
          {library.isPending ? <p>{t("list.loading")}</p> : null}
          {key && needsAll && allRolesQuery.isPending ? <p role="status" className="text-xs">{t("collaboration.loading")}</p> : null}
          {key && needsAll && allRolesQuery.isError ? <p role="status" className="text-xs">{t("collaboration.preview_failed")}</p> : null}
          {needsAll && !blocked && directory?.problems.workspace ?
            <p role="status" className="text-xs text-destructive">{reason(directory.problems.workspace)}</p> : null}
          {specialistCategories.map((category) => {
            const rows = roles.filter((role) => role.category === category);
            return rows.length ? <fieldset key={category} className="mt-3 space-y-2">
              <legend className="text-xs text-muted-foreground">{t(`library.categories.${category}`)}</legend>
              {rows.map((role) => <label className="flex gap-2 text-sm" key={role.id}>
                <input type="checkbox" className="mt-1 self-start" checked={selected.includes(role.id)}
                  disabled={!role.enabled && !selected.includes(role.id)}
                  onChange={(event) => selectSpecialists(event.target.checked
                    ? [...selected, role.id] : selected.filter((key) => key !== role.id))} />
                <span>{role.name} {!role.enabled ? t("presets.disabled") : null}
                  <span className="block text-xs text-muted-foreground">{role.enabled && directory?.unavailable[role.id]
                    ? reason(directory.unavailable[role.id]) : role.description}</span>
                  {directory?.roleTools?.[role.id] && <span className="block break-words text-xs text-muted-foreground">
                    {directory.roleTools[role.id].join(" · ") || t("collaboration.no_tools")}
                  </span>}
                </span>
              </label>)}
            </fieldset> : null;
          })}
          {library.data?.presets && missing.length ? <Button variant="link" size="sm"
            onClick={() => selectSpecialists(selected.filter((key) => !missing.includes(key)))}>
            {t("collaboration.clear_missing", { count: missing.length })}
          </Button> : null}
        </details> : null}
        {config.mode !== "SOLO" ? <label className="grid gap-1 text-sm">{t("collaboration.instructions")}
          <Textarea rows={4} value={config.instructions} onChange={({ target: { value } }) => {
            setNotice(undefined);
            setInstructions(!saving && value === base.effective.instructions ? undefined
              : { value, original: instructions?.original ?? base.effective.instructions });
          }} />
        </label> : null}
        <div className="flex flex-wrap items-center justify-between">
          <Button variant="link" asChild size="sm"><Link to="/settings/subagent-presets">
            <UsersRound />{t("library.manage")}
          </Link></Button>
          {onMaterials && !scopeIsAssistant && !legacy && config.mode !== "SOLO" && (
            <Button type="button" variant="link" size="sm" onClick={() => {
              onOpenChange(false);
              onMaterials();
            }}>{t("dispatch.deliver")}</Button>
          )}
        </div>
      </div> : null}
      {notice && !error && <p role="status" className="text-xs text-muted-foreground">{notice}</p>}
      {error && <p role="alert" className="text-sm text-destructive">{error}</p>}
      {(conflict || changedElsewhere || draft) && <div className="max-h-[25dvh] shrink-0 overflow-y-auto text-xs">
        {(conflict || changedElsewhere) && <p role="alert" className="text-destructive">
          {page(draft ? "companion.conflictDraft" : "companion.conflictSwitch")}
          <Button size="xs" variant="link" onClick={() => void refresh()}>{page("companion.refreshSettings")}</Button>
        </p>}
        {draft && <details>
          <summary className="cursor-pointer">{page("companion.unsaved")}</summary>
          <pre className="select-text whitespace-pre-wrap [overflow-wrap:anywhere]">{draftText()}</pre>
          <Button variant="link" size="xs" onClick={() => void copyTextToClipboard(draftText())
            .then(() => toast.success(page("companion.copied")), () => toast.error(page("companion.copyFailed")))}>
            {page("companion.copyDraft")}
          </Button>
          {base && (changedElsewhere || conflict) && <>
            <p className="font-medium">{page("companion.savedValues")}</p>
            <pre className="select-text whitespace-pre-wrap [overflow-wrap:anywhere]">{draftText(base.effective)}</pre>
          </>}
        </details>}
      </div>}
      <DialogFooter className="sm:flex-wrap sm:justify-between">
        {base?.config ? <Button disabled={saving} variant="outline" onClick={() => {
          if (!draft || window.confirm(t("collaboration.discard_confirm"))) void save(null);
        }}><RotateCcw />{t(scopeIsAssistant ? "collaboration.reset" : "collaboration.follow")}</Button> : null}
        <div className="ml-auto flex flex-wrap justify-end gap-2">
          <Button variant={draft ? "ghost" : "default"} disabled={saving && draft} onClick={() => {
            if (draft) {
              setInstructions(undefined);
              setSpecialists(undefined);
            }
            onOpenChange(false);
          }}>
            {draft ? page("companion.discardEdits") : t("collaboration.done")}
          </Button>
          {draft && config && <Button disabled={saving} onClick={() => void save(config, false, legacy && scopeEdited)}>
            {page(instructions && specialists ? "companion.saveBoth" : instructions ? "companion.saveInstructions" : "companion.saveSpecialists")}
          </Button>}
        </div>
      </DialogFooter>
    </DialogContent>
  </Dialog>;
}
