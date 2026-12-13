import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useSearchParams } from "react-router";
import { useTranslation } from "react-i18next";
import { ArrowDown, ArrowUp, Copy, Pencil, Plus, Trash2 } from "lucide-react";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { Switch } from "~/components/ui/switch";
import { useSettingsStore } from "~/stores/settings";
import { SpecialistScope, SubagentPresetEditor } from "@overlay/components/workspace/workspace-subagent-presets";
import { useSubagentPresetUpdates } from "@overlay/hooks/use-subagent-preset-updates";
import { workspaceApi, workspaceQueryKeys, workspaceSubagentPresetsApi } from "@overlay/lib/workspace";
import { invalidateSubagentPresetLibrary, subagentPresetLibraryApi, subagentPresetLibraryQueryKey } from "@overlay/lib/subagent-preset-library";
import { cloneSubagentPreset, isSubagentPresetConflict, newSubagentPresetDraft, subagentPresetDraft, subagentPresetDraftIsStale, subagentPresetModels, subagentPresetModelConfigConflict, uniqueSubagentPresetKey, validateSubagentPresetDraft } from "@overlay/lib/subagent-presets";
import type { LibrarySubagentPreset, SubagentPresetDraft } from "@overlay/types/subagent-preset";
import { specialistCategories } from "@overlay/types/subagent-preset";
import { subagentPresetOrderRequest } from "@overlay/lib/subagent-presets";

interface EditorState {
  draft: SubagentPresetDraft;
  presetId?: string;
  baseVersion?: number;
  initial: string;
}

export default function SubagentPresetLibraryPage() {
  const { t } = useTranslation("workspace");
  const [params] = useSearchParams();
  const queries = useQueryClient();
  useSubagentPresetUpdates();
  const providers = useSettingsStore((state) => state.settings?.providers);
  const library = useQuery({ queryKey: subagentPresetLibraryQueryKey, queryFn: subagentPresetLibraryApi.list });
  const workspaces = useQuery({ queryKey: workspaceQueryKeys.list, queryFn: workspaceApi.list });
  const targets = workspaces.data ?? [];
  const templates = useQuery({ queryKey: ["subagent-preset-templates"], queryFn: workspaceSubagentPresetsApi.templates });
  const [editor, setEditor] = React.useState<EditorState | null>(null);
  const [error, setError] = React.useState<string | null>(null);
  const [busy, setBusy] = React.useState(false);
  const inFlight = React.useRef(false);
  const [filter, setFilter] = React.useState("");
  const [category, setCategory] = React.useState("");
  const presets = library.data?.presets ?? [];
  const latest = presets.find((preset) => preset.id === editor?.presetId);
  const systemRole = latest?.builtinKind === "BOARD_MAINTAINER";
  const models = React.useMemo(() => subagentPresetModels(providers, systemRole), [providers, systemRole]);
  const stale = !!editor && subagentPresetDraftIsStale(editor.baseVersion, latest);
  const changed = !!editor && editor.initial !== JSON.stringify(editor.draft);
  const open = (draft: SubagentPresetDraft | null, preset?: LibrarySubagentPreset) => {
    if (changed && !window.confirm(t("presets.discard_confirm"))) return;
    setEditor(draft ? { draft, presetId: preset?.id, baseVersion: preset?.version, initial: JSON.stringify(draft) } : null);
    setError(null);
  };
  // A navigation deep-link opens once. Background updates never overwrite a pending draft.
  const handledLink = React.useRef<string | null>(null);
  const requestedId = params.get("edit");
  React.useEffect(() => {
    if (!requestedId || handledLink.current === requestedId || !library.data) return;
    handledLink.current = requestedId;
    const preset = library.data.presets?.find((entry) => entry.id === requestedId);
    if (preset) {
      const draft = subagentPresetDraft(preset);
      setEditor((current) => current ?? { draft, presetId: preset.id, baseVersion: preset.version, initial: JSON.stringify(draft) });
    }
  }, [requestedId, library.data]);

  const execute = async (operation: () => Promise<unknown>, after?: () => void) => {
    if (inFlight.current) return;
    inFlight.current = true;
    setBusy(true); setError(null);
    try { await operation(); after?.(); invalidateSubagentPresetLibrary(queries); }
    catch (caught) {
      setError(isSubagentPresetConflict(caught) ? t("presets.conflict") : caught instanceof Error ? caught.message : t("presets.save_failed"));
      if (isSubagentPresetConflict(caught)) invalidateSubagentPresetLibrary(queries);
    } finally { inFlight.current = false; setBusy(false); }
  };
  const save = () => {
    if (!editor) return;
    const validation = validateSubagentPresetDraft(editor.draft, presets, editor.presetId);
    if (validation) { setError(t(`presets.errors.${validation}`)); return; }
    if (editor.draft.modelSelection === "fixed" && !models.some((model) => model.value === editor.draft.modelId) &&
        !(editor.presetId && latest?.modelSelection === "fixed" && latest.modelId === editor.draft.modelId)) {
      setError(t("presets.errors.model_invalid")); return;
    }
    void execute(() => editor.presetId && editor.baseVersion !== undefined
      ? subagentPresetLibraryApi.update(editor.presetId, editor.draft, editor.baseVersion)
      : subagentPresetLibraryApi.create(editor.draft), () => setEditor(null));
  };
  const corrupt = library.data?.corrupt || (library.data != null && library.data.presets === null);
  const missing = library.data?.missingBuiltIns ?? [];
  const addable = missing.filter((item) => !presets.some((preset) => preset.key === item.key));
  const query = filter.trim().toLocaleLowerCase();
  const visible = presets.filter((item) => (!category || category === item.category) &&
    [item.name, item.key, item.description].some((value) => value.toLocaleLowerCase().includes(query)));
  return <section className="space-y-4">
    <h1 className="text-lg font-semibold">{t("library.title")} <span className="text-sm font-normal text-muted-foreground">{presets.length} / 64</span></h1>
    <p className="text-sm text-muted-foreground">{t("library.help")}</p>
    <p className="text-xs text-muted-foreground">{t("presets.execution_notice")}</p>
    {library.isPending ? <p>{t("list.loading")}</p> : null}
    {library.isError ? <div role="alert">{t("presets.load_failed")} <Button onClick={() => void library.refetch()}>{t("presets.retry")}</Button></div> : null}
    {corrupt ? <div className="space-y-2"><p role="alert" className="text-destructive">{t("library.corrupt")}</p>
      <Button variant="destructive" disabled={busy} onClick={() => { if (window.confirm(t("library.reset_confirm"))) void execute(subagentPresetLibraryApi.reset, () => setEditor(null)); }}>{t("presets.reset")}</Button>
    </div> : library.data ? <>
      {!editor ? <div className="flex flex-wrap gap-2">
        <Button disabled={busy || presets.length >= 64} onClick={() => open(newSubagentPresetDraft())}><Plus className="size-4" />{t("presets.create")}</Button>
        {missing.length ? <Button variant="outline" disabled={busy || !addable.length || presets.length >= 64}
          onClick={() => void execute(() => subagentPresetLibraryApi.fill(presets))}>
          {t("library.fill", { count: Math.min(addable.length, 64 - presets.length) })}
        </Button> : null}
        <details className="w-full">
          <summary className="cursor-pointer text-sm text-muted-foreground">{t("library.templates")}</summary>
          <div className="mt-2 flex flex-wrap gap-2">
        {(templates.data ?? []).map((template) => <Button key={template.key} variant="outline" size="sm" disabled={busy || presets.length >= 64}
          onClick={() => open({ ...subagentPresetDraft(template), key: uniqueSubagentPresetKey(template.key, presets) })}>
          {t("presets.from_template", { name: t(`presets.templates.${template.key}`, { defaultValue: template.name }) })}
        </Button>)}
          </div>
        </details>
        {missing.length > 0 ? <p className="w-full text-xs text-muted-foreground">{t("library.missing", { names: missing.map((row) => row.name).join(", ") })}</p> : null}
      </div> : null}
      {presets.length === 0 && !editor ? <p className="text-sm text-muted-foreground">{t("library.empty")}</p> : null}
      {!editor && presets.length > 0 ? <div className="flex flex-wrap gap-2">
        <Input className="min-w-40 flex-1" type="search" value={filter} placeholder={t("library.search")}
          aria-label={t("library.search")} onChange={(event) => setFilter(event.target.value)} />
        <select className="h-9 rounded-md border bg-background px-3 text-sm" aria-label={t("library.category")}
          value={category} onChange={(event) => setCategory(event.target.value)}>
          <option value="">{t("library.all")}</option>
          {specialistCategories.map((item) => <option value={item} key={item}>{t(`library.categories.${item}`)}</option>)}
        </select>
        {query || category ? <p className="w-full text-xs text-muted-foreground">{t("library.filtered", { count: visible.length })}</p> : null}
      </div> : null}
      {!editor && visible.length ? <ul className="divide-y overflow-hidden rounded-xl border">{visible.map((preset, index) => <li key={preset.id} className="space-y-2 p-3">
        <div className="flex flex-wrap items-center gap-2"><strong className="min-w-0 max-w-full break-words">{preset.name}</strong><code className="break-all text-xs">{preset.key}</code>
          <span className="text-xs text-muted-foreground">{t(preset.builtIn ? "library.builtin" : "library.custom")} · v{preset.version}</span>
          <label className="ml-auto flex items-center gap-2 text-xs">
            {t(preset.enabled ? "presets.enabled" : "presets.disabled")}
            <Switch size="sm" checked={preset.enabled} disabled={busy} aria-label={preset.name}
              onCheckedChange={() => void execute(() => subagentPresetLibraryApi.toggle(preset))} />
          </label>
        </div>
        <p className="text-sm text-muted-foreground">{preset.description}</p>
        <SpecialistScope preset={preset} />
        {preset.builtinKind ? <p className="text-xs text-muted-foreground">{t("library.system_hint")}</p> :
          preset.workspaceIds.length ? <p className="text-xs">{t("library.assigned", { count: preset.workspaceIds.length })} · {preset.workspaceIds.map((id) => targets.find((workspace) => workspace.id === id)?.name ?? id).join(", ")}</p> : null}
        <div className="flex flex-wrap gap-2">
          <Button size="sm" variant="outline" disabled={busy} onClick={() => open(subagentPresetDraft(preset), preset)}><Pencil className="size-4" />{t("presets.edit")}</Button>
          <Button size="sm" variant="outline" disabled={busy || presets.length >= 64} onClick={() => open(cloneSubagentPreset(preset, presets))}><Copy className="size-4" />{t("presets.clone")}</Button>
          {!category && !query ? ([-1, 1] as const).map((delta) => <Button key={delta} size="icon-sm" variant="outline"
            disabled={busy || index + delta < 0 || index + delta >= presets.length}
            aria-label={t(delta < 0 ? "presets.move_up" : "presets.move_down") + " " + preset.name}
            onClick={() => void execute(() => subagentPresetLibraryApi.reorder(subagentPresetOrderRequest(presets, preset.id, delta)))}>
            {delta < 0 ? <ArrowUp /> : <ArrowDown />}
          </Button>) : null}
          <Button size="sm" variant="destructive" disabled={busy} onClick={() => { if (window.confirm(t("library.delete_confirm", { name: preset.name }))) void execute(() => subagentPresetLibraryApi.delete(preset.id, preset.version)); }}><Trash2 className="size-4" />{t("presets.delete")}</Button>
        </div>
      </li>)}</ul> : null}
      {editor ? <div className="space-y-3">
        <h2 className="break-words text-base font-medium">{editor.presetId ? editor.draft.name : t("presets.create")}</h2>
        {stale ? <div role="alert" className="text-sm text-destructive">{t("presets.conflict")} <Button variant="outline" disabled={busy} onClick={() => latest ? open(subagentPresetDraft(latest), latest) : open(null)}>{t("presets.reload")}</Button></div> : null}
        <SubagentPresetEditor draft={editor.draft} immutableKey={!!editor.presetId} models={models} busy={busy} error={error} original={latest} stale={stale}
          invalidModel={editor.draft.modelSelection === "fixed" && !models.some((model) => model.value === editor.draft.modelId)}
          modelConflict={subagentPresetModelConfigConflict(editor.draft, providers)} workspaceAllowsContext={true}
          onChange={(draft) => { setEditor({ ...editor, draft }); setError(null); }} onSave={save} onCancel={() => open(null)} />
      </div> : null}
    </> : null}
    {!editor && error ? <p role="alert" className="text-sm text-destructive">{error}</p> : null}
  </section>;
}
