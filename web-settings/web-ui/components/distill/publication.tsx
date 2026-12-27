import { createDistillOperationId, distillApi } from "@overlay/lib/distill";
import { Textarea } from "~/components/ui/textarea";
import * as React from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Button } from "~/components/ui/button";
import { Dialog, DialogHeader, DialogTitle, DialogFooter } from "~/components/ui/dialog";
import api, { ApiError } from "~/services/api";
import { SettingsDialogContent } from "@overlay/components/settings/settings-ui";

export type PublicationResolution = "keep_local_unlink" | "apply_incoming" | "keep_both";
export type PublicationChangeKind =
  | "update"
  | "clear_content"
  | "unlink_source_removed"
  | "conflict_manual_edit"
  | "conflict_version_drift";

interface PublicationPreview {
  fingerprint: string;
  changes: {
    key?: string;
    assistantId?: string;
    entryId?: string;
    assistantName: string;
    entryName: string;
    enabled: boolean;
    before: string;
    after?: string | null;
    incoming?: string | null;
    lastWritten?: string | null;
    kind?: PublicationChangeKind;
    resolution?: PublicationResolution | null;
    clearsContent?: boolean;
  }[];
}

interface PublicationAnswer {
  confirmed: boolean;
  resolutions: Record<string, PublicationResolution>;
}

export function useDistillPublication() {
  const { t } = useTranslation("distill");
  const [preview, setPreview] = React.useState<PublicationPreview | null>(null);
  const [resolutions, setResolutions] = React.useState<Record<string, PublicationResolution>>({});
  const answer = React.useRef<((decision: PublicationAnswer) => void) | null>(null);
  React.useEffect(() => () => answer.current?.({ confirmed: false, resolutions: {} }), []);

  const publish = React.useCallback(
    async <T,>(
      write: (
        fingerprint?: string,
        resolutions?: Record<string, PublicationResolution>,
      ) => Promise<T>,
    ) => {
      let fingerprint: string | undefined;
      let chosen: Record<string, PublicationResolution> | undefined;
      for (;;) {
        try {
          return await write(fingerprint, chosen);
        } catch (error) {
          if (!(error instanceof ApiError) || error.errorCode !== "distill_publication_review") {
            throw error;
          }
          const impact = error.details?.preview as PublicationPreview;
          if (answer.current) return null;
          const initial: Record<string, PublicationResolution> = {};
          for (const change of impact.changes) {
            if (change.key && change.resolution) {
              initial[change.key] = change.resolution;
            }
          }
          setResolutions(initial);
          setPreview(impact);
          const decision = await new Promise<PublicationAnswer>((resolve) => {
            answer.current = resolve;
          });
          answer.current = null;
          setPreview(null);
          if (!decision.confirmed) return null;
          fingerprint = impact.fingerprint;
          chosen = decision.resolutions;
        }
      }
    },
    [],
  );

  const review = preview && (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) answer.current?.({ confirmed: false, resolutions: {} });
      }}
    >
      <SettingsDialogContent className="flex max-h-[88dvh] flex-col sm:max-w-2xl">
        <DialogHeader>
          <DialogTitle>{t("merge.impact")}</DialogTitle>
        </DialogHeader>
        <div className="min-h-0 space-y-3 overflow-y-auto text-sm">
          {preview.changes.map((change, index) => {
            const key = change.key || String(index);
            const isConflict =
              change.kind === "conflict_manual_edit" || change.kind === "conflict_version_drift";
            const selectedRes: PublicationResolution =
              resolutions[key] ?? change.resolution ?? "keep_local_unlink";
            const willClear = isConflict
              ? selectedRes === "apply_incoming" &&
                change.before.trim().length > 0 &&
                !change.incoming?.trim()
              : Boolean(change.clearsContent);

            return (
              <div key={key} className="space-y-1.5 border-b pb-3">
                <div>
                  <strong>
                    {change.assistantName} · {change.entryName}
                  </strong>
                  {!change.enabled && <span> · {t("book.disabledBadge")}</span>}
                </div>
                {change.lastWritten != null && change.lastWritten !== change.before && (
                  <>
                    <p className="text-xs text-muted-foreground">{t("merge.compareLast")}</p>
                    <p className="whitespace-pre-wrap break-words text-muted-foreground">
                      {change.lastWritten}
                    </p>
                  </>
                )}
                <p className="text-xs text-muted-foreground">{t("merge.before")}</p>
                <p className="whitespace-pre-wrap break-words">{change.before}</p>

                {isConflict ? (
                  <>
                    {change.incoming != null && (
                      <>
                        <p className="text-xs text-muted-foreground">{t("merge.after")}</p>
                        <p className="whitespace-pre-wrap break-words">{change.incoming}</p>
                      </>
                    )}
                    <div className="flex flex-wrap gap-1.5 pt-1">
                      {(
                        [
                          ["keep_local_unlink", t("merge.detach")],
                          ["apply_incoming", t("merge.applyNew")],
                          ["keep_both", t("merge.conflictDuplicate")],
                        ] as const
                      ).map(([res, label]) => (
                        <Button
                          key={res}
                          type="button"
                          size="xs"
                          variant={selectedRes === res ? "default" : "outline"}
                          aria-pressed={selectedRes === res}
                          onClick={() =>
                            setResolutions((prev) => ({
                              ...prev,
                              [key]: res,
                            }))
                          }
                        >
                          {label}
                        </Button>
                      ))}
                    </div>
                    {willClear && (
                      <p className="text-xs text-destructive">{t("merge.clearWarning")}</p>
                    )}
                  </>
                ) : change.after == null ? (
                  <p className="text-xs text-muted-foreground">{t("merge.detach")}</p>
                ) : willClear ? (
                  <p className="text-xs text-destructive">{t("merge.clearWarning")}</p>
                ) : (
                  <>
                    <p className="text-xs text-muted-foreground">{t("merge.after")}</p>
                    <p className="whitespace-pre-wrap break-words">{change.after}</p>
                  </>
                )}
              </div>
            );
          })}
        </div>
        <DialogFooter>
          <Button
            variant="outline"
            onClick={() => answer.current?.({ confirmed: false, resolutions: {} })}
          >
            {t("common.cancel")}
          </Button>
          <Button onClick={() => answer.current?.({ confirmed: true, resolutions })}>
            {t("common.confirm")}
          </Button>
        </DialogFooter>
      </SettingsDialogContent>
    </Dialog>
  );
  return { publish, review };
}

export function PublicationConflictsBanner({ styleId }: { styleId?: string | null }) {
  const { t } = useTranslation("distill");
  const [conflicts, setConflicts] = React.useState<
    Awaited<ReturnType<typeof distillApi.listPublicationConflicts>>
  >([]);
  const [openConflictId, setOpenConflictId] = React.useState<string | null>(null);
  const [busy, setBusy] = React.useState(false);

  React.useEffect(() => {
    if (!styleId) {
      setConflicts([]);
      return;
    }
    let cancelled = false;
    void distillApi
      .listPublicationConflicts(styleId)
      .then((list) => {
        if (!cancelled) setConflicts(list);
      })
      .catch(() => {
        if (!cancelled) setConflicts([]);
      });
    return () => {
      cancelled = true;
    };
  }, [styleId]);

  if (!styleId || conflicts.length === 0) return null;
  const active = conflicts.find((item) => item.operationId === openConflictId) ?? null;

  async function dismiss(operationId: string) {
    if (!styleId || busy) return;
    setBusy(true);
    try {
      await distillApi.dismissPublicationConflict(styleId, operationId);
      setConflicts((prev) => prev.filter((item) => item.operationId !== operationId));
      setOpenConflictId(null);
    } catch {
      toast.error(t("editor.saveFailed"));
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      <div
        role="alert"
        className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs text-destructive"
      >
        <span className="min-w-0 flex-1">{t("merge.recoveryTitle")}</span>
        <Button
          type="button"
          size="xs"
          variant="outline"
          onClick={() => setOpenConflictId(conflicts[0].operationId)}
        >
          {t("merge.recoveryReview")}
        </Button>
      </div>
      {active && (
        <Dialog open onOpenChange={(open) => { if (!open) setOpenConflictId(null); }}>
          <SettingsDialogContent className="flex max-h-[85dvh] flex-col sm:max-w-2xl">
            <DialogHeader>
              <DialogTitle>{t("merge.recoveryTitle")}</DialogTitle>
            </DialogHeader>
            <p className="text-xs text-muted-foreground">{t("merge.recoveryDesc")}</p>
            <div className="min-h-0 space-y-3 overflow-y-auto text-sm">
              {active.items.map((item, idx) => (
                <div key={`${item.assistantId}:${item.entryId}:${idx}`} className="space-y-1 border-b pb-2">
                  <strong>
                    {item.assistantName} · {item.entryName}
                  </strong>
                  <p className="text-xs text-muted-foreground">{t("merge.before")}</p>
                  <p className="whitespace-pre-wrap break-words">
                    {item.currentContent ?? t("merge.recoveryMissing")}
                  </p>
                  {item.plannedAfter != null ? (
                    <>
                      <p className="text-xs text-muted-foreground">{t("merge.after")}</p>
                      <p className="whitespace-pre-wrap break-words">{item.plannedAfter}</p>
                    </>
                  ) : (
                    <p className="text-xs text-muted-foreground">{t("merge.detach")}</p>
                  )}
                </div>
              ))}
            </div>
            <DialogFooter>
              <Button variant="outline" onClick={() => setOpenConflictId(null)}>
                {t("common.cancel")}
              </Button>
              <Button disabled={busy} onClick={() => void dismiss(active.operationId)}>
                {t("merge.recoveryKeep")}
              </Button>
            </DialogFooter>
          </SettingsDialogContent>
        </Dialog>
      )}
    </>
  );
}

interface SourceBlock {
  styleId: string;
  styleName: string;
  revision: number;
  blockId: string;
  title: string;
  content: string;
}

export function LinkedPromptEditor({
  assistantId,
  entryId,
  name,
  before,
  after,
  approved,
  onApprove,
  onSourceSaved,
}: {
  assistantId: string;
  entryId: string;
  name: string;
  before: string;
  after: string;
  approved: boolean;
  onApprove: () => void;
  onSourceSaved: () => void;
}) {
  const { t } = useTranslation("distill");
  const [source, setSource] = React.useState<SourceBlock | null>(null);
  const [value, setValue] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const [failed, setFailed] = React.useState(false);

  async function editSource() {
    setBusy(true);
    setFailed(false);
    try {
      if (!source) {
        const block = await api.get<SourceBlock>(
          `distill/assistants/${encodeURIComponent(assistantId)}/links/${encodeURIComponent(entryId)}`,
          { cache: "no-store" },
        );
        setSource(block);
        setValue(block.content);
        return;
      }
      const update = await distillApi.updateStyle(source.styleId, {
        operationId: createDistillOperationId(),
        styleId: source.styleId,
        baseRevision: source.revision,
        blockPatches: [
          {
            blockId: source.blockId,
            action: "update",
            content: { base: source.content, next: value },
          },
        ],
      });
      if (update.type === "applied") {
        toast.success(t("merge.sourceSaved"));
        onSourceSaved();
      } else if (update.type === "partial_conflict" && update.style) {
        const refreshed = update.style.blocks.find((b) => b.id === source.blockId);
        if (refreshed) {
          setSource({
            ...source,
            revision: update.style.revision,
            title: refreshed.title,
            content: refreshed.content,
          });
        }
        setFailed(true);
      } else {
        setFailed(true);
      }
    } catch {
      setFailed(true);
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="space-y-2 rounded-md border p-3 text-sm">
      <strong>
        {name} · {t("merge.follow")}
      </strong>
      <p className="text-xs text-muted-foreground">{t("merge.editHint")}</p>
      <div className="grid gap-2 md:grid-cols-2">
        <p className="max-h-48 overflow-auto whitespace-pre-wrap break-words">{before}</p>
        <p className="max-h-48 overflow-auto whitespace-pre-wrap break-words">{after}</p>
      </div>
      {source && (
        <label className="block space-y-1">
          <span className="text-xs text-muted-foreground">
            {source.styleName} · {source.title}
          </span>
          <Textarea
            value={value}
            onChange={(event) => setValue(event.target.value)}
            rows={7}
            disabled={busy}
          />
        </label>
      )}
      {failed && <p role="alert" className="text-xs text-destructive">{t("editor.saveFailed")}</p>}
      <div className="flex flex-wrap gap-2">
        <Button
          size="sm"
          type="button"
          disabled={busy}
          aria-pressed={approved}
          variant={approved ? "default" : "outline"}
          onClick={onApprove}
        >
          {t("merge.localEdit")}
        </Button>
        <Button
          size="sm"
          type="button"
          variant="outline"
          disabled={busy || source?.content === value}
          onClick={() => void editSource()}
        >
          {source ? t("common.save") : t("merge.editSource")}
        </Button>
      </div>
    </section>
  );
}
