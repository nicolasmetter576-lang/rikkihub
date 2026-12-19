import { useTranslation } from "react-i18next";

import { useSettingsStore } from "~/stores";
import { ModelField } from "@overlay/components/settings/model-field";
import { saveModelSlot } from "~/components/input/cli-catalog";
import { chatChoice } from "~/lib/cli-models";
import { GlobalMemoryPanel } from "@overlay/components/settings/assistant-memory-panel";
import { SettingsPageHeader } from "@overlay/components/settings/settings-ui";

export default function SettingsGlobalMemoryPage() {
  const { t } = useTranslation("settings");
  const settings = useSettingsStore(s => s.settings);
  return (
    <div className="space-y-4">
      <SettingsPageHeader
        title={t("assistants.memory.global_title")}
        description={t("assistants.memory.global_page_description")}
      />
      <ModelField label={t("cli:memory")} choice={settings?.memoryDream ?? {}} inherited={chatChoice(settings)}
        follow={t("tuiqiao.model_assistant")} onChange={choice => saveModelSlot("memoryDream", choice)} />
      <GlobalMemoryPanel />
    </div>
  );
}
