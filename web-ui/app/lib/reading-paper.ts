import type { ReadingStyle } from "./reading-style";

type Rgb = [number, number, number];

export function rgb(hex: string): Rgb {
  const value = parseInt(hex.slice(1), 16);
  return [value >> 16, value >> 8 & 255, value & 255];
}

export function hex(color: number[]) {
  return "#" + color.map(n => Math.round(n).toString(16).padStart(2, "0")).join("").toUpperCase();
}

export function clamp(n: number, min = 0, max = 1) {
  return Math.max(min, Math.min(max, n));
}

function mix(a: Rgb, b: Rgb, t: number): Rgb {
  return a.map((n, i) => Math.round(n + (b[i] - n) * t)) as Rgb;
}

const light = Float64Array.from({ length: 256 }, (_, i) => {
  const n = i / 255;
  return n <= 0.04045 ? n / 12.92 : ((n + 0.055) / 1.055) ** 2.4;
});

function luminance([r, g, b]: Rgb) {
  return light[r] * 0.2126 + light[g] * 0.7152 + light[b] * 0.0722;
}

function contrast(a: number, b: number) {
  return (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05);
}

const white: Rgb = [255, 255, 255];
const black: Rgb = [0, 0, 0];

function readable(color: Rgb, base: number, goal: number, lighter?: boolean) {
  const passes = (rgb: Rgb) => {
    const value = luminance(rgb);
    return (lighter === undefined || (value >= base) === lighter) && contrast(value, base) >= goal;
  };
  if (passes(color)) return color;
  const target = (lighter ?? (contrast(1, base) > contrast(0, base))) ? white : black;
  let low = 0, high = 1;
  for (let i = 0; i < 12; i++) {
    const t = (low + high) / 2;
    if (passes(mix(color, target, t))) high = t;
    else low = t;
  }
  return mix(color, target, high);
}

export function palette(style: ReadingStyle) {
  const dark = luminance(rgb(style.bg)) < luminance(rgb(style.ink));
  return {
    bg: style.bg, ink: style.ink,
    quote: style.quote ?? (dark ? "#D2B995" : "#765535"),
    link: style.link ?? (dark ? "#9DBEB9" : "#325E57"),
    select: style.select ?? (dark ? "#435A55" : "#B4CBC1"),
    caret: style.caret ?? (dark ? "#BDDFCD" : "#266157"),
  };
}

function paperTile(kind: ReadingStyle["grain"]) {
  const cotton = kind === "cotton";
  const tile = new Float32Array(320 * 320);
  let seed = cotton ? 918 : 57;
  const random = () => {
    seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
    return seed / 4294967296;
  };
  const add = (x: number, y: number, v: number) => {
    tile[(y + 320) % 320 * 320 + (x + 320) % 320] += v;
  };
  for (let i = 0; i < tile.length; i++) tile[i] = (random() + random() + random() - 1.5) * (cotton ? 0.48 : 0.62);
  for (let i = 0; i < (cotton ? 2450 : 4600); i++) {
    const x = Math.floor(random() * 320), y = Math.floor(random() * 320), direction = (random() - 0.5) * Math.PI;
    const weight = (cotton ? 0.39 : 0.23) * (random() > 0.51 ? 1 : -1);
    const length = Math.floor(2 + random() ** 2 * (cotton ? 33 : 8));
    for (let j = 0; j < length; j++) {
      const dx = Math.round(x + Math.cos(direction) * j);
      const dy = Math.round(y + Math.sin(direction) * j + Math.sin(j * 0.23) * 0.6);
      const value = weight * (0.55 + 0.45 * Math.sin(Math.PI * j / length));
      add(dx, dy, value);
      if (cotton) {
        add(dx, dy + 1, value * 0.46);
        add(dx, dy - 1, -value * 0.34);
      }
    }
  }
  const mean = tile.reduce((sum, n) => sum + n, 0) / tile.length;
  return tile.map(v => clamp(v - mean, -1, 1));
}

const tiles: Partial<Record<ReadingStyle["grain"], Float32Array>> = {};

export function grainTile(kind: ReadingStyle["grain"]) {
  return tiles[kind] ??= paperTile(kind);
}

export function drawPaper(style: ReadingStyle, pureBlack: boolean, width = 1, height = 1, ratio = 1, photo?: ImageData) {
  const base = pureBlack ? black : rgb(style.bg);
  const baseY = luminance(base);
  const requested = mix(rgb(style.bg), rgb(style.ink), style.level / 100);
  const protect = pureBlack || style.guard;
  const ink = protect && contrast(luminance(requested), baseY) < 4.5
    ? readable(requested, baseY, pureBlack ? 7 : 4.55) : requested;
  const inkY = luminance(ink);
  const lightText = inkY > baseY;
  let opacity = photo ? style.composition!.opacity / 100 : 0;
  let strength = pureBlack || !style.paper ? 0 : style.strength / 100;
  const pixels = photo?.data;
  const adjustment = (style.composition?.lightness ?? 0) / 100;
  const multiplier = 1 - Math.abs(adjustment), offset = 255 * Math.max(adjustment, 0);
  const grain = strength ? grainTile(style.grain) : null;
  const result = pixels || grain ? new ImageData(width, height) : null;
  let minY = baseY, maxY = baseY, weakest = 0, score = contrast(inkY, baseY), visible = false;

  if (result) {
    const output = result.data;
    const columns = grain && Uint16Array.from({ length: width }, (_, x) => Math.floor(x / ratio * 1.5) % 320);
    const red = base[0], green = base[1], blue = base[2];
    function blend(i: number, opacity: number, shade: number) {
      const a = opacity ? opacity * pixels![i + 3] / 255 : 0;
      const r = red + shade + (a ? (pixels![i] * multiplier + offset - red) * a : 0);
      const g = green + shade + (a ? (pixels![i + 1] * multiplier + offset - green) * a : 0);
      const b = blue + shade + (a ? (pixels![i + 2] * multiplier + offset - blue) * a : 0);
      return clamp(Math.round(r), 0, 255) << 16 | clamp(Math.round(g), 0, 255) << 8 | clamp(Math.round(b), 0, 255);
    }
    function yOf(color: number) {
      return light[color >> 16] * 0.2126 + light[color >> 8 & 255] * 0.7152 + light[color & 255] * 0.0722;
    }
    function ratioAt(y: number) {
      return lightText ? (inkY + 0.05) / (y + 0.05) : (y + 0.05) / (inkY + 0.05);
    }

    // Tighten the limit at each failing pixel, then verify and display the exact quantized
    // frame. A single bright spot near the bottom needn't trigger a dozen full redraws.
    let changed: boolean;
    do {
      changed = false;
      visible = false;
      minY = 1;
      maxY = 0;
      score = 22;
      for (let y = 0, i = 0; y < height; y++) {
        const row = Math.floor(y / ratio * 1.5) % 320 * 320;
        for (let x = 0; x < width; x++, i += 4) {
          const grainAt = grain ? grain[row + columns![x]] * 10 : 0;
          const shade = strength * grainAt;
          const merged = blend(i, opacity, shade);
          const value = yOf(merged);
          const local = protect ? ratioAt(value) : contrast(value, inkY);
          if (protect && local < 4.5) {
            const fadePaper = ratioAt(yOf(blend(i, 0, shade))) < 4.5;
            let low = 0, high = fadePaper ? strength : opacity;
            for (let n = 0; n < 12; n++) {
              const mid = (low + high) / 2;
              const sample = fadePaper ? blend(i, 0, mid * grainAt) : blend(i, mid, shade);
              if (ratioAt(yOf(sample)) >= 4.5) low = mid;
              else high = mid;
            }
            if (fadePaper) strength = low;
            opacity = fadePaper ? 0 : low;
            changed = true;
          }
          if (changed) continue;
          if (!visible && opacity && multiplier && merged !== blend(i, 0, shade)) {
            const a = opacity * pixels![i + 3] / 255;
            visible = a * Math.max(
              Math.abs(pixels![i] * multiplier + offset - red),
              Math.abs(pixels![i + 1] * multiplier + offset - green),
              Math.abs(pixels![i + 2] * multiplier + offset - blue),
            ) > 0.5;
          }
          output[i] = merged >> 16;
          output[i + 1] = merged >> 8 & 255;
          output[i + 2] = merged & 255;
          output[i + 3] = 255;
          minY = Math.min(minY, value);
          maxY = Math.max(maxY, value);
          if (local < score) {
            score = local;
            weakest = i / 4;
          }
        }
      }
    } while (changed);
  }

  // Opaque card and alternate row fills stay on the readable side of the same contrast limit.
  const towardsInk = (amount: number) => {
    let color = mix(base, ink, amount);
    while (protect && amount > 0 && contrast(inkY, luminance(color)) < 4.5) {
      amount = Math.max(0, amount - 0.01);
      color = mix(base, ink, amount);
    }
    return color;
  };
  const card = towardsInk(0.1), row = towardsInk(0.05);
  const boundary = lightText ? Math.max(maxY, baseY, luminance(card), luminance(row))
    : Math.min(minY, baseY, luminance(card), luminance(row));
  const colors = palette({ ...style, bg: hex(base), ink: hex(ink) });
  if (protect) {
    for (const role of ["quote", "link", "caret", "select"] as const) {
      const target = role === "caret" || role === "select" ? 3 : 4.5;
      colors[role] = hex(readable(rgb(colors[role]), boundary, target, lightText));
    }
  }
  return {
    colors: {
      ...colors, card: hex(card), row: hex(row),
      selected: hex(readable(ink, luminance(rgb(colors.select)), 4.5)),
    },
    opacity: opacity * 100, strength: strength * 100, changedInk: hex(requested) !== colors.ink,
    score, uniform: maxY === minY, visible, lightText,
    x: (weakest % width + 0.5) / width, y: (Math.floor(weakest / width) + 0.5) / height,
    frame: opacity || strength ? result : null,
  };
}
