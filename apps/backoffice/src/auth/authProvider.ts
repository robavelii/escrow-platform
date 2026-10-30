import type { AuthProvider } from "@refinedev/core";
import { ApiProblem, actorOf, api, unwrap } from "../api/client";
import { users } from "./oidc";

export interface OperatorIdentity {
  id: string;
  actor: string;
  name: string;
  mfa: boolean;
}

export const authProvider: AuthProvider = {
  login: async () => {
    await users.signinRedirect();
    return { success: true };
  },
  logout: async () => {
    await users.removeUser();
    await users.signoutRedirect().catch(() => undefined);
    return { success: true, redirectTo: "/login" };
  },
  check: async () => {
    const user = await users.getUser();
    return user && !user.expired ? { authenticated: true } : { authenticated: false, redirectTo: "/login", logout: true };
  },
  getIdentity: async (): Promise<OperatorIdentity> => {
    const me = await unwrap(api.GET("/admin/v1/me"));
    const user = await users.getUser();
    const name = me.username ?? (user?.profile.preferred_username as string | undefined) ?? me.userId;
    return { id: me.userId, actor: actorOf(me.userId), name, mfa: me.mfa };
  },
  onError: async (error) => {
    if (error instanceof ApiProblem && error.status === 401) return { logout: true, redirectTo: "/login", error };
    return {};
  },
};
