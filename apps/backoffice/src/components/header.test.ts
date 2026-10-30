import { describe, expect, it } from "vitest";
import { environment } from "./header";

describe("environment", () => {
  it("is read from the console's address", () => {
    expect(environment("escrow-console-staging.rfh.et").label).toBe("STAGING");
    expect(environment("localhost").label).toBe("LOCAL");
    expect(environment("console.escrow.et").label).toBe("PRODUCTION");
  });
});
