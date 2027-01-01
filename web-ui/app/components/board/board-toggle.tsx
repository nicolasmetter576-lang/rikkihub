import { LayoutDashboard, LoaderCircle, RefreshCw } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Button } from "~/components/ui/button";
import type { BoardController } from "~/hooks/use-board";
import { cn } from "~/lib/utils";

export function BoardToggle({ controller }: { controller: BoardController }) {
  const { t } = useTranslation("common");
  const { board, paneOpen, setPaneOpen, hasUpdate } = controller;
  if (!controller.conversationId && !controller.home) return null;
  if (!board) {
    const label = t(controller.error ? "chat_core.board_retry" : "chat_core.board_start");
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
        <span className="hidden sm:inline">{t("chat_core.board_title")}</span>
      </Button>
    );
  }
  const maintaining = board.status.maintaining;
  const stale = board.status.stale;
  const label = paneOpen ? t("chat_core.board_close") : t("chat_core.board_open");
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
      <span className="hidden truncate sm:inline">{t("chat_core.board_title")}</span>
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
