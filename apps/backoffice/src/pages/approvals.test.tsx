import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { fireEvent, render, screen, within } from "@testing-library/react";
import { App } from "antd";
import { MemoryRouter } from "react-router";
import { beforeEach, describe, expect, it, vi } from "vitest";

const me = { id: "me", actor: "user:me", name: "maker", mfa: true };

vi.mock("../components/actions", async (importOriginal) => ({
  ...(await importOriginal<typeof import("../components/actions")>()),
  useOperator: () => me,
}));
vi.mock("../api/client", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../api/client")>();
  return { ...actual, api: { GET: vi.fn(), POST: vi.fn() } };
});

const { api } = await import("../api/client");
const { Approvals, describe: describeApproval } = await import("./approvals");

const approval = (id: string, requestedBy: string) => ({
  id,
  action: "SET_FLAG",
  payload: { key: "payouts_paused", enabled: false },
  reason: `request ${id}`,
  requestedBy,
  requestedAt: "2026-10-20T10:00:00Z",
  status: "PENDING",
});

function renderPage() {
  return render(
    <QueryClientProvider client={new QueryClient()}>
      <MemoryRouter>
        <App>
          <Approvals />
        </App>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

describe("approvals", () => {
  beforeEach(() => {
    vi.mocked(api.GET).mockResolvedValue({
      data: { items: [approval("mine", "user:me"), approval("theirs", "user:someone-else")] },
      response: new Response(null, { status: 200 }),
    } as never);
  });

  it("never offers an operator the decision on their own request", async () => {
    renderPage();
    const theirs = (await screen.findByText("request theirs")).closest("tr")!;
    expect(within(theirs).getByRole("button", { name: "Approve" })).toBeEnabled();
    expect(within(theirs).getByRole("button", { name: "Reject" })).toBeEnabled();
    expect(within(theirs).queryByRole("button", { name: "Cancel" })).toBeNull();
    expect(screen.queryByText("request mine")).toBeNull();

    fireEvent.click(screen.getByRole("tab", { name: "Requested by you (1)" }));
    const mine = (await screen.findByText("request mine")).closest("tr")!;
    expect(within(mine).getByRole("button", { name: "Approve" })).toBeDisabled();
    expect(within(mine).getByRole("button", { name: "Reject" })).toBeDisabled();
    expect(within(mine).getByRole("button", { name: "Cancel" })).toBeEnabled();
    expect(within(mine).getByText("you")).toBeInTheDocument();
  });

  it("says what each action will do", () => {
    expect(describeApproval({ action: "RESOLVE_DISPUTE", payload: { escrowId: "0199e5c4-6666", outcome: "REFUND" } })).toBe(
      "Refund disputed escrow 0199e5c4-6666",
    );
    expect(describeApproval({ action: "SET_LIMIT", payload: { name: "ESCROW_AMOUNT_MAX", value: 10000000 } })).toBe(
      "Set ESCROW_AMOUNT_MAX to 100,000 ETB",
    );
    expect(
      describeApproval({ action: "ALLOCATE_RECEIPT", payload: { escrowId: "0199e5c4-6666", transactionId: "DE12ABC345" }, escrowReference: "ESC-7K3Q-X9MZ" }),
    ).toBe("Fund escrow ESC-7K3Q-X9MZ from receipt DE12ABC345");
    expect(describeApproval({ action: "ASSIGN_PAYOUT_DEVICE", payload: { wallet: "main", deviceId: "d1" }, deviceLabel: "Payment phone" })).toBe(
      "Make Payment phone pay out from wallet main",
    );
    expect(describeApproval({ action: "ALLOCATE_RECEIPT", payload: { escrowId: "0199e5c4-6666", transactionId: "DE12ABC345" } })).toBe(
      "Fund escrow 0199e5c4-6666 from receipt DE12ABC345",
    );
    expect(
      describeApproval({ action: "RETURN_RECEIPT", payload: { transactionId: "DE12ABC345", destination: "0911223344", evidence: "x" } }),
    ).toBe("Return receipt DE12ABC345 to 09******44");
    const record = { transactionId: "DE12ABC345", amount: "1000.00", evidence: "wallet history" };
    expect(describeApproval({ action: "RECORD_RECEIPT", payload: record })).toBe("Record 1000.00 ETB received (DE12ABC345)");
    expect(describeApproval({ action: "RECORD_RECEIPT", payload: { ...record, escrowId: "0199e5c4-6666" } })).toBe(
      "Record 1000.00 ETB received (DE12ABC345), funding escrow 0199e5c4-6666",
    );
  });
});
