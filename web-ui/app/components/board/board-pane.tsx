import * as React from "react";
import {
  Eye,
  EyeOff,
  LayoutDashboard,
  LoaderCircle,
  Lock,
  Maximize2,
  Minimize2,
  RefreshCw,
  Square,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { BoardToolBar } from "~/components/board/board-tools";
import { BoardRuntimeFrame } from "~/components/board/board-runtime-frame";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogTitle } from "~/components/ui/dialog";
import { Sheet, SheetContent, SheetTitle } from "~/components/ui/sheet";
import type { BoardController } from "~/hooks/use-board";
import type { BoardPaneMode } from "~/lib/board-bridge";
import { resolveBoardSurfaceBg, resolveDockVars } from "~/lib/board-theme";
import { cn } from "~/lib/utils";

export function BoardToggle({ controller }: { controller: BoardController }) {
  const { t } = useTranslation("board");
  const { board, paneOpen, setPaneOpen, hasUpdate } = controller;
  if (!controller.conversationId && !controller.home) return null;
  if (!board) {
    const label = t(controller.error ? "banner.retry" : "tools.start");
    return (
      <Button
        variant="ghost"
        size="sm"
        className="h-8 gap-1 px-2"
        title={label}
        aria-label={label}
        disabled={controller.loading}
        data-testid="board-toggle-button"
        onClick={() =>
          controller.error ? void controller.refetch() : controller.setTool("library")
        }
      >
        {controller.loading ? (
          <LoaderCircle className="size-4 animate-spin" />
        ) : controller.error ? (
          <RefreshCw className="size-4" />
        ) : (
          <LayoutDashboard className="size-4" />
        )}
        <span className="hidden sm:inline">{t("title")}</span>
      </Button>
    );
  }
  const maintaining = board.status.maintaining;
  const stale = board.status.stale;
  const label = paneOpen ? t("closeBoard") : t("openBoard");
  return (
    <Button
      ref={controller.boardToggle}
      type="button"
      variant={paneOpen ? "secondary" : "ghost"}
      size="sm"
      className="relative h-8 max-w-36 shrink-0 gap-1 px-2"
      title={board.name ? `${label} · ${board.name}` : label}
      aria-label={label}
      aria-expanded={paneOpen}
      data-testid="board-toggle-button"
      onClick={() => setPaneOpen(!paneOpen)}
    >
      {maintaining ? (
        <LoaderCircle className="size-4 animate-spin text-primary" />
      ) : (
        <LayoutDashboard className="size-4" />
      )}
      <span className="hidden truncate sm:inline">{t("title")}</span>
      {!paneOpen && (hasUpdate || stale) ? (
        <span
          className={cn(
            "absolute top-1 right-1 size-2 rounded-full",
            hasUpdate ? "bg-primary" : "bg-amber-500",
          )}
        />
      ) : null}
    </Button>
  );
}

export interface BoardPaneProps {
  controller: BoardController;
  canFullscreen?: boolean;
  onMaintain?: () => void;
  onStopMaintain?: () => void;
  maintainBusy?: boolean;
  className?: string;
}

export function BoardPaneContent({
  controller,
  canFullscreen = true,
  onMaintain,
  onStopMaintain,
  maintainBusy = false,
  className,
}: BoardPaneProps) {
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
    hasDock,
    hasTray,
    paneMode,
    setPaneMode,
    fullscreen,
    setFullscreen,
    setPaneOpen,
    settingsBusy,
    setRevealHidden,
    dismissElsewhere,
    panelError,
    clearPanelError,
    pendingFocusEntityId,
    clearPendingFocusEntity,
    pendingMapTarget,
    clearPendingMapTarget,
    pendingPanelId,
    clearPendingPanelId,
    handleBridgeMessage,
  } = controller;

  const viewportHeight = typeof window !== "undefined" ? window.innerHeight : 800;
  const dockVars = React.useMemo(
    () =>
      board
        ? resolveDockVars(resolvedTheme.vars, board.settings, viewportHeight)
        : resolvedTheme.vars,
    [board, resolvedTheme.vars, viewportHeight],
  );

  if (!board || !conversationId) return null;

  const revealHidden = board.settings.revealHidden;
  const maintaining = board.status.maintaining;
  const stale = board.status.stale;
  const canMaintain = board.status.canMaintain && !board.locked && Boolean(onMaintain);
  const showTabs = hasTray || hasDock;
  const surfaceBg = resolveBoardSurfaceBg(resolvedTheme, "--rk-bg", hostTheme.isDark);

  const tabOptions: { mode: BoardPaneMode; label: string }[] = [
    { mode: "focus", label: t("tabs.all") },
    ...(hasTray ? [{ mode: "tray" as const, label: t("tabs.tray") }] : []),
    ...(hasDock ? [{ mode: "dock" as const, label: t("tabs.dock") }] : []),
  ];

  const effectiveVars = paneMode === "dock" ? dockVars : resolvedTheme.vars;
  const trayView = paneMode === "tray" ? "tray" : "auto";

  return (
    <div
      className={cn("flex h-full min-h-0 flex-1 flex-col bg-background", className)}
      style={surfaceBg ? { backgroundColor: surfaceBg } : undefined}
      data-testid="board-pane"
      onKeyDown={(event) => {
        if (
          event.key === "Escape" && !event.defaultPrevented && !event.nativeEvent.isComposing &&
          controller.mapEditorBack && !fullscreen && canFullscreen
        ) {
          event.preventDefault();
          controller.dismissBoardLayer();
        }
      }}
    >
      <div className="flex h-[45px] shrink-0 items-center gap-1 border-b px-2">
        <div className="flex min-w-0 flex-1 items-center gap-1.5">
          <LayoutDashboard className="size-4 shrink-0 text-primary" />
          <span className="min-w-0 truncate text-sm font-medium" title={board.name}>
            {board.name}
          </span>
          {board.locked ? (
            <span
              className="inline-flex shrink-0 items-center text-muted-foreground"
              title={t("toolbar.locked")}
            >
              <Lock className="size-3.5" />
            </span>
          ) : null}
        </div>

        <Button
          type="button"
          variant={revealHidden ? "secondary" : "ghost"}
          size="icon-sm"
          disabled={settingsBusy}
          aria-pressed={revealHidden}
          aria-label={t(revealHidden ? "toolbar.gmToggleToPlayer" : "toolbar.gmToggleToGm")}
          title={t(revealHidden ? "toolbar.gmToggleToPlayer" : "toolbar.gmToggleToGm")}
          data-testid="board-gm-toggle"
          onClick={() =>
            controller.mapEditorBack
              ? controller.mapEditorBack.back()
              : void setRevealHidden(!revealHidden)
          }
        >
          {revealHidden ? (
            <Eye className="size-4 text-primary" />
          ) : (
            <EyeOff className="size-4 text-muted-foreground" />
          )}
        </Button>

        {canMaintain ? (
          maintaining && onStopMaintain ? (
            <Button
              type="button"
              variant="ghost"
              size="icon-sm"
              disabled={maintainBusy}
              aria-label={t("toolbar.stopUpdating")}
              title={t("toolbar.stopUpdating")}
              onClick={onStopMaintain}
            >
              <Square className="size-3.5 fill-current text-destructive" />
            </Button>
          ) : (
            <Button
              type="button"
              variant="ghost"
              size="icon-sm"
              className="relative"
              disabled={maintainBusy || maintaining}
              aria-label={t(stale ? "toolbar.staleUpdate" : "toolbar.update")}
              title={t(stale ? "toolbar.staleUpdate" : "toolbar.update")}
              onClick={onMaintain}
            >
              {maintaining ? (
                <LoaderCircle className="size-4 animate-spin text-primary" />
              ) : (
                <RefreshCw className="size-4" />
              )}
              {stale && !maintaining ? (
                <span className="absolute top-1 right-1 size-1.5 rounded-full bg-amber-500" />
              ) : null}
            </Button>
          )
        ) : null}

        {canFullscreen ? (
          <Button
            ref={controller.fullscreenButton}
            type="button"
            variant="ghost"
            size="icon-sm"
            aria-label={t(fullscreen ? "toolbar.exitFullscreen" : "toolbar.fullscreen")}
            title={t(fullscreen ? "toolbar.exitFullscreen" : "toolbar.fullscreen")}
            onClick={() =>
              controller.mapEditorBack
                ? controller.mapEditorBack.back()
                : setFullscreen(!fullscreen)
            }
          >
            {fullscreen ? <Minimize2 className="size-4" /> : <Maximize2 className="size-4" />}
          </Button>
        ) : null}

        <Button
          type="button"
          variant="ghost"
          size="icon-sm"
          aria-label={t("closeBoard")}
          title={t("closeBoard")}
          onClick={() => setPaneOpen(false)}
        >
          <X className="size-4" />
        </Button>
      </div>

      {!controller.mapEditorBack && <BoardToolBar controller={controller} />}
      {showTabs && !controller.mapEditorBack ? (
        <div className="flex shrink-0 items-center border-b px-1" role="tablist">
          {tabOptions.map((option) => {
            const active = paneMode === option.mode;
            return (
              <button
                key={option.mode}
                type="button"
                role="tab"
                aria-selected={active}
                className={cn(
                  "flex-1 truncate px-2 py-1.5 text-xs transition-colors",
                  active
                    ? "border-b-2 border-primary font-semibold text-primary"
                    : "text-muted-foreground hover:text-foreground",
                )}
                onClick={() => {
                  setPaneMode(option.mode);
                  if (hasTray && option.mode !== "dock") {
                    void controller.patchLayout({
                      trayView: option.mode === "tray" ? "tray" : "all",
                    });
                  }
                }}
              >
                {option.label}
              </button>
            );
          })}
        </div>
      ) : null}

      {board.updatedElsewhere ? (
        <div
          role="status"
          className="flex shrink-0 items-center justify-between gap-2 border-b bg-secondary/70 px-3 py-1.5 text-xs"
        >
          <span className="min-w-0 flex-1 truncate">{t("banner.updatedElsewhere")}</span>
          <Button
            type="button"
            variant="ghost"
            size="sm"
            className="h-6 px-2 text-xs"
            onClick={() => void dismissElsewhere()}
          >
            {t("banner.dismiss")}
          </Button>
        </div>
      ) : null}

      {panelError ? (
        <div
          role="alert"
          className="flex shrink-0 items-center justify-between gap-2 border-b border-destructive/20 bg-destructive/10 px-3 py-1.5 text-xs text-destructive"
        >
          <span className="min-w-0 flex-1 truncate">
            {t("banner.panelError", { panelId: panelError.panelId, message: panelError.message })}
          </span>
          <button
            type="button"
            aria-label={t("banner.dismiss")}
            onClick={clearPanelError}
            className="shrink-0 rounded p-0.5 hover:bg-destructive/15"
          >
            <X className="size-3.5" />
          </button>
        </div>
      ) : null}

      <div className="relative min-h-0 flex-1">
        {panels.length === 0 ? (
          <div className="flex h-full items-center justify-center p-6 text-center text-sm text-muted-foreground">
            {t("empty")}
          </div>
        ) : (
          <BoardRuntimeFrame
            conversationId={conversationId}
            board={board}
            mode={paneMode}
            trayView={trayView}
            scrollDock={paneMode === "dock"}
            vars={effectiveVars}
            labels={labels}
            icons={icons}
            inlineAssets={inlineAssets}
            frameOwner={frameOwner}
            updating={maintaining}
            pendingMapEdit={controller.pendingMapEdit}
            onMapEditHandled={controller.clearPendingMapEdit}
            onMapEditorChange={controller.setMapEditorBack}
            onEscape={
              fullscreen || !canFullscreen || controller.floatPanelId
                ? controller.dismissBoardLayer
                : undefined
            }
            pendingFocusEntityId={pendingFocusEntityId}
            onFocusEntityHandled={clearPendingFocusEntity}
            pendingMapTarget={pendingMapTarget}
            onMapTargetHandled={clearPendingMapTarget}
            pendingPanelId={pendingPanelId}
            onPanelIdHandled={clearPendingPanelId}
            onMessage={(msg) => handleBridgeMessage(msg, paneMode)}
          />
        )}
      </div>
    </div>
  );
}

export function BoardPaneSheet({
  controller,
  onMaintain,
  onStopMaintain,
  maintainBusy,
}: Omit<BoardPaneProps, "canFullscreen" | "className">) {
  const { t } = useTranslation("board");
  const { board, paneOpen, setPaneOpen } = controller;
  if (!board) return null;
  return (
    <Sheet open={paneOpen} onOpenChange={setPaneOpen}>
      <SheetContent
        side="right"
        showCloseButton={false}
        className="w-[min(560px,95vw)] gap-0 p-0 sm:max-w-none"
      >
        <SheetTitle className="sr-only">{board.name || t("title")}</SheetTitle>
        <BoardPaneContent
          controller={controller}
          canFullscreen={false}
          onMaintain={onMaintain}
          onStopMaintain={onStopMaintain}
          maintainBusy={maintainBusy}
        />
      </SheetContent>
    </Sheet>
  );
}

export function BoardFullscreenOverlay({
  controller,
  onMaintain,
  onStopMaintain,
  maintainBusy,
}: Omit<BoardPaneProps, "canFullscreen" | "className">) {
  const { t } = useTranslation("board");
  const { board, paneOpen, fullscreen, fullscreenButton, boardToggle } = controller;
  if (!board || !paneOpen || !fullscreen) return null;

  return (
    <Dialog open onOpenChange={(open) => { if (!open) controller.dismissBoardLayer(); }}>
      <DialogContent
        ref={controller.setFullscreenHost}
        showCloseButton={false}
        aria-describedby={undefined}
        className="flex h-dvh w-full max-w-none flex-col gap-0 rounded-none border-0 p-0 sm:max-w-none"
        data-testid="board-fullscreen-overlay"
        onOpenAutoFocus={(event) => {
          event.preventDefault();
          fullscreenButton.current?.focus({ preventScroll: true });
        }}
        onCloseAutoFocus={(event) => {
          event.preventDefault();
          // The split pane and its button are mounted again when leaving fullscreen.
          if (document.activeElement === document.body) {
            (fullscreenButton.current ?? boardToggle.current)?.focus({ preventScroll: true });
          }
        }}
        onEscapeKeyDown={(event) => { if (event.isComposing) event.preventDefault(); }}
        onKeyDown={(event) => {
          if (event.ctrlKey || event.metaKey) event.stopPropagation();
        }}
      >
        <DialogTitle className="sr-only">{board.name || t("title")}</DialogTitle>
        <BoardPaneContent
          controller={controller}
          canFullscreen
          onMaintain={onMaintain}
          onStopMaintain={onStopMaintain}
          maintainBusy={maintainBusy}
        />
      </DialogContent>
    </Dialog>
  );
}
