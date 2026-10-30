import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

vi.mock("next/navigation", () => ({ useSearchParams: () => new URLSearchParams() }));
vi.mock("@/app/providers", () => ({ useMe: () => ({ me: { userId: "u1", roles: ["customer"], phoneNumber: "+251943862910" } }) }));
vi.mock("@/lib/api", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@/lib/api")>();
  return { ...actual, api: { GET: vi.fn(), POST: vi.fn() } };
});

const { api } = await import("@/lib/api");
const { default: NewOffer } = await import("./page");

describe("a new offer", () => {
  it("previews what each side pays and gets, and pays the seller on the sign-in number", async () => {
    vi.mocked(api.POST).mockResolvedValue({
      data: {
        inviteCode: "7KQ3M-X9ZPD",
        offer: {
          id: "o1",
          role: "SELLER",
          amount: { minor: "500", currency: "ETB" },
          feePayer: "SELLER",
          description: "Charger",
          deliveryDeadline: "2026-11-01T15:00:00Z",
          inspectionHours: 48,
          expiresAt: "2026-11-06T15:00:00Z",
          status: "OPEN",
        },
      },
      response: new Response(null, { status: 201 }),
    } as never);
    render(<NewOffer />);
    fireEvent.change(screen.getByLabelText("What are you selling?"), { target: { value: "Charger" } });
    fireEvent.change(screen.getByLabelText("Price (ETB)"), { target: { value: "5" } });
    expect(screen.getByTestId("preview")).toHaveTextContent("Buyer pays5.00 ETB");
    expect(screen.getByTestId("preview")).toHaveTextContent("Seller receives4.95 ETB");
    fireEvent.click(screen.getByRole("button", { name: "The buyer" }));
    expect(screen.getByTestId("preview")).toHaveTextContent("Buyer pays5.05 ETB");
    expect(screen.getByLabelText(/Pay me on this Telebirr number/)).toHaveValue("0943862910");

    fireEvent.click(screen.getByRole("button", { name: "Create offer and get the invite" }));
    await waitFor(() => expect(screen.getByTestId("invite-code")).toHaveTextContent("7KQ3M-X9ZPD"));
    const body = (vi.mocked(api.POST).mock.calls[0]![1] as { body: Record<string, unknown> }).body;
    expect(body).toMatchObject({ role: "SELLER", feePayer: "BUYER", amount: { minor: "500" }, destination: "telebirr:0943862910", inspectionHours: 48 });
    expect(screen.getByRole("button", { name: "Copy link" })).toBeInTheDocument();
  });
});
