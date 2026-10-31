"use client";

import { useSearchParams } from "next/navigation";
import { type FormEvent, Suspense, useEffect, useState } from "react";
import { useMe } from "@/app/providers";
import { Field } from "@/components/Field";
import { problemMessage, useI18n } from "@/i18n/I18n";
import { api, idempotent, type Schemas, unwrap } from "@/lib/api";
import { birr, centimes, telebirr } from "@/lib/money";
import { Invite } from "./invite";

/** The platform fee, as escrow.fee-bps sets it on the backend (1%); the preview rounds it the same way, down. */
const FEE_BPS = 100n;
const INSPECTION = [24, 48, 72, 168];

/** A date `days` from today, as a date input holds it. */
const inDays = (days: number) => new Date(Date.now() + days * 86_400_000).toISOString().slice(0, 10);

export default function NewOfferPage() {
  return (
    <Suspense>
      <NewOffer />
    </Suspense>
  );
}

/** One side proposes the terms; the other joins with the invite code (roadmap 4.3, docs/REDESIGN.md C4). */
function NewOffer() {
  const { t } = useI18n();
  const { me } = useMe();
  const from = useSearchParams().get("from");
  const [role, setRole] = useState<"BUYER" | "SELLER">("SELLER");
  const [feePayer, setFeePayer] = useState<"BUYER" | "SELLER">("SELLER");
  const [description, setDescription] = useState("");
  const [amount, setAmount] = useState("");
  const [deadline, setDeadline] = useState(inDays(3));
  const [picking, setPicking] = useState(false);
  const [inspection, setInspection] = useState(48);
  const [number, setNumber] = useState<string>();
  const [errors, setErrors] = useState<Record<string, string>>({});
  const [failure, setFailure] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [created, setCreated] = useState<Schemas["CreatedOffer"]>();

  // A new invite for an offer made earlier starts from its terms (only a hash of the old code is kept, so it cannot be shown again).
  useEffect(() => {
    if (!from) return;
    unwrap(api.GET("/v1/offers")).then((list) => {
      const offer = list.items.find((o) => o.id === from);
      if (!offer) return;
      setRole(offer.role);
      setFeePayer(offer.feePayer);
      setDescription(offer.description);
      setAmount(birr(offer.amount).replace(/,/g, ""));
      setInspection(offer.inspectionHours);
      const day = offer.deliveryDeadline.slice(0, 10);
      if (day > inDays(0)) setDeadline(day);
    }, () => undefined);
  }, [from]);
  const signInNumber = me?.phoneNumber?.replace(/^\+251/, "0");
  const telebirrNumber = number ?? signInNumber ?? "";

  const price = centimes(amount);
  const fee = price ? (BigInt(price) * FEE_BPS) / 10_000n : 0n;
  const buyerPays = price ? BigInt(price) + (feePayer === "BUYER" ? fee : 0n) : 0n;
  const sellerReceives = price ? BigInt(price) - (feePayer === "SELLER" ? fee : 0n) : 0n;
  const etb = (minor: bigint) => birr({ minor: minor.toString(), currency: "ETB" });

  const submit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const destination = telebirr(telebirrNumber);
    const deliveryDeadline = deadline ? new Date(`${deadline}T18:00:00+03:00`) : undefined;
    const found: Record<string, string> = {};
    if (!price) found.amount = t.invalid.amount;
    if (!destination) found.telebirr = t.invalid.telebirr;
    if (!description.trim()) found.description = t.invalid.required;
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
              amount: { minor: price!, currency: "ETB" },
              feePayer,
              description: description.trim(),
              deliveryDeadline: deliveryDeadline!.toISOString(),
              inspectionHours: inspection,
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

  if (created) return <Invite created={created} />;

  const o = t.offer;
  const other = role === "SELLER" ? o.theBuyer : o.theSeller;
  const chips = [
    { label: o.tomorrow, day: inDays(1) },
    { label: o.inDays(3), day: inDays(3) },
    { label: o.inAWeek, day: inDays(7) },
  ];
  return (
    <main className="page">
      <h1>{t.nav.newOffer}</h1>
      <form onSubmit={submit} noValidate>
        <div className="seg wide" role="group" aria-label={t.iAm}>
          <button type="button" aria-pressed={role === "SELLER"} onClick={() => setRole("SELLER")}>{o.selling}</button>
          <button type="button" aria-pressed={role === "BUYER"} onClick={() => setRole("BUYER")}>{o.buying}</button>
        </div>

        <section className="card form-card">
          <Field label={role === "SELLER" ? o.whatSelling : o.whatBuying} error={errors.description}>
            <input name="description" maxLength={2000} value={description} onChange={(e) => setDescription(e.target.value)} required />
          </Field>
          <Field label={`${o.price} (ETB)`} error={errors.amount}>
            <input name="amount" inputMode="decimal" className="price" value={amount} onChange={(e) => setAmount(e.target.value)} required />
          </Field>
          <fieldset>
            <legend>{o.whoPaysFee(etb(fee))}</legend>
            <div className="seg wide" role="group">
              <button type="button" aria-pressed={feePayer === role} onClick={() => setFeePayer(role)}>{o.me}</button>
              <button type="button" aria-pressed={feePayer !== role} onClick={() => setFeePayer(role === "SELLER" ? "BUYER" : "SELLER")}>{other}</button>
            </div>
          </fieldset>
          {price && (
            <dl className="terms preview" data-testid="preview">
              <dt>{o.buyerPays}</dt><dd>{etb(buyerPays)} ETB</dd>
              <dt>{o.sellerReceives}</dt><dd className="good">{etb(sellerReceives)} ETB</dd>
            </dl>
          )}
        </section>

        <section className="card form-card">
          <fieldset>
            <legend>{o.deliveredBy}</legend>
            <div className="chips">
              {chips.map((c) => (
                <button key={c.day} type="button" aria-pressed={!picking && deadline === c.day} onClick={() => { setPicking(false); setDeadline(c.day); }}>
                  {c.label}
                </button>
              ))}
              <button type="button" aria-pressed={picking} onClick={() => setPicking(true)}>{o.pickDate}</button>
            </div>
            {picking && (
              <input type="date" name="deadline" aria-label={o.pickDate} min={inDays(1)} value={deadline} onChange={(e) => setDeadline(e.target.value)} />
            )}
            {errors.deadline && <small className="error">{errors.deadline}</small>}
          </fieldset>
          <fieldset>
            <legend>{o.inspectTime}</legend>
            <div className="chips even">
              {INSPECTION.map((hours) => (
                <button key={hours} type="button" aria-pressed={inspection === hours} onClick={() => setInspection(hours)}>
                  {o.days(hours / 24)}
                </button>
              ))}
            </div>
            <small className="muted">{o.inspectHint}</small>
          </fieldset>
        </section>

        <section className="card form-card">
          <Field
            label={role === "SELLER" ? o.payMe : o.refundMe}
            hint={number === undefined && signInNumber ? o.prefilled : role === "SELLER" ? t.myTelebirrHintSeller : t.myTelebirrHintBuyer}
            error={errors.telebirr}
          >
            <input name="telebirr" type="tel" inputMode="tel" autoComplete="tel" placeholder="09…" value={telebirrNumber} onChange={(e) => setNumber(e.target.value)} required />
          </Field>
        </section>

        {failure && <p className="error" role="alert">{failure}</p>}
        <button className="primary" type="submit" disabled={busy}>{busy ? "…" : o.submit}</button>
      </form>
    </main>
  );
}
