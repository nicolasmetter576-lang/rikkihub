import { shiftInsertUndos } from "~/lib/draft-insertion";
import type { Draft } from "~/stores/slices/types";
import type { UIMessagePart } from "~/types";

/** 读回复时对一段原话写下的批注。发送时合成普通引用文字，消息结构里没有它。 */
export interface ReplyNote {
  id: string;
  message: string;
  /** 所在消息在对话里的位置，只用来排先后。 */
  row: number;
  /** 第几段正文，以及这段显示文字里的起点。对不上时按 text 重新找。 */
  part: number;
  start: number;
  text: string;
  quote: string;
  /** 同样的字在回复里不止一处时，所在的整句或表格里的整行，选中的字加粗。 */
  context?: string;
  note: string;
}

export function inReadingOrder(notes: readonly ReplyNote[]): ReplyNote[] {
  return [...notes].sort((a, b) => a.row - b.row || a.part - b.part || a.start - b.start);
}

/** 发给模型的文字：每条先引原话，再写意见。和手机端 ReplyNote.kt 保持一致。 */
export function noteText(notes: readonly ReplyNote[]): string {
  return inReadingOrder(notes).map(note => {
    const quoted = note.context ? `${note.quote}\n(${note.context})` : note.quote;
    return quoted.split("\n").map(line => "> " + line).join("\n") + "\n\n" + note.note;
  }).join("\n\n");
}

/** 命令行对话里 `/` 和 `!` 开头的是命令，要单独发送，批注留到下一条。 */
export function holdsNotes(text: string, cli: boolean): boolean {
  return cli && /^\s*(!|\/\S)/.test(text);
}

export function draftWithNotes(draft: Draft): Draft {
  const { notes, ...rest } = draft;
  if (!notes?.length) return draft;
  const typed = draft.text.trim() ? draft.text : "";
  const lead = noteText(notes) + (typed && "\n\n");
  return {
    ...rest,
    text: lead + typed,
    insertUndos: typed && draft.insertUndos ? shiftInsertUndos(draft.insertUndos, 0, 0, lead.length) : undefined,
    suggestionUndo: undefined,
  };
}

export function partsWithNotes(notes: readonly ReplyNote[], parts: UIMessagePart[]): UIMessagePart[] {
  const lead = noteText(notes);
  const [first, ...rest] = parts;
  return first?.type === "text"
    ? [{ ...first, text: lead + "\n\n" + first.text }, ...rest]
    : [{ type: "text", text: lead }, ...parts];
}

const SENTENCE_LIMIT = 600;

/** 选区所在的整句。选的就是整句、跨句，或者句子太长时没有。 */
export function sentenceAround(text: string, start: number, end: number): [number, number] | undefined {
  const ends = (at: number) => "。！？；!?\n".includes(text[at]) || (text[at] === "." && (at + 1 === text.length || /\s/.test(text[at + 1])));
  for (let at = start; at < end - 1; at++) if (ends(at)) return undefined;
  let from = start, to = end;
  while (from > 0 && !ends(from - 1)) from--;
  while (to < text.length && !ends(to - 1)) to++;
  while (from < start && /\s/.test(text[from])) from++;
  while (to > end && /\s/.test(text[to - 1])) to--;
  return to - from > end - start + 1 && to - from <= SENTENCE_LIMIT ? [from, to] : undefined;
}

/** 选中的本来就是目标语言时改译成英文，免得原样返回。 */
export function translationTarget(text: string, preferred: string): string {
  const letters = text.match(/\p{L}/gu) ?? [];
  const mostly = (script: RegExp) => letters.filter(letter => script.test(letter)).length * 2 > letters.length;
  const kana = /[\p{Script=Hiragana}\p{Script=Katakana}]/u.test(text);
  const language = preferred.toLowerCase().split("-")[0];
  const same = language === "zh" ? !kana && mostly(/\p{Script=Han}/u)
    : language === "ja" ? kana && mostly(/[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}]/u)
    : language === "ko" ? mostly(/\p{Script=Hangul}/u) : false;
  return same ? "en" : preferred;
}
