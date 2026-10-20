import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render, screen, within } from "@testing-library/react";
import { App } from "antd";
import { describe, expect, it, vi } from "vitest";

vi.mock("../api/client", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../api/client")>();
  return {
    ...actual,
    api: {
      GET: vi.fn().mockResolvedValue({
        data: {
          flags: [
            { key: "payouts_paused", enabled: false, safeValue: true },
            { key: "verify_et_enabled", enabled: false, safeValue: false },
          ],
          limits: [{ name: "ESCROW_AMOUNT_MAX", value: { minor: "10000000", currency: "ETB" } }],
        },
        response: new Response(null, { status: 200 }),
      }),
      POST: vi.fn(),
    },
  };
});

const { Controls } = await import("./controls");

describe("controls", () => {
  it("offers the kill switch on an unsafe flag and an approval request on a safe one", async () => {
    render(
      <QueryClientProvider client={new QueryClient()}>
        <App>
          <Controls />
        </App>
      </QueryClientProvider>,
    );
    const payouts = (await screen.findByText("payouts_paused")).closest("tr")!;
    expect(within(payouts).getByRole("button", { name: "Make safe now" })).toBeEnabled();

    const verifyEt = screen.getByText("verify_et_enabled").closest("tr")!;
    expect(within(verifyEt).queryByRole("button", { name: "Make safe now" })).toBeNull();
    expect(within(verifyEt).getByRole("button", { name: "Request verify_et_enabled = true" })).toBeEnabled();

    expect(screen.getByText("100,000.00 ETB")).toBeInTheDocument();
  });
});
