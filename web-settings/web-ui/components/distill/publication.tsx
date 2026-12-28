import { createDistillOperationId, distillApi } from "@overlay/lib/distill";
import { Textarea } from "~/components/ui/textarea";
import * as React from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Button } from "~/components/ui/button";
import api, { ApiError } from "~/services/api";
import { cn } from "~/lib/utils";
import {
  BlockedActionButton,
  DistillSideSheet,
  PRIMARY_BTN_CLASS,
  TOUCH_BTN_CLASS,
} from "./library-surface";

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

export function useDistillPublication(options?: { inline?: boolean }) {
  const inline = options?.inline ?? false;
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

  const reviewBody = preview && (
    <div className="space-y-3 text-sm">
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
                      variant={selectedRes === res ? "secondary" : "outline"}
                      aria-pressed={selectedRes === res}
                      className={cn(
                        TOUCH_BTN_CLASS,
                        selectedRes === res && "border-primary/40 bg-primary/15 text-primary",
                      )}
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
  );

  const reviewFooter = (
    <>
      <Button
        variant="outline"
        className={TOUCH_BTN_CLASS}
        onClick={() => answer.current?.({ confirmed: false, resolutions: {} })}
      >
        {t("common.cancel")}
      </Button>
      <Button
        className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
        onClick={() => answer.current?.({ confirmed: true, resolutions })}
      >
        {t("common.confirm")}
      </Button>
    </>
  );

  const review = preview ? (
    inline ? (
      <section
        data-testid="publication-review-inline"
        className="space-y-3 rounded-lg border border-primary/35 bg-card p-3"
      >
        <h3 className="text-sm font-semibold">{t("merge.impact")}</h3>
        {reviewBody}
        <div className="flex flex-wrap justify-end gap-2 border-t pt-3">{reviewFooter}</div>
      </section>
    ) : (
      <DistillSideSheet
        open
        onOpenChange={(open) => {
          if (!open) answer.current?.({ confirmed: false, resolutions: {} });
        }}
        size="lg"
        title={t("merge.impact")}
        footer={reviewFooter}
      >
        {reviewBody}
      </DistillSideSheet>
    )
  ) : null;

  return { publish, review, reviewActive: Boolean(preview) };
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
        <DistillSideSheet
          open
          onOpenChange={(open) => {
            if (!open) setOpenConflictId(null);
          }}
          size="lg"
          dismissDisabled={busy}
          title={t("merge.recoveryTitle")}
          description={t("merge.recoveryDesc")}
          footer={
            <>
              <Button
                variant="outline"
                className={TOUCH_BTN_CLASS}
                onClick={() => setOpenConflictId(null)}
              >
                {t("common.cancel")}
              </Button>
              <Button
                disabled={busy}
                className={cn(PRIMARY_BTN_CLASS, TOUCH_BTN_CLASS)}
                onClick={() => void dismiss(active.operationId)}
              >
                {t("merge.recoveryKeep")}
              </Button>
            </>
          }
        >
          <div className="space-y-3 text-sm">
            {active.items.map((item, idx) => (
              <div
                key={`${item.assistantId}:${item.entryId}:${idx}`}
                className="space-y-1 border-b pb-2"
              >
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
        </DistillSideSheet>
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

/**
 * Prefills the source block editor from the user's assistant-side edit (`after`) when we
 * can losslessly strip any outer template wrapper (`prefix` + `sourceContent` + `suffix`).
 * When the wrapper was edited or `sourceContent` isn't uniquely locatable in `before`, keep
 * `sourceContent` intact and show `after` alongside a one-click copy/fill action.
 */
function deriveSourceEditPrefill(
  before: string,
  after: string,
  sourceContent: string,
): { prefill: string; mode: "direct" | "stripped_wrapper" | "manual" } {
  if (before === sourceContent) {
    return { prefill: after, mode: "direct" };
  }
  if (sourceContent.length > 0) {
    const firstIdx = before.indexOf(sourceContent);
    if (firstIdx >= 0 && before.indexOf(sourceContent, firstIdx + 1) === -1) {
      const prefix = before.slice(0, firstIdx);
      const suffix = before.slice(firstIdx + sourceContent.length);
      if (
        after.startsWith(prefix) &&
        after.endsWith(suffix) &&
        after.length >= prefix.length + suffix.length
      ) {
        const end = suffix.length > 0 ? after.length - suffix.length : after.length;
        return { prefill: after.slice(prefix.length, end), mode: "stripped_wrapper" };
      }
    }
  }
  return { prefill: sourceContent, mode: "manual" };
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
  const { t, i18n } = useTranslation("distill");
  const isZh = i18n.language.toLowerCase().startsWith("zh");
  const [source, setSource] = React.useState<SourceBlock | null>(null);
  const [prefillMode, setPrefillMode] = React.useState<"direct" | "stripped_wrapper" | "manual">(
    "direct",
  );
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
        const derived = deriveSourceEditPrefill(before, after, block.content);
        setSource(block);
        setPrefillMode(derived.mode);
        setValue(derived.prefill);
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
        <div className="space-y-1 rounded-md border bg-muted/20 p-2">
          <span className="text-[11px] font-medium text-muted-foreground">
            {t("merge.before")}
          </span>
          <p className="max-h-44 overflow-auto whitespace-pre-wrap break-words text-xs">{before}</p>
        </div>
        <div className="space-y-1 rounded-md border border-primary/30 bg-primary/5 p-2">
          <span className="text-[11px] font-medium text-primary">{t("merge.after")}</span>
          <p className="max-h-44 overflow-auto whitespace-pre-wrap break-words text-xs">{after}</p>
        </div>
      </div>
      {source && (
        <div className="space-y-2 rounded-md border bg-card p-2.5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <span className="text-xs font-medium text-foreground">
              {source.styleName} · {source.title}
            </span>
            {prefillMode === "manual" ? (
              <Button
                type="button"
                size="xs"
                variant="outline"
                disabled={busy}
                onClick={() => setValue(after)}
              >
                {isZh ? "填入助手修改内容" : "Fill with assistant edit"}
              </Button>
            ) : (
              <span className="text-[11px] text-primary">
                {isZh
                  ? "已为你预填在助手里的修改内容，可直接微调后保存"
                  : "Prefilled with your assistant edit; review and save."}
              </span>
            )}
          </div>
          {prefillMode === "manual" && (
            <p className="text-[11px] text-muted-foreground">
              {isZh
                ? "条目外层格式与原文风有差异，已保留原文风内容以便对照，也可一键填入助手修改。"
                : "Outer wrapper differs from the source block; original block kept for comparison."}
            </p>
          )}
          <div className="grid gap-2 md:grid-cols-2">
            <div className="space-y-1">
              <span className="text-[11px] text-muted-foreground">
                {isZh ? "原文风当前内容" : "Current source block"}
              </span>
              <pre className="max-h-40 overflow-auto rounded border bg-muted/25 p-2 whitespace-pre-wrap break-words font-sans text-xs text-muted-foreground">
                {source.content}
              </pre>
            </div>
            <label className="block space-y-1">
              <span className="text-[11px] font-medium text-foreground">
                {isZh ? "将保存到原文风的内容" : "New source block content"}
              </span>
              <Textarea
                value={value}
                onChange={(event) => setValue(event.target.value)}
                rows={7}
                disabled={busy}
                className="text-xs leading-relaxed"
              />
            </label>
          </div>
        </div>
      )}
      {failed && <p role="alert" className="text-xs text-destructive">{t("editor.saveFailed")}</p>}
      <div className="flex flex-wrap gap-2">
        <Button
          size="sm"
          type="button"
          disabled={busy}
          aria-pressed={approved}
          variant={approved ? "secondary" : "outline"}
          className={cn(
            TOUCH_BTN_CLASS,
            approved && "border-primary/40 bg-primary/15 text-primary",
          )}
          onClick={onApprove}
        >
          {t("merge.localEdit")}
        </Button>
        <BlockedActionButton
          size="sm"
          type="button"
          variant={source ? "default" : "outline"}
          busy={busy}
          blockedReason={
            source && source.content === value
              ? isZh
                ? "内容还没有变化，请先修改后再保存"
                : "No changes to save yet"
              : null
          }
          onClick={() => void editSource()}
        >
          {source ? t("common.save") : t("merge.editSource")}
        </BlockedActionButton>
      </div>
    </section>
  );
}
