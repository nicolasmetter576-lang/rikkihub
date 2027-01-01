import { ChevronRight, ListTree, Square } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Button } from "~/components/ui/button";
import { useStopPress, type WorkController, type WorkTask } from "~/hooks/use-work";
import { cn } from "~/lib/utils";

const short = (id: string) => id.slice(0, 8);

export function useWorkLabels(tasks: WorkTask[]) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  const byId = new Map(tasks.map((task) => [task.id, task]));
  const label = (task: WorkTask) =>
    task.label || (task.role === "main" || task.role === "companion" ? t(task.role) : task.role);
  const name = (id: string) => {
    const task = byId.get(id);
    return task ? label(task) + " · " + short(id) : short(id);
  };
  return { t, label, name };
}

export function WorkTaskStatus({ task }: { task: WorkTask }) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  const problem = ["UNKNOWN", "FAILED", "INTERRUPTED"].includes(task.status);
  return (
    <span className={cn("shrink-0 text-xs", problem ? "text-destructive" : "text-muted-foreground")}>
      {task.error === "WAITING_TOOL" || (task.status === "PAUSED" && task.error === "AWAITING_APPROVAL")
        ? t("awaitingApproval")
        : task.pauseRequested
          ? t("pausing")
          : t(`status.${task.status}`)}
    </span>
  );
}

export function WorkStopButton({ task, work }: { task: WorkTask; work: WorkController }) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  const press = useStopPress(
    `${task.id}/${task.attempt}`,
    () => void work.control(task, "STOP"),
    task.actions.includes("STOP_TREE") ? () => void work.inspectTree(task) : undefined,
  );
  const target = task.label || (task.role === "main" ? t("main") : t("companion"));
  return (
    <Button
      type="button"
      size="sm"
      variant="ghost"
      disabled={work.pending}
      {...press}
      aria-label={t("actions.STOP") + " · " + target}
      className="max-w-[42%] text-destructive"
    >
      <Square className="size-3" />
      <span className="truncate">{t("stopNamed", { name: target })}</span>
    </Button>
  );
}

export function WorkToggle({ work }: { work: WorkController }) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  if (!work.available) return null;
  return (
    <Button
      type="button"
      variant="ghost"
      size="icon-sm"
      className="relative shrink-0"
      title={t("title")}
      aria-label={t("title")}
      aria-expanded={!!work.tab}
      onClick={() =>
        work.open(
          work.conversationId
            ? "current"
            : work.live.length || work.activeError || work.offline
              ? "active"
              : "documents",
        )
      }
    >
      <ListTree className="size-4" />
      {work.activeError || work.offline ? (
        <span className="absolute top-0 right-0 text-xs text-destructive">!</span>
      ) : (
        work.live.some((task) => !task.deferred) && (
          <span className="absolute top-0 right-0 size-2 rounded-full bg-primary" />
        )
      )}
    </Button>
  );
}

export function WorkProgress({
  work,
  composerStop,
}: {
  work: WorkController;
  composerStop?: boolean;
}) {
  const { label, t } = useWorkLabels(work.here);
  const items = work.here.filter(
    (task) =>
      task.role !== "main" ||
      task.status !== "RUNNING" ||
      task.pauseRequested ||
      task.error === "WAITING_TOOL" ||
      task.questionId,
  );
  if (!items.length) return null;
  const questions = items.filter((item) => item.questionId);
  const task =
    questions[0] ??
    items.find((item) => item.error === "WAITING_TOOL" || item.error === "AWAITING_APPROVAL") ??
    items.find((item) => item.role === "main" && item.status === "SLEEPING") ??
    items[0];
  const recipient = work.live.find(
    (other) => other.id === (task.questionTarget ?? task.parentId) && other.status !== "STOPPING",
  );
  return (
    <div className="mx-auto flex w-full max-w-3xl shrink-0 flex-wrap items-center gap-1 bg-background px-2 pb-1 text-xs">
      <button
        type="button"
        className="flex min-h-8 min-w-[min(11rem,100%)] flex-1 items-center gap-1 text-left"
        onClick={() => {
          if (questions.length > 1) work.open("questions");
          else work.inspect(task);
        }}
      >
        <ListTree className="size-4 shrink-0" />
        {questions.length > 0 ? (
          <span className="line-clamp-2">
            {questions.length > 1
              ? t("openQuestions", { count: questions.length })
              : label(task) +
                " · " +
                (recipient ? t("waitingOn", { name: label(recipient) }) : t("parentStopped"))}
          </span>
        ) : (
          <>
            <span className="min-w-0 truncate">{label(task)}</span>
            <WorkTaskStatus task={task} />
          </>
        )}
        {work.here.length > 1 && <span className="shrink-0">{t("count", { count: work.here.length })}</span>}
        <ChevronRight className="size-3 shrink-0" />
      </button>
      {task.actions.includes("WAKE") && !task.questionId && (
        <Button
          size="xs"
          variant="outline"
          disabled={work.pending}
          onClick={() => void work.control(task, "WAKE")}
        >
          {t("actions.WAKE")}
        </Button>
      )}
      {task.actions.includes("STOP") && !(composerStop && task === work.main) && (
        <WorkStopButton key={task.id} work={work} task={task} />
      )}
    </div>
  );
}
