import * as React from "react";
import { panelSession } from "~/hooks/use-panel-draft";
import { useQuery, useQueryClient } from "@tanstack/react-query";

export function useSettingsRead<T>(name: string, load: () => Promise<T>) {
  const client = useQueryClient();
  const session = panelSession();
  const query = useQuery({
    queryKey: ["settings", name, session],
    queryFn: load,
    retry: false,
    refetchOnWindowFocus: false,
  });
  const setConfig = React.useCallback((change: T | ((previous: T | undefined) => T | undefined)) => {
    if (session !== panelSession()) return;
    const queryKey = ["settings", name, session];
    void client.cancelQueries({ queryKey });
    client.setQueryData<T>(queryKey, change);
  }, [client, name, session]);
  const latest = () => client.getQueryData<T>(["settings", name, session]);
  return { latest, config: query.data, setConfig, error: query.error, retry: query.refetch };
}
