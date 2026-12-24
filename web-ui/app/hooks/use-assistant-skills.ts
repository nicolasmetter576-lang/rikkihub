import { useMutation, useMutationState, useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { skillsApi, skillsQueryKey, toggleSkillName } from "@overlay/lib/skills";
import { extractErrorMessage } from "~/lib/error";
import { hasLoadedCapability } from "~/lib/runtime-capabilities";
import { safeStringArray } from "~/lib/type-guards";
import { useSettingsStore } from "~/stores";
import type { AssistantProfile } from "~/types";

interface Toggle {
  assistantId: string;
  name: string;
  enabled: boolean;
}

export function useAssistantSkills(assistant: AssistantProfile | null | undefined) {
  const { t } = useTranslation("input");
  const client = useQueryClient();
  const skillsEnabled = useSettingsStore((state) => hasLoadedCapability(state.settings, "skills"));
  const id = assistant?.id;
  const list = useQuery({
    queryKey: skillsQueryKey,
    queryFn: skillsApi.list,
    enabled: skillsEnabled && !!id,
    retry: false,
  });
  const skills = list.data;
  const mutationKey = ["assistant-skills", id];
  const pending = useMutationState({
    filters: { mutationKey, status: "pending" },
    select: (mutation) => mutation.state.variables as Toggle,
  });
  const update = useMutation({
    mutationKey,
    scope: { id: `assistant-skills:${id}` },
    mutationFn: async ({ assistantId, name, enabled }: Toggle) => {
      const current = useSettingsStore.getState().settings?.assistants.find((item) => item.id === assistantId);
      const saved = await skillsApi.setAssistantSkill(assistantId, name, enabled);
      // An SSE snapshot received during the save supersedes the HTTP response.
      useSettingsStore.setState((state) => {
        const settings = state.settings;
        if (!settings || !current || !settings.assistants.includes(current)) return state;
        const assistants = settings.assistants.map((item) =>
          item === current ? { ...item, enabledSkills: saved.enabledSkills } : item,
        );
        return { settings: { ...settings, assistants } };
      });
      if (enabled && !saved.enabledSkills?.includes(name)) throw new Error(t("settings:assistants.skills.missing", { name }));
    },
    onError: (error) => { toast.error(extractErrorMessage(error, t("injection.skills_update_failed"))); },
    onSettled: () => { void client.invalidateQueries({ queryKey: skillsQueryKey, exact: true }); },
  });
  const available = new Set(skills?.map((skill) => skill.name));
  const selected = pending.reduce(
    (names, { name, enabled }) => toggleSkillName(names, available, name, enabled),
    safeStringArray(assistant?.enabledSkills).filter((name) => available.has(name)),
  );
  return { skills, list, selected, toggle: (name: string, enabled: boolean) => update.mutate({ assistantId: id!, name, enabled }) };
}
