/** Build-time settings (Vite `VITE_*` variables). The defaults are the local stack: Keycloak on 8180, docs/IDENTITY.md. */
export const config = {
  authority: import.meta.env.VITE_OIDC_AUTHORITY ?? "http://localhost:8180/realms/escrow",
  clientId: import.meta.env.VITE_OIDC_CLIENT_ID ?? "escrow-backoffice",
  /** Empty: admin-api is on this origin. */
  apiBase: import.meta.env.VITE_API_BASE ?? "",
};
