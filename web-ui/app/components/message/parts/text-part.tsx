import * as React from "react";
import { useTranslation } from "react-i18next";

import Markdown from "~/components/markdown/markdown";
import { Button } from "~/components/ui/button";

interface TextPartProps {
  text: string;
  isAnimating?: boolean;
  onClickCitation?: (id: string) => void;
  view?: { conversationId: string; messageId: string; part: number };
  contextShortened?: boolean;
}

function InteractiveBlock({
  view,
  code,
  html,
  index,
}: {
  view: NonNullable<TextPartProps["view"]>;
  code: string;
  html: string;
  index: number;
}) {
  const { t } = useTranslation("tavern");
  const [original, setOriginal] = React.useState(false);
  const [problem, setProblem] = React.useState<string>();
  return (
    <>
      <div className="flex flex-wrap gap-1">
        <Button
          size="sm"
          variant="outline"
          type="button"
          onClick={() => {
            setProblem(undefined);
            window.dispatchEvent(
              new CustomEvent("tavern-message", {
                detail: {
                  chat: view.conversationId,
                  id: view.messageId,
                  slot: view.part + "-" + index,
                  html,
                  onError: setProblem,
                },
              }),
            );
          }}
        >
          {t(problem ? "scripts.retryView" : "scripts.openView")}
        </Button>
        <Button size="sm" variant="ghost" type="button" onClick={() => setOriginal(!original)}>
          {t(original ? "scripts.collapse" : "scripts.original")}
        </Button>
      </div>
      {problem && (
        <div role="alert" className="text-sm select-text">
          {problem}
        </div>
      )}
      {original && <Markdown content={code} />}
    </>
  );
}

export function TextPart({ text, isAnimating, onClickCitation, view, contextShortened }: TextPartProps) {
  if (!text) return null;
  const shortenedAttr = contextShortened ? "true" : undefined;
  if (view) {
    const blocks = Array.from(
      text.matchAll(/^[ \t]*```(?:html|htm)?[ \t]*\r?\n([\s\S]*?)^[ \t]*```[ \t]*\r?$/gim),
    ).filter((match) =>
      /<(?:!doctype\s+html|html|body|script)\b[^>]*>|<[a-z][a-z0-9:.-]*\b[^<>]*\son[a-z]+\s*=/i.test(
        match[1],
      ),
    );
    if (blocks.length) {
      let start = 0;
      const content = blocks.map((block, index) => {
        const before = text.slice(start, block.index);
        start = block.index + block[0].length;
        return (
          <React.Fragment key={view.messageId + "-" + index}>
            {before.trim() && <Markdown content={before} onClickCitation={onClickCitation} />}
            <InteractiveBlock view={view} code={block[0]} html={block[1]} index={index} />
          </React.Fragment>
        );
      });
      const tail = text.slice(start);
      return (
        <div data-part="text" data-context-shortened={shortenedAttr}>
          {content}
          {tail.trim() && <Markdown content={tail} onClickCitation={onClickCitation} />}
        </div>
      );
    }
  }
  return (
    <div data-part="text" data-context-shortened={shortenedAttr}>
      <Markdown content={text} isAnimating={isAnimating} onClickCitation={onClickCitation} />
    </div>
  );
}
