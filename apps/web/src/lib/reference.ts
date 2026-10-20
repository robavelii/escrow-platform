const WHOLE = /^[A-Za-z0-9]{6,40}$/;
const TELEBIRR = /(?<![A-Z0-9])[A-Z0-9]{10}(?![A-Z0-9])/g;

/**
 * The one Telebirr transaction reference in what the buyer pasted (the number, a receipt link or the whole SMS),
 * upper-cased, or null when there is none or more than one. Only this leaves the phone, never the pasted text. Same
 * rule as the backend's TransactionReference: ten letters and digits with at least one of each, so phone numbers and
 * amounts are never mistaken for it.
 */
export function extractReference(input: string): string | null {
  const trimmed = input.trim();
  if (WHOLE.test(trimmed)) return trimmed.toUpperCase();
  const candidates = new Set(
    [...trimmed.toUpperCase().matchAll(TELEBIRR)].map((m) => m[0]).filter((t) => /[A-Z]/.test(t) && /[0-9]/.test(t)),
  );
  return candidates.size === 1 ? [...candidates][0]! : null;
}
