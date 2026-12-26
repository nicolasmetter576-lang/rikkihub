/** 侧边栏提示看不见时不能留着：Radix 的提示层只要挂着，就会先吃掉一次 Esc。 */
import assert from "node:assert/strict";
import test from "node:test";
import * as React from "react";

import { SidebarIconTooltip } from "../app/components/sidebar-icon-mode";
import { SidebarProvider } from "../app/components/ui/sidebar";
import { Tooltip, TooltipContent } from "../app/components/ui/tooltip";
import { mountHooks } from "./helpers/hook-harness";

interface Setup {
  open: boolean;
  width?: number;
  collapsedOnly?: boolean;
}

function mount(t: test.TestContext, { open, width = 1280, collapsedOnly }: Setup) {
  const before = Object.getOwnPropertyDescriptor(globalThis, "window");
  Object.defineProperty(globalThis, "window", {
    configurable: true,
    value: { innerWidth: width, addEventListener() {}, removeEventListener() {} },
  });
  const provider = mountHooks(() => SidebarProvider({ defaultOpen: open }));
  const { type, props } = provider.find(({ props }) => props.value?.toggleSidebar)!;
  const context = type as unknown as { _currentValue: unknown };
  const previous = context._currentValue;
  context._currentValue = props.value;
  t.after(() => {
    context._currentValue = previous;
    if (before) Object.defineProperty(globalThis, "window", before);
    else Reflect.deleteProperty(globalThis, "window");
  });
  const view = mountHooks(() =>
    SidebarIconTooltip({ label: "Search", collapsedOnly, children: React.createElement("button") }));
  return {
    content: view.find(({ type }) => type === TooltipContent),
    root: view.find(({ type }) => type === Tooltip)!.props,
  };
}

const cases: [string, Setup, boolean][] = [
  ["expanded sidebar, label already on the button", { open: true, collapsedOnly: true }, false],
  ["phone width", { open: false, width: 500 }, false],
  ["icon rail", { open: false, collapsedOnly: true }, true],
  ["expanded sidebar, icon-only button", { open: true }, true],
];

for (const [name, setup, shown] of cases) {
  test(`${name}: ${shown ? "the hint is there" : "no unseen hint is left to take Esc"}`, t => {
    const { content, root } = mount(t, setup);
    assert.equal(Boolean(content), shown);
    assert.equal(Boolean(root.disableHoverableContent), !shown,
      "an unseen hint must close on leave, or it pops up when the sidebar collapses");
  });
}
