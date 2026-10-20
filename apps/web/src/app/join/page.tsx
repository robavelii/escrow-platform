"use client";

import { useRouter } from "next/navigation";
import { type FormEvent, useState } from "react";
import { Field } from "@/components/Field";
import { problemMessage, useI18n } from "@/i18n/I18n";
import { api, idempotent, unwrap } from "@/lib/api";
import { telebirr } from "@/lib/money";

export default function Join() {
  const { t } = useI18n();
  const router = useRouter();
  const [errors, setErrors] = useState<Record<string, string>>({});
  const [failure, setFailure] = useState<string>();
  const [busy, setBusy] = useState(false);

  const submit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    const inviteCode = String(form.get("code") ?? "").trim();
    const destination = telebirr(String(form.get("telebirr") ?? ""));
    const found: Record<string, string> = {};
    if (!inviteCode) found.code = t.invalid.required;
    if (!destination) found.telebirr = t.invalid.telebirr;
    setErrors(found);
    if (Object.keys(found).length) return;
    setBusy(true);
    setFailure(undefined);
    try {
      const escrow = await unwrap(
        api.POST("/v1/offers/claim", { params: { header: idempotent() }, body: { inviteCode, destination: destination! } }),
      );
      router.push(`/escrow/?id=${escrow.id}`);
    } catch (e) {
      setFailure(problemMessage(t, e));
      setBusy(false);
    }
  };

  return (
    <main className="page">
      <a href="/">{t.back}</a>
      <h1>{t.join}</h1>
      <form onSubmit={submit} noValidate>
        <Field label={t.code} error={errors.code}>
          <input name="code" autoCapitalize="characters" autoComplete="off" placeholder="XXXXX-XXXXX" required />
        </Field>
        <Field label={t.myTelebirr} error={errors.telebirr}>
          <input name="telebirr" type="tel" inputMode="tel" autoComplete="tel" placeholder="09…" required />
        </Field>
        {failure && <p className="error" role="alert">{failure}</p>}
        <button className="primary" type="submit" disabled={busy}>{busy ? "…" : t.joinButton}</button>
      </form>
    </main>
  );
}
