import * as React from "react";
import { Check, ChevronRight, Copy } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import { copyTextToClipboard } from "~/lib/clipboard";
import { cn } from "~/lib/utils";
import type { ContextDisplayNote } from "~/lib/context-display";

export function ContextCollapsedMessages({
  groupKey,
  messageIds,
  count,
  expanded,
  onToggle,
  children,
}: {
  groupKey: string;
  messageIds: readonly string[];
  count: number;
  expanded: boolean;
  onToggle: (trigger: HTMLButtonElement) => void;
  children?: React.ReactNode;
}) {
  const { t } = useTranslation("message");
  const contentId = React.useId();

  return (
    <div
      data-testid="context-collapsed-messages"
      className="w-full"
    >
      <button
        type="button"
        aria-expanded={expanded}
        aria-controls={contentId}
        data-testid="context-collapsed-messages-toggle"
        data-context-collapsed-group={groupKey}
        data-context-collapsed-ids={messageIds.join(",")}
        data-context-scroll-anchor={`collapsed:${groupKey}`}
        onClick={(event) => onToggle(event.currentTarget)}
        className="flex w-full items-center gap-2 border-y border-border/70 px-1 py-2.5 text-left text-[13px] text-muted-foreground transition-colors hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:rounded-md"
      >
        <ChevronRight
          aria-hidden="true"
          className={cn("size-3.5 shrink-0 transition-transform duration-150", expanded && "rotate-90")}
        />
        <span className="min-w-0 truncate">
          {expanded
            ? t("context_display.collapse_messages", { count })
            : t("context_display.collapsed_messages", { count })}
        </span>
      </button>
      {expanded && (
        <div
          id={contentId}
          data-testid="context-collapsed-messages-body"
          className="mt-3 flex flex-col gap-4 border-l-2 border-border pl-3"
        >
          {children}
        </div>
      )}
    </div>
  );
}

export function ContextCollapsedParts({
  toolCount,
  expanded,
  onToggle,
  children,
}: {
  toolCount: number;
  expanded: boolean;
  onToggle: (trigger: HTMLButtonElement) => void;
  children?: React.ReactNode;
}) {
  const { t } = useTranslation("message");
  const contentId = React.useId();
  const label =
    toolCount > 0
      ? expanded
        ? t("context_display.collapse_steps", { count: toolCount })
        : t("context_display.collapsed_steps", { count: toolCount })
      : expanded
        ? t("context_display.collapse_parts")
        : t("context_display.collapsed_parts");

  return (
    <div data-testid="context-collapsed-parts" className="w-full min-w-0">
      <button
        type="button"
        aria-expanded={expanded}
        aria-controls={contentId}
        data-testid="context-collapsed-parts-toggle"
        onClick={(event) => onToggle(event.currentTarget)}
        className="flex w-full items-center gap-1.5 rounded-md px-1 py-1.5 text-left text-xs text-muted-foreground transition-colors hover:bg-muted/50 hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
      >
        <ChevronRight
          aria-hidden="true"
          className={cn("size-3.5 shrink-0 transition-transform duration-150", expanded && "rotate-90")}
        />
        <span className="min-w-0 truncate">{label}</span>
      </button>
      {expanded && (
        <div
          id={contentId}
          data-testid="context-collapsed-parts-body"
          className="mt-1 flex flex-col gap-2 border-l-2 border-border pl-3"
        >
          {children}
        </div>
      )}
    </div>
  );
}

export function ContextShortenedToggle({
  showingOriginal,
  onToggle,
  stopPropagation = false,
  className,
}: {
  showingOriginal: boolean;
  onToggle: (trigger: HTMLButtonElement) => void;
  stopPropagation?: boolean;
  className?: string;
}) {
  const { t } = useTranslation("message");
  return (
    <button
      type="button"
      aria-pressed={showingOriginal}
      data-testid="context-shortened-toggle"
      onClick={(event) => {
        if (stopPropagation) event.stopPropagation();
        onToggle(event.currentTarget);
      }}
      className={cn(
        "inline-flex w-fit items-center rounded py-0.5 text-xs font-medium text-primary hover:underline focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring",
        className,
      )}
    >
      {showingOriginal
        ? t("context_display.original_show_shortened")
        : t("context_display.shortened_show_original")}
    </button>
  );
}

export function ContextNoteCard({ note }: { note: ContextDisplayNote }) {
  const { t } = useTranslation("message");
  const [copied, setCopied] = React.useState(false);
  const copyTimerRef = React.useRef<number>(0);

  React.useEffect(() => () => window.clearTimeout(copyTimerRef.current), []);

  const handleCopy = async () => {
    try {
      await copyTextToClipboard(note.text);
      window.clearTimeout(copyTimerRef.current);
      setCopied(true);
      copyTimerRef.current = window.setTimeout(() => setCopied(false), 2000);
    } catch {
      setCopied(false);
      toast.error(t("chat_message.copy_failed"));
    }
  };

  return (
    <section
      aria-label={t("context_display.note_title")}
      data-testid="context-note-card"
      data-context-note-id={note.id}
      data-context-note-after={note.after ?? ""}
      data-context-scroll-anchor={`note:${note.id}`}
      className="w-full min-w-0 rounded-xl border border-primary/20 bg-primary/[0.08] px-3.5 py-2.5 text-sm dark:border-primary/25 dark:bg-primary/[0.15]"
    >
      <div className="flex items-center justify-between gap-2">
        <span className="text-xs font-semibold text-primary">
          {t("context_display.note_title")}
        </span>
        <Button
          type="button"
          size="icon-xs"
          variant="ghost"
          aria-label={t("context_display.copy_note")}
          title={t("context_display.copy_note")}
          data-testid="context-note-copy"
          onClick={() => void handleCopy()}
          className="text-primary/80 hover:text-primary"
        >
          {copied ? <Check className="size-3.5" /> : <Copy className="size-3.5" />}
        </Button>
      </div>
      <div className="mt-1 select-text whitespace-pre-wrap break-words leading-relaxed text-foreground [overflow-wrap:anywhere]">
        {note.text}
      </div>
    </section>
  );
}
