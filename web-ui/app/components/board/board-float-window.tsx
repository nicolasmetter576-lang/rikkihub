import * as React from "react";
import { createPortal } from "react-dom";
import { LayoutDashboard, Maximize2, Minimize2, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { BoardRuntimeFrame } from "~/components/board/board-runtime-frame";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogTitle } from "~/components/ui/dialog";
import type { BoardController } from "~/hooks/use-board";
import { resolveBoardSurfaceBg } from "~/lib/board-theme";
import { cn } from "~/lib/utils";

const MIN_FLOAT_WIDTH = 260;
const MIN_FLOAT_HEIGHT = 200;
const DEFAULT_FLOAT_WIDTH = 420;
const DEFAULT_FLOAT_HEIGHT = 380;
const VIEWPORT_MARGIN = 12;

interface FloatRect {
  x: number;
  y: number;
  w: number;
  h: number;
}

function clampRect(rect: FloatRect): FloatRect {
  if (typeof window === "undefined") return rect;
  const maxW = Math.max(MIN_FLOAT_WIDTH, window.innerWidth - VIEWPORT_MARGIN * 2);
  const maxH = Math.max(MIN_FLOAT_HEIGHT, window.innerHeight - VIEWPORT_MARGIN * 2);
  const w = Math.max(MIN_FLOAT_WIDTH, Math.min(maxW, rect.w));
  const h = Math.max(MIN_FLOAT_HEIGHT, Math.min(maxH, rect.h));
  const x = Math.max(VIEWPORT_MARGIN, Math.min(window.innerWidth - w - VIEWPORT_MARGIN, rect.x));
  const y = Math.max(VIEWPORT_MARGIN, Math.min(window.innerHeight - h - VIEWPORT_MARGIN, rect.y));
  return { x, y, w, h };
}

function initialRect(): FloatRect {
  if (typeof window === "undefined") {
    return { x: 24, y: 64, w: DEFAULT_FLOAT_WIDTH, h: DEFAULT_FLOAT_HEIGHT };
  }
  const w = Math.min(DEFAULT_FLOAT_WIDTH, Math.max(MIN_FLOAT_WIDTH, window.innerWidth - 48));
  const h = Math.min(DEFAULT_FLOAT_HEIGHT, Math.max(MIN_FLOAT_HEIGHT, window.innerHeight - 120));
  return clampRect({
    x: window.innerWidth - w - 24,
    y: 64,
    w,
    h,
  });
}

export function BoardFloatWindow({
  controller,
  isMobile,
}: {
  controller: BoardController;
  isMobile: boolean;
}) {
  const { t } = useTranslation("board");
  const {
    conversationId,
    board,
    icons,
    inlineAssets,
    frameOwner,
    hostTheme,
    resolvedTheme,
    labels,
    panels,
    floatPanelId,
    fullscreen,
    fullscreenHost,
    setFloatPanelId,
    openPanelInBoard,
    activeEntity,
    activeLightbox,
    pendingLink,
    pendingMapTarget,
    clearPendingMapTarget,
    handleBridgeMessage,
  } = controller;

  const panel = React.useMemo(
    () => (floatPanelId ? panels.find((p) => p.id === floatPanelId) ?? null : null),
    [panels, floatPanelId],
  );

  const [maximized, setMaximized] = React.useState(false);
  const [rect, setRect] = React.useState<FloatRect>(initialRect);
  const [interacting, setInteracting] = React.useState(false);

  React.useEffect(() => {
    setMaximized(false);
    setRect(initialRect());
  }, [floatPanelId]);

  React.useEffect(() => {
    if (typeof window === "undefined" || !floatPanelId || isMobile) return;
    const onResize = () => setRect((prev) => clampRect(prev));
    window.addEventListener("resize", onResize);
    return () => window.removeEventListener("resize", onResize);
  }, [floatPanelId, isMobile]);

  React.useEffect(() => {
    if (!floatPanelId || isMobile || fullscreen) return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key !== "Escape" || event.defaultPrevented || event.isComposing) return;
      if (activeLightbox || activeEntity || pendingLink || controller.tool) return;
      event.preventDefault();
      setFloatPanelId(null);
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [floatPanelId, isMobile, fullscreen, activeLightbox, activeEntity, pendingLink, controller.tool, setFloatPanelId]);

  if (!board || !conversationId || !floatPanelId || !panel) return null;

  const surfaceBg = resolveBoardSurfaceBg(resolvedTheme, "--rk-surface", hostTheme.isDark);

  const runtimeNode = (
    <BoardRuntimeFrame
      conversationId={conversationId}
      board={board}
      mode="float"
      panelId={floatPanelId}
      vars={resolvedTheme.vars}
      labels={labels}
      icons={icons}
      inlineAssets={inlineAssets}
      frameOwner={frameOwner}
      updating={board.status.maintaining}
      pointerBlocked={interacting}
      pendingMapTarget={
        pendingMapTarget && (!pendingMapTarget.panelId || pendingMapTarget.panelId === floatPanelId)
          ? pendingMapTarget
          : null
      }
      onMapTargetHandled={clearPendingMapTarget}
      onEscape={controller.dismissBoardLayer}
      onMessage={(msg) => handleBridgeMessage(msg, "float")}
    />
  );

  if (isMobile) {
    return (
      <Dialog open onOpenChange={(open) => { if (!open) setFloatPanelId(null); }}>
        <DialogContent
          showCloseButton={false}
          className="flex h-[78vh] w-[95vw] max-w-none flex-col gap-0 overflow-hidden p-0"
          style={surfaceBg ? { backgroundColor: surfaceBg } : undefined}
        >
          <DialogTitle className="sr-only">{panel.title || board.name}</DialogTitle>
          <div className="flex h-10 shrink-0 items-center gap-1 border-b px-3">
            <span className="min-w-0 flex-1 truncate text-sm font-medium">{panel.title}</span>
            <Button
              type="button"
              variant="ghost"
              size="icon-sm"
              aria-label={t("float.openFullBoard")}
              title={t("float.openFullBoard")}
              onClick={() => openPanelInBoard(floatPanelId)}
            >
              <LayoutDashboard className="size-4" />
            </Button>
            <Button
              type="button"
              variant="ghost"
              size="icon-sm"
              aria-label={t("float.close")}
              title={t("float.close")}
              onClick={() => setFloatPanelId(null)}
            >
              <X className="size-4" />
            </Button>
          </div>
          <div className="min-h-0 flex-1">{runtimeNode}</div>
        </DialogContent>
      </Dialog>
    );
  }

  const startDrag = (event: React.PointerEvent<HTMLDivElement>) => {
    if (maximized || event.button !== 0) return;
    if ((event.target as HTMLElement)?.closest("button")) return;
    event.preventDefault();
    const startX = event.clientX;
    const startY = event.clientY;
    const startRect = rect;
    setInteracting(true);

    const onMove = (moveEvent: PointerEvent) => {
      setRect(
        clampRect({
          ...startRect,
          x: startRect.x + (moveEvent.clientX - startX),
          y: startRect.y + (moveEvent.clientY - startY),
        }),
      );
    };
    const onUp = () => {
      setInteracting(false);
      window.removeEventListener("pointermove", onMove);
      window.removeEventListener("pointerup", onUp);
      window.removeEventListener("pointercancel", onUp);
    };
    window.addEventListener("pointermove", onMove);
    window.addEventListener("pointerup", onUp);
    window.addEventListener("pointercancel", onUp);
  };

  const startResize = (event: React.PointerEvent<HTMLDivElement>) => {
    if (maximized || event.button !== 0) return;
    event.preventDefault();
    event.stopPropagation();
    const startX = event.clientX;
    const startY = event.clientY;
    const startRect = rect;
    setInteracting(true);

    const onMove = (moveEvent: PointerEvent) => {
      setRect(
        clampRect({
          ...startRect,
          w: startRect.w + (moveEvent.clientX - startX),
          h: startRect.h + (moveEvent.clientY - startY),
        }),
      );
    };
    const onUp = () => {
      setInteracting(false);
      window.removeEventListener("pointermove", onMove);
      window.removeEventListener("pointerup", onUp);
      window.removeEventListener("pointercancel", onUp);
    };
    window.addEventListener("pointermove", onMove);
    window.addEventListener("pointerup", onUp);
    window.addEventListener("pointercancel", onUp);
  };

  const content = (
    <div
      className={cn(
        "fixed z-40 flex flex-col overflow-hidden border bg-card shadow-xl",
        maximized ? "inset-3 rounded-xl" : "rounded-2xl",
      )}
      style={{
        ...(maximized
          ? {}
          : {
              left: `${rect.x}px`,
              top: `${rect.y}px`,
              width: `${rect.w}px`,
              height: `${rect.h}px`,
            }),
        ...(surfaceBg ? { backgroundColor: surfaceBg } : {}),
      }}
      data-testid="board-float-window"
    >
      <div
        className={cn(
          "flex h-9 shrink-0 items-center gap-1 border-b px-2.5 select-none",
          !maximized && "cursor-move",
        )}
        onPointerDown={startDrag}
      >
        <span className="min-w-0 flex-1 truncate text-xs font-semibold">{panel.title}</span>
        <Button
          type="button"
          variant="ghost"
          size="icon-sm"
          className="size-7"
          aria-label={t("float.openFullBoard")}
          title={t("float.openFullBoard")}
          onClick={() => openPanelInBoard(floatPanelId)}
        >
          <LayoutDashboard className="size-3.5" />
        </Button>
        <Button
          type="button"
          variant="ghost"
          size="icon-sm"
          className="size-7"
          aria-label={t(maximized ? "float.restore" : "float.maximize")}
          title={t(maximized ? "float.restore" : "float.maximize")}
          onClick={() => setMaximized((prev) => !prev)}
        >
          {maximized ? <Minimize2 className="size-3.5" /> : <Maximize2 className="size-3.5" />}
        </Button>
        <Button
          type="button"
          variant="ghost"
          size="icon-sm"
          className="size-7"
          aria-label={t("float.close")}
          title={t("float.close")}
          onClick={() => setFloatPanelId(null)}
        >
          <X className="size-3.5" />
        </Button>
      </div>

      <div className="relative min-h-0 flex-1">
        {runtimeNode}
        {!maximized ? (
          <div
            role="presentation"
            aria-hidden
            onPointerDown={startResize}
            className="absolute right-0 bottom-0 flex size-5 cursor-nwse-resize items-end justify-end pr-0.5 pb-0.5 text-[10px] leading-none text-muted-foreground/60 select-none hover:text-foreground"
          >
            ◢
          </div>
        ) : null}
      </div>
    </div>
  );
  if (!fullscreen) return content;
  return fullscreenHost ? createPortal(content, fullscreenHost) : null;
}
