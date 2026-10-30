import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render, screen } from "@testing-library/react";
import { App } from "antd";
import { MemoryRouter } from "react-router";
import { describe, expect, it, vi } from "vitest";

vi.mock("../components/actions", async (importOriginal) => ({
  ...(await importOriginal<typeof import("../components/actions")>()),
  useOperator: () => ({ id: "me", actor: "user:me", name: "robel", mfa: true }),
}));
vi.mock("../api/client", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../api/client")>();
  return { ...actual, api: { GET: vi.fn(), POST: vi.fn() } };
});

const { api } = await import("../api/client");
const { Today } = await import("./today");
const etb = (minor: string) => ({ minor, currency: "ETB" });

describe("today", () => {
  it("warns when payouts are simulated, and lists what waits for this operator", async () => {
    const data: Record<string, unknown> = {
      "/admin/v1/overview": {
        payoutsPaused: false,
        providers: [{ name: "simulated", available: true, simulated: true }],
        wallets: [{ wallet: "main", number: "0911000999", balance: etb("193753"), reconciliation: { status: "SURPLUS", difference: etb("100"), at: "2026-10-30T12:00:00Z" } }],
        paidOutToday: etb("396"),
        dailyPayoutLimit: etb("5000"),
        queues: { payoutsUnknown: 0, depositReview: 1, disputes: 0, unallocatedReceipts: 2, returns: 0 },
        approvalsWaitingForYou: 1,
        openAlerts: 0,
      },
      "/admin/v1/devices": { items: [{ id: "d1", label: "Payment phone", status: "ACTIVE", enrolledAt: "2026-10-28T15:00:00Z", ticketValid: true, openCommand: false }] },
      "/admin/v1/approvals": {
        items: [
          {
            id: "a1",
            action: "ASSIGN_PAYOUT_DEVICE",
            payload: { wallet: "main", deviceId: "d1" },
            deviceLabel: "Payment phone",
            reason: "staging tests",
            requestedBy: "user:other",
            requestedByName: "robel-checker",
            requestedAt: "2026-10-30T12:29:00Z",
            status: "PENDING",
          },
        ],
      },
    };
    vi.mocked(api.GET).mockImplementation(((path: string) =>
      Promise.resolve({ data: data[path], response: new Response(null, { status: 200 }) })) as never);
    render(
      <QueryClientProvider client={new QueryClient()}>
        <MemoryRouter>
          <App>
            <Today />
          </App>
        </MemoryRouter>
      </QueryClientProvider>,
    );
    expect(await screen.findByText("Payouts are simulated on this server")).toBeInTheDocument();
    expect(await screen.findByText("Make Payment phone pay out from wallet main")).toBeInTheDocument();
    expect(screen.getByText(/Requested by robel-checker/)).toBeInTheDocument();
    expect(screen.getByText("not assigned")).toBeInTheDocument();
    expect(screen.getByText("Unallocated receipts")).toBeInTheDocument();
  });
});
