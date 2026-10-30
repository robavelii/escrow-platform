import type { Language } from "@/i18n/I18n";

/** A moment as people read it on a deal: "Sat 1 Nov, 18:00", in their language and on the Gregorian calendar. */
export function when(iso: string, language: Language): string {
  return new Date(iso).toLocaleString(language === "am" ? "am-ET-u-ca-gregory" : "en-GB", {
    weekday: "short",
    day: "numeric",
    month: "short",
    hour: "2-digit",
    minute: "2-digit",
  });
}

/** What is left until [iso]: whole days and hours, or hours and minutes; null once it has passed. */
export function left(iso: string, now: number = Date.now()): { days: number; hours: number; minutes: number } | null {
  const ms = new Date(iso).getTime() - now;
  if (ms <= 0) return null;
  const minutes = Math.floor(ms / 60_000);
  return { days: Math.floor(minutes / 1440), hours: Math.floor((minutes % 1440) / 60), minutes: minutes % 60 };
}
