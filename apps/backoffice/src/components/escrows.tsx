import { Typography } from "antd";
import { Link } from "react-router";
import { api, unwrap } from "../api/client";

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/** A link to an escrow, labelled with its reference (the full id where a list has none). */
export function EscrowLink({ id, reference }: { id: string; reference?: string }) {
  return (
    <Link to={`/escrows/${id}`}>
      <Typography.Text code>{reference ?? id}</Typography.Text>
    </Link>
  );
}

/**
 * The escrow id an operator means by [typed]: a full id as it is, or a reference (`ESC-7K3Q-X9MZ`, typed any way),
 * looked up. Refuses anything that does not name exactly one escrow, so a typo never funds the wrong one.
 */
export async function escrowIdOf(typed: string): Promise<string> {
  const text = typed.trim();
  if (UUID.test(text)) return text;
  const { items } = await unwrap(api.GET("/admin/v1/escrows", { params: { query: { q: text, limit: 20 } } }));
  const code = referenceCode(text);
  const match = items.filter((item) => referenceCode(item.reference) === code);
  const [only, ...others] = match;
  if (!only || others.length) throw new Error(`No single escrow has the reference "${text}". Check it, or paste the full ID.`);
  return only.escrowId;
}

/** The 8 characters of a reference, read as the backend reads them: any case, dashes or not, I and L as 1, O as 0. */
export function referenceCode(typed: string): string {
  let code = typed.toUpperCase().replace(/[^0-9A-Z]/g, "");
  if (code.length === 11 && code.startsWith("ESC")) code = code.slice(3);
  return code.replace(/[IL]/g, "1").replace(/O/g, "0");
}
