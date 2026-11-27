// The app shell (pages, scripts, styles, icons) is cached so the app opens on a bad connection. API calls (/v1) and
// sign-in are never cached or served from the cache: money state is always live.
const CACHE = "escrow-shell-v2";
// Every page of the app, so an installed app opens on any of them without a connection.
const SHELL = ["/", "/offers/new/", "/join/", "/profile/", "/escrow/", "/manifest.webmanifest", "/icon.svg", "/icon-192.png"];

self.addEventListener("install", (event) => {
  event.waitUntil(caches.open(CACHE).then((cache) => cache.addAll(SHELL)));
  self.skipWaiting();
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches.keys().then((keys) => Promise.all(keys.filter((k) => k !== CACHE).map((k) => caches.delete(k)))).then(() => self.clients.claim()),
  );
});

self.addEventListener("fetch", (event) => {
  const url = new URL(event.request.url);
  if (event.request.method !== "GET" || url.origin !== self.location.origin) return;
  if (url.pathname.startsWith("/v1/") || url.pathname.startsWith("/callback")) return;
  // Network first, so a new release shows at once; the cache only covers being offline.
  event.respondWith(
    fetch(event.request)
      .then((response) => {
        if (response.ok) {
          const copy = response.clone();
          caches.open(CACHE).then((cache) => cache.put(event.request, copy));
        }
        return response;
      })
      .catch(() =>
        // Offline: the cached page, whatever its query (/escrow/?id=…), else the home page.
        caches.match(event.request, { ignoreSearch: event.request.mode === "navigate" }).then((hit) => hit ?? caches.match("/")),
      ),
  );
});

// Deal notifications (docs/REDESIGN.md, C5): the server sends {title, body, url}, encrypted to this browser.
self.addEventListener("push", (event) => {
  let message = { title: "Escrow", body: "", url: "/" };
  try {
    message = { ...message, ...event.data.json() };
  } catch {
    // A message we cannot read still says something happened.
  }
  event.waitUntil(
    self.registration.showNotification(message.title, {
      body: message.body,
      icon: "/icon-192.png",
      badge: "/icon-maskable-192.png",
      data: { url: message.url },
      tag: message.url,
      renotify: true,
    }),
  );
});

// Opening a notification shows its deal, in the app if it is open.
self.addEventListener("notificationclick", (event) => {
  event.notification.close();
  const url = new URL(event.notification.data?.url ?? "/", self.location.origin);
  if (url.origin !== self.location.origin) return;
  event.waitUntil(
    self.clients.matchAll({ type: "window", includeUncontrolled: true }).then((windows) => {
      const open = windows.find((w) => new URL(w.url).origin === url.origin);
      return open ? open.navigate(url.href).then((w) => w?.focus()) : self.clients.openWindow(url.href);
    }),
  );
});
