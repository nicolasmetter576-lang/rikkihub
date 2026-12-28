import * as React from "react";
import { Copy, Eye, Loader2, RefreshCw } from "lucide-react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "~/components/ui/select";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import { copyTextToClipboard } from "~/lib/clipboard";
import { cn } from "~/lib/utils";
import { SettingsField } from "@overlay/components/settings/settings-ui";
import { distillApi } from "@overlay/lib/distill";
import { DistillSegmented } from "./library-surface";
import { resolveBlockDisplayTitle } from "@overlay/lib/distill-library";
import type {
  DistillAssistantPreview,
  DistillBlock,
  DistillBlockFormatOverride,
  DistillBlockSeparator,
  DistillExtractScopeMode,
  DistillExtractTargetMode,
  DistillHeadingBodySpacing,
  DistillHeadingStyle,
  DistillListStyle,
  DistillMaterial,
  DistillOutputFormat,
  DistillParagraphSpacing,
  DistillPreviewRequest,
  DistillPreviewResponse,
  DistillRenderedEntry,
  DistillTemplate,
  DistillTemplateBlock,
  DistillTextSelection,
  DistillWritingStyle,
} from "@overlay/lib/distill-types";
import {
  computeEffectiveMaterialRangesForRun,
  computeParticipatingMaterialsForRun,
  isMaterialEffectivelyExcerpt,
  isTaskSamplingActive,
  sumRangeChars,
} from "./distill-ranges";
import { formatDistillApiError } from "./job-banner";

export const DEFAULT_OUTPUT_FORMAT: DistillOutputFormat = {
  writingStyle: "follow_template",
  headingStyle: "h2",
  customHeadingTemplate: "## {{title}}",
  showHeadingNumber: false,
  headingBodySpacing: "single_newline",
  paragraphSpacing: "preserve",
  listStyle: "preserve",
  blockSeparator: "blank_line",
  customBlockSeparator: "\n\n---\n\n",
};

const CUSTOM_HEADING_TOKEN_REGEX = /\{\{(title|index)\}\}/g;
const LIST_LINE_REGEX = /^([ \t]*)(?:[-*+•·][ \t]+|[0-9]+[.、)][ \t]+)(.*)$/;

/** Self-authored preview sample blocks matching B's `DistillSamples.SAMPLE_BLOCK_CONTENT`. */
const SAMPLE_BLOCK_CONTENT: Record<string, string> = {
  positioning:
    "面向偏爱日常烟火与克制人情的读者，属于市井写实题材。语言平净从容，习惯在寻常往来的小动作与短促寒暄里透出旧日情分。",
  examples:
    "可参考汪曾祺《受戒》一类散文化白描中的从容节奏与日常器物感，重在学习其不事雕琢、贴近生活质地的叙事分寸，不必刻意仿古。",
  narration:
    "采用跟镜第三人称。叙述者态度克制温和，极少直接评判人物心思，只在必要时轻点一笔人物背景，让情绪留在动作与对话的缝隙里。",
  prose:
    "语体以自然书面语为底，夹入少量贴切口语。句子长短错落，常把动作与心理线索顺着同一口气接下去，善用“还”“便”等虚词缓和语气，少用浓烈修辞。",
  description:
    "着意捕捉雨后水汽、台灯微调、擦镜布等细小器物与日常动作。描写人物少做静态外貌罗列，多借手头营生和顺手动作带出熟稔感与分寸。",
  dialogue:
    "对白约占正文的三成。日常口语经过适度收束，问话与应答简短留白，熟人之间省去客套铺垫，借一句平常招呼交代远近关系。",
  format:
    "- **分段**　叙述段简短明快，动作与对话转换时自然另起一段。\n" +
    "- **对白**　换人说话另起一段，使用中文双引号，短句对白可与动作并段。\n" +
    "- **标点**　句末标点克制，少用感叹号与连续省略号。",
};

export function normalizeOutputFormat(
  format?: Partial<DistillOutputFormat> | null,
): DistillOutputFormat {
  return {
    writingStyle: format?.writingStyle ?? DEFAULT_OUTPUT_FORMAT.writingStyle,
    headingStyle: format?.headingStyle ?? DEFAULT_OUTPUT_FORMAT.headingStyle,
    customHeadingTemplate:
      format?.customHeadingTemplate ?? DEFAULT_OUTPUT_FORMAT.customHeadingTemplate,
    showHeadingNumber: format?.showHeadingNumber ?? DEFAULT_OUTPUT_FORMAT.showHeadingNumber,
    headingBodySpacing:
      format?.headingBodySpacing ?? DEFAULT_OUTPUT_FORMAT.headingBodySpacing,
    paragraphSpacing: format?.paragraphSpacing ?? DEFAULT_OUTPUT_FORMAT.paragraphSpacing,
    listStyle: format?.listStyle ?? DEFAULT_OUTPUT_FORMAT.listStyle,
    blockSeparator: format?.blockSeparator ?? DEFAULT_OUTPUT_FORMAT.blockSeparator,
    customBlockSeparator:
      format?.customBlockSeparator ?? DEFAULT_OUTPUT_FORMAT.customBlockSeparator,
  };
}

export function isEmptyBlockFormatOverride(
  override?: DistillBlockFormatOverride | null,
): boolean {
  if (!override) return true;
  return (
    override.writingStyle == null &&
    override.headingStyle == null &&
    override.customHeadingTemplate == null &&
    override.showHeadingNumber == null &&
    override.headingBodySpacing == null &&
    override.paragraphSpacing == null &&
    override.listStyle == null &&
    override.includeInOutput == null
  );
}

export function compactBlockFormatOverride(
  override?: DistillBlockFormatOverride | null,
): DistillBlockFormatOverride | null {
  return isEmptyBlockFormatOverride(override) ? null : (override ?? null);
}

interface ResolvedBlockFormat {
  writingStyle: DistillWritingStyle;
  headingStyle: DistillHeadingStyle;
  customHeadingTemplate: string;
  showHeadingNumber: boolean;
  headingBodySpacing: DistillHeadingBodySpacing;
  paragraphSpacing: DistillParagraphSpacing;
  listStyle: DistillListStyle;
  includeInOutput: boolean;
}

function resolveBlockSeparator(format: DistillOutputFormat): string {
  switch (format.blockSeparator) {
    case "blank_line":
      return "\n\n";
    case "single_newline":
      return "\n";
    case "horizontal_rule":
      return "\n\n---\n\n";
    case "custom":
      return format.customBlockSeparator;
  }
}

function resolveForBlock(
  base: DistillOutputFormat,
  override?: DistillBlockFormatOverride | null,
): ResolvedBlockFormat {
  return {
    writingStyle: override?.writingStyle ?? base.writingStyle,
    headingStyle: override?.headingStyle ?? base.headingStyle,
    customHeadingTemplate: override?.customHeadingTemplate ?? base.customHeadingTemplate,
    showHeadingNumber: override?.showHeadingNumber ?? base.showHeadingNumber,
    headingBodySpacing: override?.headingBodySpacing ?? base.headingBodySpacing,
    paragraphSpacing: override?.paragraphSpacing ?? base.paragraphSpacing,
    listStyle: override?.listStyle ?? base.listStyle,
    includeInOutput: override?.includeInOutput ?? true,
  };
}

function mergeOverrides(
  base?: DistillBlockFormatOverride | null,
  overlay?: DistillBlockFormatOverride | null,
): DistillBlockFormatOverride | null {
  if (!base && !overlay) return null;
  if (!base) return compactBlockFormatOverride(overlay);
  if (!overlay) return compactBlockFormatOverride(base);
  return compactBlockFormatOverride({
    writingStyle: overlay.writingStyle ?? base.writingStyle ?? null,
    headingStyle: overlay.headingStyle ?? base.headingStyle ?? null,
    customHeadingTemplate: overlay.customHeadingTemplate ?? base.customHeadingTemplate ?? null,
    showHeadingNumber: overlay.showHeadingNumber ?? base.showHeadingNumber ?? null,
    headingBodySpacing: overlay.headingBodySpacing ?? base.headingBodySpacing ?? null,
    paragraphSpacing: overlay.paragraphSpacing ?? base.paragraphSpacing ?? null,
    listStyle: overlay.listStyle ?? base.listStyle ?? null,
    includeInOutput: overlay.includeInOutput ?? base.includeInOutput ?? null,
  });
}

function renderHeading(
  title: string,
  displayIndex: number,
  format: ResolvedBlockFormat,
): string {
  if (format.headingStyle === "none") return "";
  if (format.headingStyle === "custom") {
    return format.customHeadingTemplate.replace(
      CUSTOM_HEADING_TOKEN_REGEX,
      (full, token: string) => {
        if (token === "title") return title;
        if (token === "index") return String(displayIndex);
        return full;
      },
    );
  }
  const label = format.showHeadingNumber
    ? title.length > 0
      ? `${displayIndex}. ${title}`
      : `${displayIndex}.`
    : title;
  if (!label) return "";
  switch (format.headingStyle) {
    case "h2":
      return `## ${label}`;
    case "h3":
      return `### ${label}`;
    case "bold":
      return `**${label}**`;
    case "bracket":
      return `【${label}】`;
    case "plain":
      return label;
  }
}

function formatListLine(
  indent: string,
  body: string,
  index: number,
  listStyle: DistillListStyle,
): string {
  switch (listStyle) {
    case "preserve":
    case "plain_lines":
      return `${indent}${body}`;
    case "bullet_dash":
      return `${indent}- ${body}`;
    case "bullet_dot":
      return `${indent}• ${body}`;
    case "numbered":
      return `${indent}${index}. ${body}`;
  }
}

function applyListStyle(text: string, listStyle: DistillListStyle): string {
  if (listStyle === "preserve") return text;
  const lines = text.split("\n");
  const anyListLine = lines.some((line) => LIST_LINE_REGEX.test(line));
  let itemIndex = 0;
  return lines
    .map((line) => {
      if (line.trim().length === 0) return line;
      const match = LIST_LINE_REGEX.exec(line);
      if (match) {
        itemIndex += 1;
        return formatListLine(match[1], match[2], itemIndex, listStyle);
      }
      if (!anyListLine && listStyle !== "plain_lines") {
        const leadingMatch = /^([ \t]*)/.exec(line);
        const indent = leadingMatch ? leadingMatch[1] : "";
        const body = line.slice(indent.length);
        itemIndex += 1;
        return formatListLine(indent, body, itemIndex, listStyle);
      }
      itemIndex = 0;
      return line;
    })
    .join("\n");
}

function applyParagraphSpacing(text: string, spacing: DistillParagraphSpacing): string {
  if (spacing === "preserve") return text;
  const nonBlank = text.split("\n").filter((line) => line.trim().length > 0);
  if (spacing === "single_newline") {
    return nonBlank.join("\n");
  }
  if (nonBlank.length <= 1) return nonBlank[0] ?? "";
  let out = nonBlank[0];
  for (let i = 1; i < nonBlank.length; i += 1) {
    const prevIsList = LIST_LINE_REGEX.test(nonBlank[i - 1]);
    const currIsList = LIST_LINE_REGEX.test(nonBlank[i]);
    out += prevIsList && currIsList ? "\n" : "\n\n";
    out += nonBlank[i];
  }
  return out;
}

function formatBody(rawContent: string, format: ResolvedBlockFormat): string {
  if (!rawContent) return "";
  if (format.listStyle === "preserve" && format.paragraphSpacing === "preserve") {
    return rawContent;
  }
  const normalized = rawContent.replace(/\r\n/g, "\n").replace(/\r/g, "\n");
  const listAdjusted = applyListStyle(normalized, format.listStyle);
  return applyParagraphSpacing(listAdjusted, format.paragraphSpacing);
}

function renderSingleBlock(
  title: string,
  rawContent: string,
  format: ResolvedBlockFormat,
  displayIndex: number,
): string {
  const heading = renderHeading(title, displayIndex, format);
  const body = formatBody(rawContent, format);
  if (!heading) return body;
  if (!body) return heading;
  const glue =
    format.headingBodySpacing === "blank_line"
      ? "\n\n"
      : format.headingBodySpacing === "inline_colon"
        ? "："
        : "\n";
  return `${heading}${glue}${body}`;
}

function sampleContentForTemplateBlock(block: DistillTemplateBlock, isZh: boolean): string {
  const semanticKey = block.key ?? block.mappedKey;
  if (semanticKey && SAMPLE_BLOCK_CONTENT[semanticKey]) {
    return SAMPLE_BLOCK_CONTENT[semanticKey];
  }
  return isZh
    ? `（示例）此处将按当前排版展示「${block.title || "自定义类块"}」的提炼正文。`
    : `(Sample) Distilled prose for "${block.title || "Custom block"}" will render here using the current format.`;
}

/**
 * Pure local "交给写作助手" renderer mirroring B's `DistillFormatRenderer.renderAssistantPreview`.
 * Changing heading style, separator, line breaks, list markers, or block-level overrides updates
 * immediately with ZERO network/model requests.
 */
export function renderLocalAssistantPreview(params: {
  template: DistillTemplate | null;
  styleBlocks?: readonly DistillBlock[] | null;
  outputFormat?: DistillOutputFormat | null;
  isZh: boolean;
}): DistillAssistantPreview {
  const effectiveFormat = normalizeOutputFormat(
    params.outputFormat ?? params.template?.outputFormat,
  );
  const styleBlocks = params.styleBlocks ?? [];
  const templateBlocksById = new Map<string, DistillTemplateBlock>();
  const templateBlocksByKey = new Map<string, DistillTemplateBlock>();
  if (params.template) {
    const keyCounts = new Map<string, number>();
    for (const tb of params.template.blocks) {
      templateBlocksById.set(tb.id, tb);
      if (tb.key) keyCounts.set(tb.key, (keyCounts.get(tb.key) ?? 0) + 1);
    }
    for (const tb of params.template.blocks) {
      if (tb.key && keyCounts.get(tb.key) === 1) templateBlocksByKey.set(tb.key, tb);
    }
  }

  const realCandidates = styleBlocks.map((block) => {
    const matchedTemplate =
      templateBlocksById.get(block.id) ??
      (block.key ? templateBlocksByKey.get(block.key) : undefined);
    const mergedOverride = mergeOverrides(matchedTemplate?.formatOverride, block.formatOverride);
    const resolved = resolveForBlock(effectiveFormat, mergedOverride);
    return { block, resolved };
  });

  const hasRealContent = realCandidates.some(
    ({ block, resolved }) =>
      block.enabled && resolved.includeInOutput && block.content.trim().length > 0,
  );

  const entries: DistillRenderedEntry[] = [];
  let omittedDisabledCount = 0;
  let omittedEmptyCount = 0;

  if (hasRealContent) {
    for (const { block, resolved } of realCandidates) {
      const active = block.enabled && resolved.includeInOutput;
      if (!active) {
        omittedDisabledCount += 1;
        continue;
      }
      if (block.content.trim().length === 0) {
        omittedEmptyCount += 1;
        continue;
      }
      const displayIndex = entries.length + 1;
      entries.push({
        blockId: block.id,
        blockKey: block.key ?? null,
        title: block.title,
        entryName: block.title,
        rawContent: block.content,
        renderedContent: renderSingleBlock(block.title, block.content, resolved, displayIndex),
        enabled: true,
        isSample: false,
        orderIndex: entries.length,
      });
    }
  } else {
    const sourceTemplateBlocks = params.template?.blocks ?? [];
    for (const block of sourceTemplateBlocks) {
      const resolved = resolveForBlock(effectiveFormat, block.formatOverride);
      const active = block.enabled && resolved.includeInOutput;
      if (!active) {
        omittedDisabledCount += 1;
        continue;
      }
      const rawContent = sampleContentForTemplateBlock(block, params.isZh);
      const displayIndex = entries.length + 1;
      entries.push({
        blockId: block.id,
        blockKey: block.key ?? null,
        title: block.title,
        entryName: block.title,
        rawContent,
        renderedContent: renderSingleBlock(block.title, rawContent, resolved, displayIndex),
        enabled: true,
        isSample: true,
        orderIndex: entries.length,
      });
    }
  }

  const blockSeparator = resolveBlockSeparator(effectiveFormat);
  const combinedText = entries.map((entry) => entry.renderedContent).join(blockSeparator);
  return {
    entries,
    combinedText,
    isSample: !hasRealContent,
    blockSeparator,
    omittedDisabledCount,
    omittedEmptyCount,
  };
}

/** True when changing writingStyle affects model prose generation (user triggers re-extract). */
export function writingStyleDiffers(
  a?: DistillOutputFormat | null,
  b?: DistillOutputFormat | null,
): boolean {
  return normalizeOutputFormat(a).writingStyle !== normalizeOutputFormat(b).writingStyle;
}

function l(t: TFunction<"distill">, key: string, zh: string, en: string, isZh: boolean): string {
  return t(key, { defaultValue: isZh ? zh : en });
}

export interface DistillOutputFormatEditorProps {
  value: DistillOutputFormat;
  onChange: (next: DistillOutputFormat) => void;
  disabled?: boolean;
  writingStyleChangedHint?: boolean;
}

export function DistillOutputFormatEditor({
  value,
  onChange,
  disabled = false,
  writingStyleChangedHint = false,
}: DistillOutputFormatEditorProps) {
  const { t, i18n } = useTranslation("distill");
  const isZh = i18n.language.startsWith("zh");
  const normalized = normalizeOutputFormat(value);

  const patch = (partial: Partial<DistillOutputFormat>) => {
    if (disabled) return;
    onChange({ ...normalized, ...partial });
  };

  return (
    <div className="space-y-3">
      <p className="text-xs text-muted-foreground">{t("template.formatBlockNote")}</p>

      {/* Writing style (model-affecting) */}
      <div className="space-y-1.5">
        <span className="text-sm font-medium">{t("template.writingMode")}</span>
        <div className={cn(disabled && "pointer-events-none opacity-60")}>
          <DistillSegmented<DistillWritingStyle>
            value={normalized.writingStyle}
            onChange={(writingStyle) => patch({ writingStyle })}
            options={[
              {
                value: "follow_template",
                label: l(t, "template.writingModeFollow", "跟随模板", "Follow template", isZh),
              },
              { value: "cohesive_guide", label: t("template.writingModeProse") },
              { value: "itemized_rules", label: t("template.writingModeRules") },
            ]}
          />
        </div>
        {writingStyleChangedHint && (
          <p className="text-xs text-amber-700 dark:text-amber-300">
            {l(
              t,
              "template.writingStyleReextractHint",
              "表达体例变化会影响生成写法，需在原文页点击重新提炼才会重写正文；标题与分隔等排版已即时预览。",
              "Changing writing style affects generated prose; re-distill from Source to apply it. Presentation layout previews locally.",
              isZh,
            )}
          </p>
        )}
      </div>

      {/* Presentation options (pure local preview, zero network calls) */}
      <div className="grid gap-3 sm:grid-cols-2">
        <SettingsField label={t("template.headingStyle")}>
          <Select
            disabled={disabled}
            value={normalized.headingStyle}
            onValueChange={(next) => patch({ headingStyle: next as DistillHeadingStyle })}
          >
            <SelectTrigger className="w-full" aria-label={t("template.headingStyle")}>
              <SelectValue />
            </SelectTrigger>
            <SelectContent>
              <SelectItem value="h2">{t("template.headingH2")}</SelectItem>
              <SelectItem value="h3">{t("template.headingH3")}</SelectItem>
              <SelectItem value="bold">{t("template.headingBold")}</SelectItem>
              <SelectItem value="bracket">
                {l(t, "template.headingBracket", "方括号标题（【】）", "Bracketed (【】)", isZh)}
              </SelectItem>
              <SelectItem value="plain">{t("template.headingPlain")}</SelectItem>
              <SelectItem value="none">{t("template.headingHidden")}</SelectItem>
              <SelectItem value="custom">
                {l(t, "template.headingCustom", "自定义标题模板", "Custom template", isZh)}
              </SelectItem>
            </SelectContent>
          </Select>
        </SettingsField>

        <SettingsField label={t("template.separator")}>
          <Select
            disabled={disabled}
            value={normalized.blockSeparator}
            onValueChange={(next) => patch({ blockSeparator: next as DistillBlockSeparator })}
          >
            <SelectTrigger className="w-full" aria-label={t("template.separator")}>
              <SelectValue />
            </SelectTrigger>
            <SelectContent>
              <SelectItem value="blank_line">
                {l(t, "template.separatorBlankLine", "空行分隔", "Blank line", isZh)}
              </SelectItem>
              <SelectItem value="single_newline">
                {l(t, "template.separatorSingleNewline", "单行换行", "Single newline", isZh)}
              </SelectItem>
              <SelectItem value="horizontal_rule">
                {l(t, "template.separatorRule", "分割线（---）", "Horizontal rule (---)", isZh)}
              </SelectItem>
              <SelectItem value="custom">
                {l(t, "template.separatorCustom", "自定义分隔符", "Custom separator", isZh)}
              </SelectItem>
            </SelectContent>
          </Select>
        </SettingsField>

        {normalized.headingStyle !== "none" && (
          <SettingsField
            label={l(
              t,
              "template.headingBodySpacing",
              "标题与正文间距",
              "Heading-to-body spacing",
              isZh,
            )}
          >
            <Select
              disabled={disabled}
              value={normalized.headingBodySpacing}
              onValueChange={(next) =>
                patch({ headingBodySpacing: next as DistillHeadingBodySpacing })
              }
            >
              <SelectTrigger
                className="w-full"
                aria-label={l(
                  t,
                  "template.headingBodySpacing",
                  "标题与正文间距",
                  "Heading-to-body spacing",
                  isZh,
                )}
              >
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                <SelectItem value="single_newline">
                  {l(t, "template.spacingSingleNewline", "紧接换行", "Single newline", isZh)}
                </SelectItem>
                <SelectItem value="blank_line">
                  {l(t, "template.spacingBlankLine", "空一行", "Blank line", isZh)}
                </SelectItem>
                <SelectItem value="inline_colon">
                  {l(t, "template.spacingInlineColon", "同行冒号（：）", "Inline colon", isZh)}
                </SelectItem>
              </SelectContent>
            </Select>
          </SettingsField>
        )}

        <SettingsField label={t("template.paragraphBreak")}>
          <Select
            disabled={disabled}
            value={normalized.paragraphSpacing}
            onValueChange={(next) =>
              patch({ paragraphSpacing: next as DistillParagraphSpacing })
            }
          >
            <SelectTrigger className="w-full" aria-label={t("template.paragraphBreak")}>
              <SelectValue />
            </SelectTrigger>
            <SelectContent>
              <SelectItem value="preserve">
                {l(t, "template.paragraphPreserve", "保留原样", "Preserve original", isZh)}
              </SelectItem>
              <SelectItem value="single_newline">
                {l(t, "template.paragraphSingle", "紧凑换行", "Single newline", isZh)}
              </SelectItem>
              <SelectItem value="blank_line">
                {l(t, "template.paragraphBlank", "段间空行", "Blank line between paragraphs", isZh)}
              </SelectItem>
            </SelectContent>
          </Select>
        </SettingsField>

        <SettingsField label={t("template.listStyle")}>
          <Select
            disabled={disabled}
            value={normalized.listStyle}
            onValueChange={(next) => patch({ listStyle: next as DistillListStyle })}
          >
            <SelectTrigger className="w-full" aria-label={t("template.listStyle")}>
              <SelectValue />
            </SelectTrigger>
            <SelectContent>
              <SelectItem value="preserve">
                {l(t, "template.listPreserve", "保留原样", "Preserve original", isZh)}
              </SelectItem>
              <SelectItem value="bullet_dash">{t("template.listBullet")}</SelectItem>
              <SelectItem value="bullet_dot">
                {l(t, "template.listBulletDot", "圆点分点（•）", "Bullet dot (•)", isZh)}
              </SelectItem>
              <SelectItem value="numbered">{t("template.listNumbered")}</SelectItem>
              <SelectItem value="plain_lines">{t("template.listNone")}</SelectItem>
            </SelectContent>
          </Select>
        </SettingsField>

        {normalized.headingStyle !== "none" && normalized.headingStyle !== "custom" && (
          <label className="flex min-h-9 cursor-pointer items-center justify-between gap-3 rounded-md border px-3 py-1.5 text-sm">
            <span>{l(t, "template.showHeadingNumber", "标题带序号", "Number headings", isZh)}</span>
            <Switch
              disabled={disabled}
              checked={normalized.showHeadingNumber}
              onCheckedChange={(showHeadingNumber) => patch({ showHeadingNumber })}
            />
          </label>
        )}
      </div>

      {normalized.headingStyle === "custom" && (
        <SettingsField
          label={l(t, "template.customHeadingTemplate", "自定义标题模板", "Custom heading template", isZh)}
          hint={l(
            t,
            "template.customHeadingHint",
            "可用 {{title}} 表示类块名，{{index}} 表示序号，其余字符按原字保留。",
            "Use {{title}} for block title and {{index}} for order number; all other characters stay literal.",
            isZh,
          )}
        >
          <Input
            disabled={disabled}
            value={normalized.customHeadingTemplate}
            onChange={(event) => patch({ customHeadingTemplate: event.target.value })}
            placeholder="## {{title}}"
          />
        </SettingsField>
      )}

      {normalized.blockSeparator === "custom" && (
        <SettingsField
          label={l(t, "template.customSeparator", "自定义块间分隔", "Custom block separator", isZh)}
          hint={l(
            t,
            "template.customSeparatorHint",
            "支持任意字符与换行，正文内出现相同分隔符也不会拆分或改写类块。",
            "Any characters or line breaks are allowed; identical text inside block bodies never splits blocks.",
            isZh,
          )}
        >
          <Textarea
            rows={2}
            disabled={disabled}
            value={normalized.customBlockSeparator}
            onChange={(event) => patch({ customBlockSeparator: event.target.value })}
          />
        </SettingsField>
      )}
    </div>
  );
}

const INHERIT_VALUE = "__inherit__";

export interface DistillBlockFormatOverrideEditorProps {
  value: DistillBlockFormatOverride | null | undefined;
  onChange: (next: DistillBlockFormatOverride | null) => void;
  disabled?: boolean;
}

export function DistillBlockFormatOverrideEditor({
  value,
  onChange,
  disabled = false,
}: DistillBlockFormatOverrideEditorProps) {
  const { t, i18n } = useTranslation("distill");
  const isZh = i18n.language.startsWith("zh");
  const hasOverride = !isEmptyBlockFormatOverride(value);
  const [expanded, setExpanded] = React.useState(hasOverride);

  React.useEffect(() => {
    if (hasOverride) setExpanded(true);
  }, [hasOverride]);

  const current: DistillBlockFormatOverride = value ?? {};

  const patch = (partial: Partial<DistillBlockFormatOverride>) => {
    if (disabled) return;
    const next: DistillBlockFormatOverride = { ...current, ...partial };
    onChange(compactBlockFormatOverride(next));
  };

  return (
    <div className="space-y-2 rounded-md border border-dashed bg-muted/20 p-2.5">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <span className="text-xs font-medium">{t("template.blockOverrideTitle")}</span>
        <div className={cn(disabled && "pointer-events-none opacity-60")}>
          <DistillSegmented<"global" | "custom">
            value={expanded ? "custom" : "global"}
            onChange={(mode) => {
              if (mode === "global") {
                setExpanded(false);
                onChange(null);
              } else {
                setExpanded(true);
              }
            }}
            options={[
              { value: "global", label: t("template.blockOverrideUseGlobal") },
              { value: "custom", label: t("template.blockOverrideCustom") },
            ]}
          />
        </div>
      </div>

      {expanded && (
        <div className="grid gap-2.5 pt-1 sm:grid-cols-2">
          <SettingsField label={t("template.writingMode")}>
            <Select
              disabled={disabled}
              value={current.writingStyle ?? INHERIT_VALUE}
              onValueChange={(v) =>
                patch({ writingStyle: v === INHERIT_VALUE ? null : (v as DistillWritingStyle) })
              }
            >
              <SelectTrigger className="w-full" size="sm">
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                <SelectItem value={INHERIT_VALUE}>{t("template.blockOverrideUseGlobal")}</SelectItem>
                <SelectItem value="follow_template">
                  {l(t, "template.writingModeFollow", "跟随模板", "Follow template", isZh)}
                </SelectItem>
                <SelectItem value="cohesive_guide">{t("template.writingModeProse")}</SelectItem>
                <SelectItem value="itemized_rules">{t("template.writingModeRules")}</SelectItem>
              </SelectContent>
            </Select>
          </SettingsField>

          <SettingsField label={t("template.headingStyle")}>
            <Select
              disabled={disabled}
              value={current.headingStyle ?? INHERIT_VALUE}
              onValueChange={(v) =>
                patch({ headingStyle: v === INHERIT_VALUE ? null : (v as DistillHeadingStyle) })
              }
            >
              <SelectTrigger className="w-full" size="sm">
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                <SelectItem value={INHERIT_VALUE}>{t("template.blockOverrideUseGlobal")}</SelectItem>
                <SelectItem value="h2">{t("template.headingH2")}</SelectItem>
                <SelectItem value="h3">{t("template.headingH3")}</SelectItem>
                <SelectItem value="bold">{t("template.headingBold")}</SelectItem>
                <SelectItem value="bracket">
                  {l(t, "template.headingBracket", "方括号标题（【】）", "Bracketed (【】)", isZh)}
                </SelectItem>
                <SelectItem value="plain">{t("template.headingPlain")}</SelectItem>
                <SelectItem value="none">{t("template.headingHidden")}</SelectItem>
                <SelectItem value="custom">
                  {l(t, "template.headingCustom", "自定义标题模板", "Custom template", isZh)}
                </SelectItem>
              </SelectContent>
            </Select>
          </SettingsField>

          <SettingsField label={t("template.paragraphBreak")}>
            <Select
              disabled={disabled}
              value={current.paragraphSpacing ?? INHERIT_VALUE}
              onValueChange={(v) =>
                patch({
                  paragraphSpacing: v === INHERIT_VALUE ? null : (v as DistillParagraphSpacing),
                })
              }
            >
              <SelectTrigger className="w-full" size="sm">
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                <SelectItem value={INHERIT_VALUE}>{t("template.blockOverrideUseGlobal")}</SelectItem>
                <SelectItem value="preserve">
                  {l(t, "template.paragraphPreserve", "保留原样", "Preserve original", isZh)}
                </SelectItem>
                <SelectItem value="single_newline">
                  {l(t, "template.paragraphSingle", "紧凑换行", "Single newline", isZh)}
                </SelectItem>
                <SelectItem value="blank_line">
                  {l(t, "template.paragraphBlank", "段间空行", "Blank line", isZh)}
                </SelectItem>
              </SelectContent>
            </Select>
          </SettingsField>

          <SettingsField label={t("template.listStyle")}>
            <Select
              disabled={disabled}
              value={current.listStyle ?? INHERIT_VALUE}
              onValueChange={(v) =>
                patch({ listStyle: v === INHERIT_VALUE ? null : (v as DistillListStyle) })
              }
            >
              <SelectTrigger className="w-full" size="sm">
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                <SelectItem value={INHERIT_VALUE}>{t("template.blockOverrideUseGlobal")}</SelectItem>
                <SelectItem value="preserve">
                  {l(t, "template.listPreserve", "保留原样", "Preserve original", isZh)}
                </SelectItem>
                <SelectItem value="bullet_dash">{t("template.listBullet")}</SelectItem>
                <SelectItem value="bullet_dot">
                  {l(t, "template.listBulletDot", "圆点分点（•）", "Bullet dot (•)", isZh)}
                </SelectItem>
                <SelectItem value="numbered">{t("template.listNumbered")}</SelectItem>
                <SelectItem value="plain_lines">{t("template.listNone")}</SelectItem>
              </SelectContent>
            </Select>
          </SettingsField>

          <SettingsField
            label={l(
              t,
              "template.headingBodySpacing",
              "标题与正文间距",
              "Heading-to-body spacing",
              isZh,
            )}
          >
            <Select
              disabled={disabled}
              value={current.headingBodySpacing ?? INHERIT_VALUE}
              onValueChange={(v) =>
                patch({
                  headingBodySpacing:
                    v === INHERIT_VALUE ? null : (v as DistillHeadingBodySpacing),
                })
              }
            >
              <SelectTrigger className="w-full" size="sm">
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                <SelectItem value={INHERIT_VALUE}>{t("template.blockOverrideUseGlobal")}</SelectItem>
                <SelectItem value="single_newline">
                  {l(t, "template.spacingSingleNewline", "紧接换行", "Single newline", isZh)}
                </SelectItem>
                <SelectItem value="blank_line">
                  {l(t, "template.spacingBlankLine", "空一行", "Blank line", isZh)}
                </SelectItem>
                <SelectItem value="inline_colon">
                  {l(t, "template.spacingInlineColon", "同行冒号（：）", "Inline colon", isZh)}
                </SelectItem>
              </SelectContent>
            </Select>
          </SettingsField>

          <SettingsField
            label={l(t, "template.blockIncludeInOutput", "合入输出", "Include in assistant output", isZh)}
          >
            <Select
              disabled={disabled}
              value={
                current.includeInOutput === true
                  ? "include"
                  : current.includeInOutput === false
                    ? "exclude"
                    : INHERIT_VALUE
              }
              onValueChange={(v) =>
                patch({
                  includeInOutput:
                    v === INHERIT_VALUE ? null : v === "include",
                })
              }
            >
              <SelectTrigger className="w-full" size="sm">
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                <SelectItem value={INHERIT_VALUE}>{t("template.blockOverrideUseGlobal")}</SelectItem>
                <SelectItem value="include">{t("blocks.enabled")}</SelectItem>
                <SelectItem value="exclude">
                  {l(t, "template.blockExcludeOutput", "仅提炼不默认合入", "Exclude from default output", isZh)}
                </SelectItem>
              </SelectContent>
            </Select>
          </SettingsField>

          {current.headingStyle === "custom" && (
            <SettingsField
              className="sm:col-span-2"
              label={l(
                t,
                "template.customHeadingTemplate",
                "自定义标题模板",
                "Custom heading template",
                isZh,
              )}
            >
              <Input
                disabled={disabled}
                value={current.customHeadingTemplate ?? ""}
                onChange={(event) =>
                  patch({ customHeadingTemplate: event.target.value || null })
                }
                placeholder="## {{title}}"
              />
            </SettingsField>
          )}
        </div>
      )}
    </div>
  );
}

export interface DistillDualPreviewPanelProps {
  styleId?: string | null;
  sourceText?: string;
  sourceTitle?: string | null;
  selection?: DistillTextSelection | null;
  extractScopeMode?: DistillExtractScopeMode;
  extractTargetMode?: DistillExtractTargetMode;
  selectedBlockIds?: string[] | null;
  template: DistillTemplate | null;
  /** Pass when previewing unsaved edits to a custom template. */
  templateOverride?: DistillTemplate | null;
  outputFormatOverride?: DistillOutputFormat | null;
  supplementText?: string;
  styleBlocks?: readonly DistillBlock[] | null;
  activeMaterial?: DistillMaterial | null;
  activeMaterials?: readonly DistillMaterial[] | null;
  materialMode?: "combined" | "separate" | "assigned";
  targetBlockIds?: readonly string[] | null;
  /** Default collapsed to keep Source/Settings steady-state compact; opens on demand. */
  defaultOpen?: boolean;
}

const BOOK_PREVIEW_MAX_CHARS = 20_000;

function snapEndForPreview(text: string, limit: number): string {
  if (text.length <= limit) return text;
  let end = limit;
  if (end > 0 && end < text.length) {
    const prev = text.charCodeAt(end - 1);
    const curr = text.charCodeAt(end);
    if (prev >= 0xd800 && prev <= 0xdbff && curr >= 0xdc00 && curr <= 0xdfff) {
      end -= 1;
    }
  }
  return text.slice(0, end);
}

export function DistillDualPreviewPanel({
  styleId,
  sourceText = "",
  sourceTitle = null,
  selection = null,
  extractScopeMode = "full",
  extractTargetMode = "full",
  selectedBlockIds = null,
  template,
  templateOverride = null,
  outputFormatOverride = null,
  supplementText = "",
  styleBlocks = null,
  activeMaterial = null,
  activeMaterials = null,
  materialMode = "combined",
  targetBlockIds = null,
  defaultOpen = false,
}: DistillDualPreviewPanelProps) {
  const { t, i18n } = useTranslation("distill");
  const isZh = i18n.language.startsWith("zh");

  const [open, setOpen] = React.useState(defaultOpen);
  const [target, setTarget] = React.useState<"model" | "assistant">("assistant");
  const [assistantView, setAssistantView] = React.useState<"entries" | "combined">("entries");

  const [modelPreview, setModelPreview] = React.useState<DistillPreviewResponse | null>(null);
  const [modelLoading, setModelLoading] = React.useState(false);
  const [modelError, setModelError] = React.useState<string | null>(null);
  const [modelRefreshNonce, setModelRefreshNonce] = React.useState(0);

  const effectiveTemplate: DistillTemplate | null = templateOverride ?? template;

  // Pure local assistant preview: NEVER issues a network/model request on formatting changes.
  const localAssistantPreview = React.useMemo(
    () =>
      renderLocalAssistantPreview({
        template: effectiveTemplate,
        styleBlocks,
        outputFormat: outputFormatOverride ?? effectiveTemplate?.outputFormat ?? null,
        isZh,
      }),
    [effectiveTemplate, isZh, outputFormatOverride, styleBlocks],
  );

  const resolvedMaterials = React.useMemo(() => {
    if (activeMaterials && activeMaterials.length > 0) return activeMaterials;
    return activeMaterial ? [activeMaterial] : [];
  }, [activeMaterial, activeMaterials]);
  const hasMaterials = resolvedMaterials.length > 0;
  const taskSamplingActive = React.useMemo(
    () => isTaskSamplingActive(resolvedMaterials),
    [resolvedMaterials],
  );
  const participatingMaterials = React.useMemo(
    () => computeParticipatingMaterialsForRun(resolvedMaterials, materialMode, targetBlockIds),
    [materialMode, resolvedMaterials, targetBlockIds],
  );
  const primaryMaterial = participatingMaterials[0] ?? resolvedMaterials[0] ?? null;

  const materialEntries = React.useMemo(
    () =>
      participatingMaterials
        .map((mat) => ({
          material: mat,
          ranges: computeEffectiveMaterialRangesForRun(mat, taskSamplingActive),
          isExcerpt: isMaterialEffectivelyExcerpt(mat, taskSamplingActive),
        }))
        .filter((entry) => entry.ranges.length > 0),
    [participatingMaterials, taskSamplingActive],
  );
  const materialIsExcerpt = React.useMemo(
    () => taskSamplingActive || materialEntries.some((entry) => entry.isExcerpt),
    [materialEntries, taskSamplingActive],
  );
  const materialTotalChars = React.useMemo(
    () => materialEntries.reduce((sum, entry) => sum + sumRangeChars(entry.ranges), 0),
    [materialEntries],
  );
  const materialTruncated = Boolean(hasMaterials && materialTotalChars > BOOK_PREVIEW_MAX_CHARS);

  // Only model-affecting inputs should re-trigger `/api/distill/preview` for target="model".
  // Pure presentation tweaks (headingStyle, separators, spacing) intentionally DO NOT appear here.
  const modelKey = React.useMemo(() => {
    const effectiveFormat = normalizeOutputFormat(
      outputFormatOverride ?? effectiveTemplate?.outputFormat,
    );
    const activeBlocks = (effectiveTemplate?.blocks ?? []).map((b) => ({
      id: b.id,
      title: b.title,
      prompt: b.prompt,
      enabled: b.enabled,
      tierOverride: b.tierOverride ?? null,
      writingStyle: b.formatOverride?.writingStyle ?? null,
      listStyle: b.formatOverride?.listStyle ?? null,
    }));
    return JSON.stringify({
      styleId: styleId ?? null,
      materials: hasMaterials
        ? materialEntries.map((entry) => ({
            id: entry.material.id,
            revision: entry.material.revision,
            title: entry.material.title,
            textAvailable: entry.material.textAvailable,
            isExcerpt: entry.isExcerpt,
            ranges: entry.ranges,
          }))
        : null,
      taskSamplingActive: hasMaterials ? taskSamplingActive : false,
      materialMode: hasMaterials ? materialMode : "combined",
      sourceText: hasMaterials ? null : sourceText,
      sourceTitle: primaryMaterial ? primaryMaterial.title || sourceTitle : (sourceTitle ?? null),
      extractScopeMode: hasMaterials ? "full" : extractScopeMode,
      selection: hasMaterials ? null : extractScopeMode === "selection" ? selection : null,
      extractTargetMode,
      selectedBlockIds: extractTargetMode === "partial" ? (selectedBlockIds ?? []) : null,
      templateId: effectiveTemplate?.id ?? null,
      templateTier: effectiveTemplate?.tier ?? "brief",
      generalPrompt: effectiveTemplate?.generalPrompt ?? "",
      writingStyle: effectiveFormat.writingStyle,
      listStyle: effectiveFormat.listStyle,
      activeBlocks,
      supplementText,
    });
  }, [
    effectiveTemplate,
    extractScopeMode,
    extractTargetMode,
    hasMaterials,
    materialEntries,
    materialMode,
    outputFormatOverride,
    primaryMaterial,
    selectedBlockIds,
    selection,
    sourceText,
    sourceTitle,
    styleId,
    supplementText,
    taskSamplingActive,
  ]);

  // Ref holds latest full request payload so presentation-only edits don't re-trigger the effect.
  const latestModelRequestRef = React.useRef<DistillPreviewRequest | null>(null);
  latestModelRequestRef.current = {
    target: "model",
    styleId: styleId ?? null,
    templateId: effectiveTemplate?.id ?? null,
    template: templateOverride ?? effectiveTemplate ?? null,
    sourceText,
    sourceTitle: primaryMaterial ? primaryMaterial.title || sourceTitle || null : (sourceTitle ?? null),
    selection: hasMaterials ? null : extractScopeMode === "selection" ? selection : null,
    extractScopeMode: hasMaterials ? "full" : extractScopeMode,
    extractTargetMode,
    selectedBlockIds: extractTargetMode === "partial" ? selectedBlockIds : null,
    outputFormatOverride: outputFormatOverride ?? effectiveTemplate?.outputFormat ?? null,
    supplementText,
    allowSampleSource: hasMaterials ? materialTotalChars === 0 : sourceText.trim().length === 0,
    isExcerpt: hasMaterials ? materialIsExcerpt : false,
    isSampled: hasMaterials ? taskSamplingActive : false,
  };
  const latestMaterialContextRef = React.useRef({
    hasMaterials,
    resolvedMaterials,
    materialEntries,
    materialIsExcerpt,
    taskSamplingActive,
  });
  latestMaterialContextRef.current = {
    hasMaterials,
    resolvedMaterials,
    materialEntries,
    materialIsExcerpt,
    taskSamplingActive,
  };

  React.useEffect(() => {
    if (!open || target !== "model") return;
    let cancelled = false;
    const controller = new AbortController();
    const timer = setTimeout(() => {
      const basePayload = latestModelRequestRef.current;
      const matCtx = latestMaterialContextRef.current;
      if (!basePayload || cancelled) return;

      const run = async () => {
        if (matCtx.hasMaterials && matCtx.resolvedMaterials.some((m) => !m.textAvailable)) {
          setModelPreview(null);
          setModelError(t("book.textUnavailable"));
          setModelLoading(false);
          return;
        }
        setModelLoading(true);
        setModelError(null);
        try {
          let payload = basePayload;
          if (matCtx.hasMaterials) {
            let remaining = BOOK_PREVIEW_MAX_CHARS;
            const bookBlocks: string[] = [];
            const multiple = matCtx.materialEntries.length > 1;
            for (const entry of matCtx.materialEntries) {
              if (remaining <= 0) break;
              const chunks: string[] = [];
              const header = multiple
                ? `=== ${entry.material.title || entry.material.fileName} ===\n`
                : "";
              const blockSep = bookBlocks.length > 0 ? 2 : 0;
              if (remaining <= blockSep + header.length) break;
              remaining -= blockSep + header.length;

              for (const range of entry.ranges) {
                if (remaining <= 0) break;
                const sepCost = chunks.length > 0 ? 2 : 0;
                const budget = remaining - sepCost;
                if (budget <= 0) break;
                const sliceEnd = Math.min(range.end, range.start + budget);
                const rawChunk = await distillApi.readMaterialText(
                  entry.material.id,
                  range.start,
                  sliceEnd,
                  { signal: controller.signal },
                );
                if (cancelled) return;
                const trimmed = rawChunk.replace(/^\n+|\n+$/g, "");
                if (trimmed.length > 0) {
                  chunks.push(trimmed);
                  remaining -= sepCost + trimmed.length;
                }
              }
              if (chunks.length > 0) {
                bookBlocks.push(header + chunks.join("\n\n"));
              }
            }
            const bookText = snapEndForPreview(bookBlocks.join("\n\n"), BOOK_PREVIEW_MAX_CHARS);
            payload = {
              ...basePayload,
              sourceText: bookText,
              extractScopeMode: "full",
              selection: null,
              isExcerpt: matCtx.materialIsExcerpt,
              isSampled: matCtx.taskSamplingActive,
              allowSampleSource: bookText.trim().length === 0,
            };
          }
          const response = await distillApi.preview(payload, { signal: controller.signal });
          if (cancelled) return;
          setModelPreview(response);
        } catch (error) {
          if (cancelled || (error instanceof Error && error.name === "AbortError")) return;
          setModelError(formatDistillApiError(t, error, "source.previewError", isZh));
        } finally {
          if (!cancelled) setModelLoading(false);
        }
      };

      void run();
    }, 240);

    return () => {
      cancelled = true;
      clearTimeout(timer);
      controller.abort();
    };
  }, [isZh, modelKey, modelRefreshNonce, open, t, target]);

  const handleCopy = async (text: string) => {
    if (!text) return;
    try {
      await copyTextToClipboard(text);
      toast.success(t("common.copied"));
    } catch {
      toast.error(t("library.copyFailed"));
    }
  };

  return (
    <section className="rounded-xl border bg-card/40">
      <div className="flex flex-wrap items-center justify-between gap-2 px-3 py-2">
        <button
          type="button"
          onClick={() => setOpen((prev) => !prev)}
          aria-expanded={open}
          className="flex min-w-0 items-center gap-2 text-left text-sm font-semibold hover:text-primary"
        >
          <Eye className="size-4 shrink-0 text-muted-foreground" />
          <span>{t("source.previewTitle")}</span>
        </button>

        {open && (
          <DistillSegmented<"model" | "assistant">
            value={target}
            onChange={setTarget}
            options={[
              { value: "model", label: t("source.previewToModel") },
              { value: "assistant", label: t("source.previewToAssistant") },
            ]}
          />
        )}
      </div>

      {open && (
        <div className="space-y-3 border-t px-3 py-3">
          {target === "assistant" ? (
            <div className="space-y-2.5">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex flex-wrap items-center gap-2">
                  {localAssistantPreview.isSample && (
                    <Badge variant="secondary" className="text-[11px]">
                      {t("source.previewSampleBadge")}
                    </Badge>
                  )}
                  <span className="text-xs text-muted-foreground">
                    {t("library.blockCount", { count: localAssistantPreview.entries.length })}
                  </span>
                </div>

                <div className="flex items-center gap-1.5">
                  <DistillSegmented<"entries" | "combined">
                    value={assistantView}
                    onChange={setAssistantView}
                    options={[
                      {
                        value: "entries",
                        label: l(t, "source.previewEntries", "条目顺序", "Entries", isZh),
                      },
                      {
                        value: "combined",
                        label: l(t, "source.previewCombined", "拼合全文", "Combined", isZh),
                      },
                    ]}
                  />
                  {localAssistantPreview.combinedText && (
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      onClick={() => void handleCopy(localAssistantPreview.combinedText)}
                    >
                      <Copy className="size-3" />
                      <span>{t("common.copy")}</span>
                    </Button>
                  )}
                </div>
              </div>

              {localAssistantPreview.entries.length === 0 ? (
                <p className="text-xs text-muted-foreground">{t("source.previewEmpty")}</p>
              ) : assistantView === "entries" ? (
                <ol className="max-h-96 space-y-2 overflow-y-auto pr-1">
                  {localAssistantPreview.entries.map((entry, index) => (
                    <li
                      key={`${entry.blockId}-${index}`}
                      className="space-y-1 rounded-lg border bg-background/70 p-2.5"
                    >
                      <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
                        <span className="font-medium text-foreground">
                          {index + 1}. {resolveBlockDisplayTitle({ key: entry.blockKey, title: entry.title }, t)}
                        </span>
                        <Button
                          type="button"
                          variant="ghost"
                          size="xs"
                          onClick={() => void handleCopy(entry.renderedContent)}
                        >
                          <Copy className="size-3" />
                          <span>{t("common.copy")}</span>
                        </Button>
                      </div>
                      <pre className="overflow-x-auto whitespace-pre-wrap break-words font-sans text-xs leading-relaxed text-muted-foreground">
                        {entry.renderedContent}
                      </pre>
                    </li>
                  ))}
                </ol>
              ) : (
                <pre className="max-h-96 overflow-auto whitespace-pre-wrap break-words rounded-lg border bg-background/70 p-3 font-sans text-xs leading-relaxed text-foreground">
                  {localAssistantPreview.combinedText}
                </pre>
              )}
            </div>
          ) : (
            <div className="space-y-2.5">
              {(() => {
                const mp = modelPreview?.modelPreview ?? null;
                const copyCombined = mp
                  ? [mp.systemPrompt, mp.userPrompt].filter(Boolean).join("\n\n---\n\n")
                  : "";
                return (
                  <>
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <div className="flex flex-wrap items-center gap-2">
                        {mp?.isSampleSource && (
                          <Badge variant="secondary" className="text-[11px]">
                            {t("source.previewSampleBadge")}
                          </Badge>
                        )}
                        {hasMaterials && !mp?.isSampleSource && materialTruncated && (
                          <Badge variant="secondary" className="text-[11px]">
                            {t("source.previewOpeningOnly")}
                          </Badge>
                        )}
                        {modelLoading && (
                          <span
                            role="status"
                            className="flex items-center gap-1.5 text-xs text-muted-foreground"
                          >
                            <Loader2 className="size-3.5 motion-safe:animate-spin" />
                            <span>{t("source.previewLoading")}</span>
                          </span>
                        )}
                      </div>

                      <div className="flex items-center gap-1.5">
                        <Button
                          type="button"
                          variant="outline"
                          size="xs"
                          disabled={modelLoading}
                          onClick={() => setModelRefreshNonce((n) => n + 1)}
                        >
                          <RefreshCw
                            className={cn("size-3", modelLoading && "motion-safe:animate-spin")}
                          />
                          <span>{t("common.refresh")}</span>
                        </Button>
                        {copyCombined && (
                          <Button
                            type="button"
                            variant="outline"
                            size="xs"
                            onClick={() => void handleCopy(copyCombined)}
                          >
                            <Copy className="size-3" />
                            <span>{t("common.copy")}</span>
                          </Button>
                        )}
                      </div>
                    </div>

                    {modelError && (
                      <div
                        role="alert"
                        className="flex flex-wrap items-center gap-2 rounded-md border border-destructive/40 bg-destructive/5 px-2.5 py-2 text-xs text-destructive"
                      >
                        <span>{modelError}</span>
                        <Button
                          type="button"
                          variant="outline"
                          size="xs"
                          onClick={() => setModelRefreshNonce((n) => n + 1)}
                        >
                          {t("common.retry")}
                        </Button>
                      </div>
                    )}

                    {mp && !modelError && (
                      <div className="space-y-2.5">
                        {mp.systemPrompt && (
                          <div className="space-y-1">
                            <div className="flex items-center justify-between text-xs font-medium text-muted-foreground">
                              <span>
                                {l(
                                  t,
                                  "source.previewSystemPrompt",
                                  "提炼指令（System）",
                                  "System instructions",
                                  isZh,
                                )}
                              </span>
                              <span>{t("common.chars", { count: mp.systemPrompt.length })}</span>
                            </div>
                            <pre className="max-h-64 overflow-auto whitespace-pre-wrap break-words rounded-lg border bg-background/70 p-2.5 font-sans text-xs leading-relaxed text-foreground">
                              {mp.systemPrompt}
                            </pre>
                          </div>
                        )}

                        {mp.userPrompt && (
                          <div className="space-y-1">
                            <div className="flex items-center justify-between text-xs font-medium text-muted-foreground">
                              <span>
                                {l(
                                  t,
                                  "source.previewUserMessage",
                                  "本次发送原文（User）",
                                  "Source text sent (User)",
                                  isZh,
                                )}
                              </span>
                              <span>{t("common.chars", { count: mp.userPrompt.length })}</span>
                            </div>
                            <pre className="max-h-64 overflow-auto whitespace-pre-wrap break-words rounded-lg border bg-background/70 p-2.5 font-sans text-xs leading-relaxed text-foreground">
                              {mp.userPrompt}
                            </pre>
                          </div>
                        )}
                      </div>
                    )}

                    {!mp && !modelLoading && !modelError && (
                      <p className="text-xs text-muted-foreground">{t("source.previewEmpty")}</p>
                    )}
                  </>
                );
              })()}
            </div>
          )}
        </div>
      )}
    </section>
  );
}

export default DistillOutputFormatEditor;
