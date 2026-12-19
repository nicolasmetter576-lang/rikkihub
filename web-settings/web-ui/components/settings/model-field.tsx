import * as React from "react";
import type { ReactNode } from "react";
import { ModelPicker, type ModelPickerProps } from "~/components/input/model-list";
import { CliParameters } from "~/components/input/cli-catalog";
import { isCliModel } from "~/lib/cli-models";
import { useSettingsStore } from "~/stores";

export function ModelField({ children, ...props }: ModelPickerProps & { label: string; children?: ReactNode }) {
  const settings = useSettingsStore(s => s.settings);
  const choice = props.choice.modelId ? props.choice : props.inherited ?? props.choice;
  return <>
    <div className="min-w-0 space-y-1 text-sm">
      <div>{props.label}</div>
      <ModelPicker popoverAlign="start" className="h-9 w-full border" {...props} />
    </div>
    {children && isCliModel(settings, choice.modelId)
      ? <CliParameters choice={choice} onChange={props.onChange} />
      : children}
  </>;
}
