import { copyTextToClipboard } from "~/lib/clipboard";
import { usePanelDraft } from "~/hooks/use-panel-draft";
import * as React from "react";

import {
  ArrowUp,
  BarChart3,
  BookOpen,
  Check,
  Eraser,
  Folder,
  FolderLock,
  FolderOpen,
  History,
  LoaderCircle,
  MessageSquareText,
  Settings2,
  Shrink,
  UsersRound,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { useReading } from "~/components/reading-controller";
import { Button } from "~/components/ui/button";
import { CollaborationSettingsDialog } from "~/components/collaboration-settings";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import { hasCapability } from "~/lib/runtime-capabilities";
import { cn } from "~/lib/utils";
import { useWorkspaceBinding, workspaceTarget } from "~/lib/workspace-binding";
import api, { ApiError } from "~/services/api";
import { useSettingsStore } from "~/stores";
import { workspaceApi, parentWorkspacePath } from "@overlay/lib/workspace";
import type { WorkspaceFileEntry } from "@overlay/types/workspace";
import type { AssistantProfile, ConversationDto } from "~/types";

const WORKSPACE_PREFIX = "/workspace";

function toAbsoluteWorkspacePath(relativePath: string): string {
  return relativePath ? `${WORKSPACE_PREFIX}/${relativePath}` : WORKSPACE_PREFIX;
}

function fromAbsoluteWorkspacePath(absolutePath: string | null | undefined): string {
  if (!absolutePath) return "";
  return absolutePath
    .replace(new RegExp(`^${WORKSPACE_PREFIX}/`), "")
    .replace(new RegExp(`^${WORKSPACE_PREFIX}$`), "");
}

interface SystemPromptDialogProps {
  conversationId: string;
  open: boolean;
  initialPrompt: string;
  onOpenChange: (open: boolean) => void;
  onSave: (prompt: string | null) => Promise<void>;
}

interface SystemPromptDraft {
  base: string;
  text: string;
  pending?: string[];
}

function SystemPromptDialog({
  conversationId,
  open,
  initialPrompt,
  onOpenChange,
  onSave,
}: SystemPromptDialogProps) {
  const { t } = useTranslation("page");
  const [draft, setDraft, isCurrentDraft] = usePanelDraft<SystemPromptDraft>(`system/${conversationId}`);
  const text = draft?.text ?? initialPrompt;
  const [savingTarget, setSavingTarget] = React.useState<string | null>(null);
  const saving = savingTarget !== null;
  const savingRef = React.useRef(false);
  const initialPromptRef = React.useRef(initialPrompt);
  initialPromptRef.current = initialPrompt;
  const [previous, setPrevious] = React.useState<string>();
  const isKnownBase =
    draft != null &&
    (initialPrompt === draft.base ||
      draft.pending?.includes(initialPrompt) === true ||
      (savingTarget !== null && initialPrompt === savingTarget));
  const conflict = Boolean(draft && !isKnownBase && initialPrompt !== text);
  const mounted = React.useRef(false);
  React.useLayoutEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);
  React.useEffect(() => {
    if (saving || !draft?.pending?.length) return;
    if (!draft.pending.includes(initialPrompt)) return;
    setDraft((current) => {
      if (!current?.pending?.length) return current;
      const idx = current.pending.lastIndexOf(initialPrompt);
      if (idx === -1) return current;
      const nextPending = current.pending.slice(idx + 1);
      if (nextPending.length === 0 && current.text === initialPrompt) return undefined;
      return {
        base: initialPrompt,
        text: current.text,
        ...(nextPending.length > 0 ? { pending: nextPending } : {}),
      };
    });
  }, [draft?.pending, initialPrompt, saving, setDraft]);
  const submit = React.useCallback(
    async (prompt: string | null) => {
      if (savingRef.current) return;
      const target = prompt ?? "";
      savingRef.current = true;
      setSavingTarget(target);
      try {
        await onSave(prompt);
        if (isCurrentDraft()) {
          setDraft(undefined);
          if (mounted.current) onOpenChange(false);
        } else {
          setDraft((current) => {
            if (!current) return current;
            if (initialPromptRef.current === target) {
              return current.text === target ? undefined : { base: target, text: current.text };
            }
            const pending = current.pending?.includes(target)
              ? current.pending
              : [...(current.pending ?? []), target];
            return { base: current.base, pending, text: current.text };
          });
        }
      } catch (saveError) {
        toast.error(
          saveError instanceof Error ? saveError.message : t("conversations.settings.save_failed"),
        );
      } finally {
        savingRef.current = false;
        if (mounted.current) setSavingTarget(null);
      }
    },
    [onOpenChange, onSave, isCurrentDraft, setDraft, t],
  );

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="max-h-[90dvh] max-w-lg overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{t("conversations.settings.system_prompt_title")}</DialogTitle>
          <DialogDescription>
            {t("conversations.settings.system_prompt_description")}
          </DialogDescription>
        </DialogHeader>
        <Textarea
          value={text}
          onChange={event => {
            const value = event.target.value;
            setDraft(
              value === initialPrompt && !saving && !draft?.pending?.length
                ? undefined
                : {
                    base: draft?.base ?? initialPrompt,
                    ...(draft?.pending?.length ? { pending: draft.pending } : {}),
                    text: value,
                  },
            );
          }}
          placeholder={t("conversations.settings.system_prompt_placeholder")}
          className="max-h-[50vh] min-h-32 resize-none"
        />
        {conflict && <div className="space-y-1 text-sm">
          <p role="status">{t("conversations.settings.prompt_changed")}</p>
          <pre className="max-h-32 overflow-y-auto rounded-md bg-muted p-2 whitespace-pre-wrap break-words select-text">
            {initialPrompt || t("conversations.settings.prompt_default")}
          </pre>
          <div className="flex flex-wrap gap-1">
            <Button variant="outline" size="sm" onClick={() => {
              setPrevious(text);
              setDraft(undefined);
            }}>{t("conversations.settings.prompt_accept")}</Button>
            <Button variant="outline" size="sm" onClick={() => void copyTextToClipboard(text)
              .then(() => toast.success(t("conversations.settings.prompt_copied")))
              .catch(() => toast.error(t("conversations.settings.prompt_copy_failed")))}>
              {t("conversations.settings.prompt_copy")}
            </Button>
          </div>
        </div>}
        {previous !== undefined && <Button size="sm" variant="outline" onClick={() => {
          setDraft({ base: initialPrompt, text: previous });
          setPrevious(undefined);
        }}>{t("conversations.settings.prompt_undo")}</Button>}
        <DialogFooter className="sm:justify-between">
          <Button
            type="button"
            variant="ghost"
            className="text-destructive hover:text-destructive"
            disabled={saving || initialPrompt.length === 0}
            onClick={() => void submit(null)}
          >
            {t("conversations.settings.system_prompt_clear")}
          </Button>
          <div className="flex gap-2">
            <Button
              type="button"
              variant="outline"
              disabled={saving}
              onClick={() => onOpenChange(false)}
            >
              {t("conversations.settings.cancel")}
            </Button>
            <Button
              type="button"
              disabled={saving}
              onClick={() => {
                const trimmed = text.trim();
                void submit(trimmed.length > 0 ? trimmed : null);
              }}
            >
              {saving ? t("conversations.settings.saving") :
                t(conflict ? "conversations.settings.prompt_replace" : "conversations.settings.save")}
            </Button>
          </div>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

interface WorkspaceCwdDialogProps {
  open: boolean;
  workspaceId: string;
  currentCwd: string | null | undefined;
  onOpenChange: (open: boolean) => void;
  onSave: (cwd: string | null) => Promise<void>;
}

export function WorkspaceCwdDialog({
  open,
  workspaceId,
  currentCwd,
  onOpenChange,
  onSave,
}: WorkspaceCwdDialogProps) {
  const { t } = useTranslation("page");
  const [browsePath, setBrowsePath] = React.useState(() => fromAbsoluteWorkspacePath(currentCwd));
  const [entries, setEntries] = React.useState<WorkspaceFileEntry[]>([]);
  const [loading, setLoading] = React.useState(false);
  const [loadError, setLoadError] = React.useState(false);
  const [sandboxPaused, setSandboxPaused] = React.useState(false);
  const [wakeSandbox, setWakeSandbox] = React.useState(false);
  const [saving, setSaving] = React.useState(false);
  // A later snapshot must not redirect a folder already being browsed.
  const [opened] = React.useState({ workspaceId, currentCwd, onSave });

  React.useEffect(() => {
    if (!open) return;
    let mounted = true;
    setLoading(true);
    setLoadError(false);
    setSandboxPaused(false);
    workspaceApi
      .listFiles(opened.workspaceId, "FILES", browsePath, wakeSandbox ? undefined : { noWake: true })
      .then((result) => {
        if (!mounted) return;
        setEntries(result.entries.filter((entry) => entry.isDirectory));
      })
      .catch((caught: unknown) => {
        if (!mounted) return;
        setEntries([]);
        if (caught instanceof ApiError && caught.errorCode === "SANDBOX_PAUSED") {
          setSandboxPaused(true);
        } else {
          setLoadError(true);
        }
      })
      .finally(() => {
        if (mounted) setLoading(false);
      });
    return () => {
      mounted = false;
    };
  }, [browsePath, open, opened, wakeSandbox]);

  const submit = React.useCallback(
    async (cwd: string | null) => {
      if (saving) return;
      setSaving(true);
      try {
        await opened.onSave(cwd);
        onOpenChange(false);
      } catch (saveError) {
        toast.error(
          saveError instanceof ApiError && saveError.code === 409 ? t("input:workspace.cwd_changed")
            : saveError instanceof Error ? saveError.message : t("conversations.settings.save_failed"),
        );
      } finally {
        setSaving(false);
      }
    },
    [onOpenChange, opened, saving, t],
  );

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="max-w-lg">
        <DialogHeader>
          <DialogTitle>{t("conversations.settings.cwd_title")}</DialogTitle>
          <DialogDescription>{t("conversations.settings.cwd_description")}</DialogDescription>
        </DialogHeader>

        <div className="flex items-center gap-1">
          <Button
            type="button"
            size="icon-sm"
            variant="ghost"
            disabled={!browsePath}
            aria-label={t("conversations.settings.cwd_up")}
            title={t("conversations.settings.cwd_up")}
            onClick={() => setBrowsePath(parentWorkspacePath(browsePath))}
          >
            <ArrowUp className="size-4" />
          </Button>
          <div className="min-w-0 flex-1 truncate rounded-md bg-muted px-3 py-1.5 text-sm text-muted-foreground">
            {toAbsoluteWorkspacePath(browsePath)}
          </div>
        </div>

        <div className="max-h-64 min-h-32 overflow-y-auto rounded-md border">
          {loading ? (
            <div className="flex h-32 items-center justify-center">
              <LoaderCircle className="size-5 animate-spin text-muted-foreground" />
            </div>
          ) : sandboxPaused ? (
            <div className="flex h-32 flex-col items-center justify-center gap-2 px-4 text-center text-sm text-muted-foreground">
              <span>{t("common:chat_core.workspace_sandbox_paused_files_notice")}</span>
              <Button type="button" size="sm" variant="outline" onClick={() => setWakeSandbox(true)}>
                {t("common:chat_core.workspace_sandbox_paused_wake_action")}
              </Button>
            </div>
          ) : loadError ? (
            <div className="flex h-32 items-center justify-center px-4 text-center text-sm text-muted-foreground">
              {t("conversations.settings.cwd_load_failed")}
            </div>
          ) : entries.length === 0 ? (
            <div className="flex h-32 items-center justify-center px-4 text-center text-sm text-muted-foreground">
              {t("conversations.settings.cwd_no_subdirectories")}
            </div>
          ) : (
            <ul>
              {entries.map((entry) => (
                <li key={entry.path}>
                  <button
                    type="button"
                    className="flex w-full items-center gap-2 px-3 py-2 text-left text-sm hover:bg-muted"
                    onClick={() => setBrowsePath(entry.path)}
                  >
                    <Folder className="size-4 shrink-0 text-primary" />
                    <span className="min-w-0 flex-1 truncate">{entry.name}</span>
                    <FolderOpen className="size-3.5 shrink-0 text-muted-foreground" />
                  </button>
                </li>
              ))}
            </ul>
          )}
        </div>

        <DialogFooter className="sm:justify-between">
          <Button
            type="button"
            variant="ghost"
            className="text-destructive hover:text-destructive"
            disabled={saving || !opened.currentCwd}
            onClick={() => void submit(null)}
          >
            {t("conversations.settings.cwd_reset")}
          </Button>
          <div className="flex gap-2">
            <Button
              type="button"
              variant="outline"
              disabled={saving}
              onClick={() => onOpenChange(false)}
            >
              {t("conversations.settings.cancel")}
            </Button>
            <Button
              type="button"
              disabled={saving}
              onClick={() => void submit(toAbsoluteWorkspacePath(browsePath))}
            >
              {saving ? t("conversations.settings.saving") : t("conversations.settings.cwd_set")}
            </Button>
          </div>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

export interface ConversationSettingsMenuProps {
  conversation: ConversationDto;
  assistant: AssistantProfile | null;
  workspaceId: string | null;
  canClearContext?: boolean;
  onOpenCompress?: () => void;
  onOpenContextRecords?: () => void;
  onOpenContextUsage?: () => void;
  onClearContext?: () => void;
  onMaterials?: () => void;
}

export function ConversationSettingsMenu({
  conversation,
  assistant,
  workspaceId,
  canClearContext = false,
  onOpenCompress,
  onOpenContextRecords,
  onOpenContextUsage,
  onClearContext,
  onMaterials,
}: ConversationSettingsMenuProps) {
  const { t } = useTranslation("page");
  const reading = useReading();
  const canCollaboration = useSettingsStore((state) => hasCapability(state.settings, "collaboration"));
  const [menuOpen, setMenuOpen] = React.useState(false);
  const [promptDialogOpen, setPromptDialogOpen] = React.useState(false);
  const [cwdDialogOpen, setCwdDialogOpen] = React.useState(false);
  const [collaborationOpen, setCollaborationOpen] = React.useState(false);

  const allowSystemPrompt = assistant?.allowConversationSystemPrompt === true;
  const hasWorkspace = Boolean(workspaceId);
  const binding = useWorkspaceBinding(assistant?.id, conversation.id, conversation.workspaceTarget?.locked);
  const expectedWorkspace = React.useMemo(() => workspaceTarget(assistant, conversation), [assistant, conversation]);
  const cwd = expectedWorkspace ? expectedWorkspace.workspaceCwd : conversation.workspaceCwd;
  const scoped = expectedWorkspace?.workspaceCwdScoped ?? conversation.workspaceCwdScoped !== false;

  const updateConversation = React.useCallback(
    async (patch: Record<string, unknown>) => {
      // The acknowledgement may contain an older database tree; only SSE updates the view.
      await api.put(`conversations/${conversation.id}`, patch, { retry: 0 });
    },
    [conversation.id],
  );

  const handleSavePrompt = React.useCallback(
    (prompt: string | null) => updateConversation({ customSystemPrompt: prompt }).then(() => {}),
    [updateConversation],
  );

  const handleSaveCwd = React.useCallback(
    (cwd: string | null) => updateConversation({ workspaceCwd: cwd, expectedWorkspace }),
    [expectedWorkspace, updateConversation],
  );
  const [scopedSaving, setScopedSaving] = React.useState(false);

  const hasContextMenu = Boolean(
    onOpenCompress || onOpenContextRecords || onOpenContextUsage || onClearContext,
  );

  return (
    <>
      <DropdownMenu open={menuOpen} onOpenChange={setMenuOpen}>
        <DropdownMenuTrigger asChild>
          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            aria-label={t("conversations.settings.open")}
            title={t("conversations.settings.open")}
          >
            <Settings2 className="size-4" />
          </Button>
        </DropdownMenuTrigger>
        <DropdownMenuContent align="end" className="w-64">
          {reading.library && <DropdownMenuItem onSelect={() => {
            const source = Array.from(document.querySelectorAll<HTMLElement>('[data-reading-scene="chat"]'))
              .find(node => node.clientWidth > 0);
            reading.open({ scene: "chat", source });
          }}>
            <BookOpen className="size-4" />{t("reading:title")}
          </DropdownMenuItem>}
          {canCollaboration ? (
            <DropdownMenuItem onSelect={() => setCollaborationOpen(true)}>
              <UsersRound className="size-4" />
              <span className="min-w-0 flex-1 truncate">{t("common:chat_core.workspace_collaboration_title")}</span>
            </DropdownMenuItem>
          ) : null}
          {allowSystemPrompt ? (
            <DropdownMenuItem
              onSelect={() => {
                setPromptDialogOpen(true);
              }}
            >
              <MessageSquareText className="size-4" />
              <span className="min-w-0 flex-1 truncate">
                {t("conversations.settings.system_prompt_title")}
              </span>
              {conversation.customSystemPrompt ? <Check className="size-3.5 text-primary" /> : null}
            </DropdownMenuItem>
          ) : null}

          {allowSystemPrompt && hasWorkspace ? <DropdownMenuSeparator /> : null}

          {hasWorkspace ? (
            <DropdownMenuItem
              disabled={!!binding}
              onSelect={() => {
                setCwdDialogOpen(true);
              }}
            >
              <Folder className="size-4" />
              <span className="min-w-0 flex-1 truncate">
                {t("conversations.settings.cwd_title")}
              </span>
              <span
                className={cn(
                  "shrink-0 text-xs",
                  cwd ? "text-primary" : "text-muted-foreground",
                )}
              >
                {cwd ?? WORKSPACE_PREFIX}
              </span>
            </DropdownMenuItem>
          ) : null}
          {hasWorkspace ? (
            <DropdownMenuItem
              // 开关项：点击切换，不关菜单
              onSelect={(event) => event.preventDefault()}
              disabled={scopedSaving || !!binding}
              onClick={() => {
                setScopedSaving(true);
                updateConversation({ workspaceCwdScoped: !scoped, expectedWorkspace })
                  .catch((error: unknown) => toast.error(error instanceof ApiError && error.code === 409
                    ? t("input:workspace.cwd_changed") : error instanceof Error ? error.message : String(error)))
                  .finally(() => setScopedSaving(false));
              }}
            >
              <FolderLock className="size-4" />
              <span className="min-w-0 flex-1 truncate">{t("conversations.settings.cwd_scoped")}</span>
              <Switch
                size="sm"
                checked={scoped}
                className="pointer-events-none"
                aria-hidden
                tabIndex={-1}
              />
            </DropdownMenuItem>
          ) : null}

          {hasContextMenu ? (
            <>
              {allowSystemPrompt || hasWorkspace ? <DropdownMenuSeparator /> : null}
              {onOpenCompress ? (
                <DropdownMenuItem
                  onSelect={() => {
                    onOpenCompress();
                  }}
                  data-testid="menu-compress-context"
                >
                  <Shrink className="size-4" />
                  <span className="min-w-0 flex-1 truncate">{t("conversations.compress.menu")}</span>
                </DropdownMenuItem>
              ) : null}
              {onOpenContextRecords ? (
                <DropdownMenuItem
                  onSelect={() => {
                    onOpenContextRecords();
                  }}
                  data-testid="menu-context-records"
                >
                  <History className="size-4" />
                  <span className="min-w-0 flex-1 truncate">{t("context.records")}</span>
                </DropdownMenuItem>
              ) : null}
              {onOpenContextUsage ? (
                <DropdownMenuItem
                  onSelect={() => {
                    onOpenContextUsage();
                  }}
                  data-testid="menu-context-usage"
                >
                  <BarChart3 className="size-4" />
                  <span className="min-w-0 flex-1 truncate">{t("conversations.context_usage.menu")}</span>
                </DropdownMenuItem>
              ) : null}
              {onClearContext ? (
                <DropdownMenuItem
                  disabled={!canClearContext}
                  onSelect={() => {
                    onClearContext();
                  }}
                  data-testid="menu-clear-context"
                >
                  <Eraser className="size-4" />
                  <span className="min-w-0 flex-1 truncate">{t("conversations.context_records.clear_context")}</span>
                </DropdownMenuItem>
              ) : null}
            </>
          ) : null}
        </DropdownMenuContent>
      </DropdownMenu>

      {canCollaboration ? (
        <CollaborationSettingsDialog scope="conversations" id={conversation.id}
          open={collaborationOpen} onMaterials={onMaterials} onOpenChange={setCollaborationOpen} />
      ) : null}

      {allowSystemPrompt && promptDialogOpen ? (
        <SystemPromptDialog
          key={conversation.id}
          conversationId={conversation.id}
          open={promptDialogOpen}
          initialPrompt={conversation.customSystemPrompt ?? ""}
          onOpenChange={setPromptDialogOpen}
          onSave={handleSavePrompt}
        />
      ) : null}

      {cwdDialogOpen && hasWorkspace && workspaceId ? (
        <WorkspaceCwdDialog
          open={cwdDialogOpen}
          workspaceId={workspaceId}
          currentCwd={cwd}
          onOpenChange={setCwdDialogOpen}
          onSave={handleSaveCwd}
        />
      ) : null}
    </>
  );
}
