export interface StoppedQuote {
  sourceId: string;
  slot: number;
  start: number;
  end: number;
  lineEndings?: string[];
}

export type InsertDraft = (text: string, stoppedQuotes?: StoppedQuote[]) => boolean;
export type DraftEntry = string | { quote: string };

export interface DraftInsertUndo {
  oldText: string;
  oldStart: number;
  oldEnd: number;
  oldDirection?: HTMLTextAreaElement["selectionDirection"];
  spans: Array<[number, number]>;
  stoppedQuotes?: StoppedQuote[];
}

export interface DraftInsertResult {
  text: string;
  caret: number;
  undos: DraftInsertUndo[];
}

export interface DraftUndoResult {
  text: string;
  start: number;
  end: number;
  direction?: HTMLTextAreaElement["selectionDirection"];
  undos: DraftInsertUndo[];
}

function isHighSurrogate(code: number): boolean {
  return code >= 0xd800 && code <= 0xdbff;
}

function isLowSurrogate(code: number): boolean {
  return code >= 0xdc00 && code <= 0xdfff;
}

export function safeBoundary(text: string, index: number): number {
  const clamped = Math.max(0, Math.min(text.length, index));
  if (
    clamped > 0 &&
    clamped < text.length &&
    isHighSurrogate(text.charCodeAt(clamped - 1)) &&
    isLowSurrogate(text.charCodeAt(clamped))
  ) {
    return clamped + 1;
  }
  return clamped;
}

export function shiftInsertUndos(
  undos: readonly DraftInsertUndo[],
  from: number,
  to: number,
  newLength: number,
): DraftInsertUndo[] {
  if (!undos.length) return [];
  const delta = newLength - (to - from);
  const result: DraftInsertUndo[] = [];
  for (const op of undos) {
    const nextSpans: Array<[number, number]> = [];
    for (const [a, b] of op.spans) {
      if (a < from) {
        const end = Math.min(from, b);
        if (a < end) nextSpans.push([a, end]);
      }
      if (b > to) {
        const start = Math.max(to, a) + delta;
        const end = b + delta;
        if (start < end) nextSpans.push([start, end]);
      }
    }
    if (nextSpans.length) {
      const next = { ...op, spans: nextSpans };
      if (op.stoppedQuotes) {
        next.stoppedQuotes = op.stoppedQuotes.flatMap(quote => {
          if (quote.end <= from) return [quote];
          if (quote.start >= to) return [{ ...quote, start: quote.start + delta, end: quote.end + delta }];
          return [];
        });
      }
      result.push(next);
    }
  }
  return result;
}

/**
 * Inserts text at the active cursor position without overwriting any selected text.
 * Supports repeated identical inserts and per-insertion undo that preserves subsequent typing.
 */
export function insertAtCursor(
  text: string,
  selectionStart: number,
  selectionEnd: number,
  entry: DraftEntry,
  undos: readonly DraftInsertUndo[] = [],
  direction: "forward" | "backward" | "none" = "none",
  stoppedQuotes?: StoppedQuote[],
): DraftInsertResult {
  const start = Math.max(0, Math.min(text.length, selectionStart));
  const end = Math.max(0, Math.min(text.length, selectionEnd));
  if (!entry) {
    return { text, caret: end, undos: [...undos] };
  }
  // Ordinary message quotes always follow the selection, including backward selections.
  const at = safeBoundary(text, typeof entry === "string" && direction === "backward" ? start : end);
  const before = text.slice(0, at);
  const after = text.slice(at);
  const prefix = before && !before.endsWith("\n") ? "\n" : "";
  const suffix = after && !after.startsWith("\n") ? "\n" : "";
  const added = typeof entry === "string"
    ? prefix + entry + suffix
    : prefix + entry.quote.split(/\r\n?|\n/).map(line => `> ${line}`).join("\n") + "\n\n";
  const shifted = shiftInsertUndos(undos, at, at, added.length);
  const op: DraftInsertUndo = {
    oldText: text,
    oldStart: start,
    oldEnd: end,
    ...(start !== end && { oldDirection: direction }),
    spans: [[at, at + added.length]],
  };
  if (stoppedQuotes?.length) {
    const offset = at + prefix.length;
    op.stoppedQuotes = stoppedQuotes.map(quote => ({
      ...quote,
      start: quote.start + offset,
      end: quote.end + offset,
    }));
  }
  return {
    text: before + added + after,
    caret: at + added.length,
    undos: [...shifted, op],
  };
}

/**
 * Shifts tracked insertion spans when the user manually edits the draft,
 * ensuring later undo removes only the inserted spans and keeps manual typing intact.
 */
export function trackManualEdit(
  oldText: string,
  newText: string,
  undos: readonly DraftInsertUndo[] | undefined,
): DraftInsertUndo[] | undefined {
  if (!undos?.length || oldText === newText) return undos ? [...undos] : undefined;
  let left = 0;
  const minLen = Math.min(oldText.length, newText.length);
  while (left < minLen && oldText[left] === newText[left]) left++;
  let right = 0;
  const maxRight = minLen - left;
  while (
    right < maxRight &&
    oldText[oldText.length - 1 - right] === newText[newText.length - 1 - right]
  ) {
    right++;
  }
  const from = left;
  const to = oldText.length - right;
  const newLength = newText.length - left - right;
  const next = shiftInsertUndos(undos, from, to, newLength);
  return next.length ? next : undefined;
}

export function undoLastInsert(
  text: string,
  caret: number,
  undos: readonly DraftInsertUndo[] | undefined,
): DraftUndoResult | null {
  if (!undos?.length) return null;
  const op = undos[undos.length - 1];
  let remaining = undos.slice(0, -1);
  let current = text;
  let nextCaret = Math.max(0, Math.min(current.length, caret));
  for (let i = op.spans.length - 1; i >= 0; i--) {
    const [rawA, rawB] = op.spans[i];
    const a = Math.max(0, Math.min(current.length, rawA));
    const b = Math.max(a, Math.min(current.length, rawB));
    if (a >= b) continue;
    current = current.slice(0, a) + current.slice(b);
    remaining = shiftInsertUndos(remaining, a, b, 0);
    if (nextCaret > a) {
      nextCaret -= Math.min(b, nextCaret) - a;
    }
  }
  if (current === op.oldText) {
    return {
      text: current,
      start: Math.max(0, Math.min(current.length, op.oldStart)),
      end: Math.max(0, Math.min(current.length, op.oldEnd)),
      ...(op.oldDirection && { direction: op.oldDirection }),
      undos: remaining,
    };
  }
  const safe = safeBoundary(current, nextCaret);
  return {
    text: current,
    start: safe,
    end: safe,
    undos: remaining,
  };
}

/**
 * Returns the UTF-16 character offset in [text] matching the longest valid Unicode prefix
 * whose UTF-8 byte length is at most [retainedBytes].
 */
export function utf8PrefixCharOffset(text: string, retainedBytes: number): number {
  if (retainedBytes <= 0 || !text) return 0;
  let bytes = 0;
  let index = 0;
  while (index < text.length) {
    const code = text.charCodeAt(index);
    const isPair =
      isHighSurrogate(code) &&
      index + 1 < text.length &&
      isLowSurrogate(text.charCodeAt(index + 1));
    const charBytes = isPair ? 4 : code <= 0x7f ? 1 : code <= 0x7ff ? 2 : 3;
    if (bytes + charBytes > retainedBytes) break;
    bytes += charBytes;
    index += isPair ? 2 : 1;
  }
  return index;
}

export function utf8EndCharOffset(text: string, endBytes: number): number {
  if (endBytes <= 0 || !text) return 0;
  let bytes = 0;
  let index = 0;
  while (index < text.length && bytes < endBytes) {
    const code = text.charCodeAt(index);
    const isPair =
      isHighSurrogate(code) &&
      index + 1 < text.length &&
      isLowSurrogate(text.charCodeAt(index + 1));
    const charBytes = isPair ? 4 : code <= 0x7f ? 1 : code <= 0x7ff ? 2 : 3;
    bytes += charBytes;
    index += isPair ? 2 : 1;
  }
  return index;
}

export function extractMissingSuffix(
  fullText: string,
  retainedBytes: number | null | undefined,
): string {
  if (retainedBytes == null || retainedBytes <= 0) return fullText;
  const offset = utf8PrefixCharOffset(fullText, retainedBytes);
  return offset >= fullText.length ? "" : fullText.slice(offset);
}

/**
 * Extracts the union of unread UTF-8 byte ranges [start, end), aligned outward to valid
 * Unicode boundaries so split multi-byte characters are never dropped or duplicated.
 */
export function extractMissingRanges(
  fullText: string,
  ranges: ReadonlyArray<{ start: number; end: number }>,
): string {
  if (!fullText || !ranges.length) return "";
  const spans: Array<[number, number]> = [];
  for (const range of ranges) {
    if (range.end <= range.start) continue;
    const start = utf8PrefixCharOffset(fullText, range.start);
    const end = Math.max(start, Math.min(fullText.length, utf8EndCharOffset(fullText, range.end)));
    if (start < end) spans.push([start, end]);
  }
  if (!spans.length) return "";
  spans.sort((a, b) => a[0] - b[0]);
  const merged: Array<[number, number]> = [];
  for (const [start, end] of spans) {
    const prev = merged[merged.length - 1];
    if (!prev || start > prev[1]) {
      merged.push([start, end]);
    } else if (end > prev[1]) {
      prev[1] = end;
    }
  }
  return merged
    .map(([start, end]) => fullText.slice(start, end))
    .filter(Boolean)
    .join("\n\n");
}
