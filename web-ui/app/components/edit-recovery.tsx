import * as React from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { copyTextToClipboard } from "~/lib/clipboard";
import type { MessageDto, UIMessagePart } from "~/types";

function editableBodyStart(parts: UIMessagePart[]): number {
  return parts.reduce(
    (start, part, index) => (part.type === "tool" || part.type === "server_tool" ? index + 1 : start),
    0,
  );
}

export function rawMessageText(message: MessageDto): string {
  return message.parts.map((part) => (part.type === "text" ? part.text : "")).join("\n");
}

export function compareMessageText(message: MessageDto): string {
  if (message.isContextCheckpoint) return rawMessageText(message);
  const start = message.role === "ASSISTANT" ? editableBodyStart(message.parts) : 0;
  return message.parts
    .slice(start)
    .filter((part): part is Extract<UIMessagePart, { type: "text" }> => part.type === "text")
    .map((part) => part.text)
    .join("\n");
}

function firstDifferenceIndex(a: string, b: string): number {
  let index = 0;
  const limit = Math.min(a.length, b.length);
  while (index < limit && a.charCodeAt(index) === b.charCodeAt(index)) index += 1;
  return index;
}

function safeUtf16Boundary(text: string, index: number): number {
  const clamped = Math.max(0, Math.min(index, text.length));
  if (clamped > 0 && clamped < text.length) {
    const code = text.charCodeAt(clamped);
    if (code >= 0xdc00 && code <= 0xdfff) return clamped - 1;
  }
  return clamped;
}

function ComparePane({
  label,
  text,
  diffIndex,
  scrollKey,
  onCopy,
  copyLabel,
}: {
  label: string;
  text: string;
  diffIndex: number;
  scrollKey: string;
  onCopy: (value: string) => void;
  copyLabel: string;
}) {
  const markerRef = React.useRef<HTMLSpanElement | null>(null);
  const split = safeUtf16Boundary(text, diffIndex);

  React.useEffect(() => {
    if (split > 0) {
      markerRef.current?.scrollIntoView({ block: "center" });
    }
  }, [scrollKey, split]);

  return (
    <div className="flex min-h-0 min-w-0 flex-col gap-1.5">
      <div className="flex items-center justify-between gap-2">
        <span className="text-xs font-medium text-foreground">{label}</span>
        <Button type="button" size="xs" variant="ghost" onClick={() => onCopy(text)}>
          {copyLabel}
        </Button>
      </div>
      <div
        tabIndex={0}
        className="max-h-56 min-h-24 overflow-y-auto rounded-md border bg-muted/30 p-3 text-xs leading-relaxed whitespace-pre-wrap break-words select-text md:max-h-72"
      >
        {split > 0 ? (
          <>
            <span>{text.slice(0, split)}</span>
            <span ref={markerRef}>{text.slice(split)}</span>
          </>
        ) : (
          text
        )}
      </div>
    </div>
  );
}

export interface EditRecoveryProps {
  draftText: string;
  failureMessage: string | null;
  pausedEdit: boolean;
  isEditing: boolean;
  hasConflict: boolean;
  otherMessage: MessageDto | null;
  canSaveAsNewVersion: boolean;
  compareOpen: boolean;
  saving: boolean;
  syncing: boolean;
  onCompareOpenChange: (open: boolean) => void;
  onResumePausedEdit: () => void;
  onKeepOther: () => void;
  onSaveAsNewVersion: (expectedCurrentId: string) => void;
}

export function EditRecovery({
  draftText,
  failureMessage,
  pausedEdit,
  isEditing,
  hasConflict,
  otherMessage,
  canSaveAsNewVersion,
  compareOpen,
  saving,
  syncing,
  onCompareOpenChange,
  onResumePausedEdit,
  onKeepOther,
  onSaveAsNewVersion,
}: EditRecoveryProps) {
  const { t } = useTranslation("page");

  const copyText = React.useCallback(
    async (value: string) => {
      try {
        await copyTextToClipboard(value);
        toast.success(t("markdown:code_block.copied"));
      } catch {
        toast.error(t("message:chat_message.copy_failed"));
      }
    },
    [t],
  );

  const otherText = React.useMemo(
    () => (otherMessage ? compareMessageText(otherMessage) : ""),
    [otherMessage],
  );
  const diffIndex = React.useMemo(
    () => (hasConflict && otherMessage ? firstDifferenceIndex(draftText, otherText) : 0),
    [draftText, hasConflict, otherMessage, otherText],
  );

  const showFailure = failureMessage !== null;
  const showPaused = pausedEdit && !isEditing;
  const showConflict = isEditing && hasConflict && otherMessage !== null;
  const dialogOpen = compareOpen && showConflict;

  if (!showFailure && !showPaused && !showConflict) return null;

  const copyLabel = t("markdown:code_block.copy");

  return (
    <>
      <div className="mx-auto flex w-full max-w-3xl flex-col gap-1.5 px-4 pb-1">
        {showFailure && (
          <div
            role="alert"
            data-testid="edit-recovery-error"
            className="flex items-center justify-between gap-2 rounded-lg border border-destructive/30 bg-destructive/10 px-3 py-1.5 text-xs text-destructive"
          >
            <span className="min-w-0 flex-1 break-words">{failureMessage}</span>
            {draftText.length > 0 && (
              <Button
                type="button"
                size="xs"
                variant="outline"
                className="shrink-0"
                onClick={() => void copyText(draftText)}
              >
                {copyLabel}
              </Button>
            )}
          </div>
        )}
        {showPaused && (
          <div
            role="status"
            data-testid="edit-recovery-paused"
            className="flex items-center justify-end"
          >
            <Button type="button" size="xs" variant="outline" onClick={onResumePausedEdit}>
              {t("conversations.cli.agy_edit_resume")}
            </Button>
          </div>
        )}
        {showConflict && (
          <div
            role="status"
            data-testid="edit-recovery-conflict"
            className="flex items-center justify-between gap-2 rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-1.5 text-xs"
          >
            <span className="min-w-0 flex-1 break-words font-medium text-amber-800 dark:text-amber-300">
              {t("conversations.cli.agy_edit_conflict")}
            </span>
            <Button
              type="button"
              size="xs"
              variant="outline"
              className="shrink-0"
              onClick={() => onCompareOpenChange(true)}
            >
              {t("conversations.cli.agy_edit_compare")}
            </Button>
          </div>
        )}
      </div>

      {otherMessage && (
        <Dialog open={dialogOpen} onOpenChange={onCompareOpenChange}>
          <DialogContent
            data-testid="edit-conflict-dialog"
            className="flex max-h-[85svh] flex-col sm:max-w-3xl"
          >
            <DialogHeader>
              <DialogTitle>{t("conversations.cli.agy_edit_conflict")}</DialogTitle>
            </DialogHeader>
            <div className="grid min-h-0 flex-1 grid-cols-1 gap-3 overflow-y-auto md:grid-cols-2">
              <ComparePane
                label={t("conversations.cli.agy_edit_mine")}
                text={draftText}
                diffIndex={diffIndex}
                scrollKey={`mine:${otherMessage.id}:${diffIndex}`}
                onCopy={(value) => void copyText(value)}
                copyLabel={copyLabel}
              />
              <ComparePane
                label={t("conversations.cli.agy_edit_other")}
                text={otherText}
                diffIndex={diffIndex}
                scrollKey={`other:${otherMessage.id}:${diffIndex}`}
                onCopy={(value) => void copyText(value)}
                copyLabel={copyLabel}
              />
            </div>
            <DialogFooter className="flex-wrap gap-2">
              <Button
                type="button"
                variant="outline"
                disabled={saving}
                onClick={onKeepOther}
                data-testid="edit-conflict-keep-other"
              >
                {t("conversations.cli.agy_edit_keep_other")}
              </Button>
              {canSaveAsNewVersion && (
                <Button
                  type="button"
                  disabled={saving || syncing}
                  onClick={() => onSaveAsNewVersion(otherMessage.id)}
                  data-testid="edit-conflict-save-new"
                >
                  {t("conversations.cli.agy_edit_new_version")}
                </Button>
              )}
            </DialogFooter>
          </DialogContent>
        </Dialog>
      )}
    </>
  );
}
