import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";

vi.mock("next/navigation", () => ({ useSearchParams: () => new URLSearchParams("id=e1") }));
vi.mock("@/lib/api", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@/lib/api")>();
  return { ...actual, api: { GET: vi.fn(), POST: vi.fn() } };
});

const { api } = await import("@/lib/api");
const { default: EscrowPage } = await import("./page");

const ok = (data: unknown) => ({ data, response: new Response(null, { status: 200 }) }) as never;
const money = (minor: string) => ({ minor, currency: "ETB" });

describe("paying a deposit", () => {
  beforeEach(() => {
    vi.mocked(api.GET).mockImplementation(((path: string) => {
      switch (path) {
        case "/v1/escrows/{escrowId}":
          return Promise.resolve(
            ok({
              id: "e1",
              reference: "ESC-7K3Q-X9MZ",
              state: "AWAITING_DEPOSIT",
              role: "BUYER",
              amount: money("500000"),
              fee: money("5000"),
              feePayer: "SELLER",
              deposit: money("500000"),
              sellerReceives: money("495000"),
              description: "Used Samsung A54",
              deliveryDeadline: "2026-10-25T15:00:00Z",
              inspectionHours: 48,
              acceptedByYou: true,
              acceptedByCounterparty: true,
              actions: ["FUND", "CANCEL"],
            }),
          );
        case "/v1/escrows/{escrowId}/funding":
          return Promise.resolve(
            ok({ deposit: money("500000"), wallet: { number: "0900000002", name: "Escrow Wallet" }, device: { amount: money("499963"), from: "0911223344" } }),
          );
        case "/v1/escrows/{escrowId}/deposit-claims":
          return Promise.resolve(
            ok({ items: [{ id: "c0", status: "REJECTED", decision: "amount_mismatch", submittedAt: "2026-10-20T09:00:00Z" }] }),
          );
        default:
          return Promise.resolve(ok({ items: [] }));
      }
    }) as never);
    vi.mocked(api.POST).mockResolvedValue(ok({ id: "c1", status: "PENDING", submittedAt: "2026-10-20T10:00:00Z" }));
  });

  it("asks for the unique amount from the buyer's number, with nothing to paste", async () => {
    render(<EscrowPage />);
    expect(await screen.findByTestId("pay-amount")).toHaveTextContent("4,999.63 ETB");
    expect(screen.getByText("0911223344")).toBeInTheDocument();
    expect(screen.queryByTestId("by-reference")).toBeNull();
  });

  it("from another number: the exact deposit, then only the reference from a pasted SMS", async () => {
    render(<EscrowPage />);
    await screen.findByTestId("pay-amount");
    fireEvent.click(screen.getByRole("button", { name: "Paying from another Telebirr number?" }));
    expect(screen.getByTestId("deposit-amount")).toHaveTextContent("5,000.00 ETB");

    const sms = "You have transferred ETB 5,000.00 to Escrow Wallet. Your transaction number is DE12ABC345. Balance ETB 120.00";
    fireEvent.change(screen.getByPlaceholderText("Paste the SMS or the number"), { target: { value: sms } });
    expect(screen.getByTestId("reference")).toHaveTextContent("DE12ABC345");

    fireEvent.click(screen.getByRole("button", { name: "I paid" }));
    await waitFor(() => expect(api.POST).toHaveBeenCalled());
    const [path, options] = vi.mocked(api.POST).mock.calls[0] as unknown as [string, { body: unknown; params: { header: Record<string, string> } }];
    expect(path).toBe("/v1/escrows/{escrowId}/deposit-claims");
    expect(options.body).toEqual({ reference: "DE12ABC345" });
    expect(JSON.stringify(options)).not.toContain("Balance");
    expect(options.params.header["Idempotency-Key"]).toMatch(/^[0-9a-f-]{36}$/);
  });

  it("will not send a paste without a reference", async () => {
    render(<EscrowPage />);
    await screen.findByTestId("pay-amount");
    fireEvent.click(screen.getByRole("button", { name: "Paying from another Telebirr number?" }));
    fireEvent.change(screen.getByPlaceholderText("Paste the SMS or the number"), { target: { value: "sent 5000 to 0911223344" } });
    expect(screen.getByRole("button", { name: "I paid" })).toBeDisabled();
  });

  it("says in plain words why a reported payment was not accepted", async () => {
    render(<EscrowPage />);
    expect(await screen.findByText(/The amount does not match what this deal needs/)).toBeInTheDocument();
  });
});
