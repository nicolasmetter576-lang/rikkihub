import type {
  DistillMaterial,
  DistillMaterialRef,
  DistillModelSelection,
  DistillStartJobRequest,
  DistillTemplateBlock,
} from "@overlay/lib/distill-types";

/** Initial tab/mode when opening the Markdown export & AI refine dialog. */
export type DistillMarkdownRefineMode = "export" | "refine";

/** Processing mode shown when two or more materials are active. */
export type DistillMultiMaterialMode = "combined" | "separate" | "assigned";

/**
 * Frozen context produced by the host after flushing all pending style/material edits
 * immediately prior to starting an AI selection work.
 */
export interface DistillAiSelectionStartContext {
  styleId: string;
  styleRevision: number;
  materials: DistillMaterial[];
  materialRefs: DistillMaterialRef[];
  materialMode: DistillMultiMaterialMode;
  targetBlocks: DistillTemplateBlock[];
  startJobRequest: DistillStartJobRequest;
}

export interface DistillPdfProofreadDialogProps {
  open: boolean;
  material: DistillMaterial | null;
  initialPage?: number | null;
  onOpenChange: (open: boolean) => void;
  onMaterialUpdated: (material: DistillMaterial) => void;
}

export interface DistillMarkdownRefineDialogProps {
  open: boolean;
  styleId: string | null;
  material: DistillMaterial | null;
  selectedSectionIndices: number[];
  initialMode: DistillMarkdownRefineMode;
  defaultModel: DistillModelSelection | null;
  onOpenChange: (open: boolean) => void;
  onMaterialUpdated: (material: DistillMaterial) => void;
}

export interface DistillAiSelectionStatusBannerProps {
  styleId: string;
  onOpenSelection: (workId: string) => void;
  onStartExtractionWithWork: (selectionWorkId: string) => void;
  onDownstreamJobStarted?: (jobId: string, targetStyleId: string) => void;
}

export interface DistillAiSelectionDialogProps {
  open: boolean;
  styleId: string | null;
  materials: DistillMaterial[];
  materialMode: DistillMultiMaterialMode;
  targetBlocks: DistillTemplateBlock[];
  extractionModel: DistillModelSelection | null;
  initialWorkId?: string | null;
  onOpenChange: (open: boolean) => void;
  onFlushBeforeStart: () => Promise<DistillAiSelectionStartContext | null>;
  onStartExtractionWithWork: (selectionWorkId: string) => void;
  onDownstreamJobStarted: (jobId: string, targetStyleId: string) => void;
}
