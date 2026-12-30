import { AppearanceIcon } from "~/components/appearance-icon";
import * as React from "react";
import { v4 as uuidv4 } from "uuid";

import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Folder, LoaderCircle, Lock, LockOpen, Settings2, Terminal } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Link } from "react-router";

import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import { usePickerPopover } from "~/hooks/use-picker-popover";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
import api, { ApiError } from "~/services/api";
import {
  assistantWorkspaceIds,
  commitConversationWorkspace,
  commitWorkspace,
  normalizeWorkspaceIds,
  targetWorkspaceIds,
  useConversationWorkspaceBinding,
  useWorkspaceBinding,
  workspaceTarget,
  type BindingFields,
} from "~/lib/workspace-binding";
import type { AssistantProfile, ConversationDto } from "~/types";
import { Button } from "~/components/ui/button";
import { Popover, PopoverContent, PopoverTitle, PopoverTrigger } from "~/components/ui/popover";
import { Switch } from "~/components/ui/switch";
import { WorkspaceCwdDialog } from "~/components/conversation-settings-menu";
import {
  isWorkspaceFilesReady,
  isWorkspaceSandbox,
  isWorkspaceTerminalSupported,
  remoteHostBadgeText,
  sandboxPresetKey,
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
  /** Called after locking an unsaved home-page conversation materializes a new ConversationDto. */
  onConversationCreated?: (conversation: ConversationDto) => void;
  /** Optional folder/title to preserve when materializing a new locked conversation from home page. */
  folderId?: string | null;
  initialTitle?: string | null;
}

/** Request body of `PUT /api/assistants/{id}/workspace`. */
export function assistantWorkspaceBody(
  workspaceIdsOrId: string | null | readonly string[],
  fields?: BindingFields,
) {
  if (workspaceIdsOrId !== null && typeof workspaceIdsOrId !== "string") {
    return { workspaceIds: [...workspaceIdsOrId], ...fields };
  }
  return { workspaceId: workspaceIdsOrId, ...fields };
}

export function WorkspaceTerminalButton({
  disabled = false,
  conversation = null,
}: {
  disabled?: boolean;
  conversation?: ConversationDto | null;
}) {
  const { t } = useTranslation("workspace");
  const { settings, currentAssistant: activeAssistant } = useCurrentAssistant();
  const currentAssistant = conversation
    ? settings?.assistants.find(item => item.id === conversation.assistantId)
    : activeAssistant;
  const effectiveTarget = React.useMemo(
    () => workspaceTarget(currentAssistant, conversation),
    [currentAssistant, conversation],
  );
  const boundIds = React.useMemo(
    () => (effectiveTarget ? targetWorkspaceIds(effectiveTarget) : assistantWorkspaceIds(currentAssistant)),
    [effectiveTarget, currentAssistant],
  );
  const { data: workspaces = [] } = useQuery({
    queryKey: workspaceQueryKeys.list,
    queryFn: () => workspaceApi.list(),
    enabled: boundIds.length > 0,
    staleTime: 30_000,
  });
  const readyWorkspaces = React.useMemo(
    () => boundIds
      .map(id => workspaces.find(ws => ws.id === id))
      .filter((ws): ws is Workspace => Boolean(ws && isWorkspaceTerminalSupported(ws))),
    [boundIds, workspaces],
  );
  if (readyWorkspaces.length === 0) return null;

  if (readyWorkspaces.length === 1) {
    const bound = readyWorkspaces[0];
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

  return (
    <Popover>
      <PopoverTrigger asChild>
        <Button
          type="button"
          variant="ghost"
          size="icon"
          className="size-8 shrink-0 rounded-full text-muted-foreground hover:text-foreground @sm/send:w-auto @sm/send:px-2"
          disabled={disabled}
          aria-label={t("detail.terminal")}
          title={`${readyWorkspaces[0].name} +${readyWorkspaces.length - 1} · ${t("detail.terminal")}`}
          data-testid="chat-workspace-terminal"
        >
          <AppearanceIcon slot="tool/square_terminal" fallback={Terminal} className="size-4" />
          <span className="hidden text-xs @sm/send:inline">{t("detail.terminal")}</span>
        </Button>
      </PopoverTrigger>
      <PopoverContent side="top" align="end" sideOffset={8} className="w-60 space-y-1 p-2">
        <PopoverTitle className="px-2 py-1 text-xs text-muted-foreground">{t("detail.terminal")}</PopoverTitle>
        {readyWorkspaces.map((ws, index) => (
          <Link
            key={ws.id}
            to={`/workspaces/${ws.id}?tab=terminal`}
            className="flex items-center justify-between gap-2 rounded-md px-2 py-1.5 text-sm hover:bg-muted"
          >
            <span className="min-w-0 flex-1 truncate">{ws.name}</span>
            {index === 0 ? (
              <span className="shrink-0 text-[11px] text-muted-foreground">{t("input:workspace.primary_badge")}</span>
            ) : null}
          </Link>
        ))}
      </PopoverContent>
    </Popover>
  );
}

/**
 * Chat-bar workspace switch, like the App's "+" panel row:
 * - Fixed lock button toggles per-chat workspace lock without closing or prompting;
 * - Local workspaces are single-select (radio), remote workspaces are multi-select (switch);
 * - When locked, edits only update this conversation; when unlocked, edits update assistant defaults.
 */
export function WorkspacePickerButton({
  disabled = false,
  className,
  conversation = null,
  labelClassName = "sm:inline",
  onConversationCreated,
  folderId = null,
  initialTitle = null,
}: WorkspacePickerButtonProps) {
  const { t } = useTranslation("input");
  const { settings, currentAssistant: activeAssistant } = useCurrentAssistant();
  const currentAssistant = conversation
    ? settings?.assistants.find(item => item.id === conversation.assistantId)
    : activeAssistant;
  const expectedWorkspace = React.useMemo(
    () => workspaceTarget(currentAssistant, conversation),
    [currentAssistant, conversation],
  );
  const [pendingCreatedId, setPendingCreatedId] = React.useState<string | null>(null);
  const pendingCreatedIdRef = React.useRef<string | null>(null);
  React.useEffect(() => {
    pendingCreatedIdRef.current = null;
    setPendingCreatedId(null);
  }, [conversation?.id, currentAssistant?.id]);

  const trackedConversationId = conversation?.id ?? pendingCreatedId;
  const convBinding = useConversationWorkspaceBinding(trackedConversationId);
  const binding = useWorkspaceBinding(currentAssistant?.id, trackedConversationId, expectedWorkspace?.locked);
  const queryClient = useQueryClient();
  const canUse = Boolean(settings && currentAssistant && !disabled);
  const { error, setError, popoverProps, setOpen } = usePickerPopover(canUse);
  const [cwdOpen, setCwdOpen] = React.useState(false);
  const [retryAction, setRetryAction] = React.useState<(() => void) | null>(null);

  const workspacesQuery = useQuery({
    queryKey: workspaceQueryKeys.list,
    queryFn: () => workspaceApi.list(),
    enabled: Boolean(currentAssistant),
    staleTime: 30_000,
    retry: false,
  });
  const workspaces: Workspace[] = workspacesQuery.data ?? [];
  const localWorkspaces = React.useMemo(() => workspaces.filter(item => !item.remoteEnabled), [workspaces]);
  const remoteWorkspaces = React.useMemo(() => workspaces.filter(item => item.remoteEnabled), [workspaces]);
  const workspacesById = React.useMemo(() => new Map(workspaces.map(item => [item.id, item])), [workspaces]);

  const effectiveLocked = convBinding?.locked ?? Boolean(expectedWorkspace?.locked);
  const effectiveCorrupted = !convBinding && Boolean(expectedWorkspace?.corrupted);
  const effectiveIds = React.useMemo(() => {
    if (binding) return binding.workspaceIds;
    if (expectedWorkspace) return targetWorkspaceIds(expectedWorkspace);
    return assistantWorkspaceIds(currentAssistant);
  }, [binding, expectedWorkspace, currentAssistant]);

  const boundId = effectiveIds[0] ?? null;
  const bound = boundId ? workspacesById.get(boundId) ?? null : null;
  const extraCount = Math.max(0, effectiveIds.length - 1);
  const selectedSet = React.useMemo(() => new Set(effectiveIds), [effectiveIds]);
  const selectedLocalId = React.useMemo(
    () => effectiveIds.find(id => {
      const ws = workspacesById.get(id);
      return ws != null && !ws.remoteEnabled;
    }) ?? null,
    [effectiveIds, workspacesById],
  );

  const location = (workspace: Workspace) =>
    isWorkspaceSandbox(workspace)
      ? t("workspace:sandbox.badge", { service: t(`workspace:sandbox.preset_${sandboxPresetKey(workspace)}`) })
      : (remoteHostBadgeText(workspace) ?? t("workspace:freehand.phone"));
  const freehand = bound && workspaceMode(bound) === "freehand";
  const baseLabel = bound
    ? (freehand ? `Freehand · ${location(bound)} · ${bound.name}` : bound.name)
    : undefined;
  const boundLabel = baseLabel
    ? (extraCount > 0 ? `${baseLabel} +${extraCount}` : baseLabel)
    : undefined;

  const updateConversation = React.useCallback(
    async (patch: Record<string, unknown>) => {
      if (!conversation) return;
      // Confirmation only: the stream projects metadata and messages from the live session.
      await api.put(`conversations/${conversation.id}`, patch, { retry: 0 });
    },
    [conversation],
  );

  const lastOp = React.useRef<Promise<unknown> | null>(null);

  const applyWorkspaces = React.useCallback((nextRawIds: string[]) => {
    const assistant = currentAssistant;
    if (!assistant) return;
    const normalized = normalizeWorkspaceIds(nextRawIds, workspaces);
    setError(null);
    setRetryAction(null);

    const activeConversationId = conversation?.id ?? pendingCreatedIdRef.current;
    if (effectiveLocked && activeConversationId && expectedWorkspace) {
      const op = commitConversationWorkspace({
        conversationId: activeConversationId,
        expected: expectedWorkspace,
        locked: true,
        ids: normalized,
        displayIds: normalized,
        expectedAssistantId: assistant.id,
      });
      lastOp.current = op;
      void op.then(() => {
        void queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.list });
      }, caught => {
        if (lastOp.current !== op) return;
        setError(caught instanceof ApiError && caught.errorCode === "WORKSPACE_CHANGED"
          ? t("workspace.changed")
          : extractErrorMessage(caught, t("workspace.update_failed")));
        setRetryAction(() => () => applyWorkspaces(normalized));
      });
      return;
    }

    const op = commitWorkspace(assistant, normalized, fields =>
      api.put<AssistantProfile>(
        `assistants/${assistant.id}/workspace`,
        assistantWorkspaceBody(normalized, fields),
        { retry: 0 },
      ));
    lastOp.current = op;
    void op.then(() => {
      void queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.list });
    }, caught => {
      if (lastOp.current !== op) return;
      setError(caught instanceof ApiError && caught.errorCode === "WORKSPACE_CHANGED"
        ? t("workspace.changed")
        : extractErrorMessage(caught, t("workspace.update_failed")));
      setRetryAction(() => () => applyWorkspaces(normalized));
    });
  }, [conversation, currentAssistant, effectiveLocked, expectedWorkspace, queryClient, setError, t, workspaces]);

  const toggleLock = React.useCallback(() => {
    const assistant = currentAssistant;
    if (!assistant || !expectedWorkspace) return;
    if (!conversation && pendingCreatedIdRef.current) return;
    const nextLocked = conversation ? !effectiveLocked : true;
    const targetConversationId = conversation?.id ?? uuidv4();
    if (!conversation) {
      pendingCreatedIdRef.current = targetConversationId;
      setPendingCreatedId(targetConversationId);
    }
    const displayIds = nextLocked
      ? (effectiveCorrupted ? [] : effectiveIds)
      : assistantWorkspaceIds(assistant);
    setError(null);
    setRetryAction(null);
    const op = commitConversationWorkspace({
      conversationId: targetConversationId,
      expected: expectedWorkspace,
      locked: nextLocked,
      ids: null,
      displayIds,
      expectedAssistantId: assistant.id,
      folderId: conversation ? undefined : folderId,
      initialTitle: conversation ? undefined : initialTitle,
    });
    lastOp.current = op;
    void op.then((createdOrUpdated) => {
      if (!conversation) {
        if (pendingCreatedIdRef.current === targetConversationId) {
          pendingCreatedIdRef.current = null;
          setPendingCreatedId(null);
        }
        onConversationCreated?.(createdOrUpdated);
      }
      void queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.list });
    }, caught => {
      if (!conversation && pendingCreatedIdRef.current === targetConversationId) {
        pendingCreatedIdRef.current = null;
        setPendingCreatedId(null);
      }
      if (lastOp.current !== op) return;
      setError(caught instanceof ApiError && caught.errorCode === "WORKSPACE_CHANGED"
        ? t("workspace.changed")
        : extractErrorMessage(caught, t("workspace.lock_save_failed")));
      setRetryAction(() => () => toggleLock());
    });
  }, [
    conversation,
    currentAssistant,
    effectiveCorrupted,
    effectiveIds,
    effectiveLocked,
    expectedWorkspace,
    folderId,
    initialTitle,
    onConversationCreated,
    queryClient,
    setError,
    t,
  ]);

  const selectLocal = (newLocalId: string | null) => {
    const withoutLocals = effectiveIds.filter(id => {
      const ws = workspacesById.get(id);
      return !ws || ws.remoteEnabled;
    });
    const next = newLocalId ? [newLocalId, ...withoutLocals] : withoutLocals;
    applyWorkspaces(next);
  };

  const toggleRemote = (remoteId: string, enabled: boolean) => {
    const next = enabled
      ? (selectedSet.has(remoteId) ? effectiveIds : [...effectiveIds, remoteId])
      : effectiveIds.filter(id => id !== remoteId);
    applyWorkspaces(next);
  };

  const scopeMutation = useMutation({
    networkMode: "always",
    mutationFn: (save: () => Promise<void>) => save(),
    onSuccess: () => setError(null),
    onError: (caught) => setError(caught instanceof ApiError && caught.code === 409
      ? t("workspace.cwd_changed")
      : extractErrorMessage(caught, t("workspace.update_failed"))),
  });

  const busy = Boolean(binding) || scopeMutation.isPending;
  const showCwd = Boolean(conversation && bound && isWorkspaceFilesReady(bound) && !effectiveCorrupted);
  const cwd = expectedWorkspace ? expectedWorkspace.workspaceCwd : conversation?.workspaceCwd;
  const hasRemotes = remoteWorkspaces.length > 0;
  const triggerTitle = boundLabel
    ? t("workspace.bound_to", { name: boundLabel })
    : effectiveLocked
      ? t("workspace.chat_unbound")
      : t("workspace.title");

  return (
    <>
      <Popover {...popoverProps}>
        <PopoverTrigger asChild>
          <Button
            type="button"
            aria-label={triggerTitle}
            title={triggerTitle}
            variant="ghost"
            size="sm"
            disabled={!canUse || scopeMutation.isPending}
            data-testid="workspace-picker"
            className={cn(
              "h-8 max-w-44 rounded-full px-2 text-muted-foreground hover:text-foreground",
              (bound || effectiveLocked) && "text-primary hover:bg-primary/10",
              freehand && "max-w-56",
              className,
            )}
          >
            {busy ? <LoaderCircle className="size-4 animate-spin" /> : <AppearanceIcon slot="tool/workspace" className="size-4" />}
            {effectiveLocked ? <Lock className="size-3 shrink-0" aria-hidden="true" /> : null}
            {boundLabel ? (
              <span className={cn("truncate text-xs", !freehand && ["hidden", labelClassName], freehand && "max-w-36")}>{boundLabel}</span>
            ) : effectiveLocked ? (
              <span className={cn("truncate text-xs", ["hidden", labelClassName])}>{t("workspace.chat_unbound")}</span>
            ) : (
              <span className="hidden text-xs @3xl/composer:inline">{t("workspace.title")}</span>
            )}
          </Button>
        </PopoverTrigger>
        <PopoverContent
          side="top"
          align="start"
          sideOffset={8}
          className="w-[min(92vw,21rem)] max-h-[var(--radix-popover-content-available-height)] space-y-3 overflow-y-auto p-4"
        >
          <div className="flex items-start justify-between gap-2">
            <div className="min-w-0 flex-1 space-y-1">
              <PopoverTitle className="text-sm">{t("workspace.title")}</PopoverTitle>
              <p className="text-xs text-muted-foreground">
                {effectiveLocked ? t("workspace.scope_locked") : t("workspace.scope_unlocked")}
              </p>
            </div>
            <div className="flex shrink-0 items-center gap-1">
              {hasRemotes && effectiveIds.length > 0 ? (
                <Button
                  type="button"
                  size="xs"
                  variant="ghost"
                  disabled={scopeMutation.isPending}
                  data-testid="workspace-picker-clear-all"
                  onClick={() => applyWorkspaces([])}
                >
                  {t("workspace.clear_all")}
                </Button>
              ) : null}
              <Button
                type="button"
                size="icon-xs"
                variant={effectiveLocked ? "secondary" : "ghost"}
                disabled={!expectedWorkspace || scopeMutation.isPending || (!conversation && Boolean(pendingCreatedId))}
                aria-label={effectiveLocked ? t("workspace.unlock_follow_assistant") : t("workspace.lock_this_chat")}
                title={effectiveLocked ? t("workspace.unlock_follow_assistant") : t("workspace.lock_this_chat")}
                aria-pressed={effectiveLocked}
                aria-busy={Boolean(convBinding)}
                data-testid="workspace-picker-lock"
                className={cn("shrink-0", effectiveLocked && "text-primary")}
                onClick={toggleLock}
              >
                {effectiveLocked ? <Lock className="size-3.5" /> : <LockOpen className="size-3.5" />}
              </Button>
            </div>
          </div>

          {effectiveCorrupted ? (
            <div role="alert" className="rounded-md bg-destructive/10 px-2.5 py-2 text-xs text-destructive">
              {t("workspace.lock_corrupted")}
            </div>
          ) : null}

          {freehand && bound ? (
            <div className="text-xs wrap-anywhere">
              <p className="font-medium">{baseLabel}</p>
              {bound.remoteEnabled ? <p>{t("workspace:freehand.ssh")}</p> : null}
            </div>
          ) : null}

          {error ? (
            <div className="space-y-1">
              <PickerErrorAlert error={error} />
              {retryAction ? (
                <Button type="button" size="xs" variant="outline" onClick={retryAction}>
                  {t("common:workbench.retry")}
                </Button>
              ) : null}
            </div>
          ) : null}

          <div className="max-h-60 space-y-2 overflow-y-auto" aria-label={t("workspace.title")}>
            {(localWorkspaces.length > 0 || !hasRemotes) ? (
              <div className="space-y-1" role="radiogroup" aria-label={t("workspace.section_local")}>
                {hasRemotes ? (
                  <p className="px-2 text-[11px] font-medium text-muted-foreground">{t("workspace.section_local")}</p>
                ) : null}
                <button
                  type="button"
                  role="radio"
                  aria-checked={selectedLocalId === null}
                  disabled={scopeMutation.isPending}
                  data-testid="workspace-option-local-none"
                  className={cn(
                    "flex w-full items-center gap-2 rounded-lg px-2 py-2 text-left text-sm transition hover:bg-muted disabled:opacity-60",
                    selectedLocalId === null && "bg-primary/5",
                  )}
                  onClick={() => selectLocal(null)}
                >
                  <span
                    className={cn(
                      "flex size-4 shrink-0 items-center justify-center rounded-full border",
                      selectedLocalId === null ? "border-primary" : "border-muted-foreground/50",
                    )}
                  >
                    {selectedLocalId === null ? <span className="size-2 rounded-full bg-primary" /> : null}
                  </span>
                  <span className="min-w-0 flex-1 wrap-anywhere">
                    {hasRemotes ? t("workspace.no_local") : t("workspace.none")}
                  </span>
                </button>
                {localWorkspaces.map((item) => {
                  const selected = selectedLocalId === item.id;
                  const isPrimary = boundId === item.id && effectiveIds.length > 1;
                  return (
                    <button
                      key={item.id}
                      type="button"
                      role="radio"
                      aria-checked={selected}
                      disabled={scopeMutation.isPending}
                      data-testid={`workspace-option-local-${item.id}`}
                      className={cn(
                        "flex w-full items-center gap-2 rounded-lg px-2 py-2 text-left text-sm transition hover:bg-muted disabled:opacity-60",
                        selected && "bg-primary/5",
                      )}
                      onClick={() => selectLocal(item.id)}
                    >
                      <span
                        className={cn(
                          "flex size-4 shrink-0 items-center justify-center rounded-full border",
                          selected ? "border-primary" : "border-muted-foreground/50",
                        )}
                      >
                        {selected ? <span className="size-2 rounded-full bg-primary" /> : null}
                      </span>
                      <span className="min-w-0 flex-1 wrap-anywhere">
                        <span className="flex items-center gap-1.5">
                          <span className="truncate">{item.name}</span>
                          {isPrimary ? (
                            <span className="shrink-0 rounded bg-primary/10 px-1 text-[10px] text-primary">
                              {t("workspace.primary_badge")}
                            </span>
                          ) : null}
                        </span>
                        <span className="block text-xs text-muted-foreground">
                          {workspaceMode(item) === "freehand" ? "Freehand · " : ""}
                          {location(item)}
                          {` · ${t(`workspace.status.${item.shellStatus}`)}`}
                        </span>
                      </span>
                    </button>
                  );
                })}
              </div>
            ) : null}

            {hasRemotes ? (
              <div className={cn("space-y-1", localWorkspaces.length > 0 && "border-t pt-2")}>
                <p className="px-2 text-[11px] font-medium text-muted-foreground">{t("workspace.section_remote")}</p>
                {remoteWorkspaces.map((item) => {
                  const checked = selectedSet.has(item.id);
                  const isPrimary = boundId === item.id && effectiveIds.length > 1;
                  return (
                    <div
                      key={item.id}
                      className={cn(
                        "flex w-full items-center gap-2 rounded-lg px-2 py-2 text-sm transition hover:bg-muted",
                        checked && "bg-primary/5",
                      )}
                      data-testid={`workspace-option-remote-${item.id}`}
                    >
                      <button
                        type="button"
                        className="min-w-0 flex-1 text-left"
                        disabled={scopeMutation.isPending}
                        onClick={() => toggleRemote(item.id, !checked)}
                      >
                        <span className="flex items-center gap-1.5">
                          <span className="truncate">{item.name}</span>
                          {isPrimary ? (
                            <span className="shrink-0 rounded bg-primary/10 px-1 text-[10px] text-primary">
                              {t("workspace.primary_badge")}
                            </span>
                          ) : null}
                        </span>
                        <span className="block text-xs text-muted-foreground">
                          {workspaceMode(item) === "freehand" ? "Freehand · " : ""}
                          {location(item)}
                        </span>
                      </button>
                      <Switch
                        size="sm"
                        checked={checked}
                        disabled={scopeMutation.isPending}
                        aria-label={item.name}
                        onCheckedChange={(nextChecked) => toggleRemote(item.id, nextChecked)}
                      />
                    </div>
                  );
                })}
              </div>
            ) : null}

            {workspacesQuery.isLoading ? (
              <div className="px-2 py-2 text-xs text-muted-foreground">{t("workspace.loading")}</div>
            ) : null}
            {workspacesQuery.isError ? (
              <div role="alert" className="p-2 text-xs">
                {t("workspace.load_failed")}
                <Button size="xs" variant="ghost" onClick={() => void workspacesQuery.refetch()}>
                  {t("common:workbench.retry")}
                </Button>
              </div>
            ) : null}
            {boundId != null && bound == null && workspacesQuery.isSuccess && !workspacesQuery.isFetching ? (
              <div className="px-2 py-2 text-xs text-destructive">{t("workspace.missing")}</div>
            ) : null}
          </div>

          {showCwd && conversation && bound ? (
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
          onSave={(nextCwd) => updateConversation({ workspaceCwd: nextCwd, expectedWorkspace })}
        />
      ) : null}
    </>
  );
}
