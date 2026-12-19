import test from "node:test";
import assert from "node:assert/strict";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import i18next from "i18next";
import { initReactI18next } from "react-i18next";

import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { ConfigurationChanges } from "../app/components/message/configuration-result";
import en from "../app/locales/en-US/message.json";
import zh from "../app/locales/zh-CN/message.json";

await i18next.use(initReactI18next).init({
  lng: "en-US",
  defaultNS: "message",
  resources: { "en-US": { message: en } },
  interpolation: { escapeValue: false },
});

test("both languages have every key and a label for every configuration status the server can send", () => {
  const keys = (obj: unknown, prefix = ""): string[] =>
    Object.entries(obj as Record<string, unknown>).flatMap(([key, value]) =>
      value && typeof value === "object" ? keys(value, `${prefix}${key}.`) : [`${prefix}${key}`],
    );
  assert.deepEqual(keys(zh.configuration).sort(), keys(en.configuration).sort());
  for (const status of ["running", "applied", "failed", "undone", "confirm_delete", "kept", "permission", "unknown"]) {
    assert.ok((en.configuration.status as Record<string, string>)[status], `status ${status}`);
  }
});

test("a saved change renders with the undo button on the reply", () => {
  const html = renderToStaticMarkup(createElement(QueryClientProvider, { client: new QueryClient() },
    createElement(ConfigurationChanges, { result: {
      conversationId: "c", messageId: "m", revision: 1,
      items: [{ id: "1", title: "Quick message", status: "applied", reason: "", diff: [] }],
    } }),
  ));
  assert.match(html, /Quick message · Applied/);
  assert.match(html, /Undo settings change/);
});
