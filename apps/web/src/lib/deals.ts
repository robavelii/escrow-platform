import type { Escrow } from "@/lib/api";

export type Todo = "ACCEPT" | "FUND" | "MARK_DELIVERED" | "CONFIRM_RECEIPT";

/** What [escrow] needs from the caller now, if anything. A buyer may confirm early, but before delivery it is not their turn. */
export function todo(escrow: Escrow): Todo | undefined {
  if (escrow.actions.includes("ACCEPT")) return "ACCEPT";
  if (escrow.actions.includes("FUND")) return "FUND";
  if (escrow.actions.includes("MARK_DELIVERED")) return "MARK_DELIVERED";
  if (escrow.actions.includes("CONFIRM_RECEIPT") && escrow.state === "DELIVERED") return "CONFIRM_RECEIPT";
  return undefined;
}
