import { v4 as uuidv4 } from "uuid";
import { PreviousDrafts } from "~/components/previous-drafts";
import { isCliModel } from "~/lib/cli-models";
import { newTask, discardTask, type LongInputDelivery, type LongProgress } from "@overlay/lib/translator";
import { InputDeliveryNotice, LongProgressView } from "@overlay/components/workspace/long-progress";
import { AppearanceIcon, type IconSlot } from "~/components/appearance-icon";
import * as React from "react";
import { useMutation } from "@tanstack/react-query";

import {
  ArrowUp,
  Check,
  File,
  FileDown,
  Image,
  LoaderCircle,
  MessageSquarePlus,
  MessageSquareText,
  Mic,
  Plus,
  Square,
  Undo2,
  Video,
  WandSparkles,
  X,
} from "lucide-react";
import { flushSync } from "react-dom";
import { useTranslation } from "react-i18next";
import { useNavigate } from "react-router";
import { toast } from "sonner";

import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import { sendOnEnterSetting } from "~/hooks/use-submit-key";
import { LazyBoundary } from "~/components/lazy-boundary";
import { useCurrentModel } from "~/hooks/use-current-model";
import { useCodexControls, CodexNotice } from "./codex-controls";
import { ModelList } from "~/components/input/model-list";
import { ReasoningPickerButton } from "~/components/input/reasoning-picker";
import { SearchPickerButton } from "~/components/input/search-picker";
import { McpPickerButton } from "~/components/input/mcp-picker";
import { QuickMessageButton } from "~/components/input/quick-message-button";
import { ExtensionPickerButton } from "~/components/input/extension-picker";
import { WorkspacePickerButton, WorkspaceTerminalButton } from "~/components/input/workspace-picker";
import { useWorkspaceBinding } from "~/lib/workspace-binding";
import { TavernButtons } from "@overlay/components/tavern/tavern-scripts";
import { TavernPickerButton } from "~/components/input/tavern-picker";
import { useChatInputStore, useSettingsStore } from "~/stores";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogFooter, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { Popover, PopoverContent, PopoverTrigger } from "~/components/ui/popover";
import { Textarea } from "~/components/ui/textarea";
import { resolveFileUrl } from "~/lib/files";
import { cn } from "~/lib/utils";
import type { DraftEntry, InsertDraft, StoppedQuote } from "~/lib/draft-insertion";
import { createLongPress } from "@overlay/lib/long-press";
import { useStopPress } from "~/hooks/use-work";
import { updateQubaguConfig } from "@overlay/lib/qubagu";

const FileManagerPickDialog = React.lazy(() =>
  import("@overlay/components/file-manager/file-manager-pick-dialog").then((m) => ({
    default: m.FileManagerPickDialog,
  })),
);
const AssistantQuickConfigDialog = React.lazy(() =>
  import("./assistant-quick-config").then((m) => ({
    default: m.AssistantQuickConfigDialog,
  })),
);
const FILE_MANAGER_PICK_I18N_NAMESPACES = ["fileManager", "workspace", "settings"] as const;
const TAVERN_QUICK_I18N_NAMESPACES = ["tavern", "settings"] as const;
import { useWorkspaceFileCompletion } from "@overlay/hooks/use-workspace-file-completion";
import { WorkspaceCompletionPopup } from "@overlay/components/input/workspace-completion-popup";
import {
  formatCacheWarmCountdown,
  updateCacheKeepAlive,
  type CacheWarmState,
} from "@overlay/lib/cache-keep-alive";
import {
  createPromptPolishController,
  replaceTextareaWithUndo,
  resolvePromptPolishModel,
  streamPromptPolish,
  type PromptPolishState,
} from "@overlay/lib/prompt-polish";
import { formatBytes } from "@overlay/lib/storage-utils";
import { getModelDisplayName } from "~/lib/display";
import { hasCapability } from "~/lib/runtime-capabilities";
import {
  cliCompactInput,
  cliPanelSection,
  cliSuggestions,
  type CliPanelSection,
  type CliRuntimeSnapshot,
  isUnsupportedWebCliInput,
  parseCliInput,
  restartConversationCli,
  runConversationCliShell,
} from "~/lib/cli";
import api from "~/services/api";
import type { ConversationDto, ImagePart, ImageSend, UIMessagePart, UploadedFileDto, UploadFilesResponseDto } from "~/types";

export { isUnsupportedWebCliInput, parseCliInput };

export function shouldSubmitChatInputOnKeyDown(
  event: {
    key: string;
    ctrlKey: boolean;
    metaKey: boolean;
    altKey: boolean;
    shiftKey: boolean;
    isComposing?: boolean;
    keyCode?: number;
  },
  sendOnEnter: boolean | null,
): boolean {
  if (event.isComposing || event.keyCode === 229) return false;
  if (event.key !== "Enter") return false;
  const modSend = (event.ctrlKey || event.metaKey) && !event.altKey;
  if (modSend) return true;
  if (sendOnEnter == null) return false;
  return sendOnEnter ? !event.shiftKey : event.shiftKey;
}

export interface ChatInputProps {
  quoteRef?: React.Ref<(text: string) => void>;
  insertDraftRef?: React.Ref<InsertDraft>;
  value: string;
  attachments: UIMessagePart[];
  notes?: React.ReactNode;
  hasNotes?: boolean;
  suggestions?: string[];
  conversation?: ConversationDto | null;
  homeCliAgentId?: string | null;
  freehandAgy?: boolean;
  resolvingCli?: boolean;
  onBusyChange?: (busy: boolean) => void;
  cliSnapshot?: CliRuntimeSnapshot | null;
  onOpenCliSection?: (section: CliPanelSection) => void;
  onCliCompact?: (review: boolean, followUp: string, fileIds: number[]) => Promise<boolean>;
  draftKey?: string | null;
  reserveScriptChat?: () => string;
  ready?: boolean;
  disabled?: boolean;
  isGenerating?: boolean;
  pureText?: boolean;
  cacheWarm?: CacheWarmState | null;
  isEditing?: boolean;
  hasOtherEditText?: boolean;
  onValueChange: (value: string) => void;
  onAddParts: (parts: UIMessagePart[]) => void | boolean;
  shouldDeleteFileOnRemove?: (part: UIMessagePart) => boolean;
  onRemovePart: (index: number, part: UIMessagePart) => Promise<void> | void;
  onSend: () => Promise<void> | void;
  /** Secondary send: enqueue the message without triggering a generation. */
  onSendNoAnswer?: () => Promise<void> | void;
  companion?: { label: string; disabled: boolean; send: () => Promise<void> };
  onStop?: () => Promise<void> | void;
  stopTree?: { key: string; preview?: () => void };
  onCancelEdit?: () => void;
  onExportConversation?: (includeReasoning: boolean) => void | Promise<void>;
  exportingConversation?: boolean;
  /** Opens the compress-history dialog; absent when not applicable. */
  onCompressConversation?: () => void;
  /** Opens the context-usage breakdown dialog; absent when not applicable. */
  onOpenContextBreakdown?: () => void;
  onSendDraftToPhone?: () => void;
  onConversationCreated?: (conversation: ConversationDto) => void;
  folderId?: string | null;
  initialTitle?: string | null;
  /**
   * Desktop chat pane: size the toolbar by the pane's own width (container queries) instead of
   * the viewport, so a narrow resizable pane wraps the send cluster to a second row rather than
   * squeezing the tool icons into a column. Mobile keeps the viewport-based single row.
   */
  adaptiveToolbar?: boolean;
  className?: string;
}

const IMAGE_UPLOAD_ACCEPT = "image/*";
const MORE_TILE_CLASS = "h-auto min-h-20 flex-col gap-2 rounded-xl bg-muted px-1 py-3 text-xs font-normal hover:bg-accent";

/**
 * A tile of the + menu. Tap runs [onClick]; long-press or right-click opens [onOpenSettings] when given.
 * With [checked] it is a switch tile and is highlighted while on.
 */
function MoreTile({
  icon,
  label,
  testId,
  disabled,
  checked,
  onClick,
  onOpenSettings,
}: {
  icon: IconSlot;
  label: string;
  testId: string;
  disabled: boolean;
  checked?: boolean;
  onClick: () => void;
  onOpenSettings?: () => void;
}) {
  const callbacks = React.useRef({ onClick, onLongPress: onOpenSettings ?? onClick });
  callbacks.current = { onClick, onLongPress: onOpenSettings ?? onClick };
  const press = React.useMemo(() => createLongPress(() => callbacks.current), []);
  React.useEffect(() => press.cancel, [press]);
  React.useEffect(() => { if (disabled) press.cancel(); }, [disabled, press]);

  return (
    <Button
      type="button"
      role={checked === undefined ? undefined : "switch"}
      aria-checked={checked}
      data-testid={testId}
      variant="ghost"
      disabled={disabled}
      className={cn(MORE_TILE_CLASS, checked && "bg-primary/10 text-primary hover:bg-primary/15")}
      onPointerDown={(event) => {
        event.currentTarget.setPointerCapture(event.pointerId);
        press.down(event);
      }}
      onPointerMove={(event) => press.move(event)}
      onPointerUp={() => press.up()}
      onPointerCancel={() => press.cancel()}
      onLostPointerCapture={() => press.cancel()}
      onClick={(event) => { if (event.detail === 0) onClick(); }}
      onContextMenu={(event) => {
        if (!onOpenSettings) return;
        event.preventDefault();
        press.cancel();
        onOpenSettings();
      }}
    >
      <AppearanceIcon slot={icon} className="size-6" />
      <span className="max-w-full truncate">{label}</span>
    </Button>
  );
}

/** A + menu tile that switches a global setting: tap toggles, long-press or right-click opens its settings page. */
function SettingToggleTile({
  enabled,
  update,
  icon,
  label,
  testId,
  disabled,
  onOpenSettings,
}: {
  enabled: boolean;
  update: (next: boolean) => Promise<unknown>;
  icon: IconSlot;
  label: string;
  testId: string;
  disabled: boolean;
  onOpenSettings: () => void;
}) {
  const mutation = useMutation({
    mutationFn: update,
    onError: (error) => toast.error(error instanceof Error ? error.message : String(error)),
  });
  const busy = disabled || mutation.isPending;
  return (
    <MoreTile
      icon={icon}
      label={label}
      testId={testId}
      disabled={busy}
      checked={enabled}
      onClick={() => { if (!busy) mutation.mutate(!enabled); }}
      onOpenSettings={onOpenSettings}
    />
  );
}

function CacheKeepAliveTile({ disabled, onOpenSettings }: { disabled: boolean; onOpenSettings: () => void }) {
  const { t } = useTranslation("input");
  const enabled = useSettingsStore((state) => state.settings?.cacheKeepAliveConfig?.enabled ?? false);
  return (
    <SettingToggleTile
      enabled={enabled}
      update={(next) => updateCacheKeepAlive({ enabled: next })}
      icon="tool/cache"
      label={t("chat.cache_warm_menu")}
      testId="chat-more-cache-keep-alive"
      disabled={disabled}
      onOpenSettings={onOpenSettings}
    />
  );
}

function QubaguTile({ disabled, onOpenSettings }: { disabled: boolean; onOpenSettings: () => void }) {
  const { t } = useTranslation("input");
  const enabled = useSettingsStore((state) => state.settings?.qubagu?.enabled ?? false);
  return (
    <SettingToggleTile
      enabled={enabled}
      update={(next) =>
        updateQubaguConfig({ enabled: next }).then((response) => {
          if (next && !response.config.merge && !response.config.packs.some((pack) => pack.enabled && pack.rules.some((rule) => rule.enabled))) {
            toast.info(t("chat.qubagu_no_rules"));
          }
        })
      }
      icon="tool/qubagu"
      label={t("chat.qubagu_menu")}
      testId="chat-more-qubagu"
      disabled={disabled}
      onOpenSettings={onOpenSettings}
    />
  );
}

const LEGACY_OFFICE_HINTS = {
  "application/msword": "chat.legacy_word_hint",
  "application/vnd.ms-excel": "chat.legacy_excel_hint",
} as const;
const ALLOWED_DOCUMENT_MIMES = new Set([
  ...Object.keys(LEGACY_OFFICE_HINTS),
  "application/pdf",
  "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
  "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
  "application/vnd.ms-powerpoint",
  "application/vnd.openxmlformats-officedocument.presentationml.presentation",
]);

async function detectUploadFile(file: globalThis.File): Promise<string | undefined> {
  if (!file.size) return;
  const header = new Uint8Array(await file.slice(0, 4100).arrayBuffer());
  // Dynamic import: file-type pulls a large signature table, only needed on upload.
  const { fileTypeFromBlob, fileTypeFromBuffer } = await import("file-type");
  // Office ZIP entries can extend past the signature buffer. Let the detector seek in the file.
  const zip = header[0] === 0x50 && header[1] === 0x4b && header[2] === 0x03 && header[3] === 0x04;
  const detected = zip ? await fileTypeFromBlob(file) : await fileTypeFromBuffer(header);
  // 无特征文本用 text/plain，避免操作系统将 CSV 标成 Excel、将 .ts 标成视频。
  return detected?.mime ?? (zip ? undefined : "text/plain");
}

function isAttachmentMime(mime: string) {
  return mime === "text/plain" || mime.startsWith("image/") || mime.startsWith("video/") ||
    mime.startsWith("audio/") || ALLOWED_DOCUMENT_MIMES.has(mime);
}

// Compression to return to after switching an image to its original, by url.
const compressedSends = new Map<string, ImageSend>();

/** Turns uploads into message parts, asking once for all images that need a choice. */
export async function toMessageParts(
  files: UploadedFileDto[],
  askCompress: (images: UploadedFileDto[]) => Promise<boolean>,
): Promise<UIMessagePart[]> {
  const asking = files.filter((file) => file.image && !file.image.send);
  const compress = asking.length > 0 && await askCompress(asking);
  return files.map((file) => {
    const part = toMessagePart(file);
    if (part.type !== "image" || !file.image) return part;
    const { send, original, compressed, before } = file.image;
    if (before) compressedSends.set(file.url, compressed);
    return { ...part, send: send ?? (compress ? compressed : original) };
  });
}

/** The other way to send this image; undefined when there is nothing to switch. */
export function otherImageSend({ url, send }: ImagePart): ImageSend | undefined {
  return send?.compression ? { ...send, compression: null } : compressedSends.get(url);
}

function toMessagePart(file: UploadedFileDto): UIMessagePart {
  if (file.mime.startsWith("image/")) {
    return {
      type: "image",
      url: file.url,
      metadata: { fileId: file.id },
    };
  }

  if (file.mime.startsWith("video/")) {
    return {
      type: "video",
      url: file.url,
      metadata: { fileId: file.id },
    };
  }

  if (file.mime.startsWith("audio/")) {
    return {
      type: "audio",
      url: file.url,
      metadata: { fileId: file.id },
    };
  }

  return {
    type: "document",
    url: file.url,
    fileName: file.fileName,
    mime: file.mime,
    metadata: { fileId: file.id },
  };
}

interface ImageSendRequest {
  images: UploadedFileDto[];
  choose: (compress: boolean) => void;
}

/** Asks how to send oversized images. Closing the dialog, or leaving the chat page, compresses. */
function useImageSendChoice() {
  const { t } = useTranslation("input");
  const [requests, setRequests] = React.useState<ImageSendRequest[]>([]);
  const pending = React.useRef<Set<ImageSendRequest> | null>(null);
  React.useEffect(() => {
    const open = new Set<ImageSendRequest>();
    pending.current = open;
    return () => {
      pending.current = null;
      for (const request of open) request.choose(true);
    };
  }, []);
  const askCompress = React.useCallback((images: UploadedFileDto[]) => new Promise<boolean>((resolve) => {
    const open = pending.current;
    if (!open) return resolve(true);
    const request: ImageSendRequest = {
      images,
      choose: (compress) => {
        open.delete(request);
        setRequests([...open]);
        resolve(compress);
      },
    };
    open.add(request);
    setRequests([...open]);
  }), []);
  const choose = (compress: boolean) => {
    for (const request of requests) request.choose(compress);
  };

  const dialog = (
    <Dialog open={requests.length > 0} onOpenChange={(open) => { if (!open) choose(true); }}>
      <DialogContent className="sm:max-w-sm" aria-describedby={undefined}>
        <DialogHeader>
          <DialogTitle>{t("chat.image_send_ask_title")}</DialogTitle>
        </DialogHeader>
        <ul className="max-h-80 space-y-2.5 overflow-y-auto">
          {requests.flatMap((request) => request.images).map(({ id, url, image }) => (
            <li key={id} className="flex items-center gap-2.5">
              <img alt="" className="size-11 shrink-0 rounded-lg object-cover" src={resolveFileUrl(url)} />
              <div className="min-w-0">
                {image?.before && <p className="text-sm">{t("chat.image_send_ask_before", {
                  width: image.before.width, height: image.before.height, size: formatBytes(image.before.bytes),
                })}</p>}
                {image?.after && <p className="text-xs text-muted-foreground">{t("chat.image_send_ask_after", {
                  width: image.after.width, height: image.after.height, size: formatBytes(image.after.bytes),
                })}</p>}
              </div>
            </li>
          ))}
        </ul>
        <DialogFooter>
          <Button type="button" variant="outline" onClick={() => choose(false)}>{t("chat.image_send_original")}</Button>
          <Button type="button" autoFocus onClick={() => choose(true)}>{t("chat.image_send_compress")}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
  return { askCompress, dialog };
}

function partLabel(part: UIMessagePart, t: (key: string) => string): string {
  switch (part.type) {
    case "document":
      return part.fileName;
    case "image":
      return t("chat.attachment_image");
    case "video":
      return t("chat.attachment_video");
    case "audio":
      return t("chat.attachment_audio");
    default:
      return t("chat.attachment_file");
  }
}

function partIcon(part: UIMessagePart) {
  switch (part.type) {
    case "image":
      return <AppearanceIcon slot="tool/image" fallback={Image} className="size-3.5" />;
    case "video":
      return <Video className="size-3.5" />;
    case "audio":
      return <Mic className="size-3.5" />;
    default:
      return <AppearanceIcon slot="tool/file_text" fallback={File} className="size-3.5" />;
  }
}

function getPartFileId(part: UIMessagePart): number | null {
  const value = part.metadata?.fileId;
  return typeof value === "number" ? value : null;
}

function hasFilesInDataTransfer(dataTransfer: DataTransfer | null): boolean {
  if (!dataTransfer) return false;
  if (dataTransfer.files.length > 0) return true;
  return Array.from(dataTransfer.items).some((item) => item.kind === "file");
}

export interface ScrollMenuItemTarget {
  getBoundingClientRect(): { top: number; bottom: number; height: number };
}

export interface ScrollMenuContainer<T extends ScrollMenuItemTarget = ScrollMenuItemTarget>
  extends ScrollMenuItemTarget {
  scrollTop: number;
  readonly scrollHeight: number;
  readonly clientHeight: number;
  readonly clientTop?: number;
  readonly offsetHeight?: number;
  contains?(node: NoInfer<T>): boolean;
}

export function scrollFocusedItemIntoMenu<T extends ScrollMenuItemTarget>(
  container: ScrollMenuContainer<T>,
  target: T,
  margin = 8,
): boolean {
  if (Object.is(target, container)) return false;
  if (container.contains && !container.contains(target)) return false;
  const viewHeight = container.clientHeight;
  const maxScrollTop = container.scrollHeight - viewHeight;
  if (viewHeight <= 0 || maxScrollTop <= 0) return false;

  const containerRect = container.getBoundingClientRect();
  const targetRect = target.getBoundingClientRect();
  const scaleY =
    container.offsetHeight && container.offsetHeight > 0 && containerRect.height > 0
      ? containerRect.height / container.offsetHeight
      : 1;
  const visibleTop = containerRect.top + (container.clientTop ?? 0) * scaleY;
  const topOffset = (targetRect.top - visibleTop) / scaleY;
  const bottomOffset = (targetRect.bottom - visibleTop) / scaleY;
  const itemHeight = bottomOffset - topOffset;
  const pad = Math.min(margin, Math.max(0, (viewHeight - itemHeight) / 2));

  let delta = 0;
  if (topOffset < pad) {
    delta = topOffset - pad;
  } else if (bottomOffset > viewHeight - pad) {
    delta = itemHeight >= viewHeight ? topOffset : bottomOffset - (viewHeight - pad);
  }
  if (delta === 0) return false;

  const nextScrollTop = Math.min(maxScrollTop, Math.max(0, container.scrollTop + delta));
  if (Math.abs(nextScrollTop - container.scrollTop) < 0.5) return false;
  container.scrollTop = nextScrollTop;
  return true;
}

function ChatInputInner({
  quoteRef,
  insertDraftRef,
  value,
  attachments,
  notes,
  hasNotes = false,
  suggestions = [],
  conversation = null,
  homeCliAgentId,
  freehandAgy = false,
  resolvingCli = false,
  onBusyChange,
  cliSnapshot,
  onOpenCliSection,
  onCliCompact,
  draftKey = null,
  reserveScriptChat,
  ready = true,
  disabled = false,
  isGenerating = false,
  pureText = false,
  cacheWarm = null,
  isEditing = false,
  hasOtherEditText = false,
  onValueChange,
  onAddParts,
  shouldDeleteFileOnRemove,
  onRemovePart,
  onSend,
  onSendNoAnswer,
  companion,
  onStop,
  stopTree,
  onCancelEdit,
  onExportConversation,
  exportingConversation = false,
  onCompressConversation,
  onOpenContextBreakdown,
  onSendDraftToPhone,
  onConversationCreated,
  folderId = null,
  initialTitle = null,
  adaptiveToolbar = false,
  className,
}: ChatInputProps) {
  const { t } = useTranslation("input");
  const navigate = useNavigate();
  const pasteLongTextAsFile = useSettingsStore(
    (state) => state.settings?.displaySetting.pasteLongTextAsFile ?? false,
  );
  const pasteLongTextThreshold = useSettingsStore(
    (state) => state.settings?.displaySetting.pasteLongTextThreshold ?? 1000,
  );
  const { currentAssistant, settings } = useCurrentAssistant();
  const canSearch = hasCapability(settings, "webSearch");
  const canMcp = hasCapability(settings, "mcp");
  const canExtensions = hasCapability(settings, "extensions");
  const canTavern = hasCapability(settings, "tavern");
  const canWorkspaces = hasCapability(settings, "workspaces");
  const canQuickMessages = hasCapability(settings, "quickMessages");
  const canFileManager = hasCapability(settings, "fileManager");
  const canCacheKeepAlive = hasCapability(settings, "cacheKeepAlive");
  const canQubagu = hasCapability(settings, "qubagu");
  const canPromptPolish = hasCapability(settings, "promptPolish");
  const sendOnEnter = sendOnEnterSetting(settings);
  const scriptOwner = conversation?.assistantId
    ? settings?.assistants.find(item => item.id === conversation.assistantId)
    : currentAssistant;
  const cliAgentId = conversation ? conversation.cliSession?.agentId : homeCliAgentId;
  const isCliSession = Boolean(cliAgentId);
  const { currentProvider } = useCurrentModel();
  const planUnavailable = !isCliSession && !resolvingCli && currentProvider?.type === "siwc" && !settings?.canUseSiwc;
  const codex = useCodexControls(conversation?.id, isCliSession);
  const agy = !isEditing && cliAgentId === "builtin:agy";
  const compact = agy ? cliCompactInput(value) : null;
  const unsupportedCompact = freehandAgy && compact !== null && !cliSnapshot?.compactSupported;
  const appFollowUp = !!compact && cliSnapshot?.compactSupported && cliSnapshot.effectiveProfileMode !== "raw_agy";
  const [dismissedCommand, setDismissedCommand] = React.useState<string | null>(null);
  const [pickedCommand, setPickedCommand] = React.useState<string | null>(null);
  React.useEffect(() => {
    setPickedCommand(null);
    setDismissedCommand(null);
  }, [conversation?.id, cliAgentId]);

  const imageInputRef = React.useRef<HTMLInputElement | null>(null);
  const fileInputRef = React.useRef<HTMLInputElement | null>(null);
  const textareaRef = React.useRef<HTMLTextAreaElement | null>(null);
  const rememberPosition = (input: HTMLTextAreaElement) => {
    if (!draftKey || document.activeElement !== input) return;
    const { selectionStart: start, selectionEnd: end, scrollTop: offset } = input;
    const direction = start === end ? undefined : input.selectionDirection;
    useChatInputStore.setState(state => {
      if (!state.drafts[draftKey]) return state;
      const previous = state.draftPositions[draftKey];
      if (previous && previous.start === start && previous.end === end &&
          previous.direction === direction && previous.offset === offset) return state;
      return { draftPositions: { ...state.draftPositions, [draftKey]: { start, end, offset, ...(direction && { direction }) } } };
    });
  };
  const draftPosition = useChatInputStore(state => draftKey ? state.draftPositions[draftKey] : undefined);
  React.useLayoutEffect(() => {
    const input = textareaRef.current;
    if (!input || !draftPosition) return;
    const { start, end, direction, offset } = draftPosition;
    if (input.selectionStart !== start || input.selectionEnd !== end ||
        (direction && input.selectionDirection !== direction)) input.setSelectionRange(start, end, direction);
    if (input.scrollTop !== offset) input.scrollTop = offset;
  }, [draftKey, draftPosition]);
  const [submitting, setSubmitting] = React.useState(false);
  const [removingPart, setRemovingPart] = React.useState<UIMessagePart | null>(null);
  const [uploads, setUploads] = React.useState<ReadonlySet<string | null>>(() => new Set());
  const uploading = uploads.has(draftKey);
  const currentDraftKey = React.useRef(draftKey);
  currentDraftKey.current = draftKey;
  const [uploadMenuOpen, setUploadMenuOpen] = React.useState(false);
  const uploadMenuPointerDownRef = React.useRef(false);
  const [scriptManager,setScriptManager]=React.useState<string>();
  const [fileManagerOpen, setFileManagerOpen] = React.useState(false);
  const [promptSwitchesOpen, setPromptSwitchesOpen] = React.useState(false);
  const [error, setError] = React.useState<string | null>(null);
  React.useEffect(() => { setError(null); }, [draftKey]);
  const [dragActive, setDragActive] = React.useState(false);
  const dragDepthRef = React.useRef(0);
  const [composing, setComposing] = React.useState(false);
  type SubmitIntent = "primary" | "only" | "companion";
  const composition = React.useRef<{ intent?: SubmitIntent; ending?: boolean; cancelled?: boolean } | null>(null);
  const committed = React.useRef<(intent: SubmitIntent) => void>(() => {});
  React.useLayoutEffect(() => {
    setComposing(false);
    return () => { composition.current = null; };
  }, [draftKey, conversation?.id, isEditing]);
  const commitBeforeSend = React.useCallback((intent: SubmitIntent) => {
    const current = composition.current;
    if (!current) return false;
    if (!current.intent && !current.cancelled) {
      current.intent = intent;
      if (!current.ending) textareaRef.current?.blur();
    }
    return true;
  }, []);
  // 保活倒计时驱动时钟：仅在 scheduled 状态下 500ms 走一次表
  const [clockNow, setClockNow] = React.useState(() => Date.now());
  // 补全插入后要恢复的光标位置（在父组件 value 更新后的 layoutEffect 里应用）
  const pendingCaretRef = React.useRef<number | null>(null);
  // 润色：一按即用设置里的润色模型改写输入框（流式覆盖），可撤销（按钮 ↶ 或 Ctrl+Z）
  const polishModel = resolvePromptPolishModel(settings, currentAssistant?.chatModelId ?? null);
  const cliPolish = isCliModel(settings, polishModel?.id);
  const [polishProgress, setPolishProgress] = React.useState<LongProgress>();
  const [polishDelivery, setPolishDelivery] = React.useState<LongInputDelivery | null>(null);
  const polishResume = React.useRef<string | undefined>(undefined);
  const polishSource = React.useRef("");
  React.useEffect(() => { setPolishProgress(undefined); setPolishDelivery(null); polishResume.current = undefined; }, [draftKey]);
  const [polishState, setPolishState] = React.useState<PromptPolishState>({ phase: "idle" });
  const polishing = polishState.phase === "running";
  const busy = submitting || uploading || !!removingPart || polishing;
  React.useLayoutEffect(() => {
    onBusyChange?.(busy);
  }, [busy, onBusyChange]);
  const polishLatest = React.useRef({ value, onValueChange, conversationId: conversation?.id ?? null, cliPolish, t });
  polishLatest.current = { value, onValueChange, conversationId: conversation?.id ?? null, cliPolish, t };
  const polisher = React.useMemo(
    () =>
      createPromptPolishController({
        read: () => polishLatest.current.value,
        write: (text) => polishLatest.current.onValueChange(text),
        commit: (original, polished) =>
          replaceTextareaWithUndo(textareaRef.current, original, polished, (text) => {
            flushSync(() => polishLatest.current.onValueChange(text));
          }),
        stream: (text, onEvent, signal) => {
          const resume = polishResume.current;
          polishResume.current = undefined;
          polishSource.current = text;
          if (!resume) {
            setPolishProgress(undefined);
            setPolishDelivery(null);
          }
          const task = polishLatest.current.cliPolish ? newTask("polish", resume) : undefined;
          return streamPromptPolish({ text, conversationId: polishLatest.current.conversationId, ...task }, event => {
            if (signal.aborted) return;
            if (event.type === "done") {
              setPolishProgress(undefined);
              discardTask(task?.taskId);
              discardTask(resume);
            }
            onEvent(event);
          }, {
            signal,
            onProgress: next => {
              if (signal.aborted) return;
              setPolishProgress(next);
              if (next.inputDelivery) setPolishDelivery(next.inputDelivery);
            },
          });
        },
        onError: (code, message) => {
          const tr = polishLatest.current.t;
          if (code === "NO_MODEL") toast.error(tr("chat.polish_error_no_model"));
          else if (code === "EMPTY_RESULT") toast.error(tr("chat.polish_error_empty"));
          else toast.error(`${tr("chat.polish_failed")}: ${message || code}`);
        },
        onState: setPolishState,
      }),
    [],
  );
  React.useEffect(() => {
    polisher.textChanged(value);
  }, [polisher, value]);
  // 换会话（草稿换了）或卸载：断开；写了一半的话把原文写回原来那份草稿，不碰现在显示的草稿
  React.useEffect(() => {
    const key = draftKey;
    return () =>
      polisher.detach((original) => {
        const store = useChatInputStore.getState();
        if (key && store.drafts[key]) store.setText(key, original);
      });
  }, [polisher, draftKey]);
  const toolsRowRef = React.useRef<HTMLDivElement | null>(null);
  const sendClusterRef = React.useRef<HTMLDivElement | null>(null);
  // Adaptive toolbar: whether the send cluster has wrapped under the tool icons. Only alignment
  // follows it (nothing that changes widths), so the wrap point never depends on resize history.
  const [toolbarWrapped, setToolbarWrapped] = React.useState(false);

  // 仅当前会话有效主工作区存在时启用（对齐 App WorkspaceCompletionProvider）
  const workspaceId = conversation?.workspaceTarget
    ? conversation.workspaceTarget.workspaceId
    : (currentAssistant?.workspaceId ?? null);
  const completion = useWorkspaceFileCompletion({
    workspaceId,
    cwd: conversation?.workspaceCwd ?? null,
    enabled: ready && !disabled && !(isEditing && submitting) && workspaceId != null && !composing,
    textareaRef,
    onApplyValue: React.useCallback(
      (nextText: string, nextCaret: number) => {
        pendingCaretRef.current = nextCaret;
        onValueChange(nextText);
      },
      [onValueChange],
    ),
  });

  React.useLayoutEffect(() => {
    const tools = toolsRowRef.current;
    const send = sendClusterRef.current;
    if (!adaptiveToolbar || !tools || !send) {
      setToolbarWrapped(false);
      return;
    }
    const measure = () => setToolbarWrapped(send.offsetTop >= tools.offsetTop + tools.offsetHeight);
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(tools);
    observer.observe(send);
    return () => observer.disconnect();
  }, [adaptiveToolbar]);

  React.useEffect(() => {
    if (cacheWarm?.state !== "scheduled") return;
    setClockNow(Date.now());
    const timer = setInterval(() => setClockNow(Date.now()), 500);
    return () => clearInterval(timer);
  }, [cacheWarm?.state]);

  React.useLayoutEffect(() => {
    const caret = pendingCaretRef.current;
    if (caret == null) return;
    pendingCaretRef.current = null;
    const textarea = textareaRef.current;
    if (textarea) {
      textarea.focus();
      textarea.setSelectionRange(caret, caret);
      completion.refresh();
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps -- 只在 value 更新后应用一次
  }, [value]);

  const insertAtSelection = React.useCallback((entry: DraftEntry, stoppedQuotes?: StoppedQuote[]) => {
    const textarea = textareaRef.current;
    if (!draftKey || !entry || !textarea || textarea.readOnly) {
      toast.info(t("message:configuration.input_busy"));
      return false;
    }
    const ok = useChatInputStore.getState().insertIntoDraft(draftKey, entry, {
      start: textarea.selectionStart,
      end: textarea.selectionEnd,
      direction: textarea.selectionDirection ?? "none",
    }, stoppedQuotes);
    if (ok) {
      if (typeof entry === "string") {
        textarea.focus();
        setError(null);
      } else {
        pendingCaretRef.current = useChatInputStore.getState().draftPositions[draftKey].end;
      }
    }
    return ok;
  }, [draftKey, t]);
  React.useImperativeHandle(quoteRef, () => (quote: string) => {
    insertAtSelection({ quote });
  }, [insertAtSelection]);
  React.useImperativeHandle(insertDraftRef, () => insertAtSelection, [insertAtSelection]);

  const isEmpty = value.trim().length === 0 && attachments.length === 0 && !hasNotes && !hasOtherEditText;

  // 与 App 一致：生成中有输入 → 发送（消息进入队列）；生成中无输入 → 停止
  const canStop = ready && Boolean(onStop) && isGenerating && isEmpty && !disabled;
  const canSend = ready && !disabled && !resolvingCli && !removingPart && !isEmpty && (!planUnavailable || isEditing);
  const hasScriptMenu = canTavern && !!scriptOwner?.tavernMode;
  const canUpload = ready && !disabled && !isGenerating && !uploading && !submitting && !(isCliSession && isEditing);
  const canSwitchModel = ready && !disabled && !isGenerating && !uploading && !submitting;
  const canUseQuickMessage = ready && !disabled && !uploading && !submitting && !polishing;
  const stop = useMutation({
    networkMode: "always",
    mutationFn: async () => { await onStop?.(); },
    onError: () => toast.error(t("chat.stop_failed")),
  });
  const binding = useWorkspaceBinding(
    conversation?.assistantId ?? currentAssistant?.id,
    conversation?.id,
    conversation?.workspaceTarget?.locked,
  );
  const waitingCommand = !!binding && !isEditing && isCliSession && (parseCliInput(value).kind !== "prompt" || compact === "");
  const actionDisabled = waitingCommand || unsupportedCompact || stop.isPending || submitting || uploading || polishing || (!canStop && !canSend);
  const secondaryDisabled = submitting || uploading || polishing || !canSend;
  const canPolish = ready && !disabled && value.trim().length > 0;

  React.useEffect(() => {
    if (!canUpload) {
      if (!hasScriptMenu && !onExportConversation) setUploadMenuOpen(false);
      setDragActive(false);
      dragDepthRef.current = 0;
    }
  }, [canUpload, hasScriptMenu, onExportConversation]);

  // The chat already identifies its owner while the assistant list is still loading.
  const menuOwnerId = conversation?.assistantId ?? currentAssistant?.id;
  React.useEffect(() => {
    setUploadMenuOpen(false);
  }, [menuOwnerId, conversation?.id]);

  const { askCompress, dialog: imageSendDialog } = useImageSendChoice();
  const uploadFiles = React.useCallback(
    async (fileList: FileList | globalThis.File[] | null) => {
      if (!ready || !fileList || fileList.length === 0) {
        return;
      }

      const allFiles = Array.from(fileList);
      setUploads(active => new Set(active).add(draftKey));
      setError(null);
      try {
        const results = await Promise.allSettled(allFiles.map(detectUploadFile));
        const formData = new FormData();
        const unreadable: string[] = [];
        let unsupported = 0;
        for (const [index, result] of results.entries()) {
          const file = allFiles[index];
          if (result.status === "rejected" || !result.value) {
            unreadable.push(file.name);
            continue;
          }
          const mimeType = result.value;
          // A CFB signature only qualifies the file for server-side DOC/XLS detection.
          const compound = mimeType === "application/x-cfb";
          if (!compound && !isAttachmentMime(mimeType)) {
            unsupported++;
            continue;
          }
          // 用 magic bytes 检测结果覆盖浏览器的 file.type，修正跨平台 MIME 歧义
          const safeFile = file.type !== mimeType
            ? new globalThis.File([file], file.name, { type: mimeType })
            : file;
          formData.append(compound ? "legacyOffice" : "files", safeFile, safeFile.name);
        }
        if (unsupported) toast.warning(t("chat.unsupported_file_skipped", { count: unsupported }));
        if (unreadable.length) {
          toast.warning(t("chat.unreadable_file_skipped", { files: unreadable.join(", ") }));
        }
        if (!formData.has("files") && !formData.has("legacyOffice")) return;

        const response = await api.postMultipart<UploadFilesResponseDto>("files/upload", formData);
        const rejected = [...(response.rejected ?? [])];
        const accepted: UploadedFileDto[] = [];
        for (const file of response.files) {
          if (formData.has("legacyOffice") && !isAttachmentMime(file.mime)) {
            rejected.push({ fileName: file.fileName, reason: "unsupported" });
          } else {
            accepted.push(file);
          }
        }
        for (const reason of ["unsupported", "invalid", "encrypted"] as const) {
          const names = rejected.filter((item) => item.reason === reason).map((item) => item.fileName);
          if (names.length) toast.warning(t(`chat.legacy_office_${reason}`, { files: names.join(", ") }));
        }
        const parts = await toMessageParts(accepted, askCompress);
        return parts.length > 0 && onAddParts(parts) !== false;
      } catch (uploadError) {
        const message =
          uploadError instanceof Error ? uploadError.message : t("chat.upload_failed");
        if (currentDraftKey.current === draftKey) setError(message);
      } finally {
        setUploads(active => {
          const remaining = new Set(active);
          remaining.delete(draftKey);
          return remaining;
        });
      }
    },
    [askCompress, draftKey, onAddParts, ready, t],
  );
  const replaceAttachment = (index: number, part: UIMessagePart, next: UIMessagePart) =>
    useChatInputStore.setState(({ drafts }) => {
      const draft = draftKey ? drafts[draftKey] : undefined;
      if (!draftKey || !draft || draft.parts[index] !== part) return {};
      const parts = draft.parts.slice();
      parts[index] = next;
      return { drafts: { ...drafts, [draftKey]: { ...draft, parts } } };
    });

  const candidates = !isEditing && !composing && conversation?.cliSession && dismissedCommand !== value
    ? cliSuggestions(value, conversation.cliSession, cliSnapshot) : [];
  const pickCommand = (item: (typeof candidates)[number]) => {
    const next = "/" + item.name + (item.source === "app" ? "" : " ");
    if (next === value) textareaRef.current?.focus();
    else pendingCaretRef.current = next.length;
    setPickedCommand(item.source === "agent" ? item.name : null);
    setDismissedCommand(next);
    onValueChange(next);
  };
  const token = value.trimStart().split(/\s/u, 1)[0];
  const listed = cliSnapshot?.runtime?.commandsReady && cliSnapshot.runtime.commands.some((entry) => "/" + entry.name === token);
  const staleCommand = pickedCommand !== null && token === "/" + pickedCommand &&
    cliSnapshot?.runtime?.commandsReady && !listed;
  const handleWebCliInput = React.useCallback(async (continueAfter = false): Promise<boolean> => {
    if (!isCliSession || isEditing) return false;
    if (staleCommand) {
      setError(t("chat.cli_changed"));
      return true;
    }
    const parsed = parseCliInput(value);
    const section = parsed.kind === "local" ? cliPanelSection(parsed.command) : null;
    const bareCompact = compact === "" && onCliCompact;
    if (!conversation?.id) {
      if (parsed.kind === "prompt" && compact === null) return false;
      setError(t("chat.cli_create_first"));
      return true;
    }
    if (parsed.kind === "prompt" && !bareCompact && !continueAfter) return false;
    if (attachments.length && !continueAfter) {
      setError(t("chat.cli_remove_files"));
      return true;
    }
    if (section && onOpenCliSection && cliSnapshot?.optionControl) {
      onOpenCliSection(section);
      onValueChange("");
      setError(null);
      return true;
    }
    if (isUnsupportedWebCliInput(value)) {
      setError(t("chat.cli_command_unsupported"));
      return true;
    }
    if (parsed.kind === "shell" && isGenerating) {
      setError(t("chat.cli_shell_busy"));
      return true;
    }
    if (bareCompact && cliSnapshot && cliSnapshot.compactSupported === undefined) return false;
    const store = useChatInputStore.getState();
    const submitted = draftKey ? store.drafts[draftKey] : null;
    setSubmitting(true);
    setError(null);
    try {
      if (parsed.kind === "shell") {
        await runConversationCliShell(conversation.id, parsed.command, conversation.workspaceTarget ?? undefined);
      } else if (parsed.kind === "local") {
        await restartConversationCli(conversation.id);
        toast.success(t("chat.cli_restarted"));
      } else {
        if (!onCliCompact || !cliSnapshot?.compactSupported || compact === null) {
          setError(t("chat.cli_sync"));
          return true;
        }
        const fileIds = attachments.map((part) => {
          const id = getPartFileId(part);
          if (id === null || !Number.isSafeInteger(id)) throw new Error(t("chat.cli_upload_only"));
          return id;
        });
        if (!await onCliCompact(false, compact, fileIds)) return true;
      }
      if (draftKey && submitted) {
        store.finishDraftSubmission(draftKey, draftKey, submitted);
      } else onValueChange("");
    } catch (submitError) {
      const message = submitError instanceof Error ? submitError.message : t("chat.send_failed");
      const code = submitError instanceof Error && "errorCode" in submitError ? submitError.errorCode : null;
      setError(code === "WORKSPACE_CHANGED" ? t("workspace.changed") :
        code === "WORKSPACE_CWD_CHANGED" ? t("workspace.cwd_changed") : message);
    } finally {
      setSubmitting(false);
    }
    return true;
  }, [conversation?.id, conversation?.workspaceTarget, isCliSession, isEditing, isGenerating, onValueChange, t, value, attachments, draftKey,
    staleCommand, compact, onOpenCliSection, onCliCompact, cliSnapshot]);

  const handlePrimaryAction = React.useCallback(async () => {
    if (actionDisabled) {
      return;
    }

    if (canStop) {
      setSubmitting(true);
      setError(null);
      try {
        await onStop?.();
      } catch {
        setError(t("chat.stop_failed"));
      } finally {
        setSubmitting(false);
      }
      return;
    }

    if (canSend) {
      if (commitBeforeSend("primary")) return;
      if (await handleWebCliInput()) {
        return;
      }

      setSubmitting(true);
      setError(null);
      try {
        await onSend();
      } catch (submitError) {
        const message = submitError instanceof Error ? submitError.message : t("chat.send_failed");
        setError(message);
      } finally {
        setSubmitting(false);
      }
    }
  }, [actionDisabled, canSend, canStop, commitBeforeSend, handleWebCliInput, onSend, onStop, t]);

  const primaryPress = useStopPress(canStop ? stopTree?.key : undefined,
    () => void handlePrimaryAction(), canStop ? stopTree?.preview : undefined);

  const stopPress = useStopPress(stopTree?.key, () => stop.mutate(), stopTree?.preview);

  const handleSecondaryAction = React.useCallback(async (direct = false) => {
    if (secondaryDisabled || !onSendNoAnswer) {
      return;
    }
    if (commitBeforeSend(direct ? "companion" : "only")) return;

    setSubmitting(true);
    setError(null);

    try {
      if (direct) await companion?.send();
      else await onSendNoAnswer();
    } catch (submitError) {
      const message = submitError instanceof Error ? submitError.message : t("chat.send_failed");
      setError(message);
    } finally {
      setSubmitting(false);
    }
  }, [companion, commitBeforeSend, onSendNoAnswer, secondaryDisabled, t]);
  React.useLayoutEffect(() => {
    committed.current = (intent) => {
      if (intent === "primary") {
        if (canSend && !canStop) void handlePrimaryAction();
      } else void handleSecondaryAction(intent === "companion");
    };
  }, [canSend, canStop, handlePrimaryAction, handleSecondaryAction]);

  const handleTextChange = React.useCallback(
    (event: React.ChangeEvent<HTMLTextAreaElement>) => {
      setDismissedCommand(null);
      if (pickedCommand && event.target.value.trimStart().split(/\s/u, 1)[0] !== "/" + pickedCommand) setPickedCommand(null);
      onValueChange(event.target.value);
      if (error) {
        setError(null);
      }
      completion.refresh();
    },
    [completion, error, onValueChange, pickedCommand],
  );

  const insertUndoCount = useChatInputStore(state => (draftKey ? state.drafts[draftKey]?.insertUndos?.length ?? 0 : 0));
  const handleUndoDraftInsert = React.useCallback(() => {
    if (!draftKey) return;
    if (useChatInputStore.getState().undoDraftInsert(draftKey)) {
      textareaRef.current?.focus();
      toast.info(t("chat.insert_undone"));
    }
  }, [draftKey, t]);

  const suggestionUndo = useChatInputStore(state => draftKey ? state.drafts[draftKey]?.suggestionUndo : undefined);
  function handleSuggestionSelect(suggestion: string) {
    const input = textareaRef.current;
    if (!canUseQuickMessage || !input || !suggestion) return;
    const { selectionStart: start, selectionEnd: end, scrollTop: offset } = input;
    const next = value.slice(0, start) + suggestion + value.slice(end);
    replaceTextareaWithUndo(input, value, next, text => flushSync(() => onValueChange(text)));
    input.setSelectionRange(start + suggestion.length, start + suggestion.length);
    rememberPosition(input);
    if (draftKey && next !== value) useChatInputStore.setState(({ drafts }) => ({
      drafts: { ...drafts, [draftKey]: { ...drafts[draftKey], suggestionUndo: { text: value, start, end, offset } } },
    }));
    setError(null);
  }

  const undoSuggestion = React.useCallback(() => {
    if (!suggestionUndo) return;
    const { text, start, end, offset } = suggestionUndo;
    flushSync(() => onValueChange(text));
    const input = textareaRef.current!;
    input.focus();
    input.setSelectionRange(start, end);
    input.scrollTop = offset;
    rememberPosition(input);
  }, [suggestionUndo, onValueChange, draftKey]);

  const handleKeyDown = React.useCallback(
    (event: React.KeyboardEvent<HTMLTextAreaElement>) => {
      // IME composition（中文输入等）期间不触发补全、不发送
      if (event.key === "Escape" && composition.current) composition.current.cancelled = true;
      if (event.nativeEvent.isComposing || composition.current || event.nativeEvent.keyCode === 229) return;

      if (suggestionUndo && canUseQuickMessage && (event.ctrlKey || event.metaKey) &&
        !event.shiftKey && event.key.toLowerCase() === "z") {
        event.preventDefault();
        undoSuggestion();
        return;
      }

      // 补全弹层优先消费 ↑↓ / Tab / Enter / Escape；候选就绪时 Enter 只插入选项不发送；
      // stopPropagation 防止 Escape 冒泡到外层 Drawer/Dialog 将其一起关掉
      if (completion.handleKeyDown(event)) {
        event.preventDefault();
        event.stopPropagation();
        return;
      }

      if (candidates.length && (event.key === "Escape" || event.key === "Tab" && !event.shiftKey)) {
        event.preventDefault();
        event.stopPropagation();
        if (event.key === "Tab") pickCommand(candidates[0]);
        else setDismissedCommand(value);
        return;
      }
      if (
        !shouldSubmitChatInputOnKeyDown(
          {
            key: event.key,
            ctrlKey: event.ctrlKey,
            metaKey: event.metaKey,
            altKey: event.altKey,
            shiftKey: event.shiftKey,
            isComposing: event.nativeEvent.isComposing,
            keyCode: event.nativeEvent.keyCode,
          },
          sendOnEnter,
        )
      ) {
        return;
      }

      event.preventDefault();
      if (!event.repeat && canSend) void handlePrimaryAction();
    },
    [completion, canSend, suggestionUndo, canUseQuickMessage, undoSuggestion, handlePrimaryAction, sendOnEnter, candidates, pickCommand, value],
  );

  const handleUploadInputChange = React.useCallback(
    async (event: React.ChangeEvent<HTMLInputElement>) => {
      // currentTarget is nulled after the await; capture target (the <input>) first.
      const input = event.target;
      try {
        await uploadFiles(input.files);
      } finally {
        input.value = "";
      }
    },
    [uploadFiles],
  );

  const uploadText = React.useCallback(async (text: string, previousId?: string) => {
    const file = new globalThis.File([text], "pasted_text.txt", { type: "text/plain" });
    const success = await uploadFiles([file]);
    const store = useChatInputStore.getState();
    if (success) {
      if (previousId) store.clearDraft(previousId);
      toast.success(t("chat.long_text_as_file"));
    } else if (draftKey) {
      if (!previousId) store.keepPrevious(draftKey, uuidv4(), { text, parts: [] }, "paste");
      toast.error(t("chat.paste_retained"));
    }
    return Boolean(success);
  }, [draftKey, uploadFiles, t]);

  const handlePaste = React.useCallback(
    async (event: React.ClipboardEvent<HTMLTextAreaElement>) => {
      if (!canUpload) return;

      // 粘贴长文本自动转换为文件
      if (pasteLongTextAsFile) {
        const text = event.clipboardData.getData("text/plain");
        if (text.length > pasteLongTextThreshold) {
          event.preventDefault();
          void uploadText(text);
          return;
        }
      }

      const files = Array.from(event.clipboardData.items)
        .filter((item) => item.kind === "file")
        .map((item) => item.getAsFile())
        .filter((file): file is globalThis.File => file !== null);

      if (files.length === 0) {
        return;
      }

      event.preventDefault();
      void uploadFiles(files);
    },
    [canUpload, pasteLongTextAsFile, pasteLongTextThreshold, uploadText, uploadFiles],
  );

  const handleDragEnter = React.useCallback(
    (event: React.DragEvent<HTMLDivElement>) => {
      if (!canUpload || !hasFilesInDataTransfer(event.dataTransfer)) return;
      event.preventDefault();
      event.stopPropagation();
      dragDepthRef.current += 1;
      setDragActive(true);
    },
    [canUpload],
  );

  const handleDragOver = React.useCallback(
    (event: React.DragEvent<HTMLDivElement>) => {
      if (!canUpload || !hasFilesInDataTransfer(event.dataTransfer)) return;
      event.preventDefault();
      event.stopPropagation();
      event.dataTransfer.dropEffect = "copy";
      if (!dragActive) {
        setDragActive(true);
      }
    },
    [canUpload, dragActive],
  );

  const handleDragLeave = React.useCallback((event: React.DragEvent<HTMLDivElement>) => {
    event.preventDefault();
    event.stopPropagation();
    dragDepthRef.current = Math.max(0, dragDepthRef.current - 1);
    if (dragDepthRef.current === 0) {
      setDragActive(false);
    }
  }, []);

  const handleDrop = React.useCallback(
    async (event: React.DragEvent<HTMLDivElement>) => {
      if (!hasFilesInDataTransfer(event.dataTransfer)) return;
      event.preventDefault();
      event.stopPropagation();
      dragDepthRef.current = 0;
      setDragActive(false);
      if (!canUpload) return;
      await uploadFiles(event.dataTransfer.files);
    },
    [canUpload, uploadFiles],
  );

  const sendHint = isEditing ? t("chat.save_edit") : sendOnEnter == null ? t("chat.send")
    : sendOnEnter ? t("chat.send_hint_enter") : t("chat.send_hint_newline");
  let placeholder: string;
  if (!ready) {
    placeholder = t("chat.placeholder_not_ready");
  } else if (hasNotes) {
    placeholder = t("chat.placeholder_notes");
  } else if (isCliSession || !canCacheKeepAlive) {
    placeholder = t("chat.placeholder_ready");
  } else if (cacheWarm?.state === "scheduled" && cacheWarm.nextWarmAt != null) {
    placeholder = formatCacheWarmCountdown(cacheWarm.nextWarmAt - clockNow);
  } else if (cacheWarm?.state === "refreshing") {
    placeholder = t("chat.cache_warm_refreshing");
  } else {
    placeholder = t("chat.cache_warm_inactive");
  }

  return (
    <div
      className={cn(
        "rk-input-dock",
        adaptiveToolbar && "@container/composer",
        className,
      )}
    >
      <div
        className={cn(
          "mx-auto w-full max-w-3xl",
          adaptiveToolbar ? "px-2 py-3 @md/composer:px-4 @md/composer:py-4" : "px-4 py-4",
        )}
      >
        {draftKey && <PreviousDrafts key={draftKey} draftKey={draftKey} retryPaste={canUpload ? uploadText : undefined} />}
        <div
          className={cn(
            "rk-composer relative flex flex-col gap-1 p-2.5 transition-colors",
            dragActive && "border-primary/40 bg-primary/5 ring-2 ring-primary/30",
          )}
          onDragEnter={handleDragEnter}
          onDragOver={handleDragOver}
          onDragLeave={handleDragLeave}
          onDrop={(event) => {
            void handleDrop(event);
          }}
        >
          {dragActive ? (
            <div className="pointer-events-none absolute inset-0 z-20 flex items-center justify-center rounded-3xl border-2 border-dashed border-primary/50 bg-background/80 px-4 text-center text-sm font-medium text-primary">
              {t("chat.drop_to_upload")}
            </div>
          ) : null}
          {isEditing ? (
            <div className="flex items-center justify-between rounded-xl border border-primary/30 bg-primary/5 px-3 py-2 text-xs">
              <span className="text-primary">
                {cliAgentId === "builtin:agy"
                  ? t(conversation?.cliSession?.acpSessionId ? "chat.editing_agy" : "chat.editing_local")
                  : t("chat.editing_tip")}
              </span>
              <Button
                type="button"
                variant="ghost"
                size="sm"
                className="h-6 px-2 text-xs"
                onClick={onCancelEdit}
                disabled={submitting || uploading}
              >
                {t("chat.cancel_edit")}
              </Button>
            </div>
          ) : null}

          {candidates.length > 0 && (
            <div className="flex max-h-32 flex-wrap gap-1 overflow-y-auto px-1 text-xs" data-testid="cli-slash-list">
              {candidates.map((item) => (
                <button type="button" key={item.name} className="flex max-w-full items-center gap-1 rounded bg-muted px-2 py-1 hover:bg-accent"
                  disabled={actionDisabled} onClick={() => pickCommand(item)}>
                  <span className="truncate font-medium">/{item.name}</span>
                  <span className="truncate text-muted-foreground">
                    {item.source === "app" ? t("chat.cli_app") : item.source === "pending"
                      ? t("chat.cli_pending") : item.detail || t("chat.cli_agent")}
                  </span>
                </button>
              ))}
              {!cliSnapshot?.runtime?.commandsReady && <span className="my-auto text-muted-foreground">{t("chat.cli_waiting")}</span>}
            </div>
          )}
          {unsupportedCompact && <p role="status" className="px-1 text-xs text-muted-foreground">
            {t("page:context.freehand.no_compact")}
          </p>}
          {waitingCommand && <p role="status" className="px-1 text-xs">{t("workspace.wait_preview")}</p>}
          {compact !== null && cliSnapshot?.compactSupported && (
            <div className="flex flex-wrap items-center gap-2 px-1 text-xs text-muted-foreground">
              <span>{t(freehandAgy || cliSnapshot.effectiveProfileMode === "raw_agy" ? "chat.cli_native" : "chat.cli_summary")}</span>
              {appFollowUp && (
                <>
                  <Button type="button" size="xs" disabled={actionDisabled || !!binding} onClick={() => void handleWebCliInput(true)}>
                    {t("chat.cli_continue")}
                  </Button>
                  <Button type="button" size="xs" variant="outline" disabled={actionDisabled} onClick={() => void handlePrimaryAction()}>
                    {t("chat.cli_text")}
                  </Button>
                </>
              )}
            </div>
          )}
          {agy && listed && ["/goal", "/schedule", "/browser"].includes(token) &&
            <span className="px-1 text-xs text-muted-foreground">{t("chat.cli_context_hint")}</span>}
          {agy && compact === null && !listed && /^\/(?:model|mode|effort|thinking|clear|help|goal|schedule|browser)(?:\s|$)/.test(value.trimStart()) &&
            parseCliInput(value).kind === "prompt" && <div role="status" className="px-1 text-xs text-muted-foreground">
              {t("chat.cli_literal_hint")}
              {token === "/model" && cliSnapshot?.optionControl &&
                <button type="button" className="ml-2 underline" onClick={() => onOpenCliSection?.("model")}>{t("chat.cli_pick_model")}</button>}
            </div>}
          {polishProgress && <div className="px-1">
            <LongProgressView progress={polishProgress} inline={polishing}
              retry={!polishing && cliPolish && canPolish && polishSource.current === value ? () => {
                polishResume.current = polishProgress.taskId;
                void polisher.start();
              } : undefined} />
            {!polishing && <button className="text-xs text-muted-foreground" type="button" onClick={() => {
              discardTask(polishProgress.taskId);
              setPolishProgress(undefined);
            }}>{t("cli:discard")}</button>}
          </div>}
          {!polishProgress && polishDelivery && (
            <div className="px-1">
              <InputDeliveryNotice delivery={polishDelivery} onDismiss={() => setPolishDelivery(null)} />
            </div>
          )}
          {suggestions.length > 0 || suggestionUndo || insertUndoCount > 0 ? (
            <div className="flex gap-2 overflow-x-auto rounded-lg px-1 py-1">
              {insertUndoCount > 0 && (
                <Button
                  type="button"
                  variant="outline"
                  size="xs"
                  data-testid="chat-input-undo-insert"
                  disabled={!canUseQuickMessage}
                  onClick={handleUndoDraftInsert}
                >
                  <Undo2 />{t("chat.undo_insert")}
                </Button>
              )}
              {suggestionUndo && <Button type="button" variant="outline" size="xs" disabled={!canUseQuickMessage}
                onClick={undoSuggestion}><Undo2 />{t("chat.undo_suggestion")}</Button>}
              {suggestions.map((suggestion, index) => (
                <button
                  key={`${suggestion}-${index}`}
                  type="button"
                  disabled={!canUseQuickMessage}
                  className={cn(
                    "shrink-0 rounded-lg border bg-background px-3 py-1 text-xs text-foreground transition-colors hover:bg-muted disabled:cursor-not-allowed disabled:opacity-50",
                  )}
                  onClick={() => {
                    handleSuggestionSelect(suggestion);
                  }}
                >
                  {suggestion}
                </button>
              ))}
            </div>
          ) : null}

          {planUnavailable && <p className="text-sm text-muted-foreground">{t("common:chat_core.siwc_personal_chat")}</p>}
          {codex && <CodexNotice key={conversation?.id} controls={codex} />}
          {notes}
          {attachments.length > 0 ? (
            <div className="flex flex-wrap gap-2 px-2 pt-1">
              {attachments.map((part, index) => {
                const key = `${part.type}-${index}`;
                // Attachments of a saved CLI message can only be removed.
                const otherSend = part.type === "image" && !part.originalDetail && !(isCliSession && isEditing)
                  ? otherImageSend(part) : undefined;
                return (
                  <div
                    key={key}
                    className="group inline-flex max-w-[220px] items-center gap-1 rounded-md border bg-background/80 px-2 py-1 text-xs"
                  >
                    {part.type === "image" ? (
                      <img
                        alt="upload"
                        className="size-5 rounded object-cover"
                        src={resolveFileUrl(part.url)}
                      />
                    ) : (
                      partIcon(part)
                    )}
                    <span className="truncate">{partLabel(part, t)}</span>
                    {codex && part.type === "image" && draftKey && (codex.original || part.originalDetail) && (
                      <button type="button" aria-pressed={!!part.originalDetail}
                        className="shrink-0 text-xs aria-pressed:font-semibold aria-pressed:text-primary"
                        disabled={disabled || submitting || removingPart !== null}
                        onClick={() => replaceAttachment(index, part, { ...part, originalDetail: !part.originalDetail })}
                      >{part.originalDetail ? "✓ " : ""}{codex.t("codex.original")}</button>
                    )}
                    {otherSend && part.type === "image" && (
                      <button type="button" aria-pressed={!!part.send?.compression}
                        className="shrink-0 text-xs text-muted-foreground aria-pressed:font-semibold aria-pressed:text-primary"
                        disabled={disabled || submitting || removingPart !== null}
                        onClick={() => {
                          if (part.send?.compression) compressedSends.set(part.url, part.send);
                          replaceAttachment(index, part, { ...part, send: otherSend });
                        }}>{part.send?.compression ? "✓ " : ""}{t("chat.image_send_chip_compressed")}</button>
                    )}
                    <button
                      aria-label={t("chat.remove_attachment", { name: partLabel(part, t) })}
                      disabled={!ready || disabled || isGenerating || submitting || removingPart !== null}
                      className="rounded p-0.5 text-muted-foreground hover:bg-muted hover:text-foreground"
                      onClick={async () => {
                        const fileId = getPartFileId(part);
                        if (fileId != null && (shouldDeleteFileOnRemove?.(part) ?? true)) {
                          setRemovingPart(part);
                          try {
                            await api.delete<{ status: string }>(`files/${fileId}`, { retry: 0 });
                          } catch (deleteError) {
                            const message =
                              deleteError instanceof Error
                                ? deleteError.message
                                : t("chat.delete_attachment_failed");
                            setError(message);
                            return;
                          } finally {
                            setRemovingPart(null);
                          }
                        }

                        await onRemovePart(index, part);
                      }}
                      type="button"
                    >
                      {removingPart === part ? <LoaderCircle className="size-3 animate-spin" /> : <X className="size-3" />}
                    </button>
                  </div>
                );
              })}
              {Object.entries(LEGACY_OFFICE_HINTS).map(([mime, hint]) => {
                const files = attachments.flatMap((part) =>
                  part.type === "document" && part.mime === mime ? [part.fileName] : []);
                return files.length ? (
                  <p key={mime} className="w-full break-words text-xs text-muted-foreground">
                    {t(hint, { files: files.join(", ") })}
                  </p>
                ) : null;
              })}
            </div>
          ) : null}

          {canTavern && scriptOwner && (scriptOwner.tavernMode || conversation?.id) && (
            <TavernButtons
              tavernMode={scriptOwner.tavernMode === true}
              key={scriptOwner.id+":"+(conversation?.id??draftKey??"new")+":"+(conversation?.generation??0)}
              history={conversation?.messages}
              generation={conversation?.generation}
              books={settings?.lorebooks}
              assistantId={scriptOwner.id}
              chat={conversation?.id}
              reserveScriptChat={reserveScriptChat}
              manage={scriptManager===scriptOwner.id}
              onManage={open=>setScriptManager(open?scriptOwner.id:undefined)}
              preset={(scriptOwner.promptPreset?.extensions?.tavern_helper as {scripts?:unknown}|undefined)?.scripts}
              enabled={scriptOwner.tavernScriptsEnabled===true}
              globalScripts={settings?.tavern?.globalScripts}
              scriptSources={settings?.tavern?.scriptSources?.filter(key => conversation?.linkedTavernSources?.includes(key))}
              isGenerating={isGenerating}
              characterId={conversation?.characterId}
              onInsert={text=>{
                const input=textareaRef.current;
                const draft=draftKey?useChatInputStore.getState().drafts[draftKey]?.text??value:value;
                const start=input?.selectionStart??draft.length;
                const end=input?.selectionEnd??start;
                onValueChange(draft.slice(0,start)+text+draft.slice(end));
                requestAnimationFrame(()=>input?.setSelectionRange(start+text.length,start+text.length));
              }}
            />
          )}
          {isGenerating && onStop && !isEmpty && (
            <div className="flex min-h-8 items-center justify-between gap-2 px-1 text-xs">
              <span role="status">{t(stop.isPending ? "chat.stopping" : "chat.running")}</span>
              <Button type="button" size="sm" variant="ghost" className="shrink-0 text-destructive"
                key={stopTree?.key} data-testid="chat-stop-current-turn" disabled={stop.isPending}
                onMouseDown={event => event.preventDefault()} {...stopPress}>
                <Square className="size-3" />{t("chat.stop_turn")}
              </Button>
            </div>
          )}
          <div className="flex items-start gap-0.5">
          {canQuickMessages ? (
            <QuickMessageButton
              key={`${draftKey ?? conversation?.id}:${conversation?.assistantId ?? currentAssistant?.id}`}
              assistantId={conversation?.assistantId ?? currentAssistant?.id}
              disabled={!canUseQuickMessage}
              value={value}
              inputRef={textareaRef}
              onChange={next => {
                onValueChange(next);
                if (error) setError(null);
              }}
            />
          ) : null}
          {/* A cancelled edit must not leave its native selection in the main draft. */}
          <Textarea
            key={isEditing ? "edit" : "draft"}
            ref={textareaRef}
            data-desktop-composer={!isEditing ? "true" : undefined}
            value={value}
            readOnly={polishing || (isEditing && submitting)}
            onChange={event => {
              handleTextChange(event);
              rememberPosition(event.currentTarget);
            }}
            onKeyDown={handleKeyDown}
            onSelect={event => { rememberPosition(event.currentTarget); completion.refresh(); }}
            onScroll={event => rememberPosition(event.currentTarget)}
            onClick={() => completion.refresh()}
            onKeyUp={(event) => {
              // 方向键已被弹层消费时不要重算（避免 selectedIndex 被回弹）
              if (
                completion.candidatesActive &&
                (event.key === "ArrowUp" ||
                  event.key === "ArrowDown" ||
                  event.key === "Enter" ||
                  event.key === "Tab")
              ) {
                return;
              }
              completion.refresh();
            }}
            onCompositionStart={() => {
              composition.current = {};
              setComposing(true);
            }}
            onCompositionEnd={(event) => {
              const current = composition.current;
              if (!current) return;
              current.ending = true;
              if (event.data === "") current.cancelled = true;
              setComposing(false);
              completion.refresh();
              // Browsers can commit the final input event after compositionend.
              // Use the action and draft from this edit, never a later visit.
              requestAnimationFrame(() => {
                if (composition.current !== current) return;
                composition.current = null;
                if (current.intent && !current.cancelled) committed.current(current.intent);
              });
            }}
            onBlur={() => completion.cancel()}
            onPaste={(event) => {
              void handlePaste(event);
            }}
            placeholder={placeholder}
            disabled={!ready || disabled}
            className="min-h-[56px] max-h-[200px] min-w-0 flex-1 resize-none border-0 bg-transparent dark:bg-transparent p-2 text-sm shadow-none focus-visible:ring-0"
            rows={2}
          />
          </div>
          {completion.popupVisible ? (
            <WorkspaceCompletionPopup
              state={completion.state}
              onPick={completion.applyItem}
              onHighlight={completion.highlight}
            />
          ) : null}
          <div
            className={cn(
              "rk-composer-toolbar flex items-center",
              // Adaptive: the tool icons never shrink; once the space left beside them drops
              // under the send cluster's basis, that cluster wraps to its own row.
              adaptiveToolbar ? "flex-wrap gap-x-2 gap-y-1" : "justify-between gap-2",
            )}
          >
            <div
              ref={toolsRowRef}
              className={cn(
                "flex flex-wrap items-center gap-0.5",
                adaptiveToolbar ? "max-w-full shrink-0" : "min-w-0",
              )}
            >
              <Popover open={uploadMenuOpen} onOpenChange={setUploadMenuOpen}>
                <input
                  ref={fileInputRef}
                  className="hidden"
                  multiple
                  onChange={handleUploadInputChange}
                  type="file"
                />
                <input
                  ref={imageInputRef}
                  accept={IMAGE_UPLOAD_ACCEPT}
                  className="hidden"
                  multiple
                  onChange={handleUploadInputChange}
                  type="file"
                />
                <PopoverTrigger asChild>
                  <Button
                    variant="ghost"
                    size="icon"
                    disabled={!onExportConversation && !canUpload && !(hasScriptMenu && ready && !disabled)}
                    aria-label={t("chat.more_options")}
                    data-testid="chat-more"
                    className="size-8 rounded-full text-muted-foreground hover:text-foreground"
                  >
                    <AppearanceIcon slot="tool/plus" fallback={Plus}
                      className={cn("size-4 transition-transform", uploadMenuOpen && "[&.lucide]:rotate-45")}
                    />
                  </Button>
                </PopoverTrigger>
                <PopoverContent className="max-h-[var(--radix-popover-content-available-height)] w-[min(92vw,24rem)] space-y-2 overflow-y-auto overscroll-contain p-3"
                  side="top" align="start" collisionPadding={8}
                  onPointerDown={() => {
                    uploadMenuPointerDownRef.current = true;
                    const release = () => {
                      uploadMenuPointerDownRef.current = false;
                      window.removeEventListener("pointerup", release);
                      window.removeEventListener("pointercancel", release);
                    };
                    window.addEventListener("pointerup", release, { once: true });
                    window.addEventListener("pointercancel", release, { once: true });
                  }}
                  onKeyDownCapture={() => {
                    uploadMenuPointerDownRef.current = false;
                  }}
                  onFocus={(event) => {
                    if (uploadMenuPointerDownRef.current) return;
                    scrollFocusedItemIntoMenu(event.currentTarget, event.target);
                  }}
                  onCloseAutoFocus={event => {
                    if (document.activeElement === document.body || document.activeElement?.closest("[data-slot=popover-content]")) {
                      event.preventDefault();
                      textareaRef.current?.focus({ preventScroll: true });
                    }
                  }}>
                  <div className="grid grid-cols-4 gap-2" data-testid="chat-more-grid">
                    <Button variant="ghost" className={MORE_TILE_CLASS} disabled={!canUpload} onClick={() => imageInputRef.current?.click()}>
                      <AppearanceIcon slot="tool/image" fallback={Image} className="size-6" />
                      <span className="max-w-full truncate">{t("chat.upload_image")}</span>
                    </Button>
                    <Button variant="ghost" className={MORE_TILE_CLASS} disabled={!canUpload} onClick={() => fileInputRef.current?.click()}>
                      <AppearanceIcon slot="tool/file_text" fallback={File} className="size-6" />
                      <span className="max-w-full truncate">{t("chat.upload_document")}</span>
                    </Button>
                    {canFileManager ? (
                      <Button
                        variant="ghost"
                        className={MORE_TILE_CLASS}
                        data-testid="chat-more-file-manager"
                        disabled={!canUpload}
                        onClick={() => {
                          setUploadMenuOpen(false);
                          setFileManagerOpen(true);
                        }}
                      >
                        <AppearanceIcon slot="tool/file_manager" className="size-6" />
                        <span className="max-w-full truncate">{t("chat.file_manager")}</span>
                      </Button>
                    ) : null}
                    {!isCliSession ? <ReasoningPickerButton disabled={!canSwitchModel} /> : null}
                    {!isCliSession && canCacheKeepAlive ? (
                      <CacheKeepAliveTile
                        disabled={!canUpload}
                        onOpenSettings={() => {
                          setUploadMenuOpen(false);
                          navigate("/settings/cache-keep-alive");
                        }}
                      />
                    ) : null}
                    {canQubagu ? (
                      <QubaguTile
                        disabled={!canUpload}
                        onOpenSettings={() => {
                          setUploadMenuOpen(false);
                          navigate("/settings/qubagu");
                        }}
                      />
                    ) : null}
                    {canTavern ? (
                      <MoreTile
                        icon="tool/prompt"
                        label={t("chat.prompt_menu")}
                        testId="chat-more-prompt"
                        disabled={!canUpload || !currentAssistant}
                        onClick={() => {
                          setUploadMenuOpen(false);
                          setPromptSwitchesOpen(true);
                        }}
                        onOpenSettings={() => {
                          setUploadMenuOpen(false);
                          navigate(`/settings/assistants/${currentAssistant?.id}`);
                        }}
                      />
                    ) : null}
                    {hasScriptMenu && scriptOwner && (
                      <MoreTile icon="tool/prompt" label={t("common:chat_core.tavern_scripts_title")} testId="chat-more-scripts"
                        disabled={!ready || disabled} onClick={()=>{
                          setUploadMenuOpen(false);
                          setScriptManager(scriptOwner.id);
                        }}/>
                    )}
                    {onCompressConversation && (
                      <MoreTile
                        icon="tool/compress"
                        label={t("chat.compress_conversation")}
                        testId="chat-more-compress"
                        disabled={!canUpload}
                        onClick={() => {
                          setUploadMenuOpen(false);
                          onCompressConversation();
                        }}
                      />
                    )}
                    {onOpenContextBreakdown && (
                      <MoreTile
                        icon="tool/usage"
                        label={t("chat.context_breakdown")}
                        testId="chat-input-context-breakdown"
                        disabled={!ready || disabled}
                        onClick={() => {
                          setUploadMenuOpen(false);
                          onOpenContextBreakdown();
                        }}
                      />
                    )}
                    {onSendDraftToPhone && (
                      <MoreTile
                        icon="tool/draft_to_phone"
                        label={t("handoff.send")}
                        testId="chat-more-draft-to-phone"
                        disabled={!ready || disabled}
                        onClick={() => {
                          setUploadMenuOpen(false);
                          onSendDraftToPhone();
                        }}
                      />
                    )}
                  </div>
                  {onExportConversation && (
                    <Button variant="ghost" disabled={exportingConversation} className="h-auto w-full justify-start whitespace-normal text-left"
                      onClick={() => {
                        setUploadMenuOpen(false);
                        void onExportConversation(false);
                      }}
                    >
                      <FileDown className="size-4" />
                      {t("chat.export_conversation")}
                    </Button>
                  )}
                  {onExportConversation && (
                    <Button variant="ghost" disabled={exportingConversation} className="h-auto w-full justify-start whitespace-normal text-left"
                      onClick={() => {
                        setUploadMenuOpen(false);
                        void onExportConversation(true);
                      }}
                    >
                      <FileDown className="size-4" />
                      {t("chat.export_conversation_with_reasoning")}
                    </Button>
                  )}
                </PopoverContent>
              </Popover>
              {canFileManager && fileManagerOpen ? (
                <LazyBoundary namespaces={FILE_MANAGER_PICK_I18N_NAMESPACES}>
                  <FileManagerPickDialog
                    open={fileManagerOpen}
                    onOpenChange={setFileManagerOpen}
                    onPicked={(files) => void toMessageParts(files, askCompress).then(onAddParts)}
                  />
                </LazyBoundary>
              ) : null}
              {imageSendDialog}
              {canTavern && promptSwitchesOpen ? (
                <LazyBoundary namespaces={TAVERN_QUICK_I18N_NAMESPACES}>
                  <AssistantQuickConfigDialog
                    open={promptSwitchesOpen}
                    onClose={() => setPromptSwitchesOpen(false)}
                    onOpenSettings={(assistantId) => {
                      setPromptSwitchesOpen(false);
                      navigate(`/settings/assistants/${assistantId}`);
                    }}
                  />
                </LazyBoundary>
              ) : null}
              {canSearch ? <SearchPickerButton codex={codex} disabled={!canSwitchModel} /> : null}
              {canMcp ? <McpPickerButton disabled={!canSwitchModel} /> : null}
              {canExtensions ? (
                <ExtensionPickerButton
                  conversationId={conversation?.id ?? null}
                  assistantId={conversation?.assistantId}
                  conversationModeInjectionIds={conversation?.modeInjectionIds}
                  conversationLorebookIds={conversation?.lorebookIds}
                  conversationDiceIds={conversation?.diceIds}
                  draftKey={draftKey}
                  isCliSession={isCliSession}
                  disabled={!ready || disabled || uploading || submitting}
                  isGenerating={isGenerating}
                />
              ) : null}
              {canTavern ? (
                <TavernPickerButton conversationId={conversation?.id ?? null} disabled={!canSwitchModel} />
              ) : null}
              {canWorkspaces ? (
                <WorkspacePickerButton
                  conversation={conversation}
                  disabled={conversation?.workspaceTarget
                    ? !ready || disabled || uploading || submitting
                    : !canSwitchModel}
                  labelClassName={adaptiveToolbar ? "@2xl/composer:inline" : undefined}
                  onConversationCreated={onConversationCreated}
                  folderId={folderId}
                  initialTitle={initialTitle}
                />
              ) : null}
            </div>
            <div
              ref={sendClusterRef}
              className={cn(
                "flex min-w-0 items-center",
                // Adaptive: grows into the rest of the row (or the whole second row); its own
                // width then decides how much model name and reasoning label fit. Beside the
                // tools it hugs the right edge; on its own row the model starts at the left.
                adaptiveToolbar
                  ? cn("@container/send grow basis-76 gap-1", !toolbarWrapped && "justify-end")
                  : "shrink-0 gap-0.5 sm:gap-1",
              )}
            >
              {!isCliSession ? (
                <ModelList
                  codex={codex}
                  disabled={!canSwitchModel}
                  className={adaptiveToolbar ? "max-w-56 shrink" : "max-w-[120px] sm:max-w-56"}
                  popoverAlign={toolbarWrapped ? "start" : "end"}
                />
              ) : null}
              {pureText && <span className="text-xs text-muted-foreground">{t("cli:pureTag")}</span>}
              {canWorkspaces ? <WorkspaceTerminalButton disabled={!ready || disabled} conversation={conversation} /> : null}
              {canPromptPolish && ((settings?.promptPolish?.enabled ?? true) || polishState.phase === "running") ? (
                <Button
                  type="button"
                  data-testid="chat-polish-button"
                  aria-label={
                    polishState.phase === "running"
                      ? t("chat.polish_cancel")
                      : polishState.phase === "done"
                        ? t("chat.polish_undo")
                        : t("chat.polish")
                  }
                  title={
                    polishState.phase === "running"
                      ? t("chat.polish_cancel")
                      : polishState.phase === "done"
                        ? t("chat.polish_undo")
                        : polishModel
                          ? t("chat.polish_with", { model: getModelDisplayName(polishModel.displayName, polishModel.modelId) })
                          : t("chat.polish")
                  }
                  onClick={() => {
                    if (polishState.phase === "running") polisher.cancel();
                    else if (polishState.phase === "done") polisher.undo();
                    else if (canPolish) void polisher.start();
                  }}
                  disabled={(isEditing && (submitting || disabled)) || (polishState.phase === "idle" && !canPolish)}
                  size="icon"
                  variant="ghost"
                  className={cn(
                    "size-9 shrink-0 rounded-full",
                    polishState.phase === "done" ? "text-primary" : "text-muted-foreground hover:text-foreground",
                    toolbarWrapped && "ml-auto",
                  )}
                >
                  {polishState.phase === "running" ? (
                    <LoaderCircle className="size-4 animate-spin" />
                  ) : polishState.phase === "done" ? (
                    <Undo2 className="size-4" />
                  ) : (
                    <AppearanceIcon slot="tool/wand_sparkles" fallback={WandSparkles} className="size-4" />
                  )}
                </Button>
              ) : null}
              <Button
                key={canStop ? stopTree?.key ?? "stop" : "send"}
                data-rk-send
                aria-label={canStop ? t("chat.stop_generating") : t(isEditing ? "chat.save_edit" : "chat.send")}
                title={canStop ? t("chat.stop_generating") : sendHint}
                {...primaryPress}
                disabled={actionDisabled}
                size="icon"
                className={cn(
                  "size-9 shrink-0 rounded-full",
                  canStop && !submitting
                    ? "bg-destructive text-destructive-foreground hover:bg-destructive/90"
                    : "bg-primary text-primary-foreground hover:bg-primary/90",
                )}
              >
                {submitting || uploading ? (
                  <LoaderCircle className="size-4 animate-spin" />
                ) : canStop ? (
                  <Square className="size-4" />
                ) : isEditing ? (
                  <Check className="size-4" />
                ) : (
                  <AppearanceIcon slot="action/arrow_up" fallback={ArrowUp} className="size-4" />
                )}
              </Button>
              {onSendNoAnswer && !isEditing ? (
                <DropdownMenu>
                  <DropdownMenuTrigger asChild>
                    <Button
                      aria-label={t("chat.send_more_options")}
                      title={t("chat.send_more_options")}
                      disabled={secondaryDisabled}
                      size="icon"
                      variant="ghost"
                      className="size-9 shrink-0 rounded-full text-muted-foreground hover:text-foreground"
                    >
                      <AppearanceIcon slot="action/send_options" className="size-4" />
                    </Button>
                  </DropdownMenuTrigger>
                  <DropdownMenuContent side="top" align="end" className="min-w-48">
                    {companion && (
                      <DropdownMenuItem disabled={companion.disabled || secondaryDisabled}
                        onClick={() => void handleSecondaryAction(true)}>
                        <MessageSquareText className="size-4" />
                        {companion.label}
                      </DropdownMenuItem>
                    )}
                    <DropdownMenuItem
                      disabled={secondaryDisabled}
                      onClick={() => {
                        void handleSecondaryAction();
                      }}
                    >
                      <MessageSquarePlus className="size-4" />
                      {t("chat.send_without_answer")}
                    </DropdownMenuItem>
                  </DropdownMenuContent>
                </DropdownMenu>
              ) : null}
            </div>
          </div>
        </div>
        <p className="sr-only">{sendHint}</p>
        {error ? (
          <p role="alert" data-testid="chat-input-error" className="mt-1 text-center text-xs text-destructive">
            {error}
          </p>
        ) : null}
      </div>
    </div>
  );
}

export const ChatInput = React.memo(ChatInputInner);
ChatInput.displayName = "ChatInput";
