import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import { Skeleton } from "~/components/ui/skeleton";
import { isDesktopHost } from "~/lib/runtime-capabilities";
import { retrySettings } from "~/services/events";
import { useSettingsStore } from "~/stores";

export function SettingsSyncNotice() {
  const { t } = useTranslation();
  const status = useSettingsStore((state) => state.settingsStatus);
  const isDesktop = useSettingsStore((state) => isDesktopHost(state.settings));
  if (status !== "interrupted" && status !== "retrying") return null;

  return (
    <div className="flex flex-wrap items-center gap-2 text-sm">
      <span role="status">
        {isDesktop
          ? t("page:conversations.desktop.disconnected_retrying")
          : t(status === "retrying" ? "web_navigation.settings_retrying" : "web_navigation.settings_interrupted")}
      </span>
      <Button type="button" size="sm" variant="outline" disabled={status === "retrying"} onClick={retrySettings}>
        {t("web_navigation.retry")}
      </Button>
    </div>
  );
}

export function SettingsPending() {
  const { t } = useTranslation();
  const status = useSettingsStore((state) => state.settingsStatus);
  if (status === "ready") {
    return <p className="text-sm text-muted-foreground">{t("settings:common.not_found")}</p>;
  }

  return (
    <div className="space-y-4" data-settings-pending="">
      {status === "loading" ? (
        <p role="status" className="text-sm text-muted-foreground">{t("web_navigation.settings_loading")}</p>
      ) : <SettingsSyncNotice />}
      <div aria-hidden="true" className="max-w-xl space-y-3">
        <Skeleton className="h-5 w-1/3 motion-reduce:animate-none" />
        <Skeleton className="h-9 motion-reduce:animate-none" />
        <Skeleton className="h-9 motion-reduce:animate-none" />
      </div>
    </div>
  );
}
