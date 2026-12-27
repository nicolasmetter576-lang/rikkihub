import * as React from "react";
import {
  Check,
  CheckCircle2,
  Copy,
  GitCompare,
  Loader2,
  Lock,
  Play,
  RefreshCw,
  Sparkles,
} from "lucide-react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import {
  Dialog,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { copyTextToClipboard } from "~/lib/clipboard";
import { cn } from "~/lib/utils";
import { SettingsDialogContent } from "@overlay/components/settings/settings-ui";
import { resolveBlockDisplayTitle } from "@overlay/lib/distill-library";
import type { DistillBlock, DistillCandidate } from "@overlay/lib/distill-types";
import {
  computeTrialLineDiff,
  type DistillTrialGroup,
  type DistillTrialRound,
} from "@overlay/lib/distill-trial";

interface CandidateBlockDiffRow {
  key: string;
  blockId: string | null;
  title: string;
  locked: boolean;
  oldText: string;
  newText: string;
  changed: boolean;
}

function buildCandidateDiffRows(
  baseBlocks: readonly DistillBlock[],
  lockedBlockIds: readonly string[],
  candidate: DistillCandidate | null,
  tDistill: TFunction<"distill">,
): CandidateBlockDiffRow[] {
  const lockedSet = new Set(lockedBlockIds);
  if (!candidate) {
    return baseBlocks.map((block) => ({
      key: block.id,
      blockId: block.id,
      title: resolveBlockDisplayTitle(block, tDistill),
      locked: lockedSet.has(block.id),
      oldText: block.content,
      newText: block.content,
      changed: false,
    }));
  }

  const candidateItemByBlockId = new Map<string, string>();
  const unmatchedItems: Array<{ id: string; title: string; content: string; baseContent: string }> =
    [];
  for (const item of candidate.items) {
    if (item.discarded) continue;
    const matchedBlock =
      (item.targetBlockId && baseBlocks.find((b) => b.id === item.targetBlockId)) ||
      (item.key ? baseBlocks.find((b) => b.key === item.key) : undefined);
    if (matchedBlock) {
      candidateItemByBlockId.set(matchedBlock.id, item.content);
    } else if (item.matchKind !== "extra_note") {
      unmatchedItems.push({
        id: item.itemId,
        title: item.heading,
        content: item.content,
        baseContent: item.baseContent ?? "",
      });
    }
  }

  const rows: CandidateBlockDiffRow[] = baseBlocks.map((block) => {
    const locked = lockedSet.has(block.id);
    // Locked blocks stay verbatim from base round.
    const nextText = locked ? block.content : (candidateItemByBlockId.get(block.id) ?? block.content);
    return {
      key: block.id,
      blockId: block.id,
      title: resolveBlockDisplayTitle(block, tDistill),
      locked,
      oldText: block.content,
      newText: nextText,
      changed: !locked && nextText !== block.content,
    };
  });

  for (const extra of unmatchedItems) {
    rows.push({
      key: `extra:${extra.id}`,
      blockId: null,
      title: extra.title,
      locked: false,
      oldText: extra.baseContent,
      newText: extra.content,
      changed: extra.content !== extra.baseContent,
    });
  }
  return rows;
}

export interface TrialCandidateReviewCardProps {
  group: DistillTrialGroup;
  baseRound: DistillTrialRound | null;
  candidates: readonly DistillCandidate[];
  candidatesLoading?: boolean;
  confirming: boolean;
  canConfirmRewrite: boolean;
  onConfirmRewrite: () => void;
  onOpenCandidatePanel: (candidateId: string | null) => void;
  onRefreshCandidates: () => void;
}

export function TrialCandidateReviewCard({
  group,
  baseRound,
  candidates,
  candidatesLoading = false,
  confirming,
  canConfirmRewrite,
  onConfirmRewrite,
  onOpenCandidatePanel,
  onRefreshCandidates,
}: TrialCandidateReviewCardProps) {
  const { t } = useTranslation("distillTrial");
  const { t: tDistill } = useTranslation("distill");
  const [expanded, setExpanded] = React.useState(true);

  const pendingCandidateId = group.pendingCandidateId ?? null;
  const matchedCandidate = React.useMemo(
    () => (pendingCandidateId ? candidates.find((c) => c.id === pendingCandidateId) ?? null : null),
    [candidates, pendingCandidateId],
  );

  const baseBlocks = baseRound?.blocks ?? [];
  const lockedBlockIds = group.pendingReview?.lockedBlockIds ?? baseRound?.lockedBlockIds ?? [];
  const plannedRewriteIds = group.pendingReview?.rewriteQuestionIds ?? [];
  const plannedRewriteQuestions = React.useMemo(
    () =>
      plannedRewriteIds.map((qId) => {
        const idx = group.questions.findIndex((q) => q.id === qId);
        const q = idx >= 0 ? group.questions[idx] : null;
        return {
          id: qId,
          label: q ? `${idx + 1}. ${q.title || q.prompt.slice(0, 22)}` : qId,
        };
      }),
    [group.questions, plannedRewriteIds],
  );
  const plannedLockedTitles = React.useMemo(
    () =>
      lockedBlockIds.map((blockId) => {
        const block = baseBlocks.find((b) => b.id === blockId);
        return block ? resolveBlockDisplayTitle(block, tDistill) : blockId;
      }),
    [baseBlocks, lockedBlockIds, tDistill],
  );
  const hasUnconfirmedInPlan = React.useMemo(
    () =>
      Boolean(
        baseRound &&
          plannedRewriteIds.some((qId) =>
            baseRound.pieces.some(
              (piece) =>
                piece.questionId === qId &&
                (piece.status ?? "").toLowerCase() === "unconfirmed",
            ),
          ),
      ),
    [baseRound, plannedRewriteIds],
  );

  const diffRows = React.useMemo(
    () => buildCandidateDiffRows(baseBlocks, lockedBlockIds, matchedCandidate, tDistill),
    [baseBlocks, lockedBlockIds, matchedCandidate, tDistill],
  );

  return (
    <section
      data-testid="trial-candidate-review-card"
      className="space-y-3 rounded-xl border-2 border-primary/50 bg-primary/[0.04] p-3.5"
    >
      <div className="flex flex-wrap items-start justify-between gap-2">
        <div className="min-w-0 flex-1 space-y-1">
          <h3 className="flex items-center gap-1.5 text-sm font-semibold text-foreground">
            <GitCompare className="size-4 text-primary" />
            <span>{t("review.bannerTitle")}</span>
          </h3>
          <p className="text-xs text-muted-foreground">{t("review.bannerDesc")}</p>
        </div>

        <div className="flex flex-wrap items-center gap-1.5">
          <Button
            type="button"
            variant="ghost"
            size="xs"
            onClick={onRefreshCandidates}
            title={t("common.refresh")}
          >
            <RefreshCw className="size-3.5" />
          </Button>
          <Button
            type="button"
            variant="outline"
            size="xs"
            onClick={() => onOpenCandidatePanel(pendingCandidateId)}
          >
            <Sparkles className="size-3.5 text-primary" />
            <span>{t("review.openCandidatePanel")}</span>
          </Button>
          <Button
            type="button"
            size="sm"
            disabled={confirming || !canConfirmRewrite || !pendingCandidateId}
            onClick={onConfirmRewrite}
          >
            {confirming ? (
              <Loader2 className="size-4 motion-safe:animate-spin" />
            ) : (
              <Play className="size-4" />
            )}
            <span>{confirming ? t("review.confirming") : t("review.confirmRewrite")}</span>
          </Button>
        </div>
      </div>

      {group.pendingReview && (
        <div
          data-testid="trial-candidate-review-plan"
          className="space-y-1.5 rounded-lg border bg-background/80 p-2.5 text-xs"
        >
          <div className="flex flex-wrap items-center gap-1.5">
            {baseRound && (
              <Badge variant="outline" className="text-[11px]">
                {t("review.planBaseRound", {
                  round: t("round.label", { n: baseRound.ordinal }),
                })}
              </Badge>
            )}
            <Badge variant="secondary" className="text-[11px]">
              {t("review.planRewriteCount", {
                selected: plannedRewriteIds.length,
                total: group.questions.length,
              })}
            </Badge>
            {plannedRewriteQuestions.map((q) => (
              <Badge key={q.id} variant="outline" className="max-w-44 truncate text-[11px]">
                {q.label}
              </Badge>
            ))}
          </div>
          {plannedLockedTitles.length > 0 && (
            <div className="flex flex-wrap items-center gap-1.5 text-[11px] text-muted-foreground">
              <span>{t("review.planLockedBlocks")}:</span>
              {plannedLockedTitles.map((title, idx) => (
                <Badge key={`${lockedBlockIds[idx]}-${idx}`} variant="secondary" className="text-[10px]">
                  <Lock className="mr-0.5 size-2.5" />
                  {title}
                </Badge>
              ))}
            </div>
          )}
          {hasUnconfirmedInPlan && (
            <p className="text-[11px] text-amber-700 dark:text-amber-300">
              {t("review.planUnconfirmedHint")}
            </p>
          )}
        </div>
      )}

      {group.adjustmentText?.trim() && (
        <div className="rounded-lg border bg-background/80 p-2.5 text-xs">
          <div className="mb-1 font-medium text-muted-foreground">{t("review.adjustmentNote")}</div>
          <p className="whitespace-pre-wrap leading-relaxed text-foreground">
            {group.adjustmentText}
          </p>
        </div>
      )}

      {candidatesLoading && !matchedCandidate ? (
        <p className="flex items-center gap-2 text-xs text-muted-foreground" role="status">
          <Loader2 className="size-3.5 motion-safe:animate-spin" />
          <span>{t("common.loading")}</span>
        </p>
      ) : !matchedCandidate ? (
        <p className="rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200">
          {t("review.candidateMissing")}
        </p>
      ) : (
        <div className="space-y-2">
          <button
            type="button"
            onClick={() => setExpanded((prev) => !prev)}
            className="text-xs font-semibold text-primary hover:underline"
          >
            {t("review.blockDiffTitle")} ({diffRows.filter((r) => r.changed).length} /{" "}
            {diffRows.length})
          </button>

          {expanded && (
            <div className="space-y-2">
              {diffRows.map((row) => {
                const lines = row.changed ? computeTrialLineDiff(row.oldText, row.newText) : [];
                return (
                  <div key={row.key} className="space-y-1.5 rounded-lg border bg-background p-2.5">
                    <div className="flex flex-wrap items-center gap-1.5 text-xs">
                      <span className="font-semibold">{row.title}</span>
                      {row.locked ? (
                        <Badge variant="secondary" className="text-[10px]">
                          <Lock className="mr-0.5 size-2.5" />
                          {t("review.lockedUnchanged")}
                        </Badge>
                      ) : !row.changed ? (
                        <Badge variant="outline" className="text-[10px] text-muted-foreground">
                          {t("review.unchanged")}
                        </Badge>
                      ) : (
                        <Badge variant="default" className="text-[10px]">
                          {t("review.oldLabel")} → {t("review.newLabel")}
                        </Badge>
                      )}
                    </div>

                    {row.changed && (
                      <div className="max-h-56 overflow-y-auto rounded-md border bg-muted/20 font-mono text-xs leading-relaxed">
                        {lines.map((line, index) => (
                          <div
                            key={index}
                            className={cn(
                              "whitespace-pre-wrap break-words px-2 py-0.5",
                              line.kind === "removed" &&
                                "bg-rose-500/15 text-rose-800 dark:text-rose-200",
                              line.kind === "added" &&
                                "bg-emerald-500/15 text-emerald-800 dark:text-emerald-200",
                            )}
                          >
                            <span className="mr-1.5 select-none opacity-60">
                              {line.kind === "removed" ? "-" : line.kind === "added" ? "+" : " "}
                            </span>
                            {line.text || " "}
                          </div>
                        ))}
                      </div>
                    )}
                  </div>
                );
              })}
            </div>
          )}
        </div>
      )}
    </section>
  );
}

export interface TrialRoundStyleDialogProps {
  open: boolean;
  round: DistillTrialRound | null;
  adopting?: boolean;
  onOpenChange: (open: boolean) => void;
  onAdoptRound?: (round: DistillTrialRound) => void;
}

export function TrialRoundStyleDialog({
  open,
  round,
  adopting = false,
  onOpenChange,
  onAdoptRound,
}: TrialRoundStyleDialogProps) {
  const { t } = useTranslation("distillTrial");
  const { t: tDistill } = useTranslation("distill");
  const [copied, setCopied] = React.useState(false);

  if (!round) return null;
  const lockedSet = new Set(round.lockedBlockIds);

  const combinedText = round.blocks
    .filter((b) => b.enabled && b.content.trim())
    .map((b) => `## ${resolveBlockDisplayTitle(b, tDistill)}\n${b.content}`)
    .join("\n\n");

  const handleCopyAll = async () => {
    if (!combinedText) return;
    try {
      await copyTextToClipboard(combinedText);
      setCopied(true);
      toast.success(t("common.copied"));
      window.setTimeout(() => setCopied(false), 1500);
    } catch {
      toast.error(t("common.actionFailed"));
    }
  };

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <SettingsDialogContent className="sm:max-w-3xl">
        <DialogHeader>
          <DialogTitle>{t("round.styleSnapshotTitle", { n: round.ordinal })}</DialogTitle>
          <DialogDescription>{t("round.styleSnapshotDesc")}</DialogDescription>
        </DialogHeader>

        <div className="space-y-2.5">
          {round.blocks.map((block) => {
            const locked = lockedSet.has(block.id);
            return (
              <div key={block.id} className="space-y-1 rounded-lg border bg-card p-3">
                <div className="flex flex-wrap items-center gap-1.5 text-xs">
                  <span className="font-semibold">
                    {resolveBlockDisplayTitle(block, tDistill)}
                  </span>
                  {locked && (
                    <Badge variant="secondary" className="text-[10px]">
                      <Lock className="mr-0.5 size-2.5" />
                      {t("round.lockedBadge")}
                    </Badge>
                  )}
                  {!block.enabled && (
                    <Badge variant="outline" className="text-[10px] text-muted-foreground">
                      {t("round.disabledBadge")}
                    </Badge>
                  )}
                </div>
                <p className="whitespace-pre-wrap text-xs leading-relaxed text-foreground/90">
                  {block.content || "—"}
                </p>
              </div>
            );
          })}
        </div>

        <DialogFooter className="flex-wrap gap-2">
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={!combinedText}
            onClick={() => void handleCopyAll()}
          >
            {copied ? <Check className="size-4" /> : <Copy className="size-4" />}
            <span>{copied ? t("common.copied") : t("common.copy")}</span>
          </Button>
          {onAdoptRound && (
            <Button
              type="button"
              size="sm"
              disabled={adopting}
              onClick={() => onAdoptRound(round)}
            >
              {adopting ? (
                <Loader2 className="size-4 motion-safe:animate-spin" />
              ) : (
                <CheckCircle2 className="size-4" />
              )}
              <span>{t("round.adoptRoundStyle")}</span>
            </Button>
          )}
          <Button type="button" variant="ghost" size="sm" onClick={() => onOpenChange(false)}>
            {t("common.close")}
          </Button>
        </DialogFooter>
      </SettingsDialogContent>
    </Dialog>
  );
}
