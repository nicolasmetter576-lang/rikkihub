import * as React from "react";
import { useTranslation } from "react-i18next";

import { Loader2, X } from "lucide-react";

import { ReadingSurface } from "~/components/reading-surface";
import Markdown from "~/components/markdown/markdown";
import { mountCodePreview, PREVIEW_IFRAME_SANDBOX } from "~/lib/preview-sandbox";
import {
  buildMermaidPreviewDoc,
  getCachedMermaidRuntime,
  loadMermaidRuntime,
} from "~/lib/mermaid-renderer";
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

const PANEL_RENDERERS: Record<string, WorkbenchPanelRenderer> = {
  "code-preview": {
    render: (panel) => <CodePreviewPanel panel={panel} />,
  },
};

export function WorkbenchHost({ panel, onClose, className }: WorkbenchHostProps) {
  const { t } = useTranslation();
  const renderer = PANEL_RENDERERS[panel.type];

  return (
    <section className={cn("flex h-full min-h-0 flex-col border-l", className)}>
      <div className="flex items-center justify-between gap-2 border-b px-3 py-2">
        <div className="min-w-0">
          <div className="truncate font-medium text-sm">{panel.title}</div>
          <div className="truncate text-muted-foreground text-xs">
            {t("workbench.type_label", { type: panel.type })}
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
