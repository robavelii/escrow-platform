import { describe, expect, it, vi } from "vitest";
import { ApiProblem, adminClient, birr, idempotent, unwrap } from "./client";

function recording(response: Response) {
  const seen: Request[] = [];
  const fetchStub = vi.fn(async (input: Request) => {
    seen.push(input);
    return response;
  });
  vi.stubGlobal("fetch", fetchStub);
  return seen;
}

describe("admin-api client", () => {
  it("sends the operator's token and the action's idempotency key", async () => {
    const seen = recording(new Response(JSON.stringify({ flags: [], limits: [] }), { headers: { "Content-Type": "application/json" } }));
    const client = adminClient(async () => "token-1", "http://admin.test");
    const key = idempotent();
    await unwrap(client.POST("/admin/v1/controls/flags/{key}/make-safe", { params: { header: key, path: { key: "payouts_paused" } }, body: { reason: "x" } }));
    expect(seen[0]?.headers.get("Authorization")).toBe("Bearer token-1");
    expect(seen[0]?.headers.get("Idempotency-Key")).toBe(key["Idempotency-Key"]);
    expect(seen[0]?.url).toBe("http://admin.test/admin/v1/controls/flags/payouts_paused/make-safe");
  });

  it("gives every action its own key", () => {
    expect(idempotent()["Idempotency-Key"]).not.toBe(idempotent()["Idempotency-Key"]);
  });

  it("turns an RFC 9457 problem into an ApiProblem", async () => {
    recording(
      new Response(JSON.stringify({ type: "urn:escrow:problem:same-operator", title: "same operator", status: 409, detail: "A second operator must approve this." }), {
        status: 409,
        headers: { "Content-Type": "application/problem+json" },
      }),
    );
    const client = adminClient(async () => null, "http://admin.test");
    const failure = unwrap(client.POST("/admin/v1/approvals/{approvalId}/approve", { params: { header: idempotent(), path: { approvalId: "a1" } }, body: {} }));
    await expect(failure).rejects.toBeInstanceOf(ApiProblem);
    await expect(failure).rejects.toMatchObject({ status: 409, type: "same-operator", message: "A second operator must approve this." });
  });

  it("shows centimes as birr", () => {
    expect(birr({ minor: "123456", currency: "ETB" })).toBe("1,234.56 ETB");
    expect(birr({ minor: "5", currency: "ETB" })).toBe("0.05 ETB");
    expect(birr({ minor: "-100", currency: "ETB" })).toBe("-1.00 ETB");
  });
});
