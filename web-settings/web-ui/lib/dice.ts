import type { Dice, DiceOutcome, DicePosition, DiceRoll } from "../types/settings";

/*
 * Line-by-line port of the App's `DiceRules` (data/model/Dice.kt), so the editor shows the same problems the
 * server refuses. The server validates every write again.
 */

export const DEFAULT_TAG = "dice";
export const MAX_OUTCOMES = 100;
export const MAX_TAG_LENGTH = 64;
export const MAX_COUNT = 100;
export const MIN_SIDES = 2;
export const MAX_SIDES = 1000;
export const MAX_MODIFIER = 1000;
export const MAX_RANGE_VALUE = 1_000_000;
export const MAX_RANGE_SPAN = 100_000;

export const DICE_POSITIONS: ReadonlyArray<DicePosition> = ["SYSTEM_TOP", "SYSTEM_END", "USER_TOP", "USER_BOTTOM"];

const TAG = /^[\p{L}_][\p{L}\p{N}_.-]*$/u;
const EXPRESSION = /^\s*(\d*)\s*[dD]\s*(\d+)\s*(?:([+-])\s*(\d+))?\s*$/;

export type DiceProblem =
  | { kind: "invalid_tag" }
  | { kind: "invalid_roll" }
  | { kind: "too_many_outcomes" }
  | { kind: "out_of_range"; index: number }
  | { kind: "overlap"; index: number; other: number };

/** The fields as stored, with the App's defaults filled in. */
export function diceRoll(dice: Dice): DiceRoll {
  return dice.roll ?? { type: "range", min: 1, max: 20 };
}

export function dicePosition(dice: Dice): DicePosition {
  return dice.position ?? "USER_BOTTOM";
}

export function diceTag(dice: Dice): string {
  return dice.tag ?? DEFAULT_TAG;
}

export function diceEnabled(dice: Dice): boolean {
  return dice.enabled ?? true;
}

/** Every field written out with defaults filled in, so two copies of a dice compare equal however they were encoded. */
export function canonicalDiceJson(dice: Dice): string {
  const roll = diceRoll(dice);
  return JSON.stringify({
    id: dice.id,
    name: dice.name ?? "",
    enabled: diceEnabled(dice),
    roll: roll.type === "range" ? { type: roll.type, min: roll.min, max: roll.max } : { type: roll.type, count: roll.count, sides: roll.sides, modifier: roll.modifier ?? 0 },
    position: dicePosition(dice),
    tag: diceTag(dice),
    outcomes: (dice.outcomes ?? []).map((outcome) => ({
      from: outcome.from,
      to: outcome.to,
      label: outcome.label ?? "",
      prompt: outcome.prompt ?? "",
    })),
  });
}

export function isValidTag(tag: string): boolean {
  return tag.length <= MAX_TAG_LENGTH && TAG.test(tag);
}

/** `2d6+3`, `d20`, `3D6 - 1`; null when the notation is wrong (limits are checked by [validateDice]). */
export function parseExpression(text: string): Extract<DiceRoll, { type: "expression" }> | null {
  const match = EXPRESSION.exec(text);
  if (!match) return null;
  const [, count, sides, sign, modifier] = match;
  const value = (digits: string) => (digits.length > 9 ? Number.NaN : Number(digits));
  const parsed = {
    type: "expression" as const,
    count: count === "" ? 1 : value(count),
    sides: value(sides),
    modifier: modifier === undefined ? 0 : (sign === "-" ? -1 : 1) * value(modifier),
  };
  return [parsed.count, parsed.sides, parsed.modifier].every(Number.isFinite) ? parsed : null;
}

export function formatRoll(roll: DiceRoll): string {
  if (roll.type === "range") return `${roll.min}–${roll.max}`;
  const modifier = roll.modifier ?? 0;
  return `${roll.count}d${roll.sides}${modifier > 0 ? `+${modifier}` : modifier < 0 ? `-${-modifier}` : ""}`;
}

export function isValidRoll(roll: DiceRoll): boolean {
  if (roll.type === "range") {
    return (
      Number.isInteger(roll.min) &&
      Number.isInteger(roll.max) &&
      roll.min <= roll.max &&
      roll.min >= -MAX_RANGE_VALUE &&
      roll.max <= MAX_RANGE_VALUE &&
      roll.max - roll.min <= MAX_RANGE_SPAN
    );
  }
  const modifier = roll.modifier ?? 0;
  return (
    Number.isInteger(roll.count) &&
    Number.isInteger(roll.sides) &&
    Number.isInteger(modifier) &&
    roll.count >= 1 &&
    roll.count <= MAX_COUNT &&
    roll.sides >= MIN_SIDES &&
    roll.sides <= MAX_SIDES &&
    Math.abs(modifier) <= MAX_MODIFIER
  );
}

/** The smallest and largest value the roll can give. */
export function rollBounds(roll: DiceRoll): [number, number] {
  if (roll.type === "range") return [roll.min, roll.max];
  const modifier = roll.modifier ?? 0;
  return [roll.count + modifier, roll.count * roll.sides + modifier];
}

/** Every problem that blocks saving; empty means the dice can be saved. */
export function validateDice(dice: Dice): DiceProblem[] {
  const problems: DiceProblem[] = [];
  const roll = diceRoll(dice);
  const outcomes = dice.outcomes ?? [];
  if (!isValidTag(diceTag(dice))) problems.push({ kind: "invalid_tag" });
  const rollValid = isValidRoll(roll);
  if (!rollValid) problems.push({ kind: "invalid_roll" });
  if (outcomes.length > MAX_OUTCOMES) problems.push({ kind: "too_many_outcomes" });
  const bounds = rollValid ? rollBounds(roll) : null;
  outcomes.forEach((outcome, index) => {
    if (outcome.from > outcome.to || (bounds !== null && (outcome.from < bounds[0] || outcome.to > bounds[1]))) {
      problems.push({ kind: "out_of_range", index });
    }
  });
  outcomes.forEach((outcome, index) => {
    if (outcome.from > outcome.to) return;
    for (let other = 0; other < index; other++) {
      const earlier = outcomes[other];
      if (earlier.from <= earlier.to && outcome.from <= earlier.to && earlier.from <= outcome.to) {
        problems.push({ kind: "overlap", index, other });
        break;
      }
    }
  });
  return problems;
}

/** Exact distribution: item i is the chance of `bounds[0] + i`. Expressions convolve one die at a time. */
export function distribution(roll: DiceRoll): Float64Array {
  if (roll.type === "range") {
    const size = roll.max - roll.min + 1;
    return new Float64Array(size).fill(1 / size);
  }
  let ways = new Float64Array([1]);
  for (let die = 0; die < roll.count; die++) {
    const next = new Float64Array(ways.length + roll.sides - 1);
    let window = 0;
    for (let s = 0; s < next.length; s++) {
      if (s < ways.length) window += ways[s];
      if (s - roll.sides >= 0) window -= ways[s - roll.sides];
      next[s] = window / roll.sides;
    }
    ways = next;
  }
  return ways;
}

/** The chance (0..1) of each outcome, in order; an outcome out of range counts only the part it covers. */
export function outcomeProbabilities(roll: DiceRoll, outcomes: ReadonlyArray<DiceOutcome>): number[] {
  if (!isValidRoll(roll)) return outcomes.map(() => 0);
  const [low, high] = rollBounds(roll);
  const chances = distribution(roll);
  const prefix = new Float64Array(chances.length + 1);
  chances.forEach((value, index) => {
    prefix[index + 1] = prefix[index] + value;
  });
  return outcomes.map((outcome) => {
    const from = Math.max(outcome.from, low) - low;
    const to = Math.min(outcome.to, high) - low;
    return from > to ? 0 : Math.min(1, Math.max(0, prefix[to + 1] - prefix[from]));
  });
}

/** A test roll (no macros): the value, each die's face for an expression, and the outcome it lands in. */
export function testRoll(
  dice: Dice,
  random: () => number = Math.random,
): { value: number; faces: number[]; outcome: DiceOutcome | null } {
  const roll = diceRoll(dice);
  const between = (min: number, max: number) => min + Math.floor(random() * (max - min + 1));
  let value: number;
  let faces: number[] = [];
  if (roll.type === "range") {
    value = between(roll.min, roll.max);
  } else {
    faces = Array.from({ length: roll.count }, () => between(1, roll.sides));
    value = faces.reduce((sum, face) => sum + face, 0) + (roll.modifier ?? 0);
  }
  const outcome = (dice.outcomes ?? []).find((item) => value >= item.from && value <= item.to) ?? null;
  return { value, faces, outcome };
}

/** The outcome the editor adds (the App's `withNewOutcome`): from right after the last one to the top of the range. */
export function nextOutcome(dice: Dice): DiceOutcome {
  const roll = diceRoll(dice);
  const bounds = isValidRoll(roll) ? rollBounds(roll) : null;
  const last = (dice.outcomes ?? []).at(-1);
  const from = last ? last.to + 1 : (bounds?.[0] ?? 1);
  return { from, to: Math.max(bounds?.[1] ?? from, from), label: "", prompt: "" };
}

export function newDice(name: string): Omit<Dice, "id"> {
  return { name, enabled: true, roll: { type: "range", min: 1, max: 20 }, position: "USER_BOTTOM", tag: DEFAULT_TAG, outcomes: [] };
}

/** The App's export file (`ExportData`): one dice is exported as an object, several as an array. */
export function diceExportJson(dice: ReadonlyArray<Dice>): string {
  return JSON.stringify({ version: 1, type: "dice", data: dice.length === 1 ? dice[0] : dice }, null, 2);
}

export function diceExportFileName(dice: ReadonlyArray<Dice>): string {
  const single = dice.length === 1 ? dice[0].name?.trim() : "";
  return `${single || "dice"}.json`;
}

/** One dice result frozen on a user message (`DiceResult`); `text` empty means nothing was added that turn. */
export interface DiceResult {
  id: string;
  name: string;
  /** The numbered tag (`dice_1` when several selected dice share `dice`). */
  tag: string;
  position: DicePosition;
  roll: string;
  value: number;
  faces?: number[];
  label?: string;
  text?: string;
}

/** The results the server stored on a user message (`DiceRecord`, metadata key `dice`), or null when it has none. */
export function diceResultsOfParts(parts: ReadonlyArray<{ metadata?: Record<string, unknown> | null }>): DiceResult[] | null {
  for (const part of parts) {
    const record = part.metadata?.dice;
    if (!record || typeof record !== "object") continue;
    const results = (record as { results?: unknown }).results;
    if (!Array.isArray(results)) continue;
    return results.filter(
      (item): item is DiceResult =>
        Boolean(item && typeof item === "object" && typeof item.tag === "string" && typeof item.value === "number"),
    );
  }
  return null;
}

/** `2d6+3 = 4 + 5 + 3 = 12`; a range roll is `1–20 → 17`. */
export function diceRollDetail(result: DiceResult): string {
  const faces = result.faces ?? [];
  if (faces.length === 0) return `${result.roll} → ${result.value}`;
  const modifier = result.value - faces.reduce((sum, face) => sum + face, 0);
  const terms = faces.map(String);
  if (modifier > 0) terms.push(String(modifier));
  if (modifier < 0) terms.push(`(${modifier})`);
  return `${result.roll} = ${terms.join(" + ")} = ${result.value}`;
}
