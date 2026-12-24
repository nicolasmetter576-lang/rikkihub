import { useSettingsRead } from "@overlay/hooks/use-settings-read";
import { useSettingsDraft, queueSetting } from "@overlay/hooks/use-settings-draft";
import { SettingsReadStatus } from "@overlay/components/settings/settings-ui";
import { ModelField } from "@overlay/components/settings/model-field";
import { chatChoice } from "~/lib/cli-models";
import * as React from "react";

import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import { extractErrorMessage } from "~/lib/error";
import { useSettingsStore } from "~/stores";
import { SettingsField, SettingsPageHeader, SettingsSelectField, TextLimit } from "@overlay/components/settings/settings-ui";
import {
  fetchPromptPolishConfig,
  updatePromptPolishConfig,
  type PromptPolishConfigPatch,
} from "@overlay/lib/prompt-polish";


/** 润色设置（与 App「设置 → 润色」同一份配置）：模型、对话上下文、润色提示词。 */
export default function SettingsPromptPolishPage() {
  const { t } = useTranslation("settings");
  const settings = useSettingsStore(s => s.settings);
  const { config, setConfig, error, retry } = useSettingsRead("prompt-polish", fetchPromptPolishConfig);
  const [promptDraft, setPromptDraft] = useSettingsDraft<string | undefined>("prompt-polish-prompt", undefined);

  const apply = React.useCallback(
    (patch: PromptPolishConfigPatch) =>
      queueSetting("prompt-polish", () => updatePromptPolishConfig(patch))
        .then(next => {
          setConfig(next);
          useSettingsStore.setState(state =>
            state.settings
              ? {
                  settings: {
                    ...state.settings,
                    promptPolish: {
                      ...state.settings.promptPolish,
                      enabled: next.enabled,
                      modelId: next.modelId,
                      cliEffort: next.cliEffort,
                      includeContext: next.includeContext,
                    },
                  },
                }
              : state,
          );
          return true;
        })
        .catch(error => { toast.error(extractErrorMessage(error, t("common.save_failed"))); return false; }),
    [t, setConfig],
  );

  if (!config) {
    return (
      <div className="space-y-6">
        <SettingsPageHeader title={t("prompt_polish.title")} />
        <SettingsReadStatus error={error} retry={retry} />
      </div>
    );
  }

  const savedPrompt = config.prompt ?? config.defaultPrompt;
  const promptValue = promptDraft ?? savedPrompt;
  const promptDirty = promptDraft !== undefined && promptDraft !== savedPrompt;
  const counts = Array.from(
    { length: config.maxContextMessages - config.minContextMessages + 1 },
    (_, i) => config.minContextMessages + i,
  );

  return (
    <div className="space-y-6">
      <SettingsPageHeader title={t("prompt_polish.title")} description={t("prompt_polish.description")} />
      <SettingsReadStatus error={error} retry={retry} stale />

      <section className="space-y-3 rounded-xl border p-3">
        <div className="flex items-center justify-between gap-4">
          <div>
            <label className="cursor-pointer text-sm" htmlFor="prompt-polish-enabled">{t("prompt_polish.enabled")}</label>
            <p className="text-xs text-muted-foreground">{t("prompt_polish.enabled_hint")}</p>
          </div>
          <Switch id="prompt-polish-enabled" aria-label={t("prompt_polish.enabled")} checked={config.enabled} data-testid="prompt-polish-enabled"
            onCheckedChange={enabled => void apply({ enabled })} />
        </div>
      </section>

      {config.enabled ? (
        <>
          <section className="space-y-3 rounded-xl border p-3">
        <h2 className="text-base font-semibold">{t("prompt_polish.model_section")}</h2>
        <ModelField label={t("prompt_polish.model")} choice={config} inherited={chatChoice(settings)}
          follow={t("prompt_polish.model_assistant")} onChange={choice => apply(choice)} />
        <p className={config.modelMissing ? "text-xs text-destructive" : "text-xs text-muted-foreground"}>
          {config.modelMissing ? t("prompt_polish.model_missing") : t("prompt_polish.model_hint")}
        </p>
      </section>

      <section className="space-y-3 rounded-xl border p-3">
        <h2 className="text-base font-semibold">{t("prompt_polish.context_section")}</h2>
        <div className="flex items-center justify-between gap-4">
          <div>
            <label className="cursor-pointer text-sm" htmlFor="prompt-polish-context">{t("prompt_polish.context")}</label>
            <p className="text-xs text-muted-foreground">{t("prompt_polish.context_hint")}</p>
          </div>
          <Switch id="prompt-polish-context" aria-label={t("prompt_polish.context")} checked={config.includeContext} data-testid="prompt-polish-context"
            onCheckedChange={includeContext => void apply({ includeContext })} />
        </div>
        {config.includeContext ? (
          <SettingsSelectField
            label={t("prompt_polish.context_count")}
            value={String(config.contextMessages)}
            onValueChange={value => void apply({ contextMessages: Number(value) })}
            options={counts.map(count => ({ value: String(count), label: t("prompt_polish.context_count_value", { count }) }))}
          />
        ) : null}
      </section>

      <section className="space-y-3 rounded-xl border p-3">
        <h2 className="text-base font-semibold">{t("prompt_polish.prompt")}</h2>
        <p className="text-xs text-muted-foreground">{t("prompt_polish.prompt_hint")}</p>
        <SettingsField label={t("prompt_polish.prompt")}>
          <Textarea value={promptValue} rows={12} data-testid="prompt-polish-prompt"
            onChange={event => setPromptDraft(event.target.value)} />
          <TextLimit length={promptValue.length} limit={config.maxPromptChars} />
          <div className="flex justify-end gap-2">
            {config.prompt ? (
              <Button variant="ghost" size="sm" onClick={() => void apply({ prompt: null }).then(ok => {
                if (ok) setPromptDraft(current => current === promptDraft ? undefined : current);
              })}>{t("prompt_polish.reset_prompt")}</Button>
            ) : null}
            <Button size="sm" disabled={!promptDirty || promptValue.length > config.maxPromptChars} data-testid="prompt-polish-save"
              onClick={() => void apply({ prompt: promptValue }).then(ok => { if (ok) setPromptDraft(current => current === promptDraft ? undefined : current); })}>
              {t("common.save")}
            </Button>
          </div>
        </SettingsField>
      </section>
        </>
      ) : null}
    </div>
  );
}
