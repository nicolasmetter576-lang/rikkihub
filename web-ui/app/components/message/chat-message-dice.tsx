import * as React from "react";

import { LoaderCircle } from "lucide-react";
import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import { Popover, PopoverContent, PopoverTitle, PopoverTrigger } from "~/components/ui/popover";
import { diceRollDetail, type DiceResult } from "@overlay/lib/dice";

/**
 * The dice rolled for a user message: one chip per dice ("🎲 name · value · outcome"). Clicking opens the details:
 * each roll, and the exact text sent inside its tag. The latest user message can be rerolled, which rolls every
 * selected dice again as a new branch of the message and regenerates the reply.
 */
export function DiceBar({
  results,
  onReroll,
}: {
  results: DiceResult[];
  onReroll?: () => Promise<void>;
}) {
  const { t } = useTranslation("message");
  const [rerolling, setRerolling] = React.useState(false);
  const [open, setOpen] = React.useState(false);
  const chip = (result: DiceResult) =>
    [result.name.trim() || t("dice.unnamed"), String(result.value), result.text ? (result.label ?? "") : t("dice.nothing")]
      .filter((part) => part.trim().length > 0)
      .join(" · ");
  return (
    <Popover open={open} onOpenChange={setOpen}>
      <PopoverTrigger asChild>
        <div className="flex flex-wrap justify-end gap-1.5" data-testid="dice-bar">
          {results.map((result, index) => (
            <button
              key={`${result.id}-${index}`}
              type="button"
              className="rounded-md bg-muted px-2.5 py-1 text-xs text-foreground/80 transition hover:bg-accent"
            >
              🎲 {chip(result)}
            </button>
          ))}
        </div>
      </PopoverTrigger>
      <PopoverContent side="top" align="end" className="w-[min(92vw,24rem)] space-y-2 p-3">
        <PopoverTitle className="text-sm">{t("dice.title")}</PopoverTitle>
        <ul className="max-h-80 space-y-2 overflow-y-auto">
          {results.map((result, index) => (
            <li key={`${result.id}-${index}`} className="space-y-1 rounded-lg bg-muted/60 p-2 text-sm">
              <p className="font-medium">🎲 {chip(result)}</p>
              <p className="text-xs text-muted-foreground">{diceRollDetail(result)}</p>
              {result.text ? (
                <>
                  <p className="text-xs text-muted-foreground">{t(`dice.position_${result.position}`)}</p>
                  <pre className="whitespace-pre-wrap break-words font-mono text-xs">{`<${result.tag}>\n${result.text}\n</${result.tag}>`}</pre>
                </>
              ) : null}
            </li>
          ))}
        </ul>
        {onReroll ? (
          <Button
            type="button"
            className="w-full"
            disabled={rerolling}
            onClick={async () => {
              setRerolling(true);
              try {
                await onReroll();
                setOpen(false);
              } finally {
                setRerolling(false);
              }
            }}
          >
            {rerolling ? <LoaderCircle className="size-4 animate-spin" /> : null}
            {t("dice.reroll")}
          </Button>
        ) : null}
      </PopoverContent>
    </Popover>
  );
}
