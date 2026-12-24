import * as React from "react";
import { useTranslation } from "react-i18next";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { resolveFileUrl } from "~/lib/files";
import { insertAtCursor } from "~/lib/draft-insertion";
import { useChatInputStore } from "~/stores";

export function PreviousDrafts({ draftKey, retryPaste }: {
  draftKey: string;
  retryPaste?: (text: string, previousId: string) => Promise<boolean>;
}) {
  const { t } = useTranslation("tavern");
  const [open, setOpen] = React.useState(false);
  const drafts = useChatInputStore((state) => state.drafts);
  const previous = Object.entries(drafts).filter(([, item]) => item.recovery?.owner === draftKey);
  if (!previous.length) return null;
  const current = drafts[draftKey];
  const hasDraft = current && (current.text || current.parts.length > 0 || current.notes?.length);

  function settle(id: string, restore: boolean) {
    useChatInputStore.setState((state) => {
      const source = state.drafts[id];
      if (source?.recovery?.owner !== draftKey) return state;
      const target = state.drafts[draftKey] ?? { text: "", parts: [] };
      const original = target.webAttempt;
      const attempt =
        original && id === "previous:" + original.operation
          ? { ...original, handled: true }
          : original;
      const included =
        original &&
        id === "previous:" + original.operation &&
        !original.replaced &&
        target.text.startsWith(source.text);
      const cursor = state.draftPositions[draftKey];
      const insert = restore && !included && source.text && target.text
        ? insertAtCursor(target.text, cursor?.start ?? target.text.length, cursor?.end ?? target.text.length,
            source.text, target.insertUndos, "none", source.insertUndos?.flatMap(op => op.stoppedQuotes ?? []))
        : undefined;
      const text = insert?.text ?? (target.text || source.text);
      const parts = [...target.parts];
      for (const part of source.parts) {
        if (
          !parts.some(
            (other) =>
              other === part || ("url" in other && "url" in part && part.url === other.url),
          )
        )
          parts.push(part);
      }
      const drafts = { ...state.drafts };
      if (restore) {
        drafts[draftKey] = {
          ...target,
          text,
          parts,
          ...(source.notes && { notes: [...(target.notes ?? []), ...source.notes] }),
          ...(source.history && !target.history && { history: { ...source.history, review: true, operation: undefined } }),
          ...(source.workspaceNotice && { workspaceNotice: source.workspaceNotice }),
          webAttempt: attempt,
          insertUndos: insert?.undos ?? (target.text ? target.insertUndos : source.insertUndos),
          suggestionUndo: text === target.text ? target.suggestionUndo : undefined,
        };
      } else if (attempt !== original) {
        const separate = original?.cleared && target.text.length > 0;
        drafts[draftKey] = {
          ...target,
          parts: separate ? target.parts.filter(part => !original.parts.includes(part)) : target.parts,
          webAttempt: separate ? undefined : attempt,
        };
      }
      const draftPositions = { ...state.draftPositions };
      if (restore) {
        const position = insert ? { start: insert.caret, end: insert.caret, offset: cursor?.offset ?? 0 }
          : !target.text ? draftPositions[id] : draftPositions[draftKey];
        if (position) draftPositions[draftKey] = { ...position };
      }
      delete drafts[id];
      delete draftPositions[id];
      return { drafts, draftPositions };
    });
    setOpen(false);
  }
  return (
    <>
      <Button type="button" size="sm" variant="ghost" onClick={() => setOpen(true)}>
        {t("scripts.earlierDraft")} · {previous.length}
      </Button>
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent className="max-h-[85dvh] overflow-y-auto">
          <DialogHeader>
            <DialogTitle>{t("scripts.earlierDraft")}</DialogTitle>
          </DialogHeader>
          {previous.map(([id, draft]) => (
            <section key={id} className="space-y-2">
              <p className="text-muted-foreground text-sm">
                {t(
                  draft.recovery?.kind === "paste" ? "input:chat.paste_retained"
                    : draft.recovery?.kind === "queueEdit" ? "page:queue_panel.retained"
                    : draft.recovery?.kind === "handoff" ? "input:handoff.replaced"
                    : draft.recovery?.kind === "withdrawn"
                    ? "scripts.withdrawnDraft"
                    : draft.recovery?.kind === "missing"
                      ? "scripts.notSubmitted"
                      : "scripts.unconfirmed",
                )}
              </p>
              {draft.text && (
                <p className="break-words whitespace-pre-wrap select-text">{draft.text}</p>
              )}
              {draft.parts.map(
                (part, index) =>
                  "url" in part && (
                    <a
                      key={index}
                      href={resolveFileUrl(part.url)}
                      target="_blank"
                      rel="noopener noreferrer"
                      className="block underline"
                    >
                      {part.type === "image" && (
                        <img className="max-h-32" src={resolveFileUrl(part.url)} alt="" />
                      )}
                      {part.type === "document"
                        ? part.fileName
                        : t("scripts.recoverPart", { number: index + 1 })}
                    </a>
                  ),
              )}
              <div className="flex flex-wrap gap-2">
                {draft.recovery?.kind === "paste" && <Button variant="outline" disabled={!retryPaste}
                  onClick={async () => { if (await retryPaste!(draft.text, id)) setOpen(false); }}>
                  {t("input:chat.retry_paste")}
                </Button>}
                <Button onClick={() => settle(id, true)}>
                  {t(hasDraft ? "input:workspace.insert" : "scripts.restoreDraft")}
                </Button>
                <Button variant="ghost" onClick={() => settle(id, false)}>
                  {t("scripts.discardPrevious")}
                </Button>
              </div>
            </section>
          ))}
        </DialogContent>
      </Dialog>
    </>
  );
}
