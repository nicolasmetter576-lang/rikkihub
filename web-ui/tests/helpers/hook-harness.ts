import * as React from "react";

type Element = React.ReactElement<Record<string, any>>;

const internals = (React as unknown as {
  __CLIENT_INTERNALS_DO_NOT_USE_OR_WARN_USERS_THEY_CANNOT_UPGRADE: { H: unknown };
}).__CLIENT_INTERNALS_DO_NOT_USE_OR_WARN_USERS_THEY_CANNOT_UPGRADE;

/** Runs one component with real state and effects, so its handlers can be driven without a DOM. */
export function mountHooks(render: () => unknown) {
  const slots: any[] = [];
  let cursor = 0;
  let effects: (() => void)[] = [];
  const changed = (before: unknown[] | undefined, after: unknown[] | undefined) =>
    !before || !after || after.some((value, i) => !Object.is(value, before[i]));
  const slot = <T>(create: () => T): T => {
    const i = cursor++;
    if (!(i in slots)) slots[i] = create();
    return slots[i];
  };
  const memo = <T>(create: () => T, deps?: unknown[]): T => {
    const held = slot<{ value?: T; deps?: unknown[] }>(() => ({}));
    if (changed(held.deps, deps)) Object.assign(held, { value: create(), deps });
    return held.value as T;
  };
  const effect = (run: () => void | (() => void), deps?: unknown[]) => {
    const held = slot<{ deps?: unknown[]; stop?: void | (() => void) }>(() => ({}));
    if (!changed(held.deps, deps)) return;
    held.deps = deps;
    effects.push(() => { held.stop?.(); held.stop = run(); });
  };
  const dispatcher = {
    useState(init: any) {
      const held = slot(() => {
        const state = { value: typeof init === "function" ? init() : init, set: (_: any) => {} };
        state.set = next => { state.value = typeof next === "function" ? next(state.value) : next; };
        return state;
      });
      return [held.value, held.set];
    },
    useRef: (current: unknown) => slot(() => ({ current })),
    useMemo: memo,
    useCallback: (fn: unknown, deps?: unknown[]) => memo(() => fn, deps),
    useEffect: effect,
    useLayoutEffect: effect,
    useContext: (context: { _currentValue: unknown }) => context._currentValue,
    useSyncExternalStore: (_: unknown, snapshot: () => unknown) => snapshot(),
    useDebugValue() {},
  };
  const tree = () => {
    const previous = internals.H;
    internals.H = dispatcher;
    cursor = 0;
    try { return render(); }
    finally {
      internals.H = previous;
      const pending = effects;
      effects = [];
      pending.forEach(run => run());
    }
  };
  const all = (node: unknown): Element[] => Array.isArray(node) ? node.flatMap(all)
    : React.isValidElement(node) ? [node as Element, ...all((node as Element).props.children)] : [];
  const text = (node: unknown): string => Array.isArray(node) ? node.map(text).join("")
    : React.isValidElement(node) ? text((node as Element).props.children)
      : typeof node === "string" || typeof node === "number" ? String(node) : "";
  return {
    /** Lets promises and the state they set land before reading the tree again. */
    async settle() {
      for (let i = 0; i < 5; i++) {
        tree();
        await new Promise(resolve => setImmediate(resolve));
      }
    },
    text: () => text(tree()),
    find: (match: (element: Element) => boolean) => all(tree()).find(match),
    button(label: string) {
      const hit = all(tree()).find(({ props }) => props.onClick && text(props.children) === label);
      if (!hit) throw new Error("No button " + label);
      return hit.props;
    },
  };
}
