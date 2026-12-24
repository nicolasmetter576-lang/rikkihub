import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import i18next from "i18next";
import { initReactI18next } from "react-i18next";

import {
  AccountPicker,
  CodexNotice,
  evaluateCodexImageHints,
  hasImageGenConflict,
  hasModelImageGeneration,
  isCodexImageGenEnabled,
  isKnownLiteModelSlug,
  localizeCodexConflict,
  parseCodexConflictCodes,
  parseCodexTrial,
  resolveCodexImageMode,
  type CodexControls,
  type CodexDialogView,
} from "../app/components/input/codex-controls";
import type { CodexAccountView } from "../app/overlay/components/settings/codex-accounts";
import enSettings from "../app/overlay/locales/en-US/settings.json";
import zhSettings from "../app/overlay/locales/zh-CN/settings.json";

await i18next.use(initReactI18next).init({
  lng: "zh-CN",
  resources: { "en-US": { settings: enSettings }, "zh-CN": { settings: zhSettings } },
  interpolation: { escapeValue: false },
});

function makeAccount(overrides: Partial<CodexAccountView> & { key: string; label: string }): CodexAccountView {
  return {
    enabled: true,
    available: true,
    freePlan: false,
    models: [{ slug: "gpt-5.5", image: true, useResponsesLite: false }],
    catalogAt: 1,
    stale: false,
    status: "AVAILABLE",
    ...overrides,
  };
}

function makeControls(overrides: Partial<CodexControls> = {}): CodexControls {
  const t = i18next.getFixedT(i18next.language, "settings");
  const baseEntries = overrides.entries ?? [makeAccount({ key: "acc-plus", label: "plus@example.com" })];
  const baseUsable = overrides.usable ?? baseEntries;
  return {
    t: t as CodexControls["t"],
    ready: true,
    entries: baseEntries,
    usable: baseUsable,
    fast: false,
    missing: false,
    dialog: {},
    limits: "",
    modelHasImageGen: false,
    imageMode: "default",
    imageHints: { liteHint: null, accountHint: null },
    running: [],
    enabled: true,
    original: false,
    canFast: false,
    notice: false,
    pending: false,
    change: () => {},
    refreshAccounts: () => {},
    toggleFast: () => {},
    ...overrides,
  };
}

test("3-state image mode resolution and model default detection", () => {
  const modelId = "uuid-model-1";
  const dialogDefault: CodexDialogView = {};
  const dialogAllow: CodexDialogView = { imageGeneration: { [modelId]: true } };
  const dialogOff: CodexDialogView = { imageGeneration: { [modelId]: false } };

  assert.equal(resolveCodexImageMode(dialogDefault, modelId), "default");
  assert.equal(resolveCodexImageMode(dialogAllow, modelId), "allow");
  assert.equal(resolveCodexImageMode(dialogOff, modelId), "off");

  assert.equal(isCodexImageGenEnabled("default", true), true);
  assert.equal(isCodexImageGenEnabled("default", false), false);
  assert.equal(isCodexImageGenEnabled("allow", false), true);
  assert.equal(isCodexImageGenEnabled("off", true), false);

  assert.equal(
    hasModelImageGeneration({
      id: modelId,
      modelId: "gpt-5.5",
      displayName: "GPT-5.5",
      type: "CHAT",
      tools: [{ type: "image_generation" }],
    }),
    true,
  );
  assert.equal(
    hasModelImageGeneration({
      id: modelId,
      modelId: "gpt-5.5",
      displayName: "GPT-5.5",
      type: "CHAT",
      tools: [{ type: "search" }],
    }),
    false,
  );
});

test("Lite, Free, no-vision and manually added unlisted model hints stay accurate and compact", () => {
  // Known Lite name heuristic boundaries
  assert.equal(isKnownLiteModelSlug("gpt-6.3-astra"), true);
  assert.equal(isKnownLiteModelSlug("gpt-6.2-sol"), true);
  assert.equal(isKnownLiteModelSlug("gpt-5.6-sol"), true);
  assert.equal(isKnownLiteModelSlug("gpt-5.6-terra"), true);
  assert.equal(isKnownLiteModelSlug("gpt-5.6-luna"), true);
  assert.equal(isKnownLiteModelSlug("gpt-5.6-mini"), false);
  assert.equal(isKnownLiteModelSlug("gpt-5.5"), false);

  const liteAcc = makeAccount({
    key: "plus-lite",
    label: "plus@example.com",
    models: [{ slug: "gpt-6.3-astra", image: true, useResponsesLite: true }],
  });
  const liteAcc2 = makeAccount({
    key: "plus-lite-2",
    label: "plus-lite2@example.com",
    models: [{ slug: "gpt-6.3-astra", image: true, useResponsesLite: true }],
  });
  const unknownLiteFlagAcc = makeAccount({
    key: "plus-unknown-lite",
    label: "unknown@example.com",
    models: [{ slug: "gpt-6.3-astra", image: true, useResponsesLite: null }],
  });
  const nonLiteOverrideAcc = makeAccount({
    key: "plus-non-lite",
    label: "plus2@example.com",
    models: [{ slug: "gpt-6.3-astra", image: true, useResponsesLite: false }],
  });
  const freeAcc = makeAccount({
    key: "free-acc",
    label: "free@example.com",
    freePlan: true,
    models: [{ slug: "gpt-5.5", image: true, useResponsesLite: false }],
  });
  const textOnlyAcc = makeAccount({
    key: "text-only",
    label: "text@example.com",
    models: [{ slug: "gpt-5.5", image: false, useResponsesLite: false }],
  });
  const customModelAcc = makeAccount({
    key: "custom-acc",
    label: "custom@example.com",
    models: [{ slug: "gpt-5.5", image: true, useResponsesLite: false }],
  });

  // Off -> zero hints
  assert.deepEqual(
    evaluateCodexImageHints({
      modelSlug: "gpt-6.3-astra",
      mode: "off",
      modelDefault: true,
      reasoningLevel: "high",
      pinnedAccountKey: "plus-lite",
      entries: [liteAcc],
      usable: [liteAcc],
    }),
    { liteHint: null, accountHint: null },
  );

  // Confirmed Lite (pinned or all rotation candidates) + allow -> deterministic liteHint "auto"
  assert.equal(
    evaluateCodexImageHints({
      modelSlug: "gpt-6.3-astra",
      mode: "allow",
      modelDefault: false,
      reasoningLevel: "high",
      pinnedAccountKey: "plus-lite",
      entries: [liteAcc],
      usable: [liteAcc],
    }).liteHint,
    "auto",
  );
  assert.equal(
    evaluateCodexImageHints({
      modelSlug: "gpt-6.3-astra",
      mode: "allow",
      modelDefault: false,
      reasoningLevel: "high",
      pinnedAccountKey: null,
      entries: [liteAcc, liteAcc2],
      usable: [liteAcc, liteAcc2],
    }).liteHint,
    "auto",
  );

  // Mixed candidates (one Lite + one non-Lite / unknown) + allow -> honest non-deterministic "soft"
  assert.equal(
    evaluateCodexImageHints({
      modelSlug: "gpt-6.3-astra",
      mode: "allow",
      modelDefault: false,
      reasoningLevel: "high",
      pinnedAccountKey: null,
      entries: [liteAcc, nonLiteOverrideAcc],
      usable: [liteAcc, nonLiteOverrideAcc],
    }).liteHint,
    "soft",
  );
  assert.equal(
    evaluateCodexImageHints({
      modelSlug: "gpt-6.3-astra",
      mode: "allow",
      modelDefault: false,
      reasoningLevel: "high",
      pinnedAccountKey: "plus-unknown-lite",
      entries: [unknownLiteFlagAcc],
      usable: [unknownLiteFlagAcc],
    }).liteHint,
    "soft",
  );

  // Lite + follow(on) + AUTO / unset reasoning -> zero redundant hint (matches Android)
  for (const level of ["auto", "AUTO", "", null, undefined] as const) {
    assert.equal(
      evaluateCodexImageHints({
        modelSlug: "gpt-6.3-astra",
        mode: "default",
        modelDefault: true,
        reasoningLevel: level,
        pinnedAccountKey: "plus-lite",
        entries: [liteAcc],
        usable: [liteAcc],
      }).liteHint,
      null,
    );
  }

  // Lite (confirmed or soft guess) + follow(on) + explicit non-auto effort -> liteHint "follow"
  assert.equal(
    evaluateCodexImageHints({
      modelSlug: "gpt-6.3-astra",
      mode: "default",
      modelDefault: true,
      reasoningLevel: "high",
      pinnedAccountKey: "plus-lite",
      entries: [liteAcc],
      usable: [liteAcc],
    }).liteHint,
    "follow",
  );
  assert.equal(
    evaluateCodexImageHints({
      modelSlug: "gpt-5.6-luna",
      mode: "default",
      modelDefault: true,
      reasoningLevel: "medium",
      pinnedAccountKey: "custom-acc",
      entries: [customModelAcc],
      usable: [customModelAcc],
    }).liteHint,
    "follow",
  );

  // Catalog useResponsesLite === false overrides gpt-6* name heuristic
  assert.equal(
    evaluateCodexImageHints({
      modelSlug: "gpt-6.3-astra",
      mode: "allow",
      modelDefault: false,
      pinnedAccountKey: "plus-non-lite",
      entries: [nonLiteOverrideAcc],
      usable: [nonLiteOverrideAcc],
    }).liteHint,
    null,
  );

  // Manually added unlisted model: never false-positive no_vision, uses soft hint only for known Lite slugs
  const unlistedUnknown = evaluateCodexImageHints({
    modelSlug: "my-manual-model",
    mode: "allow",
    modelDefault: false,
    pinnedAccountKey: "custom-acc",
    entries: [customModelAcc],
    usable: [customModelAcc],
  });
  assert.deepEqual(unlistedUnknown, { liteHint: null, accountHint: null });

  const unlistedLite = evaluateCodexImageHints({
    modelSlug: "gpt-5.6-luna",
    mode: "allow",
    modelDefault: false,
    pinnedAccountKey: "custom-acc",
    entries: [customModelAcc],
    usable: [customModelAcc],
  });
  assert.deepEqual(unlistedLite, { liteHint: "soft", accountHint: null });

  // Pinned Free account & pinned no-vision account
  assert.equal(
    evaluateCodexImageHints({
      modelSlug: "gpt-5.5",
      mode: "allow",
      modelDefault: false,
      pinnedAccountKey: "free-acc",
      entries: [freeAcc],
      usable: [freeAcc],
    }).accountHint,
    "free",
  );
  assert.equal(
    evaluateCodexImageHints({
      modelSlug: "gpt-5.5",
      mode: "allow",
      modelDefault: false,
      pinnedAccountKey: "text-only",
      entries: [textOnlyAcc],
      usable: [textOnlyAcc],
    }).accountHint,
    "no_vision",
  );

  // Auto rotation: 1 Free + 1 eligible Plus => no warning
  const plusAcc = makeAccount({ key: "plus-ok", label: "plus@example.com" });
  assert.equal(
    evaluateCodexImageHints({
      modelSlug: "gpt-5.5",
      mode: "allow",
      modelDefault: false,
      pinnedAccountKey: null,
      entries: [freeAcc, plusAcc],
      usable: [freeAcc, plusAcc],
    }).accountHint,
    null,
  );

  // Auto rotation: 1 Free + 1 no-vision => ineligible
  assert.equal(
    evaluateCodexImageHints({
      modelSlug: "gpt-5.5",
      mode: "allow",
      modelDefault: false,
      pinnedAccountKey: null,
      entries: [freeAcc, textOnlyAcc],
      usable: [freeAcc, textOnlyAcc],
    }).accountHint,
    "ineligible",
  );
});

test("conflict reason codes are parsed and localized in both languages without leaking raw tokens", async () => {
  assert.deepEqual(parseCodexConflictCodes("image_generation_plan, Fast / search"), [
    "image_generation_plan",
    "Fast",
    "search",
  ]);
  assert.equal(hasImageGenConflict("image_generation_plan"), true);
  assert.equal(hasImageGenConflict("Fast, image_generation_model"), true);
  assert.equal(hasImageGenConflict("Fast, search"), false);

  for (const [lng, locale] of [
    ["zh-CN", zhSettings],
    ["en-US", enSettings],
  ] as const) {
    await i18next.changeLanguage(lng);
    const t = i18next.getFixedT(lng, "settings");
    const localized = localizeCodexConflict("image_generation_plan, image_generation_model, Fast, relink", t);
    assert.ok(localized.includes(locale.codex.conflict.image_generation_plan));
    assert.ok(localized.includes(locale.codex.conflict.image_generation_model));
    assert.ok(localized.includes(locale.codex.conflict.fast));
    assert.ok(localized.includes(locale.codex.conflict.relink));
    assert.ok(!localized.includes("image_generation_plan"));
    assert.ok(!localized.includes("image_generation_model"));
    assert.ok(!localized.includes("relink"));
  }
});

test("trial parsing separates image_generation_plan and image_generation_model from legacy audio/original trial copy", async () => {
  assert.deepEqual(parseCodexTrial("acc-1/uuid-1/image_generation_plan"), {
    accountKey: "acc-1",
    modelUuid: "uuid-1",
    reason: "image_generation_plan",
    kind: "image_generation_plan",
  });
  assert.deepEqual(parseCodexTrial("acc-1/uuid-1/image_generation_model"), {
    accountKey: "acc-1",
    modelUuid: "uuid-1",
    reason: "image_generation_model",
    kind: "image_generation_model",
  });
  assert.deepEqual(parseCodexTrial("acc-1/uuid-1/audio, original"), {
    accountKey: "acc-1",
    modelUuid: "uuid-1",
    reason: "audio, original",
    kind: "legacy",
  });

  const acc = makeAccount({ key: "acc-free", label: "free@example.com", freePlan: true });

  for (const [lng, locale] of [
    ["zh-CN", zhSettings],
    ["en-US", enSettings],
  ] as const) {
    await i18next.changeLanguage(lng);

    const planTrialHtml = renderToStaticMarkup(
      createElement(CodexNotice, {
        controls: makeControls({
          entries: [acc],
          usable: [acc],
          dialog: { conflict: "trial", trial: "acc-free/m1/image_generation_plan" },
        }),
      }),
    );
    assert.ok(planTrialHtml.includes(locale.codex.conflict.image_generation_plan));
    assert.ok(planTrialHtml.includes(locale.codex.imageTrial.desc));
    assert.ok(planTrialHtml.includes(locale.codex.imageTrial.action));
    assert.ok(planTrialHtml.includes(locale.codex.imageGen.disableAndContinue));
    assert.ok(!planTrialHtml.includes(locale.codex.trial), "image trial must not reuse legacy audio/original trial copy");

    const modelTrialHtml = renderToStaticMarkup(
      createElement(CodexNotice, {
        controls: makeControls({
          entries: [acc],
          usable: [acc],
          dialog: { conflict: "trial", trial: "acc-free/m1/image_generation_model" },
        }),
      }),
    );
    assert.ok(modelTrialHtml.includes(locale.codex.conflict.image_generation_model));
    assert.ok(modelTrialHtml.includes(locale.codex.imageTrial.desc));
    assert.ok(!modelTrialHtml.includes(locale.codex.trial));

    const legacyTrialHtml = renderToStaticMarkup(
      createElement(CodexNotice, {
        controls: makeControls({
          entries: [acc],
          usable: [acc],
          dialog: { conflict: "trial", trial: "acc-free/m1/audio" },
        }),
      }),
    );
    assert.ok(legacyTrialHtml.includes(locale.codex.trial));
    assert.ok(!legacyTrialHtml.includes(locale.codex.imageTrial.desc));
  }
});

test("AccountPicker renders compact 3-state image generation toggle and on-demand hints", async () => {
  await i18next.changeLanguage("zh-CN");
  const idleHtml = renderToStaticMarkup(
    createElement(AccountPicker, {
      controls: makeControls({
        modelHasImageGen: false,
        imageMode: "default",
        imageHints: { liteHint: null, accountHint: null },
      }),
    }),
  );
  assert.ok(idleHtml.includes(zhSettings.codex.imageGen.label));
  assert.ok(idleHtml.includes(zhSettings.codex.imageGen.followOff));
  assert.ok(idleHtml.includes(zhSettings.codex.imageGen.allow));
  assert.ok(idleHtml.includes(zhSettings.codex.imageGen.off));
  assert.ok(!idleHtml.includes("data-codex-hint="), "steady state must render zero redundant hints");

  const activeHintHtml = renderToStaticMarkup(
    createElement(AccountPicker, {
      controls: makeControls({
        modelHasImageGen: true,
        imageMode: "allow",
        imageHints: { liteHint: "auto", accountHint: "free" },
      }),
    }),
  );
  assert.ok(activeHintHtml.includes(zhSettings.codex.imageGen.followOn));
  assert.ok(activeHintHtml.includes(zhSettings.codex.imageGen.liteAuto));
  assert.ok(activeHintHtml.includes(zhSettings.codex.conflict.image_generation_plan));

  const softHintHtml = renderToStaticMarkup(
    createElement(AccountPicker, {
      controls: makeControls({
        modelHasImageGen: false,
        imageMode: "allow",
        imageHints: { liteHint: "soft", accountHint: null },
      }),
    }),
  );
  assert.ok(softHintHtml.includes(zhSettings.codex.imageGen.liteSoft));
  assert.ok(!softHintHtml.includes(zhSettings.codex.imageGen.liteAuto));
});

test("CodexNotice offers disableImageGen, refreshAccounts, and account switcher across conflict and paused trial states", async () => {
  await i18next.changeLanguage("en-US");
  const freeAcc = makeAccount({ key: "acc-free", label: "free@example.com", freePlan: true });
  const plusAcc = makeAccount({ key: "acc-plus", label: "plus@example.com", freePlan: false });

  const conflictHtml = renderToStaticMarkup(
    createElement(CodexNotice, {
      controls: makeControls({
        entries: [freeAcc, plusAcc],
        usable: [freeAcc, plusAcc],
        dialog: { account: "acc-free", conflict: "image_generation_plan" },
      }),
    }),
  );
  assert.ok(conflictHtml.includes(enSettings.codex.conflict.image_generation_plan));
  assert.ok(conflictHtml.includes(enSettings.codex.imageGen.disableAndContinue));
  assert.ok(conflictHtml.includes(enSettings.codex.switchAccount));
  assert.ok(conflictHtml.includes(enSettings.codex.refreshAccounts));
  assert.ok(conflictHtml.includes("plus@example.com"));
  assert.ok(!conflictHtml.includes("image_generation_plan"));

  // trial && turn.paused MUST expose account switcher when another available account exists
  const pausedImageTrialHtml = renderToStaticMarkup(
    createElement(CodexNotice, {
      controls: makeControls({
        entries: [freeAcc, plusAcc],
        usable: [freeAcc, plusAcc],
        dialog: {
          account: "acc-free",
          conflict: "trial",
          trial: "acc-free/m1/image_generation_plan",
          turn: { key: "acc-free", paused: true, contextLength: 1024 },
        },
      }),
    }),
  );
  assert.ok(pausedImageTrialHtml.includes(enSettings.codex.conflict.image_generation_plan));
  assert.ok(pausedImageTrialHtml.includes(enSettings.codex.imageTrial.action));
  assert.ok(pausedImageTrialHtml.includes(enSettings.codex.imageGen.disableAndContinue));
  assert.ok(pausedImageTrialHtml.includes(enSettings.codex.refreshAccounts));
  assert.ok(pausedImageTrialHtml.includes(`aria-label="${enSettings.codex.switchAccount}"`));
  assert.ok(pausedImageTrialHtml.includes("plus@example.com"));

  // Legacy trial && turn.paused with another available account also exposes switcher
  const pausedLegacyTrialHtml = renderToStaticMarkup(
    createElement(CodexNotice, {
      controls: makeControls({
        entries: [freeAcc, plusAcc],
        usable: [freeAcc, plusAcc],
        dialog: {
          conflict: "trial",
          trial: "acc-free/m1/audio",
          turn: { key: "acc-free", paused: true, contextLength: 512 },
        },
      }),
    }),
  );
  assert.ok(pausedLegacyTrialHtml.includes(enSettings.codex.trial));
  assert.ok(pausedLegacyTrialHtml.includes(enSettings.codex.refreshAccounts));
  assert.ok(pausedLegacyTrialHtml.includes(`aria-label="${enSettings.codex.switchAccount}"`));
  assert.ok(pausedLegacyTrialHtml.includes("plus@example.com"));

  // trial && turn.paused with no alternative account avoids dead switcher while keeping refresh
  const pausedTrialSingleAccountHtml = renderToStaticMarkup(
    createElement(CodexNotice, {
      controls: makeControls({
        entries: [freeAcc],
        usable: [freeAcc],
        dialog: {
          account: "acc-free",
          conflict: "trial",
          trial: "acc-free/m1/image_generation_plan",
          turn: { key: "acc-free", paused: true, contextLength: 1024 },
        },
      }),
    }),
  );
  assert.ok(!pausedTrialSingleAccountHtml.includes("<select"));
  assert.ok(pausedTrialSingleAccountHtml.includes(enSettings.codex.refreshAccounts));
});

test("CodexDetail and CodexAccounts wire imageAutoEffort, refreshAccounts and capability fields", () => {
  const controlsSource = readFileSync(
    new URL("../app/components/input/codex-controls.tsx", import.meta.url),
    "utf8",
  );
  const accountsSource = readFileSync(
    new URL("../app/overlay/components/settings/codex-accounts.tsx", import.meta.url),
    "utf8",
  );
  assert.ok(controlsSource.includes("imageAutoEffort?: boolean;"));
  assert.ok(controlsSource.includes('data.imageAutoEffort && t("codex.imageAutoEffort")'));
  assert.ok(controlsSource.includes('api.post("codex/accounts", { action: "refresh", key: accountKey }'));
  assert.ok(controlsSource.includes("c.refreshAccounts()"));
  assert.ok(accountsSource.includes("freePlan?: boolean | null;"));
  assert.ok(accountsSource.includes("image?: boolean;"));
  assert.ok(accountsSource.includes("useResponsesLite?: boolean | null;"));
  assert.ok(accountsSource.includes('t("codex.freePlan")'));
});

test("all new Codex locale keys exist in both zh-CN and en-US", () => {
  assert.deepEqual(Object.keys(enSettings.codex).sort(), Object.keys(zhSettings.codex).sort());
  assert.deepEqual(
    Object.keys(enSettings.codex.imageGen).sort(),
    Object.keys(zhSettings.codex.imageGen).sort(),
  );
  assert.deepEqual(
    Object.keys(enSettings.codex.imageTrial).sort(),
    Object.keys(zhSettings.codex.imageTrial).sort(),
  );
  assert.deepEqual(
    Object.keys(enSettings.codex.conflict).sort(),
    Object.keys(zhSettings.codex.conflict).sort(),
  );
});
