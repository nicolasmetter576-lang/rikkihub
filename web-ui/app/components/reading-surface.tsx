import * as React from "react";
import { paint, preparePicture, type PaintedPaper, type PaperRequest, type PictureCache } from "~/lib/reading-image";
import { drawPaper } from "~/lib/reading-paper";
import { chosenStyle, presets, readLibrary, resolveBinding, type ReadingScene, type ReadingStyle } from "~/lib/reading-style";
import { useSettingsStore } from "~/stores/settings";
import { cn } from "~/lib/utils";
import { useReading } from "./reading-controller";
import { toast } from "sonner";
import { useTranslation } from "react-i18next";
import "./reading.css";

function createWorker() {
  if (typeof Worker !== "undefined" && typeof OffscreenCanvas !== "undefined" && typeof createImageBitmap === "function") {
    try {
      return new Worker(new URL("../lib/reading-worker.ts", import.meta.url), { type: "module" });
    } catch {
      // Restricted browser profiles can expose Worker but disallow creating one.
      return;
    }
  }
}

export async function loadPicture(file: Blob, signal: AbortSignal) {
  const worker = createWorker();
  if (!worker) return preparePicture(file);
  try {
    return await new Promise<Blob>((resolve, reject) => {
      signal.addEventListener("abort", () => reject(signal.reason), { once: true });
      worker.onmessage = ({ data }) => data ? resolve(data) : reject(new Error("image"));
      worker.onerror = event => {
        event.preventDefault();
        if (!signal.aborted) resolve(preparePicture(file));
      };
      worker.postMessage(file);
    });
  } finally {
    worker.terminate();
  }
}

type PaintJob = PaperRequest & { staged?: Blob; proof?: number };
type Snapshot = { id: string; blob: Blob };
type Report = Omit<PaintedPaper, "frame" | "crop" | "placement"> & Partial<Pick<PaintedPaper, "crop" | "placement">> & {
  missing?: boolean;
  failed?: boolean;
  snapshot?: Snapshot;
  pending?: boolean;
};
export type PaperReport = Report & { width: number; height: number; proof?: number };

// One decoder per viewport. While painting, coalesce gestures and resizes to the most recent request.
function paperRenderer() {
  let worker = createWorker();
  const cache: PictureCache = {};
  let current: PaintJob | undefined;
  type Submit = (result: PaintedPaper, missing: boolean, snapshot?: Snapshot) => void;
  let pending: { job: PaintJob; submit: Submit; fail: () => void } | undefined;
  let stored: Snapshot | undefined;
  let closed = false;
  async function run() {
    if (closed || current || !pending) return;
    const { job, submit, fail } = pending;
    pending = undefined;
    current = job;
    try {
      const { staged, ...request } = job;
      const id = job.style.pictureId;
      if (id && job.style.composition?.visible && job.style.composition.opacity > 0) {
        const blob = staged ?? (stored?.id === id ? stored.blob : await readLibrary(id).catch(() => undefined));
        if (closed || pending) return;
        if (blob) stored = { id, blob };
        request.blob = blob;
      }
      const active = worker;
      const result = active ? await new Promise<PaintedPaper>((resolve, reject) => {
        active.onmessage = ({ data }) => data ? resolve(data) : reject(new Error("image"));
        active.onerror = event => {
          event.preventDefault();
          active.terminate();
          worker = undefined;
          if (!closed) resolve(paint(request, cache));
        };
        active.postMessage(request);
      }) : await paint(request, cache);
      if (!closed && !pending) {
        const missing = Boolean(id && job.style.composition?.visible && job.style.composition.opacity && !request.blob);
        submit(result, missing, request.blob ? stored : undefined);
      }
    } catch {
      if (!closed && !pending) {
        if (job.style.pictureId && job.style.paper) {
          try {
            submit(await paint({ ...job, style: { ...job.style, pictureId: undefined } }, cache), true);
          } catch {
            fail();
          }
        } else fail();
      }
    } finally {
      current = undefined;
      if (pending) void run();
    }
  }
  return {
    schedule(job: PaintJob, submit: Submit, fail: () => void) {
      pending = { job, submit, fail };
      void run();
    },
    dispose() {
      closed = true;
      worker?.terminate();
      if (cache.photo && "close" in cache.photo) cache.photo.close();
    },
  };
}

type Sample = {
  style: ReadingStyle;
  staged?: Blob;
  action: PaperRequest["action"];
  onReport: (result: PaperReport | null) => void;
  proof: number;
  source?: HTMLElement;
};

type SurfaceProps = {
  scene?: ReadingScene;
  className: string;
  children: React.ReactNode;
  ambient?: (state: { showImage: boolean; pureBlack: boolean }) => React.ReactNode;
  sample?: Sample;
  containerRef?: React.RefObject<HTMLDivElement | null>;
};

export function ReadingSurface({ scene, className, children, ambient, sample, containerRef }: SurfaceProps) {
  const { library, tone, pureBlack, full, blackTheme } = useReading();
  const { t } = useTranslation("reading");
  const local = React.useRef<HTMLDivElement>(null);
  const host = containerRef ?? local;
  const canvas = React.useRef<HTMLCanvasElement>(null);
  const renderer = React.useRef<ReturnType<typeof paperRenderer> | null>(null);
  const choice = scene && library ? chosenStyle(resolveBinding(library, library.scenes[scene]), tone) : null;
  const preview = full?.source === host.current ? full : null;
  const active = preview ? preview.style : choice ? library!.styles[choice] ?? presets[choice] : undefined;
  const style = sample?.style ?? active ?? (scene && library ? blackTheme : undefined);
  const staged = sample?.staged ?? preview?.picture;
  const action = sample?.action ?? "display";
  const onReport = sample?.onReport;
  const [size, setSize] = React.useState({ width: 0, height: 0, ratio: 1 });
  const [painted, setPainted] = React.useState<{ job: PaintJob; result: Report }>();
  const base = React.useMemo(() => style ? drawPaper({ ...style, paper: false }, pureBlack) : undefined, [style, pureBlack]);
  const showImage = Boolean(style?.pictureId && style.composition?.visible && style.composition.opacity > 0);
  const needsPaint = !pureBlack && Boolean(showImage || (style?.paper && style.strength > 0));
  const source = showImage && !pureBlack ? sample?.source : undefined;

  React.useLayoutEffect(() => {
    if (!needsPaint) return;
    const element = source ?? host.current!;
    let viewportHeight = window.innerHeight;
    let previousWidth = 0;
    const measure = () => {
      const { clientWidth: w, clientHeight: h } = element;
      if (!w || !h) {
        setSize({ width: 0, height: 0, ratio: 1 });
        return;
      }
      if (previousWidth === w && viewportHeight - window.innerHeight > 80 &&
          window.matchMedia("(pointer: coarse)").matches && document.activeElement?.matches("input,textarea,[contenteditable]")) return;
      viewportHeight = window.innerHeight;
      previousWidth = w;
      const ratio = Math.min(devicePixelRatio || 1, 2, 2048 / Math.max(w, h), Math.sqrt(2_560_000 / w / h));
      const width = Math.max(1, Math.round(w * ratio)), height = Math.max(1, Math.round(h * ratio));
      setSize(old => old.width === width && old.height === height && old.ratio === ratio ? old : { width, height, ratio });
    };
    const observer = new ResizeObserver(measure);
    observer.observe(element);
    measure();
    return () => observer.disconnect();
  }, [host, needsPaint, source, sample?.proof]);

  const job = React.useMemo<PaintJob | null>(() =>
    style && needsPaint && size.width ? { ...size, style, staged, action, proof: sample?.proof } : null,
    [size, style, needsPaint, staged, action, sample?.proof]);

  React.useLayoutEffect(() => {
    if (!job) {
      renderer.current?.dispose();
      renderer.current = null;
      setPainted(undefined);
      return;
    }
    const worker = renderer.current ??= paperRenderer();
    let disposed = false;
    const frame = requestAnimationFrame(() => worker.schedule(job, ({ frame, ...result }, missing, snapshot) => {
      if (disposed) return;
      const element = canvas.current!;
      if (frame) {
        element.width = job.width;
        element.height = job.height;
        element.getContext("2d")!.putImageData(frame, 0, 0);
      } else {
        element.width = 0;
      }
      if (missing && !onReport) toast.warning(t("missing"), { id: "reading-missing-" + job.style.pictureId });
      setPainted({ job, result: { ...result, missing, snapshot } });
    }, () => {
      if (disposed) return;
      if (!onReport) toast.warning(t("missing"), { id: "reading-failed-" + job.style.pictureId });
      canvas.current!.width = 0;
      setPainted({ job, result: { ...base!, failed: true } });
    }));
    return () => {
      disposed = true;
      cancelAnimationFrame(frame);
    };
  }, [job, base, onReport, t]);

  React.useEffect(() => () => {
    renderer.current?.dispose();
    renderer.current = null;
  }, []);

  React.useLayoutEffect(() => {
    if (!onReport) return;
    if (needsPaint) onReport(painted?.job === job ? { ...size, ...painted.result, proof: painted.job.proof } : null);
    else onReport(base ? { ...size, ...base } : null);
  }, [onReport, job, painted, base, size, needsPaint]);

  const highlightQuotes = useSettingsStore(state => {
    const display = state.settings?.displaySetting;
    if (scene === "chat") return display?.enableQuoteHighlight === true;
    const type = display?.workspaceEditorTypography as { quoteHighlight?: boolean } | undefined;
    return type?.quoteHighlight === true;
  });
  const quotes = Boolean(style && scene && highlightQuotes);
  React.useEffect(() => {
    if (quotes && typeof Highlight !== "undefined" && CSS.highlights) return markQuotes(host.current!);
  }, [host, quotes]);

  const showPaint = Boolean(needsPaint && painted && painted.job.style.pictureId === style?.pictureId &&
    painted.job.action === action && (showImage || !painted.result.visible));
  const result = showPaint ? painted!.result : base;
  const variables = result && Object.fromEntries(Object.entries(result.colors).map(([key, value]) => ["--rw-" + key, value]));
  if (variables && source && size.height) variables["--rw-shape"] = String(size.width / size.height);
  return (
    <div
      ref={host}
      className={cn(className, result && "rw-paper", ambient && "relative overflow-hidden isolate")}
      data-reading-scene={scene}
      data-reading-shaped={source ? true : undefined}
      data-reading-light-ink={result?.lightText}
      style={variables as React.CSSProperties}
    >
      {ambient?.({ showImage, pureBlack })}
      {children}
      {needsPaint && <canvas ref={canvas} aria-hidden hidden={!showPaint} className="rw-backdrop"
        style={sample ? undefined : { minHeight: size.height / size.ratio }} />}
    </div>
  );
}

// Paint ranges outside the React/CodeMirror document so changing colors never edits or reparses it.
function markQuotes(host: HTMLElement) {
  const highlight = CSS.highlights.get("rw-quotes") ?? new Highlight();
  CSS.highlights.set("rw-quotes", highlight);
  const marks = new Map<Text, Range[]>();
  const update = (node: Node, remove = false) => {
    if (node instanceof Text) {
      marks.get(node)?.forEach(range => highlight.delete(range));
      marks.delete(node);
      const parent = node.parentElement;
      if (remove || !parent?.closest(".cm-content, .rw-body, [data-message-bubble] > [data-part=text]") ||
          parent.closest("a, code, pre, .katex, .md-code, .md-fence, .md-link, .md-url")) return;
      const ranges: Range[] = [];
      for (const match of node.data.matchAll(/“[^”]*”|「[^」]*」|『[^』]*』|"[^"]*"/g)) {
        const range = new Range();
        range.setStart(node, match.index);
        range.setEnd(node, match.index + match[0].length);
        highlight.add(range);
        ranges.push(range);
      }
      if (ranges.length) marks.set(node, ranges);
    } else {
      node.childNodes.forEach(child => update(child, remove));
    }
  };
  update(host);
  const observer = new MutationObserver(changes => {
    for (const change of changes) {
      if (change.type === "characterData") update(change.target);
      change.removedNodes.forEach(node => update(node, true));
      change.addedNodes.forEach(node => update(node));
    }
  });
  observer.observe(host, { subtree: true, childList: true, characterData: true });
  return () => {
    observer.disconnect();
    marks.forEach(ranges => ranges.forEach(range => highlight.delete(range)));
    if (!highlight.size) CSS.highlights.delete("rw-quotes");
  };
}
