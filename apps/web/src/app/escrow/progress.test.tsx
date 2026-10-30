import { render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import type { Escrow } from "@/lib/api";
import { NextStep, Progress } from "./progress";

const money = (minor: string) => ({ minor, currency: "ETB" as const });
const escrow = (over: Partial<Escrow>): Escrow => ({
  id: "e1",
  reference: "ESC-7K3Q-X9MZ",
  state: "AWAITING_DEPOSIT",
  role: "BUYER",
  amount: money("500"),
  fee: money("4"),
  feePayer: "SELLER",
  deposit: money("500"),
  sellerReceives: money("496"),
  description: "Charger",
  deliveryDeadline: "2026-11-01T15:00:00Z",
  inspectionHours: 48,
  acceptedByYou: true,
  acceptedByCounterparty: true,
  actions: [],
  ...over,
});

describe("what happens next", () => {
  it("tells the buyer to pay, with the time left", () => {
    const soon = new Date(Date.now() + 90 * 60_000).toISOString();
    render(<NextStep escrow={escrow({ paymentDeadline: soon })} />);
    expect(screen.getByText("Your turn: pay into escrow")).toBeInTheDocument();
    expect(screen.getByText(/1 h (29|30) min left/)).toBeInTheDocument();
  });

  it("tells the seller to wait, and not to hand over the item", () => {
    render(<NextStep escrow={escrow({ role: "SELLER" })} />);
    expect(screen.getByText("Waiting for the buyer's payment")).toBeInTheDocument();
    expect(screen.getByText(/Don't hand over the item yet/)).toBeInTheDocument();
  });

  it("tells the seller when they are paid automatically after delivery", () => {
    render(<NextStep escrow={escrow({ role: "SELLER", state: "DELIVERED", inspectionEndsAt: "2026-11-02T15:00:00Z" })} />);
    expect(screen.getByText(/you are paid automatically on/)).toBeInTheDocument();
  });

  it("says what the seller was paid once released", () => {
    render(<NextStep escrow={escrow({ role: "SELLER", state: "RELEASED" })} />);
    expect(screen.getByText("You were paid 4.96 ETB.")).toBeInTheDocument();
  });
});

describe("progress", () => {
  it("marks the steps done and the one in progress", () => {
    render(<Progress state="FUNDED" />);
    expect(screen.getByText("Delivered").closest("li")).toHaveAttribute("aria-current", "step");
    expect(screen.getByText("Paid").closest("li")).toHaveClass("done");
  });

  it("shows the dispute in place of the release, and nothing for a cancelled deal", () => {
    const { container, rerender } = render(<Progress state="DISPUTED" />);
    expect(screen.getByText("In dispute")).toBeInTheDocument();
    rerender(<Progress state="CANCELLED" />);
    expect(container).toBeEmptyDOMElement();
  });
});
