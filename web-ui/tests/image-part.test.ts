import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { register } from "node:module";
import * as React from "react";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import i18next from "i18next";
import { initReactI18next } from "react-i18next";

import {
  applyImageLoadEvent,
  getEffectiveImageLoadStatus,
  ImagePart,
  type ImageLoadState,
} from "../app/components/message/parts/image-part";
import {
  getImageStage,
  isEmptyImageDataUrl,
  isTemporaryImagePart,
  resolveFileUrl,
} from "../app/lib/files";
import en from "../app/locales/en-US/message.json";
import zh from "../app/locales/zh-CN/message.json";

register("./helpers/svg-stub-loader.mjs", import.meta.url);
const { MessageParts } = await import("../app/components/message/message-part");

await i18next.use(initReactI18next).init({
  lng: "zh-CN",
  resources: { "en-US": { message: en }, "zh-CN": { message: zh } },
  interpolation: { escapeValue: false },
});

test("image stage and empty data URL detection handle pending, preview, empty and final images", () => {
  assert.equal(getImageStage({ image_stage: "pending" }), "pending");
  assert.equal(getImageStage({ image_stage: "preview" }), "preview");
  assert.equal(getImageStage({ image_stage: "final" }), null);
  assert.equal(getImageStage(undefined), null);

  assert.equal(isEmptyImageDataUrl(""), true);
  assert.equal(isEmptyImageDataUrl("   "), true);
  assert.equal(isEmptyImageDataUrl("data:image/png;base64,"), true);
  assert.equal(isEmptyImageDataUrl("data:image/jpeg;base64,   "), true);
  assert.equal(isEmptyImageDataUrl("data:image/png;base64,iVBORw0KGgo="), false);
  assert.equal(isEmptyImageDataUrl("file:///data/user/0/demo/files/upload/final.png"), false);

  assert.equal(isTemporaryImagePart("data:image/png;base64,"), true);
  assert.equal(isTemporaryImagePart("data:image/png;base64,QQ==", { image_stage: "pending" }), true);
  assert.equal(isTemporaryImagePart("data:image/png;base64,QQ==", { image_stage: "preview" }), true);
  assert.equal(isTemporaryImagePart("file:///data/user/0/demo/files/upload/final.png"), false);
});

test("state bound to resolvedSrc recovers from error across preview and final URLs and ignores late callbacks", () => {
  const brokenSrc = resolveFileUrl("https://example.invalid/broken.png");
  const previewSrc = "data:image/png;base64,iVBORw0KGgo=";
  const finalSrc = resolveFileUrl("file:///data/user/0/demo/files/upload/final.png");
  assert.equal(finalSrc, "/api/files/path/upload/final.png");

  // 1. Broken URL fails
  let state: ImageLoadState = { src: brokenSrc, status: "loading" };
  state = applyImageLoadEvent(state, brokenSrc, brokenSrc, "error", brokenSrc);
  assert.equal(getEffectiveImageLoadStatus(state, brokenSrc), "error");

  // 2. Switching to preview immediately resets effective status to loading (never stuck in error)
  assert.equal(getEffectiveImageLoadStatus(state, previewSrc), "loading");

  // 3. Late onError from brokenSrc does NOT pollute previewSrc
  state = applyImageLoadEvent(state, previewSrc, brokenSrc, "error", brokenSrc);
  assert.equal(getEffectiveImageLoadStatus(state, previewSrc), "loading");

  // 4. Preview loads cleanly
  state = applyImageLoadEvent(state, previewSrc, previewSrc, "loaded", previewSrc);
  assert.equal(getEffectiveImageLoadStatus(state, previewSrc), "loaded");

  // 5. Transitioning from preview to final managed file resets effective status to loading
  assert.equal(getEffectiveImageLoadStatus(state, finalSrc), "loading");

  // 6. Late onError or onLoad from previewSrc (or mismatched DOM src) cannot pollute finalSrc
  state = applyImageLoadEvent(state, finalSrc, previewSrc, "error", previewSrc);
  assert.equal(getEffectiveImageLoadStatus(state, finalSrc), "loading");
  state = applyImageLoadEvent(state, finalSrc, finalSrc, "error", previewSrc);
  assert.equal(getEffectiveImageLoadStatus(state, finalSrc), "loading");

  // 7. Final image loads cleanly
  state = applyImageLoadEvent(state, finalSrc, finalSrc, "loaded", finalSrc);
  assert.equal(getEffectiveImageLoadStatus(state, finalSrc), "loaded");
});

test("ImagePart component keeps same hook slots across empty -> error -> preview -> final and ignores stale onError", () => {
  const internals = (
    React as unknown as {
      __CLIENT_INTERNALS_DO_NOT_USE_OR_WARN_USERS_THEY_CANNOT_UPGRADE?: { H: unknown };
    }
  ).__CLIENT_INTERNALS_DO_NOT_USE_OR_WARN_USERS_THEY_CANNOT_UPGRADE;
  assert.ok(internals, "React 19 client internals available in test harness");

  const slots: unknown[] = [];
  let cursor = 0;
  const dispatcher = {
    useState<T>(init: T | (() => T)) {
      const idx = cursor++;
      if (!(idx in slots)) slots[idx] = typeof init === "function" ? (init as () => T)() : init;
      const setState = (next: T | ((prev: T) => T)) => {
        slots[idx] = typeof next === "function" ? (next as (prev: T) => T)(slots[idx] as T) : next;
      };
      return [slots[idx] as T, setState] as const;
    },
    useRef<T>(init: T) {
      const idx = cursor++;
      if (!(idx in slots)) slots[idx] = { current: init };
      return slots[idx] as { current: T };
    },
    useEffect() {
      cursor++;
    },
    useCallback<T>(fn: T) {
      const idx = cursor++;
      slots[idx] = fn;
      return fn;
    },
    useContext<T>(ctx: { _currentValue: T }) {
      return ctx._currentValue;
    },
    useMemo<T>(factory: () => T) {
      return factory();
    },
    useSyncExternalStore<T>(_subscribe: unknown, getSnapshot: () => T) {
      return getSnapshot();
    },
    useDebugValue() {},
  };

  function findElement(
    node: unknown,
    predicate: (el: React.ReactElement<Record<string, unknown>>) => boolean,
  ): React.ReactElement<Record<string, unknown>> | null {
    if (!node || typeof node !== "object") return null;
    if (Array.isArray(node)) {
      for (const child of node) {
        const hit = findElement(child, predicate);
        if (hit) return hit;
      }
      return null;
    }
    const el = node as React.ReactElement<Record<string, unknown>>;
    if (predicate(el)) return el;
    return findElement(el.props?.children, predicate);
  }

  const renderWithSameSlots = (props: { url: string; metadata?: Record<string, unknown> | null }) => {
    const prev = internals.H;
    internals.H = dispatcher;
    cursor = 0;
    try {
      return ImagePart(props);
    } finally {
      internals.H = prev;
    }
  };

  // Step 1: empty data prefix -> generating placeholder, no <img>
  const tree1 = renderWithSameSlots({ url: "data:image/png;base64," });
  assert.equal(findElement(tree1, (el) => el.type === "img"), null);

  // Step 2: broken image triggers onError
  const tree2 = renderWithSameSlots({ url: "https://broken.invalid/first.png" });
  const img2 = findElement(tree2, (el) => el.type === "img");
  assert.ok(img2);
  const staleBrokenOnError = img2.props.onError as () => void;
  staleBrokenOnError();
  const tree2Err = renderWithSameSlots({ url: "https://broken.invalid/first.png" });
  assert.equal(findElement(tree2Err, (el) => el.type === "img"), null);
  assert.ok(findElement(tree2Err, (el) => el.props?.role === "alert"));

  // Step 3: preview URL recovers immediately, ignores late onError from Step 2, and loads
  const previewProps = {
    url: "data:image/png;base64,iVBORw0KGgo=",
    metadata: { image_stage: "preview" },
  };
  const tree3 = renderWithSameSlots(previewProps);
  const img3 = findElement(tree3, (el) => el.type === "img");
  assert.ok(img3, "preview URL must recover from prior error in same hook slots");
  const stalePreviewOnError = img3.props.onError as () => void;
  staleBrokenOnError();
  const tree3AfterLateErr = renderWithSameSlots(previewProps);
  assert.ok(findElement(tree3AfterLateErr, (el) => el.type === "img"), "stale onError must not pollute preview");
  (img3.props.onLoad as () => void)();

  // Step 4: final file:// URL resolves to /api/files/path/..., ignores stale preview onError, and loads
  const finalProps = { url: "file:///data/user/0/demo/files/upload/final.png" };
  const tree4 = renderWithSameSlots(finalProps);
  const img4 = findElement(tree4, (el) => el.type === "img");
  assert.ok(img4);
  assert.equal(img4.props.src, "/api/files/path/upload/final.png");
  stalePreviewOnError();
  const tree4AfterStaleErr = renderWithSameSlots(finalProps);
  const img4Again = findElement(tree4AfterStaleErr, (el) => el.type === "img");
  assert.ok(img4Again, "stale preview onError must not break final image");
  (img4Again.props.onLoad as () => void)();
  const tree4Loaded = renderWithSameSlots(finalProps);
  const loadedImg = findElement(tree4Loaded, (el) => el.type === "img");
  assert.ok(loadedImg);
  assert.match(String(loadedImg.props.className), /\bblock\b/);
  assert.ok(findElement(tree4Loaded, (el) => el.type === "a" && el.props.download === "final.png"));
});

test("empty URL, empty base64 prefix and pending stage render generating skeleton without <img> or error", async () => {
  for (const [lng, locale] of [
    ["zh-CN", zh],
    ["en-US", en],
  ] as const) {
    await i18next.changeLanguage(lng);
    for (const props of [
      { url: "" },
      { url: "data:image/png;base64," },
      { url: "data:image/webp;base64,   " },
      { url: "", metadata: { image_stage: "pending" } },
      { url: "data:image/png;base64,", metadata: { image_stage: "pending" } },
    ]) {
      const html = renderToStaticMarkup(createElement(ImagePart, props));
      assert.ok(html.includes(locale.image.generating), `expected generating text for ${lng}`);
      assert.ok(html.includes('data-image-stage="pending"'));
      assert.doesNotMatch(html, /<img\b/, "pending/empty placeholder must not render <img>");
      assert.doesNotMatch(html, /role="alert"/, "pending/empty placeholder must not render error state");
      assert.doesNotMatch(html, /<a\b/, "pending/empty placeholder must not render open/download links");
    }
  }
});

test("preview stage renders preview badge without open/download links; final image renders both", async () => {
  const previewUrl = "data:image/png;base64,iVBORw0KGgo=";
  const finalUrl = "file:///data/user/0/demo/files/upload/final.png";

  for (const [lng, locale] of [
    ["zh-CN", zh],
    ["en-US", en],
  ] as const) {
    await i18next.changeLanguage(lng);

    const previewHtml = renderToStaticMarkup(
      createElement(ImagePart, { url: previewUrl, metadata: { image_stage: "preview" } }),
    );
    assert.ok(previewHtml.includes("<img"));
    assert.ok(previewHtml.includes('data-image-stage="preview"'));
    assert.ok(previewHtml.includes(locale.image.preview));
    assert.ok(previewHtml.includes(locale.image.loading));
    assert.doesNotMatch(previewHtml, /<a\b/, "preview must not expose open/download links");

    const finalHtml = renderToStaticMarkup(createElement(ImagePart, { url: finalUrl }));
    assert.ok(finalHtml.includes("<img"));
    assert.ok(finalHtml.includes('src="/api/files/path/upload/final.png"'));
    assert.ok(finalHtml.includes('data-image-stage="final"'));
    assert.ok(finalHtml.includes(locale.image.open_original));
    assert.ok(finalHtml.includes(locale.image.download));
    assert.ok(finalHtml.includes('download="final.png"'));
    assert.ok(!finalHtml.includes("data-image-preview-badge"));
  }
});

test("MessageParts forwards metadata and tool-part compatibility holds when metadata is omitted", async () => {
  await i18next.changeLanguage("zh-CN");
  const html = renderToStaticMarkup(
    createElement(MessageParts, {
      parts: [
        { type: "image", url: "data:image/png;base64,iVBORw0KGgo=", metadata: { image_stage: "preview" } },
      ],
    }),
  );
  assert.ok(html.includes(zh.image.preview));
  assert.doesNotMatch(html, /<a\b/);

  // Direct call matching tool-part.tsx:2259 without metadata prop
  const toolImgHtml = renderToStaticMarkup(
    createElement(ImagePart, { url: "file:///data/user/0/demo/files/upload/tool.png" }),
  );
  assert.ok(toolImgHtml.includes('src="/api/files/path/upload/tool.png"'));
  assert.ok(toolImgHtml.includes(zh.image.open_original));
});

test("image-part has no hardcoded English UI strings and avoids large Base64 React keys", () => {
  const source = readFileSync(
    new URL("../app/components/message/parts/image-part.tsx", import.meta.url),
    "utf8",
  );
  assert.doesNotMatch(source, /Failed to load image|Loading image\.\.\.|Message attachment/);
  assert.doesNotMatch(source, /\bkey=\{(?:url|resolvedSrc|imageUrl)\}/);
  assert.deepEqual(Object.keys(en.image).sort(), Object.keys(zh.image).sort());
});
