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
import i18n from "~/i18n";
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
    <div className="rk-toggle-row flex min-h-10 items-center justify-between gap-3 px-2 py-1.5">
      <span className="text-sm">{label}</span>
      <Switch aria-label={label} checked={checked} onCheckedChange={onCheckedChange} disabled={disabled} />
    </div>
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
        <SelectTrigger className="w-full">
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
  label,
  items,
  selected,
  onChange,
}: {
  label: string;
  items: Array<{ id: string; label: string; disabled?: boolean }>;
  selected: string[];
  onChange: (next: string[]) => void;
}) {
  return (
    <div className="flex flex-col gap-2">
      <span className="text-sm font-medium">{label}</span>
      <div className="flex flex-col gap-1 rounded-md border p-2">
        {items.length === 0 ? (
          <span className="px-1 py-2 text-xs text-muted-foreground">—</span>
        ) : (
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
          })
        )}
      </div>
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
            "min-h-8 rounded px-3 py-1 text-sm transition-colors",
            value === option.value
              ? "bg-background text-foreground shadow-sm"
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
    <div className="flex min-h-12 flex-wrap items-center justify-between gap-x-3 gap-y-1 px-3 py-2">
      <div className="min-w-0 flex-[1_1_10rem] space-y-0.5">
        <div className="flex flex-wrap items-center gap-2">
          <p className="truncate text-sm font-medium">{title}</p>
          {badges}
        </div>
        {description ? (
          <p className="line-clamp-2 text-xs text-muted-foreground">{description}</p>
        ) : null}
      </div>
      {actions ? <div className="flex shrink-0 items-center gap-1">{actions}</div> : null}
    </div>
  );

  if (!href) {
    return content;
  }

  return (
    <Link to={href} className="block transition hover:bg-accent/30">
      {content}
    </Link>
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
  const formId = React.useId();

  React.useEffect(() => {
    if (open) {
      setName(initialName ?? "");
    }
  }, [open, initialName]);

  const submitButton = (
    <Button type="submit" form={formId} disabled={loading}>
      {loading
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
          onSubmit={(event) => {
            event.preventDefault();
            void onSubmit(name);
          }}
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
  // 定稿锁拦下的写、删、移（423 FILE_LOCKED）：说明换成界面语言，不显示服务端英文
  if (error && typeof error === "object" && "errorCode" in error && error.errorCode === "FILE_LOCKED") {
    toast.error(i18n.t("workspace:book.lock.file_locked"));
    return;
  }
  toast.error(extractErrorMessage(error, fallback));
}

export function SettingsPageHeader({
  title,
  description,
  actions,
}: {
  title: string;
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
