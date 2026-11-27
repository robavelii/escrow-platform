/**
 * The app opened as a Telegram Mini App (docs/IDENTITY.md, "Telegram sign-in").
 *
 * Telegram opens the app with its launch data in the URL fragment: `#tgWebAppData=<initData>&tgWebAppVersion=…`. That
 * fragment is read once, at load, kept in this tab's session storage and removed from the address bar, so it is neither
 * bookmarked nor shared. The launch data signs in once (Keycloak refuses a second use), so it is handed out once too.
 *
 * The fragment alone proves nothing about where the page is: anyone can put their own launch data in a link and send it
 * to someone else, whose browser would then sign in to the sender's account (login CSRF). So it counts only where the
 * page really runs inside a Telegram client ({@link telegramHost}): its webview bridge is there, or the page is framed by
 * Telegram Web. A link opened in an ordinary browser tab is ignored, fragment and all.
 *
 * No script from telegram.org is loaded: the two messages the app sends Telegram (ready, expand) use the documented
 * event bridge directly.
 */

const FLAG = "telegram:in-mini-app";
const INIT_DATA = "telegram:init-data";
const START = "telegram:start-param";

/** An invite code as the backend issues it, e.g. `K7QXM-2M9PA`; anything else in `startapp` is ignored. */
const INVITE_CODE = /^[A-Z0-9]{5}-[A-Z0-9]{5}$/;

function storage(): Storage | null {
  try {
    return typeof window === "undefined" ? null : window.sessionStorage;
  } catch {
    return null;
  }
}

/** Reads Telegram's launch fragment, if any, from [location]. Exported for tests. */
export function readLaunch(hash: string): { initData: string; startParam: string | null } | null {
  if (!hash.startsWith("#")) return null;
  const params = new URLSearchParams(hash.slice(1));
  const initData = params.get("tgWebAppData");
  if (!initData) return null;
  const start = params.get("tgWebAppStartParam") ?? new URLSearchParams(initData).get("start_param");
  return { initData, startParam: start };
}

const TELEGRAM_WEB = "https://web.telegram.org";

/** What {@link telegramHost} looks at; a parameter so tests can describe each kind of client. */
export type Host = {
  TelegramWebviewProxy?: { postEvent?: unknown };
  external?: { notify?: unknown };
  parent: unknown;
  self: unknown;
  location: { ancestorOrigins?: { length: number; [index: number]: string } };
  document: { referrer: string };
};

/**
 * Whether the page runs inside a Telegram client: the mobile and desktop apps inject `TelegramWebviewProxy` (older
 * desktop builds `external.notify`); Telegram Web frames the app from web.telegram.org. Exported for tests.
 */
export function telegramHost(w: Host): boolean {
  // A Telegram client loads the Mini App directly (no referrer) or from Telegram Web. A page that navigated here from
  // somewhere else, even inside a Telegram webview (someone else's Mini App), is not a launch of this one.
  const referrer = origin(w.document.referrer);
  if (referrer !== null && referrer !== TELEGRAM_WEB && referrer !== ownOrigin(w)) return false;
  if (typeof w.TelegramWebviewProxy?.postEvent === "function") return true;
  if (typeof w.external?.notify === "function") return true;
  if (w.parent === w.self) return false;
  const ancestors = w.location.ancestorOrigins;
  if (ancestors && ancestors.length > 0) return ancestors[0] === TELEGRAM_WEB;
  return referrer === TELEGRAM_WEB;
}

/** The origin of [url], or null for an empty or unparseable one. */
function origin(url: string): string | null {
  if (!url) return null;
  try {
    return new URL(url).origin;
  } catch {
    return null;
  }
}

function ownOrigin(w: Host): string | null {
  return (w.location as { origin?: string }).origin ?? null;
}

/** Where to go after signing in from a launch: the invite it carries, else [fallback]. */
export function landing(startParam: string | null, fallback: string): string {
  return startParam && INVITE_CODE.test(startParam) ? `/join/?code=${encodeURIComponent(startParam)}` : fallback;
}

/** Sends one event to the Telegram client: mobile apps, Telegram Desktop, then Telegram Web (an iframe). */
function postEvent(eventType: string, eventData: unknown = {}): void {
  const w = window as unknown as {
    TelegramWebviewProxy?: { postEvent(type: string, data: string): void };
    external?: { notify?: (message: string) => void };
  };
  const message = JSON.stringify({ eventType, eventData });
  try {
    if (w.TelegramWebviewProxy?.postEvent) w.TelegramWebviewProxy.postEvent(eventType, JSON.stringify(eventData));
    else if (typeof w.external?.notify === "function") w.external.notify(message);
    else if (window.parent !== window) window.parent.postMessage(message, "https://web.telegram.org");
  } catch {
    // Not inside Telegram after all: nothing to tell.
  }
}

// At load, before any component: the fragment must be taken before routing or sign-in changes the URL.
if (typeof window !== "undefined") {
  const launch = readLaunch(window.location.hash);
  const store = storage();
  if (launch) {
    // Never left in the address bar, wherever it came from.
    history.replaceState(history.state, "", window.location.pathname + window.location.search);
  }
  if (launch && store && telegramHost(window as unknown as Host)) {
    store.setItem(FLAG, "1");
    store.setItem(INIT_DATA, launch.initData);
    if (launch.startParam) store.setItem(START, launch.startParam);
    else store.removeItem(START);
  }
  if (store?.getItem(FLAG)) {
    postEvent("web_app_ready");
    postEvent("web_app_expand");
  }
}

/** Whether this tab is the Telegram Mini App. */
export function inTelegram(): boolean {
  return storage()?.getItem(FLAG) === "1";
}

/** The launch data, once: it can sign in only once, so a second sign-in needs the Mini App reopened. */
export function takeInitData(): string | null {
  const store = storage();
  const data = store?.getItem(INIT_DATA) ?? null;
  store?.removeItem(INIT_DATA);
  return data;
}

/** The `startapp` value the Mini App was opened with, once. */
export function takeStartParam(): string | null {
  const store = storage();
  const start = store?.getItem(START) ?? null;
  store?.removeItem(START);
  return start;
}
