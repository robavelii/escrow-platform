import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

const setMe = vi.fn();
vi.mock("@/app/providers", () => ({
  useMe: () => ({ me: { userId: "u1", roles: ["customer"], phoneNumber: "+251911000999" }, setMe, signOut: vi.fn() }),
}));
vi.mock("@/lib/api", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@/lib/api")>();
  return { ...actual, api: { GET: vi.fn(), PUT: vi.fn() } };
});

const { api } = await import("@/lib/api");
const { default: Profile } = await import("./page");

describe("profile", () => {
  it("shows who is signed in and saves the name others see", async () => {
    vi.mocked(api.PUT).mockResolvedValue({
      data: { userId: "u1", roles: ["customer"], phoneNumber: "+251911000999", displayName: "Hana M." },
      response: new Response(null, { status: 200 }),
    } as never);
    render(<Profile />);
    expect(screen.getByText("0911 000 999")).toBeInTheDocument();
    expect(screen.getByText("Add your name")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Edit" }));
    fireEvent.change(screen.getByLabelText("Your name"), { target: { value: "Hana M." } });
    fireEvent.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(setMe).toHaveBeenCalledWith(expect.objectContaining({ displayName: "Hana M." })));
    const [path, init] = vi.mocked(api.PUT).mock.calls[0]!;
    expect(path).toBe("/v1/me/profile");
    expect((init as { body: unknown }).body).toEqual({ displayName: "Hana M." });
  });
});
