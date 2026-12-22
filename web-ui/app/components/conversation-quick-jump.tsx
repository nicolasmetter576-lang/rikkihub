import * as React from "react";
import { useTranslation } from "react-i18next";

import { stopConversationStickToBottom } from "~/components/extended/conversation";
import { Popover, PopoverContent, PopoverTrigger } from "~/components/ui/popover";
import { Tooltip, TooltipContent, TooltipTrigger } from "~/components/ui/tooltip";
import { cn } from "~/lib/utils";
import { useStickToBottomContext } from "use-stick-to-bottom";

export function getConversationMessageAnchorId(messageId: string): string {
  return `message-anchor-${messageId}`;
}

export function scrollToMatch(root: HTMLElement, query: string): boolean {
  const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
  const term = query.toLocaleLowerCase();
  for (let node = walker.nextNode(); node; node = walker.nextNode()) {
    if (!node.textContent?.toLocaleLowerCase().includes(term)) continue;
    const element = node.parentElement;
    if (!element?.getClientRects().length) continue;
    element.scrollIntoView({ block: "center" });
    element.animate([{ backgroundColor: "var(--accent)" }, { backgroundColor: "transparent" }], 1600);
    return true;
  }
  return false;
}

/**
 * Scroll to a rendered message by message id. Retries briefly while the
 * conversation timeline mounts (e.g. right after a route change).
 */
export function scrollToConversationMessage(
  messageId: string,
  options?: { attempts?: number; behavior?: ScrollBehavior; query?: string },
): void {
  if (typeof document === "undefined") return;
  const attempts = options?.attempts ?? 20;
  const behavior = options?.behavior ?? "smooth";

  const tryScroll = (remaining: number) => {
    const anchor = document.getElementById(getConversationMessageAnchorId(messageId));
    if (anchor) {
      stopConversationStickToBottom(anchor);
      if (!options?.query || !scrollToMatch(anchor, options.query)) anchor.scrollIntoView({ behavior, block: "start" });
      return;
    }
    if (remaining <= 0) return;
    window.setTimeout(() => tryScroll(remaining - 1), 100);
  };

  tryScroll(attempts);
}

export interface ConversationQuickJumpItem {
  id: string;
  role: string;
  preview?: string;
}

interface ConversationQuickJumpProps {
  items: ConversationQuickJumpItem[];
}

function getRoleLineClass(role: string): string {
  const normalizedRole = role.toUpperCase();
  if (normalizedRole === "USER") {
    return "bg-primary/35 hover:bg-primary/60";
  }

  if (normalizedRole === "ASSISTANT") {
    return "bg-foreground/25 hover:bg-foreground/50";
  }

  return "bg-muted hover:bg-foreground/40";
}

function getRoleDotClass(role: string): string {
  const normalizedRole = role.toUpperCase();
  if (normalizedRole === "USER") {
    return "bg-primary";
  }

  if (normalizedRole === "ASSISTANT") {
    return "bg-foreground";
  }

  return "bg-foreground/80";
}

function getRoleLabel(
  role: string,
  t: (key: string, options?: Record<string, unknown>) => string,
): string {
  const normalizedRole = role.toUpperCase();
  if (normalizedRole === "USER") return t("quick_jump.role_user");
  if (normalizedRole === "ASSISTANT") return t("quick_jump.role_assistant");
  return t("quick_jump.role_message");
}

export function ConversationQuickJump({ items }: ConversationQuickJumpProps) {
  const { t } = useTranslation();
  const { scrollRef, stopScroll } = useStickToBottomContext();
  const [activeMessageId, setActiveMessageId] = React.useState<string | null>(null);
  const canQuickJump = items.length > 1;
  const [slots, setSlots] = React.useState(1);
  const [opened, setOpened] = React.useState<number>();
  const rail = React.useRef<HTMLDivElement>(null);
  React.useLayoutEffect(() => {
    const viewport = scrollRef.current;
    if (!viewport) return;
    const measure = () => {
      const height = viewport.clientHeight;
      setSlots(Math.max(1, Math.floor((height - 36) / 14)));
    };
    const observer = new ResizeObserver(measure);
    observer.observe(viewport);
    measure();
    return () => observer.disconnect();
  }, [scrollRef]);
  const step = Math.ceil(items.length / slots);
  const activeIndex = React.useMemo(() => {
    if (!activeMessageId) return 0;
    const index = items.findIndex((item) => item.id === activeMessageId);
    return index >= 0 ? index + 1 : 0;
  }, [activeMessageId, items]);

  const resolveActiveMessageId = React.useCallback(() => {
    const scrollElement = scrollRef.current;
    if (!scrollElement || items.length === 0) {
      return items[items.length - 1]?.id ?? null;
    }

    const scrollTopLine = scrollElement.getBoundingClientRect().top + 24;
    let first = 0;
    let last = items.length;
    while (first + 1 < last) {
      const middle = Math.floor((first + last) / 2);
      const anchor = document.getElementById(getConversationMessageAnchorId(items[middle].id));
      if (anchor && anchor.getBoundingClientRect().top <= scrollTopLine) first = middle;
      else last = middle;
    }
    return items[first].id;
  }, [items, scrollRef]);

  React.useEffect(() => {
    if (!canQuickJump) {
      setActiveMessageId(null);
      return;
    }

    const scrollElement = scrollRef.current;
    if (!scrollElement) {
      setActiveMessageId(resolveActiveMessageId());
      return;
    }

    let frameId: number | null = null;
    const updateActive = () => {
      frameId = null;
      const nextActiveId = resolveActiveMessageId();
      setActiveMessageId((prev) => (prev === nextActiveId ? prev : nextActiveId));
    };
    const scheduleUpdate = () => {
      if (frameId !== null) return;
      frameId = window.requestAnimationFrame(updateActive);
    };

    updateActive();
    scrollElement.addEventListener("scroll", scheduleUpdate, { passive: true });
    window.addEventListener("resize", scheduleUpdate);

    return () => {
      scrollElement.removeEventListener("scroll", scheduleUpdate);
      window.removeEventListener("resize", scheduleUpdate);
      if (frameId !== null) {
        window.cancelAnimationFrame(frameId);
      }
    };
  }, [canQuickJump, resolveActiveMessageId, scrollRef]);

  const handleQuickJump = React.useCallback((messageId: string) => {
    const anchor = document.getElementById(getConversationMessageAnchorId(messageId));
    if (!anchor) return;

    stopScroll();
    setOpened(undefined);
    setActiveMessageId(messageId);
    anchor.scrollIntoView({ behavior: "smooth", block: "start" });
  }, [stopScroll]);

  if (!canQuickJump) {
    return null;
  }

  const groups = Math.ceil(items.length / step);
  return (
    <div className="pointer-events-none absolute inset-y-0 left-1/2 z-20 hidden w-full max-w-[52rem] -translate-x-1/2 lg:flex lg:items-center lg:justify-end">
      <div ref={rail} role="toolbar" aria-orientation="vertical" aria-label={t("quick_jump.navigation")}
        className="pointer-events-auto mr-0.5 flex flex-col items-end"
        onKeyDown={event => {
          const markers = rail.current!.querySelectorAll<HTMLButtonElement>("[data-jump-index]");
          const index = Array.from(markers).indexOf(event.target as HTMLButtonElement);
          if (index < 0) return;
          let next: number;
          switch (event.key) {
            case "ArrowUp": next = Math.max(0, index - 1); break;
            case "ArrowDown": next = Math.min(groups - 1, index + 1); break;
            case "Home": next = 0; break;
            case "End": next = groups - 1; break;
            default: return;
          }
          event.preventDefault();
          markers[next].focus();
        }}>
        {Array.from({ length: groups }, (_, group) => {
          const index = group * step;
          const end = Math.min(index + step, items.length);
          const item = items[index];
          const role = getRoleLabel(item.role, t);
          const active = Math.floor(Math.max(0, activeIndex - 1) / step) === group;
          const range = end - index > 1;
          const label = range
            ? t("quick_jump.range", { first: index + 1, last: end })
            : t("quick_jump.jump_to_message", { index: index + 1, role });
          const marker = (
            <button type="button" className="flex h-[14px] w-5 items-center justify-end gap-0.5 rounded-sm focus-visible:ring-2"
              aria-label={label} title={label} tabIndex={active ? 0 : -1} data-jump-index={index}
              onClick={range ? undefined : () => handleQuickJump(item.id)}>
              <span className={cn("h-1 w-3 rounded-full transition-colors", getRoleLineClass(item.role), active && "bg-foreground/80")} />
              <span className={cn("size-1.5 rounded-full", getRoleDotClass(item.role), !active && "opacity-0")} />
            </button>
          );
          if (range) return (
            <Popover key={item.id} open={opened === index} onOpenChange={open => setOpened(open ? index : undefined)}>
              <PopoverTrigger asChild>{marker}</PopoverTrigger>
              <PopoverContent side="left" collisionPadding={8} aria-label={label}
                className="max-h-[min(60dvh,var(--radix-popover-content-available-height))] w-[min(80vw,21rem)] overflow-y-auto p-1">
                {items.slice(index, end).map((entry, offset) => (
                  <button key={entry.id} type="button" onClick={() => handleQuickJump(entry.id)}
                    className="flex w-full items-center gap-2 rounded-md px-2 py-2 text-left text-xs hover:bg-muted focus-visible:bg-muted">
                    <span className="shrink-0 text-muted-foreground">{index + offset + 1} · {getRoleLabel(entry.role, t)}</span>
                    <span className="line-clamp-2">{entry.preview?.trim() || t("quick_jump.no_preview")}</span>
                  </button>
                ))}
              </PopoverContent>
            </Popover>
          );
          return (
            <Tooltip key={item.id}>
              <TooltipTrigger asChild>{marker}</TooltipTrigger>
              <TooltipContent side="left" sideOffset={8} className="max-w-64 text-left">
                <div className="text-[11px]">{index + 1}/{items.length} · {role}</div>
                <div>{item.preview?.trim() || t("quick_jump.no_preview")}</div>
              </TooltipContent>
            </Tooltip>
          );
        })}
        <div className="mt-1 text-[10px] text-muted-foreground tabular-nums">{activeIndex}/{items.length}</div>
      </div>
    </div>
  );
}
