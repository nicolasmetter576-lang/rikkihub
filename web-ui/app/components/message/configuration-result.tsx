import * as React from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { ChevronDown, ChevronRight, LoaderCircle } from "lucide-react";
import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import { extractErrorMessage } from "~/lib/error";
import { hasLoadedCapability } from "~/lib/runtime-capabilities";
import api from "~/services/api";
import { useSettingsStore } from "~/stores";
import type { UIMessagePart } from "~/types";
import { EVENT_CONFIGURATION_RESULTS, subscribeToEvent } from "~/services/events";

interface Change {
  id: string;
  title: string;
  status: "running" | "applied" | "failed" | "undone" | "confirm_delete" | "kept" | "permission" | "unknown";
  reason: string;
  permissionTool?: string;
  waiting?: boolean;
  diff: { path: string; before?: string | null; after?: string | null; secret?: boolean }[];
}

export interface ConfigurationResult {
  conversationId: string;
  messageId: string;
  revision: number;
  items: Change[];
}

const resultsKey = (id: string | null) => ["configuration-results", id] as const;

export function useConfigurationResults(id: string | null) {
  const client = useQueryClient();
  const enabled = useSettingsStore((state) =>
    hasLoadedCapability(state.settings, "configurationResults"),
  );
  const { data } = useQuery({
    queryKey: resultsKey(id),
    queryFn: ({ signal }) => api.get<ConfigurationResult[]>(`conversations/${id}/configuration-results`, { signal }),
    enabled: enabled && !!id,
    gcTime: 0,
  });
  React.useEffect(() => {
    if (!id || !enabled) return;
    return subscribeToEvent(EVENT_CONFIGURATION_RESULTS, () => {
      const queryKey = resultsKey(id);
      void client.cancelQueries({ queryKey }).then(() => client.invalidateQueries({ queryKey }));
    });
  }, [client, enabled, id]);
  return React.useMemo(() => data && new Map(data.map((result) => [result.messageId, result])), [data]);
}

// Branches and imported copies can only show the tool's original summary.
export function RecordedConfiguration({ parts }: { parts: UIMessagePart[] }) {
  const { t } = useTranslation("message");
  const summaries = new Map<string, string>();
  for (const part of parts) {
    if (part.type !== "tool" || (part.toolName !== "creator_preview_change" && part.toolName !== "creator_propose_undo")) continue;
    for (const output of part.output) {
      if (output.type !== "text") continue;
      let parsed;
      try {
        parsed = JSON.parse(output.text);
      } catch {
        continue;
      }
      if (!Array.isArray(parsed?.items)) continue;
      for (const item of parsed.items) {
        if (typeof item?.proposalId !== "string" || typeof item.title !== "string" || typeof item.status !== "string") continue;
        summaries.set(item.proposalId, `${item.title} · ${t(`configuration.status.${item.status}`, { defaultValue: item.status })}`);
      }
    }
  }
  if (!summaries.size) return null;
  return <p className="select-text text-muted-foreground whitespace-pre-wrap wrap-anywhere">
    {t("configuration.recorded", { summary: Array.from(summaries.values()).join("\n") })}
  </p>;
}

type Action = { action: "undo" } | { action: "retry" | "cancel" | "delete" | "keep" | "allow" | "deny"; itemId: string };

export function ConfigurationChanges({ result }: { result: ConfigurationResult }) {
  const { t } = useTranslation("message");
  const client = useQueryClient();
  const [expanded, setExpanded] = React.useState<string | null>(null);
  const { conversationId, messageId, revision, items } = result;
  const queryKey = resultsKey(conversationId);
  const update = useMutation({
    networkMode: "always",
    mutationFn: (action: Action) => api.post<ConfigurationResult>(
      `conversations/${conversationId}/configuration-results`,
      { conversationId, messageId, revision, ...action },
      { retry: 0, timeout: 90_000 },
    ),
    onSuccess: (saved) => {
      client.setQueryData<ConfigurationResult[]>(queryKey, (current) => current?.map((row) =>
        row.messageId === messageId && row.revision <= saved.revision ? saved : row,
      ));
    },
    onSettled: () => { void client.invalidateQueries({ queryKey }); },
  });
  const applied: Change[] = [];
  const groups: Change[][] = [];
  for (const item of items) {
    if (item.status === "applied" || item.status === "kept") applied.push(item);
    else groups.push([item]);
  }
  if (applied.length) groups.unshift(applied);
  const undo = applied.length === 1 && items.length > 1
    ? t("configuration.undo_one", { title: applied[0].title })
    : applied.length > 1
      ? t("configuration.undo_many", { count: applied.length })
      : t("configuration.undo");
  return (
    <div className="min-w-0 text-sm" aria-live="polite" aria-busy={update.isPending}>
      {groups.map((group) => {
        const [item] = group;
        const open = expanded === item.id;
        const confirm = item.status === "confirm_delete";
        const permission = item.status === "permission";
        const waiting = item.status === "running" && item.waiting;
        const [decline, accept] = confirm ? [t("configuration.keep"), t("configuration.delete")]
          : item.permissionTool === "creator_read_object" ? [t("configuration.skip_read"), t("configuration.allow_read")]
          : item.permissionTool === "creator_test_provider" ? [t("configuration.skip_test"), t("configuration.test")]
          : [t("configuration.deny"), t("configuration.allow")];
        const reason = confirm || permission ? "" : group.length === 1
          ? item.reason
          : group.filter((change) => change.reason).map((change) => `${change.title} · ${change.reason}`).join("\n");
        const details = group.length > 1 || reason || item.diff.length > 0;
        const summary = group.length > 1
          ? t("configuration.applied_many", { count: group.length })
          : `${item.title} · ${t(`configuration.status.${item.status}`)}`;
        const label = <span className="min-w-0 wrap-anywhere">{summary}</span>;
        return (
          <div key={item.id}>
            <div className="flex flex-wrap items-center gap-x-2">
              {details ? (
                <button
                  type="button"
                  aria-expanded={open}
                  onClick={() => setExpanded(open ? null : item.id)}
                  className="flex min-h-9 min-w-0 flex-1 basis-36 items-center gap-1 text-left hover:underline"
                >
                  {open ? <ChevronDown className="size-4 shrink-0" /> : <ChevronRight className="size-4 shrink-0" />}
                  {label}
                </button>
              ) : label}
              {group === applied && (
                <Button type="button" variant="ghost" size="sm" disabled={update.isPending}
                  className="h-auto min-h-9 max-w-full whitespace-normal text-primary wrap-anywhere"
                  onClick={() => update.mutate({ action: "undo" })}>{undo}</Button>
              )}
              {(waiting || item.status === "failed") && (
                <Button type="button" size="sm" variant="ghost" disabled={update.isPending}
                  className="h-auto min-h-9 max-w-full whitespace-normal text-primary wrap-anywhere"
                  onClick={() => update.mutate({ action: waiting ? "cancel" : "retry", itemId: item.id })}>
                  {waiting ? t("page:companion.stop") : t("configuration.retry", { title: item.title })}
                </Button>
              )}
            </div>
            {(confirm || permission) && (
              <div className="flex flex-wrap items-center gap-x-2">
                <span className="min-w-0 flex-1 basis-48 select-text whitespace-pre-wrap wrap-anywhere">
                  {item.reason || (confirm && t("configuration.delete_warning", { title: item.title }))}
                </span>
                <div className="flex gap-1">
                  <Button size="sm" type="button" variant="outline" disabled={update.isPending}
                    onClick={() => update.mutate({ action: permission ? "deny" : "keep", itemId: item.id })}>
                    {decline}
                  </Button>
                  <Button size="sm" type="button" variant="outline" disabled={update.isPending}
                    className={permission ? "text-primary" : "text-destructive"}
                    onClick={() => update.mutate({ action: permission ? "allow" : "delete", itemId: item.id })}>
                    {accept}
                  </Button>
                </div>
              </div>
            )}
            {reason && (!open || group.length === 1) && (
              <p className={open ? "select-text whitespace-pre-wrap wrap-anywhere" : "line-clamp-2 text-muted-foreground wrap-anywhere"}>
                {reason}
              </p>
            )}
            {open && group.map((change) => (
              <div key={change.id} className="my-1 select-text whitespace-pre-wrap wrap-anywhere">
                {group.length > 1 && <>
                  <p className="font-medium">{change.title} · {t(`configuration.status.${change.status}`)}</p>
                  {change.reason && <p>{change.reason}</p>}
                </>}
                {change.diff.map((line, index) => (
                  <div key={index}>
                    <span className="text-muted-foreground">{line.path}</span>
                    <div>{line.secret ? t("configuration.hidden") : line.after ?? t("configuration.removed")}</div>
                  </div>
                ))}
              </div>
            ))}
          </div>
        );
      })}
      {update.isPending && <LoaderCircle className="size-4 animate-spin text-muted-foreground" />}
      {update.isError && <p role="alert" className="text-destructive wrap-anywhere">
        {extractErrorMessage(update.error, t("configuration.action_failed"))}
      </p>}
    </div>
  );
}
