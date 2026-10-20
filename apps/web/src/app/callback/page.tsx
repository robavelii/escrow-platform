"use client";

import { useRouter } from "next/navigation";
import { useEffect, useRef, useState } from "react";
import { useI18n } from "@/i18n/I18n";
import { users } from "@/lib/oidc";

/** Where Keycloak sends the customer back with the authorization code; then on to where they were going. */
export default function Callback() {
  const { t } = useI18n();
  const router = useRouter();
  const [failed, setFailed] = useState(false);
  const once = useRef(false);
  useEffect(() => {
    if (once.current) return;
    once.current = true;
    users()
      .signinRedirectCallback()
      .then((user) => {
        const back = typeof user.state === "string" && user.state.startsWith("/") && !user.state.startsWith("//") ? user.state : "/";
        router.replace(back);
      })
      .catch(() => setFailed(true));
  }, [router]);
  return (
    <main className="page">
      {failed ? (
        <>
          <p className="error">{t.somethingWrong}</p>
          <a href="/">{t.retry}</a>
        </>
      ) : (
        <p className="muted">{t.signingIn}</p>
      )}
    </main>
  );
}
