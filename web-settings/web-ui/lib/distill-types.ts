import type { DistillLiteralUpdate } from "@overlay/types/settings";

export type { DistillLiteralUpdate };

/**
 * Shared TypeScript contracts aligned verbatim with:
 * - A: `app/src/main/java/me/rerere/rikkihub/data/distill/DistillModels.kt`
 * - B: `app/src/main/java/me/rerere/rikkihub/data/distill/{DistillTemplate,DistillFormat,DistillPrompt}.kt`
 * - D1: `app/src/main/java/me/rerere/rikkihub/data/distill/DistillMergeModels.kt`
 */

export const DISTILL_BUILTIN_BLOCK_KEYS = [
  "positioning",
  "examples",
  "narration",
  "prose",
  "description",
  "dialogue",
  "format",
] as const;

export type DistillBuiltinBlockKey = (typeof DISTILL_BUILTIN_BLOCK_KEYS)[number];

export const DISTILL_BUILTIN_BRIEF_ID = "builtin_brief";
export const DISTILL_BUILTIN_DETAILED_ID = "builtin_detailed";

// ---- B: DistillTemplate.kt & DistillFormat.kt & DistillPrompt.kt ----

export type DistillTier = "brief" | "detailed" | "professional";

export const DISTILL_TEMPLATE_IDS = {
  brief: DISTILL_BUILTIN_BRIEF_ID,
  detailed: DISTILL_BUILTIN_DETAILED_ID,
  professional: "builtin_professional",
} as const;

export type DistillWritingStyle =
  | "follow_template"
  | "cohesive_guide"
  | "itemized_rules";

export type DistillHeadingStyle =
  | "none"
  | "h2"
  | "h3"
  | "bold"
  | "bracket"
  | "plain"
  | "custom";

export type DistillHeadingBodySpacing =
  | "single_newline"
  | "blank_line"
  | "inline_colon";

export type DistillParagraphSpacing =
  | "preserve"
  | "single_newline"
  | "blank_line";

export type DistillListStyle =
  | "preserve"
  | "bullet_dash"
  | "bullet_dot"
  | "numbered"
  | "plain_lines";

export type DistillBlockSeparator =
  | "blank_line"
  | "single_newline"
  | "horizontal_rule"
  | "custom";

export interface DistillBlockFormatOverride {
  writingStyle?: DistillWritingStyle | null;
  headingStyle?: DistillHeadingStyle | null;
  customHeadingTemplate?: string | null;
  showHeadingNumber?: boolean | null;
  headingBodySpacing?: DistillHeadingBodySpacing | null;
  paragraphSpacing?: DistillParagraphSpacing | null;
  listStyle?: DistillListStyle | null;
  includeInOutput?: boolean | null;
}

export interface DistillOutputFormat {
  writingStyle: DistillWritingStyle;
  headingStyle: DistillHeadingStyle;
  customHeadingTemplate: string;
  showHeadingNumber: boolean;
  headingBodySpacing: DistillHeadingBodySpacing;
  paragraphSpacing: DistillParagraphSpacing;
  listStyle: DistillListStyle;
  blockSeparator: DistillBlockSeparator;
  customBlockSeparator: string;
}

export interface DistillTemplateBlock {
  id: string;
  key?: string | null;
  title: string;
  prompt: string;
  enabled: boolean;
  tierOverride?: DistillTier | null;
  tierPrompts?: Partial<Record<DistillTier, string>>;
  formatOverride?: DistillBlockFormatOverride | null;
  mappedKey?: string | null;
}

export interface DistillTemplate {
  id: string;
  name: string;
  tier: DistillTier;
  builtIn: boolean;
  baseBuiltInId?: string | null;
  generalPrompt: string;
  blocks: DistillTemplateBlock[];
  outputFormat: DistillOutputFormat;
  revision: number;
  createdAt: number;
  updatedAt: number;
}

export interface DistillRenderedEntry {
  blockId: string;
  blockKey?: string | null;
  title: string;
  entryName: string;
  rawContent: string;
  renderedContent: string;
  enabled: boolean;
  isSample?: boolean;
  orderIndex: number;
}

export interface DistillAssistantPreview {
  entries: DistillRenderedEntry[];
  combinedText: string;
  isSample: boolean;
  blockSeparator: string;
  omittedDisabledCount?: number;
  omittedEmptyCount?: number;
}

export interface DistillBlockRunOverride {
  blockId: string;
  tierOverride?: DistillTier | null;
  promptOverride?: string | null;
  formatOverride?: DistillBlockFormatOverride | null;
}

export interface DistillPromptSlot {
  shortCode: number;
  blockId: string;
  blockKey?: string | null;
  title: string;
  effectiveTier: DistillTier;
  effectivePrompt: string;
  effectiveWritingStyle?: DistillWritingStyle;
}

export interface DistillModelPreview {
  systemPrompt: string;
  userPrompt: string;
  slots: DistillPromptSlot[];
  sourceTextStart: number;
  sourceTextLength: number;
  isSampleSource: boolean;
  isPartialExtraction: boolean;
  isSelectionScope: boolean;
  templateId: string;
  templateName: string;
  tier: DistillTier;
}

// ---- A: DistillModels.kt ----

export type DistillExtractScopeMode = "full" | "selection";
export type DistillExtractTargetMode = "full" | "partial";

export type DistillLibrarySort =
  | "recently_updated"
  | "manual_order"
  | "created_desc"
  | "name_asc";

export type DistillVersionKind =
  | "manual"
  | "finalized"
  | "before_adopt"
  | "before_restore"
  | "initial_extract"
  | "auto";

export type DistillJobStatus =
  | "queued"
  | "running"
  | "pausing"
  | "paused"
  | "stopping"
  | "stopped"
  | "completed"
  | "partial"
  | "truncated"
  | "failed"
  | "needs_verification";

export type DistillReceiptStatus =
  | "not_applicable"
  | "verified_full"
  | "partial"
  | "zero"
  | "unverified";

export type DistillUsageState = "complete" | "partial" | "zero" | "unknown";

export type DistillTransportMode = "api_stream" | "api_non_stream" | "agy_stream";

/**
 * AGY CLI transient compaction/budget notices aligned with C (`DistillGeneration.kt`).
 * Kept strictly separate from `inputReceiptStatus` and `errorCode` so none masks another.
 */
export interface DistillAgyNotices {
  compacted: boolean;
  currentSummary: boolean;
  historySummary: boolean;
  budgetError: boolean;
  noAnswerRequest: boolean;
}

export type DistillCandidateStatus =
  | "pending"
  | "incomplete"
  | "partially_adopted"
  | "adopted"
  | "discarded";

export type DistillCandidateMatchKind =
  | "matched"
  | "duplicate"
  | "unknown_heading"
  | "extra_note"
  | "bare_text";

/** Half-open UTF-16 offset range `[start, end)`. */
export interface DistillTextRange {
  start: number;
  end: number;
}

/** Selection anchored by source version, optional block ID, and UTF-16 half-open offsets. */
export interface DistillTextSelection {
  sourceId: string;
  sourceVersion: number;
  startOffset: number;
  endOffset: number;
  blockId?: string | null;
}

export interface DistillSourceAttribution {
  workTitle: string;
  author: string;
}

export interface DistillModelSelection {
  providerId?: string | null;
  providerType?: string | null;
  providerName?: string | null;
  modelId?: string | null;
  modelName?: string | null;
  thinkingEffort?: string | null;
  streamOverride?: boolean | null;
}

export interface DistillJobUsage {
  promptTokens?: number | null;
  completionTokens?: number | null;
  cachedTokens?: number | null;
  totalTokens?: number | null;
  state: DistillUsageState;
}

export interface DistillExpectedBlock {
  blockId: string;
  key?: string | null;
  title: string;
  shortIndex: number;
}

export interface DistillBlockOrigin {
  templateBlockId?: string | null;
  sourceStyleId?: string | null;
  sourceStyleName: string;
  sourceBlockId?: string | null;
}

export interface DistillBlock {
  id: string;
  key?: string | null;
  title: string;
  content: string;
  enabled: boolean;
  orderIndex: number;
  formatOverride?: DistillBlockFormatOverride | null;
  origin?: DistillBlockOrigin | null;
  revision: number;
  updatedAt: number;
}

export interface DistillBlockSummary {
  id: string;
  key?: string | null;
  title: string;
  enabled: boolean;
  orderIndex: number;
  hasContent: boolean;
  contentLength: number;
  preview: string;
  origin?: DistillBlockOrigin | null;
  revision: number;
}

export interface DistillSource {
  id: string;
  styleId: string;
  version: number;
  title: string;
  content: string;
  charLength: number;
  sha256: string;
  createdAt: number;
  updatedAt: number;
}

export interface DistillJobBrief {
  jobId: string;
  styleId: string;
  attempt: number;
  seq: number;
  status: DistillJobStatus;
  pauseRequested?: boolean;
  stopRequested?: boolean;
  inputReceiptStatus?: DistillReceiptStatus;
  outputConfirmed?: boolean;
  errorCode?: string | null;
  updatedAt: number;
}

export interface DistillStyleSummary {
  id: string;
  revision: number;
  name: string;
  summary: string;
  effectiveSummary: string;
  sourceMeta: DistillSourceAttribution[];
  tags: string[];
  favorite: boolean;
  manualOrder: number;
  coverId?: string | null;
  blocks: DistillBlockSummary[];
  finalizedVersionId?: string | null;
  finalizedBlockVersions?: Record<string, string>;
  hasUnfinalizedChanges: boolean;
  hasSourceText?: boolean;
  hasStyleContent?: boolean;
  activeJob?: DistillJobBrief | null;
  createdAt: number;
  updatedAt: number;
}

export interface DistillStyleDetail {
  id: string;
  revision: number;
  name: string;
  summary: string;
  effectiveSummary: string;
  sourceMeta: DistillSourceAttribution[];
  tags: string[];
  favorite: boolean;
  manualOrder: number;
  coverId?: string | null;
  blocks: DistillBlock[];
  source?: DistillSource | null;
  selection?: DistillTextSelection | null;
  templateId: string;
  templateSnapshot?: DistillTemplate | null;
  outputFormat?: DistillOutputFormat | null;
  supplementText: string;
  modelConfig?: DistillModelSelection | null;
  selectedBlockIds?: string[] | null;
  extractScopeMode: DistillExtractScopeMode;
  extractTargetMode: DistillExtractTargetMode;
  finalizedVersionId?: string | null;
  finalizedBlockVersions?: Record<string, string>;
  hasUnfinalizedChanges: boolean;
  activeJob?: DistillJobBrief | null;
  pendingCandidateCount: number;
  versionCount: number;
  unfiled?: boolean;
  deletedAt?: number | null;
  createdAt: number;
  updatedAt: number;
}

export interface DistillVersionSummary {
  id: string;
  styleId: string;
  versionNumber: number;
  name: string;
  kind: DistillVersionKind;
  isFinalized: boolean;
  finalizedBlockIds?: string[] | null;
  coverId?: string | null;
  sourceJobId?: string | null;
  createdAt: number;
}

export interface DistillVersionSnapshot {
  name: string;
  summary: string;
  sourceMeta: DistillSourceAttribution[];
  tags: string[];
  coverId?: string | null;
  blocks: DistillBlock[];
  renderedBlockTexts?: Record<string, string>;
  templateId?: string | null;
  templateSnapshot?: DistillTemplate | null;
  outputFormat?: DistillOutputFormat | null;
  sourceId?: string | null;
  sourceVersion: number;
}

export interface DistillVersionDetail {
  summary: DistillVersionSummary;
  snapshot: DistillVersionSnapshot;
}

export type DistillBatchMode = "auto" | "single" | "manual";

export interface DistillBatchOptions {
  consolidate?: boolean;
  mode: DistillBatchMode;
  tokensPerBatch?: number | null;
  chaptersPerBatch?: number | null;
}

export type DistillBatchStatus = "pending" | "running" | "done" | "failed" | "unconfirmed";

export interface DistillBatch {
  id: string;
  level: number;
  firstTitle: string;
  lastTitle: string;
  charLength: number;
  tokens: number;
  status: DistillBatchStatus;
  usage: DistillJobUsage;
  errorCode?: string | null;
  materialId?: string | null;
  materialTitle?: string | null;
  groupId?: string | null;
  blockIds?: string[];
}

export interface DistillJobSourceCoverage {
  materialId: string;
  materialRevision: number;
  title: string;
  orderIndex: number;
  blockIds: string[];
  samplingMode: DistillSamplingMode | string;
  isExcerpt: boolean;
  totalBodyChars: number;
  plannedChars: number;
  readChars: number;
  hasParseGaps: boolean;
  pendingScanPages: number;
  fullBookCovered: boolean;
}

export interface DistillJob {
  id: string;
  styleId: string;
  operationId: string;
  attempt: number;
  seq: number;
  status: DistillJobStatus;
  pauseRequested: boolean;
  stopRequested: boolean;
  targetStyleRevision: number;
  isFirstExtract: boolean;
  sourceId?: string | null;
  sourceVersion: number;
  selection?: DistillTextSelection | null;
  templateId?: string | null;
  templateSnapshot?: DistillTemplate | null;
  expectedBlocks: DistillExpectedBlock[];
  modelConfig: DistillModelSelection;
  hasStreamingPreview: boolean;
  hasOutputText: boolean;
  streamingPreviewText?: string | null;
  outputText?: string | null;
  candidateId?: string | null;
  inputReceiptStatus: DistillReceiptStatus;
  inputTotalBytes?: number | null;
  inputRetainedBytes?: number | null;
  finishReasonRaw?: string | null;
  stopReason?: string | null;
  outputConfirmed: boolean;
  usage: DistillJobUsage;
  errorCode?: string | null;
  errorHttpStatus?: number | null;
  appliedToStyle: boolean;
  /** Optional transient execution metadata projected from C's `DistillJobSnapshot`. */
  notices?: DistillAgyNotices | null;
  transport?: DistillTransportMode | null;
  deliveryAttempted?: boolean;
  canRetryNonStream?: boolean;
  inCurrentProcess?: boolean;
  createdAt: number;
  updatedAt: number;
  finishedAt?: number | null;
  batches?: DistillBatch[];
  materialMode?: DistillMaterialMode | string;
  selectionWorkId?: string | null;
  sources?: DistillJobSourceCoverage[];
  uncoveredBlockIds?: string[];
  fullTextCompleted?: boolean;
}

/** Enriched job snapshot aligned with C (`DistillJobService.kt#DistillJobSnapshot`). */
export interface DistillJobSnapshot {
  job: DistillJob;
  notices?: DistillAgyNotices | null;
  transport?: DistillTransportMode | null;
  deliveryAttempted?: boolean;
  canRetryNonStream?: boolean;
  inCurrentProcess?: boolean;
}

export type DistillCandidateScopeMode = "full" | "block" | "selection";

export type DistillCandidateSourceMode = "auto" | "prompt_only" | "with_source";

export interface DistillCandidateTextSpanEdit {
  editId: string;
  partIndex: number;
  blockId: string;
  baseBlockRevision: number;
  startOffset: number;
  endOffset: number;
  quote: string;
  prefixContext?: string;
  suffixContext?: string;
  replacementText: string;
  reason?: string;
  applied?: boolean;
  discarded?: boolean;
  deleteExplicit?: boolean;
}

export interface DistillCandidateAdjustmentMeta {
  workId?: string | null;
  scopeMode?: DistillCandidateScopeMode;
  sourceMode?: DistillCandidateSourceMode;
  instruction?: string;
  lockedBlockIds?: string[];
  referencedSources?: string[];
  sourceNotice?: string | null;
  modelSelection?: DistillModelSelection | null;
  sourceCandidateId?: string | null;
  sourceCandidateRevision?: number | null;
  parsePartial?: boolean;
  parseWarnings?: string[];
}

export interface DistillCandidateBlockItem {
  itemId: string;
  targetBlockId?: string | null;
  key?: string | null;
  heading: string;
  content: string;
  baseContent?: string | null;
  matchKind: DistillCandidateMatchKind;
  adopted: boolean;
  discarded: boolean;
  baseBlockRevision?: number | null;
  spanEdits?: DistillCandidateTextSpanEdit[];
  reason?: string;
  expandedToWholeBlock?: boolean;
}

export interface DistillCandidate {
  id: string;
  styleId: string;
  jobId?: string | null;
  attempt: number;
  baseStyleRevision: number;
  status: DistillCandidateStatus;
  isCompleteOutput: boolean;
  rawText: string;
  items: DistillCandidateBlockItem[];
  missingBlockIds: string[];
  templateSnapshot?: DistillTemplate | null;
  baseBlocks?: DistillBlock[];
  baseOutputFormat?: DistillOutputFormat | null;
  revision?: number;
  scopeMode?: DistillCandidateScopeMode;
  adjustmentMeta?: DistillCandidateAdjustmentMeta | null;
  createdAt: number;
  updatedAt: number;
}

export interface DistillHabitPrompt {
  id: string;
  genre: string;
  title: string;
  prompt: string;
}

export interface DistillHabitStatItem {
  text: string;
  count: number;
  sampleCount: number;
  promptCount?: number;
}

export interface DistillHabitSentenceStats {
  sampleCount: number;
  totalChars: number;
  avgSampleChars: number;
  sentenceCount: number;
  avgSentenceLength: number;
  shortSentenceRatio: number;
  longSentenceRatio: number;
  dialogueRatio: number;
  paragraphCount: number;
  avgParagraphLength: number;
}

export interface DistillHabitStats {
  sentence: DistillHabitSentenceStats;
  repeatedWords: DistillHabitStatItem[];
  repeatedPatterns: DistillHabitStatItem[];
  summaryText: string;
}

export interface DistillHabitProfile {
  key: string;
  model: DistillModelSelection;
  samplesPerPrompt: number;
  promptCount: number;
  sampleCount: number;
  summary: string;
  stats: DistillHabitStats;
  summaryModel?: DistillModelSelection | null;
  usage: DistillJobUsage;
  createdAt: number;
  updatedAt: number;
}

export interface DistillHabitConfig {
  enabled: boolean;
  activeProfileKey?: string | null;
  selectedWritingModel?: DistillModelSelection | null;
  samplesPerPrompt: number;
  profiles: Record<string, DistillHabitProfile>;
}

export type DistillHabitRunStatus =
  | "idle"
  | "running"
  | "stopping"
  | "completed"
  | "stopped"
  | "failed";

export type DistillHabitRunStage =
  | "idle"
  | "writing"
  | "analyzing"
  | "summarizing"
  | "done";

export interface DistillHabitRunState {
  runId: string;
  status: DistillHabitRunStatus;
  stage: DistillHabitRunStage;
  profileKey?: string | null;
  model?: DistillModelSelection | null;
  samplesPerPrompt: number;
  totalSamples: number;
  completedSamples: number;
  failedSamples: number;
  usage: DistillJobUsage;
  errorCode?: string | null;
  errorHttpStatus?: number | null;
  startedAt: number;
  updatedAt: number;
  finishedAt?: number | null;
}

export interface DistillHabitSnapshot {
  config: DistillHabitConfig;
  prompts: DistillHabitPrompt[];
  run: DistillHabitRunState;
  enabledHabitReference: string;
}

export interface DistillHabitConfigUpdateRequest {
  enabled?: boolean;
  updateActiveProfileKey?: boolean;
  activeProfileKey?: string | null;
  updateSelectedWritingModel?: boolean;
  selectedWritingModel?: DistillModelSelection | null;
  samplesPerPrompt?: number;
}

export interface DistillHabitConfigActionResponse {
  config: DistillConfig;
  snapshot: DistillHabitSnapshot;
}

export interface DistillHabitGenerateRequest {
  writingModel?: DistillModelSelection | null;
  samplesPerPrompt?: number;
  forceRegenerate?: boolean;
}

export interface DistillHabitGenerateResponse {
  started: boolean;
  reused: boolean;
  run?: DistillHabitRunState | null;
  profile?: DistillHabitProfile | null;
  config?: DistillConfig | null;
  snapshot: DistillHabitSnapshot;
}

export interface DistillConfig {
  defaultTemplateId: string;
  defaultOutputFormat: DistillOutputFormat;
  defaultModel?: DistillModelSelection | null;
  lastMergeAssistantId?: string | null;
  mobileLibraryColumns: number;
  webLibraryColumns: number;
  habitReference?: DistillHabitConfig;
  revision: number;
  updatedAt: number;
}

export interface DistillConfigPatch {
  defaultTemplateId?: string;
  defaultOutputFormat?: DistillOutputFormat;
  updateDefaultModel?: boolean;
  defaultModel?: DistillModelSelection | null;
  updateLastMergeAssistantId?: boolean;
  lastMergeAssistantId?: string | null;
  webLibraryColumns?: number;
}

export interface DistillConfigUpdateRequest extends DistillConfigPatch {
  operationId?: string;
  base?: DistillConfig | null;
  forceOverwriteFields?: string[];
}

export type DistillConfigUpdateResult =
  | {
      type: "applied";
      config: DistillConfig;
      appliedFields: string[];
    }
  | {
      type: "partial_conflict";
      config: DistillConfig;
      appliedFields: string[];
      conflicts: DistillFieldConflict[];
    };

export interface DistillConfigConflictInfo {
  config: DistillConfig | null;
  appliedFields: string[];
  conflicts: DistillFieldConflict[];
  errorCode: string | null;
}

export interface DistillStylesResponse {
  styles: DistillStyleSummary[];
  activeJobs?: DistillJobBrief[];
}

export interface DistillFieldChange<T> {
  base: T;
  next: T;
}

export interface DistillMetadataPatch {
  name?: DistillFieldChange<string>;
  summary?: DistillFieldChange<string>;
  sourceMeta?: DistillFieldChange<DistillSourceAttribution[]>;
  tags?: DistillFieldChange<string[]>;
  favorite?: DistillFieldChange<boolean>;
  manualOrder?: DistillFieldChange<number>;
  coverId?: DistillFieldChange<string | null>;
  templateId?: DistillFieldChange<string>;
  templateSnapshot?: DistillFieldChange<DistillTemplate | null>;
  outputFormat?: DistillFieldChange<DistillOutputFormat | null>;
  supplementText?: DistillFieldChange<string>;
  modelConfig?: DistillFieldChange<DistillModelSelection | null>;
  selectedBlockIds?: DistillFieldChange<string[] | null>;
  extractScopeMode?: DistillFieldChange<DistillExtractScopeMode>;
  extractTargetMode?: DistillFieldChange<DistillExtractTargetMode>;
}

export type DistillBlockPatchAction = "update" | "add" | "delete";

export interface DistillBlockPatch {
  blockId: string;
  action: DistillBlockPatchAction;
  title?: DistillFieldChange<string>;
  enabled?: DistillFieldChange<boolean>;
  content?: DistillFieldChange<string>;
  formatOverride?: DistillFieldChange<DistillBlockFormatOverride | null>;
  key?: DistillFieldChange<string | null>;
  newBlock?: DistillBlock;
  insertAfterBlockId?: string | null;
  baseContent?: string;
  baseTitle?: string;
}

export interface DistillSourcePatch {
  sourceId?: string | null;
  title?: DistillFieldChange<string>;
  content?: DistillFieldChange<string>;
  selection?: DistillFieldChange<DistillTextSelection | null>;
}

export interface DistillCreateStyleRequest {
  operationId: string;
  styleId?: string;
  name?: string;
  summary?: string;
  sourceMeta?: DistillSourceAttribution[];
  tags?: string[];
  favorite?: boolean;
  coverId?: string | null;
  blocks?: DistillBlock[];
  sourceTitle?: string;
  sourceText?: string;
  selection?: DistillTextSelection | null;
  templateId?: string;
  templateSnapshot?: DistillTemplate | null;
  outputFormat?: DistillOutputFormat | null;
  supplementText?: string;
  modelConfig?: DistillModelSelection | null;
  selectedBlockIds?: string[] | null;
  extractScopeMode?: DistillExtractScopeMode;
  extractTargetMode?: DistillExtractTargetMode;
}

export interface DistillCombineBlockSelection {
  sourceStyleId: string;
  sourceBlockId: string;
}

export interface DistillStyleUpdateRequest {
  operationId: string;
  styleId: string;
  baseRevision: number;
  metadataPatch?: DistillMetadataPatch;
  blockPatches?: DistillBlockPatch[];
  blockOrderChange?: DistillFieldChange<string[]>;
  sourcePatch?: DistillSourcePatch;
  forceOverwriteFields?: string[];
  forceOverwriteBlockIds?: string[];
}

export interface DistillFieldConflict {
  field: string;
  baseJson: string;
  currentJson: string;
  proposedJson: string;
}

export type DistillBlockConflictKind =
  | "field_conflict"
  | "deleted_remotely"
  | "already_exists"
  | "modified_before_delete";

export interface DistillBlockConflict {
  blockId: string;
  kind: DistillBlockConflictKind;
  conflictedFields: string[];
  baseBlock?: DistillBlock | null;
  currentBlock?: DistillBlock | null;
  proposedBlock?: DistillBlock | null;
}

export interface DistillSourceConflict {
  field: string;
  baseValue?: string | null;
  currentValue?: string | null;
  proposedValue?: string | null;
}

export type DistillStyleUpdateResult =
  | {
      type: "applied";
      style: DistillStyleDetail;
      appliedFields: string[];
      appliedBlockIds: string[];
      replayed?: boolean;
    }
  | {
      type: "partial_conflict";
      style: DistillStyleDetail;
      appliedFields: string[];
      appliedBlockIds: string[];
      fieldConflicts: DistillFieldConflict[];
      blockConflicts: DistillBlockConflict[];
      sourceConflicts: DistillSourceConflict[];
      replayed?: boolean;
    }
  | {
      type: "not_found";
      styleId: string;
      deleted?: boolean;
    };

export interface DistillTemplateSaveRequest {
  operationId: string;
  template: DistillTemplate;
  baseRevision?: number | null;
  baseTemplate?: DistillTemplate | null;
  forceOverwrite?: boolean;
}

export type DistillTemplateSaveResult =
  | { type: "saved"; template: DistillTemplate; replayed?: boolean }
  | {
      type: "conflict";
      baseTemplate?: DistillTemplate | null;
      currentTemplate: DistillTemplate;
      proposedTemplate: DistillTemplate;
      replayed?: boolean;
    }
  | { type: "built_in_read_only"; templateId: string };

export type DistillAdoptConflictKind =
  | "content_diverged"
  | "span_modified"
  | "ambiguous_relocation"
  | "block_deleted"
  | "block_cleared"
  | "stale_force_target";

export interface DistillAdoptSpanConflict {
  editId: string;
  partIndex: number;
  startOffset: number;
  endOffset: number;
  baseQuote: string;
  currentSnippet: string;
  candidateReplacement: string;
  reason?: string;
  kind: DistillAdoptConflictKind;
}

export interface DistillAdoptItemSelection {
  itemId: string;
  targetBlockId?: string | null;
  overrideContent?: string | null;
  overrideTitle?: string | null;
  createNewBlock?: boolean;
  overrideSpanEdits?: DistillCandidateTextSpanEdit[] | null;
  expectedCurrentContent?: string | null;
  expectedCurrentBlockRevision?: number | null;
}

export interface DistillAdoptCandidateRequest {
  operationId: string;
  styleId: string;
  candidateId: string;
  selections: DistillAdoptItemSelection[];
  forceOverwriteItemIds?: string[];
  createBackupVersion?: boolean;
  expectedCandidateRevision?: number | null;
}

export interface DistillAdoptConflict {
  itemId: string;
  targetBlockId: string;
  baseContent?: string | null;
  currentContent: string;
  candidateContent: string;
  kind?: DistillAdoptConflictKind;
  currentBlockRevision?: number | null;
  spanConflicts?: DistillAdoptSpanConflict[];
}

export type DistillAdoptResult =
  | {
      type: "adopted";
      style: DistillStyleDetail;
      candidate: DistillCandidate;
      backupVersionId?: string | null;
      adoptedItemIds: string[];
      replayed?: boolean;
    }
  | {
      type: "partial_conflict";
      style: DistillStyleDetail;
      candidate: DistillCandidate;
      backupVersionId?: string | null;
      adoptedItemIds: string[];
      conflicts: DistillAdoptConflict[];
      replayed?: boolean;
    }
  | { type: "not_found"; styleId: string; candidateId: string };

export type DistillFinalizeResult =
  | {
      type: "finalized";
      style: DistillStyleDetail;
      version: DistillVersionDetail;
      previousFinalizedVersionId?: string | null;
      previousFinalizedBlockVersions?: Record<string, string>;
      replayed?: boolean;
    }
  | { type: "not_found"; styleId: string };

export type DistillRestoreResult =
  | {
      type: "restored";
      style: DistillStyleDetail;
      backupVersionId: string;
      restoredBlockIds: string[];
      replayed?: boolean;
    }
  | { type: "not_found"; styleId: string; versionId: string };

export interface DistillDeleteResult {
  styleId: string;
  deleted: boolean;
  deletedAt?: number | null;
  undoOperationId: string;
}

// ---- Web Preview & Job Start DTOs (aligned with B + C + F) ----

export interface DistillPreviewRequest {
  target: "model" | "assistant";
  styleId?: string | null;
  templateId?: string | null;
  template?: DistillTemplate | null;
  sourceText?: string;
  sourceTitle?: string | null;
  selection?: DistillTextSelection | null;
  extractScopeMode?: DistillExtractScopeMode;
  extractTargetMode?: DistillExtractTargetMode;
  selectedBlockIds?: string[] | null;
  generalPromptOverride?: string | null;
  outputFormatOverride?: DistillOutputFormat | null;
  blockOverrides?: Record<string, DistillBlockRunOverride>;
  supplementText?: string;
  blocks?: DistillBlock[];
  allowSampleSource?: boolean;
  isExcerpt?: boolean;
  isSampled?: boolean;
}

export interface DistillPreviewResponse {
  target: "model" | "assistant";
  modelPreview?: DistillModelPreview | null;
  assistantPreview?: DistillAssistantPreview | null;
}

export type DistillMaterialMode = "combined" | "assigned";

export interface DistillStartJobRequest {
  operationId: string;
  styleId: string;
  baseRevision?: number | null;
  sourceId?: string | null;
  sourceVersion?: number | null;
  sourceText?: string | null;
  selection?: DistillTextSelection | null;
  extractScopeMode?: DistillExtractScopeMode | null;
  extractTargetMode?: DistillExtractTargetMode | null;
  selectedBlockIds?: string[] | null;
  templateId?: string | null;
  templateSnapshot?: DistillTemplate | null;
  outputFormatOverride?: DistillOutputFormat | null;
  blockOverrides?: Record<string, DistillBlockRunOverride>;
  supplementText?: string | null;
  modelConfig?: DistillModelSelection | null;
  retryOfJobId?: string | null;
  batchOptions?: DistillBatchOptions;
  resendUnconfirmed?: boolean;
  useFinishedBatches?: boolean;
  /** Ordered active material refs `(id, revision)` seen by the client; omit for legacy single-source jobs. */
  materials?: DistillMaterialRef[] | null;
  /** Multi-material mode (`combined` default or `assigned`); ignored for legacy single-source jobs. */
  materialMode?: DistillMaterialMode;
  /** Optional completed AI-selection work ID whose frozen ranges constrain this job. */
  selectionWorkId?: string | null;
}

export interface DistillStartSeparateJobsRequest
  extends Omit<DistillStartJobRequest, "retryOfJobId" | "materials"> {
  materials: DistillMaterialRef[];
}

export interface DistillJobRejectedResponse {
  error: string;
  code: number;
  errorCode: string;
  selectionSnapshot?: DistillModelSelection | null;
  activeJob?: DistillJobBrief | null;
  currentStyleRevision?: number | null;
  currentSourceId?: string | null;
  currentSourceVersion?: number | null;
}

export interface DistillSeparateJobItem {
  materialId?: string | null;
  accepted: boolean;
  reusedExisting: boolean;
  job?: DistillJob | null;
  rejection?: DistillJobRejectedResponse | null;
}

export interface DistillSeparateJobsResponse {
  operationId: string;
  items: DistillSeparateJobItem[];
}

/** Explicit original-snapshot retry payload aligned with C (`DistillJobService.kt#DistillRetryJobParams`). */
export interface DistillRetryJobRequest {
  operationId?: string;
  jobId: string;
  streamOverride?: boolean | null;
  modelOverride?: DistillModelSelection | null;
  selectionOverride?: DistillTextSelection | null;
  selectedBlockIds?: string[] | null;
  supplementOverride?: string | null;
  resendUnconfirmed?: boolean;
  useFinishedBatches?: boolean;
}

// ---- D1: DistillMergeModels.kt ----

export type DistillMergeVersionMode = "current" | "finalized" | "version";

export interface DistillMergeSourceSpec {
  styleId: string;
  versionMode: DistillMergeVersionMode;
  versionId?: string | null;
  blockIds?: string[] | null;
}

export type DistillMergeTargetMode = "existing" | "create_new";

export interface DistillMergeTargetSpec {
  mode: DistillMergeTargetMode;
  assistantId?: string | null;
  newAssistantName?: string | null;
  newAssistantIdentityPrompt?: string | null;
}

export type DistillMergeItemAction =
  | "add_new"
  | "update_existing"
  | "unchanged"
  | "conflict_manual_edit"
  | "previously_deleted";

export type DistillMergeConflictResolution =
  | "keep_existing"
  | "replace_existing"
  | "keep_both"
  | "re_add";

export interface DistillMergeItemChoice {
  followFinalized?: boolean | null;
  replaceEntryId?: string | null;
  itemKey: string;
  selected?: boolean | null;
  resolution?: DistillMergeConflictResolution | null;
  literalText?: boolean | null;
}

export interface DistillMergeLayoutSlot {
  replaceableContent?: string | null;
  literalText?: boolean | null;
  identifier: string;
  name: string;
  isMarker: boolean;
  enabled: boolean;
  isDistillEntry?: boolean;
  isChatHistory?: boolean;
}

export interface DistillMergeAdjacentContext {
  insertBeforeIdentifier?: string | null;
  previousEntry?: DistillMergeLayoutSlot | null;
  nextEntry?: DistillMergeLayoutSlot | null;
  layoutSlots: DistillMergeLayoutSlot[];
}

export interface DistillMergePreviewItem {
  followFinalized?: boolean;
  itemKey: string;
  styleId: string;
  styleName: string;
  styleRevision: number;
  blockId: string;
  blockKey?: string | null;
  blockTitle: string;
  blockEnabled: boolean;
  sourceVersionId: string;
  sourceVersionLabel: string;
  sourceVersionMode: DistillMergeVersionMode;
  entryName: string;
  rawBlockContent: string;
  renderedContent: string;
  action: DistillMergeItemAction;
  selected: boolean;
  defaultSelected: boolean;
  resolution?: DistillMergeConflictResolution | null;
  literalText: boolean;
  plannedNewEntryId?: string | null;
  existingEntryId?: string | null;
  existingEntryName?: string | null;
  existingEntryEnabled?: boolean | null;
  existingEntryOrderIndex?: number | null;
  lastWrittenContent?: string | null;
  currentAssistantContent?: string | null;
  deletedAtMillis?: number | null;
}

export interface DistillMergePreviewRequest {
  sources: DistillMergeSourceSpec[];
  target: DistillMergeTargetSpec;
  insertBeforeIdentifier?: string | null;
  orderedItemKeys?: string[] | null;
  itemChoices?: DistillMergeItemChoice[];
  baseOperationId?: string | null;
}

export interface DistillMergePreview {
  operationId: string;
  dbRestoreGeneration: string;
  settingsRestoreGeneration: string;
  settingsEpoch: number;
  targetMode: DistillMergeTargetMode;
  targetAssistantId: string;
  targetAssistantName: string;
  newAssistantIdentityPrompt?: string | null;
  targetTavernMode?: boolean;
  allowConversationSystemPrompt?: boolean;
  adjacent: DistillMergeAdjacentContext;
  items: DistillMergePreviewItem[];
  hasUnresolvedConflicts: boolean;
  createdAtMillis: number;
}

export type DistillMergePreviewResult =
  | { type: "ready"; preview: DistillMergePreview }
  | { type: "source_not_found"; styleId: string; versionId?: string | null }
  | { type: "target_not_found"; assistantId: string }
  | { type: "invalid_request"; reason: string };

export interface DistillMergeApplyRequest {
  operationId: string;
  newAssistantName?: string | null;
  newAssistantIdentityPrompt?: string | null;
  insertBeforeIdentifier?: string | null;
  orderedItemKeys?: string[] | null;
  itemChoices?: DistillMergeItemChoice[];
}

export type DistillMergeAppliedItemOutcome =
  | "added"
  | "updated"
  | "kept_both"
  | "re_added"
  | "kept_existing"
  | "unchanged"
  | "skipped";

export interface DistillMergeAppliedItem {
  itemKey: string;
  styleId: string;
  blockId: string;
  sourceVersionId: string;
  outcome: DistillMergeAppliedItemOutcome;
  entryId?: string | null;
  entryName: string;
  detachedOriginalEntryId?: string | null;
  contentBefore?: string | null;
  contentAfter?: string | null;
}

export interface DistillMergeEntryDiff {
  itemKey: string;
  entryId: string;
  entryName: string;
  reason: string;
  expectedContent?: string | null;
  actualContent?: string | null;
  expectedEnabled?: boolean | null;
  actualEnabled?: boolean | null;
  expectedOrderIndex?: number | null;
  actualOrderIndex?: number | null;
  expectedLiteral?: boolean | null;
  actualLiteral?: boolean | null;
  entryExists: boolean;
}

export interface DistillMergeApplyConflictItem {
  itemKey: string;
  styleId: string;
  blockId: string;
  blockTitle: string;
  reason: string;
  lastWrittenContent?: string | null;
  previewBaselineContent?: string | null;
  currentAssistantContent?: string | null;
  incomingContent: string;
  existingEntryId?: string | null;
}

export type DistillMergeApplyStatus =
  | "applied"
  | "replayed"
  | "applied_subsequently_modified"
  | "conflict"
  | "stale_generation"
  | "target_not_found"
  | "preview_not_found"
  | "invalid_state";

export interface DistillMergeApplyResult {
  status: DistillMergeApplyStatus;
  operationId: string;
  undoOperationId?: string | null;
  targetMode?: DistillMergeTargetMode | null;
  targetAssistantId?: string | null;
  targetAssistantName: string;
  allowConversationSystemPrompt?: boolean;
  appliedItems: DistillMergeAppliedItem[];
  conflicts: DistillMergeApplyConflictItem[];
  subsequentDiffs: DistillMergeEntryDiff[];
  retainedPreview?: DistillMergePreview | null;
  message?: string | null;
}

export interface DistillMergeUndoRequest {
  mergeOperationId: string;
  undoOperationId?: string | null;
}

export type DistillMergeUndoItemStatus =
  | "reverted"
  | "skipped_modified"
  | "skipped_missing"
  | "no_change";

export interface DistillMergeUndoItemResult {
  itemKey: string;
  entryId?: string | null;
  entryName: string;
  status: DistillMergeUndoItemStatus;
  reason?: string | null;
  diff?: DistillMergeEntryDiff | null;
}

export type DistillMergeUndoStatus =
  | "undone"
  | "replayed"
  | "undone_partial"
  | "undone_subsequently_modified"
  | "stale_generation"
  | "not_found"
  | "incomplete_basis"
  | "not_applied";

export interface DistillMergeUndoResult {
  status: DistillMergeUndoStatus;
  mergeOperationId: string;
  undoOperationId?: string | null;
  targetAssistantId?: string | null;
  assistantDeleted: boolean;
  assistantKeptBecauseModified: boolean;
  items: DistillMergeUndoItemResult[];
  subsequentDiffs: DistillMergeEntryDiff[];
  retainedPreview?: DistillMergePreview | null;
  message?: string | null;
}

export type DistillMergeReconcileState =
  | "preview_only"
  | "pending_not_applied"
  | "applied_exact"
  | "applied_subsequently_modified"
  | "undone_exact"
  | "undone_subsequently_modified"
  | "stale_generation"
  | "incomplete_basis"
  | "not_found";

export interface DistillMergeVerificationResult {
  operationId: string;
  state: DistillMergeReconcileState;
  undoOperationId?: string | null;
  targetAssistantId?: string | null;
  targetAssistantName: string;
  matchedViaReceipt: boolean;
  matchedViaStableIds: boolean;
  diffs: DistillMergeEntryDiff[];
  retainedPreview?: DistillMergePreview | null;
  message?: string | null;
}

// ---- Web UI navigation, library & downstream H2/H3/H4 surface contracts ----

export type DistillLibraryLayout = "single" | "masonry";
export type DistillWorkspaceTab = "source" | "style" | "trial";

export interface DistillBlockFilter {
  /** Built-in semantic key when filtering across styles by built-in block type. */
  key?: string | null;
  /** Exact block ID for custom blocks so identical titles remain distinct. */
  blockId?: string | null;
  title: string;
}

export interface DistillSelectionItem {
  /** Stable unique selection key: `style:<styleId>` or `block:<styleId>:<blockId>`. */
  key: string;
  styleId: string;
  styleName: string;
  scope: "style" | "block";
  blockId?: string;
  blockKey?: string | null;
  blockTitle?: string;
  preview?: string;
}

export interface DistillMergeTargetContext {
  assistantId?: string | null;
  assistantName?: string | null;
  entryId?: string | null;
  returnTo?: string | null;
}

export interface DistillActiveMergeRequest {
  sources: DistillMergeSourceSpec[];
  target?: DistillMergeTargetContext | null;
}

/** Shared surface prop contracts for the statically imported H2, H3, and H4 components. */
export interface DistillSourcePaneProps {
  style: DistillStyleDetail | null;
  draftId: string | null;
  templates: DistillTemplate[];
  config: DistillConfig | null;
  activeJob: DistillJob | null;
  activeJobBrief: DistillJobBrief | null;
  isPolling: boolean;
  reconnecting: boolean;
  onStyleCreated: (style: DistillStyleDetail) => void;
  onStyleUpdated: (style: DistillStyleDetail) => void;
  onJobStarted: (job: DistillJob) => void;
  onJobChanged: (job: DistillJob) => void;
  onOpenStyleTab: () => void;
  onOpenSettings: () => void;
  onRefreshStyle: () => Promise<void>;
}

export interface DistillEditorPaneProps {
  style: DistillStyleDetail | null;
  draftId?: string | null;
  activeJob: DistillJob | null;
  templates: DistillTemplate[];
  onStyleCreated: (style: DistillStyleDetail) => void;
  onStyleUpdated: (style: DistillStyleDetail) => void;
  onOpenSourceTab: (focusBlockId?: string) => void;
  onOpenTrialTab?: (options?: { candidateId?: string | null; versionId?: string | null }) => void;
  onOpenMerge: (sources: DistillMergeSourceSpec[]) => void;
  onRefreshStyle: () => Promise<void>;
}

export interface DistillJobRetryActionOptions {
  resendUnconfirmed?: boolean;
  useFinishedBatches?: boolean;
}

export type DistillJobRetryOutcome = "started" | "batch_unconfirmed" | "failed" | "skipped";

export interface DistillJobBannerProps {
  job: DistillJob | null;
  jobBrief: DistillJobBrief | null;
  isPolling: boolean;
  reconnecting: boolean;
  bookChaptersChanged?: boolean;
  sourceChanged?: boolean;
  styleBlocks?: readonly DistillBlock[] | null;
  onJobChanged: (job: DistillJob) => void;
  onOpenCandidate?: () => void;
  onRetryNonStream?: (
    options?: DistillJobRetryActionOptions,
  ) => Promise<DistillJobRetryOutcome | void> | void;
  onRetryManual?: (
    options?: DistillJobRetryActionOptions,
  ) => Promise<DistillJobRetryOutcome | void> | void;
  onUseFinishedBatches?: () => Promise<DistillJobRetryOutcome | void> | void;
  onRefreshStyle: () => Promise<void>;
}

export interface DistillMergeDialogProps {
  open: boolean;
  request: DistillActiveMergeRequest | null;
  onOpenChange: (open: boolean) => void;
  onMerged?: (result: DistillMergeApplyResult) => void;
}

export interface DistillSettingsPaneProps {
  config: DistillConfig | null;
  templates: DistillTemplate[];
  loading: boolean;
  error: unknown;
  onRetry: () => void;
  onConfigUpdated: (config: DistillConfig) => void;
  onTemplatesChanged: () => Promise<void>;
}

// ---- Phase 2 Step 1 & Step 3/4: DistillMaterial.kt ----

export interface DistillMaterialRef {
  id: string;
  revision: number;
}

export type DistillSamplingMode = "full" | "uniform" | "random" | "manual";

export interface DistillSampling {
  mode: DistillSamplingMode;
  count: number;
  length: number;
  seed: number;
  ranges: DistillTextRange[];
}

export interface DistillPasteMaterialRequest {
  materialId: string;
  title?: string;
  text: string;
  append?: boolean;
}

export type DistillMarkdownScope = "all" | "selected";

export interface DistillMaterialSection {
  title: string;
  preview: string;
  level: number;
  start: number;
  end: number;
  tokens: number;
  supplement: boolean;
  selected: boolean;
}

export type DistillMaterialIssueKind =
  | "missing_file"
  | "unreadable"
  | "empty_section"
  | "garbled";

export interface DistillMaterialIssue {
  kind: DistillMaterialIssueKind;
  offset: number;
  detail: string;
  count: number;
}

export interface DistillMaterial {
  id: string;
  styleId: string;
  revision: number;
  title: string;
  author: string;
  fileName: string;
  format: string;
  charset?: string | null;
  charsetChoices: string[];
  charLength: number;
  active: boolean;
  textAvailable: boolean;
  sections: DistillMaterialSection[];
  issues: DistillMaterialIssue[];
  createdAt: number;
  updatedAt: number;
  blockIds?: string[];
  sampling?: DistillSampling;
  excluded?: DistillTextRange[];
  orderIndex?: number;
  originalAvailable?: boolean;
  preRefineAvailable?: boolean;
  rangesNeedReview?: boolean;
  pendingScanPages?: number;
}

export type DistillMaterialEdit =
  | { type: "select"; sections: number[] }
  | { type: "rename"; title: string }
  | { type: "rename_section"; section: number; title: string }
  | { type: "split"; offset: number; title?: string }
  | { type: "merge_up"; section: number }
  | { type: "active"; active: boolean }
  | { type: "move"; orderIndex: number }
  | { type: "blocks"; blockIds: string[] }
  | { type: "sampling"; sampling: DistillSampling }
  | { type: "exclude"; ranges: DistillTextRange[] }
  | { type: "confirm_ranges" };

export interface DistillMaterialMatch {
  section: number;
  start: number;
  end: number;
  snippet: string;
  snippetStart: number;
}

export interface DistillMaterialMatches {
  matches: DistillMaterialMatch[];
  truncated: boolean;
}

export interface DistillCapacity {
  modelName?: string | null;
  contextWindow?: number | null;
  availableTokens?: number | null;
}

// ---- Phase 2 Step 3: AI Refine (DistillRefineModels.kt) ----

export type DistillRefineMode = "suspects" | "full";
export type DistillRefineScope = "all" | "selected";

export type DistillRefineStatus =
  | "queued"
  | "running"
  | "pausing"
  | "paused"
  | "stopping"
  | "stopped"
  | "completed"
  | "failed"
  | "needs_verification";

export type DistillRefineCategory =
  | "whitespace_line_wrap"
  | "page_artifact"
  | "residual_tag"
  | "image_placeholder"
  | "garbled_mark";

export type DistillRefineItemDecision = "pending" | "accepted" | "ignored";

export type DistillRefineRejectReason =
  | "disallowed_category"
  | "unknown_segment"
  | "empty_original"
  | "original_not_found"
  | "ambiguous_match"
  | "no_op"
  | "garbled_guess_rejected"
  | "prose_modified"
  | "introduces_new_text"
  | "non_noise_deletion"
  | "whole_paragraph_deletion"
  | "cross_paragraph_deletion"
  | "cross_section_boundary"
  | "conflicting_overlap"
  | "excluded_range";

export interface DistillRefineBatch {
  id: string;
  orderIndex: number;
  firstTitle: string;
  lastTitle: string;
  segmentCount: number;
  charLength: number;
  tokens: number;
  status: DistillBatchStatus;
  itemCount: number;
  rejectedCount: number;
  usage: DistillJobUsage;
  errorCode?: string | null;
  errorHttpStatus?: number | null;
  canRetryNonStream: boolean;
  inputReceiptStatus: DistillReceiptStatus;
  notices: DistillAgyNotices;
}

export interface DistillRefineItem {
  id: string;
  batchId: string;
  segmentId: number;
  sectionIndex: number;
  sectionTitle: string;
  start: number;
  end: number;
  category: DistillRefineCategory;
  markOnly: boolean;
  original: string;
  replacement?: string | null;
  beforeContext: string;
  afterContext: string;
  reason: string;
  decision: DistillRefineItemDecision;
}

export interface DistillRefineEstimate {
  styleId: string;
  materialId: string;
  materialRevision: number;
  materialTitle: string;
  mode: DistillRefineMode;
  scope: DistillRefineScope;
  modelSelection?: DistillModelSelection | null;
  modelErrorCode?: string | null;
  capacity: DistillCapacity;
  totalChars: number;
  scopedChars: number;
  excludedChars: number;
  effectiveRanges: DistillTextRange[];
  suspectSegmentCount: number;
  suspectReasonCounts: Record<string, number>;
  plannedBatchCount: number;
  plannedSegmentCount: number;
  estimatedInputChars: number;
  estimatedInputTokens: number;
  nothingToCheck: boolean;
}

export interface DistillRefineWork {
  id: string;
  styleId: string;
  materialId: string;
  materialTitle: string;
  baseRevision: number;
  appliedRevision?: number | null;
  seq: number;
  mode: DistillRefineMode;
  scope: DistillRefineScope;
  status: DistillRefineStatus;
  pauseRequested: boolean;
  stopRequested: boolean;
  modelSelection: DistillModelSelection;
  transport?: DistillTransportMode | null;
  effectiveRanges: DistillTextRange[];
  totalChars: number;
  scannedChars: number;
  batches: DistillRefineBatch[];
  items: DistillRefineItem[];
  totalItemCount: number;
  pendingItemCount: number;
  acceptedItemCount: number;
  ignoredItemCount: number;
  markOnlyItemCount: number;
  rejectedCount: number;
  rejectedReasonCounts: Record<string, number>;
  usage: DistillJobUsage;
  notices: DistillAgyNotices;
  errorCode?: string | null;
  errorHttpStatus?: number | null;
  canRetryNonStream: boolean;
  hasUnconfirmedBatch: boolean;
  canRestoreOriginal: boolean;
  restoredOriginal: boolean;
  inCurrentProcess: boolean;
  createdAt: number;
  updatedAt: number;
  finishedAt?: number | null;
}

export interface DistillRefineEstimateParams {
  styleId: string;
  materialId: string;
  mode?: DistillRefineMode;
  scope?: DistillRefineScope;
  modelOverride?: DistillModelSelection | null;
}

export interface DistillRefineStartParams {
  operationId?: string;
  styleId: string;
  materialId: string;
  baseRevision?: number | null;
  mode?: DistillRefineMode;
  scope?: DistillRefineScope;
  modelOverride?: DistillModelSelection | null;
}

export interface DistillRefineControlParams {
  operationId?: string;
  expectedSeq?: number | null;
}

export interface DistillRefineResumeParams {
  operationId?: string;
  expectedSeq?: number | null;
  modelOverride?: DistillModelSelection | null;
  streamOverride?: boolean | null;
  resendUnconfirmed?: boolean;
}

export interface DistillRefineItemActionParams {
  operationId?: string;
  itemId: string;
  decision: DistillRefineItemDecision;
  baseRevision?: number | null;
  expectedSeq?: number | null;
}

export interface DistillRefineBulkActionParams {
  operationId?: string;
  decision: DistillRefineItemDecision;
  includeDecided?: boolean;
  baseRevision?: number | null;
  expectedSeq?: number | null;
}

export interface DistillRefineRestoreParams {
  operationId?: string;
  baseRevision?: number | null;
  expectedSeq?: number | null;
  forceOverwrite?: boolean;
}

export interface DistillRefineActionResponse {
  work: DistillRefineWork;
  material?: DistillMaterial | null;
  reusedExisting: boolean;
}

export interface DistillRefineConflictInfo {
  errorCode: string | null;
  httpStatus: number | null;
  work?: DistillRefineWork | null;
  activeWork?: DistillRefineWork | null;
  currentMaterial?: DistillMaterial | null;
  currentMaterialRevision?: number | null;
  selectionSnapshot?: DistillModelSelection | null;
  hasSubsequentEdits: boolean;
}

// ---- Phase 2 Step 4: AI Material Selection (DistillSelectionModels.kt) ----

export type DistillSelectionMaterialMode = "combined" | "separate" | "assigned";

export type DistillSelectionReviewMode = "auto" | "first_only" | "every_time";

export type DistillSelectionStatus =
  | "running"
  | "pausing"
  | "paused"
  | "stopping"
  | "stopped"
  | "awaiting_review"
  | "needs_verification"
  | "needs_input"
  | "ready"
  | "handing_off"
  | "handed_off"
  | "failed";

export type DistillSelectionPhase =
  | "searching"
  | "reviewing"
  | "reading"
  | "followup_search"
  | "finalizing"
  | "done";

export type DistillSelectionCandidateOrigin =
  | "search"
  | "followup_search"
  | "expand"
  | "manual_focus"
  | "manual_added";

export type DistillSelectionCandidateStatus = "pending_review" | "approved" | "excluded";

export type DistillSelectionExclusionOrigin = "initial" | "rejected" | "shrunk" | "manual";

export type DistillSelectionReadVerification = "unread" | "verified" | "unverified";

export type DistillSelectionUnconfirmedKind =
  | "search_batch"
  | "search_clarify"
  | "distill_turn";

export type DistillSelectionStaleReason =
  | "missing"
  | "inactive"
  | "revision_changed"
  | "allowed_changed"
  | "excluded_changed"
  | "purpose_changed"
  | "text_unavailable";

export interface DistillSelectionStartRequest {
  operationId?: string;
  styleId: string;
  baseStyleRevision?: number | null;
  materials: DistillMaterialRef[];
  materialMode?: DistillSelectionMaterialMode;
  generalQuery?: string;
  blockQueries?: Record<string, string>;
  selectorModel?: DistillModelSelection | null;
  distillModel?: DistillModelSelection | null;
  reviewMode?: DistillSelectionReviewMode;
  focusRanges?: Record<string, DistillTextRange[]>;
  includeManualSamplingAsFocus?: boolean;
  targetMode?: DistillExtractTargetMode | null;
  selectedBlockIds?: string[] | null;
  templateIdOverride?: string | null;
  templateOverride?: DistillTemplate | null;
  outputFormatOverride?: DistillOutputFormat | null;
  blockOverrides?: Record<string, DistillBlockRunOverride>;
  supplementOverride?: string | null;
  batchOptions?: DistillBatchOptions;
  autoHandoff?: boolean;
}

export interface DistillSelectionCandidateAdjustment {
  candidateId: string;
  start: number;
  end: number;
}

export interface DistillSelectionManualAdd {
  materialId: string;
  start: number;
  end: number;
  blockId?: string | null;
  isFocus?: boolean;
  note?: string;
}

export interface DistillSelectionReviewAction {
  operationId?: string;
  expectedSeq?: number | null;
  approveIds?: string[] | null;
  excludeIds?: string[];
  adjustments?: DistillSelectionCandidateAdjustment[];
  focusIds?: string[];
  unfocusIds?: string[];
  manualAdditions?: DistillSelectionManualAdd[];
  switchToAuto?: boolean;
  confirmAndContinue?: boolean;
}

export interface DistillSelectionControlParams {
  operationId?: string;
  expectedSeq?: number | null;
}

export interface DistillSelectionResumeRequest {
  operationId?: string;
  expectedSeq?: number | null;
  resendUnconfirmed?: boolean;
  skipUnconfirmed?: boolean;
  selectorModelOverride?: DistillModelSelection | null;
  distillModelOverride?: DistillModelSelection | null;
}

export interface DistillSelectionUpdateQueryRequest {
  operationId?: string;
  expectedSeq?: number | null;
  generalQuery?: string | null;
  blockQueries?: Record<string, string> | null;
  manualAdditions?: DistillSelectionManualAdd[];
}

export interface DistillSelectionProceedRequest {
  operationId?: string;
  expectedSeq?: number | null;
  baseStyleRevision?: number | null;
  autoHandoff?: boolean;
}

export interface DistillSelectionReuseRequest {
  operationId?: string;
  sourceWorkId?: string;
  baseStyleRevision?: number | null;
  materials: DistillMaterialRef[];
  selectorModel?: DistillModelSelection | null;
  distillModel?: DistillModelSelection | null;
  reviewMode?: DistillSelectionReviewMode | null;
  autoHandoff?: boolean;
}

export interface DistillSelectionPreviewSource {
  materialId: string;
  revision: number;
  title: string;
  allowedChars: number;
  excludedRangeCount: number;
  focusChars: number;
  blockIds: string[];
  textAvailable: boolean;
}

export interface DistillSelectionPreview {
  styleId: string;
  materialMode: DistillSelectionMaterialMode;
  reviewMode: DistillSelectionReviewMode;
  selectorModel: DistillModelSelection;
  selectorModelReady: boolean;
  selectorErrorCode?: string | null;
  distillModel: DistillModelSelection;
  distillModelReady: boolean;
  distillErrorCode?: string | null;
  generalQuery: string;
  blockQueries: Record<string, string>;
  sources: DistillSelectionPreviewSource[];
  uncoveredBlockIds: string[];
  validationErrorCode?: string | null;
}

export interface DistillSelectionSourceSummary {
  materialId: string;
  revision: number;
  title: string;
  charLength: number;
  allowedChars: number;
  excludedChars: number;
  focusChars: number;
  searchedChars: number;
  candidateCount: number;
  approvedCount: number;
  excludedCount: number;
  verifiedReadChars: number;
  unverifiedReadChars: number;
  finalChars: number;
  blockIds: string[];
}

export interface DistillSelectionSearchRoundSummary {
  roundIndex: number;
  origin: DistillSelectionCandidateOrigin;
  blockId?: string | null;
  query: string;
  totalBatches: number;
  completedBatches: number;
  failedBatches: number;
  unconfirmedBatches: number;
  hitCount: number;
  newHitCount: number;
  usage: DistillJobUsage;
}

export interface DistillSelectionCandidate {
  id: string;
  materialId: string;
  materialTitle: string;
  blockId?: string | null;
  sectionIndex: number;
  sectionTitle: string;
  range: DistillTextRange;
  charLength: number;
  description: string;
  reasons: string[];
  origin: DistillSelectionCandidateOrigin;
  status: DistillSelectionCandidateStatus;
  isFocus: boolean;
  roundIndex: number;
  readVerification: DistillSelectionReadVerification;
}

export interface DistillSelectionExclusion {
  materialId: string;
  range: DistillTextRange;
  origin: DistillSelectionExclusionOrigin;
}

export interface DistillSelectionReadRecord {
  turnIndex: number;
  materialId: string;
  blockId?: string | null;
  candidateIds: string[];
  ranges: DistillTextRange[];
  charLength: number;
  receiptStatus: DistillReceiptStatus;
  verification: DistillSelectionReadVerification;
}

export interface DistillSelectionFinalRange {
  materialId: string;
  blockId?: string | null;
  ranges: DistillTextRange[];
  charLength: number;
}

export interface DistillSelectionProgress {
  totalSearchBatches: number;
  completedSearchBatches: number;
  searchedChapters: number;
  totalChapters: number;
  candidateCount: number;
  pendingReviewCount: number;
  approvedCount: number;
  excludedCount: number;
  readPassageCount: number;
  verifiedReadChars: number;
  unverifiedReadChars: number;
  finalChars: number;
  readTurnsCompleted: number;
  followupSearchRounds: number;
}

export interface DistillSelectionUnconfirmedStep {
  kind: DistillSelectionUnconfirmedKind;
  stepId: string;
  materialId?: string | null;
  materialTitle?: string | null;
  blockId?: string | null;
  label: string;
  errorCode?: string | null;
}

export interface DistillSelectionHandoffItem {
  materialId: string;
  styleId?: string | null;
  jobId?: string | null;
  errorCode?: string | null;
  reusedExisting: boolean;
}

export interface DistillSelectionState {
  workId: string;
  styleId: string;
  seq: number;
  status: DistillSelectionStatus;
  phase: DistillSelectionPhase;
  reviewMode: DistillSelectionReviewMode;
  materialMode: DistillSelectionMaterialMode;
  generalQuery: string;
  blockQueries: Record<string, string>;
  selectorModel: DistillModelSelection;
  distillModel: DistillModelSelection;
  pauseRequested: boolean;
  stopRequested: boolean;
  autoHandoff: boolean;
  inCurrentProcess: boolean;
  sources: DistillSelectionSourceSummary[];
  searchRounds: DistillSelectionSearchRoundSummary[];
  candidates: DistillSelectionCandidate[];
  exclusions: DistillSelectionExclusion[];
  readRecords: DistillSelectionReadRecord[];
  finalRanges: DistillSelectionFinalRange[];
  insufficientBlockIds: string[];
  progress: DistillSelectionProgress;
  selectorUsage: DistillJobUsage;
  distillUsage: DistillJobUsage;
  totalUsage: DistillJobUsage;
  unconfirmedStep?: DistillSelectionUnconfirmedStep | null;
  errorCode?: string | null;
  errorHttpStatus?: number | null;
  canRetryNonStream: boolean;
  downstreamOperationId?: string | null;
  downstreamJobs: DistillSelectionHandoffItem[];
  createdAt: number;
  updatedAt: number;
}

export interface DistillSelectionTextSegment {
  range: DistillTextRange;
  text: string;
  sectionTitle: string;
}

export interface DistillSelectionTextSlice {
  workId: string;
  materialId: string;
  candidateId?: string | null;
  segments: DistillSelectionTextSegment[];
  hasGaps: boolean;
}

export interface DistillSelectionStaleSource {
  materialId: string;
  title: string;
  frozenRevision: number;
  currentRevision?: number | null;
  reasons: DistillSelectionStaleReason[];
}

export interface DistillSelectionReuseReport {
  workId: string;
  styleId: string;
  reusable: boolean;
  validMaterialIds: string[];
  staleSources: DistillSelectionStaleSource[];
}

export interface DistillSelectionActionResponse {
  state: DistillSelectionState;
  reusedExisting: boolean;
}

export interface DistillSelectionConflictInfo {
  errorCode: string | null;
  httpStatus: number | null;
  current?: DistillSelectionState | null;
  activeWorkId?: string | null;
  currentStyleRevision?: number | null;
  currentMaterials: DistillMaterialRef[];
  selectorModel?: DistillModelSelection | null;
  distillModel?: DistillModelSelection | null;
}

// ---- Phase 2 Step 3: PDF Local OCR & Proofreading (DistillPdfModels.kt) ----

export type DistillMaterialPageStatus =
  | "pending"
  | "recognizing"
  | "recognized"
  | "corrected"
  | "failed"
  | "skipped";

export interface DistillMaterialPage {
  materialId: string;
  pageNumber: number;
  status: DistillMaterialPageStatus;
  text: string;
  lowConfidenceLines: number[];
  startOffset: number;
  endOffset: number;
  errorMessage?: string | null;
  revision: number;
  updatedAt: number;
}

export type DistillPdfOcrModelStateKind =
  | "not_installed"
  | "downloading"
  | "verifying"
  | "ready"
  | "error";

export interface DistillPdfOcrModelStatus {
  state: DistillPdfOcrModelStateKind;
  packVersion: string;
  expectedDownloadBytes: number;
  installedBytes?: number | null;
  progress: number;
  currentFileIndex: number;
  totalFiles: number;
  downloadedBytes: number;
  totalBytes: number;
  errorReason?: string | null;
  errorDetail?: string | null;
}

export type DistillPdfRunStatus =
  | "idle"
  | "running"
  | "pausing"
  | "paused"
  | "stopping"
  | "stopped"
  | "completed"
  | "failed";

export interface DistillPdfRunState {
  materialId: string;
  operationId?: string | null;
  seq: number;
  status: DistillPdfRunStatus;
  pauseRequested: boolean;
  stopRequested: boolean;
  currentPage?: number | null;
  targetPages: number[];
  completedInRun: number;
  failedInRun: number;
  skippedInRun: number;
  totalInRun: number;
  errorCode?: string | null;
  errorMessage?: string | null;
  updatedAt: number;
}

export interface DistillPdfLineBox {
  lineIndex: number;
  confidence: number;
  left: number;
  top: number;
  right: number;
  bottom: number;
}

export interface DistillPdfPageSummary {
  pageNumber: number;
  status: DistillMaterialPageStatus;
  charLength: number;
  preview: string;
  lowConfidenceCount: number;
  lowConfidenceLines: number[];
  hasAnchor: boolean;
  startOffset: number;
  endOffset: number;
  needsTextSync: boolean;
  errorMessage?: string | null;
  revision: number;
  updatedAt: number;
}

export interface DistillPdfPageDetail {
  materialId: string;
  materialRevision: number;
  originalAvailable: boolean;
  page: DistillMaterialPage;
  lowConfidenceBoxes: DistillPdfLineBox[];
  needsTextSync: boolean;
  run: DistillPdfRunState;
}

export interface DistillPdfState {
  materialId: string;
  styleId: string;
  materialRevision: number;
  materialTitle: string;
  originalAvailable: boolean;
  textAvailable: boolean;
  rangesNeedReview: boolean;
  totalPdfPages?: number | null;
  scanPageCount: number;
  pendingCount: number;
  recognizedCount: number;
  correctedCount: number;
  failedCount: number;
  skippedCount: number;
  lowConfidencePageCount: number;
  unsyncedPageCount: number;
  missingPages: number[];
  canResume: boolean;
  model: DistillPdfOcrModelStatus;
  run: DistillPdfRunState;
  pages: DistillPdfPageSummary[];
}

export type DistillPdfImageFormat = "jpeg" | "webp" | "png";

export interface DistillPdfPageImageOptions {
  maxWidth?: number;
  maxHeight?: number;
  format?: DistillPdfImageFormat;
  quality?: number;
}

export interface DistillPdfStartOcrParams {
  operationId?: string;
  pageNumbers?: number[] | null;
  retryFailedOnly?: boolean;
  includeRecognized?: boolean;
  includeCorrected?: boolean;
  lowConfidenceThreshold?: number;
}

export interface DistillPdfControlParams {
  operationId?: string;
  expectedSeq?: number | null;
}

export interface DistillPdfProofreadParams {
  operationId?: string;
  baseRevision: number;
  basePageRevision?: number | null;
  text: string;
  status?: "corrected" | "skipped";
}

export interface DistillPdfRebuildParams {
  operationId?: string;
  baseRevision?: number | null;
}

export interface DistillPdfStartOcrResponse {
  state: DistillPdfState;
  started: boolean;
  reusedExisting: boolean;
}

export interface DistillPdfProofreadResponse {
  material: DistillMaterial;
  page: DistillMaterialPage;
  state: DistillPdfState;
  reusedExisting: boolean;
}

export interface DistillPdfRebuildResponse {
  material: DistillMaterial;
  state: DistillPdfState;
  appliedPages: number;
  changed: boolean;
}

export interface DistillPdfAttachOriginalResponse {
  material: DistillMaterial;
  state: DistillPdfState;
}

export interface DistillPdfErrorInfo {
  errorCode: string | null;
  httpStatus: number | null;
  state?: DistillPdfState | null;
  model?: DistillPdfOcrModelStatus | null;
  currentMaterial?: DistillMaterial | null;
  currentPage?: DistillMaterialPage | null;
}
