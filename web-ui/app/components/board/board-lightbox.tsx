import * as React from "react";
import { Download, RotateCcw, UserRound, X, ZoomIn, ZoomOut } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Dialog, DialogContent, DialogTitle } from "~/components/ui/dialog";
import { Button } from "~/components/ui/button";
import type { BoardController } from "~/hooks/use-board";
import { isSafeLightboxSrc, sanitizeDownloadFilename } from "~/lib/board-bridge";

const MIN_SCALE = 0.5;
const MAX_SCALE = 5;

export function BoardLightbox({ controller }: { controller: BoardController }) {
  const { t } = useTranslation("board");
  const { conversationId, board, activeLightbox, setActiveLightbox, openEntityDossier } =
    controller;

  const [scale, setScale] = React.useState(1);
  const [offset, setOffset] = React.useState({ x: 0, y: 0 });
  const [loadFailed, setLoadFailed] = React.useState(false);
  const [dragging, setDragging] = React.useState(false);

  const safeSource = React.useMemo(
    () =>
      activeLightbox && conversationId && board
        ? isSafeLightboxSrc(activeLightbox.src, conversationId, board.id)
        : null,
    [activeLightbox, conversationId, board],
  );

  const resetView = React.useCallback(() => {
    setScale(1);
    setOffset({ x: 0, y: 0 });
  }, []);

  React.useEffect(() => {
    resetView();
    setLoadFailed(false);
  }, [activeLightbox, resetView]);

  const close = React.useCallback(() => setActiveLightbox(null), [setActiveLightbox]);

  React.useEffect(() => {
    if (!activeLightbox) return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === "+" || event.key === "=") {
        event.preventDefault();
        setScale((s) => Math.min(MAX_SCALE, +(s * 1.25).toFixed(2)));
      } else if (event.key === "-") {
        event.preventDefault();
        setScale((s) => {
          const next = Math.max(MIN_SCALE, +(s / 1.25).toFixed(2));
          if (next <= 1) setOffset({ x: 0, y: 0 });
          return next;
        });
      } else if (event.key === "0") {
        event.preventDefault();
        resetView();
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [activeLightbox, close, resetView]);

  if (!activeLightbox || !board || !conversationId) return null;

  const handleWheel = (event: React.WheelEvent<HTMLDivElement>) => {
    event.preventDefault();
    const factor = event.deltaY < 0 ? 1.15 : 1 / 1.15;
    setScale((prev) => {
      const next = Math.max(MIN_SCALE, Math.min(MAX_SCALE, +(prev * factor).toFixed(3)));
      if (next <= 1) setOffset({ x: 0, y: 0 });
      return next;
    });
  };

  const handlePointerDown = (event: React.PointerEvent<HTMLImageElement>) => {
    if (scale <= 1 || event.button !== 0) return;
    event.preventDefault();
    event.stopPropagation();
    const startX = event.clientX;
    const startY = event.clientY;
    const startOffset = offset;
    setDragging(true);

    const onMove = (moveEvent: PointerEvent) => {
      setOffset({
        x: startOffset.x + (moveEvent.clientX - startX),
        y: startOffset.y + (moveEvent.clientY - startY),
      });
    };
    const onUp = () => {
      setDragging(false);
      window.removeEventListener("pointermove", onMove);
      window.removeEventListener("pointerup", onUp);
      window.removeEventListener("pointercancel", onUp);
    };
    window.addEventListener("pointermove", onMove);
    window.addEventListener("pointerup", onUp);
    window.addEventListener("pointercancel", onUp);
  };

  const handleDownload = async () => {
    if (!safeSource || loadFailed) return;
    try {
      let blob: Blob;
      let ext = "png";
      if (safeSource.kind === "asset") {
        const res = await fetch(safeSource.url, { credentials: "same-origin" });
        if (!res.ok) throw new Error("download failed");
        blob = await res.blob();
        const dot = safeSource.name.lastIndexOf(".");
        if (dot > 0) ext = safeSource.name.slice(dot + 1);
      } else {
        const res = await fetch(safeSource.url, { credentials: "omit" });
        if (!res.ok) throw new Error("download failed");
        blob = await res.blob();
        const mimeMatch = /^image\/([a-z0-9]+)/i.exec(blob.type);
        if (mimeMatch)
          ext = mimeMatch[1].toLowerCase() === "jpeg" ? "jpg" : mimeMatch[1].toLowerCase();
      }
      const objectUrl = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = objectUrl;
      a.download = sanitizeDownloadFilename(activeLightbox.caption || board.name, ext);
      document.body.appendChild(a);
      a.click();
      a.remove();
      window.setTimeout(() => URL.revokeObjectURL(objectUrl), 1000);
    } catch {
      toast.error(t("lightbox.unavailable"));
    }
  };

  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) close();
      }}
    >
      <DialogContent
        showCloseButton={false}
        aria-describedby={undefined}
        className="flex h-dvh w-full max-w-none flex-col gap-0 rounded-none border-0 bg-black/95 p-0 text-white sm:max-w-none"
        data-testid="board-lightbox"
      >
        <DialogTitle className="sr-only">
          {activeLightbox.caption || t("lightbox.close")}
        </DialogTitle>
        <div className="flex shrink-0 items-center justify-end gap-1 px-3 py-2">
          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            className="text-white hover:bg-white/15 hover:text-white"
            aria-label={t("lightbox.close")}
            onClick={close}
          >
            <X className="size-5" />
          </Button>
        </div>

        <div
          className="relative flex min-h-0 flex-1 items-center justify-center overflow-hidden p-4"
          onWheel={handleWheel}
          onClick={(e) => {
            if (e.target === e.currentTarget) close();
          }}
        >
          {!safeSource || loadFailed ? (
            <p className="max-w-md text-center text-sm text-white/80">
              {t("lightbox.unavailable")}
            </p>
          ) : (
            <img
              src={safeSource.url}
              alt={activeLightbox.caption || board.name}
              draggable={false}
              onError={() => setLoadFailed(true)}
              onPointerDown={handlePointerDown}
              onDoubleClick={() => {
                if (scale > 1) resetView();
                else setScale(2);
              }}
              className="max-h-full max-w-full object-contain select-none"
              style={{
                transform: `translate3d(${offset.x}px, ${offset.y}px, 0) scale(${scale})`,
                transition: dragging ? "none" : "transform 120ms ease-out",
                cursor: scale > 1 ? (dragging ? "grabbing" : "grab") : "zoom-in",
              }}
            />
          )}
        </div>

        {activeLightbox.caption || activeLightbox.meta ? (
          <div className="mx-auto max-h-24 w-full max-w-2xl shrink-0 overflow-y-auto px-4 pb-1 text-center select-text">
            {activeLightbox.caption ? (
              <p className="text-sm font-medium text-white">{activeLightbox.caption}</p>
            ) : null}
            {activeLightbox.meta ? (
              <p className="text-xs text-white/75">{activeLightbox.meta}</p>
            ) : null}
          </div>
        ) : null}

        <div className="flex shrink-0 flex-wrap items-center justify-center gap-2 px-4 py-3">
          <Button
            type="button"
            variant="ghost"
            size="sm"
            className="text-white hover:bg-white/15 hover:text-white"
            aria-label={t("lightbox.zoomOut")}
            onClick={() =>
              setScale((s) => {
                const next = Math.max(MIN_SCALE, +(s / 1.25).toFixed(2));
                if (next <= 1) setOffset({ x: 0, y: 0 });
                return next;
              })
            }
          >
            <ZoomOut className="size-4" />
          </Button>
          <Button
            type="button"
            variant="ghost"
            size="sm"
            className="text-white hover:bg-white/15 hover:text-white"
            onClick={resetView}
          >
            <RotateCcw className="mr-1.5 size-3.5" />
            {t("lightbox.reset")}
          </Button>
          <Button
            type="button"
            variant="ghost"
            size="sm"
            className="text-white hover:bg-white/15 hover:text-white"
            aria-label={t("lightbox.zoomIn")}
            onClick={() => setScale((s) => Math.min(MAX_SCALE, +(s * 1.25).toFixed(2)))}
          >
            <ZoomIn className="size-4" />
          </Button>
          <Button
            type="button"
            variant="ghost"
            size="sm"
            disabled={!safeSource || loadFailed}
            className="text-white hover:bg-white/15 hover:text-white disabled:opacity-40"
            onClick={() => void handleDownload()}
          >
            <Download className="mr-1.5 size-3.5" />
            {t("lightbox.download")}
          </Button>
          {activeLightbox.entityId ? (
            <Button
              type="button"
              variant="ghost"
              size="sm"
              className="text-white hover:bg-white/15 hover:text-white"
              onClick={() => {
                const targetId = activeLightbox.entityId;
                close();
                openEntityDossier(targetId, null);
              }}
            >
              <UserRound className="mr-1.5 size-3.5" />
              {t("lightbox.openEntity")}
            </Button>
          ) : null}
        </div>
      </DialogContent>
    </Dialog>
  );
}
