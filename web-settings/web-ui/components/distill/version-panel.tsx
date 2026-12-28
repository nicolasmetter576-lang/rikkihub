import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import dayjs from "dayjs";
import {
  ArrowLeft,
  CheckCircle2,
  Copy,
  CopyPlus,
  FlaskConical,
  GitCompare,
  History,
  Loader2,
  RefreshCw,
  RotateCcw,
  Save,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { copyTextToClipboard } from "~/lib/clipboard";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
import { createDistillOperationId, distillApi } from "@overlay/lib/distill";
import { resolveBlockDisplayTitle } from "@overlay/lib/distill-library";
import { DISTILL_QUERY_KEYS } from "@overlay/lib/distill-state";
import type {
  DistillBlock,
  DistillStyleDetail,
  DistillVersionKind,
  DistillVersionSummary,
} from "@overlay/lib/distill-types";
import {
  applyVersionBlocksLocally,
  extractRevisionConflictDetails,
  type DistillFlushOutcome,
  type DistillRevisionConflictContext,
  type DistillRevisionConflictDetails,
} from "./editor-buffer";
import {
  DistillSideSheet,
  PRIMARY_BTN_CLASS,
  TOUCH_BTN_CLASS,
  TOUCH_ICON_CLASS,
} from "./library-surface";

interface DiffLine {
  kind: "same" | "removed" | "added";
  text: string;
}

const MAX_LCS_CELLS = 200_000;

/** Pure line-level diff between historical text (original) and current draft text (target). */
function computeLineDiff(original: string, target: string): DiffLine[] {
  if (original === target) {
    if (!original) return [];
    return original.split("\n").map((text) => ({ kind: "same", text }));
  }

  const a = original ? original.split("\n") : [];
  const b = target ? target.split("\n") : [];

  let prefix = 0;
  while (prefix < a.length && prefix < b.length && a[prefix] === b[prefix]) {
    prefix += 1;
  }
  let suffix = 0;
  while (
    suffix < a.length - prefix &&
    suffix < b.length - prefix &&
    a[a.length - 1 - suffix] === b[b.length - 1 - suffix]
  ) {
    suffix += 1;
  }

  const midA = a.slice(prefix, a.length - suffix);
  const midB = b.slice(prefix, b.length - suffix);

  const lines: DiffLine[] = [];
  for (let i = 0; i < prefix; i += 1) {
    lines.push({ kind: "same", text: a[i] });
  }

  if (midA.length * midB.length > MAX_LCS_CELLS) {
    for (const line of midA) lines.push({ kind: "removed", text: line });
    for (const line of midB) lines.push({ kind: "added", text: line });
  } else {
    const m = midA.length;
    const n = midB.length;
    const dp = new Int32Array((m + 1) * (n + 1));
    const cols = n + 1;

    for (let i = m - 1; i >= 0; i -= 1) {
      for (let j = n - 1; j >= 0; j -= 1) {
        dp[i * cols + j] =
          midA[i] === midB[j]
            ? dp[(i + 1) * cols + (j + 1)] + 1
            : Math.max(dp[(i + 1) * cols + j], dp[i * cols + (j + 1)]);
      }
    }

    let i = 0;
    let j = 0;
    while (i < m && j < n) {
      if (midA[i] === midB[j]) {
        lines.push({ kind: "same", text: midA[i] });
        i += 1;
        j += 1;
      } else if (dp[(i + 1) * cols + j] >= dp[i * cols + (j + 1)]) {
        lines.push({ kind: "removed", text: midA[i] });
        i += 1;
      } else {
        lines.push({ kind: "added", text: midB[j] });
        j += 1;
      }
    }
    while (i < m) {
      lines.push({ kind: "removed", text: midA[i] });
      i += 1;
    }
    while (j < n) {
      lines.push({ kind: "added", text: midB[j] });
      j += 1;
    }
  }

  for (let i = a.length - suffix; i < a.length; i += 1) {
    lines.push({ kind: "same", text: a[i] });
  }

  return lines;
}

interface BlockComparisonRow {
  blockId: string;
  title: string;
  historyBlock: DistillBlock | null;
  currentBlock: DistillBlock | null;
  changed: boolean;
  titleChanged: boolean;
  enabledChanged: boolean;
  diffLines: DiffLine[];
  frozenRenderedText?: string | null;
}

function buildVersionComparison(
  versionBlocks: readonly DistillBlock[],
  currentBlocks: readonly DistillBlock[],
  renderedBlockTexts: Record<string, string> | undefined,
  resolveTitle: (block: DistillBlock) => string,
): BlockComparisonRow[] {
  const historyById = new Map(versionBlocks.map((b) => [b.id, b]));
  const currentById = new Map(currentBlocks.map((b) => [b.id, b]));
  const orderedIds: string[] = [];
  const seen = new Set<string>();

  for (const block of currentBlocks) {
    if (!seen.has(block.id)) {
      seen.add(block.id);
      orderedIds.push(block.id);
    }
  }
  for (const block of versionBlocks) {
    if (!seen.has(block.id)) {
      seen.add(block.id);
      orderedIds.push(block.id);
    }
  }

  return orderedIds.map((blockId) => {
    const historyBlock = historyById.get(blockId) ?? null;
    const currentBlock = currentById.get(blockId) ?? null;
    const title = resolveTitle(currentBlock ?? historyBlock!);
    const historyContent = historyBlock?.content ?? "";
    const currentContent = currentBlock?.content ?? "";
    const titleChanged =
      historyBlock !== null &&
      currentBlock !== null &&
      historyBlock.title !== currentBlock.title;
    const enabledChanged =
      historyBlock !== null &&
      currentBlock !== null &&
      historyBlock.enabled !== currentBlock.enabled;
    const changed =
      historyBlock === null ||
      currentBlock === null ||
      titleChanged ||
      enabledChanged ||
      historyContent !== currentContent;

    return {
      blockId,
      title,
      historyBlock,
      currentBlock,
      changed,
      titleChanged,
      enabledChanged,
      diffLines: computeLineDiff(historyContent, currentContent),
      frozenRenderedText: renderedBlockTexts?.[blockId] ?? null,
    };
  });
}

function resolveVersionKindLabel(
  kind: DistillVersionKind | string,
  t: (key: string) => string,
): string {
  switch (kind) {
    case "manual":
      return t("version.kindManual");
    case "finalized":
      return t("version.kindFinalized");
    case "before_restore":
      return t("version.kindRestore");
    case "before_adopt":
    case "initial_extract":
    case "auto":
      return t("version.kindAuto");
    default:
      return kind;
  }
}

export interface DistillVersionPanelProps {
  open: boolean;
  style: DistillStyleDetail;
  currentBlocks: readonly DistillBlock[];
  onOpenChange: (open: boolean) => void;
  onBeforeMutate: () => Promise<DistillFlushOutcome>;
  onStyleUpdated: (
    style: DistillStyleDetail,
    context?: { baseBlocksBeforeAction?: readonly DistillBlock[]; editSeqBeforeAction?: number },
  ) => boolean;
  onStyleCreated: (style: DistillStyleDetail) => void;
  onRevisionConflict: (
    details: DistillRevisionConflictDetails,
    context: DistillRevisionConflictContext,
  ) => Promise<void>;
  onTrialVersion?: (versionId: string) => void;
}

export function DistillVersionPanel({
  open,
  style,
  currentBlocks,
  onOpenChange,
  onBeforeMutate,
  onStyleUpdated,
  onStyleCreated,
  onRevisionConflict,
  onTrialVersion,
}: DistillVersionPanelProps) {
  const { t, i18n } = useTranslation("distill");
  const isZh = i18n.language.toLowerCase().startsWith("zh");
  const queryClient = useQueryClient();

  const [newVersionName, setNewVersionName] = React.useState("");
  const [creating, setCreating] = React.useState(false);
  const [mutatingId, setMutatingId] = React.useState<string | null>(null);
  const [comparingVersionId, setComparingVersionId] = React.useState<string | null>(null);
  const [showFrozenText, setShowFrozenText] = React.useState(false);
  const [duplicateTarget, setDuplicateTarget] = React.useState<DistillVersionSummary | null>(null);
  const [duplicateName, setDuplicateName] = React.useState("");

  const startDuplicate = (version: DistillVersionSummary) => {
    setDuplicateName(
      `${style.name || t("library.untitled")} - ${version.name.trim() || `v${version.versionNumber}`}`,
    );
    setDuplicateTarget(version);
  };

  const versionsQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.versions(style.id),
    queryFn: ({ signal }) => distillApi.listVersions(style.id, { signal }),
    enabled: open && Boolean(style.id),
    retry: false,
  });

  const versions = React.useMemo(() => {
    const raw = versionsQuery.data ?? [];
    return [...raw].sort(
      (a, b) => b.createdAt - a.createdAt || b.versionNumber - a.versionNumber,
    );
  }, [versionsQuery.data]);

  const comparingSummary = React.useMemo(
    () =>
      comparingVersionId
        ? (versions.find((v) => v.id === comparingVersionId) ?? null)
        : null,
    [comparingVersionId, versions],
  );

  const comparingDetailQuery = useQuery({
    queryKey: ["distill", "version", style.id, comparingVersionId ?? ""],
    queryFn: ({ signal }) => distillApi.getVersion(style.id, comparingVersionId!, { signal }),
    enabled: open && Boolean(style.id) && Boolean(comparingVersionId),
    retry: false,
  });

  React.useEffect(() => {
    if (!open) {
      setComparingVersionId(null);
      setShowFrozenText(false);
      setDuplicateTarget(null);
    }
  }, [open]);

  const comparingDetail = comparingDetailQuery.data ?? null;

  const comparisonRows = React.useMemo(() => {
    if (!comparingDetail) return [];
    return buildVersionComparison(
      comparingDetail.snapshot.blocks,
      currentBlocks,
      comparingDetail.snapshot.renderedBlockTexts,
      (block) => resolveBlockDisplayTitle(block, t),
    );
  }, [comparingDetail, currentBlocks, t]);

  const combinedFrozenText = React.useMemo(() => {
    if (!comparingDetail?.snapshot.renderedBlockTexts) return "";
    const map = comparingDetail.snapshot.renderedBlockTexts;
    const parts: string[] = [];
    for (const block of comparingDetail.snapshot.blocks) {
      const rendered = map[block.id];
      if (rendered && rendered.trim()) parts.push(rendered);
    }
    return parts.join("\n\n");
  }, [comparingDetail]);

  const handleCreateNamedVersion = async (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (creating) return;
    setCreating(true);
    try {
      const flushOutcome = await onBeforeMutate();
      if (flushOutcome.status !== "confirmed") {
        if (flushOutcome.status === "failed") {
          toast.error(flushOutcome.message);
        }
        return;
      }
      const latestStyle = flushOutcome.style;
      const trimmed = newVersionName.trim();
      try {
        const created = await distillApi.createVersion(latestStyle.id, {
          operationId: createDistillOperationId(),
          baseRevision: latestStyle.revision,
          name: trimmed || undefined,
        });
        setNewVersionName("");
        await queryClient.invalidateQueries({
          queryKey: DISTILL_QUERY_KEYS.versions(latestStyle.id),
        });
        toast.success(
          t("version.createdToast", {
            name:
              created.summary.name.trim() || resolveVersionKindLabel(created.summary.kind, t),
          }),
        );
      } catch (error) {
        const revisionConflict = extractRevisionConflictDetails(error);
        if (revisionConflict) {
          await onRevisionConflict(revisionConflict, {
            expectedStyle: latestStyle,
            expectedBlocks: flushOutcome.confirmedBlocks,
          });
          return;
        }
        toast.error(extractErrorMessage(error, t("editor.saveFailed")));
      }
    } finally {
      setCreating(false);
    }
  };

  const handleRestore = async (version: DistillVersionSummary, blockIds?: string[]) => {
    if (mutatingId) return;
    const key = blockIds ? `${version.id}:${blockIds.join(",")}` : version.id;
    setMutatingId(key);
    try {
      const flushOutcome = await onBeforeMutate();
      if (flushOutcome.status !== "confirmed") {
        if (flushOutcome.status === "failed") {
          toast.error(flushOutcome.message);
        }
        return;
      }
      const latestStyle = flushOutcome.style;
      try {
        const result = await distillApi.restoreVersion(latestStyle.id, version.id, {
          operationId: createDistillOperationId(),
          baseRevision: latestStyle.revision,
          blockIds,
        });
        if (result.type === "restored") {
          const clean = onStyleUpdated(result.style, {
            baseBlocksBeforeAction: flushOutcome.confirmedBlocks,
            editSeqBeforeAction: flushOutcome.confirmedEditSeq,
          });
          await queryClient.invalidateQueries({
            queryKey: DISTILL_QUERY_KEYS.versions(latestStyle.id),
          });
          toast.success(t("version.restoredToast"));
          if (!blockIds && clean) {
            onOpenChange(false);
          }
        } else {
          toast.error(t("common.loadFailed"));
        }
      } catch (error) {
        const revisionConflict = extractRevisionConflictDetails(error);
        if (revisionConflict) {
          let versionBlocks: DistillBlock[] | null =
            comparingDetail && comparingDetail.summary.id === version.id
              ? comparingDetail.snapshot.blocks
              : null;
          if (!versionBlocks) {
            try {
              const fetched = await distillApi.getVersion(latestStyle.id, version.id);
              versionBlocks = fetched.snapshot.blocks;
            } catch {
              versionBlocks = null;
            }
          }
          const proposedBlocks = versionBlocks
            ? applyVersionBlocksLocally(flushOutcome.confirmedBlocks, versionBlocks, blockIds)
            : undefined;
          await onRevisionConflict(revisionConflict, {
            expectedStyle: latestStyle,
            expectedBlocks: flushOutcome.confirmedBlocks,
            proposedBlocks,
            targetBlockIds: blockIds,
          });
          return;
        }
        toast.error(extractErrorMessage(error, t("editor.saveFailed")));
      }
    } finally {
      setMutatingId(null);
    }
  };

  const handleDuplicateFromVersion = async (name: string) => {
    if (!duplicateTarget || mutatingId) return;
    setMutatingId(`dup:${duplicateTarget.id}`);
    try {
      const created = await distillApi.duplicateFromVersion(style.id, duplicateTarget.id, {
        operationId: createDistillOperationId(),
        name: name.trim() || undefined,
      });
      setDuplicateTarget(null);
      onOpenChange(false);
      onStyleCreated(created);
      toast.success(
        t("version.duplicatedToast", {
          name: created.name.trim() || t("library.untitled"),
        }),
      );
    } catch (error) {
      toast.error(extractErrorMessage(error, t("editor.saveFailed")));
    } finally {
      setMutatingId(null);
    }
  };

  const handleCopyText = async (text: string) => {
    if (!text) return;
    try {
      await copyTextToClipboard(text);
      toast.success(t("common.copied"));
    } catch {
      toast.error(t("library.copyFailed"));
    }
  };

  return (
    <DistillSideSheet
      open={open}
      onOpenChange={onOpenChange}
      size="xl"
      dismissDisabled={Boolean(mutatingId) || creating}
      title={
        comparingSummary ? (
          <>
            <Button
              type="button"
              variant="ghost"
              size="icon-sm"
              className={TOUCH_ICON_CLASS}
              onClick={() => {
                setComparingVersionId(null);
                setShowFrozenText(false);
              }}
              aria-label={t("common.back")}
            >
              <ArrowLeft className="size-4" />
            </Button>
            <span className="truncate">
              {comparingSummary.name.trim() || resolveVersionKindLabel(comparingSummary.kind, t)}
            </span>
            {(comparingSummary.isFinalized ||
              comparingSummary.id === style.finalizedVersionId) && (
              <Badge variant="secondary" className="text-[11px] text-primary">
                {t("version.finalizedBadge")}
              </Badge>
            )}
          </>
        ) : (
          <>
            <History className="size-4" />
            <span>{t("version.title")}</span>
          </>
        )
      }
      description={t("version.finalizeNote")}
    >
      {duplicateTarget && (
        <form
          onSubmit={(event) => {
            event.preventDefault();
            void handleDuplicateFromVersion(duplicateName);
          }}
          className="mb-3 flex flex-wrap items-center gap-2 rounded-lg border border-primary/35 bg-primary/5 p-3"
        >
          <span className="text-xs font-medium text-foreground">
            {t("version.duplicateAsStyle")}
          </span>
          <Input
            value={duplicateName}
            disabled={Boolean(mutatingId)}
            onChange={(event) => setDuplicateName(event.target.value)}
            placeholder={t("meta.namePlaceholder")}
            className="h-9 min-w-[180px] flex-1 bg-background text-sm"
            autoFocus
          />
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={Boolean(mutatingId)}
            className={TOUCH_BTN_CLASS}
            onClick={() => setDuplicateTarget(null)}
          >
            {t("common.cancel")}
          </Button>
          <Button
            type="submit"
            size="sm"
            disabled={Boolean(mutatingId)}
            className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
          >
            {mutatingId && <Loader2 className="size-4 motion-safe:animate-spin" />}
            <span>{mutatingId ? t("common.saving") : t("common.save")}</span>
          </Button>
        </form>
      )}

      {!comparingSummary ? (
            <div className="space-y-4">
              {/* Save named version form */}
              <form
                onSubmit={(event) => void handleCreateNamedVersion(event)}
                className="flex flex-wrap items-center gap-2 rounded-lg border bg-muted/25 p-2.5"
              >
                <Input
                  value={newVersionName}
                  onChange={(event) => setNewVersionName(event.target.value)}
                  placeholder={t("version.saveNamedPlaceholder")}
                  className="h-10 min-w-[180px] flex-1 bg-background sm:h-9"
                />
                <Button
                  type="submit"
                  size="sm"
                  disabled={creating}
                  className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
                >
                  {creating ? (
                    <Loader2 className="size-4 motion-safe:animate-spin" />
                  ) : (
                    <Save className="size-4" />
                  )}
                  <span>{t("version.saveNamed")}</span>
                </Button>
              </form>

              {versionsQuery.isLoading && (
                <p
                  className="flex items-center gap-2 py-6 text-sm text-muted-foreground"
                  role="status"
                >
                  <Loader2 className="size-4 motion-safe:animate-spin" />
                  <span>{t("common.loading")}</span>
                </p>
              )}

              {versionsQuery.isError && (
                <div
                  role="alert"
                  className="flex flex-wrap items-center gap-2 rounded-md border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
                >
                  <span>{extractErrorMessage(versionsQuery.error, t("common.loadFailed"))}</span>
                  <Button
                    type="button"
                    variant="outline"
                    size="xs"
                    onClick={() => void versionsQuery.refetch()}
                  >
                    <RefreshCw className="size-3" />
                    <span>{t("common.retry")}</span>
                  </Button>
                </div>
              )}

              {!versionsQuery.isLoading && !versionsQuery.isError && versions.length === 0 && (
                <p className="py-8 text-center text-sm text-muted-foreground">
                  {t("version.empty")}
                </p>
              )}

              {versions.length > 0 && (
                <ul className="space-y-2">
                  {versions.map((version) => {
                    const isFinalized =
                      version.isFinalized || version.id === style.finalizedVersionId;
                    const displayName =
                      version.name.trim() || resolveVersionKindLabel(version.kind, t);
                    const timeLabel = version.createdAt
                      ? dayjs(version.createdAt).format("YYYY-MM-DD HH:mm")
                      : "";
                    const isBusy = mutatingId === version.id;

                    return (
                      <li
                        key={version.id}
                        data-distill-version-id={version.id}
                        className="flex flex-wrap items-center justify-between gap-2 rounded-lg border p-3"
                      >
                        <div className="min-w-0 flex-1 space-y-1">
                          <div className="flex flex-wrap items-center gap-1.5">
                            <span className="truncate text-sm font-semibold">{displayName}</span>
                            <Badge variant="outline" className="text-[11px]">
                              {resolveVersionKindLabel(version.kind, t)}
                            </Badge>
                            {isFinalized && (
                              <Badge variant="default" className="text-[11px]">
                                <CheckCircle2 className="mr-0.5 size-3" />
                                {t("version.finalizedBadge")}
                              </Badge>
                            )}
                          </div>
                          <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
                            {timeLabel && <span>{timeLabel}</span>}
                            <span>·</span>
                            <span>v{version.versionNumber}</span>
                            {version.finalizedBlockIds && version.finalizedBlockIds.length > 0 && (
                              <>
                                <span>·</span>
                                <span>
                                  {t("library.blockCount", {
                                    count: version.finalizedBlockIds.length,
                                  })}
                                </span>
                              </>
                            )}
                          </div>
                        </div>

                        <div className="flex shrink-0 flex-wrap items-center gap-1.5">
                          <Button
                            type="button"
                            variant="outline"
                            size="xs"
                            onClick={() => {
                              setComparingVersionId(version.id);
                              setShowFrozenText(false);
                            }}
                          >
                            <GitCompare className="size-3.5" />
                            <span>{t("version.compare")}</span>
                          </Button>
                          <Button
                            type="button"
                            variant="outline"
                            size="xs"
                            disabled={Boolean(mutatingId)}
                            onClick={() => void handleRestore(version)}
                          >
                            {isBusy ? (
                              <Loader2 className="size-3.5 motion-safe:animate-spin" />
                            ) : (
                              <RotateCcw className="size-3.5" />
                            )}
                            <span>{t("version.restoreFull")}</span>
                          </Button>
                          <Button
                            type="button"
                            variant="ghost"
                            size="xs"
                            className={TOUCH_BTN_CLASS}
                            disabled={Boolean(mutatingId)}
                            onClick={() => startDuplicate(version)}
                          >
                            <CopyPlus className="size-3.5" />
                            <span>{t("version.duplicateAsStyle")}</span>
                          </Button>
                          {onTrialVersion && (
                            <Button
                              type="button"
                              variant="ghost"
                              size="xs"
                              disabled={Boolean(mutatingId)}
                              onClick={() => {
                                onOpenChange(false);
                                onTrialVersion(version.id);
                              }}
                            >
                              <FlaskConical className="size-3.5" />
                              <span>{t("version.trialVersion")}</span>
                            </Button>
                          )}
                        </div>
                      </li>
                    );
                  })}
                </ul>
              )}
            </div>
          ) : (
            /* Block-by-block comparison & selective restore view */
            <div className="space-y-3">
              <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border bg-muted/25 px-3 py-2 text-xs">
                <div className="flex flex-wrap items-center gap-2 text-muted-foreground">
                  <span className="inline-flex items-center gap-1">
                    <span className="inline-block size-2 rounded-full bg-rose-500/80" />
                    <span>{t("version.diffOriginal")}</span>
                  </span>
                  <span>→</span>
                  <span className="inline-flex items-center gap-1">
                    <span className="inline-block size-2 rounded-full bg-emerald-500/80" />
                    <span>{t("version.diffTarget")}</span>
                  </span>
                </div>

                <div className="flex flex-wrap items-center gap-1.5">
                  {combinedFrozenText && (
                    <Button
                      type="button"
                      variant="ghost"
                      size="xs"
                      onClick={() => setShowFrozenText((prev) => !prev)}
                    >
                      <span>
                        {t("version.frozenRendered", {
                          defaultValue: isZh ? "定稿排版文本" : "Frozen text",
                        })}
                      </span>
                    </Button>
                  )}
                  <Button
                    type="button"
                    variant="outline"
                    size="xs"
                    className={TOUCH_BTN_CLASS}
                    disabled={Boolean(mutatingId)}
                    onClick={() => startDuplicate(comparingSummary)}
                  >
                    <CopyPlus className="size-3.5" />
                    <span>{t("version.duplicateAsStyle")}</span>
                  </Button>
                  {onTrialVersion && (
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      disabled={Boolean(mutatingId)}
                      onClick={() => {
                        onOpenChange(false);
                        onTrialVersion(comparingSummary.id);
                      }}
                    >
                      <FlaskConical className="size-3.5" />
                      <span>{t("version.trialVersion")}</span>
                    </Button>
                  )}
                  <Button
                    type="button"
                    size="xs"
                    disabled={Boolean(mutatingId)}
                    onClick={() => void handleRestore(comparingSummary)}
                  >
                    {mutatingId === comparingSummary.id ? (
                      <Loader2 className="size-3.5 motion-safe:animate-spin" />
                    ) : (
                      <RotateCcw className="size-3.5" />
                    )}
                    <span>{t("version.restoreFull")}</span>
                  </Button>
                </div>
              </div>

              {comparingDetailQuery.isLoading && (
                <p
                  className="flex items-center gap-2 py-8 text-sm text-muted-foreground"
                  role="status"
                >
                  <Loader2 className="size-4 motion-safe:animate-spin" />
                  <span>{t("common.loading")}</span>
                </p>
              )}

              {comparingDetailQuery.isError && (
                <div
                  role="alert"
                  className="flex flex-wrap items-center gap-2 rounded-md border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
                >
                  <span>
                    {extractErrorMessage(comparingDetailQuery.error, t("common.loadFailed"))}
                  </span>
                  <Button
                    type="button"
                    variant="outline"
                    size="xs"
                    onClick={() => void comparingDetailQuery.refetch()}
                  >
                    <RefreshCw className="size-3" />
                    <span>{t("common.retry")}</span>
                  </Button>
                </div>
              )}

              {showFrozenText && combinedFrozenText && (
                <div className="space-y-1.5 rounded-lg border bg-muted/20 p-3">
                  <div className="flex items-center justify-between gap-2 text-xs font-medium">
                    <span>
                      {t("version.frozenRendered", {
                        defaultValue: isZh ? "定稿冻结排版" : "Frozen rendered output",
                      })}
                    </span>
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      onClick={() => void handleCopyText(combinedFrozenText)}
                    >
                      <Copy className="size-3" />
                      <span>{t("common.copy")}</span>
                    </Button>
                  </div>
                  <pre className="max-h-52 overflow-auto whitespace-pre-wrap break-words font-sans text-xs leading-relaxed">
                    {combinedFrozenText}
                  </pre>
                </div>
              )}

              {comparingDetail && (
                <div className="space-y-2.5">
                  {comparisonRows.map((row) => {
                    const blockBusyKey = `${comparingSummary.id}:${row.blockId}`;
                    return (
                      <section
                        key={row.blockId}
                        data-distill-version-diff-block={row.blockId}
                        className="space-y-2 rounded-lg border p-3"
                      >
                        <div className="flex flex-wrap items-center justify-between gap-2">
                          <div className="flex min-w-0 flex-wrap items-center gap-1.5">
                            <span className="truncate text-sm font-semibold">{row.title}</span>
                            {row.titleChanged && row.historyBlock && (
                              <Badge variant="outline" className="text-[11px]">
                                {row.historyBlock.title} → {row.currentBlock?.title}
                              </Badge>
                            )}
                            {row.enabledChanged && (
                              <Badge variant="outline" className="text-[11px]">
                                {row.historyBlock?.enabled
                                  ? t("blocks.enabled")
                                  : t("blocks.disabled")}{" "}
                                →{" "}
                                {row.currentBlock?.enabled
                                  ? t("blocks.enabled")
                                  : t("blocks.disabled")}
                              </Badge>
                            )}
                            {!row.changed && (
                              <Badge variant="secondary" className="text-[11px]">
                                {t("merge.actionUnchanged")}
                              </Badge>
                            )}
                            {row.historyBlock === null && (
                              <Badge variant="outline" className="text-[11px]">
                                {t("version.currentBadge")}
                              </Badge>
                            )}
                          </div>

                          {row.historyBlock && (
                            <Button
                              type="button"
                              variant="outline"
                              size="xs"
                              disabled={Boolean(mutatingId)}
                              onClick={() => void handleRestore(comparingSummary, [row.blockId])}
                            >
                              {mutatingId === blockBusyKey ? (
                                <Loader2 className="size-3.5 motion-safe:animate-spin" />
                              ) : (
                                <RotateCcw className="size-3.5" />
                              )}
                              <span>{t("version.restoreBlock")}</span>
                            </Button>
                          )}
                        </div>

                        {row.diffLines.length === 0 ? (
                          <p className="text-xs text-muted-foreground">—</p>
                        ) : (
                          <div className="max-h-56 overflow-auto rounded-md border bg-background/80 font-mono text-xs leading-relaxed">
                            {row.diffLines.map((line, idx) => (
                              <div
                                key={idx}
                                className={cn(
                                  "whitespace-pre-wrap break-words px-2.5 py-0.5",
                                  line.kind === "removed" &&
                                    "bg-rose-500/12 text-rose-800 dark:text-rose-200",
                                  line.kind === "added" &&
                                    "bg-emerald-500/12 text-emerald-800 dark:text-emerald-200",
                                )}
                              >
                                <span className="mr-2 inline-block w-3 select-none opacity-65">
                                  {line.kind === "removed"
                                    ? "-"
                                    : line.kind === "added"
                                      ? "+"
                                      : " "}
                                </span>
                                <span>{line.text}</span>
                              </div>
                            ))}
                          </div>
                        )}
                      </section>
                    );
                  })}
                </div>
              )}
            </div>
          )}
    </DistillSideSheet>
  );
}
