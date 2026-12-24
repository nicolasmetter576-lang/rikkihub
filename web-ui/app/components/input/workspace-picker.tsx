import { AppearanceIcon } from "~/components/appearance-icon";
import * as React from "react";

import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Check, Folder, LoaderCircle, Settings2, Terminal } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Link } from "react-router";

import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import { usePickerPopover } from "~/hooks/use-picker-popover";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
import api, { ApiError } from "~/services/api";
import { commitWorkspace, useWorkspaceBinding, workspaceTarget, type BindingFields } from "~/lib/workspace-binding";
import type { AssistantProfile, ConversationDto } from "~/types";
import { Button } from "~/components/ui/button";
import { Popover, PopoverContent, PopoverTitle, PopoverTrigger } from "~/components/ui/popover";
import { Switch } from "~/components/ui/switch";
import { WorkspaceCwdDialog } from "~/components/conversation-settings-menu";
import {
  isWorkspaceFilesReady,
  isWorkspaceShellReady,
  remoteHostBadgeText,
  workspaceApi,
  workspaceMode,
  workspaceQueryKeys,
} from "@overlay/lib/workspace";
import type { Workspace } from "@overlay/types/workspace";

import { PickerErrorAlert } from "./picker-error-alert";

export interface WorkspacePickerButtonProps {
  disabled?: boolean;
  className?: string;
  conversation?: ConversationDto | null;
  /** Classes that reveal the bound workspace's name (hidden by default); viewport `sm:` unless overridden. */
  labelClassName?: string;
}

/** Request body of `PUT /api/assistants/{id}/workspace`. */
export function assistantWorkspaceBody(workspaceId: string | null, fields?: BindingFields) {
  return { workspaceId, ...fields };
}

export function WorkspaceTerminalButton({ disabled = false }: { disabled?: boolean }) {
  const { t } = useTranslation("workspace");
  const { currentAssistant } = useCurrentAssistant();
  const { data: workspaces = [] } = useQuery({
    queryKey: workspaceQueryKeys.list,
    queryFn: () => workspaceApi.list(),
    enabled: Boolean(currentAssistant?.workspaceId),
    staleTime: 30_000,
  });
  const bound = workspaces.find((workspace) => workspace.id === currentAssistant?.workspaceId);
  if (!bound || !isWorkspaceShellReady(bound)) return null;

  return (
    <Button
      asChild
      variant="ghost"
      size="icon"
      className="size-8 shrink-0 rounded-full text-muted-foreground hover:text-foreground @sm/send:w-auto @sm/send:px-2"
      disabled={disabled}
      aria-label={t("detail.terminal")}
      title={`${bound.name} · ${t("detail.terminal")}`}
      data-testid="chat-workspace-terminal"
    >
      <Link
        to={`/workspaces/${bound.id}?tab=terminal`}
        aria-disabled={disabled}
        tabIndex={disabled ? -1 : undefined}
        onClick={(event) => { if (disabled) event.preventDefault(); }}
      >
        <AppearanceIcon slot="tool/square_terminal" fallback={Terminal} className="size-4" />
        <span className="hidden text-xs @sm/send:inline">{t("detail.terminal")}</span>
      </Link>
    </Button>
  );
}

/**
 * Chat-bar workspace switch, like the App's "+" panel row: picks the workspace bound to
 * the current assistant (so every conversation of that assistant follows), and for an existing
 * conversation on a ready workspace its working directory and "only this folder" switch.
 */
export function WorkspacePickerButton({
  disabled = false,
  className,
  conversation = null,
  labelClassName = "sm:inline",
}: WorkspacePickerButtonProps) {
  const { t } = useTranslation("input");
  const { settings, currentAssistant: activeAssistant } = useCurrentAssistant();
  const currentAssistant = conversation
    ? settings?.assistants.find(item => item.id === conversation.assistantId) : activeAssistant;
  const binding = useWorkspaceBinding(currentAssistant?.id);
  const expectedWorkspace = React.useMemo(() => workspaceTarget(currentAssistant, conversation), [currentAssistant, conversation]);
  const queryClient = useQueryClient();
  const canUse = Boolean(settings && currentAssistant && !disabled);
  const { error, setError, popoverProps, setOpen } = usePickerPopover(canUse);
  const [cwdOpen, setCwdOpen] = React.useState(false);

  const workspacesQuery = useQuery({
    queryKey: workspaceQueryKeys.list,
    queryFn: () => workspaceApi.list(),
    enabled: Boolean(currentAssistant),
    staleTime: 30_000,
    retry: false,
  });
  const workspaces: Workspace[] = workspacesQuery.data ?? [];
  const boundId = currentAssistant?.workspaceId ?? null;
  const bound = workspaces.find((item) => item.id === boundId) ?? null;

  const location = (workspace: Workspace) => remoteHostBadgeText(workspace) ?? t("workspace:freehand.phone");
  const freehand = bound && workspaceMode(bound) === "freehand";
  const boundLabel = freehand ? `Freehand · ${location(bound)} · ${bound.name}` : bound?.name;

  const updateConversation = React.useCallback(
    async (patch: Record<string, unknown>) => {
      if (!conversation) return;
      // Confirmation only: the stream projects metadata and messages from the live session.
      await api.put(`conversations/${conversation.id}`, patch, { retry: 0 });
    },
    [conversation],
  );

  const lastBinding = React.useRef<Promise<AssistantProfile> | null>(null);
  const choose = (workspaceId: string | null) => {
    const assistant = currentAssistant!;
    const result = commitWorkspace(assistant, workspaceId, fields =>
      api.put<AssistantProfile>(
        `assistants/${assistant.id}/workspace`,
        assistantWorkspaceBody(workspaceId, fields),
        { retry: 0 },
      ));
    lastBinding.current = result;
    setError(null);
    void result.then(() => {
      void queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.list });
    }, caught => {
      if (lastBinding.current !== result) return;
      setError(caught instanceof ApiError && caught.errorCode === "WORKSPACE_CHANGED"
        ? t("workspace.changed") : extractErrorMessage(caught, t("workspace.update_failed")));
    });
  };

  const scopeMutation = useMutation({
    networkMode: "always",
    mutationFn: (save: () => Promise<void>) => save(),
    onSuccess: () => setError(null),
    onError: (caught) => setError(caught instanceof ApiError && caught.code === 409
      ? t("workspace.cwd_changed") : extractErrorMessage(caught, t("workspace.update_failed"))),
  });

  const busy = !!binding || scopeMutation.isPending;
  const showCwd = Boolean(conversation && bound && isWorkspaceFilesReady(bound));
  const cwd = expectedWorkspace ? expectedWorkspace.workspaceCwd : conversation?.workspaceCwd;

  return (
    <>
      <Popover {...popoverProps}>
        <PopoverTrigger asChild>
          <Button
            type="button"
            aria-label={boundLabel ? t("workspace.bound_to", { name: boundLabel }) : t("workspace.title")}
            title={boundLabel ? t("workspace.bound_to", { name: boundLabel }) : t("workspace.title")}
            variant="ghost"
            size="sm"
            disabled={!canUse || scopeMutation.isPending}
            data-testid="workspace-picker"
            className={cn(
              "h-8 max-w-40 rounded-full px-2 text-muted-foreground hover:text-foreground",
              bound && "text-primary hover:bg-primary/10",
              freehand && "max-w-52",
              className,
            )}
          >
            {busy ? <LoaderCircle className="size-4 animate-spin" /> : <AppearanceIcon slot="tool/workspace" className="size-4" />}
            {bound ? (
              <span className={cn("truncate text-xs", !freehand && ["hidden", labelClassName], freehand && "max-w-36")}>{boundLabel}</span>
            ) : <span className="hidden text-xs @3xl/composer:inline">{t("workspace.title")}</span>}
          </Button>
        </PopoverTrigger>
        <PopoverContent
          side="top"
          align="start"
          sideOffset={8}
          className="w-[min(92vw,20rem)] max-h-[var(--radix-popover-content-available-height)] space-y-3 overflow-y-auto p-4"
        >
          <PopoverTitle className="text-sm">{t("workspace.title")}</PopoverTitle>
          <p className="text-xs text-muted-foreground">{t("workspace.hint")}</p>
          {freehand && <div className="text-xs wrap-anywhere">
            <p className="font-medium">{boundLabel}</p>
            {bound.remoteEnabled && <p>{t("workspace:freehand.ssh")}</p>}
          </div>}
          <PickerErrorAlert error={error} />

          <div className="max-h-56 space-y-1 overflow-y-auto" role="listbox" aria-label={t("workspace.title")}>
            {[null, ...workspaces].map((item) => {
              const id = item?.id ?? null;
              const selected = id === boundId;
              const switching = binding?.workspaceId === id;
              return (
                <button
                  key={id ?? "none"}
                  type="button"
                  role="option"
                  aria-selected={selected}
                  disabled={scopeMutation.isPending || switching}
                  className={cn(
                    "flex w-full items-center gap-2 rounded-lg px-2 py-2 text-left text-sm transition hover:bg-muted disabled:opacity-60",
                    selected && "bg-primary/5",
                  )}
                  onClick={() => {
                    if (selected && !binding) return;
                    choose(id);
                  }}
                >
                  <span className="flex size-4 shrink-0 items-center justify-center">
                    {switching ? (
                      <LoaderCircle className="size-4 animate-spin" />
                    ) : selected ? (
                      <Check className="size-4 text-primary" />
                    ) : null}
                  </span>
                  <span className="min-w-0 flex-1 wrap-anywhere">
                    {item ? item.name : t("workspace.none")}
                    {item && <span className="block text-xs text-muted-foreground">
                      {workspaceMode(item) === "freehand" && "Freehand · "}
                      {location(item)}
                      {!item.remoteEnabled && ` · ${t(`workspace.status.${item.shellStatus}`)}`}
                    </span>}
                  </span>
                </button>
              );
            })}
            {workspacesQuery.isLoading ? (
              <div className="px-2 py-2 text-xs text-muted-foreground">{t("workspace.loading")}</div>
            ) : null}
            {workspacesQuery.isError && <div role="alert" className="p-2 text-xs">
              {t("workspace.load_failed")}
              <Button size="xs" variant="ghost" onClick={() => void workspacesQuery.refetch()}>{t("common:workbench.retry")}</Button>
            </div>}
            {boundId != null && bound == null && workspacesQuery.isSuccess && !workspacesQuery.isFetching ? (
              <div className="px-2 py-2 text-xs text-destructive">{t("workspace.missing")}</div>
            ) : null}
          </div>

          {showCwd && conversation ? (
            <div className="space-y-2 border-t pt-3" data-testid="workspace-cwd">
              <button
                type="button"
                className="flex w-full items-center gap-2 rounded-lg px-2 py-1.5 text-left text-sm hover:bg-muted disabled:opacity-60"
                disabled={busy}
                onClick={() => {
                  setOpen(false);
                  setCwdOpen(true);
                }}
              >
                <Folder className="size-4 shrink-0" />
                <span className="min-w-0 flex-1 truncate font-mono text-xs">
                  {cwd ?? "/workspace"}
                </span>
              </button>
              <label className="flex items-center justify-between gap-2 px-2 text-sm">
                <span className={cn(!cwd && "text-muted-foreground")}>
                  {t("workspace.scoped")}
                </span>
                <Switch
                  size="sm"
                  checked={expectedWorkspace?.workspaceCwdScoped ?? conversation.workspaceCwdScoped !== false}
                  disabled={busy}
                  onCheckedChange={checked => scopeMutation.mutate(() =>
                    updateConversation({ workspaceCwdScoped: checked, expectedWorkspace }))}
                />
              </label>
              <p className="px-2 text-[11px] text-muted-foreground">{t("workspace.scoped_hint")}</p>
            </div>
          ) : null}

          <div className="flex items-center justify-between gap-2 border-t pt-3 text-xs">
            <Link to="/workspaces" className="text-muted-foreground hover:text-foreground" onClick={() => setOpen(false)}>
              {t("workspace.manage")}
            </Link>
            {bound ? (
              <Link
                to={`/workspaces/${bound.id}`}
                className="inline-flex items-center gap-1 text-muted-foreground hover:text-foreground"
                onClick={() => setOpen(false)}
              >
                <Settings2 className="size-3.5" />
                {t("workspace.open_settings")}
              </Link>
            ) : null}
          </div>
        </PopoverContent>
      </Popover>

      {cwdOpen && showCwd && conversation && bound ? (
        <WorkspaceCwdDialog
          open={cwdOpen}
          workspaceId={bound.id}
          currentCwd={cwd}
          onOpenChange={setCwdOpen}
          onSave={(cwd) => updateConversation({ workspaceCwd: cwd, expectedWorkspace })}
        />
      ) : null}
    </>
  );
}
