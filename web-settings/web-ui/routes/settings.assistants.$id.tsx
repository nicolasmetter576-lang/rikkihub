import { ModelField } from "@overlay/components/settings/model-field";
import * as React from "react";

import { useAssistantSkills } from "~/hooks/use-assistant-skills";
import { Link, useLocation, useNavigate, useParams } from "react-router";
import { Copy, Download, Plus, Trash2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Input } from "~/components/ui/input";
import { Switch } from "~/components/ui/switch";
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
  SettingsSelectField,
  SettingsSwitchRow,
  reportSettingsError,
} from "@overlay/components/settings/settings-ui";
import { AssistantMemoryPanel } from "@overlay/components/settings/assistant-memory-panel";
import { AssistantPromptSection } from "@overlay/components/tavern/assistant-prompt-section";
import { isUuid } from "@overlay/lib/tavern";
import { presetExportHref, startDownload } from "@overlay/lib/characters";
import { SamplingFields } from "@overlay/components/settings/assistant-sampling";
import { skillTitle, type SkillSummary } from "@overlay/lib/skills";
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
import api from "~/services/api";
import { useSettingsStore } from "~/stores";
import type { AssistantProfile, AssistantTag, ReasoningLevel } from "@overlay/types/settings";
import type { Workspace } from "@overlay/types/workspace";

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
}

function difference(items: unknown[], exclude: unknown[]) {
  const keys = new Set(exclude.map((item) => JSON.stringify(item)));
  return items.filter((item) => !keys.has(JSON.stringify(item)));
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
  const assistant = storeAssistant ?? (locationAssistant?.id === id ? locationAssistant : undefined);

  const [edits, setEdits] = React.useState<Record<string, FieldEdit>>({});
  const [saving, setSaving] = React.useState(false);
  const [cloning, setCloning] = React.useState(false);
  const [collaborationOpen, setCollaborationOpen] = React.useState(false);
  const [deleting, setDeleting] = React.useState(false);
  const [deleteOpen, setDeleteOpen] = React.useState(false);
  const [workspaces, setWorkspaces] = React.useState<Workspace[]>([]);
  const [tagCreateOpen, setTagCreateOpen] = React.useState(false);
  const [tagCreating, setTagCreating] = React.useState(false);
  const [tagDeleteTarget, setTagDeleteTarget] = React.useState<AssistantTag | null>(null);
  const [tagDeleting, setTagDeleting] = React.useState(false);
  const { skills, selected, toggle } = useAssistantSkills(assistant);
  React.useEffect(() => {
    let cancelled = false;
    api
      .get<Workspace[]>("workspaces")
      .then((list) => {
        if (!cancelled) setWorkspaces(Array.isArray(list) ? list : []);
      })
      .catch(() => {
        // 工作区服务不可用时保持空列表，绑定下拉只显示「无绑定」
      });
    return () => {
      cancelled = true;
    };
  }, []);

  if (!id || !assistant) {
    return <p className="text-sm text-muted-foreground">{t("common.not_found")}</p>;
  }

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
  const effectiveModelId = draft.chatModelId || settings?.chatModelId;
  const modelContextLength = chatModels.find(({ model }) => model.id === effectiveModelId)?.model.contextLength ?? null;
  const defaultLocked = isDefaultAssistant(assistant.id);

  const updateDraft = (patch: Partial<AssistantProfile>) => {
    setEdits((current) => {
      const next = { ...current };
      for (const [key, value] of Object.entries(patch)) {
        const base = latest[key];
        if (Array.isArray(value) && Array.isArray(base)) {
          next[key] = { value: difference(value, base), removed: difference(base, value) };
        } else if ((value ?? null) === (base ?? null) && !saving) {
          delete next[key];
        } else {
          next[key] = { value: value ?? null };
        }
      }
      return next;
    });
  };

  const save = async () => {
    setSaving(true);
    try {
      const changes: Record<string, unknown> = {};
      const removed: Record<string, unknown[]> = {};
      for (const [key, edit] of Object.entries(edits)) {
        changes[key] = edit.value;
        if (edit.removed) removed[key] = edit.removed;
      }
      const saved = await api.patch<AssistantProfile>(`assistants/${assistant.id}`, { changes, removed });
      useSettingsStore.setState((state) => {
        const settings = state.settings;
        if (!settings?.assistants.includes(assistant)) return state;
        return { settings: { ...settings, assistants: settings.assistants.map((item) => item === assistant ? saved : item) } };
      });
      setEdits((current) => Object.fromEntries(
        Object.entries(current).filter(([key, edit]) => edit !== edits[key]),
      ));
      toast.success(t("common.saved"));
    } catch (error) {
      reportSettingsError(error, t("common.save_failed"));
    } finally {
      setSaving(false);
    }
  };

  return (
    <div className="space-y-6">
      <SettingsPageHeader
        title={getAssistantDisplayName(draft)}
        description={assistant.id}
        actions={
          <>
            <Button type="button" variant="outline" onClick={() => startDownload(presetExportHref(assistant.id), (key) => t("tavern:" + key))}>
              <Download className="size-4" />
              {t("assistants.export_preset")}
            </Button>
            <Button
              type="button"
              variant="outline"
              disabled={cloning}
              onClick={async () => {
                setCloning(true);
                try {
                  const cloned = await api.post<AssistantProfile>(`assistants/${assistant.id}/clone`);
                  toast.success(t("common.created"));
                  void navigate(`/settings/assistants/${cloned.id}`, { state: { assistant: cloned } });
                } catch (error) {
                  reportSettingsError(error, t("common.clone_failed"));
                } finally {
                  setCloning(false);
                }
              }}
            >
              <Copy className="size-4" />
              {cloning ? t("common.cloning") : t("common.clone")}
            </Button>
            <Button
              type="button"
              variant="destructive"
              disabled={defaultLocked}
              onClick={() => setDeleteOpen(true)}
            >
              <Trash2 className="size-4" />
              {t("common.delete")}
            </Button>
          </>
        }
      />

      {defaultLocked ? <Badge variant="secondary">{t("assistants.default_badge")}</Badge> : null}

      <div className="grid gap-4 md:grid-cols-2">
        <SettingsField label={t("assistants.fields.name")}>
          <Input value={draft.name} onChange={(event) => updateDraft({ name: event.target.value })} />
        </SettingsField>
        <ModelField label={t("assistants.fields.chat_model")} choice={{ modelId: draft.chatModelId, cliEffort: draft.chatCliEffort }}
          follow={t("assistants.fields.use_global_model")} inherited={{ modelId: settings?.chatModelId, cliEffort: settings?.chatCliEffort }}
          onChange={({ modelId, cliEffort }) => updateDraft({ chatModelId: modelId, chatCliEffort: cliEffort })}>
          <SettingsField label={t("assistants.fields.temperature")} hint={t("assistants.hints.temperature")}>
            <Input
              type="number"
              step="0.1"
              min={0}
              max={2}
              value={draft.temperature ?? ""}
              onChange={(event) => updateDraft({ temperature: parseOptionalNumber(event.target.value) })}
            />
          </SettingsField>
          <SettingsField label={t("assistants.fields.top_p")} hint={t("assistants.hints.top_p")}>
            <Input
              type="number"
              step="0.05"
              min={0}
              max={1}
              value={draft.topP ?? ""}
              onChange={(event) => updateDraft({ topP: parseOptionalNumber(event.target.value) })}
            />
          </SettingsField>
          <SettingsSelectField
            label={t("assistants.fields.reasoning_level")}
            value={(draft.reasoningLevel as ReasoningLevel | undefined) ?? "auto"}
            onValueChange={(value) => updateDraft({ reasoningLevel: value as ReasoningLevel })}
            options={REASONING_LEVELS.map((level) => ({
              value: level,
              label: t(`reasoning.${level}`),
            }))}
          />
          <SettingsField label={t("assistants.fields.max_tokens")} hint={t("assistants.hints.max_tokens")}>
            <Input
              type="number"
              min={1}
              value={draft.maxTokens ?? ""}
              onChange={(event) => updateDraft({ maxTokens: parseOptionalNumber(event.target.value) })}
            />
          </SettingsField>
          <SamplingFields draft={draft} onChange={updateDraft} />
        </ModelField>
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
        <SettingsField label={t("workspace:collaboration.title")} hint={t("workspace:collaboration.assistant_hint")}>
          <Button variant="outline" type="button" onClick={() => setCollaborationOpen(true)}>
            {t("workspace:collaboration.edit")}
          </Button>
          <CollaborationSettingsDialog scope="assistants" id={assistant.id}
            open={collaborationOpen} onOpenChange={setCollaborationOpen} />
        </SettingsField>
        <SettingsSelectField
          label={t("assistants.fields.workspace")}
          value={draft.workspaceId || "__none__"}
          onValueChange={(value) => updateDraft({ workspaceId: value === "__none__" ? null : value })}
          options={[
            { value: "__none__", label: t("assistants.fields.no_workspace") },
            ...workspaces.map((workspace) => ({
              value: workspace.id,
              label: workspace.name,
            })),
          ]}
        />
        {draft.enableTimeReminder ? (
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
        <SettingsSwitchRow
          label={t("assistants.fields.message_title")}
          checked={draft.enableMessageTitle === true}
          onCheckedChange={(checked) => updateDraft({ enableMessageTitle: checked })}
        />
        <GenerationContinuation id={assistant.id} />
        <SettingsSwitchRow
          label={t("assistants.fields.enable_web_search")}
          checked={draft.enableWebSearch === true}
          onCheckedChange={(checked) => updateDraft({ enableWebSearch: checked })}
        />
        <WorkerSourceAccess id={assistant.id} source="web" />
        <SettingsSwitchRow
          label={t("assistants.fields.allow_conversation_system_prompt")}
          checked={draft.allowConversationSystemPrompt === true}
          onCheckedChange={(checked) => updateDraft({ allowConversationSystemPrompt: checked })}
        />
        <SettingsSwitchRow
          label={t("assistants.fields.allow_conversation_injection")}
          checked={draft.allowConversationPromptInjection === true}
          onCheckedChange={(checked) => updateDraft({ allowConversationPromptInjection: checked })}
        />
        <SettingsSwitchRow
          label={t("assistants.fields.use_assistant_avatar")}
          checked={draft.useAssistantAvatar === true}
          onCheckedChange={(checked) => updateDraft({ useAssistantAvatar: checked })}
        />
        <SettingsSwitchRow
          label={t("assistants.fields.enable_memory")}
          checked={draft.enableMemory === true}
          onCheckedChange={(checked) => updateDraft({ enableMemory: checked })}
        />
        <WorkerSourceAccess id={assistant.id} source="memory" />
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
        <SettingsSwitchRow
          label={t("assistants.fields.enable_time_reminder")}
          checked={draft.enableTimeReminder === true}
          onCheckedChange={(checked) => updateDraft({ enableTimeReminder: checked })}
        />
      </div>

      <AssistantMemoryPanel
        assistantId={draft.id}
        savedUseGlobal={assistant?.useGlobalMemory === true}
        draftUseGlobal={draft.useGlobalMemory === true}
      />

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

      <div className="flex flex-col gap-2">
        <div className="flex items-center justify-between gap-2">
          <span className="text-sm font-medium">{t("assistants.fields.tags")}</span>
          <Button type="button" size="sm" variant="outline" onClick={() => setTagCreateOpen(true)}>
            <Plus className="size-4" />
            {t("assistants.tags.new")}
          </Button>
        </div>
        <div className="flex flex-col gap-1 rounded-md border p-2">
          {(settings?.assistantTags ?? []).length === 0 ? (
            <span className="px-1 py-2 text-xs text-muted-foreground">—</span>
          ) : (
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
                    onClick={() => setTagDeleteTarget(tag)}
                  >
                    <Trash2 className="size-4" />
                  </Button>
                </div>
              );
            })
          )}
        </div>
      </div>
      <SettingsCheckboxGroup
        label={t("assistants.fields.mcp")}
        selected={draft.mcpServers ?? []}
        onChange={(mcpServers) => updateDraft({ mcpServers })}
        items={(settings?.mcpServers ?? []).map((server) => ({
          id: server.id,
          label: server.commonOptions.name || t("common.unnamed"),
        }))}
      />
      <WorkerSourceAccess id={assistant.id} source="mcp" />
      <SettingsCheckboxGroup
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
        label={t("assistants.fields.lorebooks")}
        selected={draft.lorebookIds ?? []}
        onChange={(lorebookIds) => updateDraft({ lorebookIds })}
        items={(settings?.lorebooks ?? []).map((item) => ({
          id: item.id,
          label: item.name || t("common.unnamed"),
        }))}
      />
      <SettingsCheckboxGroup
        label={t("assistants.fields.dice")}
        selected={draft.diceIds ?? []}
        onChange={(diceIds) => updateDraft({ diceIds })}
        items={(settings?.dice ?? []).map((item) => ({
          id: item.id,
          label: item.name || t("common.unnamed"),
        }))}
      />
      <SettingsCheckboxGroup
        label={t("assistants.fields.quick_messages")}
        selected={draft.quickMessageIds ?? []}
        onChange={(quickMessageIds) => updateDraft({ quickMessageIds })}
        items={(settings?.quickMessages ?? []).map((item) => ({
          id: item.id,
          label: item.title?.trim() || t("input:chat.quick_message_default_title"),
        }))}
      />

      <AssistantSkillsField skills={skills} selected={selected} onChange={toggle} />

      <div className="flex flex-col gap-2">
        <span className="text-sm font-medium">{t("assistants.local_tools.title")}</span>
        <GenericSubagentSettings key={assistant.id} id={assistant.id} />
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

      <SettingsFormActions onSave={() => void save()} saving={saving} />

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
        <span className="text-sm font-medium">{t("assistants.skills.title")}</span>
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
  const { t } = useTranslation("page");
  const query = useCollaboration("assistants", id);
  const [sending, setSending] = React.useState(false);
  if (!query.data) return null;
  const current = query.data;
  return <SettingsSwitchRow label={t("collaboration.autoContinue")} checked={current.effective.autoContinue}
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
