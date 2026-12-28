import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import {
  ArrowDown,
  ArrowUp,
  BookOpen,
  ChevronDown,
  ChevronUp,
  FileText,
  Lock,
  Pencil,
  Plus,
  Save,
  Scissors,
  ShieldCheck,
  Sparkles,
  Trash2,
  X,
} from "lucide-react";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
import { distillApi } from "@overlay/lib/distill";
import { ForgeBookPicker } from "./forge-book-picker";
import { createId } from "@overlay/lib/id";
import { distillTrialApi, type DistillTrialTask } from "@overlay/lib/distill-trial";
import type {
  DistillBlock,
  DistillStyleDetail,
  DistillStyleSummary,
  DistillTemplate,
} from "@overlay/lib/distill-types";
import {
  forgeApi,
  type ForgeDraft,
  type ForgeSource,
  type ForgeSpan,
} from "@overlay/lib/distill-session";
import {
  makeForgeSource,
  makeForgeSpan,
  snapUtf16Offset,
  sourceDisplayName,
  tx,
} from "./forge-work-shared";

export type MarkKind = "lock" | "delete" | "keep" | "comment";
export type NonStyleSourceKind = "prose" | "prompt" | "text";

function markKindLabel(kind: string, zh: boolean): string {
  switch (kind) {
    case "lock":
      return tx(zh, "锁定原句", "Lock verbatim");
    case "delete":
      return tx(zh, "拟删", "Mark delete");
    case "keep":
      return tx(zh, "务必保留", "Must keep");
    case "comment":
      return tx(zh, "批注", "Comment");
    default:
      return kind;
  }
}

function markKindBadgeClass(kind: string): string {
  switch (kind) {
    case "lock":
      return "border-amber-500/50 bg-amber-500/15 text-amber-900 dark:text-amber-200";
    case "delete":
      return "border-rose-500/50 bg-rose-500/15 text-rose-900 dark:text-rose-200";
    case "keep":
      return "border-teal-600/50 bg-teal-600/15 text-teal-900 dark:text-teal-200";
    default:
      return "border-sky-500/50 bg-sky-500/15 text-sky-900 dark:text-sky-200";
  }
}

function resolveVersionBlocks(
  detail: DistillStyleDetail | undefined,
  source: ForgeSource,
  candidates: readonly { id: string; items: readonly { targetBlockId?: string | null; heading: string; content: string }[] }[],
): DistillBlock[] {
  if (!detail) return [];
  if (source.candidateId) {
    const cand = candidates.find((c) => c.id === source.candidateId);
    if (cand && cand.items.length > 0) {
      return detail.blocks.map((block) => {
        const matched = cand.items.find((item) => item.targetBlockId === block.id);
        return matched ? { ...block, content: matched.content } : block;
      });
    }
  }
  return detail.blocks;
}

// ---- Single Style Source Card (version, candidate, blocks, spans, locks, materials) ----

function StyleSourceCard({
  source,
  index,
  isPrimary,
  canMoveUp,
  canMoveDown,
  canRemove,
  styles,
  marks,
  markKinds,
  showMaterialRef,
  busy,
  zh,
  onUpdateSource,
  onRemove,
  onMove,
  onMakePrimary,
  onAddMark,
  onRemoveMark,
}: {
  source: ForgeSource;
  index: number;
  isPrimary: boolean;
  canMoveUp: boolean;
  canMoveDown: boolean;
  canRemove: boolean;
  styles: readonly DistillStyleSummary[];
  marks: readonly ForgeSpan[];
  markKinds: readonly MarkKind[];
  showMaterialRef: boolean;
  busy: boolean;
  zh: boolean;
  onUpdateSource: (next: ForgeSource) => void;
  onRemove: () => void;
  onMove: (delta: -1 | 1) => void;
  onMakePrimary?: () => void;
  onAddMark: (mark: ForgeSpan) => void;
  onRemoveMark: (index: number) => void;
}) {
  const styleId = source.styleId?.trim() ?? "";
  const [expanded, setExpanded] = React.useState(index === 0);
  const [activeBlockId, setActiveBlockId] = React.useState<string | null>(null);
  const [pendingSelection, setPendingSelection] = React.useState<{
    blockId: string;
    start: number;
    end: number;
    quote: string;
  } | null>(null);
  const [markComment, setMarkComment] = React.useState("");

  const detailQuery = useQuery({
    queryKey: ["distill", "forge-style-detail", styleId],
    queryFn: ({ signal }) => distillApi.getStyle(styleId, { signal }),
    enabled: Boolean(styleId),
    retry: false,
    staleTime: 30_000,
  });

  const versionsQuery = useQuery({
    queryKey: ["distill", "forge-style-versions", styleId],
    queryFn: ({ signal }) => distillApi.listVersions(styleId, { signal }),
    enabled: Boolean(styleId) && expanded,
    retry: false,
    staleTime: 30_000,
  });

  const candidatesQuery = useQuery({
    queryKey: ["distill", "forge-style-candidates", styleId],
    queryFn: ({ signal }) => distillApi.listCandidates(styleId, { signal }),
    enabled: Boolean(styleId) && expanded,
    retry: false,
    staleTime: 30_000,
  });

  const materialsQuery = useQuery({
    queryKey: ["distill", "forge-style-materials", styleId],
    queryFn: ({ signal }) => distillApi.listMaterials(styleId, { signal }),
    enabled: Boolean(styleId) && expanded && showMaterialRef,
    retry: false,
    staleTime: 30_000,
  });

  const versionDetailQuery = useQuery({
    queryKey: ["distill", "forge-style-version-detail", styleId, source.versionId ?? ""],
    queryFn: ({ signal }) =>
      distillApi.getVersion(styleId, source.versionId ?? "", { signal }),
    enabled: Boolean(styleId && source.versionId && expanded),
    retry: false,
    staleTime: 60_000,
  });

  const detail = detailQuery.data;
  const versions = versionsQuery.data ?? [];
  const candidates = candidatesQuery.data ?? [];
  const materials = materialsQuery.data ?? [];

  const blocks: DistillBlock[] = React.useMemo(() => {
    if (source.versionId && versionDetailQuery.data?.snapshot?.blocks) {
      return versionDetailQuery.data.snapshot.blocks;
    }
    return resolveVersionBlocks(detail, source, candidates);
  }, [candidates, detail, source, versionDetailQuery.data]);

  const selectedBlockIds = source.blockIds ?? null;
  const allBlocksSelected = selectedBlockIds === null;
  const ranges = source.ranges ?? [];
  const enabledBlocks = blocks.filter((b) => b.enabled !== false);
  const activeBlockCount = allBlocksSelected
    ? enabledBlocks.length
    : blocks.filter((b) => selectedBlockIds.includes(b.id)).length;

  const sourceMarks = marks
    .map((mark, idx) => ({ mark, idx }))
    .filter(({ mark }) => blocks.some((b) => b.id === mark.blockId));

  const versionSelectValue = source.versionId
    ? `v:${source.versionId}`
    : source.candidateId
      ? `c:${source.candidateId}`
      : "current";

  const handleStylePick = (nextStyleId: string) => {
    const summary = styles.find((s) => s.id === nextStyleId);
    setActiveBlockId(null);
    setPendingSelection(null);
    onUpdateSource(
      makeForgeSource({
        kind: "style",
        styleId: nextStyleId,
        revision: summary?.revision ?? 0,
        name: summary?.name ?? "",
        blockIds: null,
        ranges: [],
      }),
    );
  };

  const handleVersionPick = (raw: string) => {
    setPendingSelection(null);
    if (raw === "current") {
      onUpdateSource(
        makeForgeSource({
          kind: "style",
          styleId,
          revision: detail?.revision ?? source.revision ?? 0,
          name: source.name || detail?.name || "",
          blockIds: source.blockIds ?? null,
          materialId: source.materialId ?? null,
          ranges,
        }),
      );
      return;
    }
    if (raw.startsWith("v:")) {
      const versionId = raw.slice(2);
      onUpdateSource(
        makeForgeSource({
          kind: "style",
          styleId,
          revision: detail?.revision ?? source.revision ?? 0,
          versionId,
          name: source.name || detail?.name || "",
          blockIds: source.blockIds ?? null,
          materialId: source.materialId ?? null,
          ranges,
        }),
      );
      return;
    }
    if (raw.startsWith("c:")) {
      const candidateId = raw.slice(2);
      onUpdateSource(
        makeForgeSource({
          kind: "style",
          styleId,
          revision: detail?.revision ?? source.revision ?? 0,
          candidateId,
          name: source.name || detail?.name || "",
          blockIds: source.blockIds ?? null,
          materialId: source.materialId ?? null,
          ranges,
        }),
      );
    }
  };

  const toggleBlockSelection = (blockId: string, checked: boolean) => {
    const baseSet = new Set(
      allBlocksSelected ? enabledBlocks.map((b) => b.id) : selectedBlockIds,
    );
    if (checked) {
      baseSet.add(blockId);
    } else {
      baseSet.delete(blockId);
    }
    const nextList = Array.from(baseSet);
    onUpdateSource(
      makeForgeSource({
        kind: "style",
        styleId,
        revision: detail?.revision ?? source.revision ?? 0,
        versionId: source.versionId ?? null,
        candidateId: source.candidateId ?? null,
        name: source.name || detail?.name || "",
        blockIds: nextList,
        materialId: source.materialId ?? null,
        ranges,
      }),
    );
  };

  const setAllBlocks = () => {
    onUpdateSource(
      makeForgeSource({
        kind: "style",
        styleId,
        revision: detail?.revision ?? source.revision ?? 0,
        versionId: source.versionId ?? null,
        candidateId: source.candidateId ?? null,
        name: source.name || detail?.name || "",
        blockIds: null,
        materialId: source.materialId ?? null,
        ranges,
      }),
    );
  };

  const addRange = (span: ForgeSpan) => {
    onUpdateSource(
      makeForgeSource({
        kind: "style",
        styleId,
        revision: detail?.revision ?? source.revision ?? 0,
        versionId: source.versionId ?? null,
        candidateId: source.candidateId ?? null,
        name: source.name || detail?.name || "",
        blockIds: source.blockIds ?? null,
        materialId: source.materialId ?? null,
        ranges: [...ranges, span],
      }),
    );
  };

  const removeRange = (rangeIdx: number) => {
    onUpdateSource(
      makeForgeSource({
        kind: "style",
        styleId,
        revision: detail?.revision ?? source.revision ?? 0,
        versionId: source.versionId ?? null,
        candidateId: source.candidateId ?? null,
        name: source.name || detail?.name || "",
        blockIds: source.blockIds ?? null,
        materialId: source.materialId ?? null,
        ranges: ranges.filter((_, i) => i !== rangeIdx),
      }),
    );
  };

  const displayName = sourceDisplayName(source, styles, index, zh);

  return (
    <div className="rounded-xl border bg-card px-3.5 py-3 shadow-2xs">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex min-w-0 flex-1 flex-wrap items-center gap-2">
          {isPrimary ? (
            <Badge className="bg-[#13645c] text-white">
              {tx(zh, "主稿", "Primary")}
            </Badge>
          ) : (
            <Badge variant="outline">
              {tx(zh, `材料 ${index + 1}`, `Source ${index + 1}`)}
            </Badge>
          )}
          <select
            aria-label={tx(zh, "选择文风", "Select style")}
            value={styleId}
            disabled={busy}
            onChange={(e) => handleStylePick(e.target.value)}
            className="min-h-9 min-w-[160px] max-w-full flex-1 rounded-md border border-input bg-background px-2.5 py-1.5 text-sm text-foreground focus-visible:outline-2 focus-visible:outline-ring"
          >
            <option value="">{tx(zh, "请选择一份文风…", "Choose a style…")}</option>
            {styles.map((item) => (
              <option key={item.id} value={item.id}>
                {item.name}
                {item.finalizedVersionId ? (zh ? " · 已定稿" : " · Finalized") : ""}
              </option>
            ))}
          </select>
        </div>

        <div className="flex items-center gap-1">
          {onMakePrimary && !isPrimary ? (
            <Button
              type="button"
              variant="ghost"
              size="sm"
              disabled={busy}
              onClick={onMakePrimary}
              className="h-8 px-2 text-xs text-teal-800 dark:text-teal-300"
            >
              {tx(zh, "设为主稿", "Set primary")}
            </Button>
          ) : null}
          {canMoveUp ? (
            <Button
              type="button"
              variant="ghost"
              size="icon"
              disabled={busy}
              aria-label={tx(zh, "上移", "Move up")}
              onClick={() => onMove(-1)}
              className="size-8"
            >
              <ArrowUp className="size-3.5" />
            </Button>
          ) : null}
          {canMoveDown ? (
            <Button
              type="button"
              variant="ghost"
              size="icon"
              disabled={busy}
              aria-label={tx(zh, "下移", "Move down")}
              onClick={() => onMove(1)}
              className="size-8"
            >
              <ArrowDown className="size-3.5" />
            </Button>
          ) : null}
          {canRemove ? (
            <Button
              type="button"
              variant="ghost"
              size="icon"
              disabled={busy}
              aria-label={tx(zh, "移除材料", "Remove source")}
              onClick={onRemove}
              className="size-8 text-muted-foreground hover:text-destructive"
            >
              <Trash2 className="size-3.5" />
            </Button>
          ) : null}
          <Button
            type="button"
            variant="ghost"
            size="sm"
            onClick={() => setExpanded((v) => !v)}
            className="h-8 px-2 text-xs"
          >
            {expanded ? (
              <>
                <ChevronUp className="size-3.5" />
                {tx(zh, "收起", "Collapse")}
              </>
            ) : (
              <>
                <ChevronDown className="size-3.5" />
                {tx(zh, "选版与锁段", "Version & locks")}
              </>
            )}
          </Button>
        </div>
      </div>

      {styleId ? (
        <div className="mt-2 flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-muted-foreground">
          <span>
            {source.versionId
              ? tx(zh, "已选历史版本", "Specific version")
              : source.candidateId
                ? tx(zh, "已选候选稿", "Specific candidate")
                : tx(zh, "当前工作稿", "Current draft")}
          </span>
          <span>
            {allBlocksSelected
              ? tx(
                  zh,
                  `全量启用块（${activeBlockCount} 块）`,
                  `All enabled blocks (${activeBlockCount})`,
                )
              : tx(zh, `已选 ${activeBlockCount} 块`, `${activeBlockCount} blocks selected`)}
          </span>
          {ranges.length > 0 ? (
            <span className="text-teal-700 dark:text-teal-300">
              {tx(zh, `${ranges.length} 处授权选段`, `${ranges.length} excerpt ranges`)}
            </span>
          ) : null}
          {sourceMarks.length > 0 ? (
            <span className="text-amber-800 dark:text-amber-300">
              {tx(zh, `${sourceMarks.length} 处圈定/锁段`, `${sourceMarks.length} marks/locks`)}
            </span>
          ) : null}
        </div>
      ) : null}

      {expanded && styleId ? (
        <div className="mt-3 space-y-3 border-t pt-3">
          {/* Version / Candidate / Material selector */}
          <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-2">
            <label className="space-y-1 text-xs">
              <span className="font-medium text-muted-foreground">
                {tx(zh, "采用版本", "Version / Candidate")}
              </span>
              <select
                value={versionSelectValue}
                disabled={busy}
                onChange={(e) => handleVersionPick(e.target.value)}
                className="min-h-9 w-full rounded-md border border-input bg-background px-2.5 py-1.5 text-xs text-foreground"
              >
                <option value="current">
                  {tx(zh, "当前稿（最新编辑）", "Current draft")}
                </option>
                {versions.map((ver) => (
                  <option key={ver.id} value={`v:${ver.id}`}>
                    {`v${ver.versionNumber}`}
                    {ver.name ? ` · ${ver.name}` : ""}
                    {ver.isFinalized ? (zh ? "（定稿）" : " (Finalized)") : ""}
                  </option>
                ))}
                {candidates.map((cand, idx) => (
                  <option key={cand.id} value={`c:${cand.id}`}>
                    {tx(zh, `候选 #${idx + 1}`, `Candidate #${idx + 1}`)} ({cand.status})
                  </option>
                ))}
              </select>
            </label>

            {showMaterialRef && materials.length > 0 ? (
              <label className="space-y-1 text-xs">
                <span className="font-medium text-muted-foreground">
                  {tx(zh, "关联原书材料（可选）", "Linked book material (optional)")}
                </span>
                <select
                  value={source.materialId ?? ""}
                  disabled={busy}
                  onChange={(e) =>
                    onUpdateSource(
                      makeForgeSource({
                        kind: "style",
                        styleId,
                        revision: detail?.revision ?? source.revision ?? 0,
                        versionId: source.versionId ?? null,
                        candidateId: source.candidateId ?? null,
                        name: source.name || detail?.name || "",
                        blockIds: source.blockIds ?? null,
                        materialId: e.target.value || null,
                        ranges,
                      }),
                    )
                  }
                  className="min-h-9 w-full rounded-md border border-input bg-background px-2.5 py-1.5 text-xs text-foreground"
                >
                  <option value="">
                    {tx(zh, "全部已授权材料", "All authorized materials")}
                  </option>
                  {materials.map((mat) => (
                    <option key={mat.id} value={mat.id}>
                      {mat.title || mat.fileName} ({mat.charLength.toLocaleString()}{" "}
                      {tx(zh, "字", "chars")})
                    </option>
                  ))}
                </select>
              </label>
            ) : null}
          </div>

          {/* Blocks list + span locking/selection */}
          {detailQuery.isLoading ? (
            <p className="text-xs text-muted-foreground">
              {tx(zh, "正在读取文风块…", "Loading style blocks…")}
            </p>
          ) : blocks.length === 0 ? (
            <p className="text-xs text-muted-foreground">
              {tx(zh, "该文风暂无可用块。", "No blocks found in this style.")}
            </p>
          ) : (
            <div className="space-y-2">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <span className="text-xs font-medium text-muted-foreground">
                  {tx(zh, "授权块与选段锁", "Authorized blocks & span locks")}
                </span>
                <div className="flex items-center gap-2">
                  <Button
                    type="button"
                    variant={allBlocksSelected ? "secondary" : "outline"}
                    size="sm"
                    disabled={busy}
                    onClick={setAllBlocks}
                    className="h-7 px-2 text-xs"
                  >
                    {tx(zh, "全量启用块", "All enabled")}
                  </Button>
                </div>
              </div>

              <div className="space-y-1.5">
                {blocks.map((block) => {
                  const checked = allBlocksSelected
                    ? block.enabled !== false
                    : selectedBlockIds.includes(block.id);
                  const isInspecting = activeBlockId === block.id;
                  const blockMarks = marks
                    .map((mark, idx) => ({ mark, idx }))
                    .filter(({ mark }) => mark.blockId === block.id);
                  const blockRanges = ranges
                    .map((span, idx) => ({ span, idx }))
                    .filter(({ span }) => span.blockId === block.id);
                  const wholeLocked = blockMarks.some(
                    ({ mark }) =>
                      mark.kind === "lock" &&
                      mark.start === 0 &&
                      mark.end >= block.content.length &&
                      block.content.length > 0,
                  );

                  return (
                    <div
                      key={block.id}
                      className={cn(
                        "rounded-lg border px-2.5 py-2 text-xs transition-colors",
                        checked ? "bg-background" : "bg-muted/25 opacity-75",
                      )}
                    >
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <label className="flex min-w-0 flex-1 cursor-pointer items-center gap-2">
                          <Checkbox
                            checked={checked}
                            disabled={busy}
                            onCheckedChange={(v) =>
                              toggleBlockSelection(block.id, v === true)
                            }
                          />
                          <span className="truncate font-medium text-foreground">
                            {block.title || block.key || block.id}
                          </span>
                          {block.enabled === false ? (
                            <Badge variant="outline" className="text-[10px]">
                              {tx(zh, "已停用", "Disabled")}
                            </Badge>
                          ) : null}
                          {wholeLocked ? (
                            <Badge
                              variant="outline"
                              className="border-amber-500/50 bg-amber-500/15 text-[10px] text-amber-900 dark:text-amber-200"
                            >
                              <Lock className="size-2.5" />
                              {tx(zh, "整块锁定", "Locked")}
                            </Badge>
                          ) : null}
                          {blockMarks.length > 0 && !wholeLocked ? (
                            <Badge variant="outline" className="text-[10px]">
                              {tx(zh, `${blockMarks.length} 处圈定`, `${blockMarks.length} marks`)}
                            </Badge>
                          ) : null}
                          {blockRanges.length > 0 ? (
                            <Badge variant="outline" className="text-[10px]">
                              {tx(zh, `${blockRanges.length} 选段`, `${blockRanges.length} ranges`)}
                            </Badge>
                          ) : null}
                        </label>

                        <div className="flex items-center gap-1">
                          {markKinds.includes("lock") && block.content.trim() ? (
                            <Button
                              type="button"
                              variant="ghost"
                              size="sm"
                              disabled={busy}
                              onClick={() => {
                                if (wholeLocked) {
                                  const match = blockMarks.find(
                                    ({ mark }) =>
                                      mark.kind === "lock" &&
                                      mark.start === 0 &&
                                      mark.end >= block.content.length,
                                  );
                                  if (match) onRemoveMark(match.idx);
                                } else {
                                  onAddMark(
                                    makeForgeSpan({
                                      blockId: block.id,
                                      start: 0,
                                      end: block.content.length,
                                      quote: block.content,
                                      kind: "lock",
                                      comment: displayName,
                                    }),
                                  );
                                }
                              }}
                              className="h-7 px-2 text-[11px]"
                            >
                              <Lock className="size-3" />
                              {wholeLocked
                                ? tx(zh, "解锁整块", "Unlock")
                                : tx(zh, "锁整块", "Lock block")}
                            </Button>
                          ) : null}
                          <Button
                            type="button"
                            variant="ghost"
                            size="sm"
                            onClick={() => {
                              setActiveBlockId(isInspecting ? null : block.id);
                              setPendingSelection(null);
                            }}
                            className="h-7 px-2 text-[11px]"
                          >
                            <Scissors className="size-3" />
                            {isInspecting
                              ? tx(zh, "收起正文", "Hide text")
                              : tx(zh, "选段 / 锁句", "Select span")}
                          </Button>
                        </div>
                      </div>

                      {isInspecting ? (
                        <div className="mt-2 space-y-2 border-t pt-2">
                          <p className="text-[11px] text-muted-foreground">
                            {tx(
                              zh,
                              "在下方正文框中划选一句或一段，然后设为授权选段或圈定锁定（UTF-16 精确区间）。",
                              "Highlight any span below to add an authorized excerpt range or lock/mark (exact UTF-16 offsets).",
                            )}
                          </p>
                          <Textarea
                            readOnly
                            rows={Math.min(8, Math.max(3, Math.ceil(block.content.length / 48)))}
                            value={block.content}
                            onSelect={(e) => {
                              const el = e.currentTarget;
                              const rawStart = el.selectionStart ?? 0;
                              const rawEnd = el.selectionEnd ?? rawStart;
                              const start = snapUtf16Offset(block.content, rawStart, false);
                              const end = snapUtf16Offset(block.content, rawEnd, true);
                              if (end > start) {
                                setPendingSelection({
                                  blockId: block.id,
                                  start,
                                  end,
                                  quote: block.content.slice(start, end),
                                });
                              }
                            }}
                            className="font-serif text-sm leading-relaxed select-text bg-muted/20"
                          />

                          {pendingSelection && pendingSelection.blockId === block.id ? (
                            <div className="space-y-2 rounded-lg border border-teal-700/30 bg-teal-950/[0.04] p-2.5 dark:bg-teal-900/20">
                              <div className="text-[11px] text-muted-foreground">
                                {tx(
                                  zh,
                                  `已划选 [${pendingSelection.start}, ${pendingSelection.end})：`,
                                  `Selected [${pendingSelection.start}, ${pendingSelection.end}):`,
                                )}
                              </div>
                              <div className="line-clamp-3 font-serif text-xs text-foreground">
                                “{pendingSelection.quote}”
                              </div>
                              {markKinds.includes("comment") ? (
                                <Input
                                  value={markComment}
                                  onChange={(e) => setMarkComment(e.target.value)}
                                  placeholder={tx(zh, "批注说明（可选）", "Comment (optional)")}
                                  className="h-8 text-xs"
                                />
                              ) : null}
                              <div className="flex flex-wrap items-center gap-1.5">
                                <Button
                                  type="button"
                                  size="sm"
                                  variant="outline"
                                  disabled={busy}
                                  className="h-7 px-2 text-xs"
                                  onClick={() => {
                                    addRange(
                                      makeForgeSpan({
                                        blockId: block.id,
                                        start: pendingSelection.start,
                                        end: pendingSelection.end,
                                        quote: pendingSelection.quote,
                                        kind: "keep",
                                      }),
                                    );
                                    setPendingSelection(null);
                                  }}
                                >
                                  <Scissors className="size-3" />
                                  {tx(zh, "仅送这段", "Add excerpt range")}
                                </Button>
                                {markKinds.map((mk) => (
                                  <Button
                                    key={mk}
                                    type="button"
                                    size="sm"
                                    variant="secondary"
                                    disabled={busy}
                                    className="h-7 px-2 text-xs"
                                    onClick={() => {
                                      onAddMark(
                                        makeForgeSpan({
                                          blockId: block.id,
                                          start: pendingSelection.start,
                                          end: pendingSelection.end,
                                          quote: pendingSelection.quote,
                                          kind: mk,
                                          comment: markComment.trim(),
                                        }),
                                      );
                                      setPendingSelection(null);
                                      setMarkComment("");
                                    }}
                                  >
                                    {markKindLabel(mk, zh)}
                                  </Button>
                                ))}
                                <Button
                                  type="button"
                                  size="sm"
                                  variant="ghost"
                                  className="h-7 px-2 text-xs"
                                  onClick={() => setPendingSelection(null)}
                                >
                                  {tx(zh, "取消", "Cancel")}
                                </Button>
                              </div>
                            </div>
                          ) : null}

                          {blockRanges.length > 0 ? (
                            <div className="space-y-1">
                              <div className="text-[11px] font-medium text-muted-foreground">
                                {tx(zh, "已授权选段", "Authorized excerpt ranges")}
                              </div>
                              <div className="flex flex-wrap gap-1.5">
                                {blockRanges.map(({ span, idx }) => (
                                  <span
                                    key={`${span.start}-${span.end}-${idx}`}
                                    className="inline-flex max-w-full items-center gap-1 rounded-md border bg-muted/40 px-2 py-1 text-[11px]"
                                  >
                                    <span className="truncate max-w-[240px]">
                                      [{span.start},{span.end}) {span.quote}
                                    </span>
                                    <button
                                      type="button"
                                      disabled={busy}
                                      aria-label={tx(zh, "移除选段", "Remove range")}
                                      onClick={() => removeRange(idx)}
                                      className="rounded p-0.5 hover:bg-muted"
                                    >
                                      <X className="size-3" />
                                    </button>
                                  </span>
                                ))}
                              </div>
                            </div>
                          ) : null}

                          {blockMarks.length > 0 ? (
                            <div className="space-y-1">
                              <div className="text-[11px] font-medium text-muted-foreground">
                                {tx(zh, "已圈定标记", "Marks & locks")}
                              </div>
                              <div className="flex flex-wrap gap-1.5">
                                {blockMarks.map(({ mark, idx }) => (
                                  <span
                                    key={`${mark.kind}-${mark.start}-${mark.end}-${idx}`}
                                    className={cn(
                                      "inline-flex max-w-full items-center gap-1 rounded-md border px-2 py-1 text-[11px]",
                                      markKindBadgeClass(mark.kind ?? "lock"),
                                    )}
                                  >
                                    <span className="font-semibold">
                                      {markKindLabel(mark.kind ?? "lock", zh)}
                                    </span>
                                    <span className="truncate max-w-[220px]">
                                      {mark.quote.slice(0, 60)}
                                      {mark.quote.length > 60 ? "…" : ""}
                                    </span>
                                    {mark.comment ? (
                                      <span className="opacity-80">· {mark.comment}</span>
                                    ) : null}
                                    <button
                                      type="button"
                                      disabled={busy}
                                      aria-label={tx(zh, "移除标记", "Remove mark")}
                                      onClick={() => onRemoveMark(idx)}
                                      className="rounded p-0.5 hover:bg-black/10 dark:hover:bg-white/10"
                                    >
                                      <X className="size-3" />
                                    </button>
                                  </span>
                                ))}
                              </div>
                            </div>
                          ) : null}
                        </div>
                      ) : null}
                    </div>
                  );
                })}
              </div>
            </div>
          )}
        </div>
      ) : null}
    </div>
  );
}

// ---- Non-Style Source Card (prose / prompt / text) ----

function TextSourceCard({
  source,
  index,
  canMoveUp,
  canMoveDown,
  canRemove,
  busy,
  zh,
  onUpdateSource,
  onRemove,
  onMove,
}: {
  source: ForgeSource;
  index: number;
  canMoveUp: boolean;
  canMoveDown: boolean;
  canRemove: boolean;
  busy: boolean;
  zh: boolean;
  onUpdateSource: (next: ForgeSource) => void;
  onRemove: () => void;
  onMove: (delta: -1 | 1) => void;
}) {
  const kind = (source.kind ?? "prose") as NonStyleSourceKind;
  const kindLabel =
    kind === "prose"
      ? tx(zh, "小说正文", "Prose excerpt")
      : kind === "prompt"
        ? tx(zh, "提示词材料", "Prompt snippet")
        : tx(zh, "粘贴文本", "Pasted text");

  return (
    <div className="space-y-2 rounded-xl border bg-card px-3.5 py-3 shadow-2xs">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex min-w-0 flex-1 items-center gap-2">
          <Badge variant="secondary" className="shrink-0">
            <FileText className="size-3" />
            {kindLabel}
          </Badge>
          <Input
            value={source.name ?? ""}
            disabled={busy}
            onChange={(e) =>
              onUpdateSource(
                makeForgeSource({
                  kind,
                  name: e.target.value,
                  text: source.text ?? "",
                  materialId: source.materialId ?? null,
                  stepId: source.stepId ?? null,
                  ranges: source.ranges ?? [],
                }),
              )
            }
            placeholder={tx(zh, `材料 ${index + 1} 名称（可选）`, `Source ${index + 1} label (optional)`)}
            className="h-8 text-xs"
          />
        </div>
        <div className="flex items-center gap-1">
          {canMoveUp ? (
            <Button
              type="button"
              variant="ghost"
              size="icon"
              disabled={busy}
              onClick={() => onMove(-1)}
              className="size-8"
            >
              <ArrowUp className="size-3.5" />
            </Button>
          ) : null}
          {canMoveDown ? (
            <Button
              type="button"
              variant="ghost"
              size="icon"
              disabled={busy}
              onClick={() => onMove(1)}
              className="size-8"
            >
              <ArrowDown className="size-3.5" />
            </Button>
          ) : null}
          {canRemove ? (
            <Button
              type="button"
              variant="ghost"
              size="icon"
              disabled={busy}
              onClick={onRemove}
              className="size-8 text-muted-foreground hover:text-destructive"
            >
              <Trash2 className="size-3.5" />
            </Button>
          ) : null}
        </div>
      </div>

      <Textarea
        rows={4}
        disabled={busy}
        value={source.text ?? ""}
        onChange={(e) =>
          onUpdateSource(
            makeForgeSource({
              kind,
              name: source.name ?? "",
              text: e.target.value,
              materialId: source.materialId ?? null,
              stepId: source.stepId ?? null,
              ranges: source.ranges ?? [],
            }),
          )
        }
        placeholder={
          kind === "prose"
            ? tx(zh, "粘贴小说正文，合炼会先提取可吸收的笔法与原句…", "Paste prose; Blend extracts craft and quotes first…")
            : kind === "prompt"
              ? tx(zh, "输入要融入的提示词片段…", "Enter prompt rules to incorporate…")
              : tx(zh, "粘贴任意参考文本…", "Paste reference text…")
        }
        className="font-serif text-sm leading-relaxed"
      />
      <div className="flex items-center justify-between text-[11px] text-muted-foreground">
        <span>
          {tx(
            zh,
            `${(source.text ?? "").length} 字符`,
            `${(source.text ?? "").length} chars`,
          )}
        </span>
        {source.stepId ? (
          <span>{tx(zh, `来自步骤 ${source.stepId}`, `From step ${source.stepId}`)}</span>
        ) : null}
      </div>
    </div>
  );
}

// ---- Main SourceMaterialsPanel ----

export function SourceMaterialsPanel({
  mode,
  draft,
  styles,
  busy,
  zh,
  markKinds = ["lock"],
  allowNonStyleKinds = [],
  showPrimaryBadge = false,
  showMaterialRef = false,
  showTemplatePicker = false,
  minSourcesHint,
  onChange,
}: {
  mode: "single" | "multi";
  draft: ForgeDraft;
  styles: readonly DistillStyleSummary[];
  busy: boolean;
  zh: boolean;
  markKinds?: readonly MarkKind[];
  allowNonStyleKinds?: readonly NonStyleSourceKind[];
  showPrimaryBadge?: boolean;
  showMaterialRef?: boolean;
  showTemplatePicker?: boolean;
  minSourcesHint?: string;
  onChange: (next: ForgeDraft) => void;
}) {
  const templatesQuery = useQuery({
    queryKey: ["distill", "forge-templates"],
    queryFn: ({ signal }) => distillApi.listTemplates({ signal }),
    enabled: showTemplatePicker,
    retry: false,
    staleTime: 60_000,
  });
  const templates: DistillTemplate[] = templatesQuery.data ?? [];

  const sources = draft.sources;
  const marks = draft.marks;

  const updateSourceAt = (idx: number, nextSource: ForgeSource) => {
    const nextSources = sources.slice();
    nextSources[idx] = nextSource;
    onChange({ ...draft, sources: nextSources });
  };

  const removeSourceAt = (idx: number) => {
    onChange({ ...draft, sources: sources.filter((_, i) => i !== idx) });
  };

  const moveSource = (idx: number, delta: -1 | 1) => {
    const target = idx + delta;
    if (target < 0 || target >= sources.length) return;
    const nextSources = sources.slice();
    const [moved] = nextSources.splice(idx, 1);
    nextSources.splice(target, 0, moved);
    onChange({ ...draft, sources: nextSources });
  };

  const makePrimaryAt = (idx: number) => {
    if (idx <= 0 || idx >= sources.length) return;
    const nextSources = sources.slice();
    const [picked] = nextSources.splice(idx, 1);
    nextSources.unshift(picked);
    onChange({ ...draft, sources: nextSources });
  };

  const addStyleSource = () => {
    const usedIds = new Set(sources.map((s) => s.styleId).filter(Boolean));
    const candidate = styles.find((s) => !usedIds.has(s.id)) ?? styles[0];
    const nextSource = makeForgeSource({
      kind: "style",
      styleId: candidate?.id ?? "",
      revision: candidate?.revision ?? 0,
      name: candidate?.name ?? "",
      blockIds: null,
      ranges: [],
    });
    if (mode === "single") {
      onChange({ ...draft, sources: [nextSource] });
    } else {
      onChange({ ...draft, sources: [...sources, nextSource] });
    }
  };

  const addTextSource = (kind: NonStyleSourceKind) => {
    const nextSource = makeForgeSource({
      kind,
      name: "",
      text: "",
      ranges: [],
    });
    onChange({ ...draft, sources: [...sources, nextSource] });
  };

  const handleAddMark = (mark: ForgeSpan) => {
    onChange({ ...draft, marks: [...marks, mark] });
  };

  const handleRemoveMark = (markIdx: number) => {
    onChange({ ...draft, marks: marks.filter((_, i) => i !== markIdx) });
  };

  const displaySources =
    mode === "single"
      ? sources.length > 0
        ? [sources[0]]
        : [makeForgeSource({ kind: "style", styleId: "", revision: 0, name: "", blockIds: null })]
      : sources;

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex items-center gap-2">
          <BookOpen className="size-4 text-teal-700 dark:text-teal-300" />
          <h3 className="text-sm font-semibold text-foreground">
            {mode === "single"
              ? tx(zh, "来源文风与选段", "Source style & scope")
              : tx(zh, "参与材料（按顺序）", "Sources (in order)")}
          </h3>
        </div>
        {mode === "multi" ? (
          <div className="flex flex-wrap items-center gap-1.5">
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={busy || styles.length === 0}
              onClick={addStyleSource}
              className="h-8 px-2.5 text-xs"
            >
              <Plus className="size-3.5" />
              {tx(zh, "添加文风", "Add style")}
            </Button>
            {allowNonStyleKinds.includes("prose") ? (
              <Button
                type="button"
                variant="outline"
                size="sm"
                disabled={busy}
                onClick={() => addTextSource("prose")}
                className="h-8 px-2.5 text-xs"
              >
                <Plus className="size-3.5" />
                {tx(zh, "添加正文", "Add prose")}
              </Button>
            ) : null}
            {allowNonStyleKinds.includes("prose") && (
              <ForgeBookPicker
                zh={zh}
                onPicked={(source) => onChange({ ...draft, sources: [...sources, source] })}
              />
            )}
            {allowNonStyleKinds.includes("prompt") ? (
              <Button
                type="button"
                variant="outline"
                size="sm"
                disabled={busy}
                onClick={() => addTextSource("prompt")}
                className="h-8 px-2.5 text-xs"
              >
                <Plus className="size-3.5" />
                {tx(zh, "添加提示词", "Add prompt")}
              </Button>
            ) : null}
            {allowNonStyleKinds.includes("text") ? (
              <Button
                type="button"
                variant="outline"
                size="sm"
                disabled={busy}
                onClick={() => addTextSource("text")}
                className="h-8 px-2.5 text-xs"
              >
                <Plus className="size-3.5" />
                {tx(zh, "粘贴文本", "Paste text")}
              </Button>
            ) : null}
          </div>
        ) : null}
      </div>

      {minSourcesHint ? (
        <p className="text-xs text-muted-foreground">{minSourcesHint}</p>
      ) : null}

      {mode === "multi" && sources.length === 0 ? (
        <div className="rounded-xl border border-dashed bg-muted/20 px-4 py-5 text-center text-xs text-muted-foreground">
          {tx(
            zh,
            "还没有添加材料，点上方按钮选择主稿文风或新增材料。",
            "No sources yet. Use the buttons above to pick a primary style or add materials.",
          )}
        </div>
      ) : (
        <div className="space-y-2.5">
          {displaySources.map((src, idx) => {
            const isStyle = (src.kind ?? "style") === "style";
            if (isStyle) {
              return (
                <StyleSourceCard
                  key={`src-${idx}-${src.styleId ?? ""}`}
                  source={src}
                  index={idx}
                  isPrimary={showPrimaryBadge && idx === 0}
                  canMoveUp={mode === "multi" && idx > 0}
                  canMoveDown={mode === "multi" && idx < sources.length - 1}
                  canRemove={mode === "multi"}
                  styles={styles}
                  marks={marks}
                  markKinds={markKinds}
                  showMaterialRef={showMaterialRef}
                  busy={busy}
                  zh={zh}
                  onUpdateSource={(next) => {
                    if (sources.length === 0) {
                      onChange({ ...draft, sources: [next] });
                    } else {
                      updateSourceAt(idx, next);
                    }
                  }}
                  onRemove={() => removeSourceAt(idx)}
                  onMove={(delta) => moveSource(idx, delta)}
                  onMakePrimary={
                    showPrimaryBadge && mode === "multi" && idx > 0
                      ? () => makePrimaryAt(idx)
                      : undefined
                  }
                  onAddMark={handleAddMark}
                  onRemoveMark={handleRemoveMark}
                />
              );
            }
            return (
              <TextSourceCard
                key={`txt-${idx}-${src.kind ?? "prose"}`}
                source={src}
                index={idx}
                canMoveUp={mode === "multi" && idx > 0}
                canMoveDown={mode === "multi" && idx < sources.length - 1}
                canRemove={mode === "multi" || sources.length > 1}
                busy={busy}
                zh={zh}
                onUpdateSource={(next) => updateSourceAt(idx, next)}
                onRemove={() => removeSourceAt(idx)}
                onMove={(delta) => moveSource(idx, delta)}
              />
            );
          })}
        </div>
      )}

      {/* Template selector when method generates a new style */}
      {showTemplatePicker && templates.length > 0 ? (
        <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border bg-muted/20 px-3 py-2 text-xs">
          <span className="font-medium text-muted-foreground">
            {tx(zh, "目标文风模板", "Target style template")}
          </span>
          <select
            aria-label={tx(zh, "目标文风模板", "Target style template")}
            value={draft.templateId ?? ""}
            disabled={busy}
            onChange={(e) => {
              const val = e.target.value;
              const next: ForgeDraft = { ...draft };
              if (val) {
                next.templateId = val;
              } else {
                delete next.templateId;
              }
              onChange(next);
            }}
            className="min-h-8 max-w-[260px] rounded-md border border-input bg-background px-2 py-1 text-xs text-foreground"
          >
            <option value="">{tx(zh, "默认模板", "Default template")}</option>
            {templates.map((tpl) => (
              <option key={tpl.id} value={tpl.id}>
                {tpl.name} ({tpl.blocks.length} {tx(zh, "块", "blocks")})
              </option>
            ))}
          </select>
        </div>
      ) : null}
    </div>
  );
}

// ---- Reusable Task Bank + Editable Snapshot Panel ----

export function TaskBankPanel({
  draft,
  styleId,
  selectedTaskIds,
  onSelectedTaskIdsChange,
  busy,
  zh,
  title,
  onChange,
  onGenerateTasks,
  onPreviewGenerateTasks,
}: {
  draft: ForgeDraft;
  styleId?: string | null;
  selectedTaskIds: ReadonlySet<string>;
  onSelectedTaskIdsChange: (next: Set<string>) => void;
  busy: boolean;
  zh: boolean;
  title?: string;
  onChange: (next: ForgeDraft) => void;
  onGenerateTasks?: () => void;
  onPreviewGenerateTasks?: () => void;
}) {
  const [libraryOpen, setLibraryOpen] = React.useState(false);
  const [editingTaskId, setEditingTaskId] = React.useState<string | null>(null);
  const [savingTaskId, setSavingTaskId] = React.useState<string | null>(null);

  const publicTasksQuery = useQuery({
    queryKey: ["distill", "forge-public-tasks"],
    queryFn: () => forgeApi.publicTasks(),
    retry: false,
    staleTime: 60_000,
  });

  const styleLibraryQuery = useQuery({
    queryKey: ["distill", "forge-style-tasks", styleId ?? ""],
    queryFn: ({ signal }) => distillTrialApi.getLibrary(styleId ?? "", { signal }),
    enabled: Boolean(styleId),
    retry: false,
    staleTime: 60_000,
  });

  const publicTasks = (publicTasksQuery.data ?? []).filter((t) => !t.deleted);
  const styleTasks = (styleLibraryQuery.data?.tasks ?? []).filter(
    (t) => !t.deleted && Boolean(t.styleId),
  );

  const draftTasks = draft.tasks;

  const addTaskSnapshot = (sourceTask: DistillTrialTask) => {
    const exists = draftTasks.some((t) => t.id === sourceTask.id);
    const snapshot: DistillTrialTask = {
      ...sourceTask,
      id: exists ? createId() : sourceTask.id || createId(),
    };
    const nextTasks = [...draftTasks, snapshot];
    onChange({ ...draft, tasks: nextTasks });
    const nextSel = new Set(selectedTaskIds);
    nextSel.add(snapshot.id);
    onSelectedTaskIdsChange(nextSel);
  };

  const addBlankTask = () => {
    const id = createId();
    const blank: DistillTrialTask = {
      id,
      styleId: styleId ?? null,
      title: tx(zh, `新题目 ${draftTasks.length + 1}`, `New task ${draftTasks.length + 1}`),
      mode: "free",
      prompt: "",
      material: "",
      focus: "",
      revision: 0,
      deleted: false,
      builtIn: false,
    };
    onChange({ ...draft, tasks: [...draftTasks, blank] });
    const nextSel = new Set(selectedTaskIds);
    nextSel.add(id);
    onSelectedTaskIdsChange(nextSel);
    setEditingTaskId(id);
  };

  const updateTask = (taskId: string, patch: Partial<DistillTrialTask>) => {
    onChange({
      ...draft,
      tasks: draftTasks.map((t) => (t.id === taskId ? { ...t, ...patch } : t)),
    });
  };

  const removeTask = (taskId: string) => {
    onChange({
      ...draft,
      tasks: draftTasks.filter((t) => t.id !== taskId),
    });
    if (selectedTaskIds.has(taskId)) {
      const nextSel = new Set(selectedTaskIds);
      nextSel.delete(taskId);
      onSelectedTaskIdsChange(nextSel);
    }
    if (editingTaskId === taskId) setEditingTaskId(null);
  };

  const saveTaskToLibrary = async (task: DistillTrialTask, scope: "public" | "style") => {
    if (!task.prompt.trim()) {
      toast.error(tx(zh, "题面不能为空", "Task prompt cannot be empty"));
      return;
    }
    setSavingTaskId(task.id);
    try {
      const payload: DistillTrialTask = {
        ...task,
        id: task.builtIn ? createId() : task.id,
        styleId: scope === "style" && styleId ? styleId : null,
        builtIn: false,
        deleted: false,
      };
      const saved = await distillTrialApi.saveTask(payload);
      toast.success(
        scope === "style"
          ? tx(zh, `已存入文风题库：${saved.title}`, `Saved to style tasks: ${saved.title}`)
          : tx(zh, `已存入公共题库：${saved.title}`, `Saved to public tasks: ${saved.title}`),
      );
    } catch (error) {
      toast.error(extractErrorMessage(error, tx(zh, "保存题目失败", "Failed to save task")));
    } finally {
      setSavingTaskId(null);
    }
  };

  const toggleAll = () => {
    if (selectedTaskIds.size === draftTasks.length && draftTasks.length > 0) {
      onSelectedTaskIdsChange(new Set());
    } else {
      onSelectedTaskIdsChange(new Set(draftTasks.map((t) => t.id)));
    }
  };

  return (
    <div className="space-y-3 rounded-xl border bg-card px-3.5 py-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex items-center gap-2">
          <ShieldCheck className="size-4 text-teal-700 dark:text-teal-300" />
          <h3 className="text-sm font-semibold text-foreground">
            {title ?? tx(zh, "试写试题", "Trial tasks")}
          </h3>
          <Badge variant="outline" className="text-[11px]">
            {tx(
              zh,
              `已选 ${selectedTaskIds.size} / ${draftTasks.length} 题`,
              `${selectedTaskIds.size} / ${draftTasks.length} selected`,
            )}
          </Badge>
        </div>
        <div className="flex flex-wrap items-center gap-1.5">
          {draftTasks.length > 0 ? (
            <Button
              type="button"
              variant="ghost"
              size="sm"
              className="h-8 px-2 text-xs"
              onClick={toggleAll}
            >
              {selectedTaskIds.size === draftTasks.length
                ? tx(zh, "取消全选", "Clear")
                : tx(zh, "全选", "Select all")}
            </Button>
          ) : null}
          <Button
            type="button"
            variant="outline"
            size="sm"
            className="h-8 px-2.5 text-xs"
            onClick={() => setLibraryOpen((v) => !v)}
          >
            {tx(zh, "从题库选", "From library")}
            {libraryOpen ? (
              <ChevronUp className="size-3.5" />
            ) : (
              <ChevronDown className="size-3.5" />
            )}
          </Button>
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={busy}
            className="h-8 px-2.5 text-xs"
            onClick={addBlankTask}
          >
            <Plus className="size-3.5" />
            {tx(zh, "新建题", "New task")}
          </Button>
          {onGenerateTasks ? (
            <>
              {onPreviewGenerateTasks ? (
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  disabled={busy}
                  className="h-8 px-2 text-xs"
                  onClick={onPreviewGenerateTasks}
                >
                  {tx(zh, "预览出题", "Preview")}
                </Button>
              ) : null}
              <Button
                type="button"
                variant="secondary"
                size="sm"
                disabled={busy}
                className="h-8 px-2.5 text-xs"
                onClick={onGenerateTasks}
              >
                <Sparkles className="size-3.5" />
                {tx(zh, "按文风出题", "Generate tasks")}
              </Button>
            </>
          ) : null}
        </div>
      </div>

      {libraryOpen ? (
        <div className="space-y-2.5 rounded-lg border bg-muted/25 p-3">
          <div className="text-xs font-medium text-muted-foreground">
            {tx(zh, "公共题库", "Public task library")}
          </div>
          {publicTasksQuery.isLoading ? (
            <p className="text-xs text-muted-foreground">
              {tx(zh, "正在加载公共题…", "Loading public tasks…")}
            </p>
          ) : publicTasks.length === 0 ? (
            <p className="text-xs text-muted-foreground">
              {tx(zh, "暂无公共题。", "No public tasks available.")}
            </p>
          ) : (
            <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
              {publicTasks.map((task) => (
                <div
                  key={task.id}
                  className="flex items-start justify-between gap-2 rounded-lg border bg-background px-2.5 py-2 text-xs"
                >
                  <div className="min-w-0 flex-1 space-y-0.5">
                    <div className="font-medium text-foreground">{task.title}</div>
                    <p className="line-clamp-2 text-[11px] text-muted-foreground">
                      {task.prompt}
                    </p>
                  </div>
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    disabled={busy}
                    className="h-7 shrink-0 px-2 text-[11px]"
                    onClick={() => addTaskSnapshot(task)}
                  >
                    <Plus className="size-3" />
                    {tx(zh, "加入", "Add")}
                  </Button>
                </div>
              ))}
            </div>
          )}

          {styleTasks.length > 0 ? (
            <div className="space-y-2 border-t pt-2.5">
              <div className="text-xs font-medium text-muted-foreground">
                {tx(zh, "当前文风专用题", "Style-specific tasks")}
              </div>
              <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
                {styleTasks.map((task) => (
                  <div
                    key={task.id}
                    className="flex items-start justify-between gap-2 rounded-lg border bg-background px-2.5 py-2 text-xs"
                  >
                    <div className="min-w-0 flex-1 space-y-0.5">
                      <div className="font-medium text-foreground">{task.title}</div>
                      <p className="line-clamp-2 text-[11px] text-muted-foreground">
                        {task.prompt}
                      </p>
                    </div>
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      disabled={busy}
                      className="h-7 shrink-0 px-2 text-[11px]"
                      onClick={() => addTaskSnapshot(task)}
                    >
                      <Plus className="size-3" />
                      {tx(zh, "加入", "Add")}
                    </Button>
                  </div>
                ))}
              </div>
            </div>
          ) : null}
        </div>
      ) : null}

      {draftTasks.length === 0 ? (
        <div className="rounded-lg border border-dashed bg-muted/15 px-3 py-4 text-center text-xs text-muted-foreground">
          {tx(
            zh,
            "尚未添加题目。可从题库挑选、新建自定义题，或按文风生成试题。",
            "No tasks added yet. Pick from the library, create a custom task, or generate tasks.",
          )}
        </div>
      ) : (
        <div className="space-y-2">
          {draftTasks.map((task, idx) => {
            const checked = selectedTaskIds.has(task.id);
            const isEditing = editingTaskId === task.id;
            const modeLabel =
              task.mode === "rewrite"
                ? tx(zh, "改写", "Rewrite")
                : task.mode === "continue"
                  ? tx(zh, "续写", "Continue")
                  : tx(zh, "自由创作", "Free");

            return (
              <div
                key={task.id}
                className={cn(
                  "rounded-lg border px-3 py-2.5 text-xs transition-colors",
                  checked
                    ? "border-teal-700/35 bg-teal-950/[0.03] dark:border-teal-400/30 dark:bg-teal-900/15"
                    : "bg-background",
                )}
              >
                <div className="flex flex-wrap items-start justify-between gap-2">
                  <label className="flex min-w-0 flex-1 cursor-pointer items-start gap-2.5">
                    <Checkbox
                      checked={checked}
                      disabled={busy}
                      className="mt-0.5"
                      onCheckedChange={(v) => {
                        const nextSel = new Set(selectedTaskIds);
                        if (v === true) nextSel.add(task.id);
                        else nextSel.delete(task.id);
                        onSelectedTaskIdsChange(nextSel);
                      }}
                    />
                    <div className="min-w-0 flex-1 space-y-1">
                      <div className="flex flex-wrap items-center gap-1.5">
                        <span className="font-semibold text-foreground">
                          {task.title || tx(zh, `试题 ${idx + 1}`, `Task ${idx + 1}`)}
                        </span>
                        <Badge variant="outline" className="text-[10px]">
                          {modeLabel}
                        </Badge>
                      </div>
                      {!isEditing ? (
                        <>
                          <p className="whitespace-pre-wrap break-words select-text text-muted-foreground">
                            {task.prompt || tx(zh, "（未填写题面）", "(Empty prompt)")}
                          </p>
                          {task.focus ? (
                            <p className="text-[11px] text-teal-800 dark:text-teal-300">
                              {tx(zh, "观察重点：", "Reader focus: ")}
                              {task.focus}
                            </p>
                          ) : null}
                        </>
                      ) : null}
                    </div>
                  </label>

                  <div className="flex shrink-0 items-center gap-1">
                    <Button
                      type="button"
                      variant="ghost"
                      size="sm"
                      className="h-7 px-2 text-[11px]"
                      onClick={() => setEditingTaskId(isEditing ? null : task.id)}
                    >
                      <Pencil className="size-3" />
                      {isEditing ? tx(zh, "完成", "Done") : tx(zh, "编辑", "Edit")}
                    </Button>
                    <Button
                      type="button"
                      variant="ghost"
                      size="icon"
                      disabled={busy}
                      aria-label={tx(zh, "删除题目", "Remove task")}
                      className="size-7 text-muted-foreground hover:text-destructive"
                      onClick={() => removeTask(task.id)}
                    >
                      <Trash2 className="size-3.5" />
                    </Button>
                  </div>
                </div>

                {isEditing ? (
                  <div className="mt-2.5 space-y-2 border-t pt-2.5">
                    <div className="grid grid-cols-1 gap-2 sm:grid-cols-3">
                      <Input
                        value={task.title}
                        disabled={busy}
                        onChange={(e) => updateTask(task.id, { title: e.target.value })}
                        placeholder={tx(zh, "题目标题", "Task title")}
                        className="h-8 text-xs sm:col-span-2"
                      />
                      <select
                        value={task.mode || "free"}
                        disabled={busy}
                        onChange={(e) => updateTask(task.id, { mode: e.target.value })}
                        className="h-8 rounded-md border border-input bg-background px-2 text-xs text-foreground"
                      >
                        <option value="free">{tx(zh, "自由创作", "Free writing")}</option>
                        <option value="rewrite">{tx(zh, "改写底稿", "Rewrite")}</option>
                        <option value="continue">{tx(zh, "续写前文", "Continue")}</option>
                      </select>
                    </div>
                    <Textarea
                      rows={3}
                      disabled={busy}
                      value={task.prompt}
                      onChange={(e) => updateTask(task.id, { prompt: e.target.value })}
                      placeholder={tx(zh, "写给写作模型的题面与约束…", "Prompt & constraints for the writer…")}
                      className="text-xs leading-relaxed"
                    />
                    {task.mode === "rewrite" || task.mode === "continue" ? (
                      <Textarea
                        rows={3}
                        disabled={busy}
                        value={task.material}
                        onChange={(e) => updateTask(task.id, { material: e.target.value })}
                        placeholder={
                          task.mode === "rewrite"
                            ? tx(zh, "待改写的底稿正文…", "Base draft to rewrite…")
                            : tx(zh, "需要续写的前文…", "Preceding text to continue…")
                        }
                        className="font-serif text-xs leading-relaxed"
                      />
                    ) : null}
                    <Input
                      value={task.focus}
                      disabled={busy}
                      onChange={(e) => updateTask(task.id, { focus: e.target.value })}
                      placeholder={tx(
                        zh,
                        "观察重点（仅给阅读者/评审看，不发给写作模型）",
                        "Observation focus (for reader/reviewer only; never sent to writer)",
                      )}
                      className="h-8 text-xs"
                    />
                    <div className="flex flex-wrap items-center justify-end gap-1.5">
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        disabled={savingTaskId === task.id || !task.prompt.trim()}
                        className="h-7 px-2 text-[11px]"
                        onClick={() => saveTaskToLibrary(task, "public")}
                      >
                        <Save className="size-3" />
                        {tx(zh, "存入公共题库", "Save to public")}
                      </Button>
                      {styleId ? (
                        <Button
                          type="button"
                          variant="outline"
                          size="sm"
                          disabled={savingTaskId === task.id || !task.prompt.trim()}
                          className="h-7 px-2 text-[11px]"
                          onClick={() => saveTaskToLibrary(task, "style")}
                        >
                          <Save className="size-3" />
                          {tx(zh, "存入文风题库", "Save to style")}
                        </Button>
                      ) : null}
                    </div>
                  </div>
                ) : null}
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
}
