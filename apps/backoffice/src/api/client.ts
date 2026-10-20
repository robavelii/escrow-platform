import createClient, { type Middleware } from "openapi-fetch";
import { accessToken } from "../auth/oidc";
import { config } from "../config";
import type { components, paths } from "./admin";

export type Schemas = components["schemas"];

/** An RFC 9457 problem from admin-api, with its `type` shortened to the part after `urn:escrow:problem:`. */
export class ApiProblem extends Error {
  constructor(
    readonly status: number,
    readonly type: string,
    detail: string,
  ) {
    super(detail);
    this.name = "ApiProblem";
  }
}

/** The admin-api client, typed from api/openapi/admin-api.yaml. Every request carries the operator's token. */
export function adminClient(token: () => Promise<string | null> = accessToken, baseUrl = config.apiBase) {
  const client = createClient<paths>({ baseUrl });
  const auth: Middleware = {
    async onRequest({ request }) {
      const bearer = await token();
      if (bearer) request.headers.set("Authorization", `Bearer ${bearer}`);
      return request;
    },
  };
  client.use(auth);
  return client;
}

export const api = adminClient();

/** A fresh Idempotency-Key for one operator action: every admin-api write requires one. */
export const idempotent = () => ({ "Idempotency-Key": crypto.randomUUID() });

/** The body of a successful response, or the problem as an [ApiProblem]. */
export async function unwrap<T>(call: Promise<{ data?: T; error?: unknown; response: Response }>): Promise<T> {
  const { data, error, response } = await call;
  if (response.ok && data !== undefined) return data;
  const problem = (error ?? {}) as Partial<Schemas["Problem"]>;
  const type = problem.type?.replace("urn:escrow:problem:", "") ?? `http-${response.status}`;
  throw new ApiProblem(response.status, type, problem.detail ?? (response.statusText || "Request failed"));
}

/** Centimes as "1,234.50 ETB". */
export function birr(money: Schemas["Money"] | undefined): string {
  if (!money) return "";
  const minor = BigInt(money.minor);
  const negative = minor < 0n;
  const abs = negative ? -minor : minor;
  const whole = (abs / 100n).toLocaleString("en-US");
  const cents = (abs % 100n).toString().padStart(2, "0");
  return `${negative ? "-" : ""}${whole}.${cents} ${money.currency}`;
}

/** Operators are recorded as `user:{id}` in approvals and the audit trail. */
export const actorOf = (userId: string) => `user:${userId}`;
