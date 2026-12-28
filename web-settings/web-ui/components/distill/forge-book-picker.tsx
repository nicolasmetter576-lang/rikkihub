import * as React from "react";
import { createPortal } from "react-dom";
import { Drawer as VaulDrawer } from "vaul";
import {
  AlertTriangle,
  BookOpen,
  ChevronLeft,
  ChevronRight,
  Eye,
  Loader2,
  Search,
  Upload,
  X,
} from "lucide-react";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Input } from "~/components/ui/input";
import { cn } from "~/lib/utils";
import api, { ApiError } from "~/services/api";
import type { ForgeSource } from "@overlay/lib/distill-session";

const PRIMARY_BTN_CLASS = "bg-primary text-[var(--primary-foreground)]! hover:bg-primary/90";
const TOUCH_BTN_CLASS = "min-h-10 sm:min-h-8";
const DRAWER_SNAPS: (number | string)[] = [0.62, 0.94];

const ACCEPTED_BOOK_TYPES =
  ".epub,.txt,.md,.markdown,.html,.htm,.xhtml,.docx,.doc,.pdf,application/epub+zip,application/vnd.openxmlformats-officedocument.wordprocessingml.document,application/msword,application/pdf,text/plain,text/markdown,text/html";

const MAX_UPLOAD_BYTES = 256 * 1024 * 1024;
const MAX_SLICE_CHARS = 200_000;
const PREVIEW_SEGMENT_CHARS = 20_000;
const RANGE_SEPARATOR = "\n\n";
const TOC_ROW_HEIGHT = 56;
const TOC_OVERSCAN = 12;

interface ForgeBookSection {
  title: string;
  preview: string;
  level: number;
  start: number;
  end: number;
  chars: number;
  supplement: boolean;
  selected: boolean;
  startPage?: number | null;
}

interface ForgeBookIssue {
  kind: string;
  offset: number;
  detail?: string;
  count?: number;
}

interface ForgeBookData {
  token: string;
  title: string;
  author: string;
  fileName: string;
  format: string;
  charset?: string | null;
  charsetChoices?: string[];
  charLength: number;
  sections: ForgeBookSection[];
  issues?: ForgeBookIssue[];
  scanPages?: number;
}

interface ForgeBookSlice {
  start: number;
  end: number;
  total: number;
  text: string;
}

interface TextRange {
  start: number;
  end: number;
}

type SheetTab = "chapters" | "preview";

function uploadForgeBook(file: File, signal?: AbortSignal): Promise<ForgeBookData> {
  const formData = new FormData();
  formData.append("file", file, file.name);
  return api.postMultipart<ForgeBookData>("distill/forge-books", formData, {
    retry: 0,
    timeout: false,
    signal,
  });
}

function redecodeForgeBook(
  token: string,
  charset: string,
  signal?: AbortSignal,
): Promise<ForgeBookData> {
  return api.post<ForgeBookData>(
    `distill/forge-books/${encodeURIComponent(token)}/charset`,
    { charset },
    { retry: 0, timeout: false, signal },
  );
}

function readForgeBookSlice(
  token: string,
  start: number,
  end: number,
  signal?: AbortSignal,
): Promise<ForgeBookSlice> {
  return api.get<ForgeBookSlice>(
    `distill/forge-books/${encodeURIComponent(token)}/text?start=${start}&end=${end}`,
    { cache: "no-store", retry: 0, timeout: false, signal },
  );
}

function deleteForgeBookBestEffort(token: string | null | undefined): void {
  if (!token) return;
  void api
    .post(`distill/forge-books/${encodeURIComponent(token)}/delete`, {}, { retry: 0 })
    .catch(() => undefined);
}

function computeSubtreeEnds(sections: readonly ForgeBookSection[]): number[] {
  const n = sections.length;
  const ends = Array.from<number>({ length: n });
  const stack: number[] = [];
  for (let i = n - 1; i >= 0; i -= 1) {
    const level = sections[i].level;
    while (stack.length > 0 && sections[stack[stack.length - 1]].level > level) {
      stack.pop();
    }
    ends[i] = (stack.length > 0 ? stack[stack.length - 1] : n) - 1;
    stack.push(i);
  }
  return ends;
}

function getChapterIndices(sections: readonly ForgeBookSection[]): number[] {
  const out: number[] = [];
  for (let i = 0; i < sections.length; i += 1) {
    const sec = sections[i];
    const isContainerOnly = sec.start === sec.end && (sections[i + 1]?.level ?? 0) > sec.level;
    if (!isContainerOnly) out.push(i);
  }
  return out;
}

function defaultSelection(sections: readonly ForgeBookSection[]): Set<number> {
  const body = new Set<number>();
  for (let i = 0; i < sections.length; i += 1) {
    if (sections[i].selected) body.add(i);
  }
  if (body.size > 0) return body;
  const all = new Set<number>();
  for (let i = 0; i < sections.length; i += 1) all.add(i);
  return all;
}

function getSectionCheckState(
  sections: readonly ForgeBookSection[],
  subtreeEnds: readonly number[],
  selected: ReadonlySet<number>,
  index: number,
): boolean | "indeterminate" {
  const end = subtreeEnds[index] ?? index;
  if (end <= index) {
    return selected.has(index);
  }
  const startCheck = sections[index].end > sections[index].start ? index : index + 1;
  let chosen = 0;
  const total = end - startCheck + 1;
  for (let i = startCheck; i <= end; i += 1) {
    if (selected.has(i)) chosen += 1;
  }
  if (chosen <= 0) return false;
  if (chosen >= total) return true;
  return "indeterminate";
}

function toggleSection(
  sections: readonly ForgeBookSection[],
  subtreeEnds: readonly number[],
  selected: ReadonlySet<number>,
  index: number,
): Set<number> {
  const next = new Set(selected);
  const end = subtreeEnds[index] ?? index;
  if (end <= index) {
    if (next.has(index)) next.delete(index);
    else next.add(index);
    return next;
  }
  const startCheck = sections[index].end > sections[index].start ? index : index + 1;
  let allSelected = true;
  for (let i = startCheck; i <= end; i += 1) {
    if (!selected.has(i)) {
      allSelected = false;
      break;
    }
  }
  for (let i = index; i <= end; i += 1) {
    if (allSelected) next.delete(i);
    else next.add(i);
  }
  return next;
}

function buildSelectedRanges(
  sections: readonly ForgeBookSection[],
  selected: ReadonlySet<number>,
): TextRange[] {
  const ranges: TextRange[] = [];
  for (let i = 0; i < sections.length; i += 1) {
    if (!selected.has(i)) continue;
    const sec = sections[i];
    if (sec.end <= sec.start) continue;
    const last = ranges[ranges.length - 1];
    if (last && last.end === sec.start) {
      last.end = sec.end;
    } else {
      ranges.push({ start: sec.start, end: sec.end });
    }
  }
  return ranges;
}

function virtualLength(ranges: readonly TextRange[]): number {
  if (ranges.length === 0) return 0;
  let total = 0;
  for (let i = 0; i < ranges.length; i += 1) {
    if (i > 0) total += RANGE_SEPARATOR.length;
    total += Math.max(0, ranges[i].end - ranges[i].start);
  }
  return total;
}

function formatChars(chars: number, zh: boolean): string {
  const safe = Math.max(0, Math.round(chars));
  if (zh) {
    if (safe >= 10_000) {
      const wan = Math.round((safe / 10_000) * 10) / 10;
      return `${Number.isInteger(wan) ? wan.toFixed(0) : wan.toFixed(1)} 万字`;
    }
    return `${safe.toLocaleString("zh-CN")} 字`;
  }
  if (safe >= 1_000_000) {
    const m = Math.round((safe / 1_000_000) * 10) / 10;
    return `${Number.isInteger(m) ? m.toFixed(0) : m.toFixed(1)}M chars`;
  }
  if (safe >= 1_000) {
    const k = Math.round((safe / 1_000) * 10) / 10;
    return `${Number.isInteger(k) ? k.toFixed(0) : k.toFixed(1)}k chars`;
  }
  return `${safe.toLocaleString("en-US")} chars`;
}

function sectionDisplayTitle(
  sections: readonly ForgeBookSection[],
  index: number,
  zh: boolean,
): string {
  const sec = sections[index];
  if (!sec) return zh ? `第 ${index + 1} 段` : `Section ${index + 1}`;
  if (sec.title.trim()) return sec.title.trim();
  if (sec.preview.trim()) return sec.preview.trim();
  return zh ? `第 ${index + 1} 段` : `Section ${index + 1}`;
}

function findSectionForOffset(sections: readonly ForgeBookSection[], offset: number): number {
  if (sections.length === 0) return 0;
  const exact = sections.findIndex((s) => s.start === offset && s.end === offset);
  if (exact >= 0) return exact;
  const containing = sections.findIndex((s) => offset >= s.start && offset < s.end);
  if (containing >= 0) return containing;
  for (let i = sections.length - 1; i >= 0; i -= 1) {
    if (sections[i].start <= offset) return i;
  }
  return 0;
}

function formatIssue(
  book: ForgeBookData,
  issue: ForgeBookIssue,
  zh: boolean,
): string {
  const fallbackName = sectionDisplayTitle(
    book.sections,
    findSectionForOffset(book.sections, issue.offset),
    zh,
  );
  const label = issue.detail?.trim() || fallbackName;
  switch (issue.kind) {
    case "garbled":
      return zh
        ? `${label} 含 ${issue.count ?? 1} 处乱码`
        : `${label} has ${issue.count ?? 1} garbled character(s)`;
    case "empty_section":
      return zh ? `空白章节：${label}` : `Empty section: ${label}`;
    case "missing_file":
      return zh ? `缺少内部文件：${label}` : `Missing archive file: ${label}`;
    case "unreadable":
      return zh ? `无法读取内部项：${label}` : `Unreadable archive entry: ${label}`;
    default:
      return label;
  }
}

function formatError(error: unknown, zh: boolean): string {
  const code = error instanceof ApiError ? (error.errorCode ?? "").toLowerCase() : "";
  switch (code) {
    case "book_unsupported":
      return zh
        ? "不支持的文件格式。支持 EPUB、TXT、Markdown、HTML、DOCX、DOC、PDF。"
        : "Unsupported file format. Supports EPUB, TXT, Markdown, HTML, DOCX, DOC, PDF.";
    case "book_encrypted":
      return zh
        ? "这份文件已加密或受保护，无法读取。"
        : "This file is encrypted or protected and cannot be read.";
    case "book_too_large":
      return zh
        ? "文件超出读取上限（文本上限 64 MB、DOC 128 MB、压缩包展开 192 MB、PDF 256 MB 或 1000 万字）。"
        : "File exceeds the reading limit (64 MB text, 128 MB DOC, 192 MB unpacked archive, 256 MB / 10M chars PDF).";
    case "book_damaged":
      return zh
        ? "文件已损坏或结构不完整，无法解析。"
        : "The file appears damaged or incomplete and could not be parsed.";
    case "book_pdf_scan_only":
      return zh
        ? "这份 PDF 像是纯扫描件，没有可读文字层。请先在「提炼」中识别校对。"
        : "This PDF appears to be scanned pages without a text layer. Use Extract to run OCR first.";
    case "book_empty":
      return zh ? "文件内容为空，没有可带入的正文。" : "The file contains no readable text.";
    case "forge_book_not_found":
      return zh
        ? "临时书籍缓存已失效，请重新选择文件。"
        : "Temporary book cache expired. Please choose the file again.";
    default:
      return zh ? "无法读取所选文件，请重试或更换文件。" : "Could not read the selected file.";
  }
}

async function readVirtualSegment(
  token: string,
  ranges: readonly TextRange[],
  segmentStart: number,
  segmentLength: number,
  signal: AbortSignal,
): Promise<string> {
  if (ranges.length === 0 || segmentLength <= 0) return "";
  const targetEnd = segmentStart + segmentLength;
  const parts: string[] = [];
  let virtualPos = 0;

  for (let i = 0; i < ranges.length; i += 1) {
    if (signal.aborted) throw new DOMException("Aborted", "AbortError");
    if (i > 0) {
      const sepStart = virtualPos;
      const sepEnd = sepStart + RANGE_SEPARATOR.length;
      const ovStart = Math.max(sepStart, segmentStart);
      const ovEnd = Math.min(sepEnd, targetEnd);
      if (ovStart < ovEnd) {
        parts.push(RANGE_SEPARATOR.slice(ovStart - sepStart, ovEnd - sepStart));
      }
      virtualPos = sepEnd;
      if (virtualPos >= targetEnd) break;
    }

    const r = ranges[i];
    const rLen = Math.max(0, r.end - r.start);
    const segVStart = virtualPos;
    const segVEnd = segVStart + rLen;
    const ovStart = Math.max(segVStart, segmentStart);
    const ovEnd = Math.min(segVEnd, targetEnd);
    if (ovStart < ovEnd) {
      let cursor = r.start + (ovStart - segVStart);
      const sliceGoal = r.start + (ovEnd - segVStart);
      while (cursor < sliceGoal) {
        const reqEnd = Math.min(cursor + MAX_SLICE_CHARS, sliceGoal);
        const slice = await readForgeBookSlice(token, cursor, reqEnd, signal);
        parts.push(slice.text);
        if (slice.end <= cursor) break;
        cursor = slice.end;
      }
    }
    virtualPos = segVEnd;
    if (virtualPos >= targetEnd) break;
  }

  return parts.join("");
}

/**
 * Fetches 100% of the selected ranges in bounded chunks (<= MAX_SLICE_CHARS each),
 * advancing strictly by the server-returned surrogate-snapped `slice.end` — never truncating the tail.
 */
async function readAllSelectedText(
  token: string,
  ranges: readonly TextRange[],
  signal: AbortSignal,
  onProgress: (loadedChars: number) => void,
): Promise<string> {
  const parts: string[] = [];
  let loaded = 0;

  for (let i = 0; i < ranges.length; i += 1) {
    if (signal.aborted) throw new DOMException("Aborted", "AbortError");
    if (i > 0) {
      parts.push(RANGE_SEPARATOR);
      loaded += RANGE_SEPARATOR.length;
    }
    const r = ranges[i];
    let cursor = r.start;
    while (cursor < r.end) {
      const reqEnd = Math.min(cursor + MAX_SLICE_CHARS, r.end);
      const slice = await readForgeBookSlice(token, cursor, reqEnd, signal);
      parts.push(slice.text);
      const advanced = Math.max(0, slice.end - cursor);
      loaded += advanced;
      onProgress(loaded);
      if (slice.end <= cursor) break;
      cursor = slice.end;
    }
  }

  return parts.join("");
}

export function ForgeBookPicker({
  zh,
  onPicked,
}: {
  zh: boolean;
  onPicked: (source: ForgeSource) => void;
}) {
  const fileInputRef = React.useRef<HTMLInputElement | null>(null);
  const abortRef = React.useRef<AbortController | null>(null);
  const previewAbortRef = React.useRef<AbortController | null>(null);
  const tokenRef = React.useRef<string | null>(null);
  const tocScrollRef = React.useRef<HTMLDivElement | null>(null);

  const [open, setOpen] = React.useState(false);
  const [parsingFileName, setParsingFileName] = React.useState<string | null>(null);
  const [redecoding, setRedecoding] = React.useState(false);
  const [collecting, setCollecting] = React.useState(false);
  const [collectedChars, setCollectedChars] = React.useState(0);
  const [errorMessage, setErrorMessage] = React.useState<string | null>(null);
  const [book, setBook] = React.useState<ForgeBookData | null>(null);
  const [titleInput, setTitleInput] = React.useState("");
  const [selected, setSelected] = React.useState<Set<number>>(() => new Set());
  const [activeTab, setActiveTab] = React.useState<SheetTab>("chapters");
  const [filterQuery, setFilterQuery] = React.useState("");
  const [tocScrollTop, setTocScrollTop] = React.useState(0);
  const [tocViewportHeight, setTocViewportHeight] = React.useState(360);

  const [previewChapterIndex, setPreviewChapterIndex] = React.useState<number | null>(null);
  const [previewSegmentIndex, setPreviewSegmentIndex] = React.useState(0);
  const [previewText, setPreviewText] = React.useState("");
  const [previewLoading, setPreviewLoading] = React.useState(false);
  const [previewError, setPreviewError] = React.useState<string | null>(null);
  const [drawerSnap, setDrawerSnap] = React.useState<number | string | null>(0.62);
  const [isDesktop, setIsDesktop] = React.useState(() =>
    typeof window !== "undefined" && typeof window.matchMedia === "function"
      ? window.matchMedia("(min-width: 768px)").matches
      : true,
  );
  const panelRef = React.useRef<HTMLElement>(null);
  const openerRef = React.useRef<HTMLElement | null>(null);
  const titleId = React.useId();

  React.useEffect(() => {
    if (typeof window === "undefined" || typeof window.matchMedia !== "function") return;
    const mql = window.matchMedia("(min-width: 768px)");
    setIsDesktop(mql.matches);
    const onChange = (e: MediaQueryListEvent) => setIsDesktop(e.matches);
    mql.addEventListener("change", onChange);
    return () => mql.removeEventListener("change", onChange);
  }, []);

  tokenRef.current = book?.token ?? null;

  React.useEffect(() => {
    return () => {
      abortRef.current?.abort();
      previewAbortRef.current?.abort();
      deleteForgeBookBestEffort(tokenRef.current);
    };
  }, []);

  const resetAndClose = React.useCallback(() => {
    abortRef.current?.abort();
    abortRef.current = null;
    previewAbortRef.current?.abort();
    previewAbortRef.current = null;
    deleteForgeBookBestEffort(tokenRef.current);
    tokenRef.current = null;
    setBook(null);
    setParsingFileName(null);
    setRedecoding(false);
    setCollecting(false);
    setCollectedChars(0);
    setErrorMessage(null);
    setTitleInput("");
    setSelected(new Set());
    setActiveTab("chapters");
    setFilterQuery("");
    setTocScrollTop(0);
    setPreviewChapterIndex(null);
    setPreviewSegmentIndex(0);
    setPreviewText("");
    setPreviewError(null);
    setOpen(false);
    const opener = openerRef.current;
    openerRef.current = null;
    if (opener && opener.isConnected) {
      requestAnimationFrame(() => opener.focus({ preventScroll: true }));
    }
  }, []);

  React.useEffect(() => {
    if (!open || !isDesktop || typeof window === "undefined") return;
    requestAnimationFrame(() => {
      const el = panelRef.current;
      if (el && !el.contains(document.activeElement)) {
        el.focus({ preventScroll: true });
      }
    });
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape" && !event.defaultPrevented && !collecting) {
        event.preventDefault();
        event.stopPropagation();
        resetAndClose();
      }
    };
    window.addEventListener("keydown", onKeyDown, true);
    return () => window.removeEventListener("keydown", onKeyDown, true);
  }, [collecting, isDesktop, open, resetAndClose]);

  const triggerFileSelect = React.useCallback(() => {
    if (typeof document !== "undefined" && document.activeElement instanceof HTMLElement) {
      openerRef.current = document.activeElement;
    }
    const input = fileInputRef.current;
    if (!input) return;
    input.value = "";
    input.click();
  }, []);

  const handleFileChange = React.useCallback(
    async (event: React.ChangeEvent<HTMLInputElement>) => {
      const file = event.target.files?.[0];
      event.target.value = "";
      if (!file) return;

      abortRef.current?.abort();
      previewAbortRef.current?.abort();
      deleteForgeBookBestEffort(tokenRef.current);
      tokenRef.current = null;

      setBook(null);
      setTitleInput("");
      setSelected(new Set());
      setFilterQuery("");
      setTocScrollTop(0);
      setActiveTab("chapters");
      setPreviewChapterIndex(null);
      setPreviewSegmentIndex(0);
      setPreviewText("");
      setPreviewError(null);
      setRedecoding(false);
      setCollecting(false);
      setCollectedChars(0);
      setErrorMessage(null);
      setOpen(true);

      if (file.size <= 0) {
        setParsingFileName(null);
        setErrorMessage(
          zh ? "文件内容为空，没有可带入的正文。" : "The file contains no readable text.",
        );
        return;
      }
      if (file.size > MAX_UPLOAD_BYTES) {
        setParsingFileName(null);
        setErrorMessage(
          zh
            ? "文件超出读取上限（最大 256 MB）。"
            : "File exceeds the maximum upload size (256 MB).",
        );
        return;
      }

      const controller = new AbortController();
      abortRef.current = controller;
      setParsingFileName(file.name);
      try {
        const parsed = await uploadForgeBook(file, controller.signal);
        if (controller.signal.aborted) {
          deleteForgeBookBestEffort(parsed.token);
          return;
        }
        tokenRef.current = parsed.token;
        setBook(parsed);
        setTitleInput(parsed.title.trim() || parsed.fileName);
        setSelected(defaultSelection(parsed.sections));
        setParsingFileName(null);
      } catch (err) {
        if (controller.signal.aborted) return;
        setParsingFileName(null);
        setErrorMessage(formatError(err, zh));
      }
    },
    [zh],
  );

  const subtreeEnds = React.useMemo(
    () => (book ? computeSubtreeEnds(book.sections) : []),
    [book],
  );
  const chapterIndices = React.useMemo(
    () => (book ? getChapterIndices(book.sections) : []),
    [book],
  );
  const selectedRanges = React.useMemo(
    () => (book ? buildSelectedRanges(book.sections, selected) : []),
    [book, selected],
  );
  const selectedChars = React.useMemo(() => virtualLength(selectedRanges), [selectedRanges]);
  const selectedChapterCount = React.useMemo(
    () => chapterIndices.reduce((acc, idx) => acc + (selected.has(idx) ? 1 : 0), 0),
    [chapterIndices, selected],
  );
  const hasSelection = selectedRanges.length > 0;

  const filteredIndices = React.useMemo(() => {
    if (!book) return [];
    const needle = filterQuery.trim().toLowerCase();
    if (!needle) return book.sections.map((_, idx) => idx);
    const out: number[] = [];
    for (let i = 0; i < book.sections.length; i += 1) {
      const sec = book.sections[i];
      if (
        sec.title.toLowerCase().includes(needle) ||
        sec.preview.toLowerCase().includes(needle)
      ) {
        out.push(i);
      }
    }
    return out;
  }, [book, filterQuery]);

  const previewRanges = React.useMemo<TextRange[]>(() => {
    if (book && previewChapterIndex !== null) {
      const sec = book.sections[previewChapterIndex];
      if (sec && sec.end > sec.start) return [{ start: sec.start, end: sec.end }];
    }
    return selectedRanges;
  }, [book, previewChapterIndex, selectedRanges]);

  const previewTotalChars = React.useMemo(() => virtualLength(previewRanges), [previewRanges]);
  const previewSegmentCount =
    previewTotalChars <= 0 ? 0 : Math.ceil(previewTotalChars / PREVIEW_SEGMENT_CHARS);
  const safePreviewSegment = Math.max(
    0,
    Math.min(previewSegmentIndex, Math.max(0, previewSegmentCount - 1)),
  );

  React.useEffect(() => {
    if (!open || !book || activeTab !== "preview") return;
    previewAbortRef.current?.abort();

    if (previewRanges.length === 0 || previewTotalChars <= 0) {
      setPreviewText("");
      setPreviewError(null);
      setPreviewLoading(false);
      return;
    }

    const controller = new AbortController();
    previewAbortRef.current = controller;
    setPreviewLoading(true);
    setPreviewError(null);

    void readVirtualSegment(
      book.token,
      previewRanges,
      safePreviewSegment * PREVIEW_SEGMENT_CHARS,
      PREVIEW_SEGMENT_CHARS,
      controller.signal,
    )
      .then((text) => {
        if (controller.signal.aborted) return;
        setPreviewText(text);
        setPreviewLoading(false);
      })
      .catch((err) => {
        if (controller.signal.aborted) return;
        setPreviewText("");
        setPreviewError(formatError(err, zh));
        setPreviewLoading(false);
      });

    return () => {
      controller.abort();
    };
  }, [open, book, activeTab, previewRanges, previewTotalChars, safePreviewSegment, zh]);

  React.useEffect(() => {
    const el = tocScrollRef.current;
    if (!el || activeTab !== "chapters") return;
    const update = () => setTocViewportHeight(el.clientHeight || 360);
    update();
    const ro = typeof ResizeObserver !== "undefined" ? new ResizeObserver(update) : null;
    ro?.observe(el);
    return () => ro?.disconnect();
  }, [open, activeTab, book?.token]);

  const handleCharsetChange = React.useCallback(
    async (charset: string) => {
      if (!book || redecoding || collecting || book.charset === charset) return;
      abortRef.current?.abort();
      const controller = new AbortController();
      abortRef.current = controller;
      setRedecoding(true);
      setErrorMessage(null);
      try {
        const updated = await redecodeForgeBook(book.token, charset, controller.signal);
        if (controller.signal.aborted) return;
        setBook(updated);
        setSelected(defaultSelection(updated.sections));
        setPreviewChapterIndex(null);
        setPreviewSegmentIndex(0);
      } catch (err) {
        if (controller.signal.aborted) return;
        setErrorMessage(formatError(err, zh));
      } finally {
        if (!controller.signal.aborted) setRedecoding(false);
      }
    },
    [book, redecoding, collecting, zh],
  );

  const handleConfirm = React.useCallback(async () => {
    if (!book || collecting || redecoding) return;
    if (selectedRanges.length === 0) {
      setErrorMessage(
        zh
          ? "尚未选择章节，请至少勾选一章正文。"
          : "No chapters selected. Select at least one chapter with text.",
      );
      return;
    }

    abortRef.current?.abort();
    const controller = new AbortController();
    abortRef.current = controller;
    setCollecting(true);
    setCollectedChars(0);
    setErrorMessage(null);

    try {
      const text = await readAllSelectedText(
        book.token,
        selectedRanges,
        controller.signal,
        setCollectedChars,
      );
      if (controller.signal.aborted) return;
      if (!text.trim()) {
        setCollecting(false);
        setErrorMessage(
          zh ? "所选范围没有可读正文。" : "The selected range contains no readable text.",
        );
        return;
      }
      const cleanName = titleInput.trim() || book.title.trim() || book.fileName;
      const source: ForgeSource = {
        styleId: "",
        revision: 0,
        kind: "prose",
        name: cleanName,
        text,
        ranges: [],
      };
      onPicked(source);
      resetAndClose();
    } catch (err) {
      if (controller.signal.aborted) return;
      setCollecting(false);
      setErrorMessage(formatError(err, zh));
    }
  }, [book, collecting, redecoding, selectedRanges, titleInput, onPicked, resetAndClose, zh]);

  const busy = parsingFileName !== null || redecoding || collecting;

  const visibleStart = Math.max(0, Math.floor(tocScrollTop / TOC_ROW_HEIGHT) - TOC_OVERSCAN);
  const visibleEnd = Math.min(
    filteredIndices.length,
    Math.ceil((tocScrollTop + tocViewportHeight) / TOC_ROW_HEIGHT) + TOC_OVERSCAN,
  );
  const visibleSlice = filteredIndices.slice(visibleStart, visibleEnd);

  const sheetHeader = (
    <div className="flex shrink-0 items-start justify-between gap-2 border-b px-4 py-3">
      <div className="min-w-0 flex-1 space-y-0.5">
        <h2 id={titleId} className="text-base font-semibold text-foreground">
          {zh ? "选书带入正文" : "Pick book chapters"}
        </h2>
        <p className="text-xs leading-relaxed text-muted-foreground">
          {zh
            ? "只带入你勾的章节正文，不改动文风库。支持 EPUB、TXT、Markdown、HTML、DOCX、DOC、PDF。"
            : "Brings in only the chapters you select without changing Style Library. Supports EPUB, TXT, Markdown, HTML, DOCX, DOC, PDF."}
        </p>
      </div>
      <div className="flex shrink-0 items-center gap-1">
        <Button
          type="button"
          variant="ghost"
          size="sm"
          disabled={collecting}
          onClick={triggerFileSelect}
          className={cn("gap-1.5", TOUCH_BTN_CLASS)}
        >
          <Upload className="size-3.5" />
          <span className="hidden sm:inline">{zh ? "换一本" : "Choose another"}</span>
        </Button>
        <Button
          type="button"
          variant="ghost"
          size="icon-sm"
          disabled={collecting}
          aria-label={zh ? "关上" : "Close"}
          onClick={resetAndClose}
          className="min-h-10 min-w-10 sm:min-h-8 sm:min-w-8"
        >
          <X className="size-4" />
        </Button>
      </div>
    </div>
  );

  const sheetBody = (
    <div className="flex min-h-0 flex-1 flex-col gap-3 px-4 py-3">
      {errorMessage && (
        <div
          role="alert"
          className="flex items-start gap-2 rounded-lg border border-destructive/40 bg-destructive/10 px-3 py-2 text-xs text-destructive"
        >
          <AlertTriangle className="mt-0.5 size-4 shrink-0" />
          <span className="whitespace-pre-wrap break-words">{errorMessage}</span>
        </div>
      )}

      {parsingFileName !== null ? (
        <div className="flex min-h-[220px] flex-1 flex-col items-center justify-center gap-2 text-sm text-muted-foreground">
          <Loader2 className="size-6 animate-spin" />
          <div>
            {zh ? `正在读取「${parsingFileName}」…` : `Reading "${parsingFileName}"…`}
          </div>
        </div>
      ) : !book ? (
        <div className="flex min-h-[180px] flex-1 flex-col items-center justify-center gap-3 text-sm text-muted-foreground">
          <Button
            type="button"
            onClick={triggerFileSelect}
            className={cn("gap-1.5", PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
          >
            <Upload className="size-4" />
            <span>{zh ? "重选文件" : "Choose another file"}</span>
          </Button>
        </div>
      ) : (
        <div className="flex min-h-0 flex-1 flex-col gap-3">
          {/* Book name + metadata + charset */}
          <div className="shrink-0 space-y-2">
            <div className="flex flex-wrap items-center gap-2">
              <label className="text-xs font-medium text-muted-foreground">
                {zh ? "书名" : "Book name"}
              </label>
              <Input
                value={titleInput}
                disabled={busy}
                onChange={(e) => setTitleInput(e.target.value)}
                className="h-9 min-w-[160px] flex-1 text-sm"
              />
              <Badge variant="secondary" className="uppercase">
                {book.format}
              </Badge>
              <span className="text-xs text-muted-foreground">
                {formatChars(book.charLength, zh)}
              </span>
            </div>

            {book.charsetChoices && book.charsetChoices.length > 0 && (
              <div className="flex flex-wrap items-center gap-1.5">
                <span className="text-xs text-muted-foreground">
                  {zh ? "编码：" : "Encoding:"}
                </span>
                {book.charsetChoices.map((cs) => {
                  const active = (book.charset ?? "").toLowerCase() === cs.toLowerCase();
                  return (
                    <Button
                      key={cs}
                      type="button"
                      size="sm"
                      variant={active ? "secondary" : "outline"}
                      disabled={busy}
                      onClick={() => void handleCharsetChange(cs)}
                      className={cn("h-7 px-2 text-xs", active && "bg-primary/15 text-primary")}
                    >
                      {cs}
                    </Button>
                  );
                })}
              </div>
            )}

            {((book.scanPages ?? 0) > 0 || (book.issues && book.issues.length > 0)) && (
              <div className="space-y-1 rounded-lg bg-muted/60 px-3 py-2 text-xs text-muted-foreground">
                {(book.scanPages ?? 0) > 0 && (
                  <div>
                    {zh
                      ? `有 ${book.scanPages} 页 PDF 扫描页无文字层，已跳过。`
                      : `${book.scanPages} scanned PDF page(s) have no text layer and were skipped.`}
                  </div>
                )}
                {book.issues && book.issues.length > 0 && (
                  <>
                    <div className="font-medium text-foreground">
                      {zh
                        ? `发现 ${book.issues.length} 处读取提示`
                        : `${book.issues.length} reading notice(s) found`}
                    </div>
                    {book.issues.slice(0, 3).map((issue, idx) => (
                      <div key={`${issue.kind}-${issue.offset}-${idx}`}>
                        • {formatIssue(book, issue, zh)}
                      </div>
                    ))}
                  </>
                )}
              </div>
            )}
          </div>

          {/* Soft-tinted segmented tabs */}
          <div className="flex shrink-0 items-center gap-1 rounded-lg bg-muted p-0.5">
            <button
              type="button"
              aria-pressed={activeTab === "chapters"}
              className={cn(
                "min-h-9 flex-1 rounded-md text-xs font-medium transition-colors sm:min-h-8",
                activeTab === "chapters"
                  ? "bg-primary/15 text-primary dark:bg-primary/25 dark:text-foreground"
                  : "text-muted-foreground hover:text-foreground",
              )}
              onClick={() => {
                setActiveTab("chapters");
                setPreviewChapterIndex(null);
              }}
            >
              {zh
                ? `章节目录（${chapterIndices.length}）`
                : `Chapters (${chapterIndices.length})`}
            </button>
            <button
              type="button"
              aria-pressed={activeTab === "preview"}
              className={cn(
                "min-h-9 flex-1 rounded-md text-xs font-medium transition-colors sm:min-h-8",
                activeTab === "preview"
                  ? "bg-primary/15 text-primary dark:bg-primary/25 dark:text-foreground"
                  : "text-muted-foreground hover:text-foreground",
              )}
              onClick={() => setActiveTab("preview")}
            >
              {zh ? "预览范围" : "Preview range"}
            </button>
          </div>

          {/* Body */}
          {activeTab === "chapters" ? (
            <div className="flex min-h-0 flex-1 flex-col gap-2">
              <div className="flex shrink-0 flex-wrap items-center gap-1.5">
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={busy}
                  className="h-8 px-2.5 text-xs"
                  onClick={() => {
                    setSelected(defaultSelection(book.sections));
                    setErrorMessage(null);
                    setPreviewSegmentIndex(0);
                  }}
                >
                  {zh ? "仅选正文" : "Body only"}
                </Button>
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={busy}
                  className="h-8 px-2.5 text-xs"
                  onClick={() => {
                    setSelected(new Set(book.sections.map((_, i) => i)));
                    setErrorMessage(null);
                    setPreviewSegmentIndex(0);
                  }}
                >
                  {zh ? "全选" : "Select all"}
                </Button>
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={busy}
                  className="h-8 px-2.5 text-xs"
                  onClick={() => {
                    setSelected(new Set());
                    setPreviewSegmentIndex(0);
                  }}
                >
                  {zh ? "清空" : "Clear"}
                </Button>

                {book.sections.length > 10 && (
                  <div className="relative ml-auto min-w-[150px] flex-1 sm:max-w-[220px]">
                    <Search className="pointer-events-none absolute top-1/2 left-2.5 size-3.5 -translate-y-1/2 text-muted-foreground" />
                    <Input
                      value={filterQuery}
                      disabled={busy}
                      onChange={(e) => {
                        setFilterQuery(e.target.value);
                        setTocScrollTop(0);
                        if (tocScrollRef.current) tocScrollRef.current.scrollTop = 0;
                      }}
                      placeholder={zh ? "筛选章节…" : "Filter chapters…"}
                      className="h-8 pl-8 text-xs"
                    />
                  </div>
                )}
              </div>

              {filteredIndices.length === 0 ? (
                <div className="flex min-h-[160px] flex-1 items-center justify-center rounded-lg border text-xs text-muted-foreground">
                  {zh ? "没有匹配的章节" : "No matching chapters"}
                </div>
              ) : (
                <div
                  ref={tocScrollRef}
                  onScroll={(e) => setTocScrollTop(e.currentTarget.scrollTop)}
                  className="min-h-[180px] flex-1 overflow-y-auto rounded-lg border"
                >
                  <div
                    className="relative w-full"
                    style={{ height: filteredIndices.length * TOC_ROW_HEIGHT }}
                  >
                    {visibleSlice.map((sectionIndex, offset) => {
                      const rowPos = visibleStart + offset;
                      const sec = book.sections[sectionIndex];
                      const checkState = getSectionCheckState(
                        book.sections,
                        subtreeEnds,
                        selected,
                        sectionIndex,
                      );
                      const displayName = sectionDisplayTitle(book.sections, sectionIndex, zh);
                      const indentPx = Math.min(Math.max(sec.level - 1, 0), 3) * 16;
                      return (
                        <div
                          key={sectionIndex}
                          style={{
                            position: "absolute",
                            top: rowPos * TOC_ROW_HEIGHT,
                            left: 0,
                            right: 0,
                            height: TOC_ROW_HEIGHT,
                            paddingLeft: 10 + indentPx,
                          }}
                          className="flex items-center gap-2.5 border-b border-border/50 pr-2 hover:bg-muted/40"
                        >
                          <Checkbox
                            checked={checkState}
                            disabled={busy}
                            aria-label={displayName}
                            onCheckedChange={() => {
                              setSelected((prev) =>
                                toggleSection(book.sections, subtreeEnds, prev, sectionIndex),
                              );
                              setErrorMessage(null);
                              setPreviewSegmentIndex(0);
                            }}
                          />
                          <button
                            type="button"
                            disabled={busy}
                            onClick={() => {
                              setSelected((prev) =>
                                toggleSection(book.sections, subtreeEnds, prev, sectionIndex),
                              );
                              setErrorMessage(null);
                              setPreviewSegmentIndex(0);
                            }}
                            className="min-w-0 flex-1 text-left"
                          >
                            <div className="flex items-center gap-1.5">
                              <span
                                className={cn(
                                  "truncate text-sm",
                                  sec.level === 1 &&
                                    (subtreeEnds[sectionIndex] ?? sectionIndex) > sectionIndex &&
                                    "font-medium",
                                )}
                              >
                                {displayName}
                              </span>
                              {sec.supplement && (
                                <Badge variant="outline" className="h-4 shrink-0 px-1 text-[10px]">
                                  {zh ? "附页" : "Front/back"}
                                </Badge>
                              )}
                            </div>
                            <div className="truncate text-xs text-muted-foreground">
                              {formatChars(sec.chars, zh)}
                              {sec.startPage
                                ? zh
                                  ? ` · 第 ${sec.startPage} 页`
                                  : ` · P.${sec.startPage}`
                                : ""}
                              {sec.title.trim() && sec.preview.trim()
                                ? ` · ${sec.preview.trim()}`
                                : ""}
                            </div>
                          </button>
                          {sec.end > sec.start && (
                            <Button
                              type="button"
                              size="icon"
                              variant="ghost"
                              disabled={busy}
                              title={zh ? "预览此章" : "Preview section"}
                              aria-label={zh ? "预览此章" : "Preview section"}
                              className="size-8 shrink-0"
                              onClick={() => {
                                setPreviewChapterIndex(sectionIndex);
                                setPreviewSegmentIndex(0);
                                setActiveTab("preview");
                              }}
                            >
                              <Eye className="size-3.5" />
                            </Button>
                          )}
                        </div>
                      );
                    })}
                  </div>
                </div>
              )}
            </div>
          ) : (
            <div className="flex min-h-0 flex-1 flex-col gap-2">
              {previewRanges.length === 0 ? (
                <div className="flex min-h-[180px] flex-1 items-center justify-center rounded-lg border px-4 text-center text-sm text-muted-foreground">
                  {zh
                    ? "请先在章节目录勾选内容，再在这里预览正文范围。"
                    : "Select chapters in the Chapters tab to preview the range."}
                </div>
              ) : (
                <>
                  <div className="flex shrink-0 flex-wrap items-center justify-between gap-2 text-xs text-muted-foreground">
                    {previewChapterIndex !== null ? (
                      <>
                        <span className="truncate font-medium text-foreground">
                          {zh
                            ? `章节预览：${sectionDisplayTitle(book.sections, previewChapterIndex, zh)}`
                            : `Chapter preview: ${sectionDisplayTitle(book.sections, previewChapterIndex, zh)}`}
                        </span>
                        <Button
                          type="button"
                          size="sm"
                          variant="ghost"
                          className="h-7 px-2 text-xs"
                          onClick={() => {
                            setPreviewChapterIndex(null);
                            setPreviewSegmentIndex(0);
                          }}
                        >
                          {zh ? "返回所选范围" : "Back to selected range"}
                        </Button>
                      </>
                    ) : (
                      <span>
                        {zh
                          ? `共 ${previewRanges.length} 段范围 · 总计 ${formatChars(previewTotalChars, true)}`
                          : `${previewRanges.length} range(s) · ${formatChars(previewTotalChars, false)} total`}
                      </span>
                    )}
                  </div>

                  {previewSegmentCount > 1 && (
                    <div className="flex shrink-0 items-center justify-between gap-2">
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={safePreviewSegment <= 0 || previewLoading}
                        onClick={() => setPreviewSegmentIndex(Math.max(0, safePreviewSegment - 1))}
                        className="h-8 gap-1 px-2.5 text-xs"
                      >
                        <ChevronLeft className="size-3.5" />
                        <span>{zh ? "上一段" : "Previous"}</span>
                      </Button>
                      <span className="text-xs text-muted-foreground">
                        {zh
                          ? `第 ${safePreviewSegment + 1} / ${previewSegmentCount} 段`
                          : `Segment ${safePreviewSegment + 1} / ${previewSegmentCount}`}
                      </span>
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={safePreviewSegment >= previewSegmentCount - 1 || previewLoading}
                        onClick={() =>
                          setPreviewSegmentIndex(
                            Math.min(previewSegmentCount - 1, safePreviewSegment + 1),
                          )
                        }
                        className="h-8 gap-1 px-2.5 text-xs"
                      >
                        <span>{zh ? "下一段" : "Next"}</span>
                        <ChevronRight className="size-3.5" />
                      </Button>
                    </div>
                  )}

                  <div className="min-h-[180px] flex-1 overflow-y-auto rounded-lg border bg-muted/20 p-3">
                    {previewLoading ? (
                      <div className="flex h-full min-h-[150px] items-center justify-center text-muted-foreground">
                        <Loader2 className="size-5 animate-spin" />
                      </div>
                    ) : previewError ? (
                      <div className="text-xs text-destructive">{previewError}</div>
                    ) : (
                      <div className="whitespace-pre-wrap break-words text-sm leading-relaxed select-text">
                        {previewText}
                      </div>
                    )}
                  </div>
                </>
              )}
            </div>
          )}
        </div>
      )}
    </div>
  );

  const sheetFooter = book ? (
    <div className="flex shrink-0 flex-col gap-2 border-t bg-background px-4 py-3 sm:flex-row sm:items-center sm:justify-between">
      <div className={cn("text-xs", hasSelection ? "text-muted-foreground" : "text-destructive")}>
        {hasSelection
          ? zh
            ? `已选 ${selectedChapterCount} / ${chapterIndices.length} 章 · ${formatChars(selectedChars, true)}`
            : `${selectedChapterCount} / ${chapterIndices.length} chapters · ${formatChars(selectedChars, false)}`
          : zh
            ? "尚未选择章节，请至少勾选一章正文。"
            : "No chapters selected. Select at least one chapter."}
      </div>

      <div className="flex items-center justify-end gap-2">
        <Button
          type="button"
          variant="ghost"
          size="sm"
          disabled={collecting}
          onClick={resetAndClose}
          className={TOUCH_BTN_CLASS}
        >
          {zh ? "取消" : "Cancel"}
        </Button>
        {/* Commander Note #7: Dimmed confirm stays clickable and states what is missing */}
        <Button
          type="button"
          size="sm"
          disabled={busy}
          aria-disabled={!hasSelection || undefined}
          onClick={() => void handleConfirm()}
          className={cn(
            "gap-1.5",
            PRIMARY_BTN_CLASS,
            TOUCH_BTN_CLASS,
            !hasSelection && "opacity-50 hover:opacity-60",
          )}
        >
          {collecting && <Loader2 className="size-3.5 animate-spin" />}
          <span>
            {collecting
              ? zh
                ? `正在整理（${formatChars(collectedChars, true)} / ${formatChars(selectedChars, true)}）…`
                : `Collecting (${formatChars(collectedChars, false)} / ${formatChars(selectedChars, false)})…`
              : zh
                ? "带入所选正文"
                : "Bring selected prose"}
          </span>
        </Button>
      </div>
    </div>
  ) : null;

  return (
    <>
      <input
        ref={fileInputRef}
        type="file"
        accept={ACCEPTED_BOOK_TYPES}
        className="hidden"
        onChange={handleFileChange}
      />

      <Button
        type="button"
        variant="outline"
        size="sm"
        onClick={triggerFileSelect}
        className={cn("gap-1.5", TOUCH_BTN_CLASS)}
      >
        <BookOpen className="size-4" />
        <span>{zh ? "选书带入正文" : "Import book prose"}</span>
      </Button>

      {open &&
        (isDesktop && typeof document !== "undefined" ? (
          createPortal(
            <aside
              ref={panelRef}
              tabIndex={-1}
              role="dialog"
              aria-modal="false"
              aria-labelledby={titleId}
              className="fixed inset-y-0 right-0 z-40 flex w-[min(560px,92vw)] flex-col border-l bg-background text-foreground shadow-xl outline-none animate-in slide-in-from-right duration-200"
            >
              {sheetHeader}
              {sheetBody}
              {sheetFooter}
            </aside>,
            document.body,
          )
        ) : (
          <VaulDrawer.Root
            open={open}
            onOpenChange={(nextOpen) => {
              if (!nextOpen && !collecting) resetAndClose();
            }}
            handleOnly
            snapPoints={DRAWER_SNAPS}
            fadeFromIndex={1}
            activeSnapPoint={drawerSnap}
            setActiveSnapPoint={setDrawerSnap}
            modal={false}
          >
            <VaulDrawer.Portal>
              <VaulDrawer.Content className="fixed inset-x-0 bottom-0 z-50 flex h-[100dvh] flex-col rounded-t-2xl border-t bg-background text-foreground shadow-2xl outline-none">
                <div
                  className="flex min-h-0 flex-col pb-[env(safe-area-inset-bottom)]"
                  style={{ height: `${(drawerSnap === 0.94 ? 0.94 : 0.62) * 100}%` }}
                >
                  <div className="flex shrink-0 cursor-ns-resize touch-none flex-col items-center py-2">
                    <VaulDrawer.Handle className="h-1.5 w-12 rounded-full bg-muted-foreground/30" />
                  </div>
                  {sheetHeader}
                  <div data-vaul-no-drag="" className="flex min-h-0 flex-1 flex-col">
                    {sheetBody}
                  </div>
                  {sheetFooter}
                </div>
              </VaulDrawer.Content>
            </VaulDrawer.Portal>
          </VaulDrawer.Root>
        ))}
    </>
  );
}
