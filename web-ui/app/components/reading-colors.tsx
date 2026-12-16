import * as React from "react";
import { useTranslation } from "react-i18next";
import { ChevronDown, RotateCcw } from "lucide-react";
import { clamp, hex, palette, rgb } from "~/lib/reading-paper";
import type { ReadingStyle } from "~/lib/reading-style";
import { Button } from "./ui/button";

type Hsv = [number, number, number];
type Role = keyof ReturnType<typeof palette>;

function toHsv(color: string, prior = 0): Hsv {
  const [r, g, b] = rgb(color).map(n => n / 255);
  const v = Math.max(r, g, b), delta = v - Math.min(r, g, b);
  const h = delta ? ((v === r ? (g - b) / delta : v === g ? (b - r) / delta + 2 : (r - g) / delta + 4) * 60 + 360) % 360 : prior;
  return [h, v && delta / v, v];
}

function toHex([h, s, v]: Hsv) {
  const channel = (n: number) => {
    const k = (n + h / 60) % 6;
    return 255 * v * (1 - s * clamp(Math.min(k, 4 - k)));
  };
  return hex([channel(5), channel(3), channel(1)]);
}

function toHsl([h, s, v]: Hsv) {
  const l = v * (1 - s / 2);
  const saturation = l === 0 || l === 1 ? 0 : (v - l) / Math.min(l, 1 - l);
  return `hsl(${+h.toFixed(2)} ${+(saturation * 100).toFixed(2)}% ${+(l * 100).toFixed(2)}%)`;
}

function parseColor(text: string, hue: number): Hsv | null {
  const value = text.trim();
  if (/^#[a-f0-9]{6}$/i.test(value)) return toHsv(value, hue);
  const match = /^hsl\(\s*(\d+(?:\.\d+)?)\s*(?:,|\s)\s*(\d+(?:\.\d+)?)%\s*(?:,|\s)\s*(\d+(?:\.\d+)?)%\s*\)$/i.exec(value);
  if (!match) return null;
  const h = +match[1], s = +match[2] / 100, l = +match[3] / 100;
  if (h > 360 || s > 1 || l > 1) return null;
  const v = l + s * Math.min(l, 1 - l);
  return [h, v && 2 * (1 - l / v), v];
}

type Props = {
  style: ReadingStyle;
  origin: ReadingStyle;
  recent: string[];
  remember: (color: string) => void;
  change: (patch: Partial<ReadingStyle>) => void;
  setInvalid: (invalid: boolean) => void;
  carry: () => void;
};

export function ReadingColors({ style, origin, change, setInvalid, recent, remember, carry }: Props) {
  const { t } = useTranslation("reading");
  const [more, setMore] = React.useState(false);
  const [role, setRole] = React.useState<Role>("bg");
  const [input, setInput] = React.useState<string>();
  const [format, setFormat] = React.useState<"hex" | "hsl">("hex");
  const colors = palette(style);
  const color = colors[role];
  const [hsv, setHsv] = React.useState(() => toHsv(color));
  const [h, s, v] = hsv;
  const invalid = input !== undefined && !parseColor(input, h);
  React.useLayoutEffect(() => {
    if (toHex(hsv) !== color) {
      setHsv(toHsv(color, h));
      setInput(undefined);
      setInvalid(false);
    }
  }, [color, h, hsv, setInvalid]);
  React.useEffect(() => () => setInvalid(false), [setInvalid]);

  function update(next: Hsv, typed?: string) {
    setInput(typed);
    setInvalid(false);
    setHsv(next);
    change({ [role]: toHex(next) });
  }
  function choose(key: Role) {
    setRole(key);
    setHsv(toHsv(colors[key], h));
    setInput(undefined);
    setInvalid(false);
  }
  function field(event: React.PointerEvent<HTMLDivElement>) {
    const rect = event.currentTarget.getBoundingClientRect();
    update([h, clamp((event.clientX - rect.left) / rect.width), 1 - clamp((event.clientY - rect.top) / rect.height)]);
  }
  const swatch = (key: Role) => (
    <button type="button" key={key} aria-pressed={key === role} onClick={() => choose(key)} className="rw-color">
      <i style={{ background: colors[key] }} />
      <span>{t(key)}</span>
      <code>{style[key] ?? t("automatic")}</code>
    </button>
  );
  return <>
    <div className="rw-color-grid">{swatch("bg")}{swatch("ink")}</div>
    <button type="button" className="rw-more" aria-expanded={more} onClick={() => {
      if (more && role !== "bg" && role !== "ink") choose("ink");
      setMore(!more);
    }}>{t("moreColors")} <ChevronDown className={more ? "rotate-180" : ""} size={14} /></button>
    {more && <div className="rw-color-grid">{(["quote", "link", "select", "caret"] as const).map(swatch)}</div>}
    <div className="rw-field" style={{ backgroundColor: `hsl(${h} 100% 50%)` }}
      role="slider" tabIndex={0} aria-label={t("sv")} aria-valuenow={Math.round(s * 100)}
      aria-valuetext={t("svValue", { s: Math.round(s * 100), v: Math.round(v * 100) })}
      onPointerDown={event => { event.currentTarget.setPointerCapture(event.pointerId); field(event); }}
      onPointerMove={event => { if (event.currentTarget.hasPointerCapture(event.pointerId)) field(event); }}
      onPointerUp={() => remember(color)}
      onKeyUp={event => { if (event.key.startsWith("Arrow")) remember(color); }}
      onKeyDown={event => {
        const step = event.shiftKey ? 0.1 : 0.01;
        switch (event.key) {
          case "ArrowRight": update([h, clamp(s + step), v]); break;
          case "ArrowLeft": update([h, clamp(s - step), v]); break;
          case "ArrowUp": update([h, s, clamp(v + step)]); break;
          case "ArrowDown": update([h, s, clamp(v - step)]); break;
          default: return;
        }
        event.preventDefault();
      }}>
      <i style={{ left: s * 100 + "%", top: (1 - v) * 100 + "%" }} />
    </div>
    <input className="rw-hue" aria-label={t("hue")} type="range" min={0} max={360} value={h}
      onChange={e => update([+e.target.value, s, v])} onPointerUp={() => remember(color)} onKeyUp={() => remember(color)} />
    <div className="rw-row">
      <select className="rw-select" aria-label={t("format")} value={format} onChange={e => {
        setInput(undefined);
        setInvalid(false);
        setFormat(e.target.value as "hex" | "hsl");
      }}><option value="hex">HEX</option><option value="hsl">HSL</option></select>
      <input type="text" spellCheck={false} className="rw-input min-w-0 flex-1 font-mono" aria-label={t("colorValue", { role: t(role) })}
        value={input ?? (format === "hex" ? color : toHsl(hsv))} aria-invalid={Boolean(invalid)}
        onChange={event => {
          const text = event.target.value;
          const parsed = parseColor(text, h);
          if (parsed) update(parsed, text);
          else { setInput(text); setInvalid(true); }
        }}
        onKeyDown={event => { if (event.key === "Enter") event.currentTarget.blur(); }}
        onBlur={() => { if (!invalid) { remember(color); setInput(undefined); } }} />
      <Button type="button" variant="ghost" size="icon-sm" aria-label={t("resetColor")} title={t("resetColor")} onClick={() => {
        setInput(undefined);
        setInvalid(false);
        change({ [role]: role === "bg" || role === "ink" ? origin[role] : null });
      }}><RotateCcw /></Button>
    </div>
    {invalid && <p role="alert" className="text-destructive">{t("badColor")}</p>}
    {recent.length > 0 && <div className="rw-row flex-wrap">
      <span>{t("recent")}</span>
      {recent.map(item => <button type="button" key={item} className="rw-recent" style={{ background: item }}
        aria-label={item} onClick={() => update(toHsv(item, h))} />)}
    </div>}
    <Button type="button" variant="outline" size="sm" onClick={() => { choose("ink"); carry(); }}>{t("carry")}</Button>
  </>;
}
