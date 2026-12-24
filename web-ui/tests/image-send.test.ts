import test from "node:test";
import assert from "node:assert/strict";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { MemoryRouter } from "react-router";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import i18next from "i18next";
import { initReactI18next } from "react-i18next";

import { ChatInput, otherImageSend, toMessageParts } from "../app/components/input/chat-input";
import zhInput from "../app/locales/zh-CN/input.json";
import type { ImagePart, ImageSend, UIMessagePart, UploadedFileDto, UploadedImageDto } from "../app/types";

await i18next.use(initReactI18next).init({
  lng: "zh-CN",
  defaultNS: "input",
  resources: { "zh-CN": { input: zhInput } },
  interpolation: { escapeValue: false },
});

const original: ImageSend = { compression: null, stripMetadata: true };
const compressed: ImageSend = {
  compression: { maxEdge: 2560, format: "auto", quality: 88, maxKilobytes: 0, keepLongImageWidth: true },
  stripMetadata: true,
};
const before = { width: 9000, height: 6000, bytes: 12_000_000 };
const after = { width: 2560, height: 1706, bytes: 900_000 };

const file = (id: number, name: string, mime: string, image?: Partial<UploadedImageDto>): UploadedFileDto => ({
  id, url: `file:///data/upload/${name}`, fileName: name, mime, size: 1,
  ...(image && { image: { send: null, original, compressed, before: null, after: null, ...image } }),
});
const small = (id: number) => file(id, `small-${id}.png`, "image/png", { send: original });
const large = (id: number) => file(id, `large-${id}.jpg`, "image/jpeg", { before, after });
const never = () => assert.fail("nothing to ask");
const image = async (upload: UploadedFileDto, compress = true) =>
  (await toMessageParts([upload], async () => compress))[0] as ImagePart;

function renderAttachments(attachments: UIMessagePart[]) {
  return renderToStaticMarkup(createElement(QueryClientProvider, { client: new QueryClient() },
    createElement(MemoryRouter, {}, createElement(ChatInput, {
      value: "", attachments, draftKey: "d",
      onValueChange: () => {}, onAddParts: () => {}, onRemovePart: () => {}, onSend: () => {},
    }))));
}

for (const compress of [true, false]) {
  test(`one question covers every oversized image and keeps the order (compress: ${compress})`, async () => {
    const files = [large(1), file(2, "a.pdf", "application/pdf"), small(3), large(4)];
    const asked: number[][] = [];
    const parts = await toMessageParts(files, async (images) => {
      asked.push(images.map((item) => item.id));
      return compress;
    });
    assert.deepEqual(asked, [[1, 4]]);
    assert.deepEqual(parts.map((part) => part.metadata?.fileId), [1, 2, 3, 4]);
    const chosen = compress ? compressed : original;
    assert.deepEqual(parts.map((part) => part.type === "image" ? part.send : undefined), [chosen, undefined, original, chosen]);
  });
}

test("decided and unreadable images are added without asking", async () => {
  const parts = await toMessageParts([
    small(10),
    file(11, "auto.jpg", "image/jpeg", { send: compressed, before }),
    file(12, "broken.jpg", "image/jpeg"),
    file(13, "drawing.svg", "image/svg+xml"),
  ], never);
  assert.deepEqual(parts.map((part) => (part as ImagePart).send), [original, compressed, undefined, undefined]);
  assert.ok(!("send" in parts[2]) && !("send" in parts[3]));
});

test("an oversized image can be switched both ways, a small one cannot", async () => {
  const sentOriginal = await image(large(20), false);
  assert.deepEqual(otherImageSend(sentOriginal), compressed);
  assert.deepEqual(otherImageSend({ ...sentOriginal, send: compressed }), original);
  const automatic = await image(file(21, "auto-original.jpg", "image/jpeg", { send: original, before }));
  assert.deepEqual(otherImageSend(automatic), compressed);
  assert.equal(otherImageSend(await image(small(22))), undefined);
});

test("only oversized images show the compression switch in the composer", async () => {
  const button = />(✓ )?压缩<\/button>/;
  assert.match(renderAttachments([await image(large(30))]), /aria-pressed="true"[^>]*>✓ 压缩<\/button>/);
  assert.match(renderAttachments([await image(large(31), false)]), /aria-pressed="false"[^>]*>压缩<\/button>/);
  assert.doesNotMatch(renderAttachments([await image(small(32))]), button);
  assert.doesNotMatch(renderAttachments([{ ...await image(large(33)), originalDetail: true }]), button);
});
