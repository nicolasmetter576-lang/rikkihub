import * as React from "react";
import { Sparkles } from "lucide-react";
import { useTranslation } from "react-i18next";

import Markdown from "~/components/markdown/markdown";
import type { ReasoningPart as UIReasoningPart } from "~/types";
import Think from "~/assets/think.svg?react";
import {
  extractStreamingThinkingTitle,
  isCompactSummarySegment,
  normalizeReasoningSegment,
  serverNow,
} from "~/lib/utils";

import { useSettingsStore } from "~/stores";

import { ControlledChainOfThoughtStep } from "../chain-of-thought";

interface ReasoningStepPartProps {
  reasoning: UIReasoningPart;
  segments?: string[];
  isCompactSummaryList?: boolean;
  keepPreviewWhileTrailing?: boolean;
  collapsedAdaptiveWidth?: boolean;
  isFirst?: boolean;
  isLast?: boolean;
}

enum ReasoningCardState {
  Collapsed = "collapsed",
  Preview = "preview",
  Expanded = "expanded",
}

function formatDuration(createdAt?: string, finishedAt?: string | null): number | null {
  if (!createdAt) return null;

  const start = Date.parse(createdAt);
  if (Number.isNaN(start)) return null;

  const end = finishedAt ? Date.parse(finishedAt) : serverNow();
  if (Number.isNaN(end)) return null;

  const seconds = Math.max((end - start) / 1000, 0);
  if (seconds < 0.05) return null;

  return Math.round(seconds * 10) / 10;
}

// The ticking duration lives in these small components so the 100ms interval only
// re-renders the label/extra text instead of the whole reasoning step (markdown included).
function useReasoningDuration(
  createdAt: string | undefined,
  finishedAt: string | null | undefined,
  loading: boolean,
): number | null {
  const [duration, setDuration] = React.useState<number | null>(() =>
    formatDuration(createdAt, finishedAt),
  );

  React.useEffect(() => {
    setDuration(formatDuration(createdAt, finishedAt));
    if (!loading) return;
    const id = setInterval(() => {
      setDuration(formatDuration(createdAt, finishedAt));
    }, 100);
    return () => clearInterval(id);
  }, [loading, createdAt, finishedAt]);

  return duration;
}

function ReasoningStepLabel({
  createdAt,
  finishedAt,
  loading,
  thinkingTitle,
  hasVisibleContent,
}: {
  createdAt?: string;
  finishedAt?: string | null;
  loading: boolean;
  thinkingTitle: string | null;
  hasVisibleContent: boolean;
}) {
  const { t } = useTranslation("message");
  const duration = useReasoningDuration(createdAt, finishedAt, loading);
  const showThinkingTitle = loading && thinkingTitle != null;

  return (
    <span className="text-foreground text-xs font-medium">
      {showThinkingTitle
        ? thinkingTitle
        : !loading && !hasVisibleContent
          ? t("message_parts.deep_thinking_no_summary")
          : duration !== null
            ? t("message_parts.thinking_seconds", { seconds: duration.toFixed(1) })
            : t("message_parts.deep_thinking")}
    </span>
  );
}

function ReasoningStepDurationExtra({
  createdAt,
  finishedAt,
  loading,
  show,
}: {
  createdAt?: string;
  finishedAt?: string | null;
  loading: boolean;
  show: boolean;
}) {
  const duration = useReasoningDuration(createdAt, finishedAt, loading);
  if (!show || duration === null) return null;
  return <span className="text-muted-foreground text-xs">{duration.toFixed(1)}s</span>;
}

export function ReasoningStepPart({
  reasoning,
  segments: providedSegments,
  isCompactSummaryList: providedCompact,
  keepPreviewWhileTrailing = false,
  collapsedAdaptiveWidth = false,
  isFirst,
  isLast,
}: ReasoningStepPartProps) {
  const loading = reasoning.finishedAt == null;
  const displaySetting = useSettingsStore((state) => state.settings?.displaySetting);
  const [expandState, setExpandState] = React.useState<ReasoningCardState>(
    ReasoningCardState.Collapsed,
  );
  const contentRef = React.useRef<HTMLDivElement>(null);
  const segments = React.useMemo(() => {
    if (providedSegments !== undefined) return providedSegments;
    const normalized = normalizeReasoningSegment(reasoning.reasoning);
    return normalized ? [normalized] : [];
  }, [providedSegments, reasoning.reasoning]);
  const hasVisibleContent = segments.length > 0;
  const isCompactSummaryList =
    providedCompact ?? (segments.length >= 2 && segments.every(isCompactSummarySegment));
  const thinkingTitle = React.useMemo(
    () => (hasVisibleContent ? extractStreamingThinkingTitle(segments, reasoning.reasoning) : null),
    [hasVisibleContent, segments, reasoning.reasoning],
  );
  const showThinkingTitle = loading && thinkingTitle != null;
  const showDurationExtra = showThinkingTitle || (!loading && !hasVisibleContent);

  React.useEffect(() => {
    if (loading) {
      if (hasVisibleContent && displaySetting?.showThinkingContent) {
        setExpandState((state) =>
          state === ReasoningCardState.Collapsed ? ReasoningCardState.Preview : state,
        );
      }
      return;
    }

    if (keepPreviewWhileTrailing) return;

    setExpandState((state) => {
      if (state === ReasoningCardState.Collapsed) return state;
      return (displaySetting?.autoCloseThinking ?? true)
        ? ReasoningCardState.Collapsed
        : ReasoningCardState.Expanded;
    });
  }, [
    loading,
    hasVisibleContent,
    keepPreviewWhileTrailing,
    reasoning.reasoning,
    displaySetting?.showThinkingContent,
    displaySetting?.autoCloseThinking,
  ]);

  React.useEffect(() => {
    if (loading && expandState === ReasoningCardState.Preview && contentRef.current) {
      contentRef.current.scrollTop = contentRef.current.scrollHeight;
    }
  }, [loading, expandState, reasoning.reasoning]);

  const onExpandedChange = (nextExpanded: boolean) => {
    if (!hasVisibleContent) return;
    if (loading) {
      setExpandState(nextExpanded ? ReasoningCardState.Expanded : ReasoningCardState.Preview);
      return;
    }

    setExpandState(nextExpanded ? ReasoningCardState.Expanded : ReasoningCardState.Collapsed);
  };

  const preview = expandState === ReasoningCardState.Preview;

  return (
    <div data-part="reasoning" data-reasoning-loading={loading || undefined}>
      <ControlledChainOfThoughtStep
        expanded={hasVisibleContent && expandState === ReasoningCardState.Expanded}
        onExpandedChange={onExpandedChange}
        collapsedAdaptiveWidth={collapsedAdaptiveWidth}
        isFirst={isFirst}
        isLast={isLast}
        icon={
          loading ? (
            <Sparkles className="h-4 w-4 animate-pulse text-primary" />
          ) : (
            <Think className="h-4 w-4 text-primary" />
          )
        }
        label={
          <ReasoningStepLabel
            createdAt={reasoning.createdAt}
            finishedAt={reasoning.finishedAt}
            loading={loading}
            thinkingTitle={thinkingTitle}
            hasVisibleContent={hasVisibleContent}
          />
        }
        extra={
          showDurationExtra ? (
            <ReasoningStepDurationExtra
              createdAt={reasoning.createdAt}
              finishedAt={reasoning.finishedAt}
              loading={loading}
              show={showDurationExtra}
            />
          ) : undefined
        }
        contentVisible={hasVisibleContent && expandState !== ReasoningCardState.Collapsed}
      >
        {hasVisibleContent ? (
          <div
            ref={contentRef}
            className={preview ? "styled-scrollbar relative max-h-24 overflow-y-auto" : undefined}
          >
            {isCompactSummaryList ? (
              <ul className="space-y-1 text-xs" data-reasoning-list="compact">
                {segments.map((segment, index) => (
                  <li key={`${index}-${segment}`} className="flex items-start gap-2">
                    <span className="mt-[0.45rem] h-1 w-1 shrink-0 rounded-full bg-muted-foreground/70" />
                    <div className="min-w-0 flex-1 [&>p]:my-0 [&_.markdown-body>p]:my-0">
                      <Markdown content={segment} className="text-xs" isAnimating={loading} />
                    </div>
                  </li>
                ))}
              </ul>
            ) : (
              <Markdown content={reasoning.reasoning} className="text-xs" isAnimating={loading} />
            )}
          </div>
        ) : undefined}
      </ControlledChainOfThoughtStep>
    </div>
  );
}
