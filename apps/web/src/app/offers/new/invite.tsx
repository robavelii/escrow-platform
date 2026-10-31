"use client";

import { useState } from "react";
import { useI18n } from "@/i18n/I18n";
import type { Schemas } from "@/lib/api";
import { birr } from "@/lib/money";
import { when } from "@/lib/when";

/** The offer is made: the code, one way to send it, and what happens next (docs/REDESIGN.md, C4). */
export function Invite({ created }: { created: Schemas["CreatedOffer"] }) {
  const { t, language } = useI18n();
  const [copied, setCopied] = useState<"message" | "link" | "code">();
  const { offer, inviteCode } = created;
  const link = `${window.location.origin}/join/?code=${encodeURIComponent(inviteCode)}`;
  const message = t.invite.message(offer.description, birr(offer.amount), inviteCode, link);
  const copy = (what: "message" | "link" | "code", text: string) => navigator.clipboard?.writeText(text).then(() => setCopied(what), () => undefined);
  const next = offer.role === "SELLER" ? t.invite.nextAsSeller : t.invite.nextAsBuyer;
  return (
    <main className="page invite">
      <span className="check" aria-hidden="true">✓</span>
      <h1>{t.invite.title}</h1>
      <p className="muted">
        {offer.description} · {birr(offer.amount)} ETB · {t.deadline} {when(offer.deliveryDeadline, language)}
      </p>

      <section className="card center">
        <span className="section-title">{t.inviteCode}</span>
        <p className="code" data-testid="invite-code">{inviteCode}</p>
        <small className="muted">{t.invite.worksUntil(when(offer.expiresAt, language))}</small>
      </section>

      <div className="stack">
        {"share" in navigator ? (
          <button className="primary" onClick={() => navigator.share({ text: message }).catch(() => undefined)}>{t.invite.send}</button>
        ) : (
          <button className="primary" onClick={() => copy("message", message)}>{copied === "message" ? t.copied : t.invite.copyMessage}</button>
        )}
        <div className="row even">
          <button onClick={() => copy("link", link)}>{copied === "link" ? t.copied : t.invite.copyLink}</button>
          <button onClick={() => copy("code", inviteCode)}>{copied === "code" ? t.copied : t.invite.copyCode}</button>
        </div>
        <small className="muted center">{t.invite.linkHint}</small>
      </div>

      <section className="card">
        <h2>{t.invite.nextTitle}</h2>
        <ol className="steps">
          {next.map((line, i) => (
            <li key={i}><b>{i + 1}</b><span>{line}</span></li>
          ))}
        </ol>
      </section>
      <a className="button" href="/">{t.invite.back}</a>
    </main>
  );
}
