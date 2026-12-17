import { ExternalLink } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Button } from "~/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import type { BoardController } from "~/hooks/use-board";
import { isSafeExternalUrl } from "~/lib/board-bridge";

export function BoardLinkDialog({ controller }: { controller: BoardController }) {
  const { t } = useTranslation("board");
  const { pendingLink, setPendingLink } = controller;

  const safeUrl = pendingLink ? isSafeExternalUrl(pendingLink) : null;

  return (
    <Dialog open={Boolean(safeUrl)} onOpenChange={(open) => { if (!open) setPendingLink(null); }}>
      <DialogContent className="z-50 sm:max-w-md" data-testid="board-link-dialog">
        <DialogHeader>
          <DialogTitle>{t("link.title")}</DialogTitle>
          <DialogDescription className="break-all text-xs">
            {safeUrl ?? ""}
          </DialogDescription>
        </DialogHeader>
        <DialogFooter>
          <Button type="button" variant="outline" onClick={() => setPendingLink(null)}>
            {t("link.cancel")}
          </Button>
          <Button
            type="button"
            onClick={() => {
              const url = safeUrl;
              setPendingLink(null);
              if (url) {
                window.open(url, "_blank", "noopener,noreferrer");
              }
            }}
          >
            <ExternalLink className="mr-1.5 size-3.5" />
            {t("link.confirm")}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
