"use client";

import { useSearchParams } from "next/navigation";
import { Suspense, useCallback, useEffect, useState } from "react";
import { ActionButton, CopyText, Failed, useLoad } from "@/components/ui";
import { useI18n } from "@/i18n/I18n";
import { api, type Escrow, idempotent, unwrap } from "@/lib/api";
import { birr } from "@/lib/money";
import { when } from "@/lib/when";
import { Funding } from "./funding";
import { FINAL, NextStep, Progress } from "./progress";

export default function EscrowPage() {
  return (
    <Suspense>
      <EscrowView />
    </Suspense>
  );
}

function EscrowView() {
  const { t, language } = useI18n();
  const id = useSearchParams().get("id") ?? "";
  const path = { params: { path: { escrowId: id } } };
  const [refreshed, setRefreshed] = useState(0);
  const escrow = useLoad(() => unwrap(api.GET("/v1/escrows/{escrowId}", path)), [id, refreshed]);
  const history = useLoad(() => unwrap(api.GET("/v1/escrows/{escrowId}/history", path)), [id, refreshed]);
  const refresh = useCallback(() => setRefreshed((n) => n + 1), []);
  const state = escrow.data?.state;
  // While someone or something else has to act, the page follows along by itself (docs/REDESIGN.md, C2).
  useEffect(() => {
    if (!state || FINAL.includes(state)) return;
    const timer = setInterval(() => document.visibilityState === "visible" && refresh(), 15_000);
    return () => clearInterval(timer);
  }, [state, refresh]);
  const step = (action: "accept" | "cancel" | "delivered" | "confirm") => async () => {
    await unwrap(
      api.POST(`/v1/escrows/{escrowId}/${action}`, { params: { header: idempotent(), path: { escrowId: id } } }),
    );
    refresh();
  };

  if (escrow.error && !escrow.data) return <main className="page"><Failed error={escrow.error} retry={refresh} /></main>;
  const e = escrow.data;
  if (!e) return <main className="page"><p className="muted">{t.loading}</p></main>;
  const can = (action: Escrow["actions"][number]) => e.actions.includes(action);
  const other = [e.counterparty?.name, e.counterparty?.phone].filter(Boolean).join(" · ") || t.deal.theOtherPerson;
  return (
    <main className="page">
      <a href="/" className="back">← {t.back}</a>
      <h1>{e.description}</h1>
      <p className="muted who">{e.role === "BUYER" ? t.deal.youBuyFrom : t.deal.youSellTo} {other}</p>
      <p className="reference">
        <CopyText text={e.reference} label={t.reference} />
      </p>
      <p className="sr-only" data-testid="state">{t.state[e.state]}</p>

      <Progress state={e.state} />
      <NextStep escrow={e} />

      <div className="stack">
        {can("ACCEPT") && <ActionButton kind="primary" onClick={step("accept")}>{t.actions.ACCEPT}</ActionButton>}
        {can("MARK_DELIVERED") && <ActionButton kind="primary" onClick={step("delivered")}>{t.actions.MARK_DELIVERED}</ActionButton>}
        {can("CONFIRM_RECEIPT") && <ConfirmRelease onConfirm={step("confirm")} />}
      </div>

      {(can("FUND") || e.state === "DEPOSIT_REVIEW") && <Funding escrowId={id} canPay={can("FUND")} refreshed={refreshed} onPaid={refresh} />}

      <details className="card terms-card" open={e.state === "DRAFT"}>
        <summary>{t.deal.terms}</summary>
        <dl className="terms">
          <dt>{t.youAre}</dt><dd>{e.role === "BUYER" ? t.buyer : t.seller}</dd>
          <dt>{t.price}</dt><dd>{birr(e.amount)} ETB</dd>
          <dt>{t.fee}</dt><dd>{birr(e.fee)} ETB · {e.feePayer === "BUYER" ? t.buyer : t.seller}</dd>
          <dt>{t.deposit}</dt><dd>{birr(e.deposit)} ETB</dd>
          <dt>{t.sellerGets}</dt><dd>{birr(e.sellerReceives)} ETB</dd>
          <dt>{t.deadline}</dt><dd>{when(e.deliveryDeadline, language)}</dd>
          <dt>{t.inspection}</dt><dd>{e.inspectionHours}</dd>
          {e.state === "DRAFT" && (
            <>
              <dt>{t.you}</dt><dd>{e.acceptedByYou ? t.accepted : t.waiting}</dd>
              <dt>{t.them}</dt><dd>{e.acceptedByCounterparty ? t.accepted : t.waiting}</dd>
            </>
          )}
        </dl>
      </details>

      {history.data && history.data.items.length > 0 && (
        <section className="card">
          <h2>{t.history}</h2>
          <ol className="timeline">
            {[...history.data.items].reverse().map((h, i) => (
              <li key={i}>
                <strong>{t.state[h.state as Escrow["state"]] ?? h.state}</strong>
                <small className="muted">
                  {h.by === "YOU" ? t.you : h.by === "COUNTERPARTY" ? t.them : t.platform} · {when(h.at, language)}
                </small>
              </li>
            ))}
          </ol>
        </section>
      )}

      <div className="stack">
        {can("OPEN_DISPUTE") && <OpenDispute escrowId={id} onDone={refresh} />}
        {can("CANCEL") && <ActionButton kind="danger" onClick={step("cancel")}>{t.actions.CANCEL}</ActionButton>}
      </div>
      <p className="muted small center">{t.deal.help(e.reference)}</p>
    </main>
  );
}

function ConfirmRelease({ onConfirm }: { onConfirm: () => Promise<unknown> }) {
  const { t } = useI18n();
  const [asking, setAsking] = useState(false);
  if (!asking) return <button className="primary" onClick={() => setAsking(true)}>{t.actions.CONFIRM_RECEIPT}</button>;
  return (
    <div className="card">
      <strong>{t.confirmTitle}</strong>
      <p>{t.confirmRelease}</p>
      <div className="row">
        <ActionButton kind="primary" onClick={onConfirm}>{t.actions.CONFIRM_RECEIPT}</ActionButton>
        <button className="plain" onClick={() => setAsking(false)}>{t.cancel}</button>
      </div>
    </div>
  );
}

function OpenDispute({ escrowId, onDone }: { escrowId: string; onDone: () => void }) {
  const { t } = useI18n();
  const [open, setOpen] = useState(false);
  const [reason, setReason] = useState("");
  if (!open) return <button className="plain" onClick={() => setOpen(true)}>{t.actions.OPEN_DISPUTE}</button>;
  return (
    <div className="card">
      <label className="field">
        <span>{t.disputeReason}</span>
        <textarea rows={3} maxLength={2000} value={reason} onChange={(e) => setReason(e.target.value)} />
      </label>
      <div className="row">
        <ActionButton
          kind="danger"
          disabled={!reason.trim()}
          onClick={async () => {
            await unwrap(
              api.POST("/v1/escrows/{escrowId}/disputes", {
                params: { header: idempotent(), path: { escrowId } },
                body: { reason: reason.trim() },
              }),
            );
            onDone();
          }}
        >
          {t.send}
        </ActionButton>
        <button className="plain" onClick={() => setOpen(false)}>{t.cancel}</button>
      </div>
    </div>
  );
}
