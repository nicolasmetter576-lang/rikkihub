import * as React from "react";

import type { DistillStyleSummary } from "@overlay/lib/distill-types";
import type {
  ForgeCommand,
  ForgeDraft,
  ForgeStep,
  ForgeWorkBindings,
} from "@overlay/lib/distill-session";
import {
  BranchWorkspace,
  CondenseWorkspace,
  ExtractWorkspace,
  FeedbackWorkspace,
  GeneralizeWorkspace,
  HeartWorkspace,
} from "./forge-work-creation";
import {
  BlendWorkspace,
  CompareWorkspace,
  TemperWorkspace,
} from "./forge-work-review";
import { tx } from "./forge-work-shared";

export interface ForgeWorkbenchProps {
  method: string;
  draft: ForgeDraft;
  onChange: (draft: ForgeDraft) => void;
  styles: readonly DistillStyleSummary[];
  steps: readonly ForgeStep[];
  busy: boolean;
  onCommand: (verb: string, cmd: Partial<ForgeCommand>) => void;
  onExtract: () => void;
  onFreeBlend: () => void;
  onTrial: (styleId: string) => void;
  zh: boolean;
  ui: ForgeWorkBindings;
}

export function ForgeWorkbench({
  method,
  draft,
  onChange,
  styles,
  steps,
  busy,
  onCommand,
  onExtract,
  onFreeBlend,
  onTrial,
  zh,
  ui,
}: ForgeWorkbenchProps) {
  const shared = {
    draft,
    styles,
    steps,
    busy,
    zh,
    onChange,
    onCommand,
    onExtract,
    onFreeBlend,
    onTrial,
    ui,
  };

  let body: React.ReactNode;
  switch (method) {
    case "heart":
      body = <HeartWorkspace {...shared} />;
      break;
    case "extract":
      body = <ExtractWorkspace {...shared} />;
      break;
    case "blend":
      body = <BlendWorkspace {...shared} />;
      break;
    case "condense":
      body = <CondenseWorkspace {...shared} />;
      break;
    case "generalize":
      body = <GeneralizeWorkspace {...shared} />;
      break;
    case "branch":
      body = <BranchWorkspace {...shared} />;
      break;
    case "feedback":
      body = <FeedbackWorkspace {...shared} />;
      break;
    case "compare":
      body = <CompareWorkspace {...shared} />;
      break;
    case "temper":
      body = <TemperWorkspace {...shared} />;
      break;
    default:
      body = (
        <div className="rounded-lg border border-dashed bg-muted/20 px-4 py-8 text-center text-sm text-muted-foreground">
          {tx(
            zh,
            `暂不支持的炼法：${method}`,
            `Unsupported forge method: ${method}`,
          )}
        </div>
      );
      break;
  }

  return (
    <div className="min-w-0 w-full space-y-4 pb-6 [overflow-wrap:anywhere]">
      {body}
    </div>
  );
}
