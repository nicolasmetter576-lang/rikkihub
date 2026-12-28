import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import {
  ArrowRight,
  ChevronRight,
  ChevronUp,
  RotateCcw,
  Save,
  Trash2,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Input } from "~/components/ui/input";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import { cn } from "~/lib/utils";
import { useSettingsStore } from "~/stores";
import type { QuickMessage } from "@overlay/types/settings";
import { distillApi } from "@overlay/lib/distill";
import { createId } from "@overlay/lib/id";
import { distillTrialApi, type DistillTrialTask } from "@overlay/lib/distill-trial";
import type { DistillStyleSummary, DistillTemplate } from "@overlay/lib/distill-types";
import type {
  ForgeChoice,
  ForgeDraft,
  ForgeEvidence,
  ForgeItem,
  ForgePiece,
  ForgeStep,
  ForgeWorkBindings,
} from "@overlay/lib/distill-session";
import { assessForgeStep } from "@overlay/lib/distill-session";
import { SourceMaterialsPanel } from "./forge-work-materials";
import { ResultEditorPanel } from "./forge-work-results";
import {
  DetailMapView,
  EvidenceListView,
  findActiveAnalysisStep,
  findActiveResultStep,
  findLatestAttemptStep,
  findResultSteps,
  getLatestAttemptsByUnit,
  makeForgeChoice,
  makeForgeSource,
  makeForgeSpan,
  resolveBlockNameById,
  SectionHeader,
  SegmentSwitch,
  selectResultStepInWork,
  snapUtf16Offset,
  StepPayloadNotice,
  StepRoundBar,
  translatePieceTrait,
  tWork,
  useMissingTarget,
  type OnForgeCommand,
} from "./forge-work-shared";

interface SharedMethodProps {
  draft: ForgeDraft;
  styles: readonly DistillStyleSummary[];
  steps: readonly ForgeStep[];
  busy: boolean;
  zh: boolean;
  onChange: (next: ForgeDraft) => void;
  onCommand: OnForgeCommand;
  onExtract: () => void;
  onFreeBlend: () => void;
  onTrial: (styleId: string) => void;
  ui: ForgeWorkBindings;
}

const DEFAULT_NOTE_PRESET_KEYS = ["ok", "no", "more", "plain"] as const;
const FEEDBACK_PARAGRAPH_CHUNK = 60;

// ============================================================================
// 1. HEART (心炼)
// ============================================================================

const HEART_STARTERS_ZH = [
  { label: "热闹的孤独", text: "很热闹的孤独。人人都真心待他好，偏偏他已经成了客人。" },
  { label: "克制的想念", text: "克制的想念，从头到尾不提那个人的名字。" },
  { label: "笑完才难过", text: "先让人笑，笑完才觉得难过。" },
] as const;

const HEART_STARTERS_EN = [
  {
    label: "Crowded loneliness",
    text: "A lively kind of loneliness. Everyone genuinely cares for him, yet he already feels like a guest.",
  },
  {
    label: "Quiet longing",
    text: "Restrained longing that never once names the person.",
  },
  {
    label: "Laugh then ache",
    text: "Makes you laugh first, and only afterward makes you sad.",
  },
] as const;

const HEART_DIR_CHIPS_ZH = ["更克制", "更轻快", "更有画面", "更口语"] as const;
const HEART_DIR_CHIPS_EN = ["More restrained", "Lighter", "More visual", "More spoken"] as const;

export function HeartWorkspace({
  draft,
  styles,
  steps,
  busy,
  zh,
  onChange,
  onCommand,
  onTrial,
  ui,
}: SharedMethodProps) {
  const exploreSteps = React.useMemo(
    () => getLatestAttemptsByUnit(steps, ["explore"]),
    [steps],
  );
  const resultSteps = React.useMemo(() => findResultSteps(steps), [steps]);
  const latestExploreAttempt = React.useMemo(
    () => findLatestAttemptStep(steps, ["explore"]),
    [steps],
  );
  const latestComposeAttempt = React.useMemo(
    () => findLatestAttemptStep(steps, ["compose"]),
    [steps],
  );

  const inputWork = ui.workFor(null);
  const [selectedExploreId, setSelectedExploreId] = React.useState<string | null>(null);
  const [inputsExpanded, setInputsExpanded] = React.useState(false);
  const [showKeptTray, setShowKeptTray] = React.useState(false);
  const [openNoteKeys, setOpenNoteKeys] = React.useState<Set<string>>(() => new Set());
  const [customDirOpen, setCustomDirOpen] = React.useState(false);

  const intentRef = React.useRef<HTMLTextAreaElement | null>(null);
  const intentHighlighted = useMissingTarget(ui, "intent", intentRef, () => {
    setInputsExpanded(true);
  });

  const templatesQuery = useQuery({
    queryKey: ["distill", "forge-templates"],
    queryFn: ({ signal }) => distillApi.listTemplates({ signal }),
    retry: false,
    staleTime: 60_000,
  });
  const templates: DistillTemplate[] = templatesQuery.data ?? [];

  const activeExploreStep = React.useMemo(() => {
    if (exploreSteps.length === 0) return null;
    if (selectedExploreId) {
      const found = exploreSteps.find((s) => s.id === selectedExploreId);
      if (found) return found;
    }
    return exploreSteps[exploreSteps.length - 1];
  }, [exploreSteps, selectedExploreId]);

  const activeResultStep = React.useMemo(
    () => findActiveResultStep(steps, draft, inputWork.selectedStepId),
    [draft, inputWork.selectedStepId, steps],
  );

  const pieceIndex = React.useMemo(() => {
    const map = new Map<string, { roundIndex: number; step: ForgeStep; piece: ForgePiece }>();
    exploreSteps.forEach((step, roundIdx) => {
      for (const piece of step.output?.pieces ?? []) {
        map.set(`${step.id}::${piece.id}`, { roundIndex: roundIdx, step, piece });
      }
    });
    return map;
  }, [exploreSteps]);

  const findChoice = (stepId: string, pieceId: string): ForgeChoice | undefined =>
    draft.choices.find((c) => (c.stepId ?? "") === stepId && c.id === pieceId);

  // Preserve non-empty comment as choice="" when un-liking or un-discarding!
  const togglePieceChoice = (stepId: string, pieceId: string, target: "like" | "discard") => {
    const existing = findChoice(stepId, pieceId);
    const others = draft.choices.filter(
      (c) => !((c.stepId ?? "") === stepId && c.id === pieceId),
    );
    const comment = existing?.comment ?? "";
    if (existing?.choice === target) {
      if (comment.trim()) {
        onChange({
          ...draft,
          choices: [...others, makeForgeChoice({ id: pieceId, stepId, choice: "", comment })],
        });
      } else {
        onChange({ ...draft, choices: others });
      }
      return;
    }
    onChange({
      ...draft,
      choices: [...others, makeForgeChoice({ id: pieceId, stepId, choice: target, comment })],
    });
  };

  const removeKeptChoice = (stepId: string, pieceId: string) => {
    const existing = findChoice(stepId, pieceId);
    const others = draft.choices.filter(
      (c) => !((c.stepId ?? "") === stepId && c.id === pieceId),
    );
    if (existing?.comment?.trim()) {
      onChange({
        ...draft,
        choices: [
          ...others,
          makeForgeChoice({ id: pieceId, stepId, choice: "", comment: existing.comment }),
        ],
      });
    } else {
      onChange({ ...draft, choices: others });
    }
  };

  const updatePieceComment = (stepId: string, pieceId: string, comment: string) => {
    const existing = findChoice(stepId, pieceId);
    const others = draft.choices.filter(
      (c) => !((c.stepId ?? "") === stepId && c.id === pieceId),
    );
    const currentChoice = existing?.choice ?? "";
    if (!currentChoice && !comment.trim()) {
      onChange({ ...draft, choices: others });
      return;
    }
    onChange({
      ...draft,
      choices: [
        ...others,
        makeForgeChoice({
          id: pieceId,
          stepId,
          choice: currentChoice || "like",
          comment,
        }),
      ],
    });
  };

  // Count distinct (stepId, id) across ALL rounds in draft.choices (not only loaded rounds).
  const distinctLikedChoices = React.useMemo(() => {
    const seen = new Set<string>();
    const list: ForgeChoice[] = [];
    for (const ch of draft.choices) {
      if (ch.choice !== "like") continue;
      const key = `${ch.stepId ?? ""}::${ch.id}`;
      if (seen.has(key)) continue;
      seen.add(key);
      list.push(ch);
    }
    return list;
  }, [draft.choices]);

  const likedRoundCount = React.useMemo(
    () => new Set(distinctLikedChoices.map((c) => c.stepId || "")).size,
    [distinctLikedChoices],
  );

  const starters = zh ? HEART_STARTERS_ZH : HEART_STARTERS_EN;
  const dirChips = zh ? HEART_DIR_CHIPS_ZH : HEART_DIR_CHIPS_EN;

  const activeDirParts = React.useMemo(
    () =>
      (draft.direction ?? "")
        .split(/[，,、]/)
        .map((s) => s.trim())
        .filter(Boolean),
    [draft.direction],
  );

  const toggleDirectionChip = (chip: string) => {
    const exists = activeDirParts.includes(chip);
    const nextParts = exists
      ? activeDirParts.filter((p) => p !== chip)
      : [...activeDirParts, chip];
    onChange({ ...draft, direction: nextParts.join(zh ? "，" : ", ") });
  };

  const showCollapsedInput = Boolean((activeResultStep || exploreSteps.length > 0) && !inputsExpanded);

  const provenanceSlot = (
    <div className="space-y-3 text-xs">
      <div className="space-y-1">
        <div className="font-medium text-muted-foreground">
          {tWork(zh, "heart.provenanceWish")}
        </div>
        <p className="whitespace-pre-wrap break-words font-serif text-[15px] leading-relaxed select-text text-foreground">
          {draft.intent || tWork(zh, "common.noText")}
        </p>
      </div>
      {draft.feedback?.trim() ? (
        <div className="space-y-1">
          <div className="font-medium text-muted-foreground">
            {tWork(zh, "heart.provenancePref")}
          </div>
          <p className="whitespace-pre-wrap break-words select-text text-sm text-foreground">
            {draft.feedback}
          </p>
        </div>
      ) : null}
      {distinctLikedChoices.length > 0 ? (
        <div className="space-y-2">
          <div className="font-medium text-muted-foreground">
            {tWork(zh, "heart.provenanceFromPieces", { count: distinctLikedChoices.length })}
          </div>
          {distinctLikedChoices.map((ch) => {
            const found = pieceIndex.get(`${ch.stepId ?? ""}::${ch.id}`);
            return (
              <div
                key={`${ch.stepId ?? ""}-${ch.id}`}
                className="space-y-1 border-l-[3px] border-l-primary pl-3 py-1"
              >
                <div className="text-[11px] text-muted-foreground">
                  {found
                    ? tWork(zh, "common.roundLabel", { n: found.roundIndex + 1 })
                    : tWork(zh, "heart.unloadedRound")}
                  {found?.piece.trait ? ` · ${translatePieceTrait(found.piece.trait, zh)}` : ""}
                </div>
                {found?.piece.text ? (
                  <p className="whitespace-pre-wrap break-words font-serif text-[15.5px] leading-[26px] select-text text-foreground">
                    {found.piece.text}
                  </p>
                ) : null}
                {ch.comment ? (
                  <p className="text-xs text-primary">
                    {tWork(zh, "heart.myNote")}
                    {ch.comment}
                  </p>
                ) : null}
              </div>
            );
          })}
        </div>
      ) : (
        <p className="text-muted-foreground">{tWork(zh, "heart.provenanceDirect")}</p>
      )}
    </div>
  );

  const inputEditor = (
    <div className="space-y-3">
      <SectionHeader
        title={tWork(zh, "heart.heading")}
        action={
          activeResultStep || exploreSteps.length > 0 ? (
            <button
              type="button"
              onClick={() => setInputsExpanded(false)}
              className="text-xs font-medium text-primary hover:underline"
            >
              {tWork(zh, "common.collapse")}
            </button>
          ) : null
        }
      />

      <Textarea
        ref={intentRef}
        rows={3}
        disabled={busy}
        value={draft.intent ?? ""}
        onChange={(e) => onChange({ ...draft, intent: e.target.value })}
        onFocus={() => ui.onAnchor({ sectionId: "input", blockId: null, offset: 0 })}
        placeholder={tWork(zh, "heart.placeholder")}
        className={cn(
          "bg-muted/50 text-[15px] leading-[22px]",
          intentHighlighted && "ring-2 ring-primary",
        )}
      />

      {!(draft.intent ?? "").trim() ? (
        <div className="flex flex-wrap gap-1.5">
          {starters.map((s) => (
            <button
              key={s.label}
              type="button"
              disabled={busy}
              onClick={() => onChange({ ...draft, intent: s.text })}
              className="inline-flex h-[30px] items-center rounded-lg bg-muted px-2.5 text-[13px] font-medium text-foreground transition-colors hover:bg-primary/15 hover:text-primary disabled:opacity-50"
            >
              {s.label}
            </button>
          ))}
        </div>
      ) : null}

      {/* Compact format row matching app.js */}
      {templates.length > 0 ? (
        <div className="flex min-h-[42px] items-center justify-between gap-2 border-t border-border/80 text-sm">
          <span className="text-foreground">{tWork(zh, "common.formatRowLabel")}</span>
          <select
            aria-label={tWork(zh, "common.formatRowLabel")}
            value={draft.templateId ?? ""}
            disabled={busy}
            onChange={(e) => {
              const next: ForgeDraft = { ...draft };
              if (e.target.value) next.templateId = e.target.value;
              else delete next.templateId;
              onChange(next);
            }}
            className="h-8 max-w-[220px] rounded-md border border-input bg-background px-2 text-xs text-foreground"
          >
            <option value="">{tWork(zh, "common.defaultTemplate")}</option>
            {templates.map((tpl) => (
              <option key={tpl.id} value={tpl.id}>
                {tpl.name}
              </option>
            ))}
          </select>
        </div>
      ) : templatesQuery.isError ? (
        <div className="flex items-center justify-between gap-2 text-xs text-muted-foreground">
          <span>{tWork(zh, "common.loadFailed")}</span>
          <button
            type="button"
            onClick={() => void templatesQuery.refetch()}
            className="font-medium text-primary hover:underline"
          >
            {tWork(zh, "common.retry")}
          </button>
        </div>
      ) : null}

      {(draft.feedback ?? "").trim() || exploreSteps.length > 0 ? (
        <Textarea
          rows={2}
          disabled={busy}
          value={draft.feedback ?? ""}
          onChange={(e) => onChange({ ...draft, feedback: e.target.value })}
          placeholder={tWork(zh, "heart.overallPrefPlaceholder")}
          className="bg-muted/40 text-xs leading-relaxed"
        />
      ) : null}
    </div>
  );

  return (
    <div className="space-y-4">
      {/* Collapsed input summary row when exploring or viewing result */}
      {showCollapsedInput ? (
        <button
          type="button"
          onClick={() => setInputsExpanded(true)}
          className="flex h-10 w-full items-center gap-2 border-b border-border/80 text-left text-[13px] text-muted-foreground"
        >
          <span className="min-w-0 flex-1 truncate">
            {tWork(zh, "heart.summaryPrefix")}
            {draft.intent?.trim() || tWork(zh, "common.noText")}
          </span>
          <span className="shrink-0 font-medium text-primary">{tWork(zh, "common.edit")}</span>
        </button>
      ) : (
        inputEditor
      )}

      {/* Latest compose error/stopped notice if compose failed */}
      {latestComposeAttempt &&
      latestComposeAttempt.id !== activeResultStep?.id &&
      (latestComposeAttempt.status === "failed" ||
        latestComposeAttempt.status === "unconfirmed" ||
        latestComposeAttempt.status === "stopped") ? (
        <StepPayloadNotice step={latestComposeAttempt} dictionary={ui.dictionary} zh={zh} />
      ) : null}

      {/* Result first when a candidate draft exists */}
      {activeResultStep ? (
        <ResultEditorPanel
          method="heart"
          draft={draft}
          styles={styles}
          steps={steps}
          activeStep={activeResultStep}
          resultSteps={resultSteps}
          busy={busy}
          zh={zh}
          reportTabLabel={tWork(zh, "result.tabProvenance")}
          trialTabLabel={tWork(zh, "result.tabTrial")}
          provenanceSlot={provenanceSlot}
          allowOriginalCompare={false}
          onSelectResultStep={(id) => selectResultStepInWork(ui, draft.resultId, id)}
          onChangeDraft={onChange}
          onCommand={onCommand}
          onTrial={onTrial}
          ui={ui}
        />
      ) : null}

      {/* Multi-round exploratory pieces — whole card clickable to keep */}
      {exploreSteps.length > 0 && activeExploreStep ? (
        <div className="space-y-3">
          <SectionHeader
            title={tWork(zh, "heart.pickHeading")}
            hint={tWork(zh, "common.roundLabel", {
              n: exploreSteps.findIndex((s) => s.id === activeExploreStep.id) + 1,
            })}
            action={
              distinctLikedChoices.length > 0 ? (
                <button
                  type="button"
                  onClick={() => setShowKeptTray((v) => !v)}
                  className="text-xs font-medium text-primary hover:underline"
                >
                  {likedRoundCount > 1
                    ? tWork(zh, "heart.keptAcrossRounds", {
                        count: distinctLikedChoices.length,
                        rounds: likedRoundCount,
                      })
                    : tWork(zh, "heart.keptCount", {
                        count: distinctLikedChoices.length,
                      })}
                </button>
              ) : undefined
            }
          />

          <StepRoundBar
            zh={zh}
            steps={exploreSteps}
            activeStepId={activeExploreStep.id}
            onSelect={(id) => setSelectedExploreId(id)}
          />

          {latestExploreAttempt && latestExploreAttempt.id === activeExploreStep.id ? (
            <StepPayloadNotice
              step={latestExploreAttempt}
              dictionary={ui.dictionary}
              zh={zh}
            />
          ) : (
            <StepPayloadNotice step={activeExploreStep} dictionary={ui.dictionary} zh={zh} />
          )}

          {/* Cross-round kept tray */}
          {showKeptTray && distinctLikedChoices.length > 0 ? (
            <div className="space-y-2 rounded-lg bg-primary/[0.06] p-3 text-xs">
              <div className="font-medium text-foreground">
                {tWork(zh, "heart.keptTrayHeading")}
              </div>
              {distinctLikedChoices.map((ch) => {
                const key = `${ch.stepId ?? ""}::${ch.id}`;
                const found = pieceIndex.get(key);
                return (
                  <div
                    key={key}
                    className="flex items-start justify-between gap-2 border-t border-border/60 pt-2 first:border-t-0 first:pt-0"
                  >
                    <div className="min-w-0 flex-1 space-y-0.5">
                      <div className="flex flex-wrap items-center gap-2 text-[11px] text-muted-foreground">
                        <span>
                          {found
                            ? tWork(zh, "common.roundLabel", { n: found.roundIndex + 1 })
                            : tWork(zh, "heart.unloadedRound")}
                        </span>
                        {found?.piece.trait ? (
                          <span>· {translatePieceTrait(found.piece.trait, zh)}</span>
                        ) : null}
                        {found ? (
                          <button
                            type="button"
                            onClick={() => {
                              setSelectedExploreId(found.step.id);
                              setShowKeptTray(false);
                            }}
                            className="font-medium text-primary hover:underline"
                          >
                            {tWork(zh, "heart.jumpToRound")}
                          </button>
                        ) : null}
                      </div>
                      {found?.piece.text ? (
                        <p className="line-clamp-2 font-serif text-sm text-foreground">
                          {found.piece.text}
                        </p>
                      ) : null}
                      {ch.comment ? (
                        <p className="text-[11px] text-primary">
                          {tWork(zh, "heart.myNote")}
                          {ch.comment}
                        </p>
                      ) : null}
                    </div>
                    <button
                      type="button"
                      disabled={busy}
                      onClick={() => removeKeptChoice(ch.stepId ?? "", ch.id)}
                      className="shrink-0 text-xs text-muted-foreground hover:text-destructive"
                    >
                      {tWork(zh, "heart.removeKept")}
                    </button>
                  </div>
                );
              })}
            </div>
          ) : null}

          <div className="space-y-1.5">
            {(activeExploreStep.output?.pieces ?? []).length === 0 ? (
              <div className="py-2 text-xs text-muted-foreground">
                {activeExploreStep.output?.text ? (
                  <p className="whitespace-pre-wrap break-words font-serif text-[15.5px] leading-[26px] select-text text-foreground">
                    {activeExploreStep.output.text}
                  </p>
                ) : (
                  <p>{tWork(zh, "heart.noParsedPieces")}</p>
                )}
              </div>
            ) : (
              (activeExploreStep.output?.pieces ?? []).map((piece) => {
                const ch = findChoice(activeExploreStep.id, piece.id);
                const isLiked = ch?.choice === "like";
                const isDiscarded = ch?.choice === "discard";
                const noteKey = `${activeExploreStep.id}::${piece.id}`;
                const noteOpen = openNoteKeys.has(noteKey) || Boolean(ch?.comment?.trim());
                const trait = translatePieceTrait(piece.trait, zh);

                return (
                  <div
                    key={piece.id}
                    role="button"
                    tabIndex={0}
                    aria-pressed={isLiked}
                    onClick={() => {
                      if (busy) return;
                      const sel = window.getSelection()?.toString();
                      if (sel && sel.length > 0) return;
                      togglePieceChoice(activeExploreStep.id, piece.id, "like");
                    }}
                    onKeyDown={(e) => {
                      if (busy) return;
                      if (e.target !== e.currentTarget) return;
                      if (e.key === "Enter" || e.key === " ") {
                        e.preventDefault();
                        togglePieceChoice(activeExploreStep.id, piece.id, "like");
                      }
                    }}
                    className={cn(
                      "cursor-pointer rounded-r-lg border-l-[3px] px-3 py-3 transition-colors",
                      isLiked
                        ? "border-l-primary bg-primary/[0.08]"
                        : isDiscarded
                          ? "border-l-transparent opacity-55 hover:bg-muted/30"
                          : "border-l-transparent hover:bg-muted/35",
                    )}
                  >
                    {trait ? (
                      <div className="mb-1.5 text-xs leading-[17px] text-muted-foreground">
                        {trait}
                      </div>
                    ) : null}

                    <p className="font-serif text-[16px] leading-[27px] whitespace-pre-wrap break-words select-text text-foreground">
                      {piece.text}
                    </p>

                    <div
                      className="mt-2 flex flex-wrap items-center gap-4 text-[13px] font-medium"
                      onClick={(e) => e.stopPropagation()}
                    >
                      {isLiked ? (
                        <span className="text-primary">{tWork(zh, "heart.keptBadge")}</span>
                      ) : null}
                      <button
                        type="button"
                        disabled={busy}
                        onClick={() => {
                          setOpenNoteKeys((prev) => {
                            const next = new Set(prev);
                            if (next.has(noteKey)) next.delete(noteKey);
                            else next.add(noteKey);
                            return next;
                          });
                        }}
                        className="text-muted-foreground hover:text-foreground disabled:opacity-50"
                      >
                        {tWork(zh, "heart.addNote")}
                      </button>
                      <button
                        type="button"
                        disabled={busy}
                        onClick={() =>
                          togglePieceChoice(activeExploreStep.id, piece.id, "discard")
                        }
                        className={cn(
                          "hover:text-foreground disabled:opacity-50",
                          isDiscarded ? "text-destructive" : "text-muted-foreground",
                        )}
                      >
                        {isDiscarded
                          ? tWork(zh, "heart.discarded")
                          : tWork(zh, "heart.discard")}
                      </button>
                    </div>

                    {noteOpen ? (
                      <div className="mt-2" onClick={(e) => e.stopPropagation()}>
                        <Input
                          value={ch?.comment ?? ""}
                          disabled={busy}
                          onChange={(e) =>
                            updatePieceComment(
                              activeExploreStep.id,
                              piece.id,
                              e.target.value,
                            )
                          }
                          placeholder={tWork(zh, "heart.notePlaceholder")}
                          className="h-8 bg-background text-xs"
                        />
                      </div>
                    ) : null}
                  </div>
                );
              })
            )}
          </div>

          {/* Next-round direction chips matching app.js */}
          <div className="space-y-2 pt-1">
            <SectionHeader title={tWork(zh, "heart.nextDirHeading")} />
            <div className="flex flex-wrap gap-1.5">
              {dirChips.map((chip) => {
                const active = activeDirParts.includes(chip);
                return (
                  <button
                    key={chip}
                    type="button"
                    disabled={busy}
                    aria-pressed={active}
                    onClick={() => toggleDirectionChip(chip)}
                    className={cn(
                      "inline-flex h-[30px] items-center rounded-lg px-2.5 text-[13px] font-medium transition-colors",
                      active
                        ? "bg-primary/15 text-primary"
                        : "bg-muted text-foreground hover:bg-accent",
                    )}
                  >
                    {chip}
                  </button>
                );
              })}
              <button
                type="button"
                onClick={() => setCustomDirOpen((v) => !v)}
                className="inline-flex h-[30px] items-center rounded-lg bg-muted px-2.5 text-[13px] font-medium text-muted-foreground hover:text-foreground"
              >
                {tWork(zh, "feedback.writeOwn")}
              </button>
            </div>
            {customDirOpen || (draft.direction ?? "").trim() ? (
              <Input
                value={draft.direction ?? ""}
                disabled={busy}
                onChange={(e) => onChange({ ...draft, direction: e.target.value })}
                placeholder={tWork(zh, "heart.customDirPlaceholder")}
                className="h-9 bg-muted/50 text-xs"
              />
            ) : null}
          </div>
        </div>
      ) : null}
    </div>
  );
}

// ============================================================================
// 2. EXTRACT (提炼)
// ============================================================================

export function ExtractWorkspace({
  draft,
  styles,
  steps,
  busy,
  zh,
  onChange,
  onCommand,
  onExtract,
  onTrial,
  ui,
}: SharedMethodProps) {
  const evidenceSteps = React.useMemo(
    () => getLatestAttemptsByUnit(steps, ["find_evidence"]),
    [steps],
  );
  const resultSteps = React.useMemo(() => findResultSteps(steps), [steps]);

  const inputWork = ui.workFor(null);
  const [selectedEvStepId, setSelectedEvStepId] = React.useState<string | null>(null);
  const [locatedQuote, setLocatedQuote] = React.useState<ForgeEvidence | null>(null);

  const activeEvStep = React.useMemo(() => {
    if (evidenceSteps.length === 0) return null;
    if (selectedEvStepId) {
      const found = evidenceSteps.find((s) => s.id === selectedEvStepId);
      if (found) return found;
    }
    return evidenceSteps[evidenceSteps.length - 1];
  }, [evidenceSteps, selectedEvStepId]);

  const activeResultStep = React.useMemo(
    () => findActiveResultStep(steps, draft, inputWork.selectedStepId),
    [draft, inputWork.selectedStepId, steps],
  );

  const evidenceItems = activeEvStep?.output?.items ?? [];

  return (
    <div className="space-y-4">
      {/* Segment switch matching app.js case 0: 提炼新书 / 给写法找原句 */}
      <SegmentSwitch
        value="evidence"
        onChange={(next) => {
          if (next === "book") onExtract();
        }}
        options={[
          { value: "book", label: tWork(zh, "extract.segBook") },
          { value: "evidence", label: tWork(zh, "extract.segEvidence") },
        ]}
      />

      <SourceMaterialsPanel
        mode="single"
        draft={draft}
        styles={styles}
        busy={busy}
        zh={zh}
        title={tWork(zh, "extract.pickStyleHeading")}
        markKinds={[]}
        allowNonStyleKinds={["prose", "text"]}
        showMaterialRef
        showJobPicker
        onChange={onChange}
        ui={ui}
      />

      <div className="space-y-1.5">
        <SectionHeader title={tWork(zh, "extract.queryHeading")} />
        <Textarea
          rows={2}
          disabled={busy}
          value={draft.direction ?? ""}
          onChange={(e) => onChange({ ...draft, direction: e.target.value })}
          placeholder={tWork(zh, "extract.queryPlaceholder")}
          className="bg-muted/50 text-[14.5px] leading-[22px]"
        />
      </div>

      {/* Verified quotes results */}
      {activeEvStep ? (
        <div className="space-y-3 pt-1">
          <SectionHeader title={tWork(zh, "extract.resultsHeading")} />

          <StepRoundBar
            zh={zh}
            steps={evidenceSteps}
            activeStepId={activeEvStep.id}
            onSelect={(id) => setSelectedEvStepId(id)}
          />

          <StepPayloadNotice step={activeEvStep} dictionary={ui.dictionary} zh={zh} />

          {activeEvStep.status === "done" || activeEvStep.status === "partial" ? (
            evidenceItems.length === 0 ? (
              <p className="text-xs text-muted-foreground">
                {activeEvStep.output?.text || tWork(zh, "extract.noEvidenceYet")}
              </p>
            ) : (
              <div className="divide-y divide-border/70">
                {evidenceItems.map((item) => {
                  const evs = item.evidence ?? [];
                  const verifiedCount = evs.filter((e) => (e.start ?? -1) >= 0).length;
                  const unverifiedCount = evs.length - verifiedCount;
                  return (
                    <div key={item.id} className="space-y-2 py-3 first:pt-0">
                      <div className="flex flex-wrap items-baseline justify-between gap-2">
                        <span className="text-[14.5px] font-semibold text-foreground">
                          {item.title}
                        </span>
                        <div className="flex items-center gap-2 text-xs text-muted-foreground">
                          {verifiedCount > 0 ? (
                            <span className="text-primary">
                              {tWork(zh, "extract.verifiedCount", { count: verifiedCount })}
                            </span>
                          ) : null}
                          {unverifiedCount > 0 ? (
                            <span>
                              {tWork(zh, "extract.unverifiedCount", { count: unverifiedCount })}
                            </span>
                          ) : null}
                        </div>
                      </div>
                      {item.reason ? (
                        <p className="text-xs leading-relaxed text-muted-foreground">
                          {item.reason}
                        </p>
                      ) : null}
                      <EvidenceListView
                        evidence={evs}
                        sources={draft.sources}
                        styles={styles}
                        zh={zh}
                        onPickQuote={(ev) => setLocatedQuote(ev)}
                      />
                    </div>
                  );
                })}
              </div>
            )
          ) : null}

          {locatedQuote ? (
            <div className="space-y-1.5 rounded-lg bg-muted/50 p-3 text-xs">
              <div className="flex items-center justify-between gap-2">
                <span className="font-semibold text-foreground">
                  {tWork(zh, "extract.anchorDetailTitle")}
                </span>
                <button
                  type="button"
                  onClick={() => setLocatedQuote(null)}
                  className="rounded p-0.5 text-muted-foreground hover:text-foreground"
                >
                  <X className="size-3.5" />
                </button>
              </div>
              <div className="text-muted-foreground">
                {locatedQuote.start >= 0
                  ? tWork(zh, "extract.anchorLocated", {
                      block: resolveBlockNameById(locatedQuote.blockId, null, zh),
                    })
                  : tWork(zh, "extract.anchorUnverified")}
              </div>
              <blockquote className="border-l-2 border-primary/50 pl-3 font-serif text-sm select-text text-foreground">
                {locatedQuote.quote}
              </blockquote>
            </div>
          ) : null}
        </div>
      ) : null}

      {activeResultStep ? (
        <ResultEditorPanel
          method="extract"
          draft={draft}
          styles={styles}
          steps={steps}
          activeStep={activeResultStep}
          resultSteps={resultSteps}
          busy={busy}
          zh={zh}
          onSelectResultStep={(id) => selectResultStepInWork(ui, draft.resultId, id)}
          onChangeDraft={onChange}
          onCommand={onCommand}
          onTrial={onTrial}
          ui={ui}
        />
      ) : null}
    </div>
  );
}

// ============================================================================
// 3. FEEDBACK (逆炼)
// ============================================================================

interface ProseParagraph {
  start: number;
  end: number;
  sentences: Array<{ start: number; end: number; text: string }>;
}

function splitProseByParagraphs(text: string): ProseParagraph[] {
  if (!text) return [];
  const paragraphs: ProseParagraph[] = [];
  const lineRegex = /[^\n]+/g;
  let lineMatch: RegExpExecArray | null = lineRegex.exec(text);
  while (lineMatch) {
    const lineText = lineMatch[0];
    const lineStart = lineMatch.index;
    const sentences: Array<{ start: number; end: number; text: string }> = [];
    const sentRegex = /[^。！？!?；;]+[。！？!?；;]*["”」』’）)]*/g;
    let sentMatch: RegExpExecArray | null = sentRegex.exec(lineText);
    while (sentMatch) {
      const raw = sentMatch[0];
      const trimmed = raw.trim();
      if (trimmed) {
        const lead = raw.indexOf(trimmed);
        const start = lineStart + sentMatch.index + lead;
        const end = start + trimmed.length;
        sentences.push({ start, end, text: trimmed });
      }
      sentMatch = sentRegex.exec(lineText);
    }
    if (sentences.length > 0) {
      paragraphs.push({
        start: lineStart,
        end: lineStart + lineText.length,
        sentences,
      });
    }
    lineMatch = lineRegex.exec(text);
  }
  return paragraphs;
}

export function FeedbackWorkspace({
  draft,
  styles,
  steps,
  busy,
  zh,
  onChange,
  onCommand,
  onTrial,
  ui,
}: SharedMethodProps) {
  const { t: tMsg } = useTranslation("message");
  // Safe Zustand selector (no ?? [] inside selector!)
  const savedNotePresets = useSettingsStore((state) => state.settings?.notePresets);

  const notePresets = React.useMemo<QuickMessage[]>(() => {
    if (savedNotePresets && savedNotePresets.length > 0) return savedNotePresets;
    return DEFAULT_NOTE_PRESET_KEYS.map((key, idx) => ({
      id: `default-preset-${idx}`,
      title: tMsg(`notes.preset.${key}`),
      content: tMsg(`notes.preset.${key}_content`),
    }));
  }, [savedNotePresets, tMsg]);

  const inputWork = ui.workFor(null);
  const [editingProse, setEditingProse] = React.useState(false);
  const [activeSentence, setActiveSentence] = React.useState<{
    start: number;
    end: number;
    quote: string;
  } | null>(null);
  const [writingOwn, setWritingOwn] = React.useState(false);
  const [deriveOpen, setDeriveOpen] = React.useState(false);
  const [visibleParagraphLimit, setVisibleParagraphLimit] = React.useState(
    FEEDBACK_PARAGRAPH_CHUNK,
  );
  const [savingDerivedId, setSavingDerivedId] = React.useState<string | null>(null);

  const passageRef = React.useRef<HTMLDivElement | null>(null);
  const feedbackRef = React.useRef<HTMLTextAreaElement | null>(null);

  const passageHighlighted = useMissingTarget(ui, "passage", passageRef, () => {
    setEditingProse(true);
  });
  const feedbackHighlighted = useMissingTarget(ui, "feedback", feedbackRef);

  const styleSource = draft.sources.find((s) => (s.kind ?? "style") === "style");
  const proseSourceIndex = draft.sources.findIndex((s) => s.kind === "prose");
  const proseSource = proseSourceIndex >= 0 ? draft.sources[proseSourceIndex] : null;
  const proseText = proseSource?.text ?? "";

  const writeSteps = React.useMemo(
    () => steps.filter((s) => s.kind === "write" && Boolean(s.output?.text)),
    [steps],
  );
  const deriveSteps = React.useMemo(
    () => getLatestAttemptsByUnit(steps, ["derive_task"]),
    [steps],
  );
  const latestDeriveStep = deriveSteps[deriveSteps.length - 1] ?? null;

  const resultSteps = React.useMemo(() => findResultSteps(steps), [steps]);
  const activeResultStep = React.useMemo(
    () => findActiveResultStep(steps, draft, inputWork.selectedStepId),
    [draft, inputWork.selectedStepId, steps],
  );

  React.useEffect(() => {
    if (latestDeriveStep) {
      setDeriveOpen(true);
    }
  }, [latestDeriveStep?.id]);

  const [derivedDrafts, setDerivedDrafts] = React.useState<Record<string, DistillTrialTask>>({});
  React.useEffect(() => {
    const tasks = latestDeriveStep?.output?.tasks ?? [];
    if (tasks.length === 0) return;
    setDerivedDrafts((prev) => {
      const next = { ...prev };
      for (const task of tasks) {
        if (!next[task.id]) next[task.id] = { ...task };
      }
      return next;
    });
  }, [latestDeriveStep?.id, latestDeriveStep?.output?.tasks]);

  const setProseText = (nextText: string, stepId?: string | null) => {
    const nextProse = makeForgeSource({
      kind: "prose",
      name: proseSource?.name || tWork(zh, "materials.addProseTitle"),
      text: nextText,
      stepId: stepId ?? null,
    });
    if (proseSourceIndex >= 0) {
      const nextSources = draft.sources.slice();
      nextSources[proseSourceIndex] = nextProse;
      onChange({ ...draft, sources: nextSources });
    } else {
      onChange({ ...draft, sources: [...draft.sources, nextProse] });
    }
    setActiveSentence(null);
    setWritingOwn(false);
  };

  const proseMarks = React.useMemo(
    () =>
      draft.marks
        .map((m, idx) => ({ mark: m, idx }))
        .filter(({ mark }) => mark.blockId === "prose"),
    [draft.marks],
  );

  // Deduplicate exact legacy duplicate marks in display while preserving distinct ranges/intents.
  const displayProseMarks = React.useMemo(() => {
    const seen = new Set<string>();
    const out: Array<{ mark: (typeof proseMarks)[number]["mark"]; indices: number[] }> = [];
    for (const entry of proseMarks) {
      const key = `${entry.mark.start}:${entry.mark.end}:${entry.mark.kind}:${entry.mark.quote}:${entry.mark.comment ?? ""}`;
      if (seen.has(key)) {
        const existing = out.find(
          (item) =>
            `${item.mark.start}:${item.mark.end}:${item.mark.kind}:${item.mark.quote}:${item.mark.comment ?? ""}` ===
            key,
        );
        existing?.indices.push(entry.idx);
      } else {
        seen.add(key);
        out.push({ mark: entry.mark, indices: [entry.idx] });
      }
    }
    return out;
  }, [proseMarks]);

  const paragraphs = React.useMemo(() => splitProseByParagraphs(proseText), [proseText]);

  const setPendingComment = (val: string) => {
    ui.updateWork(null, (w) => ({ ...w, pendingComment: val }));
  };

  // Finding E: Deduplicated togglePassageMark keyed by (blockId="prose", start, end, quote, kind).
  const togglePassageMark = (
    start: number,
    end: number,
    quote: string,
    kind: "keep" | "comment",
    comment: string,
  ) => {
    const trimmedComment = comment.trim();
    const matchingIndices: number[] = [];
    draft.marks.forEach((m, idx) => {
      if (
        m.blockId === "prose" &&
        m.start === start &&
        m.end === end &&
        m.quote === quote &&
        (m.kind ?? "comment") === kind
      ) {
        matchingIndices.push(idx);
      }
    });

    if (kind === "keep" && !trimmedComment && matchingIndices.length > 0) {
      const prevMarks = draft.marks;
      const removeSet = new Set(matchingIndices);
      onChange({ ...draft, marks: draft.marks.filter((_, i) => !removeSet.has(i)) });
      toast(tWork(zh, "feedback.removedDuplicateToast"), {
        action: {
          label: tWork(zh, "common.undo"),
          onClick: () => onChange({ ...draft, marks: prevMarks }),
        },
      });
      return;
    }

    if (kind === "comment" && !trimmedComment) return;

    const replacement = makeForgeSpan({
      blockId: "prose",
      start,
      end,
      quote,
      kind,
      comment: trimmedComment,
    });

    if (matchingIndices.length > 0) {
      // Replace existing mark in place (removing any legacy duplicates for this exact key).
      const firstIdx = matchingIndices[0];
      const dupSet = new Set(matchingIndices.slice(1));
      const nextMarks = draft.marks
        .map((m, idx) => (idx === firstIdx ? replacement : m))
        .filter((_, idx) => !dupSet.has(idx));
      onChange({ ...draft, marks: nextMarks });
    } else {
      onChange({ ...draft, marks: [...draft.marks, replacement] });
    }
  };

  const removeMarkIndices = (indices: number[]) => {
    const prevMarks = draft.marks;
    const removeSet = new Set(indices);
    onChange({ ...draft, marks: draft.marks.filter((_, i) => !removeSet.has(i)) });
    toast(tWork(zh, "feedback.removedDuplicateToast"), {
      action: {
        label: tWork(zh, "common.undo"),
        onClick: () => onChange({ ...draft, marks: prevMarks }),
      },
    });
  };

  const quickWriterChips = zh
    ? ["别替读者说破", "太满了", "换个动作"]
    : ["Don't spell it out", "Too heavy", "Use an action instead"];

  const saveDerivedTask = async (task: DistillTrialTask, scope: "public" | "style") => {
    if (!task.prompt.trim()) {
      toast.error(tWork(zh, "tasks.emptyPromptError"));
      return;
    }
    setSavingDerivedId(task.id);
    try {
      const saved = await distillTrialApi.saveTask({
        ...task,
        id: createId(),
        styleId: scope === "style" && styleSource?.styleId ? styleSource.styleId : null,
        builtIn: false,
        deleted: false,
      });
      toast.success(
        scope === "style"
          ? tWork(zh, "tasks.savedStyleToast", { title: saved.title })
          : tWork(zh, "tasks.savedPublicToast", { title: saved.title }),
      );
    } catch {
      toast.error(tWork(zh, "tasks.saveFailedToast"));
    } finally {
      setSavingDerivedId(null);
    }
  };

  const useDerivedTaskInDraft = (task: DistillTrialTask) => {
    const cloned: DistillTrialTask = { ...task, id: createId() };
    onChange({ ...draft, tasks: [...draft.tasks, cloned] });
    toast.success(tWork(zh, "feedback.usedInTrialToast"));
  };

  const showProseEditor = editingProse || !proseText.trim();
  const visibleParagraphs = paragraphs.slice(0, visibleParagraphLimit);
  const hiddenParagraphCount = Math.max(0, paragraphs.length - visibleParagraphLimit);

  return (
    <div className="space-y-4">
      {/* Result first if available */}
      {activeResultStep ? (
        <ResultEditorPanel
          method="feedback"
          draft={draft}
          styles={styles}
          steps={steps}
          activeStep={activeResultStep}
          resultSteps={resultSteps}
          busy={busy}
          zh={zh}
          onSelectResultStep={(id) => selectResultStepInWork(ui, draft.resultId, id)}
          onChangeDraft={onChange}
          onCommand={onCommand}
          onTrial={onTrial}
          ui={ui}
        />
      ) : null}

      <SourceMaterialsPanel
        mode="single"
        draft={{
          ...draft,
          sources: styleSource ? [styleSource] : [],
        }}
        styles={styles}
        busy={busy}
        zh={zh}
        markKinds={["lock"]}
        onChange={(nextSub) => {
          const nextStyle = nextSub.sources[0];
          const nonStyles = draft.sources.filter((s) => (s.kind ?? "style") !== "style");
          onChange({
            ...draft,
            marks: nextSub.marks,
            sources: nextStyle ? [nextStyle, ...nonStyles] : nonStyles,
          });
        }}
        ui={ui}
      />

      {/* Single prose area — click any sentence for inline like / presets / write-own */}
      <div
        ref={passageRef}
        className={cn(
          "space-y-2.5 rounded-lg transition-colors",
          passageHighlighted && "bg-primary/[0.06] ring-1 ring-primary/40 px-2 py-1.5 -mx-2",
        )}
      >
        <SectionHeader
          title={tWork(zh, "feedback.heading")}
          hint={
            proseText.trim() && !proseSource?.stepId
              ? tWork(zh, "feedback.externalProseNotice")
              : undefined
          }
          action={
            proseText.trim() ? (
              <button
                type="button"
                onClick={() => {
                  setEditingProse((v) => !v);
                  setActiveSentence(null);
                }}
                className="text-xs font-medium text-primary hover:underline"
              >
                {showProseEditor
                  ? tWork(zh, "feedback.doneEditProse")
                  : tWork(zh, "feedback.switchProse")}
              </button>
            ) : null
          }
        />

        {showProseEditor ? (
          <div className="space-y-2">
            {writeSteps.length > 0 ? (
              <select
                aria-label={tWork(zh, "feedback.pickTrialProse")}
                value={proseSource?.stepId ?? ""}
                disabled={busy}
                onChange={(e) => {
                  const picked = writeSteps.find((s) => s.id === e.target.value);
                  if (picked?.output?.text) {
                    setProseText(picked.output.text, picked.id);
                    setEditingProse(false);
                  }
                }}
                className="h-9 w-full rounded-lg border border-input bg-background px-2.5 text-xs text-foreground"
              >
                <option value="">{tWork(zh, "feedback.pickTrialProse")}</option>
                {writeSteps.map((ws, idx) => (
                  <option key={ws.id} value={ws.id}>
                    {tWork(zh, "common.roundLabel", { n: idx + 1 })} ·{" "}
                    {draft.tasks.find((t) => t.id === ws.taskId)?.title ||
                      tWork(zh, "result.tabTrial")}
                  </option>
                ))}
              </select>
            ) : null}

            <Textarea
              rows={6}
              disabled={busy}
              value={proseText}
              onChange={(e) => setProseText(e.target.value, null)}
              onSelect={(e) => {
                const el = e.currentTarget;
                const start = snapUtf16Offset(proseText, el.selectionStart ?? 0, false);
                const end = snapUtf16Offset(proseText, el.selectionEnd ?? start, true);
                if (end > start) {
                  setActiveSentence({ start, end, quote: proseText.slice(start, end) });
                }
              }}
              placeholder={tWork(zh, "feedback.pasteProsePlaceholder")}
              className="bg-muted/50 font-serif text-[16px] leading-[27px]"
            />
          </div>
        ) : (
          <div
            className="space-y-2.5"
            onMouseUp={() => {
              const sel = window.getSelection();
              const selectedText = sel?.toString().trim();
              if (!selectedText || selectedText.length < 2) return;
              const firstIdx = proseText.indexOf(selectedText);
              const lastIdx = proseText.lastIndexOf(selectedText);
              // Only auto-anchor arbitrary selection when it uniquely matches in proseText.
              if (firstIdx >= 0 && firstIdx === lastIdx) {
                const start = snapUtf16Offset(proseText, firstIdx, false);
                const end = snapUtf16Offset(proseText, firstIdx + selectedText.length, true);
                setActiveSentence({ start, end, quote: proseText.slice(start, end) });
                setWritingOwn(true);
              }
            }}
          >
            {visibleParagraphs.map((para, pIdx) => (
              <div key={`${para.start}-${pIdx}`} className="space-y-0.5">
                {para.sentences.map((sent, sIdx) => {
                  const isOpen =
                    activeSentence?.start === sent.start && activeSentence?.end === sent.end;
                  const sentMarks = displayProseMarks.filter(
                    ({ mark }) => mark.start === sent.start && mark.end === sent.end,
                  );
                  const hasKeep = sentMarks.some(({ mark }) => mark.kind === "keep");
                  const commentMarks = sentMarks.filter(({ mark }) => mark.kind === "comment");
                  const hasAnyMark = sentMarks.length > 0;

                  const summaryTag = [
                    hasKeep ? tWork(zh, "feedback.likeAction") : "",
                    ...commentMarks.map(({ mark }) => mark.comment || ""),
                  ]
                    .filter(Boolean)
                    .join(" · ");

                  return (
                    <div key={`${sent.start}-${sIdx}`}>
                      <button
                        type="button"
                        onClick={() => {
                          const sel = window.getSelection()?.toString();
                          if (sel && sel.length > 0) return;
                          if (isOpen) {
                            setActiveSentence(null);
                            setWritingOwn(false);
                          } else {
                            setActiveSentence({
                              start: sent.start,
                              end: sent.end,
                              quote: sent.text,
                            });
                            setWritingOwn(false);
                            if (commentMarks[0]?.mark.comment) {
                              setPendingComment(commentMarks[0].mark.comment);
                            }
                          }
                        }}
                        className={cn(
                          "block w-full rounded-r-md border-l-[3px] px-2.5 py-1.5 text-left transition-colors",
                          hasAnyMark
                            ? "border-l-primary bg-primary/[0.08]"
                            : isOpen
                              ? "border-l-primary/50 bg-primary/[0.06]"
                              : "border-l-transparent hover:bg-muted/35",
                        )}
                      >
                        <span className="block font-serif text-[16px] leading-[27px] select-text text-foreground">
                          {sent.text}
                        </span>
                        {summaryTag ? (
                          <span className="mt-0.5 block text-[12.5px] font-medium text-primary">
                            {summaryTag}
                          </span>
                        ) : null}
                      </button>

                      {/* Inline sentence action strip matching app.js case 6 */}
                      {isOpen ? (
                        <div className="my-2 ml-3 space-y-2">
                          <div className="flex flex-wrap gap-1.5">
                            <button
                              type="button"
                              disabled={busy}
                              aria-pressed={hasKeep}
                              onClick={() =>
                                togglePassageMark(
                                  sent.start,
                                  sent.end,
                                  sent.text,
                                  "keep",
                                  "",
                                )
                              }
                              className={cn(
                                "inline-flex h-[30px] items-center rounded-lg px-2.5 text-[13px] font-medium transition-colors",
                                hasKeep
                                  ? "bg-primary/15 text-primary"
                                  : "bg-muted text-foreground hover:bg-accent",
                              )}
                            >
                              {hasKeep
                                ? tWork(zh, "feedback.likedAction")
                                : tWork(zh, "feedback.likeAction")}
                            </button>

                            {quickWriterChips.map((chip) => {
                              const selected = commentMarks.some(
                                ({ mark }) => mark.comment === chip,
                              );
                              return (
                                <button
                                  key={chip}
                                  type="button"
                                  disabled={busy}
                                  aria-pressed={selected}
                                  onClick={() => {
                                    if (selected) {
                                      const target = commentMarks.find(
                                        ({ mark }) => mark.comment === chip,
                                      );
                                      if (target) removeMarkIndices(target.indices);
                                    } else {
                                      togglePassageMark(
                                        sent.start,
                                        sent.end,
                                        sent.text,
                                        "comment",
                                        chip,
                                      );
                                      setActiveSentence(null);
                                    }
                                  }}
                                  className={cn(
                                    "inline-flex h-[30px] items-center rounded-lg px-2.5 text-[13px] font-medium transition-colors",
                                    selected
                                      ? "bg-primary/15 text-primary"
                                      : "bg-muted text-foreground hover:bg-accent",
                                  )}
                                >
                                  {chip}
                                </button>
                              );
                            })}

                            {notePresets.map((preset) => {
                              const label =
                                preset.title?.trim() || preset.content?.trim() || "";
                              const content = preset.content?.trim() || label;
                              if (!label) return null;
                              const selected = commentMarks.some(
                                ({ mark }) => mark.comment === content,
                              );
                              return (
                                <button
                                  key={preset.id}
                                  type="button"
                                  disabled={busy}
                                  aria-pressed={selected}
                                  onClick={() => {
                                    togglePassageMark(
                                      sent.start,
                                      sent.end,
                                      sent.text,
                                      "comment",
                                      content,
                                    );
                                    setActiveSentence(null);
                                  }}
                                  className={cn(
                                    "inline-flex h-[30px] items-center rounded-lg px-2.5 text-[13px] font-medium transition-colors",
                                    selected
                                      ? "bg-primary/15 text-primary"
                                      : "bg-muted text-muted-foreground hover:text-foreground",
                                  )}
                                >
                                  {label}
                                </button>
                              );
                            })}

                            <button
                              type="button"
                              onClick={() => setWritingOwn((v) => !v)}
                              className={cn(
                                "inline-flex h-[30px] items-center rounded-lg px-2.5 text-[13px] font-medium",
                                writingOwn
                                  ? "bg-primary/15 text-primary"
                                  : "bg-muted text-muted-foreground hover:text-foreground",
                              )}
                            >
                              {tWork(zh, "feedback.writeOwn")}
                            </button>
                          </div>

                          {writingOwn ? (
                            <div className="flex items-start gap-2">
                              <Input
                                autoFocus
                                value={inputWork.pendingComment}
                                disabled={busy}
                                onChange={(e) => setPendingComment(e.target.value)}
                                onKeyDown={(e) => {
                                  if (e.key === "Enter" && inputWork.pendingComment.trim()) {
                                    e.preventDefault();
                                    togglePassageMark(
                                      sent.start,
                                      sent.end,
                                      sent.text,
                                      "comment",
                                      inputWork.pendingComment,
                                    );
                                    setPendingComment("");
                                    setWritingOwn(false);
                                    setActiveSentence(null);
                                  }
                                }}
                                placeholder={tWork(zh, "feedback.commentPlaceholder")}
                                className="h-9 flex-1 bg-muted/50 text-xs"
                              />
                              <Button
                                type="button"
                                size="sm"
                                variant="secondary"
                                disabled={busy || !inputWork.pendingComment.trim()}
                                onClick={() => {
                                  togglePassageMark(
                                    sent.start,
                                    sent.end,
                                    sent.text,
                                    "comment",
                                    inputWork.pendingComment,
                                  );
                                  setPendingComment("");
                                  setWritingOwn(false);
                                  setActiveSentence(null);
                                }}
                                className="h-9 px-3 text-xs"
                              >
                                {tWork(zh, "feedback.saveNote")}
                              </Button>
                            </div>
                          ) : null}
                        </div>
                      ) : null}
                    </div>
                  );
                })}
              </div>
            ))}

            {hiddenParagraphCount > 0 ? (
              <button
                type="button"
                onClick={() =>
                  setVisibleParagraphLimit((n) => n + FEEDBACK_PARAGRAPH_CHUNK)
                }
                className="text-xs font-medium text-primary hover:underline"
              >
                {tWork(zh, "feedback.showMoreParagraphs", { count: hiddenParagraphCount })}
              </button>
            ) : null}

            {/* Custom span composer if user highlighted an arbitrary substring */}
            {activeSentence &&
            !paragraphs.some((p) =>
              p.sentences.some(
                (s) => s.start === activeSentence.start && s.end === activeSentence.end,
              ),
            ) ? (
              <div className="space-y-2 rounded-lg bg-primary/[0.08] p-3 text-xs">
                <blockquote className="border-l-2 border-primary/50 pl-2.5 font-serif text-sm text-foreground">
                  {activeSentence.quote}
                </blockquote>
                <div className="flex flex-wrap items-center gap-2">
                  <button
                    type="button"
                    disabled={busy}
                    onClick={() => {
                      togglePassageMark(
                        activeSentence.start,
                        activeSentence.end,
                        activeSentence.quote,
                        "keep",
                        "",
                      );
                      setActiveSentence(null);
                    }}
                    className="inline-flex h-8 items-center rounded-lg bg-background px-2.5 font-medium text-primary"
                  >
                    {tWork(zh, "feedback.likeAction")}
                  </button>
                  <Input
                    value={inputWork.pendingComment}
                    disabled={busy}
                    onChange={(e) => setPendingComment(e.target.value)}
                    placeholder={tWork(zh, "feedback.commentPlaceholder")}
                    className="h-8 flex-1 bg-background text-xs"
                  />
                  <Button
                    type="button"
                    size="sm"
                    variant="secondary"
                    disabled={busy || !inputWork.pendingComment.trim()}
                    onClick={() => {
                      togglePassageMark(
                        activeSentence.start,
                        activeSentence.end,
                        activeSentence.quote,
                        "comment",
                        inputWork.pendingComment,
                      );
                      setPendingComment("");
                      setActiveSentence(null);
                    }}
                    className="h-8 px-2.5 text-xs"
                  >
                    {tWork(zh, "feedback.saveNote")}
                  </Button>
                </div>
              </div>
            ) : null}
          </div>
        )}
      </div>

      {/* Recorded annotations summary */}
      {displayProseMarks.length > 0 ? (
        <div className="space-y-1">
          <SectionHeader
            title={tWork(zh, "feedback.recordedNotes", { count: displayProseMarks.length })}
          />
          <div className="divide-y divide-border/70">
            {displayProseMarks.map(({ mark, indices }, i) => (
              <div
                key={`${mark.start}-${mark.end}-${i}`}
                className="flex items-start justify-between gap-2 py-2 text-xs"
              >
                <div className="min-w-0 flex-1 space-y-0.5">
                  <div className="flex flex-wrap items-baseline gap-2">
                    <span className="font-medium text-primary">
                      {mark.kind === "keep"
                        ? tWork(zh, "feedback.likeAction")
                        : tWork(zh, "feedback.changeAction")}
                    </span>
                    <span className="truncate font-serif text-sm text-foreground">
                      “{mark.quote}”
                    </span>
                  </div>
                  {mark.comment ? (
                    <p className="text-muted-foreground">{mark.comment}</p>
                  ) : null}
                </div>
                <button
                  type="button"
                  disabled={busy}
                  aria-label={tWork(zh, "feedback.removeNote")}
                  onClick={() => removeMarkIndices(indices)}
                  className="inline-flex size-7 shrink-0 items-center justify-center rounded-md text-muted-foreground hover:bg-muted hover:text-destructive"
                >
                  <Trash2 className="size-3.5" />
                </button>
              </div>
            ))}
          </div>
        </div>
      ) : null}

      {/* Overall feedback */}
      <div className="space-y-1.5">
        <SectionHeader title={tWork(zh, "feedback.overallHeading")} />
        <Textarea
          ref={feedbackRef}
          rows={2}
          disabled={busy}
          value={draft.feedback ?? ""}
          onChange={(e) => onChange({ ...draft, feedback: e.target.value })}
          placeholder={tWork(zh, "feedback.overallPlaceholder")}
          className={cn(
            "bg-muted/50 text-sm leading-relaxed",
            feedbackHighlighted && "ring-2 ring-primary",
          )}
        />
      </div>

      {/* Clean bottom row matching app.js: 用这段正文出一道题 */}
      <div className="border-t border-border/80 pt-1">
        <button
          type="button"
          aria-expanded={deriveOpen}
          onClick={() => setDeriveOpen((v) => !v)}
          className="flex min-h-[42px] w-full items-center justify-between gap-2 text-sm"
        >
          <span className="font-medium text-foreground">
            {tWork(zh, "feedback.deriveRowTitle")}
          </span>
          <span className="flex items-center gap-1 text-xs text-muted-foreground">
            <span>{tWork(zh, "feedback.deriveRowDesc")}</span>
            {deriveOpen ? <ChevronUp className="size-4" /> : <ChevronRight className="size-4" />}
          </span>
        </button>

        {deriveOpen ? (
          <div className="space-y-3 pb-2 pt-1.5">
            <Input
              value={draft.direction ?? ""}
              disabled={busy}
              onChange={(e) => onChange({ ...draft, direction: e.target.value })}
              placeholder={tWork(zh, "feedback.deriveGuidancePlaceholder")}
              className="h-9 bg-muted/50 text-xs"
            />

            {latestDeriveStep ? (
              <div className="space-y-2.5">
                <SectionHeader title={tWork(zh, "feedback.derivedResultsTitle")} />
                <StepPayloadNotice step={latestDeriveStep} dictionary={ui.dictionary} zh={zh} />
                {(latestDeriveStep.output?.tasks ?? []).length === 0 ? (
                  <p className="text-xs text-muted-foreground">
                    {latestDeriveStep.output?.text || tWork(zh, "feedback.noDerivedTasks")}
                  </p>
                ) : (
                  (latestDeriveStep.output?.tasks ?? []).map((rawTask) => {
                    const task = derivedDrafts[rawTask.id] ?? rawTask;
                    const updateDerived = (patch: Partial<DistillTrialTask>) =>
                      setDerivedDrafts((prev) => ({
                        ...prev,
                        [rawTask.id]: { ...task, ...patch },
                      }));
                    return (
                      <div
                        key={rawTask.id}
                        className="space-y-2 rounded-lg bg-muted/40 p-3 text-xs"
                      >
                        <div className="grid grid-cols-1 gap-2 sm:grid-cols-3">
                          <Input
                            value={task.title}
                            onChange={(e) => updateDerived({ title: e.target.value })}
                            placeholder={tWork(zh, "tasks.titlePlaceholder")}
                            className="h-8 bg-background text-xs sm:col-span-2"
                          />
                          <select
                            value={task.mode || "free"}
                            onChange={(e) => updateDerived({ mode: e.target.value })}
                            className="h-8 rounded-md border border-input bg-background px-2 text-xs text-foreground"
                          >
                            <option value="free">{tWork(zh, "tasks.modeFree")}</option>
                            <option value="rewrite">{tWork(zh, "tasks.modeRewrite")}</option>
                            <option value="continue">{tWork(zh, "tasks.modeContinue")}</option>
                          </select>
                        </div>
                        <Textarea
                          rows={3}
                          value={task.prompt}
                          onChange={(e) => updateDerived({ prompt: e.target.value })}
                          placeholder={tWork(zh, "tasks.promptPlaceholder")}
                          className="bg-background text-xs leading-relaxed"
                        />
                        {task.mode === "rewrite" || task.mode === "continue" ? (
                          <Textarea
                            rows={3}
                            value={task.material}
                            onChange={(e) => updateDerived({ material: e.target.value })}
                            placeholder={
                              task.mode === "rewrite"
                                ? tWork(zh, "tasks.materialRewritePlaceholder")
                                : tWork(zh, "tasks.materialContinuePlaceholder")
                            }
                            className="bg-background font-serif text-xs"
                          />
                        ) : null}
                        <Input
                          value={task.focus}
                          onChange={(e) => updateDerived({ focus: e.target.value })}
                          placeholder={tWork(zh, "tasks.focusPlaceholder")}
                          className="h-8 bg-background text-xs"
                        />
                        <div className="flex flex-wrap items-center justify-end gap-2">
                          <Button
                            type="button"
                            variant="ghost"
                            size="sm"
                            disabled={savingDerivedId === task.id}
                            className="h-7 px-2 text-xs"
                            onClick={() => void saveDerivedTask(task, "public")}
                          >
                            <Save className="size-3" />
                            {tWork(zh, "tasks.savePublic")}
                          </Button>
                          {styleSource?.styleId ? (
                            <Button
                              type="button"
                              variant="ghost"
                              size="sm"
                              disabled={savingDerivedId === task.id}
                              className="h-7 px-2 text-xs"
                              onClick={() => void saveDerivedTask(task, "style")}
                            >
                              <Save className="size-3" />
                              {tWork(zh, "tasks.saveStyle")}
                            </Button>
                          ) : null}
                          <Button
                            type="button"
                            variant="secondary"
                            size="sm"
                            disabled={busy || !task.prompt.trim()}
                            className="h-7 px-2.5 text-xs"
                            onClick={() => useDerivedTaskInDraft(task)}
                          >
                            <ArrowRight className="size-3" />
                            {tWork(zh, "feedback.useInTrial")}
                          </Button>
                        </div>
                      </div>
                    );
                  })
                )}
              </div>
            ) : null}
          </div>
        ) : null}
      </div>
    </div>
  );
}

// ============================================================================
// 4. CONDENSE (精炼)
// ============================================================================

export function CondenseWorkspace({
  draft,
  styles,
  steps,
  busy,
  zh,
  onChange,
  onCommand,
  onTrial,
  ui,
}: SharedMethodProps) {
  const reviseSteps = React.useMemo(
    () => getLatestAttemptsByUnit(steps, ["revise"]),
    [steps],
  );
  const resultSteps = React.useMemo(() => findResultSteps(steps), [steps]);
  const inputWork = ui.workFor(null);

  const [selectedReviseId, setSelectedReviseId] = React.useState<string | null>(null);
  const [showDiff, setShowDiff] = React.useState(true);

  const latestReviseAttempt = React.useMemo(
    () => findLatestAttemptStep(steps, ["revise"], selectedReviseId),
    [selectedReviseId, steps],
  );
  const activeReviseStep = React.useMemo(
    () => findActiveAnalysisStep(steps, draft, ["revise"], selectedReviseId),
    [draft, selectedReviseId, steps],
  );
  const activeResultStep = React.useMemo(
    () => findActiveResultStep(steps, draft, inputWork.selectedStepId),
    [draft, inputWork.selectedStepId, steps],
  );

  const groupItems: ForgeItem[] = React.useMemo(() => {
    const items = activeReviseStep?.output?.items ?? [];
    const groups = items.filter((it) => it.kind === "group");
    return groups.length > 0 ? groups : items;
  }, [activeReviseStep]);

  const reviseWork = activeReviseStep ? ui.workFor(activeReviseStep.id) : inputWork;
  const reviseAssessment = React.useMemo(
    () => assessForgeStep(activeReviseStep),
    [activeReviseStep],
  );

  // Fresh revise step initializes to all usable items selected when selectedIds === null.
  const effectiveSelectedSet = React.useMemo<Set<string>>(() => {
    if (!activeReviseStep) return new Set();
    if (reviseWork.selectedIds !== null) {
      return new Set(reviseWork.selectedIds);
    }
    const usable =
      reviseAssessment.usableItemIds.length > 0
        ? reviseAssessment.usableItemIds
        : groupItems.map((it) => it.id);
    return new Set(usable);
  }, [activeReviseStep, groupItems, reviseAssessment.usableItemIds, reviseWork.selectedIds]);

  const toggleGroup = (id: string) => {
    if (!activeReviseStep) return;
    const next = new Set(effectiveSelectedSet);
    if (next.has(id)) next.delete(id);
    else next.add(id);
    const nextIds = Array.from(next);
    ui.updateWork(activeReviseStep.id, (w) => ({
      ...w,
      selectedIds: nextIds,
      editSeq: w.editSeq + 1,
      savedStyleId: null,
      savedDigest: null,
    }));
  };

  const resetGroups = () => {
    if (!activeReviseStep) return;
    const allIds =
      reviseAssessment.usableItemIds.length > 0
        ? reviseAssessment.usableItemIds
        : groupItems.map((it) => it.id);
    ui.updateWork(activeReviseStep.id, (w) => ({
      ...w,
      selectedIds: allIds,
      editSeq: w.editSeq + 1,
      savedStyleId: null,
      savedDigest: null,
    }));
  };

  const toggleOriginalFormat = (checked: boolean) => {
    if (!activeReviseStep) return;
    ui.updateWork(activeReviseStep.id, (w) => ({
      ...w,
      originalFormat: checked,
      editSeq: w.editSeq + 1,
      savedStyleId: null,
      savedDigest: null,
    }));
  };

  return (
    <div className="space-y-4">
      <SourceMaterialsPanel
        mode="single"
        draft={draft}
        styles={styles}
        busy={busy}
        zh={zh}
        markKinds={["lock", "delete", "keep"]}
        showTemplatePicker
        onChange={onChange}
        ui={ui}
      />

      {/* Condense direction input */}
      <div className="space-y-1.5">
        <SectionHeader title={tWork(zh, "condense.guidanceHeading")} />
        <Input
          value={draft.direction ?? ""}
          disabled={busy}
          onChange={(e) => onChange({ ...draft, direction: e.target.value })}
          placeholder={tWork(zh, "condense.guidancePlaceholder")}
          className="h-9 bg-muted/50 text-xs"
        />
      </div>

      {/* Latest attempt error/stopped notice if different from active readable step */}
      {latestReviseAttempt && latestReviseAttempt.id !== activeReviseStep?.id ? (
        <StepPayloadNotice step={latestReviseAttempt} dictionary={ui.dictionary} zh={zh} />
      ) : null}

      {/* Instant cut toggles — zero Apply button, immediate projection */}
      {activeReviseStep ? (
        <div className="space-y-2.5">
          <SectionHeader
            title={tWork(zh, "condense.groupsHeading")}
            hint={tWork(zh, "condense.groupsHint")}
            action={
              groupItems.length > 0 ? (
                <div className="flex items-center gap-2 text-xs">
                  <button
                    type="button"
                    onClick={() => setShowDiff((v) => !v)}
                    className="font-medium text-primary hover:underline"
                  >
                    {showDiff
                      ? tWork(zh, "condense.draftOnlyToggle")
                      : tWork(zh, "condense.showDiffToggle")}
                  </button>
                  <button
                    type="button"
                    disabled={busy}
                    onClick={resetGroups}
                    className="inline-flex items-center gap-1 text-muted-foreground hover:text-foreground"
                  >
                    <RotateCcw className="size-3" />
                    {tWork(zh, "condense.resetSuggested")}
                  </button>
                </div>
              ) : undefined
            }
          />

          <StepRoundBar
            zh={zh}
            steps={reviseSteps}
            activeStepId={activeReviseStep.id}
            onSelect={(id) => setSelectedReviseId(id)}
          />

          <StepPayloadNotice step={activeReviseStep} dictionary={ui.dictionary} zh={zh} />

          {groupItems.length === 0 ? (
            <p className="text-xs text-muted-foreground">
              {reviseAssessment.canConcludeEmpty
                ? tWork(zh, "condense.noRedundancy")
                : reviseAssessment.incomplete
                  ? tWork(zh, "common.incompleteAnalysis")
                  : tWork(zh, "common.noVerifiableConclusion")}
            </p>
          ) : (
            <div className="divide-y divide-border/80">
              {groupItems.map((item) => {
                const checked = effectiveSelectedSet.has(item.id);
                const patches = item.patches ?? [];
                return (
                  <div key={item.id} className="space-y-1.5 py-3 first:pt-0">
                    <label className="flex cursor-pointer items-start gap-2.5">
                      <Checkbox
                        checked={checked}
                        disabled={busy}
                        className="mt-0.5"
                        onCheckedChange={() => toggleGroup(item.id)}
                      />
                      <div className="min-w-0 flex-1 space-y-1">
                        <div className="text-[15px] leading-[21px] font-semibold text-foreground">
                          {item.title}
                        </div>
                        {item.reason ? (
                          <p className="text-xs leading-relaxed text-muted-foreground">
                            {item.reason}
                          </p>
                        ) : null}

                        {patches.length > 0 ? (
                          <div className="space-y-1 pt-0.5 text-[14.5px] leading-[23px] select-text">
                            {patches.map((patch, pIdx) => (
                              <div key={`${patch.blockId}-${patch.start}-${pIdx}`}>
                                {checked ? (
                                  showDiff ? (
                                    <>
                                      {patch.before ? (
                                        <del className="text-muted-foreground opacity-80">
                                          {patch.before}
                                        </del>
                                      ) : null}{" "}
                                      {patch.after ? (
                                        <ins className="rounded-[3px] bg-primary/[0.08] px-0.5 text-primary no-underline">
                                          {patch.after}
                                        </ins>
                                      ) : (
                                        <span className="text-xs text-muted-foreground">
                                          ({tWork(zh, "condense.deletedTag")})
                                        </span>
                                      )}
                                    </>
                                  ) : (
                                    <span className="text-foreground">
                                      {patch.after || `(${tWork(zh, "condense.deletedTag")})`}
                                    </span>
                                  )
                                ) : (
                                  <span className="text-foreground">{patch.before}</span>
                                )}
                              </div>
                            ))}
                          </div>
                        ) : (
                          <p className="text-xs text-muted-foreground">
                            {tWork(zh, "condense.wholeBlockNote")}
                          </p>
                        )}

                        <DetailMapView
                          details={item.details}
                          dictionary={ui.dictionary}
                          method="condense"
                          stepKind={activeReviseStep.kind}
                          itemKind={item.kind}
                          zh={zh}
                        />
                      </div>
                    </label>
                  </div>
                );
              })}
            </div>
          )}

          {/* Keep original format toggle */}
          <div className="flex min-h-[40px] items-center justify-between gap-2 border-t border-border/70 pt-2 text-[13px]">
            <span className="text-foreground">{tWork(zh, "condense.keepOriginalFormat")}</span>
            <Switch
              checked={reviseWork.originalFormat}
              disabled={busy}
              onCheckedChange={toggleOriginalFormat}
            />
          </div>
        </div>
      ) : null}

      {/* Unified projected result (single copy of draft!) */}
      {activeResultStep ? (
        <ResultEditorPanel
          method="condense"
          draft={draft}
          styles={styles}
          steps={steps}
          activeStep={activeResultStep}
          resultSteps={resultSteps}
          busy={busy}
          zh={zh}
          onSelectResultStep={(id) => selectResultStepInWork(ui, draft.resultId, id)}
          onChangeDraft={onChange}
          onCommand={onCommand}
          onTrial={onTrial}
          ui={ui}
        />
      ) : null}
    </div>
  );
}

// ============================================================================
// 5. GENERALIZE (化炼)
// ============================================================================

export function GeneralizeWorkspace({
  draft,
  styles,
  steps,
  busy,
  zh,
  onChange,
  onCommand,
  onTrial,
  ui,
}: SharedMethodProps) {
  const reviseSteps = React.useMemo(
    () => getLatestAttemptsByUnit(steps, ["revise"]),
    [steps],
  );
  const resultSteps = React.useMemo(() => findResultSteps(steps), [steps]);
  const inputWork = ui.workFor(null);
  const [selectedReviseId, setSelectedReviseId] = React.useState<string | null>(null);

  const latestReviseAttempt = React.useMemo(
    () => findLatestAttemptStep(steps, ["revise"], selectedReviseId),
    [selectedReviseId, steps],
  );
  const activeReviseStep = React.useMemo(
    () => findActiveAnalysisStep(steps, draft, ["revise"], selectedReviseId),
    [draft, selectedReviseId, steps],
  );
  const activeResultStep = React.useMemo(
    () => findActiveResultStep(steps, draft, inputWork.selectedStepId),
    [draft, inputWork.selectedStepId, steps],
  );

  const depItems: ForgeItem[] = React.useMemo(() => {
    const items = activeReviseStep?.output?.items ?? [];
    const deps = items.filter((it) => it.kind === "dependency");
    return deps.length > 0 ? deps : items;
  }, [activeReviseStep]);

  const reviseWork = activeReviseStep ? ui.workFor(activeReviseStep.id) : inputWork;
  const reviseAssessment = React.useMemo(
    () => assessForgeStep(activeReviseStep),
    [activeReviseStep],
  );

  const effectiveSelectedSet = React.useMemo<Set<string>>(() => {
    if (!activeReviseStep) return new Set();
    if (reviseWork.selectedIds !== null) {
      return new Set(reviseWork.selectedIds);
    }
    const usable =
      reviseAssessment.usableItemIds.length > 0
        ? reviseAssessment.usableItemIds
        : depItems.map((it) => it.id);
    return new Set(usable);
  }, [activeReviseStep, depItems, reviseAssessment.usableItemIds, reviseWork.selectedIds]);

  const toggleDep = (id: string) => {
    if (!activeReviseStep) return;
    const next = new Set(effectiveSelectedSet);
    if (next.has(id)) next.delete(id);
    else next.add(id);
    ui.updateWork(activeReviseStep.id, (w) => ({
      ...w,
      selectedIds: Array.from(next),
      editSeq: w.editSeq + 1,
      savedStyleId: null,
      savedDigest: null,
    }));
  };

  return (
    <div className="space-y-4">
      <SourceMaterialsPanel
        mode="single"
        draft={draft}
        styles={styles}
        busy={busy}
        zh={zh}
        markKinds={["lock"]}
        showTemplatePicker
        onChange={onChange}
        ui={ui}
      />

      <div className="space-y-1.5">
        <SectionHeader title={tWork(zh, "generalize.guidanceHeading")} />
        <Input
          value={draft.direction ?? ""}
          disabled={busy}
          onChange={(e) => onChange({ ...draft, direction: e.target.value })}
          placeholder={tWork(zh, "generalize.guidancePlaceholder")}
          className="h-9 bg-muted/50 text-xs"
        />
      </div>

      {/* Latest attempt error/stopped notice if different from active readable step */}
      {latestReviseAttempt && latestReviseAttempt.id !== activeReviseStep?.id ? (
        <StepPayloadNotice step={latestReviseAttempt} dictionary={ui.dictionary} zh={zh} />
      ) : null}

      {/* Dependency list with instant projection toggle */}
      {activeReviseStep ? (
        <div className="space-y-2.5">
          <SectionHeader
            title={tWork(zh, "generalize.depsHeading")}
            hint={tWork(zh, "generalize.depsHint")}
          />

          <StepRoundBar
            zh={zh}
            steps={reviseSteps}
            activeStepId={activeReviseStep.id}
            onSelect={(id) => setSelectedReviseId(id)}
          />

          <StepPayloadNotice step={activeReviseStep} dictionary={ui.dictionary} zh={zh} />

          {depItems.length === 0 ? (
            <p className="text-xs text-muted-foreground">
              {reviseAssessment.canConcludeEmpty
                ? tWork(zh, "generalize.noDependencies")
                : reviseAssessment.incomplete
                  ? tWork(zh, "common.incompleteAnalysis")
                  : tWork(zh, "common.noVerifiableConclusion")}
            </p>
          ) : (
            <div className="divide-y divide-border/80">
              {depItems.map((item) => {
                const checked = effectiveSelectedSet.has(item.id);
                const firstPatch = item.patches?.[0];
                const before = firstPatch?.before ?? "";
                const after = firstPatch?.after || item.proposal || "";

                return (
                  <div key={item.id} className="space-y-1.5 py-3 first:pt-0">
                    <label className="flex cursor-pointer items-start gap-2.5">
                      <Checkbox
                        checked={checked}
                        disabled={busy}
                        className="mt-0.5"
                        onCheckedChange={() => toggleDep(item.id)}
                      />
                      <div className="min-w-0 flex-1 space-y-1">
                        <div className="text-[15px] leading-[21px] font-semibold text-foreground">
                          {item.title}
                        </div>
                        {before || after ? (
                          <div className="text-[14.5px] leading-[23px] select-text">
                            {checked ? (
                              <>
                                {before ? (
                                  <del className="text-muted-foreground opacity-80">
                                    {before}
                                  </del>
                                ) : null}{" "}
                                {after ? (
                                  <ins className="rounded-[3px] bg-primary/[0.08] px-0.5 text-primary no-underline">
                                    {after}
                                  </ins>
                                ) : null}
                              </>
                            ) : (
                              <span className="text-foreground">{before || after}</span>
                            )}
                          </div>
                        ) : null}
                        {item.reason ? (
                          <p className="text-xs leading-relaxed text-muted-foreground">
                            {item.reason}
                          </p>
                        ) : null}
                        <DetailMapView
                          details={item.details}
                          dictionary={ui.dictionary}
                          method="generalize"
                          stepKind={activeReviseStep.kind}
                          itemKind={item.kind}
                          zh={zh}
                        />
                        <EvidenceListView
                          evidence={item.evidence ?? []}
                          sources={draft.sources}
                          styles={styles}
                          zh={zh}
                        />
                      </div>
                    </label>
                  </div>
                );
              })}
            </div>
          )}
        </div>
      ) : null}

      {activeResultStep ? (
        <ResultEditorPanel
          method="generalize"
          draft={draft}
          styles={styles}
          steps={steps}
          activeStep={activeResultStep}
          resultSteps={resultSteps}
          busy={busy}
          zh={zh}
          trialTabLabel={tWork(zh, "result.tabSceneTrial")}
          allowOriginalCompare
          onSelectResultStep={(id) => selectResultStepInWork(ui, draft.resultId, id)}
          onChangeDraft={onChange}
          onCommand={onCommand}
          onTrial={onTrial}
          ui={ui}
        />
      ) : null}
    </div>
  );
}

// ============================================================================
// 6. BRANCH (衍炼)
// ============================================================================

const BRANCH_CHIPS_ZH = ["添一点冷幽默", "更急促", "更温柔", "多留白"] as const;
const BRANCH_CHIPS_EN = ["Add dry humor", "Faster pace", "Gentler", "More silence"] as const;

export function BranchWorkspace({
  draft,
  styles,
  steps,
  busy,
  zh,
  onChange,
  onCommand,
  onTrial,
  ui,
}: SharedMethodProps) {
  const resultSteps = React.useMemo(() => findResultSteps(steps), [steps]);
  const inputWork = ui.workFor(null);
  const activeResultStep = React.useMemo(
    () => findActiveResultStep(steps, draft, inputWork.selectedStepId),
    [draft, inputWork.selectedStepId, steps],
  );
  const latestReviseAttempt = React.useMemo(
    () => findLatestAttemptStep(steps, ["revise"]),
    [steps],
  );

  // Old drafts with empty direction fall back to intent until user explicitly edits/clears direction.
  const [directionEdited, setDirectionEdited] = React.useState(false);
  const directionRef = React.useRef<HTMLTextAreaElement | null>(null);
  const directionHighlighted = useMissingTarget(ui, "direction", directionRef);

  const effectiveDirection =
    !directionEdited && !(draft.direction ?? "").trim() && (draft.intent ?? "").trim()
      ? draft.intent
      : (draft.direction ?? "");

  const updateDirection = (nextValue: string) => {
    setDirectionEdited(true);
    onChange({ ...draft, direction: nextValue });
  };

  // Insert chip at cursor when custom text exists, with Undo toast!
  const handleDirectionChip = (chip: string) => {
    const prevValue = effectiveDirection;
    const sep = zh ? "，" : ", ";
    const parts = prevValue
      .split(/[，,]/)
      .map((s) => s.trim())
      .filter(Boolean);

    if (parts.includes(chip)) {
      const next = parts.filter((p) => p !== chip).join(sep);
      updateDirection(next);
      return;
    }

    const el = directionRef.current;
    let nextValue: string;
    if (!prevValue.trim()) {
      nextValue = chip;
    } else if (
      el &&
      typeof el.selectionStart === "number" &&
      document.activeElement === el
    ) {
      const start = el.selectionStart;
      const end = el.selectionEnd ?? start;
      const before = prevValue.slice(0, start);
      const after = prevValue.slice(end);
      const needsLeadSep = before.trim().length > 0 && !/[，,\s]$/.test(before);
      const needsTrailSep = after.trim().length > 0 && !/^[，,\s]/.test(after);
      nextValue = `${before}${needsLeadSep ? sep : ""}${chip}${needsTrailSep ? sep : ""}${after}`;
    } else {
      nextValue = `${prevValue.trim()}${sep}${chip}`;
    }

    updateDirection(nextValue);
    if (prevValue.trim()) {
      toast(tWork(zh, "branch.chipInsertedToast"), {
        action: {
          label: tWork(zh, "common.undo"),
          onClick: () => updateDirection(prevValue),
        },
      });
    }
  };

  const chips = zh ? BRANCH_CHIPS_ZH : BRANCH_CHIPS_EN;

  return (
    <div className="space-y-4">
      {activeResultStep ? (
        <ResultEditorPanel
          method="branch"
          draft={draft}
          styles={styles}
          steps={steps}
          activeStep={activeResultStep}
          resultSteps={resultSteps}
          busy={busy}
          zh={zh}
          allowOriginalCompare
          onSelectResultStep={(id) => selectResultStepInWork(ui, draft.resultId, id)}
          onChangeDraft={onChange}
          onCommand={onCommand}
          onTrial={onTrial}
          ui={ui}
        />
      ) : null}

      {latestReviseAttempt &&
      latestReviseAttempt.id !== activeResultStep?.id &&
      (latestReviseAttempt.status === "failed" ||
        latestReviseAttempt.status === "unconfirmed" ||
        latestReviseAttempt.status === "stopped") ? (
        <StepPayloadNotice step={latestReviseAttempt} dictionary={ui.dictionary} zh={zh} />
      ) : null}

      <SourceMaterialsPanel
        mode="single"
        draft={draft}
        styles={styles}
        busy={busy}
        zh={zh}
        markKinds={["lock"]}
        showTemplatePicker
        sourceNote={tWork(zh, "materials.parentUnchanged")}
        onChange={onChange}
        ui={ui}
      />

      {/* Strictly two text boxes: 要留住的 + 想变的方向 + direction chips */}
      <div className="space-y-1.5">
        <SectionHeader title={tWork(zh, "branch.keepHeading")} />
        <Textarea
          rows={2}
          disabled={busy}
          value={draft.keep ?? ""}
          onChange={(e) => onChange({ ...draft, keep: e.target.value })}
          placeholder={tWork(zh, "branch.keepPlaceholder")}
          className="bg-muted/50 text-[15px] leading-[22px]"
        />
      </div>

      <div className="space-y-2">
        <SectionHeader
          title={tWork(zh, "branch.directionHeading")}
          hint={
            resultSteps.length > 0
              ? tWork(zh, "branch.branchCount", { count: resultSteps.length })
              : undefined
          }
        />
        <Textarea
          ref={directionRef}
          rows={2}
          disabled={busy}
          value={effectiveDirection}
          onChange={(e) => updateDirection(e.target.value)}
          placeholder={tWork(zh, "branch.directionPlaceholder")}
          className={cn(
            "bg-muted/50 text-[15px] leading-[22px]",
            directionHighlighted && "ring-2 ring-primary",
          )}
        />
        <div className="flex flex-wrap gap-1.5">
          {chips.map((chip) => {
            const active = effectiveDirection.includes(chip);
            return (
              <button
                key={chip}
                type="button"
                disabled={busy}
                aria-pressed={active}
                onClick={() => handleDirectionChip(chip)}
                className={cn(
                  "inline-flex h-[30px] items-center rounded-lg px-2.5 text-[13px] font-medium transition-colors",
                  active
                    ? "bg-primary/15 text-primary"
                    : "bg-muted text-foreground hover:bg-accent",
                )}
              >
                {chip}
              </button>
            );
          })}
        </div>
      </div>
    </div>
  );
}
