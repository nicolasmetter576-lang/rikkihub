import { choiceDetails, useCliTitleFailures } from "~/lib/cli-models";
import { useSettingsStore } from "~/stores/settings";
import * as React from "react";

import dayjs from "dayjs";
import type { TFunction } from "i18next";
import { toast } from "sonner";
import {
  Check,
  ChevronUp,
  Folder,
  FolderInput,
  FolderPlus,
  Globe,
  HardDrive,
  FolderOpen,
  Laptop,
  Languages,
  Moon,
  MoreHorizontal,
  MoveRight,
  Palette,
  PanelLeftClose,
  PanelLeftOpen,
  ArrowUp,
  Pencil,
  Pin,
  PinOff,
  Plus,
  RefreshCw,
  LogOut,
  Settings,
  FolderKanban,
  Sun,
  SwatchBook,
  Trash2,
  UsersRound,
} from "lucide-react";
import { Link } from "react-router";
import { useTranslation } from "react-i18next";

import { InfiniteScrollArea } from "~/components/extended/infinite-scroll-area";
import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { ButtonGroup } from "~/components/ui/button-group";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
  DropdownMenuSub,
  DropdownMenuSubContent,
  DropdownMenuSubTrigger,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { Input } from "~/components/ui/input";
import {
  Sidebar,
  SidebarContent,
  SidebarFooter,
  SidebarGroup,
  SidebarMenu,
  SidebarMenuAction,
  SidebarMenuButton,
  SidebarMenuItem,
  SidebarRail,
  useSidebar,
} from "~/components/ui/sidebar";
import { UIAvatar } from "~/components/ui/ui-avatar";
import {
  useTheme,
  type ColorTheme,
  type CustomThemeCss,
  type Theme,
} from "~/components/theme-provider";
import { CharacterPickerButton, FavoriteCharacterStrip } from "~/components/character-picker";
import { ConversationFavoritesButton } from "~/components/conversation-favorites-button";
import { ConversationSearchButton, formatRelativeTime } from "~/components/conversation-search-button";
import {
  SIDEBAR_ICON_MODE_BUTTON_CLASS,
  SIDEBAR_ICON_MODE_HIDDEN_CLASS,
  SidebarIconTooltip,
} from "~/components/sidebar-icon-mode";
import { ConversationRail } from "~/components/conversation-rail";
import { AppearanceIcon } from "~/components/appearance-icon";
import { LazyBoundary } from "~/components/lazy-boundary";

const AppearanceDialog = React.lazy(() =>
  import("~/components/appearance-dialog").then((m) => ({ default: m.AppearanceDialog })),
);
const CustomThemeDialog = React.lazy(() =>
  import("~/components/custom-theme-dialog").then((m) => ({ default: m.CustomThemeDialog })),
);
const APPEARANCE_I18N_NAMESPACES = ["settings"] as const;
import { useHorizontalWheelScroll } from "~/hooks/use-horizontal-wheel-scroll";
import { getAssistantDisplayName } from "~/lib/display";
import { switchI18nLanguage } from "~/i18n";
import { hasCapability, hasLoadedCapability, isDistillAvailable } from "~/lib/runtime-capabilities";
import { cn } from "~/lib/utils";
import { logoutWebAuth } from "~/services/api";
import type {
  AssistantAvatar,
  AssistantProfile,
  AssistantTag,
  ConversationListDto,
  FolderDto,
} from "~/types";

const THEME_OPTIONS: Array<{
  value: Theme;
  labelKey: string;
  icon: React.ComponentType<{ className?: string }>;
}> = [
  {
    value: "light",
    labelKey: "theme_light",
    icon: Sun,
  },
  {
    value: "dark",
    labelKey: "theme_dark",
    icon: Moon,
  },
  {
    value: "system",
    labelKey: "theme_system",
    icon: Laptop,
  },
];

const COLOR_THEME_OPTIONS: Array<{
  value: ColorTheme;
  labelKey: string;
}> = [
  {
    value: "default",
    labelKey: "color_default",
  },
  {
    value: "claude",
    labelKey: "color_claude",
  },
  {
    value: "t3-chat",
    labelKey: "color_t3_chat",
  },
  {
    value: "mono",
    labelKey: "color_mono",
  },
  {
    value: "bubblegum",
    labelKey: "color_bubblegum",
  },
  {
    value: "custom",
    labelKey: "color_custom",
  },
];

const LANGUAGE_OPTIONS = [
  { value: "zh-CN", label: "简体中文" },
  { value: "en-US", label: "English" },
] as const;

type ConversationListItem =
  | { type: "pinned-header" }
  | { type: "date-header"; date: string; label: string }
  | { type: "item"; conversation: ConversationListDto };

function groupConversations(
  conversations: ConversationListDto[],
  t: TFunction,
  locale: string,
): ConversationListItem[] {
  const items: ConversationListItem[] = [];
  const pinned = conversations.filter((c) => c.isPinned);
  const unpinned = conversations.filter((c) => !c.isPinned);

  if (pinned.length > 0) {
    items.push({ type: "pinned-header" });
    for (const c of pinned) {
      items.push({ type: "item", conversation: c });
    }
  }

  let lastDate: string | null = null;
  for (const c of unpinned) {
    const date = dayjs(c.updateAt).startOf("day");
    const dateKey = date.format("YYYY-MM-DD");
    if (dateKey !== lastDate) {
      items.push({ type: "date-header", date: dateKey, label: formatRelativeTime(c.updateAt, t, locale) });
      lastDate = dateKey;
    }
    items.push({ type: "item", conversation: c });
  }

  return items;
}

export interface ConversationSidebarProps {
  conversations: ConversationListDto[];
  activeId: string | null;
  loading: boolean;
  error: string | null;
  hasMore: boolean;
  loadMore: () => void;
  userName: string;
  userAvatar?: AssistantAvatar | null;
  assistants: AssistantProfile[];
  assistantTags: AssistantTag[];
  currentAssistantId: string | null;
  onSelect: (id: string, nodeId?: string, messageId?: string, query?: string, matchOffset?: number) => void;
  onAssistantChange: (assistantId: string) => Promise<void>;
  onPin?: (id: string) => Promise<void>;
  onRegenerateTitle?: (id: string) => Promise<void>;
  onMoveToAssistant?: (id: string, assistantId: string) => Promise<void>;
  onUpdateTitle?: (id: string, title: string) => Promise<void>;
  onDelete?: (id: string) => Promise<void>;
  onCreateConversation?: () => void;
  webAuthEnabled?: boolean;
  folders?: FolderDto[];
  selectedFolderId?: string | null;
  onSelectFolder?: (folderId: string | null) => void;
  onCreateFolder?: (name: string) => Promise<void>;
  onRenameFolder?: (id: string, name: string) => Promise<void>;
  onDeleteFolder?: (id: string) => Promise<void>;
  onMoveToFolder?: (conversationId: string, folderId: string | null) => Promise<void>;
  /** Opens the conversation the character picker just made; without it the picker is not shown. */
  onStartCharacterChat?: (conversationId: string) => void;
}

interface ConversationListRowProps {
  titleIssue?: string;
  conversation: ConversationListDto;
  isActive: boolean;
  assistants: AssistantProfile[];
  folders: FolderDto[];
  onSelect: (id: string) => void;
  onPin?: (id: string) => Promise<void>;
  onRegenerateTitle?: (id: string) => Promise<void>;
  onMoveToAssistant?: (id: string, assistantId: string) => Promise<void>;
  onMoveToFolder?: (conversationId: string, folderId: string | null) => Promise<void>;
  onUpdateTitle?: (id: string, title: string) => Promise<void>;
  onDelete?: (id: string) => Promise<void>;
}

const ConversationListRow = React.memo(
  ({
    conversation,
    titleIssue,
    isActive,
    assistants,
    folders,
    onSelect,
    onPin,
    onRegenerateTitle,
    onMoveToAssistant,
    onMoveToFolder,
    onUpdateTitle,
    onDelete,
  }: ConversationListRowProps) => {
    const { t } = useTranslation();
    const [menuOpen, setMenuOpen] = React.useState(false);
    const [pendingAction, setPendingAction] = React.useState<string | null>(null);

    const moveTargets = React.useMemo(
      () =>
        assistants.filter(
          (assistant) => assistant.id !== conversation.assistantId && assistant.enabled !== false,
        ),
      [assistants, conversation.assistantId],
    );

    const hasMenuAction = Boolean(
      onPin ||
      onRegenerateTitle ||
      onMoveToAssistant ||
      onMoveToFolder ||
      onUpdateTitle ||
      onDelete,
    );

    const runAction = React.useCallback(
      async (
        actionId: string,
        action: () => Promise<void>,
        messages?: { success?: string; error?: string },
      ) => {
        setPendingAction(actionId);
        try {
          await action();
          setMenuOpen(false);
          if (messages?.success) {
            toast.success(messages.success);
          }
        } catch (error) {
          console.error("Conversation action failed", error);
          toast.error(messages?.error ?? t("conversation_sidebar.action_failed_retry"));
        } finally {
          setPendingAction(null);
        }
      },
      [t],
    );
    return (
      <SidebarMenuItem>
        <DropdownMenu open={menuOpen} onOpenChange={setMenuOpen}>
          <SidebarMenuButton
            isActive={isActive}
            onClick={() => onSelect(conversation.id)}
            onContextMenu={(event) => {
              if (!hasMenuAction) return;
              event.preventDefault();
              setMenuOpen(true);
            }}
          >
            <span className="flex w-full items-center gap-2">
              <span className="flex-1 truncate">
                {conversation.title || t("conversation_sidebar.unnamed_conversation")}
              </span>
              {conversation.isPinned && <Pin className="size-3 text-primary" aria-hidden />}
              {conversation.isGenerating && (
                <span
                  className="inline-block size-2 rounded-full bg-emerald-500"
                  aria-label={t("conversation_sidebar.generating")}
                  title={t("conversation_sidebar.generating")}
                />
              )}
            </span>
          </SidebarMenuButton>
          {!conversation.title && !conversation.isGenerating && titleIssue &&
            <Link className="block truncate px-2 text-xs text-muted-foreground hover:underline" to="/settings/models">
              {t("cli:unnamed")} · {titleIssue}
            </Link>}

          {hasMenuAction && (
            <>
              <DropdownMenuTrigger asChild>
                <SidebarMenuAction
                  showOnHover
                  aria-label={t("conversation_sidebar.conversation_actions")}
                  title={t("conversation_sidebar.conversation_actions")}
                  disabled={pendingAction !== null}
                  onClick={(event) => {
                    event.stopPropagation();
                  }}
                >
                  <MoreHorizontal className="size-4" />
                </SidebarMenuAction>
              </DropdownMenuTrigger>
              <DropdownMenuContent side="right" align="start" className="w-48">
                {onPin && (
                  <DropdownMenuItem
                    disabled={pendingAction !== null}
                    onSelect={(event) => {
                      event.preventDefault();
                      void runAction(
                        "pin",
                        async () => {
                          await onPin(conversation.id);
                        },
                        {
                          success: conversation.isPinned
                            ? t("conversation_sidebar.unpin_success")
                            : t("conversation_sidebar.pin_success"),
                          error: conversation.isPinned
                            ? t("conversation_sidebar.unpin_failed")
                            : t("conversation_sidebar.pin_failed"),
                        },
                      );
                    }}
                  >
                    {conversation.isPinned ? (
                      <PinOff className="size-4" />
                    ) : (
                      <Pin className="size-4" />
                    )}
                    <span>
                      {conversation.isPinned
                        ? t("conversation_sidebar.unpin")
                        : t("conversation_sidebar.pin")}
                    </span>
                  </DropdownMenuItem>
                )}

                {onRegenerateTitle && (
                  <DropdownMenuItem
                    disabled={pendingAction !== null}
                    onSelect={(event) => {
                      event.preventDefault();
                      void runAction(
                        "regenerate-title",
                        async () => {
                          await onRegenerateTitle(conversation.id);
                        },
                        {
                          success: t("conversation_sidebar.regenerate_title_success"),
                          error: t("conversation_sidebar.regenerate_title_failed"),
                        },
                      );
                    }}
                  >
                    <RefreshCw className="size-4" />
                    <span>{t("conversation_sidebar.regenerate_title")}</span>
                  </DropdownMenuItem>
                )}

                {onUpdateTitle && (
                  <DropdownMenuItem
                    disabled={pendingAction !== null}
                    onSelect={(event) => {
                      event.preventDefault();
                      const nextTitle = window
                        .prompt(t("conversation_sidebar.edit_title_prompt"), conversation.title)
                        ?.trim();
                      if (nextTitle == null) {
                        return;
                      }
                      if (nextTitle.length === 0) {
                        toast.error(t("conversation_sidebar.title_empty"));
                        return;
                      }
                      if (nextTitle === conversation.title) {
                        return;
                      }
                      void runAction(
                        "update-title",
                        async () => {
                          await onUpdateTitle(conversation.id, nextTitle);
                        },
                        {
                          success: t("conversation_sidebar.title_updated"),
                          error: t("conversation_sidebar.title_update_failed"),
                        },
                      );
                    }}
                  >
                    <Pencil className="size-4" />
                    <span>{t("conversation_sidebar.edit_title")}</span>
                  </DropdownMenuItem>
                )}

                {onMoveToAssistant && (
                  <DropdownMenuSub>
                    <DropdownMenuSubTrigger
                      disabled={pendingAction !== null || moveTargets.length === 0}
                    >
                      <MoveRight className="size-4" />
                      <span>{t("conversation_sidebar.move_to_assistant")}</span>
                    </DropdownMenuSubTrigger>
                    <DropdownMenuSubContent>
                      {moveTargets.length === 0 ? (
                        <DropdownMenuItem disabled>
                          {t("conversation_sidebar.no_available_assistants")}
                        </DropdownMenuItem>
                      ) : (
                        moveTargets.map((assistant) => (
                          <DropdownMenuItem
                            key={assistant.id}
                            disabled={pendingAction !== null}
                            onSelect={(event) => {
                              event.preventDefault();
                              void runAction(
                                `move:${assistant.id}`,
                                async () => {
                                  await onMoveToAssistant(conversation.id, assistant.id);
                                },
                                {
                                  success: t("conversation_sidebar.moved_to_assistant", {
                                    assistant: getAssistantDisplayName(assistant),
                                  }),
                                  error: t("conversation_sidebar.move_conversation_failed"),
                                },
                              );
                            }}
                          >
                            {getAssistantDisplayName(assistant)}
                          </DropdownMenuItem>
                        ))
                      )}
                    </DropdownMenuSubContent>
                  </DropdownMenuSub>
                )}

                {onMoveToFolder && (
                  <DropdownMenuSub>
                    <DropdownMenuSubTrigger disabled={pendingAction !== null}>
                      <FolderInput className="size-4" />
                      <span>{t("conversation_sidebar.move_to_folder")}</span>
                    </DropdownMenuSubTrigger>
                    <DropdownMenuSubContent>
                      <DropdownMenuItem
                        disabled={pendingAction !== null || !conversation.folderId}
                        onSelect={(event) => {
                          event.preventDefault();
                          void runAction(
                            "move-folder:none",
                            async () => {
                              await onMoveToFolder(conversation.id, null);
                            },
                            {
                              success: t("conversation_sidebar.moved_to_folder_none"),
                              error: t("conversation_sidebar.move_conversation_failed"),
                            },
                          );
                        }}
                      >
                        <span>{t("conversation_sidebar.remove_from_folder")}</span>
                      </DropdownMenuItem>
                      {folders.length > 0 && <DropdownMenuSeparator />}
                      {folders.map((folder) => (
                        <DropdownMenuItem
                          key={folder.id}
                          disabled={pendingAction !== null || folder.id === conversation.folderId}
                          onSelect={(event) => {
                            event.preventDefault();
                            void runAction(
                              `move-folder:${folder.id}`,
                              async () => {
                                await onMoveToFolder(conversation.id, folder.id);
                              },
                              {
                                success: t("conversation_sidebar.moved_to_folder", {
                                  folder: folder.name,
                                }),
                                error: t("conversation_sidebar.move_conversation_failed"),
                              },
                            );
                          }}
                        >
                          <Folder className="size-4" />
                          <span className="truncate">{folder.name}</span>
                          {folder.id === conversation.folderId && (
                            <Check className="ml-auto size-4" />
                          )}
                        </DropdownMenuItem>
                      ))}
                    </DropdownMenuSubContent>
                  </DropdownMenuSub>
                )}

                {onDelete && (
                  <>
                    <DropdownMenuSeparator />
                    <DropdownMenuItem
                      variant="destructive"
                      disabled={pendingAction !== null}
                      onSelect={(event) => {
                        event.preventDefault();
                        if (!window.confirm(t("conversation_sidebar.delete_confirm"))) {
                          return;
                        }
                        void runAction(
                          "delete",
                          async () => {
                            await onDelete(conversation.id);
                          },
                          {
                            error: t("conversation_sidebar.delete_failed"),
                          },
                        );
                      }}
                    >
                      <Trash2 className="size-4" />
                      <span>{t("conversation_sidebar.delete_conversation")}</span>
                    </DropdownMenuItem>
                  </>
                )}
              </DropdownMenuContent>
            </>
          )}
        </DropdownMenu>
      </SidebarMenuItem>
    );
  },
);

function resolveLanguage(language: string): (typeof LANGUAGE_OPTIONS)[number]["value"] {
  return language.startsWith("zh") ? "zh-CN" : "en-US";
}

const FOOTER_LINKS: Array<{
  to: string;
  labelKey: string;
  icon: React.ComponentType<{ className?: string }>;
  capability?: string;
}> = [
  { to: "/settings", labelKey: "conversation_sidebar.open_settings", icon: Settings },
  { to: "/workspaces", labelKey: "conversation_sidebar.open_workspaces", icon: FolderKanban, capability: "workspaces" },
  { to: "/translator", labelKey: "page_titles.translator", icon: Globe, capability: "translator" },
  { to: "/storage", labelKey: "page_titles.storage", icon: HardDrive, capability: "storage" },
  { to: "/files", labelKey: "page_titles.files", icon: FolderOpen, capability: "fileManager" },
];

// 宽度按底部那一行算：7 个 32px 按钮 + 6 个 4px 间距 + 两组之间多留 4px + 左右内边距 1rem + 右边框 1px，
// 不留空格。改底部按钮数要同步改这里（测试里有对照）
export const SIDEBAR_FOOTER_BUTTONS = 7;
export const CONVERSATION_SIDEBAR_WIDTH = `calc(${SIDEBAR_FOOTER_BUTTONS} * 2rem + ${SIDEBAR_FOOTER_BUTTONS} * 0.25rem + 1rem + 1px)`;
export const CONVERSATION_SIDEBAR_STYLE = {
  "--sidebar-width": CONVERSATION_SIDEBAR_WIDTH,
  // 图标栏右边框占 1px，加回来才放得下 32px 按钮
  "--sidebar-width-icon": "calc(3rem + 1px)",
} as React.CSSProperties;

interface DisplayMenuProps {
  webAuthEnabled: boolean;
  onAppearance: () => void;
  onEditCustomCss: () => void;
  onWebLogout: () => void;
}

// 明暗、配色、语言、退出 Web 会话合在一个菜单里，底部才排得下一行
function DisplayMenu({ webAuthEnabled, onAppearance, onEditCustomCss, onWebLogout }: DisplayMenuProps) {
  const { t, i18n } = useTranslation();
  const { theme, setTheme, colorTheme, setColorTheme } = useTheme();
  const { state } = useSidebar();

  const currentLanguage = resolveLanguage(i18n.resolvedLanguage ?? i18n.language);
  const currentLanguageOption =
    LANGUAGE_OPTIONS.find((option) => option.value === currentLanguage) ?? LANGUAGE_OPTIONS[0];
  const currentColorThemeOption =
    COLOR_THEME_OPTIONS.find((option) => option.value === colorTheme) ?? COLOR_THEME_OPTIONS[0];
  const label = t("conversation_sidebar.display_settings");

  return (
    <DropdownMenu>
      <SidebarIconTooltip label={label}>
        <DropdownMenuTrigger asChild>
          <Button
            variant="outline"
            size="icon-sm"
            className="text-foreground"
            type="button"
            aria-label={label}
          >
            <Palette className="size-4" />
          </Button>
        </DropdownMenuTrigger>
      </SidebarIconTooltip>
      <DropdownMenuContent
        className="min-w-52"
        side={state === "collapsed" ? "right" : "top"}
        align="end"
      >
        <DropdownMenuItem onClick={onAppearance}>
          <Palette className="size-4" />{t("appearance.title")}
        </DropdownMenuItem>
        <DropdownMenuLabel>{t("conversation_sidebar.theme_mode")}</DropdownMenuLabel>
        {THEME_OPTIONS.map((option) => {
          const selected = option.value === theme;
          const ThemeOptionIcon = option.icon;
          return (
            <DropdownMenuItem
              key={option.value}
              onClick={() => {
                setTheme(option.value);
              }}
            >
              <ThemeOptionIcon className="size-4" />
              <span className="flex-1">{t(`conversation_sidebar.${option.labelKey}`)}</span>
              <Check className={selected ? "size-4" : "size-4 opacity-0"} />
            </DropdownMenuItem>
          );
        })}
        <DropdownMenuSeparator />
        <DropdownMenuSub>
          <DropdownMenuSubTrigger className="whitespace-nowrap">
            <SwatchBook className="size-4" />
            <span className="flex-1">{t("conversation_sidebar.theme_color")}</span>
            <span className="text-xs text-muted-foreground">
              {t(`conversation_sidebar.${currentColorThemeOption.labelKey}`)}
            </span>
          </DropdownMenuSubTrigger>
          <DropdownMenuSubContent className="w-44">
            {COLOR_THEME_OPTIONS.map((option) => {
              const selected = option.value === colorTheme;
              return (
                <DropdownMenuItem
                  key={option.value}
                  onClick={() => {
                    setColorTheme(option.value);
                  }}
                >
                  <span className="flex-1">{t(`conversation_sidebar.${option.labelKey}`)}</span>
                  <Check className={selected ? "size-4" : "size-4 opacity-0"} />
                </DropdownMenuItem>
              );
            })}
            <DropdownMenuSeparator />
            <DropdownMenuItem onClick={onEditCustomCss}>
              <span className="flex-1">{t("conversation_sidebar.edit_custom_css")}</span>
            </DropdownMenuItem>
          </DropdownMenuSubContent>
        </DropdownMenuSub>
        <DropdownMenuSub>
          <DropdownMenuSubTrigger className="whitespace-nowrap">
            <Languages className="size-4" />
            <span className="flex-1">{t("conversation_sidebar.language")}</span>
            <span className="text-xs text-muted-foreground">{currentLanguageOption.label}</span>
          </DropdownMenuSubTrigger>
          <DropdownMenuSubContent className="w-40">
            {LANGUAGE_OPTIONS.map((option) => {
              const selected = option.value === currentLanguage;
              return (
                <DropdownMenuItem
                  key={option.value}
                  onClick={() => {
                    void switchI18nLanguage(option.value);
                  }}
                >
                  <span className="flex-1">{option.label}</span>
                  <Check className={selected ? "size-4" : "size-4 opacity-0"} />
                </DropdownMenuItem>
              );
            })}
          </DropdownMenuSubContent>
        </DropdownMenuSub>
        {webAuthEnabled && (
          <>
            <DropdownMenuSeparator />
            <DropdownMenuItem onClick={onWebLogout}>
              <LogOut className="size-4" />
              <span className="flex-1">{t("conversation_sidebar.clear_web_session")}</span>
            </DropdownMenuItem>
          </>
        )}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

interface FolderBarProps {
  folders: FolderDto[];
  selectedFolderId: string | null;
  onSelect: (folderId: string | null) => void;
  onCreate?: (name: string) => Promise<void>;
  onRename?: (id: string, name: string) => Promise<void>;
  onDelete?: (id: string) => Promise<void>;
}

function FolderBar({
  folders,
  selectedFolderId,
  onSelect,
  onCreate,
  onRename,
  onDelete,
}: FolderBarProps) {
  const { t } = useTranslation();

  const strip = useHorizontalWheelScroll<HTMLDivElement>();
  const [edges, setEdges] = React.useState({ start: false, end: false });
  React.useLayoutEffect(() => {
    const element = strip.current!;
    const measure = () => {
      const start = element.scrollLeft > 1;
      const end = element.scrollLeft + element.clientWidth < element.scrollWidth - 1;
      setEdges(current => current.start === start && current.end === end ? current : { start, end });
    };
    const observer = new ResizeObserver(measure);
    observer.observe(element);
    element.addEventListener("scroll", measure, { passive: true });
    measure();
    return () => {
      observer.disconnect();
      element.removeEventListener("scroll", measure);
    };
  }, [folders]);

  const handleCreate = React.useCallback(() => {
    if (!onCreate) return;
    const name = window.prompt(t("conversation_sidebar.folder_name_prompt"))?.trim();
    if (!name) return;
    void onCreate(name).catch((folderError) => {
      console.error("Create folder failed", folderError);
      toast.error(t("conversation_sidebar.folder_create_failed"));
    });
  }, [onCreate, t]);

  const handleRename = React.useCallback(
    (folder: FolderDto) => {
      if (!onRename) return;
      const name = window
        .prompt(t("conversation_sidebar.folder_rename_prompt"), folder.name)
        ?.trim();
      if (!name || name === folder.name) return;
      void onRename(folder.id, name).catch((folderError) => {
        console.error("Rename folder failed", folderError);
        toast.error(t("conversation_sidebar.folder_rename_failed"));
      });
    },
    [onRename, t],
  );

  const handleDelete = React.useCallback(
    (folder: FolderDto) => {
      if (!onDelete) return;
      if (
        !window.confirm(t("conversation_sidebar.folder_delete_confirm", { folder: folder.name }))
      ) {
        return;
      }
      void onDelete(folder.id).catch((folderError) => {
        console.error("Delete folder failed", folderError);
        toast.error(t("conversation_sidebar.folder_delete_failed"));
      });
    },
    [onDelete, t],
  );

  return (
    <div className="flex min-w-0 items-center gap-1 px-1 pb-1">
      <div ref={strip} className={cn(
        "rk-folder-strip flex min-w-0 flex-1 items-center gap-1.5 overflow-x-auto px-1 py-1 [scrollbar-width:none]",
        edges.start && "mask-l-from-[calc(100%-1rem)]", edges.end && "mask-r-from-[calc(100%-1rem)]",
      )}>
        <button
          type="button"
          aria-pressed={selectedFolderId === null}
          onClick={() => onSelect(null)}
          className={cn(
            "inline-flex shrink-0 items-center gap-1 rounded-full px-3 py-1 text-xs font-medium transition",
            selectedFolderId === null
              ? "bg-primary text-primary-foreground"
              : "bg-muted text-muted-foreground hover:bg-muted/80",
          )}
        >
          {t("conversation_sidebar.folder_all")}
        </button>

        {folders.map((folder) => {
          const selected = folder.id === selectedFolderId;
          return (
            <DropdownMenu key={folder.id}>
              <div
                className={cn(
                  "rk-folder-strip inline-flex shrink-0 items-center rounded-md text-xs font-medium transition",
                  selected
                    ? "bg-primary text-primary-foreground"
                    : "bg-muted text-muted-foreground hover:bg-muted/80",
                )}
              >
                <button type="button" aria-pressed={selected} onClick={() => onSelect(folder.id)}
                  className="inline-flex items-center gap-1 px-2 py-1">
                  <Folder className="size-3" />
                  <span className="max-w-[8rem] truncate">{folder.name}</span>
                </button>
                {(onRename || onDelete) && (
                  <DropdownMenuTrigger asChild>
                    <button type="button"
                      aria-label={t("conversation_sidebar.folder_actions", { name: folder.name })}
                      className="inline-flex size-7 items-center justify-center opacity-80 hover:opacity-100"
                    >
                      <MoreHorizontal className="size-3.5" />
                    </button>
                  </DropdownMenuTrigger>
                )}
              </div>
              <DropdownMenuContent side="bottom" align="start" className="w-40">
                {onRename && (
                  <DropdownMenuItem onSelect={() => handleRename(folder)}>
                    <Pencil className="size-4" />
                    <span>{t("conversation_sidebar.folder_rename")}</span>
                  </DropdownMenuItem>
                )}
                {onDelete && (
                  <DropdownMenuItem variant="destructive" onSelect={() => handleDelete(folder)}>
                    <Trash2 className="size-4" />
                    <span>{t("conversation_sidebar.folder_delete")}</span>
                  </DropdownMenuItem>
                )}
              </DropdownMenuContent>
            </DropdownMenu>
          );
        })}
      </div>
      {onCreate && (
        <button
          type="button"
          onClick={handleCreate}
          aria-label={t("conversation_sidebar.folder_create")}
          title={t("conversation_sidebar.folder_create")}
          className="inline-flex min-h-7 shrink-0 items-center gap-1 rounded-md bg-muted px-2.5 py-1 text-xs font-medium text-muted-foreground transition hover:bg-muted/80"
        >
          <FolderPlus className="size-3.5" />
        </button>
      )}
    </div>
  );
}

export const ConversationSidebar = React.memo(
  ({
    conversations,
    activeId,
    loading,
    error,
    hasMore,
    loadMore,
    assistants,
    assistantTags,
    currentAssistantId,
    onSelect,
    onAssistantChange,
    onPin,
    onRegenerateTitle,
    onMoveToAssistant,
    onUpdateTitle,
    onDelete,
    onCreateConversation,
    webAuthEnabled = false,
    folders = [],
    selectedFolderId = null,
    onSelectFolder,
    onCreateFolder,
    onRenameFolder,
    onDeleteFolder,
    onMoveToFolder,
    onStartCharacterChat,
  }: ConversationSidebarProps) => {
    const { t, i18n } = useTranslation();
    const { setColorTheme, customThemeCss, setCustomThemeCss } = useTheme();
    const { state: sidebarState, isMobile, openMobile, setOpenMobile, toggleSidebar } = useSidebar();
    const settings = useSettingsStore(state => state.settings);
    const canFavorites = hasCapability(settings, "favorites");
    const canTavern = hasCapability(settings, "tavern");
    const canCharacterStrip = hasLoadedCapability(settings, "tavern");
    const canDistill = isDistillAvailable(settings);
    const visibleFooterLinks = React.useMemo(
      () => FOOTER_LINKS.filter((item) => !item.capability || hasCapability(settings, item.capability)),
      [settings],
    );
    const titleModel = choiceDetails(settings, { modelId: settings?.titleModelId, cliEffort: settings?.titleCliEffort },
      key => t("cli:" + key, { defaultValue: key }));
    const runtimeTitleFailures = useCliTitleFailures();

    const [pickerOpen, setPickerOpen] = React.useState(false);
    const pickerId = React.useId();
    const pickerButton = React.useRef<HTMLButtonElement>(null);
    const pickerList = React.useRef<HTMLDivElement>(null);
    const [assistantQuery, setAssistantQuery] = React.useState("");
    const [appearanceOpen, setAppearanceOpen] = React.useState(false);
    const [customThemeOpen, setCustomThemeOpen] = React.useState(false);
    const [tagFilter, setTagFilter] = React.useState<string[]>([]);
    const [switchingAssistantId, setSwitchingAssistantId] = React.useState<string | null>(null);
    const [switchError, setSwitchError] = React.useState<string | null>(null);
    const [showBackToTop, setShowBackToTop] = React.useState(false);

    const handleCustomThemeSave = React.useCallback(
      (themeCss: CustomThemeCss) => {
        setCustomThemeCss(themeCss);
        setColorTheme("custom");
        toast.success(t("conversation_sidebar.custom_theme_saved"));
      },
      [setColorTheme, setCustomThemeCss, t],
    );

    const currentAssistant = React.useMemo(
      () =>
        assistants.find((assistant) => assistant.id === currentAssistantId) ??
        assistants[0] ??
        null,
      [assistants, currentAssistantId],
    );
    const assistantLabel = currentAssistant
      ? getAssistantDisplayName(currentAssistant)
      : t("conversation_sidebar.select_assistant");
    const settingsLabel = `${t("input:chat.open_assistant_settings")} · ${assistantLabel}`;
    const pickerLabel = currentAssistant ? `${t("conversation_sidebar.select_assistant")} · ${assistantLabel}` : assistantLabel;
    const compact = !isMobile && sidebarState === "collapsed";
    const showRail = compact && !pickerOpen;
    const SidebarIcon = showRail ? PanelLeftOpen : PanelLeftClose;
    const railLabel = showRail
      ? t("conversation_sidebar.expand_sidebar")
      : t("conversation_sidebar.collapse_sidebar");

    const groupedItems = React.useMemo(
      () => groupConversations(conversations, t, i18n.language),
      [conversations, i18n.language, t],
    );

    const keyword = assistantQuery.trim().toLocaleLowerCase();
    const selectedTagIds = React.useMemo(
      () => tagFilter.filter(id => assistantTags.some(tag => tag.id === id)),
      [assistantTags, tagFilter],
    );
    // Disabled assistants are not offered (the current one stays listed), then the tag filter applies
    const filteredAssistants = React.useMemo(
      () =>
        assistants.filter(
          (assistant) =>
            (assistant.enabled !== false || assistant.id === currentAssistantId) &&
            (!keyword || getAssistantDisplayName(assistant).toLocaleLowerCase().includes(keyword) ||
              assistant.cardNote?.toLocaleLowerCase().includes(keyword)) &&
            (selectedTagIds.length === 0 ||
              assistant.tags.some((tagId) => selectedTagIds.includes(tagId))),
        ),
      [assistants, currentAssistantId, selectedTagIds, keyword, i18n.language],
    );

    const toggleTag = React.useCallback((tagId: string) => {
      setTagFilter((current) =>
        current.includes(tagId) ? current.filter((id) => id !== tagId) : [...current, tagId],
      );
    }, []);

    React.useLayoutEffect(() => {
      setPickerOpen(false);
    }, [sidebarState, isMobile, openMobile, activeId]);

    React.useLayoutEffect(() => {
      if (pickerList.current) pickerList.current.scrollTop = 0;
    }, [keyword, tagFilter]);

    const closePicker = React.useCallback(() => {
      setPickerOpen(false);
      if (pickerList.current) pickerButton.current?.focus({ preventScroll: true });
    }, []);

    const handleSidebarToggle = compact && pickerOpen ? closePicker : toggleSidebar;

    const handleEscape = (event: KeyboardEvent) => {
      if (!pickerOpen || event.defaultPrevented || event.isComposing) return;
      event.preventDefault();
      closePicker();
    };

    const handleAssistantSelect = React.useCallback(
      async (assistantId: string) => {
        if (assistantId === currentAssistantId) {
          closePicker();
          return;
        }
        setSwitchError(null);
        setSwitchingAssistantId(assistantId);
        try {
          await onAssistantChange(assistantId);
          closePicker();
        } catch (switchAssistantError) {
          if (switchAssistantError instanceof Error) {
            setSwitchError(switchAssistantError.message);
          } else {
            setSwitchError(t("conversation_sidebar.switch_assistant_failed"));
          }
        } finally {
          setSwitchingAssistantId(null);
        }
      },
      [currentAssistantId, onAssistantChange, closePicker],
    );

    const handleBackToTop = React.useCallback(() => {
      const scrollContainer = document.getElementById("conversationScrollTarget");
      if (!scrollContainer) return;
      scrollContainer.scrollTo({ top: 0, behavior: "smooth" });
    }, []);

    const handleWebLogout = React.useCallback(() => {
      void logoutWebAuth().finally(() => window.location.reload());
    }, []);

    React.useEffect(() => {
      const scrollContainer = document.getElementById("conversationScrollTarget");
      if (!scrollContainer) return;

      const showBackToTopRef = { current: false };
      let rafId = 0;
      const handleScroll = () => {
        if (rafId !== 0) return;
        rafId = requestAnimationFrame(() => {
          rafId = 0;
          const next = scrollContainer.scrollTop > 240;
          if (next !== showBackToTopRef.current) {
            showBackToTopRef.current = next;
            setShowBackToTop(next);
          }
        });
      };

      handleScroll();
      scrollContainer.addEventListener("scroll", handleScroll, { passive: true });
      return () => {
        scrollContainer.removeEventListener("scroll", handleScroll);
        if (rafId !== 0) {
          cancelAnimationFrame(rafId);
        }
      };
    }, [conversations.length]);

    return (
      <Sidebar
        collapsible="icon"
        variant="sidebar"
        mobileWidth={CONVERSATION_SIDEBAR_WIDTH}
        state={pickerOpen ? "expanded" : sidebarState}
        onEscapeKeyDown={handleEscape}
        onKeyDown={event => {
          if (event.key === "Escape") handleEscape(event.nativeEvent);
        }}
      >
        <SidebarContent className="rk-chat-nav min-h-0 gap-0">
          <SidebarGroup className="pb-1">
            <div className="rk-chat-actions grid grid-cols-2 gap-1 group-data-[collapsible=icon]:grid-cols-1">
              <SidebarIconTooltip label={t("conversation_sidebar.new_conversation")} collapsedOnly>
                <Button
                  variant="ghost"
                  size="sm"
                  className={cn("w-full justify-start", SIDEBAR_ICON_MODE_BUTTON_CLASS)}
                  aria-label={t("conversation_sidebar.new_conversation")}
                  onClick={() => {
                    setPickerOpen(false);
                    if (isMobile) setOpenMobile(false);
                    onCreateConversation?.();
                  }}
                >
                  <Plus className="size-4" />
                  <span className={SIDEBAR_ICON_MODE_HIDDEN_CLASS}>
                    {t("conversation_sidebar.new_conversation")}
                  </span>
                </Button>
              </SidebarIconTooltip>

              <div className="contents" data-desktop-search-trigger>
                <ConversationSearchButton key={`search-${currentAssistantId}`} onSelect={onSelect} assistantId={currentAssistantId} />
              </div>
              {canFavorites ? (
                <ConversationFavoritesButton key={`favorites-${currentAssistantId}`} assistantId={currentAssistantId} onSelect={onSelect} />
              ) : null}
              {onStartCharacterChat && canTavern ? (
                <CharacterPickerButton
                  key={`characters-${currentAssistantId}`}
                  onStarted={onStartCharacterChat}
                  assistantName={currentAssistant ? getAssistantDisplayName(currentAssistant) : ""}
                />
              ) : null}
            </div>
            {onStartCharacterChat && canCharacterStrip && <FavoriteCharacterStrip onStarted={onStartCharacterChat} />}
          </SidebarGroup>

          {/* 收成图标栏时：会话只显示标题首字，停留一秒浮出完整标题 */}
          {showRail ? (
            <SidebarGroup className="hidden min-h-0 flex-1 flex-col px-0 group-data-[collapsible=icon]:flex">
              <ConversationRail
                conversations={conversations}
                activeId={activeId}
                hasMore={hasMore}
                loadMore={loadMore}
                onSelect={onSelect}
              />
            </SidebarGroup>
          ) : null}

          <SidebarGroup
            className={cn("min-h-0 flex-1", pickerOpen ? "hidden" : SIDEBAR_ICON_MODE_HIDDEN_CLASS)}
          >
            {onSelectFolder && (
              <FolderBar
                folders={folders}
                selectedFolderId={selectedFolderId}
                onSelect={onSelectFolder}
                onCreate={onCreateFolder}
                onRename={onRenameFolder}
                onDelete={onDeleteFolder}
              />
            )}
            <InfiniteScrollArea
              dataLength={conversations.length}
              next={loadMore}
              hasMore={hasMore && !pickerOpen && !compact}
              scrollTargetId="conversationScrollTarget"
            >
              <SidebarMenu>
                {loading && (
                  <SidebarMenuItem>
                    <div className="px-2 py-2 text-xs text-muted-foreground">
                      {t("conversation_sidebar.loading")}
                    </div>
                  </SidebarMenuItem>
                )}
                {error && (
                  <SidebarMenuItem>
                    <div className="px-2 py-2 text-xs text-destructive">{error}</div>
                  </SidebarMenuItem>
                )}
                {!loading && !error && conversations.length === 0 && (
                  <SidebarMenuItem>
                    <div className="px-2 py-2 text-xs text-muted-foreground">
                      {t("conversation_sidebar.no_conversations")}
                    </div>
                  </SidebarMenuItem>
                )}
                {groupedItems.map((listItem) => {
                  if (listItem.type === "pinned-header") {
                    return (
                      <SidebarMenuItem key="pinned_header">
                        <div className="flex items-center gap-1.5 px-2 py-1.5 text-xs font-semibold text-primary">
                          <Pin className="size-3" />
                          {t("conversation_sidebar.pinned")}
                        </div>
                      </SidebarMenuItem>
                    );
                  }
                  if (listItem.type === "date-header") {
                    return (
                      <SidebarMenuItem key={`date_${listItem.date}`}>
                        <div className="px-2 py-1.5 text-xs font-semibold text-primary">
                          {listItem.label}
                        </div>
                      </SidebarMenuItem>
                    );
                  }
                  const item = listItem.conversation;
                  return (
                    <ConversationListRow
                      key={item.id}
                      conversation={item}
                      titleIssue={settings?.enableAutoTitle
                        ? (titleModel.issue ? titleModel.label : runtimeTitleFailures.includes(item.id) ? t("cli:请检查本机 CLI 环境并刷新") : undefined)
                        : undefined}
                      isActive={item.id === activeId}
                      assistants={assistants}
                      folders={folders}
                      onSelect={onSelect}
                      onPin={onPin}
                      onRegenerateTitle={onRegenerateTitle}
                      onMoveToAssistant={onMoveToAssistant}
                      onMoveToFolder={onMoveToFolder}
                      onUpdateTitle={onUpdateTitle}
                      onDelete={onDelete}
                    />
                  );
                })}
              </SidebarMenu>
            </InfiniteScrollArea>
            {showBackToTop && (
              <div className="pointer-events-none absolute right-0 bottom-4 left-0 flex justify-center">
                <Button
                  type="button"
                  variant="secondary"
                  size="icon-sm"
                  className="pointer-events-auto shadow-sm"
                  aria-label={t("conversation_sidebar.back_to_top")}
                  title={t("conversation_sidebar.back_to_top")}
                  onClick={handleBackToTop}
                >
                  <ArrowUp className="size-4" />
                </Button>
              </div>
            )}
          </SidebarGroup>
          {pickerOpen && (
            <section
              id={pickerId}
              aria-label={t("conversation_sidebar.select_assistant")}
              className="rk-assistant-picker flex min-h-48 flex-1 flex-col gap-1.5 px-2 pt-1"
              onKeyDown={event => {
                if (event.nativeEvent.isComposing || (event.key !== "ArrowDown" && event.key !== "ArrowUp")) return;
                const items = event.currentTarget.querySelectorAll<HTMLElement>("input, [data-assistant-id]:enabled");
                const index = Array.from(items).indexOf(event.target as HTMLElement);
                if (index < 0) return;
                event.preventDefault();
                items[index + (event.key === "ArrowDown" ? 1 : -1)]?.focus();
              }}
            >
              <div className="flex items-center gap-1">
                <h2 className="min-w-0 flex-1 truncate px-1 text-sm font-semibold">{t("page_titles.assistants_title")}</h2>
                <Button asChild variant="ghost" size="sm" className="h-7">
                  <Link to="/settings/assistants?new=1"><Plus />{t("page_titles.create")}</Link>
                </Button>
                <Button asChild variant="ghost" size="sm" className="h-7 px-2">
                  <Link to="/settings/assistants">{t("conversation_sidebar.manage_assistants")}</Link>
                </Button>
              </div>
              <Input
                className="h-8 shrink-0 px-2"
                type="search"
                value={assistantQuery}
                autoFocus={!isMobile}
                aria-label={t("conversation_sidebar.assistant_search")}
                placeholder={t("conversation_sidebar.assistant_search")}
                onChange={event => setAssistantQuery(event.target.value)}
              />
              {assistantTags.length > 0 && (
                <div className="flex max-h-16 flex-wrap gap-1 overflow-y-auto py-0.5">
                  <Button
                    type="button"
                    size="sm"
                    variant="ghost"
                    className="h-7 px-2 text-xs"
                    aria-pressed={selectedTagIds.length === 0}
                    onClick={() => setTagFilter([])}
                  >
                    {t("conversation_search.scope_all_assistants")}
                  </Button>
                  {assistantTags.map(tag => (
                    <Button
                      key={tag.id}
                      type="button"
                      size="sm"
                      variant="ghost"
                      className="h-7 max-w-full px-2 text-xs"
                      aria-pressed={selectedTagIds.includes(tag.id)}
                      onClick={() => toggleTag(tag.id)}
                    >
                      <span className="truncate">{tag.name}</span>
                    </Button>
                  ))}
                </div>
              )}
              {switchError && (
                <p role="alert" className="max-h-20 overflow-y-auto px-1 text-xs break-words text-destructive">
                  {switchError}
                </p>
              )}
              <div ref={pickerList} className="styled-scrollbar min-h-12 flex-1 space-y-0.5 overflow-y-auto overscroll-contain">
                {filteredAssistants.map(assistant => {
                  const selected = assistant.id === currentAssistantId;
                  const switching = switchingAssistantId === assistant.id;
                  const displayName = getAssistantDisplayName(assistant);
                  return (
                    <button
                      key={assistant.id}
                      type="button"
                      data-assistant-id={assistant.id}
                      aria-pressed={selected}
                      className="flex min-h-10 w-full items-center gap-2 rounded-md px-2 py-1.5 text-left hover:bg-sidebar-accent focus-visible:-outline-offset-2"
                      onClick={() => void handleAssistantSelect(assistant.id)}
                      disabled={switchingAssistantId !== null}
                    >
                      <UIAvatar size="sm" name={displayName} avatar={assistant.avatar} />
                      <span className="min-w-0 flex-1 text-sm">
                        <span className="block truncate">{displayName}</span>
                        {assistant.cardNote && <span className="block truncate text-xs text-muted-foreground">{assistant.cardNote}</span>}
                      </span>
                      {selected && !switching && (
                        <Badge variant="secondary" className="gap-1">
                          <Check className="size-3" />
                          {t("conversation_sidebar.current")}
                        </Badge>
                      )}
                      {switching && (
                        <Badge variant="secondary" className="text-xs">
                          {t("conversation_sidebar.switching")}
                        </Badge>
                      )}
                    </button>
                  );
                })}
                {filteredAssistants.length === 0 && (
                  <p role="status" className="px-2 py-4 text-center text-sm text-muted-foreground">
                    {t("conversation_sidebar.no_assistants_by_tag")}
                  </p>
                )}
              </div>
            </section>
          )}
        </SidebarContent>
        <SidebarFooter>
          <ButtonGroup className="w-full" orientation={showRail ? "vertical" : "horizontal"}>
            {currentAssistant && (
              <SidebarIconTooltip label={settingsLabel}>
                <Button
                  variant="outline"
                  asChild
                  className={cn("p-0 text-foreground", showRail ? "size-8 rounded-b-none!" : "w-10 rounded-r-none!")}
                >
                  <Link to={`/settings/assistants/${currentAssistant.id}`} aria-label={settingsLabel}>
                    <UIAvatar size="sm" name={assistantLabel} avatar={currentAssistant.avatar} />
                  </Link>
                </Button>
              </SidebarIconTooltip>
            )}
            <SidebarIconTooltip label={pickerLabel} collapsedOnly>
              <Button
                ref={pickerButton}
                variant="outline"
                className={cn(
                  "min-w-0 text-foreground",
                  showRail ? "size-8 p-0!" : "flex-1 justify-between px-2!",
                  currentAssistant && (showRail ? "rounded-t-none!" : "rounded-l-none!"),
                )}
                type="button"
                aria-label={pickerLabel}
                aria-expanded={pickerOpen}
                aria-controls={pickerOpen ? pickerId : undefined}
                onClick={() => {
                  setSwitchError(null);
                  setAssistantQuery("");
                  setPickerOpen(!pickerOpen);
                }}
              >
                {showRail ? <UsersRound /> : (
                  <>
                    <span className="truncate">{assistantLabel}</span>
                    <ChevronUp className={cn("size-4 text-muted-foreground", pickerOpen && "rotate-180")} />
                  </>
                )}
              </Button>
            </SidebarIconTooltip>
          </ButtonGroup>

          {appearanceOpen ? (
            <LazyBoundary namespaces={APPEARANCE_I18N_NAMESPACES}>
              <AppearanceDialog open={appearanceOpen} onOpenChange={setAppearanceOpen} />
            </LazyBoundary>
          ) : null}
          {customThemeOpen ? (
            <LazyBoundary>
              <CustomThemeDialog
                open={customThemeOpen}
                onOpenChange={setCustomThemeOpen}
                initialCss={customThemeCss}
                onSave={handleCustomThemeSave}
              />
            </LazyBoundary>
          ) : null}

          {canDistill && (
            <div
              data-testid="sidebar-distill-actions"
              className="flex items-center gap-1 group-data-[collapsible=icon]:flex-col"
            >
              <SidebarIconTooltip label={t("page_titles.distill")} collapsedOnly>
                <Button
                  variant="outline"
                  size="sm"
                  className={cn(
                    "h-8 w-full justify-start text-foreground",
                    SIDEBAR_ICON_MODE_BUTTON_CLASS,
                  )}
                  asChild
                >
                  <Link
                    to="/distill"
                    aria-label={t("page_titles.distill")}
                    onClick={() => {
                      setPickerOpen(false);
                      if (isMobile) setOpenMobile(false);
                    }}
                  >
                    <AppearanceIcon slot="settings/distill_title" className="size-4 shrink-0" />
                    <span className={SIDEBAR_ICON_MODE_HIDDEN_CLASS}>
                      {t("page_titles.distill")}
                    </span>
                  </Link>
                </Button>
              </SidebarIconTooltip>
            </div>
          )}

          <div
            data-testid="sidebar-footer-actions"
            className="flex items-center gap-1 group-data-[collapsible=icon]:flex-col"
          >
            {visibleFooterLinks.map(({ to, labelKey, icon: Icon }) => (
              <SidebarIconTooltip key={to} label={t(labelKey)}>
                <Button
                  variant="outline"
                  size="icon-sm"
                  className="text-foreground"
                  type="button"
                  asChild
                >
                  <Link to={to} aria-label={t(labelKey)}>
                    <Icon className="size-4" />
                  </Link>
                </Button>
              </SidebarIconTooltip>
            ))}

            <div className="ml-auto flex items-center gap-1 group-data-[collapsible=icon]:ml-0 group-data-[collapsible=icon]:flex-col">
              <DisplayMenu
                webAuthEnabled={webAuthEnabled}
                onAppearance={() => setAppearanceOpen(true)}
                onEditCustomCss={() => setCustomThemeOpen(true)}
                onWebLogout={handleWebLogout}
              />
              <SidebarIconTooltip label={railLabel}>
                <Button
                  variant="ghost"
                  size="icon-sm"
                  className="text-foreground"
                  type="button"
                  aria-label={railLabel}
                  aria-expanded={!showRail}
                  onClick={handleSidebarToggle}
                >
                  <SidebarIcon className="size-4" />
                </Button>
              </SidebarIconTooltip>
            </div>
          </div>
        </SidebarFooter>
        {!isMobile && <SidebarRail aria-label={railLabel} title={railLabel} onClick={handleSidebarToggle} />}
      </Sidebar>
    );
  },
);
