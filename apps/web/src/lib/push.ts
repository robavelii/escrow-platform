"use client";

import { useCallback, useEffect, useState } from "react";
import type { Language } from "@/i18n/I18n";
import { api, ApiProblem, idempotent, unwrap } from "@/lib/api";

export type Push =
  /** This browser cannot receive pushes, or the server sends none. */
  | { kind: "unsupported" }
  /** The person refused notifications to this site: only the browser's settings can undo that. */
  | { kind: "blocked" }
  | { kind: "off" | "on"; busy: boolean; toggle: () => Promise<void> };

/** The server's key as `PushManager.subscribe` takes it. */
function keyBytes(base64url: string): Uint8Array {
  const raw = atob(base64url.replace(/-/g, "+").replace(/_/g, "/") + "===".slice((base64url.length + 3) % 4));
  return Uint8Array.from(raw, (c) => c.charCodeAt(0));
}

/** Deal notifications in this browser (docs/REDESIGN.md, C5): whether they are on, and a switch. */
export function usePush(language: Language): Push {
  const supported = typeof window !== "undefined" && "serviceWorker" in navigator && "PushManager" in window && "Notification" in window;
  const [key, setKey] = useState<string | null | undefined>(undefined);
  const [on, setOn] = useState(false);
  const [busy, setBusy] = useState(false);
  const [permission, setPermission] = useState(() => (supported ? Notification.permission : "default"));

  useEffect(() => {
    if (!supported) return;
    unwrap(api.GET("/v1/push/key")).then(
      (k) => setKey(k.publicKey),
      (e: unknown) => setKey(e instanceof ApiProblem && e.status === 404 ? null : undefined),
    );
    navigator.serviceWorker.ready
      .then((registration) => registration.pushManager.getSubscription())
      .then((subscription) => setOn(!!subscription && Notification.permission === "granted"), () => undefined);
  }, [supported]);

  // Notifications are written in the language the browser subscribed with: a change of language is passed on.
  useEffect(() => {
    if (!on || !key) return;
    navigator.serviceWorker.ready
      .then((registration) => registration.pushManager.getSubscription())
      .then((subscription) => {
        const json = subscription?.toJSON();
        if (!subscription || !json?.keys?.p256dh || !json.keys.auth) return;
        return unwrap(
          api.PUT("/v1/me/push-subscription", {
            params: { header: idempotent() },
            body: { endpoint: subscription.endpoint, keys: { p256dh: json.keys.p256dh, auth: json.keys.auth }, language },
          }),
        );
      })
      .catch(() => undefined);
  }, [language, on, key]);

  const toggle = useCallback(async () => {
    if (!key) return;
    setBusy(true);
    try {
      const registration = await navigator.serviceWorker.ready;
      const existing = await registration.pushManager.getSubscription();
      if (on && existing) {
        await unwrap(api.DELETE("/v1/me/push-subscription", { params: { header: idempotent(), query: { endpoint: existing.endpoint } } }));
        await existing.unsubscribe();
        setOn(false);
        return;
      }
      const granted = await Notification.requestPermission();
      setPermission(granted);
      if (granted !== "granted") return;
      const subscription =
        existing ?? (await registration.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: keyBytes(key) as BufferSource }));
      const json = subscription.toJSON();
      await unwrap(
        api.PUT("/v1/me/push-subscription", {
          params: { header: idempotent() },
          body: { endpoint: subscription.endpoint, keys: { p256dh: json.keys!.p256dh!, auth: json.keys!.auth! }, language },
        }),
      );
      setOn(true);
    } finally {
      setBusy(false);
    }
  }, [key, on, language]);

  if (!supported || key === null) return { kind: "unsupported" };
  if (permission === "denied") return { kind: "blocked" };
  return { kind: on ? "on" : "off", busy: busy || key === undefined, toggle };
}
