import * as React from "react";
import { useTranslation } from "react-i18next";

import type { ChartDto, ChartSpecDto, ReasoningPart, ToolPart, UIMessagePart, WorkspaceTarget } from "~/types";

import { applyDisplay } from "@overlay/lib/tavern";
import {
  contextCollapsedPartKey,
  contextPartKey,
  segmentMessageParts,
  type ContextDisplayPartMark,
} from "~/lib/context-display";
import { stripMessageTitle, stripTitleFromParts } from "~/lib/message-title";
import { isCompactSummarySegment, normalizeReasoningSegment } from "~/lib/utils";

import { ChainOfThought } from "./chain-of-thought";
import { ContextCollapsedParts, ContextShortenedToggle } from "./context-display-blocks";
import type { ToolApprovalHandler } from "./parts/codemode-tool-part";
import { AudioPart } from "./parts/audio-part";
import { ChartPart } from "./parts/chart-part";
import { DocumentPart } from "./parts/document-part";
import { ImagePart } from "./parts/image-part";
import { ReasoningStepPart } from "./parts/reasoning-step-part";
import { TextPart } from "./parts/text-part";
import { ServerToolPart } from "./parts/server-tool-part";
import { ASK_USER_TOOL_NAME, AskUserToolPart, ToolPart as ToolStepPart } from "./parts/tool-part";
import { VideoPart } from "./parts/video-part";

type ThinkingStep =
  | {
      type: "reasoning";
      reasoning: ReasoningPart;
      segments: string[];
      isCompactSummaryList: boolean;
      partIndex: number;
    }
  | {
      type: "tool";
      tool: ToolPart;
      partIndex: number;
    };

type MessagePartBlock =
  | {
      type: "thinking";
      steps: ThinkingStep[];
    }
  | {
      type: "content";
      part: UIMessagePart;
      index: number;
    }
  | {
      /** A server-validated chart_display call, shown in place like the app's ChartBlock. */
      type: "chart";
      spec: ChartSpecDto;
      index: number;
    };

function isPseudoRead(part: ToolPart): boolean {
  const marker = part.metadata?.pseudo_io as { kind?: unknown } | undefined;
  return marker?.kind === "read";
}

function pickExtremeTimestamp(
  values: Array<string | null | undefined>,
  mode: "min" | "max",
): string | undefined {
  let best: string | undefined;
  let bestMs = mode === "min" ? Number.POSITIVE_INFINITY : Number.NEGATIVE_INFINITY;
  for (const value of values) {
    if (!value) continue;
    const parsed = Date.parse(value);
    if (Number.isNaN(parsed)) {
      if (best === undefined) best = value;
      continue;
    }
    if ((mode === "min" && parsed < bestMs) || (mode === "max" && parsed > bestMs)) {
      bestMs = parsed;
      best = value;
    }
  }
  return best;
}

export function groupIndexedMessageParts(
  items: readonly { part: UIMessagePart; index: number }[],
  charts?: ChartDto[] | null,
): MessagePartBlock[] {
  const result: MessagePartBlock[] = [];
  const chartByIndex = new Map((charts ?? []).map((chart) => [chart.partIndex, chart.spec]));
  let currentThinkingSteps: ThinkingStep[] = [];
  let pendingReasoningParts: ReasoningPart[] = [];
  let pendingReasoningStartIndex = -1;

  const flushReasoningRun = () => {
    if (pendingReasoningParts.length === 0) return;
    const segments: string[] = [];
    for (const part of pendingReasoningParts) {
      const normalized = normalizeReasoningSegment(part.reasoning);
      if (normalized) segments.push(normalized);
    }
    const mergedText = segments.join("\n\n");
    const first = pendingReasoningParts[0];
    let mergedReasoning: ReasoningPart;
    if (pendingReasoningParts.length === 1 && mergedText === first.reasoning) {
      mergedReasoning = first;
    } else {
      const createdAt = pickExtremeTimestamp(
        pendingReasoningParts.map((part) => part.createdAt),
        "min",
      );
      const anyOpen = pendingReasoningParts.some((part) => part.finishedAt == null);
      const finishedAt = anyOpen
        ? null
        : (pickExtremeTimestamp(
            pendingReasoningParts.map((part) => part.finishedAt),
            "max",
          ) ?? first.finishedAt);
      mergedReasoning = {
        ...first,
        reasoning: mergedText,
        createdAt,
        finishedAt,
        metadata: null,
      };
    }
    currentThinkingSteps.push({
      type: "reasoning",
      reasoning: mergedReasoning,
      segments,
      isCompactSummaryList: segments.length >= 2 && segments.every(isCompactSummarySegment),
      partIndex: pendingReasoningStartIndex,
    });
    pendingReasoningParts = [];
    pendingReasoningStartIndex = -1;
  };

  const flushThinkingSteps = () => {
    flushReasoningRun();
    if (currentThinkingSteps.length === 0) return;
    result.push({ type: "thinking", steps: currentThinkingSteps });
    currentThinkingSteps = [];
  };

  items.forEach(({ part, index }) => {
    if (part.type === "notice") {
      return;
    }

    if (part.type === "reasoning") {
      if (pendingReasoningParts.length === 0) {
        pendingReasoningStartIndex = index;
      }
      pendingReasoningParts.push(part);
      return;
    }

    if (part.type === "tool") {
      // Pseudo-tool read/write: the read call only marks where the user's next message goes.
      if (isPseudoRead(part)) return;
      const spec = chartByIndex.get(index);
      if (spec) {
        flushThinkingSteps();
        result.push({ type: "chart", spec, index });
        return;
      }
      flushReasoningRun();
      currentThinkingSteps.push({ type: "tool", tool: part, partIndex: index });
      return;
    }

    flushThinkingSteps();
    result.push({ type: "content", part, index });
  });

  flushThinkingSteps();
  return result;
}

export function groupMessageParts(
  parts: UIMessagePart[],
  charts?: ChartDto[] | null,
): MessagePartBlock[] {
  return groupIndexedMessageParts(
    parts.map((part, index) => ({ part, index })),
    charts,
  );
}

interface MessagePartsProps {
  tavernView?: boolean;
  conversationId?: string;
  messageId?: string;
  expectedWorkspace?: WorkspaceTarget;
  onInsertDraft?: (text: string) => boolean;
  parts: UIMessagePart[];
  /** Text to show instead of the stored one, by part index (MessageDto.display). */
  display?: Record<string, string> | null;
  /** Server-validated charts of this message (MessageDto.charts). */
  charts?: ChartDto[] | null;
  loading?: boolean;
  /** Kept for caller compatibility; CLI sessions share display projection and Tavern HTML rendering. */
  isCliSession?: boolean;
  /** Role of the message: assistant text hides its per-turn title tag. */
  role?: string;
  onToolApproval?: ToolApprovalHandler;
  toolWait?: { index: number; reason: string };
  onClickCitation?: (id: string) => void;
  contextMarks?: readonly ContextDisplayPartMark[] | null;
  contextPartDisplay?: Record<string, string> | null;
  expandedCollapsedPartKeys?: ReadonlySet<string>;
  onToggleCollapsedPartGroup?: (segmentKey: string, trigger?: HTMLButtonElement) => void;
  originalPartKeys?: ReadonlySet<string>;
  onToggleOriginalPart?: (partIndex: number, trigger?: HTMLButtonElement) => void;
  hideTextToggleForIndex?: number | null;
}

function renderContentPart(
  part: UIMessagePart,
  t: (key: string, options?: Record<string, unknown>) => string,
  loading?: boolean,
  onClickCitation?: (id: string) => void,
) {
  switch (part.type) {
    case "text":
      return <TextPart text={part.text} isAnimating={loading} onClickCitation={onClickCitation} />;
    case "image":
      return <ImagePart url={part.url} metadata={part.metadata} />;
    case "video":
      return <VideoPart url={part.url} />;
    case "audio":
      return <AudioPart url={part.url} />;
    case "document":
      return <DocumentPart url={part.url} fileName={part.fileName} mime={part.mime} />;
    case "server_tool":
      return <ServerToolPart part={part} />;
    case "reasoning":
      // Unreachable: groupMessageParts always folds reasoning into thinking blocks.
      return null;
    case "notice":
      return null;
    case "tool":
      return (
        <div className="text-xs text-muted-foreground">{t("message_parts.tool_step_hint")}</div>
      );
  }
}

export const MessageParts = React.memo(
  ({
    conversationId,
    messageId,
    expectedWorkspace,
    onInsertDraft,
    parts,
    display,
    charts,
    loading = false,
    tavernView = false,
    role,
    onToolApproval,
    toolWait,
    onClickCitation,
    contextMarks,
    contextPartDisplay,
    expandedCollapsedPartKeys,
    onToggleCollapsedPartGroup,
    originalPartKeys,
    onToggleOriginalPart,
    hideTextToggleForIndex = null,
  }: MessagePartsProps) => {
    const { t } = useTranslation("message");
    const shownParts = React.useMemo(
      () => stripTitleFromParts(applyDisplay(parts, display), role ?? "", loading),
      [parts, display, role, loading],
    );
    const hasContextMarks = Boolean(contextMarks && contextMarks.length > 0);
    const groupedParts = React.useMemo(
      () => (hasContextMarks ? null : groupMessageParts(shownParts, charts)),
      [hasContextMarks, shownParts, charts],
    );
    const contextSegments = React.useMemo(
      () => (hasContextMarks ? segmentMessageParts(shownParts, contextMarks) : null),
      [hasContextMarks, shownParts, contextMarks],
    );

    const renderBlocks = (
      blocks: MessagePartBlock[],
      options?: { keyPrefix?: string; expandAllThinking?: boolean; applyPartMarks?: boolean },
    ) => {
      const keyPrefix = options?.keyPrefix ?? "";
      return blocks.map((block, blockIndex) => {
        if (block.type === "thinking") {
          if (block.steps.length === 0) return null;

          const isReasoningOnlyBlock = block.steps.every((step) => step.type === "reasoning");
          const hasLoadingReasoning = block.steps.some(
            (step) => step.type === "reasoning" && step.reasoning.finishedAt == null,
          );
          const enableAdaptiveWidth = isReasoningOnlyBlock && !hasLoadingReasoning;
          const firstPendingIndex = block.steps.findIndex(
            (step) =>
              step.type === "tool" &&
              step.tool.output.length === 0 &&
              (step.tool.approvalState.type === "pending" || step.partIndex === toolWait?.index),
          );
          const collapsedVisibleCount = options?.expandAllThinking
            ? block.steps.length
            : firstPendingIndex === -1
              ? 2
              : Math.max(2, block.steps.length - firstPendingIndex);

          return (
            <ChainOfThought
              key={`${keyPrefix}thinking-${block.steps[0]?.partIndex ?? blockIndex}`}
              className="my-1"
              collapsedVisibleCount={collapsedVisibleCount}
              collapsedAdaptiveWidth={enableAdaptiveWidth}
              collapseLabel={t("message_parts.collapse_thinking")}
              showMoreLabel={(hiddenCount) =>
                t("message_parts.expand_thinking_steps", { count: hiddenCount })
              }
              steps={block.steps}
              renderStep={(step, stepIndex, { isFirst, isLast }) => {
                if (step.type === "reasoning") {
                  const stepKey =
                    step.partIndex >= 0
                      ? `reasoning-${step.partIndex}`
                      : (step.reasoning.createdAt ?? `${blockIndex}-${stepIndex}`);
                  const isTrailingInLoadingMessage =
                    loading &&
                    blockIndex === blocks.length - 1 &&
                    stepIndex === block.steps.length - 1;
                  return (
                    <ReasoningStepPart
                      key={stepKey}
                      reasoning={step.reasoning}
                      segments={step.segments}
                      isCompactSummaryList={step.isCompactSummaryList}
                      keepPreviewWhileTrailing={isTrailingInLoadingMessage}
                      collapsedAdaptiveWidth={enableAdaptiveWidth}
                      isFirst={isFirst}
                      isLast={isLast}
                    />
                  );
                }

                const stepKey = `${messageId}:${step.partIndex}:${step.tool.toolName}:${step.tool.toolCallId}`;
                if (step.tool.toolName === ASK_USER_TOOL_NAME) {
                  return (
                    <AskUserToolPart
                      key={stepKey}
                      conversationId={conversationId}
                      messageId={messageId}
                      partIndex={step.partIndex}
                      tool={step.tool}
                      loading={loading && step.tool.output.length === 0}
                      onToolApproval={onToolApproval}
                      isFirst={isFirst}
                      isLast={isLast}
                    />
                  );
                }

                const mark = options?.applyPartMarks ? (contextMarks?.[step.partIndex] ?? null) : null;
                const isShortenedToolOutput = mark?.kind === "TOOL_OUTPUT";
                const showingOriginalTool = Boolean(
                  messageId && originalPartKeys?.has(contextPartKey(messageId, step.partIndex)),
                );

                return (
                  <ToolStepPart
                    key={stepKey}
                    expectedWorkspace={expectedWorkspace}
                    onInsertDraft={onInsertDraft}
                    waitReason={step.partIndex === toolWait?.index ? toolWait.reason : undefined}
                    conversationId={conversationId}
                    messageId={messageId}
                    partIndex={step.partIndex}
                    tool={step.tool}
                    loading={loading && step.tool.output.length === 0}
                    onToolApproval={onToolApproval}
                    isFirst={isFirst}
                    isLast={isLast}
                    contextOutput={isShortenedToolOutput ? (mark.text ?? "") : undefined}
                    showOriginalContextOutput={isShortenedToolOutput ? showingOriginalTool : undefined}
                    onToggleOriginalContextOutput={
                      isShortenedToolOutput && onToggleOriginalPart
                        ? (trigger) => onToggleOriginalPart(step.partIndex, trigger)
                        : undefined
                    }
                  />
                );
              }}
            />
          );
        }

        if (block.type === "chart") {
          return <ChartPart key={`${keyPrefix}chart-${block.index}`} spec={block.spec} />;
        }

        const mark = options?.applyPartMarks ? (contextMarks?.[block.index] ?? null) : null;
        if (mark?.kind === "TEXT" && block.part.type === "text") {
          const showingOriginal = Boolean(
            messageId && originalPartKeys?.has(contextPartKey(messageId, block.index)),
          );
          const rawShortened = contextPartDisplay?.[String(block.index)] ?? mark.text ?? "";
          const shortenedText =
            role === "ASSISTANT" ? stripMessageTitle(rawShortened, false) : rawShortened;
          const textToShow = showingOriginal ? block.part.text : shortenedText;
          const useTavernView =
            showingOriginal &&
            tavernView &&
            !loading &&
            role === "ASSISTANT" &&
            Boolean(messageId) &&
            Boolean(conversationId) &&
            textToShow.includes("```");
          return (
            <React.Fragment key={`${keyPrefix}content-${block.index}`}>
              <TextPart
                text={textToShow}
                isAnimating={loading}
                onClickCitation={onClickCitation}
                contextShortened={!showingOriginal}
                view={
                  useTavernView && conversationId && messageId
                    ? { conversationId, messageId, part: block.index }
                    : undefined
                }
              />
              {hideTextToggleForIndex !== block.index && onToggleOriginalPart && (
                <ContextShortenedToggle
                  showingOriginal={showingOriginal}
                  onToggle={(trigger) => onToggleOriginalPart(block.index, trigger)}
                />
              )}
            </React.Fragment>
          );
        }

        if (
          tavernView &&
          !loading &&
          role === "ASSISTANT" &&
          messageId &&
          conversationId &&
          block.part.type === "text" &&
          block.part.text.includes("```")
        ) {
          return (
            <React.Fragment key={`${keyPrefix}content-${block.index}`}>
              <TextPart
                text={block.part.text}
                onClickCitation={onClickCitation}
                view={{ conversationId, messageId, part: block.index }}
              />
            </React.Fragment>
          );
        }
        return (
          <React.Fragment key={`${keyPrefix}content-${block.index}`}>
            {renderContentPart(block.part, t, loading, onClickCitation)}
          </React.Fragment>
        );
      });
    };

    if (!contextSegments) {
      return <>{renderBlocks(groupedParts ?? [])}</>;
    }

    return (
      <>
        {contextSegments.flatMap((segment) => {
          if (segment.kind === "collapsed") {
            const isExpanded = Boolean(
              messageId && expandedCollapsedPartKeys?.has(contextCollapsedPartKey(messageId, segment.key)),
            );
            return [
              <ContextCollapsedParts
                key={`segment-${segment.key}`}
                toolCount={segment.toolCount}
                expanded={isExpanded}
                onToggle={(trigger) => onToggleCollapsedPartGroup?.(segment.key, trigger)}
              >
                {isExpanded &&
                  renderBlocks(groupIndexedMessageParts(segment.items, charts), {
                    keyPrefix: `${segment.key}:`,
                    expandAllThinking: true,
                    applyPartMarks: false,
                  })}
              </ContextCollapsedParts>,
            ];
          }

          return renderBlocks(groupIndexedMessageParts(segment.items, charts), {
            applyPartMarks: true,
          });
        })}
      </>
    );
  },
);
