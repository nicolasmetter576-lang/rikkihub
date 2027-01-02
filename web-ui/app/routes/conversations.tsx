import { CliQueue, CliRecovery, RefineAnchor, RefineStatus, skipRefine } from "~/components/cli-feedback";
import { chatChoice, choiceDetails, isCliModel, setCliTitleFailures } from "~/lib/cli-models";
import { sendRecovery, type RefineProgress } from "~/lib/cli-recovery";
import { saveModelSlot } from "~/components/input/cli-catalog";
import { diceResultsOfParts } from "@overlay/lib/dice";
import { requestWorkspaceEditorLeave } from "@overlay/components/workspace/use-workspace-editor-session";
import * as React from "react";
import { createPortal } from "react-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { workspaceApi, workspaceQueryKeys } from "@overlay/lib/workspace";

import { useLocation, useNavigate, useParams } from "react-router";
import { useStickToBottomContext } from "use-stick-to-bottom";

import { BoardBackgroundLayer } from "~/components/board/board-background-layer";
import { BoardDock } from "~/components/board/board-dock";
import { BoardToggle } from "~/components/board/board-toggle";
import { LazyBoundary, LazyLoadingFallback } from "~/components/lazy-boundary";
import { useBoard } from "~/hooks/use-board";
import { copyTextToClipboard } from "~/lib/clipboard";
import type { InsertDraft } from "~/lib/draft-insertion";

import {
  ConversationQuickJump,
  getConversationMessageAnchorId,
  scrollToConversationMessage,
  scrollToMatch,
} from "~/components/conversation-quick-jump";
import { ConversationQueuePanel, SendWait, useQueueWithdrawal } from "~/components/conversation-queue-panel";
import { continueWorkspaceKey, WorkspaceDestination, WorkspaceSends } from "~/components/workspace-send";
import {
  AgySpecialistPreview, CompanionDraftProvider, CompanionFrame, CompanionReports, CompanionRevisionLabel, CompanionToggle,
} from "~/components/companion-panel";
import { SpecialistMemoryReviews } from "~/components/specialist-memory-reviews";
import { useCompanion } from "~/hooks/use-companion";
import { WorkProgress, WorkToggle } from "~/components/work-controls";
import { useWork, WorkContactContext, type WorkDetail, type WorkVersion } from "~/hooks/use-work";
import { ReadingSurface } from "~/components/reading-surface";
import { ReplyNotesChip, ReplyNotesLayer } from "~/components/reply-notes";
import { holdsNotes, partsWithNotes } from "~/lib/reply-notes";
import { ConversationSettingsMenu } from "~/components/conversation-settings-menu";
import { NewConversationDelegation } from "~/components/collaboration-settings";
import { CONVERSATION_SIDEBAR_STYLE, ConversationSidebar } from "~/components/conversation-sidebar";
import { DesktopOnboardingCard } from "~/components/desktop-onboarding-card";
import {
  Conversation,
  ConversationContent,
  ConversationEmptyState,
} from "~/components/extended/conversation";
import {
  ConversationPinScroll,
  clearPendingHomeFirstSend,
  computePinExtraHeight,
  computePinTurnMinHeightCss,
  findTurnUserForRegenerate,
  groupConversationTurns,
  isPinnableMessage,
  rememberPendingHomeFirstSend,
  takePendingHomeFirstSend,
  type ActivePinPadState,
  type PinScrollRequest,
} from "~/components/conversation-pin";
import { ChatInput } from "~/components/input/chat-input";
import {
  BackgroundTasksContext,
  BackgroundTasksDrawer,
  BackgroundTasksStrip,
  extractBackgroundTaskCommands,
  useBackgroundTasks,
} from "~/components/background-tasks-panel";
import { IncomingDraft } from "~/components/input/draft-handoffs";
import { useDraftHandoffs } from "~/lib/draft-handoff";
import { EditRecovery, rawMessageText } from "~/components/edit-recovery";
import { CliPicker } from "~/components/cli-picker";
import { compressErrorKey, compressionRunKey, formatCompressResultMeta } from "~/lib/compress-helpers";
import {
  ContextDisplayToggleContext,
  OpenWorkingCopyContext,
  type ContextDisplayToggleValue,
} from "~/components/message/parts/tool-part";
import {
  ContextCollapsedMessages,
  ContextNoteCard,
} from "~/components/message/context-display-blocks";
import {
  buildContextDisplayRows,
  contextCollapsedPartKey,
  contextPartKey,
  getEffectiveContextDisplay,
  groupContextDisplayBlocks,
  hasContextDisplayChanges,
  planContextDisplayReveal,
  resolveContextScrollTarget,
  type ContextDisplayRow,
  type ContextDisplayTimelineBlock,
  type ContextScrollAnchorSnapshot,
} from "~/lib/context-display";
import type { ContextTarget } from "~/components/context-manager";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import {
  affectedCheckpointsForMessage,
  clearConversationContext,
  laterCheckpointsForCheckpointMessage,
  revokeContextRecord,
} from "@overlay/lib/compression";
import { ConversationNotices } from "~/components/conversation-notices";
import { conversationSizeInfo, lastContextTokens } from "~/lib/conversation-size";
import { MessageParts } from "~/components/message/message-part";
import { ChatMessage } from "~/components/message/chat-message";
import type { ToolApprovalHandler, ToolApprovalTargetOptions } from "~/components/message/parts/codemode-tool-part";
import { useConfigurationResults } from "~/components/message/configuration-result";
import { WorkspaceImageProvider } from "~/components/markdown/workspace-image-context";
import { workspaceImageContext } from "~/lib/workspace-image";
import { badgeVariants } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Drawer, DrawerContent, DrawerTitle } from "~/components/ui/drawer";
import { Popover, PopoverContent, PopoverTrigger } from "~/components/ui/popover";
import { Sheet, SheetContent, SheetTitle } from "~/components/ui/sheet";
import { ResizableHandle, ResizablePanel, ResizablePanelGroup } from "~/components/ui/resizable";
import { TypingIndicator } from "~/components/ui/typing-indicator";
import { SidebarInset, SidebarProvider, SidebarTrigger } from "~/components/ui/sidebar";
import { useIsMobile } from "~/hooks/use-mobile";
import { toConversationSummaryUpdate, useConversationList } from "~/hooks/use-conversation-list";
import { useConversationFork } from "~/hooks/use-conversation-fork";
import { getPanelDraft, panelSession, setPanelDraft, usePanelDraft } from "~/hooks/use-panel-draft";
import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import { useFolders } from "~/hooks/use-folders";
import { useCurrentModel } from "~/hooks/use-current-model";
import { getAssistantDisplayName, getModelDisplayName } from "~/lib/display";
import {
  EVENT_CLI_RUNTIME,
  agyEditableBody,
  cliCompactInput,
  cliExpectations,
  isFreehandAgy,
  isAgyLocalCommand,
  selectsFreehand,
  parseCliInput,
  cliOptionGroups,
  fetchCliChoices,
  fetchCliRuntime,
  requestCliCompact,
  type CliOptionGroup,
  type CliPanelSection,
  type CliRuntimeSnapshot,
  type ConversationCliPreviewResponse,
  fetchConversationCliPreview,
  formatCliSessionSummary,
  normalizeCliPermissionMode,
  resolveCliAgentName,
  resolveCliSessionDisplay,
  restartConversationCli,
  updateConversationCli,
} from "~/lib/cli";
import { isNoticeOnly } from "~/types/helpers";
import { downloadMarkdown, exportConversationToMarkdownAsync } from "~/lib/export-markdown";
import { isImeComposingEnter, useDesktopShortcuts } from "~/lib/desktop-shortcuts";
import {
  attachReadingPosition,
  READING_BOTTOM_THRESHOLD_PX,
  type ReadingAnchor,
  type ReadingPositionController,
  type ReadingPositionElement,
} from "~/lib/reading-position";
import { hasCapability, hasLoadedCapability, isDesktopHost } from "~/lib/runtime-capabilities";
import { readSidebarOpen, writeSidebarOpen } from "~/lib/sidebar-state";
import { fitPanelLayout, widenPanelLayout } from "~/lib/panel-layout";
import { cn } from "~/lib/utils";
import { extractErrorMessage, workspaceErrorText } from "~/lib/error";
import api, { ApiError, sse } from "~/services/api";
import { subscribeToEvent } from "~/services/events";
import { createConversationStream } from "~/lib/conversation-stream";
import {
  assistantWorkspaceIds,
  sameIdList,
  sameTarget,
  targetWorkspaceIds,
  useWorkspaceBinding,
  workspaceTarget,
} from "~/lib/workspace-binding";
import { recoverPendingSends, submitWorkspaceSend } from "~/lib/workspace-send";
import { type Draft, useChatInputStore, useAppStore, useSettingsStore } from "~/stores";
import type { EditingSession } from "~/stores/slices/types";
import { conversationDraftKey, selectedBranch } from "~/stores/slices/chat-input-slice";
import { displayScriptsSignature } from "@overlay/lib/tavern";
import { ActiveCharacterContext, useActiveCharacter } from "@overlay/hooks/use-active-character";
import {
  PreviewMessageContext,
  useWorkbench,
  useWorkbenchController,
  WorkbenchProvider,
} from "~/components/workbench/workbench-context";
import {
  type AgyProfileMode,
  type ContextDisplay,
  type ConversationTurnResultEventDto,
  resolveChatScrollMode,
  type AttachedSendDto,
  type CliRuntimeEvent,
  type CompressStateDto,
  type ConversationCliSession,
  type ConversationDto,
  type CustomCliAgentConfig,
  type HistoryChoice,
  type HistoryRef,
  type MessageNodeDto,
  type MessageQueueDto,
  type UploadFilesResponseDto,
  type MessageDeletionImpact,
  type MessageDto,
  type ProviderModel,
  type QueuedMessageDto,
  type SendMessageRequest,
  type Settings,
  type UIMessagePart,
  type WorkspaceTarget,
} from "~/types";
import { Check, Folder, Loader2, LogOut, MessageSquare, RotateCw, Terminal, UsersRound, X } from "lucide-react";
import Logo from "~/components/logo";
import type { GroupImperativeHandle } from "react-resizable-panels";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { v4 as uuidv4 } from "uuid";
import i18n, { ensureI18nNamespaces } from "~/i18n";

const BOARD_I18N_NAMESPACES = ["board", "boardManagement"] as const;
const WORKSPACE_CHAT_I18N_NAMESPACES = ["workspace", "settings", "translator"] as const;
const CONTEXT_MANAGER_I18N_NAMESPACES = ["tavern", "settings"] as const;
const COMPRESS_I18N_NAMESPACES = ["settings"] as const;

/** 专注模式：聊天 | 编辑器（居中）| 文件列表，百分比 */
const FOCUS_LAYOUT = { chat: 28, workspace: 50, "focus-list": 22 };
/** 专注模式下工作区分成两栏时：编辑区从聊天栏多分一些，文件列表宽度不变。 */
const FOCUS_SPLIT_LAYOUT = { chat: 20, workspace: 58, "focus-list": 22 };
/** 工作区两栏时面板窄于这个宽度（每栏不到 360px）就自动加宽到 [SPLIT_WORKSPACE_SIZE]%，退出两栏时恢复。 */
const SPLIT_MIN_WORKSPACE_PX = 720;
const SPLIT_WORKSPACE_SIZE = 65;

const WorkspaceChatPanel = React.lazy(() =>
  import("@overlay/components/workspace/workspace-chat-panel").then((module) => ({
    default: module.WorkspaceChatPanel,
  })),
);

const WorkbenchHost = React.lazy(() =>
  import("~/components/workbench/workbench-host").then((module) => ({
    default: module.WorkbenchHost,
  })),
);

const WorkPanel = React.lazy(() =>
  import("~/components/work-panel").then((module) => ({
    default: module.WorkPanel,
  })),
);

const BoardPaneContent = React.lazy(() =>
  import("~/components/board/board-pane").then((module) => ({
    default: module.BoardPaneContent,
  })),
);

const BoardPaneSheet = React.lazy(() =>
  import("~/components/board/board-pane").then((module) => ({
    default: module.BoardPaneSheet,
  })),
);

const BoardFullscreenOverlay = React.lazy(() =>
  import("~/components/board/board-pane").then((module) => ({
    default: module.BoardFullscreenOverlay,
  })),
);

const BoardTools = React.lazy(() =>
  import("~/components/board/board-tools").then((module) => ({
    default: module.BoardTools,
  })),
);

const BoardEntityDossier = React.lazy(() =>
  import("~/components/board/board-entity-dossier").then((module) => ({
    default: module.BoardEntityDossier,
  })),
);

const BoardFloatWindow = React.lazy(() =>
  import("~/components/board/board-float-window").then((module) => ({
    default: module.BoardFloatWindow,
  })),
);

const BoardLightbox = React.lazy(() =>
  import("~/components/board/board-lightbox").then((module) => ({
    default: module.BoardLightbox,
  })),
);

const BoardLinkDialog = React.lazy(() =>
  import("~/components/board/board-link-dialog").then((module) => ({
    default: module.BoardLinkDialog,
  })),
);

const ContextManager = React.lazy(() =>
  import("~/components/context-manager").then((module) => ({
    default: module.ContextManager,
  })),
);

const CompressDialog = React.lazy(() =>
  import("~/components/compress-dialog").then((module) => ({
    default: module.CompressDialog,
  })),
);

const CompressReviewDialog = React.lazy(() =>
  import("~/components/compress-dialog").then((module) => ({
    default: module.CompressReviewDialog,
  })),
);

const ContextRecordsDialog = React.lazy(() =>
  import("~/components/context-records-dialog").then((module) => ({
    default: module.ContextRecordsDialog,
  })),
);

const ContextUsageDialog = React.lazy(() =>
  import("~/components/context-usage-dialog").then((module) => ({
    default: module.ContextUsageDialog,
  })),
);

interface SelectedNodeMessage {
  node: MessageNodeDto;
  message: MessageNodeDto["messages"][number];
}

interface MessageLocation {
  visible: boolean;
  node: MessageNodeDto;
  path: HistoryRef[];
  replyEpoch: number;
  pathStamp: string;
}

interface MessageUndo {
  token: string;
  edited: boolean;
  expires: number;
}

function replyExpectations({ replyEpoch, pathStamp }: ConversationDto | MessageLocation) {
  return { expectedReplyEpoch: replyEpoch, expectedPathStamp: pathStamp };
}

function followingReply(detail: ConversationDto, messageId: string) {
  const messages = detail.messages.map(node => node.messages[node.selectIndex]);
  const index = messages.findIndex(item => item.id === messageId);
  const reply = messages[index]?.role === "USER" && messages[index + 1]?.role === "ASSISTANT" &&
    !messages[index + 1].isContextCheckpoint ? index + 1 : index;
  return messages.slice(reply + 1).map(item => item.id);
}
type ConversationSummaryUpdater = (update: ReturnType<typeof toConversationSummaryUpdate>) => void;

const EDIT_DRAFT_ATTACHMENT_MARK = "__from_message_attachment";
const EDIT_DRAFT_SOURCE_INDEX = "__from_message_source_index";
const EMPTY_INPUT_ATTACHMENTS: UIMessagePart[] = [];
const EMPTY_SUGGESTIONS: string[] = [];

interface EditDraft {
  text: string;
  attachments: UIMessagePart[];
  sourceParts: UIMessagePart[];
  textPartIndex: number | null;
}

interface FileRequest {
  name: string;
  choose: (file: File | null) => void;
}

async function sendWithAttachments(
  send: (files: Record<number, number>) => Promise<unknown>,
  show: (request: FileRequest | null) => void,
): Promise<{ sent: boolean; replaced: boolean }> {
  const replacements: Record<number, number> = {};
  while (true) {
    try {
      await send(replacements);
      return { sent: true, replaced: Object.keys(replacements).length > 0 };
    } catch (error) {
      const slot = error instanceof ApiError && /^AGY_FILE_(\d+)$/.exec(error.errorCode ?? "");
      if (!slot || !(error instanceof ApiError)) throw error;
      const file = await new Promise<File | null>(choose => show({ name: error.message, choose }));
      show(null);
      if (!file) return { sent: false, replaced: false };
      const data = new FormData();
      data.append("files", file, file.name);
      const uploaded = await api.postMultipart<UploadFilesResponseDto>("files/upload", data);
      if (!uploaded.files.length) {
        toast.error(uploaded.rejected?.[0]?.fileName ?? file.name);
        return { sent: false, replaced: false };
      }
      replacements[Number(slot[1])] = uploaded.files[0].id;
    }
  }
}

function createHomeDraftId() {
  return `home-${uuidv4()}`;
}

function hasHomeDraft(draft: Draft | undefined): draft is Draft {
  return Boolean(draft && (draft.title || draft.text || draft.parts.length || draft.notes?.length ||
    draft.modeInjectionIds?.length || draft.lorebookIds?.length || draft.diceIds?.length));
}

function truncatePreviewText(value: string, maxLength = 48): string {
  if (value.length <= maxLength) {
    return value;
  }

  return `${value.slice(0, maxLength)}...`;
}

// Collapse whitespace cheaply: slice a bounded window first so streaming-sized
// messages never run the regex over the full body.
function collapseWhitespaceForPreview(value: string, maxLength = 48): string {
  return value
    .slice(0, maxLength + 8)
    .replace(/\s+/g, " ")
    .trimEnd();
}

function getQuickJumpCheckpointKind(
  message: MessageDto,
): "compressed" | "cleared" | "stale" | undefined {
  if (!message.isContextCheckpoint) return undefined;
  if (message.cliHistoryStatus === "stale") return "stale";
  const hasText = message.parts.some(
    (part) => part.type === "text" && part.text.trim().length > 0,
  );
  if (message.checkpointMeta?.kind === "clear" || !hasText) return "cleared";
  return "compressed";
}

function getQuickJumpPreview(
  message: MessageDto,
  t: (key: string, options?: Record<string, unknown>) => string,
): string {
  const checkpointKind = getQuickJumpCheckpointKind(message);
  if (checkpointKind === "cleared") {
    return t("common:quick_jump.checkpoint_cleared");
  }
  const textPreview = message.parts
    .filter((part): part is Extract<UIMessagePart, { type: "text" }> => part.type === "text")
    .map((part) => part.text.trim())
    .find((text) => text.length > 0);

  if (textPreview) {
    return truncatePreviewText(collapseWhitespaceForPreview(textPreview));
  }

  const fallbackPart = message.parts.find(Boolean);
  if (!fallbackPart) return t("conversations.preview.empty_message");

  switch (fallbackPart.type) {
    case "image":
      return t("conversations.preview.image");
    case "video":
      return t("conversations.preview.video");
    case "audio":
      return t("conversations.preview.audio");
    case "document":
      return fallbackPart.fileName.trim().length > 0
        ? t("conversations.preview.document_with_name", {
            name: truncatePreviewText(fallbackPart.fileName.trim(), 32),
          })
        : t("conversations.preview.document");
    case "reasoning":
      return fallbackPart.reasoning.trim().length > 0
        ? truncatePreviewText(collapseWhitespaceForPreview(fallbackPart.reasoning.trim()))
        : t("conversations.preview.thinking");
    case "tool":
    case "server_tool":
      return fallbackPart.toolName.trim().length > 0
        ? t("conversations.preview.tool_with_name", {
            name: truncatePreviewText(fallbackPart.toolName.trim(), 32),
          })
        : t("conversations.preview.tool_call");
    case "text":
    case "notice":
      return t("conversations.preview.empty_message");
  }
}

function isAttachmentPart(
  part: UIMessagePart,
): part is Extract<UIMessagePart, { type: "image" | "video" | "audio" | "document" }> {
  return (
    part.type === "image" ||
    part.type === "video" ||
    part.type === "audio" ||
    part.type === "document"
  );
}

function getLastTextPartIndex(parts: UIMessagePart[]): number | null {
  for (let index = parts.length - 1; index >= 0; index -= 1) {
    if (parts[index]?.type === "text") {
      return index;
    }
  }

  return null;
}

function editableBoundary(parts: UIMessagePart[]): number {
  return parts.reduce(
    (start, part, index) => (part.type === "tool" || part.type === "server_tool" ? index + 1 : start),
    0,
  );
}

function getDraftSourceIndex(part: UIMessagePart): number | null {
  const value = part.metadata?.[EDIT_DRAFT_SOURCE_INDEX];
  return typeof value === "number" ? value : null;
}

function toEditAttachments(parts: UIMessagePart[], startIndex = 0): UIMessagePart[] {
  return parts.flatMap((part, index) => {
    if (index < startIndex || !isAttachmentPart(part)) return [];

    return [
      {
        ...part,
        metadata: {
          ...part.metadata,
          [EDIT_DRAFT_ATTACHMENT_MARK]: true,
          [EDIT_DRAFT_SOURCE_INDEX]: index,
        },
      },
    ];
  });
}

function toEditDraft(message: MessageDto): EditDraft | null {
  const textPartIndex = getLastTextPartIndex(message.parts);
  const text =
    textPartIndex !== null && message.parts[textPartIndex]?.type === "text"
      ? message.parts[textPartIndex].text
      : "";

  const attachments = toEditAttachments(message.parts);

  if (text.trim().length === 0 && attachments.length === 0) {
    return null;
  }

  return {
    text,
    attachments,
    sourceParts: message.parts,
    textPartIndex,
  };
}

// An accepted or interrupted request may already reference the upload in a saved message.
// The image detail toggle replaces the part but keeps its metadata.
const submittedUploads = new WeakSet<object>();

function protectSubmittedUploads(parts: UIMessagePart[]) {
  for (const part of parts) {
    if (part.metadata?.fileId != null) submittedUploads.add(part.metadata);
  }
}

function shouldDeleteAttachmentFileOnRemove(part: UIMessagePart): boolean {
  if (part.metadata && (part.metadata[EDIT_DRAFT_ATTACHMENT_MARK] || submittedUploads.has(part.metadata))) return false;
  const fileId = part.metadata?.fileId;
  const { drafts, firstSends } = useChatInputStore.getState();
  if (fileId == null) return true;
  if (Object.values(firstSends).some(send => send.draft.parts.some(other => other.metadata?.fileId === fileId))) return false;
  return !Object.values(drafts).some(draft =>
    draft.webAttempt?.parts.some(other => other.metadata?.fileId === fileId) ||
    draft.parts.some(other => (other !== part || draft.recovery) && other.metadata?.fileId === fileId)
  );
}

const isOriginalAttachment = (part: UIMessagePart) => !!part.metadata?.[EDIT_DRAFT_ATTACHMENT_MARK];

function stripEditDraftMetadata(parts: UIMessagePart[]): UIMessagePart[] {
  return parts.map((part) => {
    if (!part.metadata) {
      return part;
    }

    const hasEditMark =
      EDIT_DRAFT_ATTACHMENT_MARK in part.metadata || EDIT_DRAFT_SOURCE_INDEX in part.metadata;
    if (!hasEditMark) {
      return part;
    }

    const nextMetadata = { ...part.metadata };
    delete nextMetadata[EDIT_DRAFT_ATTACHMENT_MARK];
    delete nextMetadata[EDIT_DRAFT_SOURCE_INDEX];

    return {
      ...part,
      metadata: Object.keys(nextMetadata).length > 0 ? nextMetadata : undefined,
    };
  });
}

function buildEditedParts(session: EditingSession, draftParts: UIMessagePart[]): UIMessagePart[] {
  const textPart = draftParts.find(
    (part): part is Extract<UIMessagePart, { type: "text" }> => part.type === "text",
  );
  const editedText = textPart?.text ?? "";

  const retainedAttachmentIndexes = new Set<number>();
  const appendedAttachments: UIMessagePart[] = [];

  draftParts.forEach((part) => {
    if (!isAttachmentPart(part)) return;

    if (part.metadata?.[EDIT_DRAFT_ATTACHMENT_MARK] === true) {
      const sourceIndex = getDraftSourceIndex(part);
      if (sourceIndex !== null) {
        retainedAttachmentIndexes.add(sourceIndex);
      }
      return;
    }

    appendedAttachments.push(part);
  });

  const preservedParts: UIMessagePart[] = [];

  session.sourceParts.forEach((part, index) => {
    if (session.textPartIndex !== null && index === session.textPartIndex && part.type === "text") {
      preservedParts.push({ ...part, text: editedText });
      return;
    }

    if (isAttachmentPart(part)) {
      if (retainedAttachmentIndexes.has(index)) {
        preservedParts.push(part);
      }
      return;
    }

    preservedParts.push(part);
  });

  if (session.textPartIndex === null && textPart && textPart.text.trim().length > 0) {
    return [textPart, ...preservedParts, ...appendedAttachments];
  }

  return [...preservedParts, ...appendedAttachments];
}

function buildHistoryEditedParts(
  session: EditingSession,
  fragmentTexts: string[],
  draftAttachments: UIMessagePart[],
): UIMessagePart[] {
  if (session.history?.originalSummary !== undefined) {
    return [{ type: "text", text: fragmentTexts[0] ?? "" }];
  }
  if (session.history?.textSlots) {
    return fragmentTexts.map(text => ({ type: "text", text }));
  }

  const boundary = editableBoundary(session.sourceParts);
  const retainedAttachmentIndexes = new Set<number>();
  const appendedAttachments: UIMessagePart[] = [];

  draftAttachments.forEach((part) => {
    if (!isAttachmentPart(part)) return;

    if (part.metadata?.[EDIT_DRAFT_ATTACHMENT_MARK] === true) {
      const sourceIndex = getDraftSourceIndex(part);
      if (sourceIndex !== null) retainedAttachmentIndexes.add(sourceIndex);
      return;
    }

    appendedAttachments.push(part);
  });

  const preservedParts: UIMessagePart[] = [];
  let textSlot = 0;

  session.sourceParts.forEach((part, index) => {
    if (index < boundary) {
      preservedParts.push(part);
      return;
    }

    if (part.type === "text") {
      const nextText = fragmentTexts[textSlot++] ?? "";
      if (nextText.trim().length > 0 || fragmentTexts.length > 1) {
        preservedParts.push({ type: "text", text: nextText });
      }
      return;
    }

    if (isAttachmentPart(part)) {
      if (draftAttachments.length === 0 || retainedAttachmentIndexes.has(index)) {
        preservedParts.push(part);
      }
      return;
    }

    preservedParts.push(part);
  });

  if (textSlot === 0) {
    const inserted = fragmentTexts[0] ?? "";
    if (inserted.trim().length > 0) {
      preservedParts.splice(boundary, 0, { type: "text", text: inserted });
    }
  }

  return [...preservedParts, ...appendedAttachments];
}

function useConversationDetail(
  activeId: string | null,
  updateSummary: ConversationSummaryUpdater,
  onStreamError?: () => void,
) {
  const { t } = useTranslation("page");
  const callbacks = React.useRef({ updateSummary, onStreamError });
  callbacks.current = { updateSummary, onStreamError };

  // A fresh store for every visit masks the previous conversation during render,
  // not one effect later. Even A -> B -> A cannot reuse A's old callbacks/state.
  const stream = React.useMemo(() => createConversationStream(activeId, {
    awaitingFirstSave: Boolean(activeId && useAppStore.getState().firstSends?.[activeId]),
    connect: (handlers, signal) => sse(`conversations/${activeId}/stream`, handlers, { signal, searchParams: { feedback: true } }),
    onSummary: (conversation) => {
      const { firstSends } = useAppStore.getState();
      if (firstSends?.[conversation.id]) {
        const next = { ...firstSends };
        delete next[conversation.id];
        useAppStore.setState({ firstSends: next });
      }
      callbacks.current.updateSummary(toConversationSummaryUpdate(conversation));
    },
    onClock: (serverTime) => useAppStore.getState().setClockOffset(serverTime),
    onGenerationError: () => {
      callbacks.current.onStreamError?.();
    },
  }), [activeId]);
  const state = React.useSyncExternalStore(stream.subscribe, stream.getSnapshot, stream.getSnapshot);
  React.useEffect(() => {
    stream.start();
    return stream.stop;
  }, [stream]);

  // Pause idle `/conversations/{id}/stream` after the tab stays hidden > 20s while NOT
  // generating, freeing an HTTP/1.1 connection slot; reconnect immediately on foreground.
  const isGeneratingRef = React.useRef(false);
  isGeneratingRef.current = Boolean(state.detail?.isGenerating);
  React.useEffect(() => {
    if (!activeId || typeof document === "undefined") return;
    const HIDDEN_STREAM_PAUSE_MS = 20_000;
    let hideTimer: ReturnType<typeof setTimeout> | null = null;
    let pausedWhileHidden = false;

    const clearHideTimer = () => {
      if (hideTimer !== null) {
        clearTimeout(hideTimer);
        hideTimer = null;
      }
    };

    const schedulePauseIfHidden = () => {
      clearHideTimer();
      if (document.visibilityState !== "hidden" || pausedWhileHidden || isGeneratingRef.current) {
        return;
      }
      const status = stream.getSnapshot().status;
      if (status === "unauthorized" || status === "forbidden" || status === "not-found") {
        return;
      }
      hideTimer = setTimeout(() => {
        hideTimer = null;
        if (document.visibilityState !== "hidden" || isGeneratingRef.current) return;
        const currentStatus = stream.getSnapshot().status;
        if (
          currentStatus === "unauthorized" ||
          currentStatus === "forbidden" ||
          currentStatus === "not-found"
        ) {
          return;
        }
        pausedWhileHidden = true;
        stream.stop();
      }, HIDDEN_STREAM_PAUSE_MS);
    };

    const onVisibilityChange = () => {
      if (document.visibilityState === "hidden") {
        schedulePauseIfHidden();
      } else {
        clearHideTimer();
        if (pausedWhileHidden) {
          pausedWhileHidden = false;
          stream.start();
        }
      }
    };

    document.addEventListener("visibilitychange", onVisibilityChange);
    const unsubscribeStream = stream.subscribe(() => {
      const generating = Boolean(stream.getSnapshot().detail?.isGenerating);
      isGeneratingRef.current = generating;
      if (
        document.visibilityState === "hidden" &&
        !generating &&
        !pausedWhileHidden &&
        hideTimer === null
      ) {
        schedulePauseIfHidden();
      } else if (generating && hideTimer !== null) {
        clearHideTimer();
      }
    });

    if (document.visibilityState === "hidden") {
      schedulePauseIfHidden();
    }

    return () => {
      clearHideTimer();
      unsubscribeStream();
      document.removeEventListener("visibilitychange", onVisibilityChange);
    };
  }, [activeId, stream]);

  const { detail } = state;
  const detailAssistantId = detail?.assistantId ?? null;
  const displaySignature = useSettingsStore((store) => displayScriptsSignature(store.settings, detailAssistantId));
  React.useEffect(() => {
    // Display-only text is projected by the server. Reconnect for a new SSE
    // baseline, never fetch the database's possibly older message tree.
    stream.setDisplaySignature(detailAssistantId, displaySignature);
  }, [stream, detailAssistantId, displaySignature]);

  const selectedNodeMessages = React.useMemo<SelectedNodeMessage[]>(() => {
    if (!detail) return [];
    return detail.messages.map((node) => ({
      node,
      message: node.messages[node.selectIndex] ?? node.messages[0],
    }));
  }, [detail]);
  const syncing = state.status !== "idle" && state.status !== "live";
  const syncError = state.status === "unauthorized"
    ? t("common:web_auth_gate.title")
    : state.error || t("conversations.errors.load_detail_failed");

  return {
    detail,
    stream,
    detailLoading: !detail && state.status === "connecting",
    detailError: !detail && syncing && state.status !== "connecting" ? syncError : null,
    selectedNodeMessages,
    queue: state.queue,
    scopedRuntime: state.cliRuntime,
    attachedSend: state.attachedSend,
    cacheWarm: state.cacheWarm,
    compressState: state.compressState,
    compressSuggestion: state.compressSuggestion,
    generationErrors: state.generationErrors,
    turnResults: state.turnResults,
    cliErrors: state.cliErrors,
    cliTitleFailures: state.cliTitleFailures,
    refineProgress: state.refineProgress,
    syncing,
    syncStatus: state.status,
    syncNotice: syncing && detail
      ? state.status === "connecting"
        ? t("conversations.empty_state.loading_description")
        : `${syncError} · ${t("conversations.compress.retry")}`
      : null,
  };
}

interface BlockedSend {
  attached: AttachedSendDto | null;
  owner: string;
  draft: Draft;
  answer: boolean;
  previewToken?: string;
  target?: WorkspaceTarget;
  binding?: ReturnType<typeof useWorkspaceBinding>;
  operation?: string;
}

function releaseCancelledAttempt(owner: string, operation: string) {
  const state = useChatInputStore.getState();
  const attempt = state.drafts[owner]?.webAttempt;
  if (attempt?.operation !== operation) return;
  if (attempt.replaced) {
    state.keepPrevious(owner, operation, { text: attempt.text, parts: attempt.parts, webAttempt: attempt }, "withdrawn");
  } else state.clearDraft("previous:" + operation);
  useChatInputStore.setState(({ drafts }) => ({
    drafts: { ...drafts, [owner]: { ...drafts[owner], webAttempt: undefined } },
  }));
}

function blockedSendChanged(
  original: BlockedSend,
  owner: string | null,
  draft: Draft | undefined,
  attached: AttachedSendDto | null | undefined,
  target: WorkspaceTarget | undefined,
  binding: ReturnType<typeof useWorkspaceBinding>,
) {
  if (original.owner !== owner || original.draft !== draft || !original.attached) return true;
  if (original.attached.runId || attached) {
    if (original.attached.messageId !== attached?.messageId || original.attached.runId !== attached.runId) return true;
  }
  if (!original.target) return !!target || !!binding;
  if (!target || !original.attached.runId || (binding && binding !== original.binding)) return true;
  if (original.binding && !binding) {
    if (original.binding.scope === "conversation") {
      return Boolean(target.locked) !== original.binding.locked ||
        !sameIdList(targetWorkspaceIds(target), original.binding.workspaceIds);
    }
    const saved = useSettingsStore.getState().settings?.assistants.find(item => item.id === target.assistantId);
    const nextIds = saved ? assistantWorkspaceIds(saved) : [];
    const nextPrimary = nextIds[0] ?? null;
    const primaryChanged = original.target.workspaceId !== nextPrimary;
    const resolvedBindingId = saved?.workspaceBindingId
      ? (original.target.bindingId.startsWith("unlock:")
          ? `${original.target.bindingId.slice(0, original.target.bindingId.lastIndexOf(":"))}:${saved.workspaceBindingId}`
          : saved.workspaceBindingId)
      : "";
    return saved?.workspaceBindingOperation !== original.binding.operation || !sameTarget(target, {
      ...original.target,
      bindingId: resolvedBindingId,
      workspaceId: nextPrimary,
      extraWorkspaceIds: nextIds.slice(1),
      workspaceCwd: primaryChanged ? null : original.target.workspaceCwd,
      workspaceCwdScoped: primaryChanged ? true : original.target.workspaceCwdScoped,
    });
  }
  return !sameTarget(target, original.target);
}

function useDraftInputController({
  activeId,
  routeId,
  currentAssistantId,
  expectedCliAgentId,
  expectedFreehand,
  expectedWorkspace,
  binding,
  agy,
  onHistoryReview,
  pureText,
  onCliConflict,
  attachedSend,
  onAttachedSendBlocked,
  homeDraftId,
  mainKey,
  branch,
  editKey,
  attachmentKey,
  setHomeDraftId,
  useConversationPromptInjection,
  folderId,
  navigate,
  refreshList,
  isDesktop,
  onBeginSend,
  onSendConfirmed,
  onSendCancelled,
}: {
  activeId: string | null;
  routeId?: string;
  currentAssistantId: string | null;
  expectedCliAgentId: string;
  expectedFreehand: boolean;
  expectedWorkspace?: WorkspaceTarget;
  binding: ReturnType<typeof useWorkspaceBinding>;
  agy: boolean;
  onHistoryReview: () => void;
  pureText: boolean;
  onCliConflict: () => void;
  attachedSend?: AttachedSendDto | null;
  onAttachedSendBlocked?: (blocked: BlockedSend) => void;
  homeDraftId: string;
  mainKey?: string;
  branch?: string;
  editKey?: string;
  attachmentKey?: string;
  setHomeDraftId: (key: string) => void;
  useConversationPromptInjection: boolean;
  /** 侧边栏当前选中的文件夹；新会话的首条消息归入它 */
  folderId: string | null;
  navigate: ReturnType<typeof useNavigate>;
  refreshList: () => void;
  isDesktop: boolean;
  onBeginSend?: (payload: {
    conversationId: string;
    operationId: string;
    messageId?: string;
    branchKey?: string;
  }) => { seq: number; visitToken: number } | null;
  onSendConfirmed?: (payload: {
    token: { seq: number; visitToken: number };
    messageId?: string;
    queueRunId?: string;
    confirmedByHttp?: boolean;
  }) => void;
  onSendCancelled?: (token: { seq: number; visitToken: number }) => void;
}) {
  const ready = useChatInputStore(state => state.draftsReady);
  React.useEffect(() => {
    if (!ready) return;
    recoverPendingSends();
    window.addEventListener("online", recoverPendingSends);
    return () => window.removeEventListener("online", recoverPendingSends);
  }, [ready]);
  const draftKey = ready ? editKey ?? mainKey ?? (!routeId && currentAssistantId ? homeDraftId : null) : null;
  const attachmentDraftKey = ready ? attachmentKey ?? draftKey : null;
  const draft = useChatInputStore(
    React.useCallback((state) => (draftKey ? state.drafts[draftKey] : undefined), [draftKey]),
  );
  const attachmentDraft = useChatInputStore(
    React.useCallback(
      (state) => (attachmentDraftKey ? state.drafts[attachmentDraftKey] : undefined),
      [attachmentDraftKey],
    ),
  );

  // A re-opened editor can check an outstanding receipt without re-sending its content.
  React.useEffect(() => {
    if (!draftKey) return;
    const old = useChatInputStore.getState().drafts[draftKey]?.webAttempt;
    if (!old) return;
    const controller = new AbortController();
    const check = async () => {
      const status = await api.get<{ accepted: boolean; phase?: string }>(
        `conversations/${old.conversation}/send-receipt/${old.operation}`,
        { signal: controller.signal, retry: 0 },
      ).catch(() => undefined);
      if (controller.signal.aborted) return;
      const state = useChatInputStore.getState();
      const current = state.drafts[draftKey];
      if (status?.phase === "CANCELLED") {
        releaseCancelledAttempt(draftKey, old.operation);
        return;
      }
      if (!status?.accepted) {
        if (current?.webAttempt?.operation === old.operation && !current.webAttempt.handled && !state.drafts["previous:" + old.operation]) {
          state.keepPrevious(draftKey, old.operation, { text: old.text, parts: old.parts, webAttempt: old }, status ? "missing" : "unknown");
        }
        return;
      }
      state.clearDraft("previous:" + old.operation);
      if (current?.webAttempt?.operation !== old.operation) return;
      const same = !current.webAttempt.replaced && current.text === old.text && current.parts === old.parts;
      state.finishDraftSubmission(draftKey, draftKey, same ? current : { text: old.text, parts: old.parts, webAttempt: old });
      toast.info(i18n.t("common:chat_core.tavern_scripts_already_received"));
    };
    void check();
    window.addEventListener("online", check);
    return () => {
      controller.abort();
      window.removeEventListener("online", check);
    };
  }, [draftKey]);

  const setDraftText = useChatInputStore((state) => state.setText);
  const addDraftParts = useChatInputStore((state) => state.addParts);
  const removeDraftPart = useChatInputStore((state) => state.removePartAt);
  const getSubmitParts = useChatInputStore((state) => state.getSubmitParts);

  const [inputBusy, setInputBusy] = React.useState(false);
  const [changing, setChanging] = React.useState(false);
  const visit = React.useRef<{ sends: number; changing: boolean; scriptChat?:string } | null>(null);
  const reserveScriptChat = React.useCallback(() => {
    const source=visit.current;
    if(!source||source.changing)throw new Error(i18n.t("page:conversations.assistant_changed"));
    return activeId??(source.scriptChat??=uuidv4());
  },[activeId]);
  React.useLayoutEffect(() => {
    setChanging(false);
    if ((routeId ?? null) !== activeId) return;
    visit.current = { sends: 0, changing: false };
    return () => { visit.current = null; };
  }, [activeId, routeId, currentAssistantId, draftKey, folderId]);

  const inputText = draft?.text ?? "";
  const inputAttachments = attachmentDraft?.parts ?? EMPTY_INPUT_ATTACHMENTS;

  const handleInputTextChange = React.useCallback(
    (text: string) => {
      if (!draftKey) return;
      setDraftText(draftKey, text);
    },
    [draftKey, setDraftText],
  );

  const handleAddInputParts = React.useCallback(
    (parts: UIMessagePart[]) => {
      if (!attachmentDraftKey || parts.length === 0) return false;
      // A late upload still belongs to its original assistant, unless that draft was discarded.
      const store = useChatInputStore.getState();
      if (editKey && !store.drafts[attachmentDraftKey]) return false;
      if (!activeId && currentAssistantId && (store.homeDraftKeys[currentAssistantId] ?? `home-${currentAssistantId}`) !== draftKey) return false;
      addDraftParts(attachmentDraftKey, parts);
      return true;
    },
    [activeId, addDraftParts, attachmentDraftKey, currentAssistantId, draftKey, editKey],
  );

  const handleRemoveInputPart = React.useCallback(
    (index: number, part: UIMessagePart) => {
      if (!attachmentDraftKey) return;
      const parts = useChatInputStore.getState().drafts[attachmentDraftKey]?.parts;
      if (!parts) return;
      removeDraftPart(attachmentDraftKey, parts[index] === part ? index : parts.indexOf(part));
    },
    [attachmentDraftKey, removeDraftPart],
  );

  const latestAttached = React.useRef(attachedSend);
  latestAttached.current = attachedSend;
  const handleSubmit = React.useCallback(
    async (answer = true, previewToken?: string, skip?: BlockedSend) => {
      if (!draftKey || editKey || (!activeId && !currentAssistantId)) return;
      const source = visit.current;
      if (!source || source.changing) throw new Error(i18n.t("page:conversations.cli.picker_changed"));

      if (!skip && !holdsNotes(useChatInputStore.getState().drafts[draftKey]?.text ?? "", !!expectedCliAgentId)) {
        useChatInputStore.getState().mergeNotes(draftKey);
      }
      const store = useChatInputStore.getState();
      if (skip && blockedSendChanged(skip, draftKey, store.drafts[draftKey], latestAttached.current, expectedWorkspace, binding)) {
        throw new Error(i18n.t("input:workspace.blocked_changed"));
      }
      const parts = store.getSubmitParts(draftKey);
      if (parts.length === 0) return;
      if (binding && !expectedWorkspace) throw new Error(i18n.t("input:workspace.wait_preview"));

      if (activeId && !skip && attachedSend && onAttachedSendBlocked) {
        onAttachedSendBlocked({
          attached: attachedSend, owner: draftKey, draft: store.drafts[draftKey], answer, previewToken,
          target: expectedWorkspace, binding,
        });
        return;
      }

      let submitted = store.drafts[draftKey];
      const history = answer ? submitted.history : undefined;
      if (history && (history.review || binding || !expectedWorkspace || !sameTarget(history.target, expectedWorkspace))) {
        onHistoryReview();
        return;
      }
      const historyChoice = history?.choice;
      const staged = !!expectedWorkspace && (agy || !!binding || !!historyChoice);
      const track = staged || currentAssistantId &&
        useSettingsStore.getState().settings?.assistants.some(item => item.id === currentAssistantId && item.tavernMode);
      const key = staged ? JSON.stringify([expectedWorkspace, historyChoice, binding?.operation, answer, previewToken]) :
        track ? JSON.stringify([currentAssistantId, parts, answer, previewToken, submitted.title,
          submitted.modeInjectionIds, submitted.lorebookIds, submitted.diceIds, ...(expectedWorkspace ? [expectedWorkspace] : [])]) : "";
      const retry = key && submitted.webAttempt?.key === key && !submitted.webAttempt.replaced ? submitted.webAttempt : undefined;
      const conversationId = activeId ?? retry?.conversation ?? source.scriptChat ?? uuidv4();
      if (binding && !activeId) source.scriptChat = conversationId;
      const webOperation = track ? skip?.operation ?? history?.operation ?? retry?.operation ?? uuidv4() : undefined;
      const clientMessageId = retry?.messageId ?? uuidv4();
      let confirmedMessageId: string | undefined = previewToken ? undefined : clientMessageId;
      let confirmedQueueRunId: string | undefined;
      let confirmedAppliedByReceipt = false;
      // Track the submitted prefix before the first await. Deleting and then
      // retyping the same characters creates a new draft, even after reload.
      if (webOperation) {
        submitted = { ...submitted, webAttempt: {
          key, operation: webOperation, messageId: clientMessageId, conversation: conversationId, text: submitted.text, parts: submitted.parts,
          position: store.draftPositions[draftKey],
        } };
        if (!staged) useChatInputStore.setState(state => ({ drafts: { ...state.drafts, [draftKey]: submitted } }));
      }
      protectSubmittedUploads(parts);
      source.sends++;
      const recovery = sendRecovery(pureText, answer, previewToken, expectedCliAgentId, expectedFreehand);
      const effectiveOperationId = (webOperation && (!recovery || staged)) ? webOperation : clientMessageId;
      // D3: 首个 await 之前按当前访问预登记待确认请求，保证在途手势让权与切页防串页
      const pendingPinToken = activeId
        ? onBeginSend?.({
            conversationId,
            operationId: effectiveOperationId,
            messageId: confirmedMessageId,
            branchKey: mainKey,
          }) ?? null
        : null;
      const request = {
        ...recovery,
        parts,
        answer,
        messageId: clientMessageId,
        ...(skip?.attached && { skipAttachedMessageId: skip.attached.messageId }),
        ...(skip?.attached?.runId && { expectedRunId: skip.attached.runId }),
        ...(answer && !recovery && currentAssistantId && scriptVisitFor(conversationId, currentAssistantId)),
        ...(webOperation && (!recovery || staged) && { webOperation }),
        expectedWorkspace,
        historyChoice,
        previewToken,
        expectedCliAgentId,
        expectedFreehand,
        ...(activeId && (!recovery || staged) && branch !== undefined && { expectedBranch: branch }),
        ...(!activeId && currentAssistantId ? { expectedAssistantId: currentAssistantId } : {}),
        ...(!activeId && submitted.title ? { initialTitle: submitted.title } : {}),
        ...(!activeId && folderId ? { folderId } : {}),
        ...(!activeId && useConversationPromptInjection
          ? store.getPromptInjectionIds(draftKey)
          : {}),
      } satisfies SendMessageRequest & { expectedFreehand: boolean };
      const path = `conversations/${conversationId}/${recovery ? "cli/" : ""}messages`;
      if (staged) captureReadingPosition.get(draftKey)?.();
      let submittedTarget = expectedWorkspace;
      const send = staged && expectedWorkspace
        ? submitWorkspaceSend(
            draftKey,
            submitted,
            expectedWorkspace,
            binding,
            answer,
            destination => {
              submittedTarget = destination;
              return api.post<{ status: string; messageId?: string; queueRunId?: string }>(path, { ...request, expectedWorkspace: destination }, { retry: 0 });
            },
            (messageId, queueRunId, phase) => {
              if (messageId) confirmedMessageId = messageId;
              if (queueRunId) confirmedQueueRunId = queueRunId;
              if (phase === "APPLIED") confirmedAppliedByReceipt = true;
            },
          )
        : api.post<{ status: string; messageId?: string; queueRunId?: string }>(path, request, { retry: 0 }).then(receipt => {
            if (receipt.status !== "cancelled") {
              if (receipt.messageId) confirmedMessageId = receipt.messageId;
              if (receipt.queueRunId) confirmedQueueRunId = receipt.queueRunId;
              return true;
            }
            if (webOperation) releaseCancelledAttempt(draftKey, webOperation);
            return false;
          });
      const complete = send.catch(async error => {
        if (error instanceof ApiError && (error.errorCode === "HISTORY_CHOICE" ||
            (historyChoice && error.errorCode === "CONTEXT_CHANGED"))) {
          if (source === visit.current && useChatInputStore.getState().drafts[draftKey]?.history?.review) onHistoryReview();
          else toast.info(i18n.t("input:workspace.review"));
          return false;
        }
        if (error instanceof ApiError && (error.errorCode === "WORKSPACE_CHANGED" || error.errorCode === "WORKSPACE_CWD_CHANGED")) {
          if (source === visit.current) onCliConflict();
          throw new Error(i18n.t(error.errorCode === "WORKSPACE_CHANGED" ? "input:workspace.changed" : "input:workspace.cwd_changed"));
        }
        if (error instanceof ApiError && error.errorCode === "ATTACHED_SEND_PENDING") {
          if (source !== visit.current || (staged && useChatInputStore.getState().drafts[draftKey]?.parts !== submitted.parts)) {
            toast.info(i18n.t("page:conversations.cli.attached_send_blocking_title"));
            return false;
          }
          const messageId = error.details?.messageId;
          onAttachedSendBlocked?.({
            // The page may not know the blocking question yet; the server names it.
            attached: latestAttached.current?.messageId === messageId ? latestAttached.current ?? null : (typeof messageId === "string"
              ? { messageId, operationId: messageId, canContinueDirectly: false, canContinueWithConfirm: true }
              : null),
            owner: draftKey,
            draft: useChatInputStore.getState().drafts[draftKey],
            target: submittedTarget,
            operation: webOperation,
            answer,
            previewToken,
          });
          return false;
        }
        if (error instanceof ApiError && error.errorCode === "ATTACHED_SEND_EXCLUDE_FAILED") {
          throw new Error(i18n.t("page:conversations.cli.attached_send_cannot_exclude"));
        }
        if (!staged && webOperation && !recovery && (!(error instanceof ApiError) || error.code >= 500)) {
          const checkDelivery = () => api.get<{ accepted: boolean; phase?: string; messageId?: string }>(
            `conversations/${conversationId}/send-receipt/${webOperation}`, { retry: 0 },
          ).then(result => {
            if (result.phase !== "CANCELLED") {
              if (result.accepted && result.messageId) confirmedMessageId = result.messageId;
              if (result.accepted && result.phase === "APPLIED") confirmedAppliedByReceipt = true;
              return result.accepted;
            }
            releaseCancelledAttempt(draftKey, webOperation);
            return null;
          }).catch(() => undefined);
          const received = await checkDelivery();
          if (received === null) return false;
          if (received) {
            toast.info(i18n.t("common:chat_core.tavern_scripts_already_received"));
            return true;
          }
          store.keepPrevious(draftKey, webOperation, submitted, received === undefined ? "unknown" : "missing");
          if (received === undefined) {
            const reconcile = async () => {
              if (!await checkDelivery()) return;
              const current = useChatInputStore.getState();
              current.clearDraft("previous:" + webOperation);
              if (current.drafts[draftKey]?.webAttempt?.operation !== webOperation) return;
              current.finishDraftSubmission(draftKey, draftKey, submitted);
              toast.info(i18n.t("common:chat_core.tavern_scripts_already_received"));
              refreshList();
            };
            window.addEventListener("online", reconcile, { once: true });
          }
          throw new Error(i18n.t("common:chat_core.tavern_scripts_check_delivery"));
        }
        if (!staged && webOperation && !recovery) store.keepPrevious(draftKey, webOperation, submitted, "missing");
        if (error instanceof ApiError && error.errorCode === "BRANCH_CHANGED") {
          throw new Error(i18n.t("page:conversations.cli.picker_changed"));
        }
        if (error instanceof ApiError && error.errorCode === "ASSISTANT_CHANGED") {
          throw new Error(i18n.t("page:conversations.assistant_changed"));
        }
        if (error instanceof ApiError && error.errorCode === "CLI_CHANGED") {
          if (source === visit.current) onCliConflict();
          throw new Error(i18n.t("input:chat.cli_send_changed"));
        }
        if (error instanceof ApiError) {
          const message = workspaceErrorText(error.message, error.errorCode);
          if (message !== error.message) throw new Error(message);
        }
        throw error;
      }).catch(error => {
        if (pendingPinToken) onSendCancelled?.(pendingPinToken);
        throw error;
      }).finally(() => {
        source.sends--;
      }).then(accepted => {
        if (!accepted) {
          if (pendingPinToken) onSendCancelled?.(pendingPinToken);
          return;
        }

        if (activeId) {
          if (!staged) store.finishDraftSubmission(draftKey, draftKey, submitted);
          if (visit.current === source && pendingPinToken) {
            onSendConfirmed?.({
              token: pendingPinToken,
              messageId: confirmedMessageId,
              queueRunId: confirmedQueueRunId,
              confirmedByHttp: isDesktop || confirmedAppliedByReceipt,
            });
          } else if (pendingPinToken) {
            onSendCancelled?.(pendingPinToken);
          }
          return;
        }

        if (!currentAssistantId) return;
        const sameHome = visit.current === source;
        const { drafts, firstSends } = useChatInputStore.getState();
        const current = drafts[draftKey];
        if (!staged && !current) return;
        const targetDraft = drafts[conversationId];
        // Only plain follow-up typing in the still-visible composer should move to the new chat.
        const keepHome = current && current !== submitted && (!sameHome || !!targetDraft || current.title !== submitted.title ||
          current.modeInjectionIds !== submitted.modeInjectionIds || current.lorebookIds !== submitted.lorebookIds ||
          current.diceIds !== submitted.diceIds);
        if (!keepHome) {
          if (staged) store.moveDraft(draftKey, conversationId);
          else store.finishDraftSubmission(draftKey, conversationId, submitted);
        }
        useChatInputStore.setState({
          firstSends: { ...firstSends, [conversationId]: { assistantId: currentAssistantId, draft: submitted } },
        });
        if (!sameHome) return;
        if (targetDraft) {
          clearPendingHomeFirstSend(conversationId);
          toast.info(i18n.t("input:chat.draft_conflict"));
        } else {
          if (!keepHome) setHomeDraftId(createHomeDraftId());
          rememberPendingHomeFirstSend({
            conversationId,
            operationId: effectiveOperationId,
            messageId: confirmedMessageId,
            queueRunId: confirmedQueueRunId,
            confirmedByHttp: isDesktop || confirmedAppliedByReceipt,
          });
          navigate(`/c/${conversationId}`);
        }
        refreshList();
      });
      if (binding && staged) {
        void complete.catch(error => toast.error(extractErrorMessage(error, i18n.t("input:chat.send_failed"))));
      } else await complete;
    },
    [
      activeId,
      currentAssistantId,
      draftKey,
      branch,
      editKey,
      expectedCliAgentId,
      expectedFreehand,
      expectedWorkspace,
      binding,
      agy,
      onHistoryReview,
      pureText,
      onCliConflict,
      attachedSend,
      onAttachedSendBlocked,
      folderId,
      navigate,
      refreshList,
      setHomeDraftId,
      useConversationPromptInjection,
      mainKey,
      isDesktop,
      onBeginSend,
      onSendConfirmed,
      onSendCancelled,
    ],
  );

  // Board, CLI and delegation choices can save a new conversation before its first message.
  // Only the original home visit may move the unsent draft to that new conversation.
  const changeConversation = async (
    change: (draft: object) => Promise<{ conversationId: string; boardId?: string; configureCli?: string }>,
    signal?: AbortSignal,
  ) => {
    const source = visit.current;
    if (!source || source.sends || source.changing || editKey || inputBusy) {
      throw new Error(i18n.t("common:chat_core.board_input_unavailable"));
    }
    const store = useChatInputStore.getState();
    const submitted = store.drafts[homeDraftId];
    source.changing = true;
    setChanging(true);
    try {
      const { conversationId: id, boardId, configureCli } = await change(activeId ? {} : {
        folderId,
        initialTitle: submitted?.title,
        ...(useConversationPromptInjection ? store.getPromptInjectionIds(homeDraftId) : {}),
      });
      if (id === activeId) return;
      refreshList();
      if (signal?.aborted || visit.current !== source) return;
      const { drafts, settings } = useAppStore.getState();
      if (settings?.assistantId !== currentAssistantId ||
        (!activeId && (drafts[homeDraftId] !== submitted || drafts[id]))) {
        toast.info(i18n.t("input:chat.cli_draft_kept"));
        return;
      }
      if (!activeId) {
        if (submitted) {
          const next = { ...drafts, [id]: submitted };
          delete next[homeDraftId];
          useChatInputStore.setState({ drafts: next });
        }
        setHomeDraftId(createHomeDraftId());
      }
      navigate(`/c/${id}`, { state: { openBoard: boardId, configureCli } });
    } finally {
      source.changing = false;
      if (visit.current === source) setChanging(false);
    }
  };

  const startBoard = (choice: object, signal: AbortSignal) => changeConversation(
    draft => api.post("board/library/manage", {
      ...choice, draft: { expectedAssistantId: currentAssistantId, ...draft },
    }, { retry: 0, signal }),
    signal,
  );

  const getCurrentSubmitParts = React.useCallback(() => {
    if (!draftKey) return [];
    // 预览的内容要和真正发出的一致
    const notes = useChatInputStore.getState().drafts[draftKey]?.notes;
    const parts = getSubmitParts(draftKey);
    return notes?.length ? partsWithNotes(notes, parts) : parts;
  }, [draftKey, getSubmitParts]);

  return {
    draftKey,
    reserveScriptChat,
    changing,
    changeConversation,
    inputBusy,
    setInputBusy,
    hasDraft: hasHomeDraft(draft),
    inputText,
    inputAttachments,
    handleInputTextChange,
    handleAddInputParts,
    handleRemoveInputPart,
    handleSubmit,
    startBoard,
    getCurrentSubmitParts,
  };
}

export function CliSessionBadge({
  cliSession,
  customCliAgents,
  conversationId,
  picker,
  onExit,
  busy = false,
  onControlError,
  snapshot,
  shortcut,
  onRefresh,
  onCompact,
  onRecords,
}: {
  snapshot?: CliRuntimeSnapshot | null;
  shortcut?: { section: CliPanelSection } | null;
  onRefresh?: () => void;
  onCompact?: (review: boolean) => Promise<void>;
  onRecords?: () => void;
  cliSession: ConversationCliSession;
  customCliAgents?: ReadonlyArray<CustomCliAgentConfig> | null;
  conversationId?: string | null;
  picker?: React.ComponentProps<typeof CliPicker>;
  onExit?: () => Promise<void>;
  busy?: boolean;
  onControlError?: (message: string | null) => void;
}) {
  const { t } = useTranslation("page");
  const [open, setOpen] = React.useState(false);
  const [focus, setFocus] = React.useState<CliPanelSection>("status");
  React.useEffect(() => {
    if (!shortcut) return;
    setOpen(true);
    setFocus(shortcut.section);
  }, [shortcut]);
  const [pendingAction, setPendingAction] = React.useState<
    "permission" | "profile" | "restart" | "exit" | "catalog" | "option" | "compact" | null
  >(null);
  const [localError, setLocalError] = React.useState<string | null>(null);
  const [previewOpen, setPreviewOpen] = React.useState(false);
  const [previewLoading, setPreviewLoading] = React.useState(false);
  const [previewData, setPreviewData] = React.useState<ConversationCliPreviewResponse | null>(null);

  const agentName = resolveCliAgentName(cliSession.agentId, customCliAgents);
  const isBuiltinAgy = cliSession.agentId === "builtin:agy";
  const effectiveProfileMode: AgyProfileMode =
    snapshot?.effectiveProfileMode ?? (isFreehandAgy(cliSession) ? "freehand" : cliSession.profileMode) ??
    (!cliSession.usesSharedWorkspace && cliSession.acpSessionId ? "raw_agy" : "native_aligned");
  const selected = isBuiltinAgy ? snapshot?.selected : null;
  const modelId = selected ? selected.modelId || selected.configValues?.model
    : cliSession.modelId?.trim() || cliSession.configValues?.model?.trim();
  const modeId = selected ? selected.modeId || selected.configValues?.mode
    : cliSession.modeId?.trim() || cliSession.configValues?.mode?.trim();
  const permissionMode = normalizeCliPermissionMode(cliSession.permissionMode);
  const summary = formatCliSessionSummary(
    effectiveProfileMode === "freehand" ? { ...cliSession, profileMode: "freehand" } : cliSession,
    customCliAgents,
  );
  const interactive = Boolean(conversationId);
  const readonlyHint = t("conversations.cli.readonly_hint");
  const titleText = interactive
    ? busy
      ? `${summary} · ${t("conversations.cli.busy")}`
      : summary
    : `${summary} · ${readonlyHint}`;

  const runControl = React.useCallback(
    async (action: NonNullable<typeof pendingAction>, fn: () => Promise<void>) => {
      setPendingAction(action);
      setLocalError(null);
      onControlError?.(null);
      try {
        await fn();
        onRefresh?.();
      } catch (err) {
        const message = err instanceof ApiError && err.code === 409
          ? t("conversations.cli.picker_changed") : extractErrorMessage(err, t("conversations.cli.control_failed"));
        if (err instanceof ApiError && err.code === 409) onRefresh?.();
        setLocalError(message);
        onControlError?.(message);
        toast.error(message);
      } finally {
        setPendingAction(null);
      }
    },
    [onControlError, onRefresh, t],
  );

  const handlePermissionChange = React.useCallback(
    (nextMode: "ask" | "auto") => {
      if (!conversationId) return;
      if ((nextMode === "auto" ? "AUTO" : "ASK") === permissionMode) return;
      void runControl("permission", () =>
        updateConversationCli(conversationId, { expectedFreehand: effectiveProfileMode === "freehand", permissionMode: nextMode, expectedRevision: snapshot?.revision ?? undefined }),
      );
    },
    [conversationId, permissionMode, effectiveProfileMode, runControl, snapshot?.revision],
  );

  const handleProfileModeChange = React.useCallback(
    (nextMode: AgyProfileMode) => {
      if (!conversationId || nextMode === effectiveProfileMode) return;
      void runControl("profile", async () => {
        await updateConversationCli(conversationId, { expectedFreehand: effectiveProfileMode === "freehand", profileMode: nextMode, expectedRevision: snapshot?.revision ?? undefined });
        setPreviewData(null);
      });
    },
    [conversationId, effectiveProfileMode, runControl, snapshot?.revision],
  );

  const handleTogglePreview = React.useCallback(() => {
    if (!conversationId) return;
    if (previewOpen) {
      setPreviewOpen(false);
      return;
    }
    setPreviewOpen(true);
    setPreviewLoading(true);
    void fetchConversationCliPreview(conversationId)
      .then((res) => setPreviewData(res))
      .catch(() => setPreviewData(null))
      .finally(() => setPreviewLoading(false));
  }, [conversationId, previewOpen]);

  const handleRestart = React.useCallback(() => {
    if (!conversationId) return;
    void runControl("restart", async () => {
      await restartConversationCli(conversationId);
      toast.success(t("conversations.cli.restarted"));
    });
  }, [conversationId, runControl, t]);

  const handleExitCli = React.useCallback(() => {
    if (!onExit) return;
    void runControl("exit", async () => {
      await onExit();
      setOpen(false);
      toast.success(t("conversations.cli.exited"));
    });
  }, [onExit, runControl, t]);

  const groups = snapshot?.optionControl ? cliOptionGroups(snapshot) : [];
  const applyChoice = (group: CliOptionGroup, value: string) => {
    if (!conversationId || !snapshot) return;
    void runControl("option", async () => {
      const latest = await fetchCliRuntime(conversationId);
      const current = cliOptionGroups(latest).find((item) => item.kind === group.kind && item.id === group.id);
      if (latest.conversationId !== conversationId || latest.agentId !== cliSession.agentId || latest.effectiveProfileMode !== snapshot.effectiveProfileMode ||
          latest.revision == null || !current || current.currentValue !== group.currentValue ||
          (current.savedValue !== value && !current.options.some((choice) => choice.id === value))) {
        onRefresh?.();
        throw new Error(t("conversations.cli.unavailable"));
      }
      const updated = await api.post<CliRuntimeSnapshot>(`conversations/${conversationId}/cli/option`, {
        agentId: cliSession.agentId, expectedRevision: latest.revision, kind: group.kind, optionId: group.id, value,
      }, { retry: 0 });
      if (group.section === "model" && updated.runtime && updated.conversationId === conversationId) {
        const previous = latest.runtime?.configOptions.find((o) => o.id === "thought_level")?.currentValue;
        const level = updated.runtime.configOptions.find((o) => o.id === "thought_level")?.currentValue;
        if (previous && level && level !== previous) {
          toast.info(t("conversations.cli.level_adjusted", { previous, level }));
        }
      }
      setPreviewData(null);
    });
  };
  const visibleGroups = focus === "status" ? groups : groups.filter((group) => group.section === focus);
  const controlsDisabled = pendingAction !== null || busy;
  // A paused queue can still need a different model on the same agent.
  const switchDisabled = controlsDisabled || !!picker?.disabled;
  return (
    <div className="flex min-w-8 items-center gap-1.5">
      <Popover open={open} onOpenChange={(next) => {
        setOpen(next);
        if (!next) setFocus("status");
      }}>
        <PopoverTrigger asChild>
          <button
            type="button"
            data-testid="cli-session-badge"
            title={titleText}
            aria-label={titleText}
            className={cn(
              badgeVariants({ variant: "secondary" }),
              "h-7 min-w-8 max-w-[min(100%,18rem)] shrink cursor-pointer gap-1 font-normal",
            )}
          >
            {busy ? (
              <Loader2 className="size-3 shrink-0 animate-spin" data-testid="cli-session-busy" />
            ) : (
              <Terminal className="size-3 shrink-0" />
            )}
            <span className="truncate @max-[6rem]/heading:hidden">{summary}</span>
          </button>
        </PopoverTrigger>
        <PopoverContent align="start" className="max-h-[min(78dvh,var(--radix-popover-content-available-height))] w-80 max-w-[94vw] space-y-2.5 overflow-y-auto p-3 text-xs">
          <div className="flex items-center justify-between gap-2">
            <div className="font-medium text-foreground">
              {interactive
                ? t("conversations.cli.badge_title_interactive")
                : t("conversations.cli.badge_title")}
            </div>
            {busy ? (
              <span className="inline-flex items-center gap-1 rounded bg-primary/10 px-1.5 py-0.5 text-[10px] font-medium text-primary">
                <Loader2 className="size-2.5 animate-spin" />
                {t("conversations.cli.busy")}
              </span>
            ) : null}
          </div>
          {picker && focus === "status" && <CliPicker {...picker} disabled={switchDisabled} />}
          <dl className="grid grid-cols-[auto_minmax(0,1fr)] gap-x-3 gap-y-1">
            <dt className="text-muted-foreground">{t("conversations.cli.agent")}</dt>
            <dd className="truncate font-medium text-foreground">{agentName}</dd>
            {modelId ? (
              <>
                <dt className="text-muted-foreground">{t(selected ? "conversations.cli.selected_model" : "conversations.cli.model")}</dt>
                <dd className="truncate font-mono text-foreground">{modelId}</dd>
              </>
            ) : null}
            {modeId ? (
              <>
                <dt className="text-muted-foreground">{t(selected ? "conversations.cli.selected_mode" : "conversations.cli.mode")}</dt>
                <dd className="truncate text-foreground">{modeId}</dd>
              </>
            ) : null}
            <dt className="text-muted-foreground">{t("conversations.cli.permission")}</dt>
            <dd className="text-foreground">
              {effectiveProfileMode === "freehand"
                ? t(permissionMode === "AUTO" ? "conversations.cli.freehand_auto" : "conversations.cli.freehand_ask")
                : t(permissionMode === "AUTO" ? "conversations.cli.permission_auto" : "conversations.cli.permission_ask")}
            </dd>
          </dl>
          {interactive && snapshot?.optionControl && (
            <div className="space-y-2 border-t pt-2" data-testid="cli-option-groups">
              <div className="flex flex-wrap items-center gap-1">
                <span className="mr-auto text-muted-foreground">
                  {focus === "status"
                    ? t(snapshot.catalog ? "conversations.cli.cached" : "conversations.cli.options")
                    : t(`conversations.cli.${focus}`)}
                </span>
                {focus !== "status" && <Button variant="ghost" size="xs" onClick={() => setFocus("status")}>
                  {t("conversations.cli.all_options")}
                </Button>}
                <Button size="xs" variant="outline" disabled={controlsDisabled}
                  onClick={() => void runControl("catalog", async () => {
                    await api.post(`conversations/${conversationId}/cli/catalog`, {}, { timeout: 60_000, retry: 0 });
                  })}>{t("conversations.cli.reload")}</Button>
              </div>
              {visibleGroups.length === 0 && <span className="text-muted-foreground">{t("conversations.cli.options_empty")}</span>}
              {visibleGroups.map((group) => (
                <div key={group.kind + group.id} className="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1">
                  <span className="max-w-[36%] truncate">{group.name || t(`conversations.cli.${group.section}`)}</span>
                  <select aria-label={group.name || t(`conversations.cli.${group.section}`)}
                    disabled={controlsDisabled} className="min-w-0 flex-1 rounded border bg-background px-1 py-1"
                    value={group.currentValue}
                    onChange={(event) => {
                      const value = event.target.value;
                      applyChoice(group, value);
                    }}>
                    {!group.options.some((choice) => choice.id === group.currentValue) &&
                      <option value={group.currentValue} disabled>{group.currentValue || "—"}</option>}
                    {group.options.map((choice) => <option key={choice.id} value={choice.id}>{choice.name || choice.id}</option>)}
                  </select>
                  {selected && (group.savedValue || group.appliedValue) && <span className="w-full wrap-anywhere text-muted-foreground">
                    {group.savedValue && t("conversations.cli.selected_value", { value: group.savedValue })}{" "}
                    {group.appliedValue
                      ? t("conversations.cli.applied_value", { value: group.appliedValue })
                      : t("conversations.cli.not_confirmed")}
                    {group.savedValue && group.savedValue !== group.appliedValue && (
                      <Button size="xs" variant="link" disabled={controlsDisabled}
                        onClick={() => applyChoice(group, group.savedValue!)}>{t("conversations.cli.apply_again")}</Button>
                    )}
                  </span>}
                </div>
              ))}
              <span className="block text-muted-foreground">
                {snapshot.runtime?.commandsReady
                  ? t("conversations.cli.command_count", { count: snapshot.runtime.commands.length })
                  : t("conversations.cli.commands_pending")}
              </span>
            </div>
          )}
          {effectiveProfileMode === "freehand" && (
            <div className="space-y-1 border-t pt-2">
              <p>{t("context.freehand.managed")}</p>
              {!snapshot?.compactSupported && <p className="text-muted-foreground">{t("context.freehand.no_compact")}</p>}
              <Button size="xs" variant="outline" onClick={() => { setOpen(false); onRecords?.(); }}>
                {t("context.title")}
              </Button>
            </div>
          )}
          {snapshot?.compactSupported && onCompact && <div className="space-y-1.5 border-t pt-2">
            <p className="text-muted-foreground">{t(effectiveProfileMode === "raw_agy" || effectiveProfileMode === "freehand"
              ? "conversations.cli.compact_native" : "conversations.cli.compact_managed")}</p>
            <div className="flex flex-wrap gap-1">
              <Button size="xs" disabled={controlsDisabled} onClick={() => void runControl("compact", () => onCompact(false))}>
                {t("conversations.cli.compact")}
              </Button>
              {effectiveProfileMode !== "raw_agy" && effectiveProfileMode !== "freehand" && <Button variant="outline" size="xs" disabled={controlsDisabled}
                onClick={() => void runControl("compact", () => onCompact(true))}>{t("conversations.cli.compact_review")}</Button>}
              {effectiveProfileMode !== "freehand" && <Button size="xs" variant="ghost" onClick={() => { setOpen(false); onRecords?.(); }}>
                {t("conversations.cli.records")}
              </Button>}
            </div>
          </div>}
          {cliSession.usesSharedWorkspace ? (
            <div
              data-testid="cli-pure-chat-notice"
              className="rounded border bg-muted/40 px-2 py-1 text-[11px] text-muted-foreground"
            >
              {t("conversations.cli.pure_chat_hint")}
            </div>
          ) : null}
          {interactive ? (
            <div className="space-y-2 border-t pt-2">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <span className="text-muted-foreground">{t("conversations.cli.permission")}</span>
                <div className="inline-flex rounded-md border bg-muted/40 p-0.5">
                  <Button
                    type="button"
                    size="xs"
                    variant={permissionMode === "ASK" ? "secondary" : "ghost"}
                    disabled={controlsDisabled}
                    data-testid="cli-permission-ask"
                    onClick={() => handlePermissionChange("ask")}
                    className="h-6 px-2 text-[11px]"
                  >
                    {t(effectiveProfileMode === "freehand" ? "conversations.cli.freehand_ask" : "conversations.cli.permission_switch_ask")}
                  </Button>
                  <Button
                    type="button"
                    size="xs"
                    variant={permissionMode === "AUTO" ? "secondary" : "ghost"}
                    disabled={controlsDisabled}
                    data-testid="cli-permission-auto"
                    onClick={() => handlePermissionChange("auto")}
                    className="h-6 px-2 text-[11px]"
                  >
                    {t(effectiveProfileMode === "freehand" ? "conversations.cli.freehand_auto" : "conversations.cli.permission_switch_auto")}
                  </Button>
                </div>
              </div>
              {isBuiltinAgy ? (
                <div className="space-y-1.5">
                  {effectiveProfileMode !== "freehand" && (
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <span className="text-muted-foreground">
                        {t("conversations.cli.profile_mode")}
                      </span>
                      <div className="inline-flex rounded-md border bg-muted/40 p-0.5">
                        {(
                          [
                            ["native_aligned", t("conversations.cli.profile_native")],
                            ["workspace_agent", t("conversations.cli.profile_workspace")],
                            ["raw_agy", t("conversations.cli.profile_raw")],
                          ] as const
                        ).filter(([modeKey]) => !cliSession.usesSharedWorkspace || modeKey !== "workspace_agent")
                          .map(([modeKey, label]) => (
                            <Button
                              key={modeKey}
                              type="button"
                              size="xs"
                              variant={effectiveProfileMode === modeKey ? "secondary" : "ghost"}
                              disabled={controlsDisabled}
                              data-testid={`cli-profile-${modeKey}`}
                              onClick={() => handleProfileModeChange(modeKey)}
                              className="h-6 px-1.5 text-[11px]"
                            >
                              {label}
                            </Button>
                          ))}
                      </div>
                    </div>
                  )}
                  <Button
                    type="button"
                    size="xs"
                    variant="ghost"
                    data-testid="cli-preview-toggle"
                    onClick={handleTogglePreview}
                    className="h-6 w-full justify-start px-1.5 text-[11px] text-muted-foreground"
                  >
                    {t("conversations.cli.preview_toggle")}
                  </Button>
                  {previewOpen ? (
                    <div className="space-y-1 rounded border bg-muted/30 p-2 text-[11px]">
                      {previewLoading ? (
                        <div className="text-muted-foreground">
                          {t("conversations.cli.preview_loading")}
                        </div>
                      ) : previewData ? (
                        <>
                          <div className="text-foreground">
                            {t(`conversations.cli.identity.${previewData.preview.effectiveMode}`)}
                            {previewData.preview.effectiveMode !== "freehand" && previewData.preview.resolvedAgentName &&
                              ` · ${previewData.preview.resolvedAgentName}`}
                          </div>
                          {previewData.preview.runtimeAlignment?.configSyncStatus === "RESTORE_PENDING" && (
                            <p>{t("conversations.cli.restore_pending")}</p>
                          )}
                          {previewData.preview.runtimeAlignment?.configSyncStatus === "REBUILD_REQUIRED" && (
                            <p>{t("conversations.cli.rebuild_required")}</p>
                          )}
                          {previewData.preview.effectiveMode === "freehand"
                            ? <p>{t("context.freehand.request")}</p>
                            : <>
                                <div className="text-muted-foreground">
                                  Prompt {previewData.preview.systemPromptChars} · Post{" "}
                                  {previewData.preview.postOverrideChars} · Builtin{" "}
                                  {previewData.preview.allowedBuiltinTools.length} · Stripped{" "}
                                  {previewData.preview.strippedBuiltinTools.length}
                                </div>
                                {!!previewData.preview.allowedBuiltinTools.length && <p className="break-words">
                                  {t("work.nativeTools")} · {previewData.preview.allowedBuiltinTools.join(", ")}
                                </p>}
                                {!!previewData.preview.bridgedMcpTools.length && <p className="break-words">
                                  {t("work.extensions")} · {previewData.preview.bridgedMcpTools.join(", ")}
                                </p>}
                                {!!previewData.preview.nativeSkills?.length && <p className="break-words">
                                  {t("work.nativeSkills")} · {previewData.preview.nativeSkills.join(", ")}
                                </p>}
                                {!!previewData.preview.platformDeclarations?.length && <p className="break-words text-muted-foreground">
                                  {t("work.platform")} · {previewData.preview.platformDeclarations.join(", ")}
                                </p>}
                                <AgySpecialistPreview preview={previewData.preview} />
                                {previewData.trace.available ? (
                                  <div className="text-muted-foreground">
                                    Trace {previewData.trace.totalSteps} steps · In{" "}
                                    {previewData.trace.latestStepTokens?.inputTokens ??
                                      previewData.trace.latestInputTokens ??
                                      0}{" "}
                                    · Cache{" "}
                                    {(previewData.trace.latestStepTokens?.cacheHitPercent ??
                                      previewData.trace.cacheHitPercent) != null
                                      ? `${previewData.trace.latestStepTokens?.cacheHitPercent ?? previewData.trace.cacheHitPercent}%`
                                      : "--"}
                                  </div>
                                ) : previewData.trace.diagnosticCode ? (
                                  <div className="text-muted-foreground">
                                    Trace: {previewData.trace.diagnosticCode}
                                  </div>
                                ) : null}
                              </>}
                        </>
                      ) : (
                        <div className="text-muted-foreground">
                          {t("conversations.cli.preview_empty")}
                        </div>
                      )}
                    </div>
                  ) : null}
                </div>
              ) : null}
              <div className="flex flex-wrap items-center gap-2">
                <Button
                  type="button"
                  size="xs"
                  variant="outline"
                  disabled={controlsDisabled}
                  data-testid="cli-restart-button"
                  onClick={handleRestart}
                  className="h-7 flex-1 gap-1 text-[11px]"
                >
                  <RotateCw
                    className={cn("size-3", pendingAction === "restart" && "animate-spin")}
                  />
                  {t("conversations.cli.restart")}
                </Button>
                <Button
                  type="button"
                  size="xs"
                  variant="outline"
                  disabled={switchDisabled || !onExit}
                  data-testid="cli-exit-button"
                  onClick={handleExitCli}
                  className="h-7 flex-1 gap-1 text-[11px] text-destructive hover:text-destructive"
                >
                  <LogOut className="size-3" />
                  {t("conversations.cli.exit")}
                </Button>
              </div>
              {localError ? (
                <div
                  role="alert"
                  data-testid="cli-control-popover-error"
                  className="rounded border border-destructive/30 bg-destructive/10 px-2 py-1.5 text-[11px] text-destructive"
                >
                  {localError}
                </div>
              ) : null}
            </div>
          ) : (
            <p className="border-t pt-2 text-[11px] text-muted-foreground">{readonlyHint}</p>
          )}
        </PopoverContent>
      </Popover>
      {!interactive ? (
        <span
          data-testid="cli-session-readonly-hint"
          className="hidden min-w-0 truncate text-[11px] text-muted-foreground md:inline"
        >
          {readonlyHint}
        </span>
      ) : null}
    </div>
  );
}

const captureReadingPosition = new Map<string, () => void>();

function ReadingPosition({
  id,
  branch,
  legacy,
  previous,
  busy,
  isPinOrPaddingActive,
  getPinPadNodeId,
  getPinPadMessageId,
  onRestorePinPad,
  onRestorePinPadSettled,
  isManualMode,
  resolveCollapsedAnchor,
  cancelRestoreRef,
}: {
  busy: boolean;
  id: string;
  branch: string;
  legacy?: string;
  previous: React.MutableRefObject<{ id: string; branch?: string; anchor: ReadingAnchor } | null>;
  isPinOrPaddingActive: () => boolean;
  getPinPadNodeId: () => string | undefined;
  getPinPadMessageId: () => string | undefined;
  onRestorePinPad: (nodeId: string | undefined, messageId?: string) => void;
  onRestorePinPadSettled: () => void;
  isManualMode: () => boolean;
  resolveCollapsedAnchor?: (saved: ReadingAnchor) => ReadingPositionElement | null;
  cancelRestoreRef: React.MutableRefObject<(() => void) | null>;
}) {
  const { scrollRef, stopScroll, state } = useStickToBottomContext();
  const draftsReady = useChatInputStore((store) => store.draftsReady);
  const controllerRef = React.useRef<ReadingPositionController | null>(null);
  const prevDraftsReadyRef = React.useRef(draftsReady);
  const canFollow = React.useEffectEvent(() => !busy && useChatInputStore.getState().jump?.id !== id);
  const checkPinOrPad = React.useEffectEvent(isPinOrPaddingActive);
  const readPinPadNodeId = React.useEffectEvent(getPinPadNodeId);
  const readPinPadMessageId = React.useEffectEvent(getPinPadMessageId);
  const restorePinPad = React.useEffectEvent(onRestorePinPad);
  const restorePinPadSettled = React.useEffectEvent(onRestorePinPadSettled);
  const checkManual = React.useEffectEvent(isManualMode);
  const lookupCollapsedAnchor = React.useEffectEvent(
    (saved: ReadingAnchor) => resolveCollapsedAnchor?.(saved) ?? null,
  );
  React.useLayoutEffect(() => {
    const viewport = scrollRef.current;
    if (!viewport) return;
    const session = panelSession();
    const controller = attachReadingPosition({
      id,
      branch,
      legacy,
      viewport,
      stickState: state,
      stopScroll,
      canFollow,
      isPinOrPaddingActive: checkPinOrPad,
      getPinPadNodeId: readPinPadNodeId,
      getPinPadMessageId: readPinPadMessageId,
      onRestorePinPad: restorePinPad,
      onRestorePinPadSettled: restorePinPadSettled,
      isManualMode: checkManual,
      resolveCollapsedAnchor: lookupCollapsedAnchor,
      store: useChatInputStore,
      previous,
      readPanelDraft: (key) => getPanelDraft<ReadingAnchor>(key),
      writePanelDraft: (key, value) => setPanelDraft(key, value, { persist: true, expectedSession: session }),
    });
    controllerRef.current = controller;
    cancelRestoreRef.current = controller.cancelRestore;
    captureReadingPosition.set(branch, controller.capture);
    return () => {
      if (captureReadingPosition.get(branch) === controller.capture) {
        captureReadingPosition.delete(branch);
      }
      if (cancelRestoreRef.current === controller.cancelRestore) {
        cancelRestoreRef.current = null;
      }
      if (controllerRef.current === controller) {
        controllerRef.current = null;
      }
      controller.destroy();
    };
  }, [id, branch, legacy, previous, scrollRef, stopScroll, state, cancelRestoreRef]);

  React.useLayoutEffect(() => {
    const becameReady = !prevDraftsReadyRef.current && draftsReady;
    prevDraftsReadyRef.current = draftsReady;
    if (becameReady) {
      controllerRef.current?.onDraftsReady();
    }
  }, [draftsReady]);
  return null;
}

const EMPTY_TIMELINE_NODES: readonly MessageNodeDto[] = [];
const EMPTY_CONTEXT_ROWS: readonly ContextDisplayRow<SelectedNodeMessage>[] = [];
const EMPTY_STRING_SET: ReadonlySet<string> = new Set();

interface ContextScrollState {
  pendingTrigger: HTMLElement | null;
  skipNext: boolean;
}

function escapeAttrValue(value: string): string {
  return typeof CSS !== "undefined" && typeof CSS.escape === "function"
    ? CSS.escape(value)
    : value.replace(/["\\]/g, "\\$&");
}

function readCurrentContextAnchor(viewport: HTMLElement): ContextScrollAnchorSnapshot | null {
  const atBottom =
    Math.max(0, viewport.scrollHeight - 1 - viewport.clientHeight) - viewport.scrollTop <=
    READING_BOTTOM_THRESHOLD_PX;
  if (atBottom) return { kind: "bottom" };
  const viewportTop = viewport.getBoundingClientRect().top;
  const anchors = viewport.querySelectorAll<HTMLElement>("[data-context-scroll-anchor]");
  for (const element of anchors) {
    const rect = element.getBoundingClientRect();
    if (rect.bottom <= viewportTop) continue;
    const token = element.dataset.contextScrollAnchor ?? "";
    const offset = rect.top - viewportTop;
    if (token.startsWith("collapsed:")) {
      const groupKey = element.dataset.contextCollapsedGroup ?? token.slice("collapsed:".length);
      const messageIds = (element.dataset.contextCollapsedIds ?? "").split(",").filter(Boolean);
      return { kind: "collapsed", groupKey, messageIds, offset };
    }
    if (token.startsWith("note:")) {
      const noteId = element.dataset.contextNoteId ?? token.slice("note:".length);
      const after = element.dataset.contextNoteAfter || null;
      return { kind: "note", noteId, after, offset };
    }
    if (token) return { kind: "message", messageId: token, offset };
  }
  return null;
}

type ContextScrollSnapshot =
  | { kind: "clicked"; element: HTMLElement; top: number }
  | { kind: "anchor"; anchor: ContextScrollAnchorSnapshot };

interface ContextDisplayScrollAnchorInnerProps {
  activeId: string;
  transitionKey: string;
  rows: readonly ContextDisplayRow<SelectedNodeMessage>[];
  expandedCollapsedGroups: ReadonlySet<string>;
  scrollStateRef: React.MutableRefObject<ContextScrollState>;
  scrollRef: React.RefObject<HTMLElement | null>;
  stopScroll: () => void;
  stickState: ReturnType<typeof useStickToBottomContext>["state"];
}

class ContextDisplayScrollAnchorInner extends React.Component<
  ContextDisplayScrollAnchorInnerProps,
  Record<string, never>,
  ContextScrollSnapshot | null
> {
  getSnapshotBeforeUpdate(prevProps: ContextDisplayScrollAnchorInnerProps): ContextScrollSnapshot | null {
    if (prevProps.activeId !== this.props.activeId || prevProps.transitionKey === this.props.transitionKey) {
      return null;
    }
    const state = this.props.scrollStateRef.current;
    const trigger = state.pendingTrigger;
    state.pendingTrigger = null;
    if (state.skipNext) {
      state.skipNext = false;
      return null;
    }
    const viewport = this.props.scrollRef.current;
    if (!viewport) return null;
    if (trigger && viewport.contains(trigger)) {
      return { kind: "clicked", element: trigger, top: trigger.getBoundingClientRect().top };
    }
    const anchor = readCurrentContextAnchor(viewport);
    return anchor ? { kind: "anchor", anchor } : null;
  }

  componentDidUpdate(
    prevProps: ContextDisplayScrollAnchorInnerProps,
    _prevState: Record<string, never>,
    snapshot: ContextScrollSnapshot | null,
  ) {
    if (prevProps.activeId !== this.props.activeId) {
      this.props.scrollStateRef.current.pendingTrigger = null;
      this.props.scrollStateRef.current.skipNext = false;
      return;
    }
    if (!snapshot) return;
    const viewport = this.props.scrollRef.current;
    if (!viewport) return;
    const { stopScroll, stickState } = this.props;
    if (snapshot.kind === "clicked") {
      if (viewport.contains(snapshot.element)) {
        const delta = snapshot.element.getBoundingClientRect().top - snapshot.top;
        if (Math.abs(delta) > 0.5) {
          stopScroll();
          viewport.scrollTop += delta;
          stickState.ignoreScrollToTop = viewport.scrollTop;
        }
      }
      return;
    }
    const target = resolveContextScrollTarget(
      snapshot.anchor,
      this.props.rows,
      this.props.expandedCollapsedGroups,
    );
    if (!target) return;
    if (target.kind === "bottom") {
      viewport.scrollTop = Math.max(0, viewport.scrollHeight - viewport.clientHeight);
      stickState.scrollTop = stickState.calculatedTargetScrollTop;
      return;
    }
    if (!target.id) return;
    const element =
      target.kind === "message"
        ? document.getElementById(getConversationMessageAnchorId(target.id))
        : target.kind === "collapsed"
          ? viewport.querySelector<HTMLElement>(
              `[data-context-collapsed-group="${escapeAttrValue(target.id)}"]`,
            )
          : viewport.querySelector<HTMLElement>(
              `[data-context-note-id="${escapeAttrValue(target.id)}"]`,
            );
    if (element && viewport.contains(element)) {
      stopScroll();
      const delta =
        element.getBoundingClientRect().top - viewport.getBoundingClientRect().top - target.offset;
      if (Math.abs(delta) > 0.5) {
        viewport.scrollTop += delta;
        stickState.ignoreScrollToTop = viewport.scrollTop;
      }
    }
  }

  render() {
    return null;
  }
}

function ContextDisplayScrollAnchor(
  props: Omit<ContextDisplayScrollAnchorInnerProps, "scrollRef" | "stopScroll" | "stickState">,
) {
  const { scrollRef, stopScroll, state: stickState } = useStickToBottomContext();
  return (
    <ContextDisplayScrollAnchorInner
      {...props}
      scrollRef={scrollRef}
      stopScroll={stopScroll}
      stickState={stickState}
    />
  );
}

const ConversationTimeline = React.memo(
  ({
    activeId,
    readingKey,
    legacyReadingKey,
    replyEpoch,
    pinScrollRequest,
    turnResults,
    onConsumePinRequest,
    isHomeRoute,
    detailLoading,
    detailError,
    selectedNodeMessages,
    refine,
    isGenerating,
    replyMessageId,
    reversible,
    waiting,
    revisionBusy,
    compressRunning,
    isCliSession = false,
    attachedSend = null,
    onContinueAttachedSend,
    onCancelAttachedSend,
    settings,
    conversationAssistantId,
    linkedTavernSources,
    translatingIds,
    contentClassName,
    onQuote,
    noteDraftKey,
    canAnnotate,
    onInsertDraft,
    expectedWorkspace,
    onEdit,
    onDelete,
    onFork,
    onRegenerate,
    onRerollDice,
    onSelectBranch,
    onToggleFavorite,
    onTranslate,
    onClearTranslation,
    onToolApproval,
    onOpenContextUsage,
    ambientBackground,
    effectiveContextDisplay,
    contextPartDisplay,
    projectedContextRows,
    contextDisplayTransitionKey,
    expandedCollapsedGroups,
    onToggleCollapsedGroup,
    expandedPartGroups,
    onToggleCollapsedPartGroup,
    originalParts,
    onToggleOriginalPart,
    onQuickJumpMessage,
    contextScrollStateRef,
  }: {
    activeId: string | null;
    readingKey?: string;
    legacyReadingKey?: string;
    replyEpoch?: number;
    pinScrollRequest: PinScrollRequest | null;
    turnResults?: Record<string, ConversationTurnResultEventDto>;
    onConsumePinRequest: (seq: number) => void;
    isHomeRoute: boolean;
    detailLoading: boolean;
    detailError: string | null;
    selectedNodeMessages: SelectedNodeMessage[];
    refine: RefineProgress | null;
    isGenerating: boolean;
    replyMessageId?: string | null;
    reversible: boolean;
    waiting?: MessageQueueDto["wait"];
    revisionBusy: boolean;
    compressRunning: boolean;
    isCliSession?: boolean;
    attachedSend?: AttachedSendDto | null;
    onContinueAttachedSend?: (state: AttachedSendDto) => void | Promise<void>;
    onCancelAttachedSend?: (messageId: string) => void | Promise<void>;
    settings: Settings | null;
    conversationAssistantId: string | null;
    linkedTavernSources?: string[];
    translatingIds: ReadonlySet<string>;
    contentClassName?: string;
    onQuote: (text: string) => void;
    noteDraftKey?: string | null;
    canAnnotate: boolean;
    onInsertDraft?: InsertDraft;
    expectedWorkspace?: WorkspaceTarget;
    onEdit?: (message: MessageDto) => void | Promise<void>;
    onDelete: (messageId: string, impact?: MessageDeletionImpact) => Promise<void>;
    onFork?: (messageId: string) => Promise<void>;
    onRegenerate: (messageId: string) => Promise<void>;
    onRerollDice: (messageId: string) => Promise<void>;
    onSelectBranch: (nodeId: string, selectIndex: number, expected?: {
      expectedCurrentId: string;
      expectedTargetId: string;
    }) => Promise<void>;
    onToggleFavorite?: (nodeId: string) => Promise<void>;
    onTranslate?: (messageId: string, language: string) => Promise<void>;
    onClearTranslation?: (messageId: string) => Promise<void>;
    onToolApproval: ToolApprovalHandler;
    onOpenContextUsage?: (messageId: string) => void;
    ambientBackground?: (state: { showImage: boolean; pureBlack: boolean }) => React.ReactNode;
    effectiveContextDisplay: ContextDisplay | null;
    contextPartDisplay?: Record<string, Record<string, string>> | null;
    projectedContextRows: readonly ContextDisplayRow<SelectedNodeMessage>[];
    contextDisplayTransitionKey: string;
    expandedCollapsedGroups: ReadonlySet<string>;
    onToggleCollapsedGroup: (groupKey: string, trigger: HTMLButtonElement) => void;
    expandedPartGroups: ReadonlySet<string>;
    onToggleCollapsedPartGroup: (messageId: string, segmentKey: string, trigger?: HTMLButtonElement) => void;
    originalParts: ReadonlySet<string>;
    onToggleOriginalPart: (messageId: string, partIndex: number, trigger?: HTMLButtonElement) => void;
    onQuickJumpMessage: (messageId: string) => void;
    contextScrollStateRef: React.MutableRefObject<ContextScrollState>;
  }) => {
    const { t } = useTranslation("page");
    const visible = Boolean(activeId) && !detailLoading && !detailError;
    const previousReading = React.useRef<{ id: string; branch?: string; anchor: ReadingAnchor } | null>(null);
    const scrollMode = resolveChatScrollMode(settings?.displaySetting);
    const [activePad, setActivePad] = React.useState<ActivePinPadState | null>(null);
    const activePadRef = React.useRef<ActivePinPadState | null>(activePad);
    activePadRef.current = activePad;
    const cancelReadingRestoreRef = React.useRef<(() => void) | null>(null);
    const branchKey = readingKey ?? activeId ?? "";
    React.useLayoutEffect(() => {
      setActivePad((current) => (current && current.branchKey === branchKey ? current : null));
    }, [activeId, branchKey]);
    const handleRestorePinPad = React.useCallback(
      (nodeId: string | undefined, messageId?: string) => {
        if (!nodeId) {
          setActivePad(null);
          return;
        }
        const entry = selectedNodeMessages.find(
          ({ node, message }) => node.id === nodeId && (!messageId || message.id === messageId),
        );
        if (!entry) return;
        const element = document.getElementById(getConversationMessageAnchorId(entry.message.id));
        setActivePad({
          nodeId: entry.node.id,
          messageId: entry.message.id,
          extraHeight: computePinExtraHeight(element?.offsetHeight ?? 0),
          pinned: false,
          branchKey,
          restoring: true,
        });
      },
      [branchKey, selectedNodeMessages],
    );
    const handleRestorePinPadSettled = React.useCallback(() => {
      setActivePad((current) => (current?.restoring ? { ...current, restoring: false } : current));
    }, []);
    const handleCancelReadingRestore = React.useCallback(() => {
      cancelReadingRestoreRef.current?.();
    }, []);
    const hasSavedReadingPosition = Boolean(
      branchKey &&
        (useChatInputStore.getState().readingPositions[branchKey]?.anchorId ||
          (legacyReadingKey && useChatInputStore.getState().readingPositions[legacyReadingKey]?.anchorId)),
    );
    const timelineBlocks = React.useMemo<ContextDisplayTimelineBlock<SelectedNodeMessage>[]>(() => {
      if (effectiveContextDisplay) {
        return groupContextDisplayBlocks(projectedContextRows, isPinnableMessage);
      }
      const grouped = groupConversationTurns(selectedNodeMessages);
      const blocks: ContextDisplayTimelineBlock<SelectedNodeMessage>[] = [];
      if (grouped.leading.length > 0) {
        blocks.push({
          kind: "leading",
          firstNodeId: grouped.leading[0].entry.node.id,
          items: grouped.leading,
        });
      }
      for (const turn of grouped.turns) {
        blocks.push({ kind: "turn", ...turn });
      }
      return blocks;
    }, [effectiveContextDisplay, projectedContextRows, selectedNodeMessages]);
    const collapsedGroupByMessageId = React.useMemo(() => {
      if (!effectiveContextDisplay) return null;
      const map = new Map<string, string>();
      for (const row of projectedContextRows) {
        if (row.kind === "collapsed") {
          for (const id of row.messageIds) map.set(id, row.key);
        }
      }
      return map;
    }, [effectiveContextDisplay, projectedContextRows]);
    const resolveQuickJumpAnchorElement = React.useCallback(
      (messageId: string): HTMLElement | null => {
        const groupKey = collapsedGroupByMessageId?.get(messageId);
        if (!groupKey) return null;
        return document.querySelector<HTMLElement>(
          `[data-context-collapsed-group="${escapeAttrValue(groupKey)}"]`,
        );
      },
      [collapsedGroupByMessageId],
    );
    const resolveCollapsedReadingAnchor = React.useCallback(
      (saved: ReadingAnchor): HTMLElement | null => {
        const prefix = "message-anchor-";
        const messageId = saved.anchorId.startsWith(prefix) ? saved.anchorId.slice(prefix.length) : "";
        return messageId ? resolveQuickJumpAnchorElement(messageId) : null;
      },
      [resolveQuickJumpAnchorElement],
    );
    const results = useConfigurationResults(activeId);
    const visibleQuickJumpMessages = React.useMemo(
      () => selectedNodeMessages.filter(({ message }) => !isNoticeOnly(message)),
      [selectedNodeMessages],
    );
    const canQuickJump = visible && visibleQuickJumpMessages.length > 1;
    const assistant = React.useMemo(() => {
      if (!settings || !conversationAssistantId) return null;
      return settings.assistants.find((item) => item.id === conversationAssistantId) ?? null;
    }, [conversationAssistantId, settings]);
    const modelById = React.useMemo(() => {
      const map = new Map<string, ProviderModel>();
      if (!settings) return map;

      for (const provider of settings.providers) {
        for (const model of provider.models) {
          if (!map.has(model.id)) {
            map.set(model.id, model);
          }
        }
      }

      return map;
    }, [settings]);
    const selectedNodeMessagesRef = React.useRef(selectedNodeMessages);
    selectedNodeMessagesRef.current = selectedNodeMessages;
    const timelineNodesCacheRef = React.useRef<{
      source: SelectedNodeMessage[] | null;
      nodes: readonly MessageNodeDto[];
    }>({ source: null, nodes: EMPTY_TIMELINE_NODES });
    const getTimelineNodes = React.useCallback((): readonly MessageNodeDto[] => {
      const current = selectedNodeMessagesRef.current;
      if (timelineNodesCacheRef.current.source !== current) {
        timelineNodesCacheRef.current = {
          source: current,
          nodes: current.map((entry) => entry.node),
        };
      }
      return timelineNodesCacheRef.current.nodes;
    }, []);
    const affectedMessageIds = React.useMemo(() => {
      const affected = new Set<string>();
      let laterCheckpoint = false;
      // The first node containing an id wins, even when the id is on an unselected branch.
      for (let i = selectedNodeMessages.length - 1; i >= 0; i--) {
        const { node, message } = selectedNodeMessages[i];
        if (message.isContextCheckpoint) {
          laterCheckpoint = true;
          for (const version of node.messages) affected.delete(version.id);
        } else if (laterCheckpoint) {
          for (const version of node.messages) affected.add(version.id);
        }
      }
      return affected;
    }, [selectedNodeMessages]);
    const awaitingApproval = React.useMemo(() => selectedNodeMessages.some(({ message }) =>
      message.parts.some((part) => part.type === "tool" && part.approvalState?.type === "pending" && !part.output?.length)
    ), [selectedNodeMessages]);
    const latestUserMessageId = React.useMemo(
      () =>
        [...selectedNodeMessages]
          .reverse()
          .find(({ message }) => message.role === "USER" && !message.isContextCheckpoint && !isNoticeOnly(message))
          ?.message.id ?? null,
      [selectedNodeMessages],
    );

    return (
      <ReadingSurface scene="chat" className="flex min-h-0 flex-1 flex-col" ambient={ambientBackground}>
      <Conversation key={readingKey ?? activeId} className="relative z-10 flex-1 min-h-0">
        <ConversationContent
          className={cn("relative mx-auto w-full max-w-3xl gap-4 px-4 py-6", contentClassName)}
        >
          {visible && noteDraftKey && <ReplyNotesLayer key={noteDraftKey} draftKey={noteDraftKey} canAnnotate={canAnnotate}
            messages={selectedNodeMessages} onQuote={onQuote} />}
          {!activeId && !isHomeRoute && (
            <ConversationEmptyState
              icon={<MessageSquare className="size-10" />}
              title={t("conversations.empty_state.select_title")}
              description={t("conversations.empty_state.select_description")}
            />
          )}
          {activeId && detailLoading && (
            <ConversationEmptyState
              title={t("conversations.empty_state.loading_title")}
              description={t("conversations.empty_state.loading_description")}
            />
          )}
          {activeId && detailError && (
            <ConversationEmptyState
              title={t("conversations.empty_state.error_title")}
              description={detailError}
            />
          )}
          {!detailLoading && !detailError && activeId && selectedNodeMessages.length === 0 && (
            <ConversationEmptyState
              icon={<MessageSquare className="size-10" />}
              title={t("conversations.empty_state.no_message_title")}
              description={t("conversations.empty_state.no_message_description")}
            />
          )}
          {!detailLoading &&
            !detailError &&
            activeId && (() => {
              const renderTimelineItem = (
                node: MessageNodeDto,
                message: MessageDto,
                index: number,
                options?: { disableContextMarks?: boolean },
              ) => {
                if (isNoticeOnly(message)) {
                  return null;
                }
                const model = message.modelId ? (modelById.get(message.modelId) ?? null) : null;
                const isLocalCommand = isCliSession && isAgyLocalCommand(message, selectedNodeMessages[index + 1]?.message);
                const waitingTools = waiting?.replyId === message.id && !waiting.operationId &&
                  (waiting.reason === "approval" || waiting.reason === "write")
                  ? message.parts.flatMap((part, partIndex) => part.type === "tool" && !part.output.length &&
                      part.approvalState.type !== "denied" && (waiting.reason === "write" || part.approvalState.type === "pending")
                    ? [partIndex] : []) : [];
                const toolWait = waiting && waitingTools.length === 1 ? { index: waitingTools[0], reason: waiting.reason } : undefined;
                const partMarks = options?.disableContextMarks
                  ? null
                  : (effectiveContextDisplay?.parts[message.id] ?? null);

                return (
                  <div
                    key={message.id}
                    data-chat-node={node.id}
                    data-context-scroll-anchor={message.id}
                    id={getConversationMessageAnchorId(message.id)}
                    className="scroll-mt-24"
                  >
                    <PreviewMessageContext value={`${activeId}:${message.id}`}>
                      <ChatMessage
                        conversationId={activeId}
                        linkedTavernSources={linkedTavernSources}
                        result={results ? results.get(message.id) ?? null : undefined}
                        resultVersion={results && node.messages.length > 1 && !results.has(message.id)
                          ? node.messages.reduce((last, version, i) => results.has(version.id) ? i : last, -1) : -1}
                        onQuote={onQuote}
                        onInsertDraft={onInsertDraft}
                        expectedWorkspace={expectedWorkspace}
                        node={node}
                        getTimelineNodes={getTimelineNodes}
                        message={message}
                        loading={isGenerating && index === selectedNodeMessages.length - 1}
                        codexGenerating={replyMessageId === message.id}
                        isLastMessage={index === selectedNodeMessages.length - 1}
                        isCliSession={isCliSession}
                        attachedSend={waiting?.messageId === attachedSend?.messageId && waiting?.runId &&
                          waiting.runId === attachedSend?.runId ? null : attachedSend}
                        onContinueAttachedSend={onContinueAttachedSend}
                        onCancelAttachedSend={onCancelAttachedSend}
                        assistant={assistant}
                        model={model}
                        translating={translatingIds.has(message.id)}
                        onEdit={isLocalCommand || (isCliSession && (isGenerating || revisionBusy || awaitingApproval)) ? undefined : onEdit}
                        onDelete={onDelete}
                        skipDeleteConfirm={Boolean(message.isContextCheckpoint) || affectedMessageIds.has(message.id)}
                        onFork={onFork}
                        onOpenContextUsage={onOpenContextUsage}
                        onRegenerate={isLocalCommand ? undefined : onRegenerate}
                        confirmRegeneration={reversible ? false : undefined}
                        onRerollDice={
                          !isGenerating && message.id === latestUserMessageId ? onRerollDice : undefined
                        }
                        onSelectBranch={onSelectBranch}
                        onToggleFavorite={onToggleFavorite}
                        onTranslate={onTranslate}
                        onClearTranslation={onClearTranslation}
                        onToolApproval={onToolApproval}
                        toolWait={toolWait}
                        contextMarks={partMarks}
                        contextPartDisplay={partMarks ? contextPartDisplay?.[message.id] : undefined}
                        expandedCollapsedPartKeys={partMarks ? expandedPartGroups : undefined}
                        onToggleCollapsedPartGroup={
                          partMarks
                            ? (segmentKey, trigger) =>
                                onToggleCollapsedPartGroup(message.id, segmentKey, trigger)
                            : undefined
                        }
                        originalPartKeys={partMarks ? originalParts : undefined}
                        onToggleOriginalPart={
                          partMarks
                            ? (partIndex, trigger) =>
                                onToggleOriginalPart(message.id, partIndex, trigger)
                            : undefined
                        }
                      />
                    </PreviewMessageContext>
                    {waiting && !toolWait && message.id === (waiting.messageId ?? waiting.replyId) && (
                      <SendWait key={waiting.runId ?? message.id} conversationId={activeId} wait={waiting} disabled={revisionBusy} />
                    )}
                    {refine?.messageId === message.id && <RefineStatus progress={refine} id={activeId} />}
                    {message.role === "ASSISTANT" && <>
                      <CompanionRevisionLabel key={message.id} node={node} generatingId={isGenerating ? replyMessageId : null}
                        busy={isGenerating || revisionBusy} pending={awaitingApproval} onSelect={onSelectBranch} />
                      <CompanionReports messageId={message.id} generating={isGenerating} />
                    </>}
                  </div>
                );
              };

              let lastTurnIndex = -1;
              for (let i = timelineBlocks.length - 1; i >= 0; i--) {
                if (timelineBlocks[i].kind === "turn") {
                  lastTurnIndex = i;
                  break;
                }
              }
              return (
                <>
                  {timelineBlocks.map((block, blockIndex) => {
                    if (block.kind === "collapsed") {
                      const isExpanded = expandedCollapsedGroups.has(block.key);
                      return (
                        <ContextCollapsedMessages
                          key={`collapsed:${block.key}`}
                          groupKey={block.key}
                          messageIds={block.messageIds}
                          count={block.entries.length}
                          expanded={isExpanded}
                          onToggle={(trigger) => onToggleCollapsedGroup(block.key, trigger)}
                        >
                          {isExpanded &&
                            block.entries.map(({ entry, index }) =>
                              renderTimelineItem(entry.node, entry.message, index, {
                                disableContextMarks: true,
                              }),
                            )}
                        </ContextCollapsedMessages>
                      );
                    }
                    if (block.kind === "note") {
                      return <ContextNoteCard key={`note:${block.note.id}`} note={block.note} />;
                    }
                    if (block.kind === "leading") {
                      return (
                        <React.Fragment key={`leading:${block.firstNodeId}`}>
                          {block.items.map(({ entry, index }) =>
                            renderTimelineItem(entry.node, entry.message, index),
                          )}
                        </React.Fragment>
                      );
                    }
                    const isLastTurn = blockIndex === lastTurnIndex;
                    const isPadded = activePad?.nodeId === block.userNodeId;
                    return (
                      <div
                        key={block.userNodeId}
                        data-chat-turn={block.userNodeId}
                        className="flex flex-col gap-4"
                        style={
                          isPadded && activePad
                            ? {
                                minHeight: computePinTurnMinHeightCss(
                                  activePad.extraHeight,
                                  activePad.followingHeightPx,
                                ),
                              }
                            : undefined
                        }
                      >
                        {block.items.map(({ entry, index }) =>
                          renderTimelineItem(entry.node, entry.message, index),
                        )}
                        {isLastTurn && isGenerating && (
                          <div className="flex items-start py-2">
                            <TypingIndicator className="px-1 py-2" />
                          </div>
                        )}
                      </div>
                    );
                  })}
                  {lastTurnIndex === -1 && isGenerating && (
                    <div className="flex items-start py-2">
                      <TypingIndicator className="px-1 py-2" />
                    </div>
                  )}
                </>
              );
            })()}
        </ConversationContent>

        {visible && activeId && (
          <ContextDisplayScrollAnchor
            activeId={activeId}
            transitionKey={contextDisplayTransitionKey}
            rows={projectedContextRows}
            expandedCollapsedGroups={expandedCollapsedGroups}
            scrollStateRef={contextScrollStateRef}
          />
        )}
        {visible && activeId && readingKey && (
          <ReadingPosition
            id={activeId}
            branch={readingKey}
            busy={isGenerating || compressRunning || !!refine || translatingIds.size > 0}
            legacy={legacyReadingKey}
            previous={previousReading}
            isPinOrPaddingActive={() => activePadRef.current !== null}
            getPinPadNodeId={() => activePadRef.current?.nodeId}
            getPinPadMessageId={() => activePadRef.current?.messageId}
            onRestorePinPad={handleRestorePinPad}
            onRestorePinPadSettled={handleRestorePinPadSettled}
            isManualMode={() => scrollMode === "MANUAL"}
            resolveCollapsedAnchor={effectiveContextDisplay ? resolveCollapsedReadingAnchor : undefined}
            cancelRestoreRef={cancelReadingRestoreRef}
          />
        )}
        {visible && refine && <RefineAnchor key={refine.messageId} messageId={getConversationMessageAnchorId(refine.messageId)}
          version={selectedNodeMessages.find(({ message }) => message.id === refine.messageId)?.message} />}
        {canQuickJump ? (
          <ConversationQuickJump
            items={visibleQuickJumpMessages.map(({ message }) => ({
              id: message.id,
              role: message.role,
              preview: getQuickJumpPreview(message, t),
              checkpointKind: getQuickJumpCheckpointKind(message),
            }))}
            onJumpToMessage={effectiveContextDisplay ? onQuickJumpMessage : undefined}
            resolveAnchorElement={effectiveContextDisplay ? resolveQuickJumpAnchorElement : undefined}
          />
        ) : null}

        {visible && activeId && (
          <ConversationPinScroll
            scrollMode={scrollMode}
            conversationId={activeId}
            branchKey={branchKey}
            replyEpoch={replyEpoch}
            selectedNodeMessages={selectedNodeMessages}
            request={pinScrollRequest}
            turnResults={turnResults}
            onRequestConsumed={onConsumePinRequest}
            activePad={activePad}
            onActivePadChange={setActivePad}
            hasSavedReadingPosition={hasSavedReadingPosition}
            onCancelReadingRestore={handleCancelReadingRestore}
          />
        )}
      </Conversation>
      </ReadingSurface>
    );
  },
);

export function meta() {
  return [
    { title: i18n.t("page:conversations.meta.title") },
    {
      name: "description",
      content: i18n.t("page:conversations.meta.description"),
    },
  ];
}

// A visit belongs to this browser tab and this conversation. A different
// observer leaving the same chat must not cancel the sender's continuation.
const scriptVisits = new Map<string, { id: string; owner: string }>();

function scriptVisitFor(chat: string, owner?: string | null) {
  const assistant = useSettingsStore.getState().settings?.assistants.find(item => item.id === owner);
  if (!assistant?.tavernMode) return {};
  const old = scriptVisits.get(chat);
  if (old?.owner === assistant.id) return {scriptVisit: old.id};
  const view = { id: uuidv4(), owner: assistant.id };
  scriptVisits.set(chat, view);
  return {scriptVisit:view.id};
}

const undeliveredVisits = "tavern:leaving";
type LeavingVisit = { id: string; owner: string; chat: string };
const leaving = new Map<string, LeavingVisit>();
const checkingVisits = new Set<string>();

function storeLeavingVisits() {
  try {
    if (leaving.size) sessionStorage.setItem(undeliveredVisits, JSON.stringify([...leaving.values()]));
    else sessionStorage.removeItem(undeliveredVisits);
  } catch {
    // The current tab can still retry while browser storage is disabled.
  }
}

async function deliverLeave({ id, owner, chat }: LeavingVisit, checkReceipt: boolean) {
  if (checkingVisits.has(id)) return;
  checkingVisits.add(id);
  const path = "assistants/" + owner + "/scripts/running";
  try {
    const acknowledged = checkReceipt && (await api.get<{ left: boolean }>(path, {
      searchParams: { chat, visit: id }, retry: 0,
    })).left;
    if (!acknowledged) {
      await api.post(path, { chat, id, choice: "leave" }, { keepalive: true, retry: 0 });
    }
    leaving.delete(id);
    storeLeavingVisits();
  } catch {
    // Keep the original visit until this receipt arrives or the session is gone.
    if (!checkReceipt) window.setTimeout(recoverScriptVisits, 1000);
  } finally {
    checkingVisits.delete(id);
  }
}

function recoverScriptVisits() {
  try {
    const saved = sessionStorage.getItem(undeliveredVisits);
    if (saved) for (const entry of JSON.parse(saved) as LeavingVisit[]) {
      if (entry?.id && entry.owner && entry.chat) leaving.set(entry.id, entry);
    }
  } catch { /* The in-memory records remain usable. */ }
  for (const visit of leaving.values()) void deliverLeave(visit, true);
}

function endScriptVisit(chat: string, unloading = false) {
  const view = scriptVisits.get(chat);
  if (!view) return;
  scriptVisits.delete(chat);
  const visit = { ...view, chat };
  leaving.set(view.id, visit);
  storeLeavingVisits();
  if (!unloading) {
    void deliverLeave(visit, false);
    return;
  }
  // Queue the receipt synchronously. A new document in this tab checks the
  // server acknowledgement before attempting to deliver a missing receipt.
  const body = new Blob([JSON.stringify({ chat, id: view.id, choice: "leave" })], { type: "application/json" });
  const url = "/api/assistants/" + view.owner + "/scripts/running";
  if (!navigator.sendBeacon?.(url, body)) {
    void fetch(url, { method: "POST", body, keepalive: true, credentials: "same-origin" }).catch(() => {});
  }
}

export default function ConversationsPage() {
  const workbench = useWorkbenchController();

  return (
    <WorkbenchProvider value={workbench}>
      <CompanionDraftProvider>
        <ConversationsPageInner />
      </CompanionDraftProvider>
    </WorkbenchProvider>
  );
}

export function ChatTitle({ title, fallback, onSave, cli, disabled }: {
  title: string;
  fallback: string;
  onSave: (value: string) => Promise<void>;
  cli: boolean;
  disabled: boolean;
}) {
  const { t } = useTranslation();
  const [value, setValue] = React.useState<string | null>(null);
  const [saving, setSaving] = React.useState(false);
  const trigger = React.useRef<HTMLButtonElement>(null);
  const wasEditing = React.useRef(false);
  const editing = value !== null;
  React.useLayoutEffect(() => {
    if (wasEditing.current && !editing && document.activeElement === document.body) {
      trigger.current?.focus({ preventScroll: true });
    }
    wasEditing.current = editing;
  }, [editing]);
  if (value === null) {
    return (
      <button ref={trigger} type="button" data-testid="chat-header-title" className={cn("min-w-0 shrink-0 truncate text-left text-sm font-semibold", cli ? "max-w-[45%]" : "max-w-[65%]")}
        aria-label={t("conversation_sidebar.edit_title") + " · " + (title || fallback)}
        disabled={disabled} onClick={() => setValue(title)}>
        {title || fallback}
      </button>
    );
  }
  return (
    <form className="flex min-w-0 flex-1 items-center gap-1" onSubmit={async event => {
      event.preventDefault();
      if (saving) return;
      if (!value.trim()) {
        toast.error(t("conversation_sidebar.title_empty"));
        return;
      }
      setSaving(true);
      try {
        if (value.trim() !== title) await onSave(value.trim());
        setValue(null);
      } catch {
        toast.error(t("conversation_sidebar.title_update_failed"));
      } finally {
        setSaving(false);
      }
    }}>
      <input className="min-w-0 flex-1 rounded border bg-background px-2 py-1 text-sm text-foreground"
        aria-label={t("conversation_sidebar.edit_title_prompt")} autoFocus value={value}
        onChange={event => setValue(event.target.value)} disabled={saving}
        onKeyDown={event => {
          if (isImeComposingEnter(event.nativeEvent)) {
            event.preventDefault();
            return;
          }
          if (event.key === "Escape" && !event.nativeEvent.isComposing) setValue(null);
        }}/>
      <Button type="submit" size="icon-sm" disabled={saving} aria-label={t("common:chat_core.save")}><Check /></Button>
      <Button type="button" variant="ghost" size="icon-sm" disabled={saving} aria-label={t("common:chat_core.cancel")} onClick={() => setValue(null)}><X /></Button>
    </form>
  );
}

function ConversationsPageInner() {
  const { t } = useTranslation("page");
  const navigate = useNavigate();
  const { id: routeId } = useParams();
  const isHomeRoute = !routeId;
  const isMobile = useIsMobile();
  const { panel, closePanel } = useWorkbench();

  const { settings, assistants, currentAssistantId, currentAssistant } = useCurrentAssistant();
  const isDesktop = isDesktopHost(settings);
  const canWork = hasCapability(settings, "work");
  const canBoard = hasCapability(settings, "board");
  const canCompanion = hasCapability(settings, "companion");
  const canCollaboration = hasCapability(settings, "collaboration");
  const canWorkspaces = hasCapability(settings, "workspaces");
  const canWorkspacesQuery = hasLoadedCapability(settings, "workspaces");
  const canCompression = hasCapability(settings, "compression");
  const canContext = hasCapability(settings, "context");
  const canFork = hasCapability(settings, "fork");
  const canFavorites = hasCapability(settings, "favorites");
  const canTranslate = hasCapability(settings, "translator");
  const canTavern = hasLoadedCapability(settings, "tavern");
  const { currentModel, currentProvider } = useCurrentModel();
  const {
    folders,
    selectedFolderId,
    setSelectedFolderId,
    createFolder,
    renameFolder,
    deleteFolder,
    moveConversationToFolder,
  } = useFolders(currentAssistantId);
  const {
    conversations,
    activeId,
    setActiveId,
    loading,
    error,
    hasMore,
    loadMore,
    refreshList,
    updateConversationSummary,
  } = useConversationList({
    currentAssistantId,
    routeId,
    autoSelectFirst: !isHomeRoute,
    folderId: selectedFolderId,
  });

  React.useEffect(() => {
    recoverScriptVisits();
    const leave = () => {
      for (const chat of scriptVisits.keys()) endScriptVisit(chat, true);
    };
    window.addEventListener("online", recoverScriptVisits);
    window.addEventListener("pageshow", recoverScriptVisits);
    window.addEventListener("pagehide", leave);
    return () => {
      window.removeEventListener("online", recoverScriptVisits);
      window.removeEventListener("pageshow", recoverScriptVisits);
      window.removeEventListener("pagehide", leave);
      // On the first send the new chat already has an ID, but routing waits
      // for the receipt. Only the transition into that same chat keeps it.
      for (const chat of scriptVisits.keys()) {
        if (chat === activeId || !window.location.pathname.endsWith("/c/" + chat)) endScriptVisit(chat);
      }
    };
  }, [activeId, routeId]);

  const work = useWork(activeId ?? undefined);
  const owner = currentAssistantId ?? "";
  const homeDraftId = useChatInputStore(state => state.homeDraftKeys[owner]) ?? `home-${owner}`;
  const setHomeDraftId = React.useCallback((key: string) => {
    useChatInputStore.setState(({ homeDraftKeys }) => ({
      homeDraftKeys: { ...homeDraftKeys, [owner]: key },
    }));
  }, [owner]);
  const [discardDraft, setDiscardDraft] = React.useState<Draft | null>(null);
  const pendingFirstSend = useChatInputStore(state => Object.keys(state.firstSends).find(
    id => state.firstSends[id].assistantId === currentAssistantId,
  ));
  const restoreFirstSend = React.useCallback((id: string) => {
    const { drafts, firstSends } = useChatInputStore.getState();
    const send = firstSends[id];
    if (!send) return;
    if (send.assistantId !== currentAssistantId || hasHomeDraft(drafts[homeDraftId])) {
      toast.warning(t("conversations.first_send_unconfirmed"));
      return;
    }
    // If the first save failed, follow-up text must not be stranded on the missing chat.
    if (hasHomeDraft(drafts[id])) {
      const next = { ...drafts, [homeDraftId]: drafts[id] };
      delete next[id];
      useChatInputStore.setState({ drafts: next });
      toast.warning(t("conversations.first_send_unconfirmed"));
      return;
    }
    const next = { ...firstSends };
    delete next[id];
    useChatInputStore.setState({ firstSends: next, drafts: { ...drafts, [homeDraftId]: send.draft } });
    toast.warning(t("conversations.first_send_restored"));
  }, [currentAssistantId, homeDraftId, t]);
  React.useEffect(() => {
    // A send accepted after leaving the page may never open a detail stream.
    const { firstSends } = useChatInputStore.getState();
    if (!Object.keys(firstSends).length) return;
    const saved = conversations.filter(item => item.id !== activeId && firstSends[item.id]);
    if (!saved.length) return;
    const next = { ...firstSends };
    for (const item of saved) delete next[item.id];
    useChatInputStore.setState({ firstSends: next });
  }, [conversations, activeId]);
  const historyEditors = useChatInputStore(state => state.editors);
  const savingHistory = React.useRef(new Set<string>());
  const setHistoryEditors = React.useCallback((change: (state: Record<string, EditingSession>) => Record<string, EditingSession>) => {
    useChatInputStore.setState(state => ({ editors: change(state.editors) }));
  }, []);
  const closeHistoryEditor = React.useCallback((session: EditingSession) => {
    const store = useChatInputStore.getState();
    const key = Object.keys(store.editors).find(key => store.editors[key].key === session.key);
    if (!key) return;
    const editors = { ...store.editors };
    delete editors[key];
    useChatInputStore.setState({ editors });
    for (const id of session.history?.fragmentKeys ?? [session.key]) store.clearDraft(id);
  }, []);
  React.useLayoutEffect(() => {
    useChatInputStore.setState({ chatPath: routeId ? `/c/${routeId}` : "/" });
  }, [routeId]);
  const [translatingIds, setTranslatingIds] = React.useState<ReadonlySet<string>>(
    () => new Set<string>(),
  );
  const translatingTimersRef = React.useRef(new Map<string, ReturnType<typeof setTimeout>>());
  const jump = useChatInputStore(state => state.jump);
  const [preview, setPreview] = React.useState<{ id: string; nodeId: string; messageId?: string; query?: string; matchOffset?: number } | null>(null);
  const [locating, setLocating] = React.useState(false);
  const [workspaceDrawerOpen, setWorkspaceDrawerOpen] = React.useState(false);
  const [sidebarOpen, setSidebarOpen] = React.useState(() => readSidebarOpen());
  const handleSidebarOpenChange = React.useCallback((open: boolean) => {
    setSidebarOpen(open);
    writeSidebarOpen(open);
  }, []);

  const clearTranslating = React.useCallback((messageId?: string) => {
    if (messageId) {
      const timer = translatingTimersRef.current.get(messageId);
      if (timer) {
        clearTimeout(timer);
        translatingTimersRef.current.delete(messageId);
      }
      setTranslatingIds((prev) => {
        if (!prev.has(messageId)) return prev;
        const next = new Set(prev);
        next.delete(messageId);
        return next;
      });
      return;
    }
    for (const timer of translatingTimersRef.current.values()) {
      clearTimeout(timer);
    }
    translatingTimersRef.current.clear();
    setTranslatingIds((prev) => (prev.size === 0 ? prev : new Set<string>()));
  }, []);

  const markTranslating = React.useCallback(
    (messageId: string) => {
      clearTranslating(messageId);
      setTranslatingIds((prev) => new Set(prev).add(messageId));
      // Safety net: drop the pending flag if no SSE resolution arrives.
      translatingTimersRef.current.set(
        messageId,
        setTimeout(() => clearTranslating(messageId), 120_000),
      );
    },
    [clearTranslating],
  );

  const {
    detail,
    stream,
    detailLoading,
    detailError,
    selectedNodeMessages,
    queue,
    scopedRuntime,
    attachedSend,
    cacheWarm,
    compressState,
    compressSuggestion,
    generationErrors,
    turnResults,
    cliErrors,
    cliTitleFailures,
    refineProgress,
    syncing,
    syncStatus,
    syncNotice,
  } = useConversationDetail(activeId, updateConversationSummary, clearTranslating);
  const isLocalNonCliChat = Boolean(activeId && !detail?.cliSession);
  const backgroundTasks = useBackgroundTasks(isLocalNonCliChat ? (activeId ?? undefined) : undefined);
  const [backgroundTasksOpen, setBackgroundTasksOpen] = React.useState(false);
  React.useEffect(() => {
    setBackgroundTasksOpen(false);
  }, [activeId]);
  const backgroundTaskCommands = React.useMemo(
    () => (backgroundTasksOpen ? extractBackgroundTaskCommands(selectedNodeMessages.map((e) => e.message)) : {}),
    [backgroundTasksOpen, selectedNodeMessages],
  );
  const beforeGeneration = React.useRef<ConversationDto | null>(null);
  const lastSettled = React.useRef<ConversationDto | null>(null);
  React.useEffect(() => {
    if (detail?.isGenerating) {
      beforeGeneration.current ??= lastSettled.current;
      return;
    }
    const before = beforeGeneration.current;
    beforeGeneration.current = null;
    lastSettled.current = detail;
    if (!before || !detail || before.id !== detail.id || before.generation !== detail.generation ||
        detail.replyEpoch == null) return;
    const previous = new Map(before.messages.map((node, index) => [node.id, { node, index }]));
    for (const node of detail.messages) {
      const prior = previous.get(node.id);
      if (!prior || node.messages.length <= prior.node.messages.length) continue;
      const former = new Set(prior.node.messages.map(item => item.id));
      const selected = node.messages[node.selectIndex];
      if (selected.role !== "ASSISTANT") continue;
      if (node.messages.some(item => item !== selected && item.stoppedBodySlots?.length && !former.has(item.id))) {
        toast.info(t("conversations.cli.stopped_version"));
      } else if (!former.has(selected.id) && prior.index < before.messages.length - 1) {
        toast.info(t("conversations.cli.following_saved"));
      }
    }
  }, [detail, t]);
  const branch = activeId && detail?.id === activeId ? selectedBranch(detail) : undefined;
  const mainKey = detail && branch !== undefined ? conversationDraftKey(detail, detail.replyPathKey ?? branch) : undefined;
  const hasNotes = useChatInputStore(state => Boolean(mainKey && state.drafts[mainKey]?.notes?.length));
  const legacyKey = detail?.replyPathKey != null && branch != null && branch !== detail.replyPathKey
    ? conversationDraftKey(detail, branch) : undefined;
  const draftsReady = useChatInputStore(state => state.draftsReady);
  const draftStorageError = useChatInputStore(state => state.draftStorageError);
  const localSelectionRef = React.useRef<{ chatId: string; target: string } | null>(null);
  const prevMainKeyRef = React.useRef<string | undefined>(undefined);
  React.useLayoutEffect(() => {
    if (!draftsReady || !activeId || !mainKey) return;
    if (legacyKey) {
      const state = useChatInputStore.getState();
      const editor = state.editors[legacyKey];
      state.moveDraft(legacyKey, mainKey, editor);
      if (editor && !state.editors[mainKey]) {
        const editors = { ...state.editors, [mainKey]: { ...editor, replyPathKey: detail?.replyPathKey } };
        delete editors[legacyKey];
        useChatInputStore.setState({ editors });
      }
    }
    // Follow-up text typed during the first send initially only knows the new chat id.
    useChatInputStore.getState().moveDraft(activeId, mainKey);
  }, [activeId, draftsReady, mainKey, legacyKey, detail?.replyPathKey]);
  React.useLayoutEffect(() => {
    const previousKey = prevMainKeyRef.current;
    prevMainKeyRef.current = mainKey;
    if (!activeId || !detail || detail.id !== activeId || !mainKey) return;
    const localSelection = localSelectionRef.current;
    if (localSelection && localSelection.chatId !== activeId) {
      localSelectionRef.current = null;
    } else if (
      localSelection &&
      detail.messages.some(node => (node.messages[node.selectIndex] ?? node.messages[0])?.id === localSelection.target)
    ) {
      localSelectionRef.current = null;
      if (previousKey && previousKey !== mainKey) {
        const prevEditor = useChatInputStore.getState().editors[previousKey];
        if (prevEditor && !prevEditor.history && !prevEditor.paused && !prevEditor.detached) {
          setHistoryEditors(state =>
            state[previousKey] === prevEditor
              ? { ...state, [previousKey]: { ...prevEditor, detached: true } }
              : state,
          );
        }
      }
    }
    const direct = useChatInputStore.getState().editors[mainKey];
    if (direct?.detached) {
      setHistoryEditors(state =>
        state[mainKey] === direct ? { ...state, [mainKey]: { ...direct, detached: false } } : state,
      );
    }
  }, [activeId, detail, mainKey, setHistoryEditors]);
  const activeEditorEntry = React.useMemo<[string, EditingSession] | null>(() => {
    if (!activeId || !detail || detail.id !== activeId || !mainKey) return null;
    const direct = historyEditors[mainKey];
    if (direct && direct.conversationId === activeId) return [mainKey, direct];
    const prefix = `${activeId}/${detail.assistantId}/${detail.generation ?? 0}/`;
    for (const [key, editor] of Object.entries(historyEditors)) {
      if (editor.conversationId !== activeId || editor.detached) continue;
      if (editor.replyPathKey != null && detail.replyPathKey !== editor.replyPathKey &&
          !detail.messages.some(node => node.messages.some(version => version.id === editor.messageId))) continue;
      if (key.startsWith(prefix)) return [key, editor];
      if (
        editor.history &&
        editor.history.assistantId === detail.assistantId &&
        editor.history.generation === (detail.generation ?? 0)
      ) {
        return [key, editor];
      }
    }
    return null;
  }, [activeId, detail, historyEditors, mainKey]);
  const editOwnerKey = activeEditorEntry?.[0];
  const retained = activeEditorEntry?.[1];
  const pausedEditor = retained?.paused ? retained : null;
  const activeRetained = retained && !retained.paused ? retained : undefined;
  const setEditingSession = React.useCallback((next: React.SetStateAction<EditingSession | null>) => {
    const targetKey = editOwnerKey ?? mainKey;
    if (!targetKey) return;
    const previous = useChatInputStore.getState().editors[targetKey] ?? null;
    const session = typeof next === "function" ? next(previous) : next;
    if (session === previous) return;
    if (previous) closeHistoryEditor(previous);
    if (session && mainKey) {
      setHistoryEditors(state => ({
        ...state, [mainKey]: { ...session, branch, replyPathKey: detail?.replyPathKey, paused: false, detached: false },
      }));
    }
  }, [editOwnerKey, mainKey, branch, detail?.replyPathKey, closeHistoryEditor, setHistoryEditors]);
  const historyEditor = activeRetained?.history && detail?.id === activeId && detail?.cliSession?.agentId === "builtin:agy" &&
    activeRetained.history.assistantId === detail?.assistantId && activeRetained.history.generation === (detail?.generation ?? 0)
    ? activeRetained : null;
  const editingSession = historyEditor ?? (activeRetained && !activeRetained.history && activeRetained.conversationId === activeId ? activeRetained : null);
  const pauseHeldEdit = React.useCallback(() => {
    if (!editOwnerKey) return;
    setHistoryEditors(state => {
      const current = state[editOwnerKey];
      if (!current) return state;
      return { ...state, [editOwnerKey]: { ...current, paused: true, detached: false } };
    });
  }, [editOwnerKey, setHistoryEditors]);
  const resumeHeldEdit = React.useCallback(() => {
    if (!editOwnerKey) return;
    setHistoryEditors(state => {
      const current = state[editOwnerKey];
      if (!current) return state;
      return { ...state, [editOwnerKey]: { ...current, paused: false, detached: false } };
    });
  }, [editOwnerKey, setHistoryEditors]);
  const visiblePreview = preview && detail?.id === preview.id ? detail.messages.find(n => n.id === preview.nodeId) : null;
  const hiddenPreview = useQuery({
    queryKey: ["message-location", preview?.id, detail?.generation, preview?.nodeId, preview?.messageId],
    enabled: !!preview && preview.id === activeId && !visiblePreview && detail?.replyEpoch != null,
    gcTime: 0,
    retry: false,
    queryFn: ({ signal }) => api.get<MessageLocation>(
      `conversations/${preview!.id}/nodes/${preview!.nodeId}/location`,
      { searchParams: preview!.messageId ? { messageId: preview!.messageId } : undefined, signal, cache: "no-store", retry: 0 },
    ),
  });
  const targetLocation = !visiblePreview && preview?.id === activeId ? hiddenPreview.data : undefined;
  const previewNode = visiblePreview ?? targetLocation?.node;
  const previewMessage = preview?.messageId ? previewNode?.messages.find(m => m.id === preview.messageId)
    : previewNode?.messages[previewNode.selectIndex];
  const divergence = React.useMemo(() => {
    if (!targetLocation || !detail) return null;
    const versions = new Map(targetLocation.path.map(item => [item.nodeId, item.messageId]));
    for (const node of detail.messages) {
      const id = versions.get(node.id);
      if (!id || node.messages[node.selectIndex].id === id) continue;
      const index = node.messages.findIndex(item => item.id === id);
      return index < 0 ? null : { node, index };
    }
    return null;
  }, [detail, targetLocation]);
  React.useEffect(() => {
    if (preview && !visiblePreview && hiddenPreview.isError) {
      toast.info(t("conversations.jump_target_missing"));
      setPreview(null);
    }
  }, [preview, visiblePreview, hiddenPreview.isError, t]);
  React.useEffect(() => {
    if (syncStatus === "not-found" && activeId === routeId) {
      if (activeId && useChatInputStore.getState().firstSends[activeId]) {
        restoreFirstSend(activeId);
      } else {
        toast.info(t("conversations.jump_target_missing"));
      }
      setActiveId(null);
      navigate("/", { replace: true });
    }
  }, [syncStatus, activeId, routeId, restoreFirstSend, navigate, setActiveId, t]);
  React.useEffect(() => {
    if (generationErrors.length > 0) clearTranslating();
  }, [generationErrors, clearTranslating]);

  const handleDismissGenerationError = React.useCallback(
    (errorId: string) => {
      if (!activeId) return;
      void api.delete(`conversations/${activeId}/errors/${errorId}`).catch(() => undefined);
    },
    [activeId],
  );

  const handleCompressAndRetry = React.useCallback(() => {
    if (!activeId) return;
    void api.post(`conversations/${activeId}/compress/retry`).catch((error) => {
      const code = error instanceof ApiError ? error.errorCode : undefined;
      toast.error(t(compressErrorKey(code)));
    });
  }, [activeId, t]);
  const conversationAssistant = React.useMemo(
    () => assistants?.find((item) => item.id === detail?.assistantId) ?? null,
    [assistants, detail?.assistantId],
  );
  const isCliSession = Boolean(detail?.cliSession);
  const showFeedback = !!activeId && detail?.id === activeId && !isCliSession;
  React.useEffect(() => {
    if (showFeedback && cliTitleFailures) setCliTitleFailures(cliTitleFailures);
  }, [showFeedback, cliTitleFailures]);
  const recoveryErrors = showFeedback ? cliErrors : [];
  const refine = showFeedback ? refineProgress : null;
  const refining = !!refine && refine.active !== false;
  const choice = chatChoice(settings, conversationAssistant ?? currentAssistant ?? undefined);
  const selected = choiceDetails(settings, choice, key => t("cli:" + key, { defaultValue: key }));
  const [pureModels, setPureModels] = React.useState<Record<string, string>>({});
  const pureText = !!activeId && !!choice.modelId && !isCliSession && !!selected.cli &&
    !selected.info?.toolHandoff && pureModels[activeId] === choice.modelId;
  React.useEffect(() => {
    if (activeId && detail?.id === activeId && settings && pureModels[activeId] && !pureText) {
      setPureModels(state => { const next = { ...state }; delete next[activeId]; return next; });
    }
  }, [activeId, detail?.id, settings, pureModels, pureText]);
  const lastQuestion = [...selectedNodeMessages].reverse().find(({ message }) =>
    message.role === "USER" && !message.isContextCheckpoint)?.message;
  const retryMessageId = lastQuestion?.cliHistoryStatus === "cancelled" ? undefined : lastQuestion?.id;
  const localQueue = !!selected.cli || isCliModel(settings, settings?.ocrModelId) || isCliModel(settings, settings?.qubagu?.refineModelId);
  const isNewChat = isHomeRoute && !activeId;
  const queryClient = useQueryClient();
  const homeDefault = isNewChat ? currentAssistant?.defaultCliAgentId : null;
  const homeWorkspace = useQuery({
    queryKey: workspaceQueryKeys.list,
    queryFn: () => workspaceApi.list(),
    enabled: canWorkspacesQuery && isNewChat && !!currentAssistant?.workspaceId,
    staleTime: 30_000,
    select: items => items.find(item => item.id === currentAssistant?.workspaceId),
  }).data;
  // A workspace-specific Antigravity default can exist without an assistant-wide default.
  const checkHomeCli = canWorkspacesQuery && isNewChat &&
    !!currentAssistantId && !!(homeDefault || (currentAssistant?.workspaceId &&
      (!homeWorkspace || homeWorkspace.mode === "freehand")));
  const homeCli = useQuery({
    queryKey: ["cli-choices-home", currentAssistantId, homeDefault, currentAssistant?.workspaceId, settings?.sharedCliWorkspaceId, homeWorkspace?.mode, homeWorkspace?.remoteEnabled],
    queryFn: ({ signal }) => fetchCliChoices(currentAssistantId!, undefined, false, signal),
    enabled: checkHomeCli,
    gcTime: 0,
    retry: false,
  });
  const homeCliAgent = checkHomeCli ? homeCli.data?.effectiveAgentId : null;
  const resolvingCli = checkHomeCli && !homeCli.data;
  const effectiveAgent = detail?.cliSession?.agentId ?? homeCliAgent ?? null;
  const handleCliConflict = React.useCallback(() => {
    if (activeId) stream.reconnect();
    else void homeCli.refetch();
    void queryClient.invalidateQueries({ queryKey: ["cli-choices"] });
    void queryClient.invalidateQueries({ queryKey: ["cli-runtime", activeId] });
    if (activeId) void queryClient.invalidateQueries({ queryKey: ["context-preview", `conversations/${activeId}/context`] });
    void queryClient.invalidateQueries({ queryKey: workspaceQueryKeys.list });
  }, [activeId, stream, homeCli.refetch, queryClient]);
  const [cliRuntime, setCliRuntime] = React.useState<CliRuntimeEvent | null>(null);
  const [cliControlError, setCliControlError] = React.useState<string | null>(null);
  const [cliShortcut, setCliShortcut] = React.useState<{ section: CliPanelSection } | null>(null);
  const cliAgent = detail?.cliSession?.agentId;
  const runtimeKey = React.useMemo(() => [
    "cli-runtime", activeId, cliAgent, cliRuntime?.active, cliRuntime?.commandRevision,
    detail?.cliSession?.permissionMode, detail?.cliSession?.profileMode,
    detail?.cliSession?.acpSessionId, detail?.cliSession?.lastActiveAtMillis, detail?.generation, detail?.cliSession?.historyFingerprint,
  ] as const, [activeId, cliAgent, cliRuntime?.active, cliRuntime?.commandRevision, detail?.cliSession, detail?.generation]);
  const runtimeQuery = useQuery({
    queryKey: runtimeKey,
    queryFn: ({ signal }) => fetchCliRuntime(activeId!, signal),
    enabled: Boolean(canWorkspacesQuery && activeId && cliAgent && !scopedRuntime),
    gcTime: 0,
    retry: false,
  });
  const latestRuntime = scopedRuntime ?? runtimeQuery.data;
  const cliSnapshot = latestRuntime?.conversationId === activeId &&
    (!latestRuntime?.agentId || latestRuntime.agentId === cliAgent) ? latestRuntime : null;
  const effectiveFreehand = isNewChat
    ? !!homeCliAgent && !!homeCli.data?.effectiveFreehand
    : isFreehandAgy(detail?.cliSession) || cliSnapshot?.effectiveProfileMode === "freehand";
  const workspaceAssistant = isNewChat ? currentAssistant : conversationAssistant;
  const binding = useWorkspaceBinding(workspaceAssistant?.id, detail?.id, detail?.workspaceTarget?.locked);
  const expectedWorkspace = React.useMemo(() => workspaceTarget(
    workspaceAssistant, detail, effectiveAgent ?? "", effectiveFreehand,
  ), [workspaceAssistant, detail, effectiveAgent, effectiveFreehand]);
  // A conversation snapshot and the workspace displayed by the picker can arrive in either order.
  const inputConversation = React.useMemo(() => {
    if (!detail || !expectedWorkspace || (detail.workspaceTarget && sameTarget(detail.workspaceTarget, expectedWorkspace))) {
      return detail;
    }
    return {
      ...detail, workspaceTarget: expectedWorkspace,
      workspaceCwd: expectedWorkspace.workspaceCwd, workspaceCwdScoped: expectedWorkspace.workspaceCwdScoped,
    };
  }, [detail, expectedWorkspace]);
  const compactRequest = React.useRef<{ id: string; key: string; pending: boolean } | null>(null);
  const activeCli = React.useRef(activeId);
  activeCli.current = activeId;

  async function compactCli(review: boolean, {
    followUp = "", fileIds = [], appSummary = false, expectedWorkspace,
  }: {
    followUp?: string; fileIds?: number[]; appSummary?: boolean; expectedWorkspace?: WorkspaceTarget;
  } = {}): Promise<boolean> {
    if (!activeId || !cliSnapshot || (!cliSnapshot.compactSupported && !appSummary) || cliAgent !== "builtin:agy") {
      throw new Error(t("conversations.cli.unavailable"));
    }
    if (compactRequest.current?.pending) return false;
    const key = JSON.stringify([activeId, review, followUp, fileIds, appSummary, expectedWorkspace]);
    const attempt = {
      id: compactRequest.current?.key === key ? compactRequest.current.id : uuidv4(),
      key, pending: true,
    };
    compactRequest.current = attempt;
    try {
      const latest = await fetchCliRuntime(activeId);
      if (activeCli.current !== activeId || latest.conversationId !== activeId ||
          (!latest.compactSupported && !appSummary) || latest.agentId !== cliAgent ||
          latest.effectiveProfileMode !== cliSnapshot.effectiveProfileMode || latest.revision == null) {
        throw new Error(t("conversations.cli.unavailable"));
      }
      const accepted = await requestCliCompact(activeId, {
        operationId: attempt.id, expectedRevision: latest.revision, useAppSummary: appSummary || !!followUp,
        followUp, fileIds, review, ...(expectedWorkspace && { expectedWorkspace }),
      }, (code, message) => activeCli.current === activeId && window.confirm(
        [message, t(code === "CLI_MULTIPLE_REQUESTS" ? "conversations.cli.multiple" : "conversations.cli.fallback")].join("\n"),
      ));
      if (accepted && (accepted.conversationId !== activeId || accepted.cliOperationId !== attempt.id)) {
        throw new Error(t("conversations.cli.unavailable"));
      }
      compactRequest.current = null;
      if (accepted?.status === "failed" || accepted?.status === "cancelled") {
        throw new Error(accepted.errorMessage || t("conversations.cli.control_failed"));
      }
      return !!accepted;
    } finally {
      attempt.pending = false;
    }
  }

  React.useEffect(() => {
    setCliControlError(null);
    setCliShortcut(null);
  }, [activeId, cliAgent]);
  React.useEffect(() => {
    if (!activeId) {
      setCliRuntime(null);
      return;
    }
    setCliRuntime(null);
    return subscribeToEvent<CliRuntimeEvent>(EVENT_CLI_RUNTIME, (event) => {
      if (event.conversationId === activeId || (!event.active && !event.conversationId)) setCliRuntime(event.active ? event : null);
    });
  }, [activeId]);

  // Background compression: banners while running / after a failure seen on this page.
  const compressRunning = compressState?.status === "running";
  const [compressDialogFor, setCompressDialogFor] = React.useState<string | null>(null);
  const compressOperation = compressState && compressionRunKey(compressState);
  const [contextRecordsFor, setContextRecordsFor] = React.useState<string | null>(null);
  const [contextUsageFor, setContextUsageFor] = React.useState<string | null>(null);
  const [contextTargetState, setContextTargetState] = React.useState<{
    conversationId: string;
    target: ContextTarget;
    owner?: string;
  } | null>(null);
  const contextTarget =
    activeId && contextTargetState?.conversationId === activeId ? contextTargetState.target : null;
  const setContextTarget = React.useCallback(
    (next: ContextTarget | null) =>
      setContextTargetState(next && activeId ? { conversationId: activeId, target: next, owner: mainKey } : null),
    [activeId, mainKey],
  );
  const setContextRecordsOpen = React.useCallback(
    (open: boolean) => setContextRecordsFor(open ? activeId : null),
    [activeId],
  );
  const canReviewHistory = (reason?: AttachedSendDto["holdReason"]) =>
    reason === "HISTORY_CHOICE" || (reason === "WAITING_SOURCE" && detail?.canRetryFork);
  const waitingForHistory = attachedSend && canReviewHistory(attachedSend.holdReason) ? attachedSend :
    queue?.messages.find(item => canReviewHistory(item.holdReason) && item.runId && !item.isEditing);
  const reviewHistory = React.useCallback(() => setContextTarget({
    tab: "preview", reconnect: waitingForHistory ?? true,
  }), [waitingForHistory, setContextTarget]);
  const setContextUsageOpen = React.useCallback(
    (open: boolean) => setContextUsageFor(open ? activeId : null),
    [activeId],
  );
  const contextAvailable = canContext;
  const canCompress = canCompression && detail && !isCliSession && detail.messages.length >= 2 && !compressRunning;
  const canCompact = cliAgent === "builtin:agy" && cliSnapshot?.compactSupported && !compressRunning;
  const inspectReply = React.useCallback(
    (anchor: string) => setContextTarget({ tab: "records", anchor }),
    [setContextTarget],
  );

  const openWorkingCopy = React.useCallback(() => setContextTarget({ tab: "preview" }), [setContextTarget]);
  const [showOriginalContext, setShowOriginalContext] = React.useState(false);
  const [expandedCollapsedGroups, setExpandedCollapsedGroups] = React.useState<ReadonlySet<string>>(EMPTY_STRING_SET);
  const [expandedPartGroups, setExpandedPartGroups] = React.useState<ReadonlySet<string>>(EMPTY_STRING_SET);
  const [originalParts, setOriginalParts] = React.useState<ReadonlySet<string>>(EMPTY_STRING_SET);
  const contextScrollStateRef = React.useRef<ContextScrollState>({ pendingTrigger: null, skipNext: false });
  const rawContextDisplay = detail?.id === activeId ? (detail.contextDisplay ?? null) : null;
  const rawContextPartDisplay = detail?.id === activeId ? (detail.contextPartDisplay ?? null) : null;
  const hasContextDisplay = hasContextDisplayChanges(rawContextDisplay);
  const effectiveContextDisplay = getEffectiveContextDisplay(rawContextDisplay, showOriginalContext);
  const effectiveContextPartDisplay = effectiveContextDisplay ? rawContextPartDisplay : null;
  const primaryWorkspaceId = expectedWorkspace
    ? expectedWorkspace.workspaceId
    : detail?.workspaceTarget
      ? detail.workspaceTarget.workspaceId
      : conversationAssistant?.workspaceId;
  const activeWorkspace = useQuery({
    queryKey: workspaceQueryKeys.list,
    queryFn: () => workspaceApi.list(),
    enabled: canWorkspacesQuery && Boolean(activeId) && Boolean(primaryWorkspaceId),
    staleTime: 30_000,
    select: (items) => items.find((item) => item.id === primaryWorkspaceId),
  }).data;
  const isFollowingContextEdits =
    hasContextDisplay ||
    (!effectiveFreehand &&
      activeWorkspace?.mode !== "freehand" &&
      !isCliSession &&
      conversationAssistant?.followContextEdits !== false);
  React.useEffect(() => {
    if (!hasContextDisplay) {
      setShowOriginalContext(false);
    }
  }, [hasContextDisplay]);
  const toggleShowOriginalContext = React.useCallback(() => {
    contextScrollStateRef.current.pendingTrigger = null;
    setShowOriginalContext((prev) => !prev);
  }, []);
  const contextDisplayToggle = React.useMemo<ContextDisplayToggleValue>(
    () => ({
      following: isFollowingContextEdits,
      hasChanges: hasContextDisplay,
      showOriginal: showOriginalContext,
      toggleShowOriginal: toggleShowOriginalContext,
    }),
    [hasContextDisplay, isFollowingContextEdits, showOriginalContext, toggleShowOriginalContext],
  );
  const toggleContextKey = React.useCallback(
    (
      setter: React.Dispatch<React.SetStateAction<ReadonlySet<string>>>,
      key: string,
      trigger?: HTMLButtonElement | null,
    ) => {
      contextScrollStateRef.current.pendingTrigger = trigger ?? null;
      setter((prev) => {
        const next = new Set(prev);
        if (next.has(key)) next.delete(key);
        else next.add(key);
        return next.size === 0 ? EMPTY_STRING_SET : next;
      });
    },
    [],
  );
  const handleToggleCollapsedGroup = React.useCallback(
    (groupKey: string, trigger: HTMLButtonElement) =>
      toggleContextKey(setExpandedCollapsedGroups, groupKey, trigger),
    [toggleContextKey],
  );
  const handleToggleCollapsedPartGroup = React.useCallback(
    (messageId: string, segmentKey: string, trigger?: HTMLButtonElement) =>
      toggleContextKey(setExpandedPartGroups, contextCollapsedPartKey(messageId, segmentKey), trigger),
    [toggleContextKey],
  );
  const handleToggleOriginalPart = React.useCallback(
    (messageId: string, partIndex: number, trigger?: HTMLButtonElement) =>
      toggleContextKey(setOriginalParts, contextPartKey(messageId, partIndex), trigger),
    [toggleContextKey],
  );
  const projectedContextRows = React.useMemo(
    () =>
      effectiveContextDisplay
        ? buildContextDisplayRows(selectedNodeMessages, effectiveContextDisplay)
        : EMPTY_CONTEXT_ROWS,
    [selectedNodeMessages, effectiveContextDisplay],
  );
  const contextDisplayTransitionKey = React.useMemo(() => {
    if (
      !effectiveContextDisplay &&
      !showOriginalContext &&
      expandedCollapsedGroups.size === 0 &&
      expandedPartGroups.size === 0 &&
      originalParts.size === 0
    ) {
      return "original";
    }
    const displayKey = effectiveContextDisplay
      ? JSON.stringify([
          effectiveContextDisplay.collapsed,
          Object.keys(effectiveContextDisplay.parts).map((id) => [
            id,
            effectiveContextDisplay.parts[id].map((mark) => [mark.kind, mark.text?.length ?? 0]),
          ]),
          effectiveContextDisplay.notes.map((note) => [note.id, note.after]),
        ])
      : "original";
    return [
      showOriginalContext ? "1" : "0",
      displayKey,
      [...expandedCollapsedGroups].sort().join(","),
      [...expandedPartGroups].sort().join(","),
      [...originalParts].sort().join(","),
    ].join("|");
  }, [
    effectiveContextDisplay,
    expandedCollapsedGroups,
    expandedPartGroups,
    originalParts,
    showOriginalContext,
  ]);
  const revealMessageForJump = React.useCallback(
    (
      messageId: string,
      options?: { revealShortened?: boolean; revealCollapsedParts?: boolean },
    ): boolean => {
      const entry = selectedNodeMessages.find(({ message }) => message.id === messageId);
      const plan = planContextDisplayReveal(projectedContextRows, effectiveContextDisplay, messageId, {
        parts: entry?.message.parts,
        revealShortened: options?.revealShortened,
        revealCollapsedParts: options?.revealCollapsedParts,
      });
      let mutated = false;
      if (plan.collapsedGroupKey && !expandedCollapsedGroups.has(plan.collapsedGroupKey)) {
        mutated = true;
        setExpandedCollapsedGroups((prev) => {
          const next = new Set(prev);
          next.add(plan.collapsedGroupKey!);
          return next;
        });
      }
      if (plan.collapsedPartKeys.some((key) => !expandedPartGroups.has(key))) {
        mutated = true;
        setExpandedPartGroups((prev) => {
          const next = new Set(prev);
          for (const key of plan.collapsedPartKeys) next.add(key);
          return next;
        });
      }
      if (plan.originalPartKeys.some((key) => !originalParts.has(key))) {
        mutated = true;
        setOriginalParts((prev) => {
          const next = new Set(prev);
          for (const key of plan.originalPartKeys) next.add(key);
          return next;
        });
      }
      return mutated;
    },
    [
      effectiveContextDisplay,
      expandedCollapsedGroups,
      expandedPartGroups,
      originalParts,
      projectedContextRows,
      selectedNodeMessages,
    ],
  );
  const revealAndScrollToMessage = React.useCallback(
    (
      messageId: string,
      scrollOptions?: Parameters<typeof scrollToConversationMessage>[1],
      revealOptions?: { revealShortened?: boolean; revealCollapsedParts?: boolean },
    ) => {
      const mutated = revealMessageForJump(messageId, revealOptions);
      if (mutated) {
        contextScrollStateRef.current.skipNext = true;
        contextScrollStateRef.current.pendingTrigger = null;
        if (typeof window !== "undefined") {
          window.requestAnimationFrame(() => {
            window.requestAnimationFrame(() => {
              scrollToConversationMessage(messageId, scrollOptions);
            });
          });
          return;
        }
      }
      scrollToConversationMessage(messageId, scrollOptions);
    },
    [revealMessageForJump],
  );
  const handleRevealReplyNoteMessage = React.useCallback(
    (messageId: string) => {
      const mutated = revealMessageForJump(messageId);
      if (mutated) {
        contextScrollStateRef.current.skipNext = true;
        contextScrollStateRef.current.pendingTrigger = null;
      }
      return mutated;
    },
    [revealMessageForJump],
  );

  function openContextCompression() {
    if (isCliSession) {
      setContextTarget(null);
      void compactCli(false, { expectedWorkspace }).catch(error => toast.error(extractErrorMessage(error, t("conversations.cli.control_failed"))));
    } else setCompressDialogFor(activeId);
  }
  const [clearConfirmOpen, setClearConfirmOpen] = React.useState(false);
  const [clearingContext, setClearingContext] = React.useState(false);
  const [missingFile, setMissingFile] = React.useState<FileRequest | null>(null);
  React.useEffect(() => () => missingFile?.choose(null), [missingFile, activeId]);
  const [summaryChoice, setSummaryChoice] = React.useState<{
    count: number;
    choose: (remove: boolean | null) => void;
  } | null>(null);
  React.useEffect(() => () => summaryChoice?.choose(null), [summaryChoice, activeId]);
  const [pendingStaleEdit, setPendingStaleEdit] = React.useState<{
    messageId: string;
    parts: ReturnType<typeof stripEditDraftMetadata>;
    affectedCount: number;
    affectedIds: string[];
    expectedCurrentId?: string;
  } | null>(null);
  const [compareEdit, setCompareEdit] = React.useState(false);
  const [editSaveError, setEditSaveError] = React.useState<string | null>(null);
  const [editSaving, setEditSaving] = React.useState(false);
  const pendingConflictRefreshRef = React.useRef<string | null>(null);
  const editingSessionKey = editingSession?.key ?? null;
  React.useEffect(() => {
    setCompareEdit(false);
    setEditSaveError(null);
    pendingConflictRefreshRef.current = null;
  }, [editingSessionKey]);
  const [pendingStaleDelete, setPendingStaleDelete] = React.useState<{
    conversationId: string;
    messageId: string;
    intent: string;
    affectedCount: number;
  } | null>(null);
  const [pendingCascadeCheckpoint, setPendingCascadeCheckpoint] = React.useState<{
    nodeId: string;
    laterCount: number;
  } | null>(null);
  const [pendingAttachedConfirm, setPendingAttachedConfirm] = React.useState<{
    messageId: string;
    reason: string | null;
    runId?: string | null;
    workspace?: WorkspaceTarget | null;
  } | null>(null);
  const [pendingAttachedChoice, setPendingAttachedChoice] = React.useState<BlockedSend | null>(null);
  const [attachedActionBusy, setAttachedActionBusy] = React.useState(false);
  const [staleActionBusy, setStaleActionBusy] = React.useState(false);
  const [compressFailure, setCompressFailure] = React.useState<CompressStateDto | null>(null);
  const [cancellingCompress, setCancellingCompress] = React.useState<string | null>(null);
  const [sizeWarningDismissedFor, setSizeWarningDismissedFor] = React.useState<string | null>(null);
  const lastCompressRef = React.useRef<CompressStateDto | null>(null);
  const [reviewFor, setReviewFor] = React.useState<string | null>(null);

  React.useEffect(() => {
    const previous = lastCompressRef.current;
    lastCompressRef.current = compressState;
    if (!compressState) {
      setCompressFailure(null);
      return;
    }
    if (compressState.status === "running") {
      setCompressFailure(null);
      return;
    }
    const sameRun = previous && compressionRunKey(previous) === compressOperation;
    if (compressState.status === "awaiting_review") {
      // Opens once for a run started here; otherwise the banner offers it.
      if (sameRun && previous.status === "running" && compressState.origin === "web") setReviewFor(compressOperation);
      return;
    }
    setReviewFor(null);
    // Only a running → finished transition of the same run is news; a replay on reconnect is not.
    if (!sameRun || (previous.status !== "running" && previous.status !== "awaiting_review")) {
      if (compressState.status === "failed" && compressState.cliOperationId) setCompressFailure(compressState);
      return;
    }
    if (compressState.status === "succeeded") {
      const targetId = compressState.targetConversationId;
      if (targetId && targetId !== activeId) {
        toast.success(t("conversations.compress.new_conversation_created"));
        setActiveId(targetId);
        navigate(`/c/${targetId}`);
        refreshList();
      } else {
        toast.success(formatCompressResultMeta(compressState, t) ?? t("conversations.compress.succeeded"));
      }
    } else if (compressState.status === "cancelled") {
      toast.info(t("conversations.compress.cancelled"));
    } else setCompressFailure(compressState);
  }, [activeId, compressState, compressOperation, navigate, refreshList, setActiveId, t]);

  const handleCancelCompression = React.useCallback(async () => {
    if (!activeId) return;
    setCancellingCompress(compressOperation);
    try {
      const operation = compressState?.cliOperationId;
      const suffix = operation ? `?operationId=${encodeURIComponent(operation)}` : "";
      await api.delete(`conversations/${activeId}/compress${suffix}`, { retry: 0 });
    } catch (error) {
      // 404: it already finished; the SSE state is authoritative.
      const current = lastCompressRef.current;
      if (current && compressionRunKey(current) === compressOperation && !(error instanceof ApiError && error.code === 404)) {
        toast.error(t("conversations.cli.control_failed"));
      }
    } finally {
      setCancellingCompress(current => current === compressOperation ? null : current);
    }
  }, [activeId, compressState?.cliOperationId, compressOperation, t]);

  const sizeInfo = React.useMemo(
    () => conversationSizeInfo(detail?.messages ?? []),
    [detail?.messages],
  );
  const contextTokens = React.useMemo(
    () => lastContextTokens(detail?.messages ?? []),
    [detail?.messages],
  );

  const pinScrollSeqRef = React.useRef(0);
  const pinVisitTokenRef = React.useRef(0);
  const [pinScrollRequest, setPinScrollRequest] = React.useState<PinScrollRequest | null>(null);
  const handleBeginPinSend = React.useCallback(
    (payload: {
      conversationId: string;
      operationId: string;
      messageId?: string;
      branchKey?: string;
    }) => {
      const visitToken = pinVisitTokenRef.current;
      if (!activeId || payload.conversationId !== activeId || visitToken === 0) return null;
      const seq = ++pinScrollSeqRef.current;
      setPinScrollRequest({
        seq,
        visitToken,
        pending: true,
        type: "send",
        conversationId: payload.conversationId,
        operationId: payload.operationId,
        branchKey: payload.branchKey,
        messageId: payload.messageId,
      });
      return { seq, visitToken };
    },
    [activeId],
  );
  const handleConfirmPinSend = React.useCallback(
    (payload: {
      token: { seq: number; visitToken: number };
      messageId?: string;
      queueRunId?: string;
      confirmedByHttp?: boolean;
    }) => {
      if (pinVisitTokenRef.current !== payload.token.visitToken) return;
      setPinScrollRequest((current) => {
        if (
          !current ||
          current.type !== "send" ||
          current.seq !== payload.token.seq ||
          current.visitToken !== payload.token.visitToken
        ) {
          return current;
        }
        return {
          ...current,
          pending: false,
          messageId: payload.messageId ?? current.messageId,
          queueRunId: payload.queueRunId ?? current.queueRunId,
          confirmedByHttp: payload.confirmedByHttp ?? current.confirmedByHttp,
        };
      });
    },
    [],
  );
  const handleCancelPinToken = React.useCallback((token: { seq: number; visitToken: number }) => {
    setPinScrollRequest((current) =>
      current && current.seq === token.seq && current.visitToken === token.visitToken ? null : current,
    );
  }, []);
  const handleUpdatePendingQueueRunId = React.useCallback((operationId: string, newRunId: string) => {
    const visitToken = pinVisitTokenRef.current;
    setPinScrollRequest((current) => {
      if (
        !current ||
        current.type !== "send" ||
        current.operationId !== operationId ||
        (current.visitToken != null && current.visitToken !== visitToken)
      ) {
        return current;
      }
      return { ...current, queueRunId: newRunId };
    });
  }, []);
  const handleConsumePinRequest = React.useCallback((seq: number) => {
    setPinScrollRequest((current) => (current?.seq === seq ? null : current));
  }, []);
  React.useEffect(() => {
    const nextVisit = ++pinVisitTokenRef.current;
    if (!activeId) {
      setPinScrollRequest(null);
      return;
    }
    const pending = takePendingHomeFirstSend(activeId);
    if (pending) {
      setPinScrollRequest({
        seq: ++pinScrollSeqRef.current,
        visitToken: nextVisit,
        pending: false,
        type: "send",
        conversationId: pending.conversationId,
        operationId: pending.operationId,
        messageId: pending.messageId,
        queueRunId: pending.queueRunId,
        confirmedByHttp: pending.confirmedByHttp,
      });
    } else {
      setPinScrollRequest(null);
    }
    return () => {
      if (pinVisitTokenRef.current === nextVisit) {
        pinVisitTokenRef.current += 1;
      }
    };
  }, [activeId]);

  const {
    draftKey,
    reserveScriptChat,
    changing,
    changeConversation,
    inputBusy,
    setInputBusy,
    hasDraft,
    inputText,
    inputAttachments,
    handleInputTextChange,
    handleAddInputParts,
    handleRemoveInputPart,
    handleSubmit,
    startBoard,
    getCurrentSubmitParts,
  } = useDraftInputController({
    activeId,
    routeId,
    currentAssistantId: activeId ? (detail?.id === activeId ? detail.assistantId : null) : currentAssistantId,
    expectedCliAgentId: effectiveAgent ?? "",
    expectedFreehand: effectiveFreehand,
    expectedWorkspace,
    binding,
    agy: effectiveAgent === "builtin:agy" || (!effectiveAgent && !!selected.cli),
    onHistoryReview: reviewHistory,
    pureText,
    onCliConflict: handleCliConflict,
    attachedSend,
    onAttachedSendBlocked: setPendingAttachedChoice,
    homeDraftId,
    mainKey,
    branch,
    editKey: historyEditor?.history?.fragmentKeys?.[historyEditor.textPartIndex ?? 0] ?? editingSession?.key,
    attachmentKey: editingSession?.key,
    setHomeDraftId,
    useConversationPromptInjection: currentAssistant?.allowConversationPromptInjection === true,
    folderId: selectedFolderId,
    navigate,
    refreshList,
    isDesktop,
    onBeginSend: handleBeginPinSend,
    onSendConfirmed: handleConfirmPinSend,
    onSendCancelled: handleCancelPinToken,
  });

  const activeEditFragmentKeys = historyEditor?.history?.fragmentKeys;
  const draftHistory = useChatInputStore(state => mainKey ? state.drafts[mainKey]?.history : undefined);
  const blockedDraft = useChatInputStore(state => pendingAttachedChoice ? state.drafts[pendingAttachedChoice.owner] : undefined);
  const activeEditFragmentIndex = historyEditor?.textPartIndex ?? 0;
  const hasOtherEditText = useChatInputStore(
    React.useCallback(
      (state) => {
        if (!activeEditFragmentKeys || activeEditFragmentKeys.length <= 1) return false;
        return activeEditFragmentKeys.some(
          (id, index) => index !== activeEditFragmentIndex && (state.drafts[id]?.text ?? "").trim().length > 0,
        );
      },
      [activeEditFragmentIndex, activeEditFragmentKeys],
    ),
  );
  const editDraftFullText = useChatInputStore(
    React.useCallback(
      (state) => {
        if (activeEditFragmentKeys && activeEditFragmentKeys.length > 0) {
          return activeEditFragmentKeys.map((id) => state.drafts[id]?.text ?? "").join("\n");
        }
        return draftKey ? (state.drafts[draftKey]?.text ?? "") : "";
      },
      [activeEditFragmentKeys, draftKey],
    ),
  );
  const editTargetNode = React.useMemo(() => {
    if (!editingSession || !detail || detail.id !== activeId) return null;
    if (editingSession.history) {
      return detail.messages.find((item) => item.id === editingSession.history!.nodeId) ?? null;
    }
    return (
      detail.messages.find((item) => item.messages.some((msg) => msg.id === editingSession.messageId)) ??
      null
    );
  }, [activeId, detail, editingSession]);
  const editCurrentMessage = editTargetNode
    ? (editTargetNode.messages[editTargetNode.selectIndex] ?? editTargetNode.messages[0] ?? null)
    : null;
  const editOriginalSummary = editingSession?.history?.originalSummary ?? editingSession?.originalSummary;
  const editHasConflict = Boolean(
    editingSession &&
      editCurrentMessage &&
      (editCurrentMessage.id !== editingSession.messageId ||
        (editOriginalSummary !== undefined && rawMessageText(editCurrentMessage) !== editOriginalSummary)),
  );
  const editCanSaveAsNewVersion = Boolean(
    editingSession &&
      editCurrentMessage &&
      !editCurrentMessage.isContextCheckpoint &&
      editTargetNode?.messages.some((msg) => msg.id === editingSession.messageId),
  );
  React.useEffect(() => {
    if (syncStatus !== "live" || !pendingConflictRefreshRef.current) return;
    if (pendingConflictRefreshRef.current !== editingSessionKey) {
      pendingConflictRefreshRef.current = null;
      return;
    }
    pendingConflictRefreshRef.current = null;
    if (!editHasConflict) {
      setCompareEdit(false);
      setEditSaveError(t("conversations.cli.edit_failed"));
    }
  }, [syncStatus, editingSessionKey, editHasConflict, t]);

  const activeConversation = conversations.find((item) => item.id === activeId);
  const chatSuggestions = detail?.chatSuggestions ?? EMPTY_SUGGESTIONS;

  React.useEffect(() => {
    const base = t(isDesktop ? "conversations.meta.desktop_title" : "conversations.meta.title");
    document.title = activeConversation?.title ? `${activeConversation.title} - ${base}` : base;
    return () => {
      document.title = base;
    };
  }, [activeConversation?.title, isDesktop, t]);
  const showSuggestions =
    Boolean(activeId) && !detailLoading && !detailError && chatSuggestions.length > 0;
  const displaySuggestions = showSuggestions ? chatSuggestions : EMPTY_SUGGESTIONS;

  const handleSelect = React.useCallback(
    (id: string, nodeId?: string, messageId?: string, query?: string, matchOffset?: number) => {
      useChatInputStore.setState({ jump: nodeId ? { id, nodeId, messageId, query, matchOffset } : null });
      setPreview(null);
      setActiveId(id);
      if (routeId !== id) {
        navigate(`/c/${id}`);
      }
    },
    [navigate, routeId, setActiveId],
  );

  React.useEffect(() => {
    setPendingStaleEdit(null);
    setPendingStaleDelete(null);
    setSummaryChoice(null);
    setMissingFile(null);
    setPendingCascadeCheckpoint(null);
    setPendingAttachedConfirm(null);
    setPendingAttachedChoice(null);
    setAttachedActionBusy(false);
    setDiscardDraft(null);
    setPreview(null);
    setCompressDialogFor(null);
    setReviewFor(null);
    setContextTargetState(null);
    setContextUsageFor(null);
    setContextRecordsFor(null);
    setClearConfirmOpen(false);
    setWorkspaceDrawerOpen(false);
    setShowOriginalContext(false);
    setExpandedCollapsedGroups(EMPTY_STRING_SET);
    setExpandedPartGroups(EMPTY_STRING_SET);
    setOriginalParts(EMPTY_STRING_SET);
    clearTranslating();
  }, [activeId, clearTranslating]);

  React.useEffect(() => {
    if (!jump || jump.id !== activeId || detail?.id !== jump.id) return;
    const node = detail.messages.find(item => item.id === jump.nodeId ||
      (jump.nodeId === jump.messageId && item.messages.some(version => version.id === jump.messageId)));
    const current = node?.messages[node.selectIndex] ?? node?.messages[0];
    if (jump.afterEpoch !== undefined && detail.replyEpoch === jump.afterEpoch && current?.id !== jump.messageId) return;
    useChatInputStore.setState({ jump: null });
    const hit = jump.messageId ? node?.messages.find(item => item.id === jump.messageId) : current;
    if (!hit || !current) {
      if (!node && detail.replyEpoch != null) {
        setPreview(jump);
        return;
      }
      toast.info(t("conversations.jump_target_missing"));
      return;
    }
    if (hit.id !== current.id) setPreview({ ...jump, nodeId: node!.id, messageId: hit.id });
    revealAndScrollToMessage(current.id, {
      query: hit === current ? jump.query : undefined,
      matchOffset: hit === current ? jump.matchOffset : undefined,
    });
  }, [activeId, detail, jump, revealAndScrollToMessage, t]);

  // A finished translation lands via node updates; release the pending flag.
  React.useEffect(() => {
    if (!detail || translatingIds.size === 0) return;
    for (const node of detail.messages) {
      for (const message of node.messages) {
        if (translatingIds.has(message.id) && message.translation?.trim()) {
          clearTranslating(message.id);
        }
      }
    }
  }, [detail, translatingIds, clearTranslating]);

  const location = useLocation();
  const assistantSwitch = React.useRef(0);
  React.useLayoutEffect(() => () => { assistantSwitch.current++; }, [location.key]);

  const handleAssistantChange = React.useCallback(
    async (assistantId: string) => {
      const attempt = ++assistantSwitch.current;
      await api.post<{ status: string }>("settings/assistant", { assistantId });
      if (attempt !== assistantSwitch.current) return;
      setActiveId(null);
      if (routeId) {
        navigate("/", { replace: true });
      }
      refreshList();
    },
    [navigate, refreshList, routeId, setActiveId],
  );

  const handleToolApproval = React.useCallback(
    async (
      toolCallId: string,
      approved: boolean,
      reason: string,
      answer?: string,
      options?: ToolApprovalTargetOptions,
    ) => {
      if (!activeId) return;
      if (compressRunning) {
        toast.info(t("conversations.compress.wait"));
        return;
      }
      try {
        await api.post<{ status: string }>(`conversations/${activeId}/tool-approval`, {
          toolCallId,
          approved,
          reason,
          ...(answer != null ? { answer } : {}),
          ...(options?.messageId ? { messageId: options.messageId } : {}),
          ...(options?.partIndex != null ? { partIndex: options.partIndex } : {}),
          ...(options?.expectedScriptSha256
            ? { expectedScriptSha256: options.expectedScriptSha256 }
            : {}),
        }, { retry: 0 });
        return true;
      } catch (error) {
        if (error instanceof ApiError && error.code === 409) {
          toast.info(
            error.errorCode === "SCRIPT_HASH_MISMATCH"
              ? t("conversations.approval_script_changed")
              : t("conversations.approval_already_handled"),
          );
          return;
        }
        toast.error(t("conversations.approval_failed"), { description: extractErrorMessage(error, "") });
      }
    },
    [activeId, compressRunning, t],
  );

  const continueHeld = React.useCallback(async (
    item: QueuedMessageDto | (Partial<AttachedSendDto> & { messageId: string }),
    confirmChanged: boolean,
    historyChoice?: HistoryChoice,
  ) => {
    if (!activeId || binding) throw new Error(t("input:workspace.wait_preview"));
    const attached = "messageId" in item;
    const path = attached ? `messages/${item.messageId}` : `queue/${item.id}`;
    const response = await api.post<MessageQueueDto | undefined>(`conversations/${activeId}/${path}/continue-send`, {
      ...(attached && { confirmChanged, operationId: uuidv4() }),
      ...(item.runId && { expectedRunId: item.runId }),
      expectedWorkspace,
      historyChoice,
    }, { retry: 0 });
    if (!attached) {
      const updatedRunId =
        response?.updatedRunId ??
        response?.messages?.find((entry) => entry.id === item.id)?.runId;
      if (typeof updatedRunId === "string" && updatedRunId.length > 0) {
        handleUpdatePendingQueueRunId(item.operationId ?? item.id, updatedRunId);
      }
    }
  }, [activeId, binding, expectedWorkspace, handleUpdatePendingQueueRunId, t]);

  const withdrawQueued = useQueueWithdrawal(activeId ?? "", mainKey, queue, syncing);
  const handleContinueQueuedSend = React.useCallback(async (item: QueuedMessageDto) => {
    if (item.holdReason === "HISTORY_CHOICE") {
      setContextTarget({ tab: "preview", reconnect: item });
      return;
    }
    try {
      await continueHeld(item, true);
    } catch (error) {
      if (error instanceof ApiError && error.errorCode === "HISTORY_CHOICE") {
        setContextTarget({ tab: "preview", reconnect: item });
      } else if (error instanceof ApiError && error.code === 409) {
        handleCliConflict();
        throw new Error(t("input:workspace.queue_changed"));
      } else throw error;
    }
  }, [continueHeld, handleCliConflict, setContextTarget, t]);

  const reviewedSend = typeof contextTarget?.reconnect === "object" ? contextTarget.reconnect : null;
  const historyItemChanged = contextTargetState?.owner !== mainKey || (reviewedSend && ("messageId" in reviewedSend
    ? attachedSend?.messageId !== reviewedSend.messageId || attachedSend.runId !== reviewedSend.runId
    : !queue?.messages.some(item => item.id === reviewedSend.id && item.runId === reviewedSend.runId && !item.isEditing)));
  const submitHistory = async (choice: HistoryChoice, destination: WorkspaceTarget) => {
    if (!mainKey || !expectedWorkspace || binding || !sameTarget(expectedWorkspace, destination)) {
      throw new Error(t("input:workspace.changed"));
    }
    if (reviewedSend) {
      if (historyItemChanged) throw new Error(t("input:workspace.item_changed"));
      await continueHeld(reviewedSend, true, choice);
      setContextTargetState(current => current?.target === contextTarget ? null : current);
      return;
    }
    if (waitingForHistory) {
      reviewHistory();
      return;
    }
    const current = useChatInputStore.getState().drafts[mainKey] ?? { text: "", parts: [] };
    const operation = current.history?.operation;
    useChatInputStore.setState(({ drafts }) => ({ drafts: { ...drafts, [mainKey]: {
      ...current, history: { target: destination, choice, operation },
    } } }));
    setContextTarget(null);
    if (operation && current.history?.review) await handleSubmit();
  };

  const handleContinueAttachedSend = React.useCallback(
    async (target: Partial<AttachedSendDto> & { messageId: string }, confirmChanged = false) => {
      if (!activeId) return;
      if (compressRunning) {
        toast.info(t("conversations.compress.wait"));
        return;
      }
      if (target.holdReason === "HISTORY_CHOICE" && attachedSend?.messageId === target.messageId) {
        setContextTarget({ tab: "preview", reconnect: attachedSend });
        return;
      }
      if (!confirmChanged && (target.targetChanged || target.holdReason === "WORKSPACE_CHANGED" || target.holdReason === "IMPORTED")) {
        setPendingAttachedConfirm({
          messageId: target.messageId,
          reason: target.targetChanged ? t("conversations.cli.attached_send_target_changed") : target.reason ?? null,
          workspace: target.workspace,
          runId: target.runId,
        });
        return;
      }
      setAttachedActionBusy(true);
      try {
        await continueHeld(target, confirmChanged);
        setPendingAttachedConfirm(null);
      } catch (error) {
        if (error instanceof ApiError && error.errorCode === "HISTORY_CHOICE" &&
            attachedSend?.messageId === target.messageId) {
          setPendingAttachedConfirm(null);
          setContextTarget({ tab: "preview", reconnect: attachedSend });
          return;
        }
        if (error instanceof ApiError && error.errorCode === "ATTACHED_SEND_CHANGED") {
          setPendingAttachedConfirm({
            messageId: target.messageId,
            runId: target.runId,
            workspace: target.workspace,
            reason: t("conversations.cli.attached_send_target_changed"),
          });
          return;
        }
        toast.error(error instanceof ApiError && error.code === 409
          ? t(error.errorCode === "WORKSPACE_CWD_CHANGED" ? "input:workspace.cwd_changed" : "input:workspace.queue_changed")
          : extractErrorMessage(error, t("conversations.cli.attached_send_stale")));
      } finally {
        setAttachedActionBusy(false);
      }
    },
    [activeId, compressRunning, attachedSend, setContextTarget, continueHeld, t],
  );

  const cancelAttached = React.useCallback(
    async (messageId: string, runId?: string | null) => {
      await api.post<{ status: string }>(
        `conversations/${activeId}/messages/${messageId}/cancel-send`,
        runId ? { expectedRunId: runId } : {},
        { retry: 0 },
      );
    }, [activeId],
  );
  const handleCancelAttachedSend = React.useCallback(
    async (messageId: string) => {
      if (!activeId) return;
      setAttachedActionBusy(true);
      try {
        if (attachedSend?.messageId !== messageId) throw new Error(t("input:workspace.item_changed"));
        await cancelAttached(messageId, attachedSend.runId);
        setPendingAttachedConfirm((current) => (current?.messageId === messageId ? null : current));
        setPendingAttachedChoice((current) =>
          current?.attached?.messageId === messageId ? null : current,
        );
      } catch (error) {
        toast.error(t(error instanceof ApiError && error.code === 409
          ? "input:workspace.queue_changed" : "input:workspace.cancel_unconfirmed"));
      } finally {
        setAttachedActionBusy(false);
      }
    },
    [activeId, attachedSend, cancelAttached, t],
  );

  const beginPendingRegeneratePin = React.useCallback(
    (
      messageId: string,
      operationId: string,
      options?: { allowUserReplacement?: boolean },
    ) => {
      const visitToken = pinVisitTokenRef.current;
      if (!activeId || visitToken === 0) return null;
      const turnUser = findTurnUserForRegenerate(selectedNodeMessages, messageId);
      if (!turnUser) return null;
      const seq = ++pinScrollSeqRef.current;
      setPinScrollRequest({
        seq,
        visitToken,
        pending: true,
        type: "regenerate",
        conversationId: activeId,
        operationId,
        userNodeId: turnUser.userNodeId,
        userMessageId: turnUser.userMessageId,
        isTailTurnAtInitiation: turnUser.isTailTurnAtInitiation,
        allowUserReplacement: options?.allowUserReplacement,
      });
      return { seq, visitToken };
    },
    [activeId, selectedNodeMessages],
  );

  const confirmPendingRegeneratePin = React.useCallback(
    (
      token: { seq: number; visitToken: number } | null,
      options?: { allowUserReplacement?: boolean; expectedReplyId?: string },
    ) => {
      if (!token || pinVisitTokenRef.current !== token.visitToken) return;
      setPinScrollRequest((current) => {
        if (
          !current ||
          current.type !== "regenerate" ||
          current.seq !== token.seq ||
          current.visitToken !== token.visitToken
        ) {
          return current;
        }
        return {
          ...current,
          pending: false,
          allowUserReplacement: options?.allowUserReplacement ?? current.allowUserReplacement,
          expectedReplyId: options?.expectedReplyId ?? current.expectedReplyId,
        };
      });
    },
    [],
  );

  const handleRegenerate = React.useCallback(
    async (messageId: string, expectedWorkspace?: WorkspaceTarget) => {
      if (!activeId) return;
      if (compressRunning) {
        toast.info(t("conversations.compress.wait"));
        return;
      }
      const operationId = uuidv4();
      const expected = detail?.replyEpoch != null
        ? { ...replyExpectations(detail), expectedFollowing: followingReply(detail, messageId) } : undefined;
      if (detail?.cliSession?.agentId === "builtin:agy") {
        const path = `conversations/${activeId}/regenerate`;
        const selected = detail.messages.map(node => node.messages[node.selectIndex]);
        const history = selected.filter((item, i) => !isAgyLocalCommand(item, selected[i + 1]));
        const index = history.findIndex(item => item.id === messageId);
        const unanswered = history[index]?.role === "USER" && index === history.length - 1;
        const request = { messageId, operationId, expectedWorkspace, ...expected, ...(unanswered && { unanswered }) };
        const start = index + (history[index]?.role === "USER" && history[index + 1]?.role === "ASSISTANT" &&
          !history[index + 1]?.isContextCheckpoint ? 2 : 1);
        const following = history.slice(start).map(item => item.id);
        let pinToken = beginPendingRegeneratePin(messageId, operationId);
        try {
          const outcome = await sendWithAttachments(replacementFiles =>
            api.post(path, { ...request, ...(!expected && { confirmedFollowing: [] }), replacementFiles }, { retry: 0 }), setMissingFile);
          if (outcome.sent) {
            confirmPendingRegeneratePin(pinToken, { allowUserReplacement: outcome.replaced });
          } else if (pinToken) {
            handleCancelPinToken(pinToken);
          }
        } catch (error) {
          if (pinToken) handleCancelPinToken(pinToken);
          if (!(error instanceof ApiError)) throw error;
          if (error.errorCode === "ATTACHED_SEND_CHANGED") {
            setPendingAttachedConfirm({
              messageId,
              reason: t("conversations.cli.attached_send_target_changed"),
            });
            return;
          }
          if (error.errorCode === "AGY_NO_QUESTION") {
            toast.info(t("conversations.cli.question_missing"));
            return;
          }
          const includeOnce = error.errorCode === "AGY_EXCLUDED" || error.errorCode === "AGY_EXCLUDED_FOLLOWING";
          const removesLater = error.errorCode === "AGY_FOLLOWING" || error.errorCode === "AGY_EXCLUDED_FOLLOWING";
          if ((!includeOnce && !removesLater) || (expected && removesLater)) throw error;
          const prompt = [
            includeOnce && t("conversations.cli.answer_once"),
            removesLater && t("conversations.cli.remove_following"),
          ].filter(Boolean).join("\n");
          if (window.confirm(prompt)) {
            pinToken = beginPendingRegeneratePin(messageId, operationId);
            try {
              const outcome = await sendWithAttachments(replacementFiles =>
                api.post(path, { ...request, includeOnce, ...(!expected && { confirmedFollowing: following }), replacementFiles }, { retry: 0 }), setMissingFile);
              if (outcome.sent) {
                confirmPendingRegeneratePin(pinToken, { allowUserReplacement: outcome.replaced });
              } else if (pinToken) {
                handleCancelPinToken(pinToken);
              }
            } catch (confirmError) {
              if (pinToken) handleCancelPinToken(pinToken);
              throw confirmError;
            }
          }
        }
        return;
      }
      const lastNode = detail?.messages?.at(-1);
      const lastSelected = lastNode?.messages[lastNode.selectIndex];
      const pinToken = beginPendingRegeneratePin(messageId, operationId);
      try {
        const response = await api.post<{ status: string; replyId?: string }>(`conversations/${activeId}/${pureText ? "cli/" : ""}regenerate`, {
          messageId,
          operationId,
          ...(expected && { ...expected }),
          ...(expectedWorkspace && { expectedWorkspace }),
          ...(lastSelected?.role === "USER" && lastSelected.id === messageId && { unanswered: true }),
          ...(!pureText && detail?.assistantId && scriptVisitFor(activeId, detail.assistantId)),
          ...(pureText && { pureTextWithoutTools: true }),
        });
        if (isDesktop) {
          if (response?.replyId) {
            confirmPendingRegeneratePin(pinToken, { expectedReplyId: response.replyId });
          } else if (pinToken) {
            handleCancelPinToken(pinToken);
          }
        } else if (response?.status === "accepted") {
          confirmPendingRegeneratePin(pinToken);
        } else if (pinToken) {
          handleCancelPinToken(pinToken);
        }
      } catch (error) {
        if (pinToken) handleCancelPinToken(pinToken);
        throw error;
      }
    },
    [
      activeId,
      beginPendingRegeneratePin,
      compressRunning,
      confirmPendingRegeneratePin,
      detail,
      handleCancelPinToken,
      isDesktop,
      pureText,
      t,
    ],
  );

  const handleMessageRegenerate = React.useCallback(
    async (messageId: string) => {
      if (!activeId) return;
      if (binding) {
        toast.info(t("input:workspace.wait_preview"));
        return;
      }
      if (compressRunning) {
        toast.info(t("conversations.compress.wait"));
        return;
      }
      if (attachedSend && attachedSend.messageId === messageId) {
        await handleContinueAttachedSend(attachedSend);
        return;
      }
      try {
        await handleRegenerate(messageId, expectedWorkspace);
      } catch (error) {
        if (error instanceof ApiError && error.errorCode === "ATTACHED_SEND_CHANGED") {
          setPendingAttachedConfirm({
            messageId,
            reason: t("conversations.cli.attached_send_target_changed"),
          });
          return;
        }
        toast.error(error instanceof ApiError && error.code === 409
          ? t("message:chat_message.branch_changed") : extractErrorMessage(error, t("conversations.cli.regenerate_failed")));
      }
    },
    [activeId, attachedSend, binding, compressRunning, expectedWorkspace, handleContinueAttachedSend, handleRegenerate, t],
  );

  const handleRerollDice = React.useCallback(
    async (messageId: string) => {
      if (!activeId) return;
      if (compressRunning) {
        toast.info(t("conversations.compress.wait"));
        return;
      }
      const operationId = uuidv4();
      const pinToken = beginPendingRegeneratePin(messageId, operationId, { allowUserReplacement: true });
      try {
        const path = `conversations/${activeId}/messages/${messageId}/reroll-dice`;
        const params = new URLSearchParams();
        params.set("operationId", operationId);
        if (detail?.replyEpoch != null) {
          params.set("expectedReplyEpoch", String(detail.replyEpoch));
          if (detail.pathStamp) params.set("expectedPathStamp", detail.pathStamp);
          const following = followingReply(detail, messageId);
          for (const id of following.length ? following : [""]) params.append("expectedFollowing", id);
        }
        if (detail?.cliSession?.agentId === "builtin:agy") {
          const outcome = await sendWithAttachments(files => {
            const query = new URLSearchParams(params);
            for (const [index, id] of Object.entries(files)) query.append("file", `${index}:${id}`);
            return api.post(`${path}?${query}`, undefined, { retry: 0 });
          }, setMissingFile);
          if (outcome.sent) {
            confirmPendingRegeneratePin(pinToken, { allowUserReplacement: true });
          } else if (pinToken) {
            handleCancelPinToken(pinToken);
          }
        } else {
          const response = await api.post<{ status: string }>(`${path}?${params}`);
          if (response?.status === "accepted") {
            confirmPendingRegeneratePin(pinToken, { allowUserReplacement: true });
          } else if (pinToken) {
            handleCancelPinToken(pinToken);
          }
        }
      } catch (error) {
        if (pinToken) handleCancelPinToken(pinToken);
        toast.error(extractErrorMessage(error, t("conversations.dice_reroll_failed")));
      }
    },
    [
      activeId,
      beginPendingRegeneratePin,
      compressRunning,
      confirmPendingRegeneratePin,
      detail,
      handleCancelPinToken,
      t,
    ],
  );

  const handleSelectBranch = React.useCallback(
    async (nodeId: string, selectIndex: number, expected?: { expectedCurrentId: string; expectedTargetId: string },
      destination?: { locate: HistoryRef; location: MessageLocation }) => {
      if (!activeId) return;
      if (historyEditor) {
        toast.info(t("conversations.cli.edit_finish_first"));
        return;
      }
      let revoke;
      if (!destination && expected && detail?.id === activeId && detail.cliSession?.agentId === "builtin:agy") {
        const affected = affectedCheckpointsForMessage(detail.messages, expected.expectedCurrentId, true, expected.expectedTargetId);
        if (affected.length > 0) {
          const ids = affected.map(item => item.messages[item.selectIndex].id);
          const remove = await new Promise<boolean | null>(choose => setSummaryChoice({ count: ids.length, choose }));
          setSummaryChoice(null);
          if (remove === null) return;
          revoke = { revokeAffectedCheckpoints: remove, expectedAffectedCheckpoints: ids };
        }
      }
      const path = `conversations/${activeId}/nodes/${nodeId}/select`;
      const request = {
        selectIndex, ...expected,
        ...(detail?.replyEpoch != null && replyExpectations(destination?.location ?? detail)),
        ...(destination && { locate: destination.locate }),
      };
      try {
        await api.post<{ status: string }>(path, { ...request, ...revoke }, expected ? { retry: 0 } : undefined);
      } catch (error) {
        if (!expected || revoke || !(error instanceof ApiError) || error.errorCode !== "AGY_NATIVE_SUMMARY") throw error;
        if (!window.confirm(t("conversations.cli.edit_revoke"))) return;
        await api.post(path, {
          ...request, revokeAffectedCheckpoints: true, expectedAffectedCheckpoints: [],
        }, { retry: 0 });
      }
      return true;
    },
    [activeId, detail, historyEditor, t],
  );

  const handleTimelineSelectBranch = React.useCallback(
    async (nodeId: string, selectIndex: number, expected?: { expectedCurrentId: string; expectedTargetId: string }) => {
      if (editSaving || savingHistory.current.size > 0) {
        toast.info(t("conversations.cli.edit_finish_first"));
        return;
      }
      const target = expected?.expectedTargetId ?? null;
      if (activeId && target) localSelectionRef.current = { chatId: activeId, target };
      try {
        await handleSelectBranch(nodeId, selectIndex, expected);
      } catch (error) {
        if (target && localSelectionRef.current?.chatId === activeId && localSelectionRef.current?.target === target) {
          localSelectionRef.current = null;
        }
        throw error;
      }
    },
    [activeId, editSaving, handleSelectBranch, t],
  );

  const switchToPreview = async () => {
    if (!detail || !preview || !previewNode || !previewMessage || locating) return;
    const { node, index } = divergence ?? { node: previewNode, index: previewNode.messages.indexOf(previewMessage) };
    const locate = { nodeId: previewNode.id, messageId: previewMessage.id };
    const visit = assistantSwitch.current;
    setLocating(true);
    try {
      const accepted = await handleSelectBranch(node.id, index, {
        expectedCurrentId: node.messages[node.selectIndex].id, expectedTargetId: node.messages[index].id,
      }, targetLocation && { locate, location: targetLocation });
      if (!accepted || visit !== assistantSwitch.current) return;
      setPreview(null);
      useChatInputStore.setState({ jump: { ...preview, ...locate, afterEpoch: detail.replyEpoch } });
    } catch {
      toast.error(t("message:chat_message.branch_changed"));
      if (targetLocation) void hiddenPreview.refetch();
    } finally {
      setLocating(false);
    }
  };

  const deleteBlocked = Boolean(detail?.isGenerating);
  const deletableNodes = deleteBlocked ? undefined : detail?.messages;
  const [undos, setUndos] = usePanelDraft<MessageUndo[]>("message-undo/" + activeId, { persist: true });
  const undoSession = panelSession();
  const showDeleteUndo = React.useCallback((conversationId: string, token: string, edited = false) => {
    setPanelDraft<MessageUndo[]>("message-undo/" + conversationId,
      previous => [...(previous ?? []), { token, edited, expires: Date.now() + 30_000 }],
      { persist: true, expectedSession: undoSession });
  }, [undoSession]);
  React.useEffect(() => {
    if (!activeId || !undos?.length) return;
    const session = panelSession();
    for (const { token, edited, expires } of undos) {
      const remove = () => setUndos(previous => {
        const remaining = previous?.filter(item => item.token !== token && item.expires > Date.now());
        return remaining?.length ? remaining : undefined;
      });
      if (expires <= Date.now()) {
        remove();
        continue;
      }
      toast(t(edited ? "conversations.cli.edit_saved" : "conversations.cli.removed"), {
        id: token, duration: expires - Date.now(), onDismiss: remove, onAutoClose: remove,
        action: {
          label: t(edited ? "conversations.cli.undo_edit" : "message:configuration.restore_message"),
          onClick: () => {
            if (session !== panelSession()) return;
            void api.post(`conversations/${activeId}/messages/restore/${token}`, {}, { retry: 0 })
              .then(() => {
                remove();
                return queryClient.invalidateQueries({ queryKey: ["configuration-results", activeId] });
              })
              .catch(error => toast.error(extractErrorMessage(error, t("message:configuration.restore_failed"))));
          },
        },
      });
    }
  }, [activeId, undos, setUndos, queryClient, t]);
  const handleDeleteMessage = React.useCallback(
    async (messageId: string, impact?: MessageDeletionImpact) => {
      if (!activeId) return;
      // Deleting while a generation is in flight corrupts the turn (same guard
      // as the app, ChatPage onDelete).
      if (deleteBlocked) {
        toast.error(t("conversations.delete_blocked_generating"));
        return;
      }
      const nodes = deletableNodes ?? [];
      const targetNode = nodes.find((node) => node.messages.some((msg) => msg.id === messageId));
      const targetMsg = targetNode?.messages.find((msg) => msg.id === messageId);
      if (impact && targetNode?.messages[targetNode.selectIndex]?.id !== messageId) {
        toast.error(t("message:chat_message.delete_changed"));
        return;
      }
      const isAgy = detail?.cliSession?.agentId === "builtin:agy";
      const intent = targetNode
        ? `?intent=${targetNode.messages.length === 1 ? "message" : "version"}&selected=${targetNode.messages[targetNode.selectIndex].id}` +
          (detail?.replyEpoch != null ? "&" + new URLSearchParams({
            expectedReplyEpoch: String(detail.replyEpoch), ...(detail.pathStamp && { expectedPathStamp: detail.pathStamp }),
          }) : "") + (impact ? "&expectedDeletionImpact=" + encodeURIComponent(impact.stamp) : "")
        : "";
      if (targetMsg?.isContextCheckpoint) {
        const info = laterCheckpointsForCheckpointMessage(nodes, messageId);
        if (info && info.laterCount > 0) {
          setPendingCascadeCheckpoint({ nodeId: info.nodeId, laterCount: info.laterCount });
          return;
        }
      } else if (!impact) {
        // A confirmed exclusive suffix already includes all later checkpoints on the selected path.
        const affected = affectedCheckpointsForMessage(nodes, messageId, isAgy,
          targetNode?.messages.filter(item => item.id !== messageId)[Math.min(targetNode.selectIndex, targetNode.messages.length - 2)]?.id);
        if (affected.length > 0) {
          setPendingStaleDelete({
            conversationId: activeId,
            messageId,
            intent: intent + (isAgy && intent ? "&checkpoints=" + affected.map(item => item.messages[item.selectIndex].id).join(",") : ""),
            affectedCount: affected.length,
          });
          return;
        }
      }
      try {
        const result = await api.delete<{ status: string; undo?: string }>(`conversations/${activeId}/messages/${messageId}${intent}`, { retry: 0 });
        if (result?.undo) showDeleteUndo(activeId, result.undo);
      } catch (error) {
        toast.error(t(error instanceof ApiError && error.errorCode === "HISTORY_EDIT_CHANGED"
          ? "message:chat_message.delete_changed" : "conversations.cli.delete_failed"));
      }
    },
    [activeId, deleteBlocked, deletableNodes, detail, showDeleteUndo, t],
  );

  const deleteBehindCheckpoint = async (revoke: boolean) => {
    const pending = pendingStaleDelete;
    if (!pending || pending.conversationId !== activeId) return;
    const revokeQuery = revoke ? (pending.intent ? "&" : "?") + "revokeAffectedCheckpoints=true" : "";
    setStaleActionBusy(true);
    try {
      const result = await api.delete<{ undo?: string }>(
        `conversations/${pending.conversationId}/messages/${pending.messageId}${pending.intent}${revokeQuery}`, { retry: 0 },
      );
      if (result?.undo) showDeleteUndo(pending.conversationId, result.undo);
      setPendingStaleDelete(current => current === pending ? null : current);
    } catch (error) {
      if (error instanceof ApiError && error.errorCode === "HISTORY_EDIT_CHANGED") {
        setPendingStaleDelete(current => current === pending ? null : current);
        toast.error(t("message:chat_message.delete_changed"));
      } else {
        toast.error(extractErrorMessage(error, t("conversations.cli.delete_failed")));
      }
    } finally {
      setStaleActionBusy(false);
    }
  };

  const handleToggleFavorite = React.useCallback(
    async (nodeId: string) => {
      if (!activeId) return;
      try {
        // The SSE node is authoritative, even if this acknowledgement arrives later.
        await api.post(`conversations/${activeId}/nodes/${nodeId}/favorite`);
      } catch (favoriteError) {
        toast.error(
          favoriteError instanceof Error
            ? favoriteError.message
            : t("conversations.favorite_failed"),
        );
      }
    },
    [activeId, t],
  );

  const handleTranslateMessage = React.useCallback(
    async (messageId: string, language: string) => {
      if (!activeId) return;
      markTranslating(messageId);
      try {
        await api.post(`conversations/${activeId}/messages/${messageId}/translate`, {
          language,
        });
      } catch (translateError) {
        clearTranslating(messageId);
        toast.error(
          translateError instanceof Error
            ? translateError.message
            : t("conversations.translate_failed"),
        );
      }
    },
    [activeId, clearTranslating, markTranslating, t],
  );

  const handleClearTranslation = React.useCallback(
    async (messageId: string) => {
      if (!activeId) return;
      clearTranslating(messageId);
      try {
        await api.delete(`conversations/${activeId}/messages/${messageId}/translation`);
      } catch (clearError) {
        toast.error(
          clearError instanceof Error ? clearError.message : t("conversations.translate_failed"),
        );
        return;
      }
    },
    [activeId, clearTranslating, t],
  );

  const { fork: handleForkMessage, notice: forkNotice } = useConversationFork(detail, handleSelect, refreshList);

  const handleStartEdit = React.useCallback(
    async (message: MessageDto) => {
      if (!activeId || (message.role !== "USER" && message.role !== "ASSISTANT")) return;

      if (detail?.cliSession?.agentId === "builtin:agy") {
        if (retained) {
          toast.info(t("conversations.cli.edit_finish_first"));
          return;
        }
        const node = detail.messages.find(item => item.messages[item.selectIndex]?.id === message.id);
        const text = message.isContextCheckpoint ? message.parts.map(p => p.type === "text" ? p.text : "").join("\n") || null
          : agyEditableBody(message);
        if (detail.id !== activeId || !node || text === null) {
          toast.error(t("conversations.cli.edit_unavailable"));
          return;
        }
        const key = "edit-" + uuidv4();
        const store = useChatInputStore.getState();
        if (message.isContextCheckpoint) {
          store.setText(key, text);
          setEditingSession({
            key,
            conversationId: activeId,
            messageId: message.id,
            history: {
              nodeId: node.id,
              assistantId: detail.assistantId,
              generation: detail.generation ?? 0,
              sessionId: null,
              fragmentKeys: [key],
              originalSummary: text,
            },
            sourceParts: [{ type: "text", text }],
            textPartIndex: 0,
          });
          return;
        }
        const boundary = message.role === "ASSISTANT" ? editableBoundary(message.parts) : 0;
        const textSlots = message.editableTextSlots;
        const textParts = (textSlots ? textSlots.map(index => message.parts[index]) : message.parts.slice(boundary)).filter(
          (part): part is Extract<UIMessagePart, { type: "text" }> => part.type === "text",
        );
        if (textSlots && message.role === "USER") store.addParts(key, toEditAttachments(message.parts));
        const fragments = textParts.length > 0 ? textParts : [{ type: "text" as const, text: "" }];
        const fragmentKeys = fragments.map((part, index) => {
          const id = index ? `${key}-${index}` : key;
          store.setText(id, part.text);
          return id;
        });
        const session: EditingSession = {
          key,
          conversationId: activeId,
          messageId: message.id,
          history: {
            nodeId: node.id,
            assistantId: detail.assistantId,
            generation: detail.generation ?? 0,
            sessionId: null,
            fragmentKeys,
            textSlots: textSlots ?? undefined,
          },
          sourceParts: message.parts,
          textPartIndex: 0,
        };
        setEditingSession(session);
        return;
      }
      if (retained?.paused) {
        toast.info(t("conversations.cli.edit_finish_first"));
        return;
      }
      const draft = toEditDraft(message);
      if (!draft) return;

      const key = "edit-" + uuidv4();
      const store = useChatInputStore.getState();
      store.setText(key, draft.text);
      store.addParts(key, draft.attachments);
      setEditingSession({
        key,
        conversationId: activeId,
        messageId: message.id,
        ...(message.isContextCheckpoint
          ? { originalSummary: message.parts.map(p => p.type === "text" ? p.text : "").join("\n") }
          : {}),
        sourceParts: draft.sourceParts,
        textPartIndex: draft.textPartIndex,
      });
    },
    [activeId, detail, retained, setEditingSession, t],
  );
  const handoffs = useDraftHandoffs({
    detail: detail?.id === activeId ? detail : undefined,
    mainKey, session: editingSession, held: !!retained, ready: draftsReady,
    isOriginal: isOriginalAttachment, startEdit: handleStartEdit,
  });

  const handleCancelEdit = React.useCallback(() => {
    if (editSaving) return;
    if (historyEditor) {
      if (savingHistory.current.has(historyEditor.key)) return;
      closeHistoryEditor(historyEditor);
    } else setEditingSession(null);
    setPendingStaleEdit(null);
    setCompareEdit(false);
    setEditSaveError(null);
  }, [closeHistoryEditor, editSaving, historyEditor, setEditingSession]);

  const commitEditedMessage = React.useCallback(
    async (
      messageId: string,
      strippedParts: ReturnType<typeof stripEditDraftMetadata>,
      revokeAffectedCheckpoints = false,
      expectedAffectedCheckpoints?: string[],
      expectedCurrentId?: string,
    ) => {
      if (!activeId || !editingSession || editingSession.conversationId !== activeId ||
          editingSession.messageId !== messageId) throw new Error(t("conversations.cli.picker_changed"));
      const followSavedBranch = (receipt?: { branch?: string; replyPathKey?: string }) => {
        const source = editingSession.replyPathKey ?? editingSession.branch;
        const next = receipt?.replyPathKey ?? receipt?.branch;
        if (!detail || next === undefined || source === undefined || next === source) return;
        useChatInputStore.getState().moveDraft(conversationDraftKey(detail, source),
          conversationDraftKey(detail, next), editingSession);
      };
      const target = editingSession.history;
      if (target) {
        const node = detail?.messages.find(item => item.id === target.nodeId);
        const current = node?.messages[node.selectIndex];
        const origin = node?.messages.find(item => item.id === messageId);
        if (detail?.id !== activeId || detail.assistantId !== target.assistantId ||
            (detail.generation ?? 0) !== target.generation || !detail.cliSession ||
          !origin || !current || (!origin.isContextCheckpoint && agyEditableBody(origin) === null)) {
          throw new Error(t("conversations.cli.picker_changed"));
        }
        const expectedCurrent = expectedCurrentId ?? messageId;
        const summaryChanged = target.originalSummary !== undefined &&
          current.parts.map(p => p.type === "text" ? p.text : "").join("\n") !== target.originalSummary;
        if (current.id !== expectedCurrent || summaryChanged) {
          throw Object.assign(new Error(t("conversations.cli.agy_edit_conflict")), {
            code: 409,
            errorCode: "HISTORY_EDIT_CHANGED",
          });
        }
        if (target.originalSummary !== undefined) {
          if (strippedParts.length !== 1 || strippedParts[0].type !== "text" || !strippedParts[0].text.trim()) {
            throw new Error(t("conversations.cli.edit_text_only"));
          }
        } else if (!target.textSlots) {
          const hasContent = strippedParts.some(part =>
            part.type === "text" ? part.text.trim().length > 0 : isAttachmentPart(part),
          );
          if (!hasContent) {
            throw new Error(t("conversations.cli.edit_failed"));
          }
        }
        const boundary = origin.role === "ASSISTANT" ? editableBoundary(origin.parts) : 0;
        let payloadParts = strippedParts.map((part, index) =>
          part.type === "text" && index >= boundary ? { type: "text" as const, text: part.text } : part,
        );
        const key = editingSession.key;
        if (savingHistory.current.has(key)) return;
        const keys = target.fragmentKeys ?? [key];
        const submitted = keys.map(id => useChatInputStore.getState().drafts[id]);
        let textSlots: number[] | undefined;
        let removedAttachmentSlots: number[] | undefined;
        if (target.textSlots) {
          if (origin.role === "USER") {
            const retained = new Set(submitted[0].parts.map(getDraftSourceIndex));
            removedAttachmentSlots = editingSession.sourceParts.flatMap((part, index) =>
              isAttachmentPart(part) && !retained.has(index) ? [index] : []);
          }
          if (target.textSlots.length) {
            const changed: number[] = [];
            payloadParts = strippedParts.filter((part, index) => {
              const slot = target.textSlots![index];
              const original = editingSession.sourceParts[slot];
              if (part.type !== "text" || original.type !== "text" || part.text === original.text) return false;
              changed.push(slot);
              return true;
            });
            textSlots = changed;
          } else if (!submitted[0].text.trim()) {
            payloadParts = [];
          }
          if (!payloadParts.length && !removedAttachmentSlots?.length) {
            closeHistoryEditor(editingSession);
            return;
          }
        }
        protectSubmittedUploads(payloadParts);
        savingHistory.current.add(key);
        let undo: string | undefined;
        try {
          const receipt = await api.post<{ status: string; branch?: string; replyPathKey?: string; undo?: string }>(
            `conversations/${activeId}/messages/${messageId}/edit`,
            {
              ...(editingSession.branch !== undefined && { expectedBranch: editingSession.branch }),
              parts: payloadParts,
              ...(textSlots?.length && { textSlots }),
              ...(removedAttachmentSlots?.length && { removedAttachmentSlots }),
              ...(detail.replyEpoch != null && replyExpectations(detail)),
              revokeAffectedCheckpoints,
              expectedNodeId: target.nodeId,
              ...(expectedCurrentId ? { expectedCurrentId } : {}),
              ...(target.originalSummary !== undefined ? { expectedSummary: target.originalSummary } : {}),
              ...(expectedAffectedCheckpoints ? { expectedAffectedCheckpoints } : {}),
            },
            { retry: 0 },
          );
          followSavedBranch(receipt);
          undo = receipt?.undo;
        } catch (error) {
          const apiErr = error as { code?: number; errorCode?: string };
          if (!revokeAffectedCheckpoints && apiErr?.errorCode === "AGY_NATIVE_SUMMARY") {
            setPendingStaleEdit({
              messageId,
              parts: strippedParts,
              affectedCount: 1,
              affectedIds: [],
              expectedCurrentId,
            });
            return;
          }
          if (apiErr?.errorCode === "HISTORY_EDIT_CHANGED" || apiErr?.code === 409) {
            throw Object.assign(new Error(t("conversations.cli.agy_edit_conflict")), {
              code: 409,
              errorCode: "HISTORY_EDIT_CHANGED",
            });
          }
          if (apiErr?.errorCode === "STORAGE_FULL" || apiErr?.code === 507) {
            throw Object.assign(new Error(t("conversations.cli.agy_edit_full")), {
              code: 507,
              errorCode: "STORAGE_FULL",
            });
          }
          if (apiErr?.errorCode === "HISTORY_SAVE_FAILED") {
            throw Object.assign(new Error(t("conversations.cli.agy_edit_save_failed")), {
              code: apiErr.code ?? 500,
              errorCode: "HISTORY_SAVE_FAILED",
            });
          }
          throw new Error(t("conversations.cli.edit_failed"));
        } finally {
          savingHistory.current.delete(key);
        }
        if (keys.every((id, index) => useChatInputStore.getState().drafts[id] === submitted[index])) {
          closeHistoryEditor(editingSession);
        }
        return undo;
      }
      if ((editingSession.branch !== undefined || editingSession.originalSummary !== undefined) && detail?.messages) {
        const node = detail.messages.find(item => item.messages.some(m => m.id === messageId));
        const current = node ? (node.messages[node.selectIndex] ?? node.messages[0]) : undefined;
        const summaryChanged = editingSession.originalSummary !== undefined && current !== undefined &&
          current.parts.map(p => p.type === "text" ? p.text : "").join("\n") !== editingSession.originalSummary;
        if (current && (current.id !== (expectedCurrentId ?? messageId) || summaryChanged)) {
          throw Object.assign(new Error(t("conversations.cli.agy_edit_conflict")), {
            code: 409,
            errorCode: "HISTORY_EDIT_CHANGED",
          });
        }
      }
      protectSubmittedUploads(strippedParts);
      let receipt: { status: string; branch?: string; replyPathKey?: string } | undefined;
      try {
        receipt = await api.post<{ status: string; branch?: string; replyPathKey?: string }>(
          `conversations/${activeId}/messages/${messageId}/edit`,
          {
            parts: strippedParts,
            ...(detail?.replyEpoch != null && replyExpectations(detail)),
            revokeAffectedCheckpoints,
            ...(editingSession.branch !== undefined && { expectedBranch: editingSession.branch }),
            ...(expectedCurrentId ? { expectedCurrentId } : {}),
            ...(editingSession.originalSummary !== undefined ? { expectedSummary: editingSession.originalSummary } : {}),
          },
        );
      } catch (error) {
        const apiErr = error as { code?: number; errorCode?: string };
        if (apiErr?.errorCode === "HISTORY_EDIT_CHANGED" || apiErr?.code === 409) {
          throw Object.assign(new Error(t("conversations.cli.agy_edit_conflict")), {
            code: 409,
            errorCode: "HISTORY_EDIT_CHANGED",
          });
        }
        if (apiErr?.errorCode === "STORAGE_FULL" || apiErr?.code === 507) {
          throw Object.assign(new Error(t("conversations.cli.agy_edit_full")), {
            code: 507,
            errorCode: "STORAGE_FULL",
          });
        }
        if (apiErr?.errorCode === "HISTORY_SAVE_FAILED") {
          throw Object.assign(new Error(t("conversations.cli.agy_edit_save_failed")), {
            code: apiErr.code ?? 500,
            errorCode: "HISTORY_SAVE_FAILED",
          });
        }
        throw error;
      }
      followSavedBranch(receipt);
      setEditingSession(current => current === editingSession ? null : current);
    },
    [activeId, closeHistoryEditor, detail, editingSession, setEditingSession, t],
  );

  const executeEditCommit = React.useCallback(
    async (
      messageId: string,
      strippedParts: ReturnType<typeof stripEditDraftMetadata>,
      revokeAffectedCheckpoints = false,
      expectedAffectedCheckpoints?: string[],
      expectedCurrentId?: string,
    ) => {
      if (!editingSession) return;
      setEditSaveError(null);
      setEditSaving(true);
      try {
        const undo = await commitEditedMessage(
          messageId,
          strippedParts,
          revokeAffectedCheckpoints,
          expectedAffectedCheckpoints,
          expectedCurrentId,
        );
        if (undo) showDeleteUndo(editingSession.conversationId, undo, true);
        setCompareEdit(false);
      } catch (error) {
        const apiErr = error as { code?: number; errorCode?: string };
        if (apiErr?.errorCode === "HISTORY_EDIT_CHANGED" || apiErr?.code === 409) {
          const latestDetail = stream.getSnapshot().detail;
          const latestNode = editingSession.history
            ? latestDetail?.messages.find(item => item.id === editingSession.history!.nodeId)
            : latestDetail?.messages.find(item => item.messages.some(msg => msg.id === messageId));
          const latestCurrent = latestNode ? (latestNode.messages[latestNode.selectIndex] ?? latestNode.messages[0]) : undefined;
          const expected = expectedCurrentId ?? messageId;
          const summaryChanged =
            editOriginalSummary !== undefined &&
            latestCurrent !== undefined &&
            rawMessageText(latestCurrent) !== editOriginalSummary;
          if (!latestCurrent || (latestCurrent.id === expected && !summaryChanged)) {
            pendingConflictRefreshRef.current = editingSession.key;
            stream.reconnect();
          }
          setCompareEdit(true);
          return;
        }
        setCompareEdit(false);
        if (apiErr?.errorCode === "STORAGE_FULL" || apiErr?.code === 507) {
          setEditSaveError(t("conversations.cli.agy_edit_full"));
          return;
        }
        if (apiErr?.errorCode === "HISTORY_SAVE_FAILED") {
          setEditSaveError(t("conversations.cli.agy_edit_save_failed"));
          return;
        }
        setEditSaveError(error instanceof Error ? error.message : t("conversations.cli.edit_failed"));
      } finally {
        setEditSaving(false);
      }
    },
    [commitEditedMessage, editOriginalSummary, editingSession, showDeleteUndo, stream, t],
  );

  const submitEdit = React.useCallback(
    async (expectedCurrentId?: string) => {
      if (!editingSession || !activeId) return;

      const keys = editingSession.history?.fragmentKeys;
      let nextParts: UIMessagePart[];
      if (keys) {
        const drafts = useChatInputStore.getState().drafts;
        const fragmentTexts = keys.map(id => drafts[id]?.text ?? "");
        const draftAttachments = drafts[editingSession.key]?.parts ?? [];
        nextParts = buildHistoryEditedParts(editingSession, fragmentTexts, draftAttachments);
      } else {
        const draftParts = getCurrentSubmitParts();
        if (draftParts.length === 0) return;
        nextParts = buildEditedParts(editingSession, draftParts);
      }
      if (nextParts.every(part => part.type === "text" && part.text.trim().length === 0) &&
          !useChatInputStore.getState().drafts[editingSession.key]?.parts.length) return;

      const expected = expectedCurrentId ?? editingSession.messageId;
      if (
        editCurrentMessage &&
        (editCurrentMessage.id !== expected ||
          (editOriginalSummary !== undefined && rawMessageText(editCurrentMessage) !== editOriginalSummary))
      ) {
        setCompareEdit(true);
        return;
      }

      const stripped = stripEditDraftMetadata(nextParts);
      const affected = affectedCheckpointsForMessage(
        detail?.messages ?? [],
        expectedCurrentId ?? editingSession.messageId,
        Boolean(editingSession.history),
      );
      if (affected.length > 0) {
        setCompareEdit(false);
        setPendingStaleEdit({
          messageId: editingSession.messageId,
          parts: stripped,
          affectedCount: affected.length,
          affectedIds: affected.map(item => item.messages[item.selectIndex].id),
          expectedCurrentId,
        });
        return;
      }

      await executeEditCommit(editingSession.messageId, stripped, false, undefined, expectedCurrentId);
    },
    [activeId, detail?.messages, editCurrentMessage, editOriginalSummary, editingSession, executeEditCommit, getCurrentSubmitParts],
  );

  const handleSend = React.useCallback(async () => {
    if (!editingSession) {
      await handleSubmit();
      return;
    }

    await submitEdit();
  }, [editingSession, handleSubmit, submitEdit]);

  const handleSendNoAnswer = React.useCallback(async () => {
    if (editingSession) return;
    try {
      await handleSubmit(false);
    } catch (error) {
      if (error instanceof ApiError && error.errorCode === "AGY_REVISION_NEEDS_REPLY") {
        throw new Error(t("conversations.cli.needs_reply"));
      }
      throw error;
    }
  }, [editingSession, handleSubmit, t]);

  const handleTogglePinConversation = React.useCallback(
    async (conversationId: string) => {
      await api.post<{ status: string }>(`conversations/${conversationId}/pin`);
      refreshList();
    },
    [refreshList],
  );

  const handleRegenerateConversationTitle = React.useCallback(
    async (conversationId: string) => {
      await api.post<{ status: string }>(`conversations/${conversationId}/regenerate-title`);
      refreshList();
    },
    [refreshList],
  );

  const handleMoveConversation = React.useCallback(
    async (conversationId: string, assistantId: string) => {
      await api.post<{ status: string }>(`conversations/${conversationId}/move`, { assistantId });
      if (conversationId === activeId) {
        setActiveId(null);
        if (routeId === conversationId) {
          navigate("/", { replace: true });
        }
      }
      refreshList();
    },
    [activeId, navigate, refreshList, routeId, setActiveId],
  );

  const handleUpdateConversationTitle = React.useCallback(
    async (conversationId: string, title: string) => {
      await api.post<{ status: string }>(`conversations/${conversationId}/title`, { title });
      refreshList();
    },
    [refreshList],
  );

  const handleDeleteConversation = React.useCallback(
    async (conversationId: string) => {
      const selected = conversations.find((item) => item.id === conversationId);
      const versions = work.allowed
        ? await api.get<WorkVersion[]>(`work/documents?conversationId=${conversationId}`, { cache: "no-store" })
        : [];
      const discard = versions.some(version => version.conversationId === conversationId)
        && window.confirm(t("work.discardDocuments"));
      const generation = selected?.generation;
      const revision = selected?.revision;
      if (discard && (generation == null || revision == null)) {
        refreshList();
        toast.error(t("work.conflict"));
        return;
      }
      try {
        const deleted = await api.delete<{ generation: string }>(`conversations/${conversationId}`, {
          searchParams: discard
            ? { includeRestore: true, deleteDocuments: true, generation, revision }
            : { includeRestore: true },
          retry: 0,
        });
        toast.success(t("common:conversation_sidebar.delete_success"), {
          action: {
            label: t("message:configuration.restore_chat"),
            onClick: () => { void api.post(`conversations/${conversationId}/restore`, deleted, { retry: 0 })
              .then(() => refreshList())
              .catch((error) => toast.error(extractErrorMessage(error, t("message:configuration.restore_failed")))); },
          },
        });
      } catch (error) {
        if (!(error instanceof ApiError && error.code === 409)) throw error;
        refreshList();
        toast.error(t("work.conflict"));
        return;
      }
      if (conversationId === activeId) {
        setActiveId(null);
        if (routeId === conversationId) {
          navigate("/", { replace: true });
        }
      }
      refreshList();
    },
    [activeId, conversations, navigate, refreshList, routeId, setActiveId, t, work.allowed],
  );

  const handleSelectFolder = React.useCallback(
    (folderId: string | null) => {
      setSelectedFolderId(folderId);
    },
    [setSelectedFolderId],
  );

  const handleCreateFolder = React.useCallback(
    async (name: string) => {
      await createFolder(name);
    },
    [createFolder],
  );

  const handleRenameFolder = React.useCallback(
    async (id: string, name: string) => {
      await renameFolder(id, name);
    },
    [renameFolder],
  );

  const handleDeleteFolder = React.useCallback(
    async (id: string) => {
      await deleteFolder(id);
      refreshList();
    },
    [deleteFolder, refreshList],
  );

  const handleMoveConversationToFolder = React.useCallback(
    async (conversationId: string, folderId: string | null) => {
      await moveConversationToFolder(conversationId, folderId);
      refreshList();
    },
    [moveConversationToFolder, refreshList],
  );

  // The server made the conversation (with the current assistant): list it and open it.
  const handleStartCharacterChat = React.useCallback(
    (conversationId: string) => {
      handleSelect(conversationId);
      refreshList();
    },
    [handleSelect, refreshList],
  );

  const handleCreateConversation = React.useCallback(() => {
    const draft = useChatInputStore.getState().drafts[homeDraftId];
    if (isNewChat && hasHomeDraft(draft)) {
      setDiscardDraft(draft);
      return;
    }
    closePanel();
    setActiveId(null);
    if (routeId) navigate("/");
  }, [homeDraftId, isNewChat, closePanel, navigate, routeId, setActiveId]);

  const handleOpenSearchShortcut = React.useCallback(() => {
    document.querySelector<HTMLButtonElement>("[data-desktop-search-trigger] button")?.click();
  }, []);
  useDesktopShortcuts({
    enabled: isDesktop,
    onSearch: handleOpenSearchShortcut,
    onNewConversation: handleCreateConversation,
  });

  const handleStop = async () => {
    if (!activeId) return;
    if (refining) return skipRefine(activeId);
    if (work.main) return work.control(work.main, "STOP");
    if (work.here.some(task => task.role === "main" && task.status === "RUNNING")) {
      work.open("current");
      return;
    }
    const last = selectedNodeMessages.at(-1)?.message;
    const reply = detail?.replyMessageId ?? (last?.role === "ASSISTANT" && !last.finishedAt ? last.id : undefined);
    await api.post(`conversations/${activeId}/stop`, undefined, {
      searchParams: reply ? { replyId: reply } : undefined, retry: 0, timeout: false,
    });
  };

  const exportingConversationRef = React.useRef(false);
  const [exportingConversation, setExportingConversation] = React.useState(false);

  const handleExportConversation = React.useCallback(
    async (includeReasoning: boolean) => {
      if (!detail || exportingConversationRef.current) return;
      exportingConversationRef.current = true;
      setExportingConversation(true);
      const snapshotDetail = detail;
      try {
        const content = await exportConversationToMarkdownAsync(snapshotDetail, includeReasoning);
        const filename = `${snapshotDetail.title || "conversation"}.md`;
        const snapshot = snapshotDetail.isGenerating
          ? i18n.t("input:chat.partial_export", { time: new Date().toLocaleString() }) + "\n\n"
          : "";
        downloadMarkdown(snapshot + content, filename);
      } finally {
        exportingConversationRef.current = false;
        setExportingConversation(false);
      }
    },
    [detail],
  );

  const hasWorkbenchPanel = Boolean(panel);
  const configuredWorkspaceIds = React.useMemo(
    () => (expectedWorkspace ? targetWorkspaceIds(expectedWorkspace) : assistantWorkspaceIds(workspaceAssistant)),
    [expectedWorkspace, workspaceAssistant],
  );
  const configuredWorkspaceId = configuredWorkspaceIds[0] ?? null;
  const [browsingWorkspaceId, setBrowsingWorkspaceId] = React.useState<string | null>(configuredWorkspaceId);
  const desiredWorkspaceId = browsingWorkspaceId && configuredWorkspaceIds.includes(browsingWorkspaceId)
    ? browsingWorkspaceId
    : configuredWorkspaceId;
  const [workspaceId, setEditorWorkspaceId] = React.useState(desiredWorkspaceId);
  React.useEffect(() => {
    if (desiredWorkspaceId !== workspaceId) requestWorkspaceEditorLeave(() => {
      setEditorWorkspaceId(desiredWorkspaceId);
      setWorkspaceHost(null);
    });
  }, [desiredWorkspaceId, workspaceId]);
  const handleSelectBrowsingWorkspace = React.useCallback((nextId: string) => {
    if (nextId === workspaceId || !configuredWorkspaceIds.includes(nextId)) return;
    requestWorkspaceEditorLeave(() => {
      setBrowsingWorkspaceId(nextId);
      setEditorWorkspaceId(nextId);
      setWorkspaceHost(null);
    });
  }, [configuredWorkspaceIds, workspaceId]);

  // 专注模式：聊天 | 编辑器（居中）| 文件列表。只改面板尺寸、不重挂编辑器；
  // 进入时收起侧边栏与工作台，退出时恢复原来的布局与侧边栏（不改「记住的开合」）。
  const panelGroupRef = React.useRef<GroupImperativeHandle | null>(null);
  const [focusMode, setFocusMode] = React.useState(false);
  const [workspaceSplit, setWorkspaceSplit] = React.useState(false);
  const workspaceSplitRef = React.useRef(workspaceSplit);
  workspaceSplitRef.current = workspaceSplit;
  const workspacePanelElRef = React.useRef<HTMLDivElement | null>(null);
  // Keep the portal target (and both editor instances) when the surrounding layout changes.
  const [workspaceHost, setWorkspaceHost] = React.useState<HTMLDivElement | null>(null);
  const attachWorkspace = React.useCallback((container: HTMLDivElement | null) => {
    if (!container || !workspaceId) return;
    const host = workspaceHost ?? document.createElement("div");
    host.className = "h-full min-h-0";
    if (host.parentNode !== container) container.replaceChildren(host);
    if (!workspaceHost) setWorkspaceHost(host);
  }, [workspaceId, workspaceHost]);
  const attachDesktopWorkspace = React.useCallback((container: HTMLDivElement | null) => {
    workspacePanelElRef.current = container;
    attachWorkspace(container);
  }, [attachWorkspace]);
  const [focusListEl, setFocusListEl] = React.useState<HTMLDivElement | null>(null);
  const focusActive = focusMode && !isMobile && Boolean(workspaceId);
  const focusRestoreRef = React.useRef<{ layout: Record<string, number>; sidebarOpen: boolean } | null>(null);
  const sidebarOpenRef = React.useRef(sidebarOpen);
  sidebarOpenRef.current = sidebarOpen;
  React.useEffect(() => {
    if (isMobile || !workspaceId) setFocusMode(false);
  }, [isMobile, workspaceId]);
  // 工作台只在打开时挂载（连同它左边的分隔条）：没打开时聊天与工作区之间只有一条分隔条，
  // 不会再有一个宽度为 0 的面板被拖开成空白。专注期间工作台改用右侧滑层。
  const showWorkbenchPanel = hasWorkbenchPanel && !focusActive;
  const [narrowWithWorkspace, setNarrowWithWorkspace] = React.useState(
    () => typeof window !== "undefined" && window.innerWidth < 1200,
  );
  React.useEffect(() => {
    if (typeof window === "undefined") return;
    const onResize = () => setNarrowWithWorkspace(window.innerWidth < 1200);
    window.addEventListener("resize", onResize);
    return () => window.removeEventListener("resize", onResize);
  }, []);
  const canDesktopBoardSplit = !isMobile && !focusActive && !(workspaceId && narrowWithWorkspace);

  const boardConversationId =
    activeId && detail?.id === activeId
      ? activeId
      : undefined;
  const boardPathIds = React.useMemo(
    () => selectedNodeMessages.map(({ message }) => message.id),
    [selectedNodeMessages],
  );
  const boardDiceSignature = React.useMemo(() => {
    const parts: string[] = [];
    for (const { message } of selectedNodeMessages) {
      if (message.role !== "USER") continue;
      const rolls = diceResultsOfParts(message.parts);
      if (!rolls || rolls.length === 0) continue;
      parts.push(
        `${message.id}:${rolls.map((r) => `${r.name}=${r.value}:${r.label ?? ""}`).join(",")}`,
      );
    }
    return parts.join("|");
  }, [selectedNodeMessages]);

  const quoteRef = React.useRef<((text: string) => void) | null>(null);
  const insertDraftRef = React.useRef<InsertDraft | null>(null);
  const handleQuote = React.useCallback((text: string) => quoteRef.current?.(text), []);

  const insertionOwner = React.useRef<symbol | null>(null);
  const insertionDestination = JSON.stringify(expectedWorkspace);
  const insertionKey = React.useMemo(() => Symbol(), [draftKey, mainKey, insertionDestination, detail?.replyEpoch]);
  React.useLayoutEffect(() => {
    insertionOwner.current = insertionKey;
    return () => { insertionOwner.current = null; };
  }, [insertionKey]);
  const handleInsertDraft = React.useCallback<InsertDraft>((text, stoppedQuotes) => {
    if (!text) return false;
    if (editingSession || !mainKey || draftKey !== mainKey || insertionOwner.current !== insertionKey) {
      toast.info(t("message:configuration.input_busy"));
      return false;
    }
    const ok = insertDraftRef.current
      ? insertDraftRef.current(text, stoppedQuotes)
      : useChatInputStore.getState().insertIntoDraft(mainKey, text, undefined, stoppedQuotes);
    if (!ok) return false;
    toast.info(i18n.t("input:chat.inserted_unsent"), {
      action: {
        label: i18n.t("input:chat.undo_insert"),
        onClick: () => {
          if (useChatInputStore.getState().undoDraftInsert(mainKey)) {
            toast.info(i18n.t("input:chat.insert_undone"));
          }
        },
      },
    });
    return true;
  }, [draftKey, editingSession, mainKey, insertionKey, t]);

  const pendingDraftInsert = useChatInputStore(state => state.pendingDraftInsert);
  React.useEffect(() => () => {
    if (useChatInputStore.getState().pendingDraftInsert) {
      useChatInputStore.getState().setPendingDraftInsert(null);
    }
  }, []);
  React.useEffect(() => {
    if (!pendingDraftInsert) return;
    // Clear immediately if the user switched assistants or navigated to a different conversation.
    if (
      pendingDraftInsert.assistantId &&
      currentAssistantId &&
      currentAssistantId !== pendingDraftInsert.assistantId
    ) {
      useChatInputStore.getState().setPendingDraftInsert(null);
      return;
    }
    const leftRoute =
      (!activeId && pendingDraftInsert.fromConversationId !== null) ||
      (Boolean(activeId) &&
        activeId !== pendingDraftInsert.conversationId &&
        activeId !== pendingDraftInsert.fromConversationId);
    if (leftRoute) {
      useChatInputStore.getState().setPendingDraftInsert(null);
      return;
    }
    if (activeId === pendingDraftInsert.conversationId && detailError) {
      useChatInputStore.getState().setPendingDraftInsert(null);
      toast.error(t("work.supplementTargetMissing"));
      return;
    }
    if (
      !draftsReady ||
      !mainKey ||
      activeId !== pendingDraftInsert.conversationId ||
      detail?.id !== pendingDraftInsert.conversationId
    ) {
      return;
    }

    const applyInsert = () => {
      if (useChatInputStore.getState().pendingDraftInsert !== pendingDraftInsert) return;
      const text = pendingDraftInsert.text;
      useChatInputStore.getState().setPendingDraftInsert(null);
      if (!editingSession && draftKey === mainKey && insertDraftRef.current) {
        insertDraftRef.current(text);
      } else {
        useChatInputStore.getState().insertIntoDraft(mainKey, text);
      }
    };

    if (!pendingDraftInsert.taskId) {
      applyInsert();
      return;
    }

    const controller = new AbortController();
    let cancelled = false;
    void api
      .get<WorkDetail>(`work/tasks/${pendingDraftInsert.taskId}`, {
        signal: controller.signal,
        cache: "no-store",
        retry: 0,
      })
      .then(
        (fresh) => {
          if (cancelled || useChatInputStore.getState().pendingDraftInsert !== pendingDraftInsert) return;
          const supp = fresh.supplement;
          if (supp && (supp.mode !== "main_chat_draft" || supp.conversationId !== pendingDraftInsert.conversationId)) {
            useChatInputStore.getState().setPendingDraftInsert(null);
            const msgKey =
              supp.mode === "blocked_redirected" ? "work.supplementRedirected"
                : supp.mode === "blocked_revoked" ? "work.supplementRevoked"
                  : supp.mode === "blocked_target_missing" ? "work.supplementTargetMissing"
                    : supp.mode === "blocked_unconfirmed" ? "work.supplementUnconfirmed"
                      : "work.supplementUnavailable";
            toast.error(t(msgKey));
            return;
          }
          applyInsert();
        },
        () => {
          if (cancelled || controller.signal.aborted) return;
          if (useChatInputStore.getState().pendingDraftInsert === pendingDraftInsert) {
            useChatInputStore.getState().setPendingDraftInsert(null);
            toast.error(t("work.supplementUnavailable"));
          }
        },
      );
    return () => {
      cancelled = true;
      controller.abort();
    };
  }, [activeId, currentAssistantId, detail?.id, detailError, draftKey, draftsReady, editingSession, mainKey, pendingDraftInsert, t]);

  const handleWorkInsertMainDraft = React.useCallback((
    conversationId: string,
    text: string,
    meta?: { taskId: string; taskAttempt: number },
  ): boolean => {
    if (!conversationId || !text) return false;
    if (conversationId === activeId) {
      if (!mainKey) return false;
      if (!editingSession && draftKey === mainKey && insertDraftRef.current) {
        return insertDraftRef.current(text);
      }
      return useChatInputStore.getState().insertIntoDraft(mainKey, text);
    }
    if (conversations.length > 0 && !conversations.some((item) => item.id === conversationId)) {
      return false;
    }
    useChatInputStore.getState().setPendingDraftInsert({
      conversationId,
      text,
      fromConversationId: activeId ?? null,
      assistantId: currentAssistantId ?? null,
      taskId: meta?.taskId,
      taskAttempt: meta?.taskAttempt,
    });
    navigate(`/c/${conversationId}`);
    return true;
  }, [activeId, conversations, currentAssistantId, draftKey, editingSession, mainKey, navigate]);

  const handleWorkUndoMainDraft = React.useCallback((conversationId: string): boolean => {
    if (!conversationId) return false;
    if (conversationId === activeId && mainKey) {
      return useChatInputStore.getState().undoDraftInsert(mainKey);
    }
    const pending = useChatInputStore.getState().pendingDraftInsert;
    if (pending && pending.conversationId === conversationId) {
      useChatInputStore.getState().setPendingDraftInsert(null);
      return true;
    }
    return false;
  }, [activeId, mainKey]);

  const handleBoardFill = React.useCallback(
    (text: string): boolean => {
      if (editingSession || !draftKey) {
        toast.info(i18n.t("common:chat_core.board_input_unavailable"));
        return false;
      }
      const current = useChatInputStore.getState().drafts[draftKey]?.text;
      handleInputTextChange(current ? current + "\n" + text : text);
      return true;
    },
    [draftKey, editingSession, handleInputTextChange],
  );

  const handleBoardSend = React.useCallback(
    async (text: string) => {
      const targetId = boardConversationId;
      if (!targetId || editingSession) {
        toast.info(i18n.t("common:chat_core.board_input_unavailable"));
        return false;
      }
      if (
        syncing || changing || binding ||
        detail?.isGenerating ||
        compressRunning ||
        compressState?.status === "awaiting_review"
      ) {
        handleBoardFill(text);
        toast.info(i18n.t("common:chat_core.board_send_busy_fallback"));
        return true;
      }
      const clientMessageId = uuidv4();
      const pinToken = targetId === activeId
        ? handleBeginPinSend({
            conversationId: targetId,
            operationId: clientMessageId,
            messageId: clientMessageId,
            branchKey: mainKey,
          })
        : null;
      try {
        const receipt = await api.post<{ status: string; messageId?: string; queueRunId?: string }>(
          `conversations/${targetId}/messages`,
          {
            parts: [{ type: "text", text }],
            answer: true,
            messageId: clientMessageId,
            ...(detail?.assistantId && scriptVisitFor(targetId, detail.assistantId)),
            expectedAssistantId: detail?.assistantId,
            expectedWorkspace,
            expectedCliAgentId: effectiveAgent ?? "",
            expectedFreehand: effectiveFreehand,
          } satisfies SendMessageRequest & { expectedFreehand: boolean },
          { retry: 0 },
        );
        if (pinToken) {
          if (receipt?.status !== "cancelled") {
            handleConfirmPinSend({
              token: pinToken,
              messageId: receipt?.messageId ?? clientMessageId,
              queueRunId: receipt?.queueRunId,
              confirmedByHttp: isDesktop,
            });
          } else {
            handleCancelPinToken(pinToken);
          }
        }
        return false;
      } catch (err) {
        if (pinToken) handleCancelPinToken(pinToken);
        handleBoardFill(text);
        if (err instanceof ApiError && err.errorCode === "CLI_CHANGED") {
          handleCliConflict();
          toast.info(i18n.t("input:chat.cli_send_changed"));
        } else if (err instanceof ApiError && err.code === 409) {
          toast.info(i18n.t("common:chat_core.board_send_busy_fallback"));
        } else if (err instanceof ApiError && err.code === 403) {
          toast.info(i18n.t("common:chat_core.board_send_forbidden_fallback"));
        } else {
          toast.error(i18n.t("common:chat_core.board_send_failed"));
        }
        return true;
      }
    },
    [
      activeId,
      boardConversationId,
      changing,
      compressRunning,
      compressState?.status,
      detail?.isGenerating,
      detail?.assistantId,
      editingSession,
      effectiveAgent,
      effectiveFreehand,
      expectedWorkspace,
      binding,
      handleBeginPinSend,
      handleBoardFill,
      handleCancelPinToken,
      handleCliConflict,
      handleConfirmPinSend,
      isDesktop,
      mainKey,
      syncing,
    ],
  );

  const handleBoardCopy = React.useCallback((text: string) => {
    void copyTextToClipboard(text)
      .then(() => toast.success(i18n.t("common:chat_core.board_copied")))
      .catch(() => toast.error(i18n.t("common:chat_core.board_copy_failed")));
  }, []);

  const handleBoardOpenPane = React.useCallback(() => {
    if (canDesktopBoardSplit && hasWorkbenchPanel) {
      closePanel();
    }
  }, [canDesktopBoardSplit, closePanel, hasWorkbenchPanel]);

  const board = useBoard({
    conversationId: boardConversationId,
    home: isNewChat && currentAssistantId
      ? { key: homeDraftId, start: startBoard }
      : undefined,
    pathIds: boardPathIds,
    generating: Boolean(detail?.isGenerating),
    diceSignature: boardDiceSignature,
    isDesktopSplit: canDesktopBoardSplit,
    onFill: handleBoardFill,
    onSend: handleBoardSend,
    onCopy: handleBoardCopy,
    onOpenPane: handleBoardOpenPane,
  });

  const openedCli = React.useRef<string | null>(null);
  React.useEffect(() => {
    if (cliAgent && activeId === routeId && location.state?.configureCli === cliAgent && openedCli.current !== location.key) {
      openedCli.current = location.key;
      setCliShortcut({ section: "status" });
    }
  }, [activeId, cliAgent, routeId, location.key, location.state]);
  const openedBoard = React.useRef<string | null>(null);
  React.useEffect(() => {
    if (board.board && location.state?.openBoard === board.board.id && openedBoard.current !== location.key) {
      openedBoard.current = location.key;
      board.setPaneOpen(true);
    }
  }, [location.key, location.state, board.board, board.setPaneOpen]);

  // Opening workbench in desktop split closes the mutually exclusive board split pane.
  const prevShowWorkbenchRef = React.useRef(showWorkbenchPanel);
  const setBoardPaneOpen = board.setPaneOpen;
  React.useEffect(() => {
    const opened = !prevShowWorkbenchRef.current && showWorkbenchPanel;
    prevShowWorkbenchRef.current = showWorkbenchPanel;
    if (opened && canDesktopBoardSplit) {
      setBoardPaneOpen(false);
    }
  }, [showWorkbenchPanel, canDesktopBoardSplit, setBoardPaneOpen]);

  const priorSplit = React.useRef(canDesktopBoardSplit);
  if (!board.mapEditorBack) priorSplit.current = canDesktopBoardSplit;
  const showBoardSplitPanel = Boolean(
    board.board && board.paneOpen && !board.fullscreen && priorSplit.current && (!showWorkbenchPanel || board.mapEditorBack),
  );
  const showBoardSheet = Boolean(
    board.board && board.paneOpen && !board.fullscreen && !showBoardSplitPanel,
  );
  const boardDefaultShare = workspaceId ? 34 : 42;

  // 面板挂载/卸载后分组要到下一帧才按新面板重排，过早 setLayout 会被覆盖，所以统一推迟一帧，
  // 并按那时实际存在的面板换算。
  const applyPanelLayout = React.useCallback(
    (wanted: Record<string, number>, fallback?: Record<string, number>) => {
      const frame = requestAnimationFrame(() => {
        const group = panelGroupRef.current;
        const layout = group && fitPanelLayout(wanted, Object.keys(group.getLayout()), fallback);
        if (layout) group.setLayout(layout);
      });
      return () => cancelAnimationFrame(frame);
    },
    [],
  );

  // onLayoutChanged 记录：最近一次非专注模式的布局（退出专注时恢复），
  // 以及最近一次没有工作台的布局（打开工作台按它缩放、关闭时回到它）。
  const focusActiveRef = React.useRef(focusActive);
  focusActiveRef.current = focusActive;
  const lastNormalLayoutRef = React.useRef<Record<string, number> | null>(null);
  const layoutBeforeWorkbenchRef = React.useRef<Record<string, number> | null>(null);
  const layoutBeforeBoardRef = React.useRef<Record<string, number> | null>(null);
  const handlePanelLayoutChanged = React.useCallback((layout: Record<string, number>) => {
    if (focusActiveRef.current) return;
    lastNormalLayoutRef.current = layout;
    if (!("workbench" in layout)) layoutBeforeWorkbenchRef.current = layout;
    if (!("board" in layout)) layoutBeforeBoardRef.current = layout;
  }, []);

  React.useEffect(() => {
    if (focusActive) {
      if (!focusRestoreRef.current) {
        focusRestoreRef.current = {
          layout: lastNormalLayoutRef.current ?? panelGroupRef.current?.getLayout() ?? {},
          sidebarOpen: sidebarOpenRef.current,
        };
      }
      setSidebarOpen(false);
      return applyPanelLayout(workspaceSplitRef.current ? FOCUS_SPLIT_LAYOUT : FOCUS_LAYOUT);
    }
    if (focusRestoreRef.current) {
      const restore = focusRestoreRef.current;
      focusRestoreRef.current = null;
      setSidebarOpen(restore.sidebarOpen);
      // 工作台或看板可能在专注期间打开/关闭过：缺的面板按默认比例补上
      const cancelLayout = applyPanelLayout(
        { ...restore.layout, "focus-list": 0 },
        { workbench: 36, board: boardDefaultShare },
      );
      // 两栏还开着：等布局与侧边栏都恢复后量一下，太窄照样加宽（侧边栏展开会挤窄面板，事先算不准）
      const timer = window.setTimeout(widenSplitIfNarrow, 400);
      return () => { cancelLayout(); window.clearTimeout(timer); };
    }
  }, [focusActive, applyPanelLayout, boardDefaultShare]);

  // 工作区分成两栏：专注模式换成两栏的比例；普通模式下面板太窄就加宽，退出两栏恢复加宽前的布局。
  const splitRestoreRef = React.useRef<Record<string, number> | null>(null);
  /** 两栏开着、不在专注模式、面板窄于 SPLIT_MIN_WORKSPACE_PX：记下现在的布局并加宽。 */
  function widenSplitIfNarrow() {
    if (!workspaceSplitRef.current || focusActiveRef.current || splitRestoreRef.current) return;
    const layout = panelGroupRef.current?.getLayout();
    const px = workspacePanelElRef.current?.getBoundingClientRect().width ?? 0;
    if (!layout || !("workspace" in layout) || px >= SPLIT_MIN_WORKSPACE_PX) return;
    splitRestoreRef.current = layout;
    applyPanelLayout(widenPanelLayout(layout, "workspace", SPLIT_WORKSPACE_SIZE));
  }
  const prevWorkspaceSplitRef = React.useRef(workspaceSplit);
  React.useEffect(() => {
    if (prevWorkspaceSplitRef.current === workspaceSplit) return;
    prevWorkspaceSplitRef.current = workspaceSplit;
    if (focusActiveRef.current) {
      // 专注期间退出两栏：退出专注时回到加宽之前的布局
      if (!workspaceSplit && splitRestoreRef.current && focusRestoreRef.current) {
        focusRestoreRef.current = { ...focusRestoreRef.current, layout: splitRestoreRef.current };
        splitRestoreRef.current = null;
      }
      return applyPanelLayout(workspaceSplit ? FOCUS_SPLIT_LAYOUT : FOCUS_LAYOUT);
    }
    if (workspaceSplit) {
      widenSplitIfNarrow();
      return;
    }
    const restore = splitRestoreRef.current;
    splitRestoreRef.current = null;
    if (restore) return applyPanelLayout(restore, { workbench: 36, board: boardDefaultShare });
  }, [workspaceSplit, applyPanelLayout, boardDefaultShare]);

  const prevFocusActiveRef = React.useRef(focusActive);
  React.useEffect(() => {
    // 专注模式进出时工作台跟着卸载/挂载，布局由上面的专注模式副作用处理
    const focusChanged = prevFocusActiveRef.current !== focusActive;
    prevFocusActiveRef.current = focusActive;
    const before = layoutBeforeWorkbenchRef.current;
    if (focusChanged || focusActive || !before) return;
    // 打开：其余面板按原比例让出 36%；关闭：回到打开前的布局
    return applyPanelLayout(
      showWorkbenchPanel
        ? { ...Object.fromEntries(Object.entries(before).map(([id, size]) => [id, size * 0.64])), workbench: 36 }
        : before,
      { board: boardDefaultShare },
    );
  }, [showWorkbenchPanel, focusActive, applyPanelLayout, boardDefaultShare]);

  const prevBoardFocusActiveRef = React.useRef(focusActive);
  React.useEffect(() => {
    const focusChanged = prevBoardFocusActiveRef.current !== focusActive;
    prevBoardFocusActiveRef.current = focusActive;
    const before = layoutBeforeBoardRef.current;
    if (focusChanged || focusActive || !before) return;
    const keepRatio = (100 - boardDefaultShare) / 100;
    return applyPanelLayout(
      showBoardSplitPanel
        ? {
            ...Object.fromEntries(Object.entries(before).map(([id, size]) => [id, size * keepRatio])),
            board: boardDefaultShare,
          }
        : before,
      { workbench: 36 },
    );
  }, [showBoardSplitPanel, focusActive, applyPanelLayout, boardDefaultShare]);

  // 消息里写成工作区路径的图片（/workspace/out.png 等），到这个会话的有效主工作区里取
  const workspaceImages = React.useMemo(() => {
    const primaryWorkspaceId = expectedWorkspace
      ? expectedWorkspace.workspaceId
      : detail?.workspaceTarget
        ? detail.workspaceTarget.workspaceId
        : settings?.assistants.find((item) => item.id === detail?.assistantId)?.workspaceId;
    return workspaceImageContext(
      primaryWorkspaceId,
      detail?.workspaceCwd,
      detail?.workspaceCwdScoped !== false,
    );
  }, [expectedWorkspace, settings, detail?.assistantId, detail?.workspaceTarget, detail?.workspaceCwd, detail?.workspaceCwdScoped]);

  const activeCharacter = useActiveCharacter(detail?.characterId);
  const compactInput = isCliSession ? cliCompactInput(inputText) : null;
  const isCliAction = isCliSession && (parseCliInput(inputText).kind !== "prompt" || compactInput === "" ||
    (effectiveFreehand && compactInput !== null && !cliSnapshot?.compactSupported));
  const contextBusy = syncing || changing || !!detail?.isGenerating || !!attachedSend || !!(queue?.messages.length ?? detail?.queueSize) ||
    compressRunning || compressState?.status === "awaiting_review";
  const companion = useCompanion(
    activeId && detail?.id === activeId ? activeId : undefined,
    selectedNodeMessages.at(-1)?.message.id,
    detail?.isGenerating ?? false,
    mainKey,
  );
  const waiting = queue?.wait;
  const chatWait = waiting && !queue.messages.some(item => waiting.operationId && waiting.runId &&
    item.operationId === waiting.operationId && item.runId === waiting.runId) ? waiting : null;
  const waitInTimeline = chatWait && selectedNodeMessages.some(({ message }) =>
    message.id === (chatWait.messageId ?? chatWait.replyId));

  const displaySyncNotice =
    isDesktop && syncStatus === "retrying" && detail
      ? t("conversations.desktop.disconnected_retrying")
      : syncNotice;
  const displayDetailError =
    isDesktop && syncStatus === "retrying" && !detail
      ? t("conversations.desktop.disconnected_retrying")
      : detailError;

  const boardRef = React.useRef(board);
  boardRef.current = board;
  const ambientBoardController = React.useMemo(
    () => ({
      ...boardRef.current,
      conversationId: board.conversationId,
      board: board.board,
      icons: board.icons,
      inlineAssets: board.inlineAssets,
      frameOwner: board.frameOwner,
      hostTheme: board.hostTheme,
      resolvedTheme: board.resolvedTheme,
      labels: board.labels,
      hasBackgroundPanel: board.hasBackgroundPanel,
    }),
    [
      board.conversationId,
      board.board,
      board.icons,
      board.inlineAssets,
      board.frameOwner,
      board.hostTheme,
      board.resolvedTheme,
      board.labels,
      board.hasBackgroundPanel,
    ],
  );
  const renderAmbientBackground = React.useCallback(
    ({ showImage, pureBlack }: { showImage: boolean; pureBlack: boolean }) => (
      <BoardBackgroundLayer controller={ambientBoardController} suppressed={showImage || pureBlack} />
    ),
    [ambientBoardController],
  );
  const ambientBackground = canBoard ? renderAmbientBackground : undefined;

  const chatContent = (
    <div
      className={cn("flex flex-1 flex-col min-h-0 overflow-hidden", isNewChat && "justify-center")}
    >
      {displaySyncNotice ? (
        <p role="status" data-sync-status={syncStatus} className="px-4 py-2 text-center text-xs text-muted-foreground">
          {displaySyncNotice}
        </p>
      ) : null}
      {!isNewChat && (
        <div className="relative flex min-h-0 flex-1">
            <ActiveCharacterContext.Provider value={activeCharacter}>
              <ConversationTimeline
                activeId={activeId}
                readingKey={editingSession ? editOwnerKey : mainKey}
                legacyReadingKey={legacyKey}
                replyEpoch={detail?.replyEpoch}
                pinScrollRequest={pinScrollRequest}
                turnResults={turnResults}
                onConsumePinRequest={handleConsumePinRequest}
                isHomeRoute={isHomeRoute}
                detailLoading={detailLoading}
                detailError={displayDetailError}
                selectedNodeMessages={selectedNodeMessages}
                refine={refine}
                isGenerating={!syncing && (detail?.isGenerating ?? false)}
                replyMessageId={detail?.isGenerating ? detail.replyMessageId : null}
                reversible={detail?.replyEpoch != null && (!detail.cliSession || detail.cliSession.agentId === "builtin:agy")}
                waiting={waitInTimeline ? chatWait : null}
                revisionBusy={syncing || compressRunning}
                compressRunning={compressRunning}
                isCliSession={isCliSession}
                attachedSend={attachedSend}
                onContinueAttachedSend={handleContinueAttachedSend}
                onCancelAttachedSend={handleCancelAttachedSend}
                settings={settings}
                conversationAssistantId={detail?.assistantId ?? null}
                linkedTavernSources={detail?.linkedTavernSources}
                translatingIds={translatingIds}
                onEdit={handleStartEdit}
                onQuote={handleQuote}
                noteDraftKey={mainKey}
                canAnnotate={!editingSession}
                onInsertDraft={handleInsertDraft}
                expectedWorkspace={expectedWorkspace}
                onDelete={handleDeleteMessage}
                onFork={canFork ? handleForkMessage : undefined}
                onRegenerate={handleMessageRegenerate}
                onRerollDice={handleRerollDice}
                onSelectBranch={handleTimelineSelectBranch}
                onToggleFavorite={canFavorites ? handleToggleFavorite : undefined}
                onTranslate={canTranslate ? handleTranslateMessage : undefined}
                onClearTranslation={canTranslate ? handleClearTranslation : undefined}
                onToolApproval={handleToolApproval}
                onOpenContextUsage={detail && contextAvailable ? inspectReply : undefined}
                ambientBackground={ambientBackground}
                effectiveContextDisplay={effectiveContextDisplay}
                contextPartDisplay={effectiveContextPartDisplay}
                projectedContextRows={projectedContextRows}
                contextDisplayTransitionKey={contextDisplayTransitionKey}
                expandedCollapsedGroups={expandedCollapsedGroups}
                onToggleCollapsedGroup={handleToggleCollapsedGroup}
                expandedPartGroups={expandedPartGroups}
                onToggleCollapsedPartGroup={handleToggleCollapsedPartGroup}
                originalParts={originalParts}
                onToggleOriginalPart={handleToggleOriginalPart}
                onQuickJumpMessage={revealAndScrollToMessage}
                contextScrollStateRef={contextScrollStateRef}
              />
            </ActiveCharacterContext.Provider>
        </div>
      )}

      <div className="max-h-full shrink-0 overflow-y-auto overscroll-contain">
        {isNewChat && (
          <div className="mb-4 text-center">
            <div className="mb-3 flex justify-center">
              <div className="[&>svg]:size-16">
                <Logo className="size-16 text-primary" />
              </div>
            </div>
            <p className="text-lg text-muted-foreground">{t("conversations.welcome_prompt")}</p>
          </div>
        )}
        {isNewChat && (
          <DesktopOnboardingCard
            onComplete={() => {
              requestAnimationFrame(() => {
                document.querySelector<HTMLTextAreaElement>('textarea[data-desktop-composer="true"]')?.focus();
              });
            }}
          />
        )}
        {activeId && !isNewChat && detail?.characterId && conversationAssistant && conversationAssistant.tavernMode !== true ? (
          // a character chat on an assistant with SillyTavern mode off: the card is not sent
          <div className="mx-auto mb-2 w-full max-w-3xl px-4" data-testid="tavern-off-notice">
            <div role="status" className="flex w-full flex-wrap items-center gap-2 rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-sm">
              <div className="min-w-0 flex-1">{t("conversations.tavern_off")}</div>
              <Button size="sm" variant="outline" onClick={() => navigate(`/settings/assistants/${conversationAssistant.id}`)}>
                {t("conversations.tavern_open_settings")}
              </Button>
            </div>
          </div>
        ) : null}
        {activeId && !isNewChat ? (
          <ConversationNotices
            compressState={compressState}
            compressFailure={compressFailure?.conversationId === activeId ? compressFailure : null}
            generationErrors={generationErrors.filter(e => !retryMessageId || !recoveryErrors.some(cli => cli.id === e.id))}
            sizeInfo={sizeInfo}
            sizeWarningDismissed={sizeWarningDismissedFor === activeId}
            isCliSession={isCliSession}
            cancelling={cancellingCompress !== null && cancellingCompress === compressOperation}
            onCancelCompression={() => void handleCancelCompression()}
            onOpenCompress={canCompression ? openContextCompression : undefined}
            compressSuggestion={compressSuggestion}
            onDismissSuggestion={() => void api.delete(`conversations/${activeId}/compress/suggestion`).catch(() => undefined)}
            onDismissGenerationError={handleDismissGenerationError}
            onCompressAndRetry={canCompression ? handleCompressAndRetry : undefined}
            onOpenReview={() => setReviewFor(compressOperation)}
            onDismissFailure={() => setCompressFailure(null)}
            onDismissSizeWarning={() => setSizeWarningDismissedFor(activeId)}
            onNewConversation={handleCreateConversation}
          />
        ) : null}
        {activeId && detail?.id === activeId && !isCliSession && <>
          {localQueue && detail.isGenerating && !refining && !waiting && <CliQueue key={activeId} id={activeId} />}
          {retryMessageId && recoveryErrors.map(error => <CliRecovery key={error.id} id={activeId}
            messageId={retryMessageId} assistantId={detail.assistantId} choice={choice} pure={pureText}
            expectedWorkspace={expectedWorkspace}
            expectedReply={detail.replyEpoch != null ? { ...replyExpectations(detail), expectedFollowing: followingReply(detail, retryMessageId) } : undefined}
            expectedRunId={attachedSend?.messageId === retryMessageId ? attachedSend.runId ?? undefined : undefined}
            error={error} busy={detail.isGenerating || compressRunning || syncing || !!binding}
            onPure={() => { if (choice.modelId) setPureModels(state => ({ ...state, [activeId]: choice.modelId! })); }}
            onDismiss={() => handleDismissGenerationError(error.id)} />)}
          {selected.issue === "effortMissing" && generationErrors.some(e => e.affectsReply !== false) && retryMessageId &&
            <button type="button" className="mx-auto text-sm text-primary" disabled={detail.isGenerating}
              onClick={async () => {
                try {
                  await saveModelSlot("assistant", { modelId: choice.modelId }, detail.assistantId);
                  await handleMessageRegenerate(retryMessageId);
                } catch (error) { toast.error(extractErrorMessage(error, t("cli:retry"))); }
              }}>{t("cli:resetRetry")}</button>}
        </>}
        {activeId && chatWait && !waitInTimeline && <div className="mx-auto w-full max-w-3xl px-4">
          <SendWait key={chatWait.runId ?? chatWait.reason} conversationId={activeId} wait={chatWait} disabled={syncing} />
        </div>}
        {activeId ? (
          <ConversationQueuePanel
            key={`queue/${activeId}`}
            draftKey={mainKey}
            conversationId={activeId}
            queue={queue}
            queueSize={detail?.id === activeId ? (detail.queueSize ?? 0) : 0}
            queuePaused={detail?.id === activeId ? (detail.queuePaused ?? false) : false}
            target={expectedWorkspace}
            onContinue={binding ? undefined : handleContinueQueuedSend}
            onQueueRunUpdated={handleUpdatePendingQueueRunId}
            disabled={syncing}
            className="pb-2"
          />
        ) : null}
        {canWork ? <WorkProgress work={work} composerStop={!!activeId && !!detail?.isGenerating} /> : null}
        {canCompanion && !companion.open && <SpecialistMemoryReviews c={companion} />}
        {isNewChat && pendingFirstSend && (
          <div role="status" className="mx-auto mb-2 flex max-w-3xl flex-wrap items-center gap-2 px-4 text-xs">
            <span className="min-w-40 flex-1">{t("conversations.first_send_pending")}</span>
            <Button type="button" variant="outline" size="sm" disabled={hasDraft}
              onClick={() => restoreFirstSend(pendingFirstSend)}>{t("conversations.restore_draft")}</Button>
          </div>
        )}
        <Dialog open={discardDraft !== null} onOpenChange={open => { if (!open) setDiscardDraft(null); }}>
          <DialogContent className="sm:max-w-sm">
            <DialogHeader>
              <DialogTitle>{t("conversations.discard_title")}</DialogTitle>
              <DialogDescription>{t("conversations.discard_description")}</DialogDescription>
            </DialogHeader>
            <DialogFooter>
              <Button type="button" variant="outline" onClick={() => setDiscardDraft(null)}>{t("conversations.continue_edit")}</Button>
              <Button type="button" variant="destructive" onClick={() => {
                setDiscardDraft(null);
                const store = useChatInputStore.getState();
                if (!isNewChat || store.drafts[homeDraftId] !== discardDraft) return;
                store.clearDraft(homeDraftId);
                setHomeDraftId(createHomeDraftId());
                closePanel();
              }}>{t("conversations.discard_create")}</Button>
            </DialogFooter>
          </DialogContent>
        </Dialog>
        {canBoard ? <BoardDock controller={board} /> : null}
        {forkNotice}
        {resolvingCli && (
          <div role="status" className="flex items-center justify-center gap-2 px-3 text-xs text-muted-foreground">
            {homeCli.isError ? <>
              {t("input:chat.cli_check_failed")}
              <Button type="button" size="xs" variant="outline" onClick={() => void homeCli.refetch()}>
                {t("conversations.compress.retry")}
              </Button>
            </> : t("input:chat.cli_checking")}
          </div>
        )}
        {historyEditor?.history?.fragmentKeys && historyEditor.history.fragmentKeys.length > 1 && (
          <div className="flex items-center gap-1 overflow-x-auto px-3">
            {historyEditor.history.fragmentKeys.map((id, index, keys) => (
              <Button key={id} type="button" size="xs" disabled={staleActionBusy || editSaving}
                variant={index === historyEditor.textPartIndex ? "default" : "outline"}
                aria-pressed={index === historyEditor.textPartIndex}
                onClick={() => setHistoryEditors(state => ({
                  ...state, [editOwnerKey!]: { ...historyEditor, textPartIndex: index },
                }))}>
                {index + 1}/{keys.length}
              </Button>
            ))}
          </div>
        )}
        <EditRecovery
          draftText={editDraftFullText}
          failureMessage={
            editSaveError ??
            ((editingSession || editDraftFullText.length > 0) && draftStorageError
              ? t(draftStorageError === "full" ? "conversations.cli.agy_edit_full" : "conversations.cli.agy_edit_draft_failed")
              : null)
          }
          pausedEdit={Boolean(pausedEditor)}
          isEditing={Boolean(editingSession)}
          hasConflict={editHasConflict}
          otherMessage={editCurrentMessage}
          canSaveAsNewVersion={editCanSaveAsNewVersion}
          compareOpen={compareEdit}
          saving={editSaving || staleActionBusy}
          syncing={syncing}
          onCompareOpenChange={setCompareEdit}
          onResumePausedEdit={resumeHeldEdit}
          onKeepOther={() => {
            setCompareEdit(false);
            pauseHeldEdit();
          }}
          onSaveAsNewVersion={(expectedCurrentId) => {
            void submitEdit(expectedCurrentId);
          }}
        />
        {!editingSession && draftKey && (
          <WorkspaceSends owner={draftKey} target={expectedWorkspace} wait={waiting}
            retryFork={detail?.canRetryFork ? () => api.post(`conversations/${detail.id}/fork/retry`, {}, { retry: 0, timeout: false }) : undefined}
            status={attachedSend?.holdReason && !detail?.canRetryFork ? undefined : detail?.historyStatus} onReview={reviewHistory} />
        )}
        {handoffs.waiting && <div className="mx-auto w-full max-w-3xl px-4"><IncomingDraft handoffs={handoffs} /></div>}
        {isLocalNonCliChat && (
          <BackgroundTasksStrip
            tasks={backgroundTasks.tasks}
            keepAlive={backgroundTasks.keepAlive}
            onOpen={() => setBackgroundTasksOpen(true)}
          />
        )}
        <ChatInput
          quoteRef={quoteRef}
          insertDraftRef={insertDraftRef}
          value={inputText}
          attachments={inputAttachments}
          notes={
            !editingSession && mainKey ? (
              <ReplyNotesChip
                draftKey={mainKey}
                messages={selectedNodeMessages}
                onRevealMessage={handleRevealReplyNoteMessage}
              />
            ) : undefined
          }
          hasNotes={!editingSession && hasNotes}
          conversation={inputConversation}
          homeCliAgentId={homeCliAgent}
          freehandAgy={effectiveFreehand}
          resolvingCli={resolvingCli}
          onBusyChange={setInputBusy}
          cliSnapshot={cliSnapshot}
          onOpenCliSection={(section) => setCliShortcut({ section })}
          onCliCompact={(review, followUp, fileIds) => compactCli(review, { expectedWorkspace, followUp, fileIds })}
          draftKey={draftKey}
          reserveScriptChat={reserveScriptChat}
          ready={draftKey !== null}
          isGenerating={!!detail?.isGenerating || refining}
          pureText={pureText}
          cacheWarm={cacheWarm}
          disabled={syncing || changing || (Boolean(editingSession) && (staleActionBusy || editSaving))}
          onValueChange={handleInputTextChange}
          onAddParts={handleAddInputParts}
          suggestions={editingSession ? EMPTY_SUGGESTIONS : displaySuggestions}
          isEditing={Boolean(editingSession)}
          hasOtherEditText={hasOtherEditText}
          onCancelEdit={editingSession ? handleCancelEdit : undefined}
          shouldDeleteFileOnRemove={shouldDeleteAttachmentFileOnRemove}
          onRemovePart={handleRemoveInputPart}
          onSend={handleSend}
          onSendNoAnswer={activeId ? handleSendNoAnswer : undefined}
          companion={canCompanion && companion.data?.model && companion.data.mode !== "SOLO" ? {
            label: t("companion.route", { role: companion.role }),
            disabled: companion.busy,
            send: companion.sendDraft,
          } : undefined}
          onStop={activeId ? handleStop : undefined}
          stopTree={!refining && work.main ? {
            key: `${work.main.id}/${work.main.attempt}`,
            preview: work.main.actions.includes("STOP_TREE") ? () => void work.inspectTree(work.main!) : undefined,
          } : undefined}
          onExportConversation={
            detail && detail.messages.length > 0 ? handleExportConversation : undefined
          }
          exportingConversation={exportingConversation}
          onCompressConversation={
            canCompress || canCompact
              ? openContextCompression
              : undefined
          }
          onSendDraftToPhone={handoffs.send}
          onConversationCreated={!activeId ? (created) => {
            const store = useChatInputStore.getState();
            const homeDraft = store.drafts[homeDraftId];
            if (homeDraft && !store.drafts[created.id]) {
              const next = { ...store.drafts, [created.id]: homeDraft };
              delete next[homeDraftId];
              useChatInputStore.setState({ drafts: next });
            }
            setHomeDraftId(createHomeDraftId());
            refreshList();
            navigate(`/c/${created.id}`, { replace: true });
          } : undefined}
          folderId={selectedFolderId}
          initialTitle={!activeId ? (useChatInputStore.getState().drafts[homeDraftId]?.title ?? null) : null}
          onOpenContextBreakdown={
            detail && contextAvailable ? () => setContextTarget({ tab: "preview" }) : undefined
          }
          adaptiveToolbar={!isMobile}
        />
        {isLocalNonCliChat && activeId && (
          <BackgroundTasksDrawer
            open={backgroundTasksOpen}
            onOpenChange={setBackgroundTasksOpen}
            conversationId={activeId}
            tasks={backgroundTasks.tasks}
            keepAlive={backgroundTasks.keepAlive}
            commandsByTaskId={backgroundTaskCommands}
            onStop={backgroundTasks.stopTask}
            onTaskUpdate={backgroundTasks.upsertTask}
          />
        )}
        {activeId && detail?.id === activeId && contextAvailable && contextTarget && (
          <LazyBoundary namespaces={CONTEXT_MANAGER_I18N_NAMESPACES}>
            <ContextManager
              key={`context/${activeId}`}
              conversationId={activeId}
              branch={branch}
              target={contextTarget}
              expectedWorkspace={expectedWorkspace}
              binding={binding}
              historyStatus={detail.historyStatus}
              historyChoice={draftHistory?.choice}
              reviewingQuestion={!!draftHistory?.operation}
              historyItemChanged={!!historyItemChanged}
              onReviewPending={waitingForHistory ? reviewHistory : undefined}
              onCancelSend={reviewedSend ? async () => {
                if (historyItemChanged) throw new Error(t("input:workspace.item_changed"));
                if ("messageId" in reviewedSend) await cancelAttached(reviewedSend.messageId, reviewedSend.runId);
                else if (!await withdrawQueued(reviewedSend.id, reviewedSend)) throw new Error(t("input:workspace.cancel_unconfirmed"));
                setContextTargetState(current => current?.target === contextTarget ? null : current);
              } : undefined}
              onHistoryChoice={expectedWorkspace && cliAgent === "builtin:agy" && !editingSession && mainKey
                ? submitHistory : undefined}
              nodes={detail.messages}
              draft={editingSession || isCliAction ? [] : getCurrentSubmitParts()}
              busy={contextBusy}
              freehandAgy={effectiveFreehand}
              compactSupported={cliSnapshot?.compactSupported === true}
              onAppSummary={cliAgent === "builtin:agy" && cliSnapshot && detail.messages.length > 0
                ? async () => { if (await compactCli(true, { expectedWorkspace, appSummary: true })) setContextTarget(null); }
                : undefined}
              close={() => setContextTargetState(current => current?.target === contextTarget ? null : current)}
              onSend={editingSession || isCliAction ? undefined : token => handleSubmit(true, token)}
              onCompress={canCompress || canCompact ? openContextCompression : undefined}
              onCheckpoints={() => { setContextTarget(null); setContextRecordsOpen(true); }}
              onUsage={() => { setContextTarget(null); setContextUsageOpen(true); }}
              contextDisplayToggle={contextDisplayToggle}
              onJump={id => {
                if (!selectedNodeMessages.some(({ message }) => message.id === id)) {
                  toast.info(t("context.otherVersion"));
                  return;
                }
                setContextTarget(null);
                revealAndScrollToMessage(id);
              }}
            />
          </LazyBoundary>
        )}
        {activeId && !isCliSession && compressDialogFor === activeId && detail?.id === activeId ? (
          <LazyBoundary namespaces={COMPRESS_I18N_NAMESPACES}>
            <CompressDialog
              key={`compression/${activeId}`}
              state={compressState}
              conversationId={activeId}
              open
              onOpenChange={open => setCompressDialogFor(open ? activeId : null)}
              contextTokens={contextTokens}
              contextLength={currentModel?.contextLength ?? null}
              nodes={detail?.messages ?? []}
              override={detail?.compression}
            />
          </LazyBoundary>
        ) : null}
        {activeId && compressState?.status === "awaiting_review" && compressState.reviewSummary && reviewFor === compressOperation ? (
          <LazyBoundary namespaces={COMPRESS_I18N_NAMESPACES}>
            <CompressReviewDialog
              key={`compression-review/${compressOperation}`}
              conversationId={activeId}
              summary={compressState.reviewSummary}
              compressState={compressState}
              open
              onOpenChange={open => setReviewFor(open ? compressOperation : null)}
            />
          </LazyBoundary>
        ) : null}
        {activeId && contextAvailable && contextRecordsFor === activeId && detail?.id === activeId ? (
          <LazyBoundary>
            <ContextRecordsDialog
              key={`context-records/${activeId}`}
              conversationId={activeId}
              open
              onOpenChange={setContextRecordsOpen}
              refreshKey={detail.messages.length}
              isBusy={Boolean(detail.isGenerating) || compressRunning}
              onJumpToMessage={(_nodeId, messageId) => {
                setContextTarget(null);
                revealAndScrollToMessage(messageId);
              }}
            />
          </LazyBoundary>
        ) : null}
        {activeId && contextAvailable && contextUsageFor === activeId && detail?.id === activeId ? (
          <LazyBoundary>
            <ContextUsageDialog
              key={`context-usage/${activeId}`}
              conversationId={activeId}
              open
              onOpenChange={setContextUsageOpen}
              draftText={inputText}
              draftImageCount={inputAttachments.filter((part) => part.type === "image").length}
              onOpenCompress={openContextCompression}
            />
          </LazyBoundary>
        ) : null}
        <Dialog open={clearConfirmOpen} onOpenChange={setClearConfirmOpen}>
          <DialogContent data-testid="context-clear-confirm-dialog">
            <DialogHeader>
              <DialogTitle>{t("conversations.context_records.clear_confirm_title")}</DialogTitle>
              <DialogDescription>{t("conversations.context_records.clear_confirm_message")}</DialogDescription>
            </DialogHeader>
            <DialogFooter>
              <Button type="button" variant="outline" onClick={() => setClearConfirmOpen(false)}>
                {t("conversations.context_records.cancel")}
              </Button>
              <Button
                type="button"
                disabled={clearingContext}
                onClick={() => {
                  if (!activeId) return;
                  setClearingContext(true);
                  clearConversationContext(activeId)
                    .then(() => {
                      setClearConfirmOpen(false);
                      toast.success(t("conversations.context_records.cleared"));
                    })
                    .catch((error) => {
                      toast.error(error instanceof Error ? error.message : t("conversations.context_records.action_failed"));
                    })
                    .finally(() => {
                      setClearingContext(false);
                    });
                }}
                data-testid="context-clear-confirm-button"
              >
                {t("conversations.context_records.clear_context")}
              </Button>
            </DialogFooter>
          </DialogContent>
        </Dialog>
        {previewMessage && previewNode && (
          <Dialog open onOpenChange={open => { if (!open && !locating) setPreview(null); }}>
            <DialogContent className="max-h-[85svh] sm:max-w-3xl" onOpenAutoFocus={event => {
              event.preventDefault();
              const body = document.getElementById("search-version-preview");
              body?.focus({ preventScroll: true });
              if (body && preview?.query) scrollToMatch(body, preview.query, { matchOffset: preview.matchOffset });
            }}>
              <DialogHeader>
                <DialogTitle>{divergence ? t("conversations.cli.in_following", { index: divergence.index + 1 })
                  : t("conversations.search_preview", {
                  index: previewNode.messages.indexOf(previewMessage) + 1,
                  total: previewNode.messages.length,
                })}</DialogTitle>
              </DialogHeader>
              <div id="search-version-preview" tabIndex={-1} className="max-h-[65svh] min-w-0 overflow-auto outline-none">
                {previewMessage.title && <p className="mb-2 text-sm text-muted-foreground">{previewMessage.title}</p>}
                <MessageParts parts={previewMessage.parts} role={previewMessage.role} display={previewMessage.display}
                  charts={previewMessage.charts} isCliSession={isCliSession} />
              </div>
              {detail?.replyEpoch != null && (divergence || visiblePreview) && (
                <DialogFooter>
                  <Button disabled={locating || syncing || detail.isGenerating || editSaving} onClick={() => void switchToPreview()}>
                    {t("conversations.cli.switch_to_version")}
                  </Button>
                </DialogFooter>
              )}
            </DialogContent>
          </Dialog>
        )}
        <Dialog open={missingFile !== null} onOpenChange={open => { if (!open) missingFile?.choose(null); }}>
          <DialogContent>
            <DialogHeader>
              <DialogTitle>{t("conversations.cli.replace_file")}</DialogTitle>
              <DialogDescription className="break-all">{missingFile?.name}</DialogDescription>
            </DialogHeader>
            <input type="file" className="w-full text-sm" aria-label={t("conversations.cli.replace_file")}
              onChange={event => missingFile?.choose(event.target.files?.[0] ?? null)} />
          </DialogContent>
        </Dialog>
        <Dialog open={summaryChoice !== null} onOpenChange={open => { if (!open) summaryChoice?.choose(null); }}>
          <DialogContent>
            <DialogHeader>
              <DialogTitle>{t("conversations.cli.switch_version")}</DialogTitle>
              <DialogDescription>{t("conversations.cli.select_revoke", { count: summaryChoice?.count ?? 0 })}</DialogDescription>
            </DialogHeader>
            <DialogFooter className="flex-wrap gap-2">
              <Button variant="outline" onClick={() => summaryChoice?.choose(null)}>{t("conversations.stale.cancel")}</Button>
              <Button variant="secondary" onClick={() => summaryChoice?.choose(true)}>{t("conversations.cli.remove_summaries")}</Button>
              <Button onClick={() => summaryChoice?.choose(false)}>{t("conversations.cli.keep_summaries")}</Button>
            </DialogFooter>
          </DialogContent>
        </Dialog>
        <Dialog open={pendingStaleEdit !== null} onOpenChange={(next) => !next && !staleActionBusy && setPendingStaleEdit(null)}>
          <DialogContent data-testid="stale-edit-dialog">
            <DialogHeader>
              <DialogTitle>{t("conversations.stale.edit_title")}</DialogTitle>
              <DialogDescription>
                {historyEditor ? t("conversations.cli.edit_revoke") :
                  t("conversations.stale.edit_message", { count: pendingStaleEdit?.affectedCount ?? 0 })}
              </DialogDescription>
            </DialogHeader>
            <DialogFooter className="flex-wrap gap-2">
              <Button type="button" variant="outline" disabled={staleActionBusy} onClick={() => setPendingStaleEdit(null)}>
                {t("conversations.stale.cancel")}
              </Button>
              {(!historyEditor || !!pendingStaleEdit?.affectedIds.length) && <Button
                type="button"
                variant="secondary"
                disabled={staleActionBusy}
                onClick={() => {
                  if (!pendingStaleEdit) return;
                  const current = pendingStaleEdit;
                  setStaleActionBusy(true);
                  void executeEditCommit(
                    current.messageId,
                    current.parts,
                    false,
                    historyEditor ? current.affectedIds : undefined,
                    current.expectedCurrentId,
                  )
                    .then(() => setPendingStaleEdit(pending => pending === current ? null : pending))
                    .finally(() => setStaleActionBusy(false));
                }}
                data-testid="stale-edit-only"
              >
                {t("conversations.stale.edit_only")}
              </Button>}
              <Button
                type="button"
                disabled={staleActionBusy}
                onClick={() => {
                  if (!pendingStaleEdit) return;
                  const current = pendingStaleEdit;
                  setStaleActionBusy(true);
                  void executeEditCommit(
                    current.messageId,
                    current.parts,
                    true,
                    current.affectedIds,
                    current.expectedCurrentId,
                  )
                    .then(() => setPendingStaleEdit(pending => pending === current ? null : pending))
                    .finally(() => setStaleActionBusy(false));
                }}
                data-testid="stale-edit-and-revoke"
              >
                {t("conversations.stale.edit_and_revoke")}
              </Button>
            </DialogFooter>
          </DialogContent>
        </Dialog>
        <Dialog open={pendingStaleDelete !== null && pendingStaleDelete.conversationId === activeId} onOpenChange={(next) => !next && !staleActionBusy && setPendingStaleDelete(null)}>
          <DialogContent data-testid="stale-delete-dialog">
            <DialogHeader>
              <DialogTitle>{t("conversations.stale.delete_title")}</DialogTitle>
              <DialogDescription>
                {t("conversations.stale.delete_message", { count: pendingStaleDelete?.affectedCount ?? 0 })}
              </DialogDescription>
            </DialogHeader>
            <DialogFooter className="flex-wrap gap-2">
              <Button type="button" variant="outline" disabled={staleActionBusy} onClick={() => setPendingStaleDelete(null)}>
                {t("conversations.stale.cancel")}
              </Button>
              <Button
                type="button"
                variant="secondary"
                disabled={staleActionBusy}
                onClick={() => void deleteBehindCheckpoint(false)}
                data-testid="stale-delete-only"
              >
                {t("conversations.stale.delete_only")}
              </Button>
              <Button
                type="button"
                variant="destructive"
                disabled={staleActionBusy}
                onClick={() => void deleteBehindCheckpoint(true)}
                data-testid="stale-delete-and-revoke"
              >
                {t("conversations.stale.delete_and_revoke")}
              </Button>
            </DialogFooter>
          </DialogContent>
        </Dialog>
        <Dialog open={pendingCascadeCheckpoint !== null} onOpenChange={(next) => !next && !staleActionBusy && setPendingCascadeCheckpoint(null)}>
          <DialogContent data-testid="context-record-cascade-dialog">
            <DialogHeader>
              <DialogTitle>{t("conversations.context_records.revoke_title")}</DialogTitle>
              <DialogDescription>
                {t("conversations.context_records.revoke_later_message", {
                  count: pendingCascadeCheckpoint?.laterCount ?? 0,
                })}
              </DialogDescription>
            </DialogHeader>
            <DialogFooter className="flex-wrap gap-2">
              <Button type="button" variant="outline" disabled={staleActionBusy} onClick={() => setPendingCascadeCheckpoint(null)}>
                {t("conversations.context_records.cancel")}
              </Button>
              <Button
                type="button"
                variant="secondary"
                disabled={staleActionBusy}
                onClick={() => {
                  if (!pendingCascadeCheckpoint || !activeId) return;
                  const current = pendingCascadeCheckpoint;
                  setStaleActionBusy(true);
                  void revokeContextRecord(activeId, current.nodeId, false)
                    .then(() => setPendingCascadeCheckpoint(pending => pending === current ? null : pending))
                    .catch((error) => toast.error(error instanceof Error ? error.message : String(error)))
                    .finally(() => setStaleActionBusy(false));
                }}
                data-testid="context-record-revoke-single"
              >
                {t("conversations.context_records.revoke_single")}
              </Button>
              <Button
                type="button"
                variant="destructive"
                disabled={staleActionBusy}
                onClick={() => {
                  if (!pendingCascadeCheckpoint || !activeId) return;
                  const current = pendingCascadeCheckpoint;
                  setStaleActionBusy(true);
                  void revokeContextRecord(activeId, current.nodeId, true)
                    .then(() => setPendingCascadeCheckpoint(pending => pending === current ? null : pending))
                    .catch((error) => toast.error(error instanceof Error ? error.message : String(error)))
                    .finally(() => setStaleActionBusy(false));
                }}
                data-testid="context-record-revoke-cascade"
              >
                {t("conversations.context_records.revoke_cascade")}
              </Button>
            </DialogFooter>
          </DialogContent>
        </Dialog>
        <Dialog
          open={pendingAttachedConfirm !== null}
          onOpenChange={(next) => !next && !attachedActionBusy && setPendingAttachedConfirm(null)}
        >
          <DialogContent data-testid="attached-send-confirm-dialog">
            <DialogHeader>
              <DialogTitle>{t("conversations.cli.attached_send_confirm_title")}</DialogTitle>
              <DialogDescription>
                {pendingAttachedConfirm?.reason || t("conversations.cli.attached_send_target_changed")}
              </DialogDescription>
              {expectedWorkspace && pendingAttachedConfirm && (
                <WorkspaceDestination before={pendingAttachedConfirm.workspace ?? null} target={expectedWorkspace} />
              )}
            </DialogHeader>
            <DialogFooter className="flex-wrap gap-2">
              <Button
                type="button"
                variant="outline"
                disabled={attachedActionBusy}
                onClick={() => setPendingAttachedConfirm(null)}
              >
                {t("conversations.stale.cancel")}
              </Button>
              <Button
                type="button"
                disabled={attachedActionBusy || !!binding}
                data-testid="attached-send-confirm-continue"
                onClick={() => {
                  if (!pendingAttachedConfirm) return;
                  void handleContinueAttachedSend(pendingAttachedConfirm, true);
                }}
              >
                {t(expectedWorkspace ? continueWorkspaceKey(pendingAttachedConfirm?.workspace, expectedWorkspace)
                  : "conversations.cli.attached_send_confirm_action")}
              </Button>
            </DialogFooter>
          </DialogContent>
        </Dialog>
        {(() => {
          const blockingAttached = pendingAttachedChoice?.attached;
          const changed = !!pendingAttachedChoice && blockedSendChanged(
            pendingAttachedChoice, draftKey, blockedDraft, attachedSend, expectedWorkspace, binding,
          );
          return (
            <Dialog
              open={pendingAttachedChoice !== null}
              onOpenChange={(next) => !next && !attachedActionBusy && setPendingAttachedChoice(null)}
            >
              <DialogContent data-testid="attached-send-blocking-dialog">
                <DialogHeader>
                  <DialogTitle>{t("conversations.cli.attached_send_blocking_title")}</DialogTitle>
                  <DialogDescription>
                    {t("conversations.cli.attached_send_blocking_body")}
                  </DialogDescription>
                  {pendingAttachedChoice?.answer === false && <p className="text-sm">{t("input:workspace.send_only")}</p>}
                  {expectedWorkspace && <WorkspaceDestination
                    before={changed ? pendingAttachedChoice?.target : undefined} target={expectedWorkspace} />}
                  {changed && <p role="alert" className="text-sm">{t("input:workspace.blocked_changed")}</p>}
                </DialogHeader>
                <DialogFooter className="flex-wrap gap-2">
                  <Button
                    type="button"
                    variant="outline"
                    disabled={attachedActionBusy}
                    onClick={() => setPendingAttachedChoice(null)}
                  >
                    {t("conversations.stale.cancel")}
                  </Button>
                  {blockingAttached?.canContinueWithConfirm && blockingAttached.holdReason !== "WAITING_SOURCE" ? (
                    <Button
                      type="button"
                      variant="secondary"
                      disabled={attachedActionBusy || !!binding || changed}
                      data-testid="attached-send-continue-original"
                      onClick={() => {
                        const target = blockingAttached;
                        setPendingAttachedChoice(null);
                        void handleContinueAttachedSend(target);
                      }}
                    >
                      {t("conversations.cli.attached_send_continue_original")}
                    </Button>
                  ) : null}
                  {blockingAttached?.messageId ? (
                    <Button
                      type="button"
                      disabled={attachedActionBusy || changed}
                      data-testid="attached-send-skip-and-send"
                      onClick={() => {
                        const choice = pendingAttachedChoice;
                        if (!choice) return;
                        setPendingAttachedChoice(null);
                        setAttachedActionBusy(true);
                        void handleSubmit(choice.answer, choice.previewToken, choice)
                          .catch((error) => toast.error(extractErrorMessage(error, t("conversations.cli.attached_send_cannot_exclude"))))
                          .finally(() => setAttachedActionBusy(false));
                      }}
                    >
                      {t("conversations.cli.attached_send_skip_and_send")}
                    </Button>
                  ) : null}
                </DialogFooter>
              </DialogContent>
            </Dialog>
          );
        })()}
      </div>
    </div>
  );

  // 聊天栏顶部的提示位（会话标题 · 助手 / 模型，或 CLI 徽标）：只占聊天栏宽度、一行高
  const cliDisplay = React.useMemo(
    () =>
      detail?.cliSession
        ? resolveCliSessionDisplay(detail.cliSession, scopedRuntime ? {
            ...scopedRuntime,
            currentModelId: scopedRuntime.runtime?.currentModelId,
            currentModeId: scopedRuntime.runtime?.currentModeId,
          } : cliRuntime, activeId)
        : null,
    [activeId, cliRuntime, scopedRuntime, detail?.cliSession],
  );
  const cliSession = cliDisplay?.session ?? null;
  const cliBusy = cliDisplay?.busy ?? false;
  const pickerAssistantId = isNewChat ? currentAssistantId : detail?.id === routeId ? detail?.assistantId : null;
  const hasHistory = !!detail?.messages.length;
  const picker: React.ComponentProps<typeof CliPicker> | undefined =
    canWorkspaces && pickerAssistantId ? {
      assistantId: pickerAssistantId,
      conversationId: activeId ?? undefined,
      agentId: effectiveAgent,
      hasHistory,
      disabled: resolvingCli || contextBusy || inputBusy || !!editingSession || cliBusy,
      permissionMode: cliSession?.permissionMode ?? (isNewChat ? homeCli.data?.permissionMode ?? undefined : undefined),
      freehand: effectiveFreehand,
      onConflict: handleCliConflict,
      revision: cliSnapshot?.revision ?? undefined,
      onSelect: (agentId, choices) => changeConversation(async draft => {
        const result = await api.post<{ conversationId: string }>("conversations/cli/select", {
          assistantId: pickerAssistantId,
          conversationId: activeId ?? undefined,
          expectedAgentId: effectiveAgent ?? "",
          ...cliExpectations(choices),
          freehand: selectsFreehand(choices, agentId),
          newChat: !activeId || hasHistory,
          agentId: agentId ?? "",
          ...draft,
        }, { retry: 0 });
        if (result.conversationId === activeId) stream.reconnect();
        return !activeId && agentId && agentId === effectiveAgent ? { ...result, configureCli: agentId } : result;
      }),
    } : undefined;
  const cliSummary = cliSession
    ? formatCliSessionSummary(cliSession, settings?.customCliAgents)
    : homeCliAgent ? (effectiveFreehand ? "Antigravity · Freehand" : resolveCliAgentName(homeCliAgent, settings?.customCliAgents)) : null;
  const modelLabel =
    !effectiveAgent && !resolvingCli && currentModel && currentProvider
      ? `${getAssistantDisplayName(currentAssistant)} / ${selected.cli ? selected.label : getModelDisplayName(currentModel.displayName, currentModel.modelId)} (${currentProvider.name})`
      : null;
  const headerSubtitle = cliSummary ?? modelLabel;
  const draftTitle = useChatInputStore(state => state.drafts[homeDraftId]?.title);
  const title = isNewChat ? draftTitle : (detail?.title ?? activeConversation?.title);
  const fallback = isNewChat ? t("conversations.header.new_conversation") : t("common:conversation_sidebar.unnamed_conversation");
  const chatTitle = title || fallback;
  const chatPane = (
    <div className="flex min-h-0 flex-1 flex-col">
      <div className="flex h-[45px] shrink-0 items-center gap-1 border-b px-1.5" data-testid="chat-header">
        <SidebarTrigger className="size-7" />
        <div
          className="rk-chat-heading @container/heading flex min-w-0 flex-1 items-center gap-2 text-xs"
          title={headerSubtitle ? `${chatTitle}\n${headerSubtitle}` : chatTitle}
        >
          <ChatTitle key={activeId ?? homeDraftId} title={title ?? ""} fallback={fallback} cli={!!picker || !!effectiveAgent}
            disabled={changing || (!activeId && !currentAssistantId)}
            onSave={async next => {
              if (activeId) await handleUpdateConversationTitle(activeId, next);
              else useChatInputStore.getState().setDraftTitle(homeDraftId, next);
            }} />
          {cliSession && activeId ? (
            <CliSessionBadge
              key={`${activeId}:${cliSession.agentId}`}
              picker={picker}
              onExit={() => changeConversation(async () => {
                const latest = cliSnapshot ?? await fetchCliRuntime(activeId);
                if (latest.agentId && latest.agentId !== cliSession.agentId) {
                  stream.reconnect();
                  throw new Error(t("conversations.cli.picker_changed"));
                }
                await updateConversationCli(activeId, { agentId: null, expectedFreehand: effectiveFreehand, expectedRevision: latest.revision ?? undefined });
                if (stream.getSnapshot().detail?.cliSession) stream.reconnect();
                return { conversationId: activeId };
              })}
              snapshot={cliSnapshot}
              shortcut={cliShortcut}
              onRefresh={() => void runtimeQuery.refetch()}
              onCompact={async (review) => { await compactCli(review, { expectedWorkspace }); }}
              onRecords={() => setContextTarget({ tab: effectiveFreehand ? "preview" : "records" })}
              cliSession={cliSession}
              customCliAgents={settings?.customCliAgents}
              conversationId={activeId}
              busy={changing || cliBusy || compressRunning || compressState?.status === "awaiting_review"}
              onControlError={setCliControlError}
            />
          ) : <>
            {modelLabel && <span className="min-w-0 truncate text-muted-foreground/70 @max-[14rem]/heading:hidden">{modelLabel}</span>}
            {picker && (
              <Popover key={activeId ?? homeDraftId}>
                <PopoverTrigger asChild>
                  <Button
                    type="button" size="xs" variant={homeCliAgent ? "secondary" : "ghost"}
                    data-testid="cli-picker-trigger"
                    className="h-7 shrink-0 gap-1 px-1.5 @min-[12rem]/heading:max-w-52 @min-[12rem]/heading:shrink"
                    title={t("conversations.cli.picker_trigger")}
                    aria-label={[t("conversations.cli.picker_trigger"), cliSummary].filter(Boolean).join(" · ")}
                  >
                    {changing || (resolvingCli && homeCli.isFetching)
                      ? <Loader2 className="size-3.5 shrink-0 animate-spin" />
                      : <Terminal className="size-3.5 shrink-0" />}
                    <span className="hidden truncate @min-[12rem]/heading:inline">{cliSummary ?? "CLI"}</span>
                  </Button>
                </PopoverTrigger>
                <PopoverContent align="start" className="max-h-[min(78dvh,var(--radix-popover-content-available-height))] w-80 max-w-[94vw] space-y-2 overflow-y-auto p-3">
                  <div className="text-sm font-medium">{t("conversations.cli.picker_title")}</div>
                  <CliPicker {...picker} />
                </PopoverContent>
              </Popover>
            )}
          </>}
        </div>
        {canWork ? <WorkToggle work={work} /> : null}
        {canBoard ? <BoardToggle controller={board} /> : null}
        {canCompanion ? <CompanionToggle controller={companion} /> : null}
        {canCollaboration && isNewChat && currentAssistantId && (!effectiveAgent || effectiveAgent === "builtin:agy") && (
          <Popover key={homeDraftId}>
            <PopoverTrigger asChild>
              <Button type="button" variant="ghost" size="icon-sm"
                disabled={!draftKey || changing || inputBusy || resolvingCli}
                title={t("common:chat_core.workspace_collaboration_title")} aria-label={t("common:chat_core.workspace_collaboration_title")}>
                <UsersRound />
              </Button>
            </PopoverTrigger>
            <PopoverContent align="end" className="w-80 max-w-[94vw] space-y-2 p-3">
              <NewConversationDelegation assistantId={currentAssistantId} start={edit => changeConversation(
                draft => api.post("conversations/collaboration/subagents", {
                  expectedAssistantId: currentAssistantId, ...draft, ...edit,
                }, { retry: 0 }),
              )} />
            </PopoverContent>
          </Popover>
        )}
        {isMobile && workspaceId ? (
          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            aria-label={t("conversations.header.open_workspace")}
            title={t("conversations.header.open_workspace")}
            onClick={() => setWorkspaceDrawerOpen(true)}
          >
            <Folder className="size-4" />
          </Button>
        ) : null}
        {detail ? (
          <ConversationSettingsMenu
            key={detail.id}
            conversation={detail}
            assistant={
              settings?.assistants.find((item) => item.id === detail.assistantId) ?? null
            }
            workspaceId={
              expectedWorkspace?.workspaceId
              ?? (detail.workspaceTarget ? detail.workspaceTarget.workspaceId : settings?.assistants.find((item) => item.id === detail.assistantId)?.workspaceId)
              ?? null
            }
            canClearContext={(() => {
              const nodes = detail.messages ?? [];
              if (nodes.length === 0) return false;
              const lastNode = nodes[nodes.length - 1];
              const lastMsg = lastNode.messages[lastNode.selectIndex] ?? lastNode.messages[0];
              if (!lastMsg?.isContextCheckpoint) return true;
              const isClear =
                lastMsg.checkpointMeta?.kind === "clear" ||
                !lastMsg.parts.some((p) => p.type === "text" && p.text.trim());
              return !isClear;
            })()}
            onOpenCompress={canCompression ? (effectiveFreehand ? () => setContextTarget({ tab: "preview" }) : openContextCompression) : undefined}
            onMaterials={canCompanion ? companion.openMaterials : undefined}
            onOpenContextRecords={contextAvailable ? () => setContextTarget({ tab: "records" }) : undefined}
            onOpenContextUsage={contextAvailable ? () => setContextTarget({ tab: "preview" }) : undefined}
            onClearContext={contextAvailable ? () => setClearConfirmOpen(true) : undefined}
          />
        ) : null}
      </div>
      {cliControlError ? (
        <div
          role="alert"
          data-testid="cli-control-error-banner"
          className="flex items-center justify-between gap-2 border-b border-destructive/20 bg-destructive/10 px-3 py-1.5 text-xs text-destructive"
        >
          <span className="min-w-0 flex-1 truncate">{cliControlError}</span>
          <button
            type="button"
            aria-label={t("common:actions.close")}
            onClick={() => setCliControlError(null)}
            className="shrink-0 rounded p-0.5 hover:bg-destructive/15"
          >
            <X className="size-3.5" />
          </button>
        </div>
      ) : null}
      <WorkContactContext.Provider value={work}>
      <BackgroundTasksContext.Provider value={backgroundTasks}>
      <OpenWorkingCopyContext.Provider value={openWorkingCopy}>
      <ContextDisplayToggleContext.Provider value={contextDisplayToggle}>
      <CompanionFrame
        progress={canWork ? <WorkProgress work={work} /> : null}
        controller={companion}
        assistantId={detail?.assistantId}
        onOpenBoard={canBoard && board.board ? () => board.setPaneOpen(true) : undefined}
      >
        {chatContent}
      </CompanionFrame>
      </ContextDisplayToggleContext.Provider>
      </OpenWorkingCopyContext.Provider>
      </BackgroundTasksContext.Provider>
      </WorkContactContext.Provider>
    </div>
  );

  // Keep WorkPanel out of the initial chat chunk until the user opens it; once
  // opened, preserve its mounted state so open sub-dialogs and drafts stay intact.
  const [workPanelMounted, setWorkPanelMounted] = React.useState(false);
  React.useEffect(() => {
    if (work.tab || work.preview) {
      setWorkPanelMounted(true);
    }
  }, [work.tab, work.preview]);

  // Preload board i18n bundles once a board is active or opened so toasts and layers stay flicker-free.
  React.useEffect(() => {
    if (canBoard && (board.board || board.paneOpen || board.tool)) {
      void ensureI18nNamespaces(BOARD_I18N_NAMESPACES);
    }
  }, [canBoard, board.board, board.paneOpen, board.tool]);

  return (
    <WorkspaceImageProvider value={workspaceImages}>
    <SidebarProvider
      open={sidebarOpen}
      onOpenChange={handleSidebarOpenChange}
      className="h-svh overflow-hidden"
      style={CONVERSATION_SIDEBAR_STYLE}
    >
      {canWork && (workPanelMounted || Boolean(work.tab || work.preview)) ? (
        <LazyBoundary>
          <WorkPanel
            work={work}
            onLocate={handleSelect}
            chats={conversations}
            companion={companion}
            onInsertMainDraft={handleWorkInsertMainDraft}
            onUndoMainDraft={handleWorkUndoMainDraft}
          />
        </LazyBoundary>
      ) : null}
      <ConversationSidebar
        conversations={conversations}
        activeId={activeId}
        loading={loading}
        error={error}
        hasMore={hasMore}
        loadMore={loadMore}
        userName={
          settings?.displaySetting.userNickname?.trim() || t("conversations.user.default_name")
        }
        userAvatar={settings?.displaySetting.userAvatar}
        assistants={assistants}
        assistantTags={settings?.assistantTags ?? []}
        currentAssistantId={currentAssistantId}
        onSelect={handleSelect}
        onAssistantChange={handleAssistantChange}
        onPin={handleTogglePinConversation}
        onRegenerateTitle={handleRegenerateConversationTitle}
        onMoveToAssistant={handleMoveConversation}
        onUpdateTitle={handleUpdateConversationTitle}
        onDelete={handleDeleteConversation}
        onCreateConversation={handleCreateConversation}
        webAuthEnabled={settings?.webServerJwtEnabled === true}
        folders={folders}
        selectedFolderId={selectedFolderId}
        onSelectFolder={handleSelectFolder}
        onCreateFolder={handleCreateFolder}
        onRenameFolder={handleRenameFolder}
        onDeleteFolder={handleDeleteFolder}
        onMoveToFolder={handleMoveConversationToFolder}
        onStartCharacterChat={canTavern ? handleStartCharacterChat : undefined}
      />
      <SidebarInset className="flex min-h-svh flex-col overflow-hidden">
        {!isMobile ? (
          <ResizablePanelGroup
            orientation="horizontal"
            className="min-h-0 flex-1"
            groupRef={panelGroupRef}
            onLayoutChanged={handlePanelLayoutChanged}
          >
            <ResizablePanel
              id="chat"
              defaultSize={workspaceId ? "50%" : "100%"}
              minSize="20%"
              className="flex min-h-0 flex-col"
            >
              {chatPane}
            </ResizablePanel>
            {showWorkbenchPanel && panel ? (
              <>
                <ResizableHandle withHandle />
                <ResizablePanel
                  id="workbench"
                  defaultSize="36%"
                  minSize="20%"
                  className="flex min-h-0 flex-col"
                >
                  <LazyBoundary fallback={<LazyLoadingFallback />}>
                    <WorkbenchHost panel={panel} onClose={closePanel} className="border-l-0" />
                  </LazyBoundary>
                </ResizablePanel>
              </>
            ) : null}
            {showBoardSplitPanel ? (
              <>
                <ResizableHandle withHandle />
                <ResizablePanel
                  id="board"
                  defaultSize={`${boardDefaultShare}%`}
                  minSize="22%"
                  className="flex min-h-0 flex-col border-l"
                >
                  <LazyBoundary
                    namespaces={BOARD_I18N_NAMESPACES}
                    fallback={<LazyLoadingFallback />}
                  >
                    <BoardPaneContent
                      controller={board}
                      canFullscreen
                      onMaintain={
                        companion.data
                          ? () =>
                              void companion.submit({
                                action: "board",
                                text: t("companion.defaultBoardTask"),
                              })
                          : undefined
                      }
                      onStopMaintain={
                        companion.data
                          ? () => void companion.submit({ action: "stop" })
                          : undefined
                      }
                      maintainBusy={companion.busy}
                    />
                  </LazyBoundary>
                </ResizablePanel>
              </>
            ) : null}
            {workspaceId ? (
              <>
                <ResizableHandle withHandle />
                <ResizablePanel
                  id="workspace"
                  defaultSize="50%"
                  minSize="20%"
                  className="flex min-h-0 flex-col"
                >
                  <div ref={attachDesktopWorkspace} className="h-full min-h-0 overflow-hidden border-l" />
                </ResizablePanel>
                <ResizableHandle
                  withHandle
                  className={cn(!focusActive && "pointer-events-none opacity-0")}
                />
                <ResizablePanel
                  id="focus-list"
                  defaultSize="0%"
                  minSize="14%"
                  collapsible
                  collapsedSize={0}
                  className="flex min-h-0 flex-col"
                >
                  <div
                    ref={setFocusListEl}
                    data-testid="focus-list-panel"
                    className={cn("h-full min-h-0 overflow-hidden", focusActive && "border-l")}
                  />
                </ResizablePanel>
              </>
            ) : null}
          </ResizablePanelGroup>
        ) : (
          chatPane
        )}

        {focusActive && panel ? (
          <Sheet
            open
            onOpenChange={(open) => {
              if (!open) closePanel();
            }}
          >
            <SheetContent side="right" showCloseButton={false} className="w-[min(760px,90vw)] p-0 sm:max-w-none">
              <SheetTitle className="sr-only">{t("conversations.header.open_workspace")}</SheetTitle>
              <LazyBoundary fallback={<LazyLoadingFallback />}>
                <WorkbenchHost panel={panel} onClose={closePanel} className="border-l-0" />
              </LazyBoundary>
            </SheetContent>
          </Sheet>
        ) : null}

        {isMobile && panel ? (
          <Drawer
            open={hasWorkbenchPanel}
            onOpenChange={(open) => {
              if (!open) {
                closePanel();
              }
            }}
            direction="bottom"
          >
            <DrawerContent className="h-[85vh] max-h-[85vh]">
              <DrawerTitle className="sr-only">{panel.title}</DrawerTitle>
              <LazyBoundary fallback={<LazyLoadingFallback />}>
                <WorkbenchHost panel={panel} onClose={closePanel} className="border-l-0" />
              </LazyBoundary>
            </DrawerContent>
          </Drawer>
        ) : null}

        {workspaceId && workspaceHost ? createPortal(
          <LazyBoundary
            resetKey={workspaceId}
            namespaces={WORKSPACE_CHAT_I18N_NAMESPACES}
            fallback={<LazyLoadingFallback />}
          >
            <WorkspaceChatPanel
              key={workspaceId}
              workspaceId={workspaceId}
              workspaceIds={configuredWorkspaceIds}
              onSelectWorkspace={handleSelectBrowsingWorkspace}
              focus={focusActive}
              compact={isMobile}
              listContainer={focusListEl}
              onFocusChange={isMobile ? undefined : setFocusMode}
              onSplitChange={setWorkspaceSplit}
            />
          </LazyBoundary>,
          workspaceHost,
        ) : null}
        {isMobile && workspaceId ? (
          <Drawer
            open={workspaceDrawerOpen}
            onOpenChange={setWorkspaceDrawerOpen}
            direction="bottom"
          >
            <DrawerContent className="h-[92svh] max-h-[92svh]">
              <DrawerTitle className="sr-only">
                {t("conversations.header.open_workspace")}
              </DrawerTitle>
              <div ref={attachWorkspace} className="min-h-0 flex-1 overflow-hidden" />
            </DrawerContent>
          </Drawer>
        ) : null}
        {showBoardSheet && board.board && board.paneOpen ? (
          <LazyBoundary namespaces={BOARD_I18N_NAMESPACES}>
            <BoardPaneSheet
              controller={board}
              onMaintain={
                companion.data
                  ? () =>
                      void companion.submit({
                        action: "board",
                        text: t("companion.defaultBoardTask"),
                      })
                  : undefined
              }
              onStopMaintain={
                companion.data
                  ? () => void companion.submit({ action: "stop" })
                  : undefined
              }
              maintainBusy={companion.busy}
            />
          </LazyBoundary>
        ) : null}

        {board.board && board.paneOpen && board.fullscreen ? (
          <LazyBoundary namespaces={BOARD_I18N_NAMESPACES}>
            <BoardFullscreenOverlay
              controller={board}
              onMaintain={
                companion.data
                  ? () =>
                      void companion.submit({
                        action: "board",
                        text: t("companion.defaultBoardTask"),
                      })
                  : undefined
              }
              onStopMaintain={
                companion.data
                  ? () => void companion.submit({ action: "stop" })
                  : undefined
              }
              maintainBusy={companion.busy}
            />
          </LazyBoundary>
        ) : null}

        {board.board && board.floatPanelId ? (
          <LazyBoundary namespaces={BOARD_I18N_NAMESPACES}>
            <BoardFloatWindow controller={board} isMobile={isMobile || showBoardSheet} />
          </LazyBoundary>
        ) : null}
        {board.tool ? (
          <LazyBoundary namespaces={BOARD_I18N_NAMESPACES}>
            <BoardTools controller={board} />
          </LazyBoundary>
        ) : null}
        {board.activeEntity ? (
          <LazyBoundary namespaces={BOARD_I18N_NAMESPACES}>
            <BoardEntityDossier controller={board} />
          </LazyBoundary>
        ) : null}
        {board.activeLightbox ? (
          <LazyBoundary namespaces={BOARD_I18N_NAMESPACES}>
            <BoardLightbox controller={board} />
          </LazyBoundary>
        ) : null}
        {board.pendingLink ? (
          <LazyBoundary namespaces={BOARD_I18N_NAMESPACES}>
            <BoardLinkDialog controller={board} />
          </LazyBoundary>
        ) : null}
      </SidebarInset>
    </SidebarProvider>
    </WorkspaceImageProvider>
  );
}
