"use client";

import { useEffect, useState } from "react";
import { useI18n } from "@/i18n/I18n";
import type { Escrow } from "@/lib/api";
import { birr } from "@/lib/money";
import { left, when } from "@/lib/when";

type State = Escrow["state"];

const PAYING: State[] = ["RELEASE_PENDING", "PAYOUT_IN_FLIGHT", "PAYOUT_UNKNOWN"];
const REFUNDING: State[] = ["REFUND_PENDING", "REFUND_IN_FLIGHT", "REFUND_UNKNOWN"];
/** States nothing more happens in: the page stops refreshing. */
export const FINAL: State[] = ["RELEASED", "REFUNDED", "CANCELLED", "EXPIRED"];

/** How far the deal is: steps done, the one in progress, and what the last step is called. */
export function stage(state: State): { done: number; last: "released" | "disputed" | "refunded" } | null {
  if (state === "CANCELLED" || state === "EXPIRED") return null;
  if (state === "DISPUTED") return { done: 2, last: "disputed" };
  if (REFUNDING.includes(state)) return { done: 2, last: "refunded" };
  if (state === "REFUNDED") return { done: 4, last: "refunded" };
  const done: Partial<Record<State, number>> = { DRAFT: 0, AWAITING_DEPOSIT: 1, DEPOSIT_REVIEW: 1, FUNDED: 2, DELIVERED: 3, RELEASED: 4 };
  return { done: PAYING.includes(state) ? 3 : (done[state] ?? 0), last: "released" };
}

/** Agreed → Paid → Delivered → Released, with the dispute and refund branches in the last place. */
export function Progress({ state }: { state: State }) {
  const { t } = useI18n();
  const at = stage(state);
  if (!at) return null;
  const names = [t.deal.steps.agreed, t.deal.steps.paid, t.deal.steps.delivered, t.deal.steps[at.last]];
  return (
    <ol className="progress" aria-label={t.deal.terms}>
      {names.map((name, i) => {
        const status = i < at.done ? "done" : i === at.done ? "current" : "todo";
        return (
          <li key={name} className={status} aria-current={status === "current" ? "step" : undefined}>
            <span aria-hidden="true">{status === "done" ? "✓" : i + 1}</span>
            {name}
          </li>
        );
      })}
    </ol>
  );
}

/** The time left until [iso], kept current every half minute. */
export function useTimeLeft(iso?: string) {
  const { t } = useI18n();
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    if (!iso) return;
    const timer = setInterval(() => setNow(Date.now()), 30_000);
    return () => clearInterval(timer);
  }, [iso]);
  if (!iso) return undefined;
  const rest = left(iso, now);
  return rest ? t.deal.left(rest.days, rest.hours, rest.minutes) : t.deal.timeUp;
}

/** Whose turn it is and what happens next, in one sentence for this role and state. */
export function NextStep({ escrow }: { escrow: Escrow }) {
  const { t, language } = useI18n();
  const buyer = escrow.role === "BUYER";
  const at = (iso?: string) => (iso ? when(iso, language) : t.deal.theDeadline);
  const remaining = useTimeLeft(escrow.paymentDeadline ?? escrow.inspectionEndsAt);
  const d = t.deal;
  const step = ((): { tone: "turn" | "wait" | "done"; title: string; body: string; countdown?: boolean } => {
    switch (escrow.state) {
      case "DRAFT":
        return escrow.acceptedByYou
          ? { tone: "wait", title: d.waitAcceptTitle, body: d.waitAcceptBody }
          : { tone: "turn", title: d.acceptTitle, body: d.acceptBody };
      case "AWAITING_DEPOSIT":
        return buyer
          ? { tone: "turn", title: d.payTitle, body: d.payBody(at(escrow.paymentDeadline)), countdown: true }
          : { tone: "wait", title: d.waitPayTitle, body: d.waitPayBody(at(escrow.paymentDeadline)), countdown: true };
      case "DEPOSIT_REVIEW":
        return { tone: "wait", title: d.reviewTitle, body: d.reviewBody };
      case "FUNDED":
        return buyer
          ? { tone: "wait", title: d.waitDeliveryTitle, body: d.waitDeliveryBody(at(escrow.deliveryDeadline)) }
          : { tone: "turn", title: d.deliverTitle, body: d.deliverBody(at(escrow.deliveryDeadline)) };
      case "DELIVERED":
        return buyer
          ? { tone: "turn", title: d.checkTitle, body: d.checkBody(at(escrow.inspectionEndsAt)), countdown: true }
          : { tone: "wait", title: d.waitCheckTitle, body: d.waitCheckBody(at(escrow.inspectionEndsAt)), countdown: true };
      case "DISPUTED":
        return { tone: "wait", title: d.disputeTitle, body: d.disputeBody };
      case "RELEASED":
        return { tone: "done", title: d.releasedTitle, body: buyer ? d.releasedBuyer : d.releasedSeller(birr(escrow.sellerReceives)) };
      case "REFUNDED":
        return { tone: "done", title: d.refundedTitle, body: d.refundedBody };
      case "CANCELLED":
        return { tone: "done", title: d.cancelledTitle, body: d.cancelledBody };
      case "EXPIRED":
        return { tone: "done", title: d.expiredTitle, body: d.expiredBody };
      default:
        return PAYING.includes(escrow.state)
          ? { tone: "wait", title: d.payingTitle, body: d.payingBody }
          : { tone: "wait", title: d.refundingTitle, body: d.refundingBody };
    }
  })();
  return (
    <section className={`banner ${step.tone}`} role="status" data-testid="next-step">
      <strong>{step.title}</strong>
      <span>{step.body}</span>
      {step.countdown && remaining && <small className="countdown">{remaining}</small>}
    </section>
  );
}
