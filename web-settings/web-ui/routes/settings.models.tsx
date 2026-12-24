import { SettingsPending } from "~/components/settings-pending";
import * as React from "react";
import { useTranslation } from "react-i18next";
import { SettingsPageHeader } from "@overlay/components/settings/settings-ui";
import { ModelField } from "@overlay/components/settings/model-field";
import { useSettingsStore } from "~/stores";
import { saveModelSlot } from "~/components/input/cli-catalog";
import { hasCapability, isDesktopHost } from "~/lib/runtime-capabilities";

export default function SettingsModels() {
  const { t } = useTranslation("cli");
  const settings = useSettingsStore(s => s.settings);
  if (!settings) return <SettingsPending />;
  const isDesktop = isDesktopHost(settings);
  const canTranslate = hasCapability(settings, "translator");
  const translate = { modelId: settings.translateModeId, cliEffort: settings.translateCliEffort };
  return <div className="space-y-4">
    <SettingsPageHeader title={t("settings:nav.models")} />
    <div className="grid gap-4 sm:grid-cols-2">
      <ModelField label={t("chat")} choice={{ modelId: settings.chatModelId, cliEffort: settings.chatCliEffort }}
        onChange={choice => saveModelSlot("chat", choice)} />
      <ModelField label={t("fast")} choice={{ modelId: settings.fastModelId, cliEffort: settings.fastCliEffort }}
        onChange={choice => saveModelSlot("fast", choice)} />
      {canTranslate ? (
        <>
          <ModelField label={t("translate")} choice={translate} onChange={choice => saveModelSlot("translate", choice)} />
          <ModelField label={t("vision")} choice={{ modelId: settings.translateVisionModelId, cliEffort: settings.translateVisionCliEffort }}
            need="vision" inherited={translate} follow={t("useTranslate")} onChange={choice => saveModelSlot("translateVision", choice)} />
          <ModelField label={t("ocr")} choice={{ modelId: settings.ocrModelId, cliEffort: settings.ocrCliEffort }}
            need="vision" onChange={choice => saveModelSlot("ocr", choice)} />
        </>
      ) : null}
    </div>
    <section className="space-y-2 border-t pt-3">
      <ModelField label={t("title")} follow={t("titleRules")}
        choice={{ modelId: settings.titleModelId, cliEffort: settings.titleCliEffort }}
        onChange={choice => saveModelSlot("title", choice)} />
      {isDesktop ? (
        <p className="text-xs text-muted-foreground">
          {settings.titleModelId ? t("titleOverride") : t("page:conversations.desktop.title_auto_hint")}
        </p>
      ) : (
        <>
          <p className="text-xs text-muted-foreground">{settings.titleModelId ? t("titleOverride")
            : t(settings.enableDeepSeekTitle ? "deepSeekOn" : "deepSeekOff")}</p>
          {!settings.titleModelId && settings.enableDeepSeekTitle && <p className="text-xs text-muted-foreground">
            {t(settings.deepSeekTitleApiKeyConfigured ? "keyPresent" : "keyMissing")}
          </p>}
        </>
      )}
    </section>
  </div>;
}
