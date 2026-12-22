import * as React from "react";

import { GripVertical, Plus } from "lucide-react";
import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import { Popover, PopoverContent, PopoverTrigger } from "~/components/ui/popover";
import { cn } from "~/lib/utils";
import { newRegexScript } from "../../lib/tavern";
import type { RegexScript } from "../../types/tavern";
import { RegexScriptCard, type RegexTools } from "./regex-script-card";

/** Move [id] to where [targetId] is (the others shift) — the same rule as dragging in the App. */
export function reorderScripts(scripts: RegexScript[], id: string, targetId: string): RegexScript[] {
  const from = scripts.findIndex((script) => script.id === id);
  const to = scripts.findIndex((script) => script.id === targetId);
  if (from < 0 || to < 0 || from === to) return scripts;
  const next = [...scripts];
  next.splice(to, 0, next.splice(from, 1)[0]);
  return next;
}

/**
 * A reorderable list of regex script cards with an add button. Every change is handed over as the new
 * list ([onChange]) or, for a single script, through [onScriptChange]/[onScriptDelete]/[onAdd] when the owner saves each
 * change by itself (the global scripts page).
 */
export function RegexScriptList({
  scripts,
  tools,
  live,
  onChange,
  onAdd,
  onScriptChange,
  onScriptDelete,
  onReorder,
}: {
  scripts: RegexScript[];
  tools: RegexTools;
  live?: boolean;
  /** Draft mode: the whole new list. */
  onChange?: (scripts: RegexScript[]) => void;
  /** Autosave mode. */
  onAdd?: (script: RegexScript) => void;
  onScriptChange?: (script: RegexScript, previous: RegexScript) => void;
  onScriptDelete?: (script: RegexScript) => void;
  onReorder?: (ids: string[]) => void;
}) {
  const { t } = useTranslation("tavern");
  const [dragging, setDragging] = React.useState<string | null>(null);
  const [over, setOver] = React.useState<string | null>(null);
  const [moving, setMoving] = React.useState<string | null>(null);
  const [announcement, setAnnouncement] = React.useState("");
  const grip = React.useRef<HTMLButtonElement | null>(null);
  const moved = React.useRef(false);
  const name = (script: RegexScript) => script.scriptName.trim() || t("regex.unnamed");
  const move = (id: string, targetId: string) => {
    setMoving(null);
    const next = reorderScripts(scripts, id, targetId);
    if (next === scripts) return;
    moved.current = moving === id;
    onChange?.(next);
    onReorder?.(next.map((item) => item.id));
    const index = next.findIndex((item) => item.id === id);
    setAnnouncement(t("regex.moved", { name: name(next[index]), position: index + 1, total: next.length }));
  };
  return (
    <div className="flex flex-col gap-2">
      <span role="status" className="sr-only">{announcement}</span>
      {scripts.map((script, index) => (
        <div
          key={script.id}
          data-regex-script={script.id}
          className={cn("rounded-lg", over === script.id && dragging !== script.id && "ring-1 ring-primary")}
          onDragOver={(event) => {
            if (dragging === null) return;
            event.preventDefault();
            setOver(script.id);
          }}
          onDrop={(event) => {
            event.preventDefault();
            if (dragging !== null) move(dragging, script.id);
            setDragging(null);
            setOver(null);
          }}
        >
          <RegexScriptCard
            script={script}
            tools={tools}
            live={live}
            dragHandle={
              <Popover open={moving === script.id} onOpenChange={(open) => setMoving(open ? script.id : null)}>
                <PopoverTrigger asChild>
                  <button
                    type="button"
                    draggable
                    aria-label={t("regex.moveScript", { name: name(script), position: index + 1 })}
                    className="flex size-10 shrink-0 scroll-mt-14 cursor-grab items-center justify-center rounded text-muted-foreground hover:bg-accent/50 focus-visible:outline-primary"
                    onClick={(event) => { grip.current = event.currentTarget; }}
                    onDragStart={(event) => {
                      event.dataTransfer.effectAllowed = "move";
                      event.dataTransfer.setData("text/plain", script.id);
                      setDragging(script.id);
                    }}
                    onDragEnd={() => {
                      setDragging(null);
                      setOver(null);
                    }}
                  >
                    <GripVertical className="size-4" />
                  </button>
                </PopoverTrigger>
                <PopoverContent align="start" className="w-64 space-y-2 p-2"
                  aria-label={t("regex.moveScript", { name: name(script), position: index + 1 })}
                  onCloseAutoFocus={(event) => {
                    if (!moved.current || !grip.current) return;
                    moved.current = false;
                    event.preventDefault();
                    grip.current.focus({ preventScroll: true });
                    grip.current.scrollIntoView({ block: "nearest" });
                  }}>
                  <div className="grid grid-cols-2 gap-1">
                    <Button type="button" size="sm" variant="outline" disabled={index === 0}
                      onClick={() => move(script.id, scripts[0].id)}>{t("regex.moveFirst")}</Button>
                    <Button type="button" size="sm" variant="outline" disabled={index === scripts.length - 1}
                      onClick={() => move(script.id, scripts[scripts.length - 1].id)}>{t("regex.moveLast")}</Button>
                    <Button type="button" size="sm" variant="outline" disabled={index === 0}
                      onClick={() => move(script.id, scripts[index - 1].id)}>{t("layout.moveUp")}</Button>
                    <Button type="button" size="sm" variant="outline" disabled={index === scripts.length - 1}
                      onClick={() => move(script.id, scripts[index + 1].id)}>{t("layout.moveDown")}</Button>
                  </div>
                  {moving === script.id && (
                    <form className="flex items-center gap-2" onSubmit={(event) => {
                      event.preventDefault();
                      move(script.id, String(new FormData(event.currentTarget).get("target")));
                    }}>
                      <select name="target" aria-label={t("regex.targetPosition")} defaultValue={script.id}
                        className="h-8 min-w-0 flex-1 rounded-md border bg-background px-1 text-sm">
                        {scripts.map((item, at) => <option key={item.id} value={item.id}>{at + 1} · {name(item)}</option>)}
                      </select>
                      <Button type="submit" size="sm">{t("regex.move")}</Button>
                    </form>
                  )}
                </PopoverContent>
              </Popover>
            }
            onChange={(next) => {
              if (onChange) onChange(scripts.map((item) => (item.id === script.id ? next : item)));
              onScriptChange?.(next, script);
            }}
            onDelete={() => {
              if (onChange) onChange(scripts.filter((item) => item.id !== script.id));
              onScriptDelete?.(script);
            }}
          />
        </div>
      ))}
      <Button
        type="button"
        variant="outline"
        onClick={() => {
          const script = newRegexScript(t("regex.new"));
          if (onChange) onChange([...scripts, script]);
          onAdd?.(script);
        }}
      >
        <Plus className="size-4" />
        {t("regex.add")}
      </Button>
    </div>
  );
}
