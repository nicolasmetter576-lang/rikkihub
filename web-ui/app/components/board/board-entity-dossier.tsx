import * as React from "react";
import { Compass, MapPin, ShieldAlert, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Button } from "~/components/ui/button";
import { Sheet, SheetContent, SheetTitle } from "~/components/ui/sheet";
import type { BoardController } from "~/hooks/use-board";
import { resolveBoardImageUrl, resolveEntityChildMapTarget } from "~/lib/board-bridge";
import { parseHexColor } from "~/lib/board-theme";
import { cn } from "~/lib/utils";

function isRecord(v: unknown): v is Record<string, unknown> {
  return v !== null && typeof v === "object" && !Array.isArray(v);
}

function readStr(obj: Record<string, unknown>, key: string): string {
  const val = obj[key];
  return typeof val === "string" ? val.trim() : "";
}

function readNum(obj: Record<string, unknown>, key: string): number | null {
  const val = obj[key];
  return typeof val === "number" && Number.isFinite(val) ? val : null;
}

function formatNum(n: number): string {
  return Number.isInteger(n) ? String(n) : n.toFixed(1);
}

function Pill({ text, highlighted = false }: { text: string; highlighted?: boolean }) {
  return (
    <span
      className={cn(
        "inline-flex max-w-full items-center rounded-full px-2.5 py-0.5 text-xs",
        highlighted
          ? "bg-primary/15 font-medium text-primary"
          : "bg-muted text-muted-foreground",
      )}
    >
      <span className="truncate">{text}</span>
    </span>
  );
}

export function BoardEntityDossier({ controller }: { controller: BoardController }) {
  const { t } = useTranslation("board");
  const {
    conversationId,
    board,
    activeEntity,
    setActiveEntity,
    openLightbox,
    locateEntityOnBoard,
    openChildMapForEntity,
  } = controller;

  const entityId = activeEntity?.entityId ?? null;
  const fromPanelId = activeEntity?.fromPanelId ?? null;

  const state = board?.payload.state;
  const entities = isRecord(state?._entities) ? state._entities : {};
  const entityRaw = entityId ? entities[entityId] : undefined;
  const entity = isRecord(entityRaw) ? entityRaw : null;

  const relations = React.useMemo(() => {
    if (!entityId || !Array.isArray(state?._relations)) return [];
    return state._relations.filter(
      (item): item is Record<string, unknown> =>
        isRecord(item) && (readStr(item, "from") === entityId || readStr(item, "to") === entityId),
    );
  }, [entityId, state?._relations]);

  if (!board || !conversationId || !entityId) return null;

  const close = () => setActiveEntity(null);

  const name = entity ? readStr(entity, "name") || entityId : entityId;
  const subtitle = entity
    ? readStr(entity, "subtitle") || readStr(entity, "role") || readStr(entity, "title")
    : "";
  const rawKind = entity ? readStr(entity, "kind") : "";
  const kind =
    rawKind === "actor" || rawKind === "character" || rawKind === "person" || rawKind === "npc"
      ? t("entity.kind.people")
      : rawKind === "place" || rawKind === "location"
        ? t("entity.kind.place")
        : rawKind === "item" || rawKind === "object" || rawKind === "prop"
          ? t("entity.kind.object")
          : rawKind;
  const group = entity ? readStr(entity, "group") || readStr(entity, "faction") : "";
  const status = entity ? readStr(entity, "status") : "";
  const summary = entity
    ? readStr(entity, "summary") || readStr(entity, "desc") || readStr(entity, "description")
    : "";
  const avatarRaw = entity
    ? readStr(entity, "avatar") || readStr(entity, "portrait") || readStr(entity, "image")
    : "";
  const avatarUrl = avatarRaw ? resolveBoardImageUrl(avatarRaw, conversationId, board.id) : null;

  const tags =
    entity && Array.isArray(entity.tags)
      ? entity.tags.filter((item): item is string => typeof item === "string" && item.trim().length > 0)
      : [];

  const meters =
    entity && Array.isArray(entity.meters)
      ? entity.meters.filter((item): item is Record<string, unknown> => isRecord(item))
      : [];

  const combinedFields: [string, string][] = [];
  if (entity && Array.isArray(entity.fields)) {
    for (const f of entity.fields) {
      if (!isRecord(f)) continue;
      const k = readStr(f, "label") || readStr(f, "key");
      const vEl = f.value;
      const v =
        typeof vEl === "string" || typeof vEl === "number" || typeof vEl === "boolean"
          ? String(vEl)
          : vEl === undefined || vEl === null
            ? readStr(f, "text")
            : JSON.stringify(vEl);
      if (k || v) combinedFields.push([k, v]);
    }
  }
  const attrs = entity
    ? isRecord(entity.attrs)
      ? entity.attrs
      : isRecord(entity.stats)
        ? entity.stats
        : null
    : null;
  if (attrs) {
    for (const [k, v] of Object.entries(attrs)) {
      const vStr =
        typeof v === "string" || typeof v === "number" || typeof v === "boolean"
          ? String(v)
          : v === null || v === undefined
            ? ""
            : JSON.stringify(v);
      combinedFields.push([k, vStr]);
    }
  }

  const redacted = entity?.["_redacted"] === true;
  let hiddenText = "";
  if (entity && board.settings.revealHidden) {
    const h = entity.hidden ?? entity.secret;
    if (typeof h === "string" || typeof h === "number" || typeof h === "boolean") {
      hiddenText = String(h).trim();
    } else if (h !== undefined && h !== null) {
      hiddenText = JSON.stringify(h, null, 2);
    }
  }

  const mapActions = board.entityMapActions[entityId];
  const showLocate = Boolean(mapActions?.showLocate);
  const childMapTarget = resolveEntityChildMapTarget(
    mapActions,
    board.mapPanelLayers,
    fromPanelId,
  );

  return (
    <Sheet open onOpenChange={(open) => { if (!open) close(); }}>
      <SheetContent
        side="right"
        showCloseButton={false}
        className="z-50 flex w-[min(440px,92vw)] flex-col gap-0 p-0 sm:max-w-none"
        data-testid="board-entity-dossier"
      >
        <SheetTitle className="sr-only">{name}</SheetTitle>
        <div className="flex h-[45px] shrink-0 items-center gap-2 border-b px-3">
          <span className="min-w-0 flex-1 truncate text-sm font-semibold">{name}</span>
          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            aria-label={t("entity.close")}
            onClick={close}
          >
            <X className="size-4" />
          </Button>
        </div>

        <div className="min-h-0 flex-1 space-y-4 overflow-y-auto p-4 select-text">
          {!entity ? (
            <p className="text-sm text-muted-foreground">{t("entity.notFound")}</p>
          ) : (
            <>
              <div className="flex items-start gap-3">
                {avatarUrl ? (
                  <button
                    type="button"
                    className="size-16 shrink-0 overflow-hidden rounded-xl border bg-muted transition-opacity hover:opacity-90"
                    onClick={() =>
                      openLightbox({
                        src: avatarRaw,
                        caption: name,
                        meta: subtitle,
                        entityId,
                      })
                    }
                  >
                    <img
                      src={avatarUrl}
                      alt={name}
                      className="size-full object-cover"
                    />
                  </button>
                ) : null}
                <div className="min-w-0 flex-1 space-y-1">
                  <h3 className="text-base font-semibold leading-snug break-words">{name}</h3>
                  {subtitle ? (
                    <p className="text-xs text-muted-foreground break-words">{subtitle}</p>
                  ) : null}
                  {(kind || group || status) ? (
                    <div className="flex flex-wrap gap-1.5 pt-1">
                      {kind ? <Pill text={kind} /> : null}
                      {group ? <Pill text={group} /> : null}
                      {status ? <Pill text={status} highlighted /> : null}
                    </div>
                  ) : null}
                </div>
              </div>

              {summary ? (
                <p className="whitespace-pre-wrap text-sm leading-relaxed break-words">
                  {summary}
                </p>
              ) : null}

              {tags.length > 0 ? (
                <div className="flex flex-wrap gap-1.5">
                  {tags.map((tag, idx) => (
                    <Pill key={`${tag}-${idx}`} text={tag} />
                  ))}
                </div>
              ) : null}

              {meters.length > 0 ? (
                <div className="space-y-2.5 rounded-xl border bg-muted/40 p-3">
                  {meters.map((m, idx) => {
                    const label = readStr(m, "label") || readStr(m, "name");
                    const val = readNum(m, "value");
                    const max = readNum(m, "max");
                    const unit = readStr(m, "unit");
                    const rawColor = readStr(m, "color");
                    const safeColor = parseHexColor(rawColor) ? rawColor : undefined;
                    const ratio =
                      val !== null && max !== null && max > 0
                        ? Math.max(0, Math.min(1, val / max))
                        : null;
                    const valueText =
                      val !== null
                        ? `${formatNum(val)}${max !== null && max > 0 ? ` / ${formatNum(max)}` : ""}${unit ? ` ${unit}` : ""}`
                        : readStr(m, "text");
                    return (
                      <div key={`${label}-${idx}`} className="space-y-1">
                        <div className="flex items-center justify-between gap-2 text-xs">
                          <span className="truncate text-muted-foreground">{label}</span>
                          <span className="shrink-0 font-medium">{valueText}</span>
                        </div>
                        {ratio !== null ? (
                          <div className="h-1.5 w-full overflow-hidden rounded-full bg-muted">
                            <div
                              className={cn("h-full rounded-full", !safeColor && "bg-primary")}
                              style={{
                                width: `${Math.round(ratio * 100)}%`,
                                ...(safeColor ? { backgroundColor: safeColor } : {}),
                              }}
                            />
                          </div>
                        ) : null}
                      </div>
                    );
                  })}
                </div>
              ) : null}

              {combinedFields.length > 0 ? (
                <div className="space-y-1.5 rounded-xl border bg-muted/40 p-3 text-xs">
                  {combinedFields.map(([k, v], idx) => (
                    <div key={`${k}-${idx}`} className="grid grid-cols-[minmax(0,2fr)_minmax(0,3fr)] gap-2">
                      <span className="text-muted-foreground break-words">{k}</span>
                      <span className="font-medium break-words">{v}</span>
                    </div>
                  ))}
                </div>
              ) : null}

              {relations.length > 0 ? (
                <div className="space-y-2">
                  <h4 className="text-xs font-semibold text-muted-foreground">
                    {t("entity.relations")}
                  </h4>
                  <div className="flex flex-wrap gap-1.5">
                    {relations.map((rel, idx) => {
                      const from = readStr(rel, "from");
                      const to = readStr(rel, "to");
                      const targetId = from === entityId ? to : from;
                      const targetObj = entities[targetId];
                      const targetName =
                        (isRecord(targetObj) ? readStr(targetObj, "name") : "") || targetId;
                      const relLabel = readStr(rel, "label") || readStr(rel, "type");
                      const text = relLabel ? `${targetName} · ${relLabel}` : targetName;
                      return (
                        <button
                          key={`${targetId}-${idx}`}
                          type="button"
                          className="inline-flex max-w-full items-center rounded-full bg-secondary px-2.5 py-1 text-xs text-secondary-foreground transition-colors hover:bg-secondary/80"
                          onClick={() => {
                            if (targetId) {
                              setActiveEntity({ entityId: targetId, fromPanelId });
                            }
                          }}
                        >
                          <span className="truncate">{text}</span>
                        </button>
                      );
                    })}
                  </div>
                </div>
              ) : null}

              {hiddenText ? (
                <div className="space-y-1 rounded-xl border border-amber-500/30 bg-amber-500/10 p-3">
                  <div className="flex items-center gap-1.5 text-xs font-semibold text-amber-700 dark:text-amber-300">
                    <ShieldAlert className="size-3.5 shrink-0" />
                    <span>{t("entity.hiddenSection")}</span>
                  </div>
                  <p className="whitespace-pre-wrap text-xs leading-relaxed break-words">
                    {hiddenText}
                  </p>
                </div>
              ) : redacted ? (
                <div>
                  <Pill text={t("entity.redacted")} />
                </div>
              ) : null}
            </>
          )}
        </div>

        {(showLocate || childMapTarget) ? (
          <div className="flex shrink-0 items-center justify-end gap-2 border-t px-3 py-2">
            {showLocate ? (
              <Button
                type="button"
                variant="outline"
                size="sm"
                onClick={() => locateEntityOnBoard(entityId)}
              >
                <MapPin className="mr-1 size-3.5" />
                {t("entity.locate")}
              </Button>
            ) : null}
            {childMapTarget ? (
              <Button
                type="button"
                variant="default"
                size="sm"
                onClick={() => openChildMapForEntity(entityId, fromPanelId)}
              >
                <Compass className="mr-1 size-3.5" />
                {t("entity.enterMap")}
              </Button>
            ) : null}
          </div>
        ) : null}
      </SheetContent>
    </Sheet>
  );
}
