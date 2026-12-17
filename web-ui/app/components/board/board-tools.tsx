import * as React from "react";
import { History, Library, PencilLine, Settings2, Share2, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { BoardEditor, BoardHistory } from "~/components/board/board-editor";
import { BoardManagement } from "~/components/board/board-management";
import { Button } from "~/components/ui/button";
import { Sheet, SheetContent, SheetTitle } from "~/components/ui/sheet";
import type { BoardController } from "~/hooks/use-board";
import { cn } from "~/lib/utils";

const tools = [
  ["edit", PencilLine],
  ["history", History],
  ["library", Library],
  ["settings", Settings2],
  ["share", Share2],
] as const;

export function BoardToolBar({ controller }: { controller: BoardController }) {
  const { t } = useTranslation("board");
  return (
    <div className="@container flex shrink-0 items-center gap-0.5 border-b px-1 py-0.5">
      {tools.map(([key, Icon]) => (
        <Button
          key={key}
          size="sm"
          variant={key === controller.tool ? "secondary" : "ghost"}
          className={cn(
            "h-8 min-w-0 flex-auto gap-1 px-1 text-xs has-[>svg]:px-1",
            key === controller.tool && "text-primary",
          )}
          aria-pressed={key === controller.tool}
          onClick={() => controller.setTool(key)}
          data-testid={`board-tool-${key}`}
        >
          <Icon className="hidden size-3.5 @[400px]:block" />
          <span className="truncate">{t(`tools.${key}`)}</span>
        </Button>
      ))}
    </div>
  );
}

export function BoardTools({ controller }: { controller: BoardController }) {
  const { t } = useTranslation("board");
  const { conversationId, board, tool, setTool } = controller;
  const scroller = React.useRef<HTMLDivElement>(null);
  const position = React.useRef<Record<string, number>>({});
  const scope = JSON.stringify([conversationId, board?.id, board?.settings.revealHidden]);
  React.useLayoutEffect(() => {
    position.current = {};
  }, [scope]);
  React.useLayoutEffect(() => {
    const node = scroller.current;
    if (!node || !tool) return;
    node.scrollTop = position.current[tool] ?? 0;
    return () => {
      position.current[tool] = node.scrollTop;
    };
  }, [tool, scope]);

  if ((!conversationId && !controller.home) || !tool || (!board && tool !== "library")) return null;
  return (
    <Sheet
      open
      onOpenChange={(open) => {
        if (!open) setTool(null);
      }}
    >
      <SheetContent
        key={scope}
        side="right"
        aria-describedby={undefined}
        showCloseButton={false}
        className="h-dvh w-full gap-0 p-0 sm:max-w-[min(94vw,600px)]"
        data-testid="board-tools"
      >
        <div className="flex h-11 shrink-0 items-center gap-2 border-b pr-1 pl-3">
          <SheetTitle className="shrink-0 text-sm">
            {board ? t(`tools.${tool}`) : t("tools.start")}
          </SheetTitle>
          <span className="min-w-0 flex-1 truncate text-xs text-muted-foreground">
            {board?.name}
          </span>
          {board && (
            <Button
              type="button"
              size="sm"
              variant="ghost"
              className="h-7 gap-1 px-2 text-xs"
              disabled={controller.settingsBusy}
              title={t(
                board.settings.revealHidden ? "toolbar.gmToggleToPlayer" : "toolbar.gmToggleToGm",
              )}
              onClick={() => void controller.setRevealHidden(!board.settings.revealHidden)}
            >
              {t(board.settings.revealHidden ? "toolbar.gmView" : "toolbar.playerView")}
            </Button>
          )}
          <Button
            size="icon-sm"
            variant="ghost"
            aria-label={t("tools.close")}
            onClick={() => setTool(null)}
          >
            <X className="size-4" />
          </Button>
        </div>
        {board && <BoardToolBar controller={controller} />}
        <div className="min-h-0 flex-1 overflow-y-auto overscroll-contain" ref={scroller}>
          {tool === "edit" ? (
            <BoardEditor controller={controller} />
          ) : tool === "history" ? (
            <BoardHistory controller={controller} />
          ) : (
            <BoardManagement controller={controller} section={tool} />
          )}
        </div>
      </SheetContent>
    </Sheet>
  );
}
