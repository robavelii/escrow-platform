"use client";

import { type FormEvent, useState } from "react";
import { problemMessage, useI18n } from "@/i18n/I18n";
import { api, idempotent, type Schemas, unwrap } from "@/lib/api";
import { birr, centimes, telebirr } from "@/lib/money";
import { Field } from "@/components/Field";

/** One side proposes the terms; the other joins with the invite code (roadmap 4.3). */
export default function NewOffer() {
  const { t } = useI18n();
  const [role, setRole] = useState<"BUYER" | "SELLER">("SELLER");
  const [feePayer, setFeePayer] = useState<"BUYER" | "SELLER">("SELLER");
  const [errors, setErrors] = useState<Record<string, string>>({});
  const [failure, setFailure] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [created, setCreated] = useState<Schemas["CreatedOffer"]>();
  const [copied, setCopied] = useState(false);

  const submit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    const amount = centimes(String(form.get("amount") ?? ""));
    const destination = telebirr(String(form.get("telebirr") ?? ""));
    const description = String(form.get("description") ?? "").trim();
    const deadline = String(form.get("deadline") ?? "");
    const deliveryDeadline = deadline ? new Date(`${deadline}T18:00:00+03:00`) : undefined;
    const found: Record<string, string> = {};
    if (!amount) found.amount = t.invalid.amount;
    if (!destination) found.telebirr = t.invalid.telebirr;
    if (!description) found.description = t.invalid.required;
    if (!deliveryDeadline || deliveryDeadline.getTime() <= Date.now()) found.deadline = t.invalid.deadline;
    setErrors(found);
    if (Object.keys(found).length) return;
    setBusy(true);
    setFailure(undefined);
    try {
      setCreated(
        await unwrap(
          api.POST("/v1/offers", {
            params: { header: idempotent() },
            body: {
              role,
              amount: { minor: amount!, currency: "ETB" },
              feePayer,
              description,
              deliveryDeadline: deliveryDeadline!.toISOString(),
              inspectionHours: Number(form.get("inspection") ?? 48),
              destination: destination!,
            },
          }),
        ),
      );
    } catch (e) {
      setFailure(problemMessage(t, e));
    } finally {
      setBusy(false);
    }
  };

  if (created) {
    const share = `${created.offer.description} · ${birr(created.offer.amount)} ETB · ${t.inviteCode}: ${created.inviteCode} · ${window.location.origin}/join/`;
    return (
      <main className="page">
        <h1>{t.inviteCode}</h1>
        <p className="code" data-testid="invite-code">{created.inviteCode}</p>
        <p>{t.shareCode}</p>
        <div className="row">
          {"share" in navigator && (
            <button className="primary" onClick={() => navigator.share({ text: share }).catch(() => undefined)}>{t.share}</button>
          )}
          <button
            className="plain"
            onClick={() => navigator.clipboard?.writeText(created.inviteCode).then(() => setCopied(true), () => undefined)}
          >
            {copied ? t.copied : t.copy}
          </button>
        </div>
        <a href="/">{t.back}</a>
      </main>
    );
  }

  const today = new Date(Date.now() + 86_400_000).toISOString().slice(0, 10);
  return (
    <main className="page">
      <a href="/">{t.back}</a>
      <h1>{t.newOffer}</h1>
      <form onSubmit={submit} noValidate>
        <fieldset>
          <legend>{t.iAm}</legend>
          <label className="choice"><input type="radio" checked={role === "SELLER"} onChange={() => setRole("SELLER")} /> {t.seller}</label>
          <label className="choice"><input type="radio" checked={role === "BUYER"} onChange={() => setRole("BUYER")} /> {t.buyer}</label>
        </fieldset>
        <Field label={t.description} error={errors.description}>
          <input name="description" maxLength={2000} required />
        </Field>
        <Field label={t.amount} error={errors.amount}>
          <input name="amount" inputMode="decimal" required />
        </Field>
        <fieldset>
          <legend>{t.feePayer}</legend>
          <label className="choice"><input type="radio" checked={feePayer === "SELLER"} onChange={() => setFeePayer("SELLER")} /> {t.seller}</label>
          <label className="choice"><input type="radio" checked={feePayer === "BUYER"} onChange={() => setFeePayer("BUYER")} /> {t.buyer}</label>
        </fieldset>
        <Field label={t.deadline} error={errors.deadline}>
          <input name="deadline" type="date" min={today} required />
        </Field>
        <Field label={t.inspection}>
          <select name="inspection" defaultValue="48">
            {[24, 48, 72, 168].map((h) => <option key={h} value={h}>{h}</option>)}
          </select>
        </Field>
        <Field label={t.myTelebirr} hint={role === "SELLER" ? t.myTelebirrHintSeller : t.myTelebirrHintBuyer} error={errors.telebirr}>
          <input name="telebirr" type="tel" inputMode="tel" autoComplete="tel" placeholder="09…" required />
        </Field>
        {failure && <p className="error" role="alert">{failure}</p>}
        <button className="primary" type="submit" disabled={busy}>{busy ? "…" : t.create}</button>
      </form>
    </main>
  );
}
