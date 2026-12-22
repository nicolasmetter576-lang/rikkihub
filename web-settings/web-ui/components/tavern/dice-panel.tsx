import * as React from "react";

import { ChevronDown, ChevronUp, Dices, Download, Plus, Trash2, Upload } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Dialog, DialogContent, DialogFooter, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { Input } from "~/components/ui/input";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import api from "~/services/api";
import {
  DICE_POSITIONS,
  MAX_COUNT,
  MAX_MODIFIER,
  MAX_OUTCOMES,
  MAX_RANGE_SPAN,
  MAX_SIDES,
  diceEnabled,
  diceExportFileName,
  diceExportJson,
  dicePosition,
  diceRoll,
  diceTag,
  canonicalDiceJson,
  formatRoll,
  isValidRoll,
  newDice,
  nextOutcome,
  outcomeProbabilities,
  parseExpression,
  rollBounds,
  testRoll,
  validateDice,
  type DiceProblem,
} from "../../lib/dice";
import { queueSetting, useSettingsDraft } from "../../hooks/use-settings-draft";
import { readJsonFile } from "../../lib/lorebook-files";
import type { Dice, DicePosition, DiceRoll } from "../../types/settings";
import { ConfirmDeleteDialog, reportSettingsError } from "../settings/settings-ui";
import { Chip, ChipRow, FieldLabel, Hint } from "./tavern-ui";

type Translate = (key: string, options?: Record<string, unknown>) => string;

/**
 * The dice library. Each send rolls the selected dice; the list order is their priority. Edits are checked with
 * the App's rules and saved when the dice is valid, as the App's editor does.
 */
export function DicePanel({ dice }: { dice: Dice[] }) {
  const { t } = useTranslation("tavern");
  const fileInput = React.useRef<HTMLInputElement>(null);
  const [busy, setBusy] = React.useState(false);
  const [deleting, setDeleting] = React.useState<Dice | null>(null);
  const [deleteBusy, setDeleteBusy] = React.useState(false);
  const [exporting, setExporting] = React.useState(false);

  const move = async (index: number, offset: number) => {
    const ids = dice.map((item) => item.id);
    const [moved] = ids.splice(index, 1);
    ids.splice(index + offset, 0, moved);
    try {
      await api.put("dice/order", { ids });
    } catch (error) {
      reportSettingsError(error, t("common.saveFailed"));
    }
  };

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-end gap-2">
        <Button type="button" size="sm" variant="ghost" className="mr-auto" disabled={dice.length === 0} onClick={() => setExporting(true)}>
          <Download className="size-4" />
          {t("dice.export")}
        </Button>
        <div className="flex flex-wrap items-center gap-2">
          <Button type="button" size="sm" variant="outline" disabled={busy} onClick={() => fileInput.current?.click()}>
            <Upload className="size-4" />
            {t("dice.import")}
          </Button>
          <Button
            type="button"
            size="sm"
            disabled={busy}
            onClick={async () => {
              setBusy(true);
              try {
                await api.post("dice", newDice(t("dice.newName")));
                toast.success(t("common.created"));
              } catch (error) {
                reportSettingsError(error, t("common.createFailed"));
              } finally {
                setBusy(false);
              }
            }}
          >
            <Plus className="size-4" />
            {t("dice.add")}
          </Button>
        </div>
        <input
          ref={fileInput}
          type="file"
          accept=".json,application/json"
          className="hidden"
          data-testid="dice-import"
          onChange={async (event) => {
            const file = event.target.files?.[0];
            event.target.value = "";
            if (!file) return;
            setBusy(true);
            try {
              const imported = await api.post<Dice[]>("dice/import", await readJsonFile(file));
              toast.success(t("dice.imported", { p1: imported.length }));
            } catch (error) {
              reportSettingsError(error, t("dice.importFailed"));
            } finally {
              setBusy(false);
            }
          }}
        />
      </div>
      {dice.length === 0 ? (
        <p className="rounded-xl border border-dashed px-4 py-8 text-center text-sm text-muted-foreground">{t("dice.empty")}</p>
      ) : (
        dice.map((item, index) => (
          <DiceCard
            key={item.id}
            dice={item}
            onMoveUp={index > 0 ? () => void move(index, -1) : undefined}
            onMoveDown={index < dice.length - 1 ? () => void move(index, 1) : undefined}
            onDelete={setDeleting}
          />
        ))
      )}
      <ConfirmDeleteDialog
        open={deleting !== null}
        onOpenChange={(open) => {
          if (!open) setDeleting(null);
        }}
        title={t("dice.deleteTitle")}
        description={t("dice.deleteMessage", { p1: deleting?.name || t("dice.unnamed") })}
        loading={deleteBusy}
        onConfirm={async () => {
          if (!deleting) return;
          setDeleteBusy(true);
          try {
            await queueSetting(`dice:${deleting.id}`, () => api.delete(`dice/${deleting.id}`));
            toast.success(t("common.deleted"));
            setDeleting(null);
          } catch (error) {
            reportSettingsError(error, t("common.deleteFailed"));
          } finally {
            setDeleteBusy(false);
          }
        }}
      />
      {exporting ? <DiceExportDialog dice={dice} onClose={() => setExporting(false)} /> : null}
    </div>
  );
}

function DiceExportDialog({ dice, onClose }: { dice: Dice[]; onClose: () => void }) {
  const { t } = useTranslation("tavern");
  const [selected, setSelected] = React.useState<ReadonlySet<string>>(() => new Set(dice.map((item) => item.id)));
  const chosen = dice.filter((item) => selected.has(item.id));
  return (
    <Dialog open onOpenChange={(open) => (open ? undefined : onClose())}>
      <DialogContent className="max-h-[85vh] overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{t("dice.exportTitle")}</DialogTitle>
        </DialogHeader>
        <div className="flex flex-col gap-2">
          {dice.map((item) => (
            <label key={item.id} className="flex items-center gap-2 text-sm">
              <Checkbox
                checked={selected.has(item.id)}
                onCheckedChange={(checked) =>
                  setSelected((current) => {
                    const next = new Set(current);
                    if (checked === true) next.add(item.id);
                    else next.delete(item.id);
                    return next;
                  })
                }
              />
              <span className="truncate">{item.name || t("dice.unnamed")}</span>
            </label>
          ))}
        </div>
        <DialogFooter>
          <Button
            type="button"
            disabled={chosen.length === 0}
            onClick={() => {
              const blob = new Blob([diceExportJson(chosen)], { type: "application/json" });
              const url = URL.createObjectURL(blob);
              const link = document.createElement("a");
              link.href = url;
              link.download = diceExportFileName(chosen).replace(/[\\/:*?"<>|]/g, "_");
              document.body.appendChild(link);
              link.click();
              link.remove();
              setTimeout(() => URL.revokeObjectURL(url), 1000);
              onClose();
            }}
          >
            {t("dice.export")}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function DiceCard({
  dice,
  onMoveUp,
  onMoveDown,
  onDelete,
}: {
  dice: Dice;
  onMoveUp?: () => void;
  onMoveDown?: () => void;
  onDelete: (item: Dice) => void;
}) {
  const { t } = useTranslation("tavern");
  const [expanded, setExpanded] = React.useState(false);
  const key = `dice:${dice.id}`;
  const [edit, setEdit] = useSettingsDraft<DiceEdit | undefined>(key, undefined);
  const pending = React.useRef<{ timer: ReturnType<typeof setTimeout>; flush: () => void } | null>(null);
  const stored = edit?.value ?? dice;
  const confirmed = edit?.confirmed.length ? edit.confirmed : [canonicalDiceJson(dice)];
  const title = stored.name?.trim() ? stored.name : t("dice.unnamed");
  const summary = [
    formatRoll(diceRoll(stored)),
    t(positionKey(dicePosition(stored))),
    t("dice.outcomesCount", { p1: stored.outcomes?.length ?? 0 }),
  ].join(" · ");

  // A PUT replaces the whole dice, including its enabled state. Keep the last valid value separate
  // from unfinished inputs so toggling the switch cannot overwrite a new name or submit invalid text.
  const submit = (value: Dice) => {
    setEdit((current) => current && current.value === value ? { ...current, status: "saving" } : current);
    void queueSetting(key, () => api.put<Dice>(`dice/${dice.id}`, value)).then(
      (saved) => setEdit((current) => {
        if (!current) return current;
        // The settings stream can still be showing an earlier successful PUT.
        const confirmed = [...current.confirmed, canonicalDiceJson(saved)];
        return current.value === value
          ? { ...current, value: saved, status: "saved", confirmed }
          : { ...current, confirmed };
      }),
      (error: unknown) => {
        setEdit((current) => current && current.value === value ? { ...current, status: "failed" } : current);
        reportSettingsError(error, t("common.saveFailed"));
      },
    );
  };

  React.useEffect(() => () => pending.current?.flush(), []);
  React.useEffect(() => {
    if (edit?.status !== "saved" || edit.incomplete) return;
    const remote = canonicalDiceJson(dice);
    if (remote === canonicalDiceJson(edit.value)) {
      if (!expanded) setEdit(undefined);
      else if (edit.confirmed.length) setEdit({ ...edit, confirmed: [] });
    } else if (!edit.confirmed.includes(remote)) {
      setEdit(undefined);
    }
  }, [dice, edit, expanded, setEdit]);

  const change = (draft: DiceDraft) => {
    const value = diceOf(stored, draft);
    if (problemsOf(value).length > 0) {
      setEdit({ confirmed, value: stored, status: edit?.status ?? "saved", draft, incomplete: true });
      return;
    }
    if (pending.current) clearTimeout(pending.current.timer);
    setEdit({ confirmed, value, draft, status: "typing" });
    const flush = () => {
      clearTimeout(pending.current!.timer);
      pending.current = null;
      submit(value);
    };
    pending.current = { timer: setTimeout(flush, 400), flush };
  };

  return (
    <div className="rounded-xl border" data-dice={dice.id}>
      <div className="flex items-center gap-2 px-3 py-2">
        <button type="button" aria-expanded={expanded} className="min-w-0 flex-1 text-left" onClick={() => {
          if (expanded) pending.current?.flush();
          setExpanded(!expanded);
        }}>
          <p className="truncate font-medium">{title}</p>
          <p className="truncate text-xs text-muted-foreground">{summary}</p>
        </button>
        <Switch
          checked={diceEnabled(stored)}
          aria-label={`${t("common.enabled")} ${title}`}
          onCheckedChange={(enabled) => {
            if (pending.current) clearTimeout(pending.current.timer);
            pending.current = null;
            const value = { ...stored, enabled };
            setEdit({
              confirmed, value, draft: edit?.draft ?? draftOf(stored),
              incomplete: edit?.incomplete, status: "saving",
            });
            submit(value);
          }}
        />
        <Button type="button" size="icon-sm" variant="ghost" aria-label={`${t("layout.moveUp")} ${title}`} disabled={!onMoveUp} onClick={onMoveUp}>
          <ChevronUp className="size-4" />
        </Button>
        <Button type="button" size="icon-sm" variant="ghost" aria-label={`${t("layout.moveDown")} ${title}`} disabled={!onMoveDown} onClick={onMoveDown}>
          <ChevronDown className="size-4" />
        </Button>
      </div>
      {edit?.status === "failed" && (
        <div role="alert" className="flex flex-wrap items-center gap-2 px-3 pb-2 text-sm">
          {t("common.unsaved")}
          <Button type="button" variant="outline" size="sm" onClick={() => submit(stored)}>{t("common.retry")}</Button>
        </div>
      )}
      {edit?.incomplete && !expanded && <p role="status" className="px-3 pb-2 text-xs text-destructive">{t("dice.incomplete")}</p>}
      {expanded ? (
        <div role="group" aria-label={title} className="flex flex-col gap-4 px-3 pb-3">
          <DiceEditor dice={stored} draft={edit?.draft ?? draftOf(dice)} onChange={change} />
          <div>
            <Button type="button" size="sm" variant="ghost" className="text-destructive hover:text-destructive"
              aria-label={`${t("dice.delete")} ${title}`} onClick={() => {
                pending.current?.flush();
                onDelete(stored);
              }}>
              <Trash2 className="size-4" />
              {t("dice.delete")}
            </Button>
          </div>
        </div>
      ) : null}
    </div>
  );
}

interface DiceEdit {
  confirmed: string[];
  draft: DiceDraft;
  value: Dice;
  status: "typing" | "saving" | "failed" | "saved";
  incomplete?: boolean;
}

interface OutcomeDraft {
  key: number;
  from: string;
  to: string;
  label: string;
  prompt: string;
}

interface DiceDraft {
  name: string;
  type: DiceRoll["type"];
  expression: string;
  min: string;
  max: string;
  position: DicePosition;
  tag: string;
  outcomes: OutcomeDraft[];
}

function draftOf(dice: Dice): DiceDraft {
  const roll = diceRoll(dice);
  return {
    name: dice.name ?? "",
    type: roll.type,
    expression: roll.type === "expression" ? formatRoll(roll) : "1d20",
    min: roll.type === "range" ? String(roll.min) : "1",
    max: roll.type === "range" ? String(roll.max) : "20",
    position: dicePosition(dice),
    tag: diceTag(dice),
    outcomes: (dice.outcomes ?? []).map((outcome, index) => ({
      key: index,
      from: String(outcome.from),
      to: String(outcome.to),
      label: outcome.label ?? "",
      prompt: outcome.prompt ?? "",
    })),
  };
}

const INTEGER = /^\s*-?\d{1,9}\s*$/;

/** The dice the draft describes; numbers that are not whole numbers come back as NaN and are reported. */
function diceOf(stored: Dice, draft: DiceDraft): Dice {
  const number = (text: string) => (INTEGER.test(text) ? Number(text) : Number.NaN);
  const roll: DiceRoll =
    draft.type === "expression"
      ? (parseExpression(draft.expression) ?? { type: "expression", count: Number.NaN, sides: Number.NaN, modifier: 0 })
      : { type: "range", min: number(draft.min), max: number(draft.max) };
  return {
    ...stored,
    name: draft.name,
    roll,
    position: draft.position,
    tag: draft.tag,
    outcomes: draft.outcomes.map((outcome) => ({
      from: number(outcome.from),
      to: number(outcome.to),
      label: outcome.label,
      prompt: outcome.prompt,
    })),
  };
}

/** The rule problems plus outcomes whose numbers are not whole numbers. */
function problemsOf(dice: Dice): DiceProblem[] {
  const problems = validateDice(dice);
  (dice.outcomes ?? []).forEach((outcome, index) => {
    const broken = !Number.isInteger(outcome.from) || !Number.isInteger(outcome.to);
    if (broken && !problems.some((problem) => problem.kind === "out_of_range" && problem.index === index)) {
      problems.push({ kind: "out_of_range", index });
    }
  });
  return problems;
}

function DiceEditor({ dice, draft, onChange }: { dice: Dice; draft: DiceDraft; onChange: (draft: DiceDraft) => void }) {
  const { t } = useTranslation("tavern");
  const parsed = React.useMemo(() => diceOf(dice, draft), [dice, draft]);
  const problems = React.useMemo(() => problemsOf(parsed), [parsed]);
  const valid = problems.length === 0;
  const roll = diceRoll(parsed);
  const rollValid = isValidRoll(roll);
  const probabilities = React.useMemo(() => outcomeProbabilities(roll, parsed.outcomes ?? []), [roll, parsed.outcomes]);
  const [rolled, setRolled] = React.useState<ReturnType<typeof testRoll> | null>(null);

  const update = (change: Partial<DiceDraft>) => onChange({ ...draft, ...change });
  const updateOutcome = (key: number, change: Partial<OutcomeDraft>) =>
    update({ outcomes: draft.outcomes.map((outcome) => (outcome.key === key ? { ...outcome, ...change } : outcome)) });

  const rollHint = rollValid
    ? t("dice.rollBounds", { p1: rollBounds(roll)[0], p2: rollBounds(roll)[1] })
    : draft.type === "expression"
      ? t("dice.expressionInvalid", { p1: MAX_COUNT, p2: MAX_SIDES, p3: MAX_MODIFIER })
      : t("dice.rangeInvalid", { p1: MAX_RANGE_SPAN });

  return (
    <div className="flex flex-col gap-4">
      {!valid ? <p className="text-sm text-destructive">{t("dice.unsaved")}</p> : null}
      <label className="flex flex-col gap-1">
        <FieldLabel>{t("dice.name")}</FieldLabel>
        <Input value={draft.name} onChange={(event) => update({ name: event.target.value })} />
      </label>

      <div className="flex flex-col gap-2">
        <FieldLabel>{t("dice.type")}</FieldLabel>
        <ChipRow label={t("dice.type")}>
          <Chip selected={draft.type === "range"} onClick={() => update({ type: "range" })}>
            {t("dice.typeRange")}
          </Chip>
          <Chip selected={draft.type === "expression"} onClick={() => update({ type: "expression" })}>
            {t("dice.typeExpression")}
          </Chip>
        </ChipRow>
        {draft.type === "expression" ? (
          <Input
            aria-label={t("dice.typeExpression")}
            value={draft.expression}
            placeholder="2d6+3"
            aria-invalid={!rollValid}
            onChange={(event) => update({ expression: event.target.value })}
          />
        ) : (
          <div className="grid grid-cols-2 gap-2">
            <label className="flex flex-col gap-1">
              <FieldLabel>{t("dice.min")}</FieldLabel>
              <Input inputMode="numeric" value={draft.min} aria-invalid={!rollValid} onChange={(event) => update({ min: event.target.value })} />
            </label>
            <label className="flex flex-col gap-1">
              <FieldLabel>{t("dice.max")}</FieldLabel>
              <Input inputMode="numeric" value={draft.max} aria-invalid={!rollValid} onChange={(event) => update({ max: event.target.value })} />
            </label>
          </div>
        )}
        <p className={rollValid ? "text-xs text-muted-foreground" : "text-xs text-destructive"}>{rollHint}</p>
      </div>

      <div className="flex flex-col gap-2">
        <FieldLabel>{t("dice.position")}</FieldLabel>
        <ChipRow label={t("dice.position")}>
          {DICE_POSITIONS.map((position) => (
            <Chip key={position} selected={draft.position === position} onClick={() => update({ position })}>
              {t(positionKey(position))}
            </Chip>
          ))}
        </ChipRow>
        {draft.position === "SYSTEM_TOP" ? <Hint>{t("dice.systemTopHint")}</Hint> : null}
        {draft.position === "SYSTEM_END" ? <Hint>{t("dice.systemEndHint")}</Hint> : null}
      </div>

      <label className="flex flex-col gap-1">
        <FieldLabel>{t("dice.tag")}</FieldLabel>
        <Input
          value={draft.tag}
          aria-invalid={problems.some((problem) => problem.kind === "invalid_tag")}
          onChange={(event) => update({ tag: event.target.value })}
        />
        <Hint>{t("dice.tagHint")}</Hint>
      </label>

      <div className="flex flex-col gap-2">
        <div className="flex items-center justify-between gap-2">
          <FieldLabel>{t("dice.outcomes")}</FieldLabel>
          <Button type="button" size="sm" variant="outline" disabled={!valid} onClick={() => setRolled(testRoll(parsed))}>
            <Dices className="size-4" />
            {t("dice.testRoll")}
          </Button>
        </div>
        {rolled ? (
          <p className="rounded-lg bg-muted px-3 py-2 text-sm">
            {t("dice.testResult", { p1: rolled.value })}
            {rolled.faces.length > 1 ? ` (${rolled.faces.join(" + ")})` : ""}
            {" · "}
            {rolled.outcome && rolled.outcome.prompt?.trim()
              ? rolled.outcome.label || t("dice.outcomeUnnamed")
              : t("dice.nothing")}
          </p>
        ) : null}
        {draft.outcomes.length === 0 ? <Hint>{t("dice.outcomesEmpty")}</Hint> : null}
        {draft.outcomes.map((outcome, index) => (
          <OutcomeCard
            key={outcome.key}
            index={index}
            outcome={outcome}
            problem={outcomeProblem(problems, index, t)}
            probability={probabilities[index] ?? 0}
            onChange={(change) => updateOutcome(outcome.key, change)}
            onDelete={() =>
              update({ outcomes: draft.outcomes.filter((item) => item.key !== outcome.key) })
            }
          />
        ))}
        {problems.some((problem) => problem.kind === "too_many_outcomes") ? (
          <p className="text-xs text-destructive">{t("dice.tooManyOutcomes", { p1: MAX_OUTCOMES })}</p>
        ) : null}
        <div>
          <Button
            type="button"
            size="sm"
            variant="outline"
            onClick={() => {
              const next = nextOutcome(parsed);
              const key = Math.max(-1, ...draft.outcomes.map((item) => item.key)) + 1;
              update({ outcomes: [...draft.outcomes, { key, from: String(next.from), to: String(next.to), label: "", prompt: "" }] });
            }}
          >
            <Plus className="size-4" />
            {t("dice.addOutcome")}
          </Button>
        </div>
      </div>
    </div>
  );
}

function OutcomeCard({
  index,
  outcome,
  problem,
  probability,
  onChange,
  onDelete,
}: {
  index: number;
  outcome: OutcomeDraft;
  problem: string | null;
  probability: number;
  onChange: (change: Partial<OutcomeDraft>) => void;
  onDelete: () => void;
}) {
  const { t } = useTranslation("tavern");
  return (
    <div role="group" aria-label={t("dice.outcome", { index: index + 1 })}
      className="flex flex-col gap-2 border-t pt-3" data-dice-outcome={index}>
      <div className="flex items-end gap-2">
        <label className="flex flex-1 flex-col gap-1">
          <FieldLabel>{t("dice.from")}</FieldLabel>
          <Input inputMode="numeric" value={outcome.from} aria-invalid={problem !== null} onChange={(event) => onChange({ from: event.target.value })} />
        </label>
        <label className="flex flex-1 flex-col gap-1">
          <FieldLabel>{t("dice.to")}</FieldLabel>
          <Input inputMode="numeric" value={outcome.to} aria-invalid={problem !== null} onChange={(event) => onChange({ to: event.target.value })} />
        </label>
        <Button type="button" size="icon-sm" variant="ghost" className="text-destructive hover:text-destructive" aria-label={t("dice.deleteOutcome", { index: index + 1 })} onClick={onDelete}>
          <Trash2 className="size-4" />
        </Button>
      </div>
      {problem ? (
        <p className="text-xs text-destructive">{problem}</p>
      ) : (
        <p className="text-xs text-muted-foreground">{t("dice.probability", { p1: formatPercent(probability) })}</p>
      )}
      <Input aria-label={t("dice.outcomeLabel")} placeholder={t("dice.outcomeLabel")} value={outcome.label} onChange={(event) => onChange({ label: event.target.value })} />
      <Textarea
        rows={3}
        aria-label={t("dice.outcomePromptHint")}
        placeholder={t("dice.outcomePromptHint")}
        value={outcome.prompt}
        onChange={(event) => onChange({ prompt: event.target.value })}
      />
    </div>
  );
}

function outcomeProblem(problems: DiceProblem[], index: number, t: Translate): string | null {
  for (const problem of problems) {
    if (problem.kind === "out_of_range" && problem.index === index) return t("dice.outOfRange");
    if (problem.kind === "overlap" && problem.index === index) return t("dice.overlap", { p1: problem.other + 1 });
  }
  return null;
}

const POSITION_KEYS: Record<DicePosition, string> = {
  SYSTEM_TOP: "dice.positionSystemTop",
  SYSTEM_END: "dice.positionSystemEnd",
  USER_TOP: "dice.positionUserTop",
  USER_BOTTOM: "dice.positionUserBottom",
};

function positionKey(position: DicePosition): string {
  return POSITION_KEYS[position];
}

function formatPercent(value: number): string {
  const percent = value * 100;
  if (percent === 0 || percent === 100) return `${percent}%`;
  if (percent < 0.01) return "<0.01%";
  return `${percent.toFixed(percent < 1 ? 2 : 1)}%`;
}
