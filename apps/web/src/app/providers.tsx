"use client";

import type { User } from "oidc-client-ts";
import { usePathname } from "next/navigation";
import { type ReactNode, useEffect, useState } from "react";
import { I18nProvider, useI18n } from "@/i18n/I18n";
import { users } from "@/lib/oidc";

export function Providers({ children }: { children: ReactNode }) {
  useEffect(() => {
    // The app shell works offline; core-api calls never go through the cache (public/sw.js).
    if ("serviceWorker" in navigator && process.env.NODE_ENV === "production") {
      navigator.serviceWorker.register("/sw.js").catch(() => undefined);
    }
  }, []);
  return (
    <I18nProvider>
      <SignedIn>{children}</SignedIn>
    </I18nProvider>
  );
}

/** Everything but the sign-in callback needs a signed-in customer. */
function SignedIn({ children }: { children: ReactNode }) {
  const { t, toggle, language } = useI18n();
  const path = usePathname();
  const [user, setUser] = useState<User | null | undefined>(undefined);
  useEffect(() => {
    if (path.startsWith("/callback")) return;
    users()
      .getUser()
      .then((u) => setUser(u && !u.expired ? u : null))
      .catch(() => setUser(null));
  }, [path]);

  if (path.startsWith("/callback")) return <>{children}</>;
  if (user === undefined) return <main className="page"><p className="muted">{t.loading}</p></main>;
  if (user === null) {
    return (
      <main className="page welcome">
        <button className="link lang" onClick={toggle}>{t.language}</button>
        <h1>{t.appName}</h1>
        <p>{t.tagline}</p>
        <button className="primary" onClick={() => users().signinRedirect({ state: window.location.pathname + window.location.search, ui_locales: language })}>
          {t.signIn}
        </button>
      </main>
    );
  }
  return (
    <>
      <header className="bar">
        <a href="/" className="brand">{t.appName}</a>
        <span>
          <button className="link" onClick={toggle}>{t.language}</button>
          <button className="link" onClick={() => users().signoutRedirect().catch(() => users().removeUser().then(() => setUser(null)))}>
            {t.signOut}
          </button>
        </span>
      </header>
      {children}
    </>
  );
}
