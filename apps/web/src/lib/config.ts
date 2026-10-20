/** Build-time settings (`NEXT_PUBLIC_*`). The defaults are the local stack: Keycloak on 8180, docs/IDENTITY.md. */
export const config = {
  authority: process.env.NEXT_PUBLIC_OIDC_AUTHORITY ?? "http://localhost:8180/realms/escrow",
  clientId: process.env.NEXT_PUBLIC_OIDC_CLIENT_ID ?? "escrow-web",
  /** Empty: core-api is on this origin. */
  apiBase: process.env.NEXT_PUBLIC_API_BASE ?? "",
};
