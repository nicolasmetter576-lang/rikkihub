import { ModelField } from "@overlay/components/settings/model-field";
import { chatChoice, choiceDetails } from "~/lib/cli-models";
import * as React from "react";

import { ArrowDown, ArrowUp, Pencil, Trash2, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
import { useSettingsStore } from "~/stores";
import { ApiError } from "~/services/api";
import { panelSession } from "~/hooks/use-panel-draft";
import { createId } from "@overlay/lib/id";
import { useSettingsDraft, queueSetting } from "@overlay/hooks/use-settings-draft";
import { useSettingsRead } from "@overlay/hooks/use-settings-read";
import { SettingsField, SettingsPageHeader, SettingsReadStatus, TextLimit } from "@overlay/components/settings/settings-ui";
import {
  fetchTuiqiaoConfig,
  TUIQIAO_EXPLANATIONS,
  TUIQIAO_MODES,
  tuiqiaoRolesPatch,
  updateTuiqiaoConfig,
  type TuiqiaoConfig,
  type TuiqiaoConfigPatch,
  type TuiqiaoMode,
  type TuiqiaoRole,
} from "@overlay/lib/tuiqiao";


type RoleDraft = Omit<TuiqiaoRole, "id" | "modelMissing">;
type RoleEdit = { target: string; original?: TuiqiaoRole; draft: RoleDraft };
type RoleChange = (roles: TuiqiaoRole[]) => TuiqiaoRole[];

const roleFields = ["name", "prompt", "modes", "modelId", "enabled"] as const;
type RoleField = typeof roleFields[number];

function roleValue(role: RoleDraft, key: RoleField) {
  if (key === "modelId") return JSON.stringify([role.modelId, role.cliEffort]);
  if (key === "modes") return JSON.stringify([...role.modes].sort());
  return role[key];
}

function roleField(role: RoleDraft, key: RoleField) {
  return key === "modelId" ? { modelId: role.modelId, cliEffort: role.cliEffort } : { [key]: role[key] };
}

const sameRole = (a: RoleDraft, b: RoleDraft) => roleFields.every(key => roleValue(a, key) === roleValue(b, key));

function mergeRole(original: RoleDraft, draft: RoleDraft, current: TuiqiaoRole) {
  const merged = { ...current };
  const conflicts: RoleField[] = [];
  for (const key of roleFields) {
    const before = roleValue(original, key);
    const local = roleValue(draft, key);
    const latest = roleValue(current, key);
    if (before === local) continue;
    if (latest !== before && latest !== local) conflicts.push(key);
    Object.assign(merged, roleField(draft, key));
  }
  return { merged, conflicts };
}

const emptyRole = (): RoleDraft => ({ name: "", prompt: "", modes: ["SENTENCE", "PARAGRAPH"], modelId: null, enabled: true });

export function focusConflictArea(container: HTMLElement | null): HTMLElement | null {
  if (!container) return null;
  container.scrollIntoView?.({ block: "nearest" });
  const target = container.querySelector<HTMLElement>("button:not(:disabled)") ?? container;
  target.focus({ preventScroll: true });
  return target;
}

/** 推敲设置（与 App「设置 → 推敲」同一份配置）：候选、推敲角色、文件类型、默认改写提示词。 */
export default function SettingsTuiqiaoPage() {
  const { t } = useTranslation("settings");
  const settings = useSettingsStore(s => s.settings);
  const { config, setConfig, error, retry, latest } = useSettingsRead("tuiqiao", fetchTuiqiaoConfig);
  const [saving, setSaving] = useSettingsDraft<string[]>("tuiqiao-saving", []);
  const [active, setActive] = useSettingsDraft<string | null>("tuiqiao-role", null);
  const [edits, setEdits] = useSettingsDraft<Record<string, RoleEdit>>("tuiqiao-roles", {});
  const editing = active ? edits[active] : undefined;
  const [pending, setPending] = useSettingsDraft<RoleChange[]>("tuiqiao-pending", []);
  const [extInput, setExtInput] = useSettingsDraft("tuiqiao-extension", "");
  const [extInvalid, setExtInvalid] = React.useState<string | null>(null);
  const [promptDrafts, setPromptDrafts] = useSettingsDraft<Partial<Record<TuiqiaoMode, string>>>("tuiqiao-prompts", {});
  const conflictRef = React.useRef<HTMLDivElement>(null);
  const saveRef = React.useRef<HTMLButtonElement>(null);
  const revealConflictFor = React.useRef<string | null>(null);
  const focusSaveAfterResolve = React.useRef(false);

  const roles = config ? pending.reduce((items, change) => change(items), latest()?.roles ?? config.roles) : [];
  const updated = editing?.original ? roles.find(role => role.id === editing.target) : undefined;
  const removed = !!editing?.original && !updated;
  const conflicts = updated && editing?.original && !saving.includes(active!)
    ? mergeRole(editing.original, editing.draft, updated).conflicts : [];
  const conflictKey = conflicts.join(",");
  const tooLong = !!config && !!editing && (editing.draft.name.trim().length > config.maxRoleNameChars ||
    editing.draft.prompt.trim().length > config.maxRolePromptChars);

  React.useEffect(() => {
    if (conflictKey) {
      if (revealConflictFor.current !== active) return;
      revealConflictFor.current = null;
      focusConflictArea(conflictRef.current);
      return;
    }
    if (focusSaveAfterResolve.current) {
      focusSaveAfterResolve.current = false;
      saveRef.current?.focus({ preventScroll: true });
    }
  }, [active, conflictKey]);

  const apply = (patch: TuiqiaoConfigPatch | RoleChange) => {
    if (typeof patch === "function") setPending(items => [...items, patch]);
    return queueSetting("tuiqiao", async () => {
      try {
        if (typeof patch === "function") {
          const session = panelSession();
          const submit = async (base: TuiqiaoConfig) => {
            const roles = patch(base.roles);
            if (roles === base.roles || session !== panelSession()) return false;
            setConfig(await updateTuiqiaoConfig({ rolesRevision: base.rolesRevision, roles: tuiqiaoRolesPatch(roles) }));
            return true;
          };
          try {
            return await submit(latest()!);
          } catch (reason) {
            if (!(reason instanceof ApiError && reason.code === 409)) throw reason;
            const current = await fetchTuiqiaoConfig();
            setConfig(current);
            return await submit(current);
          }
        } else {
          setConfig(await updateTuiqiaoConfig(patch));
        }
        return true;
      } catch (error) {
        toast.error(extractErrorMessage(error, t("common.save_failed")));
        return false;
      } finally {
        if (typeof patch === "function") setPending(items => items.filter(item => item !== patch));
      }
    });
  };

  if (!config) {
    return (
      <div className="space-y-6">
        <SettingsPageHeader title={t("tuiqiao.title")} />
        <SettingsReadStatus error={error} retry={retry} />
      </div>
    );
  }

  const fallback = { modelId: config.defaultModelId, cliEffort: config.defaultCliEffort };
  const inherited = fallback.modelId ? fallback : chatChoice(settings);
  const follows = fallback.modelId ? t("cli:useTuiqiao") : t("tuiqiao.model_assistant");
  const modelLabel = (role: TuiqiaoRole) => {
    const { label } = choiceDetails(settings, role.modelId ? role : inherited, key => t("cli:" + key, { defaultValue: key }));
    return role.modelId ? label : [follows, label].filter(Boolean).join(" · ");
  };
  const fieldNames = {
    name: t("tuiqiao.role_name"), prompt: t("tuiqiao.role_prompt"), modes: t("tuiqiao.role_modes"),
    modelId: t("tuiqiao.role_model"), enabled: t("tuiqiao.enabled"),
  };
  const describe = (key: RoleField, role: TuiqiaoRole) => {
    switch (key) {
      case "enabled": return t(role.enabled ? "common.enabled" : "common.disabled");
      case "modes": return role.modes.map(mode => t(`tuiqiao.modes.${mode}`)).join(" · ");
      case "modelId": return modelLabel(role);
      default: return role[key];
    }
  };
  const resolve = (key: RoleField, remote: TuiqiaoRole, keepDraft: boolean) => {
    if (conflicts.length > 1) {
      revealConflictFor.current = active;
    } else {
      focusSaveAfterResolve.current = true;
    }
    const field = roleField(remote, key);
    setEditing({
      ...editing!,
      original: { ...editing!.original!, ...field },
      draft: keepDraft ? editing!.draft : { ...editing!.draft, ...field },
    });
  };
  const move = (id: string, delta: number) => {
    void apply(items => {
      const index = items.findIndex(role => role.id === id);
      const target = index + delta;
      if (index < 0 || target < 0 || target >= items.length) return items;
      const moved = [...items];
      [moved[index], moved[target]] = [items[target], items[index]];
      return moved;
    });
  };
  const openRole = (role?: TuiqiaoRole) => {
    const open = role && Object.entries(edits).find(([, edit]) => edit.target === role.id);
    if (open) {
      setActive(open[0]);
      return;
    }
    const key = createId();
    const edit = { target: role?.id ?? key, original: role, draft: role ?? emptyRole() };
    setEdits(current => ({ ...current, [key]: edit }));
    setActive(key);
  };
  const setEditing = (next: RoleEdit) => setEdits(current => ({ ...current, [active!]: next }));
  const close = () => {
    revealConflictFor.current = null;
    focusSaveAfterResolve.current = false;
    setEdits(current => {
      const copy = { ...current };
      delete copy[active!];
      return copy;
    });
    setActive(null);
  };
  const deleteRole = (role: TuiqiaoRole, index: number) => {
    const neighbor = roles[index + 1]?.id;
    void apply(items => {
      const current = items.find(item => item.id === role.id);
      if (!current || !sameRole(current, role)) return items;
      return items.filter(item => item !== current);
    }).then(ok => {
      if (!ok) {
        const current = latest()?.roles.find(item => item.id === role.id);
        if (current && !sameRole(current, role)) toast.error(t("tuiqiao.role_changed", { name: current.name }));
        return;
      }
      toast.success(t("common.deleted"), { action: {
        label: t("common.undo"),
        onClick: () => void apply(items => {
          if (items.some(item => item.id === role.id)) return items;
          const next = [...items];
          const position = items.findIndex(item => item.id === neighbor);
          next.splice(position < 0 ? next.length : position, 0, role);
          return next;
        }),
      } });
    });
  };
  const saveDraft = async () => {
    if (!editing || !active) return;
    const draft = { ...editing.draft, name: editing.draft.name.trim(), prompt: editing.draft.prompt.trim() };
    if (!draft.name || !draft.prompt || draft.modes.length === 0) {
      toast.error(t("tuiqiao.role_invalid"));
      return;
    }
    const submitted: RoleEdit = removed ? { target: createId(), draft: editing.draft } : editing;
    if (removed) setEditing(submitted);
    const { original, target } = submitted;
    setSaving(items => [...items, active]);
    const ok = await apply(items => {
      const current = items.find(role => role.id === target);
      if (!original) return current ? items : [...items, { ...draft, id: target }];
      if (!current) return items;
      const { merged, conflicts } = mergeRole(original, draft, current);
      if (conflicts.length) return items;
      return items.map(role => role.id === target ? merged : role);
    });
    const saved = latest()?.roles.find(role => role.id === target);
    if (!ok && original && saved && mergeRole(original, draft, saved).conflicts.length > 0) {
      revealConflictFor.current = active;
    }
    setSaving(items => items.filter(item => item !== active));
    if (!ok && (!saved || original)) return;
    if (!saved) return;
    let finished = false;
    setEdits(current => {
      const newer = current[active];
      if (!newer || newer.target !== target) return current;
      if (!ok) return { ...current, [active]: { ...newer, original: saved } };
      if (newer !== submitted) {
        const continued = mergeRole(submitted.draft, newer.draft, saved).merged;
        return { ...current, [active]: { target, original: saved, draft: continued } };
      }
      finished = true;
      const next = { ...current };
      delete next[active];
      return next;
    });
    if (finished) setActive(current => current === active ? null : current);
  };
  const addExtension = () => {
    const raw = extInput.trim().replace(/^\.+/, "").toLowerCase();
    if (!raw) return;
    if (!config.availableExtensions.includes(raw)) {
      setExtInvalid(raw);
      return;
    }
    setExtInvalid(null);
    if (config.extensions.includes(raw)) setExtInput("");
    else void apply({ extensions: [...config.extensions, raw] }).then(ok => {
      if (ok) setExtInput(current => current === extInput ? "" : current);
    });
  };
  const count = config.candidateCount;

  return (
    <div className="space-y-6">
      <SettingsPageHeader title={t("tuiqiao.title")} description={t("tuiqiao.description")} />

      <SettingsReadStatus error={error} retry={retry} stale />
      <section className="space-y-3 rounded-xl border p-3">
        <ModelField label={t("cli:tuiqiao")} choice={fallback} inherited={chatChoice(settings)}
          follow={t("tuiqiao.model_assistant")} onChange={({ modelId, cliEffort }) =>
            apply({ defaultModelId: modelId, defaultCliEffort: cliEffort })} />
        <h2 className="text-base font-semibold">{t("tuiqiao.candidates")}</h2>
        <div className="flex flex-wrap items-center gap-2">
          <span className="w-24 text-sm text-muted-foreground">{t("tuiqiao.count")}</span>
          {Array.from({ length: config.maxCandidates - config.minCandidates + 1 }, (_, i) => config.minCandidates + i).map(value => (
            <Button key={value} size="sm" variant={count === value ? "default" : "outline"} onClick={() => void apply({ candidateCount: value })}>
              {value}
            </Button>
          ))}
        </div>
        <div className="flex flex-wrap items-center gap-2">
          <span className="w-24 text-sm text-muted-foreground">{t("tuiqiao.explanation")}</span>
          <div className="flex max-w-full items-stretch gap-1" data-testid="tuiqiao-explanations">
            {TUIQIAO_EXPLANATIONS.map(explanation => {
              const selected = config.explanation === explanation;
              return (
                <Button
                  key={explanation}
                  type="button"
                  aria-pressed={selected}
                  className={cn(
                    "h-auto min-h-8 min-w-0 shrink whitespace-normal border px-2 py-1 font-semibold aria-pressed:underline aria-pressed:underline-offset-4",
                    selected && "border-transparent",
                  )}
                  size="sm"
                  variant={selected ? "default" : "outline"}
                  onClick={() => void apply({ explanation })}
                >
                  {t(`tuiqiao.explanations.${explanation}`)}
                </Button>
              );
            })}
          </div>
        </div>
      </section>

      <section className="space-y-3 rounded-xl border p-3" data-testid="tuiqiao-roles">
        <h2 className="text-base font-semibold">{t("tuiqiao.roles")}</h2>
        <p className="text-xs text-muted-foreground">{t("tuiqiao.roles_hint")}</p>
        {roles.length === 0 ? <p className="text-sm text-muted-foreground">{t("tuiqiao.roles_empty")}</p> : null}
        {roles.length > 0 ? (
          <div className="divide-y overflow-hidden rounded-xl border">
            {roles.map((role, index) => (
              <div key={role.id} className="flex items-center gap-2 px-3 py-2" data-testid={`tuiqiao-role-${index}`}>
                <div className="flex flex-col">
                  <Button variant="ghost" size="icon" className="size-6" disabled={index === 0} aria-label={t("tuiqiao.move_up")}
                    onClick={() => move(role.id, -1)}><ArrowUp className="size-3.5" /></Button>
                  <Button variant="ghost" size="icon" className="size-6" disabled={index === roles.length - 1}
                    aria-label={t("tuiqiao.move_down")} onClick={() => move(role.id, 1)}><ArrowDown className="size-3.5" /></Button>
                </div>
                <div className="min-w-0 flex-1 space-y-0.5">
                  <p className="truncate text-sm font-medium">{role.name}</p>
                  <p className="truncate text-xs text-muted-foreground">
                    {[...TUIQIAO_MODES.filter(mode => role.modes.includes(mode)).map(mode => t(`tuiqiao.modes.${mode}`)), modelLabel(role)].join(" · ")}
                  </p>
                  {role.modelMissing ? <p className="text-xs text-destructive">{t("tuiqiao.model_missing")}</p> : null}
                </div>
                <Switch checked={role.enabled} aria-label={`${t("tuiqiao.enabled")} ${role.name}`}
                  onCheckedChange={enabled => void apply(items => items.map(r => r.id === role.id ? { ...r, enabled } : r))} />
                <Button variant="ghost" size="icon" aria-label={t("tuiqiao.edit_role")}
                  onClick={() => openRole(role)}><Pencil className="size-4" /></Button>
                <Button variant="ghost" size="icon" aria-label={t("tuiqiao.delete_role")}
                  className="text-destructive" onClick={() => deleteRole(role, index)}><Trash2 className="size-4" /></Button>
              </div>
            ))}
          </div>
        ) : null}
        {TUIQIAO_MODES.map(mode => {
          const matching = roles.filter(role => role.enabled && role.modes.includes(mode)).length;
          if (matching < count) return null;
          return (
            <p key={mode} className="text-xs text-amber-700 dark:text-amber-300">
              {t(matching > count ? "tuiqiao.overflow" : "tuiqiao.saturated", { mode: t(`tuiqiao.modes.${mode}`), count })}
            </p>
          );
        })}
        {Object.entries(edits).filter(([id]) => id !== active).map(([id, edit]) => (
          <Button key={id} size="sm" variant="outline" onClick={() => setActive(id)}>
            {edit.draft.name || t("common.unnamed")} · {t("common.unsaved")}
          </Button>
        ))}
        {editing ? (
          <div className="space-y-3 rounded-md border bg-muted/30 p-3" data-testid="tuiqiao-role-editor">
            <SettingsField label={t("tuiqiao.role_name")}>
              <Input value={editing.draft.name} data-testid="tuiqiao-role-name"
                onChange={event => setEditing({ ...editing, draft: { ...editing.draft, name: event.target.value } })} />
              <TextLimit length={editing.draft.name.trim().length} limit={config.maxRoleNameChars} />
            </SettingsField>
            <SettingsField label={t("tuiqiao.role_prompt")}>
              <Textarea value={editing.draft.prompt} rows={4} data-testid="tuiqiao-role-prompt"
                placeholder={t("tuiqiao.role_prompt_hint")}
                onChange={event => setEditing({ ...editing, draft: { ...editing.draft, prompt: event.target.value } })} />
              <TextLimit length={editing.draft.prompt.trim().length} limit={config.maxRolePromptChars} />
            </SettingsField>
            <div className="space-y-1.5">
              <p className="text-sm font-medium">{t("tuiqiao.role_modes")}</p>
              <div className="flex gap-2">
                {TUIQIAO_MODES.map(mode => {
                  const on = editing.draft.modes.includes(mode);
                  return (
                    <Button key={mode} size="sm" variant={on ? "default" : "outline"} data-testid={`tuiqiao-role-mode-${mode}`}
                      onClick={() => setEditing({
                        ...editing,
                        draft: { ...editing.draft, modes: on ? editing.draft.modes.filter(m => m !== mode) : [...editing.draft.modes, mode] },
                      })}>
                      {t(`tuiqiao.modes.${mode}`)}
                    </Button>
                  );
                })}
              </div>
            </div>
            <ModelField label={t("tuiqiao.role_model")} choice={editing.draft} inherited={inherited}
              follow={follows} onChange={({ modelId, cliEffort }) => setEditing({ ...editing,
                draft: { ...editing.draft, modelId: modelId ?? null, cliEffort } })} />
            <label className="flex min-h-9 cursor-pointer items-center gap-3">
              <span className="text-sm">{t("tuiqiao.enabled")}</span>
              <Switch aria-label={t("tuiqiao.enabled")} checked={editing.draft.enabled}
                onCheckedChange={enabled => setEditing({ ...editing, draft: { ...editing.draft, enabled } })} />
            </label>
            {removed && <p role="status" className="text-sm">{t("tuiqiao.removed")}</p>}
            {updated && conflicts.length > 0 && (
              <div
                ref={conflictRef}
                tabIndex={-1}
                data-testid="tuiqiao-role-conflicts"
                className="space-y-2 rounded-md border border-amber-500/40 bg-amber-500/10 p-2.5"
              >
                {conflicts.map(key => (
                  <div key={key} role="alert" className="space-y-1.5 text-sm">
                    <p className="font-medium text-amber-800 dark:text-amber-200">
                      {t("extensions.conflict", { field: fieldNames[key] })}
                    </p>
                    <p className="max-h-28 overflow-auto whitespace-pre-wrap rounded-md bg-background/80 p-2 text-xs [overflow-wrap:anywhere]">
                      {describe(key, updated)}
                    </p>
                    <div className="flex flex-wrap gap-2">
                      <Button type="button" size="sm" variant="outline" data-testid={`tuiqiao-conflict-remote-${key}`} onClick={() => resolve(key, updated, false)}>
                        {t("extensions.remote")}
                      </Button>
                      <Button type="button" size="sm" variant="outline" data-testid={`tuiqiao-conflict-local-${key}`} onClick={() => resolve(key, updated, true)}>
                        {t("extensions.local")}
                      </Button>
                    </div>
                  </div>
                ))}
              </div>
            )}
            <div className="flex justify-end gap-2">
              <Button type="button" variant="ghost" size="sm" onClick={close}>{t("common.cancel")}</Button>
              <Button ref={saveRef} type="button" size="sm" disabled={saving.includes(active!) || conflicts.length > 0 || tooLong} onClick={saveDraft} data-testid="tuiqiao-role-save">{t(removed ? "common.save_copy" : "common.save")}</Button>
            </div>
          </div>
        ) : (
          <Button variant="outline" size="sm" disabled={roles.length >= config.maxRoles} data-testid="tuiqiao-role-add"
            onClick={() => openRole()}>
            {t("tuiqiao.add_role")}
          </Button>
        )}
        {roles.length >= config.maxRoles ? (
          <p className="text-xs text-muted-foreground">{t("tuiqiao.role_limit", { count: config.maxRoles })}</p>
        ) : null}
      </section>

      <section className="space-y-3 rounded-xl border p-3">
        <h2 className="text-base font-semibold">{t("tuiqiao.files")}</h2>
        <p className="text-xs text-muted-foreground">{t("tuiqiao.files_hint")}</p>
        <div className="flex flex-wrap gap-1.5">
          {config.extensions.map(ext => (
            <span key={ext} className="inline-flex items-center gap-1 rounded-full border px-2 py-0.5 text-xs" data-testid={`tuiqiao-ext-${ext}`}>
              .{ext}
              <button type="button" aria-label={t("tuiqiao.remove_extension", { ext })} className="text-muted-foreground hover:text-foreground"
                onClick={() => void apply({ extensions: config.extensions.filter(e => e !== ext) })}>
                <X className="size-3" />
              </button>
            </span>
          ))}
        </div>
        <div className="flex items-center gap-2">
          <Input value={extInput} aria-label={t("tuiqiao.extension_input")} placeholder={t("tuiqiao.extension_input")} className={cn("max-w-48", extInvalid && "border-destructive")}
            data-testid="tuiqiao-ext-input"
            onChange={event => { setExtInput(event.target.value); setExtInvalid(null); }}
            onKeyDown={event => { if (event.key === "Enter" && !event.nativeEvent.isComposing) addExtension(); }} />
          <Button variant="outline" size="sm" onClick={addExtension} data-testid="tuiqiao-ext-add">{t("tuiqiao.add_extension")}</Button>
          {config.extensionsCustomized ? (
            <Button variant="ghost" size="sm" onClick={() => void apply({ extensions: null })}>{t("tuiqiao.reset_extensions")}</Button>
          ) : null}
        </div>
        {extInvalid ? <p className="text-xs text-destructive">{t("tuiqiao.extension_invalid", { ext: extInvalid })}</p> : null}
      </section>

      <section className="space-y-3 rounded-xl border p-3">
        <h2 className="text-base font-semibold">{t("tuiqiao.prompts")}</h2>
        <p className="text-xs text-muted-foreground">{t("tuiqiao.prompts_hint")}</p>
        {TUIQIAO_MODES.map(mode => {
          const saved = config.prompts[mode] ?? config.defaultPrompts[mode] ?? "";
          const value = promptDrafts[mode] ?? saved;
          const dirty = promptDrafts[mode] !== undefined && promptDrafts[mode] !== saved;
          return (
            <SettingsField key={mode} label={t(`tuiqiao.modes.${mode}`)}>
              <Textarea value={value} rows={3} data-testid={`tuiqiao-prompt-${mode}`}
                onChange={event => setPromptDrafts(drafts => ({ ...drafts, [mode]: event.target.value }))} />
              <div className="flex justify-end gap-2">
                {config.prompts[mode] ? (
                  <Button variant="ghost" size="sm" onClick={() => void apply({ prompts: { [mode]: null } }).then(ok => {
                    if (ok) setPromptDrafts(drafts => drafts[mode] === promptDrafts[mode] ? { ...drafts, [mode]: undefined } : drafts);
                  })}>{t("tuiqiao.reset_prompt")}</Button>
                ) : null}
                <Button size="sm" disabled={!dirty} onClick={() => void apply({ prompts: { [mode]: value } }).then(ok => {
                  if (ok) setPromptDrafts(drafts => drafts[mode] === promptDrafts[mode] ? { ...drafts, [mode]: undefined } : drafts);
                })}>{t("common.save")}</Button>
              </div>
            </SettingsField>
          );
        })}
      </section>
    </div>
  );
}
