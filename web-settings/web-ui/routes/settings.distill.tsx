import * as React from "react";
import { Link } from "react-router";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";

import { SettingsPending } from "~/components/settings-pending";
import { Button } from "~/components/ui/button";
import { isDistillAvailable } from "~/lib/runtime-capabilities";
import { useChatInputStore, useSettingsStore } from "~/stores";
import { DistillTemplateSettings } from "@overlay/components/distill/template-settings";
import { SettingsPageHeader } from "@overlay/components/settings/settings-ui";
import { distillApi } from "@overlay/lib/distill";
import { DISTILL_QUERY_KEYS } from "@overlay/lib/distill-state";
import type { DistillConfig, DistillTemplate } from "@overlay/lib/distill-types";

const NO_TEMPLATES: DistillTemplate[] = [];

export default function SettingsDistillPage() {
  const { t } = useTranslation("distill");
  const chatPath = useChatInputStore((state) => state.chatPath);
  const settings = useSettingsStore((state) => state.settings);
  const settingsStatus = useSettingsStore((state) => state.settingsStatus);
  const canDistill = isDistillAvailable(settings);
  const queryClient = useQueryClient();

  const configQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.config(),
    queryFn: ({ signal }) => distillApi.getConfig({ signal }),
    enabled: canDistill,
    retry: false,
  });

  const templatesQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.templates(),
    queryFn: ({ signal }) => distillApi.listTemplates({ signal }),
    enabled: canDistill,
    retry: false,
  });

  const handleConfigUpdated = React.useCallback(
    (next: DistillConfig) => {
      queryClient.setQueryData(DISTILL_QUERY_KEYS.config(), next);
    },
    [queryClient],
  );

  const handleTemplatesChanged = React.useCallback(async () => {
    await queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.templates() });
  }, [queryClient]);

  // Strict capability guard: never issue /api/distill/* requests on legacy Android or Linux desktop hosts.
  if (!settings && settingsStatus !== "ready") {
    return (
      <div className="space-y-6">
        <SettingsPageHeader title={t("settings.title")} />
        <SettingsPending />
      </div>
    );
  }

  if (!canDistill) {
    return (
      <div className="space-y-4">
        <SettingsPageHeader title={t("settings.title")} description={t("nav.unavailableDesc")} />
        <Button asChild variant="outline" size="sm">
          <Link to={chatPath}>{t("nav.backToChat")}</Link>
        </Button>
      </div>
    );
  }

  const config = configQuery.data ?? null;
  const templates = templatesQuery.data ?? NO_TEMPLATES;
  const error = configQuery.error ?? templatesQuery.error;
  const loading = configQuery.isLoading || templatesQuery.isLoading;
  const retry = () => {
    void configQuery.refetch();
    void templatesQuery.refetch();
  };

  return (
    <DistillTemplateSettings
      config={config}
      templates={templates}
      loading={loading}
      error={error}
      onRetry={retry}
      onConfigUpdated={handleConfigUpdated}
      onTemplatesChanged={handleTemplatesChanged}
    />
  );
}
