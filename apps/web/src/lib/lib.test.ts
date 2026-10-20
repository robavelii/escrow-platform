import { describe, expect, it } from "vitest";
import { birr, centimes, telebirr } from "./money";
import { extractReference } from "./reference";

describe("transaction reference", () => {
  it("takes the number as typed", () => {
    expect(extractReference(" de12abc345 ")).toBe("DE12ABC345");
  });

  it("finds the one reference in a pasted Telebirr SMS", () => {
    const sms =
      "Dear Customer, you have transferred ETB 4,999.63 to Escrow Wallet (2519****0002) on 15/10/2026 09:30:12. " +
      "Your transaction number is DE12ABC345. Your current balance is ETB 120.00. Thank you for using telebirr";
    expect(extractReference(sms)).toBe("DE12ABC345");
  });

  it("never mistakes phone numbers or amounts for a reference", () => {
    expect(extractReference("sent 5000.00 to 0911223344 at 12:00")).toBeNull();
  });

  it("refuses to guess between two references", () => {
    expect(extractReference("DE12ABC345 and DE98XYZ765")).toBeNull();
  });
});

describe("money", () => {
  it("reads what people type", () => {
    expect(centimes("5000")).toBe("500000");
    expect(centimes("5,000.5")).toBe("500050");
    expect(centimes("0.01")).toBe("1");
    expect(centimes("0")).toBeNull();
    expect(centimes("12.345")).toBeNull();
    expect(centimes("-5")).toBeNull();
  });

  it("shows centimes as birr", () => {
    expect(birr({ minor: "499963", currency: "ETB" })).toBe("4,999.63");
  });

  it("normalises Telebirr numbers", () => {
    expect(telebirr("0911 223 344")).toBe("telebirr:0911223344");
    expect(telebirr("+251911223344")).toBe("telebirr:0911223344");
    expect(telebirr("0711223344")).toBeNull();
  });
});
