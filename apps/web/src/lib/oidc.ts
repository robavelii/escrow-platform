import { UserManager, WebStorageStateStore } from "oidc-client-ts";
import { config } from "./config";

let manager: UserManager | undefined;

/**
 * Keycloak sign-in for customers: code flow with PKCE, client `escrow-web`. How the customer proves who they are
 * (today a password; phone OTP with roadmap 4.1 part 2) is Keycloak's business, not this app's. Created on first use:
 * the static build renders without a window.
 */
export function users(): UserManager {
  manager ??= new UserManager({
    authority: config.authority,
    client_id: config.clientId,
    redirect_uri: `${window.location.origin}/callback/`,
    post_logout_redirect_uri: `${window.location.origin}/`,
    response_type: "code",
    scope: "openid",
    automaticSilentRenew: true,
    userStore: new WebStorageStateStore({ store: window.sessionStorage }),
  });
  return manager;
}

export async function accessToken(): Promise<string | null> {
  const user = await users().getUser();
  return user && !user.expired ? user.access_token : null;
}
