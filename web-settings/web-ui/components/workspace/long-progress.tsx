import { formatEpochMillis } from "@overlay/lib/storage-utils";
import * as React from "react";
import { useTranslation } from "react-i18next";
import { useQuery } from "@tanstack/react-query";
import { toast } from "sonner";
import { copyTextToClipboard } from "~/lib/clipboard";
import { cliPath } from "~/lib/cli-models";
import api from "~/services/api";
import { discardTask, type LongInputDelivery, type LongProgress } from "@overlay/lib/translator";

function isAbnormalDelivery(delivery?: LongInputDelivery | null): delivery is LongInputDelivery {
  return Boolean(delivery && delivery.status && delivery.status.toLowerCase() !== "full");
}

function formatDeliveryBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

const DELIVERY_KIND_KEYS: Record<string, string> = {
  text: "deliveryKindText",
  document: "deliveryKindDocument",
  history: "deliveryKindHistory",
  work: "deliveryKindWork",
  tool: "deliveryKindTool",
  reference: "deliveryKindReference",
  request: "deliveryKindRequest",
};

export function InputDeliveryNotice({
  delivery,
  onDismiss,
}: {
  delivery?: LongInputDelivery | null;
  onDismiss?: () => void;
}) {
  const { t } = useTranslation("cli");
  if (!isAbnormalDelivery(delivery)) return null;
  const status = delivery.status.toLowerCase();
  const retained = delivery.retainedBytes;
  const total = delivery.totalBytes;
  const message =
    status === "missing" || (status === "partial" && retained === 0)
      ? t("deliveryMissing")
      : status === "partial"
        ? t("deliveryPartial")
        : status === "reference"
          ? t("deliveryReference")
          : t("deliveryUnknown");
  const ratio =
    status === "partial" && retained != null && retained > 0 && total != null && total > 0 && retained < total
      ? `${formatDeliveryBytes(retained)} / ${formatDeliveryBytes(total)}`
      : null;
  const kindLabel =
    delivery.kind && delivery.kind !== "text"
      ? t(DELIVERY_KIND_KEYS[delivery.kind] ?? "deliveryKindOther")
      : null;
  const segmentLabel = delivery.segment != null ? `#${delivery.segment}` : null;
  const summary = [kindLabel, segmentLabel, message, ratio].filter(Boolean).join(" · ");
  return (
    <div
      role="status"
      data-testid="input-delivery-notice"
      className="flex flex-wrap items-center gap-2 rounded-md border border-amber-500/35 bg-amber-500/10 px-2.5 py-1.5 text-xs text-amber-800 dark:text-amber-200"
    >
      <span className="min-w-0 flex-1 break-words">{summary}</span>
      {onDismiss && (
        <button type="button" className="shrink-0 underline" onClick={onDismiss}>
          {t("discard")}
        </button>
      )}
    </div>
  );
}

export function ProgressLabel({ progress, active = true }: { progress: LongProgress; active?: boolean }) {
  const { t } = useTranslation("cli");
  const text = [
    progress.candidate && t("candidate", { number: progress.candidate }),
    active
      ? t("progress", { current: progress.current, total: progress.total, stage: t(progress.stage, { defaultValue: progress.stage }) })
      : progress.total > 1 && `${progress.current}/${progress.total}`,
    progress.failedSegment && t("failed", { number: progress.failedSegment }),
  ].filter(Boolean).join(" · ");
  return text ? <span role="status">{text}</span> : null;
}

export function LongProgressView({ progress, retry, inline = false, active = true }: {
  progress?: LongProgress; retry?: () => void; inline?: boolean; active?: boolean;
}) {
  const { t } = useTranslation("cli");
  if (!progress) return null;
  const { completedText, preview } = progress;
  const showHeader = active || Boolean(progress.candidate || progress.total > 1 || progress.failedSegment || completedText || retry);
  const showPreview = !inline && Boolean(completedText || preview);
  if (!showHeader && !isAbnormalDelivery(progress.inputDelivery) && !showPreview) return null;
  return <div className="space-y-1">
    {showHeader && <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
      <ProgressLabel progress={progress} active={active} />
      {completedText && <button type="button" className="py-1 text-primary" onClick={() =>
        void copyTextToClipboard(completedText).then(() => toast.success(t("translator:result.copied")))
          .catch(() => toast.error(t("translator:error.copy_failed")))}>{t("copyDone")}</button>}
      {retry && <button type="button" className="py-1 text-primary" onClick={retry}>{t("resume")}</button>}
    </div>}
    <InputDeliveryNotice delivery={progress.inputDelivery} />
    {showPreview && <div className="max-h-44 select-text overflow-y-auto whitespace-pre-wrap text-sm wrap-anywhere">
      {completedText}<span className="text-muted-foreground">{preview}</span>
    </div>}
  </div>;
}

interface Checkpoint { taskId: string; stage: string; completed: number; total: number; updatedAt: number }

export function Checkpoints({ kind, onResume }: {
  kind: string; onResume: (id: string) => void;
}) {
  const { t, i18n } = useTranslation("cli");
  const { data, refetch } = useQuery({
    queryKey: [cliPath, "tasks"],
    queryFn: () => api.get<Checkpoint[]>(cliPath + "/tasks"),
    retry: false,
  });
  const tasks = data?.filter(task => task.taskId.startsWith(kind + "-") && task.completed > 0);
  if (!tasks?.length) return null;
  return <details className="text-xs text-muted-foreground">
    <summary className="cursor-pointer">{t("saved")}</summary>
    <p className="py-1">{t("sameSource")}</p>
    {tasks.map(task => <div className="flex flex-wrap items-center gap-2" key={task.taskId}>
      <span>{formatEpochMillis(task.updatedAt, i18n.language)}</span>
      <button type="button" className="py-1 text-primary" onClick={() => onResume(task.taskId)}>
        {t("checkpoint", { current: task.completed, total: task.total })}</button>
      <button type="button" onClick={() => { discardTask(task.taskId)?.then(() => refetch()); }}>{t("discard")}</button>
    </div>)}
  </details>;
}
