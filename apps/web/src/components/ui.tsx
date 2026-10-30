"use client";

import { type DependencyList, type ReactNode, useCallback, useEffect, useState } from "react";
import { problemMessage, useI18n } from "@/i18n/I18n";

/** Loads [load] when [deps] change; `reload` runs it again. */
export function useLoad<T>(load: () => Promise<T>, deps: DependencyList) {
  const [state, setState] = useState<{ data?: T; error?: unknown; loading: boolean }>({ loading: true });
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const run = useCallback(load, deps);
  const reload = useCallback(() => {
    setState((s) => ({ ...s, loading: true }));
    run().then(
      (data) => setState({ data, loading: false }),
      // A failed refresh keeps what was shown; only a first load with nothing to show is an error page.
      (error: unknown) => setState((s) => ({ data: s.data, error, loading: false })),
    );
  }, [run]);
  useEffect(reload, [reload]);
  return { ...state, reload };
}

/** A button that runs one action at a time and shows why it failed. */
export function ActionButton(props: { onClick: () => Promise<unknown>; children: ReactNode; kind?: "primary" | "danger" | "plain"; disabled?: boolean }) {
  const { t } = useI18n();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string>();
  return (
    <>
      <button
        className={props.kind ?? "plain"}
        disabled={busy || props.disabled}
        onClick={async () => {
          setBusy(true);
          setError(undefined);
          try {
            await props.onClick();
          } catch (e) {
            setError(problemMessage(t, e));
          } finally {
            setBusy(false);
          }
        }}
      >
        {busy ? "…" : props.children}
      </button>
      {error && <p className="error" role="alert">{error}</p>}
    </>
  );
}

/** [text] in a button that copies it; says so once copied. */
export function CopyText({ text, label }: { text: string; label: string }) {
  const { t } = useI18n();
  const [copied, setCopied] = useState(false);
  return (
    <button
      className="copy"
      aria-label={`${label}: ${text}. ${t.copy}`}
      onClick={() => navigator.clipboard?.writeText(text).then(() => setCopied(true), () => undefined)}
    >
      <span className="mono">{text}</span>
      <span className="muted">{copied ? t.copied : t.copy}</span>
    </button>
  );
}

export function Failed({ error, retry }: { error: unknown; retry: () => void }) {
  const { t } = useI18n();
  return (
    <div className="card">
      <p className="error" role="alert">{problemMessage(t, error)}</p>
      <button className="plain" onClick={retry}>{t.retry}</button>
    </div>
  );
}
