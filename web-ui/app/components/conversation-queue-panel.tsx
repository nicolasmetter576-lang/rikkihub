import { v4 as uuidv4 } from "uuid";
import * as React from "react";

import { ChevronDown, ChevronUp, ListTodo, Pencil, Play, RefreshCw, Unlock, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import { continueWorkspaceKey, WorkspaceDestination } from "~/components/workspace-send";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { Textarea } from "~/components/ui/textarea";
import { panelSession, setPanelDraft, usePanelDraft } from "~/hooks/use-panel-draft";
import { cn } from "~/lib/utils";
import { cancelWaitingSend } from "~/lib/workspace-send";
import { useChatInputStore } from "~/stores";
import { draftWrite } from "~/stores/app-store";
import { collectLocalAttachmentUrls } from "@overlay/lib/draft-attachments";
import { useAttachmentDraftLeases } from "@overlay/hooks/use-attachment-draft-leases";
import api, { ApiError } from "~/services/api";
import type { MessageQueueDto, QueuedMessageDto, UIMessagePart, WorkspaceTarget } from "~/types";

type BeginEditQueueResponse = MessageQueueDto & {
  acquiredEditToken?: string | null;
};

export interface PendingQueueRelease {
  messageId: string;
  editToken: string | null;
  status: "editing" | "unconfirmed";
  updatedAt: number;
}

export function queueLockDraftKey(conversationId: string): string {
  return `queue-edit-locks/${conversationId}`;
}

function updatePendingQueueLocks(
  conversationId: string,
  expectedSession: number,
  updater: (current: Record<string, PendingQueueRelease>) => Record<string, PendingQueueRelease>,
) {
  setPanelDraft<Record<string, PendingQueueRelease>>(
    queueLockDraftKey(conversationId),
    (previous) => {
      const next = updater(previous ?? {});
      return Object.keys(next).length > 0 ? next : undefined;
    },
    { persist: true, expectedSession },
  );
}

function getQueuedMessagePreview(
  message: QueuedMessageDto,
  t: (key: string, options?: Record<string, unknown>) => string,
): string {
  const parts = message.parts
    .map((part): string | null => {
      switch (part.type) {
        case "text":
          return part.text.trim().length > 0 ? part.text : null;
        case "image":
          return t("queue_panel.attachment_image");
        case "video":
          return t("queue_panel.attachment_video");
        case "audio":
          return t("queue_panel.attachment_audio");
        case "document":
          return part.fileName.trim().length > 0
            ? part.fileName
            : t("queue_panel.attachment_document");
        default:
          return null;
      }
    })
    .filter((value): value is string => Boolean(value));

  return parts.join(" ");
}

function buildEditedQueueParts(
  originalParts: UIMessagePart[],
  editedText: string,
): UIMessagePart[] {
  const trimmed = editedText.trim();
  const hasTextPart = originalParts.some((part) => part.type === "text");
  const nonTextParts = originalParts.filter((part) => part.type !== "text");

  if (!hasTextPart) {
    return trimmed.length > 0 ? [{ type: "text", text: trimmed }, ...nonTextParts] : nonTextParts;
  }

  // Keep the text slot in place: replace text parts with a single edited text
  // part at the position of the last text part (mirrors ChatInputState.getContents).
  const merged: UIMessagePart[] = [];
  let textInserted = false;
  for (let index = 0; index < originalParts.length; index += 1) {
    const part = originalParts[index];
    if (part.type !== "text") {
      merged.push(part);
      continue;
    }

    const isLastTextPart = !originalParts.slice(index + 1).some((later) => later.type === "text");
    if (isLastTextPart) {
      textInserted = true;
      if (trimmed.length > 0) {
        merged.push({ type: "text", text: trimmed });
      }
    }
  }
  if (!textInserted && trimmed.length > 0) {
    merged.unshift({ type: "text", text: trimmed });
  }
  return merged;
}

interface QueueEditDialogProps {
  draftKey?: string;
  conversationId: string;
  message: QueuedMessageDto;
  editToken?: string | null;
  onQueueRunUpdated?: (operationId: string, newRunId: string) => void;
  onClose: () => void;
}

function QueueEditDialog({
  draftKey,
  conversationId,
  message,
  editToken,
  onQueueRunUpdated,
  onClose,
}: QueueEditDialogProps) {
  const { t } = useTranslation("page");
  const initialText = React.useMemo(
    () =>
      message.parts
        .filter((part): part is Extract<UIMessagePart, { type: "text" }> => part.type === "text")
        .map((part) => part.text)
        .join("\n"),
    [message],
  );
  const [text, setText] = React.useState(initialText);
  const [saving, setSaving] = React.useState(false);
  const [error, setError] = React.useState<string | null>(null);
  const unlockedRef = React.useRef(false);
  const [recoveryId] = React.useState(() => uuidv4());
  const owner = React.useRef(draftKey);
  const retainedNotice = React.useRef(t("queue_panel.retained"));
  const latest = React.useRef(initialText);
  const saved = React.useRef(initialText);
  const mounted = React.useRef(false);
  const tokenRef = React.useRef<string | null>(editToken ?? null);
  tokenRef.current = editToken ?? null;

  // 编辑排队消息草稿：消息本体尚在队列（未发送），其附件同样需要续租保护。
  // 覆盖 message.parts 全量（既有图片/音视频/文档）；将来若加附件增删 UI，
  // 收集入参随 parts 更新即可。
  const queuedAttachmentUrls = React.useMemo(
    () => collectLocalAttachmentUrls(message.parts),
    [message.parts],
  );
  useAttachmentDraftLeases(queuedAttachmentUrls);

  const unlock = React.useCallback(
    async (parts: UIMessagePart[] | null, token?: string | null) => {
      if (unlockedRef.current) return;
      unlockedRef.current = true;
      try {
        const payload = token ? { parts, editToken: token } : { parts };
        const response = await api.post<MessageQueueDto | undefined>(
          `conversations/${conversationId}/queue/${message.id}/finish-edit`,
          payload,
        );
        if (parts !== null) {
          const updatedRunId =
            response?.updatedRunId ??
            response?.messages?.find((item) => item.id === message.id)?.runId;
          if (typeof updatedRunId === "string" && updatedRunId.length > 0) {
            return updatedRunId;
          }
        }
        return true;
      } catch (unlockError) {
        // Allow a later save attempt or the unmount fallback to retry the unlock.
        unlockedRef.current = false;
        toast.error(
          unlockError instanceof Error ? unlockError.message : t("queue_panel.update_failed"),
        );
        return false;
      }
    },
    [conversationId, message.id, t],
  );
  const unlockRef = React.useRef(unlock);
  unlockRef.current = unlock;

  React.useEffect(() => {
    mounted.current = true;
    const originSession = panelSession();
    return () => {
      mounted.current = false;
      if (owner.current && latest.current !== saved.current && latest.current.trim()) {
        useChatInputStore.getState().keepPrevious(owner.current, recoveryId, {
          text: latest.current, parts: message.parts.filter(part => part.type !== "text"),
        }, "queueEdit");
        toast.info(retainedNotice.current);
      }
      queueMicrotask(() => {
        if (!mounted.current) {
          if (unlockedRef.current) return;
          const activeToken = tokenRef.current;
          updatePendingQueueLocks(conversationId, originSession, (current) => ({
            ...current,
            [message.id]: {
              messageId: message.id,
              editToken: activeToken,
              status: "unconfirmed",
              updatedAt: Date.now(),
            },
          }));
          void unlockRef.current(null, activeToken).then((ok) => {
            if (ok) {
              updatePendingQueueLocks(conversationId, originSession, (current) => {
                if (!(message.id in current)) return current;
                const next = { ...current };
                delete next[message.id];
                return next;
              });
            }
          });
        }
      });
    };
  }, [conversationId, message, recoveryId]);

  const handleSave = React.useCallback(() => {
    if (saving) return;
    const parts = buildEditedQueueParts(message.parts, text);
    if (parts.length === 0) {
      setError(t("queue_panel.edit_empty"));
      return;
    }
    setSaving(true);
    setError(null);
    const activeToken = tokenRef.current;
    const originSession = panelSession();
    void unlock(parts, activeToken).then((result) => {
      setSaving(false);
      if (result) {
        if (typeof result === "string") {
          onQueueRunUpdated?.(message.operationId ?? message.id, result);
        }
        saved.current = text;
        updatePendingQueueLocks(conversationId, originSession, (current) => {
          if (!(message.id in current)) return current;
          const next = { ...current };
          delete next[message.id];
          return next;
        });
        if (mounted.current) onClose();
        else if (latest.current === text) useChatInputStore.getState().clearDraft("previous:" + recoveryId);
      } else if (!mounted.current) {
        updatePendingQueueLocks(conversationId, originSession, (current) => ({
          ...current,
          [message.id]: {
            messageId: message.id,
            editToken: activeToken,
            status: "unconfirmed",
            updatedAt: Date.now(),
          },
        }));
        void unlockRef.current(null, activeToken).then((released) => {
          if (released) {
            updatePendingQueueLocks(conversationId, originSession, (current) => {
              if (!(message.id in current)) return current;
              const next = { ...current };
              delete next[message.id];
              return next;
            });
          }
        });
      } else {
        // The item may have stayed locked server-side; keep the dialog open so
        // the user can retry or explicitly cancel.
        setError(t("queue_panel.update_failed"));
      }
    });
  }, [conversationId, message.id, message.parts, onClose, recoveryId, saving, t, text, unlock]);

  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) onClose();
      }}
    >
      <DialogContent className="max-w-lg">
        <DialogHeader>
          <DialogTitle>{t("queue_panel.edit_title")}</DialogTitle>
          <DialogDescription>{t("queue_panel.edit_hint")}</DialogDescription>
        </DialogHeader>
        <Textarea
          value={text}
          onChange={(event) => {
            latest.current = event.target.value;
            setText(event.target.value);
          }}
          className="max-h-[50vh] min-h-32 resize-none"
          autoFocus
        />
        {error ? <p className="text-xs text-destructive">{error}</p> : null}
        <DialogFooter>
          <Button type="button" variant="outline" onClick={onClose} disabled={saving}>
            {t("queue_panel.edit_cancel")}
          </Button>
          <Button
            type="button"
            onClick={handleSave}
            disabled={saving || buildEditedQueueParts(message.parts, text).length === 0}
          >
            {saving ? t("queue_panel.edit_saving") : t("queue_panel.edit_save")}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

export function SendWait({ conversationId, wait, disabled, onCancel }: {
  conversationId: string;
  wait: NonNullable<MessageQueueDto["wait"]>;
  disabled?: boolean;
  onCancel?: () => void;
}) {
  const { t } = useTranslation("page");
  const [busy, setBusy] = React.useState(false);
  const [failure, setFailure] = React.useState<string>();
  const { reason, operationId, runId } = wait;
  const cancel = async () => {
    if (!operationId || !runId) return;
    setBusy(true);
    setFailure(undefined);
    try {
      if (!await cancelWaitingSend(conversationId, operationId, runId)) {
        setFailure(t("input:workspace.cancel_unconfirmed"));
      }
    } catch (error) {
      setFailure(t(error instanceof ApiError && error.code === 409
        ? "input:workspace.queue_changed" : "input:workspace.cancel_unconfirmed"));
    } finally {
      setBusy(false);
    }
  };
  return <div role="status" className="flex w-full flex-wrap items-center gap-1 py-1 text-xs text-muted-foreground">
    <span className="min-w-36 flex-1">{t(`queue_panel.wait.${reason}`, { defaultValue: t("queue_panel.wait.other") })}</span>
    {operationId && runId && <Button size="xs" variant="outline" disabled={disabled || busy}
      onClick={onCancel ?? (() => void cancel())}>{t("input:workspace.cancel")}</Button>}
    {failure && <span role="alert" className="w-full text-destructive">{failure}</span>}
  </div>;
}

export function useQueueWithdrawal(
  conversationId: string,
  draftKey: string | undefined,
  queue: MessageQueueDto | null,
  disabled: boolean,
) {
  const { t } = useTranslation("page");
  const handleRemove = React.useCallback(
    async (queuedId: string, snapshot = queue?.messages.find(item => item.id === queuedId)) => {
      if (disabled) return false;
      try {
        const retain = (item: QueuedMessageDto, kind: "withdrawn" | "unknown") => {
          if (draftKey) useChatInputStore.getState().keepPrevious(draftKey, item.id, {
            text: item.parts.flatMap(part => part.type === "text" ? [part.text] : []).join("\n"),
            parts: item.parts.filter(part => part.type !== "text"),
          }, kind);
        };
        // A connection can close after the phone has already removed the item.
        if (snapshot) retain(snapshot, "unknown");
        if (snapshot?.runId && draftKey && !await draftWrite("previous:" + queuedId)) {
          toast.error(t("companion.storageFailed"));
          return false;
        }
        if (snapshot?.operationId && snapshot.runId && queue?.wait?.operationId === snapshot.operationId &&
            queue.wait.runId === snapshot.runId) {
          if (!await cancelWaitingSend(conversationId, snapshot.operationId, snapshot.runId)) {
            toast.error(t("input:workspace.cancel_unconfirmed"));
            return false;
          }
          retain(snapshot, "withdrawn");
          return true;
        }
        const withdrawn = await api.delete<QueuedMessageDto>(`conversations/${conversationId}/queue/${queuedId}`,
          draftKey ? {searchParams: {recover: true, ...(snapshot?.runId && { expectedRunId: snapshot.runId })}, retry: 0} : undefined);
        if (withdrawn.id === queuedId && draftKey &&
            (!snapshot || useChatInputStore.getState().drafts["previous:" + queuedId])) retain(withdrawn, "withdrawn");
        return withdrawn.id === queuedId || !draftKey;
      } catch (removeError) {
        toast.error(
          removeError instanceof ApiError && removeError.code === 409
            ? t(removeError.errorCode === "WORKSPACE_CWD_CHANGED" ? "input:workspace.cwd_changed" : "input:workspace.queue_changed")
            : t("input:workspace.cancel_unconfirmed"),
        );
        return false;
      }
    },
    [conversationId, draftKey, queue, disabled, t],
  );
  return handleRemove;
}

export interface ConversationQueuePanelProps {
  conversationId: string;
  draftKey?: string;
  queue: MessageQueueDto | null;
  queueSize: number;
  queuePaused: boolean;
  target?: WorkspaceTarget;
  onContinue?: (message: QueuedMessageDto) => Promise<void>;
  onQueueRunUpdated?: (operationId: string, newRunId: string) => void;
  disabled?: boolean;
  className?: string;
}

export function ConversationQueuePanel({
  conversationId,
  draftKey,
  queue,
  queueSize,
  queuePaused,
  target,
  onContinue,
  onQueueRunUpdated,
  disabled = false,
  className,
}: ConversationQueuePanelProps) {
  const { t } = useTranslation("page");
  const [open, setOpen] = React.useState<boolean>();
  const [editingSession, setEditingSession] = React.useState<{
    message: QueuedMessageDto;
    editToken: string | null;
  } | null>(null);
  const editingMessage = editingSession?.message ?? null;
  const [pendingAction, setPendingAction] = React.useState<string | null>(null);
  const [pendingLocks] = usePanelDraft<Record<string, PendingQueueRelease>>(
    queueLockDraftKey(conversationId),
    { persist: true },
  );

  const setEditingMessage = React.useCallback(
    (target: QueuedMessageDto | null, editToken?: string | null) => {
      if (!target) {
        setEditingSession(null);
        return;
      }
      const token = editToken ?? null;
      const originSession = panelSession();
      setEditingSession({ message: target, editToken: token });
      updatePendingQueueLocks(conversationId, originSession, (current) => ({
        ...current,
        [target.id]: {
          messageId: target.id,
          editToken: token,
          status: "editing",
          updatedAt: Date.now(),
        },
      }));
    },
    [conversationId],
  );

  const messages = queue?.messages ?? [];
  const held = messages.filter(item => item.holdReason && item.runId);
  const wait = queue?.wait;
  const waiting = wait?.operationId && wait.runId
    ? messages.find(item => item.operationId === wait.operationId && item.runId === wait.runId) : undefined;
  const expanded = open ?? (held.length > 0 || !!waiting);
  const displayCount = queue ? queue.messages.length : queueSize;
  const paused = queue?.paused ?? queuePaused;

  const mounted = React.useRef(false);
  React.useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);
  // queue_update is sent on every connection. REST actions only acknowledge commands;
  // their queue snapshots can already be older than the last event on this stream.

  React.useEffect(() => {
    if (!queue || !pendingLocks) return;
    const staleIds = Object.keys(pendingLocks).filter((id) => {
      const item = queue.messages.find((message) => message.id === id);
      return !item || !item.isEditing;
    });
    if (staleIds.length === 0) return;
    const originSession = panelSession();
    updatePendingQueueLocks(conversationId, originSession, (current) => {
      const next = { ...current };
      for (const id of staleIds) delete next[id];
      return next;
    });
  }, [conversationId, pendingLocks, queue]);

  const withdraw = useQueueWithdrawal(conversationId, draftKey, queue, disabled);
  const remove = async (queuedId: string) => {
    if (pendingAction) return;
    setPendingAction(`remove:${queuedId}`);
    try {
      await withdraw(queuedId);
    } finally {
      setPendingAction(null);
    }
  };

  const handleBeginEdit = React.useCallback(
    async (queuedId: string) => {
      if (disabled || pendingAction) return;
      setPendingAction(`edit:${queuedId}`);
      try {
        const next = await api.post<BeginEditQueueResponse>(
          `conversations/${conversationId}/queue/${queuedId}/begin-edit`,
        );
        const hasAcquiredField = "acquiredEditToken" in next;
        const acquiredToken =
          typeof next.acquiredEditToken === "string" && next.acquiredEditToken
            ? next.acquiredEditToken
            : null;
        const foreignLock = hasAcquiredField && !acquiredToken;
        if (!mounted.current) {
          // Leaving while begin-edit was in flight must not leave the server item locked.
          if (!foreignLock) {
            const payload = acquiredToken
              ? { parts: null, editToken: acquiredToken }
              : { parts: null };
            await api.post(`conversations/${conversationId}/queue/${queuedId}/finish-edit`, payload);
          }
          return;
        }
        if (foreignLock) {
          toast.error(t("queue_panel.locked_elsewhere"));
          return;
        }
        // The response supplies an editing draft, never the displayed queue state.
        const target = next.messages.find((item) => item.id === queuedId) ?? null;
        if (target) {
          setEditingMessage(target, acquiredToken);
        }
      } catch (editError) {
        toast.error(
          editError instanceof Error ? editError.message : t("queue_panel.update_failed"),
        );
      } finally {
        setPendingAction(null);
      }
    },
    [conversationId, disabled, pendingAction, setEditingMessage, t],
  );

  const handleResume = React.useCallback(async () => {
    if (disabled || pendingAction) return;
    setPendingAction("resume");
    try {
      await api.post(`conversations/${conversationId}/queue/resume`);
    } catch (resumeError) {
      toast.error(
        resumeError instanceof Error ? resumeError.message : t("queue_panel.update_failed"),
      );
    } finally {
      setPendingAction(null);
    }
  }, [conversationId, disabled, pendingAction, t]);

  const clearPendingLock = React.useCallback(
    (messageId: string, expectedSession = panelSession()) => {
      updatePendingQueueLocks(conversationId, expectedSession, (current) => {
        if (!(messageId in current)) return current;
        const next = { ...current };
        delete next[messageId];
        return next;
      });
    },
    [conversationId],
  );

  const handleCheckRelease = React.useCallback(
    async (record: PendingQueueRelease) => {
      if (disabled || pendingAction) return;
      const originSession = panelSession();
      setPendingAction(`check:${record.messageId}`);
      try {
        const fresh = await api.get<MessageQueueDto>(
          `conversations/${conversationId}/queue`,
          { cache: "no-store", retry: 0 },
        );
        const target = fresh.messages.find((item) => item.id === record.messageId);
        if (!target) {
          clearPendingLock(record.messageId, originSession);
          toast.info(t("queue_panel.release_resolved_gone"));
          return;
        }
        if (!target.isEditing) {
          clearPendingLock(record.messageId, originSession);
          toast.success(t("queue_panel.release_resolved"));
          return;
        }
        toast.info(
          t(
            record.editToken
              ? "queue_panel.release_still_editing_token"
              : "queue_panel.release_still_editing_legacy",
          ),
        );
      } catch (checkError) {
        toast.error(
          checkError instanceof Error ? checkError.message : t("queue_panel.update_failed"),
        );
      } finally {
        setPendingAction(null);
      }
    },
    [clearPendingLock, conversationId, disabled, pendingAction, t],
  );

  const handleRetryRelease = React.useCallback(
    async (record: PendingQueueRelease) => {
      if (disabled || pendingAction) return;
      const originSession = panelSession();
      setPendingAction(`release:${record.messageId}`);
      try {
        const payload = record.editToken
          ? { parts: null, editToken: record.editToken }
          : { parts: null };
        await api.post(
          `conversations/${conversationId}/queue/${record.messageId}/finish-edit`,
          payload,
          { retry: 0 },
        );
        clearPendingLock(record.messageId, originSession);
        toast.success(t("queue_panel.release_resolved"));
      } catch (releaseError) {
        if (releaseError instanceof ApiError) {
          if (releaseError.code === 404) {
            clearPendingLock(record.messageId, originSession);
            toast.info(t("queue_panel.release_resolved_gone"));
            return;
          }
          if (releaseError.code === 409 || releaseError.errorCode === "QUEUE_EDIT_LOCK_CHANGED") {
            clearPendingLock(record.messageId, originSession);
            toast.info(t("queue_panel.release_locked_elsewhere"));
            return;
          }
        }
        toast.error(
          releaseError instanceof Error ? releaseError.message : t("queue_panel.update_failed"),
        );
      } finally {
        setPendingAction(null);
      }
    },
    [clearPendingLock, conversationId, disabled, pendingAction, t],
  );

  React.useEffect(() => {
    if (queue && editingMessage && !queue.messages.some(item => item.id === editingMessage.id)) {
      const disappearedId = editingMessage.id;
      setEditingSession(null);
      clearPendingLock(disappearedId);
      toast.info(t("queue_panel.item_changed"));
    }
  }, [clearPendingLock, queue, editingMessage, t]);

  const unconfirmedReleases = React.useMemo(() => {
    if (!pendingLocks || messages.length === 0) return [];
    return messages
      .map((item, index) => ({ item, index: index + 1, record: pendingLocks[item.id] }))
      .filter(
        (entry): entry is { item: QueuedMessageDto; index: number; record: PendingQueueRelease } =>
          Boolean(entry.record) &&
          entry.item.isEditing &&
          editingMessage?.id !== entry.item.id,
      );
  }, [editingMessage?.id, messages, pendingLocks]);

  if (displayCount <= 0) {
    return null;
  }

  return (
    <div className={cn("mx-auto w-full max-w-3xl px-4", className)} data-testid="conversation-queue-panel">
      <div className="rounded-2xl border border-border/60 bg-muted/50 px-3 py-1.5">
        <div className="flex items-center gap-1">
          <ListTodo className="size-3.5 shrink-0 text-muted-foreground" />
          <span className="min-w-0 flex-1 truncate px-1 text-xs text-muted-foreground">
            {paused
              ? t("queue_panel.paused_count", { count: displayCount })
              : t("queue_panel.pending_count", { count: displayCount })}
            {!expanded && !!held.length && ` · ${t("input:workspace.held_count", { count: held.length })}`}
          </span>
          {paused ? (
            <Button
              type="button"
              size="xs"
              variant="ghost"
              className="h-6 gap-1 px-2 text-xs"
              disabled={disabled || pendingAction !== null}
              onClick={() => void handleResume()}
            >
              <Play className="size-3" />
              {t("queue_panel.resume")}
            </Button>
          ) : null}
          <Button
            type="button"
            size="icon-xs"
            variant="ghost"
            className="size-6"
            aria-label={expanded ? t("queue_panel.collapse") : t("queue_panel.expand")}
            title={expanded ? t("queue_panel.collapse") : t("queue_panel.expand")}
            onClick={() => setOpen(!expanded)}
          >
            {expanded ? <ChevronDown className="size-3.5" /> : <ChevronUp className="size-3.5" />}
          </Button>
        </div>

        {!expanded && waiting && wait && <SendWait conversationId={conversationId} wait={wait}
          disabled={disabled || !!pendingAction || waiting.isEditing} onCancel={() => void remove(waiting.id)} />}
        {unconfirmedReleases.length > 0 ? (
          <div className="mt-1.5 space-y-1.5 border-t border-border/50 pt-1.5">
            {unconfirmedReleases.map(({ index, record }) => (
              <div
                key={record.messageId}
                role="status"
                data-testid="queue-unconfirmed-release"
                className="flex flex-wrap items-center gap-1.5 rounded-lg border border-amber-500/35 bg-amber-500/10 px-2.5 py-1.5 text-xs"
              >
                <span className="min-w-44 flex-1 leading-snug">
                  {t(
                    record.editToken
                      ? "queue_panel.unconfirmed_release_token"
                      : "queue_panel.unconfirmed_release_legacy",
                    { index },
                  )}
                </span>
                <div className="flex flex-wrap items-center gap-1">
                  <Button
                    type="button"
                    size="xs"
                    variant="outline"
                    className="h-6 gap-1 px-2 text-xs"
                    disabled={disabled || pendingAction !== null}
                    data-testid="queue-check-release"
                    onClick={() => void handleCheckRelease(record)}
                  >
                    <RefreshCw className="size-3" />
                    {t("queue_panel.check_release")}
                  </Button>
                  <Button
                    type="button"
                    size="xs"
                    variant="secondary"
                    className="h-6 gap-1 px-2 text-xs"
                    disabled={disabled || pendingAction !== null}
                    data-testid="queue-retry-release"
                    onClick={() => void handleRetryRelease(record)}
                  >
                    <Unlock className="size-3" />
                    {t("queue_panel.retry_release")}
                  </Button>
                  <Button
                    type="button"
                    size="xs"
                    variant="ghost"
                    className="h-6 px-2 text-xs text-muted-foreground"
                    disabled={pendingAction !== null}
                    data-testid="queue-dismiss-release"
                    onClick={() => clearPendingLock(record.messageId)}
                  >
                    {t("queue_panel.dismiss_release")}
                  </Button>
                </div>
              </div>
            ))}
          </div>
        ) : null}

        {expanded ? (
          <ul className="max-h-44 divide-y divide-border/50 overflow-y-auto">
            {messages.map((queuedMessage, index) => (
              <li key={queuedMessage.id} className="flex flex-wrap items-center gap-1 py-1.5">
                <span className="min-w-0 flex-1 truncate text-xs">
                  {index + 1}.{" "}
                  {!queuedMessage.answer && <span className="font-medium">{t("input:workspace.send_only")} · </span>}
                  {getQueuedMessagePreview(queuedMessage, t) || t("queue_panel.empty_message")}
                  {queuedMessage.isEditing ? (
                    <span className="ml-1 text-muted-foreground">{t("queue_panel.editing")}</span>
                  ) : null}
                </span>
                <Button
                  type="button"
                  size="icon-xs"
                  variant="ghost"
                  className="size-6 shrink-0"
                  aria-label={t("queue_panel.edit")}
                  title={queuedMessage.isEditing ? t("queue_panel.editing") : t("queue_panel.edit")}
                  disabled={disabled || pendingAction !== null || queuedMessage.isEditing}
                  onClick={() => void handleBeginEdit(queuedMessage.id)}
                >
                  <Pencil className="size-3" />
                </Button>
                {queuedMessage === waiting && wait ? (
                  <SendWait conversationId={conversationId} wait={wait} disabled={disabled || !!pendingAction || queuedMessage.isEditing}
                    onCancel={() => void remove(queuedMessage.id)} />
                ) : queuedMessage.holdReason && queuedMessage.runId ? (
                  <div className="flex w-full flex-wrap items-center gap-1.5 text-xs">
                    {queuedMessage.holdReason === "WAITING_SOURCE" ? (
                      <span className="min-w-36 flex-1">{t("input:workspace.history.WAITING_SOURCE")}</span>
                    ) : (
                      <>
                        {target && <div className="min-w-36 flex-1">
                          <WorkspaceDestination before={queuedMessage.workspace ?? null} target={target} />
                        </div>}
                        <Button size="sm" variant="outline"
                          disabled={disabled || !onContinue || !target || !!pendingAction || queuedMessage.isEditing}
                          onClick={async () => {
                            setPendingAction("continue:" + queuedMessage.id);
                            try {
                              await onContinue!(queuedMessage);
                            } catch (error) {
                              toast.error(error instanceof Error ? error.message : t("queue_panel.update_failed"));
                            } finally {
                              setPendingAction(null);
                            }
                          }}>
                          {t(!queuedMessage.answer ? "input:workspace.keep_material"
                            : queuedMessage.holdReason === "HISTORY_CHOICE" ? "input:workspace.reconnect"
                            : continueWorkspaceKey(queuedMessage.workspace, target))}
                        </Button>
                      </>
                    )}
                    <Button type="button" size="sm" variant="outline"
                      disabled={disabled || !!pendingAction || queuedMessage.isEditing}
                      onClick={() => void remove(queuedMessage.id)}>{t("input:workspace.cancel")}</Button>
                  </div>
                ) : (
                <Button
                  type="button"
                  size="icon-xs"
                  variant="ghost"
                  className="size-6 shrink-0 text-destructive hover:text-destructive"
                  aria-label={t("queue_panel.remove")}
                  title={t("queue_panel.remove")}
                  disabled={disabled || pendingAction !== null || queuedMessage.isEditing}
                  onClick={() => void remove(queuedMessage.id)}
                >
                  <X className="size-3.5" />
                </Button>
                )}
              </li>
            ))}
            {messages.length === 0 ? (
              <li className="py-2 text-xs text-muted-foreground">{t("queue_panel.empty")}</li>
            ) : null}
          </ul>
        ) : null}
      </div>

      {editingSession ? (
        <QueueEditDialog
          key={editingSession.message.id}
          draftKey={draftKey}
          conversationId={conversationId}
          message={editingSession.message}
          editToken={editingSession.editToken}
          onQueueRunUpdated={onQueueRunUpdated}
          onClose={() => setEditingSession(null)}
        />
      ) : null}
    </div>
  );
}
