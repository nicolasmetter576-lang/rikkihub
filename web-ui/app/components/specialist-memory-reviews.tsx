import * as React from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Button } from "~/components/ui/button";
import {
  Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle,
} from "~/components/ui/dialog";
import type { CompanionController, CompanionSnapshot } from "~/hooks/use-companion";
import { cn } from "~/lib/utils";
import api, { ApiError } from "~/services/api";

type Review = NonNullable<CompanionSnapshot["approvals"]>[number];
interface MemoryBody {
  id: string;
  conversationId: string;
  before: string | null;
  after: string | null;
}

function useOperation(item: Review) {
  const { t } = useTranslation("page");
  if (item.operation.startsWith("mcp:")) return "MCP";
  if (item.operation.startsWith("workspace:")) {
    const action = item.operation.split(":")[1];
    switch (action) {
      case "workspace_search":
      case "workspace_list_files":
      case "workspace_read_file": return t("memoryApproval.readFile");
      case "workspace_write_file": return t("memoryApproval.writeFile");
      case "workspace_edit_file": return t("memoryApproval.editFile");
      case "bash":
      case "workspace_shell": return t("memoryApproval.runCommand");
      default: return action;
    }
  }
  switch (item.operation) {
    case "dispatch": return t("memoryApproval.dispatch", { model: item.name });
    case "memory_delete": return t("memoryApproval.delete");
    case "memory_append": return t("memoryApproval.append");
    case "memory_str_replace": return t("memoryApproval.replace");
    default: return t(item.creating ? "memoryApproval.create" : "memoryApproval.write");
  }
}

export function SpecialistMemoryReviews({ c, taskId }: { c: CompanionController; taskId?: string }) {
  const requests = c.data?.approvals?.filter(request => !taskId || request.taskId === taskId);
  if (!requests?.length || !c.id || c.error) return null;
  return <Reviews key={c.id} c={c} requests={requests} />;
}

function Reviews({ c, requests }: { c: CompanionController; requests: Review[] }) {
  const [selected, setSelected] = React.useState<string>();
  const active = requests.find((request) => request.id === selected);
  const item = active ?? requests[0];
  if (!item) return null;
  return (
    <ReviewCard key={item.id} c={c} item={item} requests={requests} open={!!active}
      select={setSelected} />
  );
}

function ReviewCard({ c, item, requests, open, select }: {
  c: CompanionController;
  item: Review;
  requests: Review[];
  open: boolean;
  select: (id?: string) => void;
}) {
  const { t } = useTranslation("page");
  const operation = useOperation(item);
  const dispatch = item.operation === "dispatch";
  const title = dispatch || item.operation.startsWith("workspace:") || item.operation.startsWith("mcp:")
    ? operation : operation + " · " + t(item.global ? "memoryApproval.global" : "memoryApproval.assistant");
  return (
    <div className="mx-auto w-full max-w-3xl shrink-0 px-3 py-1">
      <button type="button" aria-haspopup="dialog" onClick={() => select(item.id)}
        className={cn("flex w-full items-center gap-2 rounded-xl border px-3 py-2 text-left text-xs",
          item.operation === "memory_delete" ? "border-destructive/40 bg-destructive/10" : "border-amber-500/40 bg-amber-500/10")}>
        <span className="min-w-0 flex-1">
          <strong>{title}</strong>
          {!dispatch && <span className="block truncate">{item.name} · {item.path}</span>}
        </span>
        <span className="shrink-0 text-right">
          <strong className="block">{t("memoryApproval.review", { count: requests.length })}</strong>
        </span>
      </button>
      <Dialog open={open} onOpenChange={(show) => select(show ? item.id : undefined)}>
        <DialogContent className="flex max-h-[88dvh] min-w-0 flex-col overflow-hidden sm:max-w-2xl">
          <DialogHeader className="pr-6">
            <DialogTitle>{title}</DialogTitle>
            <DialogDescription className="break-words">{dispatch ? t("memoryApproval.dispatchHint") : item.name}</DialogDescription>
          </DialogHeader>
          {requests.length > 1 && (
            <div className="flex shrink-0 gap-2 overflow-x-auto">
              {requests.map((request, index) => (
                <Button type="button" size="sm" key={request.id} variant={request.id === item.id ? "secondary" : "outline"}
                  aria-pressed={request.id === item.id} onClick={() => select(request.id)}>
                  {index + 1} · {request.name}
                </Button>
              ))}
            </div>
          )}
          {open && <MemoryDecision c={c} item={item} dismiss={() => select()} />}
        </DialogContent>
      </Dialog>
    </div>
  );
}

function MemoryDecision({ c, item, dismiss }: { c: CompanionController; item: Review; dismiss: () => void }) {
  const { t } = useTranslation("page");
  const [body, setBody] = React.useState<MemoryBody>();
  const [failed, setFailed] = React.useState(false);
  const [confirmed, setConfirmed] = React.useState(false);
  const [busy, setBusy] = React.useState(false);
  const path = `${c.path}/approvals/${encodeURIComponent(item.id)}`;
  React.useEffect(() => {
    const controller = new AbortController();
    api.get<MemoryBody>(path, { signal: controller.signal, cache: "no-store", retry: 0 })
      .then((result) => {
        if (controller.signal.aborted) return;
        if (result.conversationId === c.id && result.id === item.id) setBody(result);
        else setFailed(true);
      })
      .catch(() => { if (!controller.signal.aborted) setFailed(true); });
    return () => controller.abort();
  }, [path, c.id, item.id]);

  const destructive = item.operation === "memory_delete" || (body?.before != null && !body.after?.trim());
  const dispatch = item.operation === "dispatch";
  const action = dispatch || item.operation.startsWith("workspace:") || item.operation.startsWith("mcp:");
  const canAllow = !!body && (action ? !!body.after?.trim() :
    ["memory_write", "memory_delete", "memory_append", "memory_str_replace"].includes(item.operation) &&
      (!destructive || (confirmed && body.before != null)));
  const decide = async (allow: boolean) => {
    if (busy || !c.data || (allow && !canAllow)) return;
    setBusy(true);
    try {
      await api.post(path, { identity: c.data.identity, allow }, { retry: 0 });
      dismiss();
    } catch (error) {
      toast.error(t(error instanceof ApiError && [403, 404, 409].includes(error.code)
        ? "memoryApproval.expired" : "companion.failed"));
    } finally {
      setBusy(false);
      void c.retry();
    }
  };
  return (
    <>
      <div className="min-h-0 space-y-3 overflow-y-auto overscroll-contain break-words text-sm">
        {!dispatch && <p className="break-all font-mono">{item.path}</p>}
        {item.global && <p className="text-destructive">{t("memoryApproval.shared")}</p>}
        {!body && <p role="status">{failed ? t("memoryApproval.expired") : t(action ? "memoryApproval.taskLoading" : "memoryApproval.loading")}</p>}
        {body && (["before", "after"] as const).map((field) => body[field] != null && (
          <div key={field}>
            <strong>{t(action ? "memoryApproval.task" : field === "before" ? "memoryApproval.before" : "memoryApproval.after")}</strong>
            <pre className={cn("mt-1 whitespace-pre-wrap break-words rounded-md p-3 text-xs",
              field === "before" ? "bg-muted" : "bg-primary/10")}>{body[field] || t("memoryApproval.empty")}</pre>
          </div>
        ))}
        {body && destructive && (
          <label className="flex items-start gap-2 p-1 text-destructive">
            <input type="checkbox" className="mt-1" checked={confirmed} onChange={(event) => setConfirmed(event.target.checked)} />
            {t("memoryApproval.confirm")}
          </label>
        )}
      </div>
      <DialogFooter>
        <Button type="button" variant="outline" disabled={busy} onClick={() => void decide(false)}>
          {t("memoryApproval.deny")}
        </Button>
        <Button type="button" variant={destructive ? "destructive" : "default"} disabled={busy || !canAllow}
          onClick={() => void decide(true)}>
          {t(dispatch ? "memoryApproval.sendOnce" : destructive ? "memoryApproval.remove" : "memoryApproval.allow")}
        </Button>
      </DialogFooter>
    </>
  );
}
