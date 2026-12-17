import * as React from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { ArrowUpRight, Check, LoaderCircle, RefreshCw } from "lucide-react";
import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import { Switch } from "~/components/ui/switch";
import { type CliChoices, fetchCliChoices, isCliControlForbiddenError, normalizeCliPermissionMode } from "~/lib/cli";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
import api, { ApiError } from "~/services/api";
import { useSettingsStore } from "~/stores";
import type { CliPermissionMode } from "~/types";

export function CliPicker({
  assistantId, conversationId, agentId, hasHistory, disabled, permissionMode, revision, onSelect,
}: {
  assistantId: string;
  conversationId?: string;
  agentId: string | null;
  hasHistory: boolean;
  disabled: boolean;
  permissionMode?: CliPermissionMode;
  revision?: number;
  onSelect: (agentId: string | null, choices: CliChoices) => Promise<void>;
}) {
  const { t } = useTranslation("page");
  const client = useQueryClient();
  const assistant = useSettingsStore(s => s.settings?.assistants.find(a => a.id === assistantId));
  const sharedId = useSettingsStore(s => s.settings?.sharedCliWorkspaceId);
  const host = assistant?.workspaceId ?? sharedId;
  const query = useQuery({
    queryKey: ["cli-choices", assistantId, conversationId, host, assistant?.defaultCliAgentId, agentId, hasHistory, permissionMode, revision],
    queryFn: ({ signal }) => fetchCliChoices(assistantId, conversationId, false, signal),
    gcTime: 0,
    retry: false,
  });
  const choices = query.data;
  const changed = choices && (
    (choices.effectiveAgentId ?? null) !== agentId || choices.hasHistory !== hasHistory ||
    normalizeCliPermissionMode(choices.permissionMode) !== normalizeCliPermissionMode(permissionMode)
  );
  React.useEffect(() => {
    if (!conversationId && changed) {
      void client.invalidateQueries({ queryKey: ["cli-choices-home", assistantId] });
    }
  }, [assistantId, changed, client, conversationId]);

  // The workspace shell may start slowly. Installation status never blocks a choice.
  const probe = useQuery({
    queryKey: ["cli-installation", assistantId, conversationId, host],
    queryFn: ({ signal }) => fetchCliChoices(assistantId, conversationId, true, signal),
    enabled: !!choices?.available && !changed,
    gcTime: 0,
    retry: false,
    refetchOnWindowFocus: false,
  });
  const update = useMutation({
    networkMode: "always",
    mutationFn: async (action: { choices: CliChoices } & ({ agentId: string | null } | { enabled: boolean })) => {
      if ("agentId" in action) return onSelect(action.agentId, action.choices);
      await api.post(`conversations/${conversationId}/cli/default`, {
        assistantId, agentId, enabled: action.enabled,
        expectedDefaultAgentId: action.choices.defaultAgentId ?? "",
        expectedRevision: action.choices.revision,
        expectedGeneration: action.choices.generation,
      }, { retry: 0 });
      await client.invalidateQueries({ queryKey: ["cli-choices", assistantId] });
    },
    onError: (error) => {
      if (error instanceof ApiError && error.code === 409) void query.refetch();
    },
  });
  const error = query.error ?? update.error;
  const locked = disabled || update.isPending || changed || query.isError || choices?.reason === "forbidden";
  const current = choices?.agents.find(agent => agent.id === agentId);
  const isDefault = agentId === choices?.defaultAgentId;
  const installed = new Map(probe.data?.agents.map(agent => [agent.id, agent.installed]));
  let notice = error ? extractErrorMessage(error, t("conversations.cli.control_failed")) : null;
  if (isCliControlForbiddenError(error) || choices?.reason === "forbidden") {
    notice = t("common:cli_control_forbidden");
  } else if (error instanceof ApiError && error.errorCode === "CONVERSATION_BUSY") {
    notice = t("conversations.cli.picker_busy");
  } else if (changed || (error instanceof ApiError && error.code === 409)) {
    notice = t("conversations.cli.picker_changed");
  }

  return (
    <div className="space-y-1.5 text-xs" data-testid="cli-picker">
      {notice && (
        <div role="alert" className="flex items-center gap-2 text-destructive">
          <span className="min-w-0 flex-1 wrap-anywhere">{notice}</span>
          <Button type="button" size="icon-xs" variant="ghost" aria-label={t("conversations.cli.reload")}
            disabled={query.isFetching || update.isPending}
            onClick={() => { update.reset(); void query.refetch(); }}>
            <RefreshCw className={cn(query.isFetching && "animate-spin")} />
          </Button>
        </div>
      )}
      {query.isPending && <p role="status">{t("conversations.cli.preview_loading")}</p>}
      {choices && <>
        {choices.reason === "remote" || choices.reason === "missing" ? (
          <p className="text-muted-foreground">{t(`conversations.cli.picker_${choices.reason}`)}</p>
        ) : agentId && !current && choices.reason !== "forbidden" ? (
          <p className="text-destructive">{t("conversations.cli.picker_removed")}</p>
        ) : null}
        {disabled && !update.isPending && !notice ? (
          <p className="text-muted-foreground">{t("conversations.cli.picker_busy")}</p>
        ) : hasHistory ? (
          <p className="text-muted-foreground">{t("conversations.cli.picker_new_chat")}</p>
        ) : !conversationId && choices.available ? (
          <p className="text-muted-foreground">{t("conversations.cli.picker_home")}</p>
        ) : null}
        <div role="group" aria-label={t("conversations.cli.picker_trigger")} className="max-h-52 overflow-y-auto">
          {[null, ...choices.agents].map(agent => {
            const id = agent?.id ?? null;
            const selected = id === agentId;
            const configure = selected && agent && !conversationId;
            const pending = update.isPending && "agentId" in update.variables && update.variables.agentId === id;
            const status = agent && installed.get(agent.id);
            return (
              <button
                key={id ?? "ordinary"}
                type="button"
                data-testid={`cli-choice-${id ?? "ordinary"}`}
                aria-pressed={selected}
                disabled={locked || (selected && !configure) || (!!agent && !choices.available)}
                className={cn(
                  "flex min-h-8 w-full items-center gap-1.5 rounded-md px-1.5 py-1 text-left hover:bg-muted focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-ring",
                  selected ? "bg-primary/10 text-primary" : "disabled:opacity-60",
                )}
                onClick={() => update.mutate({ agentId: id, choices })}
              >
                <span className="size-3.5 shrink-0">
                  {pending ? <LoaderCircle className="size-full animate-spin" /> : selected ? <Check className="size-full" />
                    : hasHistory ? <ArrowUpRight className="size-full" /> : null}
                </span>
                <span className="min-w-0 flex-1 wrap-anywhere text-sm">
                  {agent?.name ?? t("conversations.cli.picker_ordinary")}
                  {agent && !agent.builtIn && <span className="ml-1 text-xs text-muted-foreground">{t("conversations.cli.picker_custom")}</span>}
                </span>
                {agent && choices.available && (
                  <span className="shrink-0 text-right text-xs text-muted-foreground">
                    {configure && <span className="block font-medium text-primary">{t("conversations.cli.picker_create")}</span>}
                    {probe.isFetching ? t("conversations.cli.picker_checking")
                      : status == null ? t("conversations.cli.picker_unknown")
                      : status ? t("conversations.cli.picker_installed") : t("conversations.cli.picker_uninstalled")}
                  </span>
                )}
              </button>
            );
          })}
        </div>
        {choices.available && choices.shared && (!conversationId || !agentId) && (
          <p className="text-muted-foreground">{t("conversations.cli.picker_shared")}</p>
        )}
        {choices.available && probe.data?.agents.some(agent => agent.installed === false) && (
          <p className="text-muted-foreground">{t("conversations.cli.picker_install_hint")}</p>
        )}
        {conversationId && agentId && (current || isDefault) && (
          <label className="flex min-h-8 items-center justify-between gap-2 border-t pt-1.5">
            <span>
              {t("conversations.cli.picker_default")}
              {!isDefault && normalizeCliPermissionMode(permissionMode) === "AUTO" &&
                <span className="block text-destructive">{t("conversations.cli.picker_auto")}</span>}
            </span>
            <Switch checked={isDefault} disabled={locked || (!isDefault && !choices.available)}
              data-testid="cli-assistant-default" onCheckedChange={enabled => update.mutate({ enabled, choices })} />
          </label>
        )}
      </>}
    </div>
  );
}
