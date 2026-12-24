import { useQuery } from "@tanstack/react-query";
import { SettingsPending } from "~/components/settings-pending";
import { useSettingsDraft } from "@overlay/hooks/use-settings-draft";
import { workspaceApi, workspaceQueryKeys } from "@overlay/lib/workspace";
import { ModelField } from "@overlay/components/settings/model-field";
import * as React from "react";

import { useAssistantSkills } from "~/hooks/use-assistant-skills";
import { Link, useLocation, useNavigate, useParams } from "react-router";
import { Copy, Download, Pencil, Plus, Trash2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Input } from "~/components/ui/input";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import { GenericSubagentSettings, WorkerSourceAccess } from "~/components/subagent-access";
import { useCollaboration, type CollaborationState } from "~/hooks/use-collaboration";
import { CollaborationSettingsDialog } from "~/components/collaboration-settings";
import {
  ConfirmDeleteDialog,
  CreateNameDialog,
  SettingsCheckboxGroup,
  SettingsField,
  SettingsFormActions,
  SettingsPageHeader,
  SettingsReadStatus,
  SettingsSelectField,
  SettingsSwitchRow,
  reportSettingsError,
} from "@overlay/components/settings/settings-ui";
import { AssistantMemoryPanel } from "@overlay/components/settings/assistant-memory-panel";
import { AssistantPromptSection } from "@overlay/components/tavern/assistant-prompt-section";
import { GLOBAL_ORDER_ID, isUuid, MARKER_MAIN } from "@overlay/lib/tavern";
import type { PromptEntry, PromptPreset } from "@overlay/types/tavern";
import { hasCapability, hasLoadedCapability } from "~/lib/runtime-capabilities";
import { presetExportHref, startDownload } from "@overlay/lib/characters";
import { SamplingFields } from "@overlay/components/settings/assistant-sampling";
import { skillTitle, type SkillSummary } from "@overlay/lib/skills";
import { CliParameters } from "~/components/input/cli-catalog";
import { chatChoice, isCliModel } from "~/lib/cli-models";
import { getAssistantDisplayName } from "~/lib/display";
import {
  hasLocalTool,
  isDefaultAssistant,
  listChatModels,
  LOCAL_TOOL_TYPES,
  normalizeLocalTools,
  parseOptionalNumber,
  REASONING_LEVELS,
  toggleLocalToolOption,
} from "@overlay/lib/settings";
import { safeStringArray } from "~/lib/type-guards";
import api, { ApiError } from "~/services/api";
import { commitWorkspace, workspaceExpectation } from "~/lib/workspace-binding";
import { useSettingsStore } from "~/stores";
import type { AssistantProfile, AssistantTag, ModelChoice, ReasoningLevel } from "@overlay/types/settings";

function asIdList(value: unknown): string[] {
  if (Array.isArray(value)) {
    return safeStringArray(value);
  }
  if (value && typeof value === "object") {
    return Object.keys(value as Record<string, unknown>);
  }
  return [];
}

interface FieldEdit {
  value: unknown;
  removed?: unknown[];
  workspace?: ReturnType<typeof workspaceExpectation>;
}

export function buildAssistantSavePatch(
  edits: Record<string, FieldEdit>,
  latestName: string | undefined,
  draftName: string | undefined,
  pendingRename: string | undefined,
) {
  const changes: Record<string, unknown> = {};
  const removed: Record<string, unknown[]> = {};
  for (const [key, edit] of Object.entries(edits)) {
    changes[key] = edit.value;
    if (edit.removed) removed[key] = edit.removed;
  }
  if (pendingRename !== undefined && pendingRename !== draftName) {
    if ((pendingRename ?? null) === (latestName ?? null)) {
      delete changes.name;
    } else {
      changes.name = pendingRename;
    }
  }
  return { changes, removed };
}

function difference(items: unknown[], exclude: unknown[]) {
  const keys = new Set(exclude.map((item) => JSON.stringify(item)));
  return items.filter((item) => !keys.has(JSON.stringify(item)));
}

export function readMainSystemPrompt(preset: PromptPreset | undefined): string {
  const entry = preset?.prompts?.find((item) => item.identifier === MARKER_MAIN);
  return entry?.content ?? "";
}

export function writeMainSystemPrompt(
  preset: PromptPreset | undefined,
  content: string,
): PromptPreset {
  const existingPrompts = Array.isArray(preset?.prompts) ? preset.prompts : [];
  const hasMain = existingPrompts.some((item) => item.identifier === MARKER_MAIN);
  const prompts: PromptEntry[] = hasMain
    ? existingPrompts.map((item) =>
        item.identifier === MARKER_MAIN ? { ...item, content } : item,
      )
    : [
        {
          identifier: MARKER_MAIN,
          name: "Main Prompt",
          role: "system",
          content,
          system_prompt: true,
          marker: false,
        },
        ...existingPrompts,
      ];
  const existingOrders = Array.isArray(preset?.prompt_order) ? preset.prompt_order : [];
  const hasGlobalOrder = existingOrders.some(
    (list) => String(list.character_id) === String(GLOBAL_ORDER_ID),
  );
  const prompt_order = hasGlobalOrder
    ? existingOrders.map((list) => {
        if (String(list.character_id) !== String(GLOBAL_ORDER_ID)) return list;
        const hasMainOrder = list.order.some((item) => item.identifier === MARKER_MAIN);
        return hasMainOrder
          ? list
          : { ...list, order: [{ identifier: MARKER_MAIN, enabled: true }, ...list.order] };
      })
    : [
        ...existingOrders,
        { character_id: GLOBAL_ORDER_ID, order: [{ identifier: MARKER_MAIN, enabled: true }] },
      ];
  return {
    ...preset,
    prompts,
    prompt_order,
  };
}

export default function SettingsAssistantDetailPage() {
  const { id } = useParams();
  return <AssistantEditor key={id} id={id} />;
}

function AssistantEditor({ id }: { id?: string }) {
  const { t } = useTranslation("settings");
  const location = useLocation();
  const navigate = useNavigate();
  const settings = useSettingsStore((state) => state.settings);
  const storeAssistant = settings?.assistants.find((item) => item.id === id);
  const locationAssistant = (location.state as { assistant?: AssistantProfile } | null)?.assistant;
  const [held, setHeld] = useSettingsDraft<AssistantProfile | null>(`assistant-source:${id}`, null);

  const [edits, setEdits] = useSettingsDraft<Record<string, FieldEdit>>(`assistant:${id}`, {});
  const [rename, setRename] = useSettingsDraft<{ value?: string } | null>(`assistant-name:${id}`, null);
  const assistant = storeAssistant ?? (locationAssistant?.id === id ? locationAssistant : undefined)
    ?? (Object.keys(edits).length || rename ? held : null);
  const [nameSelection, setNameSelection] = useSettingsDraft<{
    value: string; start: number; end: number; direction: "forward" | "backward" | "none";
  } | null>(`assistant-name-selection:${id}`, null);
  const nameButton = React.useRef<HTMLButtonElement>(null);
  const [saving, setSaving] = useSettingsDraft(`assistant-save:${id}`, false);
  const savingRef = React.useRef(false);
  const [action, setAction] = React.useState<"clone" | "export" | null>(null);
  const [cloning, setCloning] = React.useState(false);
  const cloningRef = React.useRef(false);
  const [collaborationOpen, setCollaborationOpen] = React.useState(false);
  const [deleting, setDeleting] = React.useState(false);
  const [deleteOpen, setDeleteOpen] = React.useState(false);
  const canTavern = hasCapability(settings, "tavern");
  const canWorkspaces = hasCapability(settings, "workspaces");
  const canSkills = hasCapability(settings, "skills");
  const canMemory = hasCapability(settings, "memory");
  const canCollaboration = hasCapability(settings, "collaboration");
  const canLocalTools = hasCapability(settings, "localTools");
  const canWebSearch = hasCapability(settings, "webSearch");
  const canMcp = hasCapability(settings, "mcp");
  const canExtensions = hasCapability(settings, "extensions");
  const canQuickMessages = hasCapability(settings, "quickMessages");
  const workspaceList = useQuery({
    queryKey: workspaceQueryKeys.list,
    queryFn: workspaceApi.list,
    enabled: hasLoadedCapability(settings, "workspaces"),
    retry: false,
  });
  const workspaces = workspaceList.data ?? [];
  const [tagCreateOpen, setTagCreateOpen] = React.useState(false);
  const [tagCreating, setTagCreating] = React.useState(false);
  const [tagDeleteTarget, setTagDeleteTarget] = React.useState<AssistantTag | null>(null);
  const [tagDeleting, setTagDeleting] = React.useState(false);
  const { skills, list, selected, toggle } = useAssistantSkills(assistant);
  if (!id || !assistant) return <SettingsPending />;

  const latest: AssistantProfile = {
    ...assistant,
    tags: asIdList(assistant.tags),
    mcpServers: asIdList(assistant.mcpServers),
    libraryEntryIds: asIdList(assistant.libraryEntryIds),
    lorebookIds: asIdList(assistant.lorebookIds),
    diceIds: asIdList(assistant.diceIds),
    quickMessageIds: asIdList(assistant.quickMessageIds),
    localTools: normalizeLocalTools(assistant.localTools) ?? [],
  };
  // Reapply only unsaved edits over each incoming settings snapshot.
  const draft = { ...latest };
  for (const [key, edit] of Object.entries(edits)) {
    if (edit.removed) {
      const kept = difference(latest[key] as unknown[], edit.removed);
      draft[key] = [...kept, ...difference(edit.value as unknown[], kept)];
    } else {
      draft[key] = edit.value;
    }
  }

  const chatModels = listChatModels(settings);
  // The length the assistant's chat model can take (its own model, or the global default), shown next to the context option.
  const modelChoice = chatChoice(settings, draft);
  const cliModel = isCliModel(settings, modelChoice.modelId);
  const modelContextLength = chatModels.find(({ model }) => model.id === modelChoice.modelId)?.model.contextLength ?? null;
  const defaultLocked = isDefaultAssistant(assistant.id);
  const baseline = edits.workspaceId?.workspace;
  const workspaceChanged = baseline && (baseline.expectedWorkspaceBindingId !== assistant.workspaceBindingId ||
    baseline.expectedWorkspaceId !== (assistant.workspaceId ?? null));

  const updateDraft = (patch: Partial<AssistantProfile>) => {
    setHeld(assistant);
    setEdits((current) => {
      const next = { ...current };
      for (const [key, value] of Object.entries(patch)) {
        const base = latest[key];
        if (Array.isArray(value) && Array.isArray(base)) {
          const change = { value: difference(value, base), removed: difference(base, value) };
          if (!change.value.length && !change.removed.length && !saving) delete next[key];
          else next[key] = change;
        } else if ((value ?? null) === (base ?? null) && !saving) {
          delete next[key];
        } else if (key === "workspaceId") {
          next[key] = { value, workspace: current[key]?.workspace ?? workspaceExpectation(assistant) };
        } else {
          next[key] = { value: value ?? null };
        }
      }
      return next;
    });
  };

  const changeModel = ({ modelId, cliEffort }: ModelChoice) => updateDraft({ chatModelId: modelId, chatCliEffort: cliEffort });

  const dirty = Object.keys(edits).length > 0 || (rename?.value !== undefined && rename.value !== draft.name);
  const save = async () => {
    if (saving || savingRef.current) return false;
    savingRef.current = true;
    setSaving(true);
    try {
      const pendingRename = rename?.value;
      const { changes, removed } = buildAssistantSavePatch(edits, latest.name, draft.name, pendingRename);
      if (!Object.keys(changes).length && !Object.keys(removed).length) {
        if (pendingRename !== undefined) {
          setRename((current) => current?.value === pendingRename ? null : current);
        }
        return true;
      }
      const editingWorkspace = "workspaceId" in changes;
      let saved: AssistantProfile;
      if (editingWorkspace) {
        saved = await commitWorkspace(
          assistant,
          draft.workspaceId ?? null,
          (fields) => api.patch<AssistantProfile>(`assistants/${assistant.id}`, { changes, removed, ...fields }, { retry: 0 }),
          baseline ?? null,
        );
      } else {
        saved = await api.patch<AssistantProfile>(`assistants/${assistant.id}`, { changes, removed }, { retry: 0 });
        useSettingsStore.setState((state) => {
          const settings = state.settings;
          if (!settings?.assistants.includes(assistant)) return state;
          return { settings: { ...settings, assistants: settings.assistants.map((item) => item === assistant ? saved : item) } };
        });
      }
      setEdits((current) => Object.fromEntries(
        Object.entries(current).filter(([key, edit]) => {
          if (key === "name" && pendingRename !== undefined && edit.value === pendingRename) return false;
          return edit !== edits[key];
        }).map(([key, edit]) => key === "workspaceId" && editingWorkspace
          ? [key, { ...edit, workspace: workspaceExpectation(saved) }] : [key, edit]),
      ));
      if (pendingRename !== undefined) {
        setRename((current) => current?.value === pendingRename ? null : current);
      }
      toast.success(t("common.saved"));
      return true;
    } catch (error) {
      if (error instanceof ApiError && error.errorCode === "WORKSPACE_CHANGED") {
        toast.error(t("input:workspace.changed"));
      } else reportSettingsError(error, t("common.save_failed"));
      return false;
    } finally {
      savingRef.current = false;
      setSaving(false);
    }
  };

  const continueWith = async (operation: "clone" | "export", saveFirst = false) => {
    if (operation === "clone" && cloningRef.current) return;
    if (saveFirst && !(await save())) return;
    setAction(null);
    if (operation === "export") {
      startDownload(presetExportHref(assistant.id), key => t("tavern:" + key));
      return;
    }
    if (cloningRef.current) return;
    cloningRef.current = true;
    setCloning(true);
    try {
      const cloned = await api.post<AssistantProfile>(`assistants/${assistant.id}/clone`);
      toast.success(t("common.created"));
      void navigate(`/settings/assistants/${cloned.id}`, { state: { assistant: cloned } });
    } catch (error) {
      reportSettingsError(error, t("common.clone_failed"));
    } finally {
      cloningRef.current = false;
      setCloning(false);
    }
  };

  return (
    <div className="space-y-5">
      <SettingsPageHeader
        title={
          <span className="flex min-h-8 items-center gap-2">
            {rename === null ? (
              <button
                type="button"
                ref={nameButton}
                className="flex min-w-0 items-center gap-1.5 rounded-sm text-left hover:text-primary focus-visible:ring-2 focus-visible:ring-ring"
                aria-label={t("assistants.rename") + " · " + getAssistantDisplayName(draft)}
                onClick={() => { setHeld(assistant); setRename({}); }}
              >
                <span className="truncate" title={getAssistantDisplayName(draft)}>{getAssistantDisplayName(draft)}</span>
                <Pencil className="size-3.5 shrink-0 text-muted-foreground" />
              </button>
            ) : (
              <Input
                autoFocus
                aria-label={t("assistants.fields.name")}
                placeholder={t("assistants.create_name_placeholder")}
                className="h-8 max-w-sm font-semibold md:text-base"
                value={rename.value ?? draft.name}
                onFocus={event => {
                  const field = event.currentTarget;
                  if (nameSelection?.value === field.value && (rename.value !== undefined || edits.name)) {
                    field.setSelectionRange(nameSelection.start, nameSelection.end, nameSelection.direction);
                  } else field.select();
                }}
                onSelect={event => {
                  const field = event.currentTarget;
                  setNameSelection({ value: field.value, start: field.selectionStart!, end: field.selectionEnd!,
                    direction: field.selectionDirection ?? "none" });
                }}
                onChange={event => setRename({ value: event.target.value })}
                onBlur={() => {
                  if (rename.value !== undefined) updateDraft({ name: rename.value });
                  setRename(null);
                }}
                onKeyDown={event => {
                  if (event.nativeEvent.isComposing || (event.key !== "Escape" && event.key !== "Enter")) return;
                  event.preventDefault();
                  if (event.key === "Escape") setRename(null);
                  else event.currentTarget.blur();
                  requestAnimationFrame(() => nameButton.current?.focus({ preventScroll: true }));
                }}
              />
            )}
            {dirty && (
              <span className="ml-auto flex shrink-0 items-center gap-1.5">
                <span role="status" className="text-xs font-normal text-muted-foreground">{t("common.unsaved")}</span>
                <Button type="button" size="sm" disabled={saving} onClick={() => void save()}>
                  {saving ? t("common.saving") : t("assistants.save")}
                </Button>
              </span>
            )}
          </span>
        }
        description={assistant.id}
        actions={
          <>
            {canTavern ? (
              <Button type="button" size="sm" variant="outline" onClick={() => dirty ? setAction("export") : void continueWith("export")}>
                <Download className="size-4" />
                {t("assistants.export_preset")}
              </Button>
            ) : null}
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={cloning}
              onClick={() => dirty ? setAction("clone") : void continueWith("clone")}
            >
              <Copy className="hidden size-4 sm:block" />
              {cloning ? t("common.cloning") : t("common.clone")}
            </Button>
            <Button
              type="button"
              size="sm"
              variant="ghost"
              className="text-destructive hover:text-destructive"
              disabled={defaultLocked}
              onClick={() => setDeleteOpen(true)}
            >
              <Trash2 className="hidden size-4 sm:block" />
              {t("common.delete")}
            </Button>
          </>
        }
      />

      {!storeAssistant && assistant === held && <SettingsPending />}
      {action && (
        <div className="flex flex-wrap items-center gap-2 rounded-md bg-muted/50 p-2 text-sm">
          <span>{t("assistants.source_choice", { action: t(action === "clone" ? "common.clone" : "assistants.export_preset") })}</span>
          <Button size="sm" disabled={saving || cloning} onClick={() => void continueWith(action, true)}>{t("assistants.save_continue")}</Button>
          <Button size="sm" variant="outline" disabled={saving || cloning} onClick={() => void continueWith(action)}>{t("assistants.use_saved")}</Button>
          <Button size="sm" variant="ghost" onClick={() => setAction(null)}>{t("common.cancel")}</Button>
        </div>
      )}

      {defaultLocked ? <Badge variant="secondary">{t("assistants.default_badge")}</Badge> : null}

      {canTavern ? (
        <>
          {draft.promptPreset ? (
            <AssistantPromptSection
              key={draft.id}
              assistantId={draft.id}
              preset={draft.promptPreset}
              onChange={(promptPreset) => updateDraft({ promptPreset })}
              modelContextLength={modelContextLength}
              messageTemplate={draft.messageTemplate}
              hasPresetMessages={Array.isArray(draft.presetMessages) && draft.presetMessages.length > 0}
              tavernMode={draft.tavernMode === true}
              onTavernModeChange={(tavernMode) => updateDraft({ tavernMode })}
            />
          ) : null}
          <SettingsField label={t("assistants.fields.message_template")} hint={t("assistants.hints.message_template")}>
            <Input
              value={draft.messageTemplate ?? "{{ message }}"}
              onChange={(event) => updateDraft({ messageTemplate: event.target.value })}
            />
          </SettingsField>
        </>
      ) : (
        <SettingsField label={t("assistants.fields.system_prompt")}>
          <Textarea
            data-testid="assistant-main-system-prompt"
            rows={6}
            value={readMainSystemPrompt(draft.promptPreset)}
            placeholder={t("assistants.fields.system_prompt_placeholder")}
            onChange={(event) =>
              updateDraft({ promptPreset: writeMainSystemPrompt(draft.promptPreset, event.target.value) })
            }
          />
        </SettingsField>
      )}

      <div className="grid gap-4 md:grid-cols-2">
        <div className="min-w-0 space-y-2">
          <ModelField label={t("assistants.fields.chat_model")} choice={{ modelId: draft.chatModelId, cliEffort: draft.chatCliEffort }}
            follow={t("assistants.fields.use_global_model")} inherited={{ modelId: settings?.chatModelId, cliEffort: settings?.chatCliEffort }}
            onChange={changeModel} />
          {cliModel && <CliParameters choice={modelChoice} onChange={changeModel} />}
        </div>
        <SettingsField label={t("assistants.fields.context_limit")} hint={t("assistants.hints.context_limit")}>
          <Input
            type="number"
            min={0}
            value={draft.contextMessageLimit ?? 0}
            onChange={(event) =>
              updateDraft({ contextMessageLimit: Math.max(0, Number(event.target.value) || 0) })
            }
          />
        </SettingsField>
        {canCollaboration ? (
          <SettingsField label={t("workspace:collaboration.title")} hint={t("workspace:collaboration.assistant_hint")}>
            <Button variant="outline" type="button" onClick={() => setCollaborationOpen(true)}>
              {t("workspace:collaboration.edit")}
            </Button>
            <CollaborationSettingsDialog scope="assistants" id={assistant.id}
              open={collaborationOpen} onOpenChange={setCollaborationOpen} />
          </SettingsField>
        ) : null}
        {canWorkspaces ? (
          <div className="min-w-0 space-y-1">
          <SettingsReadStatus error={workspaceList.error} stale={!!workspaceList.data} retry={() => void workspaceList.refetch()} />
          {(workspaceList.data || draft.workspaceId) && <SettingsSelectField
            label={t("assistants.fields.workspace")}
            value={draft.workspaceId || "__none__"}
            onValueChange={(value) => updateDraft({ workspaceId: value === "__none__" ? null : value })}
            options={[
              { value: "__none__", label: t("assistants.fields.no_workspace") },
              ...(draft.workspaceId && !workspaces.some(item => item.id === draft.workspaceId) ? [{
                value: draft.workspaceId,
                label: t(workspaceList.data && !workspaceList.error ? "assistants.workspace_missing" : "assistants.workspace_unknown"),
              }] : []),
              ...workspaces.map((workspace) => ({
                value: workspace.id,
                label: workspace.name,
              })),
            ]}
          />}
          {workspaceChanged && !saving && (
            <div role="alert" className="flex flex-wrap items-center gap-2 text-xs">
              <span>{t("input:workspace.settings_changed", { name: assistant.workspaceId
                ? workspaces.find(item => item.id === assistant.workspaceId)?.name ?? t("assistants.workspace_unknown")
                : t("input:workspace.unbound") })}</span>
              <Button size="sm" variant="outline" onClick={() => setEdits(current => ({
                ...current, workspaceId: { ...current.workspaceId, workspace: workspaceExpectation(assistant) },
              }))}>{t("input:workspace.keep_edit")}</Button>
              <Button size="sm" variant="outline" onClick={() => updateDraft({ workspaceId: assistant.workspaceId ?? null })}>
                {t("input:workspace.use_current")}
              </Button>
            </div>
          )}
          </div>
        ) : null}
        {canLocalTools && draft.enableTimeReminder ? (
          <SettingsField
            label={t("assistants.fields.time_reminder_interval")}
            hint={t("assistants.hints.time_reminder_interval")}
          >
            <Input
              type="number"
              min={1}
              value={draft.timeReminderIntervalMinutes ?? 60}
              onChange={(event) =>
                updateDraft({
                  timeReminderIntervalMinutes: Math.max(1, Math.floor(Number(event.target.value) || 60)),
                })
              }
            />
          </SettingsField>
        ) : null}
      </div>

      <div className="grid gap-3 md:grid-cols-2">
        <SettingsSwitchRow
          label={t("assistants.fields.enabled")}
          checked={draft.enabled !== false}
          onCheckedChange={(checked) => updateDraft({ enabled: checked })}
        />
        <SettingsSwitchRow
          label={t("assistants.fields.stream_output")}
          checked={draft.streamOutput !== false}
          onCheckedChange={(checked) => updateDraft({ streamOutput: checked })}
        />
        {canTavern ? (
          <SettingsSwitchRow
            label={t("assistants.fields.message_title")}
            checked={draft.enableMessageTitle === true}
            onCheckedChange={(checked) => updateDraft({ enableMessageTitle: checked })}
          />
        ) : null}
        {canCollaboration ? <GenerationContinuation id={assistant.id} /> : null}
        {canWebSearch ? (
          <SettingsSwitchRow
            label={t("assistants.fields.enable_web_search")}
            checked={draft.enableWebSearch === true}
            onCheckedChange={(checked) => updateDraft({ enableWebSearch: checked })}
          />
        ) : null}
        {canCollaboration ? <WorkerSourceAccess id={assistant.id} source="web" /> : null}
        <SettingsSwitchRow
          label={t("assistants.fields.allow_conversation_system_prompt")}
          checked={draft.allowConversationSystemPrompt === true}
          onCheckedChange={(checked) => updateDraft({ allowConversationSystemPrompt: checked })}
        />
        {canExtensions ? (
          <SettingsSwitchRow
            label={t("assistants.fields.allow_conversation_injection")}
            checked={draft.allowConversationPromptInjection === true}
            onCheckedChange={(checked) => updateDraft({ allowConversationPromptInjection: checked })}
          />
        ) : null}
        {canTavern ? (
          <SettingsSwitchRow
            label={t("assistants.fields.use_assistant_avatar")}
            checked={draft.useAssistantAvatar === true}
            onCheckedChange={(checked) => updateDraft({ useAssistantAvatar: checked })}
          />
        ) : null}
        {canMemory ? (
          <>
            <SettingsSwitchRow
              label={t("assistants.fields.enable_memory")}
              checked={draft.enableMemory === true}
              onCheckedChange={(checked) => updateDraft({ enableMemory: checked })}
            />
            {canCollaboration ? <WorkerSourceAccess id={assistant.id} source="memory" /> : null}
            <SettingsSwitchRow
              label={t("assistants.fields.use_global_memory")}
              checked={draft.useGlobalMemory === true}
              onCheckedChange={(checked) => updateDraft({ useGlobalMemory: checked })}
              disabled={draft.enableMemory !== true}
            />
            <SettingsSwitchRow
              label={t("assistants.fields.auto_consolidate_memory")}
              checked={draft.autoConsolidateMemory !== false}
              onCheckedChange={(checked) => updateDraft({ autoConsolidateMemory: checked })}
              disabled={draft.enableMemory !== true}
            />
            <SettingsSwitchRow
              label={t("assistants.fields.enable_recent_chats")}
              checked={draft.enableRecentChatsReference === true}
              onCheckedChange={(checked) => updateDraft({ enableRecentChatsReference: checked })}
            />
          </>
        ) : null}
        {canLocalTools ? (
          <SettingsSwitchRow
            label={t("assistants.fields.enable_time_reminder")}
            checked={draft.enableTimeReminder === true}
            onCheckedChange={(checked) => updateDraft({ enableTimeReminder: checked })}
          />
        ) : null}
      </div>

      {canMemory ? (
        <AssistantMemoryPanel
          assistantId={draft.id}
          savedUseGlobal={assistant?.useGlobalMemory === true}
          draftUseGlobal={draft.useGlobalMemory === true}
        />
      ) : null}

      <div className="flex flex-col gap-2">
        <div className="flex items-center justify-between gap-2">
          <span className="text-sm font-medium">{t("assistants.fields.tags")}</span>
          <Button type="button" size="sm" variant="outline" onClick={() => setTagCreateOpen(true)}>
            <Plus className="size-4" />
            {t("assistants.tags.new")}
          </Button>
        </div>
        {!!settings?.assistantTags?.length && <div className="flex flex-wrap gap-1">
          {(
            (settings?.assistantTags ?? []).map((tag) => {
              const checked = (draft.tags ?? []).includes(tag.id);
              return (
                <div key={tag.id} className="flex items-center gap-1 rounded-sm px-1 py-1.5">
                  <label className="flex min-w-0 flex-1 items-center gap-2 text-sm">
                    <Checkbox
                      checked={checked}
                      onCheckedChange={(value) => {
                        const current = draft.tags ?? [];
                        updateDraft({
                          tags:
                            value === true
                              ? [...current, tag.id]
                              : current.filter((item) => item !== tag.id),
                        });
                      }}
                    />
                    <span className="truncate">{tag.name}</span>
                  </label>
                  <Button
                    type="button"
                    size="icon-sm"
                    variant="ghost"
                    aria-label={`${t("common.delete")} ${tag.name}`}
                    onClick={() => setTagDeleteTarget(tag)}
                  >
                    <Trash2 className="size-4" />
                  </Button>
                </div>
              );
            })
          )}
        </div>}
      </div>
      {canMcp ? (
        <SettingsCheckboxGroup
          manage="/settings/extensions?tab=mcp"
          label={t("assistants.fields.mcp")}
          selected={draft.mcpServers ?? []}
          onChange={(mcpServers) => updateDraft({ mcpServers })}
          items={(settings?.mcpServers ?? []).map((server) => ({
            id: server.id,
            label: server.commonOptions.name || t("common.unnamed"),
          }))}
        />
      ) : null}
      {canCollaboration ? <WorkerSourceAccess id={assistant.id} source="mcp" /> : null}
      {canExtensions ? (
        <>
          <SettingsCheckboxGroup
            manage="/settings/extensions?tab=library"
            label={t("assistants.fields.mode_injections")}
            selected={draft.libraryEntryIds ?? []}
            onChange={(libraryEntryIds) => updateDraft({ libraryEntryIds })}
            items={(settings?.promptLibrary ?? [])
              .filter((item) => isUuid(item.identifier))
              .map((item) => ({
                id: item.identifier,
                label: item.name || t("common.unnamed"),
              }))}
          />
          <SettingsCheckboxGroup
            manage="/settings/extensions?tab=lorebook"
            label={t("assistants.fields.lorebooks")}
            selected={draft.lorebookIds ?? []}
            onChange={(lorebookIds) => updateDraft({ lorebookIds })}
            items={(settings?.lorebooks ?? []).map((item) => ({
              id: item.id,
              label: item.name || t("common.unnamed"),
            }))}
          />
          <SettingsCheckboxGroup
            manage="/settings/extensions?tab=dice"
            label={t("assistants.fields.dice")}
            selected={draft.diceIds ?? []}
            onChange={(diceIds) => updateDraft({ diceIds })}
            items={(settings?.dice ?? []).map((item) => ({
              id: item.id,
              label: item.name || t("common.unnamed"),
            }))}
          />
        </>
      ) : null}
      {canQuickMessages ? (
        <SettingsCheckboxGroup
          manage="/settings/extensions?tab=quick"
          label={t("assistants.fields.quick_messages")}
          selected={draft.quickMessageIds ?? []}
          onChange={(quickMessageIds) => updateDraft({ quickMessageIds })}
          items={(settings?.quickMessages ?? []).map((item) => ({
            id: item.id,
            label: item.title?.trim() || t("input:chat.quick_message_default_title"),
          }))}
        />
      ) : null}

      {canSkills ? (
        <>
          {list.isError && <SettingsReadStatus error={list.error} retry={() => void list.refetch()} stale={!!skills} />}
          {(!list.isError || skills) && <AssistantSkillsField skills={skills} selected={selected} onChange={toggle} />}
        </>
      ) : null}

      {canLocalTools ? (
        <div className="flex flex-col gap-2">
          <span className="text-sm font-medium">{t("assistants.local_tools.title")}</span>
          {canCollaboration ? <GenericSubagentSettings key={assistant.id} id={assistant.id} /> : null}
          <p className="text-xs text-muted-foreground">{t("assistants.local_tools.hint")}</p>
          <div className="flex flex-col gap-1 rounded-md border p-2">
            {LOCAL_TOOL_TYPES.map((toolType) => {
              const enabled = hasLocalTool(draft.localTools, toolType);
              return (
                <div key={toolType} className="flex items-center justify-between gap-3 rounded-sm px-1 py-1.5">
                  <div className="min-w-0 flex-1">
                    <div className="text-sm">{t(`assistants.local_tools.${toolType}.label`)}</div>
                    <div className="text-xs text-muted-foreground">
                      {t(`assistants.local_tools.${toolType}.desc`)}
                    </div>
                  </div>
                  <Switch
                    aria-label={t(`assistants.local_tools.${toolType}.label`)}
                    checked={enabled}
                    onCheckedChange={(checked) =>
                      updateDraft({
                        localTools: toggleLocalToolOption(draft.localTools, toolType, checked === true),
                      })
                    }
                  />
                </div>
              );
            })}
          </div>
        </div>
      ) : null}

      {!cliModel && (
        <div className="grid gap-x-5 gap-y-3 lg:grid-cols-2">
          <p className="col-span-full text-xs text-muted-foreground">{t("assistants.hints.sampling_defaults")}</p>
          <SettingsField className="flex-row items-center justify-between"
            label={`${t("assistants.fields.temperature")} (${t("assistants.hints.temperature")})`}>
            <Input className="h-8 w-24 shrink-0 text-right"
              type="number"
              step="0.1"
              min={0}
              max={2}
              value={draft.temperature ?? ""}
              onChange={(event) => updateDraft({ temperature: parseOptionalNumber(event.target.value) })}
            />
          </SettingsField>
          <SettingsField className="flex-row items-center justify-between"
            label={`${t("assistants.fields.top_p")} (${t("assistants.hints.top_p")})`}>
            <Input className="h-8 w-24 shrink-0 text-right"
              type="number"
              step="0.05"
              min={0}
              max={1}
              value={draft.topP ?? ""}
              onChange={(event) => updateDraft({ topP: parseOptionalNumber(event.target.value) })}
            />
          </SettingsField>
          <SettingsSelectField
            className="flex-row items-center justify-between [&_button]:w-auto"
            label={t("assistants.fields.reasoning_level")}
            value={(draft.reasoningLevel as ReasoningLevel | undefined) ?? "auto"}
            onValueChange={(value) => updateDraft({ reasoningLevel: value as ReasoningLevel })}
            options={REASONING_LEVELS.map((level) => ({
              value: level,
              label: t(`reasoning.${level}`),
            }))}
          />
          <SettingsField className="flex-row items-center justify-between"
            label={`${t("assistants.fields.max_tokens")} (${t("assistants.hints.max_tokens")})`}>
            <Input className="h-8 w-24 shrink-0 text-right"
              type="number"
              min={1}
              value={draft.maxTokens ?? ""}
              onChange={(event) => updateDraft({ maxTokens: parseOptionalNumber(event.target.value) })}
            />
          </SettingsField>
          <SamplingFields draft={draft} onChange={updateDraft} />
        </div>
      )}

      <SettingsFormActions onSave={() => void save()} saving={saving} extra={dirty && (
        <Button variant="ghost" onClick={() => { setEdits({}); setRename(null); setHeld(null); setAction(null); }}>{t("common.discard")}</Button>
      )} />

      <ConfirmDeleteDialog
        open={deleteOpen}
        onOpenChange={setDeleteOpen}
        title={t("common.delete")}
        description={t("assistants.delete_confirm", { name: getAssistantDisplayName(draft) })}
        loading={deleting}
        onConfirm={async () => {
          if (defaultLocked) {
            toast.error(t("assistants.cannot_delete_default"));
            return;
          }
          setDeleting(true);
          try {
            await api.delete(`assistants/${assistant.id}`);
            toast.success(t("common.deleted"));
            setDeleteOpen(false);
            void navigate("/settings/assistants");
          } catch (error) {
            reportSettingsError(error, t("common.delete_failed"));
          } finally {
            setDeleting(false);
          }
        }}
      />

      <CreateNameDialog
        open={tagCreateOpen}
        onOpenChange={setTagCreateOpen}
        title={t("assistants.tags.new")}
        placeholder={t("assistants.tags.name_placeholder")}
        loading={tagCreating}
        onSubmit={async (name) => {
          setTagCreating(true);
          try {
            const tag = await api.post<AssistantTag>("assistant-tags", { name: name.trim() });
            toast.success(t("common.created"));
            setTagCreateOpen(false);
            updateDraft({ tags: [...(draft.tags ?? []), tag.id] });
          } catch (error) {
            reportSettingsError(error, t("common.create_failed"));
          } finally {
            setTagCreating(false);
          }
        }}
      />

      <ConfirmDeleteDialog
        open={tagDeleteTarget !== null}
        onOpenChange={(open) => {
          if (!open) setTagDeleteTarget(null);
        }}
        title={t("common.delete")}
        description={t("assistants.tags.delete_confirm", { name: tagDeleteTarget?.name ?? "" })}
        loading={tagDeleting}
        onConfirm={async () => {
          if (!tagDeleteTarget) return;
          setTagDeleting(true);
          try {
            await api.delete(`assistant-tags/${tagDeleteTarget.id}`);
            toast.success(t("common.deleted"));
            setTagDeleteTarget(null);
            updateDraft({
              tags: (draft.tags ?? []).filter((item) => item !== tagDeleteTarget.id),
            });
          } catch (error) {
            reportSettingsError(error, t("common.delete_failed"));
          } finally {
            setTagDeleting(false);
          }
        }}
      />
    </div>
  );
}

export function AssistantSkillsField({
  skills,
  selected,
  onChange,
}: {
  skills: SkillSummary[] | undefined;
  selected: string[];
  onChange: (name: string, enabled: boolean) => void;
}) {
  const { t } = useTranslation("settings");
  return (
    <div className="flex flex-col gap-2">
      <div className="flex items-center justify-between gap-2">
        <span className="text-sm font-medium">{t("assistants.skills.title")} · {t("assistants.immediate")}</span>
        <Button type="button" size="sm" variant="ghost" asChild>
          <Link to="/settings/skills">{t("assistants.skills.manage")}</Link>
        </Button>
      </div>
      <p className="text-xs text-muted-foreground">{t("assistants.skills.hint")}</p>
      <div className="flex flex-col gap-1 rounded-md border p-2">
        {skills === undefined ? (
          <span className="px-1 py-2 text-xs text-muted-foreground">{t("common.loading")}</span>
        ) : skills.length === 0 ? (
          <span className="px-1 py-2 text-xs text-muted-foreground">{t("assistants.skills.empty")}</span>
        ) : (
          skills.map((skill) => (
            <label key={skill.name} className="flex items-start gap-2 rounded-sm px-1 py-1.5 text-sm">
              <Checkbox
                className="mt-0.5"
                checked={selected.includes(skill.name)}
                onCheckedChange={(value) => onChange(skill.name, value === true)}
              />
              <span className="min-w-0">
                <span className="block truncate">
                  {skill.builtin && <span className="mr-1 text-xs text-muted-foreground">{t("skills.badge_builtin")}</span>}
                  {skillTitle(skill, t("tool_execution.category_creator"))}
                </span>
                {skill.description ? (
                  <span className="block line-clamp-1 text-xs text-muted-foreground">{skill.description}</span>
                ) : null}
              </span>
            </label>
          ))
        )}
      </div>
    </div>
  );
}

function GenerationContinuation({ id }: { id: string }) {
  const { t } = useTranslation("workspace");
  const query = useCollaboration("assistants", id);
  const [sending, setSending] = React.useState(false);
  if (!query.data) return null;
  const current = query.data;
  return <SettingsSwitchRow label={`${t("collaboration.autoContinue")} · ${t("settings:assistants.immediate")}`} checked={current.effective.autoContinue}
    onCheckedChange={(autoContinue) => {
      if (sending) return;
      setSending(true);
      api.put<CollaborationState>(`assistants/${id}/collaboration`, {
        config: { ...current.effective, autoContinue }, expected: current,
      }, { retry: 0 }).catch(() => toast.error(t("collaboration.conflict"))).finally(async () => {
        await query.refetch();
        setSending(false);
      });
    }} />;
}
