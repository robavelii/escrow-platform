"use client";

import { useState } from "react";
import { ActionButton, Failed, useLoad } from "@/components/ui";
import { useI18n } from "@/i18n/I18n";
import { api, ApiProblem, idempotent, type Schemas, unwrap } from "@/lib/api";
import { birr } from "@/lib/money";
import { extractReference } from "@/lib/reference";

/** Which plain-words explanation a claim's `decision` gets; anything unknown falls back to its status. */
const DECISIONS: Record<string, keyof ReturnType<typeof useI18n>["t"]["claimDecision"]> = {
  funded: "funded",
  funded_corroborated: "funded",
  amount_mismatch: "amount",
  recorded_amount_differs: "amount",
  wrong_receiver: "receiver",
  wrong_receiver_name: "receiver",
  receiver_unconfirmed: "receiver",
  receiver_ambiguous: "receiver",
  wrong_provider: "receiver",
  reference_already_claimed: "used",
  already_recorded: "used",
  confirmed_elsewhere: "used",
  stale_receipt: "date",
  future_receipt: "date",
  escrow_not_awaiting: "closed",
  not_verified: "unverified",
  verify_only_paused: "manual",
  above_verify_only_cap: "manual",
  wallet_not_configured: "manual",
};

/** A value with a button that copies it; says so once copied. */
function CopyRow({ value, copyText, children }: { value: string; copyText: string; children: React.ReactNode }) {
  const { t } = useI18n();
  const [copied, setCopied] = useState(false);
  return (
    <div className="copyrow">
      <span>{children}</span>
      <button
        type="button"
        aria-label={`${t.copy} ${value}`}
        onClick={() => navigator.clipboard?.writeText(copyText).then(() => setCopied(true), () => undefined)}
      >
        {copied ? t.copied : t.copy}
      </button>
    </div>
  );
}

/**
 * How the buyer pays, and the payments they reported. Two routes, never mixed, because the backend matches them
 * differently: from the buyer's own number, the escrow's unique amount, which the payment phone confirms by itself; from
 * any other number, exactly the deposit, then the transaction reference (VERIFY_ET_PLAN). Only the extracted reference
 * is sent, never the pasted SMS.
 */
export function Funding({ escrowId, canPay, refreshed, onPaid }: { escrowId: string; canPay: boolean; refreshed: number; onPaid: () => void }) {
  const { t } = useI18n();
  const path = { params: { path: { escrowId } } };
  const funding = useLoad(() => unwrap(api.GET("/v1/escrows/{escrowId}/funding", path)), [escrowId]);
  const claims = useLoad(() => unwrap(api.GET("/v1/escrows/{escrowId}/deposit-claims", path)), [escrowId, refreshed]);
  const [otherNumber, setOtherNumber] = useState(false);
  const f = funding.data;
  const byReference = f && (!f.device || otherNumber);
  return (
    <section className="card pay">
      <h2>{t.pay.heading}</h2>
      {canPay && funding.error instanceof ApiProblem && funding.error.type === "no-wallet" && (
        <p className="error" role="alert">{t.fundingClosed}</p>
      )}
      {canPay && funding.error !== undefined && !(funding.error instanceof ApiProblem && funding.error.type === "no-wallet") && (
        <Failed error={funding.error} retry={funding.reload} />
      )}
      {canPay && f?.device && !otherNumber && (
        <>
          <ol className="paysteps">
            <li>
              <span>{t.pay.dial}</span>
              <strong className="big">{f.device.from}</strong>
              <small className="muted">{t.pay.yourNumber}</small>
            </li>
            <li>
              <span>{t.pay.sendTo}</span>
              <CopyRow value={f.wallet.number} copyText={f.wallet.number}>
                <strong className="big">{f.wallet.number}</strong>
                <small className="muted">{f.wallet.name ?? t.pay.account}</small>
              </CopyRow>
            </li>
            <li>
              <span>{t.pay.exactly}</span>
              <CopyRow value={`${birr(f.device.amount)} ETB`} copyText={birr(f.device.amount).replace(/,/g, "")}>
                <strong className="amount" data-testid="pay-amount">{birr(f.device.amount)} ETB</strong>
              </CopyRow>
              <small className="muted">{t.pay.exactHint(birr(f.deposit))}</small>
            </li>
            <li>
              <span>{t.pay.done}</span>
            </li>
          </ol>
          <p className="live" role="status"><span className="dot" aria-hidden="true" />{t.pay.waiting}</p>
          <p className="muted small">{t.pay.warning}</p>
          <button className="link" onClick={() => setOtherNumber(true)}>{t.otherNumber}</button>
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
            {claims.data.items.map((c) => {
              const decision = c.decision ? DECISIONS[c.decision] : undefined;
              return (
                <li key={c.id} className="claim">
                  <strong>{t.claimStatus[c.status]}</strong>
                  {decision && <span>{t.claimDecision[decision]}</span>}
                  <small className="muted">{new Date(c.submittedAt).toLocaleString()}</small>
                </li>
              );
            })}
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
    <div data-testid="by-reference" className="stack">
      <p>{t.payExact}</p>
      <CopyRow value={`${birr(props.deposit)} ETB`} copyText={birr(props.deposit).replace(/,/g, "")}>
        <strong className="amount" data-testid="deposit-amount">{birr(props.deposit)} ETB</strong>
      </CopyRow>
      <CopyRow value={props.wallet.number} copyText={props.wallet.number}>
        <span>{t.payTo} <strong>{props.wallet.number}</strong>{props.wallet.name ? ` (${props.wallet.name})` : ""}</span>
      </CopyRow>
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
