import * as React from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { ArrowUpRight, Check, LoaderCircle, RefreshCw } from "lucide-react";
import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import { Switch } from "~/components/ui/switch";
import { remoteHostBadgeText, workspaceApi, workspaceQueryKeys } from "@overlay/lib/workspace";
import { type CliChoices, cliExpectations, fetchCliChoices, normalizeCliPermissionMode, selectsFreehand } from "~/lib/cli";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
import api, { ApiError } from "~/services/api";
import { useSettingsStore } from "~/stores";
import type { CliPermissionMode } from "~/types";

export function CliPicker({
  assistantId, conversationId, agentId, hasHistory, disabled, permissionMode, revision, freehand, onSelect, onConflict,
}: {
  assistantId: string;
  conversationId?: string;
  agentId: string | null;
  hasHistory: boolean;
  freehand: boolean;
  onConflict: () => void;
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
    queryKey: ["cli-choices", assistantId, conversationId, host, assistant?.defaultCliAgentId, agentId, hasHistory, permissionMode, revision, freehand],
    queryFn: ({ signal }) => fetchCliChoices(assistantId, conversationId, false, signal),
    gcTime: 0,
    retry: false,
  });
  const choices = query.data;
  const effectiveWorkspaceId = choices
    ? (choices.workspaceId ?? null)
    : (conversationId ? null : (assistant?.workspaceId ?? null));
  const workspace = useQuery({
    queryKey: workspaceQueryKeys.list,
    queryFn: () => workspaceApi.list(),
    enabled: !!effectiveWorkspaceId,
    staleTime: 30_000,
    select: items => items.find(item => item.id === effectiveWorkspaceId),
  }).data;
  const changed = choices && (
    (choices.effectiveAgentId ?? null) !== agentId || choices.hasHistory !== hasHistory ||
    !!choices.effectiveFreehand !== freehand ||
    normalizeCliPermissionMode(choices.permissionMode) !== normalizeCliPermissionMode(permissionMode)
  );
  React.useEffect(() => {
    if (changed) onConflict();
  }, [changed, onConflict]);

  // The workspace shell may start slowly. Installation status never blocks a choice.
  const probe = useQuery({
    queryKey: ["cli-installation", assistantId, conversationId, host, choices?.runtimeGeneration],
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
        expectedDefaultFreehand: action.choices.defaultFreehand ?? false,
        ...cliExpectations(action.choices),
      }, { retry: 0 });
      await Promise.all([
        client.invalidateQueries({ queryKey: ["cli-choices", assistantId] }),
        client.invalidateQueries({ queryKey: ["cli-choices-home", assistantId] }),
      ]);
    },
    onError: (error) => {
      if (error instanceof ApiError && error.code === 409) {
        if (error.errorCode === "CLI_CHANGED") onConflict();
        else void query.refetch();
      }
    },
  });
  const error = query.error ?? update.error;
  const locked = disabled || update.isPending || changed || query.isError;
  const current = choices?.agents.find(agent => agent.id === agentId);
  const isDefault = freehand ? !!choices?.defaultFreehand : agentId === choices?.defaultAgentId;
  const location = workspace && workspace.id === choices?.workspaceId ? workspace : null;
  const inFreehand = choices?.workspaceMode === "freehand";
  const remote = choices?.reason === "remote";
  const identity = choices?.currentIdentityLabel;
  const sameAgy = agentId === "builtin:agy" && !!choices && selectsFreehand(choices, agentId);
  const switchAgy = sameAgy && (!freehand || !!choices.canOpenFreehandNewChat);
  const reason = choices?.unavailableReason;
  const workspaceMoved = reason === "当前工作区不能继续使用这次 Antigravity 配置。";
  let unavailable: string | null = null;
  if (remote && (inFreehand || freehand)) unavailable = t("conversations.cli.freehand_remote");
  else if (choices?.shared && reason) unavailable = t("conversations.cli.freehand_unbound");
  else if ((inFreehand || freehand) && reason) {
    if (workspaceMoved) unavailable = t("conversations.cli.freehand_moved");
    else if (reason === "工作区的命令工具已禁用。") unavailable = t("conversations.cli.freehand_disabled");
    else unavailable = reason;
  }
  const installed = new Map(probe.data?.agents.map(agent => [agent.id, agent.installed]));
  let notice = error ? extractErrorMessage(error, t("conversations.cli.control_failed")) : null;
  if (error instanceof ApiError && error.errorCode === "CONVERSATION_BUSY") {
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
        {(inFreehand || freehand) && !choices.shared && choices.reason !== "locked_empty" && (
          <p className="font-medium wrap-anywhere">
            {location && `${location.name} · `}
            {inFreehand && "Freehand · "}
            {remote ? (location && remoteHostBadgeText(location)) || "SSH" : t("common:chat_core.workspace_freehand_phone")}
          </p>
        )}
        {agentId === "builtin:agy" && identity && (
          <p className="font-medium text-primary">{t("conversations.cli.current_identity", {
            identity: t(`conversations.cli.identity.${identity}`),
          })}</p>
        )}
        {unavailable && <p role="status" className="wrap-anywhere">{unavailable}</p>}
        {choices.reason === "locked_empty" ? (
          <p className="text-muted-foreground">{t("input:workspace.cli_locked_empty")}</p>
        ) : choices.reason === "missing" || (remote && !unavailable) ? (
          <p className="text-muted-foreground">{t(`conversations.cli.picker_${choices.reason}`)}</p>
        ) : agentId && !current ? (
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
            const agy = id === "builtin:agy";
            const offerFreehand = agy && inFreehand;
            const selected = id === agentId && !(agy && switchAgy);
            const blocked = offerFreehand && !!unavailable && !(choices.canOpenFreehandNewChat && workspaceMoved);
            const configure = selected && agent && !conversationId;
            const pending = update.isPending && "agentId" in update.variables && update.variables.agentId === id;
            const status = agent && installed.get(agent.id);
            return (
              <button
                key={id ?? "ordinary"}
                type="button"
                data-testid={`cli-choice-${id ?? "ordinary"}`}
                aria-pressed={selected}
                disabled={locked || blocked || (selected && !configure) || (!!agent && !choices.available)}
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
                  {offerFreehand ? "Antigravity" : agent?.name ?? t("conversations.cli.picker_ordinary")}
                  {offerFreehand && !remote && <span className="block text-xs text-muted-foreground">{t("context.freehand.managed")}</span>}
                  {inFreehand && !agent && <span className="block text-xs text-muted-foreground">{t("conversations.cli.ordinary_hint")}</span>}
                  {agent && !agent.builtIn && <span className="ml-1 text-xs text-muted-foreground">{t("conversations.cli.picker_custom")}</span>}
                </span>
                {agy && switchAgy ? (
                  <span className="max-w-[45%] text-right text-xs font-medium text-primary">
                    {status === false && <span className="block text-muted-foreground">{t("conversations.cli.picker_uninstalled")}</span>}
                    {t(hasHistory ? "conversations.cli.freehand_new" : "conversations.cli.freehand_switch")}
                  </span>
                ) : agent && choices.available && (
                  <span className="max-w-[40%] text-right text-xs text-muted-foreground">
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
              {t(freehand ? "conversations.cli.freehand_default" : "conversations.cli.picker_default")}
              <span className="block text-muted-foreground">{t("conversations.cli.default_scope")}</span>
              {!isDefault && normalizeCliPermissionMode(permissionMode) === "AUTO" &&
                <span className="block text-destructive">{t(freehand ? "conversations.cli.freehand_default_auto" : "conversations.cli.picker_auto")}</span>}
            </span>
            <Switch checked={isDefault} disabled={locked || (freehand && !!unavailable) || (!isDefault && !choices.available)}
              data-testid="cli-assistant-default" onCheckedChange={enabled => update.mutate({ enabled, choices })} />
          </label>
        )}
      </>}
    </div>
  );
}
