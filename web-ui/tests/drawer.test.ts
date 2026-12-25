import assert from "node:assert/strict";
import test from "node:test";
import { DrawerContent } from "../app/components/ui/drawer";
import { mountHooks } from "./helpers/hook-harness";

test("only Esc lets the page be clicked through a closing drawer", () => {
  const drawer = mountHooks(() => DrawerContent({}));
  const layers = () => [drawer.find(({ type }) => (type as { name?: string }).name === "DrawerOverlay")!,
    drawer.find(({ props }) => props["data-slot"] === "drawer-content")!];
  const clickThrough = () => layers().map(({ props }) =>
    String(props.className ?? "").includes("data-[state=closed]:pointer-events-none!"));
  const content = () => layers()[1].props;
  const animate = (state: string) => content().onAnimationStart({ currentTarget: { dataset: { state } } });

  animate("open");
  assert.deepEqual(clickThrough(), [false, false], "a press that closes the drawer must not reach the page");
  content().onEscapeKeyDown({ defaultPrevented: false });
  animate("closed");
  assert.deepEqual(clickThrough(), [true, true]);
  animate("open");
  assert.deepEqual(clickThrough(), [false, false], "reopening forgets the last Esc");
});

test("an Esc kept by something inside the drawer does not count as closing it", () => {
  const drawer = mountHooks(() => DrawerContent({ onEscapeKeyDown: event => event.preventDefault() }));
  const content = () => drawer.find(({ props }) => props["data-slot"] === "drawer-content")!.props;
  const event = { defaultPrevented: false, preventDefault() { this.defaultPrevented = true; } };
  content().onEscapeKeyDown(event);
  assert.ok(!content().className.includes("pointer-events-none!"));
});
