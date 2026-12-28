import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  ArrowDown,
  ArrowLeft,
  ArrowUp,
  BookOpenText,
  CheckCircle2,
  Columns2,
  Copy,
  CopyPlus,
  Eye,
  FilePenLine,
  FlaskConical,
  ListChecks,
  Loader2,
  Lock,
  LockOpen,
  Pencil,
  Play,
  Plus,
  RefreshCw,
  SlidersHorizontal,
  Sparkles,
  Square,
  Trash2,
  Unlock,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Textarea } from "~/components/ui/textarea";
import { copyTextToClipboard } from "~/lib/clipboard";
import { cn } from "~/lib/utils";
import { useSettingsStore } from "~/stores";
import { ModelField } from "@overlay/components/settings/model-field";
import { SettingsField } from "@overlay/components/settings/settings-ui";
import { createDistillOperationId, distillApi } from "@overlay/lib/distill";
import { resolveBlockDisplayTitle } from "@overlay/lib/distill-library";
import {
  DISTILL_QUERY_KEYS,
  readDistillLocalDraft,
  useBeforeUnloadGuard,
  writeDistillLocalDraft,
} from "@overlay/lib/distill-state";
import {
  BlockedActionButton,
  DistillSegmented,
  PRIMARY_BTN_CLASS,
  TOUCH_BTN_CLASS,
} from "./library-surface";
import { formatEpochMillis } from "@overlay/lib/storage-utils";
import type {
  DistillCandidate,
  DistillConfig,
  DistillStyleDetail,
  DistillModelSelection,
} from "@overlay/lib/distill-types";
import {
  buildTrialModelSelection,
  DEFAULT_TRIAL_IDENTITY,
  describeTrialModel,
  DISTILL_TRIAL_QUERY_KEYS,
  distillTrialApi,
  findPieceInRound,
  formatTrialError,
  formatTrialErrorCode,
  hasPersistedOverallDraft,
  isTrialGroupActive,
  isTrialGroupRunning,
  isTrialPieceActive,
  isTrialSelectionSiwc,
  resolvePieceSourceRound,
  trialModelSelectionToChoice,
  useDistillTrialPolling,
  type DistillTrialFeedback,
  type DistillTrialGroup,
  type DistillTrialNotes,
  type DistillTrialPiece,
  type DistillTrialPreview,
  type DistillTrialResult,
  type DistillTrialRound,
  type DistillTrialStart,
  type DistillTrialTask,
} from "@overlay/lib/distill-trial";
import { DistillCandidatePanel } from "./candidate-panel";
import { TrialCandidateReviewCard, TrialRoundStyleDialog } from "./trial-candidate-review";
import { TrialPieceReader } from "./trial-piece-reader";
import { TrialSamplesPanel, TrialSaveSampleDialog } from "./trial-samples-panel";
import {
  normalizeTrialMode,
  TrialAiQuestionDialog,
  TrialTaskFormDialog,
  TrialTaskLibrary,
  validateTrialTask,
} from "./trial-task-library";

type HubView = "setup" | "groups" | "tasks" | "samples";
type StyleSourceMode = "current" | "version" | "candidate";
type IdentityMode = "temp" | "assistant";
type StreamChoice = "follow" | "on" | "off";

interface GroupTuneDraft {
  tuneMode: "adjust" | "asIs";
  feedbackPieceIds: string[];
  rewriteQuestionIds: string[];
  lockedBlockIds: string[];
  instruction: string;
  reviewBeforeRewrite: boolean;
}

interface GroupSessionDraft {
  selectedRoundId: string | null;
  selectedQuestionId: string | null;
  compareMode: boolean;
  compareLeftRoundId: string | null;
  knownRoundCount: number;
  modelOverride: DistillModelSelection | null;
  tuneByRoundId: Record<string, GroupTuneDraft>;
}

export interface DistillTrialPanelProps {
  style: DistillStyleDetail | null;
  config: DistillConfig | null;
  initialGroupId?: string | null;
  initialRoundId?: string | null;
  initialPieceId?: string | null;
  initialCandidateId?: string | null;
  initialVersionId?: string | null;
  onUrlStateChange?: (next: {
    group?: string | null;
    round?: string | null;
    piece?: string | null;
    clearInitialSource?: boolean;
  }) => void;
  onOpenStyleTab: () => void;
  onStyleUpdated: (style: DistillStyleDetail) => void;
  onStyleCreated: (style: DistillStyleDetail) => void;
  onRefreshStyle: () => Promise<void>;
}

function TrialPieceColumn({
  piece,
  question,
  roundOrdinal,
  reusedFromOrdinal,
  retrying,
  compact,
  onRetryPiece,
  onNotesSaved,
  onOverallDirtyChange,
  onSaveAsSample,
}: {
  piece: DistillTrialPiece;
  question: DistillTrialTask | null;
  roundOrdinal: number;
  reusedFromOrdinal: number | null;
  retrying: boolean;
  compact: boolean;
  onRetryPiece?: (confirmResend: boolean) => void;
  onNotesSaved: (updated: DistillTrialNotes) => void;
  onOverallDirtyChange: (pieceId: string, dirty: boolean) => void;
  onSaveAsSample: (title: string, text: string) => void;
}) {
  const queryClient = useQueryClient();
  const shouldFetch = !isTrialPieceActive(piece.status);

  const pieceQuery = useQuery({
    queryKey: [
      ...DISTILL_TRIAL_QUERY_KEYS.piece(piece.id),
      piece.status,
      piece.reviewRevision,
    ],
    queryFn: ({ signal }) => distillTrialApi.getPieceResult(piece.id, { signal }),
    enabled: shouldFetch,
    retry: false,
    staleTime: 10_000,
  });

  const handleSaved = React.useCallback(
    (updated: DistillTrialNotes) => {
      const applyUpdate = (prev: DistillTrialResult | undefined): DistillTrialResult | undefined =>
        prev
          ? {
              ...prev,
              piece: { ...prev.piece, reviewRevision: updated.reviewRevision },
              review: updated,
            }
          : prev;
      queryClient.setQueryData<DistillTrialResult | undefined>(
        [...DISTILL_TRIAL_QUERY_KEYS.piece(piece.id), piece.status, piece.reviewRevision],
        applyUpdate,
      );
      queryClient.setQueryData<DistillTrialResult | undefined>(
        [...DISTILL_TRIAL_QUERY_KEYS.piece(piece.id), piece.status, updated.reviewRevision],
        (prev) => applyUpdate(prev ?? pieceQuery.data),
      );
      onNotesSaved(updated);
    },
    [onNotesSaved, piece.id, piece.reviewRevision, piece.status, pieceQuery.data, queryClient],
  );

  return (
    <TrialPieceReader
      piece={piece}
      question={question}
      roundOrdinal={roundOrdinal}
      reusedFromOrdinal={reusedFromOrdinal}
      result={pieceQuery.data ?? null}
      loading={pieceQuery.isLoading}
      error={pieceQuery.error}
      retrying={retrying}
      compact={compact}
      onRefreshPiece={() => void pieceQuery.refetch()}
      onRetryPiece={onRetryPiece}
      onNotesSaved={handleSaved}
      onOverallDirtyChange={onOverallDirtyChange}
      onSaveAsSample={onSaveAsSample}
    />
  );
}

interface TrialGroupSessionProps {
  groupId: string;
  style: DistillStyleDetail;
  initialRoundId: string | null;
  initialPieceId: string | null;
  initialSummaryStatus: string | null;
  activeSamplesCount: number;
  mergedCandidatesForPanel: DistillCandidate[];
  candidatesLoading: boolean;
  candidatesFetching: boolean;
  adoptingRoundId: string | null;
  savedDraft: GroupSessionDraft | null;
  onDraftChange: (groupId: string, next: GroupSessionDraft) => void;
  onUrlStateChange?: DistillTrialPanelProps["onUrlStateChange"];
  onBackToHub: () => void;
  onOpenSamples: () => void;
  onCopyGroupConditions: (group: DistillTrialGroup) => void;
  onOpenCandidatePanel: (candidateId: string | null) => void;
  onRefreshCandidates: () => void;
  onAdoptRoundStyle: (groupId: string, round: DistillTrialRound) => Promise<boolean>;
  onSaveAsSample: (title: string, text: string) => void;
}

function TrialGroupSession({
  groupId,
  style,
  initialRoundId,
  initialPieceId,
  initialSummaryStatus,
  activeSamplesCount,
  mergedCandidatesForPanel,
  candidatesLoading,
  candidatesFetching,
  adoptingRoundId,
  savedDraft,
  onDraftChange,
  onUrlStateChange,
  onBackToHub,
  onOpenSamples,
  onCopyGroupConditions,
  onOpenCandidatePanel,
  onRefreshCandidates,
  onAdoptRoundStyle,
  onSaveAsSample,
}: TrialGroupSessionProps) {
  const { t } = useTranslation("distillTrial");
  const { t: tDistill } = useTranslation("distill");
  const settings = useSettingsStore((state) => state.settings);
  const queryClient = useQueryClient();

  const polling = useDistillTrialPolling({
    enabled: Boolean(style.id && groupId),
    groupId,
    initialSummaryStatus,
    onTerminal: () => {
      void queryClient.invalidateQueries({
        queryKey: DISTILL_TRIAL_QUERY_KEYS.library(style.id),
      });
      void queryClient.invalidateQueries({
        queryKey: DISTILL_QUERY_KEYS.candidates(style.id),
      });
    },
    onReconnect: () => {
      void queryClient.invalidateQueries({
        queryKey: DISTILL_TRIAL_QUERY_KEYS.library(style.id),
      });
    },
  });

  const group = polling.group;
  const groupStatus = (group?.summary.status ?? "").toLowerCase();
  const groupRunning = isTrialGroupRunning(group);

  // Refresh candidates once if a review group's pending candidate isn't in cache yet (e.g. cross-device refresh).
  const fetchedPendingCandidateRef = React.useRef<string | null>(null);
  React.useEffect(() => {
    const pendingId = group?.pendingCandidateId ?? null;
    if (!pendingId || groupStatus !== "review" || candidatesFetching) return;
    if (mergedCandidatesForPanel.some((c) => c.id === pendingId)) {
      fetchedPendingCandidateRef.current = pendingId;
      return;
    }
    if (fetchedPendingCandidateRef.current === pendingId) return;
    fetchedPendingCandidateRef.current = pendingId;
    onRefreshCandidates();
  }, [
    candidatesFetching,
    group?.pendingCandidateId,
    groupStatus,
    mergedCandidatesForPanel,
    onRefreshCandidates,
  ]);

  // Selected round & question strictly scoped to this groupId.
  const [selectedRoundId, setSelectedRoundId] = React.useState<string | null>(
    () => initialRoundId ?? savedDraft?.selectedRoundId ?? null,
  );
  const [selectedQuestionId, setSelectedQuestionId] = React.useState<string | null>(
    () => savedDraft?.selectedQuestionId ?? null,
  );
  const [compareMode, setCompareMode] = React.useState<boolean>(
    () => savedDraft?.compareMode ?? false,
  );
  const [compareLeftRoundId, setCompareLeftRoundId] = React.useState<string | null>(
    () => savedDraft?.compareLeftRoundId ?? null,
  );
  const [inspectRound, setInspectRound] = React.useState<DistillTrialRound | null>(null);

  const lastRoundCountRef = React.useRef<number | null>(null);
  const appliedInitialPieceRef = React.useRef(false);

  React.useEffect(() => {
    if (!group) return;
    const latestRound = group.rounds[group.rounds.length - 1] ?? null;
    const prevCount = lastRoundCountRef.current;
    const isFirstHydration = prevCount === null;
    const addedRound = prevCount !== null && group.rounds.length > prevCount;
    const addedWhileAway =
      isFirstHydration &&
      savedDraft !== null &&
      savedDraft.knownRoundCount > 0 &&
      group.rounds.length > savedDraft.knownRoundCount;
    lastRoundCountRef.current = group.rounds.length;

    let nextRoundId = selectedRoundId;
    if (isFirstHydration) {
      const fromUrl =
        initialRoundId && group.rounds.some((r) => r.id === initialRoundId)
          ? initialRoundId
          : null;
      const fromSaved =
        !addedWhileAway && nextRoundId && group.rounds.some((r) => r.id === nextRoundId)
          ? nextRoundId
          : null;
      nextRoundId = fromUrl ?? fromSaved ?? latestRound?.id ?? null;
    } else if (addedRound || !nextRoundId || !group.rounds.some((r) => r.id === nextRoundId)) {
      nextRoundId = latestRound?.id ?? null;
    }
    if (nextRoundId !== selectedRoundId) {
      setSelectedRoundId(nextRoundId);
    }

    if (!appliedInitialPieceRef.current && initialPieceId) {
      appliedInitialPieceRef.current = true;
      for (const r of group.rounds) {
        const hit = r.pieces.find((p) => p.id === initialPieceId);
        if (hit) {
          setSelectedQuestionId(hit.questionId);
          return;
        }
      }
    }
    if (!selectedQuestionId || !group.questions.some((q) => q.id === selectedQuestionId)) {
      setSelectedQuestionId(group.questions[0]?.id ?? null);
    }
  }, [group, initialPieceId, initialRoundId, savedDraft, selectedQuestionId, selectedRoundId]);

  const currentRound = React.useMemo<DistillTrialRound | null>(() => {
    if (!group || group.rounds.length === 0) return null;
    return (
      group.rounds.find((r) => r.id === selectedRoundId) ??
      group.rounds[group.rounds.length - 1]
    );
  }, [group, selectedRoundId]);

  React.useEffect(() => {
    if (!group || !currentRound) return;
    if (group.rounds.length < 2) {
      setCompareMode(false);
      setCompareLeftRoundId(null);
      return;
    }
    if (
      compareLeftRoundId &&
      compareLeftRoundId !== currentRound.id &&
      group.rounds.some((r) => r.id === compareLeftRoundId)
    ) {
      return;
    }
    const preferred =
      (currentRound.parentRoundId &&
        group.rounds.find((r) => r.id === currentRound.parentRoundId)?.id) ||
      group.rounds.find((r) => r.id !== currentRound.id)?.id ||
      null;
    setCompareLeftRoundId(preferred);
  }, [compareLeftRoundId, currentRound, group]);

  const leftRound = React.useMemo<DistillTrialRound | null>(() => {
    if (!group || !compareLeftRoundId) return null;
    return group.rounds.find((r) => r.id === compareLeftRoundId) ?? null;
  }, [compareLeftRoundId, group]);

  const currentQuestion = React.useMemo<DistillTrialTask | null>(() => {
    if (!group || !selectedQuestionId) return null;
    return group.questions.find((q) => q.id === selectedQuestionId) ?? group.questions[0] ?? null;
  }, [group, selectedQuestionId]);

  const currentPiece = React.useMemo(
    () => (currentQuestion ? findPieceInRound(currentRound, currentQuestion.id) : null),
    [currentQuestion, currentRound],
  );

  const leftPiece = React.useMemo(
    () => (compareMode && currentQuestion ? findPieceInRound(leftRound, currentQuestion.id) : null),
    [compareMode, currentQuestion, leftRound],
  );

  // Sync round & piece into URL so refresh restores exact location for this group.
  React.useEffect(() => {
    if (!group || group.summary.id !== groupId || !currentRound) return;
    onUrlStateChange?.({
      group: groupId,
      round: currentRound.id,
      piece: currentPiece?.id ?? null,
    });
  }, [currentPiece?.id, currentRound, group, groupId, onUrlStateChange]);

  // ---- Per-group & per-round isolated Tune & Rewrite state ----
  const tuneByRoundRef = React.useRef<Record<string, GroupTuneDraft>>(
    savedDraft?.tuneByRoundId ? { ...savedDraft.tuneByRoundId } : {},
  );
  const [hydratedTuneRoundId, setHydratedTuneRoundId] = React.useState<string | null>(null);

  const [tuneMode, setTuneMode] = React.useState<"adjust" | "asIs">("adjust");
  const [feedbackPieceIds, setFeedbackPieceIds] = React.useState<string[]>([]);
  const [rewriteQuestionIds, setRewriteQuestionIds] = React.useState<string[]>([]);
  const [lockedBlockIds, setLockedBlockIds] = React.useState<string[]>([]);
  const [tuneInstruction, setTuneInstruction] = React.useState("");
  const [reviewBeforeRewrite, setReviewBeforeRewrite] = React.useState(false);
  const [tuneModelOverride, setTuneModelOverride] = React.useState<DistillModelSelection | null>(
    () => savedDraft?.modelOverride ?? null,
  );
  const [submittingRound, setSubmittingRound] = React.useState(false);
  const [stopping, setStopping] = React.useState(false);
  const [retryingPieceId, setRetryingPieceId] = React.useState<string | null>(null);
  const [dirtyOverallPieces, setDirtyOverallPieces] = React.useState<Record<string, boolean>>({});
  const [reviewRevisionMap, setReviewRevisionMap] = React.useState<Record<string, number>>({});

  // Initialize tune controls strictly for (groupId, currentRound.id), restoring saved per-round draft if valid.
  React.useEffect(() => {
    if (!group || !currentRound || groupRunning) return;
    if (hydratedTuneRoundId === currentRound.id) return;

    const validBlockIds = new Set(currentRound.blocks.map((b) => b.id));
    const validQuestionIds = new Set(group.questions.map((q) => q.id));
    const completedPieceIds: string[] = [];
    const seen = new Set<string>();
    for (const p of currentRound.pieces) {
      if (!seen.has(p.id) && (p.status ?? "").toLowerCase() === "completed") {
        seen.add(p.id);
        completedPieceIds.push(p.id);
      }
    }
    const completedPieceSet = new Set(completedPieceIds);

    const savedRoundTune = tuneByRoundRef.current[currentRound.id];
    if (savedRoundTune) {
      setTuneMode(savedRoundTune.tuneMode);
      setFeedbackPieceIds(savedRoundTune.feedbackPieceIds.filter((id) => completedPieceSet.has(id)));
      setRewriteQuestionIds(
        savedRoundTune.rewriteQuestionIds.filter((id) => validQuestionIds.has(id)),
      );
      setLockedBlockIds(savedRoundTune.lockedBlockIds.filter((id) => validBlockIds.has(id)));
      setTuneInstruction(savedRoundTune.instruction);
      setReviewBeforeRewrite(savedRoundTune.reviewBeforeRewrite);
    } else {
      setTuneMode("adjust");
      setLockedBlockIds((currentRound.lockedBlockIds ?? []).filter((id) => validBlockIds.has(id)));
      setRewriteQuestionIds(group.questions.map((q) => q.id));
      setFeedbackPieceIds(completedPieceIds);
      setTuneInstruction("");
      setReviewBeforeRewrite(false);
    }
    setHydratedTuneRoundId(currentRound.id);
  }, [currentRound, group, groupRunning, hydratedTuneRoundId]);

  // Persist per-group draft back into the parent's group-keyed store.
  // Only writes tuneByRoundRef[currentRound.id] once React has rendered with hydratedTuneRoundId === currentRound.id.
  React.useEffect(() => {
    if (currentRound && hydratedTuneRoundId === currentRound.id && !groupRunning) {
      tuneByRoundRef.current[currentRound.id] = {
        tuneMode,
        feedbackPieceIds,
        rewriteQuestionIds,
        lockedBlockIds,
        instruction: tuneInstruction,
        reviewBeforeRewrite,
      };
    }
    onDraftChange(groupId, {
      selectedRoundId,
      selectedQuestionId,
      compareMode,
      compareLeftRoundId,
      knownRoundCount: group?.rounds.length ?? savedDraft?.knownRoundCount ?? 0,
      modelOverride: tuneModelOverride,
      tuneByRoundId: { ...tuneByRoundRef.current },
    });
  }, [
    compareLeftRoundId,
    compareMode,
    currentRound,
    feedbackPieceIds,
    group?.rounds.length,
    groupId,
    groupRunning,
    hydratedTuneRoundId,
    lockedBlockIds,
    onDraftChange,
    reviewBeforeRewrite,
    rewriteQuestionIds,
    savedDraft?.knownRoundCount,
    selectedQuestionId,
    selectedRoundId,
    tuneInstruction,
    tuneMode,
    tuneModelOverride,
  ]);

  const handleOverallDirtyChange = React.useCallback((pieceId: string, dirty: boolean) => {
    setDirtyOverallPieces((prev) => {
      if (Boolean(prev[pieceId]) === dirty) return prev;
      return { ...prev, [pieceId]: dirty };
    });
  }, []);

  const handlePieceNotesSaved = React.useCallback(
    (updated: DistillTrialNotes) => {
      setReviewRevisionMap((prev) => ({
        ...prev,
        [updated.pieceId]: Math.max(prev[updated.pieceId] ?? 0, updated.reviewRevision),
      }));
      if (group) {
        const nextGroup: DistillTrialGroup = {
          ...group,
          rounds: group.rounds.map((r) => ({
            ...r,
            pieces: r.pieces.map((p) =>
              p.id === updated.pieceId ? { ...p, reviewRevision: updated.reviewRevision } : p,
            ),
          })),
        };
        polling.applyGroupSnapshot(nextGroup);
      }
    },
    [group, polling],
  );

  const displayedUniquePieces = React.useMemo(() => {
    if (!currentRound) return [];
    const list: DistillTrialPiece[] = [];
    const seen = new Set<string>();
    for (const piece of currentRound.pieces) {
      if (!seen.has(piece.id)) {
        seen.add(piece.id);
        list.push(piece);
      }
    }
    return list;
  }, [currentRound]);

  const allBlocksLocked = Boolean(
    currentRound &&
      currentRound.blocks.length > 0 &&
      currentRound.blocks.every(
        (block) =>
          !block.enabled || !block.content.trim() || lockedBlockIds.includes(block.id),
      ),
  );

  const effectiveFeedbackList = React.useMemo<DistillTrialFeedback[]>(() => {
    if (!group || !currentRound) return [];
    const chosenIds =
      group.questions.length === 1
        ? displayedUniquePieces
            .filter((p) => (p.status ?? "").toLowerCase() === "completed")
            .map((p) => p.id)
        : feedbackPieceIds;
    const result: DistillTrialFeedback[] = [];
    for (const pid of chosenIds) {
      const piece = displayedUniquePieces.find((p) => p.id === pid);
      if (!piece) continue;
      result.push({
        pieceId: piece.id,
        reviewRevision: Math.max(reviewRevisionMap[piece.id] ?? 0, piece.reviewRevision),
      });
    }
    return result;
  }, [currentRound, displayedUniquePieces, feedbackPieceIds, group, reviewRevisionMap]);

  const effectiveRewriteIds = React.useMemo(() => {
    if (!group) return [];
    if (group.questions.length === 1) return [group.questions[0].id];
    return rewriteQuestionIds;
  }, [group, rewriteQuestionIds]);

  const unsavedSelectedOverallCount = React.useMemo(
    () =>
      effectiveFeedbackList.filter((item) => {
        const known = dirtyOverallPieces[item.pieceId];
        return known !== undefined ? known : hasPersistedOverallDraft(item.pieceId);
      }).length,
    [dirtyOverallPieces, effectiveFeedbackList],
  );

  const tuneSiwcBlocked = isTrialSelectionSiwc(settings, tuneModelOverride);
  const hasUnsavedTuneOrOverall =
    tuneInstruction.trim().length > 0 || Object.values(dirtyOverallPieces).some(Boolean);
  useBeforeUnloadGuard(hasUnsavedTuneOrOverall);

  const pendingReviewBaseRound = React.useMemo(() => {
    if (!group?.pendingReview) return null;
    return group.rounds.find((r) => r.id === group.pendingReview?.baseRoundId) ?? null;
  }, [group]);

  const handleSubmitNextRound = async (options?: {
    overrideAdjust?: boolean;
    overrideCandidateId?: string | null;
    overrideRewriteIds?: string[];
  }) => {
    if (!group || !currentRound || submittingRound) return;
    const confirmingCandidate = Boolean(options?.overrideCandidateId);
    const isAdjust = confirmingCandidate
      ? false
      : (options?.overrideAdjust ?? tuneMode === "adjust");
    const review = confirmingCandidate ? (group.pendingReview ?? null) : null;
    if (confirmingCandidate && !review) {
      toast.error(t("common.actionFailed"));
      return;
    }
    const targetRewriteIds =
      review?.rewriteQuestionIds ?? options?.overrideRewriteIds ?? effectiveRewriteIds;
    if (targetRewriteIds.length === 0) {
      toast.error(t("tune.noRewriteSelected"));
      return;
    }
    if (isAdjust && allBlocksLocked) return;
    if (isAdjust && tuneSiwcBlocked) {
      toast.error(t("setup.siwcBlocked"));
      return;
    }

    const base = review
      ? (group.rounds.find((r) => r.id === review.baseRoundId) ?? null)
      : currentRound;
    if (!base) {
      toast.error(t("errors.trial_round_missing"));
      return;
    }
    const needsConfirmation = Boolean(
      (isAdjust && group.unconfirmedAdjustment) ||
        base.pieces.some(
          (piece) =>
            targetRewriteIds.includes(piece.questionId) &&
            (piece.status ?? "").toLowerCase() === "unconfirmed",
        ),
    );
    if (needsConfirmation && !window.confirm(t("tune.confirmResend"))) return;

    setSubmittingRound(true);
    try {
      await distillTrialApi.nextRound({
        groupId: group.summary.id,
        operationId: createDistillOperationId(),
        baseRoundId: base.id,
        expectedGroupRevision: group.summary.revision,
        rewriteQuestionIds: targetRewriteIds,
        lockedBlockIds:
          review?.lockedBlockIds ?? (isAdjust ? lockedBlockIds : base.lockedBlockIds),
        feedback: isAdjust ? effectiveFeedbackList : [],
        instruction: isAdjust ? tuneInstruction.trim() : "",
        adjust: isAdjust,
        reviewBeforeRewrite: isAdjust ? reviewBeforeRewrite : false,
        candidateId: options?.overrideCandidateId ?? null,
        model: isAdjust ? tuneModelOverride : null,
        confirmResend: needsConfirmation,
      });
      if (!confirmingCandidate) {
        delete tuneByRoundRef.current[base.id];
        setHydratedTuneRoundId(null);
        setTuneInstruction("");
        setReviewBeforeRewrite(false);
      }
      toast.success(
        confirmingCandidate
          ? t("review.confirmedToast")
          : isAdjust
            ? reviewBeforeRewrite
              ? t("tune.submittedReviewToast")
              : t("tune.submittedAdjustToast")
            : t("tune.submittedAsIsToast"),
      );
      await polling.refreshNow();
      void queryClient.invalidateQueries({
        queryKey: DISTILL_TRIAL_QUERY_KEYS.library(style.id),
      });
    } catch (error) {
      toast.error(
        formatTrialError(error, t, t("common.actionFailed"), isAdjust ? "adjust" : "generic"),
      );
      void polling.refreshNow();
    } finally {
      setSubmittingRound(false);
    }
  };

  const handleRetrySinglePiece = async (
    piece: DistillTrialPiece,
    baseRound: DistillTrialRound,
    confirmResend: boolean,
  ) => {
    if (!group || retryingPieceId) return;
    setRetryingPieceId(piece.id);
    try {
      await distillTrialApi.nextRound({
        groupId: group.summary.id,
        operationId: createDistillOperationId(),
        baseRoundId: baseRound.id,
        expectedGroupRevision: group.summary.revision,
        rewriteQuestionIds: [piece.questionId],
        lockedBlockIds: baseRound.lockedBlockIds,
        feedback: [],
        instruction: "",
        adjust: false,
        reviewBeforeRewrite: false,
        candidateId: null,
        model: null,
        confirmResend,
      });
      await polling.refreshNow();
    } catch (error) {
      toast.error(formatTrialError(error, t, t("common.actionFailed")));
      void polling.refreshNow();
    } finally {
      setRetryingPieceId(null);
    }
  };

  const handleStopGroup = async () => {
    if (!group || stopping) return;
    setStopping(true);
    try {
      await distillTrialApi.stopTrial(group.summary.id);
      toast.success(t("groups.stoppedToast"));
      await polling.refreshNow();
    } catch (error) {
      toast.error(formatTrialError(error, t, t("common.actionFailed")));
    } finally {
      setStopping(false);
    }
  };

  const normalizedGroupErrorCode = (group?.summary.errorCode ?? "").trim().toLowerCase();
  const groupErrorMessage =
    group &&
    !groupRunning &&
    normalizedGroupErrorCode &&
    normalizedGroupErrorCode !== "stopped_by_user"
      ? (formatTrialErrorCode(
          group.summary.errorCode,
          t,
          normalizedGroupErrorCode === "trial_no_changes" ? "adjust" : "generic",
        ) ?? t("common.actionFailed"))
      : null;

  return (
    <div className="space-y-3" data-testid="distill-trial-group-session">
      {/* Group header */}
      <div className="flex flex-wrap items-center gap-2 rounded-lg border bg-card/80 px-3 py-2">
        <Button type="button" variant="ghost" size="xs" onClick={onBackToHub}>
          <ArrowLeft className="size-3.5" />
          <span>{t("nav.backToHub")}</span>
        </Button>

        <div className="min-w-0 flex-1">
          <div className="flex flex-wrap items-center gap-1.5">
            <h2 className="truncate text-sm font-semibold">
              {group?.summary.title || t("common.untitled")}
            </h2>
            {group && (
              <Badge
                variant={
                  groupStatus === "review"
                    ? "default"
                    : groupStatus === "failed" || groupStatus === "unconfirmed"
                      ? "destructive"
                      : "secondary"
                }
                className="text-[11px]"
              >
                {groupRunning && <Loader2 className="mr-1 size-3 motion-safe:animate-spin" />}
                {t(`status.group.${groupStatus}`, { defaultValue: group.summary.status })}
              </Badge>
            )}
            {polling.reconnecting && (
              <span className="text-xs text-muted-foreground">{t("groups.reconnecting")}</span>
            )}
          </div>
          {group && (
            <p className="truncate text-xs text-muted-foreground">
              {describeTrialModel(group.model, settings, t("setup.modelFollow"))} ·{" "}
              {t("round.questionCount", { count: group.questions.length })}
            </p>
          )}
        </div>

        <div className="flex flex-wrap items-center gap-1.5">
          {groupRunning && (
            <Button
              type="button"
              variant="destructive"
              size="xs"
              disabled={stopping}
              onClick={() => void handleStopGroup()}
            >
              {stopping ? (
                <Loader2 className="size-3.5 motion-safe:animate-spin" />
              ) : (
                <Square className="size-3.5" />
              )}
              <span>{stopping ? t("groups.stopping") : t("groups.stop")}</span>
            </Button>
          )}
          {group && (
            <Button
              type="button"
              variant="outline"
              size="xs"
              onClick={() => onCopyGroupConditions(group)}
            >
              <CopyPlus className="size-3.5" />
              <span className="hidden sm:inline">{t("groups.copyConditions")}</span>
            </Button>
          )}
          <Button type="button" variant="ghost" size="xs" onClick={onOpenSamples}>
            <BookOpenText className="size-3.5" />
            <span className="hidden sm:inline">
              {t("nav.samples")} ({activeSamplesCount})
            </span>
          </Button>
          <Button
            type="button"
            variant="ghost"
            size="icon-xs"
            onClick={() => void polling.refreshNow()}
            aria-label={t("common.refresh")}
          >
            <RefreshCw
              className={cn("size-3.5", polling.isPolling && "motion-safe:animate-spin")}
            />
          </Button>
        </div>
      </div>

      {polling.loading && !group && (
        <p role="status" className="flex items-center gap-2 py-10 text-sm text-muted-foreground">
          <Loader2 className="size-4 motion-safe:animate-spin" />
          <span>{t("common.loading")}</span>
        </p>
      )}

      {Boolean(polling.error) && (
        <div
          role="alert"
          className="flex flex-wrap items-center gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
        >
          <span>{formatTrialError(polling.error, t, t("common.loadFailed"))}</span>
          <Button
            type="button"
            variant="outline"
            size="xs"
            onClick={() => void polling.refreshNow()}
          >
            <RefreshCw className="size-3" />
            <span>{t("common.retry")}</span>
          </Button>
        </div>
      )}

      {/* Group-level error banner (e.g. trial_no_changes after adjustment) */}
      {group && groupErrorMessage && (
        <div
          role="alert"
          data-testid="trial-group-error-banner"
          className="space-y-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2.5 text-xs text-destructive"
        >
          <div className="flex items-start gap-2">
            <AlertTriangle className="mt-0.5 size-4 shrink-0" />
            <div className="min-w-0 flex-1 space-y-0.5">
              <p className="font-semibold">{t("groups.errorBannerTitle")}</p>
              <p>{groupErrorMessage}</p>
            </div>
          </div>
          {normalizedGroupErrorCode === "trial_no_changes" && group.adjustmentText?.trim() && (
            <details className="rounded border border-destructive/20 bg-background/80 p-2 text-foreground">
              <summary className="cursor-pointer font-medium text-muted-foreground">
                {t("groups.adjustmentRawOutput")}
              </summary>
              <pre className="mt-1.5 max-h-44 overflow-auto whitespace-pre-wrap break-words font-sans text-xs leading-relaxed">
                {group.adjustmentText}
              </pre>
            </details>
          )}
        </div>
      )}

      {/* Unconfirmed adjustment notice */}
      {group && !groupRunning && group.unconfirmedAdjustment && (
        <div
          role="alert"
          data-testid="trial-unconfirmed-adjustment-banner"
          className="flex items-start gap-2 rounded-lg border border-amber-500/50 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200"
        >
          <AlertTriangle className="mt-0.5 size-4 shrink-0" />
          <p>{t("tune.unconfirmedAdjustmentBanner")}</p>
        </div>
      )}

      {group && currentRound && (
        <>
          {/* Pending Review Candidate Card (review status) */}
          {groupStatus === "review" && group.pendingCandidateId && (
            <TrialCandidateReviewCard
              group={group}
              baseRound={pendingReviewBaseRound ?? currentRound}
              candidates={mergedCandidatesForPanel}
              candidatesLoading={candidatesLoading}
              confirming={submittingRound}
              canConfirmRewrite={Boolean(
                group.pendingReview &&
                  group.pendingReview.rewriteQuestionIds.length > 0 &&
                  pendingReviewBaseRound,
              )}
              onConfirmRewrite={() =>
                void handleSubmitNextRound({
                  overrideAdjust: false,
                  overrideCandidateId: group.pendingCandidateId,
                })
              }
              onOpenCandidatePanel={onOpenCandidatePanel}
              onRefreshCandidates={onRefreshCandidates}
            />
          )}

          {/* Round selector & round-level actions */}
          <div className="flex flex-wrap items-center gap-2 rounded-lg border bg-muted/20 px-3 py-2">
            <div className="flex flex-wrap items-center gap-1">
              {group.rounds.map((r) => {
                const selected = r.id === currentRound.id;
                const parentRound = r.parentRoundId
                  ? group.rounds.find((item) => item.id === r.parentRoundId)
                  : null;
                return (
                  <button
                    key={r.id}
                    type="button"
                    aria-pressed={selected}
                    onClick={() => setSelectedRoundId(r.id)}
                    className={cn(
                      "inline-flex min-h-9 items-center gap-1 rounded-md border px-2.5 py-1 text-xs transition-colors sm:min-h-7",
                      selected
                        ? "border-primary/40 bg-primary/15 font-medium text-primary"
                        : "bg-background text-foreground hover:bg-accent",
                    )}
                  >
                    <span>{t("round.label", { n: r.ordinal })}</span>
                    {parentRound && parentRound.ordinal !== r.ordinal - 1 && (
                      <span className="opacity-75">
                        ({t("round.fromParent", { n: parentRound.ordinal })})
                      </span>
                    )}
                  </button>
                );
              })}
            </div>

            <div className="ml-auto flex flex-wrap items-center gap-1.5">
              {group.rounds.length >= 2 && (
                <Button
                  type="button"
                  variant={compareMode ? "secondary" : "outline"}
                  size="xs"
                  onClick={() => setCompareMode((prev) => !prev)}
                >
                  <Columns2 className="size-3.5" />
                  <span>{compareMode ? t("round.singleMode") : t("round.compareMode")}</span>
                </Button>
              )}
              <Button
                type="button"
                variant="outline"
                size="xs"
                onClick={() => setInspectRound(currentRound)}
              >
                <Eye className="size-3.5" />
                <span>{t("round.inspectStyle")}</span>
              </Button>
              <Button
                type="button"
                variant="secondary"
                size="xs"
                className={TOUCH_BTN_CLASS}
                disabled={adoptingRoundId === currentRound.id}
                onClick={() => void onAdoptRoundStyle(group.summary.id, currentRound)}
              >
                {adoptingRoundId === currentRound.id ? (
                  <Loader2 className="size-3.5 motion-safe:animate-spin" />
                ) : (
                  <CheckCircle2 className="size-3.5" />
                )}
                <span>{t("round.adoptRoundStyle")}</span>
              </Button>
            </div>
          </div>

          {/* Side-by-side round pickers when compareMode is on */}
          {compareMode && group.rounds.length >= 2 && (
            <div className="flex flex-wrap items-center gap-3 rounded-lg border bg-card/60 px-3 py-2 text-xs">
              <label className="flex items-center gap-1.5">
                <span className="text-muted-foreground">{t("round.leftRound")}:</span>
                <select
                  value={compareLeftRoundId ?? ""}
                  onChange={(event) => setCompareLeftRoundId(event.target.value)}
                  className="h-7 rounded border bg-background px-2 text-xs"
                >
                  {group.rounds.map((r) => (
                    <option key={r.id} value={r.id}>
                      {t("round.label", { n: r.ordinal })}
                    </option>
                  ))}
                </select>
              </label>
              <label className="flex items-center gap-1.5">
                <span className="text-muted-foreground">{t("round.rightRound")}:</span>
                <select
                  value={currentRound.id}
                  onChange={(event) => setSelectedRoundId(event.target.value)}
                  className="h-7 rounded border bg-background px-2 text-xs"
                >
                  {group.rounds.map((r) => (
                    <option key={r.id} value={r.id}>
                      {t("round.label", { n: r.ordinal })}
                    </option>
                  ))}
                </select>
              </label>
            </div>
          )}

          {/* Question tabs (preserved across round switches) */}
          <div className="flex flex-wrap items-center gap-1.5">
            {group.questions.map((q, idx) => {
              const piece = findPieceInRound(currentRound, q.id);
              const active = currentQuestion?.id === q.id;
              const srcRound = resolvePieceSourceRound(group, piece);
              const reused =
                piece && srcRound && srcRound.id !== currentRound.id ? srcRound.ordinal : null;
              const pStatus = (piece?.status ?? "").toLowerCase();
              return (
                <button
                  key={q.id}
                  type="button"
                  aria-pressed={active}
                  onClick={() => setSelectedQuestionId(q.id)}
                  className={cn(
                    "inline-flex max-w-full items-center gap-1.5 rounded-lg border px-3 py-1.5 text-xs transition-colors",
                    active
                      ? "border-primary bg-primary/10 font-semibold text-primary"
                      : "bg-card text-foreground hover:bg-accent",
                  )}
                >
                  {isTrialPieceActive(pStatus) && (
                    <Loader2 className="size-3 shrink-0 motion-safe:animate-spin" />
                  )}
                  {(pStatus === "failed" || pStatus === "unconfirmed") && (
                    <AlertTriangle className="size-3 shrink-0 text-destructive" />
                  )}
                  <span className="max-w-44 truncate">
                    {idx + 1}. {q.title || q.prompt.slice(0, 22)}
                  </span>
                  {reused !== null && (
                    <Badge variant="secondary" className="px-1 text-[10px]">
                      {t("round.reusedFrom", { n: reused })}
                    </Badge>
                  )}
                </button>
              );
            })}
          </div>

          {/* Piece reading & annotation area (side-by-side on wide screen when compareMode) */}
          {currentPiece && currentQuestion && (
            <div
              className={cn(
                "grid gap-3",
                compareMode && leftPiece ? "grid-cols-1 lg:grid-cols-2" : "grid-cols-1",
              )}
            >
              {compareMode && leftRound && leftPiece && (
                <TrialPieceColumn
                  key={`left:${leftPiece.id}`}
                  piece={leftPiece}
                  question={currentQuestion}
                  roundOrdinal={leftRound.ordinal}
                  reusedFromOrdinal={resolvePieceSourceRound(group, leftPiece)?.ordinal ?? null}
                  retrying={retryingPieceId === leftPiece.id}
                  compact
                  onRetryPiece={
                    groupRunning
                      ? undefined
                      : (confirmResend) =>
                          void handleRetrySinglePiece(leftPiece, leftRound, confirmResend)
                  }
                  onNotesSaved={handlePieceNotesSaved}
                  onOverallDirtyChange={handleOverallDirtyChange}
                  onSaveAsSample={onSaveAsSample}
                />
              )}

              <TrialPieceColumn
                key={`main:${currentPiece.id}`}
                piece={currentPiece}
                question={currentQuestion}
                roundOrdinal={currentRound.ordinal}
                reusedFromOrdinal={resolvePieceSourceRound(group, currentPiece)?.ordinal ?? null}
                retrying={retryingPieceId === currentPiece.id}
                compact={Boolean(compareMode && leftPiece)}
                onRetryPiece={
                  groupRunning
                    ? undefined
                    : (confirmResend) =>
                        void handleRetrySinglePiece(currentPiece, currentRound, confirmResend)
                }
                onNotesSaved={handlePieceNotesSaved}
                onOverallDirtyChange={handleOverallDirtyChange}
                onSaveAsSample={onSaveAsSample}
              />
            </div>
          )}

          {/* Tune & Rewrite Control Deck */}
          {!groupRunning && (
            <section
              data-testid="trial-tune-panel"
              className="space-y-3 rounded-xl border bg-card p-3.5 sm:p-4"
            >
              <div className="flex flex-wrap items-center justify-between gap-2">
                <h3 className="flex items-center gap-1.5 text-sm font-semibold">
                  <SlidersHorizontal className="size-4 text-primary" />
                  <span>{t("tune.title")}</span>
                </h3>
                <DistillSegmented
                  value={tuneMode}
                  onChange={setTuneMode}
                  options={[
                    { value: "adjust", label: t("tune.modeAdjust") },
                    { value: "asIs", label: t("tune.modeAsIs") },
                  ]}
                />
              </div>

              {/* Two independent columns only when group has 2+ questions */}
              {group.questions.length > 1 && (
                <div className="grid gap-3 md:grid-cols-2">
                  {tuneMode === "adjust" && (
                    <div className="space-y-1.5 rounded-lg border bg-muted/20 p-2.5">
                      <div className="text-xs font-semibold">{t("tune.feedbackPieces")}</div>
                      <p className="text-[11px] text-muted-foreground">{t("tune.feedbackHint")}</p>
                      <div className="space-y-1 pt-1">
                        {displayedUniquePieces.map((piece) => {
                          const q = group.questions.find((item) => item.id === piece.questionId);
                          const srcRound = resolvePieceSourceRound(group, piece);
                          const reused =
                            srcRound && srcRound.id !== currentRound.id ? srcRound.ordinal : null;
                          const checked = feedbackPieceIds.includes(piece.id);
                          const completed = (piece.status ?? "").toLowerCase() === "completed";
                          return (
                            <label
                              key={piece.id}
                              className="flex cursor-pointer items-center gap-2 rounded px-1.5 py-1 text-xs hover:bg-accent/50"
                            >
                              <Checkbox
                                checked={checked}
                                disabled={!completed}
                                onCheckedChange={(val) => {
                                  setFeedbackPieceIds((prev) =>
                                    val === true
                                      ? prev.includes(piece.id)
                                        ? prev
                                        : [...prev, piece.id]
                                      : prev.filter((id) => id !== piece.id),
                                  );
                                }}
                              />
                              <span className="min-w-0 flex-1 truncate">
                                {q?.title || q?.prompt.slice(0, 26) || piece.questionId}
                              </span>
                              {reused !== null && (
                                <Badge variant="outline" className="text-[10px]">
                                  {t("round.reusedFrom", { n: reused })}
                                </Badge>
                              )}
                              {!completed && (
                                <Badge variant="outline" className="text-[10px] text-destructive">
                                  {t(`status.piece.${(piece.status ?? "").toLowerCase()}`, {
                                    defaultValue: piece.status,
                                  })}
                                </Badge>
                              )}
                            </label>
                          );
                        })}
                      </div>
                    </div>
                  )}

                  <div className="space-y-1.5 rounded-lg border bg-muted/20 p-2.5">
                    <div className="text-xs font-semibold">{t("tune.rewriteQuestions")}</div>
                    <p className="text-[11px] text-muted-foreground">{t("tune.rewriteHint")}</p>
                    <div className="space-y-1 pt-1">
                      {group.questions.map((q, idx) => {
                        const checked = rewriteQuestionIds.includes(q.id);
                        const piece = findPieceInRound(currentRound, q.id);
                        const pStatus = (piece?.status ?? "").toLowerCase();
                        return (
                          <label
                            key={q.id}
                            className="flex cursor-pointer items-center gap-2 rounded px-1.5 py-1 text-xs hover:bg-accent/50"
                          >
                            <Checkbox
                              checked={checked}
                              onCheckedChange={(val) => {
                                setRewriteQuestionIds((prev) =>
                                  val === true
                                    ? prev.includes(q.id)
                                      ? prev
                                      : [...prev, q.id]
                                    : prev.filter((id) => id !== q.id),
                                );
                              }}
                            />
                            <span className="min-w-0 flex-1 truncate">
                              {idx + 1}. {q.title || q.prompt.slice(0, 26)}
                            </span>
                            {piece && pStatus !== "completed" && (
                              <Badge
                                variant="outline"
                                className={cn(
                                  "text-[10px]",
                                  (pStatus === "failed" || pStatus === "unconfirmed") &&
                                    "border-destructive/50 text-destructive",
                                )}
                              >
                                {t(`status.piece.${pStatus}`, { defaultValue: piece.status })}
                              </Badge>
                            )}
                          </label>
                        );
                      })}
                    </div>
                  </div>
                </div>
              )}

              {/* Locked blocks */}
              {tuneMode === "adjust" && currentRound.blocks.length > 0 && (
                <div className="space-y-1.5">
                  <div className="text-xs font-semibold">{t("tune.lockedBlocks")}</div>
                  <div className="flex flex-wrap gap-1.5">
                    {currentRound.blocks.map((block) => {
                      const locked = lockedBlockIds.includes(block.id);
                      return (
                        <button
                          key={block.id}
                          type="button"
                          aria-pressed={locked}
                          onClick={() =>
                            setLockedBlockIds((prev) =>
                              prev.includes(block.id)
                                ? prev.filter((id) => id !== block.id)
                                : [...prev, block.id],
                            )
                          }
                          className={cn(
                            "inline-flex items-center gap-1 rounded-full border px-2.5 py-1 text-xs transition-colors",
                            locked
                              ? "border-amber-500/60 bg-amber-500/15 font-medium text-amber-800 dark:text-amber-200"
                              : "bg-background text-muted-foreground hover:bg-accent hover:text-foreground",
                          )}
                        >
                          {locked ? (
                            <Lock className="size-3" />
                          ) : (
                            <LockOpen className="size-3 opacity-60" />
                          )}
                          <span>{resolveBlockDisplayTitle(block, tDistill)}</span>
                        </button>
                      );
                    })}
                  </div>
                </div>
              )}

              {/* All-locked guard */}
              {tuneMode === "adjust" && allBlocksLocked && (
                <div
                  role="alert"
                  className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-amber-500/50 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200"
                >
                  <div>
                    <div className="font-semibold">{t("tune.allLockedTitle")}</div>
                    <p>{t("tune.allLockedDesc")}</p>
                  </div>
                  <div className="flex flex-wrap items-center gap-1.5">
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      onClick={() => {
                        const firstActiveLocked = currentRound.blocks.find(
                          (block) =>
                            block.enabled &&
                            block.content.trim() &&
                            lockedBlockIds.includes(block.id),
                        );
                        setLockedBlockIds((prev) =>
                          firstActiveLocked
                            ? prev.filter((id) => id !== firstActiveLocked.id)
                            : prev.slice(1),
                        );
                      }}
                    >
                      <Unlock className="size-3" />
                      <span>{t("tune.unlockFirst")}</span>
                    </Button>
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      onClick={() => setTuneMode("asIs")}
                    >
                      <span>{t("tune.switchAsIs")}</span>
                    </Button>
                  </div>
                </div>
              )}

              {/* Unsaved overall draft warning */}
              {tuneMode === "adjust" && unsavedSelectedOverallCount > 0 && (
                <p
                  role="status"
                  className="rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-1.5 text-xs text-amber-800 dark:text-amber-200"
                >
                  {t("tune.unsavedOverallWarning", { count: unsavedSelectedOverallCount })}
                </p>
              )}

              {/* Extra tuning instruction & optional model override */}
              {tuneMode === "adjust" && (
                <SettingsField label={t("tune.instructionLabel")}>
                  <Textarea
                    rows={2}
                    value={tuneInstruction}
                    disabled={submittingRound}
                    onChange={(event) => setTuneInstruction(event.target.value)}
                    placeholder={t("tune.instructionPlaceholder")}
                    className="text-xs leading-relaxed"
                  />
                </SettingsField>
              )}

              {tuneMode === "adjust" && (
                <div className="grid gap-3 md:grid-cols-2">
                  <ModelField
                    label={t("tune.modelLabel")}
                    choice={trialModelSelectionToChoice(tuneModelOverride)}
                    inherited={trialModelSelectionToChoice(group.model)}
                    onChange={(choice) =>
                      setTuneModelOverride(buildTrialModelSelection(settings, choice))
                    }
                  />

                  <div className="flex items-end pb-1">
                    <label className="flex cursor-pointer items-center gap-2 text-xs">
                      <Checkbox
                        checked={reviewBeforeRewrite}
                        disabled={submittingRound}
                        onCheckedChange={(val) => setReviewBeforeRewrite(val === true)}
                      />
                      <span>{t("tune.reviewBeforeRewrite")}</span>
                    </label>
                  </div>
                </div>
              )}

              {tuneMode === "adjust" && tuneSiwcBlocked && (
                <p role="alert" className="text-xs text-destructive">
                  {t("setup.siwcBlocked")}
                </p>
              )}

              <div className="flex flex-wrap items-center justify-end gap-2 border-t pt-3">
                <BlockedActionButton
                  type="button"
                  size="sm"
                  busy={submittingRound}
                  blockedReason={
                    effectiveRewriteIds.length === 0
                      ? t("tune.noRewriteSelected")
                      : tuneMode === "adjust" && allBlocksLocked
                        ? t("tune.allLockedTitle")
                        : tuneMode === "adjust" && tuneSiwcBlocked
                          ? t("setup.siwcBlocked")
                          : null
                  }
                  onClick={() => void handleSubmitNextRound()}
                >
                  {submittingRound ? (
                    <Loader2 className="size-4 motion-safe:animate-spin" />
                  ) : tuneMode === "adjust" ? (
                    <Sparkles className="size-4" />
                  ) : (
                    <Play className="size-4" />
                  )}
                  <span>
                    {submittingRound
                      ? t("tune.submitting")
                      : tuneMode === "adjust"
                        ? reviewBeforeRewrite
                          ? t("tune.submitReview")
                          : t("tune.submitAdjust", { count: effectiveRewriteIds.length })
                        : t("tune.submitAsIs", { count: effectiveRewriteIds.length })}
                  </span>
                </BlockedActionButton>
              </div>
            </section>
          )}
        </>
      )}

      {/* Frozen round style snapshot inspector scoped to this group */}
      <TrialRoundStyleDialog
        open={inspectRound !== null}
        round={inspectRound}
        adopting={Boolean(inspectRound && adoptingRoundId === inspectRound.id)}
        onOpenChange={(open) => {
          if (!open) setInspectRound(null);
        }}
        onAdoptRound={(round) => {
          if (!group) return;
          void onAdoptRoundStyle(group.summary.id, round).then((adopted) => {
            if (adopted) setInspectRound(null);
          });
        }}
      />
    </div>
  );
}

export function DistillTrialPanel({
  style,
  config,
  initialGroupId = null,
  initialRoundId = null,
  initialPieceId = null,
  initialCandidateId = null,
  initialVersionId = null,
  onUrlStateChange,
  onOpenStyleTab,
  onStyleUpdated,
  onStyleCreated,
  onRefreshStyle,
}: DistillTrialPanelProps) {
  const { t, i18n } = useTranslation("distillTrial");
  const { t: tDistill } = useTranslation("distill");
  const settings = useSettingsStore((state) => state.settings);
  const assistants = settings?.assistants ?? [];
  const queryClient = useQueryClient();

  const styleId = style?.id ?? null;

  // Top-level navigation: either active group or hub sub-view.
  const [activeGroupId, setActiveGroupId] = React.useState<string | null>(initialGroupId);
  const [hubView, setHubView] = React.useState<HubView>("setup");
  const groupDraftsKey = styleId ? `trial:group-drafts:${styleId}` : "";
  const selectedQuestionsKey = styleId ? `trial:selected-questions:${styleId}` : "";
  const aiDraftsKey = styleId ? `trial:ai-drafts:${styleId}` : "";

  const groupDraftsRef = React.useRef<Map<string, GroupSessionDraft>>(new Map());
  React.useEffect(() => {
    const saved = groupDraftsKey
      ? readDistillLocalDraft<Record<string, GroupSessionDraft>>(groupDraftsKey)
      : undefined;
    groupDraftsRef.current = new Map(saved ? Object.entries(saved) : []);
  }, [groupDraftsKey]);

  const handleGroupDraftChange = React.useCallback(
    (gid: string, next: GroupSessionDraft) => {
      groupDraftsRef.current.set(gid, next);
      if (groupDraftsKey) {
        writeDistillLocalDraft(groupDraftsKey, Object.fromEntries(groupDraftsRef.current.entries()));
      }
    },
    [groupDraftsKey],
  );

  React.useEffect(() => {
    setActiveGroupId(initialGroupId ?? null);
  }, [initialGroupId]);

  // Reset active group & style-scoped transient UI when switching styles.
  const prevStyleIdRef = React.useRef<string | null>(styleId);
  React.useEffect(() => {
    if (prevStyleIdRef.current !== styleId) {
      prevStyleIdRef.current = styleId;
      setSnapshotCandidates([]);
      setPreviewState(null);
      if (!initialGroupId) setActiveGroupId(null);
    }
  }, [initialGroupId, styleId]);

  const libraryQuery = useQuery({
    queryKey: DISTILL_TRIAL_QUERY_KEYS.library(styleId ?? ""),
    queryFn: ({ signal }) => distillTrialApi.getLibrary(styleId!, { signal }),
    enabled: Boolean(styleId),
    retry: false,
  });

  const versionsQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.versions(styleId ?? ""),
    queryFn: ({ signal }) => distillApi.listVersions(styleId!, { signal }),
    enabled: Boolean(styleId),
    retry: false,
    staleTime: 15_000,
  });

  const candidatesQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.candidates(styleId ?? ""),
    queryFn: ({ signal }) => distillApi.listCandidates(styleId!, { signal }),
    enabled: Boolean(styleId),
    retry: false,
    staleTime: 10_000,
  });

  const library = libraryQuery.data ?? null;
  const tasks = library?.tasks ?? [];
  const groups = library?.groups ?? [];
  const samples = library?.samples ?? [];
  const activeSamplesCount = React.useMemo(
    () => samples.filter((item) => !item.deleted).length,
    [samples],
  );
  const versions = versionsQuery.data ?? [];
  const serverCandidates = candidatesQuery.data ?? [];

  const activeCandidates = React.useMemo(
    () => serverCandidates.filter((c) => c.status !== "adopted" && c.status !== "discarded"),
    [serverCandidates],
  );

  // ---- Setup state ----
  const [sourceMode, setSourceMode] = React.useState<StyleSourceMode>(() =>
    initialCandidateId ? "candidate" : initialVersionId ? "version" : "current",
  );
  const [selectedVersionId, setSelectedVersionId] = React.useState<string>(initialVersionId ?? "");
  const [selectedCandidateId, setSelectedCandidateId] = React.useState<string>(
    initialCandidateId ?? "",
  );

  React.useEffect(() => {
    if (initialCandidateId) {
      setSourceMode("candidate");
      setSelectedCandidateId(initialCandidateId);
      setActiveGroupId(null);
      setHubView("setup");
    } else if (initialVersionId) {
      setSourceMode("version");
      setSelectedVersionId(initialVersionId);
      setActiveGroupId(null);
      setHubView("setup");
    }
  }, [initialCandidateId, initialVersionId]);

  React.useEffect(() => {
    if (sourceMode === "version" && !selectedVersionId && versions.length > 0) {
      setSelectedVersionId(versions[0].id);
    }
  }, [selectedVersionId, sourceMode, versions]);

  React.useEffect(() => {
    if (sourceMode === "candidate" && !selectedCandidateId && activeCandidates.length > 0) {
      setSelectedCandidateId(activeCandidates[0].id);
    }
  }, [activeCandidates, selectedCandidateId, sourceMode]);

  const [identityMode, setIdentityMode] = React.useState<IdentityMode>("temp");
  const [identityText, setIdentityText] = React.useState<string>(DEFAULT_TRIAL_IDENTITY);
  const [selectedAssistantId, setSelectedAssistantId] = React.useState<string>(
    () => config?.lastMergeAssistantId ?? assistants[0]?.id ?? "",
  );

  const [modelOverride, setModelOverride] = React.useState<DistillModelSelection | null>(null);
  const [streamChoice, setStreamChoice] = React.useState<StreamChoice>("follow");
  const [selectedQuestions, setSelectedQuestions] = React.useState<DistillTrialTask[]>(() =>
    selectedQuestionsKey
      ? (readDistillLocalDraft<DistillTrialTask[]>(selectedQuestionsKey) ?? [])
      : [],
  );
  // Lifted AI question drafts persisted per style so picking one never wipes the rest.
  const [aiQuestionDrafts, setAiQuestionDrafts] = React.useState<DistillTrialTask[]>(() =>
    aiDraftsKey ? (readDistillLocalDraft<DistillTrialTask[]>(aiDraftsKey) ?? []) : [],
  );

  const [loadedQuestionsKey, setLoadedQuestionsKey] = React.useState(selectedQuestionsKey);
  React.useEffect(() => {
    setLoadedQuestionsKey(selectedQuestionsKey);
    setSelectedQuestions(
      selectedQuestionsKey
        ? (readDistillLocalDraft<DistillTrialTask[]>(selectedQuestionsKey) ?? [])
        : [],
    );
    setAiQuestionDrafts(
      aiDraftsKey ? (readDistillLocalDraft<DistillTrialTask[]>(aiDraftsKey) ?? []) : [],
    );
  }, [aiDraftsKey, selectedQuestionsKey]);

  React.useEffect(() => {
    if (!selectedQuestionsKey || loadedQuestionsKey !== selectedQuestionsKey) return;
    writeDistillLocalDraft(
      selectedQuestionsKey,
      selectedQuestions.length > 0 ? selectedQuestions : undefined,
    );
  }, [loadedQuestionsKey, selectedQuestions, selectedQuestionsKey]);

  React.useEffect(() => {
    if (!aiDraftsKey || loadedQuestionsKey !== selectedQuestionsKey) return;
    writeDistillLocalDraft(
      aiDraftsKey,
      aiQuestionDrafts.length > 0 ? aiQuestionDrafts : undefined,
    );
  }, [aiDraftsKey, aiQuestionDrafts, loadedQuestionsKey, selectedQuestionsKey]);
  const [adhocDialogOpen, setAdhocDialogOpen] = React.useState(false);
  const [editingSelectedIndex, setEditingSelectedIndex] = React.useState<number | null>(null);
  const [aiDialogOpen, setAiDialogOpen] = React.useState(false);

  const [previewState, setPreviewState] = React.useState<{
    operationId: string;
    fingerprint: string;
    preview: DistillTrialPreview;
  } | null>(null);
  const [previewing, setPreviewing] = React.useState(false);
  const [starting, setStarting] = React.useState(false);

  const baseModelSelection = style?.modelConfig ?? config?.defaultModel ?? null;
  const effectiveSetupModel = React.useMemo<DistillModelSelection | null>(() => {
    const base = modelOverride ?? baseModelSelection;
    const streamOverride =
      streamChoice === "on" ? true : streamChoice === "off" ? false : null;
    if (!base && streamOverride == null) return null;
    const merged: DistillModelSelection = {
      ...(base ?? {}),
      ...(base?.providerType === "antigravity_cli" ? {} : { streamOverride }),
    };
    return merged;
  }, [baseModelSelection, modelOverride, streamChoice]);

  const setupSiwcBlocked = isTrialSelectionSiwc(settings, effectiveSetupModel);

  const buildStartPayload = React.useCallback((): Omit<DistillTrialStart, "operationId"> | null => {
    if (!style) return null;
    return {
      styleId: style.id,
      styleRevision: style.revision,
      questions: selectedQuestions.map((q) => ({
        ...q,
        mode: normalizeTrialMode(q.mode),
        prompt: q.prompt.trim(),
      })),
      candidateId: sourceMode === "candidate" ? selectedCandidateId || null : null,
      versionId: sourceMode === "version" ? selectedVersionId || null : null,
      identity: identityMode === "temp" ? identityText : DEFAULT_TRIAL_IDENTITY,
      assistantId: identityMode === "assistant" ? selectedAssistantId || null : null,
      model: effectiveSetupModel,
    };
  }, [
    effectiveSetupModel,
    identityMode,
    identityText,
    selectedAssistantId,
    selectedCandidateId,
    selectedQuestions,
    selectedVersionId,
    sourceMode,
    style,
  ]);

  const setupFingerprint = React.useMemo(
    () => JSON.stringify(buildStartPayload()),
    [buildStartPayload],
  );
  const previewIsFresh = Boolean(previewState && previewState.fingerprint === setupFingerprint);

  const selectedTaskIds = React.useMemo(
    () => new Set(selectedQuestions.map((item) => item.id)),
    [selectedQuestions],
  );

  const handleToggleSelectTask = React.useCallback((task: DistillTrialTask) => {
    setSelectedQuestions((prev) => {
      if (prev.some((item) => item.id === task.id)) {
        return prev.filter((item) => item.id !== task.id);
      }
      return [...prev, { ...task, mode: normalizeTrialMode(task.mode) }];
    });
  }, []);

  const handleAddDraftQuestion = React.useCallback(
    (task: DistillTrialTask) => {
      const normalized = { ...task, mode: normalizeTrialMode(task.mode) };
      setSelectedQuestions((prev) => {
        if (prev.some((item) => item.id === normalized.id)) {
          return prev.filter((item) => item.id !== normalized.id);
        }
        return [...prev, normalized];
      });
      toast.success(t("tasks.selectedBadge"));
    },
    [t],
  );

  const validateSetupQuestions = (): boolean => {
    if (selectedQuestions.length === 0) {
      toast.error(t("setup.noQuestionsError"));
      return false;
    }
    for (const q of selectedQuestions) {
      const err = validateTrialTask(q, t);
      if (err) {
        toast.error(`${q.title || q.prompt.slice(0, 18) || t("common.untitled")}: ${err}`);
        return false;
      }
    }
    if (setupSiwcBlocked) {
      toast.error(t("setup.siwcBlocked"));
      return false;
    }
    return true;
  };

  const handlePreviewStart = async () => {
    if (previewing || !validateSetupQuestions()) return;
    const payload = buildStartPayload();
    if (!payload) return;
    const operationId = createDistillOperationId();
    setPreviewing(true);
    try {
      const preview = await distillTrialApi.previewStart({
        ...payload,
        operationId,
      });
      setPreviewState({ operationId, fingerprint: setupFingerprint, preview });
    } catch (error) {
      toast.error(formatTrialError(error, t, t("common.actionFailed")));
    } finally {
      setPreviewing(false);
    }
  };

  const openGroupSession = React.useCallback(
    (groupId: string, roundId?: string | null, pieceId?: string | null) => {
      setSampleDialog((prev) => (prev.open ? { open: false, title: "", text: "" } : prev));
      setActiveGroupId(groupId);
      onUrlStateChange?.({
        group: groupId,
        round: roundId ?? null,
        piece: pieceId ?? null,
        clearInitialSource: true,
      });
    },
    [onUrlStateChange],
  );

  const handleStartTrial = async () => {
    if (starting || !validateSetupQuestions()) return;
    const payload = buildStartPayload();
    if (!payload) return;
    setStarting(true);
    try {
      // Reuse the EXACT operationId + previewHash when conditions match the latest preview.
      const reusePreview = previewState && previewState.fingerprint === setupFingerprint;
      const operationId = reusePreview ? previewState.operationId : createDistillOperationId();
      const preview = reusePreview ? previewState.preview : payload.assistantId
        ? await distillTrialApi.previewStart({ ...payload, operationId })
        : null;
      if (!reusePreview && preview?.temporarilyEnabled?.length) {
        setPreviewState({ operationId, fingerprint: setupFingerprint, preview });
        return;
      }
      const summary = await distillTrialApi.startTrial({
        ...payload, operationId, previewHash: preview?.previewHash ?? null,
      });
      setPreviewState(null);
      if (styleId) {
        void queryClient.invalidateQueries({
          queryKey: DISTILL_TRIAL_QUERY_KEYS.library(styleId),
        });
      }
      toast.success(t("setup.startedToast"));
      openGroupSession(summary.id);
    } catch (error) {
      toast.error(formatTrialError(error, t, t("common.actionFailed")));
    } finally {
      setStarting(false);
    }
  };

  const initialSummaryStatus = React.useMemo(
    () => groups.find((g) => g.id === activeGroupId)?.status ?? null,
    [activeGroupId, groups],
  );

  const handleCopyGroupConditions = React.useCallback(
    (sourceGroup: DistillTrialGroup) => {
      setSelectedQuestions(
        sourceGroup.questions.map((q) => ({ ...q, mode: normalizeTrialMode(q.mode) })),
      );
      setModelOverride(sourceGroup.model ?? null);
      setSourceMode("current");
      setActiveGroupId(null);
      setHubView("setup");
      onUrlStateChange?.({ group: null, round: null, piece: null });
      toast.success(t("groups.copiedConditionsToast"));
    },
    [onUrlStateChange, t],
  );

  // ---- Save Reading Sample Dialog ----
  const [sampleDialog, setSampleDialog] = React.useState<{
    open: boolean;
    title: string;
    text: string;
  }>({ open: false, title: "", text: "" });

  // ---- Existing Candidate Panel Integration ----
  const [candidateModalOpen, setCandidateModalOpen] = React.useState(false);
  const [candidateModalInitialId, setCandidateModalInitialId] = React.useState<string | null>(null);
  const [snapshotCandidates, setSnapshotCandidates] = React.useState<DistillCandidate[]>([]);
  const [adoptingRoundId, setAdoptingRoundId] = React.useState<string | null>(null);

  const mergedCandidatesForPanel = React.useMemo(() => {
    const byId = new Map<string, DistillCandidate>();
    for (const c of serverCandidates) byId.set(c.id, c);
    for (const c of snapshotCandidates) byId.set(c.id, c);
    return Array.from(byId.values());
  }, [serverCandidates, snapshotCandidates]);

  const handleRefreshCandidates = React.useCallback(() => {
    if (styleId) {
      void queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.candidates(styleId) });
    }
  }, [queryClient, styleId]);

  const handleOpenCandidatePanel = React.useCallback(
    (candidateId: string | null) => {
      setCandidateModalInitialId(candidateId);
      setCandidateModalOpen(true);
      if (styleId) {
        void queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.candidates(styleId) });
      }
    },
    [queryClient, styleId],
  );

  // Always call POST /trials/{groupId}/rounds/{roundId}/candidate before adopting a round's style.
  const handleAdoptRoundStyle = React.useCallback(
    async (targetGroupId: string, round: DistillTrialRound): Promise<boolean> => {
      if (adoptingRoundId) return false;
      setAdoptingRoundId(round.id);
      try {
        const snapshot = await distillTrialApi.snapshotCandidate(targetGroupId, round.id);
        setSnapshotCandidates((prev) => [
          snapshot,
          ...prev.filter((item) => item.id !== snapshot.id),
        ]);
        setCandidateModalInitialId(snapshot.id);
        setCandidateModalOpen(true);
        if (styleId) {
          void queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.candidates(styleId) });
        }
        return true;
      } catch (error) {
        toast.error(formatTrialError(error, t, t("common.actionFailed"), "adopt"));
        return false;
      } finally {
        setAdoptingRoundId(null);
      }
    },
    [adoptingRoundId, queryClient, styleId, t],
  );

  // Empty unsaved style guard
  if (!style) {
    return (
      <div className="mx-auto max-w-md space-y-3 py-14 text-center">
        <FlaskConical className="mx-auto size-8 text-muted-foreground" />
        <h2 className="text-base font-semibold">{t("emptyStyle.title")}</h2>
        <p className="text-sm text-muted-foreground">{t("emptyStyle.desc")}</p>
        <Button
          type="button"
          size="sm"
          className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
          onClick={onOpenStyleTab}
        >
          <FilePenLine className="size-4" />
          <span>{t("emptyStyle.goStyle")}</span>
        </Button>
      </div>
    );
  }

  const refreshLibrary = () => {
    void queryClient.invalidateQueries({
      queryKey: DISTILL_TRIAL_QUERY_KEYS.library(style.id),
    });
  };

  const nextSampleOrderIndex = samples
    .filter((s) => !s.deleted)
    .reduce((max, item) => Math.max(max, item.orderIndex + 1), 0);

  return (
    <div className="space-y-4 pb-8" data-testid="distill-trial-panel">
      {/* Top bar when browsing hub OR active group */}
      {!activeGroupId ? (
        <>
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border bg-card/70 px-3 py-2">
            <DistillSegmented
              value={hubView}
              onChange={setHubView}
              options={[
                { value: "setup", label: t("nav.newTrial") },
                { value: "groups", label: `${t("nav.groups")} (${groups.length})` },
                { value: "tasks", label: t("nav.tasks") },
                { value: "samples", label: `${t("nav.samples")} (${activeSamplesCount})` },
              ]}
            />
            <Button
              type="button"
              variant="ghost"
              size="xs"
              onClick={refreshLibrary}
              title={t("common.refresh")}
            >
              <RefreshCw
                className={cn("size-3.5", libraryQuery.isFetching && "motion-safe:animate-spin")}
              />
              <span>{t("common.refresh")}</span>
            </Button>
          </div>

          {libraryQuery.isError && (
            <div
              role="alert"
              className="flex flex-wrap items-center gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
            >
              <span>{formatTrialError(libraryQuery.error, t, t("common.loadFailed"))}</span>
              <Button type="button" variant="outline" size="xs" onClick={refreshLibrary}>
                <RefreshCw className="size-3" />
                <span>{t("common.retry")}</span>
              </Button>
            </div>
          )}

          {/* HUB VIEW 1: NEW TRIAL SETUP */}
          {hubView === "setup" && (
            <div className="space-y-4">
              {/* Quick resume recent groups */}
              {groups.length > 0 && (
                <div className="flex flex-wrap items-center gap-1.5 rounded-lg border bg-muted/20 px-3 py-2 text-xs">
                  <span className="font-medium text-muted-foreground">{t("groups.title")}:</span>
                  {groups.slice(0, 5).map((g) => (
                    <button
                      key={g.id}
                      type="button"
                      onClick={() => openGroupSession(g.id)}
                      className="inline-flex items-center gap-1.5 rounded-full border bg-background px-2.5 py-0.5 transition-colors hover:border-primary hover:text-primary"
                    >
                      {isTrialGroupActive(g.status) && (
                        <Loader2 className="size-3 motion-safe:animate-spin text-primary" />
                      )}
                      <span className="max-w-44 truncate">{g.title || t("common.untitled")}</span>
                      <span className="text-[10px] text-muted-foreground">
                        {t(`status.group.${(g.status ?? "").toLowerCase()}`, {
                          defaultValue: g.status,
                        })}
                      </span>
                    </button>
                  ))}
                  {groups.length > 5 && (
                    <Button
                      type="button"
                      variant="ghost"
                      size="xs"
                      onClick={() => setHubView("groups")}
                    >
                      +{groups.length - 5}
                    </Button>
                  )}
                </div>
              )}

              {/* Conditions Card */}
              <section className="space-y-3 rounded-xl border bg-card p-3.5 sm:p-4">
                <div>
                  <h2 className="flex items-center gap-1.5 text-sm font-semibold">
                    <FlaskConical className="size-4 text-primary" />
                    <span>{t("setup.title")}</span>
                  </h2>
                  <p className="mt-0.5 text-xs text-muted-foreground">{t("setup.subtitle")}</p>
                </div>

                {/* Style version / candidate source */}
                <div className="grid gap-3 md:grid-cols-2">
                  <div className="space-y-2">
                    <SettingsField label={t("setup.styleSource")}>
                      <DistillSegmented
                        value={sourceMode}
                        onChange={setSourceMode}
                        options={[
                          {
                            value: "current",
                            label: t("setup.sourceCurrent", { rev: style.revision }),
                          },
                          { value: "version", label: t("setup.sourceVersion") },
                          { value: "candidate", label: t("setup.sourceCandidate") },
                        ]}
                      />
                    </SettingsField>

                    {sourceMode === "version" &&
                      (versionsQuery.isError ? (
                        <div
                          role="alert"
                          className="flex items-center justify-between gap-2 rounded-md border border-destructive/40 bg-destructive/5 px-2.5 py-1.5 text-xs text-destructive"
                        >
                          <span>{formatTrialError(versionsQuery.error, t, t("common.loadFailed"))}</span>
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
                      ) : (
                        <select
                          value={selectedVersionId}
                          aria-label={t("setup.pickVersion")}
                          onChange={(event) => setSelectedVersionId(event.target.value)}
                          className="h-9 w-full rounded-md border bg-background px-2.5 text-sm"
                        >
                          {versions.length === 0 ? (
                            <option value="">{t("setup.noVersions")}</option>
                          ) : (
                            versions.map((v) => (
                              <option key={v.id} value={v.id}>
                                v{v.versionNumber} · {v.name || v.kind}
                                {v.isFinalized ? ` (${tDistill("version.finalizedBadge")})` : ""}
                              </option>
                            ))
                          )}
                        </select>
                      ))}

                    {sourceMode === "candidate" &&
                      (candidatesQuery.isError ? (
                        <div
                          role="alert"
                          className="flex items-center justify-between gap-2 rounded-md border border-destructive/40 bg-destructive/5 px-2.5 py-1.5 text-xs text-destructive"
                        >
                          <span>
                            {formatTrialError(candidatesQuery.error, t, t("common.loadFailed"))}
                          </span>
                          <Button
                            type="button"
                            variant="outline"
                            size="xs"
                            onClick={() => void candidatesQuery.refetch()}
                          >
                            <RefreshCw className="size-3" />
                            <span>{t("common.retry")}</span>
                          </Button>
                        </div>
                      ) : (
                        <select
                          value={selectedCandidateId}
                          aria-label={t("setup.pickCandidate")}
                          onChange={(event) => setSelectedCandidateId(event.target.value)}
                          className="h-9 w-full rounded-md border bg-background px-2.5 text-sm"
                        >
                          {activeCandidates.length === 0 ? (
                            <option value="">{t("setup.noCandidates")}</option>
                          ) : (
                            activeCandidates.map((c) => (
                              <option key={c.id} value={c.id}>
                                #{c.attempt} · {c.status} ({c.items.length})
                              </option>
                            ))
                          )}
                        </select>
                      ))}
                  </div>

                  {/* Model & streaming */}
                  <div className="space-y-2">
                    <ModelField
                      label={t("setup.modelLabel")}
                      choice={trialModelSelectionToChoice(modelOverride)}
                      inherited={trialModelSelectionToChoice(baseModelSelection)}
                      onChange={(choice) =>
                        setModelOverride(buildTrialModelSelection(settings, choice))
                      }
                    />
                    {effectiveSetupModel?.providerType !== "antigravity_cli" && (
                      <div className="flex flex-wrap items-center gap-2 text-xs">
                        <span className="text-muted-foreground">{t("setup.streamLabel")}:</span>
                        <DistillSegmented
                          value={streamChoice}
                          onChange={setStreamChoice}
                          options={[
                            { value: "follow", label: t("setup.streamFollow") },
                            { value: "on", label: t("setup.streamOn") },
                            { value: "off", label: t("setup.streamOff") },
                          ]}
                        />
                      </div>
                    )}
                    {setupSiwcBlocked && (
                      <p role="alert" className="text-xs text-destructive">
                        {t("setup.siwcBlocked")}
                      </p>
                    )}
                  </div>
                </div>

                {/* Writing identity */}
                <div className="space-y-2 border-t pt-3">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <DistillSegmented
                      value={identityMode}
                      onChange={setIdentityMode}
                      options={[
                        { value: "temp", label: t("setup.identityTemp") },
                        { value: "assistant", label: t("setup.identityAssistant") },
                      ]}
                    />
                    {identityMode === "temp" && identityText !== DEFAULT_TRIAL_IDENTITY && (
                      <Button
                        type="button"
                        variant="ghost"
                        size="xs"
                        onClick={() => setIdentityText(DEFAULT_TRIAL_IDENTITY)}
                      >
                        {t("setup.resetIdentity")}
                      </Button>
                    )}
                  </div>

                  {identityMode === "temp" ? (
                    <Textarea
                      rows={2}
                      value={identityText}
                      onChange={(event) => setIdentityText(event.target.value)}
                      placeholder={t("setup.identityPlaceholder")}
                      className="text-xs leading-relaxed"
                    />
                  ) : (
                    <div className="space-y-1">
                      <select
                        value={selectedAssistantId}
                        aria-label={t("setup.pickAssistant")}
                        onChange={(event) => setSelectedAssistantId(event.target.value)}
                        className="h-9 w-full rounded-md border bg-background px-2.5 text-sm"
                      >
                        {assistants.map((assistant) => (
                          <option key={assistant.id} value={assistant.id}>
                            {assistant.name || assistant.id}
                          </option>
                        ))}
                      </select>
                      <p className="text-[11px] text-muted-foreground">
                        {t("setup.assistantHint")}
                      </p>
                    </div>
                  )}
                </div>
              </section>

              {/* Selected questions tray (persists across library switches & filters) */}
              <section className="space-y-2.5 rounded-xl border bg-card p-3.5 sm:p-4">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div>
                    <h3 className="flex items-center gap-1.5 text-sm font-semibold">
                      <ListChecks className="size-4 text-primary" />
                      <span>{t("setup.selectedTitle", { count: selectedQuestions.length })}</span>
                    </h3>
                    <p className="text-xs text-muted-foreground">{t("setup.selectedHint")}</p>
                  </div>
                  <div className="flex flex-wrap items-center gap-1.5">
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      onClick={() => setAiDialogOpen(true)}
                    >
                      <Sparkles className="size-3.5 text-primary" />
                      <span>{t("setup.openAiGenerate")}</span>
                    </Button>
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      onClick={() => {
                        setEditingSelectedIndex(null);
                        setAdhocDialogOpen(true);
                      }}
                    >
                      <Plus className="size-3.5" />
                      <span>{t("setup.addAdhoc")}</span>
                    </Button>
                    {selectedQuestions.length > 0 && (
                      <Button
                        type="button"
                        variant="ghost"
                        size="xs"
                        onClick={() => setSelectedQuestions([])}
                      >
                        {t("setup.clearSelected")}
                      </Button>
                    )}
                  </div>
                </div>

                {selectedQuestions.length === 0 ? (
                  <p className="rounded-lg border border-dashed px-3 py-5 text-center text-xs text-muted-foreground">
                    {t("setup.selectedEmpty")}
                  </p>
                ) : (
                  <ul className="space-y-1.5">
                    {selectedQuestions.map((q, idx) => (
                      <li
                        key={`${q.id}-${idx}`}
                        className="flex flex-wrap items-start justify-between gap-2 rounded-lg border bg-muted/20 px-3 py-2 text-xs"
                      >
                        <div className="min-w-0 flex-1 space-y-0.5">
                          <div className="flex flex-wrap items-center gap-1.5">
                            <span className="font-semibold text-foreground">
                              {idx + 1}. {q.title || q.prompt.slice(0, 32)}
                            </span>
                            <Badge variant="outline" className="text-[10px]">
                              {t(`mode.${normalizeTrialMode(q.mode)}`)}
                            </Badge>
                          </div>
                          <p className="line-clamp-2 text-muted-foreground">{q.prompt}</p>
                        </div>

                        <div className="flex shrink-0 items-center gap-0.5">
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-xs"
                            disabled={idx === 0}
                            aria-label={t("setup.moveUp")}
                            onClick={() =>
                              setSelectedQuestions((prev) => {
                                const next = prev.slice();
                                [next[idx - 1], next[idx]] = [next[idx], next[idx - 1]];
                                return next;
                              })
                            }
                          >
                            <ArrowUp className="size-3.5" />
                          </Button>
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-xs"
                            disabled={idx >= selectedQuestions.length - 1}
                            aria-label={t("setup.moveDown")}
                            onClick={() =>
                              setSelectedQuestions((prev) => {
                                const next = prev.slice();
                                [next[idx + 1], next[idx]] = [next[idx], next[idx + 1]];
                                return next;
                              })
                            }
                          >
                            <ArrowDown className="size-3.5" />
                          </Button>
                          <Button
                            type="button"
                            variant="ghost"
                            size="xs"
                            onClick={() => {
                              setEditingSelectedIndex(idx);
                              setAdhocDialogOpen(true);
                            }}
                          >
                            <Pencil className="size-3" />
                            <span>{t("setup.editOnce")}</span>
                          </Button>
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-xs"
                            className="text-destructive hover:text-destructive"
                            aria-label={t("setup.removeSelected")}
                            onClick={() =>
                              setSelectedQuestions((prev) => prev.filter((_, i) => i !== idx))
                            }
                          >
                            <Trash2 className="size-3.5" />
                          </Button>
                        </div>
                      </li>
                    ))}
                  </ul>
                )}

                {/* Preview & Start action row */}
                <div className="flex flex-wrap items-center justify-end gap-2 border-t pt-3">
                  <BlockedActionButton
                    type="button"
                    variant="outline"
                    size="sm"
                    busy={previewing || starting}
                    blockedReason={
                      selectedQuestions.length === 0
                        ? t("setup.noQuestionsError")
                        : setupSiwcBlocked
                          ? t("setup.siwcBlocked")
                          : null
                    }
                    onClick={() => void handlePreviewStart()}
                  >
                    {previewing ? (
                      <Loader2 className="size-4 motion-safe:animate-spin" />
                    ) : (
                      <Eye className="size-4" />
                    )}
                    <span>{previewing ? t("setup.previewing") : t("setup.previewBtn")}</span>
                  </BlockedActionButton>
                  <BlockedActionButton
                    type="button"
                    size="sm"
                    busy={starting}
                    blockedReason={
                      selectedQuestions.length === 0
                        ? t("setup.noQuestionsError")
                        : setupSiwcBlocked
                          ? t("setup.siwcBlocked")
                          : null
                    }
                    onClick={() => void handleStartTrial()}
                  >
                    {starting ? (
                      <Loader2 className="size-4 motion-safe:animate-spin" />
                    ) : (
                      <Play className="size-4" />
                    )}
                    <span>
                      {starting
                        ? t("setup.starting")
                        : t("setup.startBtn", { count: selectedQuestions.length })}
                    </span>
                  </BlockedActionButton>
                </div>

                {/* Actual assembled request preview */}
                {previewState && (
                  <div
                    data-testid="trial-start-preview"
                    className="space-y-2.5 rounded-lg border bg-muted/20 p-3 text-xs"
                  >
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <span className="font-semibold">{t("setup.previewTitle")}</span>
                      <span className="text-muted-foreground">
                        {t("setup.previewModel", {
                          model: describeTrialModel(
                            previewState.preview.model,
                            settings,
                            t("setup.modelFollow"),
                          ),
                        })}
                      </span>
                    </div>

                    {Boolean(previewState.preview.temporarilyEnabled?.length) && (
                      <p>{t("setup.temporaryEntries", { names: previewState.preview.temporarilyEnabled?.join(", ") })}</p>
                    )}
                    {!previewIsFresh && (
                      <p className="rounded border border-amber-500/40 bg-amber-500/10 px-2.5 py-1.5 text-amber-800 dark:text-amber-200">
                        {t("setup.previewStale")}
                      </p>
                    )}

                    {previewState.preview.inputs.length === 0 ? (
                      <p className="text-muted-foreground">{t("setup.previewEmpty")}</p>
                    ) : (
                      <div className="space-y-2">
                        {previewState.preview.inputs.map((input, idx) => {
                          const matchedQ = selectedQuestions.find(
                            (q) => q.id === input.questionId,
                          );
                          const hasMessages =
                            Array.isArray(input.messages) && input.messages.length > 0;
                          return (
                            <details
                              key={`${input.questionId}-${idx}`}
                              open={idx === 0}
                              className="rounded-md border bg-background p-2.5"
                            >
                              <summary className="cursor-pointer font-medium">
                                {idx + 1}.{" "}
                                {matchedQ?.title ||
                                  matchedQ?.prompt.slice(0, 32) ||
                                  input.questionId}
                              </summary>
                              <div className="mt-2 space-y-2">
                                {hasMessages ? (
                                  input.messages!.map((msg, msgIdx) => (
                                    <div
                                      key={msgIdx}
                                      className="space-y-1 rounded border bg-muted/20 p-2"
                                    >
                                      <div className="flex items-center justify-between gap-2">
                                        <Badge variant="outline" className="text-[10px] uppercase">
                                          {msg.role}
                                        </Badge>
                                        <Button
                                          type="button"
                                          variant="ghost"
                                          size="icon-xs"
                                          onClick={() =>
                                            void copyTextToClipboard(msg.text).then(() =>
                                              toast.success(t("common.copied")),
                                            )
                                          }
                                        >
                                          <Copy className="size-3" />
                                        </Button>
                                      </div>
                                      <pre className="max-h-52 overflow-auto whitespace-pre-wrap break-words font-sans text-xs leading-relaxed">
                                        {msg.text}
                                      </pre>
                                    </div>
                                  ))
                                ) : (
                                  <>
                                    {input.system && (
                                      <div className="space-y-1 rounded border bg-muted/20 p-2">
                                        <div className="font-medium text-muted-foreground">
                                          {t("setup.previewSystem")}
                                        </div>
                                        <pre className="max-h-52 overflow-auto whitespace-pre-wrap break-words font-sans text-xs leading-relaxed">
                                          {input.system}
                                        </pre>
                                      </div>
                                    )}
                                    {input.user && (
                                      <div className="space-y-1 rounded border bg-muted/20 p-2">
                                        <div className="font-medium text-muted-foreground">
                                          {t("setup.previewUser")}
                                        </div>
                                        <pre className="max-h-52 overflow-auto whitespace-pre-wrap break-words font-sans text-xs leading-relaxed">
                                          {input.user}
                                        </pre>
                                      </div>
                                    )}
                                  </>
                                )}
                              </div>
                            </details>
                          );
                        })}
                      </div>
                    )}
                  </div>
                )}
              </section>

              {/* Embedded task library for picking questions */}
              <section className="rounded-xl border bg-card p-3.5 sm:p-4">
                <TrialTaskLibrary
                  styleId={style.id}
                  tasks={tasks}
                  loading={libraryQuery.isLoading}
                  error={libraryQuery.isError ? libraryQuery.error : null}
                  onRetry={refreshLibrary}
                  aiDrafts={aiQuestionDrafts}
                  onAiDraftsChange={setAiQuestionDrafts}
                  selectedTaskIds={selectedTaskIds}
                  defaultModel={effectiveSetupModel}
                  onToggleSelectTask={handleToggleSelectTask}
                  onUseGeneratedDraft={handleAddDraftQuestion}
                  onTasksChanged={refreshLibrary}
                />
              </section>
            </div>
          )}

          {/* HUB VIEW 2: TRIAL GROUPS LIST */}
          {hubView === "groups" && (
            <section className="space-y-2.5">
              {libraryQuery.isLoading && groups.length === 0 ? (
                <p role="status" className="flex items-center justify-center gap-2 py-8 text-sm text-muted-foreground">
                  <Loader2 className="size-4 motion-safe:animate-spin" />
                  <span>{t("common.loading")}</span>
                </p>
              ) : libraryQuery.isError && groups.length === 0 ? null : groups.length === 0 ? (
                <div className="rounded-lg border border-dashed px-4 py-10 text-center text-sm text-muted-foreground">
                  {t("groups.empty")}
                </div>
              ) : (
                <ul className="space-y-2">
                  {groups.map((summary) => {
                    const st = (summary.status ?? "").toLowerCase();
                    return (
                      <li
                        key={summary.id}
                        className="flex flex-wrap items-center justify-between gap-2 rounded-lg border bg-card p-3"
                      >
                        <div className="min-w-0 flex-1 space-y-1">
                          <div className="flex flex-wrap items-center gap-1.5">
                            <span className="truncate text-sm font-semibold">
                              {summary.title || t("common.untitled")}
                            </span>
                            <Badge
                              variant={
                                st === "review"
                                  ? "default"
                                  : st === "failed" || st === "unconfirmed"
                                    ? "destructive"
                                    : "secondary"
                              }
                              className="text-[11px]"
                            >
                              {isTrialGroupActive(st) && (
                                <Loader2 className="mr-1 size-3 motion-safe:animate-spin" />
                              )}
                              {t(`status.group.${st}`, { defaultValue: summary.status })}
                            </Badge>
                          </div>
                          <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
                            {summary.updatedAt > 0 && (
                              <span>
                                {t("groups.updatedAt", {
                                  time: formatEpochMillis(summary.updatedAt, i18n.language),
                                })}
                              </span>
                            )}
                            {summary.errorCode && (
                              <span className="text-destructive">
                                {formatTrialErrorCode(
                                  summary.errorCode,
                                  t,
                                  summary.errorCode.trim().toLowerCase() === "trial_no_changes"
                                    ? "adjust"
                                    : "generic",
                                ) ?? t("common.actionFailed")}
                              </span>
                            )}
                          </div>
                        </div>

                        <Button
                          type="button"
                          variant="secondary"
                          size="xs"
                          className={TOUCH_BTN_CLASS}
                          onClick={() => openGroupSession(summary.id)}
                        >
                          <span>{t("groups.open")}</span>
                        </Button>
                      </li>
                    );
                  })}
                </ul>
              )}
            </section>
          )}

          {/* HUB VIEW 3: STANDALONE TASK LIBRARY */}
          {hubView === "tasks" && (
            <section className="rounded-xl border bg-card p-3.5 sm:p-4">
              <TrialTaskLibrary
                styleId={style.id}
                tasks={tasks}
                loading={libraryQuery.isLoading}
                error={libraryQuery.isError ? libraryQuery.error : null}
                onRetry={refreshLibrary}
                aiDrafts={aiQuestionDrafts}
                onAiDraftsChange={setAiQuestionDrafts}
                selectedTaskIds={selectedTaskIds}
                defaultModel={effectiveSetupModel}
                onToggleSelectTask={handleToggleSelectTask}
                onUseGeneratedDraft={handleAddDraftQuestion}
                onTasksChanged={refreshLibrary}
              />
            </section>
          )}

          {/* HUB VIEW 4: READING SAMPLES */}
          {hubView === "samples" && (
            <section className="rounded-xl border bg-card p-3.5 sm:p-4">
              <TrialSamplesPanel
                styleId={style.id}
                samples={samples}
                loading={libraryQuery.isLoading}
                error={libraryQuery.isError ? libraryQuery.error : null}
                onRetry={refreshLibrary}
                onSamplesChanged={refreshLibrary}
              />
            </section>
          )}
        </>
      ) : (
        /* ACTIVE GROUP SESSION VIEW (keyed by activeGroupId to strictly isolate group state) */
        <TrialGroupSession
          key={activeGroupId}
          groupId={activeGroupId}
          style={style}
          initialRoundId={initialGroupId === activeGroupId ? initialRoundId : null}
          initialPieceId={initialGroupId === activeGroupId ? initialPieceId : null}
          initialSummaryStatus={initialSummaryStatus}
          activeSamplesCount={activeSamplesCount}
          mergedCandidatesForPanel={mergedCandidatesForPanel}
          candidatesLoading={candidatesQuery.isLoading}
          candidatesFetching={candidatesQuery.isFetching}
          adoptingRoundId={adoptingRoundId}
          savedDraft={groupDraftsRef.current.get(activeGroupId) ?? null}
          onDraftChange={handleGroupDraftChange}
          onUrlStateChange={onUrlStateChange}
          onBackToHub={() => {
            setActiveGroupId(null);
            onUrlStateChange?.({ group: null, round: null, piece: null });
          }}
          onOpenSamples={() => {
            setActiveGroupId(null);
            setHubView("samples");
            onUrlStateChange?.({ group: null, round: null, piece: null });
          }}
          onCopyGroupConditions={handleCopyGroupConditions}
          onOpenCandidatePanel={handleOpenCandidatePanel}
          onRefreshCandidates={handleRefreshCandidates}
          onAdoptRoundStyle={handleAdoptRoundStyle}
          onSaveAsSample={(title, text) => setSampleDialog({ open: true, title, text })}
        />
      )}

      {/* Ephemeral / ad-hoc question dialog */}
      <TrialTaskFormDialog
        open={adhocDialogOpen}
        styleId={style.id}
        initialTask={
          editingSelectedIndex !== null ? (selectedQuestions[editingSelectedIndex] ?? null) : null
        }
        ephemeralOnly
        onOpenChange={(open) => {
          setAdhocDialogOpen(open);
          if (!open) setEditingSelectedIndex(null);
        }}
        onSubmitTask={(task) => {
          if (editingSelectedIndex !== null) {
            setSelectedQuestions((prev) =>
              prev.map((item, idx) => (idx === editingSelectedIndex ? task : item)),
            );
          } else {
            setSelectedQuestions((prev) => [...prev, task]);
          }
        }}
      />

      {/* AI question generator dialog from setup bar */}
      <TrialAiQuestionDialog
        open={aiDialogOpen}
        styleId={style.id}
        defaultModel={effectiveSetupModel}
        drafts={aiQuestionDrafts}
        onDraftsChange={setAiQuestionDrafts}
        selectedTaskIds={selectedTaskIds}
        onOpenChange={setAiDialogOpen}
        onUseDraft={handleAddDraftQuestion}
        onSavedToLibrary={refreshLibrary}
      />

      {/* Quick save reading sample dialog */}
      <TrialSaveSampleDialog
        open={sampleDialog.open}
        styleId={style.id}
        initialTitle={sampleDialog.title}
        initialText={sampleDialog.text}
        nextOrderIndex={nextSampleOrderIndex}
        hasExistingDefault={samples.some((s) => !s.deleted && s.isDefault)}
        onOpenChange={(open) => setSampleDialog((prev) => ({ ...prev, open }))}
        onSaved={refreshLibrary}
      />

      {/* Existing Candidate Panel for review/adoption */}
      {mergedCandidatesForPanel.length > 0 && (
        <DistillCandidatePanel
          open={candidateModalOpen}
          style={style}
          candidates={mergedCandidatesForPanel}
          initialCandidateId={candidateModalInitialId}
          currentBlocks={style.blocks}
          baseVersionBlocks={null}
          onOpenChange={setCandidateModalOpen}
          onBeforeMutate={async () => {
            const latest = await distillApi.getStyle(style.id);
            return {
              status: "confirmed",
              style: latest,
              confirmedEditSeq: 0,
              confirmedBlocks: latest.blocks,
            };
          }}
          onStyleUpdated={(updated) => {
            onStyleUpdated(updated);
            void queryClient.invalidateQueries({
              queryKey: DISTILL_QUERY_KEYS.versions(updated.id),
            });
            return true;
          }}
          onStyleCreated={onStyleCreated}
          onPartialConflict={() => {
            void onRefreshStyle();
          }}
          onRevisionConflict={async () => {
            await onRefreshStyle();
          }}
          onCandidateChanged={() => {
            void queryClient.invalidateQueries({
              queryKey: DISTILL_QUERY_KEYS.candidates(style.id),
            });
          }}
          onCandidateDiscarded={(discardedId) => {
            setSnapshotCandidates((prev) => prev.filter((item) => item.id !== discardedId));
            void queryClient.invalidateQueries({
              queryKey: DISTILL_QUERY_KEYS.candidates(style.id),
            });
            void onRefreshStyle();
          }}
          onReExtractBlock={() => {
            setCandidateModalOpen(false);
            onOpenStyleTab();
          }}
        />
      )}
    </div>
  );
}

export default DistillTrialPanel;
