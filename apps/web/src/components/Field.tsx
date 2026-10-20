import type { ReactNode } from "react";

export function Field(props: { label: string; hint?: string; error?: string; children: ReactNode }) {
  return (
    <label className="field">
      <span>{props.label}</span>
      {props.children}
      {props.hint && <small className="muted">{props.hint}</small>}
      {props.error && <small className="error">{props.error}</small>}
    </label>
  );
}
