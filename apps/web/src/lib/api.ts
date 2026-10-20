import createClient, { type Middleware } from "openapi-fetch";
import { config } from "./config";
import type { components, paths } from "./core";
import { accessToken } from "./oidc";

export type Schemas = components["schemas"];
export type Escrow = Schemas["Escrow"];

/** An RFC 9457 problem from core-api; `type` is the part after `urn:escrow:problem:`. */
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

export function coreClient(token: () => Promise<string | null> = accessToken, baseUrl = config.apiBase) {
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

export const api = coreClient();

/** One Idempotency-Key per customer action: a double tap on a slow connection is still one action. */
export const idempotent = () => ({ "Idempotency-Key": crypto.randomUUID() });

export async function unwrap<T>(call: Promise<{ data?: T; error?: unknown; response: Response }>): Promise<T> {
  const { data, error, response } = await call;
  if (response.ok && data !== undefined) return data;
  const problem = (error ?? {}) as Partial<Schemas["Problem"]>;
  throw new ApiProblem(
    response.status,
    problem.type?.replace("urn:escrow:problem:", "") ?? `http-${response.status}`,
    problem.detail ?? response.statusText,
  );
}
