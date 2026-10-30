import { render, screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

vi.mock("@/app/providers", () => ({ useMe: () => ({ me: undefined }) }));
vi.mock("@/lib/api", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@/lib/api")>();
  return { ...actual, api: { GET: vi.fn(), POST: vi.fn() } };
});

const { api } = await import("@/lib/api");
const { default: Home } = await import("./page");

const money = (minor: string) => ({ minor, currency: "ETB" });
const deal = (id: string, state: string, role: string, actions: string[]) => ({
  id,
  reference: `ESC-0000-000${id}`,
  state,
  role,
  amount: money("500"),
  fee: money("5"),
  feePayer: "SELLER",
  deposit: money("500"),
  sellerReceives: money("495"),
  description: `Deal ${id}`,
  deliveryDeadline: "2026-11-01T15:00:00Z",
  inspectionHours: 48,
  acceptedByYou: true,
  acceptedByCounterparty: true,
  actions,
});

describe("home", () => {
  it("puts the deals waiting for the caller first, and folds away the finished ones", async () => {
    vi.mocked(api.GET).mockImplementation(((path: string) =>
      Promise.resolve({
        data:
          path === "/v1/escrows"
            ? {
                items: [
                  deal("1", "AWAITING_DEPOSIT", "BUYER", ["FUND", "CANCEL"]),
                  deal("2", "FUNDED", "BUYER", ["CONFIRM_RECEIPT", "OPEN_DISPUTE"]),
                  deal("3", "RELEASED", "SELLER", []),
                ],
              }
            : { items: [] },
        response: new Response(null, { status: 200 }),
      })) as never);
    render(<Home />);
    expect(await screen.findByText("Your turn · 1")).toBeInTheDocument();
    expect(screen.getByText("Pay into escrow")).toBeInTheDocument();
    expect(screen.getByText("Waiting on others · 1")).toBeInTheDocument();
    expect(screen.getByText("Finished · 1")).toBeInTheDocument();
    expect(screen.getByText("ESC-0000-0001")).toBeInTheDocument();
  });
});
