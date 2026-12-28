import i18n from "i18next";
import { type KeyboardEvent, useId, useRef } from "react";
import { useTranslation } from "react-i18next";

type ForgeMethodId =
  | "extract"
  | "blend"
  | "condense"
  | "generalize"
  | "heart"
  | "branch"
  | "feedback"
  | "compare"
  | "temper";

interface ForgeMethodMeta {
  id: ForgeMethodId;
  zhName: string;
  enName: string;
  zhShort: string;
  enShort: string;
  zhSummary: string;
  enSummary: string;
}

export interface DistillForgeGridProps {
  selected: string;
  onSelect: (method: string) => void;
  wide?: boolean;
  runningMethods?: ReadonlySet<string> | readonly string[];
  attentionMethods?: ReadonlySet<string> | readonly string[];
}

export interface DistillForgeMethodRowProps {
  method: string;
  onExpand: () => void;
  running?: boolean;
  attention?: boolean;
}

const FORGE_METHODS: readonly ForgeMethodMeta[] = [
  {
    id: "extract",
    zhName: "提炼",
    enName: "Extract",
    zhShort: "读书取写法",
    enShort: "From prose",
    zhSummary: "从小说里提炼一份文风",
    enSummary: "Extract a writing style from prose",
  },
  {
    id: "blend",
    zhName: "合炼",
    enName: "Blend",
    zhShort: "融入新写法",
    enShort: "Mix styles",
    zhSummary: "把别的写法融进一份文风",
    enSummary: "Blend other craft into a style",
  },
  {
    id: "condense",
    zhName: "精炼",
    enName: "Condense",
    zhShort: "删繁去重",
    enShort: "Cut bloat",
    zhSummary: "删掉重复的话，留住意思",
    enSummary: "Cut repetition while keeping meaning",
  },
  {
    id: "generalize",
    zhName: "化炼",
    enName: "Generalize",
    zhShort: "去掉背景",
    enShort: "Drop setting",
    zhSummary: "去掉时代和题材，只留笔法",
    enSummary: "Strip era and genre, keep the craft",
  },
  {
    id: "heart",
    zhName: "心炼",
    enName: "Imagine",
    zhShort: "凭感觉写",
    enShort: "From feeling",
    zhSummary: "从一句感觉写出文风",
    enSummary: "Write a style from a single feeling",
  },
  {
    id: "branch",
    zhName: "衍炼",
    enName: "Branch",
    zhShort: "生出分支",
    enShort: "Spin off",
    zhSummary: "原稿不动，往新方向长一份",
    enSummary: "Keep the original, grow a new direction",
  },
  {
    id: "feedback",
    zhName: "逆炼",
    enName: "Feedback",
    zhShort: "按意见改",
    enShort: "By notes",
    zhSummary: "在正文上批注，让文风照着改",
    enSummary: "Annotate prose to revise the style",
  },
  {
    id: "compare",
    zhName: "对炼",
    enName: "Compare",
    zhShort: "两份对比",
    enShort: "Side by side",
    zhSummary: "比一比几份文风差在哪",
    enSummary: "See how multiple styles differ",
  },
  {
    id: "temper",
    zhName: "淬炼",
    enName: "Temper",
    zhShort: "出题考它",
    enShort: "Prompt test",
    zhSummary: "多写几题，看文风哪里不灵",
    enSummary: "Test across prompts to spot weak areas",
  },
];

const FORGE_METHOD_BY_ID: Readonly<Record<string, ForgeMethodMeta>> = Object.fromEntries(
  FORGE_METHODS.map((item) => [item.id, item]),
);

const BOOK_FONT_STACK =
  '"Noto Serif CJK SC", "Source Han Serif SC", "Songti SC", "STSong", "SimSun", var(--font-serif), serif';

const RIVET_POSITIONS: ReadonlyArray<{ top: string; left: string }> = [
  { top: "calc(33.333% + 1px)", left: "calc(33.333% + 1px)" },
  { top: "calc(33.333% + 1px)", left: "calc(66.667% - 1px)" },
  { top: "calc(66.667% - 1px)", left: "calc(33.333% + 1px)" },
  { top: "calc(66.667% - 1px)", left: "calc(66.667% - 1px)" },
];

const FORGE_GRID_CSS = `
.rk-forge-scope {
  --fg-radius: var(--rk-edge, 8px);
  --fg-panel: color-mix(in srgb, var(--muted) 97%, var(--primary));
  --fg-line: color-mix(in srgb, var(--border) 80%, transparent);
  --fg-stroke: color-mix(in srgb, var(--primary) 65%, var(--muted-foreground));
  --fg-body: color-mix(in srgb, var(--primary) 18%, var(--fg-panel));
  --fg-neutral: color-mix(in srgb, var(--muted-foreground) 14%, var(--fg-panel));
  --fg-fire: color-mix(in srgb, var(--chart-2, var(--primary)) 72%, var(--fg-panel));
  --fg-sel: color-mix(in srgb, var(--primary) 20%, var(--fg-panel));
  --fg-sel-stroke: color-mix(in srgb, var(--foreground) 20%, var(--primary));
  --fg-sel-body: color-mix(in srgb, var(--primary) 22%, var(--fg-sel));
  --fg-sel-neutral: color-mix(in srgb, var(--foreground) 12%, var(--fg-sel));
  --fg-sel-fire: color-mix(in srgb, var(--chart-2, var(--primary)) 80%, var(--fg-sel));
  --fg-valley-sky-b: color-mix(in srgb, var(--primary) 10%, var(--fg-panel));
  --fg-valley-far: color-mix(in srgb, var(--primary) 14%, var(--fg-panel));
  --fg-valley-mid: color-mix(in srgb, var(--primary) 22%, var(--fg-panel));
  --fg-valley-near: color-mix(in srgb, var(--primary) 32%, var(--fg-panel));
  --fg-valley-front: color-mix(in srgb, var(--primary) 44%, var(--fg-panel));
  --fg-valley-moon: color-mix(in srgb, var(--chart-2, var(--primary)) 45%, var(--fg-panel));
  --fg-valley-line: var(--border);
}
.dark .rk-forge-scope {
  --fg-panel: color-mix(in srgb, var(--card) 95%, var(--primary));
  --fg-body: color-mix(in srgb, var(--primary) 26%, var(--fg-panel));
  --fg-neutral: color-mix(in srgb, var(--muted-foreground) 20%, var(--fg-panel));
  --fg-sel: color-mix(in srgb, var(--primary) 24%, var(--fg-panel));
  --fg-sel-stroke: var(--primary);
}
.dark[data-amoled] .rk-forge-scope {
  --fg-panel: var(--background);
  --fg-line: var(--border);
}
.rk-forge-shell {
  border-radius: var(--fg-radius);
  overflow: hidden;
  background: var(--fg-panel);
  color: var(--foreground);
}
.dark[data-amoled] .rk-forge-shell,
.dark[data-amoled] .rk-forge-row {
  border: 1px solid var(--border);
}
[data-design="classic"]:not([data-amoled]) .rk-forge-shell,
[data-design="classic"]:not([data-amoled]) .rk-forge-row {
  background-image: var(--rk-linen), var(--rk-group);
  box-shadow: var(--rk-overhang);
}
.rk-forge-nav {
  position: relative;
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  row-gap: 0.5px;
  padding: 4px;
}
.rk-forge-dividers {
  pointer-events: none;
  position: absolute;
  inset: 0;
}
.rk-forge-div-v1,
.rk-forge-div-v2 {
  position: absolute;
  top: 10px;
  bottom: 10px;
  width: 0.65px;
  background: var(--fg-line);
}
.rk-forge-div-v1 { left: calc(33.333% + 1px); }
.rk-forge-div-v2 { left: calc(66.667% - 1px); }
.rk-forge-div-h1,
.rk-forge-div-h2 {
  position: absolute;
  left: 10px;
  right: 10px;
  height: 0.65px;
  background: var(--fg-line);
}
.rk-forge-div-h1 { top: calc(33.333% + 1px); }
.rk-forge-div-h2 { top: calc(66.667% - 1px); }
.rk-forge-rivet {
  display: none;
  pointer-events: none;
  position: absolute;
  z-index: 2;
  width: 5px;
  height: 5px;
  border-radius: 1.5px;
  transform: translate(-50%, -50%);
  background: var(--border);
  box-shadow: inset 0 0.75px 0 var(--rk-light), 0 0 0 0.5px var(--rk-rim);
}
[data-design="classic"]:not([data-amoled]) .rk-forge-rivet {
  display: block;
}
.rk-forge-cell {
  --fg-icon-stroke: var(--fg-stroke);
  --fg-icon-body: var(--fg-body);
  --fg-icon-neutral: var(--fg-neutral);
  --fg-icon-fire: var(--fg-fire);
  position: relative;
  z-index: 1;
  margin: 1px;
  min-width: 0;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--foreground);
  cursor: pointer;
  display: flex;
  align-items: center;
  transition: background-color 120ms ease;
}
.rk-forge-cell:hover:not([aria-pressed="true"]) {
  background: color-mix(in srgb, var(--foreground) 5%, transparent);
}
.rk-forge-cell:focus-visible,
.rk-forge-row:focus-visible {
  outline: 2px solid var(--primary);
  outline-offset: -2px;
}
.rk-forge-cell[aria-pressed="true"] {
  --fg-icon-stroke: var(--fg-sel-stroke);
  --fg-icon-body: var(--fg-sel-body);
  --fg-icon-neutral: var(--fg-sel-neutral);
  --fg-icon-fire: var(--fg-sel-fire);
  background: var(--fg-sel);
}
[data-design="classic"]:not([data-amoled]) .rk-forge-cell[aria-pressed="true"] {
  box-shadow: var(--rk-pressed);
}
.rk-forge-corner-tl,
.rk-forge-corner-br {
  pointer-events: none;
  position: absolute;
  width: 6px;
  height: 6px;
  border-color: var(--fg-sel-stroke);
}
.rk-forge-corner-tl {
  top: 5px;
  left: 5px;
  border-top: 1.5px solid var(--fg-sel-stroke);
  border-left: 1.5px solid var(--fg-sel-stroke);
  border-top-left-radius: 1.5px;
}
.rk-forge-corner-br {
  right: 5px;
  bottom: 5px;
  border-right: 1.5px solid var(--fg-sel-stroke);
  border-bottom: 1.5px solid var(--fg-sel-stroke);
  border-bottom-right-radius: 1.5px;
}
.rk-forge-row {
  --fg-icon-stroke: var(--fg-stroke);
  --fg-icon-body: var(--fg-body);
  --fg-icon-neutral: var(--fg-neutral);
  --fg-icon-fire: var(--fg-fire);
  width: 100%;
  min-height: 40px;
  padding: 6px 10px;
  border: 0;
  border-radius: var(--fg-radius);
  background: var(--fg-panel);
  color: var(--foreground);
  display: flex;
  align-items: center;
  gap: 8px;
  text-align: left;
  cursor: pointer;
}
.rk-forge-row:hover {
  background: color-mix(in srgb, var(--foreground) 4%, var(--fg-panel));
}
.rk-forge-dot-running {
  width: 6px;
  height: 6px;
  border-radius: 9999px;
  background: var(--primary);
  flex: none;
  animation: rk-forge-pulse 1.6s ease-in-out infinite;
}
.rk-forge-badge-attention {
  width: 12px;
  height: 12px;
  border-radius: 9999px;
  background: var(--destructive);
  color: var(--destructive-foreground);
  font-size: 8px;
  line-height: 12px;
  font-weight: 700;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
}
@keyframes rk-forge-pulse {
  0%, 100% { opacity: 1; }
  50% { opacity: 0.4; }
}
@media (prefers-reduced-motion: reduce) {
  .rk-forge-dot-running { animation: none; opacity: 1; }
  .rk-forge-cell { transition: none; }
}
.rk-forge-valley {
  display: block;
  width: 100%;
  height: 64px;
}
@media (max-height: 719px) {
  .rk-forge-valley { display: none; }
}
`;

function isZhLanguage(lang?: string): boolean {
  return (lang ?? "").toLowerCase().startsWith("zh");
}

function hasMethod(
  collection: ReadonlySet<string> | readonly string[] | undefined,
  id: string,
): boolean {
  if (!collection) return false;
  if (collection instanceof Set) return collection.has(id);
  return Array.isArray(collection) ? collection.includes(id) : false;
}

export function forgeMethodName(method: string, zh: boolean): string {
  const item = FORGE_METHOD_BY_ID[method];
  if (!item) return method;
  return zh ? item.zhName : item.enName;
}

export function forgeMethodSummary(method: string, zh?: boolean): string {
  const item = FORGE_METHOD_BY_ID[method];
  if (!item) return "";
  const useZh = zh ?? isZhLanguage(i18n.resolvedLanguage ?? i18n.language);
  return useZh ? item.zhSummary : item.enSummary;
}

function ForgeRelicSvg({
  method,
  size,
  strokeWidth = 3.1,
  className = "",
}: {
  method: ForgeMethodId;
  size: number;
  strokeWidth?: number;
  className?: string;
}) {
  const body = "var(--fg-icon-body)";
  const neutral = "var(--fg-icon-neutral)";
  const fire = "var(--fg-icon-fire)";
  const stroke = "var(--fg-icon-stroke)";

  return (
    <svg
      viewBox="0 0 72 72"
      width={size}
      height={size}
      aria-hidden="true"
      focusable="false"
      className={`flex-none overflow-visible ${className}`}
      style={{ color: stroke }}
    >
      <g
        fill="none"
        stroke="currentColor"
        strokeWidth={strokeWidth}
        strokeLinejoin="round"
        strokeLinecap="round"
      >
        {method === "extract" && (
          <>
            <path
              fill={body}
              d="M8 25Q23 25 36 34Q51 25 64 25V55Q48 54 36 62Q24 55 8 55Z"
            />
            <path
              fill={neutral}
              d="M13 20Q25 21 36 31Q47 21 59 20V49Q49 48 36 57Q23 48 13 49Z"
            />
            <path d="M36 46V57M18 33l9 3m-9 4 12 4m24-11-9 3m9 4-12 4" />
            <path
              fill={fire}
              d="M36 5C33 15 25 19 27 28C30 38 44 37 45 27C46 21 39 15 36 5Z"
            />
            <path strokeOpacity={0.6} d="M31 26q1 5 5 5" />
          </>
        )}

        {method === "blend" && (
          <>
            <circle cx="36" cy="36" r="26" strokeOpacity={0.6} />
            <path
              fill={body}
              d="M58 19C72 42 54 67 30 61C15 57 18 38 34 38C54 39 61 31 58 19Z"
            />
            <path
              fill={fire}
              d="M14 53C0 30 18 5 42 11C57 15 54 34 38 34C18 33 11 41 14 53Z"
            />
            <circle cx="36" cy="22" r="4" fill={stroke} />
            <circle cx="36" cy="50" r="4" fill={stroke} />
            <path strokeOpacity={0.6} d="M16 33q1-7 7-11m33 17q-1 7-7 11" />
          </>
        )}

        {method === "condense" && (
          <>
            <path fill={body} d="M9 29 21 15H51L63 29 36 61Z" />
            <path fill={neutral} d="M9 29h54L36 61Z" />
            <path fill={body} d="m24 29 12-14 12 14-12 32Z" />
            <path d="m21 15 3 14h24l3-14M12 11l4 5M60 10l-4 5" />
            <path strokeOpacity={0.6} d="M36 31v15M16 33l7 9" />
          </>
        )}

        {method === "generalize" && (
          <>
            <path
              fill={body}
              d="M34 36C26 17 7 9 6 17C7 31 10 42 25 40C9 50 15 66 27 56Q33 50 34 36Z"
            />
            <path
              fill={body}
              d="M38 36C46 17 65 9 66 17C65 31 62 42 47 40C63 50 57 66 45 56Q39 50 38 36Z"
            />
            <path d="M12 22Q17 31 32 37L21 49M60 22Q55 31 40 37L51 49M36 29Q35 17 27 13M36 29Q37 17 45 13" />
            <path fill={fire} d="M36 24Q43 33 36 53Q29 33 36 24Z" />
          </>
        )}

        {method === "heart" && (
          <>
            <path
              fill={fire}
              d="M35 3C39 14 23 15 27 25Q21 23 21 18C13 36 34 40 36 41Q59 32 50 14Q49 20 44 21Q47 12 35 3Z"
            />
            <path
              fill={fire}
              stroke="none"
              d="M37 18Q38 22 31 28Q28 36 36 38Q47 35 37 18Z"
            />
            <path
              fill={neutral}
              d="M19 34Q6 21 6 35Q6 42 17 45L17 40Q11 37 12 34L19 39ZM53 34Q66 21 66 35Q66 42 55 45L55 40Q61 37 60 34L53 39ZM23 53l-3 11 8-2 2-7m19-2 3 11-8-2-2-7"
            />
            <path
              fill={body}
              d="M17 35C14 55 23 59 36 59C49 59 58 55 55 35Z"
            />
            <path fill={neutral} d="M14 31H58V37H14Z" />
            <path d="M17 41Q36 45 55 41M19 50Q36 55 53 50" />
            <path fill={fire} d="M36 39 42 47 36 55 30 47Z" />
          </>
        )}

        {method === "branch" && (
          <>
            <path
              fill={neutral}
              d="M29 63Q37 52 32 38Q22 28 23 23Q30 32 35 32L43 15Q40 32 38 38Q43 40 54 31Q50 40 39 44L42 63Z"
            />
            <path
              fill={body}
              d="M27 31Q8 33 7 14Q25 13 27 31ZM39 23Q40 6 57 6Q56 21 39 23ZM41 41Q46 25 64 28Q57 46 41 41ZM32 48Q21 35 9 44Q20 57 32 48Z"
            />
            <path d="M20 62h33M27 30 17 22m30-8-7 8M31 48l-9-2m20-5 12-7" />
          </>
        )}

        {method === "feedback" && (
          <>
            <path
              fill={body}
              d="M14 33C17 11 49 7 56 29C45 12 23 22 22 33l7-3-13 14L7 27Z"
            />
            <path
              fill={neutral}
              d="m30 47 28-34q6-5 6 2Q50 37 37 52Z"
            />
            <path
              fill={fire}
              d="M31 45C19 44 24 54 11 59Q37 63 37 50Z"
            />
            <path d="m34 41 7 6M23 64Q52 67 60 37m-34 19 5-4" />
          </>
        )}

        {method === "compare" && (
          <>
            <path fill={neutral} d="M32 55 36 10 40 55 50 60H22Z" />
            <path d="M10 19Q23 15 36 19Q49 15 62 19M18 21 7 42m11-21 10 21m26-21L44 42m10-21 11 21" />
            <path fill={body} d="M6 42H29Q18 58 6 42Z" />
            <path fill={fire} d="M43 42H66Q54 58 43 42Z" />
            <circle fill={fire} cx="36" cy="17" r="4" />
          </>
        )}

        {method === "temper" && (
          <>
            <path fill={neutral} d="m18 48 4-13L46 17l7 7-20 22Z" />
            <path d="m18 48 31-27M39 15l8-1 11 11-1 8M50 17 60 6l6 6-11 10M57 8l7 7" />
            <path
              fill={body}
              d="M6 48Q15 43 24 48T42 48T62 48Q51 64 35 59Q17 56 6 48Z"
            />
            <path d="M16 63q6-4 12-1m16 1q6-4 12-1M11 37C3 26 19 29 13 18M22 29C17 22 30 21 25 12" />
          </>
        )}
      </g>
    </svg>
  );
}

function ForgeValleySvg({ uid }: { uid: string }) {
  const skyId = `${uid}-sky`;
  const moonHaloId = `${uid}-moon`;
  const firId = `${uid}-fir`;
  const eavesId = `${uid}-eaves`;

  return (
    <svg
      viewBox="0 14 360 110"
      preserveAspectRatio="xMidYMax slice"
      aria-hidden="true"
      focusable="false"
      className="rk-forge-valley"
    >
      <defs>
        <linearGradient id={skyId} x2="0" y2="1">
          <stop stopColor="var(--fg-panel)" />
          <stop offset="1" stopColor="var(--fg-valley-sky-b)" />
        </linearGradient>
        <radialGradient id={moonHaloId}>
          <stop stopColor="var(--fg-valley-moon)" stopOpacity="0.24" />
          <stop offset="1" stopColor="var(--fg-valley-moon)" stopOpacity="0" />
        </radialGradient>
        <path
          id={firId}
          d="m0 0-4 8h2l-5 5h4l-5 5h7v5h2v-5h7l-5-5h4L2 8h2Z"
        />
        <g id={eavesId}>
          <path
            fill="var(--fg-valley-front)"
            d="M-10 0H10V12H-10ZM-20 0Q-7 0 0-10Q7 0 20 0L13 3H-13Z"
          />
          <path
            stroke="var(--fg-valley-line)"
            fill="none"
            d="M-20-1Q-7 0 0-10Q7 0 20-1M-6 5v4m3-4v4m6-4v4m3-4v4"
          />
        </g>
      </defs>

      <path fill={`url(#${skyId})`} d="M0 0h360v124H0z" />
      <circle fill={`url(#${moonHaloId})`} cx="226" cy="58" r="84" />
      <circle fill="var(--fg-valley-moon)" cx="226" cy="58" r="24" />

      <g fill="var(--fg-valley-line)">
        <circle cx="162" cy="22" r="1.1" />
        <circle cx="173" cy="30" r="0.6" />
        <circle cx="266" cy="16" r="0.9" />
        <circle cx="310" cy="25" r="1.2" />
        <circle cx="86" cy="19" r="0.9" />
        <path d="m134 32 1 4 4 1-4 1-1 4-1-4-4-1 4-1Z" />
      </g>

      <path
        fill="none"
        stroke="var(--fg-valley-line)"
        opacity="0.65"
        d="M10 39h65q12-2 9-7t-8 1q1 4 6 0m-18 10h54m-13 3h-9m145 7h51q7 0 6-5t-6 0q0 3 3 2m-48 7h27m-55-11h-35m-12 3h22"
      />
      <path
        fill="var(--fg-valley-far)"
        d="M0 73 35 58 51 65 99 43 128 64 156 54 181 69 198 64 217 72 235 64 255 69 297 45 320 64 360 46V124H0Z"
      />
      <path
        fill="var(--fg-valley-mid)"
        d="M0 49 16 60 45 38 62 55 79 53 116 76 131 72 149 83 198 76 214 84 253 71 287 73 339 34 360 49V124H0Z"
      />
      <path
        fill="var(--fg-valley-near)"
        d="M0 44 30 68 56 65 87 78 128 87 161 95 226 97 253 77 268 77 303 68 326 51 335 54 360 25V124H0Z"
      />

      <g fill="none" stroke="var(--fg-valley-line)" opacity="0.5">
        <path d="m360 37-20 21-13 1-20 15-38 8-22 10m113-49-16 17-16 4-19 15-38 7m-233-25 8-16 14 13 19-2 20 14m76 14h58m-68 4h46m14 0h19m-34 4h17" />
      </g>

      <path
        fill="var(--fg-valley-front)"
        d="m0 62 23 9 31 8 26-3 17-5 33 12 22 20 37 13 30-4 31-6 12-7 33-5 16-9 28-13 21-4v56H0Z"
      />

      <g transform="translate(94 67)">
        <path d="M0-43v14" stroke="var(--fg-valley-line)" />
        <use href={`#${eavesId}`} transform="translate(0 -25) scale(0.68)" />
        <use href={`#${eavesId}`} transform="translate(0 -13) scale(0.84)" />
        <use href={`#${eavesId}`} />
      </g>

      <g fill="var(--fg-valley-front)">
        <use href={`#${firId}`} transform="translate(29 49) scale(1.6)" />
        <use href={`#${firId}`} transform="translate(45 61)" />
        <use href={`#${firId}`} transform="translate(65 51) scale(1.4)" />
        <use href={`#${firId}`} transform="translate(118 58)" />
        <use href={`#${firId}`} transform="translate(131 70)" />
        <use href={`#${firId}`} transform="translate(311 53) scale(1.8)" />
        <use href={`#${firId}`} transform="translate(333 58) scale(1.1)" />
        <use href={`#${firId}`} transform="translate(347 37) scale(1.7)" />
      </g>

      <g stroke="var(--fg-valley-line)" strokeWidth="0.8" fill="none" opacity="0.65">
        <path d="M0 85q41 17 69 4t59 7 45 21M0 90q41 17 69 4t59 7 36 18M0 95q41 17 69 4t59 7 26 17m80-5 30-9 28-4 36-17 32-6m-106 38 11-6 33-4 33-17 29-6" />
      </g>
    </svg>
  );
}

export function DistillForgeGrid({
  selected,
  onSelect,
  wide = false,
  runningMethods,
  attentionMethods,
}: DistillForgeGridProps) {
  const { i18n: activeI18n } = useTranslation();
  const zh = isZhLanguage(activeI18n.resolvedLanguage ?? activeI18n.language);
  const rawId = useId();
  const uid = rawId.replace(/[^a-zA-Z0-9_-]/g, "");
  const cellRefs = useRef<Array<HTMLButtonElement | null>>([]);

  const handleCellKeyDown = (index: number, event: KeyboardEvent<HTMLButtonElement>) => {
    const col = index % 3;
    const row = Math.floor(index / 3);
    let next = -1;
    if (event.key === "ArrowRight") next = row * 3 + ((col + 1) % 3);
    else if (event.key === "ArrowLeft") next = row * 3 + ((col + 2) % 3);
    else if (event.key === "ArrowDown") next = ((row + 1) % 3) * 3 + col;
    else if (event.key === "ArrowUp") next = ((row + 2) % 3) * 3 + col;
    else if (event.key === "Home") next = 0;
    else if (event.key === "End") next = FORGE_METHODS.length - 1;
    if (next < 0) return;
    event.preventDefault();
    cellRefs.current[next]?.focus();
  };

  return (
    <div className="rk-forge-scope relative w-full @container">
      <style href="rk-forge-grid" precedence="default">
        {FORGE_GRID_CSS}
      </style>

      <div className="rk-forge-shell">
        <nav
          aria-label={zh ? "九种炼法" : "Nine forge methods"}
          className="rk-forge-nav"
        >
          <div aria-hidden="true" className="rk-forge-dividers">
            <span className="rk-forge-div-v1" />
            <span className="rk-forge-div-v2" />
            <span className="rk-forge-div-h1" />
            <span className="rk-forge-div-h2" />
          </div>

          {FORGE_METHODS.map((item, idx) => {
            const isSelected = item.id === selected;
            const isAttention = hasMethod(attentionMethods, item.id);
            const isRunning = !isAttention && hasMethod(runningMethods, item.id);
            const name = zh ? item.zhName : item.enName;
            const shortDesc = zh ? item.zhShort : item.enShort;
            const summary = zh ? item.zhSummary : item.enSummary;
            const statusLabel = isAttention
              ? zh
                ? "需要处理"
                : "Needs attention"
              : isRunning
                ? zh
                  ? "运行中"
                  : "Running"
                : "";
            const sep = zh ? "，" : ", ";
            const a11yLabel = statusLabel
              ? `${name}${sep}${summary}${sep}${statusLabel}`
              : `${name}${sep}${summary}`;

            const cellLayout = wide
              ? "min-h-[88px] flex-col justify-center gap-1 px-1 py-2 text-center"
              : zh
                ? "min-h-[60px] flex-col justify-center gap-0.5 px-1 py-1 text-center @[312px]:min-h-[51px] @[312px]:flex-row @[312px]:justify-start @[312px]:gap-1.5 @[312px]:pl-[9px] @[312px]:pr-1 @[312px]:text-left"
                : "min-h-[60px] flex-col justify-center gap-0.5 px-1 py-1 text-center @[410px]:min-h-[51px] @[410px]:flex-row @[410px]:justify-start @[410px]:gap-1.5 @[410px]:pl-[9px] @[410px]:pr-1 @[410px]:text-left";

            const nameClass = wide
              ? zh
                ? "block truncate text-[17px] leading-[21px] font-semibold tracking-[0.06em]"
                : "block truncate text-[15px] leading-[19px] font-semibold"
              : zh
                ? "block truncate text-[13px] leading-[16px] font-semibold tracking-[0.06em] @[312px]:text-[15px] @[312px]:leading-[19px]"
                : "block truncate text-[13px] leading-[16px] font-semibold @[410px]:text-[15px] @[410px]:leading-[19px]";

            return (
              <button
                key={item.id}
                ref={(el) => {
                  cellRefs.current[idx] = el;
                }}
                type="button"
                aria-pressed={isSelected}
                aria-label={a11yLabel}
                onClick={() => onSelect(item.id)}
                onKeyDown={(e) => handleCellKeyDown(idx, e)}
                className={`rk-forge-cell ${cellLayout}`}
              >
                {isSelected && (
                  <>
                    <span aria-hidden="true" className="rk-forge-corner-tl" />
                    <span aria-hidden="true" className="rk-forge-corner-br" />
                  </>
                )}

                <ForgeRelicSvg
                  method={item.id}
                  size={wide ? 40 : 28}
                  className={
                    wide
                      ? ""
                      : zh
                        ? "size-[26px] @[312px]:size-[28px]"
                        : "size-[26px] @[410px]:size-[28px]"
                  }
                />

                <span aria-hidden="true" className="min-w-0 max-w-full">
                  <span
                    className={nameClass}
                    style={{ fontFamily: BOOK_FONT_STACK }}
                  >
                    {name}
                  </span>
                  <span className="block truncate text-[11px] leading-[14px] text-muted-foreground">
                    {shortDesc}
                  </span>
                </span>

                {isAttention ? (
                  <span
                    aria-hidden="true"
                    className="rk-forge-badge-attention absolute top-[6px] right-[6px]"
                  >
                    !
                  </span>
                ) : isRunning ? (
                  <span
                    aria-hidden="true"
                    className="rk-forge-dot-running absolute top-[6px] right-[6px]"
                  />
                ) : null}
              </button>
            );
          })}

          {RIVET_POSITIONS.map((pos, idx) => (
            <span
              key={idx}
              aria-hidden="true"
              className="rk-forge-rivet"
              style={{ top: pos.top, left: pos.left }}
            />
          ))}
        </nav>

        {wide && <ForgeValleySvg uid={uid} />}
      </div>
    </div>
  );
}

export function DistillForgeMethodRow({
  method,
  onExpand,
  running = false,
  attention = false,
}: DistillForgeMethodRowProps) {
  const { i18n: activeI18n } = useTranslation();
  const zh = isZhLanguage(activeI18n.resolvedLanguage ?? activeI18n.language);
  const item = FORGE_METHOD_BY_ID[method];
  const name = item ? (zh ? item.zhName : item.enName) : method;
  const summary = item ? (zh ? item.zhSummary : item.enSummary) : "";
  const switchLabel = zh ? "换炼法" : "Switch";
  const isRunning = running && !attention;
  const statusLabel = attention
    ? zh
      ? "需要处理"
      : "Needs attention"
    : isRunning
      ? zh
        ? "运行中"
        : "Running"
      : "";
  const sep = zh ? "，" : ", ";
  const a11yLabel = [name, summary, statusLabel, switchLabel].filter(Boolean).join(sep);

  return (
    <div className="rk-forge-scope w-full">
      <style href="rk-forge-grid" precedence="default">
        {FORGE_GRID_CSS}
      </style>

      <button
        type="button"
        aria-expanded={false}
        aria-label={a11yLabel}
        onClick={onExpand}
        className="rk-forge-row"
      >
        {item ? (
          <ForgeRelicSvg method={item.id} size={24} strokeWidth={3.4} />
        ) : null}

        {attention ? (
          <span aria-hidden="true" className="rk-forge-badge-attention">
            !
          </span>
        ) : isRunning ? (
          <span aria-hidden="true" className="rk-forge-dot-running" />
        ) : null}

        <span
          aria-hidden="true"
          className={`shrink-0 text-[15px] leading-[19px] font-semibold ${
            zh ? "tracking-[0.06em]" : ""
          }`}
          style={{ fontFamily: BOOK_FONT_STACK }}
        >
          {name}
        </span>

        <span
          aria-hidden="true"
          className={`min-w-0 flex-1 truncate text-[12px] leading-[16px] ${
            attention ? "text-foreground" : "text-muted-foreground"
          }`}
        >
          {statusLabel || summary}
        </span>

        <span
          aria-hidden="true"
          className="inline-flex shrink-0 items-center gap-0.5 text-[12.5px] leading-[16px] font-medium text-primary"
        >
          <span>{switchLabel}</span>
          <svg
            viewBox="0 0 12 12"
            width={12}
            height={12}
            fill="none"
            stroke="currentColor"
            strokeWidth="1.4"
            strokeLinecap="round"
            strokeLinejoin="round"
          >
            <path d="M2.5 4.25 6 7.75l3.5-3.5" />
          </svg>
        </span>
      </button>
    </div>
  );
}
