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

export type DistillTier = "brief" | "detailed";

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
  createdAt: number;
  updatedAt: number;
}

export interface DistillConfig {
  defaultTemplateId: string;
  defaultOutputFormat: DistillOutputFormat;
  defaultModel?: DistillModelSelection | null;
  lastMergeAssistantId?: string | null;
  mobileLibraryColumns: number;
  webLibraryColumns: number;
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

export interface DistillAdoptItemSelection {
  itemId: string;
  targetBlockId?: string | null;
  overrideContent?: string | null;
  overrideTitle?: string | null;
  createNewBlock?: boolean;
}

export interface DistillAdoptCandidateRequest {
  operationId: string;
  styleId: string;
  candidateId: string;
  selections: DistillAdoptItemSelection[];
  forceOverwriteItemIds?: string[];
  createBackupVersion?: boolean;
}

export interface DistillAdoptConflict {
  itemId: string;
  targetBlockId: string;
  baseContent?: string | null;
  currentContent: string;
  candidateContent: string;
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
}

export interface DistillPreviewResponse {
  target: "model" | "assistant";
  modelPreview?: DistillModelPreview | null;
  assistantPreview?: DistillAssistantPreview | null;
}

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
  itemKey: string;
  selected?: boolean | null;
  resolution?: DistillMergeConflictResolution | null;
  literalText?: boolean | null;
}

export interface DistillMergeLayoutSlot {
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
export type DistillWorkspaceTab = "source" | "style";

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

// ---- Phase 2 Step 1: DistillMaterial.kt ----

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
}

export type DistillMaterialEdit =
  | { type: "select"; sections: number[] }
  | { type: "rename"; title: string }
  | { type: "rename_section"; section: number; title: string }
  | { type: "split"; offset: number; title?: string }
  | { type: "merge_up"; section: number };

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
