import * as React from "react";
import { useTranslation } from "react-i18next";
import { Eye, Scan, Type } from "lucide-react";
import { clamp, grainTile } from "~/lib/reading-paper";
import type { Composition, ReadingStyle } from "~/lib/reading-style";
import { ReadingSurface, type PaperReport } from "./reading-surface";
import { useReading } from "./reading-controller";
import { Button } from "./ui/button";

export function GrainSample({ kind }: { kind: ReadingStyle["grain"] }) {
  const ref = React.useRef<HTMLCanvasElement>(null);
  React.useLayoutEffect(() => {
    const c = ref.current!.getContext("2d")!;
    const sample = c.createImageData(96, 28), tile = grainTile(kind);
    for (let i = 0; i < 96 * 28; i++) {
      const v = tile[Math.floor(i / 96 / 1.5) * 320 + Math.floor(i % 96 / 1.5)] * (kind === "cotton" ? 53 : 42);
      sample.data.set([215 + v, 203 + v, 178 + v, 255], i * 4);
    }
    c.putImageData(sample, 0, 0);
  }, [kind]);
  return <canvas aria-hidden ref={ref} width="96" height="28" />;
}

function FrameGestures({ frame, report, change }: {
  frame: Composition;
  report: PaperReport | null;
  change: (next: Partial<Composition>) => void;
}) {
  const { t } = useTranslation("reading");
  const points = React.useRef(new Map<number, { x: number; y: number }>());
  const bounds = React.useRef<{ width: number; height: number } | undefined>(undefined);
  const remove = (event: React.PointerEvent<HTMLDivElement>) => points.current.delete(event.pointerId);

  function gesture() {
    const [a, b = a] = points.current.values();
    return { x: (a.x + b.x) / 2, y: (a.y + b.y) / 2, d: Math.hypot(a.x - b.x, a.y - b.y) };
  }
  function down(event: React.PointerEvent<HTMLDivElement>) {
    const rect = event.currentTarget.getBoundingClientRect();
    if (!points.current.size) {
      if (!report?.placement) return;
      bounds.current = {
        width: report.placement.width / report.width * rect.width / frame.scale,
        height: report.placement.height / report.height * rect.height / frame.scale,
      };
    }
    event.currentTarget.setPointerCapture(event.pointerId);
    points.current.set(event.pointerId, { x: event.clientX - rect.x, y: event.clientY - rect.y });
  }
  function move(event: React.PointerEvent<HTMLDivElement>) {
    if (!points.current.has(event.pointerId)) return;
    const rect = event.currentTarget.getBoundingClientRect();
    const before = gesture();
    points.current.set(event.pointerId, { x: event.clientX - rect.x, y: event.clientY - rect.y });
    const after = gesture();
    const scale = clamp(frame.scale * (before.d ? after.d / before.d : 1),
      frame.fit === "cover" ? 1 : 0.4, frame.fit === "contain" ? 1 : 3);
    const focus = (key: "x" | "y", size: number, basis: number) => {
      const length = basis * frame.scale;
      const offset = size / 2 - length * frame[key];
      const origin = frame.fit === "tile" ? offset : frame.fit === "contain"
        ? (size - length) * (1 - frame[key]) : clamp(offset, size - length, 0);
      const next = after[key] - (before[key] - origin) * scale / frame.scale;
      if (frame.fit === "contain") {
        const slack = size - basis * scale;
        return slack > 0.01 ? clamp(1 - next / slack) : frame[key];
      }
      const value = (size / 2 - next) / (basis * scale);
      return frame.fit === "tile" ? (value % 1 + 1) % 1 : clamp(value);
    };
    change({
      scale,
      x: focus("x", rect.width, bounds.current!.width),
      y: focus("y", rect.height, bounds.current!.height),
    });
  }
  return (
    <div className="rw-gestures" onPointerDown={down} onPointerMove={move} onPointerUp={remove}
      onPointerCancel={remove} onLostPointerCapture={remove}>
      <span>{t("gestures")}</span>
    </div>
  );
}

export function visibleExcerpt(source: HTMLElement) {
  const box = source.getBoundingClientRect();
  let sample = "";
  const candidates = source.querySelectorAll<HTMLElement>(
    ".cm-line, [data-message-bubble] > [data-part=text] p, .rw-body p, .rw-body li, p.rw-body",
  );
  for (const el of candidates) {
    const rect = el.getBoundingClientRect();
    if (rect.bottom <= box.top || rect.width === 0) continue;
    if (rect.top >= box.bottom || sample.length >= 900) break;
    sample += (el.textContent ?? "").slice(0, 900 - sample.length) + "\n";
  }
  const font = source.querySelector<HTMLElement>(".cm-content, .rw-body, [data-part=text] .markdown");
  const css = font && getComputedStyle(font);
  return {
    sample: sample.trim(),
    font: css ? {
      fontFamily: css.fontFamily, fontSize: css.fontSize, lineHeight: css.lineHeight, letterSpacing: css.letterSpacing,
    } : {},
  };
}

type Props = {
  style: ReadingStyle;
  original: boolean;
  staged?: Blob;
  excerpt?: ReturnType<typeof visibleExcerpt>;
  source?: HTMLElement;
  compose: boolean;
  share: boolean;
  proof: number;
  expanded: boolean;
  toggle: () => void;
  report: PaperReport | null;
  onReport: (result: PaperReport | null) => void;
  changeFrame: (next: Partial<Composition>) => void;
};

export function ReadingPreview({ style, original, staged, excerpt, source, compose, share, proof,
  expanded, toggle, report, onReport, changeFrame }: Props) {
  const { t } = useTranslation("reading");
  const { pureBlack } = useReading();
  const [spot, setSpot] = React.useState(false);
  const action = compose ? "compose" : share ? "share" : "display";
  const notes: string[] = [];
  const frame = style.composition;
  if (pureBlack) notes.push(t("suspended"));
  if (report?.missing || report?.failed) notes.push(t("missing"));
  else if (report && !pureBlack && !compose) {
    if (frame?.visible && style.pictureId && report.opacity < frame.opacity) {
      notes.push(t("effectiveOpacity", { n: Math.floor(report.opacity * 10) / 10 }));
    }
    if (style.paper && report.strength < style.strength) {
      notes.push(t("effectiveGrain", { n: Math.floor(report.strength * 10) / 10 }));
    }
  }
  if (report?.changedInk) notes.push(t("effectiveInk", { color: report.colors.ink }));
  if (!original && !style.guard && !pureBlack && report && report.score < 4.5) notes.push(t("lowContrast"));
  return (
    <section className="rw-preview" aria-label={t("sample")}>
      <div className="rw-stage">
        <ReadingSurface className="rw-sample" sample={{ style, staged, action, onReport, proof, source }}>
          <div className="rw-body rw-sample-text" style={excerpt?.font} hidden={compose} contentEditable="plaintext-only"
            role="textbox" aria-label={t("tryText")} aria-multiline suppressContentEditableWarning>
            {excerpt?.sample || <>
              {t("sample1")}<span className="rw-quote">{t("sampleQuote")}</span>{t("sample2")}{"\n\n"}
              {t("sample3")}<span className="rw-link">{t("sampleLink")}</span>{t("sample4")}{"\n\n"}
              {t("sample5")}
            </>}
          </div>
          {compose && frame && <FrameGestures frame={frame} report={report} change={changeFrame} />}
          {spot && !compose && report && !report.uniform && (
            <i className="rw-spot" aria-hidden style={{ left: report.x * 100 + "%", top: report.y * 100 + "%" }} />
          )}
        </ReadingSurface>
      </div>
      <div className="rw-status" aria-busy={!report || !!report.pending}>
        <div className="rw-row flex-wrap">
          {compose ? <span>{t("compose")}</span> : <>
            <span className="tabular-nums">{original && !pureBlack ? t("original") :
              report ? t("contrast", { n: (Math.floor(report.score * 100) / 100).toFixed(2) }) : t("measuring")}</span>
            {report && !original && (report.uniform ? <span>{t("uniform")}</span> :
              <button type="button" className="rw-more" aria-pressed={spot} onClick={() => setSpot(!spot)}>
                <Scan size={13} />{t(spot ? "unmark" : "weakest")}
              </button>)}
          </>}
          {!compose && <Button type="button" className="ml-auto" size="xs" variant="ghost" onClick={toggle}>
            {expanded ? <Type /> : <Eye />}{t(expanded ? "resume" : "full")}
          </Button>}
        </div>
        {notes.length > 0 && <p>{notes.join(" · ")}</p>}
      </div>
    </section>
  );
}
