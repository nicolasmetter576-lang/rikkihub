import * as React from "react";
import {
  Check,
  ChevronDown,
  ChevronUp,
  Flame,
  FlaskConical,
  RefreshCw,
  Scale,
  Send,
  ShieldAlert,
} from "lucide-react";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import { cn } from "~/lib/utils";
import type { DistillStyleSummary } from "@overlay/lib/distill-types";
import type {
  ForgeChoice,
  ForgeDraft,
  ForgeItem,
  ForgeStep,
} from "@overlay/lib/distill-session";
import { SourceMaterialsPanel, TaskBankPanel } from "./forge-work-materials";
import { ResultEditorPanel } from "./forge-work-results";
import {
  ActionBar,
  DetailMapView,
  EvidenceListView,
  findActiveAnalysisStep,
  findActiveResultStep,
  makeForgeChoice,
  MethodBanner,
  sourceDisplayName,
  StepPayloadNotice,
  StepRoundBar,
  translateChoiceValue,
  translateStepStatus,
  tx,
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
}

// ============================================================================
// 7. BLEND (合炼) — Primary-style blend + conflicts + decisions + Free Blend link
// ============================================================================

const BLEND_CHOICES: ReadonlyArray<{
  value: "keep_primary" | "adopt" | "custom" | "skip";
  zhLabel: string;
  enLabel: string;
}> = [
  { value: "keep_primary", zhLabel: "沿用主稿", enLabel: "Keep primary" },
  { value: "adopt", zhLabel: "采纳新增", enLabel: "Adopt incoming" },
  { value: "custom", zhLabel: "自己写取舍", enLabel: "Custom rule" },
  { value: "skip", zhLabel: "跳过受影响块", enLabel: "Skip block" },
];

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
}: SharedMethodProps) {
  const analysisSteps = React.useMemo(
    () => steps.filter((s) => s.kind === "analyze_blend"),
    [steps],
  );
  const resultSteps = React.useMemo(
    () => steps.filter((s) => Boolean(s.output?.style)),
    [steps],
  );

  const [selectedAnalysisId, setSelectedAnalysisId] = React.useState<string | null>(null);
  const [selectedResultId, setSelectedResultId] = React.useState<string | null>(null);
  const [minorOpen, setMinorOpen] = React.useState(false);
  const [highlightUnresolved, setHighlightUnresolved] = React.useState(false);
  const majorCardRefs = React.useRef<Map<string, HTMLDivElement>>(new Map());

  const activeAnalysisStep = React.useMemo(
    () => findActiveAnalysisStep(steps, draft, ["analyze_blend"], selectedAnalysisId),
    [draft, selectedAnalysisId, steps],
  );
  const activeResultStep = React.useMemo(
    () => findActiveResultStep(steps, draft, selectedResultId),
    [draft, selectedResultId, steps],
  );

  const items = activeAnalysisStep?.output?.items ?? [];
  const majorItems = items.filter((it) => it.kind === "major");
  const minorItems = items.filter((it) => it.kind === "minor");
  const compatibleItems = items.filter((it) => it.kind === "compatible");
  const unassignedItems = items.filter((it) => it.kind === "unassigned");

  const getDecision = (stepId: string, itemId: string): ForgeChoice | undefined =>
    draft.choices.find((c) => c.stepId === stepId && c.id === itemId);

  const setDecision = (
    stepId: string,
    itemId: string,
    choice: "keep_primary" | "adopt" | "custom" | "skip",
    comment?: string,
  ) => {
    const existing = getDecision(stepId, itemId);
    const others = draft.choices.filter(
      (c) => !(c.stepId === stepId && c.id === itemId),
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

  const handleCompose = (verb: "runs" | "preview") => {
    if (!activeAnalysisStep) return;
    if (unresolvedMajors.length > 0) {
      setHighlightUnresolved(true);
      const first = unresolvedMajors[0];
      const node = majorCardRefs.current.get(first.id);
      node?.scrollIntoView({ behavior: "smooth", block: "center" });
      return;
    }
    setHighlightUnresolved(false);
    onCommand(verb, { action: "compose", stepId: activeAnalysisStep.id });
  };

  const primarySource = draft.sources[0];
  const hasPrimary = Boolean(primarySource?.styleId?.trim());
  const hasIncoming = draft.sources.length >= 2 &&
    draft.sources.slice(1).some((s) => Boolean(s.styleId?.trim() || s.text?.trim()));
  const proseCount = draft.sources.filter((s) => s.kind === "prose" && s.text?.trim()).length;

  return (
    <div className="space-y-4">
      <MethodBanner
        method="blend"
        zh={zh}
        badge={
          primarySource
            ? tx(
                zh,
                `主稿 · ${sourceDisplayName(primarySource, styles, 0, zh)}`,
                `Primary · ${sourceDisplayName(primarySource, styles, 0, zh)}`,
              )
            : tx(zh, "主文风合炼", "Primary-style blend")
        }
        actions={
          <Button
            type="button"
            variant="outline"
            size="sm"
            className="min-h-9 text-xs"
            onClick={onFreeBlend}
          >
            <Flame className="size-3.5 text-amber-700 dark:text-amber-300" />
            {tx(zh, "切换到自由融合", "Free Blend (legacy)")}
          </Button>
        }
      />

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
        minSourcesHint={tx(
          zh,
          "第一份为主稿底稿，其余块在生成时保持完整；可追加多份文风、选段、提示词或小说正文。锁定项优先于所有裁决。",
          "The first source is the primary draft; additional styles, excerpts, prompts, or prose blend into it. Locks always take priority.",
        )}
        onChange={onChange}
      />

      <div className="space-y-1.5 rounded-xl border bg-card p-3.5">
        <label className="block space-y-1 text-xs">
          <span className="font-medium text-muted-foreground">
            {tx(zh, "合炼补充要求（可选）", "Blending guidance (optional)")}
          </span>
          <Input
            value={draft.direction ?? ""}
            disabled={busy}
            onChange={(e) => onChange({ ...draft, direction: e.target.value })}
            placeholder={tx(
              zh,
              "例如：只吸收新增材料的对白节奏，保留主稿的叙述视角",
              "e.g. Absorb only dialogue pacing from incoming sources; preserve primary POV",
            )}
            className="h-9 text-xs"
          />
        </label>
      </div>

      {/* Step 1: Analyze blend */}
      <ActionBar
        zh={zh}
        busy={busy}
        warning={
          !hasPrimary
            ? tx(zh, "请先选择第一份主稿文风。", "Choose a primary style as the first source.")
            : !hasIncoming
              ? tx(zh, "请再添加至少一份要融入的文风、提示词或正文材料。", "Add at least one incoming style, prompt, or prose source.")
              : null
        }
        estimateLabel={
          proseCount > 0
            ? tx(
                zh,
                `预计 ${proseCount} 次正文提炼 + 1 次冲突分析（无重大冲突则自动续生成）`,
                `Estimated: ${proseCount} prose extraction(s) + 1 conflict analysis (auto-composes if no major conflict)`,
              )
            : tx(
                zh,
                "预计 1 次冲突分析（若无重大冲突将自动续生成新稿）",
                "Estimated: 1 conflict analysis (auto-composes if no major conflicts)",
              )
        }
        targetSummary={tx(
          zh,
          `参与材料 ${draft.sources.length} 份 · 锁定 ${draft.marks.length} 处`,
          `${draft.sources.length} source(s) · ${draft.marks.length} lock(s)`,
        )}
        primaryLabel={tx(zh, "分析冲突并合炼", "Analyze & blend")}
        primaryDisabled={!hasPrimary || !hasIncoming}
        onPrimary={() => onCommand("runs", { action: "analyze_blend" })}
        onPreview={() => onCommand("preview", { action: "analyze_blend" })}
        previewDisabled={!hasPrimary || !hasIncoming}
        leftSlot={
          <Button
            type="button"
            variant="ghost"
            size="sm"
            className="min-h-9 px-2 text-xs text-muted-foreground"
            onClick={onFreeBlend}
          >
            {tx(zh, "按权重配比？打开自由融合", "Need weight ratios? Open Free Blend")}
          </Button>
        }
      />

      {/* Step 2: Conflict review & decisions */}
      {activeAnalysisStep ? (
        <div className="space-y-3.5 rounded-xl border bg-card p-3.5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex flex-wrap items-center gap-2">
              <ShieldAlert className="size-4 text-amber-700 dark:text-amber-300" />
              <h3 className="text-sm font-semibold text-foreground">
                {tx(zh, "冲突辨别与取舍", "Conflict review & decisions")}
              </h3>
              <Badge variant="outline" className="text-[11px]">
                {tx(
                  zh,
                  `重大 ${majorItems.length} · 微小 ${minorItems.length} · 相容 ${compatibleItems.length}`,
                  `Major ${majorItems.length} · Minor ${minorItems.length} · Compatible ${compatibleItems.length}`,
                )}
              </Badge>
            </div>
            <Badge variant="outline" className="text-[11px]">
              {translateStepStatus(activeAnalysisStep.status, zh)}
            </Badge>
          </div>

          <StepRoundBar
            zh={zh}
            label={tx(zh, "分析轮次", "Analysis rounds")}
            steps={analysisSteps}
            activeStepId={activeAnalysisStep.id}
            onSelect={(id) => setSelectedAnalysisId(id)}
          />

          <StepPayloadNotice step={activeAnalysisStep} zh={zh} />

          {/* Major conflicts requiring explicit user choice */}
          {majorItems.length > 0 ? (
            <div className="space-y-3">
              <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
                <span className="font-semibold text-amber-800 dark:text-amber-300">
                  {unresolvedMajors.length > 0
                    ? tx(
                        zh,
                        `需要你决定 · 剩余 ${unresolvedMajors.length} / ${majorItems.length} 处重大分歧`,
                        `Decision required · ${unresolvedMajors.length} / ${majorItems.length} unresolved`,
                      )
                    : tx(
                        zh,
                        `全部 ${majorItems.length} 处重大分歧已决`,
                        `All ${majorItems.length} major conflict(s) decided`,
                      )}
                </span>
                <span className="text-[11px] text-muted-foreground">
                  {tx(
                    zh,
                    "未决项不会自动沿用主稿；可明确选择「跳过受影响块」",
                    "Unresolved items never auto-default; pick Skip block if you want to keep it unchanged",
                  )}
                </span>
              </div>

              {majorItems.map((item, idx) => {
                const dec = getDecision(activeAnalysisStep.id, item.id);
                const isUnresolved =
                  !dec || (dec.choice === "custom" && !(dec.comment ?? "").trim());
                const question = item.details?.question || item.title;

                return (
                  <div
                    key={item.id}
                    ref={(el) => {
                      if (el) majorCardRefs.current.set(item.id, el);
                      else majorCardRefs.current.delete(item.id);
                    }}
                    className={cn(
                      "space-y-2.5 rounded-xl border p-3.5 transition-colors",
                      highlightUnresolved && isUnresolved
                        ? "border-amber-500 bg-amber-500/[0.07] ring-2 ring-amber-500/30"
                        : dec && !isUnresolved
                          ? "border-teal-700/35 bg-background"
                          : "border-amber-600/35 bg-background",
                    )}
                  >
                    <div className="flex flex-wrap items-start justify-between gap-2">
                      <div className="space-y-1">
                        <div className="flex flex-wrap items-center gap-1.5">
                          <Badge className="bg-[#a94c27] text-[10px] text-white">
                            {tx(zh, `重大分歧 #${idx + 1}`, `Major #${idx + 1}`)}
                          </Badge>
                          {item.targets && item.targets.length > 0 ? (
                            <span className="text-[11px] text-muted-foreground">
                              {item.targets.join(", ")}
                            </span>
                          ) : null}
                        </div>
                        <h4 className="font-serif text-base font-semibold text-foreground">
                          {question}
                        </h4>
                      </div>
                      {dec && !isUnresolved ? (
                        <Badge variant="secondary" className="text-[11px]">
                          <Check className="size-3 text-teal-700 dark:text-teal-300" />
                          {translateChoiceValue(dec.choice, zh)}
                        </Badge>
                      ) : (
                        <Badge
                          variant="outline"
                          className="border-amber-500/50 text-[11px] text-amber-800 dark:text-amber-300"
                        >
                          {tx(zh, "待决定", "Pending")}
                        </Badge>
                      )}
                    </div>

                    {item.reason ? (
                      <p className="text-xs leading-relaxed text-muted-foreground">
                        {item.reason}
                      </p>
                    ) : null}

                    <EvidenceListView
                      evidence={item.evidence ?? []}
                      sources={draft.sources}
                      styles={styles}
                      zh={zh}
                      showSampleTag
                    />

                    <DetailMapView
                      details={item.details}
                      zh={zh}
                      omitKeys={new Set(["question"])}
                    />

                    {/* Decision buttons */}
                    <div className="grid grid-cols-2 gap-1.5 pt-1 sm:grid-cols-4">
                      {BLEND_CHOICES.map((opt) => {
                        const active = dec?.choice === opt.value;
                        return (
                          <Button
                            key={opt.value}
                            type="button"
                            size="sm"
                            variant={active ? "default" : "outline"}
                            disabled={busy}
                            className={cn(
                              "min-h-9 text-xs",
                              active && "bg-[#13645c] text-white hover:bg-[#0e524b]",
                            )}
                            onClick={() =>
                              setDecision(activeAnalysisStep.id, item.id, opt.value)
                            }
                          >
                            {zh ? opt.zhLabel : opt.enLabel}
                          </Button>
                        );
                      })}
                    </div>

                    {dec?.choice === "custom" ? (
                      <div className="space-y-1">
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
                          placeholder={tx(
                            zh,
                            "写下你的取舍要求（如需逐字不动请另用选段锁定）…",
                            "Write your custom resolution (use a span lock for verbatim preservation)…",
                          )}
                          className="text-xs"
                        />
                      </div>
                    ) : null}
                  </div>
                );
              })}
            </div>
          ) : (
            <p className="rounded-lg border border-teal-700/25 bg-teal-950/[0.04] px-3 py-2 text-xs text-teal-900 dark:bg-teal-900/20 dark:text-teal-200">
              {tx(
                zh,
                "未发现重大分歧，可直接生成或查看已自动生成的新稿。",
                "No major conflicts detected; ready to compose or review the generated draft below.",
              )}
            </p>
          )}

          {/* Minor conflicts (collapsible, overridable) */}
          {minorItems.length > 0 ? (
            <div className="rounded-lg border bg-muted/20 p-2.5">
              <button
                type="button"
                onClick={() => setMinorOpen((v) => !v)}
                className="flex w-full items-center justify-between gap-2 text-left text-xs font-semibold text-teal-800 dark:text-teal-300"
              >
                <span>
                  {tx(
                    zh,
                    `模型已暂选的微小差别（${minorItems.length} 处 · 展开可逐项改判）`,
                    `Model-handled minor nuances (${minorItems.length} · expand to override)`,
                  )}
                </span>
                {minorOpen ? (
                  <ChevronUp className="size-4 shrink-0" />
                ) : (
                  <ChevronDown className="size-4 shrink-0" />
                )}
              </button>
              {minorOpen ? (
                <div className="mt-2.5 space-y-2.5 border-t pt-2.5">
                  {minorItems.map((item) => {
                    const dec = getDecision(activeAnalysisStep.id, item.id);
                    return (
                      <div
                        key={item.id}
                        className="space-y-2 rounded-lg border bg-background p-2.5 text-xs"
                      >
                        <div className="flex flex-wrap items-center justify-between gap-2">
                          <span className="font-semibold text-foreground">{item.title}</span>
                          {dec ? (
                            <Badge variant="secondary" className="text-[10px]">
                              {tx(zh, "已改判：", "Overridden: ")}
                              {translateChoiceValue(dec.choice, zh)}
                            </Badge>
                          ) : (
                            <Badge variant="outline" className="text-[10px]">
                              {tx(zh, "沿用模型暂选", "Model default")}
                            </Badge>
                          )}
                        </div>
                        {item.reason ? (
                          <p className="text-muted-foreground">{item.reason}</p>
                        ) : null}
                        <DetailMapView details={item.details} zh={zh} />
                        <div className="flex flex-wrap gap-1.5">
                          {BLEND_CHOICES.map((opt) => (
                            <Button
                              key={opt.value}
                              type="button"
                              size="sm"
                              variant={dec?.choice === opt.value ? "default" : "outline"}
                              disabled={busy}
                              className={cn(
                                "h-7 px-2 text-[11px]",
                                dec?.choice === opt.value &&
                                  "bg-[#13645c] text-white hover:bg-[#0e524b]",
                              )}
                              onClick={() =>
                                setDecision(activeAnalysisStep.id, item.id, opt.value)
                              }
                            >
                              {zh ? opt.zhLabel : opt.enLabel}
                            </Button>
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
                            placeholder={tx(zh, "写下改判意见…", "Custom override…")}
                            className="h-8 text-xs"
                          />
                        ) : null}
                      </div>
                    );
                  })}
                </div>
              ) : null}
            </div>
          ) : null}

          {/* Compatible & unassigned items */}
          {compatibleItems.length > 0 || unassignedItems.length > 0 ? (
            <div className="grid grid-cols-1 gap-2.5 md:grid-cols-2">
              {compatibleItems.length > 0 ? (
                <div className="space-y-1.5 rounded-lg border bg-muted/15 p-2.5 text-xs">
                  <div className="font-semibold text-teal-800 dark:text-teal-300">
                    {tx(zh, `可直接吸收的相容项（${compatibleItems.length}）`, `Compatible (${compatibleItems.length})`)}
                  </div>
                  {compatibleItems.map((it) => (
                    <div key={it.id} className="rounded border bg-background px-2.5 py-1.5">
                      <div className="font-medium text-foreground">{it.title}</div>
                      {it.reason ? (
                        <p className="mt-0.5 text-[11px] text-muted-foreground">{it.reason}</p>
                      ) : null}
                    </div>
                  ))}
                </div>
              ) : null}

              {unassignedItems.length > 0 ? (
                <div className="space-y-1.5 rounded-lg border border-amber-500/30 bg-amber-500/[0.05] p-2.5 text-xs">
                  <div className="font-semibold text-amber-900 dark:text-amber-300">
                    {tx(zh, `待归类项（${unassignedItems.length}）`, `Unassigned (${unassignedItems.length})`)}
                  </div>
                  {unassignedItems.map((it) => (
                    <div key={it.id} className="rounded border bg-background px-2.5 py-1.5">
                      <div className="font-medium text-foreground">{it.title}</div>
                      {it.reason ? (
                        <p className="mt-0.5 text-[11px] text-muted-foreground">{it.reason}</p>
                      ) : null}
                    </div>
                  ))}
                </div>
              ) : null}
            </div>
          ) : null}

          {/* Compose action bar */}
          <ActionBar
            zh={zh}
            busy={busy}
            warning={
              highlightUnresolved && unresolvedMajors.length > 0
                ? tx(
                    zh,
                    `尚有 ${unresolvedMajors.length} 处重大分歧未决定，请先为每处选择方案（或选「跳过受影响块」）。`,
                    `${unresolvedMajors.length} major conflict(s) still unresolved. Decide each or choose Skip block first.`,
                  )
                : null
            }
            estimateLabel={tx(zh, "预计 1 次合炼成稿请求（仅修改涉及块）", "Estimated: 1 compose request (affected blocks only)")}
            primaryLabel={tx(zh, "按已选方案生成新稿", "Compose with decisions")}
            primaryVariant="ember"
            onPrimary={() => handleCompose("runs")}
            onPreview={() => handleCompose("preview")}
          />
        </div>
      ) : null}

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
          reportTabLabel={tx(zh, "修改说明", "Change notes")}
          allowOriginalCompare
          onSelectResultStep={(id) => setSelectedResultId(id)}
          onChangeDraft={onChange}
          onCommand={onCommand}
          onTrial={onTrial}
        />
      ) : null}
    </div>
  );
}

// ============================================================================
// 8. COMPARE (对炼) — Multi-style dimensions + Controlled trial + Transfer to Blend
// ============================================================================

export function CompareWorkspace({
  draft,
  styles,
  steps,
  busy,
  zh,
  onChange,
  onCommand,
}: SharedMethodProps) {
  const compareSteps = React.useMemo(
    () => steps.filter((s) => s.kind === "compare"),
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

  const [view, setView] = React.useState<"analysis" | "trial">("analysis");
  const [selectedCompareId, setSelectedCompareId] = React.useState<string | null>(null);
  const [activeDimId, setActiveDimId] = React.useState<string | null>(null);
  const [selectedTaskIds, setSelectedTaskIds] = React.useState<Set<string>>(
    () => new Set((draft.tasks ?? []).map((t) => t.id)),
  );
  const [transferTargetId, setTransferTargetId] = React.useState("");
  const [transferTargetRev, setTransferTargetRev] = React.useState("");
  const [showTransferTarget, setShowTransferTarget] = React.useState(false);

  const activeCompareStep = React.useMemo(
    () => findActiveAnalysisStep(steps, draft, ["compare"], selectedCompareId),
    [draft, selectedCompareId, steps],
  );

  const dimItems: ForgeItem[] = React.useMemo(() => {
    const all = activeCompareStep?.output?.items ?? [];
    const dims = all.filter((it) => it.kind === "dimension");
    return dims.length > 0 ? dims : all;
  }, [activeCompareStep]);

  const activeDim = React.useMemo(() => {
    if (dimItems.length === 0) return null;
    if (activeDimId) {
      const found = dimItems.find((d) => d.id === activeDimId);
      if (found) return found;
    }
    return dimItems[0];
  }, [activeDimId, dimItems]);

  const prevTaskCountRef = React.useRef(draft.tasks.length);
  React.useEffect(() => {
    if (draft.tasks.length > prevTaskCountRef.current) {
      setSelectedTaskIds((prev) => {
        const next = new Set(prev);
        for (const t of draft.tasks) next.add(t.id);
        return next;
      });
    }
    prevTaskCountRef.current = draft.tasks.length;
  }, [draft.tasks]);

  const validStyleSources = draft.sources.filter((s) => Boolean(s.styleId?.trim()));
  const hasEnoughSources = validStyleSources.length >= 2;
  const activeTaskIds = draft.tasks
    .filter((t) => selectedTaskIds.has(t.id))
    .map((t) => t.id);
  const estimatedTrialCalls = validStyleSources.length * activeTaskIds.length;

  const triggerTransfer = (itemIds: string[]) => {
    if (!activeCompareStep || itemIds.length === 0) return;
    const cmd: {
      stepId: string;
      itemIds: string[];
      targetId?: string;
      targetRevision?: number;
    } = {
      stepId: activeCompareStep.id,
      itemIds,
    };
    if (transferTargetId.trim()) {
      cmd.targetId = transferTargetId.trim();
      const parsedRev = Number.parseInt(transferTargetRev.trim(), 10);
      if (Number.isFinite(parsedRev) && parsedRev >= 0) {
        cmd.targetRevision = parsedRev;
      }
    }
    onCommand("transfer", cmd);
  };

  // Group write steps by taskId, then by source (1..N)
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

  return (
    <div className="space-y-4">
      <MethodBanner
        method="compare"
        zh={zh}
        badge={tx(
          zh,
          `${validStyleSources.length} 份文风对读`,
          `${validStyleSources.length} style(s)`,
        )}
      />

      <SourceMaterialsPanel
        mode="multi"
        draft={draft}
        styles={styles}
        busy={busy}
        zh={zh}
        allowNonStyleKinds={[]}
        markKinds={[]}
        minSourcesHint={tx(
          zh,
          "请按顺序选择 2 份及以上文风（可分别指定版本、候选与块范围）。仅比较不改稿。",
          "Select 2 or more styles in order (with optional version, candidate, or block scope). Compare never alters styles.",
        )}
        onChange={onChange}
      />

      {/* Analysis vs Same-Task Trial view switch (zero requests on switch) */}
      <div className="grid grid-cols-2 gap-1 rounded-lg bg-muted/60 p-1 text-xs">
        <button
          type="button"
          onClick={() => setView("analysis")}
          className={cn(
            "min-h-9 rounded-md px-3 py-1.5 font-medium transition-colors",
            view === "analysis"
              ? "bg-card text-teal-800 shadow-2xs dark:text-teal-300"
              : "text-muted-foreground hover:text-foreground",
          )}
        >
          {tx(zh, "写法分析（维度报告）", "Style analysis (dimensions)")}
        </button>
        <button
          type="button"
          onClick={() => setView("trial")}
          className={cn(
            "min-h-9 rounded-md px-3 py-1.5 font-medium transition-colors",
            view === "trial"
              ? "bg-card text-teal-800 shadow-2xs dark:text-teal-300"
              : "text-muted-foreground hover:text-foreground",
          )}
        >
          {tx(zh, "同题试写（实证对读）", "Controlled same-task trial")}
        </button>
      </div>

      {view === "analysis" ? (
        <>
          <ActionBar
            zh={zh}
            busy={busy}
            warning={
              !hasEnoughSources
                ? tx(zh, "请至少添加 2 份文风后再开始对炼。", "Add at least 2 styles to compare.")
                : null
            }
            estimateLabel={tx(
              zh,
              `预计 1 次维度对比分析（${validStyleSources.length} 份文风）`,
              `Estimated: 1 comparison analysis (${validStyleSources.length} styles)`,
            )}
            targetSummary={tx(
              zh,
              "先看共性、差异、互斥与独有特征，切换维度不消耗请求",
              "View commonalities, differences, conflicts, and unique traits; switching dimensions uses zero requests",
            )}
            primaryLabel={tx(zh, "开始维度对炼", "Run comparison")}
            primaryDisabled={!hasEnoughSources}
            onPrimary={() => onCommand("runs", { action: "compare" })}
            onPreview={() => onCommand("preview", { action: "compare" })}
            previewDisabled={!hasEnoughSources}
          />

          {activeCompareStep ? (
            <div className="space-y-3 rounded-xl border bg-card p-3.5">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex items-center gap-2">
                  <Scale className="size-4 text-teal-700 dark:text-teal-300" />
                  <h3 className="text-sm font-semibold text-foreground">
                    {tx(zh, "维度对照报告", "Comparison report by dimension")}
                  </h3>
                </div>
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  className="h-7 px-2 text-xs text-muted-foreground"
                  onClick={() => setShowTransferTarget((v) => !v)}
                >
                  {tx(zh, "指定转交目标合炼", "Target Blend session")}
                </Button>
              </div>

              {showTransferTarget ? (
                <div className="grid grid-cols-1 gap-2 rounded-lg border bg-muted/20 p-2.5 text-xs sm:grid-cols-2">
                  <Input
                    value={transferTargetId}
                    onChange={(e) => setTransferTargetId(e.target.value)}
                    placeholder={tx(
                      zh,
                      "目标合炼记录 ID（留空则新建合炼记录）",
                      "Target Blend session ID (blank = new Blend session)",
                    )}
                    className="h-8 text-xs"
                  />
                  <Input
                    value={transferTargetRev}
                    onChange={(e) => setTransferTargetRev(e.target.value)}
                    placeholder={tx(
                      zh,
                      "目标修订号 targetRevision（可选）",
                      "Target revision (optional)",
                    )}
                    className="h-8 text-xs"
                  />
                </div>
              ) : null}

              <StepRoundBar
                zh={zh}
                label={tx(zh, "对炼记录", "Comparison runs")}
                steps={compareSteps}
                activeStepId={activeCompareStep.id}
                onSelect={(id) => setSelectedCompareId(id)}
              />

              <StepPayloadNotice step={activeCompareStep} zh={zh} />

              {dimItems.length === 0 ? (
                <p className="text-xs text-muted-foreground">
                  {activeCompareStep.output?.text ||
                    tx(zh, "暂无维度报告内容。", "No dimension items returned yet.")}
                </p>
              ) : (
                <>
                  {/* Dimension switcher chips */}
                  <div className="flex flex-wrap gap-1.5">
                    {dimItems.map((dim) => {
                      const on = dim.id === activeDim?.id;
                      return (
                        <Button
                          key={dim.id}
                          type="button"
                          size="sm"
                          variant={on ? "default" : "outline"}
                          className={cn(
                            "h-8 px-3 text-xs",
                            on && "bg-[#13645c] text-white hover:bg-[#0e524b]",
                          )}
                          onClick={() => setActiveDimId(dim.id)}
                        >
                          {dim.title}
                        </Button>
                      );
                    })}
                  </div>

                  {activeDim ? (
                    <div className="space-y-3 rounded-xl border bg-background p-3.5">
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <h4 className="font-serif text-base font-semibold text-foreground">
                          {activeDim.title}
                        </h4>
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          disabled={busy}
                          className="h-8 border-teal-700/40 px-3 text-xs text-teal-800 dark:text-teal-300"
                          onClick={() => triggerTransfer([activeDim.id])}
                        >
                          <Send className="size-3.5" />
                          {tx(zh, "把这项送去合炼", "Send to Blend")}
                        </Button>
                      </div>

                      {activeDim.reason ? (
                        <p className="text-xs leading-relaxed whitespace-pre-wrap break-words select-text text-muted-foreground">
                          {activeDim.reason}
                        </p>
                      ) : null}

                      <DetailMapView details={activeDim.details} zh={zh} />

                      {/* Per-source breakdown so missing coverage is explicitly distinguished from conflict */}
                      <div className="space-y-2">
                        <div className="text-xs font-semibold text-muted-foreground">
                          {tx(zh, "各来源观察与原句", "Per-source observations & quotes")}
                        </div>
                        <div className="grid grid-cols-1 gap-2.5 md:grid-cols-2">
                          {draft.sources.map((src, idx) => {
                            const sourceNum = idx + 1;
                            const matchedEv = (activeDim.evidence ?? []).filter(
                              (e) => e.source === sourceNum,
                            );
                            const name = sourceDisplayName(src, styles, idx, zh);
                            return (
                              <div
                                key={`cmp-src-${idx}`}
                                className="space-y-2 rounded-lg border bg-muted/15 p-3"
                              >
                                <div className="flex items-center justify-between gap-2">
                                  <span className="text-xs font-semibold text-foreground">
                                    #{sourceNum} · {name}
                                  </span>
                                  {matchedEv.length === 0 ? (
                                    <Badge variant="outline" className="text-[10px]">
                                      {tx(zh, "未涉及", "Not covered")}
                                    </Badge>
                                  ) : null}
                                </div>
                                {matchedEv.length > 0 ? (
                                  <EvidenceListView
                                    evidence={matchedEv}
                                    sources={draft.sources}
                                    styles={styles}
                                    zh={zh}
                                  />
                                ) : (
                                  <p className="text-xs text-muted-foreground">
                                    {tx(
                                      zh,
                                      "该来源在此维度未提及（与明确相反区分）。",
                                      "This source does not address this dimension (distinct from a direct conflict).",
                                    )}
                                  </p>
                                )}
                              </div>
                            );
                          })}
                        </div>
                      </div>

                      <p className="text-[11px] text-muted-foreground">
                        {tx(
                          zh,
                          "点「把这项送去合炼」仅转交本维度对应的笔法快照与来源，试写全文与评语不随行。",
                          "Sending to Blend transfers only this dimension's craft snapshot and provenance—never trial prose or commentary.",
                        )}
                      </p>
                    </div>
                  ) : null}
                </>
              )}
            </div>
          ) : null}
        </>
      ) : (
        /* Controlled same-task trial write view */
        <>
          <TaskBankPanel
            draft={draft}
            styleId={draft.sources[0]?.styleId ?? null}
            selectedTaskIds={selectedTaskIds}
            onSelectedTaskIdsChange={setSelectedTaskIds}
            busy={busy}
            zh={zh}
            title={tx(zh, "同题实证试题", "Controlled trial tasks")}
            onChange={onChange}
          />

          <ActionBar
            zh={zh}
            busy={busy}
            warning={
              !hasEnoughSources
                ? tx(zh, "请至少添加 2 份文风。", "Add at least 2 styles.")
                : activeTaskIds.length === 0
                  ? tx(zh, "请先选择或添加至少 1 道试题。", "Select or add at least 1 task.")
                  : null
            }
            estimateLabel={tx(
              zh,
              `预计最多 ${estimatedTrialCalls} 次写作请求（${validStyleSources.length} 份文风 × ${activeTaskIds.length} 道题，已命中可复用试写会自动跳过）`,
              `Estimated up to ${estimatedTrialCalls} write request(s) (${validStyleSources.length} styles × ${activeTaskIds.length} tasks; reusable trials skip re-sending)`,
            )}
            targetSummary={tx(
              zh,
              "题面、写作身份、模型与参数保持一致，仅替换文风槽",
              "Identical prompt, writer identity, model, and parameters—only the style slot changes",
            )}
            primaryLabel={tx(zh, "开始同题试写", "Run same-task trial")}
            primaryDisabled={!hasEnoughSources || activeTaskIds.length === 0}
            onPrimary={() =>
              onCommand("runs", { action: "write", taskIds: activeTaskIds })
            }
            onPreview={() =>
              onCommand("preview", { action: "write", taskIds: activeTaskIds })
            }
            previewDisabled={!hasEnoughSources || activeTaskIds.length === 0}
            extraActions={
              writeSteps.length > 0 ? (
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  disabled={busy || !hasEnoughSources || activeTaskIds.length === 0}
                  className="min-h-9 text-xs"
                  onClick={() =>
                    onCommand("runs", { action: "rewrite", taskIds: activeTaskIds })
                  }
                >
                  <RefreshCw className="size-3.5" />
                  {tx(zh, "显式再写", "Force rewrite")}
                </Button>
              ) : null
            }
          />

          {trialsByTask.length > 0 ? (
            <div className="space-y-3">
              {trialsByTask.map(([tid, taskWrites]) => {
                const task = draft.tasks.find((t) => t.id === tid);
                return (
                  <div
                    key={tid}
                    className="space-y-2.5 rounded-xl border bg-card p-3.5"
                  >
                    <div className="space-y-0.5">
                      <div className="text-sm font-semibold text-foreground">
                        {task?.title || tid}
                      </div>
                      {task?.prompt ? (
                        <p className="text-xs text-muted-foreground">{task.prompt}</p>
                      ) : null}
                    </div>
                    <div className="grid grid-cols-1 gap-3 md:grid-cols-2">
                      {taskWrites.map((ws) => {
                        const srcIdx = (ws.source ?? 1) - 1;
                        const name =
                          srcIdx >= 0 && srcIdx < draft.sources.length
                            ? sourceDisplayName(draft.sources[srcIdx], styles, srcIdx, zh)
                            : tx(zh, `文风 #${ws.source ?? 1}`, `Style #${ws.source ?? 1}`);
                        return (
                          <div
                            key={ws.id}
                            className="space-y-1.5 rounded-lg border bg-background p-3"
                          >
                            <div className="flex items-center justify-between gap-2 text-xs">
                              <span className="font-semibold text-teal-900 dark:text-teal-300">
                                {name}
                              </span>
                              <Badge variant="outline" className="text-[10px]">
                                {translateStepStatus(ws.status, zh)}
                              </Badge>
                            </div>
                            <div className="max-h-80 overflow-y-auto font-serif text-[15px] leading-relaxed whitespace-pre-wrap break-words select-text text-foreground">
                              {ws.output?.text ||
                                (ws.errorCode
                                  ? `${tx(zh, "错误：", "Error: ")}${ws.errorCode}`
                                  : tx(zh, "（暂无正文）", "(No text yet)"))}
                            </div>
                          </div>
                        );
                      })}
                    </div>
                  </div>
                );
              })}
            </div>
          ) : null}
        </>
      )}
    </div>
  );
}

// ============================================================================
// 9. TEMPER (淬炼) — Tasks -> Write & Diagnose -> Approve & Retest -> Before/After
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
}: SharedMethodProps) {
  const diagnoseSteps = React.useMemo(
    () => steps.filter((s) => s.kind === "diagnose"),
    [steps],
  );
  const writeSteps = React.useMemo(
    () => steps.filter((s) => s.kind === "write" || s.kind === "rewrite"),
    [steps],
  );
  const resultSteps = React.useMemo(
    () => steps.filter((s) => Boolean(s.output?.style)),
    [steps],
  );

  const [selectedTaskIds, setSelectedTaskIds] = React.useState<Set<string>>(
    () => new Set((draft.tasks ?? []).map((t) => t.id)),
  );
  const [selectedDiagId, setSelectedDiagId] = React.useState<string | null>(null);
  const [selectedResultId, setSelectedResultId] = React.useState<string | null>(null);
  const [approvedItemIds, setApprovedItemIds] = React.useState<Set<string>>(() => new Set());
  const [retestTaskIds, setRetestTaskIds] = React.useState<Set<string>>(() => new Set());

  const activeDiagStep = React.useMemo(
    () => findActiveAnalysisStep(steps, draft, ["diagnose"], selectedDiagId),
    [draft, selectedDiagId, steps],
  );
  const activeResultStep = React.useMemo(
    () => findActiveResultStep(steps, draft, selectedResultId),
    [draft, selectedResultId, steps],
  );

  // Auto-select newly added/generated tasks.
  const prevTaskCountRef = React.useRef(draft.tasks.length);
  React.useEffect(() => {
    if (draft.tasks.length > prevTaskCountRef.current) {
      setSelectedTaskIds((prev) => {
        const next = new Set(prev);
        for (const t of draft.tasks) next.add(t.id);
        return next;
      });
    }
    prevTaskCountRef.current = draft.tasks.length;
  }, [draft.tasks]);

  // Reset approval selection when switching diagnosis step (never auto-approve findings!).
  const lastDiagIdRef = React.useRef<string>("");
  React.useEffect(() => {
    const id = activeDiagStep?.id ?? "";
    if (id && id !== lastDiagIdRef.current) {
      lastDiagIdRef.current = id;
      setApprovedItemIds(new Set());
      setRetestTaskIds(new Set(draft.tasks.map((t) => t.id)));
    }
  }, [activeDiagStep?.id, draft.tasks]);

  const findings: ForgeItem[] = React.useMemo(() => {
    const items = activeDiagStep?.output?.items ?? [];
    const list = items.filter((it) => it.kind === "finding");
    return list.length > 0 ? list : items;
  }, [activeDiagStep]);

  const hasStyle = Boolean(draft.sources[0]?.styleId?.trim());
  const activeTaskIds = draft.tasks
    .filter((t) => selectedTaskIds.has(t.id))
    .map((t) => t.id);

  // Separate baseline writes (source !== 0 or before revise_and_retest) vs retest writes (source === 0 or after result step).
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
          (resultIdx >= 0 && idx > resultIdx) ||
          (activeResultStep && ws.parentId === activeResultStep.id) ||
          (ws.source === 0 && resultIdx >= 0 && idx >= resultIdx);
        if (isRetest) {
          afterStep = ws;
        } else {
          beforeStep = ws;
        }
      }

      if (beforeStep || afterStep) {
        rows.push({
          taskId: tid,
          title: task?.title || tid,
          prompt: task?.prompt || "",
          beforeStep,
          afterStep,
        });
      }
    }
    return rows;
  }, [activeResultStep, draft.tasks, steps, writeSteps]);

  const completedBaselineCount = beforeAfterByTask.filter(
    (r) => r.beforeStep?.status === "done",
  ).length;
  const interruptedBaselineCount = beforeAfterByTask.filter(
    (r) => r.beforeStep && r.beforeStep.status !== "done",
  ).length;

  const approvedList = Array.from(approvedItemIds);
  const retestList = draft.tasks
    .filter((t) => retestTaskIds.has(t.id))
    .map((t) => t.id);

  const approvalButtonLabel =
    approvedList.length > 0 && retestList.length > 0
      ? tx(
          zh,
          `批准 ${approvedList.length} 项并复测 ${retestList.length} 题`,
          `Approve ${approvedList.length} & retest ${retestList.length}`,
        )
      : approvedList.length > 0
        ? tx(
            zh,
            `批准 ${approvedList.length} 项（仅生成修订稿，不复测）`,
            `Approve ${approvedList.length} (revise only, no retest)`,
          )
        : retestList.length > 0
          ? tx(
              zh,
              `不改稿 · 仅复测 ${retestList.length} 题`,
              `Retest ${retestList.length} without revision`,
            )
          : tx(zh, "请先勾选建议或复测题目", "Select suggestions or retest tasks");

  const approvalEstimate =
    (approvedList.length > 0 ? 1 : 0) + retestList.length;

  return (
    <div className="space-y-4">
      <MethodBanner
        method="temper"
        zh={zh}
        badge={tx(zh, "先诊断 · 后审批复测", "Diagnose first · approve before revising")}
      />

      <SourceMaterialsPanel
        mode="single"
        draft={draft}
        styles={styles}
        busy={busy}
        zh={zh}
        markKinds={["lock"]}
        minSourcesHint={tx(
          zh,
          "淬炼会在诊断建议列表停下，绝不未经批准自动改写文风；锁定文字冲突时优先保留锁。",
          "Temper always pauses at the diagnostic report—never auto-revising without your approval. Locks are always respected.",
        )}
        onChange={onChange}
      />

      {/* Step 1: Challenge task library + generation */}
      <TaskBankPanel
        draft={draft}
        styleId={draft.sources[0]?.styleId ?? null}
        selectedTaskIds={selectedTaskIds}
        onSelectedTaskIdsChange={setSelectedTaskIds}
        busy={busy}
        zh={zh}
        title={tx(zh, "多题检验试题（可增删改）", "Stress-test tasks (editable)")}
        onChange={onChange}
        onGenerateTasks={
          hasStyle
            ? () => onCommand("runs", { action: "generate_tasks" })
            : undefined
        }
        onPreviewGenerateTasks={
          hasStyle
            ? () => onCommand("preview", { action: "generate_tasks" })
            : undefined
        }
      />

      {/* Step 2: Run trials (auto-diagnoses) or run standalone diagnose */}
      <ActionBar
        zh={zh}
        busy={busy}
        warning={
          !hasStyle
            ? tx(zh, "请先选择一份待检验的文风。", "Select a style to stress-test.")
            : activeTaskIds.length === 0
              ? tx(zh, "请先勾选或生成至少 1 道试题。", "Select or generate at least 1 test task.")
              : null
        }
        estimateLabel={tx(
          zh,
          `预计 ${activeTaskIds.length} 次试写 + 1 次诊断（停在建议列表，不改动文风）`,
          `Estimated: ${activeTaskIds.length} write(s) + 1 diagnosis (pauses at suggestions; style untouched)`,
        )}
        primaryLabel={tx(zh, "开始试写并诊断", "Run trials & diagnose")}
        primaryDisabled={!hasStyle || activeTaskIds.length === 0}
        onPrimary={() =>
          onCommand("runs", { action: "write", taskIds: activeTaskIds })
        }
        onPreview={() =>
          onCommand("preview", { action: "write", taskIds: activeTaskIds })
        }
        previewDisabled={!hasStyle || activeTaskIds.length === 0}
        extraActions={
          writeSteps.length > 0 ? (
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={busy || !hasStyle}
              className="min-h-9 text-xs"
              onClick={() =>
                onCommand("runs", { action: "diagnose", taskIds: activeTaskIds })
              }
            >
              <FlaskConical className="size-3.5" />
              {tx(zh, "单独补诊断", "Diagnose only")}
            </Button>
          ) : null
        }
      />

      {/* Step 3: Diagnostic report & explicit approval + retest scope gate */}
      {activeDiagStep ? (
        <div className="space-y-3.5 rounded-xl border border-amber-700/25 bg-card p-3.5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex flex-wrap items-center gap-2">
              <FlaskConical className="size-4 text-amber-800 dark:text-amber-300" />
              <h3 className="text-sm font-semibold text-foreground">
                {tx(zh, "诊断报告与修订审批", "Diagnostic report & revision approval")}
              </h3>
              <Badge variant="outline" className="text-[11px]">
                {tx(
                  zh,
                  `已完成 ${completedBaselineCount} 题${interruptedBaselineCount > 0 ? ` · 另有 ${interruptedBaselineCount} 题未完成` : ""}`,
                  `${completedBaselineCount} completed${interruptedBaselineCount > 0 ? ` · ${interruptedBaselineCount} interrupted` : ""}`,
                )}
              </Badge>
            </div>
            <Badge variant="outline" className="text-[11px]">
              {translateStepStatus(activeDiagStep.status, zh)}
            </Badge>
          </div>

          <StepRoundBar
            zh={zh}
            label={tx(zh, "诊断轮次", "Diagnostic runs")}
            steps={diagnoseSteps}
            activeStepId={activeDiagStep.id}
            onSelect={(id) => setSelectedDiagId(id)}
          />

          <StepPayloadNotice step={activeDiagStep} zh={zh} />

          {findings.length === 0 ? (
            <div className="rounded-lg border border-teal-700/25 bg-teal-950/[0.04] px-3 py-2.5 text-xs text-teal-900 dark:bg-teal-900/20 dark:text-teal-200">
              {tx(
                zh,
                "本轮诊断未发现需要修改的文风问题。你仍可在下方勾选题目进行复测。",
                "No style defects diagnosed in this round. You may still retest any task below.",
              )}
            </div>
          ) : (
            <div className="space-y-2.5">
              {findings.map((finding) => {
                const approved = approvedItemIds.has(finding.id);
                const evs = finding.evidence ?? [];
                const distinctSources = new Set(
                  evs.map((e) => e.stepId || `${e.source}:${e.blockId}`),
                ).size;
                const matchedTasksNum = Number.parseInt(
                  finding.details?.matchedTasks ?? "",
                  10,
                );
                const completedTasksNum = Number.parseInt(
                  finding.details?.completedTasks ?? "",
                  10,
                );
                const interruptedTasksNum = Number.parseInt(
                  finding.details?.interruptedTasks ?? "",
                  10,
                );
                const effectiveMatched = Number.isFinite(matchedTasksNum)
                  ? matchedTasksNum
                  : distinctSources;
                const isSingle =
                  finding.details?.observationOnly === "true" ||
                  finding.details?.observation === "true" ||
                  finding.details?.single === "true" ||
                  effectiveMatched === 1;
                const coverageBadgeText =
                  finding.details?.coverage ||
                  (Number.isFinite(matchedTasksNum) && Number.isFinite(completedTasksNum)
                    ? tx(
                        zh,
                        `${matchedTasksNum}/${completedTasksNum} 道已完成题出现${Number.isFinite(interruptedTasksNum) && interruptedTasksNum > 0 ? `（另有 ${interruptedTasksNum} 道中断）` : ""}`,
                        `${matchedTasksNum}/${completedTasksNum} completed tasks${Number.isFinite(interruptedTasksNum) && interruptedTasksNum > 0 ? ` (${interruptedTasksNum} interrupted)` : ""}`,
                      )
                    : isSingle
                      ? tx(zh, "单次观察项", "Single observation")
                      : tx(
                          zh,
                          `跨 ${Math.max(2, effectiveMatched)} 题出现`,
                          `Seen in ${Math.max(2, effectiveMatched)} tasks`,
                        ));

                return (
                  <div
                    key={finding.id}
                    className={cn(
                      "space-y-2 rounded-xl border p-3 text-xs transition-colors",
                      approved
                        ? "border-teal-700/45 bg-teal-950/[0.04] dark:border-teal-400/35 dark:bg-teal-900/15"
                        : "bg-background",
                    )}
                  >
                    <label className="flex cursor-pointer items-start gap-2.5">
                      <Checkbox
                        checked={approved}
                        disabled={busy}
                        className="mt-0.5"
                        onCheckedChange={(v) => {
                          setApprovedItemIds((prev) => {
                            const next = new Set(prev);
                            if (v === true) next.add(finding.id);
                            else next.delete(finding.id);
                            return next;
                          });
                        }}
                      />
                      <div className="min-w-0 flex-1 space-y-1">
                        <div className="flex flex-wrap items-center gap-1.5">
                          <span className="text-sm font-semibold text-foreground">
                            {finding.title}
                          </span>
                          <Badge
                            variant="outline"
                            className={cn(
                              "text-[10px]",
                              isSingle
                                ? "border-amber-500/40 text-amber-800 dark:text-amber-300"
                                : "border-rose-500/40 bg-rose-500/10 text-rose-800 dark:text-rose-200",
                            )}
                          >
                            {coverageBadgeText}
                          </Badge>
                          {finding.targets && finding.targets.length > 0 ? (
                            <span className="text-[11px] text-muted-foreground">
                              {tx(zh, "涉及块：", "Blocks: ")}
                              {finding.targets.join(", ")}
                            </span>
                          ) : null}
                        </div>

                        {isSingle ? (
                          <p className="text-[11px] text-amber-800 dark:text-amber-300">
                            {tx(
                              zh,
                              "单次偏离仅作观察项提示，是否纳入修订由你决定。",
                              "Single-occurrence deviation noted as an observation; approval is optional.",
                            )}
                          </p>
                        ) : null}

                        {finding.reason ? (
                          <p className="leading-relaxed text-muted-foreground">
                            {finding.reason}
                          </p>
                        ) : null}

                        {finding.proposal ? (
                          <div className="rounded-md border border-teal-700/25 bg-teal-950/[0.03] px-2.5 py-2 dark:bg-teal-900/15">
                            <span className="font-semibold text-teal-800 dark:text-teal-300">
                              {tx(zh, "修订建议：", "Proposed revision: ")}
                            </span>
                            <span className="whitespace-pre-wrap break-words select-text text-foreground">
                              {finding.proposal}
                            </span>
                          </div>
                        ) : null}
                      </div>
                    </label>

                    <DetailMapView
                      details={finding.details}
                      zh={zh}
                      omitKeys={new Set(["coverage", "single", "observation"])}
                    />
                    <EvidenceListView
                      evidence={evs}
                      sources={draft.sources}
                      styles={styles}
                      zh={zh}
                    />
                  </div>
                );
              })}
            </div>
          )}

          {/* Retest task scope selector */}
          <div className="space-y-2 rounded-lg border bg-muted/20 p-3 text-xs">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <span className="font-semibold text-foreground">
                {tx(zh, "选择复测范围（可留空，不复测）", "Retest scope (optional; empty = no retest)")}
              </span>
              <div className="flex items-center gap-1.5">
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  className="h-7 px-2 text-[11px]"
                  onClick={() => setRetestTaskIds(new Set(draft.tasks.map((t) => t.id)))}
                >
                  {tx(zh, "全选复测", "All tasks")}
                </Button>
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  className="h-7 px-2 text-[11px]"
                  onClick={() => setRetestTaskIds(new Set())}
                >
                  {tx(zh, "不复测", "None")}
                </Button>
              </div>
            </div>
            <div className="flex flex-wrap gap-2">
              {draft.tasks.map((task) => {
                const checked = retestTaskIds.has(task.id);
                return (
                  <label
                    key={task.id}
                    className={cn(
                      "inline-flex cursor-pointer items-center gap-1.5 rounded-md border px-2.5 py-1.5",
                      checked
                        ? "border-teal-700/40 bg-background text-foreground"
                        : "bg-muted/30 text-muted-foreground",
                    )}
                  >
                    <Checkbox
                      checked={checked}
                      disabled={busy}
                      onCheckedChange={(v) => {
                        setRetestTaskIds((prev) => {
                          const next = new Set(prev);
                          if (v === true) next.add(task.id);
                          else next.delete(task.id);
                          return next;
                        });
                      }}
                    />
                    <span>{task.title || task.id}</span>
                  </label>
                );
              })}
            </div>
          </div>

          <ActionBar
            zh={zh}
            busy={busy}
            estimateLabel={tx(
              zh,
              `预计 ${approvalEstimate} 次请求（${approvedList.length > 0 ? "1 次修订" : "不修订"}${retestList.length > 0 ? ` + ${retestList.length} 题复测` : "，不复测"}）`,
              `Estimated: ${approvalEstimate} request(s) (${approvedList.length > 0 ? "1 revision" : "no revision"}${retestList.length > 0 ? ` + ${retestList.length} retest(s)` : ", no retest"})`,
            )}
            targetSummary={tx(
              zh,
              "仅修改已批准的范围，未选复测题标为「未复测」，不自动循环修改",
              "Touches only approved findings; unselected tasks are marked Not retested; never loops automatically",
            )}
            primaryLabel={approvalButtonLabel}
            primaryVariant="ember"
            primaryDisabled={approvedList.length === 0 && retestList.length === 0}
            onPrimary={() =>
              onCommand("runs", {
                action: "revise_and_retest",
                stepId: activeDiagStep.id,
                itemIds: approvedList,
                taskIds: retestList,
              })
            }
            onPreview={() =>
              onCommand("preview", {
                action: "revise_and_retest",
                stepId: activeDiagStep.id,
                itemIds: approvedList,
                taskIds: retestList,
              })
            }
            previewDisabled={approvedList.length === 0 && retestList.length === 0}
          />
        </div>
      ) : null}

      {/* Step 4: Before / After retest comparison */}
      {beforeAfterByTask.length > 0 ? (
        <div className="space-y-3 rounded-xl border bg-card p-3.5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <h3 className="text-sm font-semibold text-foreground">
              {tx(zh, "试写与复测前后对照", "Before & after trial comparison")}
            </h3>
            <span className="text-[11px] text-muted-foreground">
              {tx(
                zh,
                "未参加复测的题目如实标为「未复测」，绝不以旧文冒充新结果",
                "Tasks excluded from retest are marked Not retested—old text is never shown as new",
              )}
            </span>
          </div>

          <div className="space-y-3">
            {beforeAfterByTask.map((row) => (
              <div
                key={row.taskId}
                className="space-y-2 rounded-lg border bg-background p-3"
              >
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="text-xs font-semibold text-foreground">{row.title}</div>
                  {row.afterStep ? (
                    <Badge className="bg-[#13645c] text-[10px] text-white">
                      {tx(zh, "已复测", "Retested")}
                    </Badge>
                  ) : activeResultStep ? (
                    <Badge variant="outline" className="text-[10px] text-muted-foreground">
                      {tx(zh, "未复测", "Not retested")}
                    </Badge>
                  ) : null}
                </div>
                {row.prompt ? (
                  <p className="text-[11px] text-muted-foreground">{row.prompt}</p>
                ) : null}

                <div className="grid grid-cols-1 gap-2.5 md:grid-cols-2">
                  <div className="space-y-1 rounded-lg border bg-muted/20 p-3">
                    <div className="flex items-center justify-between text-[11px] text-muted-foreground">
                      <span className="font-medium text-foreground/80">
                        {tx(zh, "修订前试写", "Before revision")}
                      </span>
                      {row.beforeStep ? (
                        <span>{translateStepStatus(row.beforeStep.status, zh)}</span>
                      ) : null}
                    </div>
                    <div className="max-h-72 overflow-y-auto font-serif text-sm leading-relaxed whitespace-pre-wrap break-words select-text">
                      {row.beforeStep?.output?.text ||
                        (row.beforeStep?.errorCode
                          ? `${tx(zh, "错误：", "Error: ")}${row.beforeStep.errorCode}`
                          : tx(zh, "（暂无正文）", "(No text)"))}
                    </div>
                  </div>

                  <div className="space-y-1 rounded-lg border border-teal-700/25 bg-teal-950/[0.03] p-3 dark:bg-teal-900/15">
                    <div className="flex items-center justify-between text-[11px] text-muted-foreground">
                      <span className="font-medium text-teal-800 dark:text-teal-300">
                        {tx(zh, "复测结果", "After retest")}
                      </span>
                      {row.afterStep ? (
                        <span>{translateStepStatus(row.afterStep.status, zh)}</span>
                      ) : null}
                    </div>
                    {row.afterStep ? (
                      <div className="max-h-72 overflow-y-auto font-serif text-sm leading-relaxed whitespace-pre-wrap break-words select-text">
                        {row.afterStep.output?.text ||
                          (row.afterStep.errorCode
                            ? `${tx(zh, "错误：", "Error: ")}${row.afterStep.errorCode}`
                            : tx(zh, "（暂无正文）", "(No text)"))}
                      </div>
                    ) : (
                      <div className="flex min-h-20 items-center justify-center text-xs text-muted-foreground">
                        {activeResultStep
                          ? tx(zh, "本题未复测（保留修订前稿作对照）", "Not retested (baseline kept for reference)")
                          : tx(zh, "批准建议并勾选本题复测后显示", "Shown after approving suggestions and retesting")}
                      </div>
                    )}
                  </div>
                </div>
              </div>
            ))}
          </div>
        </div>
      ) : null}

      {/* Step 5: Revised candidate style editor & save */}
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
          trialTabLabel={tx(zh, "补充试写", "Extra trial")}
          allowOriginalCompare
          onSelectResultStep={(id) => setSelectedResultId(id)}
          onChangeDraft={onChange}
          onCommand={onCommand}
          onTrial={onTrial}
        />
      ) : null}
    </div>
  );
}
