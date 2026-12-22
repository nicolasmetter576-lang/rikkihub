import * as React from "react";

import { useTranslation } from "react-i18next";

import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import type { UploadedFileDto } from "~/types/dto";
import { FileManagerPanes } from "@overlay/components/file-manager/file-manager-panes";

/** The file manager as a picker for the chat input: selected files come back as uploaded attachments. */
export function FileManagerPickDialog({
  open,
  onOpenChange,
  onPicked,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onPicked: (files: UploadedFileDto[]) => void;
}) {
  const { t } = useTranslation("fileManager");
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="flex h-[94dvh] max-w-[calc(100%-0.75rem)] flex-col gap-0 p-0 sm:max-w-6xl">
        <DialogHeader className="gap-1 border-b py-2 pr-10 pl-3 text-left">
          <DialogTitle>{t("title")}</DialogTitle>
          <DialogDescription className="text-xs">{t("pick_hint")}</DialogDescription>
        </DialogHeader>
        {open ? (
          <FileManagerPanes
            className="min-h-0 flex-1"
            onPicked={onPicked}
            onDone={() => onOpenChange(false)}
          />
        ) : null}
      </DialogContent>
    </Dialog>
  );
}
