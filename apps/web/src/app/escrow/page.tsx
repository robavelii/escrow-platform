"use client";

import { useSearchParams } from "next/navigation";
import { Suspense, useState } from "react";
import { ActionButton, CopyText, Failed, useLoad } from "@/components/ui";
import { useI18n } from "@/i18n/I18n";
import { api, ApiProblem, type Escrow, idempotent, type Schemas, unwrap } from "@/lib/api";
import { birr } from "@/lib/money";
import { extractReference } from "@/lib/reference";

export default function EscrowPage() {
  return (
    <Suspense>
      <EscrowView />
    </Suspense>
  );
}

function EscrowView() {
  const { t } = useI18n();
  const id = useSearchParams().get("id") ?? "";
  const path = { params: { path: { escrowId: id } } };
  const escrow = useLoad(() => unwrap(api.GET("/v1/escrows/{escrowId}", path)), [id]);
  const history = useLoad(() => unwrap(api.GET("/v1/escrows/{escrowId}/history", path)), [id]);
  const refresh = () => {
    escrow.reload();
    history.reload();
  };
  const step = (action: "accept" | "cancel" | "delivered" | "confirm") => async () => {
    await unwrap(
      api.POST(`/v1/escrows/{escrowId}/${action}`, { params: { header: idempotent(), path: { escrowId: id } } }),
    );
    refresh();
  };

  if (escrow.error) return <main className="page"><Failed error={escrow.error} retry={refresh} /></main>;
  const e = escrow.data;
  if (!e) return <main className="page"><p className="muted">{t.loading}</p></main>;
  const can = (action: Escrow["actions"][number]) => e.actions.includes(action);
  return (
    <main className="page">
      <a href="/">{t.back}</a>
      <h1>{e.description}</h1>
      <p className="reference">
        <CopyText text={e.reference} label={t.reference} />
        <small className="muted">{t.referenceHint}</small>
      </p>
      <p className={`state state-${e.state}`} data-testid="state">{t.state[e.state]}</p>

      <dl className="card terms">
        <dt>{t.youAre}</dt><dd>{e.role === "BUYER" ? t.buyer : t.seller}</dd>
        <dt>{t.price}</dt><dd>{birr(e.amount)} ETB</dd>
        <dt>{t.fee}</dt><dd>{birr(e.fee)} ETB · {e.feePayer === "BUYER" ? t.buyer : t.seller}</dd>
        <dt>{t.deposit}</dt><dd>{birr(e.deposit)} ETB</dd>
        <dt>{t.sellerGets}</dt><dd>{birr(e.sellerReceives)} ETB</dd>
        <dt>{t.deadline}</dt><dd>{new Date(e.deliveryDeadline).toLocaleDateString()}</dd>
        {e.state === "DRAFT" && (
          <>
            <dt>{t.you}</dt><dd>{e.acceptedByYou ? t.accepted : t.waiting}</dd>
            <dt>{t.them}</dt><dd>{e.acceptedByCounterparty ? t.accepted : t.waiting}</dd>
          </>
        )}
      </dl>

      <div className="stack">
        {can("ACCEPT") && <ActionButton kind="primary" onClick={step("accept")}>{t.actions.ACCEPT}</ActionButton>}
        {can("MARK_DELIVERED") && <ActionButton kind="primary" onClick={step("delivered")}>{t.actions.MARK_DELIVERED}</ActionButton>}
        {can("CONFIRM_RECEIPT") && <ConfirmRelease onConfirm={step("confirm")} />}
        {can("OPEN_DISPUTE") && <OpenDispute escrowId={id} onDone={refresh} />}
        {can("CANCEL") && <ActionButton kind="danger" onClick={step("cancel")}>{t.actions.CANCEL}</ActionButton>}
      </div>

      {(can("FUND") || e.state === "DEPOSIT_REVIEW") && <Funding escrowId={id} canPay={can("FUND")} onPaid={refresh} />}

      {history.data && history.data.items.length > 0 && (
        <>
          <h2>{t.history}</h2>
          <ol className="history">
            {history.data.items.map((h, i) => (
              <li key={i}>
                <span>{t.state[h.state as Escrow["state"]] ?? h.state}</span>
                <small className="muted">
                  {h.by === "YOU" ? t.you : h.by === "COUNTERPARTY" ? t.them : t.platform} · {new Date(h.at).toLocaleString()}
                </small>
              </li>
            ))}
          </ol>
        </>
      )}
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

/**
 * How the buyer pays, and the payments they reported. Two routes, never mixed, because the backend matches them
 * differently: from the buyer's own number, the escrow's unique amount, which the payment phone confirms by itself; from
 * any other number, exactly the deposit, then the transaction reference (VERIFY_ET_PLAN). Only the extracted reference
 * is sent, never the pasted SMS.
 */
function Funding({ escrowId, canPay, onPaid }: { escrowId: string; canPay: boolean; onPaid: () => void }) {
  const { t } = useI18n();
  const path = { params: { path: { escrowId } } };
  const funding = useLoad(() => unwrap(api.GET("/v1/escrows/{escrowId}/funding", path)), [escrowId]);
  const claims = useLoad(() => unwrap(api.GET("/v1/escrows/{escrowId}/deposit-claims", path)), [escrowId]);
  const [otherNumber, setOtherNumber] = useState(false);
  const f = funding.data;
  const byReference = f && (!f.device || otherNumber);
  return (
    <section className="card">
      <h2>{t.howToPay}</h2>
      {canPay && funding.error instanceof ApiProblem && funding.error.type === "no-wallet" && (
        <p className="error" role="alert">{t.fundingClosed}</p>
      )}
      {canPay && funding.error !== undefined && !(funding.error instanceof ApiProblem && funding.error.type === "no-wallet") && (
        <Failed error={funding.error} retry={funding.reload} />
      )}
      {canPay && f?.device && (
        <>
          <p>{t.payStep1}</p>
          <p className="amount" data-testid="pay-amount">{birr(f.device.amount)} ETB</p>
          <p>
            {t.payTo} <strong>{f.wallet.number}</strong>
            {f.wallet.name ? ` (${f.wallet.name})` : ""} {t.payFrom} <strong>{f.device.from}</strong>
          </p>
          <p className="muted">{t.payAutomatic}</p>
          {!otherNumber && (
            <button className="link" onClick={() => setOtherNumber(true)}>{t.otherNumber}</button>
          )}
        </>
      )}
      {canPay && f && byReference && (
        <ByReference
          escrowId={escrowId}
          deposit={f.deposit}
          wallet={f.wallet}
          onPaid={() => {
            claims.reload();
            onPaid();
          }}
        />
      )}
      {claims.data && claims.data.items.length > 0 && (
        <>
          <h3>{t.claims}</h3>
          <ul className="list">
            {claims.data.items.map((c) => (
              <li key={c.id}>{t.claimStatus[c.status]} · {new Date(c.submittedAt).toLocaleString()}</li>
            ))}
          </ul>
        </>
      )}
    </section>
  );
}

function ByReference(props: {
  escrowId: string;
  deposit: Schemas["Money"];
  wallet: Schemas["Funding"]["wallet"];
  onPaid: () => void;
}) {
  const { t } = useI18n();
  const [pasted, setPasted] = useState("");
  const reference = pasted.trim() ? extractReference(pasted) : null;
  return (
    <div data-testid="by-reference">
      <p>{t.payExact}</p>
      <p className="amount" data-testid="deposit-amount">{birr(props.deposit)} ETB</p>
      <p>
        {t.payTo} <strong>{props.wallet.number}</strong>
        {props.wallet.name ? ` (${props.wallet.name})` : ""}
      </p>
      <p>{t.payStep2}</p>
      <textarea rows={3} value={pasted} onChange={(e) => setPasted(e.target.value)} placeholder={t.pastePlaceholder} />
      {pasted.trim() &&
        (reference ? (
          <p className="muted" data-testid="reference">{t.referenceFound}: <strong>{reference}</strong></p>
        ) : (
          <p className="error">{t.noReference}</p>
        ))}
      <ActionButton
        kind="primary"
        disabled={!reference}
        onClick={async () => {
          await unwrap(
            api.POST("/v1/escrows/{escrowId}/deposit-claims", {
              params: { header: idempotent(), path: { escrowId: props.escrowId } },
              body: { reference: reference! },
            }),
          );
          setPasted("");
          props.onPaid();
        }}
      >
        {t.submitPayment}
      </ActionButton>
    </div>
  );
}
