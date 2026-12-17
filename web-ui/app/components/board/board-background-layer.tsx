import { BoardRuntimeFrame } from "~/components/board/board-runtime-frame";
import type { BoardController } from "~/hooks/use-board";

export function BoardBackgroundLayer({
  controller,
  suppressed = false,
}: {
  controller: BoardController;
  /** True when ReadingSurface is rendering a user custom background image (which board ambient must never replace). */
  suppressed?: boolean;
}) {
  const {
    conversationId,
    board,
    icons,
    inlineAssets,
    frameOwner,
    hostTheme,
    resolvedTheme,
    labels,
    hasBackgroundPanel,
  } = controller;

  if (
    suppressed ||
    hostTheme.isAmoled ||
    !conversationId ||
    !board ||
    board.settings.backgroundMode !== "AMBIENT" ||
    !hasBackgroundPanel
  ) {
    return null;
  }

  const opacity = Math.max(0.05, Math.min(1, board.settings.backgroundOpacity));

  return (
    <div
      aria-hidden
      className="pointer-events-none absolute inset-0 z-0 overflow-hidden"
      style={{ opacity }}
      data-testid="board-background-layer"
    >
      <BoardRuntimeFrame
        conversationId={conversationId}
        board={board}
        mode="background"
        vars={resolvedTheme.vars}
        labels={labels}
        icons={icons}
        inlineAssets={inlineAssets}
        frameOwner={frameOwner}
        paused
        readOnly
        pointerBlocked
      />
    </div>
  );
}
