import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { subscribeToEvent } from "~/services/events";
import api from "~/services/api";
import type { CreatorDiffLine } from "~/lib/creator-proposals";

export interface CreatorProposal {
  id: string;
  digest: string;
  status: string;
  title: string;
  risk: string;
  count: number;
  expiresAt: number;
  diff: CreatorDiffLine[];
  individual: boolean;
  canApply: boolean;
  reason: string;
  undoOf?: string | null;
}

export interface CreatorDraft {
  id: string;
  assistantId: string;
  conversationId: string;
  branch: string;
  targetId: string;
  modelId: string;
  prompt: string;
  quote: string;
}

interface RecordSummary {
  id: string;
  assistantId: string;
  conversationId: string;
  branch: string;
  status: string;
  updatedAt: number;
  revision: number;
}

export interface CreatorRecord extends RecordSummary, CreatorDraft {
  progress: string;
  permission: string;
  reply: string;
  error: string;
  canRestore: boolean;
  proposals: CreatorProposal[];
}

export interface CreatorSkillStatus {
  enabled: boolean;
  access: boolean;
  legacyVisible: boolean;
  revision: number;
  records: RecordSummary[];
}

const creatorSkillKey = ["creator-skill"] as const;

export function useCreatorSkillStatus() {
  const client = useQueryClient();
  const query = useQuery({
    queryKey: creatorSkillKey,
    queryFn: ({ signal }) => api.get<CreatorSkillStatus>("creator/skill/status", { signal }),
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: "always",
  });
  React.useEffect(() => subscribeToEvent("creator_skill_changed", () => {
    void client.invalidateQueries({ queryKey: creatorSkillKey });
  }), [client]);
  return query;
}

export function useCreatorAction() {
  const client = useQueryClient();
  return React.useCallback(async (action: {
    action: string;
    id?: string;
    revision?: number;
    selected?: Record<string, string>;
  }) => {
    const result = await api.post<{ status: CreatorSkillStatus; record: CreatorRecord | null }>(
      "creator/skill", action, { retry: 0, timeout: 90_000 },
    );
    client.setQueryData<CreatorSkillStatus>(creatorSkillKey, old =>
      old && old.revision > result.status.revision ? old : result.status);
    return result.record;
  }, [client]);
}

export interface CreatorLaunch {
  quote?: string;
  mode?: "new" | "history";
}

export const CreatorQuoteContext = React.createContext<((text: string) => void) | null>(null);

export const CreatorSkillContext = React.createContext<{
  status?: CreatorSkillStatus;
  activity?: string;
  open: (launch?: CreatorLaunch) => void;
  toggle: () => void;
  toggling: boolean;
} | null>(null);
