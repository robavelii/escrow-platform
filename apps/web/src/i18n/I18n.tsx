"use client";

import { createContext, type ReactNode, useContext, useEffect, useState } from "react";
import { ApiProblem } from "@/lib/api";
import { am, en, type Messages } from "./messages";

export type Language = "am" | "en";

const I18nContext = createContext<{ t: Messages; language: Language; toggle: () => void }>({
  t: en,
  language: "en",
  toggle: () => undefined,
});

/** English or Amharic, remembered on this phone; Amharic first when the phone prefers it. */
export function I18nProvider({ children }: { children: ReactNode }) {
  const [language, setLanguage] = useState<Language>("en");
  useEffect(() => {
    const saved = safely(() => localStorage.getItem("language"));
    const preferred = saved === "am" || saved === "en" ? saved : navigator.language.startsWith("am") ? "am" : "en";
    setLanguage(preferred);
  }, []);
  useEffect(() => {
    document.documentElement.lang = language;
  }, [language]);
  const toggle = () =>
    setLanguage((current) => {
      const next = current === "am" ? "en" : "am";
      safely(() => localStorage.setItem("language", next));
      return next;
    });
  return <I18nContext.Provider value={{ t: language === "am" ? am : en, language, toggle }}>{children}</I18nContext.Provider>;
}

export const useI18n = () => useContext(I18nContext);

/** What to tell the customer about a failed request: our wording for known problems, the server's otherwise. */
export function problemMessage(t: Messages, error: unknown): string {
  if (error instanceof ApiProblem) return t.problems[error.type] ?? error.message ?? t.somethingWrong;
  return t.somethingWrong;
}

function safely<T>(f: () => T): T | undefined {
  try {
    return f();
  } catch {
    return undefined;
  }
}
