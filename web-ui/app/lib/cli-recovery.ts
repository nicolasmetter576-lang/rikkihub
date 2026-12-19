import type { ModelChoice } from "@overlay/types/settings";

export type CliFailure = {
  id: string;
  code: "CLI_TOOLS_UNAVAILABLE" | "CLI_INPUT_TOO_LARGE" | "CLI_OCR_FAILED" | "CLI_HANDOFF_FAILED";
  message: string;
  canSendWithoutTools?: boolean;
  toolCount?: number;
  actualBytes?: number;
  limitBytes?: number;
};

export interface RefineProgress {
  messageId: string;
  batch: number;
  batches: number;
  sentences: number;
  total: number;
  hasTools: boolean;
  notice?: string | null;
  active?: boolean;
}

export function recoveryActions(error: CliFailure) {
  switch (error.code) {
    case "CLI_TOOLS_UNAVAILABLE":
      return error.canSendWithoutTools ? ["pure", "switch"] as const : ["switch"] as const;
    case "CLI_INPUT_TOO_LARGE":
      return ["summarize", "recent", "switch"] as const;
    case "CLI_OCR_FAILED":
      return ["retryOcr", "offline", "vision", "text"] as const;
    case "CLI_HANDOFF_FAILED":
      return ["retry"] as const;
  }
}

export type RecoveryAction = ReturnType<typeof recoveryActions>[number];

export function recoveryBody(messageId: string, action: Exclude<RecoveryAction, "switch" | "summarize">,
  pure: boolean, choice?: ModelChoice) {
  const ocrRecovery = action === "offline" ? "offline" : action === "text" ? "text_only" :
    action === "vision" ? { modelId: choice?.modelId, effort: choice?.cliEffort ?? null } : undefined;
  return { messageId, ...(pure || action === "pure" ? { pureTextWithoutTools: true } : {}),
    ...(action === "recent" && { recentOnly: true }), ...(ocrRecovery && { ocrRecovery }) };
}

export function sendRecovery(pure: boolean, answer: boolean, preview: string | undefined, agent: string, freehand: boolean) {
  return pure && answer && !preview && !agent && !freehand ? { pureTextWithoutTools: true } : undefined;
}
