import * as React from "react";
import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import type { useDraftHandoffs } from "~/lib/draft-handoff";
import { resolveFileUrl } from "~/lib/files";

/** 手机传来的草稿，输入框里已经有内容时留一行等用户选。 */
export function IncomingDraft({ handoffs }: { handoffs: ReturnType<typeof useDraftHandoffs> }) {
  const { t } = useTranslation("input");
  const [open, setOpen] = React.useState<string>();
  const { waiting: draft, editable, held, receive, discard } = handoffs;
  if (!draft) return null;
  const choose = (action: Promise<unknown>) => {
    setOpen(undefined);
    void action;
  };
  return (
    <>
      <Button type="button" size="sm" variant="ghost" data-testid="draft-handoff-waiting" onClick={() => setOpen(draft.id)}>
        {t("handoff.waiting")}
      </Button>
      <Dialog open={open === draft.id} onOpenChange={next => setOpen(next ? draft.id : undefined)}>
        <DialogContent className="max-h-[85dvh] overflow-y-auto">
          <DialogHeader>
            <DialogTitle>{t("handoff.waiting")}</DialogTitle>
            <DialogDescription>
              {t(!editable ? "handoff.edit_gone" : draft.edit && held ? "handoff.finish_edit" : draft.edit ? "handoff.is_edit" : "handoff.choose")}
            </DialogDescription>
          </DialogHeader>
          {draft.text && <p className="max-h-72 overflow-y-auto text-sm wrap-anywhere whitespace-pre-wrap select-text">{draft.text}</p>}
          {draft.attachments?.map((part, index) => "url" in part && (
            <a key={index} href={resolveFileUrl(part.url)} target="_blank" rel="noopener noreferrer" className="block text-sm wrap-anywhere underline">
              {part.type === "image" ? <img src={resolveFileUrl(part.url)} alt="" className="max-h-32 rounded-md" />
                : "fileName" in part ? part.fileName : t("handoff.attachment")}
            </a>
          ))}
          <div className="flex flex-wrap justify-end gap-2">
            <Button type="button" variant="ghost" onClick={() => choose(discard(draft))}>{t("handoff.discard")}</Button>
            {draft.edit ? (
              <>
                <Button type="button" variant="outline" onClick={() => choose(receive(draft))}>{t("handoff.as_new")}</Button>
                {editable && !held && <Button type="button" onClick={() => choose(receive(draft, { edit: true }))}>{t("handoff.edit")}</Button>}
              </>
            ) : (
              <>
                <Button type="button" variant="outline" onClick={() => choose(receive(draft, { replace: true }))}>{t("handoff.replace")}</Button>
                <Button type="button" onClick={() => choose(receive(draft))}>{t("handoff.merge")}</Button>
              </>
            )}
          </div>
        </DialogContent>
      </Dialog>
    </>
  );
}
