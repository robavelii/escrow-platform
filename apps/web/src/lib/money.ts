import type { components } from "./core";

export type Money = components["schemas"]["Money"];

/** Centimes as "1,234.50". */
export function birr(money: Money | undefined): string {
  if (!money) return "";
  const minor = BigInt(money.minor);
  const negative = minor < 0n;
  const abs = negative ? -minor : minor;
  return `${negative ? "-" : ""}${(abs / 100n).toLocaleString("en-US")}.${(abs % 100n).toString().padStart(2, "0")}`;
}

/** "1,234.5" or "1234.50" typed by a person, as centimes; null when it is not a positive amount with at most 2 decimals. */
export function centimes(input: string): string | null {
  const cleaned = input.replace(/[,\s]/g, "");
  const match = /^(\d{1,12})(?:\.(\d{1,2}))?$/.exec(cleaned);
  if (!match) return null;
  const value = BigInt(match[1]!) * 100n + BigInt((match[2] ?? "").padEnd(2, "0"));
  return value > 0n ? value.toString() : null;
}

/** A Telebirr number as the API takes it, `telebirr:09…`, from "09…", "+2519…" or "2519…"; null otherwise. */
export function telebirr(input: string): string | null {
  const digits = input.replace(/[\s-]/g, "").replace(/^\+/, "");
  if (/^09\d{8}$/.test(digits)) return `telebirr:${digits}`;
  if (/^2519\d{8}$/.test(digits)) return `telebirr:0${digits.slice(3)}`;
  return null;
}
