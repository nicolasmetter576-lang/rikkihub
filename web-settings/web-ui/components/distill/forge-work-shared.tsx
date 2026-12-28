import * as React from "react";
import {
  AlertTriangle,
  Check,
  Copy,
  Eye,
  FileSearch,
  History,
  Play,
  Sparkles,
} from "lucide-react";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { copyTextToClipboard } from "~/lib/clipboard";
import { cn } from "~/lib/utils";
import type { DistillBlock, DistillStyleSummary } from "@overlay/lib/distill-types";
import type { DistillTrialTask } from "@overlay/lib/distill-trial";
import type {
  ForgeChoice,
  ForgeCommand,
  ForgeDraft,
  ForgeEvidence,
  ForgeItem,
  ForgePatch,
  ForgeSource,
  ForgeSpan,
  ForgeStep,
  ForgeStyle,
} from "@overlay/lib/distill-session";

export type ForgeMethodId =
  | "extract"
  | "blend"
  | "condense"
  | "generalize"
  | "heart"
  | "branch"
  | "feedback"
  | "compare"
  | "temper";

export interface ForgeMethodMeta {
  id: ForgeMethodId;
  nameZh: string;
  nameEn: string;
  taglineZh: string;
  taglineEn: string;
  subtitleZh: string;
  subtitleEn: string;
}

export const FORGE_METHOD_META: Record<ForgeMethodId, ForgeMethodMeta> = {
  extract: {
    id: "extract",
    nameZh: "提炼",
    nameEn: "Extract",
    taglineZh: "读正文取写法",
    taglineEn: "Extract craft from prose",
    subtitleZh: "核对原句依据，或进入完整选材提炼流程",
    subtitleEn: "Verify original quotes or open the full extraction workspace",
  },
  blend: {
    id: "blend",
    nameZh: "合炼",
    nameEn: "Blend",
    taglineZh: "融入新写法",
    taglineEn: "Blend new craft into a primary style",
    subtitleZh: "以主稿为底融入多份材料，仅在重大分歧处由你拍板",
    subtitleEn: "Merge additional sources into a primary draft, pausing only for major conflicts",
  },
  condense: {
    id: "condense",
    nameZh: "精炼",
    nameEn: "Condense",
    taglineZh: "删繁与排版",
    taglineEn: "Trim redundancy & refine layout",
    subtitleZh: "识别重复与冗余，按组取舍并本地重算成稿",
    subtitleEn: "Review suggested cuts by group, keep unique examples, and recompute locally",
  },
  generalize: {
    id: "generalize",
    nameZh: "化炼",
    nameEn: "Generalize",
    taglineZh: "换背景留笔法",
    taglineEn: "Lift craft beyond a specific setting",
    subtitleZh: "识别题材与背景依赖，在原句保留与抽象笔法间逐项取舍",
    subtitleEn: "Separate portable craft from setting-specific anchors and verify across new scenes",
  },
  heart: {
    id: "heart",
    nameZh: "心炼",
    nameEn: "Heart",
    taglineZh: "从感觉创造文风",
    taglineEn: "Create a style from a feeling",
    subtitleZh: "从一句感受起步，多轮试读并跨轮挑选动人片段",
    subtitleEn: "Start from an impression, explore rounds, and pick favorite excerpts across rounds",
  },
  branch: {
    id: "branch",
    nameZh: "衍炼",
    nameEn: "Branch",
    taglineZh: "创造文风分支",
    taglineEn: "Create a style branch",
    subtitleZh: "守住核心血缘，沿指定方向衍生独立分支，母本永不覆盖",
    subtitleEn: "Keep core traits while branching in a new direction; the parent style stays untouched",
  },
  feedback: {
    id: "feedback",
    nameZh: "逆炼",
    nameEn: "Feedback",
    taglineZh: "按批注修改",
    taglineEn: "Refine from prose annotations",
    subtitleZh: "批注试写或外部正文以调校文风，或从正文反推写作题目",
    subtitleEn: "Annotate prose to calibrate craft, or derive a reusable writing prompt from text",
  },
  compare: {
    id: "compare",
    nameZh: "对炼",
    nameEn: "Compare",
    taglineZh: "比较多份文风",
    taglineEn: "Compare multiple styles",
    subtitleZh: "按维度对照多份文风，同题实证并将选中笔法转交合炼",
    subtitleEn: "Compare styles across dimensions, run controlled same-task trials, and send craft to Blend",
  },
  temper: {
    id: "temper",
    nameZh: "淬炼",
    nameEn: "Temper",
    taglineZh: "多题检验",
    taglineEn: "Stress-test & diagnose",
    subtitleZh: "多题试写查出反复偏离，经你批准后再修订并按需复测",
    subtitleEn: "Test across prompts, inspect evidence, approve specific revisions, and retest on demand",
  },
};

export function tx(zh: boolean, zhText: string, enText: string): string {
  return zh ? zhText : enText;
}

export function getMethodMeta(method: string): ForgeMethodMeta {
  if (method in FORGE_METHOD_META) {
    return FORGE_METHOD_META[method as ForgeMethodId];
  }
  return {
    id: "heart",
    nameZh: method,
    nameEn: method,
    taglineZh: "",
    taglineEn: "",
    subtitleZh: "",
    subtitleEn: "",
  };
}

// ---- Translation helpers for report kinds, detail keys, step statuses & warnings ----

const ITEM_KIND_LABELS: Record<string, [string, string]> = {
  major: ["重大分歧", "Major conflict"],
  minor: ["微小差别", "Minor nuance"],
  compatible: ["相容项", "Compatible"],
  unassigned: ["待归类", "Unassigned"],
  group: ["删并建议", "Revision group"],
  dependency: ["背景依赖", "Setting dependency"],
  dimension: ["对照维度", "Dimension"],
  finding: ["诊断发现", "Finding"],
  change: ["改动说明", "Change note"],
  evidence: ["原句依据", "Evidence"],
};

export function translateItemKind(kind: string | null | undefined, zh: boolean): string {
  const key = (kind ?? "").trim().toLowerCase();
  const pair = ITEM_KIND_LABELS[key];
  if (pair) return zh ? pair[0] : pair[1];
  return kind?.trim() || tx(zh, "条目", "Item");
}

const STEP_KIND_LABELS: Record<string, [string, string]> = {
  explore: ["试读探索", "Explore"],
  compose: ["生成文风", "Compose"],
  find_evidence: ["查找原句", "Find evidence"],
  analyze_blend: ["合炼分析", "Blend analysis"],
  extract_prose: ["正文提炼", "Prose extraction"],
  revise: ["文风修订", "Revise"],
  derive_task: ["反推出题", "Derive task"],
  compare: ["维度对照", "Compare"],
  write: ["试写", "Trial write"],
  write_original: ["原版对读", "Original write"],
  rewrite: ["再写一次", "Rewrite"],
  diagnose: ["多题诊断", "Diagnose"],
  revise_and_retest: ["批准修订与复测", "Revise & retest"],
  generate_tasks: ["生成试题", "Generate tasks"],
  edit: ["手动编辑", "Manual edit"],
  apply: ["本地重算", "Local recompute"],
  materials: ["材料快照", "Materials"],
};

export function translateStepKind(kind: string | null | undefined, zh: boolean): string {
  const key = (kind ?? "").trim().toLowerCase();
  const pair = STEP_KIND_LABELS[key];
  if (pair) return zh ? pair[0] : pair[1];
  return kind?.trim() || tx(zh, "步骤", "Step");
}

const STEP_STATUS_LABELS: Record<string, [string, string]> = {
  queued: ["排队中", "Queued"],
  running: ["运行中", "Running"],
  done: ["已完成", "Done"],
  partial: ["部分完成", "Partial"],
  failed: ["失败", "Failed"],
  stopped: ["已停止", "Stopped"],
  unconfirmed: ["待核实", "Unconfirmed"],
};

export function translateStepStatus(status: string | null | undefined, zh: boolean): string {
  const key = (status ?? "").trim().toLowerCase();
  const pair = STEP_STATUS_LABELS[key];
  if (pair) return zh ? pair[0] : pair[1];
  return status?.trim() || "";
}

const DETAIL_KEY_LABELS: Record<string, [string, string]> = {
  question: ["待决问题", "Question"],
  impact: ["影响范围", "Impact"],
  severity: ["严重度", "Severity"],
  category: ["分类", "Category"],
  decision: ["当前方案", "Decision"],
  decisionrefs: ["关联决策", "Decision refs"],
  decision_refs: ["关联决策", "Decision refs"],
  autochoice: ["模型暂选", "Model default"],
  auto_choice: ["模型暂选", "Model default"],
  status: ["状态", "Status"],
  violation: ["待审阅提示", "Review warning"],
  before: ["修改前", "Before"],
  after: ["修改后", "After"],
  diff: ["差异", "Diff"],
  kept: ["保留", "Kept"],
  absorbed: ["吸收", "Absorbed"],
  skipped: ["未采用", "Skipped"],
  tweaked: ["微调", "Tweaked"],
  pending: ["未完成", "Pending"],
  common: ["共性", "Common"],
  differences: ["差异", "Differences"],
  conflicts: ["互斥点", "Conflicts"],
  unique: ["独有特征", "Unique traits"],
  missing: ["未涉及", "Not covered"],
  object: ["依赖对象", "Dependency"],
  dependency: ["依赖对象", "Dependency"],
  dependencytype: ["依赖类型", "Dependency type"],
  dependency_type: ["依赖类型", "Dependency type"],
  mechanism: ["作用方式", "How it works"],
  how: ["作用方式", "How it works"],
  lost: ["失去的辨识特征", "Lost distinctiveness"],
  lostfeature: ["失去的辨识特征", "Lost distinctiveness"],
  lost_feature: ["失去的辨识特征", "Lost distinctiveness"],
  distinctiveness: ["辨识度说明", "Distinctiveness"],
  original: ["原句", "Original"],
  abstracted: ["抽象后写法", "Generalized"],
  applicable: ["适用场合", "Applicable scenes"],
  destination: ["保留去向", "Kept at"],
  duplicateof: ["重复来源", "Duplicate of"],
  duplicate_of: ["重复来源", "Duplicate of"],
  coverage: ["出现覆盖", "Coverage"],
  completed: ["已完成题数", "Completed tasks"],
  interrupted: ["中断题数", "Interrupted tasks"],
  occurrences: ["出现次数", "Occurrences"],
  occurrence: ["出现次数", "Occurrence"],
  observation: ["观察项", "Observation"],
  cause: ["可能原因", "Likely cause"],
  requirement: ["对应要求", "Requirement"],
  rule: ["原要求", "Original rule"],
  lockconflict: ["锁冲突说明", "Lock conflict"],
  lock_conflict: ["锁冲突说明", "Lock conflict"],
  retested: ["复测结果", "Retest status"],
  resolved: ["问题变化", "Resolution"],
  direction: ["变化方向", "Direction"],
  semantic: ["语义保留", "Semantic keep"],
  literal: ["字面锁定", "Literal lock"],
  source: ["来源", "Source"],
  block: ["目标块", "Block"],
  blockid: ["块 ID", "Block ID"],
  block_id: ["块 ID", "Block ID"],
  scope: ["范围", "Scope"],
  range: ["可查范围", "Verifiable range"],
  note: ["备注", "Note"],
  summary: ["摘要", "Summary"],
  reason: ["理由", "Reason"],
  primary: ["主稿立场", "Primary side"],
  secondary: ["新增材料立场", "Incoming side"],
  allsourcescovered: ["全部来源均覆盖", "All sources covered"],
  coveredsources: ["已覆盖来源", "Covered sources"],
  missingsources: ["缺失来源", "Missing sources"],
  notcoveredsources: ["未涉及来源", "Uncovered sources"],
  partialcoverage: ["部分覆盖", "Partial coverage"],
  unverifiedcommon: ["待核实共性", "Unverified commonality"],
  totalsources: ["来源总数", "Total sources"],
  verifiedsources: ["已核实来源", "Verified sources"],
  completedtasks: ["已完成题数", "Completed tasks"],
  interruptedtasks: ["中断题数", "Interrupted tasks"],
  interruptedtaskids: ["中断题目", "Interrupted task IDs"],
  matchedtasks: ["命中题数", "Matched tasks"],
  matchedtaskids: ["命中题目", "Matched task IDs"],
  citedtaskids: ["引用题目", "Cited task IDs"],
  retesttaskids: ["复测题目", "Retest task IDs"],
  untestedtaskids: ["未测题目", "Untested task IDs"],
  observationlevel: ["观察级别", "Observation level"],
  observationonly: ["仅观察项", "Observation only"],
  provisionalchoice: ["模型暂选", "Provisional choice"],
  originalseverity: ["原始严重度", "Original severity"],
  escalated: ["已升级为人工裁决", "Escalated to manual decision"],
  haslockedtarget: ["含锁定目标", "Has locked target"],
  lockviolations: ["锁冲突项", "Lock violations"],
  violatedrefs: ["偏离决策引用", "Violated decision refs"],
  invalidrefs: ["无效引用", "Invalid refs"],
  reasonmissing: ["缺少说明", "Reason missing"],
  unassignedtarget: ["待归类目标", "Unassigned target"],
  targettitle: ["目标块标题", "Target block"],
  proposedtext: ["建议文本", "Proposed text"],
  samplekind: ["小样性质", "Sample kind"],
  verified: ["已核实", "Verified"],
  unverified: ["待核实", "Unverified"],
  origin: ["出处", "Origin"],
  linked: ["已关联", "Linked"],
  locked: ["已锁定", "Locked"],
  changed: ["已改动", "Changed"],
  issues: ["问题数", "Issues"],
  pieceid: ["片段 ID", "Piece ID"],
  stepid: ["步骤 ID", "Step ID"],
  part: ["片段号", "Part"],
  ref: ["引用号", "Ref"],
};

export function translateDetailKey(rawKey: string, zh: boolean): string {
  const normalized = rawKey.trim().toLowerCase();
  const pair = DETAIL_KEY_LABELS[normalized];
  if (pair) return zh ? pair[0] : pair[1];
  const spaced = rawKey.replace(/[_-]+/g, " ").replace(/([a-z])([A-Z])/g, "$1 $2");
  return spaced.charAt(0).toUpperCase() + spaced.slice(1);
}

const WARNING_LABELS: Record<string, [string, string]> = {
  partial_parse: ["返回仅部分解析，已保留可用内容。", "Output was partially parsed; usable parts were kept."],
  unverified_evidence: ["部分原句未能精确定位，已标为待核实。", "Some quotes could not be uniquely anchored and are marked unverified."],
  lock_preserved: ["部分建议与锁定文字冲突，已优先保留锁定内容。", "Some suggestions conflicted with locked text; locks were preserved."],
  lock_conflict: ["部分建议与锁定文字冲突，已优先保留锁定内容。", "Some suggestions conflicted with locked text; locks were preserved."],
  lock_violated: ["模型返回触发锁定冲突，已还原锁定内容。", "Output conflicted with a lock; locked text was restored."],
  block_lock_violation: ["整块锁定项被尝试修改，已保留原块。", "A locked block was targeted; the original block was preserved."],
  locked_part: ["该片段已锁定，未作改动。", "This part is locked and was left unchanged."],
  lock_missing: ["部分锁定标记未在回包中保留，已由本地还原。", "Some lock markers were omitted by the model and restored locally."],
  decision_violation: ["部分块与已选决策存在偏差，请审阅后按需重做。", "Some blocks deviated from your chosen decisions; please review."],
  decision_violated: ["部分块与已选决策存在偏差，请审阅后按需重做。", "Some blocks deviated from your chosen decisions; please review."],
  unapproved_decision_ref: ["模型引用了未经批准的决策，已标记待审阅。", "Model referenced an unapproved decision; marked for review."],
  missing_explanation: ["部分改动缺少模型说明，已显示本地真实差异。", "Some change notes were omitted; actual local diff is shown."],
  unmapped_rewrite: ["存在整块重排，无法分段映射；可整块恢复或手动编辑。", "Whole-block rewrite detected; restore whole block or edit manually."],
  external_prose_unknown: ["外部正文，写作条件未知。", "External prose; original writing conditions are unknown."],
  unconfirmed_result: ["结果待核实，未自动进入后续步骤。", "Result is unconfirmed and did not auto-advance."],
  source_missing: ["部分原件缺失或已变更，请重新选择后再查证。", "Some original source files are missing or changed; re-select to verify."],
  stale_analysis: ["来源或锁已变化，当前分析可能过期。", "Sources or locks changed; current analysis may be stale."],
  truncated_json_recovered: ["返回 JSON 存在截断，已尽力恢复可读部分。", "Truncated JSON output; readable entries were recovered."],
  truncated_links_recovered: ["灵感关联存在截断，已恢复可读项。", "Truncated provenance links; readable links were recovered."],
  unparseable_json: ["返回未能解析为结构化报告，可查看原始文本。", "Output could not be parsed as structured JSON; inspect raw text."],
  unparseable_output: ["返回格式无法完全解析，已保留原文供阅读编辑。", "Output format could not be fully parsed; raw text preserved."],
  empty_output: ["模型未返回有效文本。", "Model returned empty output."],
  forge_parse_empty: ["未解析到有效条目。", "No valid items could be parsed."],
  no_changes: ["本轮未产生实际改动。", "No effective changes were produced."],
  no_matched_blocks: ["未能匹配到目标文风块。", "No target style blocks were matched."],
  has_unassigned_segments: ["存在未归入现有模板块的内容，已列为待归类项。", "Some content did not fit existing blocks and is listed as unassigned."],
  dimension_missing_sources: ["部分维度未覆盖全部来源，已标注缺失来源。", "Some dimensions did not cover all sources; gaps are marked."],
  overlapping_patch_skipped: ["检测到重叠补丁，已跳过冲突项以防错位。", "Overlapping patch skipped to avoid offset corruption."],
  overlapping_patches_merged: ["相邻或重叠的修改组已合并处理。", "Overlapping revision patches were merged."],
  keep_conflict: ["变化方向与保留要求存在冲突，请检查受影响项。", "Variation direction conflicted with a keep requirement."],
  forced_free_mode: ["未提供指定底稿，已按自由创作模式出题。", "No base draft provided; task defaulted to free-writing mode."],
  implicit_delete_rejected: ["已阻止未经明确标记的隐式删除。", "Implicit deletion without explicit delete marker was blocked."],
  implicit_block_delete_rejected: ["已阻止未经确认的整块清空。", "Unconfirmed whole-block deletion was blocked."],
  unauthorized_part: ["模型试图改动未授权范围，已忽略。", "Model attempted to alter an unauthorized part; ignored."],
};

export function translateWarning(code: string, zh: boolean): string {
  const trimmed = code.trim();
  const colonIdx = trimmed.indexOf(":");
  const baseKey = (colonIdx >= 0 ? trimmed.slice(0, colonIdx) : trimmed).toLowerCase();
  const suffix = colonIdx >= 0 ? trimmed.slice(colonIdx + 1).trim() : "";
  const pair = WARNING_LABELS[baseKey];
  if (pair) {
    const label = zh ? pair[0] : pair[1];
    return suffix ? `${label} (${suffix})` : label;
  }
  return code;
}

const CHOICE_LABELS: Record<string, [string, string]> = {
  keep_primary: ["沿用主稿", "Keep primary"],
  adopt: ["采纳新增", "Adopt incoming"],
  custom: ["自己写取舍", "Custom rule"],
  skip: ["跳过受影响块", "Skip affected block"],
  like: ["喜欢", "Like"],
  discard: ["舍弃", "Discard"],
};

export function translateChoiceValue(choice: string | null | undefined, zh: boolean): string {
  const key = (choice ?? "").trim().toLowerCase();
  const pair = CHOICE_LABELS[key];
  if (pair) return zh ? pair[0] : pair[1];
  return choice ?? "";
}

// ---- Safe data constructors & normalization ----

export function makeForgeSource(input: {
  kind: "style" | "prose" | "prompt" | "text";
  styleId?: string;
  revision?: number;
  versionId?: string | null;
  candidateId?: string | null;
  blockIds?: string[] | null;
  name?: string;
  text?: string;
  materialId?: string | null;
  jobId?: string | null;
  ranges?: ForgeSpan[];
  stepId?: string | null;
}): ForgeSource {
  const source: ForgeSource = {
    styleId: input.styleId ?? "",
    revision: input.revision ?? 0,
    kind: input.kind,
    name: input.name ?? "",
    text: input.text ?? "",
    ranges: input.ranges ?? [],
  };
  if (input.versionId) source.versionId = input.versionId;
  if (input.candidateId) source.candidateId = input.candidateId;
  if (input.blockIds !== undefined && input.blockIds !== null) {
    source.blockIds = input.blockIds;
  }
  if (input.materialId) source.materialId = input.materialId;
  if (input.jobId) source.jobId = input.jobId;
  if (input.stepId) source.stepId = input.stepId;
  return source;
}

export function makeForgeSpan(input: {
  blockId: string;
  start: number;
  end: number;
  quote: string;
  kind: "lock" | "delete" | "keep" | "comment";
  comment?: string;
}): ForgeSpan {
  return {
    blockId: input.blockId,
    start: input.start,
    end: input.end,
    quote: input.quote,
    kind: input.kind,
    comment: input.comment ?? "",
  };
}

export function makeForgeChoice(input: {
  id: string;
  choice: string;
  comment?: string;
  stepId?: string | null;
}): ForgeChoice {
  const out: ForgeChoice = {
    id: input.id,
    choice: input.choice,
    comment: input.comment ?? "",
  };
  if (input.stepId) out.stepId = input.stepId;
  return out;
}

export function sourceDisplayName(
  source: ForgeSource,
  styles: readonly DistillStyleSummary[],
  index: number,
  zh: boolean,
): string {
  const explicit = source.name?.trim();
  if (explicit) return explicit;
  const styleId = source.styleId?.trim();
  if (styleId) {
    const matched = styles.find((item) => item.id === styleId);
    if (matched?.name?.trim()) return matched.name.trim();
  }
  const kind = source.kind ?? "style";
  if (kind === "prose") return tx(zh, `外部正文 ${index + 1}`, `External prose ${index + 1}`);
  if (kind === "prompt") return tx(zh, `提示词片段 ${index + 1}`, `Prompt excerpt ${index + 1}`);
  if (kind === "text") return tx(zh, `粘贴文本 ${index + 1}`, `Pasted text ${index + 1}`);
  return tx(zh, `文风 ${index + 1}`, `Style ${index + 1}`);
}

export function styleBlocksToText(style: ForgeStyle | null | undefined): string {
  if (!style) return "";
  if (style.rendered?.trim()) return style.rendered;
  const blocks = style.blocks ?? [];
  return blocks
    .filter((block) => block.enabled !== false && block.content.trim().length > 0)
    .map((block) => {
      const title = block.title?.trim();
      return title ? `## ${title}\n${block.content.trim()}` : block.content.trim();
    })
    .join("\n\n");
}

export function styleBlocksToRawMarkdown(blocks: readonly DistillBlock[]): string {
  return blocks
    .filter((block) => block.enabled !== false)
    .map((block) => {
      const title = block.title?.trim();
      return title ? `## ${title}\n\n${block.content}` : block.content;
    })
    .join("\n\n");
}

// ---- UTF-16 boundary snapping ----

export function snapUtf16Offset(text: string, offset: number, expandForward: boolean): number {
  const clamped = Math.max(0, Math.min(text.length, offset));
  if (clamped <= 0 || clamped >= text.length) return clamped;
  const code = text.charCodeAt(clamped);
  const prev = text.charCodeAt(clamped - 1);
  // Surrogate pair boundary check: high surrogate 0xD800..0xDBFF, low surrogate 0xDC00..0xDFFF
  if (prev >= 0xd800 && prev <= 0xdbff && code >= 0xdc00 && code <= 0xdfff) {
    return expandForward ? clamped + 1 : clamped - 1;
  }
  return clamped;
}

export function countVisibleChars(text: string): number {
  if (!text) return 0;
  const stripped = text
    // Fenced code markers
    .replace(/```[^\n]*/g, "")
    // Links & images: keep label
    .replace(/!?\[([^\]]*)\]\([^)]*\)/g, "$1")
    // Heading / quote / list markers at line start
    .replace(/^[ \t]*(?:#{1,6}[ \t]+|>[ \t]?|[-*+][ \t]+|\d+\.[ \t]+)/gm, "")
    // Horizontal rules
    .replace(/^[ \t]*(?:[-*_][ \t]*){3,}$/gm, "")
    // Emphasis / strikethrough / inline code markers
    .replace(/\*\*|__|~~|`/g, "")
    .replace(/(^|[\s(])[*_](?=\S)|(?<=\S)[*_](?=[\s).,!?;:]|$)/g, "$1")
    // All whitespace
    .replace(/\s+/g, "");
  return Array.from(stripped).length;
}

export function countStyleVisibleChars(blocks: readonly DistillBlock[]): number {
  return blocks
    .filter((block) => block.enabled !== false)
    .reduce((sum, block) => sum + countVisibleChars(block.content), 0);
}

// ---- Local patch preview engine (non-overlapping reverse-offset apply on base text) ----

export interface LocalPatchPreviewResult {
  blocks: DistillBlock[];
  unmappedBlockIds: Set<string>;
  overlappingItemIds: Set<string>;
}

export function previewPatchesOnStyle(
  original: ForgeStyle | null | undefined,
  items: readonly ForgeItem[],
  selectedItemIds: ReadonlySet<string>,
): LocalPatchPreviewResult {
  const baseBlocks = original?.blocks ?? [];
  const unmappedBlockIds = new Set<string>();
  const overlappingItemIds = new Set<string>();

  if (baseBlocks.length === 0) {
    return { blocks: [], unmappedBlockIds, overlappingItemIds };
  }

  const patchesByBlock = new Map<string, Array<{ itemId: string; patch: ForgePatch }>>();

  for (const item of items) {
    if (!selectedItemIds.has(item.id)) continue;
    const patches = item.patches ?? [];
    if (patches.length === 0) {
      for (const target of item.targets ?? []) {
        unmappedBlockIds.add(target);
      }
      continue;
    }
    for (const patch of patches) {
      const list = patchesByBlock.get(patch.blockId) ?? [];
      list.push({ itemId: item.id, patch });
      patchesByBlock.set(patch.blockId, list);
    }
  }

  const nextBlocks = baseBlocks.map((block) => {
    const entries = patchesByBlock.get(block.id);
    if (!entries || entries.length === 0) return block;

    const valid: Array<{ itemId: string; start: number; end: number; after: string }> = [];
    for (const { itemId, patch } of entries) {
      let start = patch.start;
      let end = patch.end;
      if (start < 0 || end < start || end > block.content.length) {
        if (patch.before) {
          const idx = block.content.indexOf(patch.before);
          if (idx >= 0) {
            start = idx;
            end = idx + patch.before.length;
          } else {
            unmappedBlockIds.add(block.id);
            continue;
          }
        } else {
          unmappedBlockIds.add(block.id);
          continue;
        }
      }
      valid.push({ itemId, start, end, after: patch.after });
    }

    // Sort ascending to detect overlaps, then apply in descending offset order.
    valid.sort((a, b) => a.start - b.start || a.end - b.end);
    const nonOverlapping: typeof valid = [];
    for (const cur of valid) {
      const prev = nonOverlapping[nonOverlapping.length - 1];
      if (prev && cur.start < prev.end) {
        overlappingItemIds.add(cur.itemId);
        overlappingItemIds.add(prev.itemId);
        continue;
      }
      nonOverlapping.push(cur);
    }

    let content = block.content;
    for (let i = nonOverlapping.length - 1; i >= 0; i -= 1) {
      const p = nonOverlapping[i];
      content = content.slice(0, p.start) + p.after + content.slice(p.end);
    }
    return { ...block, content };
  });

  return { blocks: nextBlocks, unmappedBlockIds, overlappingItemIds };
}

// ---- Simple line diff for local comparison ----

export interface DiffLine {
  kind: "same" | "removed" | "added";
  text: string;
}

export function computeSimpleLineDiff(beforeText: string, afterText: string): DiffLine[] {
  const a = beforeText.split("\n");
  const b = afterText.split("\n");
  if (beforeText === afterText) {
    return a.map((text) => ({ kind: "same", text }));
  }

  let prefix = 0;
  const minLen = Math.min(a.length, b.length);
  while (prefix < minLen && a[prefix] === b[prefix]) {
    prefix += 1;
  }

  let suffix = 0;
  while (
    suffix < a.length - prefix &&
    suffix < b.length - prefix &&
    a[a.length - 1 - suffix] === b[b.length - 1 - suffix]
  ) {
    suffix += 1;
  }

  const out: DiffLine[] = [];
  for (let i = 0; i < prefix; i += 1) {
    out.push({ kind: "same", text: a[i] });
  }

  const midA = a.slice(prefix, a.length - suffix);
  const midB = b.slice(prefix, b.length - suffix);

  if (midA.length * midB.length > 40_000) {
    for (const text of midA) out.push({ kind: "removed", text });
    for (const text of midB) out.push({ kind: "added", text });
  } else {
    const m = midA.length;
    const n = midB.length;
    const cols = n + 1;
    const dp = new Int32Array((m + 1) * cols);
    for (let i = m - 1; i >= 0; i -= 1) {
      for (let j = n - 1; j >= 0; j -= 1) {
        dp[i * cols + j] =
          midA[i] === midB[j]
            ? dp[(i + 1) * cols + (j + 1)] + 1
            : Math.max(dp[(i + 1) * cols + j], dp[i * cols + (j + 1)]);
      }
    }
    let i = 0;
    let j = 0;
    while (i < m && j < n) {
      if (midA[i] === midB[j]) {
        out.push({ kind: "same", text: midA[i] });
        i += 1;
        j += 1;
      } else if (dp[(i + 1) * cols + j] >= dp[i * cols + (j + 1)]) {
        out.push({ kind: "removed", text: midA[i] });
        i += 1;
      } else {
        out.push({ kind: "added", text: midB[j] });
        j += 1;
      }
    }
    while (i < m) {
      out.push({ kind: "removed", text: midA[i] });
      i += 1;
    }
    while (j < n) {
      out.push({ kind: "added", text: midB[j] });
      j += 1;
    }
  }

  for (let i = a.length - suffix; i < a.length; i += 1) {
    out.push({ kind: "same", text: a[i] });
  }
  return out;
}

// ---- Step lookup helpers ----

export function isStepTerminalSuccess(step: ForgeStep): boolean {
  return step.status === "done" || step.status === "partial";
}

export function findLatestStep(
  steps: readonly ForgeStep[],
  predicate: (step: ForgeStep) => boolean,
): ForgeStep | null {
  for (let i = steps.length - 1; i >= 0; i -= 1) {
    if (predicate(steps[i])) return steps[i];
  }
  return null;
}

export function findActiveResultStep(
  steps: readonly ForgeStep[],
  draft: ForgeDraft,
  selectedStepId?: string | null,
): ForgeStep | null {
  if (selectedStepId) {
    const picked = steps.find((s) => s.id === selectedStepId && Boolean(s.output?.style));
    if (picked) return picked;
  }
  if (draft.resultId) {
    const byDraft = steps.find((s) => s.id === draft.resultId && Boolean(s.output?.style));
    if (byDraft) return byDraft;
  }
  return findLatestStep(steps, (s) => Boolean(s.output?.style));
}

export function findActiveAnalysisStep(
  steps: readonly ForgeStep[],
  draft: ForgeDraft,
  kinds: readonly string[],
  selectedStepId?: string | null,
): ForgeStep | null {
  if (selectedStepId) {
    const picked = steps.find((s) => s.id === selectedStepId && kinds.includes(s.kind));
    if (picked) return picked;
  }
  if (draft.analysisId) {
    const byDraft = steps.find((s) => s.id === draft.analysisId && kinds.includes(s.kind));
    if (byDraft) return byDraft;
  }
  return findLatestStep(steps, (s) => kinds.includes(s.kind) && Boolean(s.output));
}

export function getEffectiveTasks(
  draft: ForgeDraft,
  selectedIds?: ReadonlySet<string> | null,
): DistillTrialTask[] {
  const list = draft.tasks ?? [];
  if (!selectedIds || selectedIds.size === 0) return list;
  return list.filter((task) => selectedIds.has(task.id));
}

// ---- Shared visual building blocks ----

export function MethodBanner({
  method,
  zh,
  badge,
  title,
  subtitle,
  actions,
}: {
  method: string;
  zh: boolean;
  badge?: string;
  title?: string;
  subtitle?: string;
  actions?: React.ReactNode;
}) {
  const meta = getMethodMeta(method);
  const methodLabel = zh ? meta.nameZh : meta.nameEn;
  const heading = title ?? (zh ? meta.taglineZh : meta.taglineEn);
  const desc = subtitle ?? (zh ? meta.subtitleZh : meta.subtitleEn);

  return (
    <div className="relative overflow-hidden rounded-xl border border-teal-800/15 bg-gradient-to-br from-teal-950/[0.06] via-card to-amber-900/[0.04] px-4 py-3.5 dark:border-teal-300/15 dark:from-teal-900/25 dark:via-card dark:to-amber-950/20">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="min-w-0 flex-1 space-y-1">
          <div className="flex flex-wrap items-center gap-2 text-xs font-semibold tracking-wider text-teal-800 dark:text-teal-300">
            <span>{methodLabel}</span>
            {badge ? (
              <>
                <span className="opacity-40">/</span>
                <span className="font-medium text-amber-800 dark:text-amber-300">{badge}</span>
              </>
            ) : null}
          </div>
          <h2 className="font-serif text-lg font-semibold leading-snug tracking-wide text-foreground sm:text-xl">
            {heading}
          </h2>
          {desc ? (
            <p className="text-xs leading-relaxed text-muted-foreground sm:text-[13px]">{desc}</p>
          ) : null}
        </div>
        {actions ? <div className="flex shrink-0 flex-wrap items-center gap-2">{actions}</div> : null}
      </div>
    </div>
  );
}

export function ActionBar({
  zh,
  busy,
  estimateLabel,
  targetSummary,
  warning,
  primaryLabel,
  primaryVariant = "teal",
  primaryDisabled = false,
  onPrimary,
  onPreview,
  previewDisabled = false,
  leftSlot,
  extraActions,
}: {
  zh: boolean;
  busy: boolean;
  estimateLabel?: string;
  targetSummary?: string;
  warning?: string | null;
  primaryLabel: string;
  primaryVariant?: "teal" | "ember";
  primaryDisabled?: boolean;
  onPrimary: () => void;
  onPreview?: () => void;
  previewDisabled?: boolean;
  leftSlot?: React.ReactNode;
  extraActions?: React.ReactNode;
}) {
  return (
    <div className="space-y-2 rounded-xl border bg-card/80 px-3.5 py-3">
      {warning ? (
        <div
          role="alert"
          className="flex items-start gap-2 rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-900 dark:text-amber-200"
        >
          <AlertTriangle className="mt-0.5 size-3.5 shrink-0" />
          <span className="leading-relaxed">{warning}</span>
        </div>
      ) : null}
      {(estimateLabel || targetSummary) ? (
        <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-muted-foreground">
          {estimateLabel ? (
            <span className="inline-flex items-center gap-1 font-medium text-foreground/90">
              <Sparkles className="size-3.5 text-teal-700 dark:text-teal-300" />
              {estimateLabel}
            </span>
          ) : null}
          {targetSummary ? <span className="break-words">{targetSummary}</span> : null}
        </div>
      ) : null}
      <div className="flex flex-wrap items-center justify-between gap-2 pt-0.5">
        <div className="flex min-w-0 flex-wrap items-center gap-2">{leftSlot}</div>
        <div className="flex flex-wrap items-center gap-2">
          {extraActions}
          {onPreview ? (
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={busy || previewDisabled}
              onClick={onPreview}
              className="min-h-9"
            >
              <Eye className="size-3.5" />
              {tx(zh, "预览输入", "Preview inputs")}
            </Button>
          ) : null}
          <Button
            type="button"
            size="sm"
            disabled={busy || primaryDisabled}
            onClick={onPrimary}
            className={cn(
              "min-h-9 px-4 font-semibold text-white shadow-xs",
              primaryVariant === "ember"
                ? "bg-gradient-to-r from-[#a94c27] to-[#963723] hover:from-[#8f3f1f] hover:to-[#7d2e17]"
                : "bg-[#13645c] hover:bg-[#0d5049]",
            )}
          >
            <Play className="size-3.5" />
            {primaryLabel}
          </Button>
        </div>
      </div>
    </div>
  );
}

export function StepRoundBar({
  zh,
  label,
  steps,
  activeStepId,
  onSelect,
}: {
  zh: boolean;
  label: string;
  steps: readonly ForgeStep[];
  activeStepId: string | null;
  onSelect: (stepId: string) => void;
}) {
  if (steps.length <= 1) return null;
  return (
    <div className="flex flex-wrap items-center gap-1.5 rounded-lg border bg-muted/30 px-3 py-2">
      <span className="mr-1 inline-flex items-center gap-1 text-xs font-medium text-muted-foreground">
        <History className="size-3.5" />
        {label}
      </span>
      {steps.map((step, index) => {
        const selected = step.id === activeStepId;
        const statusText = translateStepStatus(step.status, zh);
        return (
          <Button
            key={step.id}
            type="button"
            size="sm"
            variant={selected ? "default" : "outline"}
            onClick={() => onSelect(step.id)}
            className={cn(
              "h-7 px-2.5 text-xs",
              selected && "bg-[#13645c] text-white hover:bg-[#0e524b]",
            )}
          >
            <span>
              {tx(zh, `第 ${index + 1} 轮`, `Round ${index + 1}`)}
              {step.kind ? ` · ${translateStepKind(step.kind, zh)}` : ""}
            </span>
            {step.status && step.status !== "done" ? (
              <span className="ml-1 opacity-80">({statusText})</span>
            ) : null}
          </Button>
        );
      })}
    </div>
  );
}

export function DetailMapView({
  details,
  zh,
  omitKeys,
}: {
  details: Record<string, string> | null | undefined;
  zh: boolean;
  omitKeys?: ReadonlySet<string>;
}) {
  const entries = React.useMemo(() => {
    if (!details) return [];
    return Object.entries(details).filter(([key, val]) => {
      if (!val || !val.trim()) return false;
      if (omitKeys?.has(key) || omitKeys?.has(key.toLowerCase())) return false;
      return true;
    });
  }, [details, omitKeys]);

  if (entries.length === 0) return null;

  return (
    <dl className="grid grid-cols-1 gap-2 sm:grid-cols-2">
      {entries.map(([key, val]) => (
        <div
          key={key}
          className="rounded-lg border bg-muted/25 px-3 py-2 text-xs leading-relaxed"
        >
          <dt className="font-semibold text-muted-foreground">
            {translateDetailKey(key, zh)}
          </dt>
          <dd className="mt-1 whitespace-pre-wrap break-words select-text text-foreground">
            {val}
          </dd>
        </div>
      ))}
    </dl>
  );
}

export function EvidenceListView({
  evidence,
  sources,
  styles,
  zh,
  showSampleTag = false,
  onPickQuote,
}: {
  evidence: readonly ForgeEvidence[];
  sources: readonly ForgeSource[];
  styles: readonly DistillStyleSummary[];
  zh: boolean;
  showSampleTag?: boolean;
  onPickQuote?: (ev: ForgeEvidence) => void;
}) {
  const [copiedKey, setCopiedKey] = React.useState<string | null>(null);

  if (evidence.length === 0) return null;

  return (
    <div className="space-y-2">
      {evidence.map((ev, index) => {
        const srcIdx = (ev.source ?? 1) - 1;
        const srcObj = srcIdx >= 0 && srcIdx < sources.length ? sources[srcIdx] : null;
        const srcName = srcObj
          ? sourceDisplayName(srcObj, styles, srcIdx, zh)
          : ev.source && ev.source > 0
            ? tx(zh, `来源 ${ev.source}`, `Source ${ev.source}`)
            : tx(zh, "当前稿", "Current draft");
        const unverified = (ev.start ?? -1) < 0;
        const key = `${ev.source}-${ev.blockId}-${ev.start}-${index}`;

        return (
          <div
            key={key}
            className={cn(
              "rounded-lg border px-3 py-2.5 text-xs leading-relaxed",
              unverified
                ? "border-amber-500/40 bg-amber-500/[0.06]"
                : "border-border bg-muted/20",
            )}
          >
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="flex flex-wrap items-center gap-1.5">
                <Badge variant="outline" className="text-[11px] font-medium">
                  {srcName}
                </Badge>
                {unverified ? (
                  <Badge
                    variant="outline"
                    className="border-amber-500/50 bg-amber-500/15 text-[11px] text-amber-900 dark:text-amber-200"
                  >
                    <AlertTriangle className="size-3" />
                    {tx(zh, "待核实（未精确定位）", "Unverified (not anchored)")}
                  </Badge>
                ) : (
                  <span className="text-[11px] text-teal-700 dark:text-teal-300">
                    {tx(
                      zh,
                      `已核实 [${ev.start}, ${ev.end})`,
                      `Verified [${ev.start}, ${ev.end})`,
                    )}
                  </span>
                )}
              </div>
              <div className="flex items-center gap-1">
                {ev.quote ? (
                  <Button
                    type="button"
                    variant="ghost"
                    size="sm"
                    className="h-6 px-2 text-[11px]"
                    onClick={async () => {
                      await copyTextToClipboard(ev.quote);
                      setCopiedKey(key);
                      window.setTimeout(() => setCopiedKey(null), 1500);
                    }}
                  >
                    {copiedKey === key ? (
                      <Check className="size-3 text-teal-600" />
                    ) : (
                      <Copy className="size-3" />
                    )}
                    {copiedKey === key
                      ? tx(zh, "已复制", "Copied")
                      : tx(zh, "复制原句", "Copy quote")}
                  </Button>
                ) : null}
                {onPickQuote ? (
                  <Button
                    type="button"
                    variant="ghost"
                    size="sm"
                    className="h-6 px-2 text-[11px]"
                    onClick={() => onPickQuote(ev)}
                  >
                    <FileSearch className="size-3" />
                    {tx(zh, "查看定位", "Locate")}
                  </Button>
                ) : null}
              </div>
            </div>

            {ev.quote ? (
              <blockquote className="mt-2 border-l-2 border-teal-700/50 pl-3 font-serif text-sm leading-relaxed whitespace-pre-wrap break-words select-text text-foreground dark:border-teal-400/50">
                {ev.quote}
              </blockquote>
            ) : null}

            {ev.sample ? (
              <div className="mt-2 rounded-md border border-dashed bg-background/70 px-3 py-2">
                <div className="mb-1 flex items-center gap-1.5 text-[11px] text-muted-foreground">
                  <span className="font-medium text-foreground/80">
                    {tx(zh, "示意小样", "Illustrative sample")}
                  </span>
                  {showSampleTag ? (
                    <span>
                      · {tx(zh, "仅示意，非同条件实测", "Illustrative only, not a controlled trial")}
                    </span>
                  ) : null}
                </div>
                <p className="font-serif text-sm leading-relaxed whitespace-pre-wrap break-words select-text">
                  {ev.sample}
                </p>
              </div>
            ) : null}

            {ev.finding ? (
              <p className="mt-2 whitespace-pre-wrap break-words select-text text-xs text-muted-foreground">
                {ev.finding}
              </p>
            ) : null}
          </div>
        );
      })}
    </div>
  );
}

export function WarningsBanner({
  warnings,
  zh,
}: {
  warnings: readonly string[] | null | undefined;
  zh: boolean;
}) {
  const list = warnings ?? [];
  if (list.length === 0) return null;
  return (
    <div className="space-y-1.5 rounded-lg border border-amber-500/35 bg-amber-500/[0.08] px-3 py-2.5 text-xs text-amber-900 dark:text-amber-200">
      {list.map((warn, index) => (
        <div key={`${warn}-${index}`} className="flex items-start gap-2">
          <AlertTriangle className="mt-0.5 size-3.5 shrink-0" />
          <span className="leading-relaxed break-words select-text">
            {translateWarning(warn, zh)}
          </span>
        </div>
      ))}
    </div>
  );
}

export function StepPayloadNotice({
  step,
  zh,
}: {
  step: ForgeStep | null;
  zh: boolean;
}) {
  if (!step) return null;
  if (step.status === "done" && !step.output?.partial && !(step.output?.warnings?.length)) {
    return null;
  }
  return (
    <div className="space-y-2">
      {step.status !== "done" ? (
        <div
          className={cn(
            "flex flex-wrap items-center gap-2 rounded-lg border px-3 py-2 text-xs",
            step.status === "failed" || step.status === "unconfirmed"
              ? "border-destructive/40 bg-destructive/10 text-destructive"
              : "border-amber-500/40 bg-amber-500/10 text-amber-900 dark:text-amber-200",
          )}
        >
          <Badge variant="outline" className="text-[11px]">
            {translateStepStatus(step.status, zh)}
          </Badge>
          {step.errorCode ? (
            <span className="font-mono text-[11px]">{step.errorCode}</span>
          ) : null}
          {step.output?.partial ? (
            <span>
              {tx(
                zh,
                "本步仅保留可读部分，未自动进入后续流程。",
                "Only readable partial output was kept; did not auto-advance.",
              )}
            </span>
          ) : null}
        </div>
      ) : null}
      <WarningsBanner warnings={step.output?.warnings} zh={zh} />
    </div>
  );
}

// ---- Lightweight safe Markdown renderer for previewing condensed/generated drafts ----

function renderInlineMarkdown(line: string): React.ReactNode {
  const parts: React.ReactNode[] = [];
  const regex = /(\*\*[^*]+\*\*|`[^`]+`|~~[^~]+~~)/g;
  let lastIndex = 0;
  let match: RegExpExecArray | null = regex.exec(line);
  let key = 0;
  while (match) {
    if (match.index > lastIndex) {
      parts.push(line.slice(lastIndex, match.index));
    }
    const token = match[0];
    if (token.startsWith("**") && token.endsWith("**")) {
      parts.push(
        <strong key={key++} className="font-semibold text-foreground">
          {token.slice(2, -2)}
        </strong>,
      );
    } else if (token.startsWith("`") && token.endsWith("`")) {
      parts.push(
        <code key={key++} className="rounded bg-muted px-1 py-0.5 font-mono text-[0.85em]">
          {token.slice(1, -1)}
        </code>,
      );
    } else if (token.startsWith("~~") && token.endsWith("~~")) {
      parts.push(
        <del key={key++} className="text-muted-foreground line-through">
          {token.slice(2, -2)}
        </del>,
      );
    }
    lastIndex = match.index + token.length;
    match = regex.exec(line);
  }
  if (lastIndex < line.length) {
    parts.push(line.slice(lastIndex));
  }
  return parts;
}

export function SimpleMarkdownView({
  text,
  className,
}: {
  text: string;
  className?: string;
}) {
  const lines = React.useMemo(() => text.split("\n"), [text]);
  return (
    <div className={cn("space-y-1.5 text-sm leading-relaxed select-text break-words", className)}>
      {lines.map((line, index) => {
        const trimmed = line.trim();
        if (!trimmed) {
          return <div key={index} className="h-1.5" />;
        }
        const hMatch = /^(#{1,4})\s+(.+)$/.exec(trimmed);
        if (hMatch) {
          return (
            <h4
              key={index}
              className="pt-1 font-serif text-base font-semibold text-foreground"
            >
              {renderInlineMarkdown(hMatch[2])}
            </h4>
          );
        }
        if (trimmed.startsWith("> ")) {
          return (
            <blockquote
              key={index}
              className="border-l-2 border-teal-700/50 pl-3 font-serif text-muted-foreground dark:border-teal-400/50"
            >
              {renderInlineMarkdown(trimmed.slice(2))}
            </blockquote>
          );
        }
        const ulMatch = /^[-*+]\s+(.+)$/.exec(trimmed);
        if (ulMatch) {
          return (
            <div key={index} className="flex gap-2 pl-1">
              <span className="select-none text-teal-700 dark:text-teal-300">•</span>
              <span className="min-w-0 flex-1">{renderInlineMarkdown(ulMatch[1])}</span>
            </div>
          );
        }
        const olMatch = /^(\d+)\.\s+(.+)$/.exec(trimmed);
        if (olMatch) {
          return (
            <div key={index} className="flex gap-2 pl-1">
              <span className="select-none font-medium text-teal-700 dark:text-teal-300">
                {olMatch[1]}.
              </span>
              <span className="min-w-0 flex-1">{renderInlineMarkdown(olMatch[2])}</span>
            </div>
          );
        }
        return <p key={index}>{renderInlineMarkdown(line)}</p>;
      })}
    </div>
  );
}

export function LocalDiffView({
  beforeText,
  afterText,
  zh,
}: {
  beforeText: string;
  afterText: string;
  zh: boolean;
}) {
  const lines = React.useMemo(
    () => computeSimpleLineDiff(beforeText, afterText),
    [beforeText, afterText],
  );
  const changed = lines.some((l) => l.kind !== "same");

  if (!changed) {
    return (
      <div className="rounded-lg border bg-muted/20 px-3 py-2 text-xs text-muted-foreground">
        {tx(zh, "正文与原稿相比无实质差异。", "No text difference from the original draft.")}
      </div>
    );
  }

  return (
    <div className="max-h-80 overflow-y-auto rounded-lg border bg-background font-mono text-xs leading-relaxed select-text">
      {lines.map((line, index) => (
        <div
          key={index}
          className={cn(
            "whitespace-pre-wrap break-words px-3 py-0.5",
            line.kind === "removed" &&
              "bg-rose-500/12 text-rose-900 line-through dark:bg-rose-500/20 dark:text-rose-200",
            line.kind === "added" &&
              "bg-teal-600/12 text-teal-950 dark:bg-teal-500/20 dark:text-teal-100",
            line.kind === "same" && "text-muted-foreground",
          )}
        >
          <span className="mr-2 inline-block w-3 select-none opacity-60">
            {line.kind === "removed" ? "−" : line.kind === "added" ? "+" : " "}
          </span>
          {line.text || " "}
        </div>
      ))}
    </div>
  );
}

export type OnForgeCommand = (verb: string, cmd: Partial<ForgeCommand>) => void;
