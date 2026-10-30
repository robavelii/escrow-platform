"use client";

import { useRouter, useSearchParams } from "next/navigation";
import { type FormEvent, Suspense, useState } from "react";
import { useMe } from "@/app/providers";
import { Field } from "@/components/Field";
import { problemMessage, useI18n } from "@/i18n/I18n";
import { api, idempotent, unwrap } from "@/lib/api";
import { telebirr } from "@/lib/money";

export default function JoinPage() {
  return (
    <Suspense>
      <Join />
    </Suspense>
  );
}

/** Joins a deal with the code the other person sent, from an invite link (`/join/?code=…`) or typed. */
function Join() {
  const { t } = useI18n();
  const { me } = useMe();
  const router = useRouter();
  const linked = useSearchParams().get("code") ?? "";
  const [number, setNumber] = useState<string>();
  const [errors, setErrors] = useState<Record<string, string>>({});
  const [failure, setFailure] = useState<string>();
  const [busy, setBusy] = useState(false);
  const signInNumber = me?.phoneNumber?.replace(/^\+251/, "0");
  const telebirrNumber = number ?? signInNumber ?? "";

  const submit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    const inviteCode = String(form.get("code") ?? "").trim();
    const destination = telebirr(telebirrNumber);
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
      <h1>{t.join}</h1>
      <form onSubmit={submit} noValidate>
        <section className="card form-card">
          <Field label={t.code} error={errors.code}>
            <input name="code" className="mono code-input" defaultValue={linked} autoCapitalize="characters" autoComplete="off" placeholder="XXXXX-XXXXX" required />
          </Field>
          <Field
            label={t.myTelebirr}
            hint={number === undefined && signInNumber ? t.offer.prefilled : t.myTelebirrHintBuyer}
            error={errors.telebirr}
          >
            <input name="telebirr" type="tel" inputMode="tel" autoComplete="tel" placeholder="09…" value={telebirrNumber} onChange={(e) => setNumber(e.target.value)} required />
          </Field>
        </section>
        {failure && <p className="error" role="alert">{failure}</p>}
        <button className="primary" type="submit" disabled={busy}>{busy ? "…" : t.joinButton}</button>
      </form>
    </main>
  );
}
