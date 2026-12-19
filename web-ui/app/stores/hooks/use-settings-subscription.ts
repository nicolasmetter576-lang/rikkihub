import { useEffect } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { skillsQueryKey } from "@overlay/lib/skills";

import { EVENT_CONFIGURATION_RESULTS, EVENT_SETTINGS, subscribeToEvent } from "~/services/events";
import { useSettingsStore } from "~/stores/app-store";
import type { Settings } from "~/types";

/**
 * Hook to subscribe to settings updates on the shared events stream (call once in root).
 */
export function useSettingsSubscription() {
  const client = useQueryClient();
  const setSettings = useSettingsStore((state) => state.setSettings);

  useEffect(() => {
    return subscribeToEvent<Settings>(EVENT_SETTINGS, (data) => {
      setSettings(data);
    });
  }, [setSettings]);

  useEffect(() => subscribeToEvent(EVENT_CONFIGURATION_RESULTS, () => {
    void client.invalidateQueries({ queryKey: skillsQueryKey, exact: true });
  }), [client]);
}
