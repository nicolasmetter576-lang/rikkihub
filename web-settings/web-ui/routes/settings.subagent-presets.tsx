import { useSettingsDraft } from "@overlay/hooks/use-settings-draft";
import { SettingsReadStatus, ListPosition } from "@overlay/components/settings/settings-ui";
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

export interface SpecialistReturnTarget {
  presetId?: string;
  action: "edit" | "clone" | "create" | "template";
  nextId?: string;
  prevId?: string;
  top?: number;
  scrollY?: number;
}

interface EditorState {
  draft: SubagentPresetDraft;
  presetId?: string;
  baseVersion?: number;
  initial: string;
  returnTo?: SpecialistReturnTarget;
}

const EDITABLE_FIELD_SELECTOR =
  "input:not(:disabled):not([type='hidden']), textarea:not(:disabled), select:not(:disabled)";

function isFocusableControl(element: HTMLElement | null): element is HTMLElement {
  return element !== null && !("disabled" in element && (element as HTMLButtonElement).disabled);
}

export function focusSpecialistEditor(container: HTMLElement | null): HTMLElement | null {
  if (!container) return null;
  const field = container.querySelector<HTMLElement>(EDITABLE_FIELD_SELECTOR);
  if (field) {
    field.focus({ preventScroll: true });
    field.scrollIntoView({ block: "center" });
    return field;
  }
  container.scrollIntoView({ block: "start" });
  return null;
}

export function captureSpecialistReturn(
  trigger: HTMLElement | null,
  action: SpecialistReturnTarget["action"],
  preset?: { id: string; visible: readonly Pick<LibrarySubagentPreset, "id">[]; index: number },
  viewport: Pick<Window, "scrollY"> = window,
): SpecialistReturnTarget {
  const anchor = action === "template"
    ? (trigger?.closest("details")?.querySelector<HTMLElement>("summary") ?? trigger)
    : trigger;
  return {
    action,
    ...(preset ? {
      presetId: preset.id,
      nextId: preset.visible[preset.index + 1]?.id,
      prevId: preset.visible[preset.index - 1]?.id,
    } : {}),
    top: anchor ? anchor.getBoundingClientRect().top : undefined,
    scrollY: viewport.scrollY,
  };
}

function findPresetAction(root: HTMLElement, presetId: string, preferred: "edit" | "clone"): HTMLElement | null {
  const row = Array.from(root.querySelectorAll<HTMLElement>("[data-preset-id]"))
    .find((entry) => entry.dataset.presetId === presetId);
  if (!row) return null;
  const primary = row.querySelector<HTMLElement>(`[data-preset-action="${preferred}"]`);
  if (isFocusableControl(primary)) return primary;
  const edit = preferred === "edit" ? null : row.querySelector<HTMLElement>('[data-preset-action="edit"]');
  return isFocusableControl(edit) ? edit : null;
}

function findReturnControl(root: HTMLElement, target: SpecialistReturnTarget): HTMLElement | null {
  if (target.presetId) {
    const exact = findPresetAction(root, target.presetId, target.action === "clone" ? "clone" : "edit");
    if (exact) return exact;
    for (const neighborId of [target.nextId, target.prevId]) {
      if (!neighborId) continue;
      const neighbor = findPresetAction(root, neighborId, "edit");
      if (neighbor) return neighbor;
    }
    return null;
  }
  const trigger = root.querySelector<HTMLElement>(`[data-preset-action="${target.action}"]`);
  return isFocusableControl(trigger) ? trigger : null;
}

export function restoreSpecialistListPosition(
  root: HTMLElement | null,
  target: SpecialistReturnTarget,
  viewport: Pick<Window, "scrollY" | "innerHeight" | "scrollTo"> = window,
): HTMLElement | null {
  if (!root) return null;
  const control = findReturnControl(root, target);
  if (control) {
    control.focus({ preventScroll: true });
    if (target.top !== undefined) {
      const rect = control.getBoundingClientRect();
      let desiredTop = target.top;
      if (viewport.innerHeight > 0) {
        const minTop = Math.min(48, viewport.innerHeight);
        const maxTop = Math.max(minTop, viewport.innerHeight - Math.max(rect.height, 36) - 8);
        if (desiredTop < minTop || desiredTop + rect.height > viewport.innerHeight) {
          desiredTop = Math.min(Math.max(desiredTop, minTop), maxTop);
        }
      }
      viewport.scrollTo({ top: Math.max(0, viewport.scrollY + rect.top - desiredTop), behavior: "instant" });
    } else {
      control.scrollIntoView({ block: "center" });
    }
    return control;
  }
  const fallback = [
    'input[type="search"]',
    '[data-preset-action="create"]',
    '[data-preset-action="edit"]',
  ].map((selector) => root.querySelector<HTMLElement>(selector)).find(isFocusableControl) ?? null;
  fallback?.focus({ preventScroll: true });
  if (target.scrollY !== undefined) {
    viewport.scrollTo({ top: Math.max(0, target.scrollY), behavior: "instant" });
  }
  return fallback;
}

export default function SubagentPresetLibraryPage() {
  const { t } = useTranslation("workspace");
  const [params] = useSearchParams();
  const queries = useQueryClient();
  useSubagentPresetUpdates();
  const providers = useSettingsStore((state) => state.settings?.providers);
  const library = useQuery({ queryKey: subagentPresetLibraryQueryKey, queryFn: subagentPresetLibraryApi.list });
  const workspaces = useQuery({ queryKey: workspaceQueryKeys.list, queryFn: workspaceApi.list, retry: false });
  const targets = workspaces.data ?? [];
  const templates = useQuery({ queryKey: ["subagent-preset-templates"], queryFn: workspaceSubagentPresetsApi.templates });
  const [editor, setEditor] = useSettingsDraft<EditorState | null>("specialist-editor", null);
  const [error, setError] = React.useState<string | null>(null);
  const [busy, setBusy] = React.useState(false);
  const inFlight = React.useRef(false);
  const sectionRef = React.useRef<HTMLElement>(null);
  const editorBox = React.useRef<HTMLDivElement>(null);
  const wasEditing = React.useRef(Boolean(editor));
  const pendingFocusEditor = React.useRef(false);
  const pendingReturn = React.useRef<SpecialistReturnTarget | null>(null);
  const [filter, setFilter] = useSettingsDraft("specialist-search", "");
  const [category, setCategory] = useSettingsDraft("specialist-category", "");
  const presets = library.data?.presets ?? [];
  const latest = presets.find((preset) => preset.id === editor?.presetId);
  const systemRole = latest?.builtinKind === "BOARD_MAINTAINER";
  const models = React.useMemo(() => subagentPresetModels(providers, systemRole), [providers, systemRole]);
  const stale = !!editor && subagentPresetDraftIsStale(editor.baseVersion, latest);
  const changed = !!editor && editor.initial !== JSON.stringify(editor.draft);
  const open = (draft: SubagentPresetDraft | null, preset?: LibrarySubagentPreset, returnTo?: SpecialistReturnTarget) => {
    if (changed && !window.confirm(t("presets.discard_confirm"))) return;
    if (draft) {
      pendingFocusEditor.current = true;
      pendingReturn.current = null;
      setEditor({
        draft,
        presetId: preset?.id,
        baseVersion: preset?.version,
        initial: JSON.stringify(draft),
        returnTo: returnTo ?? editor?.returnTo,
      });
    } else {
      pendingReturn.current = editor?.returnTo ?? (editor?.presetId ? { presetId: editor.presetId, action: "edit" } : null);
      setEditor(null);
    }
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
      setEditor((current) => current ?? {
        draft,
        presetId: preset.id,
        baseVersion: preset.version,
        initial: JSON.stringify(draft),
        returnTo: { presetId: preset.id, action: "edit" },
      });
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
      : subagentPresetLibraryApi.create(editor.draft), () => {
      pendingReturn.current = editor.returnTo ?? (editor.presetId ? { presetId: editor.presetId, action: "edit" } : { action: "create" });
      setEditor(current => current === editor ? null : current);
    });
  };
  const corrupt = library.data?.corrupt || (library.data != null && library.data.presets === null);
  const missing = library.data?.missingBuiltIns ?? [];
  const addable = missing.filter((item) => !presets.some((preset) => preset.key === item.key));
  const query = filter.trim().toLocaleLowerCase();
  const visible = presets.filter((item) => (!category || category === item.category) &&
    [item.name, item.key, item.description].some((value) => value.toLocaleLowerCase().includes(query)));

  React.useLayoutEffect(() => {
    if (editor) {
      pendingReturn.current = null;
      if (!editorBox.current) return;
      const shouldFocus = !wasEditing.current || pendingFocusEditor.current;
      wasEditing.current = true;
      pendingFocusEditor.current = false;
      if (shouldFocus) focusSpecialistEditor(editorBox.current);
      return;
    }
    wasEditing.current = false;
    const target = pendingReturn.current;
    if (!target || !library.data || corrupt) return;
    pendingReturn.current = null;
    restoreSpecialistListPosition(sectionRef.current, target);
  }, [editor, library.data, corrupt]);

  return <section ref={sectionRef} className="space-y-4">
    <h1 className="text-lg font-semibold">{t("library.title")} <span className="text-sm font-normal text-muted-foreground">{presets.length} / 64</span></h1>
    {presets.length > 0 && <p className="text-sm text-muted-foreground">{t("library.help")}</p>}
    {presets.length > 0 && <p className="text-xs text-muted-foreground">{t("presets.execution_notice")}</p>}
    {library.isPending ? <p data-settings-pending="">{t("list.loading")}</p> : null}
    {library.isError ? <div role="alert">{t("presets.load_failed")} <Button onClick={() => void library.refetch()}>{t("presets.retry")}</Button></div> : null}
    {corrupt ? <div className="space-y-2"><p role="alert" className="text-destructive">{t("library.corrupt")}</p>
      <Button variant="destructive" disabled={busy} onClick={() => { if (window.confirm(t("library.reset_confirm"))) void execute(subagentPresetLibraryApi.reset, () => { pendingReturn.current = null; setEditor(null); }); }}>{t("presets.reset")}</Button>
    </div> : library.data ? <>
      {!editor ? <div className="flex flex-wrap gap-2">
        <Button data-preset-action="create" disabled={busy || presets.length >= 64} onClick={(event) => open(newSubagentPresetDraft(), undefined, captureSpecialistReturn(event.currentTarget, "create"))}><Plus className="size-4" />{t("presets.create")}</Button>
        {missing.length ? <Button variant="outline" disabled={busy || !addable.length || presets.length >= 64}
          onClick={() => void execute(() => subagentPresetLibraryApi.fill(presets))}>
          {t("library.fill", { count: Math.min(addable.length, 64 - presets.length) })}
        </Button> : null}
        <details className="w-full">
          <summary data-preset-action="template" className="cursor-pointer text-sm text-muted-foreground">{t("library.templates")}</summary>
          <div className="mt-2 flex flex-wrap gap-2">
        {(templates.data ?? []).map((template) => <Button key={template.key} variant="outline" size="sm" disabled={busy || presets.length >= 64}
          onClick={(event) => open({ ...subagentPresetDraft(template), key: uniqueSubagentPresetKey(template.key, presets) }, undefined, captureSpecialistReturn(event.currentTarget, "template"))}>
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
      {workspaces.isError && visible.some(item => item.workspaceIds.length) && <SettingsReadStatus
        error={workspaces.error} retry={() => void workspaces.refetch()} stale={!!workspaces.data} />}
      {!editor && visible.length ? <ul className="divide-y overflow-hidden rounded-xl border">{visible.map((preset, index) => <li key={preset.id} data-preset-id={preset.id} className="space-y-2 p-3">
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
          preset.workspaceIds.length ? <p className="text-xs">{t("library.assigned", { count: preset.workspaceIds.length })} · {preset.workspaceIds.map((id) => targets.find((workspace) => workspace.id === id)?.name ?? t(workspaces.data ? "settings:assistants.workspace_missing" : "settings:assistants.workspace_unknown")).join(", ")}</p> : null}
        <div className="flex flex-wrap gap-2">
          <Button data-preset-action="edit" size="sm" variant="outline" disabled={busy} onClick={(event) => open(subagentPresetDraft(preset), preset, captureSpecialistReturn(event.currentTarget, "edit", { id: preset.id, visible, index }))}><Pencil className="size-4" />{t("presets.edit")}</Button>
          <Button data-preset-action="clone" size="sm" variant="outline" disabled={busy || presets.length >= 64} onClick={(event) => open(cloneSubagentPreset(preset, presets), undefined, captureSpecialistReturn(event.currentTarget, "clone", { id: preset.id, visible, index }))}><Copy className="size-4" />{t("presets.clone")}</Button>
          {!category && !query ? ([-1, 1] as const).map((delta) => <Button key={delta} size="icon-sm" variant="outline"
            disabled={busy || index + delta < 0 || index + delta >= presets.length}
            aria-label={t(delta < 0 ? "presets.move_up" : "presets.move_down") + " " + preset.name}
            onClick={() => void execute(() => subagentPresetLibraryApi.reorder(subagentPresetOrderRequest(presets, preset.id, delta)))}>
            {delta < 0 ? <ArrowUp /> : <ArrowDown />}
          </Button>) : null}
          {!category && !query && <ListPosition name={preset.name} count={presets.length} index={index} disabled={busy}
            move={target => void execute(() => subagentPresetLibraryApi.reorder(subagentPresetOrderRequest(presets, preset.id, target - index)))} />}
          <Button size="sm" variant="ghost" className="text-destructive" disabled={busy} onClick={() => { if (window.confirm(t("library.delete_confirm", { name: preset.name }))) void execute(() => subagentPresetLibraryApi.delete(preset.id, preset.version)); }}><Trash2 className="size-4" />{t("presets.delete")}</Button>
        </div>
      </li>)}</ul> : null}
      {editor ? <div ref={editorBox} className="space-y-3 scroll-mt-14">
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
