import assert from "node:assert/strict";
import { register } from "node:module";
import test from "node:test";
import * as React from "react";
import i18next from "i18next";
import { initReactI18next } from "react-i18next";
import { Check, Copy } from "lucide-react";
import { toast } from "sonner";
import message from "../app/locales/zh-CN/message.json";
import page from "../app/locales/zh-CN/page.json";
import { getConversationMessageAnchorId } from "../app/components/conversation-quick-jump";
import { CodemodeDrawerBody } from "../app/components/message/parts/codemode-tool-part";
import api from "../app/services/api";
import type { MessageDto } from "../app/types";
import { mountHooks } from "./helpers/hook-harness";

register("./helpers/svg-stub-loader.mjs", import.meta.url);
const { OriginalText } = await import("../app/components/companion-panel");
const { ReplyNotesLayer } = await import("../app/components/reply-notes");
await i18next.use(initReactI18next).init({ lng: "zh-CN", resources: { "zh-CN": { message, page } } });

const outcomes = {
  "the browser allows it": { clipboard: true, fallback: false, copied: true },
  "only the fallback works": { clipboard: false, fallback: true, copied: true },
  "both ways are refused": { clipboard: false, fallback: false, copied: false },
};

const sources = {
  script: {
    copied: message.tool_part.codemode_copied, failed: message.chat_message.copy_failed,
    async open() {
      const drawer = mountHooks(() => CodemodeDrawerBody({
        tool: { type: "tool", output: [] } as never, meta: null, code: "print(1)", outputText: "",
        open: true, activeTab: "script", onTabChange() {},
      }));
      return { ...drawer, label: message.tool_part.codemode_copy_script, value: "print(1)" };
    },
  },
  original: {
    copied: page.companion.copied, failed: page.companion.copyFailed,
    async open(t: test.TestContext) {
      t.mock.method(api, "get", async () => ({ text: "全部原文" }));
      const original = mountHooks(() => OriginalText({ path: "original/1", excerpt: "全部" }));
      original.button(page.companion.full).onClick();
      await original.settle();
      return { ...original, label: page.companion.copyOriginal, value: "全部原文" };
    },
  },
};

for (const [source, { copied, failed, open }] of Object.entries(sources)) {
  for (const [name, outcome] of Object.entries(outcomes)) {
    test(`copying the ${source} tells the truth when ${name}`, async t => {
      const shown: string[] = [];
      t.mock.method(toast, "success", (text: string) => shown.push(text));
      t.mock.method(toast, "error", (text: string) => shown.push(text));
      const written: string[] = [];
      const field = { value: "", style: {}, setAttribute() {}, focus() {}, select() {}, setSelectionRange() {}, remove() {} };
      const globals: Record<string, unknown> = {
        window: globalThis,
        navigator: { clipboard: { async writeText(text: string) {
          if (!outcome.clipboard) throw new Error("denied");
          written.push(text);
        } } },
        document: {
          body: { append() {} }, createElement: () => field, getSelection: () => null,
          execCommand() {
            if (outcome.fallback) written.push(field.value);
            return outcome.fallback;
          },
        },
        HTMLElement: class {},
      };
      const view = await open(t);
      const before = Object.keys(globals).map(key => [key, Object.getOwnPropertyDescriptor(globalThis, key)] as const);
      t.after(() => before.forEach(([key, own]) => own ? Object.defineProperty(globalThis, key, own)
        : Reflect.deleteProperty(globalThis, key)));
      for (const [key, value] of Object.entries(globals)) Object.defineProperty(globalThis, key, { value, configurable: true });
      for (let press = 1; press <= 2; press++) {
        view.button(view.label).onClick();
        await view.settle();
        assert.deepEqual(shown, Array(press).fill(outcome.copied ? copied : failed));
      }
      assert.deepEqual(written, outcome.copied ? [view.value, view.value] : []);
    });
  }
}

type AnyElement = React.ReactElement<Record<string, any>>;

const reactInternals = (React as unknown as {
  __CLIENT_INTERNALS_DO_NOT_USE_OR_WARN_USERS_THEY_CANNOT_UPGRADE: { H: unknown };
}).__CLIENT_INTERNALS_DO_NOT_USE_OR_WARN_USERS_THEY_CANNOT_UPGRADE;

function mountReplyComponent(render: () => unknown, rootNode?: unknown) {
  const slots: any[] = [];
  const cleanups: (() => void)[] = [];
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
    effects.push(() => {
      held.stop?.();
      held.stop = run();
      if (held.stop) cleanups.push(held.stop);
    });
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
    useReducer(reducer: (state: any, action: any) => any, init: any, initFn?: (arg: any) => any) {
      const held = slot(() => {
        const state = { value: initFn ? initFn(init) : init, dispatch: (_: any) => {} };
        state.dispatch = action => { state.value = reducer(state.value, action); };
        return state;
      });
      return [held.value, held.dispatch];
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
    const previous = reactInternals.H;
    reactInternals.H = dispatcher;
    cursor = 0;
    try {
      const rendered = render();
      if (rootNode && React.isValidElement(rendered)) {
        const ref = (rendered.props as { ref?: { current: unknown } }).ref;
        if (ref && typeof ref === "object" && "current" in ref && ref.current == null) {
          ref.current = rootNode;
        }
      }
      return rendered;
    } finally {
      reactInternals.H = previous;
      const pending = effects;
      effects = [];
      pending.forEach(run => run());
    }
  };
  const all = (node: unknown): AnyElement[] => Array.isArray(node) ? node.flatMap(all)
    : React.isValidElement(node) ? [node as AnyElement, ...all((node as AnyElement).props.children)] : [];
  const text = (node: unknown): string => Array.isArray(node) ? node.map(text).join("")
    : React.isValidElement(node) ? text((node as AnyElement).props.children)
      : typeof node === "string" || typeof node === "number" ? String(node) : "";
  return {
    async settle() {
      for (let i = 0; i < 6; i++) {
        tree();
        await new Promise(resolve => setImmediate(resolve));
      }
    },
    find: (match: (element: AnyElement) => boolean) => all(tree()).find(match),
    button(label: string) {
      const hit = all(tree()).find(({ props }) => props.onClick && text(props.children) === label);
      if (!hit) throw new Error("No button " + label);
      return hit.props;
    },
    unmount() {
      for (const stop of cleanups.splice(0)) stop();
    },
  };
}

function sseResponse(body: string): Response {
  const stream = new ReadableStream<Uint8Array>({
    start(controller) {
      controller.enqueue(new TextEncoder().encode(body));
      controller.close();
    },
  });
  return new Response(stream, {
    status: 200,
    headers: { "Content-Type": "text/event-stream" },
  });
}

function setupReplyNotesEnv(
  t: test.TestContext,
  outcome: { clipboard: boolean; fallback: boolean; copied: boolean },
  selectedText: string,
  messageId = "msg-1",
) {
  const written: string[] = [];
  const timers = new Map<number, { fn: () => void; delay: number }>();
  const docListeners = new Map<string, Set<(...args: any[]) => void>>();
  let nextTimerId = 1;
  let removedRanges = 0;

  class FakeElement {}
  class FakeHTMLElement extends FakeElement {}
  class FakeHTMLTableCellElement extends FakeHTMLElement {}
  class FakeText {
    data: string;
    length: number;
    parentElement: FakeElement;
    constructor(data: string, parent: FakeElement) {
      this.data = data;
      this.length = data.length;
      this.parentElement = parent;
    }
  }

  const row = {
    id: getConversationMessageAnchorId(messageId),
    querySelectorAll: () => [part],
  };
  const part: any = Object.assign(new FakeHTMLElement(), {
    tagName: "DIV",
    childNodes: [] as FakeText[],
    matches: () => false,
    querySelector: () => null,
    contains: (node: unknown) => node === part || node === textNode,
    closest(selector: string) {
      if (selector === '[data-message-bubble] > [data-part="text"]') return part;
      if (selector === "[data-chat-node]") return row;
      return null;
    },
  });
  const textNode = new FakeText(selectedText, part);
  part.childNodes = [textNode];

  const host = { getBoundingClientRect: () => ({ right: 800, top: 0 }) };
  const content = {
    parentElement: host,
    contains: (node: unknown) => node === part || node === textNode,
    getBoundingClientRect: () => ({ right: 800, top: 0 }),
    addEventListener() {},
    removeEventListener() {},
  };
  const rootNode = {
    parentElement: content,
    contains: () => false,
  };

  const range = {
    startContainer: textNode,
    startOffset: 0,
    endContainer: textNode,
    endOffset: textNode.length,
    cloneRange() { return this; },
    intersectsNode: (node: unknown) => node === textNode,
  };
  const selection = {
    isCollapsed: false,
    rangeCount: 1,
    anchorNode: textNode as FakeText | null,
    focusNode: textNode as FakeText | null,
    anchorOffset: 0,
    focusOffset: textNode.length,
    getRangeAt: () => range,
    removeAllRanges() {
      removedRanges += 1;
      selection.isCollapsed = true;
      selection.rangeCount = 0;
      selection.anchorNode = null;
      selection.focusNode = null;
      selection.anchorOffset = 0;
      selection.focusOffset = 0;
    },
    setBaseAndExtent(anchor: FakeText, start: number, focus: FakeText, end: number) {
      selection.anchorNode = anchor;
      selection.focusNode = focus;
      selection.anchorOffset = start;
      selection.focusOffset = end;
      selection.isCollapsed = anchor === focus && start === end;
      selection.rangeCount = 1;
    },
  };

  const field = { value: "", style: {}, setAttribute() {}, focus() {}, select() {}, setSelectionRange() {}, remove() {} };
  const fakeWindow = {
    getSelection: () => selection,
    setTimeout(fn: () => void, delay = 0) {
      const id = nextTimerId++;
      timers.set(id, { fn, delay });
      return id;
    },
    clearTimeout(id: number) {
      timers.delete(id);
    },
    getComputedStyle: () => ({ display: "block", visibility: "visible" }),
  };

  const globals: Record<string, unknown> = {
    window: fakeWindow,
    navigator: {
      clipboard: {
        async writeText(text: string) {
          if (!outcome.clipboard) throw new Error("denied");
          written.push(text);
        },
      },
    },
    document: {
      activeElement: null,
      body: { append() {} },
      createElement: () => field,
      getSelection: () => selection,
      execCommand() {
        if (outcome.fallback) written.push(field.value);
        return outcome.fallback;
      },
      addEventListener(type: string, listener: (...args: any[]) => void) {
        if (!docListeners.has(type)) docListeners.set(type, new Set());
        docListeners.get(type)!.add(listener);
      },
      removeEventListener(type: string, listener: (...args: any[]) => void) {
        docListeners.get(type)?.delete(listener);
      },
      createTreeWalker() {
        let index = -1;
        return {
          currentNode: null as unknown,
          nextNode() {
            index += 1;
            if (index === 0) {
              this.currentNode = textNode;
              return true;
            }
            return false;
          },
        };
      },
    },
    Element: FakeElement,
    HTMLElement: FakeHTMLElement,
    HTMLTableCellElement: FakeHTMLTableCellElement,
    Text: FakeText,
    NodeFilter: { SHOW_TEXT: 4, FILTER_ACCEPT: 1, FILTER_REJECT: 2 },
    ResizeObserver: class { observe() {} disconnect() {} },
    MutationObserver: class { observe() {} disconnect() {} },
    requestAnimationFrame: () => 0,
    cancelAnimationFrame() {},
    getComputedStyle: fakeWindow.getComputedStyle,
  };

  const before = Object.keys(globals).map(key => [key, Object.getOwnPropertyDescriptor(globalThis, key)] as const);
  const unmounts: (() => void)[] = [];
  t.after(() => {
    for (const stop of unmounts.splice(0).reverse()) stop();
    before.forEach(([key, own]) => own ? Object.defineProperty(globalThis, key, own)
      : Reflect.deleteProperty(globalThis, key));
  });
  for (const [key, value] of Object.entries(globals)) Object.defineProperty(globalThis, key, { value, configurable: true });

  const flushTimers = (maxDelay: number) => {
    for (const [id, entry] of Array.from(timers.entries())) {
      if (entry.delay <= maxDelay) {
        timers.delete(id);
        entry.fn();
      }
    }
  };
  const triggerSelection = () => {
    for (const listener of docListeners.get("pointerup") ?? []) listener({});
    flushTimers(0);
  };

  return {
    rootNode,
    written,
    selection,
    timers,
    get removedRanges() { return removedRanges; },
    onCleanup(fn: () => void) { unmounts.push(fn); },
    flushTimers,
    triggerSelection,
  };
}

const sampleMessages = [{
  message: { id: "msg-1", role: "ASSISTANT", parts: [] } as unknown as MessageDto,
}] as const;

for (const [name, outcome] of Object.entries(outcomes)) {
  test(`reply-notes selection copy tells the truth and preserves selection on failure when ${name}`, async t => {
    const shown: { kind: "success" | "error"; text: string }[] = [];
    t.mock.method(toast, "success", (text: string) => shown.push({ kind: "success", text }));
    t.mock.method(toast, "error", (text: string) => shown.push({ kind: "error", text }));

    const env = setupReplyNotesEnv(t, outcome, "选中的回复正文");
    const layer = mountReplyComponent(
      () => ReplyNotesLayer({ draftKey: "conv-1", canAnnotate: true, messages: sampleMessages, onQuote() {} }),
      env.rootNode,
    );
    env.onCleanup(() => layer.unmount());

    await layer.settle();
    env.triggerSelection();
    await layer.settle();

    assert.ok(layer.find(({ props }) => props.role === "toolbar"), "selection toolbar should appear");
    layer.button(message.notes.copy).onClick();
    assert.equal(env.removedRanges, 0, "selection should not be cleared before copy settles");
    await layer.settle();

    if (outcome.copied) {
      assert.deepEqual(env.written, ["选中的回复正文"]);
      assert.deepEqual(shown, [{ kind: "success", text: message.notes.copied }]);
      assert.equal(env.removedRanges, 1, "selection should be cleared after copy succeeds");
      assert.equal(env.selection.isCollapsed, true);
      assert.equal(layer.find(({ props }) => props.role === "toolbar"), undefined, "toolbar should close after copy succeeds");
    } else {
      assert.deepEqual(env.written, []);
      assert.deepEqual(shown, [{ kind: "error", text: message.chat_message.copy_failed }]);
      assert.equal(env.removedRanges, 0, "selection must not be cleared when copy fails");
      assert.equal(env.selection.isCollapsed, false);
      assert.ok(layer.find(({ props }) => props.role === "toolbar"), "toolbar must stay open when copy fails");

      // Retrying from the still-open toolbar reports failure again without clearing selection
      layer.button(message.notes.copy).onClick();
      await layer.settle();
      assert.deepEqual(shown, [
        { kind: "error", text: message.chat_message.copy_failed },
        { kind: "error", text: message.chat_message.copy_failed },
      ]);
      assert.equal(env.removedRanges, 0);
      assert.ok(layer.find(({ props }) => props.role === "toolbar"));
    }
  });

  test(`reply-notes translation copy tells the truth and does not mark copied on failure when ${name}`, async t => {
    const shown: { kind: "success" | "error"; text: string }[] = [];
    t.mock.method(toast, "success", (text: string) => shown.push({ kind: "success", text }));
    t.mock.method(toast, "error", (text: string) => shown.push({ kind: "error", text }));
    t.mock.method(globalThis, "fetch", async () => sseResponse('event: done\ndata: {"text":"译文正文"}\n\n'));

    const env = setupReplyNotesEnv(t, outcome, "Original text");
    const layer = mountReplyComponent(
      () => ReplyNotesLayer({ draftKey: "conv-1", canAnnotate: true, messages: sampleMessages, onQuote() {} }),
      env.rootNode,
    );
    env.onCleanup(() => layer.unmount());

    await layer.settle();
    env.triggerSelection();
    await layer.settle();

    layer.button(message.notes.translate).onClick();
    await layer.settle();

    const translationEl = layer.find(({ type }) => (type as { name?: string }).name === "Translation");
    assert.ok(translationEl, "Translation card should render");

    const translation = mountReplyComponent(
      () => (translationEl.type as (props: Record<string, any>) => unknown)(translationEl.props),
    );
    env.onCleanup(() => translation.unmount());
    await translation.settle();

    const findCopyButton = () => translation.find(({ props }) => props["aria-label"] === message.notes.copy_translation);
    const beforeClick = findCopyButton();
    assert.ok(beforeClick, "copy translation button should render");
    assert.equal(beforeClick.props.disabled, false, "copy button should be enabled after translation finishes");
    assert.equal(beforeClick.props.children.type, Copy);

    beforeClick.props.onClick();
    await translation.settle();

    const afterClick = findCopyButton()!;
    if (outcome.copied) {
      assert.deepEqual(env.written, ["译文正文"]);
      assert.deepEqual(shown, []);
      assert.equal(afterClick.props.children.type, Check, "icon should switch to Check after copy succeeds");
      assert.ok([...env.timers.values()].some(entry => entry.delay === 1500), "1500ms reset timer should be scheduled");
      env.flushTimers(1500);
      await translation.settle();
      assert.equal(findCopyButton()!.props.children.type, Copy, "icon should reset back to Copy after 1500ms");
    } else {
      assert.deepEqual(env.written, []);
      assert.deepEqual(shown, [{ kind: "error", text: message.chat_message.copy_failed }]);
      assert.equal(afterClick.props.children.type, Copy, "icon must remain Copy when copy fails");
      assert.equal([...env.timers.values()].some(entry => entry.delay === 1500), false);

      // Retrying still reports failure and never marks copied
      afterClick.props.onClick();
      await translation.settle();
      assert.deepEqual(shown, [
        { kind: "error", text: message.chat_message.copy_failed },
        { kind: "error", text: message.chat_message.copy_failed },
      ]);
      assert.equal(findCopyButton()!.props.children.type, Copy);
    }
  });
}
