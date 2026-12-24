import * as React from "react";

import { Link } from "react-router";
import { toast } from "sonner";
import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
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
import { parseInteger } from "./commit-fields";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";

export function SettingsField({
  label,
  hint,
  children,
  className,
}: {
  label: string;
  hint?: string;
  children: React.ReactNode;
  className?: string;
}) {
  return (
    <label className={cn("flex flex-col gap-1.5", className)}>
      <span className="text-sm font-medium">{label}</span>
      {children}
      {hint ? <span className="text-xs text-muted-foreground">{hint}</span> : null}
    </label>
  );
}

/** 超出上限时的提示。输入框不设 maxLength：浏览器会不声不响地截掉粘贴内容的尾部。 */
export function TextLimit({ length, limit }: { length: number; limit: number }) {
  const { t } = useTranslation("settings");
  if (length <= limit) return null;
  return (
    <span role="alert" className="text-xs text-destructive" data-testid="text-limit">
      {t("common.text_too_long", { length, limit })}
    </span>
  );
}

export function SettingsSwitchRow({
  label,
  checked,
  onCheckedChange,
  disabled,
}: {
  label: string;
  checked: boolean;
  onCheckedChange: (checked: boolean) => void;
  disabled?: boolean;
}) {
  return (
    <label className="rk-toggle-row flex min-h-10 cursor-pointer items-center gap-3 px-2 py-1.5 has-disabled:cursor-default">
      <span className="text-sm">{label}</span>
      <Switch aria-label={label} checked={checked} onCheckedChange={onCheckedChange} disabled={disabled} />
    </label>
  );
}

export function SettingsSelectField({
  label,
  value,
  onValueChange,
  options,
  placeholder,
  className,
}: {
  label: string;
  value: string;
  onValueChange: (value: string) => void;
  options: Array<{ value: string; label: string }>;
  placeholder?: string;
  className?: string;
}) {
  return (
    <SettingsField label={label} className={className}>
      <Select value={value} onValueChange={onValueChange}>
        <SelectTrigger aria-label={label} className="w-full">
          <SelectValue placeholder={placeholder} />
        </SelectTrigger>
        <SelectContent>
          {options.map((option) => (
            <SelectItem key={option.value} value={option.value}>
              {option.label}
            </SelectItem>
          ))}
        </SelectContent>
      </Select>
    </SettingsField>
  );
}

export function SettingsCheckboxGroup({
  manage,
  label,
  items,
  selected,
  onChange,
}: {
  label: string;
  manage?: string;
  items: Array<{ id: string; label: string; disabled?: boolean }>;
  selected: string[];
  onChange: (next: string[]) => void;
}) {
  const { t } = useTranslation("settings");
  const chosen = items.filter(item => selected.includes(item.id));
  return (
    <div className="flex min-h-9 items-start justify-between gap-2">
      {items.length === 0 ? <span className="text-sm font-medium">{label}</span> : (
        <details className="min-w-0 flex-1">
          <summary className="cursor-pointer text-sm font-medium">
            {label}
            {chosen.length > 0 && <span className="ml-2 font-normal text-muted-foreground [overflow-wrap:anywhere]">{chosen.map(item => item.label).join(" · ")}</span>}
          </summary>
          <div className="mt-1 grid max-h-64 gap-1 overflow-y-auto md:grid-cols-2">
            {
          items.map((item) => {
            const checked = selected.includes(item.id);
            return (
              <label key={item.id} className="flex items-center gap-2 rounded-sm px-1 py-1.5 text-sm">
                <Checkbox
                  checked={checked}
                  disabled={item.disabled}
                  onCheckedChange={(value) => {
                    const next = value === true
                      ? [...selected, item.id]
                      : selected.filter((id) => id !== item.id);
                    onChange(next);
                  }}
                />
                <span className="truncate">{item.label}</span>
              </label>
            );
          })}
          </div>
        </details>
      )}
      {manage && <Link to={manage} aria-label={`${t("common.manage")} ${label}`} className="shrink-0 text-sm text-primary hover:underline">{t("common.manage")}</Link>}
    </div>
  );
}

export function SettingsSegmented<T extends string>({
  value,
  onChange,
  options,
}: {
  value: T;
  onChange: (value: T) => void;
  options: Array<{ value: T; label: string }>;
}) {
  return (
    <div className="rk-segments inline-flex max-w-full flex-wrap gap-0.5 p-0.5">
      {options.map((option) => (
        <button
          key={option.value}
          aria-pressed={value === option.value}
          type="button"
          className={cn(
            "min-h-8 rounded px-3 py-1 text-sm font-semibold transition-colors",
            value === option.value
              ? "bg-primary text-primary-foreground shadow-sm underline decoration-current underline-offset-4 hover:text-primary-foreground!"
              : "text-muted-foreground",
          )}
          onClick={() => onChange(option.value)}
        >
          {option.label}
        </button>
      ))}
    </div>
  );
}

/** 设置列表：整组一张卡，项与项之间细分隔线（与 App 的卡片组一致），里面放 SettingsListCard */
export function SettingsList({ children }: { children: React.ReactNode }) {
  return <div className="rk-group overflow-hidden">{children}</div>;
}

export function SettingsListCard({
  title,
  description,
  href,
  badges,
  actions,
}: {
  title: string;
  description?: string;
  href?: string;
  badges?: React.ReactNode;
  actions?: React.ReactNode;
}) {
  const content = (
    <>
      <div className="flex flex-wrap items-center gap-2">
        <p className="truncate text-sm font-medium">{title}</p>
        {badges}
      </div>
      {description ? <p className="line-clamp-2 text-xs text-muted-foreground">{description}</p> : null}
    </>
  );
  return (
    <div className="flex min-h-12 flex-wrap items-center justify-between gap-x-2 gap-y-1 px-3 py-2">
      {href ? (
        <Link to={href} className="min-w-0 flex-[1_1_9rem] space-y-0.5 rounded-sm transition hover:bg-accent/30 focus-visible:ring-2">
          {content}
        </Link>
      ) : <div className="min-w-0 flex-[1_1_9rem] space-y-0.5">{content}</div>}
      {actions ? <div className="flex shrink-0 items-center gap-1">{actions}</div> : null}
    </div>
  );
}

export function ListPosition({ name, count, index, disabled, move }: {
  name: string;
  count: number;
  index: number;
  disabled?: boolean;
  move: (target: number) => void;
}) {
  const { t } = useTranslation("settings");
  if (count < 8) return null;
  return (
    <select className="h-8 rounded-md border bg-background px-1 text-sm tabular-nums"
      value={index} disabled={disabled} aria-label={t("common.position", { name })}
      onChange={event => move(Number(event.target.value))}>
      {Array.from({ length: count }, (_, position) => (
        <option key={position} value={position}>{position + 1}</option>
      ))}
    </select>
  );
}

export function ConfirmDeleteDialog({
  open,
  onOpenChange,
  title,
  description,
  onConfirm,
  loading,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  title: string;
  description: string;
  onConfirm: () => Promise<void> | void;
  loading?: boolean;
}) {
  const { t } = useTranslation("settings");
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>{title}</DialogTitle>
          <DialogDescription>{description}</DialogDescription>
        </DialogHeader>
        <DialogFooter>
          <Button type="button" variant="outline" onClick={() => onOpenChange(false)}>
            {t("common.cancel")}
          </Button>
          <Button
            type="button"
            variant="destructive"
            disabled={loading}
            onClick={() => {
              void onConfirm();
            }}
          >
            {loading ? t("common.deleting") : t("common.delete")}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

export function CreateNameDialog({
  open,
  onOpenChange,
  title,
  placeholder,
  extra,
  afterName,
  initialName,
  submitLabel,
  submittingLabel,
  footerStart,
  submitInHeader,
  onSubmit,
  loading,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  title: string;
  placeholder?: string;
  extra?: React.ReactNode;
  afterName?: React.ReactNode;
  initialName?: string;
  submitLabel?: string;
  submittingLabel?: string;
  footerStart?: React.ReactNode;
  submitInHeader?: boolean;
  onSubmit: (name: string) => Promise<void> | void;
  loading?: boolean;
}) {
  const { t } = useTranslation("settings");
  const [name, setName] = React.useState("");
  const [submitting, setSubmitting] = React.useState(false);
  const submittingRef = React.useRef(false);
  const formId = React.useId();

  React.useEffect(() => {
    if (open) {
      setName(initialName ?? "");
    }
  }, [open, initialName]);

  const busy = Boolean(loading || submitting);
  const handleSubmit = async (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (loading || submittingRef.current) return;
    submittingRef.current = true;
    setSubmitting(true);
    try {
      await onSubmit(name);
    } finally {
      submittingRef.current = false;
      setSubmitting(false);
    }
  };

  const submitButton = (
    <Button type="submit" form={formId} disabled={busy}>
      {busy
        ? (submittingLabel ?? t("common.creating"))
        : (submitLabel ?? t("common.create"))}
    </Button>
  );

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="rk-create-dialog flex max-h-[90svh] flex-col gap-3 p-4">
        <DialogHeader className={submitInHeader ? "flex-row items-center justify-between space-y-0 pr-8" : undefined}>
          <DialogTitle>{title}</DialogTitle>
          {submitInHeader ? submitButton : null}
        </DialogHeader>
        <form
          id={formId}
          className="flex min-h-0 flex-1 flex-col gap-3"
          onSubmit={(event) => void handleSubmit(event)}
        >
          <div className="min-h-0 flex-1 space-y-3 overflow-y-auto pr-1">
            {extra}
            <Input
              value={name}
              onChange={(event) => setName(event.target.value)}
              placeholder={placeholder}
              autoFocus
            />
            {afterName}
          </div>
          <DialogFooter className="shrink-0">
            {footerStart ? <div className="mr-auto">{footerStart}</div> : null}
            <Button type="button" variant="outline" onClick={() => onOpenChange(false)}>
              {t("common.cancel")}
            </Button>
            {submitInHeader ? null : submitButton}
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

export function reportSettingsError(error: unknown, fallback: string) {
  toast.error(extractErrorMessage(error, fallback));
}

export function SettingsPageHeader({
  title,
  description,
  actions,
}: {
  title: React.ReactNode;
  description?: string;
  actions?: React.ReactNode;
}) {
  return (
    <div className="flex flex-wrap items-center justify-between gap-3">
      <div className="min-w-0 flex-[1_1_16rem] space-y-0.5">
        <h1 className="text-lg font-semibold [overflow-wrap:anywhere]">{title}</h1>
        {description ? <p className="text-xs leading-5 text-muted-foreground">{description}</p> : null}
      </div>
      {actions ? <div className="flex flex-wrap items-center gap-2">{actions}</div> : null}
    </div>
  );
}

export function SettingsFormActions({
  onSave,
  saving,
  extra,
}: {
  onSave: () => void;
  saving?: boolean;
  extra?: React.ReactNode;
}) {
  const { t } = useTranslation("settings");
  return (
    <div className="flex flex-wrap items-center gap-2">
      <Button type="button" onClick={onSave} disabled={saving}>
        {saving ? t("common.saving") : t("common.save")}
      </Button>
      {extra}
    </div>
  );
}

export { Input, Textarea };

export function SettingsDialogContent({ children, className }: React.PropsWithChildren<{ className?: string }>) {
  const [viewport, setViewport] = React.useState<React.CSSProperties>();
  React.useLayoutEffect(() => {
    const visual = window.visualViewport;
    if (!visual) return;
    const resize = () => setViewport({ maxHeight: visual.height - 16, top: visual.offsetTop + visual.height / 2 });
    resize();
    visual.addEventListener("resize", resize);
    visual.addEventListener("scroll", resize);
    return () => {
      visual.removeEventListener("resize", resize);
      visual.removeEventListener("scroll", resize);
    };
  }, []);
  return (
    <DialogContent className={cn("flex max-h-[92dvh] flex-col gap-3 overflow-y-auto p-4", className)} style={viewport}>
      {children}
    </DialogContent>
  );
}

export function SettingsReadStatus({ error, retry, stale = false }: {
  error: unknown;
  retry: () => void;
  stale?: boolean;
}) {
  const { t } = useTranslation("settings");
  if (!error) return stale ? null : <p data-settings-read-status="loading" role="status" className="text-sm text-muted-foreground">{t("common.loading")}</p>;
  return (
    <div role="alert" className="flex flex-wrap items-center gap-2 text-sm">
      <span>{t(stale ? "common.refresh_failed" : "common.load_failed")}</span>
      <span className="text-muted-foreground [overflow-wrap:anywhere]">{extractErrorMessage(error, "")}</span>
      <Button variant="outline" size="sm" onClick={retry}>{t("common.retry")}</Button>
    </div>
  );
}

export function SettingsInteger({ label, value, min, max, disabled, onCommit }: {
  label: string;
  value: number;
  min: number;
  max?: number;
  disabled?: boolean;
  onCommit: (next: number) => void;
}) {
  const { t } = useTranslation("settings");
  const [text, setText] = React.useState<string>();
  React.useEffect(() => { setText(undefined); }, [value]);
  const number = text === undefined ? value : parseInteger(text);
  const invalid = number === null || number < min || (max !== undefined && number > max);
  const range = max === undefined ? `≥ ${min}` : `${min}–${max}`;
  const help = React.useId();
  return (
    <div className="flex flex-col gap-1 text-sm">
      <label className="flex items-center justify-between gap-2">
        <span className="min-w-0">{label} <span className="text-xs text-muted-foreground">{range}</span></span>
        <Input className="h-8 w-24 shrink-0 text-right tabular-nums" value={text ?? String(value)}
          disabled={disabled} aria-invalid={invalid} aria-describedby={invalid ? help : undefined}
          inputMode="numeric" onChange={event => setText(event.target.value)}
          onKeyDown={event => { if (event.key === "Enter" && !event.nativeEvent.isComposing) event.currentTarget.blur(); }}
          onBlur={() => {
            if (invalid || text === undefined) return;
            if (number !== value) onCommit(number);
            setText(undefined);
          }} />
      </label>
      {invalid && <p id={help} role="alert" className="text-xs text-destructive">{t("common.integer_range", { range })}</p>}
    </div>
  );
}
