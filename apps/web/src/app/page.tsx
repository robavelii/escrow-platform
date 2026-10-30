"use client";

import { useMe } from "@/app/providers";
import { Failed, useLoad } from "@/components/ui";
import { useI18n } from "@/i18n/I18n";
import { api, unwrap } from "@/lib/api";
import { birr } from "@/lib/money";
import { localPhone } from "@/lib/people";

export default function Home() {
  const { t } = useI18n();
  const { me } = useMe();
  const escrows = useLoad(() => unwrap(api.GET("/v1/escrows")), []);
  const offers = useLoad(() => unwrap(api.GET("/v1/offers")), []);
  const open = offers.data?.items.filter((o) => o.status === "OPEN") ?? [];
  return (
    <main className="page">
      {me?.phoneNumber && <p className="muted">{t.signedInAs} {me.displayName ? `${me.displayName} · ` : ""}{localPhone(me.phoneNumber)}</p>}
      <div className="row">
        <a className="button primary" href="/offers/new/">{t.newOffer}</a>
        <a className="button plain" href="/join/">{t.join}</a>
      </div>

      <h2>{t.myEscrows}</h2>
      {escrows.error ? (
        <Failed error={escrows.error} retry={escrows.reload} />
      ) : escrows.loading && !escrows.data ? (
        <p className="muted">{t.loading}</p>
      ) : escrows.data?.items.length ? (
        <ul className="list">
          {escrows.data.items.map((e) => (
            <li key={e.id}>
              <a href={`/escrow/?id=${e.id}`} className="card link-card">
                <strong>{e.description}</strong>
                <small className="muted mono">{e.reference}</small>
                <span>{birr(e.amount)} ETB · {e.role === "BUYER" ? t.buyer : t.seller}</span>
                <span className={`state state-${e.state}`}>{t.state[e.state]}</span>
              </a>
            </li>
          ))}
        </ul>
      ) : (
        <p className="muted">{t.nothingYet}</p>
      )}

      {open.length > 0 && (
        <>
          <h2>{t.myOffers}</h2>
          <ul className="list">
            {open.map((o) => (
              <li key={o.id} className="card">
                <strong>{o.description}</strong>
                <span>{birr(o.amount)} ETB · {t.offerStatus[o.status]}</span>
              </li>
            ))}
          </ul>
        </>
      )}
    </main>
  );
}
