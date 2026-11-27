"use client";

import type { User } from "oidc-client-ts";
import { usePathname } from "next/navigation";
import { createContext, type ReactNode, useCallback, useContext, useEffect, useState } from "react";
import { I18nProvider, useI18n } from "@/i18n/I18n";
import { api, type Schemas, unwrap } from "@/lib/api";
import "@/lib/install";
import { users } from "@/lib/oidc";
import { inTelegram, landing, takeInitData, takeStartParam } from "@/lib/telegram";
import { initials } from "@/lib/people";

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

const MeContext = createContext<{ me?: Schemas["Me"]; setMe: (me: Schemas["Me"]) => void; signOut: () => void }>({
  setMe: () => undefined,
  signOut: () => undefined,
});

/** The signed-in customer, as /v1/me last said, for every page. */
export const useMe = () => useContext(MeContext);

/** Everything but the sign-in callback needs a signed-in customer. */
function SignedIn({ children }: { children: ReactNode }) {
  const { t, toggle, language } = useI18n();
  const path = usePathname();
  const [user, setUser] = useState<User | null | undefined>(undefined);
  const [me, setMe] = useState<Schemas["Me"]>();
  useEffect(() => {
    if (path.startsWith("/callback")) return;
    users()
      .getUser()
      .then((u) => setUser(u && !u.expired ? u : null))
      .catch(() => setUser(null));
  }, [path]);
  const signedIn = !!user;
  // In the Telegram Mini App there is no sign-in screen: Telegram's launch data signs in, once (lib/telegram.ts).
  const [telegramEnded, setTelegramEnded] = useState(false);
  useEffect(() => {
    if (user !== null || !inTelegram()) return;
    const initData = takeInitData();
    if (!initData) {
      setTelegramEnded(true);
      return;
    }
    users()
      .signinRedirect({
        state: landing(takeStartParam(), window.location.pathname + window.location.search),
        ui_locales: language,
        extraQueryParams: { tg_init_data: initData },
      })
      .catch(() => setTelegramEnded(true));
  }, [user, language]);
  useEffect(() => {
    if (signedIn) unwrap(api.GET("/v1/me")).then(setMe, () => undefined);
  }, [signedIn]);
  const signOut = useCallback(() => {
    users()
      .signoutRedirect()
      .catch(() => users().removeUser().then(() => setUser(null)));
  }, []);

  if (path.startsWith("/callback")) return <>{children}</>;
  if (user === undefined) return <main className="page"><p className="muted">{t.loading}</p></main>;
  if (user === null && inTelegram()) {
    return (
      <main className="page">
        <p className={telegramEnded ? "error" : "muted"}>{telegramEnded ? t.telegramReopen : t.signingIn}</p>
      </main>
    );
  }
  if (user === null) {
    return (
      <main className="welcome">
        <button className="link lang" onClick={toggle}>{t.language}</button>
        <span className="brand"><Mark />{t.appName}</span>
        <h1>{t.tagline}</h1>
        <ol className="steps">
          <li><b>1</b><span>{t.how.agree}</span></li>
          <li><b>2</b><span>{t.how.pay}</span></li>
          <li><b>3</b><span>{t.how.release}</span></li>
        </ol>
        <button
          className="primary"
          onClick={() => users().signinRedirect({ state: window.location.pathname + window.location.search, ui_locales: language })}
        >
          {t.signIn}
        </button>
        <p className="muted">{t.signInHint}</p>
      </main>
    );
  }
  const tab = (href: string) => (href === "/" ? path === "/" : path.startsWith(href.replace(/\/$/, ""))) ? ("page" as const) : undefined;
  return (
    <MeContext.Provider value={{ me, setMe, signOut }}>
      <header className="topbar">
        <a href="/" className="brand"><Mark />{t.appName}</a>
        <span className="actions">
          <button className="link" onClick={toggle}>{t.language}</button>
          <a href="/profile/" className="avatar" aria-label={t.profile}>
            {initials(me?.displayName) ?? <PersonIcon />}
          </a>
        </span>
      </header>
      {children}
      <nav className="tabs" aria-label={t.navigation}>
        <a href="/" aria-current={tab("/")}><ListIcon />{t.nav.deals}</a>
        <a href="/offers/new/" aria-current={tab("/offers/new/")}><PlusIcon />{t.nav.newOffer}</a>
        <a href="/join/" aria-current={tab("/join/")}><LinkIcon />{t.nav.join}</a>
        <a href="/profile/" aria-current={tab("/profile/")}><PersonIcon />{t.nav.profile}</a>
      </nav>
    </MeContext.Provider>
  );
}

function Mark() {
  return (
    <span className="mark" aria-hidden="true">
      <svg width="16" height="16" viewBox="0 0 16 16">
        <path d="M5 7.5V5.5a3 3 0 0 1 6 0v2" fill="none" stroke="#fff" strokeWidth="1.6" strokeLinecap="round" />
        <rect x="3" y="7" width="10" height="7.5" rx="1.6" fill="#fff" />
      </svg>
    </span>
  );
}

const icon = { fill: "none", stroke: "currentColor", strokeWidth: 2, strokeLinecap: "round", strokeLinejoin: "round" } as const;
const ListIcon = () => <svg viewBox="0 0 24 24" aria-hidden="true" {...icon}><path d="M4 7h16M4 12h16M4 17h10" /></svg>;
const PlusIcon = () => <svg viewBox="0 0 24 24" aria-hidden="true" {...icon}><circle cx="12" cy="12" r="9" /><path d="M12 8v8M8 12h8" /></svg>;
const LinkIcon = () => (
  <svg viewBox="0 0 24 24" aria-hidden="true" {...icon}>
    <path d="M10 14a4 4 0 0 0 5.7 0l3-3a4 4 0 0 0-5.7-5.7l-1 1" />
    <path d="M14 10a4 4 0 0 0-5.7 0l-3 3a4 4 0 0 0 5.7 5.7l1-1" />
  </svg>
);
const PersonIcon = () => (
  <svg viewBox="0 0 24 24" width="20" height="20" aria-hidden="true" {...icon}><circle cx="12" cy="8" r="4" /><path d="M4 21c1.5-4 4.5-6 8-6s6.5 2 8 6" /></svg>
);
