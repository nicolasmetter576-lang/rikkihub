import * as React from "react";
import { useTranslation } from "react-i18next";
import {
  AlertTriangle,
  ArrowLeft,
  Check,
  Loader2,
  Square,
  Terminal,
  X,
} from "lucide-react";

import { Button } from "~/components/ui/button";
import {
  Drawer,
  DrawerContent,
  DrawerDescription,
  DrawerHeader,
  DrawerTitle,
} from "~/components/ui/drawer";
import { useIsMobile } from "~/hooks/use-mobile";
import api from "~/services/api";
import {
  EVENT_BACKGROUND_KEEP_ALIVE,
  EVENT_BACKGROUND_TASKS,
  EVENT_BACKGROUND_TASKS_SYNC,
  EVENT_SETTINGS_STATUS,
  subscribeToEvent,
} from "~/services/events";
import type {
  BackgroundKeepAliveDto,
  BackgroundTaskDto,
  BackgroundTaskLogResponse,
  BackgroundTaskSseEvent,
  BackgroundTaskStopResponse,
  BackgroundTasksResponse,
  UIMessagePart,
} from "~/types";

const LOG_POLL_INTERVAL_MS = 1_200;
const LOG_CHUNK_MAX_BYTES = 32 * 1024;
const MAX_RENDERED_LOG_CHARS = 128 * 1024;

export function isBackgroundTaskActive(status: BackgroundTaskDto["status"]): boolean {
  return status === "starting" || status === "running" || status === "stopping";
}

function safeParseObject(raw: string): Record<string, unknown> | null {
  try {
    const parsed = JSON.parse(raw);
    return parsed && typeof parsed === "object" && !Array.isArray(parsed)
      ? (parsed as Record<string, unknown>)
      : null;
  } catch {
    return null;
  }
}

export function extractBackgroundTaskCommands(
  messages: Array<{ parts: UIMessagePart[] }>,
): Record<string, string> {
  const map: Record<string, string> = {};
  for (const msg of messages) {
    for (const part of msg.parts) {
      if (part.type !== "tool") continue;
      const args = safeParseObject(part.input);
      const command = typeof args?.command === "string" ? args.command.trim() : "";
      if (!command) continue;
      const outText = part.output
        .filter((p) => p.type === "text")
        .map((p) => p.text)
        .join("\n");
      const outObj = safeParseObject(outText);
      const taskId = typeof outObj?.taskId === "string" ? outObj.taskId.trim() : "";
      if (taskId) map[taskId] = command;
      if (part.toolCallId) map[`call:${part.toolCallId}`] = command;
    }
  }
  return map;
}

function resolveTaskCommand(
  task: BackgroundTaskDto,
  commandsByTaskId: Record<string, string>,
): string | undefined {
  return (
    commandsByTaskId[task.taskId] ??
    (task.toolCallId ? commandsByTaskId[`call:${task.toolCallId}`] : undefined)
  );
}

function formatDuration(
  millis: number,
  t: (key: string, opts?: Record<string, unknown>) => string,
): string {
  const sec = Math.max(0, Math.floor(millis / 1000));
  if (sec < 60) return t("background_tasks.duration_seconds", { count: sec });
  if (sec < 3600) {
    return t("background_tasks.duration_minutes", {
      minutes: Math.floor(sec / 60),
      seconds: sec % 60,
    });
  }
  return t("background_tasks.duration_hours", {
    hours: Math.floor(sec / 3600),
    minutes: Math.floor((sec % 3600) / 60),
  });
}

function formatTaskStatus(
  task: BackgroundTaskDto,
  now: number,
  t: (key: string, opts?: Record<string, unknown>) => string,
): string {
  const duration = formatDuration((task.finishedAt ?? now) - task.startedAt, t);
  switch (task.status) {
    case "starting":
      return t("background_tasks.status_starting", { duration });
    case "running":
      return t("background_tasks.status_running", { duration });
    case "stopping":
      return t("background_tasks.status_stopping", { duration });
    case "exited":
      return t("background_tasks.status_exited", {
        code: task.exitCode ?? -1,
        duration,
      });
    case "killed":
      return t("background_tasks.status_stopped", { duration });
    case "interrupted":
      return t("background_tasks.status_interrupted", { duration });
    case "unconfirmed":
      return task.stillAlivePid != null
        ? t("background_tasks.status_unconfirmed_pid", {
            pid: task.stillAlivePid,
            duration,
          })
        : t("background_tasks.status_unconfirmed", { duration });
  }
}

export interface BackgroundTasksStoreValue {
  conversationId: string | undefined;
  tasks: BackgroundTaskDto[];
  keepAlive: BackgroundKeepAliveDto;
  stopTask: (taskId: string) => Promise<BackgroundTaskStopResponse>;
  upsertTask: (task: BackgroundTaskDto) => void;
}

export const BackgroundTasksContext =
  React.createContext<BackgroundTasksStoreValue | null>(null);

export function useBackgroundTasks(conversationId: string | undefined): BackgroundTasksStoreValue {
  const [tasks, setTasks] = React.useState<BackgroundTaskDto[]>([]);
  const [keepAlive, setKeepAlive] = React.useState<BackgroundKeepAliveDto>({
    state: "idle",
    runningCount: 0,
  });

  const upsertTask = React.useCallback(
    (updated: BackgroundTaskDto) => {
      if (!conversationId || updated.conversationId !== conversationId) return;
      setTasks((prev) => {
        const rest = prev.filter((item) => item.taskId !== updated.taskId);
        return [updated, ...rest].sort((a, b) => b.startedAt - a.startedAt);
      });
    },
    [conversationId],
  );

  React.useEffect(() => {
    if (!conversationId) {
      setTasks([]);
      return;
    }
    setTasks([]);
    let cancelled = false;
    let requestSeq = 0;

    const refreshSnapshot = () => {
      const seq = ++requestSeq;
      void api
        .get<BackgroundTasksResponse>(`conversations/${conversationId}/background-tasks`)
        .then((res) => {
          if (cancelled || seq !== requestSeq) return;
          setTasks(res.tasks ?? []);
          if (res.keepAlive) setKeepAlive(res.keepAlive);
        })
        .catch(() => {
          // Keep last known tasks on transient disconnect so UI does not flash empty.
        });
    };

    refreshSnapshot();

    const unsubSync = subscribeToEvent(EVENT_BACKGROUND_TASKS_SYNC, () => {
      if (!cancelled) refreshSnapshot();
    });

    const unsubStatus = subscribeToEvent(EVENT_SETTINGS_STATUS, (raw: unknown) => {
      if (!cancelled && raw === "ready") {
        refreshSnapshot();
      }
    });

    const unsubTasks = subscribeToEvent(EVENT_BACKGROUND_TASKS, (raw: unknown) => {
      const ev = raw as BackgroundTaskSseEvent | null;
      if (!ev || ev.conversationId !== conversationId) return;
      if (ev.kind === "updated" && ev.task) {
        const updated = ev.task;
        setTasks((prev) => {
          const rest = prev.filter((item) => item.taskId !== updated.taskId);
          return [updated, ...rest].sort((a, b) => b.startedAt - a.startedAt);
        });
      } else if (ev.kind === "removed" && Array.isArray(ev.taskIds)) {
        const removedSet = new Set(ev.taskIds);
        setTasks((prev) => prev.filter((item) => !removedSet.has(item.taskId)));
      }
    });

    const unsubKeepAlive = subscribeToEvent(EVENT_BACKGROUND_KEEP_ALIVE, (raw: unknown) => {
      const ka = raw as BackgroundKeepAliveDto | null;
      if (ka && typeof ka.state === "string") {
        setKeepAlive(ka);
      }
    });

    const handleVisibility = () => {
      if (!cancelled && typeof document !== "undefined" && document.visibilityState === "visible") {
        refreshSnapshot();
      }
    };
    const handleOnline = () => {
      if (!cancelled) refreshSnapshot();
    };
    if (typeof document !== "undefined") {
      document.addEventListener("visibilitychange", handleVisibility);
    }
    if (typeof window !== "undefined") {
      window.addEventListener("online", handleOnline);
    }

    return () => {
      cancelled = true;
      unsubSync();
      unsubStatus();
      unsubTasks();
      unsubKeepAlive();
      if (typeof document !== "undefined") {
        document.removeEventListener("visibilitychange", handleVisibility);
      }
      if (typeof window !== "undefined") {
        window.removeEventListener("online", handleOnline);
      }
    };
  }, [conversationId]);

  const stopTask = React.useCallback(
    async (taskId: string): Promise<BackgroundTaskStopResponse> => {
      if (!conversationId) {
        throw new Error("Missing conversationId");
      }
      const res = await api.post<BackgroundTaskStopResponse>(
        `conversations/${conversationId}/background-tasks/${encodeURIComponent(taskId)}/stop`,
        {},
      );
      if (res.task) {
        upsertTask(res.task);
      }
      return res;
    },
    [conversationId, upsertTask],
  );

  return React.useMemo(
    () => ({ conversationId, tasks, keepAlive, stopTask, upsertTask }),
    [conversationId, tasks, keepAlive, stopTask, upsertTask],
  );
}

/**
 * Compact status strip mounted above ChatInput whenever the conversation has background commands.
 */
export function BackgroundTasksStrip({
  tasks,
  keepAlive,
  onOpen,
}: {
  tasks: BackgroundTaskDto[];
  keepAlive: BackgroundKeepAliveDto;
  onOpen: () => void;
}) {
  const { t } = useTranslation("message");
  if (tasks.length === 0) return null;

  const runningCount = tasks.filter((task) => isBackgroundTaskActive(task.status)).length;
  const unconfirmedCount = tasks.filter((task) => task.status === "unconfirmed").length;
  const restricted =
    runningCount > 0 && (keepAlive.state === "restricted" || keepAlive.state === "timed_out");
  const latest = tasks[0];
  const activeTask = tasks.find((task) => isBackgroundTaskActive(task.status)) ?? latest;
  const hasFailure =
    unconfirmedCount > 0 ||
    (runningCount === 0 &&
      (latest.status === "interrupted" ||
        (latest.status === "exited" && latest.exitCode != null && latest.exitCode !== 0)));

  const toneClass =
    unconfirmedCount > 0 || hasFailure
      ? "border-destructive/30 bg-destructive/10 text-destructive"
      : runningCount > 0
        ? "border-primary/30 bg-primary/10 text-primary"
        : "border-border bg-muted/50 text-muted-foreground";

  let label: string;
  if (unconfirmedCount > 0) {
    label = t("background_tasks.unconfirmed_exit_blocked", { count: unconfirmedCount });
  } else if (runningCount > 0) {
    const parts = [
      t("background_tasks.title"),
      t("background_tasks.running_chip", { count: runningCount }),
    ];
    if (activeTask.workspaceName) parts.push(activeTask.workspaceName);
    label = parts.join(" · ");
  } else {
    const parts = [t("background_tasks.summary_chip", { count: tasks.length })];
    if (latest.workspaceName) parts.push(latest.workspaceName);
    if (latest.status === "exited" && latest.exitCode != null) {
      parts.push(`exit ${latest.exitCode}`);
    } else if (latest.status === "killed") {
      parts.push(t("background_tasks.stopped_short"));
    } else if (latest.status === "interrupted") {
      parts.push(t("background_tasks.interrupted_short"));
    }
    label = parts.join(" · ");
  }

  return (
    <div className="mx-auto w-full max-w-3xl px-4 pb-1.5">
      <button
        type="button"
        onClick={onOpen}
        data-testid="background-tasks-strip"
        className={`flex w-full items-center gap-2 rounded-lg border px-2.5 py-1.5 text-left text-xs transition-colors hover:opacity-90 ${toneClass}`}
      >
        {unconfirmedCount > 0 || hasFailure || restricted ? (
          <AlertTriangle className="size-3.5 shrink-0" />
        ) : (
          <Terminal className="size-3.5 shrink-0" />
        )}
        <span className="min-w-0 flex-1 truncate font-medium">{label}</span>
        {restricted && (
          <span
            className="shrink-0 text-[11px] text-destructive"
            title={t("background_tasks.keep_alive_restricted")}
          >
            !
          </span>
        )}
      </button>
    </div>
  );
}

/**
 * Incremental live log viewer: only fetches chunks when `enabled` is true, advancing its own
 * independent offset without touching the model read cursor.
 */
export function BackgroundTaskLiveLog({
  conversationId,
  task,
  enabled,
  onTaskUpdate,
  className = "",
}: {
  conversationId: string;
  task: BackgroundTaskDto;
  enabled: boolean;
  onTaskUpdate?: (task: BackgroundTaskDto) => void;
  className?: string;
}) {
  const { t } = useTranslation("message");
  const [output, setOutput] = React.useState("");
  const [skippedBytes, setSkippedBytes] = React.useState(0);
  const [logTruncated, setLogTruncated] = React.useState(task.logTruncated);
  const [loadError, setLoadError] = React.useState<string | null>(null);
  const [retryTick, setRetryTick] = React.useState(0);
  const offsetRef = React.useRef(0);
  const containerRef = React.useRef<HTMLDivElement | null>(null);
  const onTaskUpdateRef = React.useRef(onTaskUpdate);
  onTaskUpdateRef.current = onTaskUpdate;
  const active = isBackgroundTaskActive(task.status);

  React.useEffect(() => {
    offsetRef.current = 0;
    setOutput("");
    setSkippedBytes(0);
    setLogTruncated(task.logTruncated);
    setLoadError(null);
  }, [conversationId, task.taskId]);

  React.useEffect(() => {
    if (!enabled) return;
    let cancelled = false;
    let timer: ReturnType<typeof setTimeout> | null = null;

    const poll = async () => {
      try {
        const res = await api.get<BackgroundTaskLogResponse>(
          `conversations/${conversationId}/background-tasks/${encodeURIComponent(task.taskId)}/log?offset=${offsetRef.current}&maxBytes=${LOG_CHUNK_MAX_BYTES}`,
        );
        if (cancelled) return;
        setLoadError(null);
        if (res.task) onTaskUpdateRef.current?.(res.task);
        offsetRef.current = res.nextOffset;
        if (res.skippedBytes > 0) setSkippedBytes((prev) => prev + res.skippedBytes);
        if (res.logTruncated) setLogTruncated(true);
        if (res.output) {
          setOutput((prev) => {
            const next = prev + res.output;
            return next.length > MAX_RENDERED_LOG_CHARS
              ? next.slice(next.length - MAX_RENDERED_LOG_CHARS)
              : next;
          });
        }
        const stillActive = res.task ? isBackgroundTaskActive(res.task.status) : active;
        if (stillActive && !cancelled) {
          timer = setTimeout(() => void poll(), LOG_POLL_INTERVAL_MS);
        }
      } catch (err) {
        if (cancelled) return;
        const msg = err instanceof Error && err.message.trim() ? err.message.trim() : "";
        setLoadError(msg);
        if (active) {
          timer = setTimeout(() => void poll(), LOG_POLL_INTERVAL_MS * 2);
        }
      }
    };

    void poll();
    return () => {
      cancelled = true;
      if (timer) clearTimeout(timer);
    };
  }, [active, conversationId, enabled, retryTick, t, task.finishedAt, task.status, task.taskId]);

  React.useEffect(() => {
    const el = containerRef.current;
    if (el) el.scrollTop = el.scrollHeight;
  }, [output]);

  return (
    <div
      ref={containerRef}
      className={`select-text overflow-y-auto rounded-md border bg-muted/40 p-2.5 font-mono text-[11px] leading-relaxed ${className}`}
    >
      {logTruncated ? (
        <div className="mb-1.5 text-[11px] text-destructive">
          {t("background_tasks.log_size_truncated", { path: task.logPath })}
        </div>
      ) : skippedBytes > 0 ? (
        <div className="mb-1.5 text-[11px] text-muted-foreground">
          {t("background_tasks.log_truncated", { path: task.logPath })}
        </div>
      ) : null}
      {loadError !== null && (
        <div className="mb-1.5 flex items-center justify-between gap-2 rounded bg-destructive/10 px-2 py-1 text-[11px] text-destructive">
          <span className="min-w-0 flex-1 break-words">
            {loadError ? `${t("background_tasks.log_load_failed")}: ${loadError}` : t("background_tasks.log_load_failed")}
          </span>
          <Button
            type="button"
            size="sm"
            variant="ghost"
            className="h-5 shrink-0 px-1.5 text-[11px] text-destructive hover:text-destructive"
            onClick={(e) => {
              e.stopPropagation();
              setLoadError(null);
              setRetryTick((n) => n + 1);
            }}
          >
            {t("background_tasks.retry")}
          </Button>
        </div>
      )}
      {output ? (
        <pre className="whitespace-pre-wrap break-words">{output}</pre>
      ) : loadError !== null ? null : (
        <div className="text-muted-foreground">
          {active ? t("background_tasks.no_output_yet") : t("background_tasks.no_output")}
        </div>
      )}
    </div>
  );
}

/**
 * Embedded task status + Stop + expandable incremental live log for workspace_shell background cards.
 * Consumes the shared [BackgroundTasksContext] provided by the conversation page so multiple cards
 * share one authoritative state, HTTP fetch, and SSE subscription.
 */
export function InlineBackgroundTaskBlock({
  conversationId,
  taskId,
  expanded,
}: {
  conversationId: string;
  taskId: string;
  expanded: boolean;
}) {
  const { t } = useTranslation("message");
  const ctx = React.useContext(BackgroundTasksContext);
  const task = React.useMemo(
    () =>
      ctx && ctx.conversationId === conversationId
        ? ctx.tasks.find((item) => item.taskId === taskId)
        : undefined,
    [ctx, conversationId, taskId],
  );
  const [stopping, setStopping] = React.useState(false);
  const [warning, setWarning] = React.useState<string | null>(null);
  const [now, setNow] = React.useState(() => Date.now());

  const active = task ? isBackgroundTaskActive(task.status) : false;
  React.useEffect(() => {
    if (!active) return;
    const id = setInterval(() => setNow(Date.now()), 1_000);
    return () => clearInterval(id);
  }, [active]);

  if (!task || !ctx) return null;

  const canStop = active || task.status === "unconfirmed";

  const handleStop = async (e: React.MouseEvent) => {
    e.stopPropagation();
    setStopping(true);
    setWarning(null);
    try {
      const res = await ctx.stopTask(task.taskId);
      if (!res.confirmed) {
        setWarning(t("background_tasks.unconfirmed_exit_blocked", { count: 1 }));
      }
    } catch {
      setWarning(t("background_tasks.unconfirmed_exit_blocked", { count: 1 }));
    } finally {
      setStopping(false);
    }
  };

  return (
    <div className="space-y-1.5" onClick={(e) => e.stopPropagation()}>
      <div className="flex items-center justify-between gap-2 text-xs">
        <span
          className={
            task.status === "unconfirmed" ||
            task.status === "interrupted" ||
            (task.status === "exited" && task.exitCode != null && task.exitCode !== 0)
              ? "text-destructive"
              : task.status === "exited" && task.exitCode === 0
                ? "text-emerald-600 dark:text-emerald-400"
                : active
                  ? "text-primary"
                  : "text-muted-foreground"
          }
        >
          {formatTaskStatus(task, now, t)}
        </span>
        {canStop && (
          <Button
            type="button"
            size="sm"
            variant="outline"
            className="h-6 px-2 text-[11px]"
            disabled={stopping}
            onClick={(e) => void handleStop(e)}
          >
            {stopping ? (
              <Loader2 className="mr-1 size-3 animate-spin" />
            ) : (
              <Square className="mr-1 size-3" />
            )}
            {stopping
              ? t("background_tasks.stopping")
              : task.status === "unconfirmed"
                ? t("background_tasks.retry_stop")
                : t("background_tasks.stop")}
          </Button>
        )}
      </div>
      {warning && <div className="text-xs text-destructive">{warning}</div>}
      <BackgroundTaskLiveLog
        conversationId={conversationId}
        task={task}
        enabled={expanded}
        onTaskUpdate={ctx.upsertTask}
        className="max-h-40"
      />
    </div>
  );
}

/**
 * Full background tasks drawer for the active conversation.
 */
export function BackgroundTasksDrawer({
  open,
  onOpenChange,
  conversationId,
  tasks,
  keepAlive,
  commandsByTaskId,
  onStop,
  onTaskUpdate,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  conversationId: string;
  tasks: BackgroundTaskDto[];
  keepAlive: BackgroundKeepAliveDto;
  commandsByTaskId: Record<string, string>;
  onStop: (taskId: string) => Promise<BackgroundTaskStopResponse>;
  onTaskUpdate?: (task: BackgroundTaskDto) => void;
}) {
  const { t } = useTranslation("message");
  const isMobile = useIsMobile();
  const [selectedId, setSelectedId] = React.useState<string | null>(null);
  const [stoppingIds, setStoppingIds] = React.useState<Set<string>>(() => new Set());
  const [stopNotice, setStopNotice] = React.useState<string | null>(null);
  const [now, setNow] = React.useState(() => Date.now());

  const hasActive = tasks.some((item) => isBackgroundTaskActive(item.status));
  React.useEffect(() => {
    if (!open || !hasActive) return;
    const id = setInterval(() => setNow(Date.now()), 1_000);
    return () => clearInterval(id);
  }, [open, hasActive]);

  React.useEffect(() => {
    if (!open) {
      setSelectedId(null);
      setStopNotice(null);
    }
  }, [open, conversationId]);

  const selected = tasks.find((item) => item.taskId === selectedId) ?? null;
  const keepAliveRestricted =
    hasActive && (keepAlive.state === "restricted" || keepAlive.state === "timed_out");

  const handleStop = async (taskId: string) => {
    setStoppingIds((prev) => new Set(prev).add(taskId));
    setStopNotice(null);
    try {
      const res = await onStop(taskId);
      if (!res.confirmed) {
        setStopNotice(t("background_tasks.unconfirmed_exit_blocked", { count: 1 }));
      }
    } catch {
      setStopNotice(t("background_tasks.unconfirmed_exit_blocked", { count: 1 }));
    } finally {
      setStoppingIds((prev) => {
        const next = new Set(prev);
        next.delete(taskId);
        return next;
      });
    }
  };

  return (
    <Drawer
      direction={isMobile ? "bottom" : "right"}
      open={open}
      onOpenChange={onOpenChange}
    >
      <DrawerContent className={isMobile ? "max-h-[85vh]" : "sm:max-w-lg"}>
        <DrawerHeader className="border-b pb-3">
          {selected ? (
            <div className="flex items-center gap-2">
              <Button
                type="button"
                variant="ghost"
                size="icon"
                className="size-7 shrink-0"
                onClick={() => setSelectedId(null)}
              >
                <ArrowLeft className="size-4" />
              </Button>
              <div className="min-w-0 flex-1">
                <DrawerTitle className="truncate font-mono text-sm">
                  {selected.workspaceName
                    ? `${selected.workspaceName} · ${selected.taskId}`
                    : selected.taskId}
                </DrawerTitle>
                <DrawerDescription className="truncate text-xs">
                  {formatTaskStatus(selected, now, t)}
                </DrawerDescription>
              </div>
              {(isBackgroundTaskActive(selected.status) || selected.status === "unconfirmed") && (
                <Button
                  type="button"
                  size="sm"
                  variant="destructive"
                  disabled={stoppingIds.has(selected.taskId)}
                  onClick={() => void handleStop(selected.taskId)}
                >
                  {stoppingIds.has(selected.taskId)
                    ? t("background_tasks.stopping")
                    : selected.status === "unconfirmed"
                      ? t("background_tasks.retry_stop")
                      : t("background_tasks.stop")}
                </Button>
              )}
            </div>
          ) : (
            <>
              <DrawerTitle>{t("background_tasks.title")}</DrawerTitle>
              <DrawerDescription className="text-xs">
                {tasks.length > 0
                  ? t("background_tasks.summary_chip", { count: tasks.length })
                  : t("background_tasks.empty")}
              </DrawerDescription>
            </>
          )}
        </DrawerHeader>

        <div className="flex min-h-0 flex-1 flex-col gap-2.5 overflow-hidden p-4">
          {keepAliveRestricted && (
            <div className="flex items-center gap-2 rounded-md border border-destructive/30 bg-destructive/10 px-2.5 py-2 text-xs text-destructive">
              <AlertTriangle className="size-4 shrink-0" />
              <span>{t("background_tasks.keep_alive_restricted")}</span>
            </div>
          )}
          {stopNotice && (
            <div className="flex items-center gap-2 rounded-md border border-destructive/30 bg-destructive/10 px-2.5 py-2 text-xs text-destructive">
              <AlertTriangle className="size-4 shrink-0" />
              <span>{stopNotice}</span>
            </div>
          )}

          {selected ? (
            <div className="flex min-h-0 flex-1 flex-col gap-2.5 overflow-hidden">
              {selected.status === "unconfirmed" && (
                <div className="flex items-center gap-2 rounded-md border border-destructive/30 bg-destructive/10 px-2.5 py-2 text-xs text-destructive">
                  <AlertTriangle className="size-4 shrink-0" />
                  <span>{t("background_tasks.unconfirmed_exit_blocked", { count: 1 })}</span>
                </div>
              )}
              {(() => {
                const cmd = resolveTaskCommand(selected, commandsByTaskId);
                const codeBlock = [selected.cwd ? `# cwd: ${selected.cwd}` : "", cmd ?? ""]
                  .filter(Boolean)
                  .join("\n");
                return codeBlock ? (
                  <pre className="max-h-[40vh] shrink-0 select-text overflow-y-auto whitespace-pre-wrap break-words rounded-md border bg-muted/40 p-2.5 font-mono text-xs">
                    {codeBlock}
                  </pre>
                ) : null;
              })()}
              <BackgroundTaskLiveLog
                conversationId={conversationId}
                task={selected}
                enabled={open}
                onTaskUpdate={onTaskUpdate}
                className="min-h-32 flex-1"
              />
            </div>
          ) : (
            <div className="min-h-0 flex-1 space-y-1.5 overflow-y-auto">
              {tasks.length === 0 ? (
                <div className="py-8 text-center text-xs text-muted-foreground">
                  {t("background_tasks.empty")}
                </div>
              ) : (
                tasks.map((task) => {
                  const cmd =
                    resolveTaskCommand(task, commandsByTaskId)?.replace(/\s+/g, " ").trim() ||
                    task.cwd ||
                    task.taskId;
                  const active = isBackgroundTaskActive(task.status);
                  const canStop = active || task.status === "unconfirmed";
                  const stopping = stoppingIds.has(task.taskId);
                  const statusIcon = active ? (
                    <Terminal className="size-4 text-primary" />
                  ) : task.status === "exited" && task.exitCode === 0 ? (
                    <Check className="size-4 text-emerald-600 dark:text-emerald-400" />
                  ) : task.status === "killed" ? (
                    <X className="size-4 text-muted-foreground" />
                  ) : (
                    <AlertTriangle className="size-4 text-destructive" />
                  );

                  return (
                    <div
                      key={task.taskId}
                      role="button"
                      tabIndex={0}
                      onClick={() => setSelectedId(task.taskId)}
                      onKeyDown={(e) => {
                        if (e.key === "Enter" || e.key === " ") {
                          e.preventDefault();
                          setSelectedId(task.taskId);
                        }
                      }}
                      className="flex cursor-pointer items-center gap-2.5 rounded-lg border px-3 py-2 text-left transition-colors hover:bg-muted/50"
                    >
                      <span className="shrink-0">{statusIcon}</span>
                      <div className="min-w-0 flex-1">
                        <div className="truncate font-mono text-xs font-medium">{cmd}</div>
                        <div className="truncate text-[11px] text-muted-foreground">
                          {task.workspaceName
                            ? `${task.workspaceName} · ${formatTaskStatus(task, now, t)}`
                            : formatTaskStatus(task, now, t)}
                        </div>
                      </div>
                      {canStop && (
                        <Button
                          type="button"
                          size="icon"
                          variant="ghost"
                          className="size-7 shrink-0"
                          disabled={stopping}
                          title={t("background_tasks.stop")}
                          onClick={(e) => {
                            e.stopPropagation();
                            void handleStop(task.taskId);
                          }}
                        >
                          {stopping ? (
                            <Loader2 className="size-3.5 animate-spin" />
                          ) : (
                            <Square className="size-3.5" />
                          )}
                        </Button>
                      )}
                    </div>
                  );
                })
              )}
            </div>
          )}
        </div>
      </DrawerContent>
    </Drawer>
  );
}
