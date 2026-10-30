/** Up to two initials from a chosen name ("Hana M." → "HM"), or undefined when there is no name. */
export function initials(name?: string): string | undefined {
  const letters = name
    ?.trim()
    .split(/\s+/)
    .map((word) => [...word].find((c) => /\p{L}/u.test(c)))
    .filter((c): c is string => !!c);
  if (!letters?.length) return undefined;
  return (letters.length > 1 ? letters[0]! + letters[letters.length - 1]! : letters[0]!).toUpperCase();
}

/** An Ethiopian number as people write it: `+251911000999` → `0911 000 999`. Anything else is returned as it is. */
export function localPhone(e164?: string): string | undefined {
  if (!e164) return undefined;
  const match = /^\+251([79]\d{2})(\d{3})(\d{3})$/.exec(e164);
  return match ? `0${match[1]} ${match[2]} ${match[3]}` : e164;
}
