import { clsx, type ClassValue } from "clsx";
import { twMerge } from "tailwind-merge";

import { useAppStore } from "~/stores/app-store";

export function cn(...inputs: ClassValue[]) {
  return twMerge(clsx(inputs));
}

export function serverNow(): number {
  return Date.now() + useAppStore.getState().clockOffset;
}

const STANDALONE_EMPTY_HTML_COMMENT = /^<!--\s*-->$/;
const ORDERED_LIST_PREFIX = /^\d+[.)]\s+/;
const COMPACT_SUMMARY_MAX_CHARS = 80;

export function extractThinkingTitle(text: string): string | null {
  const lines = text.split(/\r?\n/);

  for (let index = lines.length - 1; index >= 0; index -= 1) {
    const line = lines[index]?.trim();
    if (!line) continue;

    const match = line.match(/^\*\*(.+?)\*\*$/);
    const title = match?.[1]?.trim();
    if (title) {
      return title;
    }
  }

  return null;
}

export function normalizeReasoningSegment(raw: string): string | null {
  const trimmed = raw.trim();
  if (!trimmed || STANDALONE_EMPTY_HTML_COMMENT.test(trimmed)) {
    return null;
  }
  if (!trimmed.includes("```") && trimmed.includes("<!--")) {
    const lines = trimmed.split(/\r?\n/);
    while (lines.length > 0) {
      const last = lines[lines.length - 1]?.trim() ?? "";
      if (!last || STANDALONE_EMPTY_HTML_COMMENT.test(last)) {
        lines.pop();
      } else {
        break;
      }
    }
    const cleaned = lines.join("\n").trim();
    return cleaned || null;
  }
  return trimmed;
}

export function isCompactSummarySegment(segment: string): boolean {
  if (!segment || segment.length > COMPACT_SUMMARY_MAX_CHARS) return false;
  if (segment.includes("\n") || segment.includes("\r")) return false;
  if (
    segment.startsWith("- ") ||
    segment.startsWith("* ") ||
    segment.startsWith("+ ") ||
    segment.startsWith("#") ||
    segment.startsWith(">") ||
    segment.startsWith("```") ||
    segment.startsWith("|") ||
    ORDERED_LIST_PREFIX.test(segment)
  ) {
    return false;
  }
  return true;
}

export function extractStreamingThinkingTitle(
  segments: string[],
  fallbackText: string,
): string | null {
  const boldTitle = extractThinkingTitle(fallbackText);
  if (boldTitle) return boldTitle;
  const latest = segments[segments.length - 1];
  if (!latest || !isCompactSummarySegment(latest)) return null;
  const stripped = latest.replace(/^\*\*(.+?)\*\*$/, "$1").trim();
  return stripped || null;
}
