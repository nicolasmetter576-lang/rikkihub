import * as React from "react";
import { Check, Copy, FileCode2, Globe, Loader2, ShieldAlert, Terminal, Wrench, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import {
  fetchCodemodeOverflowOutput,
  fetchCodemodeRunLog,
  splitCodemodeConsoleOutput,
  type CodemodeMetadata,
  type CodemodeNestedCallSummary,
  type CodemodeRunLogCallEntry,
  type CodemodeRunLogDocument,
} from "~/lib/codemode-log";
import { copyTextToClipboard } from "~/lib/clipboard";
import { resolveFileUrl } from "~/lib/files";
import type { ToolPart as UIToolPart } from "~/types";

export interface ToolApprovalTargetOptions {
  messageId?: string;
  partIndex?: number;
  expectedScriptSha256?: string;
}

export type ToolApprovalHandler = (
  toolCallId: string,
  approved: boolean,
  reason: string,
  answer?: string,
  options?: ToolApprovalTargetOptions,
) => void | Promise<boolean | void>;

export type CodemodeDrawerTab = "steps" | "script" | "output";

function formatMs(ms?: number): string | null {
  if (ms == null || !Number.isFinite(ms) || ms < 0) return null;
  if (ms < 1000) return `${Math.round(ms)}ms`;
  return `${(ms / 1000).toFixed(1)}s`;
}

function CodemodeDiffBlock({ diff }: { diff: string }) {
  const lines = diff.split("\n");
  return (
    <pre className="mt-1.5 max-h-56 overflow-auto rounded-md border bg-muted/30 p-2 font-mono text-[11px] leading-relaxed">
      {lines.map((line, index) => {
        const cls = line.startsWith("+") && !line.startsWith("+++")
          ? "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300"
          : line.startsWith("-") && !line.startsWith("---")
            ? "bg-rose-500/15 text-rose-700 dark:text-rose-300"
            : line.startsWith("@@")
              ? "text-sky-600 dark:text-sky-400"
              : "text-muted-foreground";
        return (
          <div key={index} className={`whitespace-pre-wrap break-all px-1 ${cls}`}>
            {line || " "}
          </div>
        );
      })}
    </pre>
  );
}

function CodemodeNumberedCode({
  code,
  maxLines,
}: {
  code: string;
  maxLines?: number;
}) {
  const allLines = code.split("\n");
  const visible = maxLines != null ? allLines.slice(0, maxLines) : allLines;
  const truncated = maxLines != null && allLines.length > maxLines;
  return (
    <div className="overflow-auto rounded-md border bg-muted/30 font-mono text-xs leading-relaxed">
      <div className="p-2">
        {visible.map((line, idx) => (
          <div key={idx} className="flex gap-2.5">
            <span className="w-7 shrink-0 select-none text-right text-muted-foreground/60">
              {idx + 1}
            </span>
            <span className="min-w-0 flex-1 whitespace-pre-wrap break-all">{line || " "}</span>
          </div>
        ))}
        {truncated ? (
          <div className="pl-9 text-[11px] text-muted-foreground">
            … (+{allLines.length - visible.length})
          </div>
        ) : null}
      </div>
    </div>
  );
}

export function CodemodeInlineApprovalBar({
  onApprove,
  onDeny,
  onOpenFullScript,
  submitting,
  compact = false,
}: {
  onApprove: () => void | Promise<void>;
  onDeny: (reason: string) => void | Promise<void>;
  onOpenFullScript?: () => void;
  submitting?: boolean;
  compact?: boolean;
}) {
  const { t } = useTranslation("message");
  const [denyExpanded, setDenyExpanded] = React.useState(false);
  const [denyReason, setDenyReason] = React.useState("");

  const submitDeny = async () => {
    await onDeny(denyReason.trim());
    setDenyExpanded(false);
    setDenyReason("");
  };

  return (
    <div
      className={compact ? "space-y-2" : "space-y-2 border-t pt-2.5"}
      onClick={(e) => e.stopPropagation()}
    >
      {denyExpanded ? (
        <div className="flex flex-wrap items-center gap-2">
          <Input
            value={denyReason}
            onChange={(e) => setDenyReason(e.target.value)}
            placeholder={t("tool_part.codemode_deny_placeholder")}
            className="h-8 min-w-[160px] flex-1 text-xs"
            autoFocus
            onKeyDown={(e) => {
              if (e.key === "Enter") {
                e.preventDefault();
                void submitDeny();
              } else if (e.key === "Escape") {
                setDenyExpanded(false);
              }
            }}
          />
          <Button
            type="button"
            size="sm"
            variant="destructive"
            disabled={submitting}
            onClick={() => void submitDeny()}
          >
            {t("tool_part.codemode_confirm_deny")}
          </Button>
          <Button
            type="button"
            size="sm"
            variant="ghost"
            disabled={submitting}
            onClick={() => setDenyExpanded(false)}
          >
            {t("tool_part.codemode_cancel")}
          </Button>
        </div>
      ) : (
        <div className="flex flex-wrap items-center gap-2">
          <Button
            type="button"
            size="sm"
            disabled={submitting}
            onClick={() => void onApprove()}
          >
            <Check className="mr-1 h-3.5 w-3.5" />
            {t("tool_part.codemode_approve")}
          </Button>
          <Button
            type="button"
            size="sm"
            variant="outline"
            disabled={submitting}
            onClick={() => setDenyExpanded(true)}
          >
            <X className="mr-1 h-3.5 w-3.5" />
            {t("tool_part.codemode_deny")}
          </Button>
          {onOpenFullScript ? (
            <Button
              type="button"
              size="sm"
              variant="ghost"
              onClick={onOpenFullScript}
            >
              <FileCode2 className="mr-1 h-3.5 w-3.5" />
              {t("tool_part.codemode_full_script")}
            </Button>
          ) : null}
        </div>
      )}
    </div>
  );
}

export function CodemodeCardLabel({
  meta,
  loading,
  isPending,
  isDenied,
}: {
  meta: CodemodeMetadata | null;
  loading: boolean;
  isPending: boolean;
  isDenied: boolean;
}) {
  const { t } = useTranslation("message");
  const statusKey = isPending
    ? "pending"
    : isDenied
      ? "denied"
      : meta?.codemodeStatus ?? (loading ? "running" : "completed");
  const durationLabel = formatMs(meta?.wallTimeMs);
  const totalCalls = meta?.totalCallCount ?? meta?.calls.length ?? 0;

  return (
    <div className="flex min-w-0 flex-wrap items-center gap-1.5">
      <span className="text-foreground text-sm font-medium">{t("tool_part.codemode_title")}</span>
      <Badge variant={isPending ? "default" : isDenied ? "destructive" : "secondary"} className="h-5 px-1.5 text-[11px]">
        {t(`tool_part.codemode_status.${statusKey}`, { defaultValue: statusKey })}
      </Badge>
      {totalCalls > 0 ? (
        <span className="text-xs text-muted-foreground">
          {t("tool_part.codemode_calls_count", { count: totalCalls })}
        </span>
      ) : null}
      {durationLabel ? (
        <span className="font-mono text-xs text-muted-foreground">{durationLabel}</span>
      ) : null}
    </div>
  );
}

export function CodemodeCardBody({
  meta,
  code,
  loading,
  isPending,
  isExecuted,
  onApprove,
  onDeny,
  onOpenFullScript,
  submitting,
}: {
  meta: CodemodeMetadata | null;
  code: string;
  loading: boolean;
  isPending: boolean;
  isExecuted: boolean;
  onApprove?: () => void | Promise<void>;
  onDeny?: (reason: string) => void | Promise<void>;
  onOpenFullScript: () => void;
  submitting?: boolean;
}) {
  const { t } = useTranslation("message");
  const snap = meta?.pendingSnapshot;
  const gatedIds = snap?.displayedGatedStableIds.length
    ? snap.displayedGatedStableIds
    : (meta?.referencedGatedTools ?? []);
  const subagentGatedIds = snap?.displayedSubagentGatedStableIds.length
    ? snap.displayedSubagentGatedStableIds
    : (meta?.subagentGatedTools ?? []);
  const hasDynamic = snap?.displayedDynamicAccess || meta?.hasDynamicToolAccess;
  const recentCalls = (meta?.calls ?? []).slice(-3);

  return (
    <div className="space-y-2 pt-0.5">
      {/* Capability badges */}
      {meta && (meta.hasFileWrites || meta.hasShellCalls || meta.hasExternalNetwork || meta.memoryWritePaths.length > 0) ? (
        <div className="flex flex-wrap gap-1">
          {meta.hasFileWrites ? (
            <Badge variant="outline" className="h-5 gap-1 px-1.5 text-[11px]">
              <FileCode2 className="h-3 w-3" />
              {t("tool_part.codemode_badge_writes")}
            </Badge>
          ) : null}
          {meta.hasShellCalls ? (
            <Badge variant="outline" className="h-5 gap-1 px-1.5 text-[11px]">
              <Terminal className="h-3 w-3" />
              {t("tool_part.codemode_badge_shell")}
            </Badge>
          ) : null}
          {meta.hasExternalNetwork ? (
            <Badge variant="outline" className="h-5 gap-1 px-1.5 text-[11px]">
              <Globe className="h-3 w-3" />
              {t("tool_part.codemode_badge_network")}
            </Badge>
          ) : null}
          {meta.memoryWritePaths.length > 0 ? (
            <Badge variant="outline" className="h-5 gap-1 px-1.5 text-[11px]">
              {t("tool_part.codemode_badge_memory", { count: meta.memoryWritePaths.length })}
            </Badge>
          ) : null}
        </div>
      ) : null}

      {/* Pending approval review inline section */}
      {isPending ? (
        <div className="space-y-2">
          {(gatedIds.length > 0 || subagentGatedIds.length > 0 || hasDynamic) ? (
            <div className="flex flex-wrap items-center gap-1">
              <ShieldAlert className="h-3.5 w-3.5 text-amber-500" />
              {gatedIds.map((id) => (
                <Badge key={`g-${id}`} variant="secondary" className="h-5 px-1.5 font-mono text-[11px]">
                  {id}
                </Badge>
              ))}
              {subagentGatedIds.map((id) => (
                <Badge key={`sg-${id}`} variant="outline" className="h-5 px-1.5 font-mono text-[11px]">
                  subagent:{id}
                </Badge>
              ))}
              {hasDynamic ? (
                <Badge variant="destructive" className="h-5 px-1.5 text-[11px]">
                  {t("tool_part.codemode_dynamic_access")}
                </Badge>
              ) : null}
            </div>
          ) : null}

          {code ? <CodemodeNumberedCode code={code} maxLines={9} /> : null}

          {onApprove && onDeny ? (
            <CodemodeInlineApprovalBar
              onApprove={onApprove}
              onDeny={onDeny}
              onOpenFullScript={onOpenFullScript}
              submitting={submitting}
              compact
            />
          ) : null}
        </div>
      ) : null}

      {/* Streaming script preview while generating arguments */}
      {!isPending && !isExecuted && loading && code ? (
        <CodemodeNumberedCode code={code} maxLines={6} />
      ) : null}

      {/* Recent nested calls summary */}
      {recentCalls.length > 0 ? (
        <div className="space-y-1">
          {recentCalls.map((call, idx) => (
            <div
              key={call.id ?? `${idx}-${call.name ?? ""}`}
              className="flex items-center justify-between gap-2 rounded bg-muted/40 px-2 py-1 text-xs"
            >
              <span className="flex min-w-0 items-center gap-1.5">
                {call.status === "running" ? (
                  <Loader2 className="h-3 w-3 shrink-0 animate-spin text-primary" />
                ) : (
                  <Wrench className="h-3 w-3 shrink-0 text-muted-foreground" />
                )}
                <span className="truncate font-mono font-medium">{call.name ?? call.stableId ?? "tool"}</span>
                {call.argsPreview ? (
                  <span className="truncate text-muted-foreground">{call.argsPreview}</span>
                ) : null}
              </span>
              <span className="shrink-0 font-mono text-[11px] text-muted-foreground">
                {call.status === "locked"
                  ? t("tool_part.codemode_call_locked")
                  : formatMs(call.durationMs) ?? call.status ?? ""}
              </span>
            </div>
          ))}
        </div>
      ) : null}
    </div>
  );
}

export function CodemodeDrawerBody({
  conversationId,
  tool,
  meta,
  code,
  outputText,
  open,
  activeTab,
  onTabChange,
}: {
  conversationId?: string;
  tool: UIToolPart;
  meta: CodemodeMetadata | null;
  code: string;
  outputText: string;
  open: boolean;
  activeTab: CodemodeDrawerTab;
  onTabChange: (tab: CodemodeDrawerTab) => void;
}) {
  const { t } = useTranslation("message");
  const [runLog, setRunLog] = React.useState<CodemodeRunLogDocument | null>(null);
  const [logLoading, setLogLoading] = React.useState(false);
  const [logMissing, setLogMissing] = React.useState(false);
  const [overflowText, setOverflowText] = React.useState<string | null>(null);
  const [overflowMissing, setOverflowMissing] = React.useState(false);

  const runId = meta?.runId;
  const hasOverflowPath = Boolean(meta?.overflowOutputPath);

  React.useEffect(() => {
    if (!open || !conversationId || !runId || !meta?.logPath) return;
    let alive = true;
    setLogLoading(true);
    setLogMissing(false);
    fetchCodemodeRunLog(conversationId, runId)
      .then((doc) => {
        if (alive) setRunLog(doc);
      })
      .catch(() => {
        if (alive) setLogMissing(true);
      })
      .finally(() => {
        if (alive) setLogLoading(false);
      });
    return () => {
      alive = false;
    };
  }, [open, conversationId, runId, meta?.logPath]);

  React.useEffect(() => {
    if (!open || activeTab !== "output" || !conversationId || !runId || !hasOverflowPath) return;
    let alive = true;
    setOverflowMissing(false);
    fetchCodemodeOverflowOutput(conversationId, runId)
      .then((res) => {
        if (alive) setOverflowText(res.output);
      })
      .catch(() => {
        if (alive) setOverflowMissing(true);
      });
    return () => {
      alive = false;
    };
  }, [open, activeTab, conversationId, runId, hasOverflowPath]);

  const displayedCalls: Array<CodemodeRunLogCallEntry | CodemodeNestedCallSummary> =
    runLog?.calls?.length ? runLog.calls : (meta?.calls ?? []);
  const { mainText, consoleText } = React.useMemo(
    () => splitCodemodeConsoleOutput(overflowText ?? outputText),
    [overflowText, outputText],
  );
  const images = React.useMemo(
    () => tool.output.filter((p) => p.type === "image"),
    [tool.output],
  );

  const handleCopyCode = async () => {
    try {
      await copyTextToClipboard(code);
      toast.success(t("tool_part.codemode_copied"));
    } catch {
      toast.error(t("chat_message.copy_failed"));
    }
  };

  return (
    <div className="space-y-3">
      {/* 3-tab switcher */}
      <div className="inline-flex rounded-lg border bg-muted/40 p-0.5 text-xs">
        {(["steps", "script", "output"] as const).map((tabKey) => (
          <button
            key={tabKey}
            type="button"
            onClick={() => onTabChange(tabKey)}
            className={`rounded-md px-3 py-1.5 font-medium transition-colors ${
              activeTab === tabKey
                ? "bg-background text-foreground shadow-xs"
                : "text-muted-foreground hover:text-foreground"
            }`}
          >
            {t(`tool_part.codemode_tab_${tabKey}`)}
          </button>
        ))}
      </div>

      {activeTab === "steps" ? (
        <div className="space-y-2">
          {logLoading ? (
            <div className="flex items-center gap-2 text-xs text-muted-foreground">
              <Loader2 className="h-3.5 w-3.5 animate-spin" />
              {t("tool_part.subagent_log_loading")}
            </div>
          ) : null}
          {logMissing ? (
            <p className="rounded-md border bg-muted/30 px-2.5 py-2 text-xs text-muted-foreground">
              {t("tool_part.codemode_log_unavailable")}
            </p>
          ) : null}
          {displayedCalls.length === 0 ? (
            <p className="text-xs text-muted-foreground">{t("tool_part.codemode_no_calls")}</p>
          ) : (
            displayedCalls.map((entry, idx) => {
              const diffPreview = "diffPreview" in entry ? entry.diffPreview : undefined;
              return (
                <div key={entry.id ?? idx} className="rounded-lg border p-2.5 text-xs">
                  <div className="flex items-center justify-between gap-2">
                    <span className="font-mono font-medium">
                      {idx + 1}. {entry.name ?? entry.stableId ?? "tool"}
                    </span>
                    <div className="flex items-center gap-1.5">
                      {entry.subagentStepCount != null ? (
                        <Badge variant="outline" className="h-5 px-1.5 text-[11px]">
                          {t("tool_part.subagent_steps", { count: entry.subagentStepCount })}
                        </Badge>
                      ) : null}
                      {formatMs(entry.durationMs) ? (
                        <span className="font-mono text-[11px] text-muted-foreground">
                          {formatMs(entry.durationMs)}
                        </span>
                      ) : null}
                      <Badge
                        variant={
                          entry.status === "error" || entry.status === "locked"
                            ? "destructive"
                            : "secondary"
                        }
                        className="h-5 px-1.5 text-[11px]"
                      >
                        {entry.status ?? "ok"}
                      </Badge>
                    </div>
                  </div>
                  {entry.argsPreview ? (
                    <p className="mt-1 break-all font-mono text-[11px] text-muted-foreground">
                      {entry.argsPreview}
                    </p>
                  ) : null}
                  {entry.errorPreview ? (
                    <p className="mt-1 break-words text-destructive">{entry.errorPreview}</p>
                  ) : null}
                  {diffPreview ? <CodemodeDiffBlock diff={diffPreview} /> : null}
                </div>
              );
            })
          )}
        </div>
      ) : null}

      {activeTab === "script" ? (
        <div className="space-y-2">
          <div className="flex justify-end">
            <Button type="button" size="sm" variant="outline" onClick={() => void handleCopyCode()}>
              <Copy className="mr-1.5 h-3.5 w-3.5" />
              {t("tool_part.codemode_copy_script")}
            </Button>
          </div>
          {code ? (
            <CodemodeNumberedCode code={code} />
          ) : (
            <p className="text-xs text-muted-foreground">{t("tool_part.empty")}</p>
          )}
        </div>
      ) : null}

      {activeTab === "output" ? (
        <div className="space-y-3">
          {overflowMissing ? (
            <p className="rounded-md border bg-muted/30 px-2.5 py-2 text-xs text-muted-foreground">
              {t("tool_part.codemode_log_unavailable")}
            </p>
          ) : null}
          {mainText ? (
            <pre className="max-h-96 overflow-auto whitespace-pre-wrap break-words rounded-md border bg-muted/30 p-3 font-mono text-xs">
              {mainText}
            </pre>
          ) : !consoleText && images.length === 0 ? (
            <p className="text-xs text-muted-foreground">{t("tool_part.acp_no_output")}</p>
          ) : null}
          {images.length > 0 ? (
            <div className="flex flex-wrap gap-2">
              {images.map((part, idx) =>
                part.type === "image" ? (
                  <a
                    key={idx}
                    href={resolveFileUrl(part.url)}
                    target="_blank"
                    rel="noopener noreferrer"
                  >
                    <img
                      alt=""
                      src={resolveFileUrl(part.url)}
                      className="max-h-48 rounded-md border object-contain"
                    />
                  </a>
                ) : null,
              )}
            </div>
          ) : null}
          {consoleText ? (
            <details className="rounded-md border bg-muted/20 p-2 text-xs">
              <summary className="cursor-pointer font-medium text-muted-foreground">
                {t("tool_part.codemode_console_output")}
              </summary>
              <pre className="mt-2 max-h-60 overflow-auto whitespace-pre-wrap break-words font-mono text-[11px]">
                {consoleText}
              </pre>
            </details>
          ) : null}
        </div>
      ) : null}
    </div>
  );
}
