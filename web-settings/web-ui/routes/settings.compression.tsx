import { createId } from "@overlay/lib/id";
import { useSettingsRead } from "@overlay/hooks/use-settings-read";
import { useSettingsDraft, queueSetting } from "@overlay/hooks/use-settings-draft";
import { SettingsReadStatus, SettingsInteger } from "@overlay/components/settings/settings-ui";
import { ModelField } from "@overlay/components/settings/model-field";
import { chatChoice } from "~/lib/cli-models";
import * as React from "react";

import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import {
  Dialog,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { Input } from "~/components/ui/input";
import { Slider } from "~/components/ui/slider";
import { Textarea } from "~/components/ui/textarea";
import { extractErrorMessage } from "~/lib/error";
import { useSettingsStore } from "~/stores";
import type { AutoCompressMode, CarryOriginalsMode } from "~/types";
import {
  SettingsDialogContent,
  SettingsPageHeader,
  SettingsSegmented,
  SettingsSelectField,
  SettingsSwitchRow,
  TextLimit,
} from "@overlay/components/settings/settings-ui";
import {
  BUILT_IN_TEMPLATE_IDS,
  fetchCompressionConfig,
  mergeTemplate,
  templateName,
  updateCompressionConfig,
  type CompressionConfig,
  type CompressionConfigPatch,
  type CompressionTemplate,
} from "@overlay/lib/compression";

const FOLLOW_NETWORK = "__follow__";
const SUMMARY_TOKEN_PRESETS = ["1024", "2048", "4096", "8192", "16384"] as const;
const CHUNK_TIMEOUT_PRESETS = ["60", "120", "180", "300"] as const;

/** 上下文压缩设置（与 App「设置 → 上下文压缩」同一份配置）。 */
export default function SettingsCompressionPage() {
  const { t } = useTranslation("settings");
  const settings = useSettingsStore((s) => s.settings);
  const { config, setConfig, error, retry } = useSettingsRead("compression", fetchCompressionConfig);
  const [drafts, setDrafts] = React.useState<{
    trigger?: number;
    target?: number;
    keep?: number;
    carryCount?: number;
    maxRequests?: number;
  }>({});
  const [viewing, setViewing] = React.useState<string | null>(null);
  // original 是打开时看到的模板；新建时没有。
  const [editing, setEditing] = useSettingsDraft<{ template: CompressionTemplate; original?: CompressionTemplate } | null>(
    "compression-template-edit", null);

  const apply = React.useCallback(
    (patch: CompressionConfigPatch) =>
      queueSetting("compression", () => updateCompressionConfig(patch))
        .then((next) => { setConfig(next); return true; })
        .catch((error) => { toast.error(extractErrorMessage(error, t("common.save_failed"))); return false; }),
    [t, setConfig],
  );

  const commitDraft = React.useCallback(
    (key: keyof typeof drafts, value: number, patch: CompressionConfigPatch) => {
      setDrafts((d) => ({ ...d, [key]: value }));
      void apply(patch).finally(() => {
        setDrafts((d) => (d[key] === value ? { ...d, [key]: undefined } : d));
      });
    },
    [apply],
  );

  if (!config) {
    return (
      <div className="space-y-6">
        <SettingsPageHeader title={t("compression.title")} />
        <SettingsReadStatus error={error} retry={retry} />
      </div>
    );
  }

  const trigger = drafts.trigger ?? config.triggerPercent;
  const target = Math.min(drafts.target ?? config.targetPercent, trigger - 5);
  const keep = drafts.keep ?? config.keepRecent;
  const carryCount = drafts.carryCount ?? config.carryOriginalsCount;
  const maxRequests = drafts.maxRequests ?? config.maxChunkRequests;
  const updateTemplates = (
    transform: (items: CompressionTemplate[], base: CompressionConfig) => CompressionTemplate[],
    makeDefault?: (base: CompressionConfig) => string | undefined,
  ) =>
    queueSetting("compression", async () => {
      const base = await fetchCompressionConfig();
      const customTemplates = transform(base.customTemplates, base);
      const templateId = makeDefault?.(base);
      const next = await updateCompressionConfig({
        customTemplates,
        ...(templateId && { templateId }),
      });
      setConfig(next);
      return next;
    }).catch(reason => {
      toast.error(extractErrorMessage(reason, t("common.save_failed")));
      return undefined;
    });

  // 原模板已不是打开时的样子：不写回，草稿换个 ID，再存就是新模板。
  const templateChanged = (base: CompressionConfig): never => {
    setConfig(base);
    setEditing(current => current === editing && current ? { template: { ...current.template, id: createId() } } : current);
    throw new Error(t("compression.template_changed"));
  };

  return (
    <div className="space-y-6">
      <SettingsPageHeader title={t("compression.title")} description={t("compression.description")} />
      <SettingsReadStatus error={error} retry={retry} stale />

      <section className="space-y-3 rounded-xl border p-3">
        <h2 className="text-base font-semibold">{t("compression.mode")}</h2>
        <SettingsSegmented<AutoCompressMode>
          value={config.mode}
          onChange={(mode) => void apply({ mode })}
          options={(["off", "notify", "auto"] as const).map((mode) => ({ value: mode, label: t(`compression.modes.${mode}`) }))}
        />
        <p className="text-xs text-muted-foreground">{t("compression.mode_desc")}</p>
        <p className="text-xs text-muted-foreground">{t("compression.unknown_window")}</p>
      </section>

      <section className="space-y-4 rounded-xl border p-3">
        <PercentSlider scale={100}
          label={t("compression.trigger", { percent: trigger })}
          min={config.minTriggerPercent}
          max={config.maxTriggerPercent}
          value={trigger}
          onDraft={(value) => setDrafts((d) => ({ ...d, trigger: value }))}
          onCommit={(value) => {
            const patch: CompressionConfigPatch = { triggerPercent: value };
            if ((drafts.target ?? config.targetPercent) > value - 5) patch.targetPercent = value - 5;
            commitDraft("trigger", value, patch);
          }}
          testId="compression-trigger"
        />
        <PercentSlider scale={100}
          label={t("compression.target", { percent: target })}
          hint={t("compression.target_desc")}
          min={config.minTargetPercent}
          max={trigger - 5}
          value={target}
          onDraft={(value) => setDrafts((d) => ({ ...d, target: value }))}
          onCommit={(value) => commitDraft("target", value, { targetPercent: value })}
          testId="compression-target"
        />
        <PercentSlider
          label={t("compression.keep_recent", { count: keep })}
          hint={t("compression.keep_recent_desc")}
          min={0}
          max={config.maxKeepRecent}
          value={keep}
          onDraft={(value) => setDrafts((d) => ({ ...d, keep: value }))}
          onCommit={(value) => commitDraft("keep", value, { keepRecent: value })}
          testId="compression-keep-recent"
        />
        <div className="space-y-2">
          <SettingsInteger label={t("compression.summary_tokens")} value={config.summaryTokens}
            min={config.minSummaryTokens} max={config.maxSummaryTokens} onCommit={summaryTokens => void apply({ summaryTokens })} />
          <SettingsSegmented<string>
            value={String(config.summaryTokens)}
            onChange={(value) => void apply({ summaryTokens: Number(value) })}
            options={SUMMARY_TOKEN_PRESETS.map((value) => ({ value, label: `${Number(value) / 1024}K` }))}
          />
        </div>
      </section>

      <section className="space-y-3 rounded-xl border p-3">
        <h2 className="text-base font-semibold">{t("compression.model")}</h2>
        <ModelField label={t("compression.model")} choice={config} inherited={chatChoice(settings)}
          follow={t("compression.model_follow")} onChange={choice => apply(choice)} />
        {config.modelId && <p className="text-xs text-destructive">{t("compression.model_cache_warning")}</p>}
      </section>

      <section className="space-y-4 rounded-xl border p-3">
        <div className="space-y-1">
          <h2 className="text-base font-semibold">{t("compression.carry_title")}</h2>
          <p className="text-xs text-muted-foreground">{t("compression.carry_mode_desc")}</p>
        </div>
        <SettingsSegmented<CarryOriginalsMode>
          value={config.carryOriginalsMode}
          onChange={(carryOriginalsMode) => void apply({ carryOriginalsMode })}
          options={(["off", "recent", "auto"] as const).map((mode) => ({
            value: mode,
            label: t(`compression.carry_modes.${mode}`),
          }))}
        />
        <PercentSlider
          label={t("compression.carry_count", { count: carryCount })}
          min={config.minCarryCount}
          max={config.maxCarryCount}
          value={carryCount}
          disabled={config.carryOriginalsMode !== "recent"}
          onDraft={(value) => setDrafts((d) => ({ ...d, carryCount: value }))}
          onCommit={(value) => commitDraft("carryCount", value, { carryOriginalsCount: value })}
          testId="compression-carry-count"
        />
        <div className="space-y-1">
          <SettingsSwitchRow
            label={t("compression.carry_replies")}
            checked={config.carryIncludeReplies}
            disabled={config.carryOriginalsMode === "off"}
            onCheckedChange={(carryIncludeReplies) => void apply({ carryIncludeReplies })}
          />
          <p className="text-xs text-muted-foreground">{t("compression.carry_replies_desc")}</p>
        </div>
      </section>

      <section className="space-y-4 rounded-xl border p-3">
        <div className="space-y-1">
          <h2 className="text-base font-semibold">{t("compression.chunk_title")}</h2>
          <p className="text-xs text-muted-foreground">{t("compression.chunk_desc")}</p>
        </div>
        <PercentSlider
          label={t("compression.max_requests", { count: maxRequests })}
          hint={t("compression.max_requests_desc")}
          min={config.minMaxChunkRequests}
          max={config.maxMaxChunkRequests}
          value={maxRequests}
          onDraft={(value) => setDrafts((d) => ({ ...d, maxRequests: value }))}
          onCommit={(value) => commitDraft("maxRequests", value, { maxChunkRequests: value })}
          testId="compression-max-requests"
        />
        <SettingsSelectField
          label={t("compression.chunk_timeout")}
          value={config.chunkTimeoutSeconds ? String(config.chunkTimeoutSeconds) : FOLLOW_NETWORK}
          onValueChange={(value) =>
            void apply({ chunkTimeoutSeconds: value === FOLLOW_NETWORK ? null : Number(value) })
          }
          options={[
            { value: FOLLOW_NETWORK, label: t("compression.chunk_timeout_follow") },
            ...(config.chunkTimeoutSeconds && !CHUNK_TIMEOUT_PRESETS.includes(String(config.chunkTimeoutSeconds) as typeof CHUNK_TIMEOUT_PRESETS[number])
              ? [{
                  value: String(config.chunkTimeoutSeconds),
                  label: t("compression.chunk_timeout_seconds", { seconds: config.chunkTimeoutSeconds }),
                }]
              : []),
            ...CHUNK_TIMEOUT_PRESETS.map((seconds) => ({
              value: seconds,
              label: t("compression.chunk_timeout_seconds", { seconds: Number(seconds) }),
            })),
          ]}
        />
      </section>

      <section className="space-y-2 rounded-xl border p-3">
        <h2 className="text-base font-semibold">{t("compression.templates_title")}</h2>
        {[...BUILT_IN_TEMPLATE_IDS, ...config.customTemplates.map((item) => item.id)].map((id) => {
          const custom = config.customTemplates.find((item) => item.id === id);
          return (
            <button
              key={id}
              type="button"
              className="flex w-full items-center justify-between gap-3 rounded-md border px-3 py-2 text-left text-sm hover:bg-muted"
              onClick={() => (custom ? setEditing({ template: custom, original: custom }) : setViewing(id))}
              data-testid={`compression-template-${id}`}
            >
              <span>
                {templateName(config, id, t)}
                {custom ? null : <span className="ml-2 text-xs text-muted-foreground">{t("compression.builtin")}</span>}
              </span>
              {config.templateId === id ? (
                <span className="rounded-full bg-secondary px-2 py-0.5 text-xs">{t("compression.default")}</span>
              ) : null}
            </button>
          );
        })}
        {config.customTemplates.length < config.maxCustomTemplates ? (
          <Button variant="outline" size="sm" data-testid="compression-template-add"
            onClick={() => setEditing({ template: { id: createId(), name: "", prompt: "" } })}>
            {t("compression.template_add")}
          </Button>
        ) : null}
      </section>

      {viewing ? (
        <Dialog open onOpenChange={(open) => { if (!open) setViewing(null); }}>
          <SettingsDialogContent className="sm:max-w-2xl">
            <DialogHeader>
              <DialogTitle>{templateName(config, viewing, t)}</DialogTitle>
            </DialogHeader>
            <pre className="max-h-96 overflow-auto whitespace-pre-wrap text-xs">
              {config.builtInTemplates.find((item) => item.id === viewing)?.prompt}
            </pre>
            <DialogFooter className="shrink-0 flex-row flex-wrap">
              {config.templateId !== viewing ? (
                <Button variant="outline" onClick={() => void apply({ templateId: viewing }).then(() => setViewing(null))}>
                  {t("compression.set_default")}
                </Button>
              ) : null}
              <Button onClick={() => {
                const prompt = config.builtInTemplates.find((item) => item.id === viewing)?.prompt ?? "";
                setViewing(null);
                setEditing({ template: { id: createId(), name: "", prompt } });
              }}>{t("compression.template_copy")}</Button>
            </DialogFooter>
          </SettingsDialogContent>
        </Dialog>
      ) : null}

      {editing ? (
        <TemplateEditor
          template={editing.template}
          original={editing.original}
          isDefault={config.templateId === editing.template.id}
          maxName={config.maxTemplateName}
          maxPrompt={config.maxTemplatePrompt}
          onChange={template => setEditing({ ...editing, template })}
          onSave={(saved, makeDefault) => {
            void updateTemplates((items, base) => {
              const current = items.find(item => item.id === saved.id);
              if (!editing.original) return current ? items.map(item => item === current ? saved : item) : [...items, saved];
              const merged = current && mergeTemplate(editing.original, saved, current);
              if (!merged) return templateChanged(base);
              return items.map(item => item === current ? merged : item);
            }, () => makeDefault ? saved.id : undefined)
              .then(ok => { if (ok) setEditing(current => current === editing ? null : current); });
          }}
          onDelete={() => {
            let index = -1;
            let removed: CompressionTemplate | undefined;
            let wasDefault = false;
            void updateTemplates((items, base) => {
              wasDefault = base.templateId === editing.template.id;
              index = items.findIndex(item => item.id === editing.template.id);
              removed = items[index];
              if (removed && (removed.name !== editing.original?.name || removed.prompt !== editing.original.prompt)) return templateChanged(base);
              return items.filter(item => item !== removed);
            }).then(next => {
              if (!next || !removed) return;
              setEditing(current => current === editing ? null : current);
              toast.success(wasDefault
                ? t("compression.template_deleted_default", { name: removed.name, value: templateName(next, next.templateId, t) })
                : t("compression.template_deleted", { name: removed.name }), { action: {
                label: t("common.undo"),
                onClick: () => void updateTemplates(items => {
                  if (items.some(item => item.id === removed!.id)) return items;
                  const restored = [...items];
                  restored.splice(index, 0, removed!);
                  return restored;
                }, base => wasDefault && base.templateId === next.templateId ? removed!.id : undefined),
              } });
            });
          }}
          onClose={() => setEditing(null)}
        />
      ) : null}
    </div>
  );
}

function PercentSlider({
  scale,
  label,
  hint,
  min,
  max,
  value,
  disabled,
  onDraft,
  onCommit,
  testId,
}: {
  scale?: number;
  label: string;
  hint?: string;
  min: number;
  max: number;
  value: number;
  disabled?: boolean;
  onDraft: (value: number) => void;
  onCommit: (value: number) => void;
  testId: string;
}) {
  return (
    <div className="space-y-2" data-testid={testId}>
      <SettingsInteger label={label} value={value} min={min} max={max} disabled={disabled} onCommit={onCommit} />
      <div className="relative flex h-5 items-center">
        {scale && <div className="absolute inset-x-0 h-1.5 rounded-full bg-muted" />}
        <Slider
        className={scale ? "[&_[data-slot=slider-track]]:bg-primary/20" : undefined}
        style={scale ? { marginInlineStart: `${min / scale * 100}%`, width: `${(max - min) / scale * 100}%` } : undefined}
        aria-label={label}
        min={min}
        max={max}
        step={1}
        disabled={disabled}
        value={[value]}
        onValueChange={(values) => onDraft(values[0] ?? value)}
        onValueCommit={(values) => onCommit(values[0] ?? value)}
      />
      </div>
      {hint ? <p className="text-xs text-muted-foreground">{hint}</p> : null}
    </div>
  );
}

function TemplateEditor({
  template,
  original,
  isDefault,
  maxName,
  maxPrompt,
  onChange,
  onSave,
  onDelete,
  onClose,
}: {
  template: CompressionTemplate;
  original?: CompressionTemplate;
  isDefault: boolean;
  maxName: number;
  maxPrompt: number;
  onChange: (template: CompressionTemplate) => void;
  onSave: (template: CompressionTemplate, makeDefault: boolean) => void;
  onDelete: () => void;
  onClose: () => void;
}) {
  const { t } = useTranslation("settings");
  const { name, prompt } = template;
  const valid = name.trim().length > 0 && name.trim().length <= maxName &&
    prompt.trim().length > 0 && prompt.trim().length <= maxPrompt;
  const saved = () => ({ ...template, name: name.trim(), prompt: prompt.trim() });
  const changed = !original || name.trim() !== original.name || prompt.trim() !== original.prompt;
  return (
    <Dialog open onOpenChange={(open) => { if (!open) onClose(); }}>
      <SettingsDialogContent className="sm:max-w-2xl">
        <DialogHeader>
          <DialogTitle className="truncate pr-7">{!original ? t("compression.template_add") : template.name}</DialogTitle>
        </DialogHeader>
        <div className="min-h-0 space-y-3 overflow-y-auto px-1">
          <Input aria-label={t("compression.template_name")} value={name} placeholder={t("compression.template_name")}
            onChange={(event) => onChange({ ...template, name: event.target.value })} data-testid="compression-template-name" />
          <TextLimit length={name.trim().length} limit={maxName} />
          <Textarea aria-label={t("compression.template_prompt")} value={prompt} rows={12} className="font-mono text-xs"
            placeholder={t("compression.template_prompt")}
            onChange={(event) => onChange({ ...template, prompt: event.target.value })} data-testid="compression-template-prompt" />
          <TextLimit length={prompt.trim().length} limit={maxPrompt} />
          <p className="text-xs text-muted-foreground">{t("compression.template_prompt_hint")}</p>
        </div>
        <DialogFooter className="shrink-0 flex-row flex-wrap gap-2">
          {original ? (
            <Button variant="ghost" className="text-destructive" onClick={onDelete}>{t("common.delete")}</Button>
          ) : null}
          {!isDefault ? (
            <Button variant="outline" disabled={!valid} onClick={() => onSave(saved(), true)}>
              {t(changed ? "compression.save_default" : "compression.set_default")}
            </Button>
          ) : null}
          <Button disabled={!valid} onClick={() => onSave(saved(), false)} data-testid="compression-template-save">
            {t("common.save")}
          </Button>
        </DialogFooter>
      </SettingsDialogContent>
    </Dialog>
  );
}
