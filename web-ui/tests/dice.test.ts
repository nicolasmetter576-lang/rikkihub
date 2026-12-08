import assert from "node:assert/strict";
import test from "node:test";

import enInput from "../app/locales/en-US/input.json";
import enMessage from "../app/locales/en-US/message.json";
import zhInput from "../app/locales/zh-CN/input.json";
import zhMessage from "../app/locales/zh-CN/message.json";
import enTavern from "../app/overlay/locales/en-US/tavern.json";
import zhTavern from "../app/overlay/locales/zh-CN/tavern.json";
import {
  DICE_POSITIONS,
  canonicalDiceJson,
  diceExportJson,
  diceResultsOfParts,
  diceRollDetail,
  isValidTag,
  nextOutcome,
  outcomeProbabilities,
  parseExpression,
  rollBounds,
  testRoll,
  validateDice,
} from "../app/overlay/lib/dice";
import type { Dice } from "../app/overlay/types/settings";

const dice = (over: Partial<Dice> = {}): Dice => ({ id: "d", ...over });

test("tags follow the App's rule: letter or _ first, CJK allowed, no spaces", () => {
  for (const tag of ["dice", "_x", "骰子", "a.b-c_1"]) assert.equal(isValidTag(tag), true, tag);
  for (const tag of ["", "1a", "-a", ".a", "a b", "a<b", "x".repeat(65)]) assert.equal(isValidTag(tag), false, tag);
});

test("expressions parse like DiceRules.parseExpression", () => {
  assert.deepEqual(parseExpression("2d6+3"), { type: "expression", count: 2, sides: 6, modifier: 3 });
  assert.deepEqual(parseExpression(" d20 "), { type: "expression", count: 1, sides: 20, modifier: 0 });
  assert.deepEqual(parseExpression("3D6 - 1"), { type: "expression", count: 3, sides: 6, modifier: -1 });
  for (const text of ["", "2d", "d", "2x6", "2d6+", "2d6*2", "99999999999d6"]) assert.equal(parseExpression(text), null, text);
});

test("validation reports each broken outcome, overlaps against the earlier one", () => {
  const problems = validateDice(
    dice({
      roll: { type: "range", min: 1, max: 20 },
      outcomes: [
        { from: 1, to: 10 },
        { from: 10, to: 12 },
        { from: 15, to: 25 },
        { from: 9, to: 3 },
      ],
    }),
  );
  assert.deepEqual(problems, [
    { kind: "out_of_range", index: 2 },
    { kind: "out_of_range", index: 3 },
    { kind: "overlap", index: 1, other: 0 },
  ]);
  assert.deepEqual(validateDice(dice({ tag: "1x", roll: { type: "expression", count: 101, sides: 6 } })), [
    { kind: "invalid_tag" },
    { kind: "invalid_roll" },
  ]);
  assert.deepEqual(validateDice(dice({ outcomes: Array.from({ length: 101 }, (_, i) => ({ from: i, to: i })) })).at(0), {
    kind: "too_many_outcomes",
  });
});

test("probabilities are exact for sums of dice and clip outcomes to the range", () => {
  const roll = { type: "expression" as const, count: 2, sides: 6, modifier: 0 };
  assert.deepEqual(rollBounds(roll), [2, 12]);
  const [seven, low, outside, all] = outcomeProbabilities(roll, [
    { from: 7, to: 7 },
    { from: 2, to: 3 },
    { from: 13, to: 20 },
    { from: 0, to: 99 },
  ]);
  assert.ok(Math.abs(seven - 6 / 36) < 1e-12);
  assert.ok(Math.abs(low - 3 / 36) < 1e-12);
  assert.equal(outside, 0);
  assert.ok(Math.abs(all - 1) < 1e-9);
  // the largest expression the editor allows stays fast and normalized
  const big = outcomeProbabilities({ type: "expression", count: 100, sides: 1000 }, [{ from: 100, to: 100_000 }]);
  assert.ok(Math.abs(big[0] - 1) < 1e-6);
});

test("a test roll lands in the outcome that covers it; gaps give none", () => {
  const sequence = [0, 0.999];
  const pick = () => sequence.shift() ?? 0;
  const d = dice({ roll: { type: "expression", count: 2, sides: 6, modifier: 1 }, outcomes: [{ from: 3, to: 3, label: "low", prompt: "x" }] });
  const rolled = testRoll(d, pick);
  assert.deepEqual(rolled.faces, [1, 6]);
  assert.equal(rolled.value, 8);
  assert.equal(rolled.outcome, null);
  assert.equal(testRoll(d, () => 0).outcome?.label, "low");
});

test("a new outcome starts after the last one, like the App editor", () => {
  assert.deepEqual(nextOutcome(dice({ roll: { type: "range", min: 1, max: 20 } })), { from: 1, to: 20, label: "", prompt: "" });
  assert.deepEqual(nextOutcome(dice({ roll: { type: "range", min: 1, max: 20 }, outcomes: [{ from: 1, to: 5 }] })).from, 6);
  assert.deepEqual(nextOutcome(dice({ roll: { type: "range", min: 1, max: 20 }, outcomes: [{ from: 1, to: 20 }] })), {
    from: 21,
    to: 21,
    label: "",
    prompt: "",
  });
});

test("the same dice compares equal whether or not defaults were written out", () => {
  const sparse = dice({ name: "Fate", roll: { type: "expression", count: 1, sides: 20 }, outcomes: [{ from: 1, to: 5 }] });
  const full: Dice = {
    outcomes: [{ to: 5, from: 1, prompt: "", label: "" }],
    tag: "dice",
    position: "USER_BOTTOM",
    roll: { modifier: 0, sides: 20, count: 1, type: "expression" },
    enabled: true,
    name: "Fate",
    id: "d",
  };
  assert.equal(canonicalDiceJson(sparse), canonicalDiceJson(full));
  assert.notEqual(canonicalDiceJson(sparse), canonicalDiceJson({ ...full, enabled: false }));
});

test("export uses the App's ExportData envelope: one dice as an object, several as an array", () => {
  assert.deepEqual(JSON.parse(diceExportJson([dice({ name: "a" })])), { version: 1, type: "dice", data: { id: "d", name: "a" } });
  assert.equal(Array.isArray(JSON.parse(diceExportJson([dice(), dice({ id: "e" })])).data), true);
});

test("results are read from the first part carrying the dice record", () => {
  const result = { id: "d", name: "Fate", tag: "dice_2", position: "USER_TOP", roll: "2d6+3", value: 12, faces: [4, 5], text: "x" };
  const parts = [{ metadata: null }, { metadata: { other: 1 } }, { metadata: { dice: { v: 1, results: [result, { junk: true }] } } }];
  assert.deepEqual(diceResultsOfParts(parts), [result]);
  assert.equal(diceResultsOfParts([{ metadata: { dice: "nope" } }]), null);
  assert.equal(diceRollDetail(result as never), "2d6+3 = 4 + 5 + 3 = 12");
  assert.equal(diceRollDetail({ ...result, roll: "1–20", faces: [], value: 7 } as never), "1–20 → 7");
  assert.equal(diceRollDetail({ ...result, roll: "2d6-1", faces: [1, 2], value: 2 } as never), "2d6-1 = 1 + 2 + (-1) = 2");
});

test("every insert position has a label in the editor, the picker and the result chip", () => {
  const editorKey = (position: string) =>
    "position" + position.toLowerCase().replace(/(^|_)([a-z])/g, (_, __, c: string) => c.toUpperCase());
  for (const position of DICE_POSITIONS) {
    for (const [tavern, input, message] of [[enTavern, enInput, enMessage], [zhTavern, zhInput, zhMessage]] as const) {
      assert.ok((tavern.dice as Record<string, string>)[editorKey(position)], `editor ${position}`);
      assert.ok((input.injection as Record<string, string>)[`dice_position_${position}`], `picker ${position}`);
      assert.ok((message.dice as Record<string, string>)[`position_${position}`], `chip ${position}`);
    }
  }
  assert.deepEqual([...DICE_POSITIONS].sort(), ["SYSTEM_END", "SYSTEM_TOP", "USER_BOTTOM", "USER_TOP"]);
});
