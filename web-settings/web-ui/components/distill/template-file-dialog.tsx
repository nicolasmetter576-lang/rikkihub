import * as React from "react";
import { Loader2 } from "lucide-react";
import { useTranslation } from "react-i18next";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import { ApiError } from "~/services/api";
import { createDistillOperationId, triggerBlobDownload } from "@overlay/lib/distill";
import {
  distillExchangeApi,
  ExchangeFileInvalidError,
  readUtf8ExchangeFile,
  type DistillTemplateExport,
  type DistillTemplateFilePreview,
} from "@overlay/lib/distill-exchange";
import type {
  DistillOutputFormat,
  DistillTemplate,
  DistillTier,
} from "@overlay/lib/distill-types";
import {
  BlockedActionButton,
  DistillSideSheet,
  TOUCH_BTN_CLASS,
} from "./library-surface";
import { isEmptyBlockFormatOverride, normalizeOutputFormat } from "./template-format";

function formatTierLabel(
  tier: DistillTier,
  t: (key: string) => string,
  isZh: boolean,
): string {
  switch (tier) {
    case "brief":
      return t("template.brief");
    case "detailed":
      return t("template.detailed");
    case "professional":
      return isZh ? "专业版" : "Professional";
  }
}

function summarizeOutputFormat(
  format: DistillOutputFormat,
  t: (key: string) => string,
): string {
  const normalized = normalizeOutputFormat(format);
  const writingKey: Record<DistillOutputFormat["writingStyle"], string> = {
    follow_template: "template.writingModeFollow",
    cohesive_guide: "template.writingModeProse",
    itemized_rules: "template.writingModeRules",
  };
  const headingKey: Record<DistillOutputFormat["headingStyle"], string> = {
    none: "template.headingHidden",
    h2: "template.headingH2",
    h3: "template.headingH3",
    bold: "template.headingBold",
    bracket: "template.headingBracket",
    plain: "template.headingPlain",
    custom: "template.headingCustom",
  };
  const listKey: Record<DistillOutputFormat["listStyle"], string> = {
    preserve: "template.listPreserve",
    bullet_dash: "template.listBullet",
    bullet_dot: "template.listBulletDot",
    numbered: "template.listNumbered",
    plain_lines: "template.listNone",
  };
  return [
    t(writingKey[normalized.writingStyle]),
    t(headingKey[normalized.headingStyle]),
    t(listKey[normalized.listStyle]),
  ].join(" · ");
}

export function TemplateFileDialog({
  action,
  onClose,
  onImported,
}: {
  action: File | DistillTemplate;
  onClose: () => void;
  onImported: (template: DistillTemplate) => void;
}) {
  const { t, i18n } = useTranslation("distill");
  const { t: tExchange } = useTranslation("distillExchange");
  const isZh = i18n.language.startsWith("zh");
  const [input, setInput] = React.useState<DistillTemplateFilePreview | null>(null);
  const [output, setOutput] = React.useState<DistillTemplateExport | null>(null);
  const [error, setError] = React.useState<string | null>(null);
  const [saving, setSaving] = React.useState(false);
  const [operationId] = React.useState(createDistillOperationId);
  const importing = action instanceof File;
  const document = input?.document ?? output?.document;
  const nameEmpty = Boolean(output && output.document.name.trim().length === 0);

  const errorText = React.useCallback(
    (reason: unknown) => {
      if (reason instanceof ExchangeFileInvalidError) {
        return tExchange("templateFiles.invalid");
      }
      switch (reason instanceof ApiError ? reason.errorCode : "") {
        case "template_file_is_style":
          return tExchange("templateFiles.wrongStyleFile");
        case "template_file_newer":
          return tExchange("templateFiles.newer");
        case "template_file_not_found":
          return tExchange("templateFiles.notFound");
        case "template_file_invalid":
          return tExchange("templateFiles.invalid");
        default:
          return t("common.loadFailed");
      }
    },
    [t, tExchange],
  );

  React.useEffect(() => {
    const controller = new AbortController();
    const options = { signal: controller.signal } as const;
    setError(null);
    setInput(null);
    setOutput(null);

    async function preview() {
      try {
        if (action instanceof File) {
          const text = await readUtf8ExchangeFile(action);
          const result = await distillExchangeApi.previewTemplateFile(
            action.name,
            text,
            options,
          );
          if (!controller.signal.aborted) setInput(result);
        } else {
          const result = await distillExchangeApi.exportTemplate(action.id, options);
          if (!controller.signal.aborted) setOutput(result);
        }
      } catch (reason) {
        if (!controller.signal.aborted) setError(errorText(reason));
      }
    }
    void preview();
    return () => controller.abort();
  }, [action, errorText]);

  async function submit() {
    if (output) {
      if (output.document.name.trim().length === 0) return;
      const blob = new Blob([JSON.stringify(output.document)], {
        type: "application/json",
      });
      triggerBlobDownload(blob, output.fileName);
      return;
    }
    if (!input || saving) return;
    setSaving(true);
    setError(null);
    try {
      const { template } = await distillExchangeApi.importTemplateFile({
        operationId,
        document: input.document,
      });
      onImported(template);
    } catch (reason) {
      setError(
        reason instanceof ApiError ? errorText(reason) : tExchange("templateFiles.saveFailed"),
      );
    } finally {
      setSaving(false);
    }
  }

  const submitBlockedReason = nameEmpty
    ? tExchange("templateFiles.nameEmpty")
    : !input && !output
      ? (error ?? t("common.loading"))
      : null;

  return (
    <DistillSideSheet
      open
      onOpenChange={(open) => {
        if (!open && !saving) onClose();
      }}
      size="lg"
      dismissDisabled={saving}
      title={tExchange(importing ? "templateFiles.import" : "templateFiles.export")}
      footer={
        <>
          <Button
            variant="outline"
            disabled={saving}
            className={TOUCH_BTN_CLASS}
            onClick={onClose}
          >
            {t("common.cancel")}
          </Button>
          <BlockedActionButton
            busy={saving}
            blockedReason={submitBlockedReason}
            onClick={() => void submit()}
          >
            {saving && <Loader2 className="size-4 animate-spin" />}
            {tExchange(importing ? "templateFiles.import" : "templateFiles.download")}
          </BlockedActionButton>
        </>
      }
    >
      <div className="space-y-3">
        {(output || input) && (
          <p className="text-xs text-muted-foreground">
            {tExchange(output ? "templateFiles.privacy" : "templateFiles.importNote")}
          </p>
        )}
        {!error && !input && !output && <Loader2 className="mx-auto size-5 animate-spin" />}
        {document && (
          <div className="min-h-20 space-y-3 overflow-y-auto text-sm break-words">
            <div className="space-y-1.5">
              {output ? (
                <Input
                  aria-label={t("template.title")}
                  value={document.name}
                  onChange={(event) =>
                    setOutput({
                      ...output,
                      document: { ...document, name: event.target.value },
                    })
                  }
                />
              ) : (
                <p className="text-base font-semibold">{document.name}</p>
              )}
              <div className="flex flex-wrap items-center gap-1.5 text-xs text-muted-foreground">
                <Badge variant="outline" className="text-[11px] font-normal">
                  {tExchange("templateFiles.tierLabel", {
                    tier: formatTierLabel(document.tier, t, isZh),
                  })}
                </Badge>
                <span>
                  {tExchange("templateFiles.outputFormatSummary", {
                    summary: summarizeOutputFormat(document.outputFormat, t),
                  })}
                </span>
              </div>
              {document.tier === "professional" && (
                <p className="text-xs text-primary">{tExchange("templateFiles.proNote")}</p>
              )}
            </div>

            <div className="space-y-1">
              <h3 className="text-xs font-semibold text-muted-foreground">
                {t("template.generalInstruction")}
              </h3>
              {output ? (
                <Textarea
                  aria-label={t("template.generalInstruction")}
                  rows={4}
                  value={document.generalPrompt}
                  onChange={(event) =>
                    setOutput({
                      ...output,
                      document: { ...document, generalPrompt: event.target.value },
                    })
                  }
                />
              ) : (
                <p className="whitespace-pre-wrap rounded-md border bg-muted/20 p-2.5 text-xs">
                  {document.generalPrompt}
                </p>
              )}
            </div>

            <div className="space-y-2 border-t pt-3">
              <h3 className="text-xs font-semibold text-muted-foreground">
                {t("template.blocksTitle")} ({document.blocks.length})
              </h3>
              {document.blocks.map((block, index) => {
                const tierPromptCount = Object.keys(block.tierPrompts ?? {}).length;
                const hasFormatOverride = !isEmptyBlockFormatOverride(block.formatOverride);
                return (
                  <div key={index} className="space-y-1.5 rounded-md border p-2.5">
                    <div className="flex flex-wrap items-center gap-1.5">
                      <span className="font-medium">
                        {index + 1}. {block.title || t("blocks.unnamed")}
                      </span>
                      {!block.enabled && (
                        <Badge variant="outline" className="text-[11px]">
                          {t("blocks.disabledBadge")}
                        </Badge>
                      )}
                      {block.tierOverride && (
                        <Badge variant="secondary" className="text-[11px] font-normal">
                          {tExchange("templateFiles.blockTierOverride", {
                            tier: formatTierLabel(block.tierOverride, t, isZh),
                          })}
                        </Badge>
                      )}
                      {tierPromptCount > 1 && (
                        <Badge variant="outline" className="text-[11px] font-normal">
                          {tExchange("templateFiles.tierPromptsCount", {
                            count: tierPromptCount,
                          })}
                        </Badge>
                      )}
                      {hasFormatOverride && (
                        <Badge variant="secondary" className="text-[11px] font-normal">
                          {t("template.blockOverrideCustom")}
                        </Badge>
                      )}
                    </div>
                    {output ? (
                      <Textarea
                        aria-label={block.title || t("blocks.unnamed")}
                        rows={4}
                        value={block.prompt}
                        onChange={(event) => {
                          const nextPrompt = event.target.value;
                          const activeTier = block.tierOverride ?? document.tier;
                          const nextTierPrompts =
                            block.tierPrompts && Object.keys(block.tierPrompts).length > 0
                              ? { ...block.tierPrompts, [activeTier]: nextPrompt }
                              : block.tierPrompts;
                          const blocks = document.blocks.slice();
                          blocks[index] = {
                            ...block,
                            prompt: nextPrompt,
                            tierPrompts: nextTierPrompts,
                          };
                          setOutput({ ...output, document: { ...document, blocks } });
                        }}
                      />
                    ) : (
                      <p className="whitespace-pre-wrap text-xs text-muted-foreground">
                        {block.prompt}
                      </p>
                    )}
                  </div>
                );
              })}
            </div>
          </div>
        )}
        {nameEmpty && (
          <p role="alert" className="text-sm text-destructive">
            {tExchange("templateFiles.nameEmpty")}
          </p>
        )}
        {error && (
          <p role="alert" className="text-sm text-destructive">
            {error}
          </p>
        )}
      </div>
    </DistillSideSheet>
  );
}
