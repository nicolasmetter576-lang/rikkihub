import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import {
  ChevronDown,
  ChevronRight,
  ChevronUp,
  RefreshCw,
} from "lucide-react";

import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import { cn } from "~/lib/utils";
import type { DistillStyleSummary } from "@overlay/lib/distill-types";
import {
  createEmptyForgeDraft,
  forgeApi,
  type ForgeChoice,
  type ForgeDraft,
  type ForgeEvidence,
  type ForgeItem,
  type ForgeSource,
  type ForgeStep,
  type ForgeWorkBindings,
} from "@overlay/lib/distill-session";
import { assessForgeStep } from "@overlay/lib/distill-session";
import { SourceMaterialsPanel, TaskBankPanel } from "./forge-work-materials";
import { ResultEditorPanel } from "./forge-work-results";
import {
  DetailMapView,
  EvidenceListView,
  findActiveAnalysisStep,
  findActiveResultStep,
  findLatestAttemptStep,
  findResultSteps,
  formatAllowedDetails,
  FreshnessBanner,
  getLatestAttemptsByUnit,
  InlineErrorCard,
  makeForgeChoice,
  makeForgeSource,
  resolveBlockNameById,
  resolveErrorPresentation,
  SectionHeader,
  SegmentSwitch,
  selectResultStepInWork,
  sourceDisplayName,
  StepPayloadNotice,
  StepRoundBar,
  translateStepStatus,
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

function formatShortUpdatedAt(ts: number, zh: boolean): string {
  if (!ts) return "";
  try {
    return new Intl.DateTimeFormat(zh ? "zh-CN" : "en-US", {
      month: "numeric",
      day: "numeric",
      hour: "2-digit",
      minute: "2-digit",
    }).format(new Date(ts));
  } catch {
    return "";
  }
}

// ============================================================================
// 7. BLEND (合炼)
// ============================================================================

function ProseTechnique({ item, zh }: { item: ForgeItem; zh: boolean }) {
  const category = item.details.targetTitle || tWork(zh, "common.unclassifiedBlock");
  const quotes = item.evidence.filter((ev) => ev.start >= 0 && ev.quote.trim());
  return (
    <div className="space-y-1 text-sm leading-relaxed break-words select-text">
      <div className="flex flex-wrap items-baseline gap-x-2">
        {item.title && item.title !== category && item.title !== item.proposal ? (
          <span className="font-semibold">{item.title}</span>
        ) : null}
        <span className="text-xs text-muted-foreground">{category}</span>
      </div>
      <p className="whitespace-pre-wrap">{item.proposal}</p>
      {quotes.length > 0 ? (
        <p className="font-serif whitespace-pre-wrap text-muted-foreground">「{quotes[0].quote}」</p>
      ) : null}
      {quotes.length > 1 ? (
        <details className="group/quotes">
          <summary className="cursor-pointer list-none py-1 text-xs text-primary">
            <span className="group-open/quotes:hidden">
              {tWork(zh, "blend.proseMore", { count: quotes.length - 1 })}
            </span>
            <span className="hidden group-open/quotes:inline">{tWork(zh, "common.collapse")}</span>
          </summary>
          {quotes.slice(1).map((ev, i) => (
            <p key={i} className="font-serif whitespace-pre-wrap text-muted-foreground">「{ev.quote}」</p>
          ))}
        </details>
      ) : null}
      {quotes.length < item.evidence.length ? (
        <p className="text-xs text-muted-foreground">{tWork(zh, "common.unverifiedQuote")}</p>
      ) : null}
    </div>
  );
}

function BlendProseSummary({
  steps, analysis, latestAnalysis, ui, zh,
}: Pick<SharedMethodProps, "steps" | "ui" | "zh"> & {
  analysis: ForgeStep | null;
  latestAnalysis: ForgeStep | undefined;
}) {
  const batches = React.useMemo(() => {
    const attempts = getLatestAttemptsByUnit(steps, ["extract_prose"]);
    const latest = attempts.at(-1);
    const extracting = latest && latest.seq > (latestAnalysis?.seq ?? -1) && analysis?.id === latestAnalysis?.id;
    const selected = extracting ? null : analysis ?? latestAnalysis;
    const runId = selected?.runId ?? latest?.runId;
    const current = attempts.filter((step) => step.runId === runId);
    const ids = new Set(selected?.proseStepIds?.length
      ? selected.proseStepIds : current.flatMap((step) => step.proseStepIds ?? []));
    const batchIndex = (step: ForgeStep) => Number(step.unitKey.match(/:b(\d+)/)?.[1] ?? 0);
    return attempts.filter((s) => s.runId === runId || ids.has(s.id))
      .sort((a, b) => (a.source ?? 0) - (b.source ?? 0) || batchIndex(a) - batchIndex(b));
  }, [steps, analysis, latestAnalysis]);
  if (batches.length === 0) return null;

  const groups = new Map<number, { step: ForgeStep; item: ForgeItem }[]>();
  let count = 0;
  for (const step of batches) {
    if (step.status !== "done" && step.status !== "partial") continue;
    for (const item of step.output?.items ?? []) {
      const source = step.source ?? Number(item.details.source);
      const group = groups.get(source) ?? [];
      group.push({ step, item });
      groups.set(source, group);
      count++;
    }
  }
  const issue = batches.find((s) => ["partial", "failed", "stopped", "unconfirmed"].includes(s.status));
  const running = batches.some((s) => ["queued", "running", "stopping"].includes(s.status));
  const loading = batches.some((s) => ["done", "partial"].includes(s.status) && !s.output);
  const inspect = issue ?? (!count && !loading && !running ? batches[0] : null);
  return (
    <div className="space-y-1">
      {count > 0 ? (
        <details key={batches[0].id} className="group/prose border-t">
          <summary className="flex min-h-10 cursor-pointer items-center gap-2 text-sm font-medium">
            {tWork(zh, "blend.proseTitle")}
            <span className="ml-auto text-xs text-muted-foreground">
              {running ? tWork(zh, "common.status.running") : loading ? tWork(zh, "common.loading") : null}
            </span>
            <span className="text-muted-foreground">{tWork(zh, "blend.proseCount", { count })}</span>
            <ChevronDown className="size-4 group-open/prose:rotate-180" />
          </summary>
          {Array.from(groups, ([source, items]) => (
            <div key={source} className="space-y-3 pb-2">
              {groups.size > 1 ? (
                <div className="text-xs font-medium text-primary">
                  {items[0].item.details.sourceTitle || tWork(zh, "common.sourceFallback", { n: source })}
                </div>
              ) : null}
              {items.map(({ step, item }) => (
                <ProseTechnique key={`${step.id}:${item.id}`} item={item} zh={zh} />
              ))}
            </div>
          ))}
        </details>
      ) : null}
      {issue && issue.status !== "partial" ? (
        <StepPayloadNotice step={issue} dictionary={ui.dictionary} zh={zh} />
      ) : null}
      {inspect ? (
        <button type="button" className="flex min-h-9 w-full items-center justify-between gap-2 text-left text-sm"
          onClick={() => ui.inspectStep(inspect.id)}>
          {tWork(zh, count ? "common.status.partial" : "blend.proseEmpty")}
          <span className="shrink-0 text-xs text-primary">{tWork(zh, "blend.proseDetails")}</span>
        </button>
      ) : null}
    </div>
  );
}

export function BlendWorkspace({
  draft,
  styles,
  steps,
  busy,
  zh,
  onChange,
  onCommand,
  onFreeBlend,
  onTrial,
  ui,
}: SharedMethodProps) {
  const analysisSteps = React.useMemo(
    () => getLatestAttemptsByUnit(steps, ["analyze_blend"]),
    [steps],
  );
  const resultSteps = React.useMemo(() => findResultSteps(steps), [steps]);
  const inputWork = ui.workFor(null);

  const [selectedAnalysisId, setSelectedAnalysisId] = React.useState<string | null>(null);
  const [minorOpen, setMinorOpen] = React.useState(false);
  const [compatibleOpen, setCompatibleOpen] = React.useState(false);
  const [highlightedMajorId, setHighlightedMajorId] = React.useState<string | null>(null);
  const majorCardRefs = React.useRef<Map<string, HTMLDivElement>>(new Map());

  const latestAnalysisAttempt = React.useMemo(
    () => findLatestAttemptStep(steps, ["analyze_blend"], selectedAnalysisId),
    [selectedAnalysisId, steps],
  );
  const activeAnalysisStep = React.useMemo(
    () => findActiveAnalysisStep(steps, draft, ["analyze_blend"], selectedAnalysisId),
    [draft, selectedAnalysisId, steps],
  );
  const activeResultStep = React.useMemo(
    () => findActiveResultStep(steps, draft, inputWork.selectedStepId),
    [draft, inputWork.selectedStepId, steps],
  );

  const analysisAssessment = React.useMemo(
    () => assessForgeStep(activeAnalysisStep),
    [activeAnalysisStep],
  );

  const items = activeAnalysisStep?.output?.items ?? [];
  const majorItems = items.filter((it) => it.kind === "major");
  const minorItems = items.filter((it) => it.kind === "minor");
  const compatibleItems = items.filter((it) => it.kind === "compatible");
  const unassignedItems = items.filter((it) => it.kind === "unassigned");

  const getDecision = (stepId: string, itemId: string): ForgeChoice | undefined =>
    draft.choices.find((c) => (c.stepId ?? "") === stepId && c.id === itemId);

  const setDecision = (
    stepId: string,
    itemId: string,
    choice: "keep_primary" | "adopt" | "custom" | "skip",
    comment?: string,
  ) => {
    const existing = getDecision(stepId, itemId);
    const others = draft.choices.filter(
      (c) => !((c.stepId ?? "") === stepId && c.id === itemId),
    );
    const nextChoice = makeForgeChoice({
      id: itemId,
      stepId,
      choice,
      comment: comment !== undefined ? comment : (existing?.comment ?? ""),
    });
    onChange({ ...draft, choices: [...others, nextChoice] });
  };

  const unresolvedMajors = React.useMemo(() => {
    if (!activeAnalysisStep) return [];
    return majorItems.filter((item) => {
      const dec = getDecision(activeAnalysisStep.id, item.id);
      if (!dec) return true;
      if (dec.choice === "custom" && !(dec.comment ?? "").trim()) return true;
      return false;
    });
  }, [activeAnalysisStep, draft.choices, majorItems]);

  const decidedMajorCount = majorItems.length - unresolvedMajors.length;

  // Missing target ("decision", itemId) scrolls directly to that conflict card!
  React.useEffect(() => {
    if (ui.missingTarget?.sectionId !== "decision") return;
    const targetId = ui.missingTarget.itemId || unresolvedMajors[0]?.id || majorItems[0]?.id;
    if (targetId) {
      const node = majorCardRefs.current.get(targetId);
      node?.scrollIntoView({ behavior: "smooth", block: "center" });
      setHighlightedMajorId(targetId);
      const timer = window.setTimeout(() => setHighlightedMajorId(null), 2000);
      ui.consumeTarget();
      return () => window.clearTimeout(timer);
    }
    ui.consumeTarget();
    return undefined;
  }, [majorItems, ui, unresolvedMajors]);

  const activeRoundIndex = activeAnalysisStep
    ? analysisSteps.findIndex((s) => s.id === activeAnalysisStep.id)
    : -1;
  const showingPreviousRound = Boolean(
    latestAnalysisAttempt &&
      activeAnalysisStep &&
      latestAnalysisAttempt.id !== activeAnalysisStep.id,
  );

  // Helper: find other items sharing target blocks when user considers/selects "skip".
  const getAffectedSkipItems = (current: ForgeItem): ForgeItem[] => {
    const targetSet = new Set(current.targets ?? []);
    if (targetSet.size === 0) return [];
    return [...majorItems, ...minorItems].filter(
      (other) =>
        other.id !== current.id &&
        (other.targets ?? []).some((t) => targetSet.has(t)),
    );
  };

  return (
    <div className="space-y-4">
      {/* 同页切换「以一份为主 / 按份数混配」 */}
      <SegmentSwitch
        value="primary"
        onChange={(next) => {
          if (next === "ratio") onFreeBlend();
        }}
        options={[
          { value: "primary", label: tWork(zh, "blend.segPrimary") },
          { value: "ratio", label: tWork(zh, "blend.segRatio") },
        ]}
      />

      {/* Result first if available */}
      {activeResultStep ? (
        <ResultEditorPanel
          method="blend"
          draft={draft}
          styles={styles}
          steps={steps}
          activeStep={activeResultStep}
          resultSteps={resultSteps}
          busy={busy}
          zh={zh}
          reportTabLabel={tWork(zh, "result.tabReport")}
          allowOriginalCompare
          onSelectResultStep={(id) => selectResultStepInWork(ui, draft.resultId, id)}
          onChangeDraft={onChange}
          onCommand={onCommand}
          onTrial={onTrial}
          ui={ui}
        />
      ) : null}

      <SourceMaterialsPanel
        mode="multi"
        draft={draft}
        styles={styles}
        busy={busy}
        zh={zh}
        showPrimaryBadge
        allowNonStyleKinds={["prose", "prompt", "text"]}
        markKinds={["lock"]}
        showMaterialRef
        showTemplatePicker
        onChange={onChange}
        ui={ui}
      />

      <div className="space-y-1.5">
        <SectionHeader title={tWork(zh, "blend.guidanceHeading")} />
        <Input
          value={draft.direction ?? ""}
          disabled={busy}
          onChange={(e) => onChange({ ...draft, direction: e.target.value })}
          placeholder={tWork(zh, "blend.guidancePlaceholder")}
          className="h-9 bg-muted/50 text-xs"
        />
      </div>

      <BlendProseSummary
        steps={steps}
        analysis={activeAnalysisStep}
        latestAnalysis={analysisSteps.at(-1)}
        ui={ui}
        zh={zh}
      />

      {/* Freshness notice explaining what changed while keeping old analysis usable */}
      <FreshnessBanner
        freshness={ui.freshness}
        blocks={activeResultStep?.original?.blocks}
        tasks={draft.tasks}
        zh={zh}
      />

      {/* Finding B: Always show current attempt status if latest attempt failed/stopped/unconfirmed */}
      {showingPreviousRound && latestAnalysisAttempt ? (
        <StepPayloadNotice step={latestAnalysisAttempt} dictionary={ui.dictionary} zh={zh} />
      ) : null}

      {/* Latest attempt failed with no prior usable analysis */}
      {!activeAnalysisStep && latestAnalysisAttempt ? (
        <StepPayloadNotice step={latestAnalysisAttempt} dictionary={ui.dictionary} zh={zh} />
      ) : null}

      {/* Conflict resolution — side-by-side cards */}
      {activeAnalysisStep ? (
        <div className="space-y-3 pt-1">
          <SectionHeader
            title={tWork(zh, "blend.conflictsHeading")}
            hint={
              showingPreviousRound && activeRoundIndex >= 0
                ? tWork(zh, "common.prevRoundLabel", { n: activeRoundIndex + 1 })
                : majorItems.length > 0
                  ? `${decidedMajorCount}/${majorItems.length}`
                  : undefined
            }
          />

          <StepRoundBar
            zh={zh}
            steps={analysisSteps}
            activeStepId={activeAnalysisStep.id}
            onSelect={(id) => setSelectedAnalysisId(id)}
          />

          <StepPayloadNotice step={activeAnalysisStep} dictionary={ui.dictionary} zh={zh} />

          {majorItems.length > 0 ? (
            <div className="space-y-5">
              {majorItems.map((item) => {
                const dec = getDecision(activeAnalysisStep.id, item.id);
                const question = item.details?.question || item.title;
                const evs = item.evidence ?? [];

                // Group evidence by source index (1-based) so each side displays its real sample or verified quote.
                const bySource = new Map<number, ForgeEvidence[]>();
                for (const ev of evs) {
                  const key = ev.source > 0 ? ev.source : 1;
                  const list = bySource.get(key) ?? [];
                  list.push(ev);
                  bySource.set(key, list);
                }
                const sourceNumbers = Array.from(bySource.keys()).sort((a, b) => a - b);
                const incomingSourceNums = sourceNumbers.filter((n) => n !== 1);
                const isMultiIncoming = incomingSourceNums.length > 1;
                const affectedOnSkip = getAffectedSkipItems(item);
                const targetBlockNames = (item.targets ?? [])
                  .map((tid) => resolveBlockNameById(tid, activeResultStep?.original?.blocks, zh))
                  .join("、");

                return (
                  <div
                    key={item.id}
                    ref={(el) => {
                      if (el) majorCardRefs.current.set(item.id, el);
                      else majorCardRefs.current.delete(item.id);
                    }}
                    className={cn(
                      "space-y-2 rounded-lg transition-colors",
                      highlightedMajorId === item.id &&
                        "bg-primary/[0.06] ring-1 ring-primary/40 px-2 py-1.5 -mx-2",
                    )}
                  >
                    <h4 className="text-[15px] leading-[21px] font-semibold text-foreground">
                      {question}
                    </h4>

                    {item.reason ? (
                      <p className="text-xs leading-relaxed text-muted-foreground">
                        {item.reason}
                      </p>
                    ) : null}

                    {/* Side-by-side clickable columns matching app.js .two */}
                    {sourceNumbers.length > 0 ? (
                      <div
                        className={cn(
                          "grid gap-1.5",
                          sourceNumbers.length === 2
                            ? "grid-cols-1 sm:grid-cols-2"
                            : "grid-cols-1 sm:grid-cols-2 lg:grid-cols-3",
                        )}
                      >
                        {sourceNumbers.map((srcNum) => {
                          const srcIdx = srcNum - 1;
                          const srcObj =
                            srcIdx >= 0 && srcIdx < draft.sources.length
                              ? draft.sources[srcIdx]
                              : null;
                          const srcName = srcObj
                            ? sourceDisplayName(srcObj, styles, srcIdx, zh)
                            : tWork(zh, "common.sourceFallback", { n: srcNum });
                          const sideEvs = bySource.get(srcNum) ?? [];
                          const sampleEv = sideEvs.find((e) => Boolean(e.sample?.trim()));
                          const verifiedQuoteEv = sideEvs.find(
                            (e) => (e.start ?? -1) >= 0 && Boolean(e.quote?.trim()),
                          );
                          const fallbackQuoteEv = sideEvs.find((e) => Boolean(e.quote?.trim()));

                          const displayText =
                            sampleEv?.sample?.trim() ||
                            verifiedQuoteEv?.quote?.trim() ||
                            fallbackQuoteEv?.quote?.trim() ||
                            sideEvs.find((e) => Boolean(e.finding?.trim()))?.finding?.trim() ||
                            "";
                          const isVerifiedQuoteOnly = !sampleEv && Boolean(verifiedQuoteEv);
                          const isUnverifiedQuoteOnly =
                            !sampleEv && !verifiedQuoteEv && Boolean(fallbackQuoteEv);

                          const isPrimarySide = srcNum === 1;
                          const specificCustomValue = `${tWork(zh, "blend.adoptSpecificPrefix", {
                            source: srcName,
                          })}${displayText}`;

                          const isSelected = isPrimarySide
                            ? dec?.choice === "keep_primary"
                            : !isMultiIncoming
                              ? dec?.choice === "adopt"
                              : dec?.choice === "custom" &&
                                (dec.comment ?? "").startsWith(
                                  tWork(zh, "blend.adoptSpecificPrefix", { source: srcName }),
                                );

                          const handleSideClick = () => {
                            if (busy) return;
                            const sel = window.getSelection()?.toString();
                            if (sel && sel.length > 0) return;
                            if (isPrimarySide) {
                              setDecision(activeAnalysisStep.id, item.id, "keep_primary");
                            } else if (!isMultiIncoming) {
                              setDecision(activeAnalysisStep.id, item.id, "adopt");
                            } else {
                              // Design Boundary D #2: multi-source records the chosen side in custom!
                              setDecision(
                                activeAnalysisStep.id,
                                item.id,
                                "custom",
                                specificCustomValue,
                              );
                            }
                          };

                          return (
                            <div
                              key={srcNum}
                              role="button"
                              tabIndex={0}
                              aria-pressed={isSelected}
                              onClick={handleSideClick}
                              onKeyDown={(e) => {
                                if (e.key === "Enter" || e.key === " ") {
                                  e.preventDefault();
                                  handleSideClick();
                                }
                              }}
                              className={cn(
                                "flex cursor-pointer flex-col rounded-lg border-t-[2.5px] px-2.5 py-2.5 text-left transition-colors",
                                isSelected
                                  ? "border-t-primary bg-primary/[0.08]"
                                  : "border-t-transparent bg-muted/35 hover:bg-muted/60",
                              )}
                            >
                              <div className="mb-1 flex items-center gap-1.5 text-xs font-medium text-primary">
                                <span>{srcName}</span>
                                {isVerifiedQuoteOnly ? (
                                  <span className="text-[11px] font-normal text-muted-foreground">
                                    · {tWork(zh, "common.originalQuoteTag")}
                                  </span>
                                ) : isUnverifiedQuoteOnly ? (
                                  <span className="text-[11px] font-normal text-muted-foreground">
                                    · {tWork(zh, "common.unverifiedQuote")}
                                  </span>
                                ) : null}
                              </div>
                              <span className="font-serif text-[14.5px] leading-[23px] whitespace-pre-wrap break-words select-text text-foreground">
                                {displayText || tWork(zh, "common.noText")}
                              </span>
                            </div>
                          );
                        })}
                      </div>
                    ) : null}

                    {/* Show explicit adoptable proposal card when proposal exists and multi-source or no incoming side */}
                    {item.proposal?.trim() && (isMultiIncoming || incomingSourceNums.length === 0) ? (
                      <button
                        type="button"
                        disabled={busy}
                        aria-pressed={dec?.choice === "adopt"}
                        onClick={() => setDecision(activeAnalysisStep.id, item.id, "adopt")}
                        className={cn(
                          "block w-full rounded-lg border-l-[3px] px-3 py-2 text-left text-xs transition-colors",
                          dec?.choice === "adopt"
                            ? "border-l-primary bg-primary/[0.08]"
                            : "border-l-transparent bg-muted/35 hover:bg-muted/60",
                        )}
                      >
                        <div className="mb-0.5 font-medium text-primary">
                          {tWork(zh, "blend.adoptProposalLabel")}
                        </div>
                        <p className="text-[14px] leading-[22px] whitespace-pre-wrap break-words select-text text-foreground">
                          {item.proposal}
                        </p>
                      </button>
                    ) : null}

                    <DetailMapView
                      details={item.details}
                      dictionary={ui.dictionary}
                      method="blend"
                      stepKind={activeAnalysisStep.kind}
                      itemKind={item.kind}
                      zh={zh}
                    />

                    {/* Secondary actions matching app.js .pf: 我来写 / 都不要 */}
                    <div className="flex flex-wrap items-center gap-4 pt-0.5 text-[13px] font-medium">
                      <button
                        type="button"
                        disabled={busy}
                        onClick={() => setDecision(activeAnalysisStep.id, item.id, "custom")}
                        className={cn(
                          dec?.choice === "custom"
                            ? "text-primary"
                            : "text-muted-foreground hover:text-foreground",
                        )}
                      >
                        {tWork(zh, "blend.writeOwn")}
                      </button>
                      <button
                        type="button"
                        disabled={busy}
                        onClick={() => setDecision(activeAnalysisStep.id, item.id, "skip")}
                        className={cn(
                          dec?.choice === "skip"
                            ? "text-primary"
                            : "text-muted-foreground hover:text-foreground",
                        )}
                      >
                        {tWork(zh, "blend.skipBoth")}
                      </button>
                    </div>

                    {dec?.choice === "custom" ? (
                      <Textarea
                        rows={2}
                        disabled={busy}
                        value={dec.comment ?? ""}
                        onChange={(e) =>
                          setDecision(
                            activeAnalysisStep.id,
                            item.id,
                            "custom",
                            e.target.value,
                          )
                        }
                        placeholder={tWork(zh, "blend.customPlaceholder")}
                        className="bg-muted/50 text-xs leading-relaxed"
                      />
                    ) : null}

                    {/* Explicit warning when skip preserves whole block & affects sibling items */}
                    {dec?.choice === "skip" || affectedOnSkip.length > 0 ? (
                      dec?.choice === "skip" ? (
                        <div className="space-y-0.5 rounded-lg bg-muted/50 px-3 py-2 text-xs text-muted-foreground">
                          <p className="text-foreground">
                            {tWork(zh, "blend.skipWholeBlockNotice", {
                              blocks: targetBlockNames || tWork(zh, "common.untitledBlock"),
                            })}
                          </p>
                          {affectedOnSkip.length > 0 ? (
                            <p>
                              {tWork(zh, "blend.skipAffectsOthers", {
                                titles: affectedOnSkip.map((a) => a.title).join("、"),
                              })}
                            </p>
                          ) : null}
                        </div>
                      ) : null
                    ) : null}
                  </div>
                );
              })}
            </div>
          ) : (
            <p className="text-xs text-muted-foreground">
              {analysisAssessment.canConcludeEmpty ||
              (analysisAssessment.canUseAnalysis && !analysisAssessment.incomplete)
                ? tWork(zh, "blend.noMajorConflicts")
                : analysisAssessment.incomplete
                  ? tWork(zh, "common.incompleteAnalysis")
                  : tWork(zh, "common.noVerifiableConclusion")}
            </p>
          )}

          {/* Minor nuances (collapsible row) */}
          {minorItems.length > 0 ? (
            <div className="border-t border-border/80 pt-1">
              <button
                type="button"
                aria-expanded={minorOpen}
                onClick={() => setMinorOpen((v) => !v)}
                className="flex min-h-[42px] w-full items-center justify-between gap-2 text-sm"
              >
                <span className="text-foreground">
                  {tWork(zh, "blend.minorHeading", { count: minorItems.length })}
                </span>
                <span className="flex items-center gap-1 text-xs text-muted-foreground">
                  <span>{tWork(zh, "blend.minorHint")}</span>
                  {minorOpen ? <ChevronUp className="size-4" /> : <ChevronRight className="size-4" />}
                </span>
              </button>

              {minorOpen ? (
                <div className="divide-y divide-border/70 pb-2">
                  {minorItems.map((item) => {
                    const dec = getDecision(activeAnalysisStep.id, item.id);
                    return (
                      <div key={item.id} className="space-y-1.5 py-2.5 text-xs">
                        <div className="flex flex-wrap items-baseline justify-between gap-2">
                          <span className="text-sm font-semibold text-foreground">
                            {item.title}
                          </span>
                          <span className="text-[11px] text-muted-foreground">
                            {dec
                              ? tWork(zh, "blend.minorOverridden")
                              : tWork(zh, "blend.minorDefault")}
                          </span>
                        </div>
                        {item.reason ? (
                          <p className="text-muted-foreground">{item.reason}</p>
                        ) : null}
                        <DetailMapView
                          details={item.details}
                          dictionary={ui.dictionary}
                          method="blend"
                          stepKind={activeAnalysisStep.kind}
                          itemKind={item.kind}
                          zh={zh}
                        />
                        <div className="flex flex-wrap gap-1.5 pt-0.5">
                          {(
                            [
                              ["keep_primary", tWork(zh, "materials.primaryTag")],
                              ["adopt", tWork(zh, "blend.adoptProposalLabel")],
                              ["custom", tWork(zh, "blend.writeOwn")],
                              ["skip", tWork(zh, "blend.skipBoth")],
                            ] as const
                          ).map(([val, label]) => (
                            <button
                              key={val}
                              type="button"
                              disabled={busy}
                              aria-pressed={dec?.choice === val}
                              onClick={() => setDecision(activeAnalysisStep.id, item.id, val)}
                              className={cn(
                                "inline-flex h-7 items-center rounded-md px-2 text-xs font-medium transition-colors",
                                dec?.choice === val
                                  ? "bg-primary/15 text-primary"
                                  : "bg-muted text-muted-foreground hover:text-foreground",
                              )}
                            >
                              {label}
                            </button>
                          ))}
                        </div>
                        {dec?.choice === "custom" ? (
                          <Input
                            value={dec.comment ?? ""}
                            disabled={busy}
                            onChange={(e) =>
                              setDecision(
                                activeAnalysisStep.id,
                                item.id,
                                "custom",
                                e.target.value,
                              )
                            }
                            placeholder={tWork(zh, "blend.customPlaceholder")}
                            className="h-8 bg-muted/50 text-xs"
                          />
                        ) : null}
                      </div>
                    );
                  })}
                </div>
              ) : null}
            </div>
          ) : null}

          {/* Compatible & unassigned items row matching app.js */}
          {compatibleItems.length > 0 || unassignedItems.length > 0 ? (
            <div className="border-t border-border/80 pt-1">
              <button
                type="button"
                aria-expanded={compatibleOpen}
                onClick={() => setCompatibleOpen((v) => !v)}
                className="flex min-h-[42px] w-full items-center justify-between gap-2 text-sm"
              >
                <span className="text-foreground">
                  {tWork(zh, "blend.compatibleHeading", {
                    count: compatibleItems.length + unassignedItems.length,
                  })}
                </span>
                <span className="flex items-center gap-1 text-xs text-muted-foreground">
                  <span>{tWork(zh, "blend.minorHint")}</span>
                  {compatibleOpen ? (
                    <ChevronUp className="size-4" />
                  ) : (
                    <ChevronRight className="size-4" />
                  )}
                </span>
              </button>
              {compatibleOpen ? (
                <div className="space-y-2 pb-2 text-xs">
                  {compatibleItems.map((it) => (
                    <div key={it.id} className="space-y-0.5 py-1">
                      <div className="font-medium text-foreground">{it.title}</div>
                      {it.reason ? <p className="text-muted-foreground">{it.reason}</p> : null}
                    </div>
                  ))}
                  {unassignedItems.map((it) => (
                    <div key={it.id} className="space-y-0.5 border-t border-border/50 pt-1.5">
                      <div className="font-medium text-foreground">{it.title}</div>
                      {it.reason ? <p className="text-muted-foreground">{it.reason}</p> : null}
                    </div>
                  ))}
                </div>
              ) : null}
            </div>
          ) : null}
        </div>
      ) : null}
    </div>
  );
}

// ============================================================================
// 8. COMPARE (对炼)
// ============================================================================

export function CompareWorkspace({
  draft,
  styles,
  steps,
  busy,
  zh,
  onChange,
  onCommand,
  ui,
}: SharedMethodProps) {
  const compareSteps = React.useMemo(
    () => getLatestAttemptsByUnit(steps, ["compare"]),
    [steps],
  );
  const writeSteps = React.useMemo(
    () =>
      steps.filter(
        (s) =>
          s.kind === "write" ||
          s.kind === "rewrite" ||
          s.kind === "write_original",
      ),
    [steps],
  );

  const inputWork = ui.workFor(null);
  const activeView: "analysis" | "trial" = inputWork.activeTab === 1 ? "trial" : "analysis";

  const [selectedCompareId, setSelectedCompareId] = React.useState<string | null>(null);
  const [selectedDimFilter, setSelectedDimFilter] = React.useState<string>("all");
  const [expandedDimIds, setExpandedDimIds] = React.useState<Set<string>>(() => new Set());
  const [colPair, setColPair] = React.useState<[number, number]>([0, 1]);

  // Transfer destination state (real Blend sessions, zero manual ID inputs!)
  const [transferMode, setTransferMode] = React.useState<"new" | "existing">("new");
  const [selectedPrimaryStyleId, setSelectedPrimaryStyleId] = React.useState<string>("");
  const [selectedBlendId, setSelectedBlendId] = React.useState<string>("");
  const [existingBlendPrimaryId, setExistingBlendPrimaryId] = React.useState<string>("");

  const latestCompareAttempt = React.useMemo(
    () => findLatestAttemptStep(steps, ["compare"], selectedCompareId),
    [selectedCompareId, steps],
  );
  const activeCompareStep = React.useMemo(
    () => findActiveAnalysisStep(steps, draft, ["compare"], selectedCompareId),
    [draft, selectedCompareId, steps],
  );

  const compareWork = activeCompareStep ? ui.workFor(activeCompareStep.id) : inputWork;
  const transferIds = compareWork.transferIds;
  const transferSet = React.useMemo(() => new Set(transferIds), [transferIds]);

  const dimItems: ForgeItem[] = React.useMemo(() => {
    const all = activeCompareStep?.output?.items ?? [];
    const dims = all.filter((it) => it.kind === "dimension");
    return dims.length > 0 ? dims : all;
  }, [activeCompareStep]);

  // Keep colPair in bounds if sources shrink.
  const leftIdx = Math.min(colPair[0], Math.max(0, draft.sources.length - 1));
  const rightIdx =
    draft.sources.length > 1
      ? Math.min(colPair[1], draft.sources.length - 1) === leftIdx
        ? (leftIdx + 1) % draft.sources.length
        : Math.min(colPair[1], draft.sources.length - 1)
      : 0;

  // Query real Blend sessions when user checks at least one dimension and picks "existing".
  const blendSessionsQuery = useQuery({
    queryKey: ["distill", "forge", "blend-transfer-targets"],
    queryFn: ({ signal }) => forgeApi.library({ method: "blend" }, { signal }),
    enabled: transferIds.length > 0 && transferMode === "existing",
    retry: false,
    staleTime: 15_000,
  });
  const blendSessions = blendSessionsQuery.data?.sessions ?? [];

  const targetBlendSessionQuery = useQuery({
    queryKey: ["distill", "forge", "blend-transfer-detail", selectedBlendId],
    queryFn: ({ signal }) => forgeApi.get(selectedBlendId, { signal }),
    enabled: transferIds.length > 0 && transferMode === "existing" && Boolean(selectedBlendId),
    retry: false,
    staleTime: 5_000,
  });
  const targetBlendSession = targetBlendSessionQuery.data ?? null;
  const targetBlendNeedsPrimary = Boolean(
    targetBlendSession &&
      ((targetBlendSession.draft.sources[0]?.kind ?? "style") !== "style" ||
        !targetBlendSession.draft.sources[0]?.styleId?.trim()),
  );

  // Default primary for new Blend = first valid style in sources that still exists in library and isn't cross-session step-bound.
  const defaultNewPrimarySource = React.useMemo<ForgeSource | null>(() => {
    for (const src of draft.sources) {
      if ((src.kind ?? "style") !== "style") continue;
      const sid = src.styleId?.trim();
      if (!sid || src.stepId) continue;
      if (styles.some((s) => s.id === sid)) return src;
    }
    return null;
  }, [draft.sources, styles]);

  const toggleTransferDim = (dimId: string) => {
    if (!activeCompareStep) return;
    const next = new Set(transferSet);
    if (next.has(dimId)) next.delete(dimId);
    else next.add(dimId);
    ui.updateWork(activeCompareStep.id, (w) => ({
      ...w,
      transferIds: Array.from(next),
    }));
  };

  const executeTransfer = () => {
    if (!activeCompareStep || transferIds.length === 0) return;

    if (transferMode === "existing" && selectedBlendId) {
      if (!targetBlendSession) return;
      if (targetBlendNeedsPrimary) {
        const picked = styles.find((s) => s.id === existingBlendPrimaryId);
        if (!picked) return;
        const primarySrc = makeForgeSource({
          kind: "style",
          styleId: picked.id,
          revision: picked.revision,
          name: picked.name,
          blockIds: null,
        });
        onCommand("transfer", {
          stepId: activeCompareStep.id,
          itemIds: transferIds,
          targetId: targetBlendSession.summary.id,
          targetRevision: targetBlendSession.summary.revision,
          draft: createEmptyForgeDraft({ sources: [primarySrc] }),
        });
      } else {
        onCommand("transfer", {
          stepId: activeCompareStep.id,
          itemIds: transferIds,
          targetId: targetBlendSession.summary.id,
          targetRevision: targetBlendSession.summary.revision,
        });
      }
      return;
    }

    // New Blend session with explicit primary style (preserving versionId/candidateId/blockIds/ranges!)
    let primarySource: ForgeSource | null = null;
    if (selectedPrimaryStyleId) {
      const fromCompare = draft.sources.find(
        (s) => (s.kind ?? "style") === "style" && s.styleId === selectedPrimaryStyleId && !s.stepId,
      );
      if (fromCompare) {
        primarySource = fromCompare;
      } else {
        const summary = styles.find((s) => s.id === selectedPrimaryStyleId);
        if (summary) {
          primarySource = makeForgeSource({
            kind: "style",
            styleId: summary.id,
            revision: summary.revision,
            name: summary.name,
            blockIds: null,
          });
        }
      }
    } else {
      primarySource = defaultNewPrimarySource;
    }

    if (!primarySource) return;
    onCommand("transfer", {
      stepId: activeCompareStep.id,
      itemIds: transferIds,
      draft: createEmptyForgeDraft({ sources: [primarySource] }),
    });
  };

  // Trial task selection stored under activeCompareStep (or null) to align with shell activeWork.
  const compareTaskWorkKey = activeCompareStep?.id ?? null;
  const compareTaskWork = ui.workFor(compareTaskWorkKey);
  const selectedTaskIds = React.useMemo<Set<string>>(() => {
    if (compareTaskWork.retestTaskIds !== null) {
      return new Set(compareTaskWork.retestTaskIds);
    }
    return new Set(draft.tasks.map((t) => t.id));
  }, [compareTaskWork.retestTaskIds, draft.tasks]);

  const handleSelectedTaskIdsChange = (next: Set<string>) => {
    const arr = Array.from(next);
    ui.updateWork(compareTaskWorkKey, (w) => ({ ...w, retestTaskIds: arr }));
    if (compareTaskWorkKey !== null) {
      ui.updateWork(null, (w) => ({ ...w, retestTaskIds: arr }));
    }
  };

  const trialsByTask = React.useMemo(() => {
    const map = new Map<string, ForgeStep[]>();
    for (const ws of writeSteps) {
      const tid = ws.taskId ?? "default";
      const list = map.get(tid) ?? [];
      list.push(ws);
      map.set(tid, list);
    }
    return Array.from(map.entries());
  }, [writeSteps]);

  const visibleDims =
    selectedDimFilter === "all"
      ? dimItems
      : dimItems.filter((d) => d.id === selectedDimFilter);

  const canSendExplicitTransfer =
    transferIds.length > 0 &&
    (transferMode === "new"
      ? Boolean(selectedPrimaryStyleId || defaultNewPrimarySource)
      : Boolean(
          targetBlendSession && (!targetBlendNeedsPrimary || Boolean(existingBlendPrimaryId)),
        ));

  return (
    <div className="space-y-4">
      {/* Latest attempt error card at top (matches app.js case 7 when network drops!) */}
      {latestCompareAttempt &&
      (latestCompareAttempt.status === "failed" ||
        latestCompareAttempt.status === "unconfirmed" ||
        latestCompareAttempt.status === "stopped") ? (
        <StepPayloadNotice step={latestCompareAttempt} dictionary={ui.dictionary} zh={zh} />
      ) : null}

      <SourceMaterialsPanel
        mode="multi"
        draft={draft}
        styles={styles}
        busy={busy}
        zh={zh}
        title={tWork(zh, "materials.titleCompare")}
        addLabel={tWork(zh, "materials.addAnother")}
        allowNonStyleKinds={[]}
        markKinds={[]}
        onChange={onChange}
        ui={ui}
      />

      {/* Compare focus direction */}
      <div className="space-y-1.5">
        <SectionHeader title={tWork(zh, "compare.guidanceHeading")} />
        <Input
          value={draft.direction ?? ""}
          disabled={busy}
          onChange={(e) => onChange({ ...draft, direction: e.target.value })}
          placeholder={tWork(zh, "compare.guidancePlaceholder")}
          className="h-9 bg-muted/50 text-xs"
        />
      </div>

      {/* Analysis vs Same-Task Trial segmented switch synced to WorkCopy.activeTab */}
      <SegmentSwitch
        value={activeView}
        onChange={(next) =>
          ui.updateWork(null, (w) => ({ ...w, activeTab: next === "trial" ? 1 : 0 }))
        }
        options={[
          { value: "analysis", label: tWork(zh, "compare.segAnalysis") },
          { value: "trial", label: tWork(zh, "compare.segTrial") },
        ]}
      />

      {activeView === "analysis" ? (
        activeCompareStep ? (
          <div className="space-y-3">
            <SectionHeader
              title={tWork(zh, "compare.diffHeading")}
              hint={tWork(zh, "compare.diffHint")}
            />

            <StepRoundBar
              zh={zh}
              steps={compareSteps}
              activeStepId={activeCompareStep.id}
              onSelect={(id) => setSelectedCompareId(id)}
            />

            <StepPayloadNotice step={activeCompareStep} dictionary={ui.dictionary} zh={zh} />

            {/* Column switcher when comparing 3+ styles */}
            {draft.sources.length > 2 ? (
              <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
                <span>{tWork(zh, "compare.compareColumns")}</span>
                <select
                  value={leftIdx}
                  onChange={(e) => setColPair([Number(e.target.value), rightIdx])}
                  className="h-7 rounded-md border border-input bg-background px-2 text-xs text-foreground"
                >
                  {draft.sources.map((src, idx) => (
                    <option key={idx} value={idx}>
                      {sourceDisplayName(src, styles, idx, zh)}
                    </option>
                  ))}
                </select>
                <span>×</span>
                <select
                  value={rightIdx}
                  onChange={(e) => setColPair([leftIdx, Number(e.target.value)])}
                  className="h-7 rounded-md border border-input bg-background px-2 text-xs text-foreground"
                >
                  {draft.sources.map((src, idx) => (
                    <option key={idx} value={idx}>
                      {sourceDisplayName(src, styles, idx, zh)}
                    </option>
                  ))}
                </select>
              </div>
            ) : null}

            {/* Dimension filter chips (All + each dimension) */}
            {dimItems.length > 1 ? (
              <div className="flex flex-wrap gap-1.5">
                <button
                  type="button"
                  aria-pressed={selectedDimFilter === "all"}
                  onClick={() => setSelectedDimFilter("all")}
                  className={cn(
                    "inline-flex h-[30px] items-center rounded-lg px-2.5 text-xs font-medium transition-colors",
                    selectedDimFilter === "all"
                      ? "bg-primary/15 text-primary"
                      : "bg-muted text-muted-foreground hover:text-foreground",
                  )}
                >
                  {tWork(zh, "compare.allDimensions")}
                </button>
                {dimItems.map((dim) => (
                  <button
                    key={dim.id}
                    type="button"
                    aria-pressed={selectedDimFilter === dim.id}
                    onClick={() => setSelectedDimFilter(dim.id)}
                    className={cn(
                      "inline-flex h-[30px] items-center rounded-lg px-2.5 text-xs font-medium transition-colors",
                      selectedDimFilter === dim.id
                        ? "bg-primary/15 text-primary"
                        : "bg-muted text-muted-foreground hover:text-foreground",
                    )}
                  >
                    {dim.title}
                  </button>
                ))}
              </div>
            ) : null}

            {dimItems.length === 0 ? (
              <p className="text-xs text-muted-foreground">
                {activeCompareStep.output?.text || tWork(zh, "compare.noDimensions")}
              </p>
            ) : (
              <div className="divide-y divide-border/80">
                {visibleDims.map((dim) => {
                  const checked = transferSet.has(dim.id);
                  const detailsExpanded = expandedDimIds.has(dim.id);
                  const pairIndices =
                    draft.sources.length >= 2 ? [leftIdx, rightIdx] : [0];

                  return (
                    <div key={dim.id} className="space-y-1.5 py-3 first:pt-0">
                      <div className="flex items-start gap-2.5">
                        <Checkbox
                          checked={checked}
                          disabled={busy}
                          className="mt-0.5"
                          onCheckedChange={() => toggleTransferDim(dim.id)}
                        />
                        <div className="min-w-0 flex-1 space-y-1.5">
                          <div className="flex flex-wrap items-baseline justify-between gap-2">
                            <button
                              type="button"
                              onClick={() => toggleTransferDim(dim.id)}
                              className="text-left text-[15px] leading-[21px] font-semibold text-foreground"
                            >
                              {dim.title}
                            </button>
                            <button
                              type="button"
                              onClick={() =>
                                setExpandedDimIds((prev) => {
                                  const next = new Set(prev);
                                  if (next.has(dim.id)) next.delete(dim.id);
                                  else next.add(dim.id);
                                  return next;
                                })
                              }
                              className="text-xs text-muted-foreground hover:text-primary"
                            >
                              {detailsExpanded
                                ? tWork(zh, "temper.hideDetails")
                                : tWork(zh, "temper.showDetails")}
                            </button>
                          </div>

                          {/* Side-by-side quotes matching app.js case 7 */}
                          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
                            {pairIndices.map((sIdx) => {
                              const srcObj = draft.sources[sIdx];
                              const srcName = srcObj
                                ? sourceDisplayName(srcObj, styles, sIdx, zh)
                                : tWork(zh, "common.sourceFallback", { n: sIdx + 1 });
                              const evs = (dim.evidence ?? []).filter(
                                (e) => e.source === sIdx + 1,
                              );
                              const firstEv = evs[0];
                              const isUnverified =
                                Boolean(firstEv) && (firstEv.start ?? -1) < 0;
                              const snippet =
                                firstEv?.quote?.trim() || firstEv?.finding?.trim() || "";

                              return (
                                <div key={sIdx} className="min-w-0 space-y-0.5">
                                  <div className="flex items-center gap-1.5 text-xs text-muted-foreground">
                                    <span>{srcName}</span>
                                    {isUnverified ? (
                                      <span className="text-[11px]">
                                        · {tWork(zh, "common.unverifiedQuote")}
                                      </span>
                                    ) : null}
                                  </div>
                                  <p className="text-[14px] leading-[21px] whitespace-pre-wrap break-words select-text text-foreground">
                                    {snippet || (
                                      <span className="text-muted-foreground">
                                        {tWork(zh, "common.notCovered")}
                                      </span>
                                    )}
                                  </p>
                                </div>
                              );
                            })}
                          </div>

                          {detailsExpanded ? (
                            <div className="space-y-1.5 pt-1 text-xs">
                              {dim.reason ? (
                                <p className="leading-relaxed text-muted-foreground">
                                  {dim.reason}
                                </p>
                              ) : null}
                              <DetailMapView
                                details={dim.details}
                                dictionary={ui.dictionary}
                                method="compare"
                                stepKind={activeCompareStep.kind}
                                itemKind={dim.kind}
                                zh={zh}
                              />
                            </div>
                          ) : null}
                        </div>
                      </div>
                    </div>
                  );
                })}
              </div>
            )}

            {/* Real Blend target chooser when items are checked (NO raw ID or revision inputs!) */}
            {transferIds.length > 0 ? (
              <div className="space-y-2.5 rounded-lg bg-muted/40 p-3 text-xs">
                <SectionHeader
                  title={tWork(zh, "compare.transferHeading")}
                  className="pt-0"
                />
                <SegmentSwitch
                  value={transferMode}
                  onChange={setTransferMode}
                  options={[
                    { value: "new", label: tWork(zh, "compare.transferNew") },
                    { value: "existing", label: tWork(zh, "compare.transferExisting") },
                  ]}
                />

                {transferMode === "new" ? (
                  <div className="space-y-1.5">
                    <label className="block text-muted-foreground">
                      {defaultNewPrimarySource
                        ? tWork(zh, "compare.transferPrimaryLabel")
                        : tWork(zh, "compare.transferNeedPrimary")}
                    </label>
                    <select
                      aria-label={tWork(zh, "compare.transferPrimaryLabel")}
                      value={selectedPrimaryStyleId || defaultNewPrimarySource?.styleId || ""}
                      disabled={busy}
                      onChange={(e) => setSelectedPrimaryStyleId(e.target.value)}
                      className="h-9 w-full rounded-lg border border-input bg-background px-2.5 text-sm text-foreground"
                    >
                      <option value="">{tWork(zh, "materials.pickStylePlaceholder")}</option>
                      {styles.map((st) => (
                        <option key={st.id} value={st.id}>
                          {st.name}
                        </option>
                      ))}
                    </select>
                  </div>
                ) : (
                  <div className="space-y-2">
                    {blendSessionsQuery.isError ? (
                      <div className="flex items-center justify-between gap-2 text-muted-foreground">
                        <span>{tWork(zh, "common.loadFailed")}</span>
                        <button
                          type="button"
                          onClick={() => void blendSessionsQuery.refetch()}
                          className="font-medium text-primary hover:underline"
                        >
                          {tWork(zh, "common.retry")}
                        </button>
                      </div>
                    ) : blendSessionsQuery.isLoading && blendSessions.length === 0 ? (
                      <p className="text-muted-foreground">{tWork(zh, "common.loading")}</p>
                    ) : blendSessions.length === 0 ? (
                      <p className="text-muted-foreground">
                        {tWork(zh, "compare.transferExistingEmpty")}
                      </p>
                    ) : (
                      <select
                        aria-label={tWork(zh, "compare.transferPickExisting")}
                        value={selectedBlendId}
                        disabled={busy}
                        onChange={(e) => {
                          setSelectedBlendId(e.target.value);
                          setExistingBlendPrimaryId("");
                        }}
                        className="h-9 w-full rounded-lg border border-input bg-background px-2.5 text-sm text-foreground"
                      >
                        <option value="">{tWork(zh, "compare.transferPickExisting")}</option>
                        {blendSessions.map((sess) => {
                          const time = formatShortUpdatedAt(sess.updatedAt, zh);
                          return (
                            <option key={sess.id} value={sess.id}>
                              {sess.title || tWork(zh, "methods.blend.name")}
                              {time ? ` · ${time}` : ""}
                            </option>
                          );
                        })}
                      </select>
                    )}

                    {targetBlendSessionQuery.isError ? (
                      <div className="flex items-center justify-between gap-2 text-muted-foreground">
                        <span>{tWork(zh, "common.loadFailed")}</span>
                        <button
                          type="button"
                          onClick={() => void targetBlendSessionQuery.refetch()}
                          className="font-medium text-primary hover:underline"
                        >
                          {tWork(zh, "common.retry")}
                        </button>
                      </div>
                    ) : null}

                    {targetBlendNeedsPrimary ? (
                      <div className="space-y-1">
                        <p className="text-muted-foreground">
                          {tWork(zh, "compare.transferExistingNoPrimary")}
                        </p>
                        <select
                          value={existingBlendPrimaryId}
                          disabled={busy}
                          onChange={(e) => setExistingBlendPrimaryId(e.target.value)}
                          className="h-9 w-full rounded-lg border border-input bg-background px-2.5 text-sm text-foreground"
                        >
                          <option value="">{tWork(zh, "materials.pickStylePlaceholder")}</option>
                          {styles.map((st) => (
                            <option key={st.id} value={st.id}>
                              {st.name}
                            </option>
                          ))}
                        </select>
                      </div>
                    ) : null}
                  </div>
                )}

                <div className="flex flex-wrap items-center justify-between gap-2 pt-0.5">
                  <span className="text-[11px] text-muted-foreground">
                    {tWork(zh, "compare.transferNote")}
                  </span>
                  <Button
                    type="button"
                    size="sm"
                    variant="secondary"
                    disabled={busy || !canSendExplicitTransfer}
                    onClick={executeTransfer}
                    className="h-8 px-3 text-xs font-medium"
                  >
                    {tWork(zh, "compare.transferSendNow", { count: transferIds.length })}
                  </Button>
                </div>
              </div>
            ) : null}
          </div>
        ) : null
      ) : (
        /* Controlled same-task trial view */
        <div className="space-y-4">
          <TaskBankPanel
            draft={draft}
            styleId={draft.sources[0]?.styleId ?? null}
            selectedTaskIds={selectedTaskIds}
            onSelectedTaskIdsChange={handleSelectedTaskIdsChange}
            busy={busy}
            zh={zh}
            title={tWork(zh, "tasks.titleTrial")}
            onChange={onChange}
            ui={ui}
          />

          {trialsByTask.length > 0 ? (
            <div className="space-y-4">
              {trialsByTask.map(([tid, taskWrites]) => {
                const task = draft.tasks.find((t) => t.id === tid);
                return (
                  <div
                    key={tid}
                    className="space-y-2 border-t border-border/70 pt-3 first:border-t-0 first:pt-0"
                  >
                    <div className="flex flex-wrap items-baseline justify-between gap-2">
                      <div className="space-y-0.5">
                        <div className="text-[14.5px] font-semibold text-foreground">
                          {task?.title || tWork(zh, "tasks.title")}
                        </div>
                        {task?.prompt ? (
                          <p className="text-xs text-muted-foreground">{task.prompt}</p>
                        ) : null}
                      </div>
                      {tid !== "default" ? (
                        <button
                          type="button"
                          disabled={busy}
                          onClick={() =>
                            onCommand("runs", { action: "rewrite", taskIds: [tid] })
                          }
                          className="inline-flex items-center gap-1 text-xs font-medium text-primary hover:underline disabled:opacity-50"
                        >
                          <RefreshCw className="size-3" />
                          {tWork(zh, "common.rewriteOnce")}
                        </button>
                      ) : null}
                    </div>

                    <div className="grid grid-cols-1 gap-3 md:grid-cols-2">
                      {taskWrites.map((ws) => {
                        const srcIdx = (ws.source ?? 1) - 1;
                        const name =
                          srcIdx >= 0 && srcIdx < draft.sources.length
                            ? sourceDisplayName(draft.sources[srcIdx], styles, srcIdx, zh)
                            : tWork(zh, "common.sourceFallback", { n: ws.source ?? 1 });
                        const isFailed =
                          ws.status === "failed" ||
                          ws.status === "unconfirmed" ||
                          ws.status === "stopped";

                        return (
                          <div key={ws.id} className="space-y-1.5 rounded-lg bg-muted/35 p-3">
                            <div className="flex items-center justify-between gap-2 text-xs">
                              <span className="font-semibold text-foreground">{name}</span>
                              <span className="text-[11px] text-muted-foreground">
                                {translateStepStatus(ws.status, zh)}
                              </span>
                            </div>
                            {ws.output?.text ? (
                              <div className="max-h-80 overflow-y-auto font-serif text-[15.5px] leading-[26px] whitespace-pre-wrap break-words select-text text-foreground">
                                {ws.output.text}
                              </div>
                            ) : isFailed ? (
                              <InlineErrorCard
                                error={resolveErrorPresentation(ws, ui.dictionary, zh)}
                                zh={zh}
                              />
                            ) : (
                              <p className="text-xs text-muted-foreground">
                                {tWork(zh, "common.noText")}
                              </p>
                            )}
                          </div>
                        );
                      })}
                    </div>
                  </div>
                );
              })}
            </div>
          ) : null}
        </div>
      )}
    </div>
  );
}

// ============================================================================
// 9. TEMPER (淬炼)
// ============================================================================

export function TemperWorkspace({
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
  const diagnoseSteps = React.useMemo(
    () => getLatestAttemptsByUnit(steps, ["diagnose"]),
    [steps],
  );
  const writeSteps = React.useMemo(
    () => steps.filter((s) => s.kind === "write" || s.kind === "rewrite"),
    [steps],
  );
  const resultSteps = React.useMemo(() => findResultSteps(steps), [steps]);

  const inputWork = ui.workFor(null);
  const [selectedDiagId, setSelectedDiagId] = React.useState<string | null>(null);
  const [expandedFindingIds, setExpandedFindingIds] = React.useState<Set<string>>(() => new Set());
  const findingsRef = React.useRef<HTMLDivElement | null>(null);
  const syncedGenStepIdsRef = React.useRef<Set<string>>(new Set());

  const findingHighlighted = useMissingTarget(ui, "finding", findingsRef);

  // Auto-load missing tasks from generate_tasks steps without overwriting user edits.
  React.useEffect(() => {
    const genSteps = steps.filter(
      (s) =>
        s.kind === "generate_tasks" &&
        (s.status === "done" || s.status === "partial") &&
        (s.output?.tasks?.length ?? 0) > 0,
    );
    const additions = [];
    const existingIds = new Set(draft.tasks.map((t) => t.id));
    for (const gs of genSteps) {
      if (syncedGenStepIdsRef.current.has(gs.id)) continue;
      syncedGenStepIdsRef.current.add(gs.id);
      for (const task of gs.output?.tasks ?? []) {
        if (task.id && !existingIds.has(task.id)) {
          existingIds.add(task.id);
          additions.push(task);
        }
      }
    }
    if (additions.length > 0) {
      onChange({ ...draft, tasks: [...draft.tasks, ...additions] });
    }
  }, [draft, onChange, steps]);

  const latestDiagAttempt = React.useMemo(
    () => findLatestAttemptStep(steps, ["diagnose"], selectedDiagId),
    [selectedDiagId, steps],
  );
  const activeDiagStep = React.useMemo(
    () => findActiveAnalysisStep(steps, draft, ["diagnose"], selectedDiagId),
    [draft, selectedDiagId, steps],
  );
  const activeResultStep = React.useMemo(
    () => findActiveResultStep(steps, draft, inputWork.selectedStepId),
    [draft, inputWork.selectedStepId, steps],
  );

  const diagAssessment = React.useMemo(
    () => assessForgeStep(activeDiagStep),
    [activeDiagStep],
  );

  const diagWork = activeDiagStep ? ui.workFor(activeDiagStep.id) : inputWork;

  // Task selection for initial stress-test (persisted in inputWork.retestTaskIds).
  const selectedTaskIds = React.useMemo<Set<string>>(() => {
    if (inputWork.retestTaskIds !== null) {
      return new Set(inputWork.retestTaskIds);
    }
    return new Set(draft.tasks.map((t) => t.id));
  }, [draft.tasks, inputWork.retestTaskIds]);

  const handleSelectedTaskIdsChange = (next: Set<string>) => {
    ui.updateWork(null, (w) => ({ ...w, retestTaskIds: Array.from(next) }));
  };

  // Approved finding IDs & retest task IDs persisted per diagnosis step in WorkCopy (never auto-approved!).
  const approvedSet = React.useMemo(
    () => new Set(diagWork.approvedIds),
    [diagWork.approvedIds],
  );
  const retestSet = React.useMemo<Set<string>>(() => {
    if (diagWork.retestTaskIds !== null) {
      return new Set(diagWork.retestTaskIds);
    }
    return new Set(draft.tasks.map((t) => t.id));
  }, [diagWork.retestTaskIds, draft.tasks]);

  const toggleApproved = (findingId: string) => {
    if (!activeDiagStep) return;
    const next = new Set(approvedSet);
    if (next.has(findingId)) next.delete(findingId);
    else next.add(findingId);
    ui.updateWork(activeDiagStep.id, (w) => ({
      ...w,
      approvedIds: Array.from(next),
    }));
  };

  const setRetestTasks = (nextIds: string[]) => {
    if (!activeDiagStep) return;
    ui.updateWork(activeDiagStep.id, (w) => ({
      ...w,
      retestTaskIds: nextIds,
    }));
  };

  const findings: ForgeItem[] = React.useMemo(() => {
    const items = activeDiagStep?.output?.items ?? [];
    const list = items.filter((it) => it.kind === "finding");
    return list.length > 0 ? list : items;
  }, [activeDiagStep]);

  // Pair baseline writes vs retest writes strictly by taskId and result step reference.
  const beforeAfterByTask = React.useMemo(() => {
    const resultIdx = activeResultStep
      ? steps.findIndex((s) => s.id === activeResultStep.id)
      : -1;
    const rows: Array<{
      taskId: string;
      title: string;
      prompt: string;
      beforeStep: ForgeStep | null;
      afterStep: ForgeStep | null;
    }> = [];

    const taskIds = new Set<string>();
    for (const t of draft.tasks) taskIds.add(t.id);
    for (const ws of writeSteps) {
      if (ws.taskId) taskIds.add(ws.taskId);
    }

    for (const tid of taskIds) {
      const task = draft.tasks.find((t) => t.id === tid);
      const matching = writeSteps
        .map((ws) => ({ ws, idx: steps.findIndex((s) => s.id === ws.id) }))
        .filter(({ ws }) => ws.taskId === tid);

      let beforeStep: ForgeStep | null = null;
      let afterStep: ForgeStep | null = null;

      for (const { ws, idx } of matching) {
        const isRetest =
          (activeResultStep && ws.parentId === activeResultStep.id) ||
          (resultIdx >= 0 && idx > resultIdx && ws.source === 0);
        if (isRetest) {
          afterStep = ws;
        } else {
          beforeStep = ws;
        }
      }

      if (beforeStep || afterStep) {
        rows.push({
          taskId: tid,
          title: task?.title || tWork(zh, "tasks.title"),
          prompt: task?.prompt || "",
          beforeStep,
          afterStep,
        });
      }
    }
    return rows;
  }, [activeResultStep, draft.tasks, steps, writeSteps, zh]);

  const completedBaselineCount = beforeAfterByTask.filter(
    (r) => r.beforeStep?.status === "done",
  ).length;
  const interruptedBaselineCount = beforeAfterByTask.filter(
    (r) => r.beforeStep && r.beforeStep.status !== "done",
  ).length;

  const activeDiagIndex = activeDiagStep
    ? diagnoseSteps.findIndex((s) => s.id === activeDiagStep.id)
    : -1;
  const showingPreviousRound = Boolean(
    latestDiagAttempt && activeDiagStep && latestDiagAttempt.id !== activeDiagStep.id,
  );

  return (
    <div className="space-y-4">
      {/* Revised candidate style first when present (with original vs new block diff inside) */}
      {activeResultStep ? (
        <ResultEditorPanel
          method="temper"
          draft={draft}
          styles={styles}
          steps={steps}
          activeStep={activeResultStep}
          resultSteps={resultSteps}
          busy={busy}
          zh={zh}
          trialTabLabel={tWork(zh, "result.tabTrial")}
          allowOriginalCompare
          onSelectResultStep={(id) => selectResultStepInWork(ui, draft.resultId, id)}
          onChangeDraft={onChange}
          onCommand={onCommand}
          onTrial={onTrial}
          ui={ui}
        />
      ) : null}

      <SourceMaterialsPanel
        mode="single"
        draft={draft}
        styles={styles}
        busy={busy}
        zh={zh}
        markKinds={["lock"]}
        onChange={onChange}
        ui={ui}
      />

      <TaskBankPanel
        draft={draft}
        styleId={draft.sources[0]?.styleId ?? null}
        selectedTaskIds={selectedTaskIds}
        onSelectedTaskIdsChange={handleSelectedTaskIdsChange}
        busy={busy}
        zh={zh}
        title={tWork(zh, "tasks.title")}
        onChange={onChange}
        ui={ui}
      />

      {/* Freshness banner */}
      <FreshnessBanner
        freshness={ui.freshness}
        blocks={activeResultStep?.original?.blocks}
        tasks={draft.tasks}
        zh={zh}
      />

      {/* Finding B: Latest attempt status if failed/stopped/unconfirmed */}
      {showingPreviousRound && latestDiagAttempt ? (
        <StepPayloadNotice step={latestDiagAttempt} dictionary={ui.dictionary} zh={zh} />
      ) : null}
      {!activeDiagStep && latestDiagAttempt ? (
        <StepPayloadNotice step={latestDiagAttempt} dictionary={ui.dictionary} zh={zh} />
      ) : null}

      {/* Clean diagnosis findings (Problem + Quote + Proposal + 1-line plain reason) */}
      {activeDiagStep ? (
        <div
          ref={findingsRef}
          className={cn(
            "space-y-3 rounded-lg pt-1 transition-colors",
            findingHighlighted && "bg-primary/[0.06] ring-1 ring-primary/40 px-2 py-1.5 -mx-2",
          )}
        >
          <SectionHeader
            title={
              completedBaselineCount > 0
                ? tWork(zh, "temper.findingsHeading", {
                    tested: completedBaselineCount,
                    count: findings.length,
                  })
                : tWork(zh, "temper.findingsHeadingPlain", { count: findings.length })
            }
            hint={
              showingPreviousRound && activeDiagIndex >= 0
                ? tWork(zh, "common.prevRoundLabel", { n: activeDiagIndex + 1 })
                : interruptedBaselineCount > 0
                  ? tWork(zh, "temper.interruptedNote", { count: interruptedBaselineCount })
                  : undefined
            }
          />

          <StepRoundBar
            zh={zh}
            steps={diagnoseSteps}
            activeStepId={activeDiagStep.id}
            onSelect={(id) => setSelectedDiagId(id)}
          />

          <StepPayloadNotice step={activeDiagStep} dictionary={ui.dictionary} zh={zh} />

          {/* Only announce zero findings when assessment confirms complete empty conclusion AND tasks were tested! */}
          {findings.length === 0 ? (
            <p className="text-xs text-muted-foreground">
              {diagAssessment.canConcludeEmpty && completedBaselineCount > 0
                ? tWork(zh, "temper.noFindingsTested", { count: completedBaselineCount })
                : diagAssessment.incomplete
                  ? tWork(zh, "common.incompleteAnalysis")
                  : tWork(zh, "common.noVerifiableConclusion")}
            </p>
          ) : (
            <div className="divide-y divide-border/80">
              {findings.map((finding) => {
                const approved = approvedSet.has(finding.id);
                const expanded = expandedFindingIds.has(finding.id);
                const evs = finding.evidence ?? [];
                const firstVerified = evs.find(
                  (e) => (e.start ?? -1) >= 0 && Boolean(e.quote?.trim()),
                );
                const firstAnyQuote = firstVerified ?? evs.find((e) => Boolean(e.quote?.trim()));

                // Concise human-readable meta line from the dictionary whitelist
                const allowedDetails = formatAllowedDetails(
                  finding.details,
                  ui.dictionary,
                  "temper",
                  activeDiagStep.kind,
                  finding.kind,
                  zh,
                );
                const summaryLine = allowedDetails.map((d) => d.value).join(" · ");

                return (
                  <div key={finding.id} className="space-y-1.5 py-3 first:pt-0">
                    <div className="flex items-start gap-2.5">
                      <Checkbox
                        checked={approved}
                        disabled={busy}
                        className="mt-0.5"
                        onCheckedChange={() => toggleApproved(finding.id)}
                      />
                      <div className="min-w-0 flex-1 space-y-1">
                        <div className="flex flex-wrap items-baseline justify-between gap-2">
                          <button
                            type="button"
                            onClick={() =>
                              setExpandedFindingIds((prev) => {
                                const next = new Set(prev);
                                if (next.has(finding.id)) next.delete(finding.id);
                                else next.add(finding.id);
                                return next;
                              })
                            }
                            className="text-left text-[15px] leading-[21px] font-semibold text-foreground hover:text-primary"
                          >
                            {finding.title}
                          </button>
                          <button
                            type="button"
                            onClick={() =>
                              setExpandedFindingIds((prev) => {
                                const next = new Set(prev);
                                if (next.has(finding.id)) next.delete(finding.id);
                                else next.add(finding.id);
                                return next;
                              })
                            }
                            className="inline-flex items-center gap-0.5 text-xs text-muted-foreground hover:text-foreground"
                          >
                            <span>
                              {expanded
                                ? tWork(zh, "temper.hideDetails")
                                : tWork(zh, "temper.showDetails")}
                            </span>
                            {expanded ? (
                              <ChevronUp className="size-3.5" />
                            ) : (
                              <ChevronDown className="size-3.5" />
                            )}
                          </button>
                        </div>

                        {firstAnyQuote?.quote ? (
                          <p className="font-serif text-[14.5px] leading-[23px] whitespace-pre-wrap break-words select-text text-muted-foreground">
                            「{firstAnyQuote.quote}」
                            {!firstVerified ? (
                              <span className="ml-1.5 font-sans text-[11px]">
                                ({tWork(zh, "common.unverifiedQuote")})
                              </span>
                            ) : null}
                          </p>
                        ) : null}

                        {finding.proposal ? (
                          <p className="text-[14px] leading-[21px] whitespace-pre-wrap break-words select-text text-foreground">
                            {finding.proposal}
                          </p>
                        ) : null}

                        {summaryLine ? (
                          <p className="text-[12.5px] text-muted-foreground">{summaryLine}</p>
                        ) : null}

                        {expanded ? (
                          <div className="space-y-2 pt-1.5">
                            {finding.reason ? (
                              <p className="text-xs leading-relaxed text-muted-foreground">
                                {finding.reason}
                              </p>
                            ) : null}
                            <DetailMapView
                              details={finding.details}
                              dictionary={ui.dictionary}
                              method="temper"
                              stepKind={activeDiagStep.kind}
                              itemKind={finding.kind}
                              zh={zh}
                            />
                            {evs.length > 1 ? (
                              <EvidenceListView
                                evidence={evs}
                                sources={draft.sources}
                                styles={styles}
                                zh={zh}
                              />
                            ) : null}
                          </div>
                        ) : null}
                      </div>
                    </div>
                  </div>
                );
              })}
            </div>
          )}

          {/* Compact retest scope chips persisted in WorkCopy.retestTaskIds */}
          {draft.tasks.length > 0 ? (
            <div className="space-y-2 border-t border-border/70 pt-2.5 text-xs">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <span className="font-medium text-muted-foreground">
                  {tWork(zh, "temper.retestHeading")}
                </span>
                <div className="flex items-center gap-2">
                  <button
                    type="button"
                    disabled={busy}
                    onClick={() => setRetestTasks(draft.tasks.map((t) => t.id))}
                    className="font-medium text-primary hover:underline"
                  >
                    {tWork(zh, "temper.retestAll")}
                  </button>
                  <button
                    type="button"
                    disabled={busy}
                    onClick={() => setRetestTasks([])}
                    className="text-muted-foreground hover:text-foreground"
                  >
                    {tWork(zh, "temper.retestNone")}
                  </button>
                </div>
              </div>
              <div className="flex flex-wrap gap-1.5">
                {draft.tasks.map((task) => {
                  const checked = retestSet.has(task.id);
                  return (
                    <button
                      key={task.id}
                      type="button"
                      disabled={busy}
                      aria-pressed={checked}
                      onClick={() => {
                        const next = new Set(retestSet);
                        if (next.has(task.id)) next.delete(task.id);
                        else next.add(task.id);
                        setRetestTasks(Array.from(next));
                      }}
                      className={cn(
                        "inline-flex h-[30px] items-center rounded-lg px-2.5 text-xs font-medium transition-colors",
                        checked
                          ? "bg-primary/15 text-primary"
                          : "bg-muted text-muted-foreground hover:text-foreground",
                      )}
                    >
                      {task.title || tWork(zh, "tasks.title")}
                    </button>
                  );
                })}
              </div>
            </div>
          ) : null}
        </div>
      ) : null}

      {/* Before / After trial comparison (strictly paired by taskId & result step) */}
      {beforeAfterByTask.length > 0 ? (
        <div className="space-y-3 pt-1">
          <SectionHeader title={tWork(zh, "temper.beforeAfterHeading")} />

          <div className="space-y-4">
            {beforeAfterByTask.map((row) => {
              const beforeFailed =
                row.beforeStep &&
                (row.beforeStep.status === "failed" ||
                  row.beforeStep.status === "unconfirmed" ||
                  row.beforeStep.status === "stopped");
              const afterFailed =
                row.afterStep &&
                (row.afterStep.status === "failed" ||
                  row.afterStep.status === "unconfirmed" ||
                  row.afterStep.status === "stopped");

              return (
                <div
                  key={row.taskId}
                  className="space-y-2 border-t border-border/70 pt-3 first:border-t-0 first:pt-0"
                >
                  <div className="flex flex-wrap items-baseline justify-between gap-2">
                    <div className="flex flex-wrap items-baseline gap-2">
                      <span className="text-[14.5px] font-semibold text-foreground">
                        {row.title}
                      </span>
                      {row.afterStep ? (
                        <span className="text-xs font-medium text-primary">
                          · {tWork(zh, "temper.retestedTag")}
                        </span>
                      ) : activeResultStep ? (
                        <span className="text-xs text-muted-foreground">
                          · {tWork(zh, "temper.notRetestedTag")}
                        </span>
                      ) : null}
                    </div>
                    <button
                      type="button"
                      disabled={busy}
                      onClick={() =>
                        onCommand("runs", { action: "rewrite", taskIds: [row.taskId] })
                      }
                      className="inline-flex items-center gap-1 text-xs font-medium text-primary hover:underline disabled:opacity-50"
                    >
                      <RefreshCw className="size-3" />
                      {tWork(zh, "common.rewriteOnce")}
                    </button>
                  </div>

                  {row.prompt ? (
                    <p className="text-xs text-muted-foreground">{row.prompt}</p>
                  ) : null}

                  <div className="grid grid-cols-1 gap-3 md:grid-cols-2">
                    <div className="space-y-1.5 rounded-lg bg-muted/35 p-3">
                      <div className="flex items-center justify-between text-xs text-muted-foreground">
                        <span className="font-medium text-foreground">
                          {tWork(zh, "temper.beforeLabel")}
                        </span>
                        {row.beforeStep ? (
                          <span>{translateStepStatus(row.beforeStep.status, zh)}</span>
                        ) : null}
                      </div>
                      {row.beforeStep?.output?.text ? (
                        <div className="max-h-72 overflow-y-auto font-serif text-[15.5px] leading-[26px] whitespace-pre-wrap break-words select-text text-foreground">
                          {row.beforeStep.output.text}
                        </div>
                      ) : beforeFailed && row.beforeStep ? (
                        <InlineErrorCard
                          error={resolveErrorPresentation(row.beforeStep, ui.dictionary, zh)}
                          zh={zh}
                        />
                      ) : (
                        <p className="text-xs text-muted-foreground">
                          {tWork(zh, "common.noText")}
                        </p>
                      )}
                    </div>

                    <div className="space-y-1.5 rounded-lg bg-primary/[0.06] p-3">
                      <div className="flex items-center justify-between text-xs text-muted-foreground">
                        <span className="font-medium text-primary">
                          {tWork(zh, "temper.afterLabel")}
                        </span>
                        {row.afterStep ? (
                          <span>{translateStepStatus(row.afterStep.status, zh)}</span>
                        ) : null}
                      </div>
                      {row.afterStep ? (
                        row.afterStep.output?.text ? (
                          <div className="max-h-72 overflow-y-auto font-serif text-[15.5px] leading-[26px] whitespace-pre-wrap break-words select-text text-foreground">
                            {row.afterStep.output.text}
                          </div>
                        ) : afterFailed ? (
                          <InlineErrorCard
                            error={resolveErrorPresentation(row.afterStep, ui.dictionary, zh)}
                            zh={zh}
                          />
                        ) : (
                          <p className="text-xs text-muted-foreground">
                            {tWork(zh, "common.noText")}
                          </p>
                        )
                      ) : (
                        <p className="py-4 text-center text-xs text-muted-foreground">
                          {activeResultStep
                            ? tWork(zh, "temper.notRetestedHint")
                            : tWork(zh, "temper.waitRetestHint")}
                        </p>
                      )}
                    </div>
                  </div>
                </div>
              );
            })}
          </div>
        </div>
      ) : null}
    </div>
  );
}
