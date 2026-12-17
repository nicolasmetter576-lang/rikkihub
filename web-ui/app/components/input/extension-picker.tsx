import { AppearanceIcon } from "~/components/appearance-icon";
import * as React from "react";

import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { LoaderCircle, PackageIcon } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Link } from "react-router";

import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import { CreatorSkillContext } from "~/hooks/use-creator-skill";
import { CreatorSkillRow } from "~/components/creator-skill";
import { usePickerPopover } from "~/hooks/use-picker-popover";
import { getDisplayName } from "~/lib/display";
import { extractErrorMessage } from "~/lib/error";
import { safeStringArray } from "~/lib/type-guards";
import { cn } from "~/lib/utils";
import api from "~/services/api";
import { useChatInputStore } from "~/stores";
import type { ConversationDto } from "~/types";
import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Popover, PopoverContent, PopoverTitle, PopoverTrigger } from "~/components/ui/popover";
import { skillsApi, skillsQueryKey, toggleSkillName } from "@overlay/lib/skills";
import { entryDepth, entryPlacement, isUuid, libraryAnchor, libraryEnabled } from "@overlay/lib/tavern";
import { diceEnabled, dicePosition, diceRoll, formatRoll } from "@overlay/lib/dice";
import type { Dice } from "@overlay/types/settings";
import type { LorebookSummary, PromptEntry } from "@overlay/types/tavern";

import { PickerErrorAlert } from "./picker-error-alert";

export interface ExtensionPickerButtonProps {
  disabled?: boolean;
  isCliSession?: boolean;
  className?: string;
  conversationId?: string | null;
  assistantId?: string;
  conversationModeInjectionIds?: string[];
  conversationLorebookIds?: string[];
  conversationDiceIds?: string[];
  draftKey?: string | null;
}

/** A prompt library entry as the picker lists it (picked by its UUID identifier; others cannot be selected). */
interface LibraryItem {
  id: string;
  name: string;
  enabled: boolean;
  /** Where it goes: before/after the prompt, before the chat, or in chat at a depth. */
  place: "before_system" | "after_system" | "before_history" | "in_chat";
  depth: number;
}

function getLibraryItems(source: unknown): LibraryItem[] {
  if (!Array.isArray(source)) {
    return [];
  }

  return source
    .filter((item): item is PromptEntry =>
      Boolean(item && typeof item === "object" && typeof item.identifier === "string" && isUuid(item.identifier)),
    )
    .map((entry) => ({
      id: entry.identifier,
      name: entry.name ?? "",
      enabled: libraryEnabled(entry),
      place: entryPlacement(entry) === "in_chat" ? "in_chat" : (libraryAnchor(entry) ?? "after_system"),
      depth: entryDepth(entry),
    }));
}

function getLorebooks(source: unknown): LorebookSummary[] {
  if (!Array.isArray(source)) {
    return [];
  }

  return source.filter((item): item is LorebookSummary =>
    Boolean(item && typeof item === "object" && typeof item.id === "string"),
  );
}

function getDice(source: unknown): Dice[] {
  if (!Array.isArray(source)) {
    return [];
  }

  return source.filter((item): item is Dice => Boolean(item && typeof item === "object" && typeof item.id === "string"));
}

export const EXTENSION_TABS = ["skills", "mode", "lorebook", "dice"] as const;
type ActiveTab = typeof EXTENSION_TABS[number];
export const EXTENSION_MANAGE_LINKS: Record<ActiveTab, string> = {
  skills: "/settings/skills",
  mode: "/settings/extensions?tab=library",
  lorebook: "/settings/extensions?tab=lorebook",
  dice: "/settings/extensions?tab=dice",
};

function ExtensionEmptyState({
  message,
  to,
  onNavigate,
}: {
  message: string;
  to: string;
  onNavigate: () => void;
}) {
  const { t } = useTranslation("input");
  return (
    <div className="flex flex-col items-center gap-2 px-2 py-4 text-center text-sm text-muted-foreground">
      <span>{message}</span>
      <Link to={to} className="text-xs text-primary hover:underline" onClick={onNavigate}>
        {t("injection.go_manage")}
      </Link>
    </div>
  );
}
const EMPTY_ID_LIST: string[] = [];

export function ExtensionPickerButton({
  disabled = false,
  isCliSession = false,
  className,
  conversationId = null,
  assistantId,
  conversationModeInjectionIds,
  conversationLorebookIds,
  conversationDiceIds,
  draftKey = null,
}: ExtensionPickerButtonProps) {
  const { t } = useTranslation("input");
  const { settings, currentAssistant: fallback } = useCurrentAssistant();
  const creator = React.useContext(CreatorSkillContext);
  const activity = creator?.status?.enabled ? creator.activity : null;
  const currentAssistant = conversationId ? settings?.assistants.find(item => item.id === assistantId) : fallback;
  const draftModeInjectionIds = useChatInputStore(
    React.useCallback(
      (state) =>
        draftKey ? (state.drafts[draftKey]?.modeInjectionIds ?? EMPTY_ID_LIST) : EMPTY_ID_LIST,
      [draftKey],
    ),
  );
  const draftLorebookIds = useChatInputStore(
    React.useCallback(
      (state) =>
        draftKey ? (state.drafts[draftKey]?.lorebookIds ?? EMPTY_ID_LIST) : EMPTY_ID_LIST,
      [draftKey],
    ),
  );
  const draftDiceIds = useChatInputStore(
    React.useCallback(
      (state) => (draftKey ? (state.drafts[draftKey]?.diceIds ?? EMPTY_ID_LIST) : EMPTY_ID_LIST),
      [draftKey],
    ),
  );
  const setDraftPromptInjectionIds = useChatInputStore((state) => state.setPromptInjectionIds);

  const [currentTab, setActiveTab] = React.useState<ActiveTab>("skills");
  const tabContent = React.useRef<HTMLDivElement>(null);

  const canUse = Boolean(settings && currentAssistant && !disabled);
  const { error, setError, popoverProps } = usePickerPopover(canUse);
  const queryClient = useQueryClient();
  // Skills live on disk, not in settings; the list refreshes on focus like the settings page.
  const skillsQuery = useQuery({
    queryKey: skillsQueryKey,
    queryFn: skillsApi.list,
    enabled: Boolean(settings && currentAssistant),
    staleTime: 30_000,
  });
  const skills = skillsQuery.data ?? [];
  const skillNameSet = React.useMemo(() => new Set(skills.map((skill) => skill.name)), [skills]);
  const selectedSkillNames = React.useMemo(
    () => safeStringArray(currentAssistant?.enabledSkills).filter((name) => skillNameSet.has(name)),
    [currentAssistant?.enabledSkills, skillNameSet],
  );

  const modeInjections = React.useMemo(
    () => getLibraryItems(settings?.promptLibrary),
    [settings?.promptLibrary],
  );
  const lorebooks = React.useMemo(() => getLorebooks(settings?.lorebooks), [settings?.lorebooks]);
  const dice = React.useMemo(() => getDice(settings?.dice), [settings?.dice]);
  const modeInjectionIdSet = React.useMemo(
    () => new Set(modeInjections.map((item) => item.id)),
    [modeInjections],
  );
  const lorebookIdSet = React.useMemo(() => new Set(lorebooks.map((item) => item.id)), [lorebooks]);
  const diceIdSet = React.useMemo(() => new Set(dice.map((item) => item.id)), [dice]);
  const assistantModeInjectionIds = React.useMemo(
    () => safeStringArray(currentAssistant?.libraryEntryIds),
    [currentAssistant?.libraryEntryIds],
  );
  const assistantLorebookIds = React.useMemo(
    () => safeStringArray(currentAssistant?.lorebookIds),
    [currentAssistant?.lorebookIds],
  );
  const assistantDiceIds = React.useMemo(
    () => safeStringArray(currentAssistant?.diceIds),
    [currentAssistant?.diceIds],
  );
  const useConversationInjections = currentAssistant?.allowConversationPromptInjection === true;
  const selectedModeInjectionIds = React.useMemo(
    () =>
      useConversationInjections
        ? safeStringArray(conversationModeInjectionIds ?? draftModeInjectionIds)
        : assistantModeInjectionIds,
    [
      assistantModeInjectionIds,
      conversationModeInjectionIds,
      draftModeInjectionIds,
      useConversationInjections,
    ],
  );
  const selectedLorebookIds = React.useMemo(
    () =>
      useConversationInjections
        ? safeStringArray(conversationLorebookIds ?? draftLorebookIds)
        : assistantLorebookIds,
    [assistantLorebookIds, conversationLorebookIds, draftLorebookIds, useConversationInjections],
  );
  const selectedDiceIds = React.useMemo(
    () =>
      useConversationInjections ? safeStringArray(conversationDiceIds ?? draftDiceIds) : assistantDiceIds,
    [assistantDiceIds, conversationDiceIds, draftDiceIds, useConversationInjections],
  );

  const selectedCount =
    selectedModeInjectionIds.length +
    selectedLorebookIds.length +
    selectedSkillNames.length +
    selectedDiceIds.filter((id) => diceIdSet.has(id)).length;
  React.useEffect(() => {
    if (!canUse) {
      popoverProps.onOpenChange(false);
    }
  }, [canUse]);

  const updateAssistantExtensionsMutation = useMutation({
    mutationFn: ({
      assistantId,
      modeInjectionIds,
      lorebookIds,
      diceIds,
    }: {
      assistantId: string;
      modeInjectionIds: string[];
      lorebookIds: string[];
      diceIds: string[];
      key: string;
    }) =>
      api.post<{ status: string }>("settings/assistant/injections", {
        assistantId,
        modeInjectionIds,
        lorebookIds,
        diceIds,
        quickMessageIds: null,
      }),
    onError: (updateError) => {
      setError(extractErrorMessage(updateError, t("injection.update_failed")));
    },
    onSuccess: () => setError(null),
  });

  const updateConversationInjectionsMutation = useMutation({
    mutationFn: ({
      conversationId,
      modeInjectionIds,
      lorebookIds,
      diceIds,
    }: {
      conversationId: string;
      modeInjectionIds: string[];
      lorebookIds: string[];
      diceIds: string[];
      key: string;
    }) =>
      api.post<ConversationDto>(`conversations/${conversationId}/injections`, {
        modeInjectionIds,
        lorebookIds,
        diceIds,
      }),
    onError: (updateError) => {
      setError(extractErrorMessage(updateError, t("injection.update_failed")));
    },
    onSuccess: () => setError(null),
  });

  const updateSkillsMutation = useMutation({
    mutationFn: ({
      assistantId,
      enabledSkills,
    }: {
      assistantId: string;
      enabledSkills: string[];
      key: string;
    }) => skillsApi.setAssistantSkills(assistantId, enabledSkills),
    onError: (updateError) => {
      setError(extractErrorMessage(updateError, t("injection.skills_update_failed")));
    },
    onSuccess: () => {
      setError(null);
      void queryClient.invalidateQueries({ queryKey: skillsQueryKey, exact: true });
    },
  });

  const isUpdating =
    updateAssistantExtensionsMutation.isPending ||
    updateConversationInjectionsMutation.isPending ||
    updateSkillsMutation.isPending;

  /** The prompt library entries, lorebooks and dice the chat uses: the conversation's own selection, or the assistant's. */
  const updatePromptInjections = React.useCallback(
    (key: string, change: { modeInjectionIds?: string[]; lorebookIds?: string[]; diceIds?: string[] }) => {
      const ids = {
        modeInjectionIds:
          change.modeInjectionIds ?? selectedModeInjectionIds.filter((item) => modeInjectionIdSet.has(item)),
        lorebookIds: change.lorebookIds ?? selectedLorebookIds.filter((item) => lorebookIdSet.has(item)),
        diceIds: change.diceIds ?? selectedDiceIds.filter((item) => diceIdSet.has(item)),
      };
      if (useConversationInjections) {
        if (conversationId) {
          updateConversationInjectionsMutation.mutate({ conversationId, ...ids, key });
        } else if (draftKey) {
          setDraftPromptInjectionIds(draftKey, ids);
          setError(null);
        }
        return;
      }

      updateAssistantExtensionsMutation.mutate({ assistantId: currentAssistant!.id, ...ids, key });
    },
    [
      currentAssistant,
      conversationId,
      diceIdSet,
      draftKey,
      lorebookIdSet,
      modeInjectionIdSet,
      selectedDiceIds,
      selectedLorebookIds,
      selectedModeInjectionIds,
      setDraftPromptInjectionIds,
      setError,
      updateAssistantExtensionsMutation,
      updateConversationInjectionsMutation,
      useConversationInjections,
    ],
  );

  const handleToggleModeInjection = React.useCallback(
    (id: string, checked: boolean) => {
      if (!canUse || !currentAssistant) return;
      const nextIds = new Set(
        selectedModeInjectionIds.filter((item) => modeInjectionIdSet.has(item)),
      );
      if (checked) nextIds.add(id);
      else nextIds.delete(id);
      updatePromptInjections(`mode:${id}`, { modeInjectionIds: Array.from(nextIds) });
    },
    [canUse, currentAssistant, modeInjectionIdSet, selectedModeInjectionIds, updatePromptInjections],
  );

  const handleToggleLorebook = React.useCallback(
    (id: string, checked: boolean) => {
      if (!canUse || !currentAssistant) return;
      const nextIds = new Set(selectedLorebookIds.filter((item) => lorebookIdSet.has(item)));
      if (checked) nextIds.add(id);
      else nextIds.delete(id);
      updatePromptInjections(`lorebook:${id}`, { lorebookIds: Array.from(nextIds) });
    },
    [canUse, currentAssistant, lorebookIdSet, selectedLorebookIds, updatePromptInjections],
  );

  const handleToggleDice = React.useCallback(
    (id: string, checked: boolean) => {
      if (!canUse || !currentAssistant) return;
      const nextIds = new Set(selectedDiceIds.filter((item) => diceIdSet.has(item)));
      if (checked) nextIds.add(id);
      else nextIds.delete(id);
      // keep the library order (it is the priority)
      updatePromptInjections(`dice:${id}`, { diceIds: dice.map((item) => item.id).filter((item) => nextIds.has(item)) });
    },
    [canUse, currentAssistant, dice, diceIdSet, selectedDiceIds, updatePromptInjections],
  );

  const handleToggleSkill = (name: string, checked: boolean) => {
    if (!canUse || !currentAssistant) return;
    updateSkillsMutation.mutate({
      assistantId: currentAssistant.id,
      enabledSkills: toggleSkillName(selectedSkillNames, skillNameSet, name, checked),
      key: `skill:${name}`,
    });
  };

  return (
    <Popover open={popoverProps.open} onOpenChange={open => {
      if (open) setActiveTab("skills");
      popoverProps.onOpenChange(open);
    }}>
      <PopoverTrigger asChild>
        <Button
          type="button"
          aria-label={activity ? `${t("injection.title")} · ${t(`common:creator_skill.state.${activity}`)}` : t("injection.title")}
          title={t("injection.title")}
          variant="ghost"
          size="sm"
          disabled={!canUse || isUpdating}
          className={cn(
            "group/extensions h-8 rounded-full px-2 text-muted-foreground hover:text-foreground motion-reduce:transition-none",
            (selectedCount > 0 || activity) && "text-primary hover:bg-primary/10",
            className,
          )}
        >
          {isUpdating || activity === "running" ? (
            <LoaderCircle className="size-4 animate-spin motion-reduce:animate-none" />
          ) : (
            <AppearanceIcon slot="tool/box" fallback={PackageIcon}
              className="size-4 motion-safe:transition-transform motion-safe:group-active/extensions:scale-90" />
          )}
          {selectedCount > 0 ? (
            <span className="rounded-full bg-primary/10 px-1.5 py-0.5 text-[10px] text-primary">
              {selectedCount}
            </span>
          ) : null}
        </Button>
      </PopoverTrigger>

      <PopoverContent
        side="top"
        align="end"
        sideOffset={8}
        className={cn(
          "w-[min(92vw,20rem)] max-h-[var(--radix-popover-content-available-height)] overflow-y-auto space-y-3 p-4",
          "data-[state=open]:duration-170 data-[state=closed]:duration-110 ease-out",
          "motion-reduce:animate-none! motion-reduce:**:animate-none! motion-reduce:**:transition-none!",
        )}
      >
        <PopoverTitle className="text-sm">{t("injection.title")}</PopoverTitle>

        <div className="space-y-3">
          <PickerErrorAlert error={error} />

          <div className="bg-muted flex flex-wrap rounded-xl p-1" role="tablist">
            {EXTENSION_TABS.map((tab) => (
              <button
                key={tab}
                type="button"
                role="tab"
                aria-selected={currentTab === tab}
                className={cn(
                  "rounded-full px-3 py-1 text-xs transition ease-out motion-safe:active:scale-95",
                  currentTab === tab
                    ? "bg-background text-foreground shadow-sm"
                    : "text-muted-foreground",
                )}
                onClick={() => {
                  if (currentTab === tab) return;
                  setActiveTab(tab);
                  if (window.matchMedia("(prefers-reduced-motion: no-preference)").matches) {
                    const offset = EXTENSION_TABS.indexOf(tab) > EXTENSION_TABS.indexOf(currentTab) ? 6 : -6;
                    tabContent.current?.animate(
                      [{ opacity: 0.65, transform: `translateX(${offset}px)` }, { opacity: 1, transform: "none" }],
                      { duration: 160, easing: "cubic-bezier(.2,.8,.2,1)" },
                    );
                  }
                }}
              >
                {t(`injection.tab_${tab}`)}
              </button>
            ))}
          </div>

          <div ref={tabContent} className="max-h-64 overflow-y-auto">
            {currentTab === "skills" && <CreatorSkillRow onOpen={() => popoverProps.onOpenChange(false)} />}
            {currentTab === "skills" ? (
              skills.length > 0 ? (
                <div className="space-y-2">
                  {skills.map((skill) => {
                    const checked = selectedSkillNames.includes(skill.name);
                    const switching =
                      updateSkillsMutation.isPending &&
                      updateSkillsMutation.variables?.key === `skill:${skill.name}`;

                    return (
                      <label
                        key={skill.name}
                        className={cn(
                          "flex cursor-pointer items-center gap-2 rounded-lg px-2 py-2 transition hover:bg-muted",
                          checked && "bg-primary/5",
                        )}
                      >
                        {switching ? (
                          <LoaderCircle className="size-4 animate-spin" />
                        ) : (
                          <Checkbox
                            checked={checked}
                            disabled={disabled || isUpdating}
                            onCheckedChange={(nextChecked) => {
                              handleToggleSkill(skill.name, Boolean(nextChecked));
                            }}
                          />
                        )}
                        <div className="min-w-0">
                          <div className="truncate text-sm font-medium">{skill.name}</div>
                          {skill.description ? (
                            <div className="text-muted-foreground mt-0.5 line-clamp-1 text-xs">
                              {skill.description}
                            </div>
                          ) : null}
                        </div>
                      </label>
                    );
                  })}
                </div>
              ) : (
                <ExtensionEmptyState
                  message={t("injection.empty_skills")}
                  to={EXTENSION_MANAGE_LINKS.skills}
                  onNavigate={() => popoverProps.onOpenChange(false)}
                />
              )
            ) : currentTab === "mode" ? (
              <>
                {isCliSession ? (
                  <p
                    className="mb-2 rounded-md border bg-muted/40 px-2.5 py-1.5 text-xs text-muted-foreground"
                    data-testid="cli-mode-plain-text-hint"
                  >
                    {t("injection.cli_mode_plain_text_hint")}
                  </p>
                ) : null}
                {modeInjections.length > 0 ? (
                <div className="space-y-2">
                  {modeInjections.map((item) => {
                    const checked = selectedModeInjectionIds.includes(item.id);
                    const switching =
                      useConversationInjections && conversationId != null
                        ? updateConversationInjectionsMutation.isPending &&
                          updateConversationInjectionsMutation.variables?.key === `mode:${item.id}`
                        : updateAssistantExtensionsMutation.isPending &&
                          updateAssistantExtensionsMutation.variables?.key === `mode:${item.id}`;

                    return (
                      <label
                        key={item.id}
                        className={cn(
                          "flex cursor-pointer items-center gap-2 rounded-lg px-2 py-2 transition hover:bg-muted",
                          checked && "bg-primary/5",
                        )}
                      >
                        {switching ? (
                          <LoaderCircle className="size-4 animate-spin" />
                        ) : (
                          <Checkbox
                            checked={checked}
                            disabled={disabled || isUpdating}
                            onCheckedChange={(nextChecked) => {
                              handleToggleModeInjection(item.id, Boolean(nextChecked));
                            }}
                          />
                        )}
                        <div className="min-w-0">
                          <div className="truncate text-sm font-medium">
                            {getDisplayName(item.name, t("injection.unnamed_mode"))}
                          </div>
                          <div className="text-muted-foreground mt-0.5 text-xs">
                            {item.place === "in_chat"
                              ? t("injection.place_in_chat", { depth: item.depth })
                              : t(`injection.place_${item.place}`)}
                            {item.enabled === false ? ` · ${t("injection.disabled")}` : ""}
                          </div>
                        </div>
                      </label>
                    );
                  })}
                </div>
              ) : (
                <ExtensionEmptyState
                  message={t("injection.empty_mode")}
                  to={EXTENSION_MANAGE_LINKS.mode}
                  onNavigate={() => popoverProps.onOpenChange(false)}
                />
              )}
              </>
            ) : currentTab === "dice" ? (
              dice.length > 0 ? (
                <div className="space-y-2">
                  {dice.map((item) => {
                    const checked = selectedDiceIds.includes(item.id);
                    const switching =
                      useConversationInjections && conversationId != null
                        ? updateConversationInjectionsMutation.isPending &&
                          updateConversationInjectionsMutation.variables?.key === `dice:${item.id}`
                        : updateAssistantExtensionsMutation.isPending &&
                          updateAssistantExtensionsMutation.variables?.key === `dice:${item.id}`;

                    return (
                      <label
                        key={item.id}
                        className={cn(
                          "flex cursor-pointer items-center gap-2 rounded-lg px-2 py-2 transition hover:bg-muted",
                          checked && "bg-primary/5",
                        )}
                      >
                        {switching ? (
                          <LoaderCircle className="size-4 animate-spin" />
                        ) : (
                          <Checkbox
                            checked={checked}
                            disabled={disabled || isUpdating}
                            onCheckedChange={(nextChecked) => {
                              handleToggleDice(item.id, Boolean(nextChecked));
                            }}
                          />
                        )}
                        <div className="min-w-0">
                          <div className="truncate text-sm font-medium">
                            {getDisplayName(item.name, t("injection.unnamed_dice"))}
                          </div>
                          <div className="text-muted-foreground mt-0.5 line-clamp-1 text-xs">
                            {formatRoll(diceRoll(item))} · {t(`injection.dice_position_${dicePosition(item)}`)}
                            {diceEnabled(item) ? "" : ` · ${t("injection.disabled")}`}
                          </div>
                        </div>
                      </label>
                    );
                  })}
                </div>
              ) : (
                <ExtensionEmptyState
                  message={t("injection.empty_dice")}
                  to={EXTENSION_MANAGE_LINKS.dice}
                  onNavigate={() => popoverProps.onOpenChange(false)}
                />
              )
            ) : lorebooks.length > 0 ? (
              <div className="space-y-2">
                {lorebooks.map((item) => {
                  const checked = selectedLorebookIds.includes(item.id);
                  const switching =
                    useConversationInjections && conversationId != null
                      ? updateConversationInjectionsMutation.isPending &&
                        updateConversationInjectionsMutation.variables?.key ===
                          `lorebook:${item.id}`
                      : updateAssistantExtensionsMutation.isPending &&
                        updateAssistantExtensionsMutation.variables?.key === `lorebook:${item.id}`;

                  return (
                    <label
                      key={item.id}
                      className={cn(
                        "flex cursor-pointer items-center gap-2 rounded-lg px-2 py-2 transition hover:bg-muted",
                        checked && "bg-primary/5",
                      )}
                    >
                      {switching ? (
                        <LoaderCircle className="size-4 animate-spin" />
                      ) : (
                        <Checkbox
                          checked={checked}
                          disabled={disabled || isUpdating}
                          onCheckedChange={(nextChecked) => {
                            handleToggleLorebook(item.id, Boolean(nextChecked));
                          }}
                        />
                      )}
                      <div className="min-w-0">
                        <div className="truncate text-sm font-medium">
                          {getDisplayName(item.name, t("injection.unnamed_lorebook"))}
                        </div>
                        <div className="text-muted-foreground mt-0.5 line-clamp-1 text-xs">
                          {t("injection.entries_count", { count: item.entryCount })}
                          {typeof item.description === "string" && item.description.trim().length > 0
                            ? ` · ${item.description}`
                            : ""}
                        </div>
                        {item.enabled === false ? (
                          <div className="text-muted-foreground mt-0.5 text-xs">
                            {t("injection.disabled")}
                          </div>
                        ) : null}
                      </div>
                    </label>
                  );
                })}
              </div>
            ) : (
              <ExtensionEmptyState
                message={t("injection.empty_lorebook")}
                to={EXTENSION_MANAGE_LINKS.lorebook}
                onNavigate={() => popoverProps.onOpenChange(false)}
              />
            )}
          </div>
        </div>
      </PopoverContent>
    </Popover>
  );
}
