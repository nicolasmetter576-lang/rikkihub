import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import {
  AlertTriangle,
  ArrowRight,
  ExternalLink,
  FileSearch,
  GitBranch,
  Heart,
  MessageSquarePlus,
  RefreshCw,
  RotateCcw,
  Save,
  Scissors,
  Sparkles,
  ThumbsDown,
  Trash2,
  X,
} from "lucide-react";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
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
} from "@overlay/lib/distill-session";
import { SourceMaterialsPanel } from "./forge-work-materials";
import { ResultEditorPanel } from "./forge-work-results";
import {
  ActionBar,
  countStyleVisibleChars,
  DetailMapView,
  EvidenceListView,
  findActiveAnalysisStep,
  findActiveResultStep,
  makeForgeChoice,
  makeForgeSource,
  makeForgeSpan,
  MethodBanner,
  previewPatchesOnStyle,
  SimpleMarkdownView,
  snapUtf16Offset,
  StepPayloadNotice,
  StepRoundBar,
  styleBlocksToRawMarkdown,
  styleBlocksToText,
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
// 1. HEART (心炼) — Intent, multi-round exploration, cross-round choices, compose
// ============================================================================

const HEART_DIRECTION_CHIPS: ReadonlyArray<[string, string]> = [
  ["更轻快", "Lighter"],
  ["更克制", "More restrained"],
  ["更有画面感", "More visual"],
  ["更贴近口语", "More conversational"],
];

export function HeartWorkspace({
  draft,
  styles,
  steps,
  busy,
  zh,
  onChange,
  onCommand,
  onTrial,
}: SharedMethodProps) {
  const exploreSteps = React.useMemo(
    () => steps.filter((s) => s.kind === "explore"),
    [steps],
  );
  const resultSteps = React.useMemo(
    () => steps.filter((s) => Boolean(s.output?.style)),
    [steps],
  );

  const [selectedExploreId, setSelectedExploreId] = React.useState<string | null>(null);
  const [selectedResultId, setSelectedResultId] = React.useState<string | null>(null);
  const [showAllLiked, setShowAllLiked] = React.useState(false);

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
    () => findActiveResultStep(steps, draft, selectedResultId),
    [draft, selectedResultId, steps],
  );

  // Lookup piece across all explore rounds for provenance & cross-round summary.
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
    draft.choices.find((c) => c.stepId === stepId && c.id === pieceId);

  const setPieceChoice = (
    stepId: string,
    pieceId: string,
    choice: "like" | "discard" | null,
    comment?: string,
  ) => {
    const existing = findChoice(stepId, pieceId);
    const others = draft.choices.filter(
      (c) => !(c.stepId === stepId && c.id === pieceId),
    );
    if (choice === null) {
      onChange({ ...draft, choices: others });
      return;
    }
    const nextChoice = makeForgeChoice({
      id: pieceId,
      stepId,
      choice,
      comment: comment !== undefined ? comment : (existing?.comment ?? ""),
    });
    onChange({ ...draft, choices: [...others, nextChoice] });
  };

  const updatePieceComment = (stepId: string, pieceId: string, comment: string) => {
    const existing = findChoice(stepId, pieceId);
    const others = draft.choices.filter(
      (c) => !(c.stepId === stepId && c.id === pieceId),
    );
    const nextChoice = makeForgeChoice({
      id: pieceId,
      stepId,
      choice: existing?.choice ?? "like",
      comment,
    });
    onChange({ ...draft, choices: [...others, nextChoice] });
  };

  const likedChoices = draft.choices.filter((c) => c.choice === "like");
  const likedRoundCount = new Set(likedChoices.map((c) => c.stepId).filter(Boolean)).size;
  const intentBlank = !(draft.intent ?? "").trim();

  const provenanceSlot = (
    <div className="space-y-2.5 rounded-lg border bg-muted/20 p-3 text-xs">
      <div>
        <div className="font-semibold text-muted-foreground">
          {tx(zh, "原始心愿", "Original wish")}
        </div>
        <p className="mt-1 whitespace-pre-wrap break-words font-serif text-sm select-text text-foreground">
          {draft.intent || tx(zh, "（未填写）", "(Empty)")}
        </p>
      </div>
      {draft.feedback?.trim() ? (
        <div>
          <div className="font-semibold text-muted-foreground">
            {tx(zh, "补充偏好", "Additional preferences")}
          </div>
          <p className="mt-0.5 whitespace-pre-wrap break-words select-text">
            {draft.feedback}
          </p>
        </div>
      ) : null}
      {likedChoices.length > 0 ? (
        <div className="space-y-1.5">
          <div className="font-semibold text-muted-foreground">
            {tx(
              zh,
              `跨轮选中的试读片段（${likedChoices.length} 处）`,
              `Selected excerpts across rounds (${likedChoices.length})`,
            )}
          </div>
          {likedChoices.map((ch) => {
            const found = pieceIndex.get(`${ch.stepId ?? ""}::${ch.id}`);
            return (
              <div
                key={`${ch.stepId}-${ch.id}`}
                className="rounded-md border bg-background px-2.5 py-2"
              >
                <div className="flex flex-wrap items-center gap-1.5 text-[11px] text-teal-800 dark:text-teal-300">
                  <span>
                    {found
                      ? tx(zh, `第 ${found.roundIndex + 1} 轮`, `Round ${found.roundIndex + 1}`)
                      : ch.stepId || tx(zh, "历史轮次", "Earlier round")}
                  </span>
                  {found?.piece.trait ? <span>· {found.piece.trait}</span> : null}
                </div>
                {found?.piece.text ? (
                  <p className="mt-1 whitespace-pre-wrap break-words font-serif text-sm leading-relaxed select-text">
                    {found.piece.text}
                  </p>
                ) : null}
                {ch.comment ? (
                  <p className="mt-1 text-[11px] text-amber-800 dark:text-amber-300">
                    {tx(zh, "我的意见：", "Note: ")}
                    {ch.comment}
                  </p>
                ) : null}
              </div>
            );
          })}
        </div>
      ) : (
        <p className="text-muted-foreground">
          {tx(zh, "本次直接从心愿起稿。", "Composed directly from your initial impression.")}
        </p>
      )}
    </div>
  );

  return (
    <div className="space-y-4">
      <MethodBanner
        method="heart"
        zh={zh}
        title={tx(zh, "想写出什么感觉？", "What feeling do you want to write?")}
        badge={
          exploreSteps.length > 0
            ? tx(zh, `已探 ${exploreSteps.length} 轮`, `${exploreSteps.length} round(s)`)
            : tx(zh, "无需母本", "No source needed")
        }
      />

      {/* Core intent */}
      <div className="space-y-2.5 rounded-xl border bg-card p-3.5">
        <label className="block space-y-1.5">
          <span className="text-xs font-semibold text-amber-900 dark:text-amber-300">
            {tx(zh, "写下你的心愿、画面或气质", "Describe a feeling, image, or voice")}
          </span>
          <Textarea
            rows={3}
            disabled={busy}
            value={draft.intent ?? ""}
            onChange={(e) => onChange({ ...draft, intent: e.target.value })}
            placeholder={tx(
              zh,
              "例如：想写一种很热闹的孤独，人人都真心待他好，偏偏他已经成了客人……",
              "e.g. A lively kind of loneliness—everyone treats him warmly, yet he feels like a guest…",
            )}
            className="font-serif text-[15px] leading-relaxed"
          />
        </label>

        <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-2">
          <div className="space-y-1.5">
            <span className="text-xs font-medium text-muted-foreground">
              {tx(zh, "下一轮探索方向（可选）", "Direction for next round (optional)")}
            </span>
            <Input
              value={draft.direction ?? ""}
              disabled={busy}
              onChange={(e) => onChange({ ...draft, direction: e.target.value })}
              placeholder={tx(zh, "如：更克制、少解释、节奏再慢半拍", "e.g. More restrained, fewer explanations")}
              className="h-9 text-xs"
            />
            <div className="flex flex-wrap gap-1.5">
              {HEART_DIRECTION_CHIPS.map(([zhChip, enChip]) => {
                const text = zh ? zhChip : enChip;
                const on = (draft.direction ?? "").trim() === text;
                return (
                  <Button
                    key={enChip}
                    type="button"
                    size="sm"
                    variant={on ? "secondary" : "outline"}
                    disabled={busy}
                    className={cn(
                      "h-7 px-2.5 text-xs",
                      on && "border-teal-700/40 text-teal-800 dark:text-teal-300",
                    )}
                    onClick={() => onChange({ ...draft, direction: on ? "" : text })}
                  >
                    {text}
                  </Button>
                );
              })}
            </div>
          </div>

          <div className="space-y-1.5">
            <span className="text-xs font-medium text-muted-foreground">
              {tx(zh, "整体偏好与补充（可选）", "Overall preference / feedback (optional)")}
            </span>
            <Textarea
              rows={2}
              disabled={busy}
              value={draft.feedback ?? ""}
              onChange={(e) => onChange({ ...draft, feedback: e.target.value })}
              placeholder={tx(
                zh,
                "例如：保留生活细节，不要直接点破情绪",
                "e.g. Keep everyday details; never spell out emotions directly",
              )}
              className="text-xs leading-relaxed"
            />
          </div>
        </div>

        {templates.length > 0 ? (
          <div className="flex flex-wrap items-center justify-between gap-2 border-t pt-2.5 text-xs">
            <span className="text-muted-foreground">
              {tx(zh, "生成文风模板", "Output style template")}
            </span>
            <select
              value={draft.templateId ?? ""}
              disabled={busy}
              onChange={(e) => {
                const next: ForgeDraft = { ...draft };
                if (e.target.value) next.templateId = e.target.value;
                else delete next.templateId;
                onChange(next);
              }}
              className="h-8 max-w-[260px] rounded-md border border-input bg-background px-2 text-xs text-foreground"
            >
              <option value="">{tx(zh, "默认模板", "Default template")}</option>
              {templates.map((tpl) => (
                <option key={tpl.id} value={tpl.id}>
                  {tpl.name}
                </option>
              ))}
            </select>
          </div>
        ) : null}
      </div>

      {/* Multi-round exploration viewer with cross-round selection */}
      {exploreSteps.length > 0 && activeExploreStep ? (
        <div className="space-y-3 rounded-xl border bg-card p-3.5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex flex-wrap items-center gap-2">
              <h3 className="text-sm font-semibold text-foreground">
                {tx(zh, "试读片段（支持跨轮多选）", "Exploratory excerpts (cross-round selection)")}
              </h3>
              <Badge variant="secondary" className="text-[11px]">
                {tx(
                  zh,
                  `已留 ${likedChoices.length} 处${likedRoundCount > 1 ? ` · 跨 ${likedRoundCount} 轮` : ""}`,
                  `${likedChoices.length} liked${likedRoundCount > 1 ? ` · across ${likedRoundCount} rounds` : ""}`,
                )}
              </Badge>
            </div>
            {likedChoices.length > 0 ? (
              <Button
                type="button"
                variant="ghost"
                size="sm"
                className="h-7 px-2 text-xs text-teal-800 dark:text-teal-300"
                onClick={() => setShowAllLiked((v) => !v)}
              >
                {showAllLiked
                  ? tx(zh, "收起跨轮清单", "Hide selected tray")
                  : tx(zh, "查看跨轮已选", "View all selected")}
              </Button>
            ) : null}
          </div>

          <StepRoundBar
            zh={zh}
            label={tx(zh, "切换探索轮次", "Exploration round")}
            steps={exploreSteps}
            activeStepId={activeExploreStep.id}
            onSelect={(id) => setSelectedExploreId(id)}
          />

          <StepPayloadNotice step={activeExploreStep} zh={zh} />

          {showAllLiked && likedChoices.length > 0 ? (
            <div className="space-y-1.5 rounded-lg border border-teal-700/25 bg-teal-950/[0.04] p-2.5 text-xs dark:bg-teal-900/20">
              <div className="font-medium text-teal-900 dark:text-teal-200">
                {tx(zh, "将随下一轮或生成文风一起提交的片段：", "Excerpts carried into the next round / compose:")}
              </div>
              {likedChoices.map((ch) => {
                const found = pieceIndex.get(`${ch.stepId ?? ""}::${ch.id}`);
                return (
                  <div
                    key={`${ch.stepId}-${ch.id}`}
                    className="flex items-start justify-between gap-2 rounded-md border bg-background px-2.5 py-1.5"
                  >
                    <div className="min-w-0 flex-1">
                      <span className="font-medium text-teal-800 dark:text-teal-300">
                        {found
                          ? tx(zh, `第 ${found.roundIndex + 1} 轮`, `Round ${found.roundIndex + 1}`)
                          : ch.stepId}
                        {found?.piece.trait ? ` · ${found.piece.trait}` : ""}
                      </span>
                      {found?.piece.text ? (
                        <p className="mt-0.5 line-clamp-2 font-serif text-xs text-foreground">
                          {found.piece.text}
                        </p>
                      ) : null}
                    </div>
                    <Button
                      type="button"
                      variant="ghost"
                      size="icon"
                      disabled={busy}
                      className="size-6 shrink-0"
                      onClick={() => setPieceChoice(ch.stepId ?? "", ch.id, null)}
                    >
                      <X className="size-3" />
                    </Button>
                  </div>
                );
              })}
            </div>
          ) : null}

          <div className="space-y-2.5">
            {(activeExploreStep.output?.pieces ?? []).length === 0 ? (
              <div className="rounded-lg border bg-muted/20 p-3 text-xs text-muted-foreground">
                {activeExploreStep.output?.text ? (
                  <div className="whitespace-pre-wrap break-words font-serif text-sm select-text text-foreground">
                    {activeExploreStep.output.text}
                  </div>
                ) : (
                  tx(zh, "本轮暂无可解析的试读段落。", "No parsed pieces in this round yet.")
                )}
              </div>
            ) : (
              (activeExploreStep.output?.pieces ?? []).map((piece, idx) => {
                const ch = findChoice(activeExploreStep.id, piece.id);
                const isLiked = ch?.choice === "like";
                const isDiscarded = ch?.choice === "discard";
                return (
                  <div
                    key={piece.id}
                    className={cn(
                      "space-y-2 rounded-xl border p-3 transition-colors",
                      isLiked
                        ? "border-teal-700/50 bg-teal-950/[0.04] dark:border-teal-400/40 dark:bg-teal-900/20"
                        : isDiscarded
                          ? "border-border/60 bg-muted/25 opacity-70"
                          : "bg-background",
                    )}
                  >
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <div className="flex items-center gap-2">
                        <Badge variant="outline" className="text-[11px]">
                          #{idx + 1}
                        </Badge>
                        {piece.trait ? (
                          <span className="text-xs font-semibold text-teal-800 dark:text-teal-300">
                            {piece.trait}
                          </span>
                        ) : null}
                      </div>
                      <div className="flex items-center gap-1.5">
                        <Button
                          type="button"
                          size="sm"
                          variant={isLiked ? "default" : "outline"}
                          disabled={busy}
                          className={cn(
                            "h-8 px-2.5 text-xs",
                            isLiked && "bg-[#13645c] text-white hover:bg-[#0e524b]",
                          )}
                          onClick={() =>
                            setPieceChoice(
                              activeExploreStep.id,
                              piece.id,
                              isLiked ? null : "like",
                            )
                          }
                        >
                          <Heart className="size-3.5" />
                          {isLiked ? tx(zh, "已留下", "Liked") : tx(zh, "留下", "Like")}
                        </Button>
                        <Button
                          type="button"
                          size="sm"
                          variant={isDiscarded ? "destructive" : "ghost"}
                          disabled={busy}
                          className="h-8 px-2 text-xs"
                          onClick={() =>
                            setPieceChoice(
                              activeExploreStep.id,
                              piece.id,
                              isDiscarded ? null : "discard",
                            )
                          }
                        >
                          <ThumbsDown className="size-3.5" />
                          {tx(zh, "舍弃", "Discard")}
                        </Button>
                      </div>
                    </div>

                    <p className="font-serif text-[15px] leading-relaxed whitespace-pre-wrap break-words select-text text-foreground">
                      {piece.text}
                    </p>

                    <Input
                      value={ch?.comment ?? ""}
                      disabled={busy}
                      onChange={(e) =>
                        updatePieceComment(activeExploreStep.id, piece.id, e.target.value)
                      }
                      placeholder={tx(
                        zh,
                        "对这一段的意见（可选，如：喜欢这里的停顿，不要太伤感）",
                        "Comment on this excerpt (optional, e.g. keep the pause, less sentimental)",
                      )}
                      className="h-8 text-xs"
                    />
                  </div>
                );
              })
            )}
          </div>
        </div>
      ) : null}

      {/* Action bar: Explore or Compose directly */}
      <ActionBar
        zh={zh}
        busy={busy}
        warning={
          intentBlank
            ? tx(zh, "请先写下想要的感觉或画面，空白输入不会调用模型。", "Write an impression first; blank input will not call a model.")
            : null
        }
        estimateLabel={tx(zh, "每次操作约 1 次模型请求", "1 model request per action")}
        targetSummary={
          likedChoices.length > 0
            ? tx(
                zh,
                `将携带心愿与跨轮已选的 ${likedChoices.length} 处片段`,
                `Will include your wish + ${likedChoices.length} selected excerpt(s)`,
              )
            : tx(zh, "可直接从心愿生成文风，或先试几种写法", "Compose directly from your wish or explore samples first")
        }
        primaryLabel={
          likedChoices.length > 0
            ? tx(zh, `选好 ${likedChoices.length} 处 · 生成文风`, `Compose (${likedChoices.length} selected)`)
            : tx(zh, "直接生成文风", "Compose style")
        }
        primaryVariant="ember"
        primaryDisabled={intentBlank}
        onPrimary={() => onCommand("runs", { action: "compose" })}
        onPreview={() => onCommand("preview", { action: "compose" })}
        previewDisabled={intentBlank}
        leftSlot={
          <div className="flex flex-wrap items-center gap-1.5">
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={busy || intentBlank}
              className="min-h-9 text-xs"
              onClick={() => onCommand("runs", { action: "explore" })}
            >
              <Sparkles className="size-3.5" />
              {exploreSteps.length > 0
                ? tx(zh, "再探一轮", "Explore another round")
                : tx(zh, "试几种写法", "Explore samples")}
            </Button>
            <Button
              type="button"
              variant="ghost"
              size="sm"
              disabled={busy || intentBlank}
              className="min-h-9 px-2 text-xs"
              onClick={() => onCommand("preview", { action: "explore" })}
            >
              {tx(zh, "预览试读输入", "Preview explore")}
            </Button>
          </div>
        }
      />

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
          reportTabLabel={tx(zh, "灵感来源", "Provenance")}
          trialTabLabel={tx(zh, "换题试写", "Try on new task")}
          provenanceSlot={provenanceSlot}
          allowOriginalCompare={false}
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
// 2. EXTRACT (提炼) — Legacy extract launcher + Find original evidence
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
}: SharedMethodProps) {
  const evidenceSteps = React.useMemo(
    () => steps.filter((s) => s.kind === "find_evidence"),
    [steps],
  );
  const resultSteps = React.useMemo(
    () => steps.filter((s) => Boolean(s.output?.style)),
    [steps],
  );

  const [selectedEvStepId, setSelectedEvStepId] = React.useState<string | null>(null);
  const [selectedResultId, setSelectedResultId] = React.useState<string | null>(null);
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
    () => findActiveResultStep(steps, draft, selectedResultId),
    [draft, selectedResultId, steps],
  );

  const primarySource = draft.sources[0];
  const hasStyleOrText = Boolean(
    primarySource?.styleId?.trim() || primarySource?.text?.trim(),
  );

  const evidenceItems = activeEvStep?.output?.items ?? [];

  return (
    <div className="space-y-4">
      <MethodBanner
        method="extract"
        zh={zh}
        actions={
          <Button
            type="button"
            size="sm"
            onClick={onExtract}
            className="min-h-9 bg-[#13645c] text-xs text-white hover:bg-[#0e524b]"
          >
            <ExternalLink className="size-3.5" />
            {tx(zh, "打开原选材与提炼", "Open full extraction")}
          </Button>
        }
      />

      <div className="rounded-xl border border-teal-800/15 bg-teal-950/[0.03] px-3.5 py-2.5 text-xs leading-relaxed text-muted-foreground dark:bg-teal-900/15">
        {tx(
          zh,
          "完整多书分用途、PDF 校对、AI 自主选材与分批统稿继续由原「选材提炼」工作区承接。此处可针对已有文风和已授权材料按需「查找原句」，核对每条写法的真实出处。",
          "Full multi-book sampling, PDF proofreading, AI selection, and batching stay in the original Extract workspace. Here you can verify original source quotes on demand for any style and its authorized materials.",
        )}
      </div>

      <SourceMaterialsPanel
        mode="single"
        draft={draft}
        styles={styles}
        busy={busy}
        zh={zh}
        markKinds={[]}
        allowNonStyleKinds={["prose", "text"]}
        showMaterialRef
        onChange={onChange}
      />

      {/* Optional query focus for finding specific craft evidence */}
      <div className="space-y-1.5 rounded-xl border bg-card p-3.5">
        <label className="block space-y-1 text-xs">
          <span className="font-medium text-muted-foreground">
            {tx(zh, "要核查的特定写法或说明（可选）", "Specific craft rule to verify (optional)")}
          </span>
          <Input
            value={draft.direction ?? ""}
            disabled={busy}
            onChange={(e) => onChange({ ...draft, direction: e.target.value })}
            placeholder={tx(
              zh,
              "留空则核查当前所选块的全部写法，或输入某条具体写法…",
              "Leave blank to verify all selected blocks, or specify a rule…",
            )}
            className="h-9 text-xs"
          />
        </label>
      </div>

      <ActionBar
        zh={zh}
        busy={busy}
        warning={
          !hasStyleOrText
            ? tx(zh, "请先选择一份文风，或直接点击右上角打开完整选材提炼。", "Pick a style first, or open full extraction above.")
            : null
        }
        estimateLabel={tx(zh, "按需查找原句（先核已有摘录，再按需请求模型）", "On-demand quote verification (local check first, then model if needed)")}
        targetSummary={
          primarySource?.blockIds
            ? tx(zh, `范围：${primarySource.blockIds.length} 个已选块`, `Scope: ${primarySource.blockIds.length} selected block(s)`)
            : tx(zh, "范围：当前文风已启用块与已授权材料交集", "Scope: enabled blocks & authorized material intersection")
        }
        primaryLabel={tx(zh, "查找原句", "Find original quotes")}
        primaryDisabled={!hasStyleOrText}
        onPrimary={() => onCommand("runs", { action: "find_evidence" })}
        onPreview={() => onCommand("preview", { action: "find_evidence" })}
        previewDisabled={!hasStyleOrText}
        leftSlot={
          <Button
            type="button"
            variant="outline"
            size="sm"
            className="min-h-9 text-xs"
            onClick={onExtract}
          >
            <FileSearch className="size-3.5" />
            {tx(zh, "进入旧选材流程", "Legacy extraction")}
          </Button>
        }
      />

      {/* Evidence results */}
      {activeEvStep ? (
        <div className="space-y-3 rounded-xl border bg-card p-3.5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <h3 className="text-sm font-semibold text-foreground">
              {tx(zh, "原句查证结果", "Verified original quotes")}
            </h3>
            <Badge variant="outline" className="text-[11px]">
              {translateStepStatus(activeEvStep.status, zh)}
            </Badge>
          </div>

          <StepRoundBar
            zh={zh}
            label={tx(zh, "查证记录", "Verification runs")}
            steps={evidenceSteps}
            activeStepId={activeEvStep.id}
            onSelect={(id) => setSelectedEvStepId(id)}
          />

          <StepPayloadNotice step={activeEvStep} zh={zh} />

          {evidenceItems.length === 0 ? (
            <p className="text-xs text-muted-foreground">
              {activeEvStep.output?.text ||
                tx(
                  zh,
                  "暂未匹配到可核实的原句；如原件缺失或已重新校对，可重新选择材料。",
                  "No verified quotes found yet; re-select materials if originals changed.",
                )}
            </p>
          ) : (
            <div className="space-y-3">
              {evidenceItems.map((item) => {
                const evs = item.evidence ?? [];
                const verifiedCount = evs.filter((e) => (e.start ?? -1) >= 0).length;
                const unverifiedCount = evs.length - verifiedCount;
                return (
                  <div key={item.id} className="space-y-2 rounded-lg border bg-background p-3">
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <span className="text-xs font-semibold text-foreground">
                        {item.title}
                      </span>
                      <div className="flex items-center gap-1.5">
                        {verifiedCount > 0 ? (
                          <Badge variant="secondary" className="text-[10px]">
                            {tx(zh, `${verifiedCount} 处已核实`, `${verifiedCount} verified`)}
                          </Badge>
                        ) : null}
                        {unverifiedCount > 0 ? (
                          <Badge
                            variant="outline"
                            className="border-amber-500/40 text-[10px] text-amber-800 dark:text-amber-300"
                          >
                            {tx(zh, `${unverifiedCount} 处待核实`, `${unverifiedCount} unverified`)}
                          </Badge>
                        ) : null}
                      </div>
                    </div>
                    {item.reason ? (
                      <p className="text-xs leading-relaxed text-muted-foreground">
                        {item.reason}
                      </p>
                    ) : null}
                    <DetailMapView details={item.details} zh={zh} />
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
          )}

          {locatedQuote ? (
            <div className="space-y-1.5 rounded-lg border border-teal-700/35 bg-teal-950/[0.04] p-3 text-xs dark:bg-teal-900/20">
              <div className="flex items-center justify-between gap-2">
                <span className="font-semibold text-teal-900 dark:text-teal-200">
                  {tx(zh, "原句核对详情", "Quote anchor detail")}
                </span>
                <Button
                  type="button"
                  variant="ghost"
                  size="icon"
                  className="size-6"
                  onClick={() => setLocatedQuote(null)}
                >
                  <X className="size-3.5" />
                </Button>
              </div>
              <div className="text-muted-foreground">
                {locatedQuote.start >= 0
                  ? tx(
                      zh,
                      `块 ${locatedQuote.blockId} · UTF-16 区间 [${locatedQuote.start}, ${locatedQuote.end})`,
                      `Block ${locatedQuote.blockId} · UTF-16 [${locatedQuote.start}, ${locatedQuote.end})`,
                    )
                  : tx(
                      zh,
                      "未能唯一命中偏移（start = -1），请对照原文手动核实，不作模糊替换。",
                      "Could not uniquely anchor offset (start = -1); verify manually against the original.",
                    )}
              </div>
              <blockquote className="border-l-2 border-teal-700/50 pl-3 font-serif text-sm select-text">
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
// 3. FEEDBACK (逆炼) — Annotate prose (external or trial) + Derive task
// ============================================================================

function splitProseIntoSentences(
  text: string,
): Array<{ start: number; end: number; text: string }> {
  if (!text) return [];
  const results: Array<{ start: number; end: number; text: string }> = [];
  const regex = /[^。！？!?\n]+[。！？!?]*["”」』’]?/g;
  let match: RegExpExecArray | null = regex.exec(text);
  while (match) {
    const raw = match[0];
    const trimmed = raw.trim();
    if (trimmed) {
      const lead = raw.indexOf(trimmed);
      const start = match.index + lead;
      const end = start + trimmed.length;
      results.push({ start, end, text: trimmed });
    }
    match = regex.exec(text);
  }
  return results;
}

const QUICK_CHANGE_REMARKS: ReadonlyArray<[string, string]> = [
  ["别替读者说破", "Don't spell out the emotion"],
  ["这里再慢一点", "Slow the pacing here"],
  ["改用可见动作收尾", "End on a visible action"],
];

const QUICK_KEEP_REMARKS: ReadonlyArray<[string, string]> = [
  ["保留这种节奏", "Keep this rhythm"],
  ["这个细节很好", "Great concrete detail"],
  ["对白分寸准确", "Dialogue restraint works well"],
];

export function FeedbackWorkspace({
  draft,
  styles,
  steps,
  busy,
  zh,
  onChange,
  onCommand,
  onTrial,
}: SharedMethodProps) {
  const [subMode, setSubMode] = React.useState<"annotate" | "derive">("annotate");
  const [selectedSpan, setSelectedSpan] = React.useState<{
    start: number;
    end: number;
    quote: string;
  } | null>(null);
  const [noteKind, setNoteKind] = React.useState<"comment" | "keep">("comment");
  const [noteText, setNoteText] = React.useState("");
  const [selectedResultId, setSelectedResultId] = React.useState<string | null>(null);
  const [savingDerivedId, setSavingDerivedId] = React.useState<string | null>(null);

  const styleSource = draft.sources.find((s) => (s.kind ?? "style") === "style");
  const proseSourceIndex = draft.sources.findIndex((s) => s.kind === "prose");
  const proseSource = proseSourceIndex >= 0 ? draft.sources[proseSourceIndex] : null;
  const proseText = proseSource?.text ?? "";

  const writeSteps = React.useMemo(
    () => steps.filter((s) => s.kind === "write" && Boolean(s.output?.text)),
    [steps],
  );
  const deriveSteps = React.useMemo(
    () => steps.filter((s) => s.kind === "derive_task"),
    [steps],
  );
  const latestDeriveStep = deriveSteps[deriveSteps.length - 1] ?? null;

  const resultSteps = React.useMemo(
    () => steps.filter((s) => Boolean(s.output?.style)),
    [steps],
  );
  const activeResultStep = React.useMemo(
    () => findActiveResultStep(steps, draft, selectedResultId),
    [draft, selectedResultId, steps],
  );

  // Editable local copy of derived tasks so user can tweak before saving/running.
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
      name: proseSource?.name || tx(zh, "待批注正文", "Prose to annotate"),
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
  };

  const proseMarks = draft.marks
    .map((m, idx) => ({ mark: m, idx }))
    .filter(({ mark }) => mark.blockId === "prose");

  const sentences = React.useMemo(() => splitProseIntoSentences(proseText), [proseText]);

  const addProseMark = () => {
    if (!selectedSpan) return;
    if (noteKind === "comment" && !noteText.trim()) return;
    const span = makeForgeSpan({
      blockId: "prose",
      start: selectedSpan.start,
      end: selectedSpan.end,
      quote: selectedSpan.quote,
      kind: noteKind,
      comment: noteText.trim(),
    });
    onChange({ ...draft, marks: [...draft.marks, span] });
    setNoteText("");
    setSelectedSpan(null);
  };

  const removeMarkAt = (idx: number) => {
    onChange({ ...draft, marks: draft.marks.filter((_, i) => i !== idx) });
  };

  const hasFeedbackPayload =
    proseMarks.length > 0 || Boolean((draft.feedback ?? "").trim());
  const hasStyleSelected = Boolean(styleSource?.styleId?.trim());

  const saveDerivedTask = async (task: DistillTrialTask, scope: "public" | "style") => {
    if (!task.prompt.trim()) {
      toast.error(tx(zh, "题面不能为空", "Prompt cannot be empty"));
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
        tx(zh, `已存入题库：${saved.title}`, `Saved to task library: ${saved.title}`),
      );
    } catch (error) {
      toast.error(extractErrorMessage(error, tx(zh, "保存题目失败", "Failed to save task")));
    } finally {
      setSavingDerivedId(null);
    }
  };

  const useDerivedTaskInDraft = (task: DistillTrialTask) => {
    const cloned: DistillTrialTask = { ...task, id: createId() };
    onChange({ ...draft, tasks: [...draft.tasks, cloned] });
    toast.success(
      tx(zh, "已加入本记录试写题，可直接发起试写", "Added to session tasks for trial write"),
    );
  };

  return (
    <div className="space-y-4">
      <MethodBanner
        method="feedback"
        zh={zh}
        title={
          subMode === "derive"
            ? tx(zh, "从成文还原写作题目", "Derive a writing task from prose")
            : tx(zh, "你想改哪一句？", "Which line would you like to change?")
        }
        actions={
          styleSource?.styleId ? (
            <Button
              type="button"
              variant="outline"
              size="sm"
              className="min-h-9 text-xs"
              onClick={() => onTrial(styleSource.styleId ?? "")}
            >
              <ExternalLink className="size-3.5" />
              {tx(zh, "原试写轮次批注", "Legacy trial rounds")}
            </Button>
          ) : null
        }
      />

      {/* Mode segmented switch */}
      <div className="grid grid-cols-2 gap-1 rounded-lg bg-muted/60 p-1 text-xs">
        <button
          type="button"
          onClick={() => setSubMode("annotate")}
          className={cn(
            "min-h-9 rounded-md px-3 py-1.5 font-medium transition-colors",
            subMode === "annotate"
              ? "bg-card text-teal-800 shadow-2xs dark:text-teal-300"
              : "text-muted-foreground hover:text-foreground",
          )}
        >
          {tx(zh, "批注正文调校", "Annotate prose & revise")}
        </button>
        <button
          type="button"
          onClick={() => setSubMode("derive")}
          className={cn(
            "min-h-9 rounded-md px-3 py-1.5 font-medium transition-colors",
            subMode === "derive"
              ? "bg-card text-teal-800 shadow-2xs dark:text-teal-300"
              : "text-muted-foreground hover:text-foreground",
          )}
        >
          {tx(zh, "从正文出题", "Derive task from prose")}
        </button>
      </div>

      {subMode === "annotate" ? (
        <>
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
          />

          {/* Prose input + interactive sentence/span annotation */}
          <div className="space-y-3 rounded-xl border bg-card p-3.5">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="flex flex-wrap items-center gap-2">
                <h3 className="text-sm font-semibold text-foreground">
                  {tx(zh, "批注正文", "Prose for annotation")}
                </h3>
                {!proseSource?.stepId ? (
                  <Badge
                    variant="outline"
                    className="border-amber-500/40 bg-amber-500/10 text-[11px] text-amber-900 dark:text-amber-200"
                  >
                    {tx(zh, "外部正文，写作条件未知", "External prose · writing conditions unknown")}
                  </Badge>
                ) : null}
              </div>
              {writeSteps.length > 0 ? (
                <select
                  aria-label={tx(zh, "载入本记录试写正文", "Load trial write text")}
                  value={proseSource?.stepId ?? ""}
                  disabled={busy}
                  onChange={(e) => {
                    const picked = writeSteps.find((s) => s.id === e.target.value);
                    if (picked?.output?.text) {
                      setProseText(picked.output.text, picked.id);
                    }
                  }}
                  className="h-8 rounded-md border border-input bg-background px-2 text-xs text-foreground"
                >
                  <option value="">
                    {tx(zh, "粘贴外部正文或选一次试写…", "Paste external prose or pick a trial…")}
                  </option>
                  {writeSteps.map((ws, idx) => (
                    <option key={ws.id} value={ws.id}>
                      {tx(zh, `试写 #${idx + 1}`, `Trial #${idx + 1}`)}
                      {ws.taskId ? ` (${ws.taskId})` : ""}
                    </option>
                  ))}
                </select>
              ) : null}
            </div>

            <Textarea
              rows={5}
              disabled={busy}
              value={proseText}
              onChange={(e) => setProseText(e.target.value, null)}
              onSelect={(e) => {
                const el = e.currentTarget;
                const start = snapUtf16Offset(proseText, el.selectionStart ?? 0, false);
                const end = snapUtf16Offset(proseText, el.selectionEnd ?? start, true);
                if (end > start) {
                  setSelectedSpan({ start, end, quote: proseText.slice(start, end) });
                }
              }}
              placeholder={tx(
                zh,
                "粘贴需要批注的试写或外部正文，随后在下方点选句子或直接划选片段写批注…",
                "Paste prose to annotate, then click any sentence below or highlight a span…",
              )}
              className="font-serif text-[15px] leading-relaxed"
            />

            {/* Clickable sentence chips for touch-friendly annotation */}
            {sentences.length > 0 ? (
              <div className="space-y-1.5">
                <div className="text-[11px] text-muted-foreground">
                  {tx(
                    zh,
                    "点一句正文写批注（也可在上方文本框划选任意片段）：",
                    "Tap any sentence to annotate (or highlight any span above):",
                  )}
                </div>
                <div className="max-h-56 overflow-y-auto rounded-lg border bg-muted/20 p-3 font-serif text-[15px] leading-8">
                  {sentences.map((sent, idx) => {
                    const isPicked =
                      selectedSpan?.start === sent.start && selectedSpan?.end === sent.end;
                    const hasMark = proseMarks.some(
                      ({ mark }) => mark.start < sent.end && mark.end > sent.start,
                    );
                    return (
                      <button
                        key={`${sent.start}-${idx}`}
                        type="button"
                        onClick={() =>
                          setSelectedSpan({
                            start: sent.start,
                            end: sent.end,
                            quote: sent.text,
                          })
                        }
                        className={cn(
                          "mr-1 inline rounded-xs border-b border-dashed px-0.5 text-left transition-colors",
                          isPicked
                            ? "border-amber-600 bg-amber-500/20 text-foreground"
                            : hasMark
                              ? "border-teal-600 bg-teal-600/15 text-foreground"
                              : "border-teal-700/35 hover:bg-muted",
                        )}
                      >
                        {sent.text}
                      </button>
                    );
                  })}
                </div>
              </div>
            ) : null}

            {/* Active span annotation composer */}
            {selectedSpan ? (
              <div className="space-y-2 rounded-lg border border-teal-700/35 bg-teal-950/[0.04] p-3 dark:bg-teal-900/20">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <span className="text-xs font-medium text-teal-900 dark:text-teal-200">
                    {tx(
                      zh,
                      `已选片段 [${selectedSpan.start}, ${selectedSpan.end})`,
                      `Selected span [${selectedSpan.start}, ${selectedSpan.end})`,
                    )}
                  </span>
                  <div className="flex items-center gap-1">
                    <Button
                      type="button"
                      size="sm"
                      variant={noteKind === "comment" ? "default" : "outline"}
                      className={cn(
                        "h-7 px-2.5 text-xs",
                        noteKind === "comment" && "bg-[#a94c27] text-white hover:bg-[#8f3f1f]",
                      )}
                      onClick={() => setNoteKind("comment")}
                    >
                      {tx(zh, "想改", "Want to change")}
                    </Button>
                    <Button
                      type="button"
                      size="sm"
                      variant={noteKind === "keep" ? "default" : "outline"}
                      className={cn(
                        "h-7 px-2.5 text-xs",
                        noteKind === "keep" && "bg-[#13645c] text-white hover:bg-[#0e524b]",
                      )}
                      onClick={() => setNoteKind("keep")}
                    >
                      {tx(zh, "喜欢 / 保留", "Like / keep")}
                    </Button>
                  </div>
                </div>

                <blockquote className="border-l-2 border-teal-700/50 pl-2.5 font-serif text-sm select-text">
                  {selectedSpan.quote}
                </blockquote>

                <Textarea
                  rows={2}
                  value={noteText}
                  onChange={(e) => setNoteText(e.target.value)}
                  placeholder={
                    noteKind === "keep"
                      ? tx(zh, "这句话好在哪里？（可选）", "What works well here? (optional)")
                      : tx(zh, "这里想怎么改？", "How should this change?")
                  }
                  className="text-xs"
                />

                <div className="flex flex-wrap items-center gap-1.5">
                  {(noteKind === "keep" ? QUICK_KEEP_REMARKS : QUICK_CHANGE_REMARKS).map(
                    ([zhR, enR]) => (
                      <Button
                        key={enR}
                        type="button"
                        variant="outline"
                        size="sm"
                        className="h-7 px-2 text-[11px]"
                        onClick={() => setNoteText(zh ? zhR : enR)}
                      >
                        {zh ? zhR : enR}
                      </Button>
                    ),
                  )}
                </div>

                <div className="flex justify-end gap-1.5">
                  <Button
                    type="button"
                    variant="ghost"
                    size="sm"
                    className="h-8 px-2.5 text-xs"
                    onClick={() => setSelectedSpan(null)}
                  >
                    {tx(zh, "取消", "Cancel")}
                  </Button>
                  <Button
                    type="button"
                    size="sm"
                    disabled={busy || (noteKind === "comment" && !noteText.trim())}
                    className="h-8 bg-[#13645c] px-3 text-xs text-white hover:bg-[#0e524b]"
                    onClick={addProseMark}
                  >
                    <MessageSquarePlus className="size-3.5" />
                    {tx(zh, "记下这条批注", "Add annotation")}
                  </Button>
                </div>
              </div>
            ) : null}

            {/* Existing annotations list */}
            {proseMarks.length > 0 ? (
              <div className="space-y-1.5">
                <div className="text-xs font-medium text-muted-foreground">
                  {tx(zh, `已记录批注（${proseMarks.length} 条）`, `Recorded annotations (${proseMarks.length})`)}
                </div>
                {proseMarks.map(({ mark, idx }) => (
                  <div
                    key={`${mark.start}-${mark.end}-${idx}`}
                    className="flex items-start justify-between gap-2 rounded-lg border bg-background px-3 py-2 text-xs"
                  >
                    <div className="min-w-0 flex-1 space-y-1">
                      <div className="flex flex-wrap items-center gap-1.5">
                        <Badge
                          variant="outline"
                          className={cn(
                            "text-[10px]",
                            mark.kind === "keep"
                              ? "border-teal-600/40 bg-teal-600/10 text-teal-800 dark:text-teal-300"
                              : "border-amber-600/40 bg-amber-600/10 text-amber-900 dark:text-amber-300",
                          )}
                        >
                          {mark.kind === "keep"
                            ? tx(zh, "喜欢", "Like")
                            : tx(zh, "想改", "Change")}
                        </Badge>
                        <span className="truncate font-serif text-foreground">
                          “{mark.quote}”
                        </span>
                      </div>
                      {mark.comment ? (
                        <p className="text-muted-foreground">{mark.comment}</p>
                      ) : null}
                    </div>
                    <Button
                      type="button"
                      variant="ghost"
                      size="icon"
                      disabled={busy}
                      className="size-7 shrink-0 text-muted-foreground hover:text-destructive"
                      onClick={() => removeMarkAt(idx)}
                    >
                      <Trash2 className="size-3.5" />
                    </Button>
                  </div>
                ))}
              </div>
            ) : null}

            {/* Overall feedback */}
            <label className="block space-y-1 text-xs">
              <span className="font-medium text-muted-foreground">
                {tx(zh, "整体意见（可选）", "Overall feedback (optional)")}
              </span>
              <Textarea
                rows={2}
                disabled={busy}
                value={draft.feedback ?? ""}
                onChange={(e) => onChange({ ...draft, feedback: e.target.value })}
                placeholder={tx(
                  zh,
                  "对整段文字节奏、视角或语气的总评…",
                  "Overall impression on pacing, POV, or tone…",
                )}
                className="text-xs"
              />
            </label>
          </div>

          <ActionBar
            zh={zh}
            busy={busy}
            warning={
              !hasStyleSelected
                ? tx(zh, "请先选择要调校的文风版本。", "Select a style version to revise.")
                : !hasFeedbackPayload
                  ? tx(zh, "请先批注至少一句正文，或写下整体意见。", "Add at least one annotation or overall feedback.")
                  : null
            }
            estimateLabel={tx(zh, "预计 1 次调校请求", "Estimated: 1 revision request")}
            targetSummary={tx(
              zh,
              `${proseMarks.length} 条局部批注${draft.feedback?.trim() ? " + 整体意见" : ""}`,
              `${proseMarks.length} span note(s)${draft.feedback?.trim() ? " + overall note" : ""}`,
            )}
            primaryLabel={tx(zh, "按批注调校", "Revise from notes")}
            primaryDisabled={!hasStyleSelected || !hasFeedbackPayload}
            onPrimary={() => onCommand("runs", { action: "revise" })}
            onPreview={() => onCommand("preview", { action: "revise" })}
            previewDisabled={!hasStyleSelected || !hasFeedbackPayload}
          />
        </>
      ) : (
        /* Submode B: Derive task from prose */
        <>
          <div className="space-y-3 rounded-xl border bg-card p-3.5">
            <div className="space-y-1">
              <h3 className="text-sm font-semibold text-foreground">
                {tx(zh, "给模型看的正文", "Source prose to analyze")}
              </h3>
              <p className="text-xs text-muted-foreground">
                {tx(
                  zh,
                  "仅提取起始情境、人物关系、目标与约束，不把原文结尾或标志句式当答案。没有文风也可先存入公共题库。",
                  "Extracts situation, relationships, goals, and constraints without spoiling the ending. Works even without a style.",
                )}
              </p>
            </div>
            <Textarea
              rows={6}
              disabled={busy}
              value={proseText}
              onChange={(e) => setProseText(e.target.value, null)}
              placeholder={tx(zh, "粘贴一段示例正文…", "Paste sample prose…")}
              className="font-serif text-[15px] leading-relaxed"
            />
            <Input
              value={draft.direction ?? ""}
              disabled={busy}
              onChange={(e) => onChange({ ...draft, direction: e.target.value })}
              placeholder={tx(
                zh,
                "出题要求（可选，如：改为自由创作题、侧重对白张力）",
                "Optional guidance (e.g. free writing prompt, focus on dialogue tension)",
              )}
              className="h-9 text-xs"
            />
          </div>

          <ActionBar
            zh={zh}
            busy={busy}
            warning={
              !proseText.trim()
                ? tx(zh, "请先粘贴一段正文再反推出题。", "Paste prose before deriving a task.")
                : null
            }
            estimateLabel={tx(zh, "预计 1 次反推出题请求", "Estimated: 1 task derivation request")}
            primaryLabel={tx(zh, "反推出题", "Derive task")}
            primaryDisabled={!proseText.trim()}
            onPrimary={() => onCommand("runs", { action: "derive_task" })}
            onPreview={() => onCommand("preview", { action: "derive_task" })}
            previewDisabled={!proseText.trim()}
          />

          {latestDeriveStep ? (
            <div className="space-y-3 rounded-xl border bg-card p-3.5">
              <h3 className="text-sm font-semibold text-foreground">
                {tx(zh, "反推得到的题目（可编辑）", "Derived task(s) (editable)")}
              </h3>
              <StepPayloadNotice step={latestDeriveStep} zh={zh} />
              {(latestDeriveStep.output?.tasks ?? []).length === 0 ? (
                <p className="text-xs text-muted-foreground">
                  {latestDeriveStep.output?.text ||
                    tx(zh, "暂未解析出题目。", "No derived task parsed yet.")}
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
                      className="space-y-2.5 rounded-lg border bg-background p-3 text-xs"
                    >
                      <div className="grid grid-cols-1 gap-2 sm:grid-cols-3">
                        <Input
                          value={task.title}
                          onChange={(e) => updateDerived({ title: e.target.value })}
                          placeholder={tx(zh, "题目标题", "Task title")}
                          className="h-8 text-xs sm:col-span-2"
                        />
                        <select
                          value={task.mode || "free"}
                          onChange={(e) => updateDerived({ mode: e.target.value })}
                          className="h-8 rounded-md border border-input bg-background px-2 text-xs text-foreground"
                        >
                          <option value="free">{tx(zh, "自由创作", "Free")}</option>
                          <option value="rewrite">{tx(zh, "改写", "Rewrite")}</option>
                          <option value="continue">{tx(zh, "续写", "Continue")}</option>
                        </select>
                      </div>
                      <Textarea
                        rows={3}
                        value={task.prompt}
                        onChange={(e) => updateDerived({ prompt: e.target.value })}
                        placeholder={tx(zh, "给写作者的题面", "Prompt for the writer")}
                        className="text-xs leading-relaxed"
                      />
                      {task.mode === "rewrite" || task.mode === "continue" ? (
                        <Textarea
                          rows={3}
                          value={task.material}
                          onChange={(e) => updateDerived({ material: e.target.value })}
                          placeholder={tx(zh, "指定底稿或前文", "Base material or preceding text")}
                          className="font-serif text-xs"
                        />
                      ) : null}
                      <Input
                        value={task.focus}
                        onChange={(e) => updateDerived({ focus: e.target.value })}
                        placeholder={tx(
                          zh,
                          "观察重点（仅留给阅读者，不发给写作者）",
                          "Reader focus (never sent to writer)",
                        )}
                        className="h-8 text-xs"
                      />
                      <div className="flex flex-wrap items-center justify-end gap-2">
                        <Button
                          type="button"
                          variant="outline"
                          size="sm"
                          disabled={savingDerivedId === task.id}
                          className="h-8 px-2.5 text-xs"
                          onClick={() => saveDerivedTask(task, "public")}
                        >
                          <Save className="size-3.5" />
                          {tx(zh, "存入公共题库", "Save to public")}
                        </Button>
                        {styleSource?.styleId ? (
                          <Button
                            type="button"
                            variant="outline"
                            size="sm"
                            disabled={savingDerivedId === task.id}
                            className="h-8 px-2.5 text-xs"
                            onClick={() => saveDerivedTask(task, "style")}
                          >
                            <Save className="size-3.5" />
                            {tx(zh, "存入文风题库", "Save to style")}
                          </Button>
                        ) : null}
                        <Button
                          type="button"
                          size="sm"
                          disabled={busy || !task.prompt.trim()}
                          className="h-8 bg-[#13645c] px-3 text-xs text-white hover:bg-[#0e524b]"
                          onClick={() => useDerivedTaskInDraft(task)}
                        >
                          <ArrowRight className="size-3.5" />
                          {tx(zh, "加入试写题", "Use for trial")}
                        </Button>
                      </div>
                    </div>
                  );
                })
              )}
            </div>
          ) : null}
        </>
      )}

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
// 4. CONDENSE (精炼) — Pre-marks, group toggles, visible char delta, local apply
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
}: SharedMethodProps) {
  const reviseSteps = React.useMemo(
    () => steps.filter((s) => s.kind === "revise"),
    [steps],
  );
  const resultSteps = React.useMemo(
    () => steps.filter((s) => Boolean(s.output?.style)),
    [steps],
  );

  const [selectedReviseId, setSelectedReviseId] = React.useState<string | null>(null);
  const [selectedResultId, setSelectedResultId] = React.useState<string | null>(null);
  const [originalFormat, setOriginalFormat] = React.useState(false);
  const [previewTab, setPreviewTab] = React.useState<"formatted" | "markdown" | "original">(
    "formatted",
  );

  const activeReviseStep = React.useMemo(
    () => findActiveAnalysisStep(steps, draft, ["revise"], selectedReviseId),
    [draft, selectedReviseId, steps],
  );
  const activeResultStep = React.useMemo(
    () => findActiveResultStep(steps, draft, selectedResultId),
    [draft, selectedResultId, steps],
  );

  const groupItems: ForgeItem[] = React.useMemo(() => {
    const items = activeReviseStep?.output?.items ?? [];
    const groups = items.filter((it) => it.kind === "group");
    return groups.length > 0 ? groups : items;
  }, [activeReviseStep]);

  const [adoptedIds, setAdoptedIds] = React.useState<Set<string>>(() => new Set());
  const lastReviseKeyRef = React.useRef<string>("");
  React.useEffect(() => {
    const key = activeReviseStep?.id ?? "";
    if (key && key !== lastReviseKeyRef.current) {
      lastReviseKeyRef.current = key;
      setAdoptedIds(new Set(groupItems.map((it) => it.id)));
    }
  }, [activeReviseStep?.id, groupItems]);

  const toggleGroup = (id: string) => {
    setAdoptedIds((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  };

  const originalStyle = activeReviseStep?.original ?? activeResultStep?.original ?? null;
  const localPreview = React.useMemo(
    () => previewPatchesOnStyle(originalStyle, groupItems, adoptedIds),
    [adoptedIds, groupItems, originalStyle],
  );

  const origChars = originalStyle ? countStyleVisibleChars(originalStyle.blocks ?? []) : 0;
  const previewBlocks =
    localPreview.blocks.length > 0
      ? localPreview.blocks
      : (activeReviseStep?.output?.style?.blocks ?? []);
  const nextChars = countStyleVisibleChars(previewBlocks);
  const delta = nextChars - origChars;

  const hasStyle = Boolean(draft.sources[0]?.styleId?.trim());

  return (
    <div className="space-y-4">
      <MethodBanner method="condense" zh={zh} />

      <SourceMaterialsPanel
        mode="single"
        draft={draft}
        styles={styles}
        busy={busy}
        zh={zh}
        markKinds={["lock", "delete", "keep"]}
        showTemplatePicker
        minSourcesHint={tx(
          zh,
          "可先在块正文中划选圈定「拟删」「务必保留」或「锁定原句」，再开始精炼。",
          "Optionally mark spans as delete, must-keep, or verbatim lock before running Condense.",
        )}
        onChange={onChange}
      />

      <ActionBar
        zh={zh}
        busy={busy}
        warning={
          !hasStyle
            ? tx(zh, "请先选择一份需要精炼的文风。", "Select a style to condense.")
            : null
        }
        estimateLabel={tx(zh, "预计 1 次精炼分析与排版请求", "Estimated: 1 condense request")}
        targetSummary={tx(
          zh,
          `已圈定 ${draft.marks.length} 处标记 · 源稿格式永不写回`,
          `${draft.marks.length} pre-mark(s) · source formatting is never overwritten`,
        )}
        primaryLabel={tx(zh, "开始精炼", "Run condense")}
        primaryDisabled={!hasStyle}
        onPrimary={() => onCommand("runs", { action: "revise" })}
        onPreview={() => onCommand("preview", { action: "revise" })}
        previewDisabled={!hasStyle}
      />

      {/* Group-by-group cut/restore & local recompute */}
      {activeReviseStep && groupItems.length > 0 ? (
        <div className="space-y-3 rounded-xl border bg-card p-3.5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex flex-wrap items-center gap-2">
              <Scissors className="size-4 text-teal-700 dark:text-teal-300" />
              <h3 className="text-sm font-semibold text-foreground">
                {tx(zh, "删并建议（逐组取舍）", "Suggested cuts (toggle by group)")}
              </h3>
              <Badge variant="secondary" className="text-[11px]">
                {tx(
                  zh,
                  `已采纳 ${adoptedIds.size} / ${groupItems.length} 组`,
                  `${adoptedIds.size} / ${groupItems.length} adopted`,
                )}
              </Badge>
            </div>
            <Button
              type="button"
              variant="ghost"
              size="sm"
              className="h-7 px-2 text-xs"
              onClick={() => setAdoptedIds(new Set(groupItems.map((it) => it.id)))}
            >
              <RotateCcw className="size-3" />
              {tx(zh, "恢复默认建议", "Reset to suggested")}
            </Button>
          </div>

          <StepRoundBar
            zh={zh}
            label={tx(zh, "精炼轮次", "Condense runs")}
            steps={reviseSteps}
            activeStepId={activeReviseStep.id}
            onSelect={(id) => setSelectedReviseId(id)}
          />

          <StepPayloadNotice step={activeReviseStep} zh={zh} />

          <div className="space-y-2">
            {groupItems.map((item) => {
              const adopted = adoptedIds.has(item.id);
              const patches = item.patches ?? [];
              const hasPatches = patches.length > 0;
              return (
                <div
                  key={item.id}
                  className={cn(
                    "space-y-2 rounded-lg border px-3 py-2.5 text-xs",
                    adopted
                      ? "border-teal-700/30 bg-background"
                      : "bg-muted/25 opacity-85",
                  )}
                >
                  <div className="flex flex-wrap items-start justify-between gap-2">
                    <div className="min-w-0 flex-1 space-y-0.5">
                      <div className="font-semibold text-foreground">{item.title}</div>
                      {item.reason ? (
                        <p className="text-muted-foreground">{item.reason}</p>
                      ) : null}
                    </div>
                    <Button
                      type="button"
                      size="sm"
                      variant={adopted ? "outline" : "secondary"}
                      disabled={busy}
                      className="h-7 shrink-0 px-2.5 text-xs"
                      onClick={() => toggleGroup(item.id)}
                    >
                      {adopted
                        ? tx(zh, "恢复原文", "Restore")
                        : tx(zh, "采用删并", "Apply cut")}
                    </Button>
                  </div>

                  {hasPatches ? (
                    <div className="space-y-1.5">
                      {patches.map((patch, idx) => (
                        <div
                          key={`${patch.blockId}-${patch.start}-${idx}`}
                          className="rounded-md border bg-muted/20 px-2.5 py-1.5 font-serif text-sm leading-relaxed"
                        >
                          {patch.before ? (
                            <div
                              className={cn(
                                "whitespace-pre-wrap break-words select-text",
                                adopted
                                  ? "text-rose-800 line-through dark:text-rose-300"
                                  : "text-foreground",
                              )}
                            >
                              {patch.before}
                            </div>
                          ) : null}
                          {adopted && patch.after ? (
                            <div className="mt-1 whitespace-pre-wrap break-words select-text text-teal-800 dark:text-teal-300">
                              → {patch.after}
                            </div>
                          ) : null}
                          {adopted && !patch.after ? (
                            <div className="mt-0.5 font-sans text-[11px] text-rose-700 dark:text-rose-300">
                              {tx(zh, "（已删去）", "(Deleted)")}
                            </div>
                          ) : null}
                        </div>
                      ))}
                    </div>
                  ) : (
                    <div className="rounded-md border border-dashed bg-muted/20 px-2.5 py-1.5 text-[11px] text-muted-foreground">
                      {tx(
                        zh,
                        "本组为整块重排，无法分段还原；可切换整组采纳或在下方成品区手动编辑。",
                        "Whole-block rewrite (not segment-mapped); toggle the entire group or edit manually below.",
                      )}
                    </div>
                  )}

                  <DetailMapView details={item.details} zh={zh} />
                </div>
              );
            })}
          </div>

          {localPreview.overlappingItemIds.size > 0 ? (
            <div className="flex items-start gap-2 rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-900 dark:text-amber-200">
              <AlertTriangle className="mt-0.5 size-3.5 shrink-0" />
              <span>
                {tx(
                  zh,
                  "部分补丁区间存在重叠，本地预览已跳过重叠段，请点下方「应用所选重算」以服务端结果为准。",
                  "Some patch spans overlap; click Apply & recompute below to get the authoritative server result.",
                )}
              </span>
            </div>
          ) : null}

          {/* Visible character count + quick preview + apply recompute */}
          <div className="space-y-2.5 border-t pt-3">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="flex flex-wrap items-center gap-2 text-xs">
                <span className="font-semibold text-foreground">
                  {delta < 0
                    ? tx(zh, `净减 ${-delta} 字`, `Net ${delta} chars`)
                    : delta > 0
                      ? tx(zh, `净增 ${delta} 字`, `Net +${delta} chars`)
                      : tx(zh, "净变化 0 字", "0 net change")}
                </span>
                <span className="text-muted-foreground">
                  {tx(
                    zh,
                    `（原 ${origChars} → 现 ${nextChars}，按可见文字计，不含空白与 Markdown 标记）`,
                    `(${origChars} → ${nextChars} visible code points, excl. whitespace & Markdown)`,
                  )}
                </span>
              </div>

              <label className="flex cursor-pointer items-center gap-2 text-xs">
                <Switch
                  checked={originalFormat}
                  disabled={busy}
                  onCheckedChange={setOriginalFormat}
                />
                <span>{tx(zh, "切回原排版", "Keep original format")}</span>
              </label>
            </div>

            <div className="grid grid-cols-3 gap-1 rounded-lg bg-muted/60 p-1 text-xs">
              {(
                [
                  ["formatted", tx(zh, "精炼预览", "Condensed")],
                  ["markdown", "Markdown"],
                  ["original", tx(zh, "原稿", "Original")],
                ] as const
              ).map(([k, label]) => (
                <button
                  key={k}
                  type="button"
                  onClick={() => setPreviewTab(k)}
                  className={cn(
                    "min-h-8 rounded-md px-2 py-1 font-medium",
                    previewTab === k
                      ? "bg-card text-teal-800 shadow-2xs dark:text-teal-300"
                      : "text-muted-foreground",
                  )}
                >
                  {label}
                </button>
              ))}
            </div>

            <div className="max-h-72 overflow-y-auto rounded-lg border bg-muted/20 p-3">
              {previewTab === "markdown" ? (
                <pre className="whitespace-pre-wrap break-words font-mono text-xs select-text">
                  {styleBlocksToRawMarkdown(previewBlocks)}
                </pre>
              ) : previewTab === "original" && originalStyle ? (
                <SimpleMarkdownView text={styleBlocksToText(originalStyle)} />
              ) : (
                <SimpleMarkdownView
                  text={styleBlocksToRawMarkdown(previewBlocks)}
                  className="font-serif text-[15px]"
                />
              )}
            </div>

            <div className="flex flex-wrap items-center justify-between gap-2">
              <span className="text-[11px] text-muted-foreground">
                {tx(
                  zh,
                  "本地重算不会再发模型请求，会生成新候选步骤并更新当前结果。",
                  "Local recompute makes no model call; it creates a new candidate step from your selection.",
                )}
              </span>
              <Button
                type="button"
                size="sm"
                disabled={busy}
                className="min-h-9 bg-[#13645c] px-4 text-xs font-semibold text-white hover:bg-[#0e524b]"
                onClick={() =>
                  onCommand("draft", {
                    action: "apply",
                    stepId: activeReviseStep.id,
                    itemIds: Array.from(adoptedIds),
                    originalFormat,
                  })
                }
              >
                <RefreshCw className="size-3.5" />
                {tx(zh, "应用所选并本地重算", "Apply selection & recompute")}
              </Button>
            </div>
          </div>
        </div>
      ) : null}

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
// 5. GENERALIZE (化炼) — Dependency detection, keep vs extract, scene-shift trial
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
}: SharedMethodProps) {
  const reviseSteps = React.useMemo(
    () => steps.filter((s) => s.kind === "revise"),
    [steps],
  );
  const resultSteps = React.useMemo(
    () => steps.filter((s) => Boolean(s.output?.style)),
    [steps],
  );

  const [selectedReviseId, setSelectedReviseId] = React.useState<string | null>(null);
  const [selectedResultId, setSelectedResultId] = React.useState<string | null>(null);

  const activeReviseStep = React.useMemo(
    () => findActiveAnalysisStep(steps, draft, ["revise"], selectedReviseId),
    [draft, selectedReviseId, steps],
  );
  const activeResultStep = React.useMemo(
    () => findActiveResultStep(steps, draft, selectedResultId),
    [draft, selectedResultId, steps],
  );

  const depItems: ForgeItem[] = React.useMemo(() => {
    const items = activeReviseStep?.output?.items ?? [];
    const deps = items.filter((it) => it.kind === "dependency");
    return deps.length > 0 ? deps : items;
  }, [activeReviseStep]);

  const [selectedDepIds, setSelectedDepIds] = React.useState<Set<string>>(() => new Set());
  const lastReviseRef = React.useRef<string>("");
  React.useEffect(() => {
    const key = activeReviseStep?.id ?? "";
    if (key && key !== lastReviseRef.current) {
      lastReviseRef.current = key;
      setSelectedDepIds(new Set(depItems.map((it) => it.id)));
    }
  }, [activeReviseStep?.id, depItems]);

  const toggleDep = (id: string) => {
    setSelectedDepIds((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  };

  const hasStyle = Boolean(draft.sources[0]?.styleId?.trim());

  return (
    <div className="space-y-4">
      <MethodBanner method="generalize" zh={zh} />

      <SourceMaterialsPanel
        mode="single"
        draft={draft}
        styles={styles}
        busy={busy}
        zh={zh}
        markKinds={["lock"]}
        showTemplatePicker
        minSourcesHint={tx(
          zh,
          "锁定项与无背景依赖的文字将保持原样；人物名或物件本身不等于必删项。",
          "Locked spans and setting-independent lines stay untouched; concrete objects are kept unless you choose to abstract them.",
        )}
        onChange={onChange}
      />

      <div className="space-y-1.5 rounded-xl border bg-card p-3.5">
        <label className="block space-y-1 text-xs">
          <span className="font-medium text-muted-foreground">
            {tx(zh, "目标适用场景或保留提醒（可选）", "Target contexts or preservation note (optional)")}
          </span>
          <Input
            value={draft.direction ?? ""}
            disabled={busy}
            onChange={(e) => onChange({ ...draft, direction: e.target.value })}
            placeholder={tx(
              zh,
              "例如：去掉江边与渡船背景，让它也能写现代医院、办公室或赛场",
              "e.g. Lift ferry/river anchors so it transfers cleanly to modern hospital or office scenes",
            )}
            className="h-9 text-xs"
          />
        </label>
      </div>

      <ActionBar
        zh={zh}
        busy={busy}
        warning={
          !hasStyle
            ? tx(zh, "请先选择一份需要化炼的文风。", "Select a style to generalize.")
            : null
        }
        estimateLabel={tx(zh, "预计 1 次背景依赖分析与抽象请求", "Estimated: 1 generalize request")}
        primaryLabel={tx(zh, "识别依赖并化炼", "Analyze & generalize")}
        primaryDisabled={!hasStyle}
        onPrimary={() => onCommand("runs", { action: "revise" })}
        onPreview={() => onCommand("preview", { action: "revise" })}
        previewDisabled={!hasStyle}
      />

      {activeReviseStep ? (
        <div className="space-y-3 rounded-xl border bg-card p-3.5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <h3 className="text-sm font-semibold text-foreground">
              {tx(zh, "背景依赖取舍", "Setting dependencies")}
            </h3>
            <Badge variant="secondary" className="text-[11px]">
              {tx(
                zh,
                `抽出写法 ${selectedDepIds.size} / ${depItems.length} 项`,
                `Abstracting ${selectedDepIds.size} / ${depItems.length}`,
              )}
            </Badge>
          </div>

          <StepRoundBar
            zh={zh}
            label={tx(zh, "化炼轮次", "Generalize runs")}
            steps={reviseSteps}
            activeStepId={activeReviseStep.id}
            onSelect={(id) => setSelectedReviseId(id)}
          />

          <StepPayloadNotice step={activeReviseStep} zh={zh} />

          {depItems.length === 0 ? (
            <p className="text-xs text-muted-foreground">
              {tx(
                zh,
                "未发现需要抽离的强背景依赖，原稿本身已具备较强跨场景迁移能力。",
                "No strong setting dependencies found; the draft is already portable.",
              )}
            </p>
          ) : (
            <div className="space-y-2.5">
              {depItems.map((item) => {
                const extracting = selectedDepIds.has(item.id);
                const firstPatch = item.patches?.[0];
                return (
                  <div
                    key={item.id}
                    className={cn(
                      "space-y-2 rounded-lg border p-3 text-xs",
                      extracting
                        ? "border-teal-700/35 bg-background"
                        : "bg-muted/25",
                    )}
                  >
                    <div className="flex flex-wrap items-start justify-between gap-2">
                      <div className="min-w-0 flex-1 space-y-0.5">
                        <div className="font-semibold text-foreground">{item.title}</div>
                        {item.reason ? (
                          <p className="leading-relaxed text-muted-foreground">
                            {item.reason}
                          </p>
                        ) : null}
                      </div>
                      <Button
                        type="button"
                        size="sm"
                        variant={extracting ? "default" : "outline"}
                        disabled={busy}
                        className={cn(
                          "h-8 shrink-0 px-2.5 text-xs",
                          extracting && "bg-[#13645c] text-white hover:bg-[#0e524b]",
                        )}
                        onClick={() => toggleDep(item.id)}
                      >
                        {extracting
                          ? tx(zh, "已选：抽出写法（点此保留原句）", "Extracting (click to keep original)")
                          : tx(zh, "已选：保留原句（点此抽出写法）", "Keeping original (click to extract)")}
                      </Button>
                    </div>

                    {firstPatch ? (
                      <div className="grid grid-cols-1 gap-2 md:grid-cols-2">
                        <div className="rounded-md border bg-muted/20 p-2.5">
                          <div className="mb-1 text-[11px] font-medium text-muted-foreground">
                            {tx(zh, "原句", "Original")}
                          </div>
                          <p className="font-serif text-sm leading-relaxed whitespace-pre-wrap break-words select-text">
                            {firstPatch.before}
                          </p>
                        </div>
                        <div className="rounded-md border border-teal-700/25 bg-teal-950/[0.03] p-2.5 dark:bg-teal-900/15">
                          <div className="mb-1 text-[11px] font-medium text-teal-800 dark:text-teal-300">
                            {tx(zh, "抽出后的写法", "Generalized craft")}
                          </div>
                          <p className="font-serif text-sm leading-relaxed whitespace-pre-wrap break-words select-text">
                            {firstPatch.after || item.proposal}
                          </p>
                        </div>
                      </div>
                    ) : item.proposal ? (
                      <div className="rounded-md border border-teal-700/25 bg-teal-950/[0.03] p-2.5 dark:bg-teal-900/15">
                        <div className="mb-1 text-[11px] font-medium text-teal-800 dark:text-teal-300">
                          {tx(zh, "抽出后的写法", "Generalized craft")}
                        </div>
                        <p className="font-serif text-sm leading-relaxed whitespace-pre-wrap break-words select-text">
                          {item.proposal}
                        </p>
                      </div>
                    ) : null}

                    <DetailMapView details={item.details} zh={zh} />
                    <EvidenceListView
                      evidence={item.evidence ?? []}
                      sources={draft.sources}
                      styles={styles}
                      zh={zh}
                    />
                  </div>
                );
              })}

              <div className="flex flex-wrap items-center justify-between gap-2 border-t pt-2.5">
                <span className="text-[11px] text-muted-foreground">
                  {tx(
                    zh,
                    "仅替换选中项，保留原句和锁定文字不作改动。",
                    "Replaces only selected dependencies; kept originals and locks remain untouched.",
                  )}
                </span>
                <Button
                  type="button"
                  size="sm"
                  disabled={busy}
                  className="min-h-9 bg-[#13645c] px-4 text-xs font-semibold text-white hover:bg-[#0e524b]"
                  onClick={() =>
                    onCommand("draft", {
                      action: "apply",
                      stepId: activeReviseStep.id,
                      itemIds: Array.from(selectedDepIds),
                      originalFormat: false,
                    })
                  }
                >
                  <RefreshCw className="size-3.5" />
                  {tx(zh, "按取舍本地重算", "Apply choices & recompute")}
                </Button>
              </div>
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
          trialTabLabel={tx(zh, "换场试写", "Scene-shift trial")}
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
// 6. BRANCH (衍炼) — Semantic keep + literal locks + direction + multi-branch
// ============================================================================

const BRANCH_DIRECTION_CHIPS: ReadonlyArray<[string, string]> = [
  ["添一点冷幽默", "Add dry humor"],
  ["更急促利落", "Faster, crisper pace"],
  ["更温柔含蓄", "Warmer & gentler"],
  ["增强留白与停顿", "More silence & restraint"],
];

export function BranchWorkspace({
  draft,
  styles,
  steps,
  busy,
  zh,
  onChange,
  onCommand,
  onTrial,
}: SharedMethodProps) {
  const resultSteps = React.useMemo(
    () => steps.filter((s) => Boolean(s.output?.style)),
    [steps],
  );
  const [selectedResultId, setSelectedResultId] = React.useState<string | null>(null);

  const activeResultStep = React.useMemo(
    () => findActiveResultStep(steps, draft, selectedResultId),
    [draft, selectedResultId, steps],
  );

  const hasStyle = Boolean(draft.sources[0]?.styleId?.trim());
  const hasDirection = Boolean((draft.direction ?? "").trim());
  const lockCount = draft.marks.filter((m) => (m.kind ?? "lock") === "lock").length;

  return (
    <div className="space-y-4">
      <MethodBanner
        method="branch"
        zh={zh}
        badge={tx(zh, "母本保留", "Parent preserved")}
      />

      <SourceMaterialsPanel
        mode="single"
        draft={draft}
        styles={styles}
        busy={busy}
        zh={zh}
        markKinds={["lock"]}
        showTemplatePicker
        minSourcesHint={tx(
          zh,
          "字面约束请用上方「锁整块 / 选段锁句」强制还原；语义约束请写在下方「保留特征」。",
          "Use span/block locks above for verbatim preservation; describe semantic traits to preserve below.",
        )}
        onChange={onChange}
      />

      <div className="space-y-3 rounded-xl border bg-card p-3.5">
        <label className="block space-y-1.5 text-xs">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <span className="font-semibold text-foreground">
              {tx(zh, "语义保留的特征（血缘约束）", "Semantic traits to keep")}
            </span>
            {lockCount > 0 ? (
              <Badge variant="outline" className="text-[10px]">
                {tx(zh, `另含 ${lockCount} 处字面锁定`, `+ ${lockCount} literal lock(s)`)}
              </Badge>
            ) : null}
          </div>
          <Textarea
            rows={2}
            disabled={busy}
            value={draft.keep ?? ""}
            onChange={(e) => onChange({ ...draft, keep: e.target.value })}
            placeholder={tx(
              zh,
              "例如：保留外部观察视角、让物件和动作传情、句尾留停顿（不逐字锁死）",
              "e.g. Keep external POV, convey emotion through objects/actions, end sentences with quiet pauses",
            )}
            className="text-xs leading-relaxed"
          />
        </label>

        <div className="space-y-1.5">
          <label className="block space-y-1 text-xs">
            <span className="font-semibold text-foreground">
              {tx(zh, "希望变化的方向", "Direction of variation")}
            </span>
            <Textarea
              rows={2}
              disabled={busy}
              value={draft.direction ?? ""}
              onChange={(e) => onChange({ ...draft, direction: e.target.value })}
              placeholder={tx(
                zh,
                "描述想要衍生出的变化，例如：添一点一本正经的冷幽默，让回答与处境错开半步…",
                "Describe how this branch should diverge, e.g. add deadpan humor where replies slightly miss the situation…",
              )}
              className="text-xs leading-relaxed"
            />
          </label>
          <div className="flex flex-wrap gap-1.5">
            {BRANCH_DIRECTION_CHIPS.map(([zhChip, enChip]) => {
              const text = zh ? zhChip : enChip;
              const on = (draft.direction ?? "").trim() === text;
              return (
                <Button
                  key={enChip}
                  type="button"
                  size="sm"
                  variant={on ? "secondary" : "outline"}
                  disabled={busy}
                  className={cn(
                    "h-7 px-2.5 text-xs",
                    on && "border-teal-700/40 text-teal-800 dark:text-teal-300",
                  )}
                  onClick={() => onChange({ ...draft, direction: text })}
                >
                  {text}
                </Button>
              );
            })}
          </div>
        </div>
      </div>

      <ActionBar
        zh={zh}
        busy={busy}
        warning={
          !hasStyle
            ? tx(zh, "请先选择一份母本文风。", "Select a parent style first.")
            : !hasDirection
              ? tx(zh, "请先写下希望变化的方向。", "Describe a variation direction first.")
              : null
        }
        estimateLabel={tx(zh, "预计 1 次分支生成请求", "Estimated: 1 branch generation request")}
        targetSummary={tx(
          zh,
          "可连续生成多条分支并随时切换对照，母本永不改动",
          "Multiple branches can coexist for side-by-side comparison; parent style stays unchanged",
        )}
        primaryLabel={tx(zh, "生成新分支", "Generate branch")}
        primaryDisabled={!hasStyle || !hasDirection}
        onPrimary={() => onCommand("runs", { action: "revise" })}
        onPreview={() => onCommand("preview", { action: "revise" })}
        previewDisabled={!hasStyle || !hasDirection}
        leftSlot={
          resultSteps.length > 0 ? (
            <span className="inline-flex items-center gap-1 text-xs text-muted-foreground">
              <GitBranch className="size-3.5 text-teal-700 dark:text-teal-300" />
              {tx(zh, `已有 ${resultSteps.length} 支候选`, `${resultSteps.length} branch(es) ready`)}
            </span>
          ) : null
        }
      />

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
          saveLabel={tx(zh, "另存分支", "Save branch")}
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
