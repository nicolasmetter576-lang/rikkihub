import * as React from "react";
import { Link, useLocation, useNavigate } from "react-router";
import {
  AlertTriangle,
  ArrowDown,
  ArrowLeft,
  ArrowUp,
  BookText,
  Check,
  ChevronDown,
  ChevronUp,
  Copy,
  Download,
  Loader2,
  MoreVertical,
  Plus,
  RotateCcw,
  Save,
  Star,
  Trash2,
  Undo2,
  Upload,
} from "lucide-react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { CliParameters } from "~/components/input/cli-catalog";
import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { Input } from "~/components/ui/input";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "~/components/ui/select";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import { copyTextToClipboard } from "~/lib/clipboard";
import { chatChoice, choiceDetails, isCliModel } from "~/lib/cli-models";
import { getModelDisplayName } from "~/lib/display";
import { cn } from "~/lib/utils";
import { useSettingsStore } from "~/stores";
import { ModelField } from "@overlay/components/settings/model-field";
import {
  SettingsPageHeader,
  SettingsReadStatus,
} from "@overlay/components/settings/settings-ui";
import { queueSetting } from "@overlay/hooks/use-settings-draft";
import { createId } from "@overlay/lib/id";
import {
  createDistillOperationId,
  distillApi,
  extractDistillConfigConflict,
} from "@overlay/lib/distill";
import "@overlay/lib/distill-exchange";
import { resolveBlockDisplayTitle } from "@overlay/lib/distill-library";
import {
  readDistillLocalDraft,
  useBeforeUnloadGuard,
  writeDistillLocalDraft,
} from "@overlay/lib/distill-state";
import {
  BlockedActionButton,
  DistillSegmented,
  PRIMARY_BTN_CLASS,
  TOUCH_BTN_CLASS,
} from "./library-surface";
import {
  DISTILL_BUILTIN_BRIEF_ID,
  DISTILL_TEMPLATE_IDS,
  type DistillConfig,
  type DistillConfigPatch,
  type DistillFieldConflict,
  type DistillModelSelection,
  type DistillOutputFormat,
  type DistillSettingsPaneProps,
  type DistillTemplate,
  type DistillTemplateBlock,
  type DistillTier,
} from "@overlay/lib/distill-types";
import type { ModelChoice, ProviderModel, ReasoningLevel, Settings } from "@overlay/types/settings";
import { formatDistillApiError } from "./job-banner";
import { DistillHabitReferencePanel } from "./habit-reference-panel";
import { TemplateFileDialog } from "./template-file-dialog";
import {
  DistillBlockFormatOverrideEditor,
  DistillDualPreviewPanel,
  DistillOutputFormatEditor,
  normalizeOutputFormat,
  writingStyleDiffers,
} from "./template-format";

interface RestoreUndoState {
  templateId: string;
  previous: DistillTemplate;
  restoredRevision: number;
}

interface TemplateConflictState {
  currentTemplate: DistillTemplate;
  proposedTemplate: DistillTemplate;
}

type ConfigFieldKey = "defaultTemplateId" | "defaultOutputFormat" | "defaultModel";

interface PendingConfigState {
  overrides: Partial<
    Pick<DistillConfig, "defaultTemplateId" | "defaultOutputFormat" | "defaultModel">
  >;
  bases: Partial<Record<ConfigFieldKey, DistillConfig>>;
  seq: Partial<Record<ConfigFieldKey, number>>;
}

interface ConfigConflictState {
  base: DistillConfig;
  patch: DistillConfigPatch;
  latest: DistillConfig;
  conflicts: DistillFieldConflict[];
  fields: ConfigFieldKey[];
}

interface ConfigSaveErrorState {
  base: DistillConfig;
  patch: DistillConfigPatch;
  message: string;
  fields: ConfigFieldKey[];
}

const EMPTY_PENDING_CONFIG: PendingConfigState = {
  overrides: {},
  bases: {},
  seq: {},
};

function isConfigFieldKey(field: string): field is ConfigFieldKey {
  return (
    field === "defaultTemplateId" ||
    field === "defaultOutputFormat" ||
    field === "defaultModel"
  );
}

function getPatchFields(patch: DistillConfigPatch): ConfigFieldKey[] {
  const fields: ConfigFieldKey[] = [];
  if (patch.defaultTemplateId !== undefined) fields.push("defaultTemplateId");
  if (patch.defaultOutputFormat !== undefined) fields.push("defaultOutputFormat");
  if (patch.updateDefaultModel || "defaultModel" in patch) fields.push("defaultModel");
  return fields;
}

function filterConfigPatchFields(
  patch: DistillConfigPatch,
  fields: readonly ConfigFieldKey[],
): DistillConfigPatch {
  const fieldSet = new Set(fields);
  const next: DistillConfigPatch = {};
  if (fieldSet.has("defaultTemplateId") && patch.defaultTemplateId !== undefined) {
    next.defaultTemplateId = patch.defaultTemplateId;
  }
  if (fieldSet.has("defaultOutputFormat") && patch.defaultOutputFormat !== undefined) {
    next.defaultOutputFormat = patch.defaultOutputFormat;
  }
  if (fieldSet.has("defaultModel") && (patch.updateDefaultModel || "defaultModel" in patch)) {
    next.updateDefaultModel = true;
    next.defaultModel = patch.defaultModel ?? null;
  }
  return next;
}

function synthesizeConfigConflicts(
  base: DistillConfig,
  latest: DistillConfig,
  patch: DistillConfigPatch,
  fields: readonly ConfigFieldKey[],
): DistillFieldConflict[] {
  const conflicts: DistillFieldConflict[] = [];
  for (const field of fields) {
    if (field === "defaultTemplateId" && patch.defaultTemplateId !== undefined) {
      conflicts.push({
        field,
        baseJson: JSON.stringify(base.defaultTemplateId),
        currentJson: JSON.stringify(latest.defaultTemplateId),
        proposedJson: JSON.stringify(patch.defaultTemplateId),
      });
    } else if (field === "defaultOutputFormat" && patch.defaultOutputFormat !== undefined) {
      conflicts.push({
        field,
        baseJson: JSON.stringify(base.defaultOutputFormat),
        currentJson: JSON.stringify(latest.defaultOutputFormat),
        proposedJson: JSON.stringify(patch.defaultOutputFormat),
      });
    } else if (field === "defaultModel" && (patch.updateDefaultModel || "defaultModel" in patch)) {
      conflicts.push({
        field,
        baseJson: JSON.stringify(base.defaultModel ?? null),
        currentJson: JSON.stringify(latest.defaultModel ?? null),
        proposedJson: JSON.stringify(patch.defaultModel ?? null),
      });
    }
  }
  return conflicts;
}

function formatConfigFieldLabel(
  field: string,
  t: TFunction<"distill">,
): string {
  switch (field) {
    case "defaultTemplateId":
      return t("settings.defaultTemplate");
    case "defaultModel":
      return t("settings.defaultModel");
    case "defaultOutputFormat":
      return t("settings.defaultFormat");
    default:
      return field;
  }
}

function formatConfigConflictJson(
  field: string,
  rawJson: string,
  templates: readonly DistillTemplate[],
  t: TFunction<"distill">,
): string {
  try {
    const parsed: unknown = JSON.parse(rawJson);
    if (field === "defaultTemplateId") {
      if (typeof parsed !== "string" || !parsed) return "—";
      const matched = templates.find((tpl) => tpl.id === parsed);
      return matched ? matched.name : parsed;
    }
    if (field === "defaultModel") {
      if (!parsed || typeof parsed !== "object") {
        return t("source.modelFollowAssistant");
      }
      const model = parsed as DistillModelSelection;
      const parts = [
        model.providerName?.trim(),
        model.modelName?.trim() || model.modelId?.trim(),
        model.thinkingEffort?.trim(),
      ].filter((part): part is string => Boolean(part));
      return parts.length > 0 ? parts.join(" / ") : t("source.modelFollowAssistant");
    }
    if (field === "defaultOutputFormat" && parsed && typeof parsed === "object") {
      const fmt = normalizeOutputFormat(parsed as Partial<DistillOutputFormat>);
      return `${fmt.writingStyle} · ${fmt.headingStyle} · ${fmt.blockSeparator}`;
    }
    if (parsed == null) return "—";
    return typeof parsed === "string" ? parsed : rawJson;
  } catch {
    return rawJson || "—";
  }
}

const REASONING_LEVELS: readonly ReasoningLevel[] = [
  "off",
  "auto",
  "low",
  "medium",
  "high",
  "xhigh",
  "max",
];

function l(t: TFunction<"distill">, key: string, zh: string, en: string, isZh: boolean): string {
  return t(key, { defaultValue: isZh ? zh : en });
}

function cloneTemplate(template: DistillTemplate): DistillTemplate {
  return {
    ...template,
    outputFormat: normalizeOutputFormat(template.outputFormat),
    blocks: template.blocks.map((block) => ({
      ...block,
      tierPrompts: block.tierPrompts ? { ...block.tierPrompts } : undefined,
      formatOverride: block.formatOverride ? { ...block.formatOverride } : null,
    })),
  };
}

function findProviderForModel(settings: Settings | null, modelId: string | null | undefined) {
  if (!settings || !modelId) return { provider: undefined, model: undefined };
  const provider = settings.providers.find((p) => p.models.some((m) => m.id === modelId));
  const model = provider?.models.find((m) => m.id === modelId);
  return { provider, model };
}

function isSiwcModel(settings: Settings | null, model: ProviderModel): boolean {
  if (!settings) return false;
  const overwriteType = (model.providerOverwrite as { type?: unknown } | null | undefined)?.type;
  if (overwriteType === "siwc") return true;
  const provider = settings.providers.find((p) => p.models.some((m) => m.id === model.id));
  return provider?.type === "siwc";
}

function hasAnyNonSiwcChatModel(settings: Settings | null): boolean {
  if (!settings) return false;
  return settings.providers.some(
    (p) => p.enabled && p.type !== "siwc" && p.models.some((m) => m.type === "CHAT"),
  );
}

function buildModelSelection(
  settings: Settings | null,
  choice: ModelChoice,
  previousStreamOverride?: boolean | null,
): DistillModelSelection | null {
  if (!choice.modelId) return null;
  const { provider, model } = findProviderForModel(settings, choice.modelId);
  const effectiveType =
    (model?.providerOverwrite as { type?: string } | null | undefined)?.type ??
    provider?.type ??
    null;
  return {
    providerId: provider?.id ?? null,
    providerType: effectiveType,
    providerName: provider?.name ?? null,
    modelId: choice.modelId,
    modelName: model ? getModelDisplayName(model.displayName, model.modelId) : null,
    thinkingEffort: choice.cliEffort ?? null,
    streamOverride: effectiveType === "antigravity_cli" ? null : (previousStreamOverride ?? null),
  };
}

/**
 * Switch a single block's tier ("局部选档"), mirroring B's `DistillTemplate.withBlockTier`:
 * saves the current tier's prompt in `tierPrompts`, restores previously edited prompt or built-in
 * counterpart by `key ?? mappedKey`, and falls back to the existing prompt.
 */
function switchBlockTier(
  block: DistillTemplateBlock,
  templateTier: DistillTier,
  target: "follow" | DistillTier,
  allTemplates: readonly DistillTemplate[],
): DistillTemplateBlock {
  const currentEffective: DistillTier = block.tierOverride ?? templateTier;
  const nextEffective: DistillTier = target === "follow" ? templateTier : target;
  const nextOverride: DistillTier | null =
    target === "follow" || nextEffective === templateTier ? null : nextEffective;

  if (currentEffective === nextEffective) {
    return { ...block, tierOverride: nextOverride };
  }

  const savedPrompts: Partial<Record<DistillTier, string>> = {
    ...block.tierPrompts,
    [currentEffective]: block.prompt,
  };

  let nextPrompt = savedPrompts[nextEffective];
  if (nextPrompt === undefined) {
    const correspondence = block.key ?? block.mappedKey;
    if (correspondence) {
      const builtInId =
        DISTILL_TEMPLATE_IDS[nextEffective];
      const builtIn = allTemplates.find((tpl) => tpl.id === builtInId);
      const matched = builtIn?.blocks.find(
        (b) => b.key === correspondence || b.id === correspondence,
      );
      if (matched) {
        nextPrompt = matched.prompt;
      }
    }
  }
  const resolvedPrompt = nextPrompt ?? block.prompt;

  return {
    ...block,
    prompt: resolvedPrompt,
    tierOverride: nextOverride,
    tierPrompts: {
      ...savedPrompts,
      [nextEffective]: resolvedPrompt,
    },
  };
}

export function DistillTemplateSettings({
  config,
  templates,
  loading,
  error,
  onRetry,
  onConfigUpdated,
  onTemplatesChanged,
}: DistillSettingsPaneProps) {
  const { t, i18n } = useTranslation("distill");
  const { t: tExchange } = useTranslation("distillExchange");
  const isZh = i18n.language.startsWith("zh");
  const navigate = useNavigate();
  const location = useLocation();
  const settings = useSettingsStore((state) => state.settings);
  const templateFileInputRef = React.useRef<HTMLInputElement | null>(null);
  const [templateFileAction, setTemplateFileAction] = React.useState<
    File | DistillTemplate | null
  >(null);

  const [selectedId, setSelectedId] = React.useState<string>("");
  // Keep the settings overview compact (<= 1 screen); clicking a template enters an
  // in-page template editor sub-view and restores scroll position when going back.
  const [editingTemplateId, setEditingTemplateId] = React.useState<string | null>(null);
  const overviewScrollYRef = React.useRef<number>(0);

  const templateDraftsKey = "settings:template-drafts";
  const initialStoredDrafts = React.useMemo(
    () =>
      readDistillLocalDraft<{
        drafts: Record<string, DistillTemplate>;
        bases: Record<string, DistillTemplate>;
      }>(templateDraftsKey),
    [],
  );
  const [dirtyDraftsById, setDirtyDraftsById] = React.useState<Record<string, DistillTemplate>>(
    () => initialStoredDrafts?.drafts ?? {},
  );
  const latestTemplateDrafts = React.useRef(dirtyDraftsById);
  latestTemplateDrafts.current = dirtyDraftsById;
  const [dirtyBasesById, setDirtyBasesById] = React.useState<Record<string, DistillTemplate>>(
    () => initialStoredDrafts?.bases ?? {},
  );

  React.useEffect(() => {
    const hasDirty = Object.keys(dirtyDraftsById).length > 0;
    writeDistillLocalDraft(
      templateDraftsKey,
      hasDirty ? { drafts: dirtyDraftsById, bases: dirtyBasesById } : undefined,
    );
  }, [dirtyBasesById, dirtyDraftsById]);

  useBeforeUnloadGuard(Object.keys(dirtyDraftsById).length > 0);

  const openTemplateEditor = React.useCallback((templateId: string) => {
    if (typeof window !== "undefined") {
      overviewScrollYRef.current = window.scrollY;
    }
    setSelectedId(templateId);
    setEditingTemplateId(templateId);
    if (typeof window !== "undefined") {
      window.scrollTo({ top: 0, behavior: "instant" as ScrollBehavior });
    }
  }, []);

  const closeTemplateEditor = React.useCallback(() => {
    setEditingTemplateId(null);
    if (typeof window !== "undefined") {
      requestAnimationFrame(() => {
        window.scrollTo({ top: overviewScrollYRef.current, behavior: "instant" as ScrollBehavior });
      });
    }
  }, []);

  const [savingTemplate, setSavingTemplate] = React.useState(false);
  const [restoringTemplate, setRestoringTemplate] = React.useState(false);
  const [deletingTemplate, setDeletingTemplate] = React.useState(false);
  const [defaultFormatOpen, setDefaultFormatOpen] = React.useState(false);
  const [pendingConfig, setPendingConfig] =
    React.useState<PendingConfigState>(EMPTY_PENDING_CONFIG);
  const [configConflict, setConfigConflict] = React.useState<ConfigConflictState | null>(null);
  const [configSaveError, setConfigSaveError] = React.useState<ConfigSaveErrorState | null>(null);
  const [savingConfig, setSavingConfig] = React.useState(false);

  const [duplicateSource, setDuplicateSource] = React.useState<DistillTemplate | null>(null);
  const [duplicateName, setDuplicateName] = React.useState("");
  const [duplicatingTemplate, setDuplicatingTemplate] = React.useState(false);
  const [deleteTarget, setDeleteTarget] = React.useState<DistillTemplate | null>(null);
  const [restoreUndo, setRestoreUndo] = React.useState<RestoreUndoState | null>(null);
  const [templateConflict, setTemplateConflict] = React.useState<TemplateConflictState | null>(
    null,
  );
  const [expandedBlockIds, setExpandedBlockIds] = React.useState<Set<string>>(() => new Set());

  const startDuplicate = React.useCallback(
    (source: DistillTemplate) => {
      setDuplicateName(t("template.duplicateName", { name: source.name }));
      setDuplicateSource(source);
    },
    [t],
  );

  const mountedRef = React.useRef(true);
  React.useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  const latestConfigPropRef = React.useRef<DistillConfig | null>(config);
  latestConfigPropRef.current = config;
  const lastOwnSavedConfigRef = React.useRef<DistillConfig | null>(null);
  const pendingConfigRef = React.useRef<PendingConfigState>(pendingConfig);
  pendingConfigRef.current = pendingConfig;
  const configConflictRef = React.useRef<ConfigConflictState | null>(configConflict);
  configConflictRef.current = configConflict;
  const configFieldSeqRef = React.useRef(0);
  const savingConfigCountRef = React.useRef(0);

  const effectiveConfig: DistillConfig | null = React.useMemo(() => {
    if (!config) return null;
    const overrides = pendingConfig.overrides;
    return {
      ...config,
      ...("defaultTemplateId" in overrides && overrides.defaultTemplateId !== undefined
        ? { defaultTemplateId: overrides.defaultTemplateId }
        : {}),
      ...("defaultOutputFormat" in overrides && overrides.defaultOutputFormat !== undefined
        ? { defaultOutputFormat: overrides.defaultOutputFormat }
        : {}),
      ...("defaultModel" in overrides ? { defaultModel: overrides.defaultModel ?? null } : {}),
    };
  }, [config, pendingConfig.overrides]);

  const selectedTemplate = React.useMemo(() => {
    if (templates.length === 0) return null;
    if (selectedId) {
      const exact = templates.find((tpl) => tpl.id === selectedId);
      if (exact) return exact;
    }
    const defaultId = effectiveConfig?.defaultTemplateId ?? config?.defaultTemplateId;
    if (defaultId) {
      const def = templates.find((tpl) => tpl.id === defaultId);
      if (def) return def;
    }
    return templates[0];
  }, [config?.defaultTemplateId, effectiveConfig?.defaultTemplateId, selectedId, templates]);

  React.useEffect(() => {
    if (!selectedId && selectedTemplate) {
      setSelectedId(selectedTemplate.id);
    }
  }, [selectedId, selectedTemplate]);

  const draft = React.useMemo(() => {
    if (!selectedTemplate) return null;
    if (selectedTemplate.builtIn) return cloneTemplate(selectedTemplate);
    return dirtyDraftsById[selectedTemplate.id] ?? cloneTemplate(selectedTemplate);
  }, [dirtyDraftsById, selectedTemplate]);

  const draftDirty = Boolean(
    selectedTemplate && !selectedTemplate.builtIn && dirtyDraftsById[selectedTemplate.id],
  );

  const clearPendingFields = React.useCallback(
    (fields: readonly ConfigFieldKey[], expectedSeq?: Partial<Record<ConfigFieldKey, number>>) => {
      setPendingConfig((prev) => {
        let changed = false;
        const nextOverrides = { ...prev.overrides };
        const nextBases = { ...prev.bases };
        const nextSeq = { ...prev.seq };
        for (const field of fields) {
          if (expectedSeq && prev.seq[field] !== expectedSeq[field]) continue;
          if (field in nextOverrides) {
            delete nextOverrides[field];
            changed = true;
          }
          if (field in nextBases) {
            delete nextBases[field];
            changed = true;
          }
          if (field in nextSeq) {
            delete nextSeq[field];
            changed = true;
          }
        }
        if (!changed) return prev;
        return { overrides: nextOverrides, bases: nextBases, seq: nextSeq };
      });
    },
    [],
  );

  const applyConfig = React.useCallback(
    (
      rawPatch: DistillConfigPatch,
      options?: {
        explicitBase?: DistillConfig;
        forceOverwriteFields?: string[];
        fromConflictResolve?: boolean;
      },
    ): Promise<boolean> => {
      const normalizedPatch: DistillConfigPatch = {
        ...rawPatch,
        ...("defaultModel" in rawPatch ? { updateDefaultModel: true } : {}),
      };
      const touchedFields = getPatchFields(normalizedPatch);
      if (touchedFields.length === 0) return Promise.resolve(true);

      const serverConfig = latestConfigPropRef.current;
      const ownSaved = lastOwnSavedConfigRef.current;
      const currentPending = pendingConfigRef.current;
      const fallbackBase =
        ownSaved && serverConfig && ownSaved.revision > serverConfig.revision
          ? ownSaved
          : (serverConfig ?? ownSaved);
      const frozenFieldBase = touchedFields
        .map((field) => currentPending.bases[field])
        .find((base): base is DistillConfig => base !== undefined);
      const capturedBase = options?.explicitBase ?? frozenFieldBase ?? fallbackBase;
      if (!capturedBase) return Promise.resolve(false);

      const nextSeq = ++configFieldSeqRef.current;
      const expectedSeq: Partial<Record<ConfigFieldKey, number>> = {};
      for (const field of touchedFields) {
        expectedSeq[field] = nextSeq;
      }

      setPendingConfig((prev) => {
        const nextOverrides = { ...prev.overrides };
        const nextBases = { ...prev.bases };
        const nextSeqMap = { ...prev.seq };
        if (normalizedPatch.defaultTemplateId !== undefined) {
          nextOverrides.defaultTemplateId = normalizedPatch.defaultTemplateId;
          nextBases.defaultTemplateId =
            options?.explicitBase ?? prev.bases.defaultTemplateId ?? capturedBase;
          nextSeqMap.defaultTemplateId = nextSeq;
        }
        if (normalizedPatch.defaultOutputFormat !== undefined) {
          nextOverrides.defaultOutputFormat = normalizedPatch.defaultOutputFormat;
          nextBases.defaultOutputFormat =
            options?.explicitBase ?? prev.bases.defaultOutputFormat ?? capturedBase;
          nextSeqMap.defaultOutputFormat = nextSeq;
        }
        if (normalizedPatch.updateDefaultModel || "defaultModel" in normalizedPatch) {
          nextOverrides.defaultModel = normalizedPatch.defaultModel ?? null;
          nextBases.defaultModel = options?.explicitBase ?? prev.bases.defaultModel ?? capturedBase;
          nextSeqMap.defaultModel = nextSeq;
        }
        return { overrides: nextOverrides, bases: nextBases, seq: nextSeqMap };
      });
      setConfigSaveError((prev) =>
        prev && prev.fields.every((field) => touchedFields.includes(field)) ? null : prev,
      );
      savingConfigCountRef.current += 1;
      setSavingConfig(true);

      return queueSetting("distill-config", async () => {
        const latestOwn = lastOwnSavedConfigRef.current;
        const activeConflictFields = configConflictRef.current?.fields ?? [];
        const touchesConflicted = touchedFields.some((f) => activeConflictFields.includes(f));
        const effectiveBase =
          options?.explicitBase ??
          (!touchesConflicted && latestOwn && latestOwn.revision > capturedBase.revision
            ? latestOwn
            : capturedBase);
        try {
          const saved = await distillApi.updateConfig({
            ...normalizedPatch,
            base: effectiveBase,
            ...(options?.forceOverwriteFields && options.forceOverwriteFields.length > 0
              ? { forceOverwriteFields: options.forceOverwriteFields }
              : {}),
          });
          lastOwnSavedConfigRef.current = saved;
          onConfigUpdated(saved);
          if (mountedRef.current) {
            clearPendingFields(touchedFields, expectedSeq);
            setConfigSaveError((prev) =>
              prev && prev.fields.every((field) => touchedFields.includes(field)) ? null : prev,
            );
            setConfigConflict((prev) => {
              if (!prev) return null;
              const remainingFields = prev.fields.filter((f) => !touchedFields.includes(f));
              if (remainingFields.length === 0) return null;
              return {
                ...prev,
                latest: saved,
                fields: remainingFields,
                patch: filterConfigPatchFields(prev.patch, remainingFields),
                conflicts: prev.conflicts.filter((c) =>
                  remainingFields.includes(c.field as ConfigFieldKey),
                ),
              };
            });
          }
          toast.success(t("settings.saved"));
          return true;
        } catch (err) {
          const conflictInfo = extractDistillConfigConflict(err);
          if (conflictInfo) {
            const latestFromServer =
              conflictInfo.config ??
              (await distillApi.getConfig().catch(() => null)) ??
              latestConfigPropRef.current ??
              effectiveBase;
            if (latestFromServer) {
              onConfigUpdated(latestFromServer);
            }
            const appliedKnown = conflictInfo.appliedFields.filter(isConfigFieldKey);
            if (appliedKnown.length > 0 && mountedRef.current) {
              clearPendingFields(appliedKnown, expectedSeq);
            }
            const conflictedFromBody = conflictInfo.conflicts
              .map((item) => item.field)
              .filter(isConfigFieldKey);
            const conflictedFields: ConfigFieldKey[] =
              conflictedFromBody.length > 0
                ? conflictedFromBody
                : touchedFields.filter((f) => !appliedKnown.includes(f));
            const finalFields = conflictedFields.length > 0 ? conflictedFields : touchedFields;
            const conflictPatch = filterConfigPatchFields(normalizedPatch, finalFields);
            const conflictEntries =
              conflictInfo.conflicts.length > 0
                ? conflictInfo.conflicts
                : synthesizeConfigConflicts(
                    effectiveBase,
                    latestFromServer,
                    conflictPatch,
                    finalFields,
                  );
            if (mountedRef.current) {
              setConfigConflict((prev) => {
                if (!prev || options?.fromConflictResolve) {
                  return {
                    base: effectiveBase,
                    patch: conflictPatch,
                    latest: latestFromServer,
                    conflicts: conflictEntries,
                    fields: finalFields,
                  };
                }
                const mergedFields = Array.from(
                  new Set<ConfigFieldKey>([...prev.fields, ...finalFields]),
                );
                const conflictByField = new Map<string, DistillFieldConflict>();
                for (const item of prev.conflicts) {
                  if (!appliedKnown.includes(item.field as ConfigFieldKey)) {
                    conflictByField.set(item.field, item);
                  }
                }
                for (const item of conflictEntries) {
                  conflictByField.set(item.field, item);
                }
                return {
                  base: effectiveBase,
                  patch: { ...prev.patch, ...conflictPatch },
                  latest: latestFromServer,
                  conflicts: Array.from(conflictByField.values()),
                  fields: mergedFields.filter((f) => !appliedKnown.includes(f)),
                };
              });
            }
            toast.error(t("editor.conflictTitle"));
            return false;
          }

          const message = formatDistillApiError(t, err, "settings.saveFailed", isZh);
          if (mountedRef.current) {
            setConfigSaveError({
              base: effectiveBase,
              patch: normalizedPatch,
              message,
              fields: touchedFields,
            });
          }
          toast.error(message);
          return false;
        } finally {
          savingConfigCountRef.current = Math.max(0, savingConfigCountRef.current - 1);
          if (mountedRef.current) {
            setSavingConfig(savingConfigCountRef.current > 0);
          }
        }
      });
    },
    [clearPendingFields, isZh, onConfigUpdated, t],
  );

  const handleConfigConflictKeepMine = React.useCallback(() => {
    if (!configConflict) return;
    void applyConfig(configConflict.patch, {
      explicitBase: configConflict.latest,
      forceOverwriteFields: configConflict.fields,
      fromConflictResolve: true,
    });
  }, [applyConfig, configConflict]);

  const handleConfigConflictUseLatest = React.useCallback(() => {
    if (!configConflict) return;
    const { latest, fields } = configConflict;
    lastOwnSavedConfigRef.current = latest;
    clearPendingFields(fields);
    setConfigConflict(null);
    setConfigSaveError(null);
    onConfigUpdated(latest);
  }, [clearPendingFields, configConflict, onConfigUpdated]);

  const handleConfigConflictRefresh = React.useCallback(async () => {
    if (!configConflict) return;
    try {
      const fresh = await distillApi.getConfig();
      onConfigUpdated(fresh);
      if (mountedRef.current) {
        setConfigConflict((prev) =>
          prev
            ? {
                ...prev,
                latest: fresh,
                conflicts: synthesizeConfigConflicts(prev.base, fresh, prev.patch, prev.fields),
              }
            : null,
        );
      }
    } catch (err) {
      toast.error(formatDistillApiError(t, err, "settings.loadFailed", isZh));
    }
  }, [configConflict, isZh, onConfigUpdated, t]);

  const updateDraft = React.useCallback(
    (updater: (prev: DistillTemplate) => DistillTemplate) => {
      if (!selectedTemplate || selectedTemplate.builtIn) return;
      const templateId = selectedTemplate.id;
      setTemplateConflict(null);
      setDirtyBasesById((prevBases) =>
        templateId in prevBases ? prevBases : { ...prevBases, [templateId]: cloneTemplate(selectedTemplate) },
      );
      setDirtyDraftsById((prevMap) => {
        const base = prevMap[templateId] ?? cloneTemplate(selectedTemplate);
        return { ...prevMap, [templateId]: updater(base) };
      });
    },
    [selectedTemplate],
  );

  const clearDirtyDraft = React.useCallback((templateId: string) => {
    setDirtyDraftsById((prevMap) => {
      if (!(templateId in prevMap)) return prevMap;
      const nextMap = { ...prevMap };
      delete nextMap[templateId];
      return nextMap;
    });
    setDirtyBasesById((prevBases) => {
      if (!(templateId in prevBases)) return prevBases;
      const nextBases = { ...prevBases };
      delete nextBases[templateId];
      return nextBases;
    });
  }, []);

  const handleSaveTemplate = async (forceOverwrite = false) => {
    if (!draft || draft.builtIn || !selectedTemplate || savingTemplate) return;
    setSavingTemplate(true);
    try {
      const frozenBase = dirtyBasesById[selectedTemplate.id] ?? selectedTemplate;
      const effectiveBaseTemplate = forceOverwrite
        ? (templateConflict?.currentTemplate ?? frozenBase)
        : frozenBase;
      const baseRevision = effectiveBaseTemplate.revision;
      const result = await distillApi.saveTemplate({
        operationId: createDistillOperationId(),
        template: {
          ...draft,
          builtIn: false,
          outputFormat: normalizeOutputFormat(draft.outputFormat),
        },
        baseRevision,
        baseTemplate: effectiveBaseTemplate,
        forceOverwrite,
      });
      if (result.type === "saved") {
        setTemplateConflict(null);
        if (latestTemplateDrafts.current[selectedTemplate.id] === draft) {
          clearDirtyDraft(result.template.id);
        } else if (latestTemplateDrafts.current[selectedTemplate.id]) {
          setDirtyBasesById((prev) => ({ ...prev, [selectedTemplate.id]: result.template }));
        }
        await onTemplatesChanged();
        toast.success(t("template.saved"));
      } else if (result.type === "conflict") {
        setTemplateConflict({
          currentTemplate: result.currentTemplate,
          proposedTemplate: result.proposedTemplate,
        });
      } else {
        toast.error(t("template.builtinBadge"));
      }
    } catch (err) {
      toast.error(formatDistillApiError(t, err, "template.saveFailed", isZh));
    } finally {
      setSavingTemplate(false);
    }
  };

  const handleDuplicateTemplate = async (name: string) => {
    if (!duplicateSource || duplicatingTemplate) return;
    setDuplicatingTemplate(true);
    const trimmed = name.trim() || t("template.duplicateName", { name: duplicateSource.name });
    const sourceToCopy = dirtyDraftsById[duplicateSource.id] ?? duplicateSource;
    const now = Date.now();
    const newTemplate: DistillTemplate = {
      ...cloneTemplate(sourceToCopy),
      id: createId(),
      name: trimmed,
      builtIn: false,
      baseBuiltInId: duplicateSource.builtIn
        ? duplicateSource.id
        : (duplicateSource.baseBuiltInId ?? null),
      revision: 1,
      createdAt: now,
      updatedAt: now,
    };
    try {
      const result = await distillApi.saveTemplate({
        operationId: createDistillOperationId(),
        template: newTemplate,
        baseRevision: null,
      });
      if (result.type === "saved") {
        setDuplicateSource(null);
        await onTemplatesChanged();
        setSelectedId(result.template.id);
        setEditingTemplateId(result.template.id);
        clearDirtyDraft(result.template.id);
        toast.success(t("template.saved"));
      } else {
        toast.error(t("template.saveFailed"));
      }
    } catch (err) {
      toast.error(formatDistillApiError(t, err, "template.saveFailed", isZh));
    } finally {
      setDuplicatingTemplate(false);
    }
  };

  const handleUndoRestore = React.useCallback(
    async (undoEntry: RestoreUndoState) => {
      try {
        const result = await distillApi.saveTemplate({
          operationId: createDistillOperationId(),
          template: {
            ...undoEntry.previous,
            builtIn: false,
            outputFormat: normalizeOutputFormat(undoEntry.previous.outputFormat),
          },
          baseRevision: undoEntry.restoredRevision,
          forceOverwrite: true,
        });
        if (result.type === "saved") {
          setRestoreUndo(null);
          clearDirtyDraft(result.template.id);
          await onTemplatesChanged();
          toast.success(t("template.saved"));
        } else {
          toast.error(t("template.saveFailed"));
        }
      } catch (err) {
        toast.error(formatDistillApiError(t, err, "template.saveFailed", isZh));
      }
    },
    [clearDirtyDraft, isZh, onTemplatesChanged, t],
  );

  const handleRestoreDefault = async () => {
    if (!selectedTemplate || selectedTemplate.builtIn || restoringTemplate) return;
    const preRestoreSnapshot = cloneTemplate(
      dirtyDraftsById[selectedTemplate.id] ?? selectedTemplate,
    );
    const baselineTemplateId =
      selectedTemplate.baseBuiltInId ??
      DISTILL_TEMPLATE_IDS[selectedTemplate.tier];

    setRestoringTemplate(true);
    try {
      const restored = await distillApi.restoreTemplate(selectedTemplate.id, {
        baselineTemplateId,
      });
      const undoEntry: RestoreUndoState = {
        templateId: restored.id,
        previous: preRestoreSnapshot,
        restoredRevision: restored.revision,
      };
      setRestoreUndo(undoEntry);
      setTemplateConflict(null);
      clearDirtyDraft(restored.id);
      await onTemplatesChanged();
      toast.success(t("template.saved"), {
        duration: 8000,
        action: {
          label: t("template.restoreUndo"),
          onClick: () => void handleUndoRestore(undoEntry),
        },
      });
    } catch (err) {
      toast.error(formatDistillApiError(t, err, "template.saveFailed", isZh));
    } finally {
      setRestoringTemplate(false);
    }
  };

  const handleDeleteTemplate = async () => {
    if (!deleteTarget || deleteTarget.builtIn || deletingTemplate) return;
    setDeletingTemplate(true);
    try {
      await distillApi.deleteTemplate(deleteTarget.id);
      if (restoreUndo?.templateId === deleteTarget.id) {
        setRestoreUndo(null);
      }
      const deletedId = deleteTarget.id;
      clearDirtyDraft(deletedId);
      setTemplateConflict(null);
      setDeleteTarget(null);
      await onTemplatesChanged();
      if (selectedId === deletedId) {
        setSelectedId(DISTILL_BUILTIN_BRIEF_ID);
      }
      if (editingTemplateId === deletedId) {
        setEditingTemplateId(null);
      }
      toast.success(t("settings.saved"));
    } catch (err) {
      toast.error(formatDistillApiError(t, err, "template.saveFailed", isZh));
    } finally {
      setDeletingTemplate(false);
    }
  };

  const handleAddBlock = () => {
    const newBlockId = createId();
    updateDraft((prev) => ({
      ...prev,
      blocks: [
        ...prev.blocks,
        {
          id: newBlockId,
          key: null,
          title: "",
          prompt: "",
          enabled: true,
          tierOverride: null,
          tierPrompts: {},
          formatOverride: null,
          mappedKey: null,
        },
      ],
    }));
    setExpandedBlockIds((prev) => new Set(prev).add(newBlockId));
  };

  const handleMoveBlock = (index: number, delta: -1 | 1) => {
    updateDraft((prev) => {
      const targetIndex = index + delta;
      if (targetIndex < 0 || targetIndex >= prev.blocks.length) return prev;
      const nextBlocks = [...prev.blocks];
      const [moved] = nextBlocks.splice(index, 1);
      nextBlocks.splice(targetIndex, 0, moved);
      return { ...prev, blocks: nextBlocks };
    });
  };

  const handleUpdateBlock = (
    blockId: string,
    updater: (block: DistillTemplateBlock, templateTier: DistillTier) => DistillTemplateBlock,
  ) => {
    updateDraft((prev) => ({
      ...prev,
      blocks: prev.blocks.map((block) =>
        block.id === blockId ? updater(block, prev.tier) : block,
      ),
    }));
  };

  const handleRemoveBlock = (blockId: string) => {
    updateDraft((prev) => ({
      ...prev,
      blocks: prev.blocks.filter((block) => block.id !== blockId),
    }));
  };

  const handleCopyText = async (text: string) => {
    if (!text) return;
    try {
      await copyTextToClipboard(text);
      toast.success(t("common.copied"));
    } catch {
      toast.error(t("library.copyFailed"));
    }
  };

  const toggleBlockExpanded = (blockId: string) => {
    setExpandedBlockIds((prev) => {
      const next = new Set(prev);
      if (next.has(blockId)) next.delete(blockId);
      else next.add(blockId);
      return next;
    });
  };

  const defaultModelId = effectiveConfig?.defaultModel?.modelId ?? null;
  const defaultThinkingEffort = effectiveConfig?.defaultModel?.thinkingEffort ?? null;
  const inheritedChoice = chatChoice(settings);
  const effectiveModelChoice: ModelChoice = defaultModelId
    ? { modelId: defaultModelId, cliEffort: defaultThinkingEffort }
    : inheritedChoice;

  const { provider: effectiveProvider, model: effectiveModel } = findProviderForModel(
    settings,
    effectiveModelChoice.modelId,
  );
  const effectiveCliDetails = choiceDetails(
    settings,
    effectiveModelChoice,
    (key) => t(`cli:${key}`, { defaultValue: key }),
  );
  const effectiveIsCli = isCliModel(settings, effectiveModelChoice.modelId);
  const effectiveIsSiwc =
    effectiveProvider?.type === "siwc" ||
    Boolean(effectiveModel && isSiwcModel(settings, effectiveModel));
  const effectiveSupportsReasoning =
    !effectiveIsCli && Boolean(effectiveModel?.abilities?.includes("REASONING"));
  const effectiveMissing = Boolean(
    defaultModelId &&
      (!effectiveProvider ||
        !effectiveModel ||
        (!effectiveProvider.enabled && effectiveProvider.type !== "antigravity_cli")),
  );
  const anyAvailableModel = hasAnyNonSiwcChatModel(settings);
  const canGoBack = location.key !== "default";

  const headerActions = (
    <div className="flex flex-wrap items-center gap-2">
      {canGoBack && (
        <Button type="button" variant="ghost" size="sm" onClick={() => void navigate(-1)}>
          <ArrowLeft className="size-4" />
          <span>{t("common.back")}</span>
        </Button>
      )}
      <Button asChild variant="outline" size="sm" className={TOUCH_BTN_CLASS}>
        <Link to="/distill?view=library">
          <BookText className="size-4" />
          <span>{t("settings.openLibrary")}</span>
        </Link>
      </Button>
    </div>
  );

  if (!effectiveConfig) {
    return (
      <div className="space-y-6">
        <SettingsPageHeader
          title={t("settings.title")}
          description={t("settings.description")}
          actions={headerActions}
        />
        <SettingsReadStatus error={error} retry={onRetry} />
      </div>
    );
  }

  const defaultOutputFormat = normalizeOutputFormat(effectiveConfig.defaultOutputFormat);
  const defaultTemplateRecord = templates.find((tpl) => tpl.id === effectiveConfig.defaultTemplateId);
  const defaultBuiltInTier = defaultTemplateRecord?.tier ?? "brief";
  const professionalLabel = isZh ? "专业版" : "Professional";
  const activeDraft = draft ?? selectedTemplate;
  const isReadOnly = Boolean(activeDraft?.builtIn);
  const activeTemplateBase = selectedTemplate
    ? (dirtyBasesById[selectedTemplate.id] ?? selectedTemplate)
    : null;
  const writingStyleChanged = Boolean(
    activeDraft &&
      activeTemplateBase &&
      !activeDraft.builtIn &&
      writingStyleDiffers(activeDraft.outputFormat, activeTemplateBase.outputFormat),
  );

  const isEditingTemplateView = Boolean(editingTemplateId && activeDraft);

  return (
    <div className="space-y-6">
      <SettingsPageHeader
        title={isEditingTemplateView && activeDraft ? activeDraft.name : t("settings.title")}
        description={
          isEditingTemplateView ? t("template.unaffectedNote") : t("settings.description")
        }
        actions={
          isEditingTemplateView ? (
            <Button
              type="button"
              variant="outline"
              size="sm"
              className={TOUCH_BTN_CLASS}
              onClick={closeTemplateEditor}
            >
              <ArrowLeft className="size-4" />
              <span>{isZh ? "返回设置" : "Back to Settings"}</span>
            </Button>
          ) : (
            headerActions
          )
        }
      />

      <SettingsReadStatus error={error} retry={onRetry} stale />

      {/* Default model, default baseline granularity, and default output format (Overview) */}
      {!isEditingTemplateView && (
      <section className="space-y-4 rounded-xl border p-3.5">
        {configConflict && (
          <div
            role="alert"
            className="space-y-2.5 rounded-lg border border-amber-500/50 bg-amber-500/5 p-3 text-xs"
          >
            <div className="space-y-0.5">
              <p className="text-sm font-semibold text-foreground">{t("editor.conflictTitle")}</p>
              <p className="text-muted-foreground">{t("editor.conflictDesc")}</p>
            </div>
            {configConflict.conflicts.length > 0 && (
              <div className="space-y-2">
                {configConflict.conflicts.map((item) => (
                  <div
                    key={item.field}
                    className="space-y-1.5 rounded-md border bg-background/80 p-2"
                  >
                    <div className="font-medium text-foreground">
                      {formatConfigFieldLabel(item.field, t)}
                    </div>
                    <div className="grid gap-2 sm:grid-cols-3">
                      <div>
                        <div className="text-muted-foreground">{t("editor.conflictBase")}</div>
                        <div className="mt-0.5 break-words">
                          {formatConfigConflictJson(item.field, item.baseJson, templates, t)}
                        </div>
                      </div>
                      <div>
                        <div className="text-muted-foreground">{t("editor.conflictCurrent")}</div>
                        <div className="mt-0.5 break-words">
                          {formatConfigConflictJson(item.field, item.currentJson, templates, t)}
                        </div>
                      </div>
                      <div>
                        <div className="text-primary">{t("editor.conflictIncoming")}</div>
                        <div className="mt-0.5 break-words">
                          {formatConfigConflictJson(item.field, item.proposedJson, templates, t)}
                        </div>
                      </div>
                    </div>
                  </div>
                ))}
              </div>
            )}
            <div className="flex flex-wrap items-center gap-2">
              <Button
                type="button"
                size="xs"
                disabled={savingConfig}
                onClick={handleConfigConflictKeepMine}
              >
                {t("editor.conflictKeepMine")}
              </Button>
              <Button
                type="button"
                size="xs"
                variant="outline"
                disabled={savingConfig}
                onClick={handleConfigConflictUseLatest}
              >
                {t("editor.conflictKeepLatest")}
              </Button>
              <Button
                type="button"
                size="xs"
                variant="outline"
                disabled={savingConfig}
                onClick={() => void handleConfigConflictRefresh()}
              >
                {t("common.refresh")}
              </Button>
            </div>
          </div>
        )}

        {configSaveError && !configConflict && (
          <div
            role="alert"
            className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
          >
            <span>{configSaveError.message}</span>
            <div className="flex items-center gap-1.5">
              <Button
                type="button"
                size="xs"
                variant="outline"
                disabled={savingConfig}
                onClick={() =>
                  void applyConfig(configSaveError.patch, { explicitBase: configSaveError.base })
                }
              >
                {t("common.retry")}
              </Button>
              <Button
                type="button"
                size="xs"
                variant="ghost"
                disabled={savingConfig}
                onClick={() => {
                  clearPendingFields(configSaveError.fields);
                  setConfigSaveError(null);
                }}
              >
                {t("common.cancel")}
              </Button>
            </div>
          </div>
        )}

        <div className="space-y-2">
          <h2 className="text-base font-semibold">{t("settings.defaultModel")}</h2>

          <ModelField
            label={t("settings.defaultModel")}
            choice={{ modelId: defaultModelId, cliEffort: defaultThinkingEffort }}
            inherited={inheritedChoice}
            follow={t("source.modelFollowAssistant")}
            allow={(model) => !isSiwcModel(settings, model)}
            onChange={(choice) =>
              applyConfig({
                updateDefaultModel: true,
                defaultModel: buildModelSelection(
                  settings,
                  choice,
                  effectiveConfig.defaultModel?.streamOverride,
                ),
              })
            }
          />

          {effectiveIsCli && (
            <CliParameters
              choice={effectiveModelChoice}
              onChange={(choice) =>
                void applyConfig({
                  updateDefaultModel: true,
                  defaultModel: buildModelSelection(settings, choice, null),
                })
              }
            />
          )}

          {effectiveSupportsReasoning && !effectiveIsSiwc && !effectiveMissing && (
            <div className="flex flex-wrap items-center gap-2 text-xs">
              <span className="font-medium text-muted-foreground">{t("source.effortLabel")}</span>
              <Select
                value={defaultThinkingEffort ?? "__follow__"}
                onValueChange={(next) =>
                  void applyConfig({
                    updateDefaultModel: true,
                    defaultModel: buildModelSelection(
                      settings,
                      {
                        modelId: effectiveModelChoice.modelId,
                        cliEffort: next === "__follow__" ? null : next,
                      },
                      effectiveConfig.defaultModel?.streamOverride,
                    ),
                  })
                }
              >
                <SelectTrigger className="h-8 w-40" size="sm" aria-label={t("source.effortLabel")}>
                  <SelectValue />
                </SelectTrigger>
                <SelectContent>
                  <SelectItem value="__follow__">{t("source.streamFollowAssistant")}</SelectItem>
                  {REASONING_LEVELS.map((level) => (
                    <SelectItem key={level} value={level}>
                      {level}
                    </SelectItem>
                  ))}
                </SelectContent>
              </Select>
            </div>
          )}

          {/* Honest readout of effective provider / model / thinking effort */}
          {effectiveProvider && effectiveModel && !effectiveIsSiwc && !effectiveMissing && (
            <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-muted-foreground">
              <span>
                {t("source.providerLabel")}:{" "}
                <strong className="font-medium text-foreground">{effectiveProvider.name}</strong>
              </span>
              <span>
                {t("source.modelLabel")}:{" "}
                <strong className="font-medium text-foreground">
                  {getModelDisplayName(effectiveModel.displayName, effectiveModel.modelId)}
                </strong>
              </span>
              {(effectiveCliDetails.suffix ||
                effectiveSupportsReasoning) && (
                <span>
                  {t("source.effortLabel")}:{" "}
                  <strong className="font-medium text-foreground">
                    {effectiveCliDetails.suffix || defaultThinkingEffort || "auto"}
                  </strong>
                </span>
              )}
            </div>
          )}

          {effectiveIsSiwc && (
            <div
              role="alert"
              className="flex items-start gap-2 rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200"
            >
              <AlertTriangle className="mt-0.5 size-4 shrink-0" />
              <div className="space-y-0.5">
                <p className="font-medium">{t("source.modelSiwcBlocked")}</p>
                <p>{t("source.modelSiwcHint")}</p>
              </div>
            </div>
          )}

          {effectiveMissing && (
            <p role="alert" className="text-xs text-destructive">
              {t("source.modelMissing")}
            </p>
          )}

          {!anyAvailableModel && (
            <p className="text-xs text-muted-foreground">
              {t("source.modelUnavailable")}{" "}
              <Link to="/settings/providers" className="text-primary hover:underline">
                {t("nav.settings")}
              </Link>
            </p>
          )}

          {!effectiveIsSiwc && !effectiveMissing && (
            <p className="text-xs text-muted-foreground">{t("settings.defaultModelHint")}</p>
          )}
        </div>

        <div className="flex flex-wrap items-center justify-between gap-3 border-t pt-3">
          <div className="flex flex-wrap items-center gap-3">
            <span className="text-sm font-medium">{t("settings.defaultGranularity")}</span>
            <DistillSegmented<DistillTier>
              value={defaultBuiltInTier}
              onChange={(tier) =>
                void applyConfig({
                  defaultTemplateId: DISTILL_TEMPLATE_IDS[tier],
                })
              }
              options={[
                { value: "brief", label: t("template.brief") },
                { value: "detailed", label: t("template.detailed") },
                { value: "professional", label: professionalLabel },
              ]}
            />
          </div>

          <Button
            type="button"
            variant="outline"
            size="sm"
            className={TOUCH_BTN_CLASS}
            onClick={() => setDefaultFormatOpen((prev) => !prev)}
          >
            {defaultFormatOpen ? (
              <ChevronUp className="size-4" />
            ) : (
              <ChevronDown className="size-4" />
            )}
            <span>{t("settings.defaultFormat")}</span>
          </Button>
        </div>

        {defaultFormatOpen && (
          <div className="border-t pt-3">
            <DistillOutputFormatEditor
              value={defaultOutputFormat}
              onChange={(nextFormat: DistillOutputFormat) =>
                void applyConfig({ defaultOutputFormat: nextFormat })
              }
            />
          </div>
        )}
      </section>
      )}

      {/* Optional Model Habit Reference (Overview) */}
      {!isEditingTemplateView && (
        <DistillHabitReferencePanel config={effectiveConfig} onConfigUpdated={onConfigUpdated} />
      )}

      {/* Templates list (Overview) OR Full Template Editor Sub-view */}
      <section className="space-y-3 rounded-xl border p-3.5">
        {!isEditingTemplateView && (
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div>
            <h2 className="text-base font-semibold">
              {t("template.title")} ({templates.length})
            </h2>
            <p className="text-xs text-muted-foreground">{t("template.unaffectedNote")}</p>
          </div>
          <div className="flex items-center gap-1.5">
            {selectedTemplate && (
              <Button
                type="button"
                variant="outline"
                size="sm"
                className={TOUCH_BTN_CLASS}
                onClick={() => startDuplicate(selectedTemplate)}
              >
                <Copy className="size-4" />
                <span>{t("template.duplicate")}</span>
              </Button>
            )}
            <DropdownMenu>
              <DropdownMenuTrigger asChild>
                <Button
                  type="button"
                  variant="outline"
                  size="icon-sm"
                  aria-label={tExchange("common.more")}
                  title={tExchange("common.more")}
                >
                  <MoreVertical className="size-4" />
                </Button>
              </DropdownMenuTrigger>
              <DropdownMenuContent align="end">
                <DropdownMenuItem onSelect={() => templateFileInputRef.current?.click()}>
                  <Upload className="size-4" />
                  <span>{tExchange("templateFiles.import")}</span>
                </DropdownMenuItem>
                {selectedTemplate && (
                  <DropdownMenuItem onSelect={() => setTemplateFileAction(selectedTemplate)}>
                    <Download className="size-4" />
                    <span>{tExchange("templateFiles.exportCurrent")}</span>
                  </DropdownMenuItem>
                )}
              </DropdownMenuContent>
            </DropdownMenu>
          </div>
        </div>
        )}

        {/* Inline duplicate template bar (zero centered modal) */}
        {duplicateSource && (
          <form
            onSubmit={(event) => {
              event.preventDefault();
              void handleDuplicateTemplate(duplicateName);
            }}
            className="flex flex-wrap items-center gap-2 rounded-lg border border-primary/35 bg-primary/5 p-3"
          >
            <span className="text-xs font-semibold text-foreground">{t("template.duplicate")}</span>
            <Input
              value={duplicateName}
              disabled={duplicatingTemplate}
              onChange={(event) => setDuplicateName(event.target.value)}
              placeholder={t("common.unnamed")}
              className="h-9 min-w-[180px] flex-1 bg-background text-sm"
              autoFocus
            />
            <Button
              type="button"
              variant="outline"
              size="sm"
              className={TOUCH_BTN_CLASS}
              disabled={duplicatingTemplate}
              onClick={() => setDuplicateSource(null)}
            >
              {t("common.cancel")}
            </Button>
            <Button
              type="submit"
              size="sm"
              className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
              disabled={duplicatingTemplate}
            >
              {duplicatingTemplate && <Loader2 className="size-4 motion-safe:animate-spin" />}
              <span>{t("common.confirm")}</span>
            </Button>
          </form>
        )}

        {/* Inline delete confirmation bar (zero centered modal) */}
        {deleteTarget && (
          <div
            role="alert"
            className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-destructive/40 bg-destructive/5 p-3 text-xs"
          >
            <div className="min-w-0 flex-1">
              <p className="font-semibold text-destructive">{t("template.delete")}</p>
              <p className="text-muted-foreground">
                {t("template.deleteConfirm", { name: deleteTarget.name })}
              </p>
            </div>
            <div className="flex items-center gap-1.5">
              <Button
                type="button"
                variant="outline"
                size="sm"
                className={TOUCH_BTN_CLASS}
                disabled={deletingTemplate}
                onClick={() => setDeleteTarget(null)}
              >
                {t("common.cancel")}
              </Button>
              <Button
                type="button"
                variant="destructive"
                size="sm"
                className={TOUCH_BTN_CLASS}
                disabled={deletingTemplate}
                onClick={() => void handleDeleteTemplate()}
              >
                {deletingTemplate && <Loader2 className="size-4 motion-safe:animate-spin" />}
                <span>{t("template.delete")}</span>
              </Button>
            </div>
          </div>
        )}

        {restoreUndo && (
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-primary/30 bg-primary/5 px-3 py-2 text-xs">
            <span>{t("template.saved")}</span>
            <Button
              type="button"
              variant="outline"
              size="xs"
              onClick={() => void handleUndoRestore(restoreUndo)}
            >
              <Undo2 className="size-3.5" />
              <span>{t("template.restoreUndo")}</span>
            </Button>
          </div>
        )}

        {templateConflict && (
          <div
            role="alert"
            className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-amber-500/40 bg-amber-500/5 px-3 py-2 text-xs"
          >
            <span>{t("editor.conflictDesc")}</span>
            <div className="flex items-center gap-1.5">
              <Button
                type="button"
                size="xs"
                onClick={() => void handleSaveTemplate(true)}
              >
                {t("editor.conflictKeepMine")}
              </Button>
              <Button
                type="button"
                variant="outline"
                size="xs"
                onClick={() => {
                  clearDirtyDraft(templateConflict.currentTemplate.id);
                  setTemplateConflict(null);
                  void onTemplatesChanged();
                }}
              >
                {t("editor.conflictKeepLatest")}
              </Button>
            </div>
          </div>
        )}

        {!isEditingTemplateView &&
          (loading && templates.length === 0 ? (
            <p className="flex items-center gap-2 py-4 text-xs text-muted-foreground" role="status">
              <Loader2 className="size-3.5 motion-safe:animate-spin" />
              <span>{t("common.loading")}</span>
            </p>
          ) : (
            <ul className="divide-y overflow-hidden rounded-lg border">
              {templates.map((template) => {
                const isDefault = template.id === effectiveConfig.defaultTemplateId;
                const hasUnsaved = Boolean(dirtyDraftsById[template.id]);
                return (
                  <li
                    key={template.id}
                    className="flex flex-wrap items-center justify-between gap-2 px-3 py-2.5 text-sm transition-colors hover:bg-muted/30"
                  >
                    <button
                      type="button"
                      onClick={() => openTemplateEditor(template.id)}
                      className="flex min-h-10 min-w-0 flex-1 flex-wrap items-center gap-1.5 text-left sm:min-h-8"
                    >
                      <span className="truncate font-medium">{template.name}</span>
                      <Badge
                        variant={template.builtIn ? "secondary" : "outline"}
                        className="text-[11px]"
                      >
                        {template.builtIn ? t("template.builtinBadge") : t("template.customBadge")}
                      </Badge>
                      <Badge variant="outline" className="text-[11px] font-normal">
                        {template.tier === "professional"
                          ? professionalLabel
                          : t(`template.${template.tier}`)}
                      </Badge>
                      <span className="text-xs text-muted-foreground">
                        {t("library.blockCount", { count: template.blocks.length })}
                      </span>
                      {hasUnsaved && (
                        <Badge
                          variant="outline"
                          className="text-[11px] text-amber-700 dark:text-amber-300"
                        >
                          {t("editor.dirtyUnsaved")}
                        </Badge>
                      )}
                      {isDefault && (
                        <Badge variant="secondary" className="text-[11px] text-primary">
                          <Star className="size-3" />
                          <span>{t("settings.defaultTemplate")}</span>
                        </Badge>
                      )}
                    </button>

                    <div className="flex shrink-0 items-center gap-1">
                      {!isDefault && (
                        <Button
                          type="button"
                          size="xs"
                          variant="outline"
                          className={TOUCH_BTN_CLASS}
                          onClick={() => void applyConfig({ defaultTemplateId: template.id })}
                        >
                          <Check className="size-3" />
                          <span>{t("settings.defaultTemplate")}</span>
                        </Button>
                      )}
                      <Button
                        type="button"
                        size="xs"
                        variant="ghost"
                        className={TOUCH_BTN_CLASS}
                        title={t("template.duplicate")}
                        aria-label={t("template.duplicate")}
                        onClick={() => startDuplicate(template)}
                      >
                        <Copy className="size-3.5" />
                      </Button>
                      <Button
                        type="button"
                        size="icon-xs"
                        variant="ghost"
                        title={tExchange("templateFiles.export")}
                        aria-label={tExchange("templateFiles.export")}
                        onClick={() => setTemplateFileAction(template)}
                      >
                        <Download className="size-3.5" />
                      </Button>
                    </div>
                  </li>
                );
              })}
            </ul>
          ))}

        {/* Active template detail / editor sub-view */}
        {isEditingTemplateView && activeDraft && (
          <div className="space-y-4">
            {/* Template header & controls */}
            <div className="flex flex-wrap items-end justify-between gap-3">
              <div className="min-w-0 flex-[1_1_14rem] space-y-1.5">
                <label className="text-xs font-medium text-muted-foreground">
                  {l(t, "template.templateName", "模板名称", "Template name", isZh)}
                </label>
                {isReadOnly ? (
                  <div className="flex flex-wrap items-center gap-2">
                    <span className="text-base font-semibold">{activeDraft.name}</span>
                    <Badge variant="secondary">{t("template.builtinBadge")}</Badge>
                  </div>
                ) : (
                  <Input
                    value={activeDraft.name}
                    onChange={(event) =>
                      updateDraft((prev) => ({ ...prev, name: event.target.value }))
                    }
                    placeholder={t("common.unnamed")}
                  />
                )}
              </div>

              <div className="flex flex-wrap items-center gap-2">
                {!isReadOnly && (
                  <DistillSegmented<DistillTier>
                    value={activeDraft.tier}
                    onChange={(tier) => updateDraft((prev) => ({ ...prev, tier }))}
                    options={[
                      { value: "brief", label: t("template.brief") },
                      { value: "detailed", label: t("template.detailed") },
                      { value: "professional", label: professionalLabel },
                    ]}
                  />
                )}

                {isReadOnly ? (
                  <Button
                    type="button"
                    size="sm"
                    className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
                    onClick={() => startDuplicate(activeDraft)}
                  >
                    <Copy className="size-4" />
                    <span>{t("template.duplicate")}</span>
                  </Button>
                ) : (
                  <>
                    <BlockedActionButton
                      type="button"
                      size="sm"
                      busy={savingTemplate}
                      blockedReason={
                        !draftDirty
                          ? isZh
                            ? "当前模板还没有未保存的修改"
                            : "No unsaved template changes"
                          : null
                      }
                      onClick={() => void handleSaveTemplate(false)}
                    >
                      {savingTemplate ? (
                        <Loader2 className="size-4 motion-safe:animate-spin" />
                      ) : (
                        <Save className="size-4" />
                      )}
                      <span>{savingTemplate ? t("common.saving") : t("common.save")}</span>
                    </BlockedActionButton>
                    <Button
                      type="button"
                      variant="outline"
                      size="sm"
                      className={TOUCH_BTN_CLASS}
                      disabled={restoringTemplate}
                      onClick={() => void handleRestoreDefault()}
                    >
                      {restoringTemplate ? (
                        <Loader2 className="size-4 motion-safe:animate-spin" />
                      ) : (
                        <RotateCcw className="size-4" />
                      )}
                      <span>{t("template.restoreDefault")}</span>
                    </Button>
                    <Button
                      type="button"
                      variant="ghost"
                      size="sm"
                      className={cn("text-destructive hover:text-destructive", TOUCH_BTN_CLASS)}
                      onClick={() => setDeleteTarget(selectedTemplate)}
                    >
                      <Trash2 className="size-4" />
                      <span>{t("template.delete")}</span>
                    </Button>
                  </>
                )}
              </div>
            </div>

            {/* General instruction — NO maxLength, NO character blacklist */}
            <div className="space-y-1.5">
              <div className="flex items-center justify-between gap-2">
                <span className="text-sm font-medium">{t("template.generalInstruction")}</span>
                <div className="flex items-center gap-2 text-xs text-muted-foreground">
                  <span>{t("common.chars", { count: activeDraft.generalPrompt.length })}</span>
                  <Button
                    type="button"
                    variant="ghost"
                    size="xs"
                    onClick={() => void handleCopyText(activeDraft.generalPrompt)}
                  >
                    <Copy className="size-3" />
                    <span>{t("common.copy")}</span>
                  </Button>
                </div>
              </div>
              {isReadOnly ? (
                <pre className="max-h-60 overflow-auto whitespace-pre-wrap break-words rounded-lg border bg-muted/30 p-3 font-sans text-xs leading-relaxed text-foreground">
                  {activeDraft.generalPrompt}
                </pre>
              ) : (
                <Textarea
                  rows={5}
                  value={activeDraft.generalPrompt}
                  onChange={(event) =>
                    updateDraft((prev) => ({ ...prev, generalPrompt: event.target.value }))
                  }
                />
              )}
            </div>

            {/* Category blocks editor (keyed strictly by immutable block.id; duplicate titles allowed) */}
            <div className="space-y-2.5">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex items-center gap-2">
                  <h3 className="text-sm font-semibold">{t("template.blocksTitle")}</h3>
                  <span className="text-xs text-muted-foreground">
                    {t("library.blockCount", { count: activeDraft.blocks.length })}
                  </span>
                </div>
                {!isReadOnly && (
                  <Button type="button" variant="outline" size="xs" onClick={handleAddBlock}>
                    <Plus className="size-3.5" />
                    <span>{t("template.addBlock")}</span>
                  </Button>
                )}
              </div>

              <div className="space-y-2">
                {activeDraft.blocks.map((block, index) => {
                  const displayTitle = resolveBlockDisplayTitle(block, t);
                  const expanded = expandedBlockIds.has(block.id);
                  const tierValue: "follow" | DistillTier = block.tierOverride ?? "follow";
                  const isFormatBlock = block.key === "format";
                  return (
                    <div
                      key={block.id}
                      className={cn(
                        "space-y-2 rounded-lg border p-3",
                        !block.enabled && "bg-muted/30 opacity-75",
                      )}
                    >
                      <div className="flex flex-wrap items-center gap-2">
                        <span className="w-5 shrink-0 text-xs font-medium tabular-nums text-muted-foreground">
                          {index + 1}.
                        </span>

                        {isReadOnly ? (
                          <button
                            type="button"
                            onClick={() => toggleBlockExpanded(block.id)}
                            className="min-w-0 flex-1 text-left text-sm font-medium hover:text-primary"
                          >
                            {displayTitle}
                          </button>
                        ) : (
                          <Input
                            aria-label={t("template.renameBlock")}
                            value={block.title}
                            onChange={(event) =>
                              handleUpdateBlock(block.id, (b) => ({
                                ...b,
                                title: event.target.value,
                              }))
                            }
                            placeholder={t("blocks.unnamed")}
                            className="h-8 min-w-[8rem] flex-1"
                          />
                        )}

                        {!block.enabled && (
                          <Badge variant="outline" className="text-[11px]">
                            {t("blocks.disabledBadge")}
                          </Badge>
                        )}
                        {!block.key && (
                          <Badge variant="secondary" className="text-[11px] font-normal">
                            {t("blocks.custom")}
                          </Badge>
                        )}

                        {!isReadOnly && (
                          <div className="flex shrink-0 items-center gap-1">
                            <Switch
                              size="sm"
                              aria-label={
                                block.enabled ? t("template.disableBlock") : t("template.enableBlock")
                              }
                              checked={block.enabled}
                              onCheckedChange={(enabled) =>
                                handleUpdateBlock(block.id, (b) => ({ ...b, enabled }))
                              }
                            />
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-xs"
                              disabled={index === 0}
                              aria-label={t("template.moveUp")}
                              title={t("template.moveUp")}
                              onClick={() => handleMoveBlock(index, -1)}
                            >
                              <ArrowUp className="size-3.5" />
                            </Button>
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-xs"
                              disabled={index === activeDraft.blocks.length - 1}
                              aria-label={t("template.moveDown")}
                              title={t("template.moveDown")}
                              onClick={() => handleMoveBlock(index, 1)}
                            >
                              <ArrowDown className="size-3.5" />
                            </Button>
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-xs"
                              className="text-destructive hover:text-destructive"
                              aria-label={t("template.deleteBlock")}
                              title={t("template.deleteBlock")}
                              onClick={() => handleRemoveBlock(block.id)}
                            >
                              <Trash2 className="size-3.5" />
                            </Button>
                          </div>
                        )}

                        <Button
                          type="button"
                          variant="ghost"
                          size="icon-xs"
                          aria-expanded={expanded}
                          aria-label={expanded ? t("library.collapseCard") : t("library.expandCard")}
                          onClick={() => toggleBlockExpanded(block.id)}
                        >
                          {expanded ? (
                            <ChevronUp className="size-3.5" />
                          ) : (
                            <ChevronDown className="size-3.5" />
                          )}
                        </Button>
                      </div>

                      {isFormatBlock && (
                        <p className="text-[11px] text-muted-foreground">
                          {t("template.formatBlockNote")}
                        </p>
                      )}

                      {expanded && (
                        <div className="space-y-2.5 border-t pt-2.5">
                          {/* Per-block tier selection ("局部选档") */}
                          {!isReadOnly && (
                            <div className="flex flex-wrap items-center justify-between gap-2">
                              <span className="text-xs font-medium text-muted-foreground">
                                {l(
                                  t,
                                  "template.blockTierLabel",
                                  "此块详略档位",
                                  "Block detail tier",
                                  isZh,
                                )}
                              </span>
                              <DistillSegmented<"follow" | DistillTier>
                                value={tierValue}
                                onChange={(nextTier) =>
                                  handleUpdateBlock(block.id, (b, tplTier) =>
                                    switchBlockTier(b, tplTier, nextTier, templates),
                                  )
                                }
                                options={[
                                  {
                                    value: "follow",
                                    label: l(
                                      t,
                                      "template.blockTierFollow",
                                      "跟随模板",
                                      "Follow template",
                                      isZh,
                                    ),
                                  },
                                  { value: "brief", label: t("template.brief") },
                                  { value: "detailed", label: t("template.detailed") },
                                  { value: "professional", label: professionalLabel },
                                ]}
                              />
                            </div>
                          )}

                          {/* Block extraction instruction — NO length limit, NO blacklist */}
                          <div className="space-y-1">
                            <div className="flex items-center justify-between text-xs text-muted-foreground">
                              <span>{t("template.blockInstruction")}</span>
                              <div className="flex items-center gap-2">
                                <span>{t("common.chars", { count: block.prompt.length })}</span>
                                <Button
                                  type="button"
                                  variant="ghost"
                                  size="xs"
                                  onClick={() => void handleCopyText(block.prompt)}
                                >
                                  <Copy className="size-3" />
                                  <span>{t("common.copy")}</span>
                                </Button>
                              </div>
                            </div>
                            {isReadOnly ? (
                              <pre className="max-h-64 overflow-auto whitespace-pre-wrap break-words rounded-md border bg-muted/30 p-2.5 font-sans text-xs leading-relaxed text-foreground">
                                {block.prompt}
                              </pre>
                            ) : (
                              <Textarea
                                rows={4}
                                value={block.prompt}
                                onChange={(event) => {
                                  const nextPrompt = event.target.value;
                                  handleUpdateBlock(block.id, (b, tplTier) => {
                                    const activeTier = b.tierOverride ?? tplTier;
                                    return {
                                      ...b,
                                      prompt: nextPrompt,
                                      tierPrompts:
                                        b.tierPrompts && Object.keys(b.tierPrompts).length > 0
                                          ? { ...b.tierPrompts, [activeTier]: nextPrompt }
                                          : b.tierPrompts,
                                    };
                                  });
                                }}
                              />
                            )}
                          </div>

                          {/* Per-block format override ("类块内格式例外", block override takes priority) */}
                          <DistillBlockFormatOverrideEditor
                            disabled={isReadOnly}
                            value={block.formatOverride}
                            onChange={(nextOverride) =>
                              handleUpdateBlock(block.id, (b) => ({
                                ...b,
                                formatOverride: nextOverride,
                              }))
                            }
                          />
                        </div>
                      )}
                    </div>
                  );
                })}
              </div>
            </div>

            {/* Template Output Format editor */}
            <div className="space-y-2 border-t pt-3">
              <h3 className="text-sm font-semibold">{t("template.outputFormatTitle")}</h3>
              <DistillOutputFormatEditor
                disabled={isReadOnly}
                value={activeDraft.outputFormat}
                writingStyleChangedHint={writingStyleChanged}
                onChange={(outputFormat) => updateDraft((prev) => ({ ...prev, outputFormat }))}
              />
            </div>

            {/* Dual Preview ("发给提炼模型" / "交给写作助手") */}
            <DistillDualPreviewPanel
              template={selectedTemplate}
              templateOverride={isReadOnly ? null : activeDraft}
              outputFormatOverride={activeDraft.outputFormat}
            />
          </div>
        )}
      </section>

      <input
        ref={templateFileInputRef}
        type="file"
        accept=".json,.rikkitemplate.json,application/json,*/*"
        className="hidden"
        onChange={(event) => {
          const file = event.target.files?.[0];
          event.target.value = "";
          if (file) setTemplateFileAction(file);
        }}
      />

      {templateFileAction && (
        <TemplateFileDialog
          action={templateFileAction}
          onClose={() => setTemplateFileAction(null)}
          onImported={(imported) => {
            setTemplateFileAction(null);
            setSelectedId(imported.id);
            setEditingTemplateId(imported.id);
            void onTemplatesChanged();
            toast.success(tExchange("templateFiles.importedToast", { name: imported.name }));
          }}
        />
      )}
    </div>
  );
}

export default DistillTemplateSettings;
