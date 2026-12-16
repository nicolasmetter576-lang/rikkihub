import * as React from "react";
import { useTranslation } from "react-i18next";
import { v4 as uuid } from "uuid";
import { Check, Download, Move, Pencil, Plus, RotateCcw, Trash2, Upload, X } from "lucide-react";
import { toast } from "sonner";
import { useSettingsStore } from "~/stores/settings";
import {
  chosenStyle, downloadStyle, emptyLibrary, initialFrame, LibraryConflict, MissingPicture, presets, readingScenes,
  readLibrary, readStyleFile, references, replaceStyle, resolveBinding, uniqueName,
  type Binding, type Composition, type ReadingLibrary, type ReadingScene, type ReadingScope, type ReadingStyle, type Tone,
} from "~/lib/reading-style";
import { clamp } from "~/lib/reading-paper";
import { originalStyle, useReading, type FullPage, type ReadingTarget } from "./reading-controller";
import { ReadingColors } from "./reading-colors";
import { GrainSample, ReadingPreview, visibleExcerpt } from "./reading-preview";
import { loadPicture, type PaperReport } from "./reading-surface";
import { Dialog, DialogContent, DialogTitle } from "./ui/dialog";
import { Button } from "./ui/button";
import { Switch } from "./ui/switch";

type Props = {
  target: ReadingTarget;
  library: ReadingLibrary;
  storageError: boolean;
  commit: (next: ReadingLibrary, pictures: Map<string, Blob>) => Promise<ReadingLibrary>;
  close: () => void;
  onFull: (full: FullPage) => void;
};
type Draft = { binding: Binding; slot?: Tone; targets: ReadingScene[] };
type Trial = { style: ReadingStyle; origin: ReadingStyle; parent?: string; sync: boolean };
type Tab = "paper" | "palette" | "image" | "scope" | "library" | "share";
type LibraryAction =
  | { type: "delete"; id: string; replacement: string }
  | { type: "rename"; id: string; name: string }
  | { type: "clear" };

function Range({ label, value, min = 0, max = 100, step = 1, unit = "%", change }: {
  label: string; value: number; min?: number; max?: number; step?: number; unit?: string; change: (n: number) => void;
}) {
  const shown = step === 1 ? Math.round(value) : +value.toFixed(2);
  return (
    <label className="rw-range">
      <span>{label}</span>
      <input type="range" min={min} max={max} step={step} aria-label={label} value={value}
        onChange={event => change(+event.target.value)} />
      <output>{shown}{unit}</output>
    </label>
  );
}

function Toggle({ label, value, change }: { label: string; value: boolean; change: (on: boolean) => void }) {
  return <label className="rw-row justify-between">
    <span>{label}</span>
    <Switch aria-label={label} checked={value} onCheckedChange={change} />
  </label>;
}

function styleIds(binding: Binding) {
  return binding.mode === "fixed" ? [binding.fixed] : binding.mode === "auto" ? [binding.light, binding.dark] : [];
}

export default function ReadingPanel({ target, library, storageError, commit, close: unmount, onFull }: Props) {
  const { t } = useTranslation("reading");
  const { tone, pureBlack, full } = useReading();
  const [open, setOpen] = React.useState(true);
  const [base, setBase] = React.useState(library);
  const [excerpt] = React.useState(() => target.source && visibleExcerpt(target.source));
  const [scope, setScope] = React.useState<ReadingScope>(target.scene);
  const [tab, setTab] = React.useState<Tab>("paper");
  const [drafts, setDrafts] = React.useState<Partial<Record<ReadingScope, Draft>>>({});
  const [trials, setTrials] = React.useState<Record<string, Trial>>({});
  const [recent, setRecent] = React.useState(base.recent);
  const [invalid, setInvalid] = React.useState(false);
  const [expanded, setExpanded] = React.useState(false);
  const [moving, setMoving] = React.useState(false);
  const [report, setReport] = React.useState<PaperReport | null>(null);
  const snapshot = React.useRef<PaperReport["snapshot"]>(undefined);
  const onReport = React.useCallback((next: PaperReport | null) => {
    if (next?.snapshot) snapshot.current = next.snapshot;
    // Keep the previous metrics in the layout while measuring. Collapsing the status line
    // would change the viewport height and trigger another paint on every result.
    setReport(old => next ?? (old && !old.pending ? {
      ...old, pending: true, visible: false, crop: undefined, placement: undefined, snapshot: undefined,
    } : old));
  }, []);
  const [libraryAction, setLibraryAction] = React.useState<LibraryAction>();
  const [saveName, setSaveName] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const [include, setInclude] = React.useState(true);
  const [proof, setProof] = React.useState(0);
  const [download, setDownload] = React.useState<{ proof: number; style: ReadingStyle; picture: string }>();
  const [error, setError] = React.useState("");
  const controls = React.useRef<HTMLDivElement>(null);
  const previousTab = React.useRef(tab);
  const pictureFile = React.useRef<HTMLInputElement>(null);
  const schemeFile = React.useRef<HTMLInputElement>(null);
  const staged = React.useRef(new Map<string, Blob>());
  const operation = React.useRef<AbortController | undefined>(undefined);
  const original = React.useMemo(() => originalStyle(t("original")), [t, tone, pureBlack]);

  const draft: Draft = drafts[scope] ?? { binding: base.scenes[scope], targets: [] };
  const { binding, targets } = draft;
  const resolved = resolveBinding(base, binding);
  const slot = resolved.mode === "auto" ? draft.slot ?? tone : tone;
  const id = chosenStyle(resolved, slot);
  const trial = id ? trials[id] : undefined;
  const style = id ? trial?.style ?? base.styles[id] ?? presets[id] : original;
  const current = target.scene === scope ? target.source : undefined;
  const frame = style.composition;
  const picture = style.pictureId ? staged.current.get(style.pictureId) : undefined;
  const canMove = Boolean(frame?.visible && style.pictureId && frame.opacity > 0 && !pureBlack);
  const composing = tab === "image" && moving && canMove;
  const conflict = library.revision !== base.revision;
  const ids = [...Object.keys(presets), ...Object.keys(base.styles)];
  const scopeLabels = ["defaults", ...readingScenes] as const;
  const nameOf = (key: string) => presets[key] ? t(key) : trials[key]?.style.name ?? base.styles[key]?.name;
  const name = id ? nameOf(id) : t("original");
  const referenceText = (key: string) => references(base, key).map(ref => t(ref.scene) + " · " + t(ref.slot)).join(" / ");
  const names = ids.map(nameOf);
  const synced = trial?.parent && trial.sync ? base.styles[trial.parent] : undefined;
  const selectedName = synced?.name ?? (name.trim() || t("myStyle"));
  const shared = trial?.parent ? references(base, trial.parent) : [];
  const inherited = readingScenes.filter(key => base.scenes[key].mode === "inherit");
  const involved = new Set<ReadingScope>([scope, ...(scope === "defaults" ? inherited : targets)]);
  const updates = new Set<string>();
  let syncConflict = false;
  for (const key of new Set(styleIds(binding))) {
    const change = trials[key];
    if (change?.parent && change.sync) {
      if (updates.has(change.parent)) syncConflict = true;
      updates.add(change.parent);
      references(base, change.parent).forEach(ref => involved.add(ref.scene));
    }
  }
  const appliesTo = [...involved].map(key => t(key)).join(" · ");
  const options = ids.map(key => <option key={key} value={key}>{nameOf(key)}</option>);
  const mayInclude = !!(report?.crop && report.visible && report.opacity > 0 && frame?.visible && !pureBlack && id);

  React.useLayoutEffect(() => {
    if (operation.current) {
      operation.current.abort();
      operation.current = undefined;
      setBusy(false);
    }
    return () => operation.current?.abort();
  }, [scope, tone, pureBlack, slot, id]);

  React.useEffect(() => {
    if (busy) return;
    const retained = new Set(Object.values(drafts).flatMap(draft =>
      styleIds(draft.binding).map(key => trials[key]?.style.pictureId)));
    for (const key of staged.current.keys()) if (!retained.has(key)) staged.current.delete(key);
  }, [busy, drafts, trials]);
  React.useLayoutEffect(() => {
    setMoving(false);
    setLibraryAction(undefined);
    setSaveName("");
    setError("");
    setDownload(undefined);
    controls.current?.scrollTo(0, 0);
    const changed = previousTab.current !== tab;
    previousTab.current = tab;
    if (changed && window.matchMedia("(prefers-reduced-motion: no-preference)").matches) {
      const reveal = controls.current?.animate([{ opacity: 0.6 }, { opacity: 1 }], { duration: 150, easing: "ease-out" });
      return () => reveal?.cancel();
    }
  }, [scope, tab]);
  React.useEffect(() => {
    setMoving(false);
    setDownload(undefined);
  }, [tone, pureBlack]);

  const write = React.useCallback((profile: ReadingStyle, encoded?: string) => {
    try {
      downloadStyle(profile, encoded);
      setError("");
    } catch {
      setError(t("exportFailed"));
    }
  }, [t]);

  React.useEffect(() => {
    if (!download || !report || report.pending || report.proof !== download.proof) return;
    setDownload(undefined);
    if (tab === "share" && include && style === download.style && mayInclude && report.crop &&
        report.crop.encoded === download.picture && !document.documentElement.matches(".dark[data-amoled], [data-reading-locked]")) {
      write({ ...style, name: selectedName, composition: report.crop.composition }, report.crop.encoded);
    } else {
      setError(t("changed"));
    }
  }, [download, include, mayInclude, report, selectedName, style, tab, t, write]);

  function reportBinding(binding: Binding): string {
    if (binding.mode === "fixed") return nameOf(binding.fixed);
    if (binding.mode === "auto") return t("light") + " " + nameOf(binding.light) + " / " + t("dark") + " " + nameOf(binding.dark);
    return t(binding.mode);
  }
  function setDraft(patch: Partial<Draft>) {
    setDrafts(old => ({ ...old, [scope]: { ...draft, ...patch } }));
  }
  function choose(next: string, side?: Tone) {
    if (resolved.mode !== "auto") {
      setDraft({ binding: { mode: "fixed", fixed: next } });
      return;
    }
    const selected = side ?? slot;
    const other = resolved[selected === "light" ? "dark" : "light"];
    if (trials[other]?.sync && trials[other].parent === next) {
      setTrials(old => ({ ...old, [other]: { ...old[other], sync: false } }));
    }
    setDraft({ slot: side ?? draft.slot, binding: { ...resolved, [selected]: next } });
  }
  function selectMode(mode: Binding["mode"]) {
    if (mode === "auto") {
      setDraft({ binding: resolved.mode === "auto" ? resolved : {
        mode: "auto", light: "rice", dark: "warm", ...(id && { [tone]: id }),
      } });
    } else if (mode === "fixed") {
      setDraft({ binding: { mode, fixed: id ?? (tone === "dark" ? "warm" : "rice") } });
    } else setDraft({ binding: { mode } });
  }
  function edit(patch: Partial<ReadingStyle>) {
    if (trial && id) {
      setTrials(old => ({ ...old, [id]: { ...old[id], style: { ...old[id].style, ...patch } } }));
      return;
    }
    const key = uuid();
    const parent = id && base.styles[id] ? id : undefined;
    const uses = parent ? references(base, parent) : [];
    const other = resolved.mode === "auto" ? resolved[slot === "light" ? "dark" : "light"] : undefined;
    const sync = !!parent && (uses.length === 0 || uses.length === 1 && uses[0].scene === scope) &&
      binding.mode !== "inherit" && other !== parent && (!other || trials[other]?.parent !== parent);
    const copy = uniqueName(t("copyName", { name }), names);
    setTrials(old => ({ ...old, [key]: {
      origin: style, parent, sync, style: { ...style, guard: id ? style.guard : true, name: copy, ...patch },
    } }));
    choose(key);
  }
  function changeFrame(patch: Partial<Composition>) {
    edit({ composition: { ...(frame ?? initialFrame), ...patch } });
  }
  function carryAa() {
    const display = useSettingsStore.getState().settings?.displaySetting;
    const type = display?.workspaceEditorTypography as {
      textBrightness?: number; textColor?: Partial<Record<Tone, number>>; quoteColor?: Partial<Record<Tone, number>>;
    } | undefined;
    const color = (n?: number) => typeof n === "number" ? "#" + (n & 0xffffff).toString(16).padStart(6, "0").toUpperCase() : null;
    edit({
      ink: color(type?.textColor?.[slot]) ?? original.ink,
      quote: color(type?.quoteColor?.[slot]),
      level: clamp(Math.round((type?.textBrightness ?? 1) * 100), 40, 100),
    });
  }
  async function save(next: ReadingLibrary, done: (saved: ReadingLibrary) => void) {
    setBusy(true);
    setError("");
    try {
      const saved = await commit(next, staged.current);
      if (document.documentElement.hasAttribute("data-reading-locked")) return;
      setBase(saved);
      setLibraryAction(undefined);
      done(saved);
    } catch (error) {
      setError(t(error instanceof LibraryConflict ? "conflict" : error instanceof MissingPicture ? "missingCopy" : "failed"));
    } finally {
      setBusy(false);
    }
  }
  function apply() {
    const styles = { ...base.styles };
    let pending = binding;
    const usedNames = [...names];
    for (const key of new Set(styleIds(binding))) {
      const change = trials[key];
      if (!change) continue;
      const parent = change.sync && change.parent && styles[change.parent] ? change.parent : undefined;
      const title = parent ? styles[parent].name : uniqueName(change.style.name.trim() || t("myStyle"), usedNames);
      usedNames.push(title);
      styles[parent ?? key] = { ...change.style, name: title };
      if (parent) pending = replaceStyle(pending, key, parent);
    }
    const scenes = { ...base.scenes, [scope]: pending };
    for (const key of targets) scenes[key] = pending;
    void save({ ...base, styles, scenes, recent }, () => {
      toast.success(t("applied", { scenes: appliesTo }));
      close();
    });
  }
  function addStyle(value: ReadingStyle, origin = base) {
    const key = uuid();
    if (origin !== base && value.pictureId && snapshot.current?.id === value.pictureId) {
      staged.current.set(value.pictureId, snapshot.current.blob);
    }
    const title = uniqueName(value.name, [...Object.keys(presets).map(key => t(key)), ...Object.values(origin.styles).map(item => item.name)]);
    const styles = { ...origin.styles, [key]: { ...value, name: title } };
    return save({ ...origin, styles, recent }, () => {
      if (origin !== base) {
        setDrafts({ [scope]: { binding: { mode: "fixed", fixed: key }, targets: [] } });
        setTrials({});
      } else choose(key);
      setSaveName("");
      toast.success(t("stored", { name: title }));
    });
  }
  async function confirmAction() {
    if (!libraryAction) return;
    const action = libraryAction;
    if (action.type === "clear") {
      void save({ ...emptyLibrary, revision: base.revision }, () => {
        staged.current.clear();
        snapshot.current = undefined;
        setDrafts({});
        setTrials({});
        setRecent([]);
        setSaveName("");
        setTab("paper");
      });
      return;
    }
    const styles = { ...base.styles };
    if (action.type === "rename") {
      const title = uniqueName(action.name, ids.filter(key => key !== action.id).map(nameOf));
      styles[action.id] = { ...styles[action.id], name: title };
      void save({ ...base, styles }, () => toast.success(t("renamed", { name: title })));
      return;
    }
    const { id: removed, replacement } = action;
    const oldPicture = styles[removed].pictureId;
    if (oldPicture && Object.values(trials).some(item => item.style.pictureId === oldPicture)) {
      try {
        const blob = await readLibrary(oldPicture);
        if (blob) staged.current.set(oldPicture, blob);
      } catch {
        setError(t("failed"));
        return;
      }
    }
    delete styles[removed];
    const scenes = { ...base.scenes };
    const updated = { ...drafts };
    for (const key of scopeLabels) {
      scenes[key] = replaceStyle(scenes[key], removed, replacement);
      const draft = drafts[key];
      if (draft) updated[key] = { ...draft, binding: replaceStyle(draft.binding, removed, replacement) };
    }
    void save({ ...base, styles, scenes }, () => {
      setDrafts(updated);
      setTrials(old => Object.fromEntries(Object.entries(old).map(([key, item]) => [key,
        item.parent === removed ? { ...item, parent: undefined, sync: false } : item])));
    });
  }
  async function load(event: React.ChangeEvent<HTMLInputElement>, importing: boolean) {
    const file = event.target.files?.[0];
    event.target.value = "";
    if (!file) return;
    operation.current?.abort();
    const controller = operation.current = new AbortController();
    const { signal } = controller;
    setBusy(true);
    setError("");
    try {
      const input = importing ? await readStyleFile(file) : { style, image: file };
      signal.throwIfAborted();
      if (input.image) {
        const image = await loadPicture(input.image, signal);
        signal.throwIfAborted();
        const pictureId = uuid();
        staged.current.set(pictureId, image);
        if (importing) input.style.pictureId = pictureId;
        else edit({ pictureId, composition: { ...(frame ?? initialFrame), visible: true } });
      }
      operation.current = undefined;
      if (importing) await addStyle(input.style);
    } catch {
      if (!signal.aborted) setError(t(importing ? "badFile" : "badImage"));
    } finally {
      if (!signal.aborted) {
        operation.current = undefined;
        setBusy(false);
      }
    }
  }
  function share() {
    if (!id || !report || report.pending) return;
    if (!include || !mayInclude || !report.crop) {
      write({ ...style, name: selectedName });
      return;
    }
    setDownload({ proof: proof + 1, style, picture: report.crop.encoded });
    setProof(proof + 1);
  }
  function fullPage() {
    if (current?.isConnected) {
      onFull({ source: current, style: id ? style : undefined, picture });
      toast.info(t(scope === "chat" ? "returnChat" : "returnEditor"));
    } else setExpanded(!expanded);
  }
  function close() {
    // Radix keeps the panel mounted until its exit animation finishes.
    operation.current?.abort();
    setDownload(undefined);
    setOpen(false);
  }

  const libraryForm = libraryAction && <div className="rw-group">
    {libraryAction.type === "clear" ? <p>{t("clearConfirm")}</p> : <>
      <strong>{t(libraryAction.type)} · {nameOf(libraryAction.id)}</strong>
      {libraryAction.type === "rename" ? <input className="rw-input" maxLength={32} aria-label={t("name")} value={libraryAction.name}
        onChange={event => setLibraryAction({ ...libraryAction, name: event.target.value })} /> :
        <><p>{referenceText(libraryAction.id) || t("unused")}</p>
          {references(base, libraryAction.id).length > 0 && (
            <label className="rw-row">{t("replaceWith")}
              <select className="rw-select min-w-0 flex-1" value={libraryAction.replacement}
                onChange={event => setLibraryAction({ ...libraryAction, replacement: event.target.value })}>
                {options.filter(item => item.key !== libraryAction.id)}
              </select>
            </label>)}</>}
    </>}
    <div className="rw-row justify-end">
      <Button variant="ghost" size="sm" onClick={() => setLibraryAction(undefined)}>{t("cancel")}</Button>
      <Button size="sm" variant={libraryAction.type === "rename" ? "default" : "destructive"}
        disabled={libraryAction.type === "rename" && !libraryAction.name.trim()} onClick={confirmAction}>
        {t(libraryAction.type)}
      </Button>
    </div>
  </div>;

  return (
    <Dialog open={open && !full} onOpenChange={next => { if (!next) close(); }}>
      <DialogContent className="rw-panel" showCloseButton={false} aria-describedby={undefined} data-expanded={expanded}
        inert={!open || !!full}
        onOpenAutoFocus={event => {
          event.preventDefault();
          document.querySelector<HTMLSelectElement>(".rw-panel .rw-scene")?.focus();
        }}
        onCloseAutoFocus={event => {
          if (!open) unmount();
          const editor = target.source?.querySelector<HTMLElement>(".cm-content");
          if (editor?.isConnected && !document.documentElement.hasAttribute("data-reading-locked")) {
            event.preventDefault();
            editor.focus({ preventScroll: true });
          }
        }}>
        <header className="rw-head rw-row">
          <DialogTitle className="text-sm font-semibold">{t("title")}</DialogTitle>
          <select className="rw-select rw-scene ml-auto min-w-0" aria-label={t("scene")} value={scope} disabled={busy}
            onChange={event => setScope(event.target.value as ReadingScope)}>
            {scopeLabels.map(key => <option key={key} value={key}>{t(key)} · {reportBinding(base.scenes[key])}</option>)}
          </select>
          <Button size="icon-sm" variant="ghost" aria-label={t("cancel")} onClick={close}><X /></Button>
        </header>
        <ReadingPreview style={style} original={!id} staged={picture} source={current} excerpt={current ? excerpt : undefined}
          compose={composing} share={tab === "share"} proof={proof} expanded={expanded} toggle={fullPage}
          report={report} onReport={onReport} changeFrame={changeFrame} />

        <fieldset disabled={busy} className="rw-controls" hidden={expanded}>
          <div className="rw-tabs" role="group" aria-label={t("title")}>
            {(["paper", "palette", "image", "scope", "library"] as const).map(key =>
              <button type="button" key={key} aria-pressed={tab === key || (tab === "share" && key === "library")}
                onClick={() => setTab(key)}>{t(key)}</button>)}
          </div>
          <div ref={controls} className="rw-scroll">
            {storageError && <p role="alert" className="text-destructive">{t("unavailable")}</p>}
            {conflict && <div className="rw-group">
              <p role="alert">{t("conflict")}</p>
              <div className="rw-row flex-wrap">
                <Button variant="outline" size="sm" onClick={() => {
                  setBase(library);
                  setDrafts({});
                  setTrials({});
                  setRecent(library.recent);
                  staged.current.clear();
                  snapshot.current = undefined;
                  setLibraryAction(undefined);
                  setError("");
                }}>{t("reload")}</Button>
                {id && <Button variant="outline" size="sm" onClick={() => addStyle({ ...style, name: selectedName }, library)}>
                  {t("saveCopy")}
                </Button>}
              </div>
            </div>}
            {binding.mode !== "original" && <div className="rw-row">
              <strong className="min-w-0 flex-1 truncate" title={selectedName}>{selectedName}</strong>
              {resolved.mode === "auto" ?
                <div role="group" aria-label={t("slot")} className="rw-segments">
                  {(["light", "dark"] as const).map(side => <button type="button" key={side} aria-pressed={slot === side}
                    onClick={() => { setDraft({ slot: side }); setMoving(false); }}>{t(side)}</button>)}
                </div> : <span className="text-muted-foreground">{t(binding.mode)}</span>}
              {id && tab !== "share" && <Button size="xs" variant="ghost" onClick={() => {
                setDraft({ binding: { mode: "original" } });
                setMoving(false);
              }}><RotateCcw />{t("original")}</Button>}
            </div>}

            {tab === "paper" && <>
              <div className="rw-presets">
                {Object.entries(presets).map(([key, item]) =>
                  <button type="button" key={key} aria-pressed={key === id} onClick={() => choose(key)}>
                    <span style={{ backgroundColor: item.bg, color: item.ink }}>
                      {t("glyph")}{id === key && <Check size={14} />}
                    </span>
                    {t(key)}
                  </button>)}
              </div>
              {Object.keys(base.styles).length > 0 && (
                <select className="rw-select" value={id && base.styles[id] ? id : ""} aria-label={t("custom")}
                  onChange={event => choose(event.target.value)}>
                  <option value="" disabled>{t("custom")}</option>
                  {Object.entries(base.styles).map(([key, item]) => <option key={key} value={key}>{item.name}</option>)}
                </select>
              )}
              <Range label={t("level")} min={40} value={style.level} change={level => edit({ level })} />
              <div role="group" aria-label={t("grain")} className="rw-grains">
                <button type="button" aria-pressed={!style.paper} onClick={() => { if (style.paper) edit({ paper: false }); }}>
                  <i />{t("smooth")}
                </button>
                {(["book", "cotton"] as const).map(kind =>
                  <button type="button" key={kind} aria-pressed={style.paper && style.grain === kind}
                    onClick={() => edit({ paper: true, grain: kind })}>
                    <GrainSample kind={kind} />{t(kind)}
                  </button>)}
              </div>
              {style.paper && <Range label={t("strength")} value={style.strength} change={strength => edit({ strength })} />}
            </>}

            {tab === "palette" && <ReadingColors style={style} origin={trial?.origin ?? style}
              recent={recent} remember={color => setRecent(old => [color, ...old.filter(c => c !== color)].slice(0, 7))}
              change={edit} setInvalid={setInvalid} carry={carryAa} />}

            {tab === "image" && <>
              <input ref={pictureFile} type="file" hidden accept="image/png,image/jpeg,image/webp" aria-label={t("pick")}
                onChange={event => load(event, false)} />
              <div className="rw-row flex-wrap">
                <Button size="sm" variant={style.pictureId ? "outline" : "default"} onClick={() => pictureFile.current?.click()}>
                  <Plus />{t(style.pictureId ? "replace" : "pick")}
                </Button>
                {style.pictureId && <>
                  <Button size="sm" variant="ghost" onClick={() => {
                    edit({ pictureId: undefined, composition: undefined });
                    setMoving(false);
                  }}><Trash2 />{t("remove")}</Button>
                  <label className="rw-row ml-auto">
                    {t("visible")}<Switch checked={!!frame?.visible} aria-label={t("visible")}
                      onCheckedChange={visible => { changeFrame({ visible }); setMoving(false); }} />
                  </label>
                </>}
              </div>
              {!style.pictureId && <p className="rw-hint">{t(frame ? "addMissing" : "imageHint")}</p>}
              {frame && <>
                <div role="group" aria-label={t("fit")} className="rw-segments">
                  {(["cover", "contain", "tile"] as const).map(fit =>
                    <button type="button" key={fit} aria-pressed={fit === frame.fit}
                      onClick={() => changeFrame({ fit, scale: 1, x: 0.5, y: 0.5 })}>
                      {t(fit)}
                    </button>)}
                </div>
                <Range label={t("opacity")} value={frame.opacity} change={opacity => {
                  changeFrame({ opacity });
                  if (!opacity) setMoving(false);
                }} />
                <Range label={t("lightness")} value={frame.lightness} min={-100} change={lightness => changeFrame({ lightness })} />
                <Range label={t("blur")} value={frame.blur} max={20} unit="" change={blur => changeFrame({ blur })} />
                <div className="rw-row">
                  <Button variant={composing ? "default" : "outline"} size="sm" aria-pressed={composing} disabled={!canMove}
                    onClick={() => setMoving(!moving)}><Move />{t(composing ? "finishCompose" : "compose")}</Button>
                  <Button variant="ghost" size="sm" onClick={() => changeFrame({ x: 0.5, y: 0.5, scale: 1 })}>
                    <RotateCcw />{t("center")}
                  </Button>
                </div>
                <Range label={t("zoom")} value={frame.scale} min={frame.fit === "cover" ? 1 : 0.4}
                  max={frame.fit === "contain" ? 1 : 3} step={0.01} unit="×" change={scale => changeFrame({ scale })} />
                {(["x", "y"] as const).map(key => <Range label={t(key)} key={key} value={frame[key] * 100}
                  change={value => changeFrame({ [key]: value / 100 })} />)}
              </>}
            </>}

            {tab === "scope" && <>
              <div className="rw-modes" role="group" aria-label={t("switching")}>
                {(["original", "inherit", "fixed", "auto"] as const).map(mode => scope === "defaults" && mode === "inherit"
                  ? null : <button type="button" key={mode} aria-pressed={binding.mode === mode}
                    onClick={() => selectMode(mode)}>{t(mode)}</button>)}
              </div>
              {binding.mode === "inherit" && <p className="rw-hint">{t("defaults")} · {reportBinding(resolved)}</p>}
              {(binding.mode === "fixed" || binding.mode === "auto") &&
                (binding.mode === "auto" ? ["light", "dark"] as const : ["fixed"] as const).map(side => {
                  const chosen = chosenStyle(binding, side === "fixed" ? tone : side)!;
                  return <label className="rw-row" key={side}>{t(side)}
                    <select className="rw-select min-w-0 flex-1" value={chosen}
                      onChange={event => choose(event.target.value, side === "fixed" ? undefined : side)}>
                      {trials[chosen] && <option value={chosen}>{nameOf(chosen)}</option>}
                      {options}
                    </select>
                  </label>;
                })}
              {scope === "defaults" ? <p>{inherited.length ? t("followers", { scenes: inherited.map(key => t(key)).join(" · ") }) :
                t("noFollowers")}</p> : <>
                <strong>{t("also")}</strong>
                {readingScenes.filter(key => key !== scope).map(key => (
                  <label className="rw-row" key={key}>
                    <input type="checkbox" checked={targets.includes(key)}
                      onChange={event => setDraft({ targets: event.target.checked ? [...targets, key] : targets.filter(item => item !== key) })} />
                    {t(key)}<span className="ml-auto truncate text-muted-foreground">{reportBinding(base.scenes[key])}</span>
                  </label>
                ))}
                <Button size="sm" variant="outline" onClick={() => setScope("defaults")}>{t("editDefaults")}</Button>
              </>}
            </>}

            {tab === "library" && <>
              <input ref={schemeFile} type="file" hidden accept=".json,application/json" aria-label={t("import")}
                onChange={event => load(event, true)} />
              {libraryForm ?? <>
                {id && <div className="rw-row">
                  <input className="rw-input min-w-0 flex-1" value={saveName} placeholder={selectedName}
                    maxLength={32} aria-label={t("name")} onChange={event => setSaveName(event.target.value)} />
                  <Button size="sm" variant="outline" onClick={() => addStyle({ ...style, name: saveName.trim() || selectedName })}>
                    {t("saveCopy")}
                  </Button>
                </div>}
                <div className="rw-row flex-wrap">
                  <Button size="sm" variant="outline" onClick={() => schemeFile.current?.click()}><Upload />{t("import")}</Button>
                  <Button size="sm" disabled={!id} onClick={() => { setTab("share"); setInclude(true); }}><Download />{t("share")}</Button>
                </div>
                {!id && <p className="rw-hint">{t("chooseFirst")}</p>}
                {Object.entries(base.styles).map(([key, item]) => (
                  <div className="rw-row" key={key}>
                    <button className="rw-saved" type="button" aria-pressed={key === id} onClick={() => choose(key)}>
                      <i style={{ background: item.bg, color: item.ink }}>{t("glyph")}</i>
                      <span className="min-w-0 truncate">{item.name}</span>
                      {id === key && <Check size={14} />}
                    </button>
                    <Button size="icon-sm" variant="ghost" aria-label={t("rename") + " " + item.name}
                      onClick={() => setLibraryAction({ type: "rename", id: key, name: item.name })}><Pencil /></Button>
                    <Button size="icon-sm" variant="ghost" aria-label={t("delete") + " " + item.name}
                      onClick={() => setLibraryAction({ type: "delete", id: key, replacement: "warm" })}><Trash2 /></Button>
                  </div>))}
                <p className="rw-hint">{t("local")}</p>
                <Button size="sm" variant="ghost" className="text-destructive" onClick={() => setLibraryAction({ type: "clear" })}>
                  {t("clear")}
                </Button>
              </>}
            </>}

            {tab === "share" && <>
              <strong>{t("shareTitle", { name: selectedName })}</strong>
              {mayInclude && <>
                <img className="rw-share-image" src={report!.crop!.encoded} alt={t("attachment")} />
                <label className="rw-row"><input type="checkbox" checked={include} onChange={event => setInclude(event.target.checked)} />
                  {t("include")}
                </label>
              </>}
              <p className="rw-hint">{t(mayInclude && include ? "shareImage" : "shareColors")}</p>
              <Button disabled={!report || report.pending || !!download} onClick={share}><Download />{t("download")}</Button>
            </>}

            {(tab === "paper" || tab === "image" || tab === "palette") &&
              <Toggle label={t("guard")} value={id ? style.guard : true} change={guard => {
                edit({ guard });
                if (!guard) toast.info(t("guardOff"), { id: "reading-guard-off" });
              }} />}
            {trial && id && tab !== "library" && tab !== "share" && (
              <div className="rw-group">
                {trial.parent && shared.length > 0 && <>
                  <Toggle label={t("sync", { name: base.styles[trial.parent].name })} value={trial.sync} change={sync =>
                    setTrials(old => ({ ...old, [id]: { ...trial, sync } }))} />
                  <p className="rw-hint">{referenceText(trial.parent)}</p>
                </>}
                {!synced && <label className="rw-row">
                  {t("name")}
                  <input className="rw-input min-w-0 flex-1" maxLength={32} value={style.name}
                    onChange={event => edit({ name: event.target.value })} />
                </label>}
              </div>
            )}
          </div>
        </fieldset>
        <footer className="rw-footer">
          {syncConflict && <p role="alert" className="text-destructive">{t("syncConflict")}</p>}
          {(busy || error) && <p role="status" className={busy ? "text-muted-foreground" : "text-destructive"}>{busy ? t("processing") : error}</p>}
          <div className="rw-row">
            <span className="min-w-0 flex-1 break-words">{appliesTo}</span>
            <Button variant="ghost" size="sm" onClick={close}>{t("cancel")}</Button>
            <Button size="sm" disabled={busy || conflict || syncConflict || invalid || !!libraryAction || !!download} onClick={apply}>{t("apply")}</Button>
          </div>
        </footer>
      </DialogContent>
    </Dialog>
  );
}
