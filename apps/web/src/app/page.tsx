"use client";

import { useMe } from "@/app/providers";
import { FINAL, stage } from "@/app/escrow/progress";
import { ActionButton, Failed, useLoad } from "@/components/ui";
import { useI18n } from "@/i18n/I18n";
import { api, type Escrow, idempotent, type Schemas, unwrap } from "@/lib/api";
import { todo } from "@/lib/deals";
import { birr } from "@/lib/money";
import { localPhone } from "@/lib/people";
import { when } from "@/lib/when";

/** The deals, grouped by whose turn it is (docs/REDESIGN.md, C4). */
export default function Home() {
  const { t } = useI18n();
  const { me } = useMe();
  const escrows = useLoad(() => unwrap(api.GET("/v1/escrows")), []);
  const offers = useLoad(() => unwrap(api.GET("/v1/offers")), []);
  const open = offers.data?.items.filter((o) => o.status === "OPEN") ?? [];
  const all = escrows.data?.items ?? [];
  const mine = all.filter((e) => todo(e));
  const waiting = all.filter((e) => !todo(e) && !FINAL.includes(e.state));
  const finished = all.filter((e) => FINAL.includes(e.state));
  return (
    <main className="page">
      {me?.phoneNumber && (
        <p className="muted">
          {t.signedInAs} {me.displayName ? `${me.displayName} · ` : ""}
          {localPhone(me.phoneNumber)}
        </p>
      )}
      <h1>{t.home.title}</h1>

      {escrows.error ? (
        <Failed error={escrows.error} retry={escrows.reload} />
      ) : escrows.loading && !escrows.data ? (
        <p className="muted">{t.loading}</p>
      ) : all.length === 0 && open.length === 0 ? (
        <section className="card empty">
          <p>{t.home.empty}</p>
          <div className="row">
            <a className="button primary" href="/offers/new/">{t.nav.newOffer}</a>
            <a className="button" href="/join/">{t.nav.join}</a>
          </div>
        </section>
      ) : (
        <>
          <Group title={t.home.yourTurn} items={mine} />
          <Group title={t.home.waiting} items={waiting} />
          {open.length > 0 && (
            <>
              <h2 className="section-title">{t.home.openOffers} · {open.length}</h2>
              <ul className="list">
                {open.map((o) => <OpenOffer key={o.id} offer={o} onWithdrawn={offers.reload} />)}
              </ul>
            </>
          )}
          {finished.length > 0 && (
            <details className="finished">
              <summary className="button">{t.home.finished} · {finished.length}</summary>
              <ul className="list">
                {finished.map((e) => <DealCard key={e.id} escrow={e} />)}
              </ul>
            </details>
          )}
        </>
      )}
    </main>
  );
}

function Group({ title, items }: { title: string; items: Escrow[] }) {
  if (items.length === 0) return null;
  return (
    <>
      <h2 className="section-title">{title} · {items.length}</h2>
      <ul className="list">
        {items.map((e) => <DealCard key={e.id} escrow={e} />)}
      </ul>
    </>
  );
}

function DealCard({ escrow: e }: { escrow: Escrow }) {
  const { t, language } = useI18n();
  const action = todo(e);
  const done = stage(e.state)?.done;
  const deadline =
    e.state === "AWAITING_DEPOSIT" && e.paymentDeadline
      ? t.home.by(when(e.paymentDeadline, language))
      : e.state === "DELIVERED" && e.inspectionEndsAt
        ? e.role === "SELLER"
          ? t.home.autoRelease(when(e.inspectionEndsAt, language))
          : t.home.by(when(e.inspectionEndsAt, language))
        : e.state === "FUNDED"
          ? t.home.by(when(e.deliveryDeadline, language))
          : undefined;
  return (
    <li>
      <a href={`/escrow/?id=${e.id}`} className="card link-card deal">
        <span className="deal-head">
          <strong>{e.description}</strong>
          <strong className="nowrap">{birr(e.amount)} ETB</strong>
        </span>
        <small className="muted">
          {e.role === "BUYER" ? t.buyer : t.seller} · <span className="mono">{e.reference}</span>
        </small>
        {done !== undefined && (
          <span className="bar" aria-hidden="true">
            {[0, 1, 2, 3].map((i) => <i key={i} className={i < done ? "done" : i === done ? "current" : ""} />)}
          </span>
        )}
        <span className="deal-foot">
          {action ? <span className="chip turn">{t.home.todo[action]}</span> : <span className={`state state-${e.state}`}>{t.state[e.state]}</span>}
          {deadline && <small className="muted">{deadline}</small>}
        </span>
      </a>
    </li>
  );
}

function OpenOffer({ offer: o, onWithdrawn }: { offer: Schemas["Offer"]; onWithdrawn: () => void }) {
  const { t, language } = useI18n();
  return (
    <li className="card offer">
      <span className="deal-head">
        <strong>{o.description}</strong>
        <strong className="nowrap">{birr(o.amount)} ETB</strong>
      </span>
      <small className="muted">{t.home.worksUntil(when(o.expiresAt, language))}</small>
      <div className="row">
        <a className="button" href={`/offers/new/?from=${o.id}`}>{t.home.newInvite}</a>
        <ActionButton
          kind="danger"
          onClick={async () => {
            await unwrap(api.POST("/v1/offers/{offerId}/withdraw", { params: { header: idempotent(), path: { offerId: o.id } } }));
            onWithdrawn();
          }}
        >
          {t.home.withdraw}
        </ActionButton>
      </div>
    </li>
  );
}
