import * as React from "react";
import { useTranslation } from "react-i18next";

import { connectTranslatorDraft } from "@overlay/lib/translator-draft";
import { extractErrorMessage } from "~/lib/error";
import { onWebAuthRequired, requestWebAuthToken } from "~/services/api";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { Input } from "~/components/ui/input";

export function WebAuthGate() {
  const { t } = useTranslation();
  const [gate, setGate] = React.useState<"locked" | "disabled" | null>(null);
  const [password, setPassword] = React.useState("");
  const [submitting, setSubmitting] = React.useState(false);
  const [error, setError] = React.useState<string | null>(null);
  const contentRef = React.useRef<HTMLDivElement>(null);
  const inputRef = React.useRef<HTMLInputElement>(null);
  const retryRef = React.useRef<HTMLButtonElement>(null);
  const errorId = React.useId();

  React.useLayoutEffect(connectTranslatorDraft, []);
  React.useLayoutEffect(() => {
    return onWebAuthRequired((detail) => {
      setGate(detail.disabled ? "disabled" : "locked");
    });
  }, []);

  async function onSubmit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (submitting) return;
    inputRef.current?.focus();
    if (password.length === 0) {
      setError(t("web_auth_gate.password_required"));
      return;
    }

    setSubmitting(true);
    setError(null);
    try {
      await requestWebAuthToken(password);
    } catch (submitError) {
      setError(extractErrorMessage(submitError, t("web_auth_gate.unlock_failed")));
      inputRef.current?.select();
      return;
    } finally {
      setSubmitting(false);
    }
    setPassword("");
    setGate(null);
    window.location.reload();
  }

  if (!gate) return null;
  const disabled = gate === "disabled";

  return (
    <Dialog open>
      <DialogContent
        ref={contentRef}
        aria-modal="true"
        overlayClassName="bg-black/45 backdrop-blur-[2px]"
        className="max-h-[calc(100dvh-2rem)] overflow-y-auto sm:max-w-sm"
        showCloseButton={false}
        onEscapeKeyDown={(event) => event.preventDefault()}
        onPointerDownOutside={(event) => {
          event.preventDefault();
          const { originalEvent } = event.detail;
          const target = originalEvent.target;
          if (!(target instanceof Element) || target.getAttribute("data-slot") !== "dialog-overlay") return;
          if (originalEvent.button === 0 && !originalEvent.ctrlKey) {
            originalEvent.preventDefault();
          }
          const content = contentRef.current;
          const active = document.activeElement;
          if (content && (!active || !content.contains(active) || active === content)) {
            (disabled ? retryRef.current : inputRef.current)?.focus({ preventScroll: true });
          }
        }}
        onInteractOutside={(event) => event.preventDefault()}
      >
        <DialogHeader>
          <DialogTitle>{t(disabled ? "web_auth_gate.disabled_title" : "web_auth_gate.title")}</DialogTitle>
          <DialogDescription>
            {t(disabled ? "web_auth_gate.disabled_description" : "web_auth_gate.description")}
          </DialogDescription>
        </DialogHeader>
        {disabled ? (
          <Button ref={retryRef} type="button" variant="secondary" onClick={() => window.location.reload()}>
            {t("web_auth_gate.retry")}
          </Button>
        ) : (
          <form className="space-y-3" onSubmit={onSubmit}>
            <Input
              ref={inputRef}
              type="password"
              value={password}
              onChange={(event) => {
                setPassword(event.target.value);
                setError(null);
              }}
              aria-label={t("web_auth_gate.password_placeholder")}
              aria-invalid={!!error}
              aria-describedby={error ? errorId : undefined}
              placeholder={t("web_auth_gate.password_placeholder")}
              autoComplete="current-password"
              readOnly={submitting}
            />
            {error && <p role="alert" id={errorId} className="text-sm text-destructive">{error}</p>}
            <Button className="w-full" type="submit" disabled={submitting}>
              {submitting ? t("web_auth_gate.unlocking") : t("web_auth_gate.unlock")}
            </Button>
          </form>
        )}
      </DialogContent>
    </Dialog>
  );
}
