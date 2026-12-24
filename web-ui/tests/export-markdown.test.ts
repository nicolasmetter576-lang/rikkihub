import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { register } from "node:module";
import i18next from "i18next";
import { initReactI18next } from "react-i18next";

register("./helpers/svg-stub-loader.mjs", import.meta.url);

import {
  convertConversationToMarkdown,
  convertMessageToMarkdown,
  exportConversationToMarkdownAsync,
  exportMessageToMarkdownAsync,
} from "../app/lib/export-markdown";
import { onWebAuthRequired } from "../app/services/api";
import type { ConversationDto, MessageDto } from "../app/types";
import en from "../app/locales/en-US/message.json";
import zh from "../app/locales/zh-CN/message.json";

await i18next.use(initReactI18next).init({
  lng: "zh-CN",
  resources: { "en-US": { message: en }, "zh-CN": { message: zh } },
  interpolation: { escapeValue: false },
});

const PNG_BYTES = new Uint8Array([
  0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x00, 0x00, 0x0d,
]);

test("sync convertMessageToMarkdown and convertConversationToMarkdown mask pending/preview and never leak file://", async () => {
  await i18next.changeLanguage("zh-CN");
  const message: MessageDto = {
    id: "m1",
    role: "ASSISTANT",
    createdAt: "2026-12-24T00:00:00.000Z",
    parts: [
      { type: "text", text: "第一段" },
      { type: "image", url: "", metadata: { image_stage: "pending" } },
      { type: "image", url: "data:image/png;base64," },
      { type: "image", url: "data:image/png;base64,UA==", metadata: { image_stage: "preview" } },
      { type: "image", url: "file:///data/user/0/demo/files/upload/final.png" },
      { type: "image", url: "https://example.com/public.png" },
    ],
  };

  const md = convertMessageToMarkdown(message, false);
  assert.ok(md.includes("第一段"));
  assert.ok(md.includes(`[${zh.image.incomplete_export}]`));
  assert.ok(md.includes(`[${zh.image.export_failed}]`));
  assert.ok(md.includes("![image](https://example.com/public.png)"));
  assert.ok(!md.includes("file:///data/"), "sync message export must never leak phone file:// path");
  assert.ok(!md.includes("data:image/png;base64,UA=="), "sync export must not leak preview base64");

  await i18next.changeLanguage("en-US");
  const conv: ConversationDto = {
    id: "c1",
    assistantId: "a1",
    title: "Demo",
    isPinned: false,
    createAt: 1,
    updateAt: 1,
    isGenerating: false,
    chatSuggestions: [],
    messages: [{ id: "n1", selectIndex: 0, messages: [message] }],
  };
  const convMd = convertConversationToMarkdown(conv, false);
  assert.ok(convMd.includes(`[${en.image.incomplete_export}]`));
  assert.ok(convMd.includes(`[${en.image.export_failed}]`));
  assert.ok(!convMd.includes("file:///data/"));
});

test("async export embeds managed local file:// as real MIME data URI, preserves http(s), and degrades failures safely", async () => {
  await i18next.changeLanguage("zh-CN");
  const requestedPaths: string[] = [];
  const fetchBlob = async (apiPath: string): Promise<Blob> => {
    requestedPaths.push(apiPath);
    if (apiPath === "files/path/upload/ok.webp") {
      return new Blob([new Uint8Array([0x52, 0x49, 0x46, 0x46, 0, 0, 0, 0, 0x57, 0x45, 0x42, 0x50])], {
        type: "image/webp",
      });
    }
    if (apiPath === "files/path/upload/missing.png") {
      throw new Error("HTTP 404");
    }
    if (apiPath === "files/path/upload/html-error.png") {
      return new Blob(["<html>error</html>"], { type: "text/html" });
    }
    return new Blob([PNG_BYTES], { type: "image/png" });
  };

  const message: MessageDto = {
    id: "m2",
    role: "ASSISTANT",
    createdAt: "2026-12-24T00:00:00.000Z",
    parts: [
      { type: "text", text: "正文开始" },
      { type: "image", url: "data:image/png;base64,UA==", metadata: { image_stage: "preview" } },
      { type: "image", url: "file:///data/user/0/demo/files/upload/ok.webp" },
      { type: "image", url: "file:///data/user/0/demo/files/upload/missing.png" },
      { type: "image", url: "file:///data/user/0/demo/files/upload/html-error.png" },
      { type: "image", url: "file:///unrecognized/private.png" },
      { type: "image", url: "https://cdn.example.com/remote.jpg" },
      { type: "text", text: "正文结束" },
    ],
  };

  const md = await exportMessageToMarkdownAsync(message, false, { fetchBlob });
  assert.deepEqual(requestedPaths, [
    "files/path/upload/ok.webp",
    "files/path/upload/missing.png",
    "files/path/upload/html-error.png",
  ]);
  assert.ok(md.includes("正文开始"));
  assert.ok(md.includes("正文结束"));
  assert.ok(md.includes(`[${zh.image.incomplete_export}]`));
  assert.ok(md.includes("![image](data:image/webp;base64,"));
  assert.ok(md.includes(`[${zh.image.export_failed}]`));
  assert.ok(md.includes("![image](https://cdn.example.com/remote.jpg)"));
  assert.ok(!md.includes("file:///"), "async export must never leak file:// URI");
  assert.ok(!md.includes("(null)"), "async export must never emit null");
  assert.ok(!md.includes("data:image/png;base64,UA=="), "preview must not be exported");

  // Conversation async export caches repeated file URIs and keeps full text
  requestedPaths.length = 0;
  const conv: ConversationDto = {
    id: "c2",
    assistantId: "a1",
    title: "Export Test",
    isPinned: false,
    createAt: 1,
    updateAt: 1,
    isGenerating: false,
    chatSuggestions: [],
    messages: [
      {
        id: "n1",
        selectIndex: 0,
        messages: [
          {
            id: "m-a",
            role: "ASSISTANT",
            createdAt: "2026-12-24T00:00:00.000Z",
            parts: [
              { type: "image", url: "file:///data/user/0/demo/files/upload/ok.webp" },
              { type: "image", url: "file:///data/user/0/demo/files/upload/ok.webp" },
            ],
          },
        ],
      },
    ],
  };
  const convMd = await exportConversationToMarkdownAsync(conv, false, { fetchBlob });
  assert.deepEqual(requestedPaths, ["files/path/upload/ok.webp"]);
  assert.equal(convMd.match(/!\[image\]\(data:image\/webp;base64,/g)?.length, 2);
});

test("async export 401 goes through api.ts handleError -> dispatchWebAuthRequired", async () => {
  await i18next.changeLanguage("en-US");
  const realFetch = globalThis.fetch;
  const realWindow = globalThis.window;
  const realRequest = globalThis.Request;

  const target = new EventTarget();
  const dispatched: Array<{ message: string; code: number; disabled?: boolean }> = [];
  (globalThis as Record<string, unknown>).window = target;
  // Support relative URLs like "/api/files/path/..." in Node's Request constructor for ky
  globalThis.Request = class extends realRequest {
    constructor(input: RequestInfo | URL, init?: RequestInit) {
      const normalized =
        typeof input === "string" && input.startsWith("/") ? `http://127.0.0.1${input}` : input;
      super(normalized, init);
    }
  } as typeof Request;

  const unsubscribe = onWebAuthRequired((detail) => {
    dispatched.push(detail);
  });

  globalThis.fetch = (async () =>
    new Response(JSON.stringify({ error: "Unauthorized", code: 401 }), {
      status: 401,
      headers: { "Content-Type": "application/json" },
    })) as typeof fetch;

  try {
    const md = await exportMessageToMarkdownAsync(
      {
        id: "m-auth",
        role: "ASSISTANT",
        createdAt: "2026-12-24T00:00:00.000Z",
        parts: [
          { type: "text", text: "Hello" },
          { type: "image", url: "file:///data/user/0/demo/files/upload/secret.png" },
        ],
      },
      false,
    );
    assert.equal(dispatched.length, 1, "401 must dispatch rikkihub:web-auth-required");
    assert.equal(dispatched[0].code, 401);
    assert.ok(md.includes("Hello"));
    assert.ok(md.includes(`[${en.image.export_failed}]`));
    assert.ok(!md.includes("file:///data/"));
  } finally {
    unsubscribe();
    globalThis.fetch = realFetch;
    globalThis.Request = realRequest;
    if (realWindow === undefined) {
      delete (globalThis as Record<string, unknown>).window;
    } else {
      globalThis.window = realWindow;
    }
  }
});

test("copy formatting masks preview, local file:// and data:image URIs while keeping remote URLs", async () => {
  await i18next.changeLanguage("zh-CN");
  const { formatPartForCopy } = await import("../app/components/message/chat-message");
  const t = i18next.getFixedT("zh-CN", "message");

  assert.equal(
    formatPartForCopy({ type: "image", url: "", metadata: { image_stage: "pending" } }, t),
    `[${zh.image.incomplete_export}]`,
  );
  assert.equal(
    formatPartForCopy(
      { type: "image", url: "data:image/png;base64,iVBORw0KGgo=", metadata: { image_stage: "preview" } },
      t,
    ),
    `[${zh.image.incomplete_export}]`,
  );
  assert.equal(
    formatPartForCopy({ type: "image", url: "file:///data/user/0/demo/files/upload/final.png" }, t),
    `[${zh.chat_message.copy_image}]`,
  );
  assert.equal(
    formatPartForCopy({ type: "image", url: "data:image/png;base64,AAAA1234" }, t),
    `[${zh.chat_message.copy_image}]`,
  );
  assert.equal(
    formatPartForCopy({ type: "image", url: "https://example.com/cat.png" }, t),
    `[${zh.chat_message.copy_image}] https://example.com/cat.png`,
  );
});

test("chat-message and conversations wire async export with re-entrancy protection", () => {
  const chatMessageSource = readFileSync(
    new URL("../app/components/message/chat-message.tsx", import.meta.url),
    "utf8",
  );
  const conversationsSource = readFileSync(
    new URL("../app/routes/conversations.tsx", import.meta.url),
    "utf8",
  );
  assert.ok(chatMessageSource.includes("exportMessageToMarkdownAsync"));
  assert.ok(chatMessageSource.includes("exportingRef.current"));
  assert.ok(conversationsSource.includes("exportConversationToMarkdownAsync"));
  assert.ok(conversationsSource.includes("exportingConversationRef.current"));
});
