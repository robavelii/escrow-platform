import { UserManager, WebStorageStateStore } from "oidc-client-ts";
import { config } from "../config";

/**
 * Keycloak sign-in for operators: authorization code with PKCE, client `escrow-backoffice` (docs/IDENTITY.md). The
 * realm requires a second factor; tokens without one are refused by admin-api with `mfa-required`. Tokens live in
 * sessionStorage, so closing the tab signs the operator out of the console.
 */
export const users = new UserManager({
  authority: config.authority,
  client_id: config.clientId,
  redirect_uri: `${window.location.origin}/callback`,
  post_logout_redirect_uri: `${window.location.origin}/login`,
  response_type: "code",
  scope: "openid",
  automaticSilentRenew: true,
  userStore: new WebStorageStateStore({ store: window.sessionStorage }),
});

/** The current access token, or null when the operator is signed out or the token has expired. */
export async function accessToken(): Promise<string | null> {
  const user = await users.getUser();
  return user && !user.expired ? user.access_token : null;
}
