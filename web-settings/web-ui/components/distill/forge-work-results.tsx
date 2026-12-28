import * as React from "react";
import {
  BookMarked,
  Check,
  Copy,
  ExternalLink,
  Eye,
  FileDiff,
  Pencil,
  Play,
  RefreshCw,
  Save,
  Sparkles,
  X,
} from "lucide-react";

import { Badge } from "~/components/ui/badge";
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
} from "@overlay/lib/distill-session";
import { TaskBankPanel } from "./forge-work-materials";
import {
  countStyleVisibleChars,
  DetailMapView,
  EvidenceListView,
  LocalDiffView,
  SimpleMarkdownView,
  sourceDisplayName,
  StepPayloadNotice,
  StepRoundBar,
  styleBlocksToRawMarkdown,
  styleBlocksToText,
  translateItemKind,
  translateStepStatus,
  tx,
  type OnForgeCommand,
} from "./forge-work-shared";

type ResultTab = "draft" | "report" | "trial";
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
  saveLabel,
  reportTabLabel,
  trialTabLabel,
  provenanceSlot,
  allowOriginalCompare = true,
  onSelectResultStep,
  onChangeDraft,
  onCommand,
  onTrial,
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
}) {
  const style: ForgeStyle | null = activeStep.output?.style ?? null;
  const original: ForgeStyle | null = activeStep.original ?? null;
  const items = activeStep.output?.items ?? [];
  const blocks = style?.blocks ?? [];

  const [tab, setTab] = React.useState<ResultTab>("draft");
  const [viewMode, setViewMode] = React.useState<DraftViewMode>("rendered");
  const [editing, setEditing] = React.useState(false);
  const [editMap, setEditMap] = React.useState<Record<string, string>>({});
  const [saveName, setSaveName] = React.useState(
    () => style?.name?.trim() || draft.title?.trim() || "",
  );
  const [copied, setCopied] = React.useState(false);

  const [selectedTaskIds, setSelectedTaskIds] = React.useState<Set<string>>(
    () => new Set((draft.tasks ?? []).map((t) => t.id)),
  );

  // Sync saveName & reset edit buffer when switching active result step.
  const prevStepIdRef = React.useRef(activeStep.id);
  React.useEffect(() => {
    if (prevStepIdRef.current !== activeStep.id) {
      prevStepIdRef.current = activeStep.id;
      setEditing(false);
      setEditMap({});
      setSaveName(style?.name?.trim() || draft.title?.trim() || "");
    }
  }, [activeStep.id, draft.title, style?.name]);

  // Keep newly added tasks selected automatically.
  const prevTaskCountRef = React.useRef(draft.tasks.length);
  React.useEffect(() => {
    if (draft.tasks.length > prevTaskCountRef.current) {
      setSelectedTaskIds((prev) => {
        const next = new Set(prev);
        for (const t of draft.tasks) next.add(t.id);
        return next;
      });
    }
    prevTaskCountRef.current = draft.tasks.length;
  }, [draft.tasks]);

  const startEditing = () => {
    const initial: Record<string, string> = {};
    for (const block of blocks) {
      initial[block.id] = block.content;
    }
    setEditMap(initial);
    setEditing(true);
  };

  const hasDirtyEdits = React.useMemo(() => {
    if (!editing) return false;
    return blocks.some((b) => (editMap[b.id] ?? b.content) !== b.content);
  }, [blocks, editMap, editing]);

  const commitEdits = () => {
    const changed: Record<string, string> = {};
    for (const block of blocks) {
      const nextVal = editMap[block.id];
      if (nextVal !== undefined && nextVal !== block.content) {
        changed[block.id] = nextVal;
      }
    }
    if (Object.keys(changed).length === 0) {
      setEditing(false);
      return;
    }
    onCommand("draft", {
      action: "edit",
      stepId: activeStep.id,
      edits: changed,
    });
    setEditing(false);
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

  // Group write steps by taskId (keeping latest per taskId + source).
  const writesByTask = React.useMemo(() => {
    const map = new Map<
      string,
      { taskTitle: string; taskPrompt: string; entries: ForgeStep[] }
    >();
    for (const ws of writeSteps) {
      const tid = ws.taskId ?? "default";
      const task = draft.tasks.find((t) => t.id === tid);
      const bucket = map.get(tid) ?? {
        taskTitle: task?.title || tid,
        taskPrompt: task?.prompt || "",
        entries: [],
      };
      bucket.entries.push(ws);
      map.set(tid, bucket);
    }
    return Array.from(map.entries());
  }, [draft.tasks, writeSteps]);

  const activeTaskIds = React.useMemo(
    () => draft.tasks.filter((t) => selectedTaskIds.has(t.id)).map((t) => t.id),
    [draft.tasks, selectedTaskIds],
  );

  const visibleCount = React.useMemo(() => countStyleVisibleChars(blocks), [blocks]);
  const originalVisibleCount = React.useMemo(
    () => (original ? countStyleVisibleChars(original.blocks ?? []) : null),
    [original],
  );

  const renderedText = styleBlocksToText(style);
  const rawMarkdown = styleBlocksToRawMarkdown(blocks);
  const originalText = styleBlocksToText(original);
  const savedStyleId = style?.styleId?.trim() || "";

  if (!style) {
    return (
      <div className="space-y-2 rounded-xl border bg-card px-4 py-4 text-xs text-muted-foreground">
        <StepPayloadNotice step={activeStep} zh={zh} />
        {activeStep.output?.text ? (
          <div className="max-h-96 overflow-y-auto whitespace-pre-wrap break-words font-serif text-sm leading-relaxed select-text text-foreground">
            {activeStep.output.text}
          </div>
        ) : (
          <p>{tx(zh, "当前步骤尚无结构化文风成品。", "No structured style draft in this step yet.")}</p>
        )}
      </div>
    );
  }

  return (
    <div className="space-y-3 rounded-xl border border-teal-800/20 bg-card px-3.5 py-3.5 shadow-xs dark:border-teal-400/20">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex flex-wrap items-center gap-2">
          <Sparkles className="size-4 text-teal-700 dark:text-teal-300" />
          <h3 className="font-serif text-base font-semibold text-foreground">
            {method === "branch"
              ? tx(zh, "文风分支成品", "Style branch draft")
              : tx(zh, "新文风候选稿", "Candidate style draft")}
          </h3>
          <Badge variant="outline" className="text-[11px]">
            {tx(zh, `${blocks.length} 块 · ${visibleCount} 可见字`, `${blocks.length} blocks · ${visibleCount} chars`)}
          </Badge>
          {originalVisibleCount !== null ? (
            <Badge variant="secondary" className="text-[11px]">
              {visibleCount - originalVisibleCount < 0
                ? tx(
                    zh,
                    `净减 ${originalVisibleCount - visibleCount} 字`,
                    `-${originalVisibleCount - visibleCount} chars`,
                  )
                : visibleCount - originalVisibleCount > 0
                  ? tx(
                      zh,
                      `净增 ${visibleCount - originalVisibleCount} 字`,
                      `+${visibleCount - originalVisibleCount} chars`,
                    )
                  : tx(zh, "字数不变", "0 delta")}
            </Badge>
          ) : null}
        </div>

        <div className="flex flex-wrap items-center gap-1.5">
          <Button
            type="button"
            variant="ghost"
            size="sm"
            className="h-8 px-2 text-xs"
            onClick={async () => {
              await copyTextToClipboard(renderedText || rawMarkdown);
              setCopied(true);
              window.setTimeout(() => setCopied(false), 1500);
            }}
          >
            {copied ? <Check className="size-3.5 text-teal-600" /> : <Copy className="size-3.5" />}
            {copied ? tx(zh, "已复制", "Copied") : tx(zh, "复制全文", "Copy")}
          </Button>
          {savedStyleId ? (
            <Button
              type="button"
              variant="outline"
              size="sm"
              className="h-8 px-2.5 text-xs"
              onClick={() => onTrial(savedStyleId)}
            >
              <ExternalLink className="size-3.5" />
              {tx(zh, "前往试写页", "Open trial page")}
            </Button>
          ) : null}
        </div>
      </div>

      <StepRoundBar
        zh={zh}
        label={tx(zh, "切换成品版本", "Switch candidate")}
        steps={resultSteps}
        activeStepId={activeStep.id}
        onSelect={onSelectResultStep}
      />

      <StepPayloadNotice step={activeStep} zh={zh} />

      {/* Main result tabs */}
      <div
        role="tablist"
        className="grid grid-cols-3 gap-1 rounded-lg bg-muted/60 p-1 text-xs"
      >
        {(
          [
            ["draft", tx(zh, "新稿", "Draft")],
            [
              "report",
              reportTabLabel ??
                (method === "heart"
                  ? tx(zh, "灵感来源", "Provenance")
                  : tx(zh, "修改说明", "Change notes")),
            ],
            [
              "trial",
              trialTabLabel ??
                (method === "heart"
                  ? tx(zh, "换题试写", "Try on new task")
                  : method === "generalize"
                    ? tx(zh, "换场试写", "Scene-shift trial")
                    : tx(zh, "同题试写", "Trial write")),
            ],
          ] as const
        ).map(([key, label]) => (
          <button
            key={key}
            type="button"
            role="tab"
            aria-selected={tab === key}
            onClick={() => setTab(key)}
            className={cn(
              "min-h-8 rounded-md px-2 py-1 font-medium transition-colors",
              tab === key
                ? "bg-card text-teal-800 shadow-2xs dark:text-teal-300"
                : "text-muted-foreground hover:text-foreground",
            )}
          >
            {label}
          </button>
        ))}
      </div>

      {/* Tab 1: Draft viewing & block editing */}
      {tab === "draft" ? (
        <div className="space-y-3">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex flex-wrap items-center gap-1">
              {(
                [
                  ["rendered", tx(zh, "排版", "Formatted")],
                  ["markdown", "Markdown"],
                  ...(original
                    ? ([
                        ["original", tx(zh, "原稿", "Original")],
                        ["diff", tx(zh, "差异对照", "Diff")],
                      ] as const)
                    : []),
                ] as const
              ).map(([mode, label]) => (
                <Button
                  key={mode}
                  type="button"
                  size="sm"
                  variant={viewMode === mode && !editing ? "secondary" : "ghost"}
                  className="h-7 px-2.5 text-xs"
                  onClick={() => {
                    setEditing(false);
                    setViewMode(mode);
                  }}
                >
                  {mode === "diff" ? <FileDiff className="size-3" /> : null}
                  {label}
                </Button>
              ))}
            </div>

            {!editing ? (
              <Button
                type="button"
                variant="outline"
                size="sm"
                disabled={busy}
                className="h-8 px-2.5 text-xs"
                onClick={startEditing}
              >
                <Pencil className="size-3.5" />
                {tx(zh, "编辑新稿", "Edit blocks")}
              </Button>
            ) : (
              <div className="flex items-center gap-1.5">
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  disabled={busy}
                  className="h-8 px-2.5 text-xs"
                  onClick={() => setEditing(false)}
                >
                  <X className="size-3.5" />
                  {tx(zh, "取消", "Cancel")}
                </Button>
                <Button
                  type="button"
                  size="sm"
                  disabled={busy || !hasDirtyEdits}
                  className="h-8 bg-[#13645c] px-3 text-xs text-white hover:bg-[#0e524b]"
                  onClick={commitEdits}
                >
                  <Check className="size-3.5" />
                  {tx(zh, "保存手改", "Save edits")}
                </Button>
              </div>
            )}
          </div>

          {editing ? (
            <div className="space-y-3">
              <p className="text-xs text-muted-foreground">
                {tx(
                  zh,
                  "手改会生成新的本地步骤并更新当前结果，不覆盖原生成稿或母本。",
                  "Saving edits creates a new local step and updates the active draft without overwriting the original.",
                )}
              </p>
              {blocks.map((block) => (
                <div key={block.id} className="space-y-1.5 rounded-lg border bg-muted/15 p-3">
                  <div className="flex items-center justify-between gap-2 text-xs">
                    <span className="font-semibold text-foreground">
                      {block.title || block.key || block.id}
                    </span>
                    {block.enabled === false ? (
                      <Badge variant="outline" className="text-[10px]">
                        {tx(zh, "已停用", "Disabled")}
                      </Badge>
                    ) : null}
                  </div>
                  <Textarea
                    rows={Math.min(10, Math.max(3, Math.ceil((editMap[block.id] ?? block.content).length / 44)))}
                    disabled={busy}
                    value={editMap[block.id] ?? block.content}
                    onChange={(e) =>
                      setEditMap((prev) => ({ ...prev, [block.id]: e.target.value }))
                    }
                    className="font-serif text-sm leading-relaxed"
                  />
                </div>
              ))}
            </div>
          ) : viewMode === "markdown" ? (
            <pre className="max-h-[32rem] overflow-auto rounded-lg border bg-muted/25 p-3.5 font-mono text-xs leading-relaxed whitespace-pre-wrap break-words select-text">
              {rawMarkdown}
            </pre>
          ) : viewMode === "original" && original ? (
            <div className="max-h-[32rem] overflow-y-auto rounded-lg border bg-muted/20 p-3.5">
              <SimpleMarkdownView text={originalText} />
            </div>
          ) : viewMode === "diff" && original ? (
            <div className="space-y-2.5">
              {blocks.map((block) => {
                const origBlock = (original.blocks ?? []).find((b) => b.id === block.id);
                const beforeText = origBlock?.content ?? "";
                if (beforeText === block.content) return null;
                return (
                  <div key={block.id} className="space-y-1">
                    <div className="text-xs font-semibold text-foreground">
                      {block.title || block.key || block.id}
                    </div>
                    <LocalDiffView beforeText={beforeText} afterText={block.content} zh={zh} />
                  </div>
                );
              })}
              {blocks.every(
                (b) => ((original.blocks ?? []).find((ob) => ob.id === b.id)?.content ?? "") === b.content,
              ) ? (
                <LocalDiffView beforeText={originalText} afterText={renderedText} zh={zh} />
              ) : null}
            </div>
          ) : (
            <div className="max-h-[36rem] space-y-3 overflow-y-auto pr-1">
              {blocks.map((block) => (
                <div
                  key={block.id}
                  className={cn(
                    "rounded-lg border px-3.5 py-3",
                    block.enabled === false ? "bg-muted/20 opacity-70" : "bg-background",
                  )}
                >
                  <div className="mb-1.5 flex items-center justify-between gap-2">
                    <span className="font-serif text-sm font-semibold text-teal-900 dark:text-teal-300">
                      {block.title || block.key || block.id}
                    </span>
                    {block.enabled === false ? (
                      <Badge variant="outline" className="text-[10px]">
                        {tx(zh, "已停用（原样随行）", "Disabled (carried as-is)")}
                      </Badge>
                    ) : null}
                  </div>
                  <SimpleMarkdownView text={block.content} className="font-serif text-[15px]" />
                </div>
              ))}
            </div>
          )}
        </div>
      ) : null}

      {/* Tab 2: Report / Provenance / Local diff vs explanation */}
      {tab === "report" ? (
        <div className="space-y-3">
          {provenanceSlot}

          {original ? (
            <div className="space-y-2 rounded-lg border bg-muted/15 p-3">
              <div className="text-xs font-semibold text-foreground">
                {tx(zh, "本地实际前后差异", "Actual local text diff")}
              </div>
              <LocalDiffView beforeText={originalText} afterText={renderedText} zh={zh} />
            </div>
          ) : null}

          {items.length > 0 ? (
            <div className="space-y-2.5">
              {items.map((item) => (
                <div key={item.id} className="space-y-2 rounded-lg border bg-background p-3 text-xs">
                  <div className="flex flex-wrap items-center gap-2">
                    <Badge variant="outline">{translateItemKind(item.kind, zh)}</Badge>
                    <span className="font-semibold text-foreground">{item.title}</span>
                    {item.targets && item.targets.length > 0 ? (
                      <span className="text-[11px] text-muted-foreground">
                        → {item.targets.join(", ")}
                      </span>
                    ) : null}
                  </div>
                  {item.reason ? (
                    <p className="whitespace-pre-wrap break-words select-text leading-relaxed text-muted-foreground">
                      {item.reason}
                    </p>
                  ) : null}
                  {item.proposal ? (
                    <p className="whitespace-pre-wrap break-words select-text leading-relaxed text-foreground">
                      {item.proposal}
                    </p>
                  ) : null}
                  <DetailMapView details={item.details} zh={zh} />
                  <EvidenceListView
                    evidence={item.evidence ?? []}
                    sources={draft.sources}
                    styles={styles}
                    zh={zh}
                  />
                </div>
              ))}
            </div>
          ) : !provenanceSlot && !original ? (
            <p className="py-3 text-center text-xs text-muted-foreground">
              {tx(zh, "本步暂无额外说明。", "No additional notes for this step.")}
            </p>
          ) : null}
        </div>
      ) : null}

      {/* Tab 3: Trial write on this candidate */}
      {tab === "trial" ? (
        <div className="space-y-3">
          <p className="text-xs leading-relaxed text-muted-foreground">
            {tx(
              zh,
              "试写仅向写作模型发送当前候选文风与所选题面，不夹带心愿、批注或诊断结论。",
              "Trial writing sends only the rendered candidate style and chosen prompt—never wishes, notes, or reviewer findings.",
            )}
          </p>

          <TaskBankPanel
            draft={draft}
            styleId={draft.sources[0]?.styleId ?? null}
            selectedTaskIds={selectedTaskIds}
            onSelectedTaskIdsChange={setSelectedTaskIds}
            busy={busy}
            zh={zh}
            title={tx(zh, "选择试写题目", "Tasks for trial write")}
            onChange={onChangeDraft}
          />

          <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border bg-muted/25 px-3 py-2.5">
            <span className="text-xs text-muted-foreground">
              {tx(
                zh,
                `预计请求：${activeTaskIds.length} 次试写（目标：当前候选稿）`,
                `Estimated: ${activeTaskIds.length} write request(s) on current candidate`,
              )}
            </span>
            <div className="flex flex-wrap items-center gap-1.5">
              <Button
                type="button"
                variant="outline"
                size="sm"
                disabled={busy || activeTaskIds.length === 0}
                className="h-8 px-2.5 text-xs"
                onClick={() =>
                  onCommand("preview", {
                    action: "write",
                    stepId: activeStep.id,
                    taskIds: activeTaskIds,
                  })
                }
              >
                <Eye className="size-3.5" />
                {tx(zh, "预览输入", "Preview")}
              </Button>
              {allowOriginalCompare && original ? (
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  disabled={busy || activeTaskIds.length === 0}
                  className="h-8 px-2.5 text-xs"
                  onClick={() =>
                    onCommand("runs", {
                      action: "write_original",
                      stepId: activeStep.id,
                      taskIds: activeTaskIds,
                    })
                  }
                >
                  {tx(zh, "同题原版对读", "Compare original")}
                </Button>
              ) : null}
              {writeSteps.length > 0 ? (
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  disabled={busy || activeTaskIds.length === 0}
                  className="h-8 px-2.5 text-xs"
                  onClick={() =>
                    onCommand("runs", {
                      action: "rewrite",
                      stepId: activeStep.id,
                      taskIds: activeTaskIds,
                    })
                  }
                >
                  <RefreshCw className="size-3.5" />
                  {tx(zh, "再写一次", "Rewrite")}
                </Button>
              ) : null}
              <Button
                type="button"
                size="sm"
                disabled={busy || activeTaskIds.length === 0}
                className="h-8 bg-[#13645c] px-3 text-xs text-white hover:bg-[#0e524b]"
                onClick={() =>
                  onCommand("runs", {
                    action: "write",
                    stepId: activeStep.id,
                    taskIds: activeTaskIds,
                  })
                }
              >
                <Play className="size-3.5" />
                {tx(zh, "开始试写", "Run trial")}
              </Button>
            </div>
          </div>

          {writesByTask.length > 0 ? (
            <div className="space-y-3">
              {writesByTask.map(([tid, bucket]) => (
                <div key={tid} className="space-y-2 rounded-lg border bg-background p-3">
                  <div className="space-y-0.5">
                    <div className="text-xs font-semibold text-foreground">
                      {bucket.taskTitle}
                    </div>
                    {bucket.taskPrompt ? (
                      <p className="text-[11px] text-muted-foreground">{bucket.taskPrompt}</p>
                    ) : null}
                  </div>
                  <div className="grid grid-cols-1 gap-2.5 md:grid-cols-2">
                    {bucket.entries.map((ws) => {
                      const isCandidate = (ws.source ?? 0) === 0;
                      const srcIdx = (ws.source ?? 1) - 1;
                      const label = isCandidate
                        ? tx(zh, "新稿试写", "Candidate draft")
                        : srcIdx >= 0 && srcIdx < draft.sources.length
                          ? sourceDisplayName(draft.sources[srcIdx], styles, srcIdx, zh)
                          : tx(zh, "原版对读", "Original style");
                      const isStale =
                        isCandidate && Boolean(ws.parentId) && ws.parentId !== activeStep.id;
                      return (
                        <div
                          key={ws.id}
                          className="space-y-1.5 rounded-lg border bg-muted/20 p-3"
                        >
                          <div className="flex flex-wrap items-center justify-between gap-1.5 text-[11px]">
                            <div className="flex flex-wrap items-center gap-1.5">
                              <Badge
                                variant={isCandidate ? "default" : "outline"}
                                className={cn(
                                  "text-[10px]",
                                  isCandidate && "bg-[#13645c] text-white",
                                )}
                              >
                                {label}
                              </Badge>
                              {isStale ? (
                                <Badge
                                  variant="outline"
                                  className="border-amber-500/40 text-[10px] text-amber-800 dark:text-amber-300"
                                >
                                  {tx(zh, "基于旧稿", "Earlier draft")}
                                </Badge>
                              ) : null}
                            </div>
                            <span className="text-muted-foreground">
                              {translateStepStatus(ws.status, zh)}
                            </span>
                          </div>
                          <div className="max-h-72 overflow-y-auto font-serif text-sm leading-relaxed whitespace-pre-wrap break-words select-text text-foreground">
                            {ws.output?.text ||
                              (ws.errorCode
                                ? `${tx(zh, "错误：", "Error: ")}${ws.errorCode}`
                                : tx(zh, "（暂无正文）", "(No text yet)"))}
                          </div>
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

      {/* Save as new style footer */}
      <div className="space-y-2 border-t pt-3">
        <div className="flex flex-col gap-2 sm:flex-row sm:items-end">
          <label className="min-w-0 flex-1 space-y-1 text-xs">
            <span className="font-medium text-muted-foreground">
              {tx(zh, "另存名称", "Save as style name")}
            </span>
            <Input
              value={saveName}
              disabled={busy}
              onChange={(e) => setSaveName(e.target.value)}
              placeholder={tx(zh, "输入新文风名称…", "Enter new style name…")}
              className="h-9 text-sm"
            />
          </label>
          <Button
            type="button"
            disabled={busy || !saveName.trim()}
            onClick={() =>
              onCommand("save-style", {
                stepId: activeStep.id,
                name: saveName.trim(),
              })
            }
            className="min-h-9 shrink-0 bg-gradient-to-r from-[#a94c27] to-[#963723] px-4 text-xs font-semibold text-white hover:from-[#8f3f1f] hover:to-[#7d2e17]"
          >
            <Save className="size-3.5" />
            {saveLabel ??
              (method === "branch"
                ? tx(zh, "另存分支", "Save branch")
                : tx(zh, "另存为新文风", "Save as new style"))}
          </Button>
        </div>
        <p className="flex items-center gap-1.5 text-[11px] text-muted-foreground">
          <BookMarked className="size-3 shrink-0" />
          {method === "branch"
            ? tx(
                zh,
                "衍炼始终单独另存分支，母本文风与助手关联不会被覆盖。",
                "Branch always saves independently; the parent style and assistant links are never overwritten.",
              )
            : tx(
                zh,
                "另存会创建独立新文风，不覆盖原稿，也不自动改变助手关联。",
                "Saving creates an independent style without overwriting originals or assistant links.",
              )}
        </p>
      </div>
    </div>
  );
}
