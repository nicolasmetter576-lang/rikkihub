import type { ChangeSet } from "@codemirror/state";
import { ApiError } from "~/services/api";
import type {
  DistillBlock,
  DistillBlockConflict,
  DistillBlockPatch,
  DistillFieldChange,
  DistillStyleDetail,
  DistillStyleUpdateResult,
} from "@overlay/lib/distill-types";

export type DistillBoundaryDirection = "left" | "right";
export type DistillDeleteDirection = "backward" | "forward" | "replace";

export interface DistillBlockSpan {
  blockIndex: number;
  blockId: string;
  key?: string | null;
  title: string;
  enabled: boolean;
  startOffset: number;
  endOffset: number;
}

/**
 * Metadata for the single plain `\n` projected between two adjacent blocks.
 * The structural newline occupies `[offset, offset + 1)` in the continuous buffer.
 * Position `offset` belongs to the end of `leftBlockId`; `offset + 1` belongs to the start of `rightBlockId`.
 */
export interface DistillStructuralBoundary {
  boundaryIndex: number;
  offset: number;
  leftBlockId: string;
  rightBlockId: string;
  leftBlockIndex: number;
  rightBlockIndex: number;
}

/** Cursor endpoint anchored to an immutable block ID and UTF-16 local offset. */
export interface DistillBlockAnchor {
  blockId: string;
  offset: number;
  boundaryDirection?: DistillBoundaryDirection | null;
}

/** Directed selection preserved across view switches, rotation, IME toggles, and undo/redo. */
export interface DistillBlockSelection {
  anchor: DistillBlockAnchor;
  focus: DistillBlockAnchor;
}

/** Directed UTF-16 selection inside the continuous buffer (`anchor` may exceed `focus`). */
export interface DistillBufferSelection {
  anchor: number;
  focus: number;
}

export interface DistillWholeDocument {
  readonly blocks: readonly DistillBlock[];
  readonly text: string;
  readonly spans: readonly DistillBlockSpan[];
  readonly boundaries: readonly DistillStructuralBoundary[];
  readonly spanByBlockId: ReadonlyMap<string, DistillBlockSpan>;
  readonly boundaryByOffset: ReadonlyMap<number, DistillStructuralBoundary>;
}

export interface DistillWholeEditResult {
  document: DistillWholeDocument;
  selection: DistillBufferSelection;
  blockSelection: DistillBlockSelection | null;
  blocksChanged: boolean;
  changedBlockIds: Set<string>;
  structuralBoundaryBlocked: boolean;
}

export interface DistillUndoEntry {
  beforeOrder: string[];
  afterOrder: string[];
  affectedBefore: DistillBlock[];
  affectedAfter: DistillBlock[];
  selectionBefore: DistillBlockSelection | null;
  selectionAfter: DistillBlockSelection | null;
  groupKey: string | null;
  timestampMs: number;
}

export interface DistillUndoStepResult {
  blocks: DistillBlock[];
  selection: DistillBlockSelection | null;
  canUndo: boolean;
  canRedo: boolean;
}

export interface DistillEditorConflictItem {
  key: string;
  field: string;
  blockId?: string | null;
  blockTitle?: string;
  baseValue: string;
  currentValue: string;
  incomingValue: string;
  currentBlock?: DistillBlock | null;
  incomingBlock?: DistillBlock | null;
}

export interface DistillEditorConflictState {
  currentRevision: number;
  currentStyle?: DistillStyleDetail | null;
  mergedBlocks: DistillBlock[];
  localDraftBlocks: DistillBlock[];
  mergedFields: string[];
  conflicts: DistillEditorConflictItem[];
}

export type DistillPartialConflictResult = Extract<
  DistillStyleUpdateResult,
  { type: "partial_conflict" }
>;

/**
 * Verified outcome of flushing the current editor draft for a version-dependent action.
 * Only `status === "confirmed"` authorizes proceeding with finalize / version / restore / adopt;
 * conflicts, failures, empty drafts, and superseded saves never fall back to a stale style.
 */
export type DistillFlushOutcome =
  | {
      status: "confirmed";
      style: DistillStyleDetail;
      confirmedEditSeq: number;
      confirmedBlocks: DistillBlock[];
    }
  | { status: "empty" }
  | { status: "conflict"; conflict: DistillEditorConflictState }
  | { status: "failed"; message: string }
  | { status: "superseded" };

export interface DistillRevisionConflictDetails {
  currentStyle: DistillStyleDetail | null;
  currentRevision: number | null;
  conflictedBlockIds: string[];
}

export interface DistillStyleAlreadyExistsDetails {
  styleId: string | null;
  deleted: boolean;
  currentStyle: DistillStyleDetail | null;
}

export interface DistillRevisionConflictContext {
  expectedStyle: DistillStyleDetail;
  expectedBlocks: readonly DistillBlock[];
  proposedBlocks?: readonly DistillBlock[];
  targetBlockIds?: readonly string[];
}

function parseStyleDetailPayload(raw: unknown): DistillStyleDetail | null {
  if (!raw || typeof raw !== "object") return null;
  const rec = raw as Record<string, unknown>;
  if (
    typeof rec.id !== "string" ||
    typeof rec.revision !== "number" ||
    !Array.isArray(rec.blocks)
  ) {
    return null;
  }
  return rec as unknown as DistillStyleDetail;
}

export function extractRevisionConflictDetails(
  error: unknown,
): DistillRevisionConflictDetails | null {
  if (!(error instanceof ApiError)) return null;
  const isRevisionCode = error.errorCode === "style_revision_conflict";
  if (error.code !== 409 && !isRevisionCode) return null;
  if (error.errorCode && !isRevisionCode) return null;
  const details = error.details;
  const currentStyle = parseStyleDetailPayload(details?.currentStyle);
  const currentRevision =
    typeof details?.currentRevision === "number"
      ? details.currentRevision
      : typeof details?.currentStyleRevision === "number"
        ? details.currentStyleRevision
        : (currentStyle?.revision ?? null);
  const conflictedBlockIds = Array.isArray(details?.conflictedBlockIds)
    ? details.conflictedBlockIds.filter((id): id is string => typeof id === "string")
    : [];
  return { currentStyle, currentRevision, conflictedBlockIds };
}

export function extractStyleAlreadyExistsDetails(
  error: unknown,
): DistillStyleAlreadyExistsDetails | null {
  if (!(error instanceof ApiError)) return null;
  if (error.errorCode !== "style_already_exists") return null;
  const details = error.details;
  return {
    styleId: typeof details?.styleId === "string" ? details.styleId : null,
    deleted: details?.deleted === true,
    currentStyle: parseStyleDetailPayload(details?.currentStyle),
  };
}

function isHighSurrogate(codeUnit: number): boolean {
  return codeUnit >= 0xd800 && codeUnit <= 0xdbff;
}

function isLowSurrogate(codeUnit: number): boolean {
  return codeUnit >= 0xdc00 && codeUnit <= 0xdfff;
}

/** Snap a UTF-16 offset so it never splits a surrogate pair (e.g. emoji). */
export function snapSurrogateOffset(
  text: string,
  offset: number,
  biasForward = false,
): number {
  const clamped = Math.max(0, Math.min(offset, text.length));
  if (
    clamped > 0 &&
    clamped < text.length &&
    isHighSurrogate(text.charCodeAt(clamped - 1)) &&
    isLowSurrogate(text.charCodeAt(clamped))
  ) {
    return biasForward ? clamped + 1 : clamped - 1;
  }
  return clamped;
}

/**
 * Project an ordered block list into a continuous UTF-16 buffer with explicit structural boundaries.
 * Zero sentinel/private-use characters are ever inserted; N consecutive empty blocks yield N-1
 * plain `\n` boundaries and N distinct cursor offsets.
 */
export function buildWholeDocument(blocks: readonly DistillBlock[]): DistillWholeDocument {
  if (blocks.length === 0) {
    return {
      blocks: [],
      text: "",
      spans: [],
      boundaries: [],
      spanByBlockId: new Map(),
      boundaryByOffset: new Map(),
    };
  }

  const parts: string[] = [];
  const spans: DistillBlockSpan[] = [];
  const boundaries: DistillStructuralBoundary[] = [];
  const spanByBlockId = new Map<string, DistillBlockSpan>();
  const boundaryByOffset = new Map<number, DistillStructuralBoundary>();

  let cursor = 0;
  for (let i = 0; i < blocks.length; i += 1) {
    const block = blocks[i];
    if (i > 0) {
      const boundary: DistillStructuralBoundary = {
        boundaryIndex: i - 1,
        offset: cursor,
        leftBlockId: blocks[i - 1].id,
        rightBlockId: block.id,
        leftBlockIndex: i - 1,
        rightBlockIndex: i,
      };
      boundaries.push(boundary);
      boundaryByOffset.set(cursor, boundary);
      parts.push("\n");
      cursor += 1;
    }

    const startOffset = cursor;
    parts.push(block.content);
    cursor += block.content.length;
    const endOffset = cursor;

    const span: DistillBlockSpan = {
      blockIndex: i,
      blockId: block.id,
      key: block.key ?? null,
      title: block.title,
      enabled: block.enabled,
      startOffset,
      endOffset,
    };
    spans.push(span);
    spanByBlockId.set(block.id, span);
  }

  return {
    blocks: blocks.slice(),
    text: parts.join(""),
    spans,
    boundaries,
    spanByBlockId,
    boundaryByOffset,
  };
}

export function findSpanForOffset(
  doc: DistillWholeDocument,
  offset: number,
): DistillBlockSpan | null {
  if (doc.spans.length === 0) return null;
  const clamped = Math.max(0, Math.min(offset, doc.text.length));
  let low = 0;
  let high = doc.spans.length - 1;
  while (low <= high) {
    const mid = (low + high) >>> 1;
    const span = doc.spans[mid];
    if (clamped < span.startOffset) {
      high = mid - 1;
    } else if (clamped > span.endOffset) {
      low = mid + 1;
    } else {
      return span;
    }
  }
  return doc.spans[doc.spans.length - 1] ?? null;
}

export function positionAt(
  doc: DistillWholeDocument,
  bufferOffset: number,
): DistillBlockAnchor | null {
  if (doc.spans.length === 0) return null;
  const clamped = Math.max(0, Math.min(bufferOffset, doc.text.length));
  const span = findSpanForOffset(doc, clamped);
  if (!span) return null;
  const content = doc.blocks[span.blockIndex].content;
  const localRaw = Math.max(0, Math.min(clamped - span.startOffset, content.length));
  const local = snapSurrogateOffset(content, localRaw, false);
  const boundaryDirection: DistillBoundaryDirection | null =
    clamped === span.endOffset && span.blockIndex < doc.boundaries.length
      ? "left"
      : clamped === span.startOffset && span.blockIndex > 0
        ? "right"
        : null;
  return {
    blockId: span.blockId,
    offset: local,
    boundaryDirection,
  };
}

export function bufferOffsetOf(
  doc: DistillWholeDocument,
  anchor: DistillBlockAnchor,
): number | null {
  const span = doc.spanByBlockId.get(anchor.blockId);
  if (!span) return null;
  const content = doc.blocks[span.blockIndex].content;
  const local = snapSurrogateOffset(content, anchor.offset, false);
  return span.startOffset + local;
}

export function toBlockSelection(
  doc: DistillWholeDocument,
  selection: DistillBufferSelection,
): DistillBlockSelection | null {
  const anchor = positionAt(doc, selection.anchor);
  const focus = positionAt(doc, selection.focus);
  if (!anchor || !focus) return null;
  return { anchor, focus };
}

export function toBufferSelection(
  doc: DistillWholeDocument,
  selection: DistillBlockSelection | null,
): DistillBufferSelection | null {
  if (!selection) return null;
  const anchor = bufferOffsetOf(doc, selection.anchor);
  const focus = bufferOffsetOf(doc, selection.focus);
  if (anchor === null || focus === null) return null;
  return { anchor, focus };
}

/** Plain clipboard text: only original characters and ordinary `\n`, never sentinels or headers. */
export function extractClipboardText(
  doc: DistillWholeDocument,
  selection: DistillBufferSelection,
): string {
  if (!doc.text || selection.anchor === selection.focus) return "";
  const min = Math.min(selection.anchor, selection.focus);
  const max = Math.max(selection.anchor, selection.focus);
  const start = snapSurrogateOffset(doc.text, min, false);
  const end = snapSurrogateOffset(doc.text, max, true);
  return start < end ? doc.text.slice(start, end) : "";
}

export function rangeTouchesStructuralBoundary(
  doc: DistillWholeDocument,
  from: number,
  to: number,
): boolean {
  if (from >= to || doc.boundaries.length === 0) return false;
  for (let i = 0; i < doc.boundaries.length; i += 1) {
    const offset = doc.boundaries[i].offset;
    if (offset >= to) break;
    if (from <= offset && to >= offset + 1) return true;
  }
  return false;
}

/**
 * Apply an explicit UTF-16 replacement `[replaceStart, replaceEnd)` -> `insertedText` matching A's
 * `DistillWholeDocument.applyChange` rules.
 */
export function applyWholeDocumentChange(
  doc: DistillWholeDocument,
  replaceStart: number,
  replaceEnd: number,
  insertedText: string,
  deleteDirection: DistillDeleteDirection = "replace",
): DistillWholeEditResult {
  if (doc.spans.length === 0) {
    return {
      document: doc,
      selection: { anchor: 0, focus: 0 },
      blockSelection: null,
      blocksChanged: false,
      changedBlockIds: new Set(),
      structuralBoundaryBlocked: false,
    };
  }

  const rawStart = Math.max(0, Math.min(replaceStart, doc.text.length));
  const rawEnd = Math.max(rawStart, Math.min(replaceEnd, doc.text.length));
  const start = snapSurrogateOffset(doc.text, rawStart, false);
  const end = snapSurrogateOffset(doc.text, rawEnd, true);

  if (insertedText.length === 0 && end === start + 1) {
    const boundary = doc.boundaryByOffset.get(start);
    if (boundary) {
      if (deleteDirection === "backward") {
        const leftEnd = doc.spans[boundary.leftBlockIndex].endOffset;
        const sel: DistillBufferSelection = { anchor: leftEnd, focus: leftEnd };
        return {
          document: doc,
          selection: sel,
          blockSelection: toBlockSelection(doc, sel),
          blocksChanged: false,
          changedBlockIds: new Set(),
          structuralBoundaryBlocked: true,
        };
      }
      if (deleteDirection === "forward") {
        const rightStart = doc.spans[boundary.rightBlockIndex].startOffset;
        const sel: DistillBufferSelection = { anchor: rightStart, focus: rightStart };
        return {
          document: doc,
          selection: sel,
          blockSelection: toBlockSelection(doc, sel),
          blocksChanged: false,
          changedBlockIds: new Set(),
          structuralBoundaryBlocked: true,
        };
      }
    }
  }

  const startSpan = findSpanForOffset(doc, start)!;
  const endSpan = findSpanForOffset(doc, end)!;

  if (startSpan.blockIndex === endSpan.blockIndex) {
    const block = doc.blocks[startSpan.blockIndex];
    const localStart = Math.max(0, Math.min(start - startSpan.startOffset, block.content.length));
    const localEnd = Math.max(localStart, Math.min(end - startSpan.startOffset, block.content.length));
    const newContent =
      block.content.slice(0, localStart) + insertedText + block.content.slice(localEnd);
    const changed = newContent !== block.content;
    const nextBlocks = changed
      ? doc.blocks.map((item, idx) =>
          idx === startSpan.blockIndex ? { ...item, content: newContent } : item,
        )
      : doc.blocks;
    const nextDoc = changed ? buildWholeDocument(nextBlocks) : doc;
    const nextSpan = nextDoc.spans[startSpan.blockIndex];
    const cursorLocal = snapSurrogateOffset(newContent, localStart + insertedText.length, true);
    const nextCursor = nextSpan.startOffset + cursorLocal;
    const nextSel: DistillBufferSelection = { anchor: nextCursor, focus: nextCursor };
    return {
      document: nextDoc,
      selection: nextSel,
      blockSelection: toBlockSelection(nextDoc, nextSel),
      blocksChanged: changed,
      changedBlockIds: changed ? new Set([block.id]) : new Set(),
      structuralBoundaryBlocked: false,
    };
  }

  const nextBlocks: DistillBlock[] = [];
  const changedIds = new Set<string>();
  let targetLocalCursor = 0;

  for (let i = 0; i < doc.blocks.length; i += 1) {
    const block = doc.blocks[i];
    const span = doc.spans[i];
    if (i < startSpan.blockIndex || i > endSpan.blockIndex) {
      nextBlocks.push(block);
      continue;
    }

    const overlapStart = Math.max(start, span.startOffset);
    const overlapEnd = Math.min(end, span.endOffset);
    const cutStart = Math.max(0, Math.min(overlapStart - span.startOffset, block.content.length));
    const cutEnd = Math.max(cutStart, Math.min(overlapEnd - span.startOffset, block.content.length));

    let newContent = block.content;
    if (i === startSpan.blockIndex) {
      const insertAt = Math.max(0, Math.min(start - span.startOffset, block.content.length));
      targetLocalCursor = insertAt + insertedText.length;
      newContent =
        block.content.slice(0, insertAt) +
        insertedText +
        block.content.slice(Math.max(insertAt, cutEnd));
    } else if (cutStart < cutEnd) {
      newContent = block.content.slice(0, cutStart) + block.content.slice(cutEnd);
    }

    if (newContent !== block.content) {
      changedIds.add(block.id);
      nextBlocks.push({ ...block, content: newContent });
    } else {
      nextBlocks.push(block);
    }
  }

  const nextDoc = changedIds.size > 0 ? buildWholeDocument(nextBlocks) : doc;
  const nextStartSpan = nextDoc.spans[startSpan.blockIndex];
  const clampedLocal = snapSurrogateOffset(
    nextDoc.blocks[startSpan.blockIndex].content,
    targetLocalCursor,
    true,
  );
  const nextCursor = nextStartSpan.startOffset + clampedLocal;
  const nextSel: DistillBufferSelection = { anchor: nextCursor, focus: nextCursor };
  return {
    document: nextDoc,
    selection: nextSel,
    blockSelection: toBlockSelection(nextDoc, nextSel),
    blocksChanged: changedIds.size > 0,
    changedBlockIds: changedIds,
    structuralBoundaryBlocked: false,
  };
}

/**
 * Apply strictly intra-block CodeMirror `ChangeSet` edits directly onto owning blocks using
 * exact CodeMirror change ranges (never scanning for newlines).
 */
export function applyIntraBlockChangeSet(
  doc: DistillWholeDocument,
  changeSet: ChangeSet,
): { document: DistillWholeDocument; changedBlockIds: Set<string> } {
  const editsByBlock = new Map<
    number,
    Array<{ localFrom: number; localTo: number; insert: string }>
  >();

  changeSet.iterChanges((fromA, toA, _fromB, _toB, inserted) => {
    const span = findSpanForOffset(doc, fromA);
    if (!span) return;
    const localFrom = Math.max(
      0,
      Math.min(fromA - span.startOffset, doc.blocks[span.blockIndex].content.length),
    );
    const localTo = Math.max(
      localFrom,
      Math.min(toA - span.startOffset, doc.blocks[span.blockIndex].content.length),
    );
    const list = editsByBlock.get(span.blockIndex) ?? [];
    list.push({ localFrom, localTo, insert: inserted.toString() });
    editsByBlock.set(span.blockIndex, list);
  });

  if (editsByBlock.size === 0) {
    return { document: doc, changedBlockIds: new Set() };
  }

  const changedIds = new Set<string>();
  const nextBlocks = doc.blocks.map((block, index) => {
    const edits = editsByBlock.get(index);
    if (!edits || edits.length === 0) return block;
    let content = block.content;
    for (let i = edits.length - 1; i >= 0; i -= 1) {
      const edit = edits[i];
      content = content.slice(0, edit.localFrom) + edit.insert + content.slice(edit.localTo);
    }
    if (content === block.content) return block;
    changedIds.add(block.id);
    return { ...block, content };
  });

  return {
    document: changedIds.size > 0 ? buildWholeDocument(nextBlocks) : doc,
    changedBlockIds: changedIds,
  };
}

export function blockEquals(a: DistillBlock, b: DistillBlock): boolean {
  return (
    a.id === b.id &&
    (a.key ?? null) === (b.key ?? null) &&
    a.title === b.title &&
    a.enabled === b.enabled &&
    a.content === b.content &&
    JSON.stringify(a.formatOverride ?? null) === JSON.stringify(b.formatOverride ?? null)
  );
}

export function blocksEqual(a: readonly DistillBlock[], b: readonly DistillBlock[]): boolean {
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i += 1) {
    if (!blockEquals(a[i], b[i])) return false;
  }
  return true;
}

/**
 * Compute A's exact compare-and-update `blockPatches` + `blockOrderChange` between a server
 * baseline block list and the user's edited block list.
 */
export function buildStyleBlockPatches(
  baseBlocks: readonly DistillBlock[],
  nextBlocks: readonly DistillBlock[],
): {
  blockPatches: DistillBlockPatch[];
  blockOrderChange?: DistillFieldChange<string[]>;
} {
  const baseById = new Map(baseBlocks.map((b) => [b.id, b]));
  const nextById = new Map(nextBlocks.map((b) => [b.id, b]));
  const blockPatches: DistillBlockPatch[] = [];

  // Deleted blocks
  for (const base of baseBlocks) {
    if (!nextById.has(base.id)) {
      blockPatches.push({
        blockId: base.id,
        action: "delete",
        baseContent: base.content,
        baseTitle: base.title,
      });
    }
  }

  // Added & updated blocks
  for (let idx = 0; idx < nextBlocks.length; idx += 1) {
    const next = nextBlocks[idx];
    const base = baseById.get(next.id);
    if (!base) {
      const prevExistingId = idx > 0 ? nextBlocks[idx - 1].id : null;
      blockPatches.push({
        blockId: next.id,
        action: "add",
        newBlock: { ...next, orderIndex: idx },
        insertAfterBlockId: prevExistingId,
      });
      continue;
    }

    const patch: DistillBlockPatch = {
      blockId: next.id,
      action: "update",
    };
    let hasDiff = false;
    if (base.title !== next.title) {
      patch.title = { base: base.title, next: next.title };
      hasDiff = true;
    }
    if (base.enabled !== next.enabled) {
      patch.enabled = { base: base.enabled, next: next.enabled };
      hasDiff = true;
    }
    if (base.content !== next.content) {
      patch.content = { base: base.content, next: next.content };
      hasDiff = true;
    }
    if (JSON.stringify(base.formatOverride ?? null) !== JSON.stringify(next.formatOverride ?? null)) {
      patch.formatOverride = {
        base: base.formatOverride ?? null,
        next: next.formatOverride ?? null,
      };
      hasDiff = true;
    }
    if ((base.key ?? null) !== (next.key ?? null)) {
      patch.key = { base: base.key ?? null, next: next.key ?? null };
      hasDiff = true;
    }
    if (hasDiff) {
      blockPatches.push(patch);
    }
  }

  const baseOrder = baseBlocks.map((b) => b.id);
  const nextOrder = nextBlocks.map((b) => b.id);
  const orderChanged =
    baseOrder.length !== nextOrder.length ||
    baseOrder.some((id, idx) => id !== nextOrder[idx]);

  return {
    blockPatches,
    blockOrderChange: orderChanged ? { base: baseOrder, next: nextOrder } : undefined,
  };
}

/**
 * Grouped undo/redo history matching A's `DistillEditHistory`:
 * records affected blocks, block order, directed selection, and block-local offsets on both ends,
 * preserving consecutive empty blocks and unrelated blocks merged from another device.
 */
export class DistillEditHistory {
  private undoStack: DistillUndoEntry[] = [];
  private redoStack: DistillUndoEntry[] = [];
  private readonly maxEntries: number;
  private readonly coalesceWindowMs: number;

  constructor(maxEntries = 200, coalesceWindowMs = 800) {
    this.maxEntries = maxEntries;
    this.coalesceWindowMs = coalesceWindowMs;
  }

  get canUndo(): boolean {
    return this.undoStack.length > 0;
  }

  get canRedo(): boolean {
    return this.redoStack.length > 0;
  }

  clear(): void {
    this.undoStack = [];
    this.redoStack = [];
  }

  record(
    beforeBlocks: readonly DistillBlock[],
    afterBlocks: readonly DistillBlock[],
    selectionBefore: DistillBlockSelection | null,
    selectionAfter: DistillBlockSelection | null,
    groupKey: string | null = null,
    nowMs: number = Date.now(),
  ): boolean {
    if (blocksEqual(beforeBlocks, afterBlocks)) return false;

    const beforeOrder = beforeBlocks.map((b) => b.id);
    const afterOrder = afterBlocks.map((b) => b.id);
    const beforeById = new Map(beforeBlocks.map((b) => [b.id, b]));
    const afterById = new Map(afterBlocks.map((b) => [b.id, b]));

    const affectedBefore: DistillBlock[] = [];
    const affectedAfter: DistillBlock[] = [];
    const allIds = new Set<string>([...beforeOrder, ...afterOrder]);
    for (const id of allIds) {
      const prev = beforeById.get(id);
      const next = afterById.get(id);
      if (!prev || !next || !blockEquals(prev, next)) {
        if (prev) affectedBefore.push(prev);
        if (next) affectedAfter.push(next);
      }
    }

    this.redoStack = [];

    const previousTop = this.undoStack[this.undoStack.length - 1];
    const orderSame =
      beforeOrder.length === afterOrder.length &&
      beforeOrder.every((id, idx) => id === afterOrder[idx]);
    const prevOrderSame =
      previousTop !== undefined &&
      previousTop.beforeOrder.length === previousTop.afterOrder.length &&
      previousTop.beforeOrder.every((id, idx) => id === previousTop.afterOrder[idx]);

    const canCoalesce =
      groupKey !== null &&
      previousTop !== undefined &&
      previousTop.groupKey === groupKey &&
      nowMs - previousTop.timestampMs <= this.coalesceWindowMs &&
      prevOrderSame &&
      orderSame &&
      previousTop.affectedBefore.length === 1 &&
      previousTop.affectedAfter.length === 1 &&
      affectedBefore.length === 1 &&
      affectedAfter.length === 1 &&
      previousTop.affectedAfter[0].id === affectedAfter[0].id;

    if (canCoalesce && previousTop) {
      this.undoStack[this.undoStack.length - 1] = {
        ...previousTop,
        affectedAfter,
        selectionAfter,
        timestampMs: nowMs,
      };
      return true;
    }

    if (this.undoStack.length >= this.maxEntries) {
      this.undoStack.shift();
    }
    this.undoStack.push({
      beforeOrder,
      afterOrder,
      affectedBefore,
      affectedAfter,
      selectionBefore,
      selectionAfter,
      groupKey,
      timestampMs: nowMs,
    });
    return true;
  }

  undo(currentBlocks: readonly DistillBlock[]): DistillUndoStepResult | null {
    const entry = this.undoStack.pop();
    if (!entry) return null;
    this.redoStack.push(entry);
    const restored = applyHistoryTransition(
      currentBlocks,
      entry.beforeOrder,
      entry.afterOrder,
      entry.affectedBefore,
      entry.affectedAfter,
    );
    return {
      blocks: restored,
      selection: entry.selectionBefore,
      canUndo: this.canUndo,
      canRedo: this.canRedo,
    };
  }

  redo(currentBlocks: readonly DistillBlock[]): DistillUndoStepResult | null {
    const entry = this.redoStack.pop();
    if (!entry) return null;
    this.undoStack.push(entry);
    const restored = applyHistoryTransition(
      currentBlocks,
      entry.afterOrder,
      entry.beforeOrder,
      entry.affectedAfter,
      entry.affectedBefore,
    );
    return {
      blocks: restored,
      selection: entry.selectionAfter,
      canUndo: this.canUndo,
      canRedo: this.canRedo,
    };
  }
}

function applyHistoryTransition(
  currentBlocks: readonly DistillBlock[],
  targetOrder: readonly string[],
  sourceOrder: readonly string[],
  restoreBlocks: readonly DistillBlock[],
  replacedBlocks: readonly DistillBlock[],
): DistillBlock[] {
  const currentById = new Map<string, DistillBlock>(currentBlocks.map((b) => [b.id, b]));
  const restoreById = new Map<string, DistillBlock>(restoreBlocks.map((b) => [b.id, b]));
  const replacedIds = new Set<string>(replacedBlocks.map((b) => b.id));

  for (const id of replacedIds) {
    if (!restoreById.has(id)) {
      currentById.delete(id);
    }
  }
  for (const [id, block] of restoreById) {
    currentById.set(id, block);
  }

  const sameOrder =
    targetOrder.length === sourceOrder.length &&
    targetOrder.every((id, idx) => id === sourceOrder[idx]);

  const result: DistillBlock[] = [];
  const seen = new Set<string>();

  if (sameOrder) {
    for (const block of currentBlocks) {
      const live = currentById.get(block.id);
      if (live && !seen.has(live.id)) {
        seen.add(live.id);
        result.push(live);
      }
    }
    for (const id of targetOrder) {
      const live = currentById.get(id);
      if (live && !seen.has(live.id)) {
        seen.add(live.id);
        result.push(live);
      }
    }
    return result;
  }

  for (const id of targetOrder) {
    const live = currentById.get(id);
    if (live && !seen.has(id)) {
      seen.add(id);
      result.push(live);
    }
  }
  for (const [id, block] of currentById) {
    if (!seen.has(id)) {
      seen.add(id);
      result.push(block);
    }
  }
  return result;
}

/**
 * Three-way merge between `baseBlocks` (last server baseline), `serverBlocks` (newer remote
 * snapshot), and `localBlocks` (unsaved local edits). Non-conflicting block changes merge cleanly;
 * true concurrent edits on the same block preserve both sides as explicit conflicts.
 */
export function computeThreeWayBlockMerge(
  baseBlocks: readonly DistillBlock[],
  serverBlocks: readonly DistillBlock[],
  localBlocks: readonly DistillBlock[],
): {
  mergedBlocks: DistillBlock[];
  conflicts: DistillEditorConflictItem[];
  serverChangedBlockIds: string[];
  localChangedBlockIds: string[];
} {
  const baseById = new Map(baseBlocks.map((b) => [b.id, b]));
  const serverById = new Map(serverBlocks.map((b) => [b.id, b]));
  const localById = new Map(localBlocks.map((b) => [b.id, b]));

  const mergedById = new Map<string, DistillBlock>();
  const conflicts: DistillEditorConflictItem[] = [];
  const serverChangedBlockIds: string[] = [];
  const localChangedBlockIds: string[] = [];

  const allIds = new Set<string>([
    ...serverBlocks.map((b) => b.id),
    ...localBlocks.map((b) => b.id),
    ...baseBlocks.map((b) => b.id),
  ]);

  for (const id of allIds) {
    const base = baseById.get(id);
    const server = serverById.get(id);
    const local = localById.get(id);

    const serverChanged = !(
      (!base && !server) ||
      (base && server && blockEquals(base, server))
    );
    const localChanged = !(
      (!base && !local) ||
      (base && local && blockEquals(base, local))
    );

    if (serverChanged) serverChangedBlockIds.push(id);
    if (localChanged) localChangedBlockIds.push(id);

    if (!serverChanged && !localChanged) {
      if (server) mergedById.set(id, server);
      continue;
    }
    if (serverChanged && !localChanged) {
      if (server) mergedById.set(id, server);
      continue;
    }
    if (!serverChanged && localChanged) {
      if (local) mergedById.set(id, local);
      continue;
    }

    if (server && local && blockEquals(server, local)) {
      mergedById.set(id, server);
      continue;
    }
    if (!server && !local) {
      continue;
    }

    if (base && server && local) {
      const nextBlock: DistillBlock = { ...server };
      const titleServerChanged = server.title !== base.title;
      const titleLocalChanged = local.title !== base.title;
      if (titleLocalChanged && !titleServerChanged) {
        nextBlock.title = local.title;
      } else if (titleLocalChanged && titleServerChanged && local.title !== server.title) {
        conflicts.push({
          key: `block:${id}:title`,
          field: "block.title",
          blockId: id,
          blockTitle: server.title || local.title,
          baseValue: base.title,
          currentValue: server.title,
          incomingValue: local.title,
          currentBlock: server,
          incomingBlock: local,
        });
      }

      const enabledServerChanged = server.enabled !== base.enabled;
      const enabledLocalChanged = local.enabled !== base.enabled;
      if (enabledLocalChanged && !enabledServerChanged) {
        nextBlock.enabled = local.enabled;
      } else if (enabledLocalChanged && enabledServerChanged && local.enabled !== server.enabled) {
        conflicts.push({
          key: `block:${id}:enabled`,
          field: "block.enabled",
          blockId: id,
          blockTitle: nextBlock.title,
          baseValue: String(base.enabled),
          currentValue: String(server.enabled),
          incomingValue: String(local.enabled),
          currentBlock: server,
          incomingBlock: local,
        });
      }

      const contentServerChanged = server.content !== base.content;
      const contentLocalChanged = local.content !== base.content;
      if (contentLocalChanged && !contentServerChanged) {
        nextBlock.content = local.content;
      } else if (contentLocalChanged && contentServerChanged && local.content !== server.content) {
        conflicts.push({
          key: `block:${id}:content`,
          field: "block.content",
          blockId: id,
          blockTitle: nextBlock.title,
          baseValue: base.content,
          currentValue: server.content,
          incomingValue: local.content,
          currentBlock: server,
          incomingBlock: local,
        });
      }

      mergedById.set(id, nextBlock);
    } else {
      if (server) mergedById.set(id, server);
      else if (local) mergedById.set(id, local);

      conflicts.push({
        key: `block:${id}:content`,
        field: "blocks",
        blockId: id,
        blockTitle: local?.title || server?.title || base?.title || id,
        baseValue: base?.content ?? "",
        currentValue: server?.content ?? "",
        incomingValue: local?.content ?? "",
        currentBlock: server ?? null,
        incomingBlock: local ?? null,
      });
    }
  }

  const baseOrder = baseBlocks.map((b) => b.id);
  const serverOrder = serverBlocks.map((b) => b.id);
  const localOrder = localBlocks.map((b) => b.id);
  const serverReordered =
    serverOrder.length !== baseOrder.length ||
    serverOrder.some((id, idx) => id !== baseOrder[idx]);
  const localReordered =
    localOrder.length !== baseOrder.length ||
    localOrder.some((id, idx) => id !== baseOrder[idx]);

  const primaryOrder = localReordered && !serverReordered ? localOrder : serverOrder;
  const secondaryOrder = primaryOrder === localOrder ? serverOrder : localOrder;

  const mergedBlocks: DistillBlock[] = [];
  const placed = new Set<string>();
  for (const id of [...primaryOrder, ...secondaryOrder]) {
    if (placed.has(id)) continue;
    const block = mergedById.get(id);
    if (block) {
      placed.add(id);
      mergedBlocks.push(block);
    }
  }

  return { mergedBlocks, conflicts, serverChangedBlockIds, localChangedBlockIds };
}

function expandBlockConflict(
  conflict: DistillBlockConflict,
  localById: ReadonlyMap<string, DistillBlock>,
  serverById: ReadonlyMap<string, DistillBlock>,
): DistillEditorConflictItem[] {
  const baseBlock = conflict.baseBlock ?? null;
  const currentBlock = conflict.currentBlock ?? serverById.get(conflict.blockId) ?? null;
  const incomingBlock = conflict.proposedBlock ?? localById.get(conflict.blockId) ?? null;
  const blockTitle = incomingBlock?.title || currentBlock?.title || baseBlock?.title || conflict.blockId;

  if (conflict.kind === "field_conflict" && conflict.conflictedFields.length > 0) {
    return conflict.conflictedFields.map((fieldName) => {
      if (fieldName === "title") {
        return {
          key: `block:${conflict.blockId}:title`,
          field: "block.title",
          blockId: conflict.blockId,
          blockTitle,
          baseValue: baseBlock?.title ?? "",
          currentValue: currentBlock?.title ?? "",
          incomingValue: incomingBlock?.title ?? "",
          currentBlock,
          incomingBlock,
        };
      }
      if (fieldName === "enabled") {
        return {
          key: `block:${conflict.blockId}:enabled`,
          field: "block.enabled",
          blockId: conflict.blockId,
          blockTitle,
          baseValue: baseBlock ? String(baseBlock.enabled) : "",
          currentValue: currentBlock ? String(currentBlock.enabled) : "",
          incomingValue: incomingBlock ? String(incomingBlock.enabled) : "",
          currentBlock,
          incomingBlock,
        };
      }
      return {
        key: `block:${conflict.blockId}:${fieldName}`,
        field: `block.${fieldName}`,
        blockId: conflict.blockId,
        blockTitle,
        baseValue: baseBlock?.content ?? "",
        currentValue: currentBlock?.content ?? "",
        incomingValue: incomingBlock?.content ?? "",
        currentBlock,
        incomingBlock,
      };
    });
  }

  return [
    {
      key: `block:${conflict.blockId}:${conflict.kind}`,
      field: conflict.kind,
      blockId: conflict.blockId,
      blockTitle,
      baseValue: baseBlock?.content ?? "",
      currentValue: currentBlock?.content ?? "",
      incomingValue: incomingBlock?.content ?? "",
      currentBlock,
      incomingBlock,
    },
  ];
}

/**
 * Normalize A's `DistillStyleUpdateResult.PartialConflict` into structured conflict state,
 * preserving every non-conflicting merged block and both sides of every conflict.
 */
export function normalizePartialConflict(
  result: DistillPartialConflictResult,
  baselineBlocks: readonly DistillBlock[],
  localBlocks: readonly DistillBlock[],
): DistillEditorConflictState {
  const serverBlocks = result.style.blocks;
  const localById = new Map(localBlocks.map((b) => [b.id, b]));
  const serverById = new Map(serverBlocks.map((b) => [b.id, b]));

  const items: DistillEditorConflictItem[] = [];

  for (const bc of result.blockConflicts) {
    items.push(...expandBlockConflict(bc, localById, serverById));
  }

  for (let i = 0; i < result.fieldConflicts.length; i += 1) {
    const fc = result.fieldConflicts[i];
    items.push({
      key: `field:${fc.field}:${i}`,
      field: fc.field,
      baseValue: fc.baseJson,
      currentValue: fc.currentJson,
      incomingValue: fc.proposedJson,
    });
  }

  for (let i = 0; i < result.sourceConflicts.length; i += 1) {
    const sc = result.sourceConflicts[i];
    items.push({
      key: `source:${sc.field}:${i}`,
      field: `source.${sc.field}`,
      baseValue: sc.baseValue ?? "",
      currentValue: sc.currentValue ?? "",
      incomingValue: sc.proposedValue ?? "",
    });
  }

  const threeWay = computeThreeWayBlockMerge(baselineBlocks, serverBlocks, localBlocks);

  return {
    currentRevision: result.style.revision,
    currentStyle: result.style,
    mergedBlocks: serverBlocks.length > 0 ? serverBlocks.slice() : threeWay.mergedBlocks,
    localDraftBlocks: localBlocks.slice(),
    mergedFields: [...result.appliedFields, ...result.appliedBlockIds],
    conflicts: items.length > 0 ? items : threeWay.conflicts,
  };
}

/**
 * Compute the post-restore block list locally so a 409 `style_revision_conflict` on restore can
 * present both sides (latest server blocks vs requested restore blocks) without overwriting either.
 */
export function applyVersionBlocksLocally(
  baseBlocks: readonly DistillBlock[],
  versionBlocks: readonly DistillBlock[],
  blockIds?: readonly string[],
): DistillBlock[] {
  if (!blockIds || blockIds.length === 0) {
    return versionBlocks.map((block, idx) => ({ ...block, orderIndex: idx }));
  }
  const snapById = new Map(versionBlocks.map((b) => [b.id, b]));
  const snapKeyCounts = new Map<string, number>();
  for (const b of versionBlocks) {
    if (b.key) snapKeyCounts.set(b.key, (snapKeyCounts.get(b.key) ?? 0) + 1);
  }
  const baseKeyCounts = new Map<string, number>();
  for (const b of baseBlocks) {
    if (b.key) baseKeyCounts.set(b.key, (baseKeyCounts.get(b.key) ?? 0) + 1);
  }

  const next = baseBlocks.map((b) => ({ ...b }));
  for (const reqId of blockIds) {
    const snap = snapById.get(reqId);
    if (!snap) continue;
    let idx = next.findIndex((b) => b.id === reqId);
    if (
      idx < 0 &&
      snap.key &&
      snapKeyCounts.get(snap.key) === 1 &&
      baseKeyCounts.get(snap.key) === 1
    ) {
      idx = next.findIndex((b) => b.key === snap.key);
    }
    if (idx >= 0) {
      next[idx] = { ...snap, id: next[idx].id, orderIndex: idx };
    } else {
      next.push({ ...snap, orderIndex: next.length });
    }
  }
  return next.map((b, idx) => ({ ...b, orderIndex: idx }));
}

/**
 * Build a structured conflict state when a version/finalize/restore/undo request hits 409
 * `style_revision_conflict`. Returns `null` if no block in scope actually diverged between
 * `expectedBlocks`, `remoteStyle.blocks`, and `proposedBlocks`.
 */
export function buildRevisionConflictState(
  expectedBlocks: readonly DistillBlock[],
  remoteStyle: DistillStyleDetail,
  proposedBlocks: readonly DistillBlock[],
  targetBlockIds?: readonly string[],
): DistillEditorConflictState | null {
  const remoteBlocks = remoteStyle.blocks;
  const threeWay = computeThreeWayBlockMerge(expectedBlocks, remoteBlocks, proposedBlocks);
  const items: DistillEditorConflictItem[] = [...threeWay.conflicts];
  const existingKeys = new Set(items.map((item) => item.key));

  const scopeSet =
    targetBlockIds && targetBlockIds.length > 0 ? new Set(targetBlockIds) : null;
  const expectedById = new Map(expectedBlocks.map((b) => [b.id, b]));
  const remoteById = new Map(remoteBlocks.map((b) => [b.id, b]));
  const proposedById = new Map(proposedBlocks.map((b) => [b.id, b]));

  const allIds = new Set<string>([
    ...expectedBlocks.map((b) => b.id),
    ...remoteBlocks.map((b) => b.id),
    ...proposedBlocks.map((b) => b.id),
  ]);

  for (const id of allIds) {
    if (scopeSet && !scopeSet.has(id)) continue;
    const expected = expectedById.get(id);
    const remote = remoteById.get(id);
    const proposed = proposedById.get(id);

    const remoteMatchesExpected =
      (!expected && !remote) || (expected !== undefined && remote !== undefined && blockEquals(expected, remote));
    if (remoteMatchesExpected) continue;

    const remoteMatchesProposed =
      (!proposed && !remote) || (proposed !== undefined && remote !== undefined && blockEquals(proposed, remote));
    if (remoteMatchesProposed) continue;

    if (expected && remote && proposed) {
      const title = remote.title || proposed.title || expected.title || id;
      if (remote.title !== proposed.title && !existingKeys.has(`block:${id}:title`)) {
        existingKeys.add(`block:${id}:title`);
        items.push({
          key: `block:${id}:title`,
          field: "block.title",
          blockId: id,
          blockTitle: title,
          baseValue: expected.title,
          currentValue: remote.title,
          incomingValue: proposed.title,
          currentBlock: remote,
          incomingBlock: proposed,
        });
      }
      if (remote.enabled !== proposed.enabled && !existingKeys.has(`block:${id}:enabled`)) {
        existingKeys.add(`block:${id}:enabled`);
        items.push({
          key: `block:${id}:enabled`,
          field: "block.enabled",
          blockId: id,
          blockTitle: title,
          baseValue: String(expected.enabled),
          currentValue: String(remote.enabled),
          incomingValue: String(proposed.enabled),
          currentBlock: remote,
          incomingBlock: proposed,
        });
      }
      if (remote.content !== proposed.content && !existingKeys.has(`block:${id}:content`)) {
        existingKeys.add(`block:${id}:content`);
        items.push({
          key: `block:${id}:content`,
          field: "block.content",
          blockId: id,
          blockTitle: title,
          baseValue: expected.content,
          currentValue: remote.content,
          incomingValue: proposed.content,
          currentBlock: remote,
          incomingBlock: proposed,
        });
      }
    } else if (!existingKeys.has(`block:${id}:content`)) {
      existingKeys.add(`block:${id}:content`);
      items.push({
        key: `block:${id}:content`,
        field: "blocks",
        blockId: id,
        blockTitle: proposed?.title || remote?.title || expected?.title || id,
        baseValue: expected?.content ?? "",
        currentValue: remote?.content ?? "",
        incomingValue: proposed?.content ?? "",
        currentBlock: remote ?? null,
        incomingBlock: proposed ?? null,
      });
    }
  }

  if (items.length === 0) return null;

  return {
    currentRevision: remoteStyle.revision,
    currentStyle: remoteStyle,
    mergedBlocks: threeWay.mergedBlocks.length > 0 ? threeWay.mergedBlocks : remoteBlocks.slice(),
    localDraftBlocks: proposedBlocks.slice(),
    mergedFields: threeWay.serverChangedBlockIds,
    conflicts: items,
  };
}

/**
 * Reconcile unsaved local blocks from an uncreated `draftId` onto a server style that another tab
 * (e.g. Source tab) already created under the same `draftId`. Matches by immutable ID first, then
 * unique built-in `key`, preserving custom blocks and surfacing real conflicts if both sides wrote
 * different non-empty content to the same block.
 */
export function reconcileNewDraftBlocksOntoExisting(
  existingBlocks: readonly DistillBlock[],
  localBlocks: readonly DistillBlock[],
  initialBlankBlocks: readonly DistillBlock[],
): {
  mergedBlocks: DistillBlock[];
  idMap: Map<string, string>;
  conflicts: DistillEditorConflictItem[];
} {
  const existingById = new Map(existingBlocks.map((b) => [b.id, b]));
  const initialById = new Map(initialBlankBlocks.map((b) => [b.id, b]));

  const existingKeyCounts = new Map<string, number>();
  for (const b of existingBlocks) {
    if (b.key) existingKeyCounts.set(b.key, (existingKeyCounts.get(b.key) ?? 0) + 1);
  }
  const localKeyCounts = new Map<string, number>();
  for (const b of localBlocks) {
    if (b.key) localKeyCounts.set(b.key, (localKeyCounts.get(b.key) ?? 0) + 1);
  }
  const existingByUniqueKey = new Map<string, DistillBlock>();
  for (const b of existingBlocks) {
    if (b.key && existingKeyCounts.get(b.key) === 1 && localKeyCounts.get(b.key) === 1) {
      existingByUniqueKey.set(b.key, b);
    }
  }

  const idMap = new Map<string, string>();
  const matchedExistingIds = new Set<string>();
  const mergedById = new Map<string, DistillBlock>(existingBlocks.map((b) => [b.id, { ...b }]));
  const addedBlocks: DistillBlock[] = [];
  const conflicts: DistillEditorConflictItem[] = [];

  for (const local of localBlocks) {
    const initial = initialById.get(local.id);
    const target =
      existingById.get(local.id) ??
      (local.key ? existingByUniqueKey.get(local.key) : undefined);

    if (!target) {
      if (local.key === null || local.content.length > 0 || !initial || !blockEquals(local, initial)) {
        addedBlocks.push({ ...local });
      }
      continue;
    }

    idMap.set(local.id, target.id);
    matchedExistingIds.add(target.id);

    const nextBlock: DistillBlock = { ...target };
    const titleEdited = initial ? local.title !== initial.title : local.title !== target.title;
    if (titleEdited && local.title !== target.title) {
      if (target.title === (initial?.title ?? target.title)) {
        nextBlock.title = local.title;
      } else {
        conflicts.push({
          key: `block:${target.id}:title`,
          field: "block.title",
          blockId: target.id,
          blockTitle: target.title || local.title,
          baseValue: initial?.title ?? "",
          currentValue: target.title,
          incomingValue: local.title,
          currentBlock: target,
          incomingBlock: { ...local, id: target.id },
        });
      }
    }

    const enabledEdited = initial ? local.enabled !== initial.enabled : local.enabled !== target.enabled;
    if (enabledEdited && local.enabled !== target.enabled) {
      nextBlock.enabled = local.enabled;
    }

    const contentEdited = initial ? local.content !== initial.content : local.content.length > 0;
    if (contentEdited && local.content !== target.content) {
      if (target.content.length === 0 || target.content === (initial?.content ?? "")) {
        nextBlock.content = local.content;
      } else {
        conflicts.push({
          key: `block:${target.id}:content`,
          field: "block.content",
          blockId: target.id,
          blockTitle: nextBlock.title,
          baseValue: initial?.content ?? "",
          currentValue: target.content,
          incomingValue: local.content,
          currentBlock: target,
          incomingBlock: { ...local, id: target.id },
        });
      }
    }

    mergedById.set(target.id, nextBlock);
  }

  // Respect user-initiated block deletion if a local blank block mapped to an existing empty block was deleted.
  const ordered: DistillBlock[] = [];
  for (const existing of existingBlocks) {
    const live = mergedById.get(existing.id);
    if (live && (matchedExistingIds.has(existing.id) || existing.content.length > 0)) {
      ordered.push({ ...live, orderIndex: ordered.length });
    }
  }
  for (const added of addedBlocks) {
    ordered.push({ ...added, orderIndex: ordered.length });
  }

  return { mergedBlocks: ordered, idMap, conflicts };
}
