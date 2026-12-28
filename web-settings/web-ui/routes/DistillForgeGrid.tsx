import { useId } from "react";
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
  zhDesc: string;
  enDesc: string;
}

const FORGE_METHODS: readonly ForgeMethodMeta[] = [
  {
    id: "extract",
    zhName: "提炼",
    enName: "Extract",
    zhDesc: "读正文取写法",
    enDesc: "Extract writing craft from prose",
  },
  {
    id: "blend",
    zhName: "合炼",
    enName: "Blend",
    zhDesc: "融入新写法",
    enDesc: "Blend new craft into a style",
  },
  {
    id: "condense",
    zhName: "精炼",
    enName: "Condense",
    zhDesc: "删繁与排版",
    enDesc: "Trim redundancy and format",
  },
  {
    id: "generalize",
    zhName: "化炼",
    enName: "Generalize",
    zhDesc: "换背景留笔法",
    enDesc: "Keep the craft across new settings",
  },
  {
    id: "heart",
    zhName: "心炼",
    enName: "Imagine",
    zhDesc: "从感觉创造文风",
    enDesc: "Create a style from a feeling",
  },
  {
    id: "branch",
    zhName: "衍炼",
    enName: "Branch",
    zhDesc: "创造文风分支",
    enDesc: "Create a style branch while keeping the original",
  },
  {
    id: "feedback",
    zhName: "逆炼",
    enName: "Feedback",
    zhDesc: "按批注修改",
    enDesc: "Revise a style from annotations",
  },
  {
    id: "compare",
    zhName: "对炼",
    enName: "Compare",
    zhDesc: "比较多份文风",
    enDesc: "Compare multiple styles side by side",
  },
  {
    id: "temper",
    zhName: "淬炼",
    enName: "Temper",
    zhDesc: "多题检验",
    enDesc: "Stress-test a style across prompts",
  },
];

const FORGE_METHOD_BY_ID: Readonly<Record<string, ForgeMethodMeta>> = Object.fromEntries(
  FORGE_METHODS.map((item) => [item.id, item]),
);

const BOOK_FONT_STACK =
  '"Songti SC", "Source Han Serif SC", "Noto Serif CJK SC", "STSong", "SimSun", var(--font-serif), serif';

const STUD_POSITIONS: ReadonlyArray<{ top: string; left: string }> = [
  { top: "calc(33.333% + 2px)", left: "calc(33.333% + 2px)" },
  { top: "calc(33.333% + 2px)", left: "calc(66.667% - 2px)" },
  { top: "calc(66.667% - 2px)", left: "calc(33.333% + 2px)" },
  { top: "calc(66.667% - 2px)", left: "calc(66.667% - 2px)" },
];

export function forgeMethodName(method: string, zh: boolean): string {
  const item = FORGE_METHOD_BY_ID[method];
  if (!item) return method;
  return zh ? item.zhName : item.enName;
}

function ForgeRelicSvg({
  method,
  selected,
  wide,
  uid,
}: {
  method: ForgeMethodId;
  selected: boolean;
  wide: boolean;
  uid: string;
}) {
  const jade = `url(#${uid}-jade)`;
  const bronze = `url(#${uid}-bronze)`;
  const fire = `url(#${uid}-fire)`;

  return (
    <svg
      viewBox="0 0 72 72"
      aria-hidden="true"
      focusable="false"
      className="h-auto flex-none overflow-visible motion-safe:transition-transform motion-safe:duration-[180ms] motion-safe:ease-out motion-safe:group-hover:-translate-y-[2px]"
      style={{
        width: wide ? "clamp(51px, 18cqi, 70px)" : "clamp(36px, 11cqi, 48px)",
        color: selected ? "#c5a271" : "#b49b70",
      }}
    >
      <g
        fill="none"
        stroke="currentColor"
        strokeWidth="2.05"
        strokeLinejoin="round"
        strokeLinecap="round"
      >
        {method === "extract" && (
          <>
            <path
              fill={jade}
              d="M8 25Q23 25 36 34Q51 25 64 25V55Q48 54 36 62Q24 55 8 55Z"
            />
            <path
              fill={bronze}
              d="M13 20Q25 21 36 31Q47 21 59 20V49Q49 48 36 57Q23 48 13 49Z"
            />
            <path d="M36 46V57M18 33l9 3m-9 4 12 4m24-11-9 3m9 4-12 4" />
            <path
              fill={fire}
              d="M36 5C33 15 25 19 27 28C30 38 44 37 45 27C46 21 39 15 36 5Z"
            />
            <path stroke="#beaa87" d="M31 26q1 5 5 5" />
          </>
        )}

        {method === "blend" && (
          <>
            <circle cx="36" cy="36" r="26" stroke="#8e7357" />
            <path
              fill={jade}
              d="M58 19C72 42 54 67 30 61C15 57 18 38 34 38C54 39 61 31 58 19Z"
            />
            <path
              fill={fire}
              d="M14 53C0 30 18 5 42 11C57 15 54 34 38 34C18 33 11 41 14 53Z"
            />
            <circle cx="36" cy="22" r="4" fill="#713b2c" />
            <circle cx="36" cy="50" r="4" fill="#142928" />
            <path stroke="#beaa87" d="M16 33q1-7 7-11m33 17q-1 7-7 11" />
          </>
        )}

        {method === "condense" && (
          <>
            <path fill={jade} d="M9 29 21 15H51L63 29 36 61Z" />
            <path fill={bronze} d="M9 29h54L36 61Z" />
            <path fill={jade} d="m24 29 12-14 12 14-12 32Z" />
            <path d="m21 15 3 14h24l3-14M12 11l4 5M60 10l-4 5" />
            <path stroke="#beaa87" d="M36 31v15M16 33l7 9" />
          </>
        )}

        {method === "generalize" && (
          <>
            <path
              fill={jade}
              d="M34 36C26 17 7 9 6 17C7 31 10 42 25 40C9 50 15 66 27 56Q33 50 34 36Z"
            />
            <path
              fill={jade}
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
              fill="#e2b56d"
              stroke="none"
              d="M37 18Q38 22 31 28Q28 36 36 38Q47 35 37 18Z"
            />
            <path
              fill={bronze}
              d="M19 34Q6 21 6 35Q6 42 17 45L17 40Q11 37 12 34L19 39ZM53 34Q66 21 66 35Q66 42 55 45L55 40Q61 37 60 34L53 39ZM23 53l-3 11 8-2 2-7m19-2 3 11-8-2-2-7"
            />
            <path
              fill={jade}
              d="M17 35C14 55 23 59 36 59C49 59 58 55 55 35Z"
            />
            <path fill={bronze} d="M14 31H58V37H14Z" />
            <path d="M17 41Q36 45 55 41M19 50Q36 55 53 50" />
            <path fill={fire} d="M36 39 42 47 36 55 30 47Z" />
          </>
        )}

        {method === "branch" && (
          <>
            <path
              fill={bronze}
              d="M29 63Q37 52 32 38Q22 28 23 23Q30 32 35 32L43 15Q40 32 38 38Q43 40 54 31Q50 40 39 44L42 63Z"
            />
            <path
              fill={jade}
              d="M27 31Q8 33 7 14Q25 13 27 31ZM39 23Q40 6 57 6Q56 21 39 23ZM41 41Q46 25 64 28Q57 46 41 41ZM32 48Q21 35 9 44Q20 57 32 48Z"
            />
            <path d="M20 62h33M27 30 17 22m30-8-7 8M31 48l-9-2m20-5 12-7" />
          </>
        )}

        {method === "feedback" && (
          <>
            <path
              fill={jade}
              d="M14 33C17 11 49 7 56 29C45 12 23 22 22 33l7-3-13 14L7 27Z"
            />
            <path
              fill={bronze}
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
            <path fill={bronze} d="M32 55 36 10 40 55 50 60H22Z" />
            <path d="M10 19Q23 15 36 19Q49 15 62 19M18 21 7 42m11-21 10 21m26-21L44 42m10-21 11 21" />
            <path fill={jade} d="M6 42H29Q18 58 6 42Z" />
            <path fill={fire} d="M43 42H66Q54 58 43 42Z" />
            <circle fill={fire} cx="36" cy="17" r="4" />
          </>
        )}

        {method === "temper" && (
          <>
            <path fill={bronze} d="m18 48 4-13L46 17l7 7-20 22Z" />
            <path d="m18 48 31-27M39 15l8-1 11 11-1 8M50 17 60 6l6 6-11 10M57 8l7 7" />
            <path
              fill={jade}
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
  const heavenId = `${uid}-heaven`;
  const moonlightId = `${uid}-moonlight`;
  const firId = `${uid}-fir`;
  const eavesId = `${uid}-eaves`;

  return (
    <svg
      viewBox="0 0 360 124"
      aria-hidden="true"
      focusable="false"
      className="relative z-0 -mt-[13px] block w-full rounded-b-[14px]"
    >
      <defs>
        <linearGradient id={heavenId} x2="0" y2="1">
          <stop stopColor="#122528" />
          <stop offset="0.6" stopColor="#274644" />
          <stop offset="1" stopColor="#a1a87d" />
        </linearGradient>
        <radialGradient id={moonlightId}>
          <stop stopColor="#bd8c58" stopOpacity="0.23" />
          <stop offset="1" stopColor="#ffc873" stopOpacity="0" />
        </radialGradient>
        <path
          id={firId}
          d="m0 0-4 8h2l-5 5h4l-5 5h7v5h2v-5h7l-5-5h4L2 8h2Z"
        />
        <g id={eavesId}>
          <path
            fill="#0f2629"
            d="M-10 0H10V12H-10ZM-20 0Q-7 0 0-10Q7 0 20 0L13 3H-13Z"
          />
          <path
            stroke="#dca156"
            fill="none"
            d="M-20-1Q-7 0 0-10Q7 0 20-1M-6 5v4m3-4v4m6-4v4m3-4v4"
          />
        </g>
      </defs>

      <path fill={`url(#${heavenId})`} d="M0 0h360v124H0z" />
      <circle fill={`url(#${moonlightId})`} cx="226" cy="58" r="84" />
      <circle fill="#c79762" cx="226" cy="58" r="24" />

      <g fill="#b6986d">
        <circle cx="162" cy="22" r="1.1" />
        <circle cx="173" cy="30" r="0.6" />
        <circle cx="266" cy="16" r="0.9" />
        <circle cx="310" cy="25" r="1.2" />
        <circle cx="86" cy="19" r="0.9" />
        <path d="m134 32 1 4 4 1-4 1-1 4-1-4-4-1 4-1Z" />
      </g>

      <path
        fill="none"
        stroke="#b69567"
        opacity="0.65"
        d="M10 39h65q12-2 9-7t-8 1q1 4 6 0m-18 10h54m-13 3h-9m145 7h51q7 0 6-5t-6 0q0 3 3 2m-48 7h27m-55-11h-35m-12 3h22"
      />
      <path
        fill="#46716b"
        d="M0 73 35 58 51 65 99 43 128 64 156 54 181 69 198 64 217 72 235 64 255 69 297 45 320 64 360 46V124H0Z"
      />
      <path
        fill="#295955"
        d="M0 49 16 60 45 38 62 55 79 53 116 76 131 72 149 83 198 76 214 84 253 71 287 73 339 34 360 49V124H0Z"
      />
      <path
        fill="#183e41"
        d="M0 44 30 68 56 65 87 78 128 87 161 95 226 97 253 77 268 77 303 68 326 51 335 54 360 25V124H0Z"
      />

      <g fill="none" stroke="#af915c" opacity="0.5">
        <path d="m360 37-20 21-13 1-20 15-38 8-22 10m113-49-16 17-16 4-19 15-38 7m-233-25 8-16 14 13 19-2 20 14m76 14h58m-68 4h46m14 0h19m-34 4h17" />
      </g>

      <path
        fill="#10292d"
        d="m0 62 23 9 31 8 26-3 17-5 33 12 22 20 37 13 30-4 31-6 12-7 33-5 16-9 28-13 21-4v56H0Z"
      />

      <g transform="translate(94 67)">
        <path d="M0-43v14" stroke="#dcab62" />
        <use href={`#${eavesId}`} transform="translate(0 -25) scale(0.68)" />
        <use href={`#${eavesId}`} transform="translate(0 -13) scale(0.84)" />
        <use href={`#${eavesId}`} />
      </g>

      <g fill="#0d2427">
        <use href={`#${firId}`} transform="translate(29 49) scale(1.6)" />
        <use href={`#${firId}`} transform="translate(45 61)" />
        <use href={`#${firId}`} transform="translate(65 51) scale(1.4)" />
        <use href={`#${firId}`} transform="translate(118 58)" />
        <use href={`#${firId}`} transform="translate(131 70)" />
        <use href={`#${firId}`} transform="translate(311 53) scale(1.8)" />
        <use href={`#${firId}`} transform="translate(333 58) scale(1.1)" />
        <use href={`#${firId}`} transform="translate(347 37) scale(1.7)" />
      </g>

      <g stroke="#a38860" strokeWidth="0.8" fill="none" opacity="0.7">
        <path d="M0 85q41 17 69 4t59 7 45 21M0 90q41 17 69 4t59 7 36 18M0 95q41 17 69 4t59 7 26 17m80-5 30-9 28-4 36-17 32-6m-106 38 11-6 33-4 33-17 29-6" />
      </g>
    </svg>
  );
}

export function DistillForgeGrid({
  selected,
  onSelect,
  wide = false,
}: {
  selected: string;
  onSelect: (method: string) => void;
  wide?: boolean;
}) {
  const { i18n } = useTranslation();
  const zh = (i18n.resolvedLanguage ?? i18n.language ?? "").toLowerCase().startsWith("zh");
  const rawId = useId();
  const uid = rawId.replace(/[^a-zA-Z0-9_-]/g, "");

  return (
    <div className="relative w-full @container">
      <svg
        aria-hidden="true"
        focusable="false"
        className="pointer-events-none absolute h-0 w-0 overflow-hidden"
      >
        <defs>
          <linearGradient id={`${uid}-jade`} x2="0.75" y2="1">
            <stop stopColor="#81ac9d" />
            <stop offset="0.46" stopColor="#42766f" />
            <stop offset="1" stopColor="#1a3a40" />
          </linearGradient>
          <linearGradient id={`${uid}-bronze`} x2="0.2" y2="1">
            <stop stopColor="#c6ab79" />
            <stop offset="0.5" stopColor="#8a663f" />
            <stop offset="1" stopColor="#50392a" />
          </linearGradient>
          <linearGradient id={`${uid}-fire`} x2="0.1" y2="1">
            <stop stopColor="#d9b97e" />
            <stop offset="0.42" stopColor="#c38246" />
            <stop offset="1" stopColor="#9d492f" />
          </linearGradient>
        </defs>
      </svg>

      <nav
        aria-label={zh ? "九种炼法" : "Nine forge methods"}
        className={
          wide
            ? "relative z-[1] isolate grid grid-cols-3 gap-px rounded-t-[14px] px-[6px] pt-[6px] pb-[8px]"
            : "relative z-[1] isolate grid grid-cols-3 gap-px rounded-[14px] p-[5px]"
        }
        style={{
          background: "radial-gradient(ellipse at 50% 40%, #1c3333 0%, #132629 60%, #101e22 100%)",
          color: "#c9bfab",
          boxShadow: wide ? undefined : "0 3px 9px #0f272513, inset 0 0 0 1px #484739",
        }}
      >
        <div
          aria-hidden="true"
          className="pointer-events-none absolute inset-[5px] -z-10 rounded-[10px]"
          style={{
            bottom: wide ? "7px" : "5px",
            background:
              "linear-gradient(90deg, transparent 33%, #9283675c 33.33%, transparent 33.6%, transparent 66.4%, #9283675c 66.67%, transparent 67%), linear-gradient(transparent 33%, #9283675c 33.33%, transparent 33.6%, transparent 66.4%, #9283675c 66.67%, transparent 67%)",
            boxShadow: "inset 0 0 0 1px #aa946450",
          }}
        />

        {FORGE_METHODS.map((item) => {
          const isSelected = item.id === selected;
          const name = zh ? item.zhName : item.enName;
          const desc = zh ? item.zhDesc : item.enDesc;
          const descId = `${uid}-desc-${item.id}`;

          const layoutClasses = wide
            ? "flex-col gap-[5px] px-1 py-[15px] @[360px]:pt-4 @[360px]:pb-[14px]"
            : zh
              ? "min-h-[52px] flex-col gap-1 px-1 py-1.5 @[323px]:flex-row @[323px]:gap-[3px] @[323px]:py-1 @[344px]:gap-[6px]"
              : "min-h-[60px] flex-col gap-1 px-1 py-1.5 @[420px]:min-h-[52px] @[420px]:flex-row @[420px]:gap-[5px] @[420px]:py-1";

          const textClasses = wide
            ? zh
              ? "block text-[18px] leading-[1.4] tracking-[0.12em] pl-[0.12em] @[360px]:text-[20px]"
              : "block text-[16px] leading-[1.3] @[360px]:text-[17px]"
            : zh
              ? "block text-[15px] leading-[1.35] tracking-[0.11em] pl-[0.11em] @[344px]:text-[17px]"
              : "block text-[14px] leading-[1.25] @[360px]:text-[15px]";

          return (
            <button
              key={item.id}
              type="button"
              aria-pressed={isSelected}
              aria-describedby={descId}
              onClick={() => onSelect(item.id)}
              className={`group relative m-px flex min-w-0 cursor-pointer items-center justify-center rounded-[8px] border-0 text-center focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-[#c19b67] motion-safe:transition-colors motion-safe:duration-[120ms] ${layoutClasses} ${
                isSelected ? "text-[#e2c99f]" : "bg-transparent text-inherit hover:bg-[#b1a58912]"
              }`}
              style={
                isSelected
                  ? {
                      background: "linear-gradient(155deg, #50372a, #352522)",
                      boxShadow: "inset 0 0 0 1px #9e774e",
                    }
                  : undefined
              }
            >
              {isSelected && (
                <>
                  <span
                    aria-hidden="true"
                    className="pointer-events-none absolute top-[5px] left-[5px] h-[6px] w-[6px] rounded-tl-[2px] border-t-2 border-l-2 border-[#c19b67]"
                  />
                  <span
                    aria-hidden="true"
                    className="pointer-events-none absolute right-[5px] bottom-[5px] h-[6px] w-[6px] rounded-br-[2px] border-r-2 border-b-2 border-[#c19b67]"
                  />
                </>
              )}

              <ForgeRelicSvg
                method={item.id}
                selected={isSelected}
                wide={wide}
                uid={uid}
              />

              <strong
                className={`break-words font-bold ${textClasses}`}
                style={{ fontFamily: BOOK_FONT_STACK }}
              >
                {name}
              </strong>

              <span id={descId} className="sr-only">
                {desc}
              </span>
            </button>
          );
        })}

        {STUD_POSITIONS.map((pos, idx) => (
          <span
            key={idx}
            aria-hidden="true"
            className="pointer-events-none absolute z-[2] h-[7px] w-[7px]"
            style={{
              top: pos.top,
              left: pos.left,
              transform: "translate(-50%, -50%) rotate(45deg)",
              background: "#927854",
              border: "1px solid #57452e",
              outline: "1px solid #17262a",
            }}
          />
        ))}
      </nav>

      {wide && <ForgeValleySvg uid={uid} />}
    </div>
  );
}
