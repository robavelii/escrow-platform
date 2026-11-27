"use client";

import { type FormEvent, useState } from "react";
import { useMe } from "@/app/providers";
import { problemMessage, useI18n } from "@/i18n/I18n";
import { api, idempotent, unwrap } from "@/lib/api";
import { useInstall } from "@/lib/install";
import { usePush } from "@/lib/push";
import { inTelegram } from "@/lib/telegram";
import { initials, localPhone } from "@/lib/people";

/** Who is signed in, the name others see, the language, and signing out (docs/REDESIGN.md, C1). */
export default function Profile() {
  const { t, language, toggle } = useI18n();
  const { me, setMe, signOut } = useMe();
  const install = useInstall();
  const push = usePush(language);
  const telegram = inTelegram();
  const [editing, setEditing] = useState(false);
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState<string>();

  const save = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const name = String(new FormData(event.currentTarget).get("name") ?? "").trim();
    setBusy(true);
    setFailure(undefined);
    try {
      setMe(
        await unwrap(
          api.PUT("/v1/me/profile", { params: { header: idempotent() }, body: name ? { displayName: name } : {} }),
        ),
      );
      setEditing(false);
    } catch (e) {
      setFailure(problemMessage(t, e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <main className="page">
      <h1>{t.profile}</h1>
      <section className="card">
        {editing ? (
          <form onSubmit={save} noValidate>
            <label className="field">
              <span>{t.yourName}</span>
              <input name="name" defaultValue={me?.displayName ?? ""} maxLength={40} autoComplete="name" placeholder={t.namePlaceholder} autoFocus />
            </label>
            {failure && <p className="error" role="alert">{failure}</p>}
            <div className="row">
              <button className="primary" type="submit" disabled={busy}>{busy ? "…" : t.save}</button>
              <button type="button" onClick={() => setEditing(false)}>{t.cancel}</button>
            </div>
          </form>
        ) : (
          <div className="identity">
            <span className="avatar large" aria-hidden="true">{initials(me?.displayName) ?? "?"}</span>
            <div>
              <strong>{me?.displayName ?? t.noName}</strong>
              <span>{localPhone(me?.phoneNumber) ?? t.loading}</span>
              <small className="muted">{t.verifiedBySms}</small>
            </div>
            <button className="link" onClick={() => setEditing(true)}>{t.edit}</button>
          </div>
        )}
      </section>
      <p className="muted">{t.nameHint}</p>

      <section className="card settings">
        <div>
          <span>{t.languageLabel}</span>
          <span className="seg" role="group" aria-label={t.languageLabel}>
            <button aria-pressed={language === "en"} onClick={() => language !== "en" && toggle()}>English</button>
            <button aria-pressed={language === "am"} onClick={() => language !== "am" && toggle()}>አማርኛ</button>
          </span>
        </div>
        {/* In Telegram the bot sends deal notifications, and the app is not installed: it lives in Telegram. */}
        {!telegram && (push.kind !== "unsupported" || install.kind === "ios") && (
          <label>
            <span className="stacked">
              <span>{t.notify.label}</span>
              <small className="muted">
                {push.kind === "blocked" ? t.notify.blocked : push.kind === "unsupported" ? t.notify.iosInstall : t.notify.hint}
              </small>
            </span>
            {(push.kind === "on" || push.kind === "off") && (
              <input type="checkbox" role="switch" className="switch" checked={push.kind === "on"} disabled={push.busy} onChange={push.toggle} />
            )}
          </label>
        )}
        {!telegram && (
        <div>
          <span className="stacked">
            <span>{t.install.label}</span>
            <small className="muted">
              {install.kind === "installed" ? t.install.installed : install.kind === "ios" ? t.install.ios : install.kind === "unavailable" ? t.install.browserMenu : t.install.notInstalled}
            </small>
          </span>
          {install.kind === "prompt" && <button onClick={install.install}>{t.install.button}</button>}
        </div>
        )}
      </section>

      <div className="stack">
        <button className="danger" onClick={signOut}>{t.signOut}</button>
      </div>
    </main>
  );
}
