import * as React from "react";
import {
  Check,
  Copy,
  ExternalLink,
  FileDiff,
  Pencil,
  RefreshCw,
  RotateCcw,
} from "lucide-react";

import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import { copyTextToClipboard } from "~/lib/clipboard";
import { cn } from "~/lib/utils";
import type { DistillStyleSummary } from "@overlay/lib/distill-types";
import type {
  ForgeDraft,
  ForgeStep,
  ForgeStyle,
  ForgeWorkBindings,
} from "@overlay/lib/distill-session";
import { assessForgeStep } from "@overlay/lib/distill-session";
import { TaskBankPanel } from "./forge-work-materials";
import {
  countStyleVisibleChars,
  DetailMapView,
  EvidenceListView,
  InlineErrorCard,
  LocalDiffView,
  resolveBlockNameById,
  resolveErrorPresentation,
  resolveSuggestedSaveName,
  SectionHeader,
  SegmentSwitch,
  SimpleMarkdownView,
  sourceDisplayName,
  StepPayloadNotice,
  StepRoundBar,
  styleBlocksToRawMarkdown,
  styleBlocksToText,
  translateBlockTitle,
  translateItemKind,
  translateStepStatus,
  tWork,
  type OnForgeCommand,
} from "./forge-work-shared";

type DraftViewMode = "rendered" | "markdown" | "original" | "diff";

export function ResultEditorPanel({
  method,
  draft,
  styles,
  steps,
  activeStep,
  resultSteps,
  busy,
  zh,
  reportTabLabel,
  trialTabLabel,
  provenanceSlot,
  onSelectResultStep,
  onChangeDraft,
  onCommand,
  onTrial,
  ui,
}: {
  method: string;
  draft: ForgeDraft;
  styles: readonly DistillStyleSummary[];
  steps: readonly ForgeStep[];
  activeStep: ForgeStep;
  resultSteps: readonly ForgeStep[];
  busy: boolean;
  zh: boolean;
  saveLabel?: string;
  reportTabLabel?: string;
  trialTabLabel?: string;
  provenanceSlot?: React.ReactNode;
  allowOriginalCompare?: boolean;
  onSelectResultStep: (stepId: string) => void;
  onChangeDraft: (next: ForgeDraft) => void;
  onCommand: OnForgeCommand;
  onTrial: (styleId: string) => void;
  ui: ForgeWorkBindings;
}) {
  const stepWork = ui.workFor(activeStep.id);
  const assessment = React.useMemo(() => assessForgeStep(activeStep), [activeStep]);

  const style: ForgeStyle | null = assessment.canSave ? ui.projection?.style ?? activeStep.output?.style ?? null : null;
  const original: ForgeStyle | null = activeStep.original ?? null;
  const items = activeStep.output?.items ?? [];
  const blocks = style?.blocks ?? [];

  const editsByBlock = stepWork.editsByBlock;
  const conflictBlockIds = stepWork.conflictBlockIds;
  const activeTabIndex = stepWork.activeTab === 1 || stepWork.activeTab === 2 ? stepWork.activeTab : 0;

  const [viewMode, setViewMode] = React.useState<DraftViewMode>("rendered");
  const [renaming, setRenaming] = React.useState(false);
  const [editingBlockIds, setEditingBlockIds] = React.useState<Set<string>>(() => new Set());
  const [comparingBlockIds, setComparingBlockIds] = React.useState<Set<string>>(() => new Set());
  const [copied, setCopied] = React.useState(false);

  // Reset inline UI flags when switching active step (workCopy edits persist in ui!).
  const prevStepIdRef = React.useRef(activeStep.id);
  React.useEffect(() => {
    if (prevStepIdRef.current !== activeStep.id) {
      prevStepIdRef.current = activeStep.id;
      setRenaming(false);
      setEditingBlockIds(new Set());
      setComparingBlockIds(new Set());
    }
  }, [activeStep.id]);

  const suggestedName = React.useMemo(
    () => resolveSuggestedSaveName(activeStep, draft, styles, method, zh),
    [activeStep, draft, method, styles, zh],
  );
  const displayName =
    stepWork.saveName !== undefined && stepWork.saveName !== null
      ? stepWork.saveName
      : suggestedName;

  const handleRenameChange = (nextName: string) => {
    ui.updateWork(activeStep.id, (w) => ({
      ...w,
      saveName: nextName,
      savedStyleId: null,
      savedDigest: null,
      editSeq: w.editSeq + 1,
    }));
  };

  const handleBlockEdit = (blockId: string, baseContent: string, nextValue: string) => {
    ui.updateWork(activeStep.id, (w) => {
      const nextEdits = { ...w.editsByBlock };
      const nextBases = { ...w.editBases };
      if (nextBases[blockId] === undefined) {
        nextBases[blockId] = baseContent;
      }
      if (nextValue === nextBases[blockId] && !w.conflictBlockIds.includes(blockId)) {
        delete nextEdits[blockId];
        delete nextBases[blockId];
      } else {
        nextEdits[blockId] = nextValue;
      }
      return {
        ...w,
        editsByBlock: nextEdits,
        editBases: nextBases,
        editSeq: w.editSeq + 1,
        savedStyleId: null,
        savedDigest: null,
      };
    });
  };

  const handleResetEdits = () => {
    ui.updateWork(activeStep.id, (w) => ({
      ...w,
      editsByBlock: {},
      editBases: {},
      conflictBlockIds: [],
      editSeq: w.editSeq + 1,
      savedStyleId: null,
      savedDigest: null,
    }));
    setEditingBlockIds(new Set());
    setComparingBlockIds(new Set());
  };

  const resolveConflictKeepMine = (blockId: string, projectedContent: string) => {
    ui.updateWork(activeStep.id, (w) => ({
      ...w,
      editBases: { ...w.editBases, [blockId]: projectedContent },
      conflictBlockIds: w.conflictBlockIds.filter((id) => id !== blockId),
      editSeq: w.editSeq + 1,
      savedStyleId: null,
      savedDigest: null,
    }));
    setComparingBlockIds((prev) => {
      const next = new Set(prev);
      next.delete(blockId);
      return next;
    });
  };

  const resolveConflictUseProjection = (blockId: string) => {
    ui.updateWork(activeStep.id, (w) => {
      const nextEdits = { ...w.editsByBlock };
      const nextBases = { ...w.editBases };
      delete nextEdits[blockId];
      delete nextBases[blockId];
      return {
        ...w,
        editsByBlock: nextEdits,
        editBases: nextBases,
        conflictBlockIds: w.conflictBlockIds.filter((id) => id !== blockId),
        editSeq: w.editSeq + 1,
        savedStyleId: null,
        savedDigest: null,
      };
    });
    setEditingBlockIds((prev) => {
      const next = new Set(prev);
      next.delete(blockId);
      return next;
    });
    setComparingBlockIds((prev) => {
      const next = new Set(prev);
      next.delete(blockId);
      return next;
    });
  };

  const toggleBlockEditing = (blockId: string) => {
    setEditingBlockIds((prev) => {
      const next = new Set(prev);
      if (next.has(blockId)) next.delete(blockId);
      else next.add(blockId);
      return next;
    });
    ui.onAnchor({ sectionId: "result", blockId, offset: 0 });
  };

  // Trial task selection stored in WorkCopy so the bottom bar submits exact taskIds.
  const selectedTaskIds = React.useMemo<Set<string>>(() => {
    if (stepWork.retestTaskIds !== null) {
      return new Set(stepWork.retestTaskIds);
    }
    return new Set(draft.tasks.map((t) => t.id));
  }, [draft.tasks, stepWork.retestTaskIds]);

  const handleSelectedTaskIdsChange = (next: Set<string>) => {
    ui.updateWork(activeStep.id, (w) => ({
      ...w,
      retestTaskIds: Array.from(next),
    }));
  };

  const writeSteps = React.useMemo(
    () =>
      steps.filter(
        (s) =>
          s.kind === "write" ||
          s.kind === "write_original" ||
          s.kind === "rewrite",
      ),
    [steps],
  );

  const writesByTask = React.useMemo(() => {
    const map = new Map<
      string,
      { taskTitle: string; taskPrompt: string; entries: ForgeStep[] }
    >();
    for (const ws of writeSteps) {
      const tid = ws.taskId ?? "default";
      const task = draft.tasks.find((t) => t.id === tid);
      const bucket = map.get(tid) ?? {
        taskTitle: task?.title || tWork(zh, "tasks.title"),
        taskPrompt: task?.prompt || "",
        entries: [],
      };
      bucket.entries.push(ws);
      map.set(tid, bucket);
    }
    return Array.from(map.entries());
  }, [draft.tasks, writeSteps, zh]);

  const visibleCount = React.useMemo(
    () => countStyleVisibleChars(blocks, editsByBlock),
    [blocks, editsByBlock],
  );
  const originalVisibleCount = React.useMemo(
    () => (original ? countStyleVisibleChars(original.blocks ?? []) : null),
    [original],
  );

  const renderedText = styleBlocksToText(style, editsByBlock);
  const rawMarkdown = styleBlocksToRawMarkdown(blocks, editsByBlock);
  const originalText = styleBlocksToText(original);
  const hasManualEdits = Object.keys(editsByBlock).length > 0;
  // ONLY use savedStyleId from save receipt in WorkCopy (never fall back to draft.sources[0]).
  const savedStyleId = stepWork.savedStyleId?.trim() || "";

  // Raw-text-only fallback when no structured style was parsed.
  if (!style) {
    const rawText = activeStep.output?.text ?? "";
    const editableRaw = editsByBlock.unclassified ?? rawText;
    return (
      <div className="space-y-3 pt-1">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex min-w-0 items-center gap-2">
            {renaming ? (
              <Input
                autoFocus
                value={displayName}
                disabled={busy}
                onChange={(e) => handleRenameChange(e.target.value)}
                onBlur={() => setRenaming(false)}
                onKeyDown={(e) => {
                  if (e.key === "Enter" || e.key === "Escape") setRenaming(false);
                }}
                placeholder={tWork(zh, "result.namePlaceholder")}
                className="h-8 w-52 font-serif text-sm"
              />
            ) : (
              <span className="truncate font-serif text-base font-semibold text-foreground">
                {displayName}
              </span>
            )}
            <button
              type="button"
              onClick={() => setRenaming((v) => !v)}
              className="shrink-0 text-[13px] font-medium text-primary hover:underline"
            >
              {renaming ? tWork(zh, "common.done") : tWork(zh, "result.rename")}
            </button>
          </div>
          {editableRaw.trim() ? (
            <button
              type="button"
              onClick={async () => {
                await copyTextToClipboard(editableRaw);
                setCopied(true);
                window.setTimeout(() => setCopied(false), 1500);
              }}
              className="inline-flex items-center gap-1 text-xs font-medium text-muted-foreground hover:text-foreground"
            >
              {copied ? <Check className="size-3.5 text-primary" /> : <Copy className="size-3.5" />}
              {copied ? tWork(zh, "common.copied") : tWork(zh, "common.copyOriginal")}
            </button>
          ) : null}
        </div>

        <StepRoundBar
          zh={zh}
          label={tWork(zh, "common.switchVersion")}
          steps={resultSteps}
          activeStepId={activeStep.id}
          onSelect={onSelectResultStep}
        />

        <StepPayloadNotice step={activeStep} dictionary={ui.dictionary} zh={zh} />

        {rawText.trim() ? (
          <div className="space-y-2">
            <p className="text-xs text-muted-foreground">
              {tWork(zh, "result.rawFallbackHint")}
            </p>
            <p className="text-[15px] leading-[21px] font-semibold text-foreground">
              {tWork(zh, "common.unclassifiedBlock")}
            </p>
            <Textarea
              rows={Math.min(14, Math.max(5, Math.ceil(editableRaw.length / 44)))}
              disabled={busy}
              value={editableRaw}
              onChange={(e) => handleBlockEdit("unclassified", rawText, e.target.value)}
              className="bg-muted/40 font-serif text-[15px] leading-[25px]"
            />
          </div>
        ) : (
          <p className="py-2 text-xs text-muted-foreground">
            {tWork(zh, "result.noStructuredDraft")}
          </p>
        )}
      </div>
    );
  }

  const missingBlockSlots = assessment.missingBlockIds.filter(
    (id) => !blocks.some((b) => b.id === id && b.content.trim().length > 0),
  );

  return (
    <div className="space-y-3 pt-1">
      {/* Header matching app.js result(): serif short name + rename + subtle status & copy */}
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex min-w-0 flex-1 flex-wrap items-center gap-2">
          {renaming ? (
            <Input
              autoFocus
              value={displayName}
              disabled={busy}
              onChange={(e) => handleRenameChange(e.target.value)}
              onBlur={() => setRenaming(false)}
              onKeyDown={(e) => {
                if (e.key === "Enter" || e.key === "Escape") setRenaming(false);
              }}
              placeholder={tWork(zh, "result.namePlaceholder")}
              className="h-8 w-52 font-serif text-sm"
            />
          ) : (
            <h3 className="truncate font-serif text-[16px] leading-[22px] font-semibold text-foreground">
              {displayName}
            </h3>
          )}
          <button
            type="button"
            disabled={busy}
            onClick={() => setRenaming((v) => !v)}
            className="shrink-0 text-[13px] font-medium text-primary hover:underline disabled:opacity-50"
          >
            {renaming ? tWork(zh, "common.done") : tWork(zh, "result.rename")}
          </button>
          {ui.projecting ? (
            <span className="text-xs text-muted-foreground">
              {tWork(zh, "common.updating")}
            </span>
          ) : null}
          {savedStyleId ? (
            <span className="text-xs font-medium text-primary">
              · {tWork(zh, "result.savedBadge")}
            </span>
          ) : null}
        </div>

        <div className="flex flex-wrap items-center gap-2 text-xs">
          <span className="text-muted-foreground">
            {tWork(zh, "result.blocksChars", { blocks: blocks.length, chars: visibleCount })}
            {originalVisibleCount !== null
              ? ` · ${
                  visibleCount - originalVisibleCount < 0
                    ? tWork(zh, "result.netMinus", { n: originalVisibleCount - visibleCount })
                    : visibleCount - originalVisibleCount > 0
                      ? tWork(zh, "result.netPlus", { n: visibleCount - originalVisibleCount })
                      : tWork(zh, "result.netZero")
                }`
              : ""}
          </span>
          <button
            type="button"
            onClick={async () => {
              await copyTextToClipboard(renderedText || rawMarkdown);
              setCopied(true);
              window.setTimeout(() => setCopied(false), 1500);
            }}
            className="inline-flex items-center gap-1 font-medium text-muted-foreground hover:text-foreground"
          >
            {copied ? <Check className="size-3.5 text-primary" /> : <Copy className="size-3.5" />}
            {copied ? tWork(zh, "common.copied") : tWork(zh, "common.copyFull")}
          </button>
          {savedStyleId ? (
            <button
              type="button"
              onClick={() => onTrial(savedStyleId)}
              className="inline-flex items-center gap-1 font-medium text-primary hover:underline"
            >
              <ExternalLink className="size-3.5" />
              {tWork(zh, "result.openTrialPage")}
            </button>
          ) : null}
        </div>
      </div>

      <StepRoundBar
        zh={zh}
        label={tWork(zh, "common.switchVersion")}
        steps={resultSteps}
        activeStepId={activeStep.id}
        onSelect={onSelectResultStep}
      />

      <StepPayloadNotice
        step={activeStep}
        dictionary={ui.dictionary}
        blocks={blocks}
        zh={zh}
      />

      {/* 3-tab segmented switch persisted in WorkCopy.activeTab */}
      <SegmentSwitch
        value={String(activeTabIndex) as "0" | "1" | "2"}
        onChange={(nextVal) => {
          const nextTab = Number(nextVal);
          ui.updateWork(activeStep.id, (w) => ({ ...w, activeTab: nextTab }));
          ui.onAnchor({ sectionId: "result", blockId: null, offset: 0 });
        }}
        options={[
          { value: "0", label: tWork(zh, "result.tabDraft") },
          {
            value: "1",
            label:
              reportTabLabel ??
              (method === "heart"
                ? tWork(zh, "result.tabProvenance")
                : tWork(zh, "result.tabReport")),
          },
          {
            value: "2",
            label:
              trialTabLabel ??
              (method === "generalize"
                ? tWork(zh, "result.tabSceneTrial")
                : tWork(zh, "result.tabTrial")),
          },
        ]}
      />

      {/* Tab 0: Draft viewing (Markdown) & inline block editing */}
      {activeTabIndex === 0 ? (
        <div className="space-y-3">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex flex-wrap items-center gap-1.5">
              {(
                [
                  ["rendered", tWork(zh, "result.viewFormatted")],
                  ["markdown", tWork(zh, "result.viewMarkdown")],
                  ...(original
                    ? ([
                        ["original", tWork(zh, "result.viewOriginal")],
                        ["diff", tWork(zh, "result.viewDiff")],
                      ] as const)
                    : []),
                ] as const
              ).map(([mode, label]) => (
                <button
                  key={mode}
                  type="button"
                  aria-pressed={viewMode === mode}
                  onClick={() => setViewMode(mode)}
                  className={cn(
                    "inline-flex h-[28px] items-center gap-1 rounded-lg px-2.5 text-xs font-medium transition-colors",
                    viewMode === mode
                      ? "bg-primary/15 text-primary"
                      : "bg-muted text-muted-foreground hover:text-foreground",
                  )}
                >
                  {mode === "diff" ? <FileDiff className="size-3" /> : null}
                  {label}
                </button>
              ))}
            </div>

            {hasManualEdits ? (
              <button
                type="button"
                disabled={busy}
                onClick={handleResetEdits}
                className="inline-flex items-center gap-1 text-xs text-muted-foreground hover:text-foreground disabled:opacity-50"
              >
                <RotateCcw className="size-3" />
                {tWork(zh, "result.resetEdits")}
              </button>
            ) : null}
          </div>

          {viewMode === "markdown" ? (
            <pre className="max-h-[34rem] overflow-auto rounded-lg bg-muted/40 p-3 font-mono text-xs leading-relaxed whitespace-pre-wrap break-words select-text text-foreground">
              {rawMarkdown}
            </pre>
          ) : viewMode === "original" && original ? (
            <SimpleMarkdownView text={originalText} />
          ) : viewMode === "diff" && original ? (
            <div className="space-y-3">
              {blocks.map((block) => {
                const origBlock = (original.blocks ?? []).find((b) => b.id === block.id);
                const beforeText = origBlock?.content ?? "";
                const currentText = editsByBlock[block.id] ?? block.content;
                if (beforeText === currentText) return null;
                return (
                  <div key={block.id} className="space-y-1">
                    <div className="text-[15px] leading-[21px] font-semibold text-foreground">
                      {translateBlockTitle(block, zh)}
                    </div>
                    <LocalDiffView beforeText={beforeText} afterText={currentText} zh={zh} />
                  </div>
                );
              })}
              {blocks.every(
                (b) =>
                  ((original.blocks ?? []).find((ob) => ob.id === b.id)?.content ?? "") ===
                  (editsByBlock[b.id] ?? b.content),
              ) ? (
                <LocalDiffView beforeText={originalText} afterText={renderedText} zh={zh} />
              ) : null}
            </div>
          ) : (
            <div className="space-y-4">
              {blocks.map((block) => {
                const currentValue = editsByBlock[block.id] ?? block.content;
                const isEditingBlock = editingBlockIds.has(block.id);
                const hasConflict = conflictBlockIds.includes(block.id);
                const isComparing = comparingBlockIds.has(block.id);
                const isModified =
                  editsByBlock[block.id] !== undefined &&
                  editsByBlock[block.id] !== block.content;

                return (
                  <div
                    key={block.id}
                    className={cn(
                      "space-y-1.5",
                      block.enabled === false && "opacity-65",
                    )}
                  >
                    <div className="flex items-center justify-between gap-2">
                      <div className="flex items-center gap-2">
                        <span className="text-[15px] leading-[21px] font-semibold text-foreground">
                          {translateBlockTitle(block, zh)}
                        </span>
                        {block.enabled === false ? (
                          <span className="text-xs text-muted-foreground">
                            ({tWork(zh, "common.disabled")})
                          </span>
                        ) : null}
                        {isModified ? (
                          <span className="text-[11px] font-medium text-primary">·</span>
                        ) : null}
                      </div>
                      <button
                        type="button"
                        disabled={busy}
                        onClick={() => toggleBlockEditing(block.id)}
                        className="inline-flex items-center gap-1 text-xs font-medium text-muted-foreground hover:text-primary disabled:opacity-50"
                      >
                        <Pencil className="size-3" />
                        {isEditingBlock
                          ? tWork(zh, "result.doneEdit")
                          : tWork(zh, "result.editBlock")}
                      </button>
                    </div>

                    {/* Overlap conflict between user manual edit and new projection */}
                    {hasConflict ? (
                      <div className="space-y-2 rounded-lg border-l-[3px] border-l-primary bg-primary/[0.08] px-3 py-2 text-xs">
                        <p className="font-medium text-foreground">
                          {tWork(zh, "result.conflictNotice")}
                        </p>
                        <div className="flex flex-wrap gap-2">
                          <Button
                            type="button"
                            size="sm"
                            variant="outline"
                            className="h-7 px-2.5 text-xs"
                            onClick={() => resolveConflictKeepMine(block.id, block.content)}
                          >
                            {tWork(zh, "result.conflictKeepMine")}
                          </Button>
                          <Button
                            type="button"
                            size="sm"
                            variant="outline"
                            className="h-7 px-2.5 text-xs"
                            onClick={() => resolveConflictUseProjection(block.id)}
                          >
                            {tWork(zh, "result.conflictUseProjection")}
                          </Button>
                          <Button
                            type="button"
                            size="sm"
                            variant="ghost"
                            className="h-7 px-2.5 text-xs text-primary"
                            onClick={() => {
                              setComparingBlockIds((prev) => {
                                const next = new Set(prev);
                                if (next.has(block.id)) next.delete(block.id);
                                else next.add(block.id);
                                return next;
                              });
                              setEditingBlockIds((prev) => new Set(prev).add(block.id));
                            }}
                          >
                            {tWork(zh, "result.conflictCompare")}
                          </Button>
                        </div>
                        {isComparing ? (
                          <div className="space-y-1 pt-1">
                            <div className="text-[11px] text-muted-foreground">
                              {tWork(zh, "result.conflictProjectedLabel")} →{" "}
                              {tWork(zh, "result.conflictMineLabel")}
                            </div>
                            <LocalDiffView
                              beforeText={block.content}
                              afterText={currentValue}
                              zh={zh}
                            />
                          </div>
                        ) : null}
                      </div>
                    ) : null}

                    {isEditingBlock || hasConflict ? (
                      <Textarea
                        rows={Math.min(
                          12,
                          Math.max(3, Math.ceil(currentValue.length / 44)),
                        )}
                        disabled={busy}
                        value={currentValue}
                        onFocus={() =>
                          ui.onAnchor({ sectionId: "result", blockId: block.id, offset: 0 })
                        }
                        onChange={(e) =>
                          handleBlockEdit(block.id, block.content, e.target.value)
                        }
                        className="bg-muted/50 text-[15px] leading-[24px]"
                      />
                    ) : (
                      <div
                        onClick={() => {
                          if (busy) return;
                          const sel = window.getSelection()?.toString();
                          if (sel && sel.length > 0) return;
                          toggleBlockEditing(block.id);
                        }}
                        className="cursor-text rounded-md transition-colors hover:bg-muted/30"
                      >
                        <SimpleMarkdownView text={currentValue} />
                      </div>
                    )}
                  </div>
                );
              })}

              {/* Missing blocks shown as fillable slots */}
              {missingBlockSlots.map((missingId) => {
                const filled = editsByBlock[missingId] ?? "";
                const label = resolveBlockNameById(missingId, blocks, zh);
                return (
                  <div
                    key={missingId}
                    className="space-y-1.5 rounded-lg bg-muted/40 px-3 py-2.5"
                  >
                    <div className="flex items-center justify-between gap-2 text-sm">
                      <span className="font-semibold text-foreground">{label}</span>
                      <span className="text-xs text-muted-foreground">
                        {tWork(zh, "result.missingBlockTitle")}
                      </span>
                    </div>
                    <Textarea
                      rows={3}
                      disabled={busy}
                      value={filled}
                      onChange={(e) => handleBlockEdit(missingId, "", e.target.value)}
                      placeholder={tWork(zh, "result.fillManually")}
                      className="bg-background text-[14.5px] leading-[23px]"
                    />
                  </div>
                );
              })}
            </div>
          )}
        </div>
      ) : null}

      {/* Tab 1: Report / Provenance / Block-by-block diff vs original */}
      {activeTabIndex === 1 ? (
        <div className="space-y-4">
          {provenanceSlot}

          {original ? (
            <div className="space-y-2">
              <SectionHeader title={tWork(zh, "result.localDiffTitle")} />
              <LocalDiffView beforeText={originalText} afterText={renderedText} zh={zh} />
            </div>
          ) : null}

          {items.length > 0 ? (
            <div className="divide-y divide-border/70">
              {items.map((item) => {
                const targetNames = (item.targets ?? [])
                  .map((tid) => resolveBlockNameById(tid, blocks, zh))
                  .filter(Boolean);
                return (
                  <div key={item.id} className="space-y-1.5 py-3 first:pt-0 text-xs">
                    <div className="flex flex-wrap items-baseline gap-2">
                      <span className="text-[11px] font-medium text-muted-foreground">
                        {translateItemKind(item.kind, zh)}
                      </span>
                      <span className="text-[14.5px] font-semibold text-foreground">
                        {item.title}
                      </span>
                      {targetNames.length > 0 ? (
                        <span className="text-[11px] text-muted-foreground">
                          · {targetNames.join("、")}
                        </span>
                      ) : null}
                    </div>
                    {item.reason ? (
                      <p className="whitespace-pre-wrap break-words select-text text-[13.5px] leading-relaxed text-muted-foreground">
                        {item.reason}
                      </p>
                    ) : null}
                    {item.proposal ? (
                      <p className="whitespace-pre-wrap break-words select-text text-[14px] leading-relaxed text-foreground">
                        {item.proposal}
                      </p>
                    ) : null}
                    <DetailMapView
                      details={item.details}
                      dictionary={ui.dictionary}
                      method={method}
                      stepKind={activeStep.kind}
                      itemKind={item.kind}
                      zh={zh}
                    />
                    <EvidenceListView
                      evidence={item.evidence ?? []}
                      sources={draft.sources}
                      styles={styles}
                      zh={zh}
                    />
                  </div>
                );
              })}
            </div>
          ) : !provenanceSlot && !original ? (
            <p className="py-2 text-xs text-muted-foreground">
              {tWork(zh, "result.noExtraNotes")}
            </p>
          ) : null}
        </div>
      ) : null}

      {/* Tab 2: Trial write on this candidate */}
      {activeTabIndex === 2 ? (
        <div className="space-y-3">
          <p className="text-xs leading-relaxed text-muted-foreground">
            {tWork(zh, "result.trialPrivacyNote")}
          </p>

          <TaskBankPanel
            draft={draft}
            styleId={draft.sources[0]?.styleId ?? null}
            selectedTaskIds={selectedTaskIds}
            onSelectedTaskIdsChange={handleSelectedTaskIdsChange}
            busy={busy}
            zh={zh}
            title={tWork(zh, "result.trialHeading")}
            onChange={onChangeDraft}
            ui={ui}
          />

          {writesByTask.length > 0 ? (
            <div className="space-y-4 pt-1">
              {writesByTask.map(([tid, bucket]) => (
                <div
                  key={tid}
                  className="space-y-2 border-t border-border/70 pt-3 first:border-t-0 first:pt-0"
                >
                  <div className="flex flex-wrap items-baseline justify-between gap-2">
                    <div className="space-y-0.5">
                      <div className="text-[14.5px] font-semibold text-foreground">
                        {bucket.taskTitle}
                      </div>
                      {bucket.taskPrompt ? (
                        <p className="text-xs text-muted-foreground">{bucket.taskPrompt}</p>
                      ) : null}
                    </div>
                    {tid !== "default" ? (
                      <button
                        type="button"
                        disabled={busy}
                        onClick={() =>
                          onCommand("runs", {
                            action: "rewrite",
                            stepId: activeStep.id,
                            taskIds: [tid],
                          })
                        }
                        className="inline-flex items-center gap-1 text-xs font-medium text-primary hover:underline disabled:opacity-50"
                      >
                        <RefreshCw className="size-3" />
                        {tWork(zh, "common.rewriteOnce")}
                      </button>
                    ) : null}
                  </div>

                  <div className="grid grid-cols-1 gap-3 md:grid-cols-2">
                    {bucket.entries.map((ws) => {
                      const isCandidate = (ws.source ?? 0) === 0;
                      const srcIdx = (ws.source ?? 1) - 1;
                      const label = isCandidate
                        ? tWork(zh, "result.candidateTrialLabel")
                        : srcIdx >= 0 && srcIdx < draft.sources.length
                          ? sourceDisplayName(draft.sources[srcIdx], styles, srcIdx, zh)
                          : tWork(zh, "result.originalTrialLabel");
                      const isStale =
                        isCandidate && Boolean(ws.parentId) && ws.parentId !== activeStep.id;
                      const isFailed =
                        ws.status === "failed" ||
                        ws.status === "unconfirmed" ||
                        ws.status === "stopped";

                      return (
                        <div key={ws.id} className="space-y-1.5 rounded-lg bg-muted/35 p-3">
                          <div className="flex flex-wrap items-center justify-between gap-1.5 text-xs">
                            <div className="flex flex-wrap items-center gap-1.5">
                              <span
                                className={cn(
                                  "font-semibold",
                                  isCandidate ? "text-primary" : "text-foreground",
                                )}
                              >
                                {label}
                              </span>
                              {isStale ? (
                                <span className="text-[11px] text-muted-foreground">
                                  · {tWork(zh, "result.earlierDraftTag")}
                                </span>
                              ) : null}
                            </div>
                            <span className="text-[11px] text-muted-foreground">
                              {translateStepStatus(ws.status, zh)}
                            </span>
                          </div>

                          {ws.output?.text ? (
                            <div className="max-h-72 overflow-y-auto font-serif text-[15.5px] leading-[26px] whitespace-pre-wrap break-words select-text text-foreground">
                              {ws.output.text}
                            </div>
                          ) : isFailed ? (
                            <InlineErrorCard
                              error={resolveErrorPresentation(ws, ui.dictionary, zh)}
                              zh={zh}
                            />
                          ) : (
                            <p className="text-xs text-muted-foreground">
                              {tWork(zh, "common.noText")}
                            </p>
                          )}
                        </div>
                      );
                    })}
                  </div>
                </div>
              ))}
            </div>
          ) : null}
        </div>
      ) : null}
    </div>
  );
}
