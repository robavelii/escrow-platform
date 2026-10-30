import { describe, expect, it } from "vitest";
import { referenceCode } from "./escrows";

describe("escrow references", () => {
  it("reads a reference however it was typed, as the backend does", () => {
    for (const typed of ["ESC-7K3Q-X9MZ", "esc-7k3q-x9mz", "ESC7K3QX9MZ", "7k3q x9mz"]) {
      expect(referenceCode(typed)).toBe("7K3QX9MZ");
    }
    expect(referenceCode("IlOO-0abc")).toBe("11000ABC");
  });
});
