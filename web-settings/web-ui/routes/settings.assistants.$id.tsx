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
import { LinkedPromptEditor } from "@overlay/components/distill/publication";
import { AssistantPromptSection } from "@overlay/components/tavern/assistant-prompt-section";
import { createId } from "@overlay/lib/id";
import { GLOBAL_ORDER_ID, isUuid, MARKER_MAIN, presetLayout, withEntryAdded } from "@overlay/lib/tavern";
import type { PromptEntry, PromptOrderEntry, PromptPreset } from "@overlay/types/tavern";
import { hasCapability, hasLoadedCapability, isDistillAvailable } from "~/lib/runtime-capabilities";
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
import { workspaceBindingCommitted } from "~/services/events";
import {
  assistantWorkspaceIds,
  commitWorkspace,
  normalizeWorkspaceIds,
  sameIdList,
  workspaceExpectation,
} from "~/lib/workspace-binding";
import { useSettingsStore } from "~/stores";
import type {
  AssistantProfile,
  AssistantTag,
  DistillLiteralUpdate,
  ModelChoice,
  ReasoningLevel,
} from "@overlay/types/settings";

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

const PROMPT_OPTION_KEYS = [
  "openai_max_context",
  "openai_max_tokens",
  "squash_system_messages",
  "new_chat_prompt",
  "wi_format",
] as const;

interface PromptEntryDraft {
  /** Frozen entry snapshot at first local edit (`null` when newly created in this draft). */
  baseEntry: PromptEntry | null;
  /** Frozen enabled flag in global order at first local edit (`null` when newly created). */
  baseEnabled: boolean | null;
  entry: PromptEntry;
  enabled: boolean;
}

interface PromptDeletedEntryDraft {
  entryId: string;
  baseEntry: PromptEntry;
  /** Frozen enabled flag in global order at deletion time (optional for restored older drafts). */
  baseEnabled?: boolean | null;
}

interface PromptOrderDraft {
  /** Global order IDs frozen on the first explicit reorder or insertion in this draft. */
  baseOrderIds: string[];
  orderIds: string[];
}

interface PromptDraftState {
  entryEdits: Record<string, PromptEntryDraft>;
  deletedEntries: Record<string, PromptDeletedEntryDraft>;
  orderEdit: PromptOrderDraft | null;
  optionEdits: Record<string, { base: unknown; next: unknown }>;
  regexEdit: { base: unknown; next: unknown } | null;
}

interface PromptEntryConflict {
  entryId: string;
  kind: "modified_elsewhere" | "deleted_elsewhere" | "modified_before_delete";
  entryName: string;
  latestEntry: PromptEntry | null;
  draftEntry: PromptEntry | null;
}

interface PromptCoordinationExtras {
  promptBaseEntries?: Record<string, PromptEntry | null>;
  promptBaseOrderIds?: string[];
  deletedPromptEntryIds?: string[];
  promptBaseEnabled?: Record<string, boolean | null>;
  distillLiteralUpdates?: DistillLiteralUpdate[];
}

/** Wire items emitted by D4 (`SettingsMutationUtils.kt#buildAssistantConflictResponse`) on HTTP 409. */
interface ServerPromptConflictItem {
  entryId: string;
  kind: string;
}

interface ServerLiteralConflictItem {
  entryId: string;
  expectedLiteral: boolean;
  actualLiteral: boolean | null;
  entryExists: boolean;
  isDistillEntry: boolean;
}

function parseServerPromptConflicts(raw: unknown): ServerPromptConflictItem[] {
  if (!Array.isArray(raw)) return [];
  const items: ServerPromptConflictItem[] = [];
  for (const elem of raw) {
    if (!elem || typeof elem !== "object") continue;
    const obj = elem as Record<string, unknown>;
    if (typeof obj.entryId === "string" && obj.entryId.length > 0) {
      items.push({
        entryId: obj.entryId,
        kind: typeof obj.kind === "string" ? obj.kind : "modified_elsewhere",
      });
    }
  }
  return items;
}

function parseServerLiteralConflicts(raw: unknown): ServerLiteralConflictItem[] {
  if (!Array.isArray(raw)) return [];
  const items: ServerLiteralConflictItem[] = [];
  for (const elem of raw) {
    if (!elem || typeof elem !== "object") continue;
    const obj = elem as Record<string, unknown>;
    if (typeof obj.entryId === "string" && obj.entryId.length > 0) {
      items.push({
        entryId: obj.entryId,
        expectedLiteral: obj.expectedLiteral === true,
        actualLiteral: typeof obj.actualLiteral === "boolean" ? obj.actualLiteral : null,
        entryExists: obj.entryExists === true,
        isDistillEntry: obj.isDistillEntry === true,
      });
    }
  }
  return items;
}

function parseServerAssistantProfile(raw: unknown, expectedId: string): AssistantProfile | null {
  if (!raw || typeof raw !== "object") return null;
  const candidate = raw as AssistantProfile;
  return candidate.id === expectedId ? candidate : null;
}

function sameJsonValue(a: unknown, b: unknown): boolean {
  if (Object.is(a, b)) return true;
  return JSON.stringify(a) === JSON.stringify(b);
}

function globalOrderEntriesOf(preset: PromptPreset | undefined): PromptOrderEntry[] {
  if (!preset) return [];
  const existing = (preset.prompt_order ?? []).find(
    (list) => String(list.character_id) === String(GLOBAL_ORDER_ID),
  );
  if (existing) return existing.order;
  return presetLayout(preset).map(({ entry, enabled }) => ({
    identifier: entry.identifier,
    enabled,
  }));
}

function withGlobalOrderEntries(preset: PromptPreset, order: PromptOrderEntry[]): PromptPreset {
  const lists = Array.isArray(preset.prompt_order) ? preset.prompt_order : [];
  const hasGlobal = lists.some((list) => String(list.character_id) === String(GLOBAL_ORDER_ID));
  return {
    ...preset,
    prompt_order: hasGlobal
      ? lists.map((list) =>
          String(list.character_id) === String(GLOBAL_ORDER_ID) ? { ...list, order } : list,
        )
      : [...lists, { character_id: GLOBAL_ORDER_ID, order }],
  };
}

function isPromptDraftEmpty(draft: PromptDraftState): boolean {
  return (
    Object.keys(draft.entryEdits).length === 0 &&
    Object.keys(draft.deletedEntries).length === 0 &&
    draft.orderEdit === null &&
    Object.keys(draft.optionEdits).length === 0 &&
    draft.regexEdit === null
  );
}

function reconcileOrderIds(
  latestOrderIds: string[],
  orderEdit: PromptOrderDraft,
  validIds: ReadonlySet<string>,
): string[] {
  const baseSet = new Set(orderEdit.baseOrderIds);
  const result = orderEdit.orderIds.filter((id) => validIds.has(id));
  const seen = new Set(result);

  // Preserve entries newly merged or added elsewhere by inserting them near their latest neighbors.
  for (let i = 0; i < latestOrderIds.length; i += 1) {
    const id = latestOrderIds[i];
    if (!validIds.has(id) || seen.has(id)) continue;
    if (baseSet.has(id)) {
      result.push(id);
      seen.add(id);
      continue;
    }
    let inserted = false;
    for (let nextIdx = i + 1; nextIdx < latestOrderIds.length; nextIdx += 1) {
      const pos = result.indexOf(latestOrderIds[nextIdx]);
      if (pos >= 0) {
        result.splice(pos, 0, id);
        inserted = true;
        break;
      }
    }
    if (!inserted) {
      for (let prevIdx = i - 1; prevIdx >= 0; prevIdx -= 1) {
        const pos = result.indexOf(latestOrderIds[prevIdx]);
        if (pos >= 0) {
          result.splice(pos + 1, 0, id);
          inserted = true;
          break;
        }
      }
    }
    if (!inserted) result.push(id);
    seen.add(id);
  }

  for (const id of validIds) {
    if (!seen.has(id)) {
      result.push(id);
      seen.add(id);
    }
  }
  return result;
}

function applyPromptPresetEdit(
  prevDraft: PromptDraftState | null,
  previousComposed: PromptPreset | undefined,
  latestPreset: PromptPreset | undefined,
  nextPreset: PromptPreset,
): PromptDraftState | null {
  const draft: PromptDraftState = prevDraft
    ? {
        entryEdits: { ...prevDraft.entryEdits },
        deletedEntries: { ...prevDraft.deletedEntries },
        orderEdit: prevDraft.orderEdit
          ? {
              baseOrderIds: [...prevDraft.orderEdit.baseOrderIds],
              orderIds: [...prevDraft.orderEdit.orderIds],
            }
          : null,
        optionEdits: { ...prevDraft.optionEdits },
        regexEdit: prevDraft.regexEdit ? { ...prevDraft.regexEdit } : null,
      }
    : {
        entryEdits: {},
        deletedEntries: {},
        orderEdit: null,
        optionEdits: {},
        regexEdit: null,
      };

  const prevPrompts = new Map((previousComposed?.prompts ?? []).map((e) => [e.identifier, e]));
  const nextPrompts = new Map((nextPreset.prompts ?? []).map((e) => [e.identifier, e]));
  const latestPrompts = new Map((latestPreset?.prompts ?? []).map((e) => [e.identifier, e]));

  const prevOrder = globalOrderEntriesOf(previousComposed);
  const nextOrder = globalOrderEntriesOf(nextPreset);
  const latestOrder = globalOrderEntriesOf(latestPreset);
  const prevEnabledMap = new Map(prevOrder.map((o) => [o.identifier, o.enabled]));
  const nextEnabledMap = new Map(nextOrder.map((o) => [o.identifier, o.enabled]));
  const latestEnabledMap = new Map(latestOrder.map((o) => [o.identifier, o.enabled]));

  for (const [id, nextEntry] of nextPrompts) {
    const prevEntry = prevPrompts.get(id);
    const prevEnabled = prevEnabledMap.get(id) ?? true;
    const nextEnabled = nextEnabledMap.get(id) ?? true;
    if (prevEntry && sameJsonValue(prevEntry, nextEntry) && prevEnabled === nextEnabled) {
      continue;
    }
    const existing = draft.entryEdits[id];
    if (existing) {
      if (
        existing.baseEntry !== null &&
        sameJsonValue(existing.baseEntry, nextEntry) &&
        existing.baseEnabled === nextEnabled
      ) {
        delete draft.entryEdits[id];
      } else {
        draft.entryEdits[id] = { ...existing, entry: nextEntry, enabled: nextEnabled };
      }
    } else {
      const latestEntry = latestPrompts.get(id) ?? null;
      const latestEnabled = latestEntry ? (latestEnabledMap.get(id) ?? true) : null;
      if (
        latestEntry !== null &&
        sameJsonValue(latestEntry, nextEntry) &&
        latestEnabled === nextEnabled
      ) {
        delete draft.entryEdits[id];
      } else {
        draft.entryEdits[id] = {
          baseEntry: latestEntry,
          baseEnabled: latestEnabled,
          entry: nextEntry,
          enabled: nextEnabled,
        };
      }
    }
    delete draft.deletedEntries[id];
  }

  const prevOrderIds = prevOrder.map((o) => o.identifier);
  const nextOrderIds = nextOrder.map((o) => o.identifier);
  if (!sameJsonValue(prevOrderIds, nextOrderIds)) {
    const baseOrderIds = draft.orderEdit?.baseOrderIds ?? latestOrder.map((o) => o.identifier);
    if (sameJsonValue(baseOrderIds, nextOrderIds)) {
      draft.orderEdit = null;
    } else {
      draft.orderEdit = { baseOrderIds, orderIds: nextOrderIds };
    }
  }

  for (const key of PROMPT_OPTION_KEYS) {
    const prevVal = previousComposed?.[key];
    const nextVal = nextPreset[key];
    if (sameJsonValue(prevVal, nextVal)) continue;
    const baseVal =
      key in draft.optionEdits ? draft.optionEdits[key].base : latestPreset?.[key];
    if (sameJsonValue(baseVal, nextVal)) {
      delete draft.optionEdits[key];
    } else {
      draft.optionEdits[key] = { base: baseVal, next: nextVal };
    }
  }

  const prevRegex = previousComposed?.extensions?.regex_scripts;
  const nextRegex = nextPreset.extensions?.regex_scripts;
  if (!sameJsonValue(prevRegex, nextRegex)) {
    const baseRegex = draft.regexEdit ? draft.regexEdit.base : latestPreset?.extensions?.regex_scripts;
    if (sameJsonValue(baseRegex, nextRegex)) {
      draft.regexEdit = null;
    } else {
      draft.regexEdit = { base: baseRegex, next: nextRegex };
    }
  }

  return isPromptDraftEmpty(draft) ? null : draft;
}

function recordExplicitPromptDeletion(
  prevDraft: PromptDraftState | null,
  latestPreset: PromptPreset | undefined,
  entryId: string,
): PromptDraftState | null {
  const latestPrompts = new Map((latestPreset?.prompts ?? []).map((e) => [e.identifier, e]));
  const latestEnabledMap = new Map(
    globalOrderEntriesOf(latestPreset).map((o) => [o.identifier, o.enabled]),
  );
  const existingEdit = prevDraft?.entryEdits[entryId];
  const draft: PromptDraftState = prevDraft
    ? {
        entryEdits: { ...prevDraft.entryEdits },
        deletedEntries: { ...prevDraft.deletedEntries },
        orderEdit: prevDraft.orderEdit
          ? {
              baseOrderIds: [...prevDraft.orderEdit.baseOrderIds],
              orderIds: prevDraft.orderEdit.orderIds.filter((id) => id !== entryId),
            }
          : null,
        optionEdits: { ...prevDraft.optionEdits },
        regexEdit: prevDraft.regexEdit ? { ...prevDraft.regexEdit } : null,
      }
    : {
        entryEdits: {},
        deletedEntries: {},
        orderEdit: null,
        optionEdits: {},
        regexEdit: null,
      };

  delete draft.entryEdits[entryId];
  if (draft.orderEdit && sameJsonValue(draft.orderEdit.baseOrderIds, draft.orderEdit.orderIds)) {
    draft.orderEdit = null;
  }

  // Only record explicit server deletion when the entry existed prior to this unsaved draft.
  if (!existingEdit || existingEdit.baseEntry !== null) {
    const baseEntry = existingEdit?.baseEntry ?? latestPrompts.get(entryId);
    const baseEnabled = existingEdit
      ? existingEdit.baseEnabled
      : (latestEnabledMap.get(entryId) ?? true);
    if (baseEntry && baseEntry.marker !== true) {
      draft.deletedEntries[entryId] = { entryId, baseEntry, baseEnabled };
    }
  }

  return isPromptDraftEmpty(draft) ? null : draft;
}

function composePromptPresetFromDraft(
  latestPreset: PromptPreset | undefined,
  promptDraft: PromptDraftState | null,
  excludeConflictIds?: ReadonlySet<string>,
): {
  preset: PromptPreset | undefined;
  conflicts: PromptEntryConflict[];
  conflictIds: Set<string>;
} {
  if (!promptDraft) {
    return { preset: latestPreset, conflicts: [], conflictIds: new Set() };
  }

  const basePreset: PromptPreset = latestPreset ?? { prompts: [], prompt_order: [] };
  const latestPrompts = new Map((basePreset.prompts ?? []).map((e) => [e.identifier, e]));
  const latestOrder = globalOrderEntriesOf(basePreset);
  const latestOrderIds = latestOrder.map((o) => o.identifier);
  const latestEnabledMap = new Map(latestOrder.map((o) => [o.identifier, o.enabled]));

  const conflicts: PromptEntryConflict[] = [];
  const conflictIds = new Set<string>();

  for (const [id, edit] of Object.entries(promptDraft.entryEdits)) {
    if (edit.baseEntry === null) {
      const latestEntry = latestPrompts.get(id);
      if (latestEntry) {
        const latestEnabled = latestEnabledMap.get(id) ?? true;
        const draftMatchesLatest =
          sameJsonValue(latestEntry, edit.entry) && latestEnabled === edit.enabled;
        if (!draftMatchesLatest) {
          conflictIds.add(id);
          conflicts.push({
            entryId: id,
            kind: "modified_elsewhere",
            entryName: latestEntry.name?.trim() || edit.entry.name?.trim() || id,
            latestEntry,
            draftEntry: edit.entry,
          });
        }
      }
      continue;
    }
    const latestEntry = latestPrompts.get(id);
    if (!latestEntry) {
      conflictIds.add(id);
      conflicts.push({
        entryId: id,
        kind: "deleted_elsewhere",
        entryName: edit.entry.name?.trim() || id,
        latestEntry: null,
        draftEntry: edit.entry,
      });
      continue;
    }
    const latestEnabled = latestEnabledMap.get(id) ?? true;
    const baseMatchesLatest =
      sameJsonValue(latestEntry, edit.baseEntry) && latestEnabled === edit.baseEnabled;
    const draftMatchesLatest =
      sameJsonValue(latestEntry, edit.entry) && latestEnabled === edit.enabled;
    if (!baseMatchesLatest && !draftMatchesLatest) {
      conflictIds.add(id);
      conflicts.push({
        entryId: id,
        kind: "modified_elsewhere",
        entryName: latestEntry.name?.trim() || edit.entry.name?.trim() || id,
        latestEntry,
        draftEntry: edit.entry,
      });
    }
  }

  for (const [id, del] of Object.entries(promptDraft.deletedEntries)) {
    const latestEntry = latestPrompts.get(id);
    if (!latestEntry) continue;
    const latestEnabled = latestEnabledMap.get(id) ?? true;
    const entryModified = !sameJsonValue(latestEntry, del.baseEntry);
    const enabledModified = del.baseEnabled != null && latestEnabled !== del.baseEnabled;
    if (entryModified || enabledModified) {
      conflictIds.add(id);
      conflicts.push({
        entryId: id,
        kind: "modified_before_delete",
        entryName: latestEntry.name?.trim() || del.baseEntry.name?.trim() || id,
        latestEntry,
        draftEntry: null,
      });
    }
  }

  const effectiveDeleted = new Set<string>();
  for (const id of Object.keys(promptDraft.deletedEntries)) {
    if (conflictIds.has(id)) continue;
    effectiveDeleted.add(id);
  }

  // Start from latest entries so untouched newly merged distill entries are always retained.
  const nextPrompts: PromptEntry[] = [];
  const nextEnabledById = new Map<string, boolean>();
  for (const entry of basePreset.prompts ?? []) {
    const id = entry.identifier;
    if (effectiveDeleted.has(id)) continue;
    const edit = promptDraft.entryEdits[id];
    const skipForSave = Boolean(excludeConflictIds?.has(id));
    if (edit && !skipForSave) {
      nextPrompts.push(edit.entry);
      nextEnabledById.set(id, edit.enabled);
    } else {
      nextPrompts.push(entry);
      nextEnabledById.set(id, latestEnabledMap.get(id) ?? true);
    }
  }

  const addedEntries: PromptEntryDraft[] = [];
  for (const [id, edit] of Object.entries(promptDraft.entryEdits)) {
    if (edit.baseEntry !== null || latestPrompts.has(id)) continue;
    nextPrompts.push(edit.entry);
    nextEnabledById.set(id, edit.enabled);
    addedEntries.push(edit);
  }

  let composed: PromptPreset = { ...basePreset, prompts: nextPrompts };
  const validIds = new Set(nextPrompts.map((e) => e.identifier));

  if (promptDraft.orderEdit) {
    const orderIds = reconcileOrderIds(latestOrderIds, promptDraft.orderEdit, validIds);
    composed = withGlobalOrderEntries(
      composed,
      orderIds.map((id) => ({ identifier: id, enabled: nextEnabledById.get(id) ?? true })),
    );
  } else {
    let baseOrder: PromptOrderEntry[] = latestOrder
      .filter((item) => validIds.has(item.identifier))
      .map((item) => ({
        identifier: item.identifier,
        enabled: nextEnabledById.get(item.identifier) ?? item.enabled === true,
      }));
    const inOrder = new Set(baseOrder.map((item) => item.identifier));
    composed = withGlobalOrderEntries(composed, baseOrder);
    for (const added of addedEntries) {
      if (inOrder.has(added.entry.identifier)) continue;
      // Place newly added entry at the default prompt-block anchor while keeping its enabled flag.
      const withoutAdded: PromptPreset = {
        ...composed,
        prompts: composed.prompts.filter((p) => p.identifier !== added.entry.identifier),
      };
      const withAdded = withEntryAdded(withoutAdded, added.entry);
      baseOrder = globalOrderEntriesOf(withAdded).map((item) =>
        item.identifier === added.entry.identifier ? { ...item, enabled: added.enabled } : item,
      );
      composed = withGlobalOrderEntries({ ...withAdded, prompts: nextPrompts }, baseOrder);
      inOrder.add(added.entry.identifier);
    }
  }

  for (const [key, change] of Object.entries(promptDraft.optionEdits)) {
    composed = { ...composed, [key]: change.next };
  }

  if (promptDraft.regexEdit) {
    const extensions = { ...composed.extensions };
    if (promptDraft.regexEdit.next === undefined) {
      delete extensions.regex_scripts;
    } else {
      extensions.regex_scripts = promptDraft.regexEdit.next as PromptPreset["extensions"] extends { regex_scripts?: infer R } ? R : never;
    }
    if (Object.keys(extensions).length === 0) {
      const nextCopy = { ...composed };
      delete nextCopy.extensions;
      composed = nextCopy;
    } else {
      composed = { ...composed, extensions };
    }
  }

  return { preset: composed, conflicts, conflictIds };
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
  const [approvedLinks, setApprovedLinks] = React.useState<Record<string, string>>({});
  const [promptDraft, setPromptDraft] = useSettingsDraft<PromptDraftState | null>(`assistant-prompt-draft:${id}`, null);
  const [literalEdits, setLiteralEdits] = useSettingsDraft<Record<string, DistillLiteralUpdate>>(`assistant-distill-literals:${id}`, {});
  const [serverLiteralConflictIds, setServerLiteralConflictIds] = React.useState<Set<string>>(() => new Set());
  const [rename, setRename] = useSettingsDraft<{ value?: string } | null>(`assistant-name:${id}`, null);
  const assistant = storeAssistant ?? (locationAssistant?.id === id ? locationAssistant : undefined)
    ?? (Object.keys(edits).length || promptDraft || Object.keys(literalEdits).length || rename ? held : null);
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
  const canDistill = isDistillAvailable(settings);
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
    followContextEdits: assistant.followContextEdits !== false,
  };
  // Reapply only unsaved edits over each incoming settings snapshot.
  const draft = { ...latest };
  for (const [key, edit] of Object.entries(edits)) {
    if (key === "promptPreset") continue;
    if (edit.removed) {
      const kept = difference(latest[key] as unknown[], edit.removed);
      draft[key] = [...kept, ...difference(edit.value as unknown[], kept)];
    } else {
      draft[key] = edit.value;
    }
  }

  const promptOverlay = composePromptPresetFromDraft(latest.promptPreset, promptDraft);
  if (promptOverlay.preset !== undefined) {
    draft.promptPreset = promptOverlay.preset;
  }

  const latestLiterals = latest.distillLiterals;
  const deletedEntryIdSet = new Set(Object.keys(promptDraft?.deletedEntries ?? {}));
  const literalConflicts = new Set<string>();
  const effectiveDistillLiterals: Record<string, boolean> | undefined = latestLiterals
    ? (() => {
        const next: Record<string, boolean> = {};
        for (const [entryId, value] of Object.entries(latestLiterals)) {
          if (deletedEntryIdSet.has(entryId)) continue;
          const edit = literalEdits[entryId];
          if (edit) {
            if (value !== edit.expectedLiteral && value !== edit.literal) {
              literalConflicts.add(entryId);
            }
            next[entryId] = edit.literal;
          } else {
            next[entryId] = value;
          }
        }
        return Object.keys(next).length > 0 ? next : undefined;
      })()
    : undefined;
  for (const [entryId] of Object.entries(literalEdits)) {
    if (deletedEntryIdSet.has(entryId)) continue;
    if (!latestLiterals || !Object.prototype.hasOwnProperty.call(latestLiterals, entryId)) {
      literalConflicts.add(entryId);
    } else if (serverLiteralConflictIds.has(entryId)) {
      literalConflicts.add(entryId);
    }
  }

  const chatModels = listChatModels(settings);
  // The length the assistant's chat model can take (its own model, or the global default), shown next to the context option.
  const modelChoice = chatChoice(settings, draft);
  const cliModel = isCliModel(settings, modelChoice.modelId);
  const modelContextLength = chatModels.find(({ model }) => model.id === modelChoice.modelId)?.model.contextLength ?? null;
  const defaultLocked = isDefaultAssistant(assistant.id);
  const baseline = edits.workspaceId?.workspace ?? edits.extraWorkspaceIds?.workspace;
  const workspaceChanged = baseline && (
    baseline.expectedWorkspaceBindingId !== assistant.workspaceBindingId ||
    baseline.expectedWorkspaceId !== (assistant.workspaceId ?? null) ||
    !sameIdList(baseline.expectedExtraWorkspaceIds, assistant.extraWorkspaceIds ?? [])
  );

  const updateDraft = (patch: Partial<AssistantProfile>) => {
    setHeld(assistant);
    setEdits((current) => {
      const next = { ...current };
      for (const [key, value] of Object.entries(patch)) {
        const base = latest[key];
        if (key === "extraWorkspaceIds") {
          const nextArr = Array.isArray(value) ? value : [];
          const baseArr = Array.isArray(base) ? base : [];
          if (sameIdList(nextArr, baseArr) && !saving) {
            delete next[key];
          } else {
            next[key] = {
              value: nextArr,
              removed: difference(baseArr, nextArr),
              workspace: current[key]?.workspace ?? current.workspaceId?.workspace ?? workspaceExpectation(assistant),
            };
          }
        } else if (Array.isArray(value) && Array.isArray(base)) {
          const change = { value: difference(value, base), removed: difference(base, value) };
          if (!change.value.length && !change.removed.length && !saving) delete next[key];
          else next[key] = change;
        } else if ((value ?? null) === (base ?? null) && !saving) {
          delete next[key];
        } else if (key === "workspaceId") {
          next[key] = {
            value,
            workspace: current[key]?.workspace ?? current.extraWorkspaceIds?.workspace ?? workspaceExpectation(assistant),
          };
        } else {
          next[key] = { value: value ?? null };
        }
      }
      return next;
    });
  };

  const handlePromptPresetChange = (nextPreset: PromptPreset) => {
    setHeld(assistant);
    setPromptDraft((current) => {
      const prevComposed = composePromptPresetFromDraft(latest.promptPreset, current).preset;
      return applyPromptPresetEdit(current, prevComposed, latest.promptPreset, nextPreset);
    });
  };

  const handleDeletePromptEntry = (entryId: string) => {
    setHeld(assistant);
    setPromptDraft((current) => recordExplicitPromptDeletion(current, latest.promptPreset, entryId));
    setLiteralEdits((current) => {
      if (!(entryId in current)) return current;
      const next = { ...current };
      delete next[entryId];
      return next;
    });
    setServerLiteralConflictIds((current) => {
      if (!current.has(entryId)) return current;
      const next = new Set(current);
      next.delete(entryId);
      return next;
    });
  };

  const handleDistillLiteralChange = (entryId: string, literal: boolean) => {
    if (!latestLiterals || !Object.prototype.hasOwnProperty.call(latestLiterals, entryId)) return;
    setHeld(assistant);
    const projected = latestLiterals[entryId];
    const hadServerConflict = serverLiteralConflictIds.has(entryId);
    if (hadServerConflict) {
      setServerLiteralConflictIds((current) => {
        if (!current.has(entryId)) return current;
        const next = new Set(current);
        next.delete(entryId);
        return next;
      });
    }
    setLiteralEdits((current) => {
      const existing = current[entryId];
      const expectedLiteral = hadServerConflict ? projected : (existing?.expectedLiteral ?? projected);
      if (literal === projected && expectedLiteral === projected && !saving) {
        if (!(entryId in current)) return current;
        const next = { ...current };
        delete next[entryId];
        return next;
      }
      return { ...current, [entryId]: { entryId, expectedLiteral, literal } };
    });
  };

  const handleResolvePromptConflict = (
    conflict: PromptEntryConflict,
    resolution: "keep_mine" | "keep_latest" | "save_copy",
  ) => {
    setHeld(assistant);
    const latestOrder = globalOrderEntriesOf(latest.promptPreset);
    const latestEnabled = latestOrder.find((item) => item.identifier === conflict.entryId)?.enabled ?? true;
    setPromptDraft((current) => {
      if (!current) return null;
      const next: PromptDraftState = {
        entryEdits: { ...current.entryEdits },
        deletedEntries: { ...current.deletedEntries },
        orderEdit: current.orderEdit
          ? {
              baseOrderIds: [...current.orderEdit.baseOrderIds],
              orderIds: [...current.orderEdit.orderIds],
            }
          : null,
        optionEdits: { ...current.optionEdits },
        regexEdit: current.regexEdit ? { ...current.regexEdit } : null,
      };

      if (resolution === "keep_latest") {
        delete next.entryEdits[conflict.entryId];
        delete next.deletedEntries[conflict.entryId];
      } else if (resolution === "keep_mine") {
        if (conflict.kind === "modified_elsewhere" && conflict.latestEntry) {
          const edit = next.entryEdits[conflict.entryId];
          if (edit) {
            next.entryEdits[conflict.entryId] = {
              ...edit,
              baseEntry: conflict.latestEntry,
              baseEnabled: latestEnabled,
            };
          }
        } else if (conflict.kind === "deleted_elsewhere" && conflict.draftEntry) {
          const edit = next.entryEdits[conflict.entryId];
          delete next.entryEdits[conflict.entryId];
          const copyId = createId();
          next.entryEdits[copyId] = {
            baseEntry: null,
            baseEnabled: null,
            entry: {
              ...conflict.draftEntry,
              identifier: copyId,
              system_prompt: false,
              marker: false,
            },
            enabled: edit?.enabled ?? true,
          };
        } else if (conflict.kind === "modified_before_delete" && conflict.latestEntry) {
          next.deletedEntries[conflict.entryId] = {
            entryId: conflict.entryId,
            baseEntry: conflict.latestEntry,
            baseEnabled: latestEnabled,
          };
        }
      } else if (resolution === "save_copy" && conflict.draftEntry) {
        const edit = next.entryEdits[conflict.entryId];
        delete next.entryEdits[conflict.entryId];
        delete next.deletedEntries[conflict.entryId];
        const copyId = createId();
        const baseName = conflict.draftEntry.name?.trim() || conflict.entryName;
        next.entryEdits[copyId] = {
          baseEntry: null,
          baseEnabled: null,
          entry: {
            ...conflict.draftEntry,
            identifier: copyId,
            name: baseName ? `${baseName} (2)` : t("common.unnamed"),
            system_prompt: false,
            marker: false,
          },
          enabled: edit?.enabled ?? true,
        };
      }
      return isPromptDraftEmpty(next) ? null : next;
    });
  };

  const handleResolveLiteralConflict = (entryId: string, resolution: "keep_mine" | "keep_latest") => {
    setServerLiteralConflictIds((current) => {
      if (!current.has(entryId)) return current;
      const next = new Set(current);
      next.delete(entryId);
      return next;
    });
    setLiteralEdits((current) => {
      const existing = current[entryId];
      if (!existing) return current;
      if (resolution === "keep_mine" && latestLiterals && Object.prototype.hasOwnProperty.call(latestLiterals, entryId)) {
        const latestVal = latestLiterals[entryId];
        if (latestVal === existing.literal) {
          const next = { ...current };
          delete next[entryId];
          return next;
        }
        return { ...current, [entryId]: { ...existing, expectedLiteral: latestVal } };
      }
      const next = { ...current };
      delete next[entryId];
      return next;
    });
  };

  const changeModel = ({ modelId, cliEffort }: ModelChoice) => updateDraft({ chatModelId: modelId, chatCliEffort: cliEffort });

  const dirty =
    Object.keys(edits).length > 0 ||
    promptDraft !== null ||
    Object.keys(literalEdits).length > 0 ||
    (rename?.value !== undefined && rename.value !== draft.name);
  const linkedEdits = Object.entries(promptDraft?.entryEdits ?? {}).filter(([entryId, edit]) =>
    canDistill && latest.distillFollowing?.includes(entryId) &&
    !promptOverlay.conflictIds.has(entryId) && edit.entry.content !== edit.baseEntry?.content,
  );
  const pendingLink = linkedEdits.some(([entryId, edit]) => approvedLinks[entryId] !== (edit.entry.content ?? ""));
  const save = async () => {
    if (pendingLink) {
      document.getElementById("linked-prompt-decisions")?.scrollIntoView({ block: "center" });
      return false;
    }
    if (saving || savingRef.current) return false;
    savingRef.current = true;
    setSaving(true);
    try {
      const pendingRename = rename?.value;
      const { changes, removed } = buildAssistantSavePatch(edits, latest.name, draft.name, pendingRename);
      delete changes.promptPreset;

      // Capture exact non-conflicting prompt & literal edits so conflicts stay preserved while unrelated fields still save.
      const submittedPromptEntryMap = new Map<string, PromptEntryDraft>();
      const submittedDeletedMap = new Map<string, PromptDeletedEntryDraft>();
      const submittedOptionKeys: string[] = [];
      const submittedOrderEdit = promptDraft?.orderEdit ?? null;
      const submittedRegexEdit = promptDraft?.regexEdit ?? null;
      const promptBaseEntries: Record<string, PromptEntry | null> = {};
      const promptBaseEnabled: Record<string, boolean | null> = {};

      if (promptDraft) {
        for (const [entryId, edit] of Object.entries(promptDraft.entryEdits)) {
          if (promptOverlay.conflictIds.has(entryId)) continue;
          submittedPromptEntryMap.set(entryId, edit);
          promptBaseEntries[entryId] = edit.baseEntry;
          promptBaseEnabled[entryId] = edit.baseEnabled;
        }
        for (const [entryId, del] of Object.entries(promptDraft.deletedEntries)) {
          if (promptOverlay.conflictIds.has(entryId)) continue;
          submittedDeletedMap.set(entryId, del);
          promptBaseEntries[entryId] = del.baseEntry;
          if (del.baseEnabled !== undefined) {
            promptBaseEnabled[entryId] = del.baseEnabled;
          }
        }
        for (const key of Object.keys(promptDraft.optionEdits)) {
          submittedOptionKeys.push(key);
        }
      }

      const hasPromptChangesToSend =
        submittedPromptEntryMap.size > 0 ||
        submittedDeletedMap.size > 0 ||
        submittedOrderEdit !== null ||
        submittedOptionKeys.length > 0 ||
        submittedRegexEdit !== null;

      if (hasPromptChangesToSend && promptDraft) {
        const savePreset = composePromptPresetFromDraft(
          latest.promptPreset,
          promptDraft,
          promptOverlay.conflictIds,
        ).preset;
        if (savePreset) {
          changes.promptPreset = savePreset;
        }
      }

      const submittedLiteralMap = new Map<string, DistillLiteralUpdate>();
      const sentLiteralIds = new Set<string>();
      const distillLiteralUpdates: DistillLiteralUpdate[] = [];
      for (const [entryId, edit] of Object.entries(literalEdits)) {
        if (deletedEntryIdSet.has(entryId) || literalConflicts.has(entryId)) continue;
        if (latestLiterals && latestLiterals[entryId] === edit.literal && latestLiterals[entryId] !== edit.expectedLiteral) {
          submittedLiteralMap.set(entryId, edit);
          continue;
        }
        submittedLiteralMap.set(entryId, edit);
        sentLiteralIds.add(entryId);
        distillLiteralUpdates.push(edit);
      }

      const promptExtras: PromptCoordinationExtras = {};
      if (hasPromptChangesToSend) {
        // Always supply promptBaseEntries (even empty) so D4 stays in incremental mode for order/option/regex-only saves.
        promptExtras.promptBaseEntries = promptBaseEntries;
        if (Object.keys(promptBaseEnabled).length > 0) {
          promptExtras.promptBaseEnabled = promptBaseEnabled;
        }
        if (submittedOrderEdit) {
          promptExtras.promptBaseOrderIds = submittedOrderEdit.baseOrderIds;
        }
        if (submittedDeletedMap.size > 0) {
          promptExtras.deletedPromptEntryIds = Array.from(submittedDeletedMap.keys());
        }
      }
      if (distillLiteralUpdates.length > 0) {
        promptExtras.distillLiteralUpdates = distillLiteralUpdates;
      }
      const hasPromptExtras = Object.keys(promptExtras).length > 0;

      if (!Object.keys(changes).length && !Object.keys(removed).length && !hasPromptExtras) {
        if (promptOverlay.conflicts.length > 0) {
          toast.error(t("tavern:layout.distillConflictTitle"));
          return false;
        }
        if (literalConflicts.size > 0) {
          toast.error(t("tavern:layout.distillLiteralConflict"));
          return false;
        }
        if (submittedLiteralMap.size > 0) {
          setLiteralEdits((current) => {
            const next = { ...current };
            for (const [entryId, edit] of submittedLiteralMap) {
              if (next[entryId] === edit) delete next[entryId];
            }
            return next;
          });
        }
        if (pendingRename !== undefined) {
          setRename((current) => current?.value === pendingRename ? null : current);
        }
        return true;
      }
      const editingWorkspace = "workspaceId" in changes || "extraWorkspaceIds" in changes;
      const confirmCommittedChanges = (
        saved: AssistantProfile,
        rejectedPromptIds: ReadonlySet<string>,
        literalBatchRejected: boolean,
      ) => {
        setEdits((current) => Object.fromEntries(
          Object.entries(current).filter(([key, edit]) => {
            if (key === "name" && pendingRename !== undefined && edit.value === pendingRename) return false;
            return edit !== edits[key];
          }).map(([key, edit]) => (key === "workspaceId" || key === "extraWorkspaceIds") && editingWorkspace
            ? [key, { ...edit, workspace: workspaceExpectation(saved) }] : [key, edit]),
        ));
        if (hasPromptChangesToSend) {
          const savedPrompts = new Map((saved.promptPreset?.prompts ?? []).map((e) => [e.identifier, e]));
          const savedOrder = globalOrderEntriesOf(saved.promptPreset);
          const savedEnabledMap = new Map(savedOrder.map((o) => [o.identifier, o.enabled]));
          setPromptDraft((current) => {
            if (!current) return null;
            const nextEntryEdits: Record<string, PromptEntryDraft> = {};
            for (const [entryId, edit] of Object.entries(current.entryEdits)) {
              const submitted = submittedPromptEntryMap.get(entryId);
              if (!submitted || rejectedPromptIds.has(entryId)) {
                nextEntryEdits[entryId] = edit;
              } else if (edit !== submitted) {
                // Advance baseline to the confirmed save for edits typed while saving was in flight.
                const savedEntry = savedPrompts.get(entryId) ?? edit.baseEntry;
                const savedEnabled = savedEntry ? (savedEnabledMap.get(entryId) ?? true) : edit.baseEnabled;
                nextEntryEdits[entryId] = { ...edit, baseEntry: savedEntry, baseEnabled: savedEnabled };
              }
            }
            const nextDeleted: Record<string, PromptDeletedEntryDraft> = {};
            for (const [entryId, del] of Object.entries(current.deletedEntries)) {
              if (rejectedPromptIds.has(entryId) || submittedDeletedMap.get(entryId) !== del) {
                nextDeleted[entryId] = del;
              }
            }
            const nextOrderEdit =
              current.orderEdit && current.orderEdit !== submittedOrderEdit
                ? { ...current.orderEdit, baseOrderIds: savedOrder.map((o) => o.identifier) }
                : null;
            const nextOptionEdits: Record<string, { base: unknown; next: unknown }> = {};
            for (const [key, val] of Object.entries(current.optionEdits)) {
              if (!submittedOptionKeys.includes(key) || val !== promptDraft?.optionEdits[key]) {
                nextOptionEdits[key] = submittedOptionKeys.includes(key)
                  ? { ...val, base: saved.promptPreset?.[key as keyof PromptPreset] }
                  : val;
              }
            }
            const nextRegexEdit =
              current.regexEdit && current.regexEdit !== submittedRegexEdit
                ? { ...current.regexEdit, base: saved.promptPreset?.extensions?.regex_scripts }
                : null;
            const nextState: PromptDraftState = {
              entryEdits: nextEntryEdits,
              deletedEntries: nextDeleted,
              orderEdit: nextOrderEdit,
              optionEdits: nextOptionEdits,
              regexEdit: nextRegexEdit,
            };
            return isPromptDraftEmpty(nextState) ? null : nextState;
          });
        }
        if (submittedLiteralMap.size > 0) {
          setLiteralEdits((current) => {
            const next: Record<string, DistillLiteralUpdate> = {};
            for (const [entryId, edit] of Object.entries(current)) {
              const submitted = submittedLiteralMap.get(entryId);
              if (!submitted) {
                next[entryId] = edit;
                continue;
              }
              // D4's applyDistillLiteralUpdates rolls back the whole literal batch whenever any item conflicts.
              if (literalBatchRejected && sentLiteralIds.has(entryId)) {
                next[entryId] = edit;
                continue;
              }
              if (edit !== submitted) {
                const savedVal = saved.distillLiterals?.[entryId];
                next[entryId] =
                  typeof savedVal === "boolean" ? { ...edit, expectedLiteral: savedVal } : edit;
              }
            }
            return next;
          });
        }
        if (pendingRename !== undefined) {
          setRename((current) => current?.value === pendingRename ? null : current);
        }
      };

      let saved: AssistantProfile;
      try {
        if (editingWorkspace) {
          const targetIds = normalizeWorkspaceIds(assistantWorkspaceIds(draft), workspaces);
          const workspaceChanges = {
            ...changes,
            workspaceId: targetIds[0] ?? null,
            extraWorkspaceIds: targetIds.slice(1),
          };
          const workspaceRemoved = {
            ...removed,
            extraWorkspaceIds: difference(assistant.extraWorkspaceIds ?? [], targetIds.slice(1)),
          };
          saved = await commitWorkspace(
            assistant,
            targetIds,
            (fields) => api.patch<AssistantProfile>(
              `assistants/${assistant.id}`,
              hasPromptExtras
                ? { changes: workspaceChanges, removed: workspaceRemoved, ...promptExtras, ...fields }
                : { changes: workspaceChanges, removed: workspaceRemoved, ...fields },
              { retry: 0 },
            ),
            baseline ?? null,
          );
        } else {
          saved = hasPromptExtras
            ? await api.patch<AssistantProfile>(`assistants/${assistant.id}`, { changes, removed, ...promptExtras }, { retry: 0 })
            : await api.patch<AssistantProfile>(`assistants/${assistant.id}`, { changes, removed }, { retry: 0 });
          useSettingsStore.setState((state) => {
            const settings = state.settings;
            if (!settings?.assistants.includes(assistant)) return state;
            return { settings: { ...settings, assistants: settings.assistants.map((item) => item === assistant ? saved : item) } };
          });
        }
      } catch (error) {
        if (error instanceof ApiError && error.errorCode === "WORKSPACE_CHANGED") {
          toast.error(t("input:workspace.changed"));
        } else if (
          error instanceof ApiError &&
          error.code === 409 &&
          (error.errorCode === "PROMPT_CONFLICT" ||
            error.errorCode === "DISTILL_LITERAL_CONFLICT" ||
            Array.isArray(error.details?.promptConflicts) ||
            Array.isArray(error.details?.literalConflicts))
        ) {
          const latestFromError = parseServerAssistantProfile(error.details?.assistant, assistant.id);
          const committed = error.details?.committed === true;
          const serverPromptConflicts = parseServerPromptConflicts(error.details?.promptConflicts);
          const serverLiteralConflicts = parseServerLiteralConflicts(error.details?.literalConflicts);
          const rejectedPromptIds = new Set(serverPromptConflicts.map((item) => item.entryId));

          if (serverLiteralConflicts.length > 0) {
            setServerLiteralConflictIds((prev) => {
              const next = new Set(prev);
              for (const item of serverLiteralConflicts) next.add(item.entryId);
              return next;
            });
          }

          if (latestFromError) {
            if (editingWorkspace && committed) {
              workspaceBindingCommitted();
            }
            useSettingsStore.setState((state) => {
              const cur = state.settings;
              if (!cur?.assistants.some((item) => item.id === latestFromError.id)) return state;
              return {
                settings: {
                  ...cur,
                  assistants: cur.assistants.map((item) =>
                    item.id === latestFromError.id ? latestFromError : item,
                  ),
                },
              };
            });
            setHeld((cur) => (cur ? latestFromError : cur));
            // D4 commits all non-conflicting fields before returning 409; confirm succeeded fields while preserving conflict drafts.
            confirmCommittedChanges(latestFromError, rejectedPromptIds, serverLiteralConflicts.length > 0);
          }

          const conflictMessage =
            serverPromptConflicts.length > 0 || error.errorCode === "PROMPT_CONFLICT"
              ? t("tavern:layout.distillConflictTitle")
              : t("tavern:layout.distillLiteralConflict");
          if (committed) {
            toast.warning(`${t("common.saved")} · ${conflictMessage}`);
          } else {
            toast.error(conflictMessage);
          }
        } else reportSettingsError(error, t("common.save_failed"));
        return false;
      }
      confirmCommittedChanges(saved, new Set(), false);
      setServerLiteralConflictIds(new Set());
      toast.success(t("common.saved"));
      return true;
    } catch (error) {
      reportSettingsError(error, t("common.save_failed"));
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

      {(promptOverlay.conflicts.length > 0 || literalConflicts.size > 0) && (
        <div
          role="alert"
          data-testid="prompt-draft-conflicts"
          className="space-y-2.5 rounded-lg border border-amber-500/50 bg-amber-500/10 p-3 text-xs"
        >
          <div className="space-y-0.5">
            <div className="font-semibold text-amber-900 dark:text-amber-200">
              {t("tavern:layout.distillConflictTitle")}
            </div>
            <p className="text-muted-foreground">{t("tavern:layout.distillConflictDesc")}</p>
          </div>
          {promptOverlay.conflicts.map((conflict) => (
            <div key={conflict.entryId} className="space-y-2 rounded-md border bg-background/85 p-2.5">
              <div className="font-medium text-foreground">{conflict.entryName}</div>
              <div className="grid gap-2 sm:grid-cols-2">
                {conflict.latestEntry !== null && (
                  <div className="space-y-1 rounded border bg-muted/30 p-2">
                    <div className="text-[11px] font-medium text-muted-foreground">
                      {t("tavern:layout.distillConflictKeepLatest")}
                    </div>
                    <pre className="max-h-28 overflow-y-auto whitespace-pre-wrap break-words font-mono text-[11px]">
                      {conflict.latestEntry.content ?? ""}
                    </pre>
                  </div>
                )}
                {conflict.draftEntry !== null && (
                  <div className="space-y-1 rounded border bg-muted/30 p-2">
                    <div className="text-[11px] font-medium text-primary">
                      {t("tavern:layout.distillConflictKeepMine")}
                    </div>
                    <pre className="max-h-28 overflow-y-auto whitespace-pre-wrap break-words font-mono text-[11px]">
                      {conflict.draftEntry.content ?? ""}
                    </pre>
                  </div>
                )}
              </div>
              <div className="flex flex-wrap gap-1.5">
                <Button
                  type="button"
                  size="xs"
                  variant="outline"
                  onClick={() => handleResolvePromptConflict(conflict, "keep_mine")}
                >
                  {t("tavern:layout.distillConflictKeepMine")}
                </Button>
                <Button
                  type="button"
                  size="xs"
                  variant="outline"
                  onClick={() => handleResolvePromptConflict(conflict, "keep_latest")}
                >
                  {t("tavern:layout.distillConflictKeepLatest")}
                </Button>
                {conflict.draftEntry !== null && (
                  <Button
                    type="button"
                    size="xs"
                    variant="outline"
                    onClick={() => handleResolvePromptConflict(conflict, "save_copy")}
                  >
                    {t("tavern:layout.distillConflictSaveCopy")}
                  </Button>
                )}
              </div>
            </div>
          ))}
          {Array.from(literalConflicts).map((entryId) => {
            const entry = latest.promptPreset?.prompts?.find((item) => item.identifier === entryId);
            const stillDistill = Boolean(
              latestLiterals && Object.prototype.hasOwnProperty.call(latestLiterals, entryId),
            );
            return (
              <div key={`literal:${entryId}`} className="flex flex-wrap items-center justify-between gap-2 rounded-md border bg-background/85 p-2">
                <div className="min-w-0">
                  <div className="font-medium text-foreground">{entry?.name?.trim() || entryId}</div>
                  <div className="text-muted-foreground">{t("tavern:layout.distillLiteralConflict")}</div>
                </div>
                <div className="flex flex-wrap gap-1.5">
                  {stillDistill && (
                    <Button
                      type="button"
                      size="xs"
                      variant="outline"
                      onClick={() => handleResolveLiteralConflict(entryId, "keep_mine")}
                    >
                      {t("tavern:layout.distillConflictKeepMine")}
                    </Button>
                  )}
                  <Button
                    type="button"
                    size="xs"
                    variant="outline"
                    onClick={() => handleResolveLiteralConflict(entryId, "keep_latest")}
                  >
                    {t("tavern:layout.distillConflictKeepLatest")}
                  </Button>
                </div>
              </div>
            );
          })}
        </div>
      )}

      {canTavern ? (
        <>
          {linkedEdits.length > 0 && (
            <div id="linked-prompt-decisions" className="space-y-2">
              {linkedEdits.map(([entryId, edit]) => (
                <LinkedPromptEditor
                  key={entryId}
                  assistantId={draft.id}
                  entryId={entryId}
                  name={edit.entry.name ?? entryId}
                  before={edit.baseEntry?.content ?? ""}
                  after={edit.entry.content ?? ""}
                  approved={approvedLinks[entryId] === (edit.entry.content ?? "")}
                  onApprove={() => setApprovedLinks((old) => ({ ...old, [entryId]: edit.entry.content ?? "" }))}
                  onSourceSaved={() => setPromptDraft((current) => {
                    if (!current || current.entryEdits[entryId] !== edit) return current;
                    const next = { ...current, entryEdits: { ...current.entryEdits } };
                    const restored = { ...edit.entry, content: edit.baseEntry?.content };
                    if (edit.enabled === edit.baseEnabled && JSON.stringify(restored) === JSON.stringify(edit.baseEntry)) {
                      delete next.entryEdits[entryId];
                    } else next.entryEdits[entryId] = { ...edit, entry: restored };
                    return isPromptDraftEmpty(next) ? null : next;
                  })}
                />
              ))}
            </div>
          )}
          {draft.promptPreset ? (
            <AssistantPromptSection
              key={draft.id}
              assistantId={draft.id}
              preset={draft.promptPreset}
              onChange={handlePromptPresetChange}
              modelContextLength={modelContextLength}
              messageTemplate={draft.messageTemplate}
              hasPresetMessages={Array.isArray(draft.presetMessages) && draft.presetMessages.length > 0}
              tavernMode={draft.tavernMode === true}
              onTavernModeChange={(tavernMode) => updateDraft({ tavernMode })}
              canDistill={canDistill}
              onAddFromDistill={() => {
                void navigate(
                  `/distill?assistantId=${encodeURIComponent(assistant.id)}&returnTo=${encodeURIComponent(`/settings/assistants/${assistant.id}`)}`,
                );
              }}
              distillLiterals={effectiveDistillLiterals}
              onDistillLiteralChange={handleDistillLiteralChange}
              distillLiteralConflicts={literalConflicts}
              onDeleteEntry={handleDeletePromptEntry}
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
              handlePromptPresetChange(writeMainSystemPrompt(draft.promptPreset, event.target.value))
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
        {canWorkspaces ? (() => {
          const localWorkspaces = workspaces.filter((ws) => !ws.remoteEnabled);
          const remoteWorkspaces = workspaces.filter((ws) => ws.remoteEnabled);
          const draftIds = assistantWorkspaceIds(draft);
          const selectedLocalId = draftIds.find((id) => {
            const ws = workspaces.find((item) => item.id === id);
            return ws != null && !ws.remoteEnabled;
          }) ?? null;
          const selectedSet = new Set(draftIds);
          const applyDraftWorkspaces = (nextRaw: string[]) => {
            const normalized = normalizeWorkspaceIds(nextRaw, workspaces);
            updateDraft({
              workspaceId: normalized[0] ?? null,
              extraWorkspaceIds: normalized.slice(1),
            });
          };
          const selectLocal = (nextLocal: string | null) => {
            const withoutLocals = draftIds.filter((id) => {
              const ws = workspaces.find((item) => item.id === id);
              return !ws || ws.remoteEnabled;
            });
            applyDraftWorkspaces(nextLocal ? [nextLocal, ...withoutLocals] : withoutLocals);
          };
          const toggleRemote = (remoteId: string, enabled: boolean) => {
            const next = enabled
              ? (selectedSet.has(remoteId) ? draftIds : [...draftIds, remoteId])
              : draftIds.filter((id) => id !== remoteId);
            applyDraftWorkspaces(next);
          };
          const unknownSelectedIds = draftIds.filter((id) => !workspaces.some((item) => item.id === id));
          return (
            <div className="min-w-0 space-y-2">
              <SettingsReadStatus error={workspaceList.error} stale={!!workspaceList.data} retry={() => void workspaceList.refetch()} />
              {(workspaceList.data || draftIds.length > 0) && (
                <>
                  <SettingsSelectField
                    label={remoteWorkspaces.length > 0
                      ? `${t("assistants.fields.workspace")} · ${t("input:workspace.section_local")}`
                      : t("assistants.fields.workspace")}
                    value={selectedLocalId || "__none__"}
                    onValueChange={(value) => selectLocal(value === "__none__" ? null : value)}
                    options={[
                      {
                        value: "__none__",
                        label: remoteWorkspaces.length > 0
                          ? t("input:workspace.no_local")
                          : t("assistants.fields.no_workspace"),
                      },
                      ...(selectedLocalId && !localWorkspaces.some((item) => item.id === selectedLocalId) ? [{
                        value: selectedLocalId,
                        label: t(workspaceList.data && !workspaceList.error ? "assistants.workspace_missing" : "assistants.workspace_unknown"),
                      }] : []),
                      ...localWorkspaces.map((workspace) => ({
                        value: workspace.id,
                        label: workspace.name,
                      })),
                    ]}
                  />
                  {remoteWorkspaces.length > 0 ? (
                    <div className="space-y-1.5 rounded-lg border p-3">
                      <p className="text-xs font-medium text-muted-foreground">{t("input:workspace.section_remote")}</p>
                      <div className="space-y-1">
                        {remoteWorkspaces.map((workspace) => {
                          const checked = selectedSet.has(workspace.id);
                          const isPrimary = draftIds[0] === workspace.id && draftIds.length > 1;
                          return (
                            <label
                              key={workspace.id}
                              className="flex items-center justify-between gap-2 rounded-md px-2 py-1.5 text-sm hover:bg-muted/60"
                            >
                              <span className="min-w-0 flex-1 truncate">
                                {workspace.name}
                                {isPrimary ? (
                                  <span className="ml-1.5 rounded bg-primary/10 px-1 text-[10px] text-primary">
                                    {t("input:workspace.primary_badge")}
                                  </span>
                                ) : null}
                              </span>
                              <Switch
                                size="sm"
                                checked={checked}
                                onCheckedChange={(nextChecked) => toggleRemote(workspace.id, nextChecked)}
                              />
                            </label>
                          );
                        })}
                      </div>
                    </div>
                  ) : null}
                  {unknownSelectedIds.length > 0 && workspaceList.data && !workspaceList.error ? (
                    <p className="text-xs text-destructive">{t("assistants.workspace_missing")}</p>
                  ) : null}
                </>
              )}
              {workspaceChanged && !saving && (
                <div role="alert" className="flex flex-wrap items-center gap-2 text-xs">
                  <span>{t("input:workspace.settings_changed", {
                    name: assistant.workspaceId
                      ? (() => {
                          const primary = workspaces.find(item => item.id === assistant.workspaceId)?.name ?? t("assistants.workspace_unknown");
                          const extra = assistant.extraWorkspaceIds?.length ?? 0;
                          return extra > 0 ? `${primary} +${extra}` : primary;
                        })()
                      : t("input:workspace.unbound"),
                  })}</span>
                  <Button size="sm" variant="outline" onClick={() => setEdits(current => ({
                    ...current,
                    ...(current.workspaceId ? { workspaceId: { ...current.workspaceId, workspace: workspaceExpectation(assistant) } } : {}),
                    ...(current.extraWorkspaceIds ? { extraWorkspaceIds: { ...current.extraWorkspaceIds, workspace: workspaceExpectation(assistant) } } : {}),
                  }))}>{t("input:workspace.keep_edit")}</Button>
                  <Button size="sm" variant="outline" onClick={() => updateDraft({
                    workspaceId: assistant.workspaceId ?? null,
                    extraWorkspaceIds: assistant.extraWorkspaceIds ?? [],
                  })}>
                    {t("input:workspace.use_current")}
                  </Button>
                </div>
              )}
            </div>
          );
        })() : null}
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
                <React.Fragment key={toolType}>
                  <div className="flex items-center justify-between gap-3 rounded-sm px-1 py-1.5">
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
                  {toolType === "manage_context" ? (
                    <div
                      data-testid="assistant-follow-context-edits"
                      className="ml-3 flex items-center justify-between gap-3 border-l-2 border-border/70 py-1.5 pr-1 pl-3"
                    >
                      <div className="min-w-0 flex-1">
                        <div className="text-sm">{t("assistants.local_tools.follow_context_edits.label")}</div>
                        <div className="text-xs text-muted-foreground">
                          {t("assistants.local_tools.follow_context_edits.desc")}
                        </div>
                      </div>
                      <Switch
                        aria-label={t("assistants.local_tools.follow_context_edits.label")}
                        checked={draft.followContextEdits !== false}
                        onCheckedChange={(checked) =>
                          updateDraft({
                            followContextEdits: checked === true,
                          })
                        }
                      />
                    </div>
                  ) : null}
                </React.Fragment>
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
        <Button variant="ghost" onClick={() => { setEdits({}); setPromptDraft(null); setLiteralEdits({}); setServerLiteralConflictIds(new Set()); setRename(null); setHeld(null); setAction(null); }}>{t("common.discard")}</Button>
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
