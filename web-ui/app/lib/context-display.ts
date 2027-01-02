import type { ContextDisplay, MessageDto, UIMessagePart } from "~/types";
import { isNoticeOnly } from "~/types/helpers";

export type ContextDisplayPartMark = ContextDisplay["parts"][string][number];
export type ContextDisplayNote = ContextDisplay["notes"][number];

export interface ContextDisplayMessageEntry {
  message: MessageDto;
}

export type ContextDisplayRow<T extends ContextDisplayMessageEntry> =
  | {
      kind: "message";
      entry: T;
      index: number;
    }
  | {
      kind: "collapsed";
      /** Stable key derived from the first collapsed message ID in this run. */
      key: string;
      messageIds: string[];
      entries: Array<{ entry: T; index: number }>;
    }
  | {
      kind: "note";
      note: ContextDisplayNote;
    };

export type ContextDisplayTimelineBlock<T extends ContextDisplayMessageEntry> =
  | {
      kind: "collapsed";
      key: string;
      messageIds: string[];
      entries: Array<{ entry: T; index: number }>;
    }
  | {
      kind: "note";
      note: ContextDisplayNote;
    }
  | {
      kind: "leading";
      firstNodeId: string;
      items: Array<{ entry: T; index: number }>;
    }
  | {
      kind: "turn";
      userNodeId: string;
      userMessageId: string;
      items: Array<{ entry: T; index: number }>;
    };

export type ContextDisplayPartSegment =
  | {
      kind: "collapsed";
      /** Key scoped to a message, e.g. "collapse-0". */
      key: string;
      startIndex: number;
      toolCount: number;
      items: Array<{ part: UIMessagePart; index: number }>;
    }
  | {
      kind: "visible";
      items: Array<{ part: UIMessagePart; index: number; mark: ContextDisplayPartMark | null }>;
    };

export interface JumpRevealPlan {
  collapsedGroupKey: string | null;
  collapsedPartKeys: string[];
  originalPartKeys: string[];
}

export type ContextScrollAnchorSnapshot =
  | { kind: "bottom" }
  | { kind: "message"; messageId: string; offset: number }
  | { kind: "collapsed"; groupKey: string; messageIds: string[]; offset: number }
  | { kind: "note"; noteId: string; after: string | null; offset: number };

export function hasContextDisplayChanges(display: ContextDisplay | null | undefined): boolean {
  if (!display) return false;
  return (
    display.collapsed.length > 0 ||
    Object.keys(display.parts).length > 0 ||
    display.notes.length > 0
  );
}

export function getEffectiveContextDisplay(
  display: ContextDisplay | null | undefined,
  showOriginal: boolean,
): ContextDisplay | null {
  if (showOriginal || !hasContextDisplayChanges(display)) return null;
  return display!;
}

export function contextPartKey(messageId: string, partIndex: number): string {
  return `${messageId}:${partIndex}`;
}

export function contextCollapsedPartKey(messageId: string, segmentKey: string): string {
  return `${messageId}:${segmentKey}`;
}

function isPseudoReadTool(part: UIMessagePart): boolean {
  if (part.type !== "tool") return false;
  const marker = part.metadata?.pseudo_io as { kind?: unknown } | undefined;
  return marker?.kind === "read";
}

function isRenderablePartForCollapse(part: UIMessagePart): boolean {
  if (part.type === "notice") return false;
  if (isPseudoReadTool(part)) return false;
  return true;
}

/**
 * Projects timeline entries with an active ContextDisplay overlay:
 * - Consecutive collapsed messages merge into one collapsed row in message-list order.
 * - Notes with `after === null` appear at the very start.
 * - Notes with `after === messageId` appear right after that message, or right after the
 *   collapsed row that contains `messageId`.
 */
export function buildContextDisplayRows<T extends ContextDisplayMessageEntry>(
  entries: readonly T[],
  display: ContextDisplay | null | undefined,
): ContextDisplayRow<T>[] {
  if (!display || !hasContextDisplayChanges(display)) {
    const rows: ContextDisplayRow<T>[] = [];
    for (let index = 0; index < entries.length; index++) {
      const entry = entries[index];
      if (isNoticeOnly(entry.message)) continue;
      rows.push({ kind: "message", entry, index });
    }
    return rows;
  }

  const collapsedSet = new Set(display.collapsed);
  const leadingNotes: ContextDisplayNote[] = [];
  const notesByAfter = new Map<string, ContextDisplayNote[]>();

  for (const note of display.notes) {
    if (note.after == null) {
      leadingNotes.push(note);
    } else {
      const bucket = notesByAfter.get(note.after);
      if (bucket) bucket.push(note);
      else notesByAfter.set(note.after, [note]);
    }
  }

  const rows: ContextDisplayRow<T>[] = leadingNotes.map((note) => ({ kind: "note", note }));

  let collapsedRun: Array<{ entry: T; index: number }> = [];
  let pendingNotesAfterCollapsed: ContextDisplayNote[] = [];

  const flushCollapsedRun = () => {
    if (collapsedRun.length > 0) {
      const messageIds = collapsedRun.map(({ entry }) => entry.message.id);
      rows.push({
        kind: "collapsed",
        key: messageIds[0],
        messageIds,
        entries: collapsedRun,
      });
      collapsedRun = [];
    }
    if (pendingNotesAfterCollapsed.length > 0) {
      for (const note of pendingNotesAfterCollapsed) {
        rows.push({ kind: "note", note });
      }
      pendingNotesAfterCollapsed = [];
    }
  };

  for (let index = 0; index < entries.length; index++) {
    const entry = entries[index];
    const messageId = entry.message.id;
    const attachedNotes = notesByAfter.get(messageId);

    if (isNoticeOnly(entry.message)) {
      if (attachedNotes?.length) {
        if (collapsedRun.length > 0) {
          pendingNotesAfterCollapsed.push(...attachedNotes);
        } else {
          for (const note of attachedNotes) rows.push({ kind: "note", note });
        }
      }
      continue;
    }

    if (collapsedSet.has(messageId)) {
      collapsedRun.push({ entry, index });
      if (attachedNotes?.length) {
        pendingNotesAfterCollapsed.push(...attachedNotes);
      }
      continue;
    }

    flushCollapsedRun();
    rows.push({ kind: "message", entry, index });
    if (attachedNotes?.length) {
      for (const note of attachedNotes) rows.push({ kind: "note", note });
    }
  }

  flushCollapsedRun();
  return rows;
}

/**
 * Groups projected rows so non-collapsed user turns preserve their `data-chat-turn` container
 * (needed for pin-to-top scroll padding), while collapsed runs and notes remain standalone rows.
 */
export function groupContextDisplayBlocks<
  T extends ContextDisplayMessageEntry & { node: { id: string } },
>(
  rows: readonly ContextDisplayRow<T>[],
  isPinnable: (message: MessageDto) => boolean,
): ContextDisplayTimelineBlock<T>[] {
  const blocks: ContextDisplayTimelineBlock<T>[] = [];
  let activeTurn: Extract<ContextDisplayTimelineBlock<T>, { kind: "turn" }> | null = null;
  let leadingBlock: Extract<ContextDisplayTimelineBlock<T>, { kind: "leading" }> | null = null;

  for (const row of rows) {
    if (row.kind === "collapsed") {
      activeTurn = null;
      leadingBlock = null;
      blocks.push(row);
      continue;
    }
    if (row.kind === "note") {
      activeTurn = null;
      leadingBlock = null;
      blocks.push(row);
      continue;
    }
    if (isPinnable(row.entry.message)) {
      leadingBlock = null;
      activeTurn = {
        kind: "turn",
        userNodeId: row.entry.node.id,
        userMessageId: row.entry.message.id,
        items: [{ entry: row.entry, index: row.index }],
      };
      blocks.push(activeTurn);
    } else if (activeTurn) {
      activeTurn.items.push({ entry: row.entry, index: row.index });
    } else {
      if (!leadingBlock) {
        leadingBlock = { kind: "leading", firstNodeId: row.entry.node.id, items: [] };
        blocks.push(leadingBlock);
      }
      leadingBlock.items.push({ entry: row.entry, index: row.index });
    }
  }

  return blocks;
}

/**
 * Splits a message's parts into alternating collapsed-part runs and visible-part runs,
 * preserving each part's original index.
 */
export function segmentMessageParts(
  parts: readonly UIMessagePart[],
  marks: readonly ContextDisplayPartMark[] | null | undefined,
): ContextDisplayPartSegment[] {
  if (!marks || marks.length === 0) {
    return [
      {
        kind: "visible",
        items: parts.map((part, index) => ({ part, index, mark: null })),
      },
    ];
  }

  const segments: ContextDisplayPartSegment[] = [];
  let collapsedItems: Array<{ part: UIMessagePart; index: number }> = [];
  let visibleItems: Array<{ part: UIMessagePart; index: number; mark: ContextDisplayPartMark | null }> = [];

  const flushCollapsed = () => {
    if (collapsedItems.length === 0) return;
    const renderable = collapsedItems.filter(({ part }) => isRenderablePartForCollapse(part));
    if (renderable.length > 0) {
      const startIndex = collapsedItems[0].index;
      const toolCount = renderable.reduce(
        (count, { part }) => count + (part.type === "tool" || part.type === "server_tool" ? 1 : 0),
        0,
      );
      segments.push({
        kind: "collapsed",
        key: `collapse-${startIndex}`,
        startIndex,
        toolCount,
        items: collapsedItems,
      });
    }
    collapsedItems = [];
  };

  const flushVisible = () => {
    if (visibleItems.length === 0) return;
    segments.push({ kind: "visible", items: visibleItems });
    visibleItems = [];
  };

  for (let index = 0; index < parts.length; index++) {
    const part = parts[index];
    const mark = marks[index] ?? null;

    if (part.type === "notice") {
      // Invisible notice parts should not split a contiguous COLLAPSE run.
      if (collapsedItems.length > 0) {
        collapsedItems.push({ part, index });
      }
      continue;
    }

    if (mark?.kind === "COLLAPSE") {
      flushVisible();
      collapsedItems.push({ part, index });
    } else {
      flushCollapsed();
      visibleItems.push({ part, index, mark });
    }
  }

  flushCollapsed();
  flushVisible();
  return segments;
}

/**
 * Builds the list of parts corresponding to what the user currently sees on screen,
 * used for single-message copy ("复制单条用当前看到的内容").
 */
export function buildVisiblePartsForCopy(
  parts: readonly UIMessagePart[],
  marks: readonly ContextDisplayPartMark[] | null | undefined,
  expandedCollapsedPartKeys?: ReadonlySet<string>,
  originalPartKeys?: ReadonlySet<string>,
  messageId = "",
): UIMessagePart[] {
  if (!marks || marks.length === 0) {
    return [...parts];
  }

  const segments = segmentMessageParts(parts, marks);
  const result: UIMessagePart[] = [];

  for (const segment of segments) {
    if (segment.kind === "collapsed") {
      const fullKey = contextCollapsedPartKey(messageId, segment.key);
      if (expandedCollapsedPartKeys?.has(fullKey)) {
        for (const item of segment.items) {
          result.push(item.part);
        }
      }
      continue;
    }

    for (const { part, index, mark } of segment.items) {
      if (mark?.kind === "TEXT" && part.type === "text") {
        const showingOriginal = Boolean(originalPartKeys?.has(contextPartKey(messageId, index)));
        result.push(showingOriginal ? part : { ...part, text: mark.text ?? "" });
      } else {
        result.push(part);
      }
    }
  }

  return result;
}

/**
 * Computes which collapsed message row, collapsed part runs, and shortened parts need to be
 * expanded/revealed when jumping to a message (search hit, TOC, citation/note jump).
 */
export function planContextDisplayReveal<T extends ContextDisplayMessageEntry>(
  rows: readonly ContextDisplayRow<T>[],
  display: ContextDisplay | null | undefined,
  messageId: string,
  options?: {
    parts?: readonly UIMessagePart[];
    revealShortened?: boolean;
    revealCollapsedParts?: boolean;
  },
): JumpRevealPlan {
  const plan: JumpRevealPlan = {
    collapsedGroupKey: null,
    collapsedPartKeys: [],
    originalPartKeys: [],
  };
  if (!display || !hasContextDisplayChanges(display)) return plan;

  for (const row of rows) {
    if (row.kind === "collapsed" && row.messageIds.includes(messageId)) {
      plan.collapsedGroupKey = row.key;
      break;
    }
  }

  const marks = display.parts[messageId];
  if (!marks || marks.length === 0) return plan;

  if (options?.revealCollapsedParts !== false && options?.parts) {
    const segments = segmentMessageParts(options.parts, marks);
    for (const segment of segments) {
      if (segment.kind === "collapsed") {
        plan.collapsedPartKeys.push(contextCollapsedPartKey(messageId, segment.key));
      }
    }
  }

  if (options?.revealShortened !== false) {
    for (let i = 0; i < marks.length; i++) {
      const kind = marks[i]?.kind;
      if (kind === "TEXT" || kind === "TOOL_OUTPUT") {
        plan.originalPartKeys.push(contextPartKey(messageId, i));
      }
    }
  }

  return plan;
}

export interface ResolvedScrollTarget {
  kind: "bottom" | "message" | "collapsed" | "note";
  id?: string;
  offset: number;
}

/**
 * Pure resolution for preserving reading scroll position across ContextDisplay transitions:
 * - Stay at bottom if previously at bottom.
 * - Keep the currently viewed message stationary.
 * - If that message was just collapsed, land on its collapsed row (clamped into view).
 * - If a collapsed row was expanded/removed, land on its first message.
 * - If a note disappeared, fall back to its `after` message (or the collapsed row containing it).
 */
export function resolveContextScrollTarget<T extends ContextDisplayMessageEntry>(
  prev: ContextScrollAnchorSnapshot | null,
  nextRows: readonly ContextDisplayRow<T>[],
  expandedCollapsedGroups: ReadonlySet<string>,
): ResolvedScrollTarget | null {
  if (!prev) return null;
  if (prev.kind === "bottom") return { kind: "bottom", offset: 0 };

  if (nextRows.length === 0) {
    if (prev.kind === "message") {
      return { kind: "message", id: prev.messageId, offset: prev.offset };
    }
    if (prev.kind === "collapsed") {
      const firstId = prev.messageIds[0];
      return firstId ? { kind: "message", id: firstId, offset: Math.max(0, prev.offset) } : null;
    }
    if (prev.kind === "note") {
      return prev.after ? { kind: "message", id: prev.after, offset: Math.max(8, prev.offset) } : null;
    }
    return null;
  }

  const findMessageOrCollapsed = (
    messageId: string,
    offset: number,
  ): ResolvedScrollTarget | null => {
    for (const row of nextRows) {
      if (row.kind === "message" && row.entry.message.id === messageId) {
        return { kind: "message", id: messageId, offset };
      }
      if (row.kind === "collapsed" && row.messageIds.includes(messageId)) {
        if (expandedCollapsedGroups.has(row.key)) {
          return { kind: "message", id: messageId, offset };
        }
        return { kind: "collapsed", id: row.key, offset: Math.max(8, offset) };
      }
    }
    return null;
  };

  if (prev.kind === "message") {
    return findMessageOrCollapsed(prev.messageId, prev.offset);
  }

  if (prev.kind === "collapsed") {
    // If the same collapsed row (or a row covering its first message) still exists, keep it.
    const sameRow = nextRows.find(
      (row): row is Extract<ContextDisplayRow<T>, { kind: "collapsed" }> =>
        row.kind === "collapsed" &&
        (row.key === prev.groupKey || prev.messageIds.some((id) => row.messageIds.includes(id))),
    );
    if (sameRow) {
      return { kind: "collapsed", id: sameRow.key, offset: prev.offset };
    }
    // Otherwise it was uncollapsed (e.g. "显示原文" / undo / restore): anchor to the first message.
    for (const id of prev.messageIds) {
      const target = findMessageOrCollapsed(id, Math.max(0, prev.offset));
      if (target) return target;
    }
    return null;
  }

  if (prev.kind === "note") {
    const sameNote = nextRows.find(
      (row): row is Extract<ContextDisplayRow<T>, { kind: "note" }> =>
        row.kind === "note" && row.note.id === prev.noteId,
    );
    if (sameNote) {
      return { kind: "note", id: sameNote.note.id, offset: prev.offset };
    }
    if (prev.after) {
      return findMessageOrCollapsed(prev.after, Math.max(8, prev.offset));
    }
    return null;
  }

  return null;
}
