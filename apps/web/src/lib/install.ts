"use client";

import { useEffect, useState } from "react";

/** Chrome's install prompt, which it hands out once and only to a listener already in place. */
type InstallPrompt = Event & { prompt(): Promise<void>; userChoice: Promise<{ outcome: "accepted" | "dismissed" }> };

export type Install =
  | { kind: "installed" }
  | { kind: "prompt"; install: () => Promise<void> }
  /** iPhone and iPad have no prompt: the person adds the app from Safari's Share menu. */
  | { kind: "ios" }
  /** The browser can install it from its own menu, or cannot at all. */
  | { kind: "unavailable" };

let deferred: InstallPrompt | null = null;
const listeners = new Set<() => void>();
const changed = () => listeners.forEach((listener) => listener());

// Listening from the moment this module loads: the event fires once, often before any component has mounted.
if (typeof window !== "undefined") {
  window.addEventListener("beforeinstallprompt", (event) => {
    event.preventDefault();
    deferred = event as InstallPrompt;
    changed();
  });
  window.addEventListener("appinstalled", () => {
    deferred = null;
    changed();
  });
}

function current(): Install {
  const standalone =
    window.matchMedia?.("(display-mode: standalone)").matches || (navigator as Navigator & { standalone?: boolean }).standalone === true;
  if (standalone) return { kind: "installed" };
  if (deferred) {
    const prompt = deferred;
    return {
      kind: "prompt",
      install: async () => {
        await prompt.prompt();
        await prompt.userChoice;
        deferred = null;
        changed();
      },
    };
  }
  if (/iphone|ipad|ipod/i.test(navigator.userAgent)) return { kind: "ios" };
  return { kind: "unavailable" };
}

/** Whether this app is installed on the phone, and how to install it if not (docs/REDESIGN.md, C5). */
export function useInstall(): Install {
  const [state, setState] = useState<Install>({ kind: "unavailable" });
  useEffect(() => {
    const update = () => setState(current());
    update();
    listeners.add(update);
    return () => void listeners.delete(update);
  }, []);
  return state;
}
