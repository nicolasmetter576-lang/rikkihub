import { panelSession } from "~/hooks/use-panel-draft";
import { queueSetting } from "@overlay/hooks/use-settings-draft";
import { SettingsPending } from "~/components/settings-pending";
import * as React from "react";

import { ArrowLeft } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Link } from "react-router";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import api from "~/services/api";
import { useSettingsStore } from "~/stores";
import { reportSettingsError } from "@overlay/components/settings/settings-ui";
import { SettingsInteger } from "@overlay/components/settings/settings-ui";
import { Hint, SwitchField } from "@overlay/components/tavern/tavern-ui";
import { useAutosaved } from "@overlay/hooks/use-autosaved";
import type { WorldInfoSettings } from "@overlay/types/tavern";

/** What the App shows when the server has not sent the block yet (the engine defaults). */
const DEFAULTS: WorldInfoSettings = {
  world_info_depth: 2,
  world_info_min_activations: 0,
  world_info_min_activations_depth_max: 0,
  world_info_budget: 25,
  world_info_include_names: true,
  world_info_recursive: false,
  world_info_overflow_alert: false,
  world_info_case_sensitive: false,
  world_info_match_whole_words: false,
  world_info_use_group_scoring: false,
  world_info_character_strategy: 1,
  world_info_budget_cap: 0,
  world_info_max_recursion_steps: 0,
};

/** Global world info settings: how far back to scan, the budget, recursion and the matching defaults entries fall back to. */
export default function SettingsWorldInfoPage() {
  const settings = useSettingsStore(state => state.settings);
  if (!settings) return <SettingsPending />;
  return <WorldInfoEditor remote={settings.tavern?.worldInfo ?? DEFAULTS} />;
}

function WorldInfoEditor({ remote }: { remote: WorldInfoSettings }) {
  const { t } = useTranslation("tavern");
  const { value, change } = useAutosaved<WorldInfoSettings>(
    remote,
    (patch) => queueSetting("world-info", () => api.put<WorldInfoSettings>("tavern/world-info", patch)),
    (error) => reportSettingsError(error, t("common.saveFailed")),
  );
  const set = (patch: Partial<WorldInfoSettings>) => change((current) => ({ ...current, ...patch }));

  const updateSnapshot = (source: WorldInfoSettings | undefined, saved: WorldInfoSettings) => {
    useSettingsStore.setState(state => {
      const settings = state.settings;
      if (!settings?.tavern || settings.tavern.worldInfo !== source) return state;
      return { settings: { ...settings, tavern: { ...settings.tavern, worldInfo: saved } } };
    });
  };

  const intField = (key: keyof WorldInfoSettings, label: string, hint: string, min = 0, max?: number) => (
    <div className="flex flex-col gap-1.5">
      <SettingsInteger label={label} value={value[key] as number} min={min} max={max} onCommit={(next) => set({ [key]: next })} />
      <Hint>{hint}</Hint>
    </div>
  );

  return (
    <div className="space-y-6">
      <div className="space-y-1">
        <Button variant="ghost" size="sm" asChild>
          <Link to="/settings/extensions?tab=lorebook">
            <ArrowLeft className="size-4" />
            {t("worldinfo.backToBooks")}
          </Link>
        </Button>
        <h2 className="text-lg font-semibold">{t("worldinfo.globalSettings")}</h2>
        <p className="text-sm text-muted-foreground">{t("worldinfo.globalSettingsDesc")}</p>
      </div>

      <div className="flex max-w-xl flex-col gap-3">
        {intField("world_info_depth", t("worldinfo.setScanDepth"), t("worldinfo.setScanDepthHint"), 0, 1000)}
        {intField("world_info_budget", t("worldinfo.setBudget"), t("worldinfo.setBudgetHint"), 1, 100)}
        {intField("world_info_budget_cap", t("worldinfo.setBudgetCap"), t("worldinfo.setBudgetCapHint"))}
        {intField("world_info_min_activations", t("worldinfo.setMinActivations"), t("worldinfo.setMinActivationsHint"))}
        {intField("world_info_min_activations_depth_max", t("worldinfo.setMinActivationsDepth"), t("worldinfo.setMinActivationsDepthHint"))}
        {intField("world_info_max_recursion_steps", t("worldinfo.setMaxRecursion"), t("worldinfo.setMaxRecursionHint"))}
        <SwitchField
          title={t("worldinfo.setRecursive")}
          description={t("worldinfo.setRecursiveDesc")}
          checked={value.world_info_recursive}
          onCheckedChange={(on) => set({ world_info_recursive: on })}
        />
        <SwitchField
          title={t("worldinfo.setIncludeNames")}
          description={t("worldinfo.setIncludeNamesDesc")}
          checked={value.world_info_include_names}
          onCheckedChange={(on) => set({ world_info_include_names: on })}
        />
        <SwitchField
          title={t("worldinfo.caseSensitive")}
          description={t("worldinfo.setDefaultDesc")}
          checked={value.world_info_case_sensitive}
          onCheckedChange={(on) => set({ world_info_case_sensitive: on })}
        />
        <SwitchField
          title={t("worldinfo.setWholeWords")}
          description={t("worldinfo.setDefaultDesc")}
          checked={value.world_info_match_whole_words}
          onCheckedChange={(on) => set({ world_info_match_whole_words: on })}
        />
        <SwitchField
          title={t("worldinfo.setGroupScoring")}
          description={t("worldinfo.setGroupScoringDesc")}
          checked={value.world_info_use_group_scoring}
          onCheckedChange={(on) => set({ world_info_use_group_scoring: on })}
        />
        <div>
          <Button
            type="button"
            variant="outline"
            onClick={async () => {
              try {
                const session = panelSession();
                const { previous, current } = await queueSetting("world-info", () =>
                  api.delete<{ previous?: WorldInfoSettings; current?: WorldInfoSettings }>(
                    "tavern/world-info?returnPrevious=true", { retry: 0 },
                  ));
                if (session !== panelSession()) return;
                if (current) updateSnapshot(remote, current);
                toast.success(t("worldinfo.setResetDone"), { action: previous && {
                  label: t("settings:common.undo"),
                  onClick: async () => {
                    if (session !== panelSession()) return;
                    try {
                      const source = useSettingsStore.getState().settings?.tavern?.worldInfo;
                      const saved = await queueSetting("world-info", () =>
                        api.post<WorldInfoSettings>("tavern/world-info/undo-reset", previous, { retry: 0 }));
                      if (session === panelSession()) updateSnapshot(source, saved);
                    } catch (error) {
                      reportSettingsError(error, t("common.saveFailed"));
                    }
                  },
                } });
              } catch (error) {
                reportSettingsError(error, t("common.saveFailed"));
              }
            }}
          >
            {t("worldinfo.setReset")}
          </Button>
        </div>
      </div>
    </div>
  );
}
