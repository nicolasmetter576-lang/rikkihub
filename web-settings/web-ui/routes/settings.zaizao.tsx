import { useSettingsRead } from "@overlay/hooks/use-settings-read";
import { useSettingsDraft, queueSetting } from "@overlay/hooks/use-settings-draft";
import { reportSettingsError, SettingsReadStatus } from "@overlay/components/settings/settings-ui";
import { ModelField } from "@overlay/components/settings/model-field";
import { chatChoice } from "~/lib/cli-models";
import * as React from "react";

import { X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Link } from "react-router";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
import { useSettingsStore } from "~/stores";
import { SettingsField, SettingsPageHeader, SettingsSegmented, SettingsSelectField, TextLimit } from "@overlay/components/settings/settings-ui";
import {
  fetchZaizaoConfig,
  forgetZaizaoRequirement,
  updateZaizaoConfig,
  ZAIZAO_REASONING_LEVELS,
  ZAIZAO_TYPES,
  type ZaizaoConfig,
  type ZaizaoConfigPatch,
  type ZaizaoType,
} from "@overlay/lib/zaizao";


/**
 * 再造设置（与 App「设置 → 再造」同一份配置）：模型与推理参数、是否发送后文、默认类型、三个类型的提示词、
 * 最近用过的要求；文件类型与推敲共用。
 */
export default function SettingsZaizaoPage() {
  const { t } = useTranslation("settings");
  const settings = useSettingsStore(s => s.settings);
  const { config, setConfig, error, retry } = useSettingsRead("zaizao", fetchZaizaoConfig);
  const [promptDrafts, setPromptDrafts] = useSettingsDraft<Partial<Record<ZaizaoType, string>>>("zaizao-prompts", {});

  // Recent requirements also change from the editor (each sent round): follow the live settings.
  const liveRecent = settings?.zaizao?.recentRequirements;
  React.useEffect(() => {
    if (liveRecent) setConfig(current => current ? { ...current, recentRequirements: liveRecent } : current);
  }, [liveRecent]);

  const apply = React.useCallback(
    (patch: ZaizaoConfigPatch) =>
      queueSetting("zaizao", () => updateZaizaoConfig(patch))
        .then(next => { setConfig(next); return true; })
        .catch(error => { toast.error(extractErrorMessage(error, t("common.save_failed"))); return false; }),
    [t, setConfig],
  );

  if (!config) {
    return (
      <div className="space-y-6">
        <SettingsPageHeader title={t("zaizao.title")} />
        <SettingsReadStatus error={error} retry={retry} />
      </div>
    );
  }

  return (
    <div className="space-y-6">
      <SettingsPageHeader title={t("zaizao.title")} description={t("zaizao.description")} />
      <SettingsReadStatus error={error} retry={retry} stale />

      <section className="space-y-3 rounded-xl border p-3">
        <h2 className="text-base font-semibold">{t("zaizao.model_section")}</h2>
        <ModelField label={t("zaizao.model")} choice={config} inherited={chatChoice(settings)}
          follow={t("zaizao.model_assistant")} onChange={choice => apply(choice)}>
          <SettingsSelectField
            label={t("zaizao.reasoning")}
            value={config.reasoningLevel}
            onValueChange={value => void apply({ reasoningLevel: value as ZaizaoConfig["reasoningLevel"] })}
            options={ZAIZAO_REASONING_LEVELS.map(level => ({ value: level, label: t(`reasoning.${level}`) }))}
          />
          <div className="grid gap-x-6 gap-y-3 lg:grid-cols-2 xl:grid-cols-3">
            <NumberField label={t("zaizao.temperature")} value={config.temperature} min={0} max={2} step={0.1} testId="zaizao-temperature"
              valid={value => value >= 0 && value <= 2} onCommit={temperature => apply({ temperature })} />
            <NumberField label={t("zaizao.top_p")} value={config.topP} min={0} max={1} step={0.05} testId="zaizao-top-p"
              valid={value => value > 0 && value <= 1} onCommit={topP => apply({ topP })} />
            <NumberField label={t("zaizao.max_tokens")} value={config.maxTokens} min={1} step={1} testId="zaizao-max-tokens"
              valid={value => Number.isInteger(value) && value > 0} onCommit={maxTokens => apply({ maxTokens })} />
          </div>
          <p className="text-xs text-muted-foreground">{t("zaizao.params_hint")}</p>
        </ModelField>
        <p className={config.modelMissing ? "text-xs text-destructive" : "text-xs text-muted-foreground"}>
          {config.modelMissing ? t("zaizao.model_missing") : t("zaizao.model_hint")}
        </p>
      </section>

      <section className="space-y-3 rounded-xl border p-3">
        <h2 className="text-base font-semibold">{t("zaizao.context_section")}</h2>
        <div className="flex items-center justify-between gap-4">
          <div>
            <label htmlFor="zaizao-after" className="cursor-pointer text-sm">{t("zaizao.include_after")}</label>
            <p className="text-xs text-muted-foreground">{t("zaizao.include_after_hint")}</p>
          </div>
          <Switch id="zaizao-after" aria-label={t("zaizao.include_after")} checked={config.includeAfter} data-testid="zaizao-include-after-default"
            onCheckedChange={includeAfter => void apply({ includeAfter })} />
        </div>
      </section>

      <section className="space-y-3 rounded-xl border p-3">
        <h2 className="text-base font-semibold">{t("zaizao.types_section")}</h2>
        <div className="flex flex-wrap items-center gap-3">
          <span className="text-sm">{t("zaizao.default_type")}</span>
          <SettingsSegmented
            value={config.defaultType}
            onChange={defaultType => void apply({ defaultType })}
            options={ZAIZAO_TYPES.map(type => ({ value: type, label: t(`zaizao.types.${type}`) }))}
          />
        </div>
        <ul className="space-y-1 text-xs text-muted-foreground">
          {ZAIZAO_TYPES.map(type => <li key={type}>{t("zaizao.type_line", { type: t(`zaizao.types.${type}`), hint: t(`zaizao.type_hints.${type}`) })}</li>)}
        </ul>
        <p className="text-xs text-muted-foreground">{t("zaizao.prompts_hint")}</p>
        {ZAIZAO_TYPES.map(type => {
          const saved = config.prompts[type] ?? config.defaultPrompts[type] ?? "";
          const value = promptDrafts[type] ?? saved;
          const dirty = promptDrafts[type] !== undefined && promptDrafts[type] !== saved;
          return (
            <SettingsField key={type} label={t("zaizao.prompt", { type: t(`zaizao.types.${type}`) })}>
              <Textarea value={value} rows={5} data-testid={`zaizao-prompt-${type}`}
                onChange={event => setPromptDrafts(drafts => ({ ...drafts, [type]: event.target.value }))} />
              <TextLimit length={value.length} limit={config.maxPromptChars} />
              <div className="flex justify-end gap-2">
                {config.prompts[type] ? (
                  <Button variant="ghost" size="sm" onClick={() => void apply({ prompts: { [type]: null } }).then(ok => {
                    if (ok) setPromptDrafts(drafts => drafts[type] === promptDrafts[type] ? { ...drafts, [type]: undefined } : drafts);
                  })}>{t("zaizao.reset_prompt")}</Button>
                ) : null}
                <Button size="sm" disabled={!dirty || value.length > config.maxPromptChars} data-testid={`zaizao-prompt-save-${type}`}
                  onClick={() => void apply({ prompts: { [type]: value } }).then(ok => {
                    if (ok) setPromptDrafts(drafts => drafts[type] === promptDrafts[type] ? { ...drafts, [type]: undefined } : drafts);
                  })}>{t("common.save")}</Button>
              </div>
            </SettingsField>
          );
        })}
      </section>

      <section className="space-y-3 rounded-xl border p-3">
        <h2 className="text-base font-semibold">{t("zaizao.recent_section")}</h2>
        {config.recentRequirements.length === 0 ? (
          <p className="text-sm text-muted-foreground">{t("zaizao.recent_empty")}</p>
        ) : (
          <ul className="divide-y overflow-hidden rounded-xl border" data-testid="zaizao-recent-list">
            {config.recentRequirements.map(text => (
              <li key={text} className="flex items-center gap-2 px-3 py-1.5 text-sm">
                <span className="min-w-0 flex-1 truncate" title={text}>{text}</span>
                <Button variant="ghost" size="icon" className="size-7" aria-label={t("zaizao.recent_remove")}
                  onClick={() => void forgetZaizaoRequirement(text).then(setConfig)
                    .catch(reason => reportSettingsError(reason, t("common.delete_failed")))}>
                  <X className="size-3.5" />
                </Button>
              </li>
            ))}
          </ul>
        )}
        {config.recentRequirements.length > 0 ? (
          <Button variant="outline" size="sm" onClick={() => void apply({ recentRequirements: [] })}>{t("zaizao.recent_clear")}</Button>
        ) : null}
      </section>

      <section className="space-y-2 rounded-xl border p-3">
        <h2 className="text-base font-semibold">{t("zaizao.files_section")}</h2>
        <p className="text-sm text-muted-foreground">
          {t("zaizao.files_hint", { list: config.extensions.map(ext => `.${ext}`).join(" ") })}
        </p>
        <Link to="/settings/tuiqiao" className="text-sm text-primary hover:underline">{t("zaizao.files_link")}</Link>
      </section>
    </div>
  );
}

/** A number saved on blur / Enter; empty clears it (model default), an invalid value is not saved. */
function NumberField({ label, value, min, max, step, valid, onCommit, testId }: {
  label: string;
  value: number | null;
  min?: number;
  max?: number;
  step?: number;
  valid: (value: number) => boolean;
  onCommit: (value: number | null) => Promise<boolean>;
  testId: string;
}) {
  const { t } = useTranslation("settings");
  const [draft, setText] = useSettingsDraft<string | undefined>(testId, undefined);
  const text = draft ?? (value === null ? "" : String(value));
  const parsed = text.trim() === "" ? null : Number(text);
  const invalid = parsed !== null && (!Number.isFinite(parsed) || !valid(parsed));
  const errorId = React.useId();
  const commit = () => {
    if (invalid || draft === undefined) return;
    if (parsed === value) setText(undefined);
    else void onCommit(parsed).then(ok => {
      if (ok) setText(current => current === draft ? undefined : current);
    });
  };
  return (
    <div className="flex flex-col gap-1">
      <label className="flex flex-wrap items-center justify-between gap-x-3 gap-y-1.5">
        <span className="min-w-0 flex-[1_1_9rem] text-sm font-medium">{label}</span>
        <Input inputMode="decimal" value={text} min={min} max={max} step={step} aria-invalid={invalid}
          aria-describedby={invalid ? errorId : undefined}
          className={cn("h-8 w-24 shrink-0 text-right tabular-nums", invalid && "border-destructive")} data-testid={testId}
          onChange={event => setText(event.target.value)} onBlur={commit}
          onKeyDown={event => { if (event.key === "Enter" && !event.nativeEvent.isComposing) event.currentTarget.blur(); }} />
      </label>
      {invalid && <p id={errorId} role="alert" className="text-xs text-destructive">{t("common.invalid_range", { label })}</p>}
    </div>
  );
}
