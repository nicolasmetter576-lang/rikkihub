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

interface MatchCandidate {
  startNode: Text;
  startOffset: number;
  endNode: Text;
  endOffset: number;
  approxOffset: number;
  element: HTMLElement;
}

interface TextSegment {
  node: Text;
  element: HTMLElement;
  text: string;
  docOffset: number;
}

const INLINE_TAGS = new Set([
  "A", "ABBR", "B", "BDI", "BDO", "CITE", "CODE", "DATA", "DEL", "DFN",
  "EM", "I", "INS", "KBD", "MARK", "Q", "RP", "RT", "RUBY", "S", "SAMP",
  "SMALL", "SPAN", "STRONG", "SUB", "SUP", "TIME", "U", "VAR", "WBR",
]);

const SKIPPED_TAGS = new Set([
  "BUTTON", "INPUT", "NOSCRIPT", "SCRIPT", "SELECT", "STYLE", "SVG", "TEMPLATE", "TEXTAREA",
]);

function tagNameOf(node: Node | null | undefined): string {
  if (!node) return "";
  const element = node as Partial<HTMLElement>;
  return (element.tagName ?? element.nodeName ?? "").toUpperCase();
}

function findScrollContainer(element: HTMLElement): HTMLElement | null {
  let current: HTMLElement | null = element;
  while (current) {
    const overflowY = window.getComputedStyle(current).overflowY;
    if (
      (overflowY === "auto" || overflowY === "scroll" || overflowY === "overlay") &&
      current.scrollHeight > current.clientHeight
    ) {
      return current;
    }
    current = current.parentElement;
  }
  return null;
}

function directTextParts(container: HTMLElement): HTMLElement[] {
  if (container.children) {
    return Array.from(container.children).filter(
      (child): child is HTMLElement => child.getAttribute?.("data-part") === "text",
    );
  }
  if (typeof container.querySelectorAll === "function") {
    return Array.from(container.querySelectorAll<HTMLElement>('[data-part="text"]'));
  }
  return [];
}

function collectMatchScopes(root: HTMLElement): HTMLElement[] {
  if (typeof root.querySelector === "function") {
    const bubble = root.querySelector<HTMLElement>("[data-message-bubble]");
    if (bubble) {
      return directTextParts(bubble);
    }
  }
  const textParts = directTextParts(root);
  if (textParts.length > 0) {
    const first = root.firstElementChild as HTMLElement | null;
    if (root.id === "search-version-preview" && first && tagNameOf(first) === "P") {
      return [first, ...textParts];
    }
    return textParts;
  }
  return [root];
}

function isSkippedElement(element: HTMLElement, scope: HTMLElement): boolean {
  let current: HTMLElement | null = element;
  while (current && current !== scope) {
    if (
      SKIPPED_TAGS.has(tagNameOf(current)) ||
      current.getAttribute?.("aria-hidden") === "true" ||
      current.getAttribute?.("role") === "status"
    ) {
      return true;
    }
    current = current.parentElement;
  }
  return false;
}

function findBlockContainer(element: HTMLElement, scope: HTMLElement): HTMLElement {
  let current: HTMLElement | null = element;
  while (current && current !== scope) {
    const tag = tagNameOf(current);
    if (!tag || !INLINE_TAGS.has(tag)) return current;
    const display = typeof window !== "undefined" ? window.getComputedStyle?.(current)?.display : undefined;
    if (display && !display.startsWith("inline") && display !== "contents") return current;
    current = current.parentElement;
  }
  return scope;
}

function topChildInBlock(node: Node, block: HTMLElement): Node | null {
  let current: Node | null = node;
  while (current && current.parentElement && current.parentElement !== block) {
    current = current.parentElement;
  }
  return current?.parentElement === block ? current : null;
}

function hasBlockBreakBetween(prevNode: Text, nextNode: Text, block: HTMLElement): boolean {
  let prevTop: Node | null = prevNode;
  let nextTop: Node | null = nextNode;
  if (prevNode.parentElement !== nextNode.parentElement) {
    prevTop = topChildInBlock(prevNode, block);
    nextTop = topChildInBlock(nextNode, block);
  }
  if (!prevTop || !nextTop || prevTop === nextTop) return false;
  let sibling: Node | null = prevTop.nextSibling ?? null;
  while (sibling && sibling !== nextTop) {
    const tag = tagNameOf(sibling);
    if (tag && tag !== "#TEXT" && tag !== "#COMMENT" && !INLINE_TAGS.has(tag)) return true;
    sibling = sibling.nextSibling ?? null;
  }
  return false;
}

function collectTextRuns(root: HTMLElement): TextSegment[][] {
  const runs: TextSegment[][] = [];
  let docOffset = 0;
  for (const scope of collectMatchScopes(root)) {
    const walker = document.createTreeWalker(scope, NodeFilter.SHOW_TEXT);
    let currentRun: TextSegment[] | null = null;
    let currentBlock: HTMLElement | null = null;
    for (let node = walker.nextNode(); node; node = walker.nextNode()) {
      const text = node.textContent;
      if (!text) continue;
      const element = node.parentElement;
      if (!element?.getClientRects().length || isSkippedElement(element, scope)) continue;
      const block = findBlockContainer(element, scope);
      const continuesRun =
        currentRun !== null &&
        currentBlock === block &&
        !hasBlockBreakBetween(currentRun[currentRun.length - 1].node, node as Text, block);
      if (!continuesRun || currentRun === null) {
        if (docOffset > 0) docOffset += 1;
        currentRun = [];
        currentBlock = block;
        runs.push(currentRun);
      }
      currentRun.push({ node: node as Text, element, text, docOffset });
      docOffset += text.length;
    }
  }
  return runs;
}

function findMatchCandidates(runs: TextSegment[][], term: string): MatchCandidate[] {
  const candidates: MatchCandidate[] = [];
  for (const run of runs) {
    const lowerParts = run.map((seg) => seg.text.toLocaleLowerCase());
    const combined = lowerParts.join("");
    const starts: number[] = [];
    let offset = 0;
    for (const part of lowerParts) {
      starts.push(offset);
      offset += part.length;
    }
    const locatePos = (pos: number, isEnd: boolean): { seg: TextSegment; local: number } => {
      let lo = 0;
      let hi = run.length - 1;
      while (lo < hi) {
        const mid = Math.ceil((lo + hi) / 2);
        if (isEnd ? starts[mid] < pos : starts[mid] <= pos) lo = mid;
        else hi = mid - 1;
      }
      const seg = run[lo];
      const partLen = lowerParts[lo].length;
      const rawLocal = pos - starts[lo];
      const scale = partLen === seg.text.length ? 1 : seg.text.length / Math.max(1, partLen);
      return {
        seg,
        local: Math.min(seg.text.length, Math.max(0, Math.round(rawLocal * scale))),
      };
    };

    let from = 0;
    while (from < combined.length) {
      const idx = combined.indexOf(term, from);
      if (idx < 0) break;
      const start = locatePos(idx, false);
      const end = locatePos(idx + term.length, true);
      candidates.push({
        startNode: start.seg.node,
        startOffset: start.local,
        endNode: end.seg.node,
        endOffset: end.local,
        approxOffset: start.seg.docOffset + start.local,
        element: start.seg.element,
      });
      from = idx + Math.max(1, term.length);
    }
  }
  return candidates;
}

export function scrollToMatch(
  root: HTMLElement,
  query: string,
  options?: { matchOffset?: number; behavior?: ScrollBehavior },
): boolean {
  const term = query.toLocaleLowerCase();
  if (!term) return false;
  const runs = collectTextRuns(root);
  const candidates = findMatchCandidates(runs, term);
  if (candidates.length === 0) return false;

  let chosen = candidates[0];
  if (options?.matchOffset !== undefined && candidates.length > 1) {
    let bestDistance = Math.abs(chosen.approxOffset - options.matchOffset);
    for (let i = 1; i < candidates.length; i++) {
      const distance = Math.abs(candidates[i].approxOffset - options.matchOffset);
      if (distance < bestDistance) {
        bestDistance = distance;
        chosen = candidates[i];
      }
    }
  }

  let scrolled = false;
  if (typeof document.createRange === "function") {
    try {
      const range = document.createRange();
      range.setStart(chosen.startNode, chosen.startOffset);
      range.setEnd(chosen.endNode, chosen.endOffset);
      const rects = typeof range.getClientRects === "function" ? range.getClientRects() : null;
      const rect = rects && rects.length > 0 ? rects[0] : range.getBoundingClientRect?.();
      if (rect && (rect.width > 0 || rect.height > 0)) {
        const container = findScrollContainer(root);
        if (container) {
          const containerRect = container.getBoundingClientRect();
          const targetTop =
            container.scrollTop + (rect.top - containerRect.top) - (container.clientHeight - rect.height) / 2;
          container.scrollTo({
            top: Math.max(0, targetTop),
            behavior: options?.behavior ?? "auto",
          });
          scrolled = true;
        }
      }
    } catch {
      // Fall back to element-level scrolling below.
    }
  }
  if (!scrolled) {
    chosen.element.scrollIntoView({ behavior: options?.behavior ?? "auto", block: "center" });
  }
  chosen.element.animate?.(
    [{ backgroundColor: "var(--accent)" }, { backgroundColor: "transparent" }],
    1600,
  );
  return true;
}

let pendingScrollTimer: number | null = null;
let pendingScrollToken = 0;

/**
 * Scroll to a rendered message by message id. Retries briefly while the
 * conversation timeline mounts (e.g. right after a route change).
 */
export function scrollToConversationMessage(
  messageId: string,
  options?: { attempts?: number; behavior?: ScrollBehavior; query?: string; matchOffset?: number },
): void {
  if (typeof document === "undefined") return;
  if (pendingScrollTimer !== null) {
    window.clearTimeout(pendingScrollTimer);
    pendingScrollTimer = null;
  }
  const token = ++pendingScrollToken;
  const attempts = options?.attempts ?? 20;
  const behavior = options?.behavior ?? "smooth";

  const tryScroll = (remaining: number) => {
    if (token !== pendingScrollToken) return;
    const anchor = document.getElementById(getConversationMessageAnchorId(messageId));
    if (anchor) {
      pendingScrollTimer = null;
      stopConversationStickToBottom(anchor);
      if (!options?.query || !scrollToMatch(anchor, options.query, { matchOffset: options.matchOffset, behavior })) {
        anchor.scrollIntoView({ behavior, block: "start" });
      }
      return;
    }
    if (remaining <= 0) {
      pendingScrollTimer = null;
      return;
    }
    pendingScrollTimer = window.setTimeout(() => tryScroll(remaining - 1), 100);
  };

  tryScroll(attempts);
}

export type QuickJumpCheckpointKind = "compressed" | "cleared" | "stale";

export interface ConversationQuickJumpItem {
  id: string;
  role: string;
  preview?: string;
  checkpointKind?: QuickJumpCheckpointKind;
}

interface ConversationQuickJumpProps {
  items: ConversationQuickJumpItem[];
  onJumpToMessage?: (messageId: string) => void;
  resolveAnchorElement?: (messageId: string) => HTMLElement | null;
}

function getRoleLineClass(role: string, checkpointKind?: QuickJumpCheckpointKind): string {
  if (checkpointKind === "compressed") {
    return "bg-amber-500/60 hover:bg-amber-500/90";
  }
  if (checkpointKind === "cleared" || checkpointKind === "stale") {
    return "bg-muted-foreground/35 hover:bg-muted-foreground/60";
  }
  const normalizedRole = role.toUpperCase();
  if (normalizedRole === "USER") {
    return "bg-primary/35 hover:bg-primary/60";
  }

  if (normalizedRole === "ASSISTANT") {
    return "bg-foreground/25 hover:bg-foreground/50";
  }

  return "bg-muted hover:bg-foreground/40";
}

function getRoleDotClass(role: string, checkpointKind?: QuickJumpCheckpointKind): string {
  if (checkpointKind === "compressed") {
    return "bg-amber-500";
  }
  if (checkpointKind === "cleared" || checkpointKind === "stale") {
    return "bg-muted-foreground";
  }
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
  checkpointKind?: QuickJumpCheckpointKind,
): string {
  if (checkpointKind === "compressed") return t("quick_jump.checkpoint_compressed");
  if (checkpointKind === "cleared") return t("quick_jump.checkpoint_cleared");
  if (checkpointKind === "stale") return t("quick_jump.checkpoint_stale");
  const normalizedRole = role.toUpperCase();
  if (normalizedRole === "USER") return t("quick_jump.role_user");
  if (normalizedRole === "ASSISTANT") return t("quick_jump.role_assistant");
  return t("quick_jump.role_message");
}

export function ConversationQuickJump({
  items,
  onJumpToMessage,
  resolveAnchorElement,
}: ConversationQuickJumpProps) {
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
      const anchor =
        document.getElementById(getConversationMessageAnchorId(items[middle].id)) ??
        resolveAnchorElement?.(items[middle].id) ??
        null;
      if (anchor && anchor.getBoundingClientRect().top <= scrollTopLine) first = middle;
      else last = middle;
    }
    return items[first].id;
  }, [items, resolveAnchorElement, scrollRef]);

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
    if (onJumpToMessage) {
      stopConversationStickToBottom(scrollRef.current ?? null);
      stopScroll();
      setOpened(undefined);
      setActiveMessageId(messageId);
      onJumpToMessage(messageId);
      return;
    }
    const anchor = document.getElementById(getConversationMessageAnchorId(messageId));
    if (!anchor) return;

    stopConversationStickToBottom(scrollRef.current ?? anchor);
    stopScroll();
    setOpened(undefined);
    setActiveMessageId(messageId);
    anchor.scrollIntoView({ behavior: "smooth", block: "start" });
  }, [onJumpToMessage, scrollRef, stopScroll]);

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
          const role = getRoleLabel(item.role, t, item.checkpointKind);
          const active = Math.floor(Math.max(0, activeIndex - 1) / step) === group;
          const range = end - index > 1;
          const label = range
            ? t("quick_jump.range", { first: index + 1, last: end })
            : t("quick_jump.jump_to_message", { index: index + 1, role });
          const marker = (
            <button type="button" className="flex h-[14px] w-5 items-center justify-end gap-0.5 rounded-sm focus-visible:ring-2"
              aria-label={label} title={label} tabIndex={active ? 0 : -1} data-jump-index={index}
              onClick={range ? undefined : () => handleQuickJump(item.id)}>
              <span className={cn("h-1 w-3 rounded-full transition-colors", getRoleLineClass(item.role, item.checkpointKind), active && "bg-foreground/80")} />
              <span className={cn("size-1.5 rounded-full", getRoleDotClass(item.role, item.checkpointKind), !active && "opacity-0")} />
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
                    <span className="shrink-0 text-muted-foreground">{index + offset + 1} · {getRoleLabel(entry.role, t, entry.checkpointKind)}</span>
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
