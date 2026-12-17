import * as React from "react";
import { ChevronDown, ChevronUp, LoaderCircle, Maximize2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import { BoardRuntimeFrame } from "~/components/board/board-runtime-frame";
import type { BoardController } from "~/hooks/use-board";
import { resolveBoardDockHeightPx, resolveDockVars } from "~/lib/board-theme";
import { cn } from "~/lib/utils";

export function BoardDock({ controller }: { controller: BoardController }) {
  const { t } = useTranslation("board");
  const {
    conversationId,
    board,
    icons,
    inlineAssets,
    frameOwner,
    resolvedTheme,
    labels,
    hasDock,
    hasCustomDock,
    paneOpen,
    setPaneOpen,
    dockMetrics,
    hasUpdate,
    setDockCollapsed,
    handleBridgeMessage,
  } = controller;

  const [viewportHeight, setViewportHeight] = React.useState(
    () => (typeof window !== "undefined" ? window.innerHeight : 800),
  );

  React.useEffect(() => {
    if (typeof window === "undefined") return;
    const onResize = () => setViewportHeight(window.innerHeight);
    window.addEventListener("resize", onResize);
    return () => window.removeEventListener("resize", onResize);
  }, []);

  const dockVars = React.useMemo(
    () =>
      board
        ? resolveDockVars(resolvedTheme.vars, board.settings, viewportHeight)
        : resolvedTheme.vars,
    [board, resolvedTheme.vars, viewportHeight],
  );

  if (!board || !conversationId || !board.settings.dockEnabled || !hasDock || paneOpen) {
    return null;
  }

  const dockHeightPx = resolveBoardDockHeightPx({
    settings: board.settings,
    theme: board.payload.theme,
    availableHeightPx: viewportHeight,
    measuredHeightPx: dockMetrics.heightPx,
    requestedHeightPx: dockMetrics.requestedHeightPx,
    hasContent: dockMetrics.hasContent,
    pendingFrames: dockMetrics.pendingFrames,
    hasCustomDockContent: hasCustomDock,
  });

  const collapsed = board.layout.dockCollapsed || dockHeightPx === null;
  const maintaining = board.status.maintaining;
  const stale = board.status.stale;

  if (collapsed) {
    return (
      <div className="mx-auto mb-1 w-full max-w-3xl px-4" data-testid="board-dock-handle">
        <div className="flex h-[18px] items-center justify-center gap-2">
          <button
            type="button"
            className="group flex h-full items-center gap-1.5 rounded-full px-3 text-[11px] text-muted-foreground transition-colors hover:bg-muted/70 hover:text-foreground"
            title={t("dock.expand")}
            aria-label={t("dock.expand")}
            onClick={() => {
              if (board.layout.dockCollapsed) {
                setDockCollapsed(false);
              } else {
                setPaneOpen(true);
              }
            }}
            onDoubleClick={() => setPaneOpen(true)}
          >
            <span className="h-1 w-8 rounded-full bg-muted-foreground/40 transition-colors group-hover:bg-primary/70" />
            {maintaining ? <LoaderCircle className="size-3 animate-spin text-primary" /> : null}
            {!maintaining && (hasUpdate || stale) ? (
              <span
                className={cn(
                  "size-1.5 rounded-full",
                  hasUpdate ? "bg-primary" : "bg-amber-500",
                )}
              />
            ) : null}
            <ChevronUp className="size-3 opacity-70" />
          </button>
        </div>
      </div>
    );
  }

  const dockStyle = (board.settings.dockStyle || "card").toLowerCase();
  const containerStyleClass =
    dockStyle === "pill"
      ? cn(
          dockHeightPx <= 56 ? "rounded-[22px]" : "rounded-2xl",
          "border border-primary/25 bg-card/95 shadow-xs",
        )
      : dockStyle === "glass"
        ? "rounded-2xl border border-foreground/15 bg-card/80 backdrop-blur-sm shadow-xs"
        : dockStyle === "bare"
          ? "rounded-xl bg-transparent"
          : "rounded-[14px] border border-border/70 bg-card/92 shadow-xs";

  return (
    <div className="mx-auto mb-1.5 w-full max-w-3xl px-4" data-testid="board-dock">
      <div className={cn("group relative overflow-hidden transition-[height] duration-150", containerStyleClass)}>
        <div style={{ height: `${dockHeightPx}px` }} className="w-full overflow-hidden [@media(hover:none)]:pr-14">
          <BoardRuntimeFrame
            conversationId={conversationId}
            board={board}
            mode="dock"
            scrollDock={false}
            vars={dockVars}
            labels={labels}
            icons={icons}
            inlineAssets={inlineAssets}
            frameOwner={frameOwner}
            updating={maintaining}
            onMessage={(msg) => handleBridgeMessage(msg, "dock")}
          />
        </div>

        <div className="pointer-events-none absolute top-0.5 right-1 flex items-center gap-0.5 opacity-0 [@media(hover:none)]:opacity-100 transition-opacity group-hover:opacity-100 focus-within:opacity-100">
          {maintaining ? (
            <span
              className="pointer-events-auto inline-flex size-6 items-center justify-center rounded-md bg-background/80 text-primary"
              title={t("dock.updating")}
            >
              <LoaderCircle className="size-3 animate-spin" />
            </span>
          ) : hasUpdate || stale ? (
            <span
              className={cn(
                "pointer-events-auto mr-0.5 size-2 rounded-full",
                hasUpdate ? "bg-primary" : "bg-amber-500",
              )}
              title={t(hasUpdate ? "dock.newUpdate" : "dock.stale")}
            />
          ) : null}
          <button
            type="button"
            className="pointer-events-auto inline-flex size-6 items-center justify-center rounded-md bg-background/80 text-muted-foreground shadow-2xs hover:bg-background hover:text-foreground"
            title={t("dock.openBoard")}
            aria-label={t("dock.openBoard")}
            onClick={() => setPaneOpen(true)}
          >
            <Maximize2 className="size-3" />
          </button>
          <button
            type="button"
            className="pointer-events-auto inline-flex size-6 items-center justify-center rounded-md bg-background/80 text-muted-foreground shadow-2xs hover:bg-background hover:text-foreground"
            title={t("dock.collapse")}
            aria-label={t("dock.collapse")}
            onClick={() => setDockCollapsed(true)}
          >
            <ChevronDown className="size-3" />
          </button>
        </div>
      </div>
    </div>
  );
}
