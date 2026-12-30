import * as React from "react";
import { useTranslation } from "react-i18next";

import { useQuery } from "@tanstack/react-query";
import { Download, Loader2, RefreshCw, X } from "lucide-react";
import { workspaceApi, workspaceQueryKeys } from "@overlay/lib/workspace";

import { ReadingSurface } from "~/components/reading-surface";
import Markdown from "~/components/markdown/markdown";
import { WorkspaceImageProvider } from "~/components/markdown/workspace-image-context";
import { mountCodePreview, PREVIEW_IFRAME_SANDBOX } from "~/lib/preview-sandbox";
import {
  buildMermaidPreviewDoc,
  getCachedMermaidRuntime,
  loadMermaidRuntime,
} from "~/lib/mermaid-renderer";
import {
  parentGuestDirectory,
  workspaceImageUrl,
  workspacePreviewApiUrl,
} from "~/lib/workspace-image";
import { Button } from "~/components/ui/button";
import { cn } from "~/lib/utils";

import { getCodePreviewLanguage } from "./code-preview-language";
import type { WorkbenchPanel } from "./workbench-context";

interface WorkbenchHostProps {
  panel: WorkbenchPanel;
  onClose: () => void;
  className?: string;
}

interface WorkbenchPanelRenderer {
  render: (panel: WorkbenchPanel) => React.ReactNode;
}

function readStringField(payload: Record<string, unknown>, key: string): string {
  const value = payload[key];
  return typeof value === "string" ? value : "";
}

function readNullableNumberField(payload: Record<string, unknown>, key: string): number | null {
  const value = payload[key];
  return typeof value === "number" && Number.isFinite(value) ? value : null;
}

function formatByteSize(bytes: number): string {
  if (bytes >= 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  if (bytes >= 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${bytes} B`;
}

function formatWorkspacePanelSubtitle(
  panel: WorkbenchPanel,
  t: (key: string, opts?: Record<string, unknown>) => string,
  workspaceName?: string | null,
): string {
  if (panel.type !== "workspace-file-preview") {
    return t("workbench.type_label", { type: panel.type });
  }
  const guestPath = readStringField(panel.payload, "guestPath");
  const startLine = readNullableNumberField(panel.payload, "startLine");
  const endLine = readNullableNumberField(panel.payload, "endLine");
  const showLine = startLine !== null && (startLine > 1 || (endLine !== null && endLine > startLine));
  const lineBadge = showLine
    ? (endLine !== null && endLine > startLine ? `L${startLine}–${endLine}` : `L${startLine}`)
    : null;
  return [workspaceName?.trim() || null, guestPath, lineBadge].filter(Boolean).join(" · ");
}

/** Rendered by the local mermaid runtime inside the preview sandbox; errors show in place. */
function MermaidPreview({ code, title }: { code: string; title: string }) {
  const { t } = useTranslation();
  const [runtime, setRuntime] = React.useState<string | null>(() => getCachedMermaidRuntime());
  const [loadFailed, setLoadFailed] = React.useState(false);

  React.useEffect(() => {
    if (runtime !== null) {
      return;
    }
    let cancelled = false;
    setLoadFailed(false);
    loadMermaidRuntime()
      .then((loaded) => {
        if (!cancelled) {
          setRuntime(loaded);
        }
      })
      .catch(() => {
        if (!cancelled) {
          setLoadFailed(true);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [runtime]);

  const srcDoc = React.useMemo(
    () =>
      runtime !== null
        ? buildMermaidPreviewDoc(code, t("workbench.mermaid_render_failed"), runtime)
        : null,
    [code, runtime, t],
  );

  if (loadFailed) {
    return (
      <div className="p-4">
        <pre className="whitespace-pre-wrap font-mono text-destructive text-xs">
          {t("workbench.mermaid_render_failed")}
        </pre>
      </div>
    );
  }

  if (srcDoc === null) {
    return (
      <div className="flex h-full w-full items-center justify-center text-muted-foreground text-xs">
        <Loader2 className="size-4 animate-spin" />
      </div>
    );
  }

  return (
    <iframe
      title={title}
      sandbox={PREVIEW_IFRAME_SANDBOX}
      srcDoc={srcDoc}
      className="h-full w-full border-0"
    />
  );
}

function CodePreviewPanel({ panel }: { panel: WorkbenchPanel }) {
  const { t } = useTranslation();
  const [mode, setMode] = React.useState<"preview" | "source">("preview");

  const language = readStringField(panel.payload, "language");
  const normalizedLanguage = getCodePreviewLanguage(language);
  const code = readStringField(panel.payload, "code");

  const canRenderPreview =
    normalizedLanguage === "html" ||
    normalizedLanguage === "svg" ||
    normalizedLanguage === "markdown" ||
    normalizedLanguage === "mermaid";

  React.useEffect(() => {
    setMode(canRenderPreview ? "preview" : "source");
  }, [canRenderPreview, panel.payload]);

  const frame = React.useRef<HTMLIFrameElement>(null);
  const storageId = readStringField(panel.payload, "storageId");
  React.useLayoutEffect(() => {
    if (!frame.current || !normalizedLanguage) return;
    return mountCodePreview(frame.current, normalizedLanguage, code, storageId);
  }, [code, mode, normalizedLanguage, storageId]);

  return (
    <div className="flex h-full min-h-0 flex-col">
      <div className="flex items-center gap-2 border-b px-3 py-2">
        <Button
          type="button"
          size="sm"
          variant={mode === "preview" ? "secondary" : "ghost"}
          disabled={!canRenderPreview}
          onClick={() => {
            setMode("preview");
          }}
        >
          {t("workbench.preview")}
        </Button>
        <Button
          type="button"
          size="sm"
          variant={mode === "source" ? "secondary" : "ghost"}
          onClick={() => {
            setMode("source");
          }}
        >
          {t("workbench.source_code")}
        </Button>
      </div>

      <div className="flex-1 min-h-0">
        {mode === "preview" && canRenderPreview ? (
          normalizedLanguage === "markdown" ? (
            <ReadingSurface scene="preview" className="h-full min-h-0">
              <div className="rw-body h-full overflow-auto p-4">
                <Markdown content={code} allowCodePreview={false} />
              </div>
            </ReadingSurface>
          ) : normalizedLanguage === "mermaid" ? (
            <MermaidPreview code={code} title={panel.title} />
          ) : (
            <iframe
              key={storageId}
              ref={frame}
              title={panel.title}
              sandbox={PREVIEW_IFRAME_SANDBOX}
              className="h-full w-full border-0"
            />
          )
        ) : (
          <pre className="h-full overflow-auto bg-muted/30 p-4 text-xs">
            {code || t("workbench.empty_content")}
          </pre>
        )}
      </div>
    </div>
  );
}

function UnknownPanel({ panel }: { panel: WorkbenchPanel }) {
  return (
    <div className="h-full overflow-auto p-4">
      <div className="rounded-lg border bg-muted/30 p-3 text-xs">
        <pre>{JSON.stringify(panel.payload, null, 2)}</pre>
      </div>
    </div>
  );
}

type WorkspacePreviewResponse = {
  kind: "text" | "image" | "binary" | "too_large";
  fileName: string;
  guestPath: string;
  sizeBytes: number;
  text?: string | null;
};

function WorkspaceFilePreviewPanel({ panel }: { panel: WorkbenchPanel }) {
  const { t } = useTranslation();
  const workspaceId = readStringField(panel.payload, "workspaceId");
  const scopeRaw = panel.payload.scope;
  const scope = typeof scopeRaw === "string" && scopeRaw.length > 0 ? scopeRaw : null;
  const guestPath = readStringField(panel.payload, "guestPath");
  const fallbackRaw = panel.payload.fallbackPath;
  const fallbackPath = typeof fallbackRaw === "string" && fallbackRaw.length > 0 ? fallbackRaw : null;
  const startLine = readNullableNumberField(panel.payload, "startLine");
  const endLine = readNullableNumberField(panel.payload, "endLine");

  const hasLineFocus = startLine !== null && (startLine > 1 || (endLine !== null && endLine > startLine));
  const isMarkdownFile = /\.(md|markdown)$/i.test(guestPath);
  const [mode, setMode] = React.useState<"preview" | "source">(
    isMarkdownFile && !hasLineFocus ? "preview" : "source",
  );
  const [reloadNonce, setReloadNonce] = React.useState(0);
  const [state, setState] = React.useState<
    | { status: "loading" }
    | { status: "error"; message: string }
    | { status: "ready"; data: WorkspacePreviewResponse }
  >({ status: "loading" });

  React.useEffect(() => {
    setMode(isMarkdownFile && !hasLineFocus ? "preview" : "source");
  }, [guestPath, hasLineFocus, isMarkdownFile, startLine, endLine]);

  React.useEffect(() => {
    if (!workspaceId || !guestPath) {
      setState({ status: "error", message: t("workbench.workspace_not_found") });
      return;
    }
    const controller = new AbortController();
    setState({ status: "loading" });
    const url = workspacePreviewApiUrl({ workspaceId, scope }, guestPath, { fallbackPath });
    fetch(url, { credentials: "same-origin", signal: controller.signal })
      .then(async (response) => {
        if (!response.ok) {
          if (response.status === 403) throw new Error(t("workbench.workspace_out_of_scope"));
          if (response.status === 404) throw new Error(t("workbench.workspace_not_found"));
          throw new Error(t("workbench.workspace_read_failed"));
        }
        return (await response.json()) as WorkspacePreviewResponse;
      })
      .then((data) => {
        if (!controller.signal.aborted) {
          setState({ status: "ready", data });
        }
      })
      .catch((err: unknown) => {
        if (controller.signal.aborted) return;
        setState({
          status: "error",
          message: err instanceof Error && err.message ? err.message : t("workbench.workspace_read_failed"),
        });
      });
    return () => controller.abort();
  }, [fallbackPath, guestPath, reloadNonce, scope, t, workspaceId]);

  const targetLineRef = React.useRef<HTMLDivElement | null>(null);
  React.useLayoutEffect(() => {
    if (
      state.status === "ready" &&
      state.data.kind === "text" &&
      (!isMarkdownFile || mode === "source") &&
      startLine !== null &&
      startLine > 1
    ) {
      targetLineRef.current?.scrollIntoView({ block: "center" });
    }
  }, [isMarkdownFile, mode, startLine, endLine, state]);

  if (state.status === "loading") {
    return (
      <div className="flex h-full w-full items-center justify-center text-muted-foreground text-xs">
        <Loader2 className="size-4 animate-spin" />
      </div>
    );
  }

  if (state.status === "error") {
    return (
      <div className="flex h-full flex-col items-center justify-center gap-3 p-6 text-center">
        <p className="text-destructive text-sm">{state.message}</p>
        <Button type="button" size="sm" variant="outline" onClick={() => setReloadNonce((n) => n + 1)}>
          <RefreshCw className="mr-1.5 size-3.5" />
          {t("workbench.retry")}
        </Button>
      </div>
    );
  }

  const { data } = state;
  const activeGuestPath = data.guestPath || guestPath;
  const activeMarkdown = /\.(md|markdown)$/i.test(activeGuestPath);
  const downloadUrl = workspacePreviewApiUrl({ workspaceId, scope }, activeGuestPath, { raw: true });
  const nestedWorkspaceCtx = {
    workspaceId,
    scope,
    cwd: parentGuestDirectory(activeGuestPath),
  };

  return (
    <div className="flex h-full min-h-0 flex-col">
      <div className="flex items-center justify-between gap-2 border-b px-3 py-1.5">
        <div className="flex items-center gap-1.5">
          {data.kind === "text" && activeMarkdown ? (
            <>
              <Button
                type="button"
                size="sm"
                variant={mode === "preview" ? "secondary" : "ghost"}
                onClick={() => setMode("preview")}
              >
                {t("workbench.preview")}
              </Button>
              <Button
                type="button"
                size="sm"
                variant={mode === "source" ? "secondary" : "ghost"}
                onClick={() => setMode("source")}
              >
                {t("workbench.source_code")}
              </Button>
            </>
          ) : (
            <span className="text-muted-foreground text-xs">{formatByteSize(data.sizeBytes)}</span>
          )}
        </div>
        <Button asChild size="sm" variant="ghost">
          <a href={downloadUrl} download={data.fileName}>
            <Download className="mr-1.5 size-3.5" />
            {t("workbench.download")}
          </a>
        </Button>
      </div>

      <div className="flex-1 min-h-0">
        {data.kind === "image" ? (
          <div className="flex h-full w-full items-center justify-center overflow-auto bg-muted/20 p-4">
            <img
              src={workspaceImageUrl(nestedWorkspaceCtx, activeGuestPath)}
              alt={data.fileName}
              className="max-h-full max-w-full rounded object-contain"
            />
          </div>
        ) : data.kind === "too_large" ? (
          <div className="flex h-full flex-col items-center justify-center gap-3 p-6 text-center">
            <p className="text-muted-foreground text-sm">
              {t("workbench.workspace_too_large", { size: formatByteSize(data.sizeBytes) })}
            </p>
            <Button asChild size="sm" variant="outline">
              <a href={downloadUrl} download={data.fileName}>
                <Download className="mr-1.5 size-3.5" />
                {t("workbench.download")}
              </a>
            </Button>
          </div>
        ) : data.kind === "binary" ? (
          <div className="flex h-full flex-col items-center justify-center gap-3 p-6 text-center">
            <p className="text-muted-foreground text-sm">
              {t("workbench.workspace_binary_hint", { size: formatByteSize(data.sizeBytes) })}
            </p>
            <Button asChild size="sm" variant="outline">
              <a href={downloadUrl} download={data.fileName}>
                <Download className="mr-1.5 size-3.5" />
                {t("workbench.download")}
              </a>
            </Button>
          </div>
        ) : activeMarkdown && mode === "preview" ? (
          <WorkspaceImageProvider value={nestedWorkspaceCtx}>
            <ReadingSurface scene="preview" className="h-full min-h-0">
              <div className="rw-body h-full overflow-auto p-4">
                <Markdown content={data.text ?? ""} allowRawHtml={false} allowCodePreview={false} />
              </div>
            </ReadingSurface>
          </WorkspaceImageProvider>
        ) : (
          <ReadingSurface scene="preview" className="h-full min-h-0">
            <div className="h-full overflow-auto py-2 font-mono text-xs leading-relaxed">
              {(data.text ?? "").length === 0 ? (
                <div className="px-4 py-2 text-muted-foreground">{t("workbench.empty_content")}</div>
              ) : (
                (data.text ?? "").split("\n").map((lineText, idx) => {
                  const lineNo = idx + 1;
                  const rangeEnd = endLine !== null && startLine !== null ? Math.max(startLine, endLine) : startLine;
                  const highlighted =
                    hasLineFocus &&
                    startLine !== null &&
                    rangeEnd !== null &&
                    lineNo >= startLine &&
                    lineNo <= rangeEnd;
                  return (
                    <div
                      key={lineNo}
                      ref={startLine !== null && lineNo === startLine ? targetLineRef : undefined}
                      className={cn(
                        "flex px-3 py-0.5",
                        highlighted && "bg-primary/12",
                      )}
                    >
                      <span className="mr-3 w-10 shrink-0 select-none text-right text-muted-foreground/65">
                        {lineNo}
                      </span>
                      <span className="min-w-0 flex-1 whitespace-pre-wrap break-words">
                        {lineText || "\u00A0"}
                      </span>
                    </div>
                  );
                })
              )}
            </div>
          </ReadingSurface>
        )}
      </div>
    </div>
  );
}

const PANEL_RENDERERS: Record<string, WorkbenchPanelRenderer> = {
  "code-preview": {
    render: (panel) => <CodePreviewPanel panel={panel} />,
  },
  "workspace-file-preview": {
    render: (panel) => <WorkspaceFilePreviewPanel panel={panel} />,
  },
};

export function WorkbenchHost({ panel, onClose, className }: WorkbenchHostProps) {
  const { t } = useTranslation();
  const renderer = PANEL_RENDERERS[panel.type];
  const previewWorkspaceId = panel.type === "workspace-file-preview"
    ? readStringField(panel.payload, "workspaceId")
    : "";
  const explicitWorkspaceName = panel.type === "workspace-file-preview"
    ? readStringField(panel.payload, "workspaceName")
    : "";
  const { data: workspaces } = useQuery({
    queryKey: workspaceQueryKeys.list,
    queryFn: () => workspaceApi.list(),
    enabled: Boolean(previewWorkspaceId) && !explicitWorkspaceName,
    staleTime: 30_000,
    retry: false,
  });
  const resolvedWorkspaceName = explicitWorkspaceName
    || workspaces?.find((item) => item.id === previewWorkspaceId)?.name
    || (previewWorkspaceId ? previewWorkspaceId.slice(0, 8) : null);

  return (
    <section className={cn("flex h-full min-h-0 flex-col border-l", className)}>
      <div className="flex items-center justify-between gap-2 border-b px-3 py-2">
        <div className="min-w-0">
          <div className="truncate font-medium text-sm">{panel.title}</div>
          <div className="truncate text-muted-foreground text-xs">
            {formatWorkspacePanelSubtitle(panel, t, resolvedWorkspaceName)}
          </div>
        </div>
        <Button
          aria-label={t("workbench.close_panel")}
          type="button"
          size="icon-sm"
          variant="ghost"
          onClick={onClose}
        >
          <X className="size-4" />
        </Button>
      </div>

      <div className="flex-1 min-h-0">
        {renderer ? renderer.render(panel) : <UnknownPanel panel={panel} />}
      </div>
    </section>
  );
}
