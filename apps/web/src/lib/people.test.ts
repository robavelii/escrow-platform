import { describe, expect, it } from "vitest";
import { initials, localPhone } from "./people";

describe("people", () => {
  it("makes initials from a chosen name, in any script", () => {
    expect(initials("Hana M.")).toBe("HM");
    expect(initials("  abel ")).toBe("A");
    expect(initials("ሐና መ.")).toBe("ሐመ");
    expect(initials(undefined)).toBeUndefined();
    expect(initials("  ")).toBeUndefined();
  });

  it("writes an Ethiopian number the way people do", () => {
    expect(localPhone("+251911000999")).toBe("0911 000 999");
    expect(localPhone("+251711223344")).toBe("0711 223 344");
    expect(localPhone("+254700000000")).toBe("+254700000000");
  });
});
