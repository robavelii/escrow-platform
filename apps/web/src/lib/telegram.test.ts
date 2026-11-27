import { describe, expect, it } from "vitest";
import { type Host, landing, readLaunch, telegramHost } from "./telegram";

describe("Telegram launch data", () => {
  const initData = "query_id=AAH&user=%7B%22id%22%3A1%7D&auth_date=1795000000&start_param=K7QXM-2M9PA&hash=ab12";

  it("is read from the fragment Telegram opens the app with", () => {
    const hash = "#" + new URLSearchParams({ tgWebAppData: initData, tgWebAppVersion: "8.0", tgWebAppPlatform: "android" }).toString();
    expect(readLaunch(hash)).toEqual({ initData, startParam: "K7QXM-2M9PA" });
    const explicit = hash + "&tgWebAppStartParam=ABCDE-12345";
    expect(readLaunch(explicit)?.startParam).toBe("ABCDE-12345");
  });

  it("is absent outside Telegram", () => {
    expect(readLaunch("")).toBeNull();
    expect(readLaunch("#section")).toBeNull();
    expect(readLaunch("#tgWebAppVersion=8.0")).toBeNull();
  });

  it("lands on the invite it carries, and only on a real invite code", () => {
    expect(landing("K7QXM-2M9PA", "/")).toBe("/join/?code=K7QXM-2M9PA");
    expect(landing(null, "/escrow/?id=1")).toBe("/escrow/?id=1");
    expect(landing("https://evil.example", "/")).toBe("/");
    expect(landing("k7qxm-2m9pa", "/")).toBe("/");
  });
});

describe("Telegram client detection", () => {
  const top = (extra: Partial<Host> = {}): Host => {
    const w = { location: {}, document: { referrer: "" }, ...extra } as Host;
    return { ...w, parent: w, self: w, ...extra } as Host;
  };
  const framed = (ancestor: string | null, referrer = ""): Host => {
    const self = {};
    return {
      parent: {},
      self,
      location: ancestor === null ? {} : { ancestorOrigins: { length: 1, 0: ancestor } },
      document: { referrer },
    } as unknown as Host;
  };

  it("trusts the mobile and desktop apps' bridge", () => {
    expect(telegramHost(top({ TelegramWebviewProxy: { postEvent: () => undefined } }))).toBe(true);
    expect(telegramHost(top({ external: { notify: () => undefined } }))).toBe(true);
  });

  it("trusts Telegram Web's frame, and no one else's", () => {
    expect(telegramHost(framed("https://web.telegram.org"))).toBe(true);
    expect(telegramHost(framed("https://evil.example"))).toBe(false);
    expect(telegramHost(framed(null, "https://web.telegram.org/k/"))).toBe(true);
    expect(telegramHost(framed(null, "https://web.telegram.org.evil.example/"))).toBe(false);
    expect(telegramHost(framed(null, ""))).toBe(false);
  });

  it("ignores a page that something else navigated to, even inside a Telegram webview", () => {
    const proxy = { postEvent: () => undefined };
    expect(telegramHost(top({ TelegramWebviewProxy: proxy, document: { referrer: "https://evil.example/app" } }))).toBe(false);
    expect(telegramHost(top({ TelegramWebviewProxy: proxy, document: { referrer: "https://web.telegram.org/k/" } }))).toBe(true);
    expect(
      telegramHost(top({ TelegramWebviewProxy: proxy, location: { origin: "https://app.test" } as Host["location"], document: { referrer: "https://app.test/join/" } })),
    ).toBe(true);
  });

  it("ignores a link opened in an ordinary browser tab, whatever its fragment says", () => {
    expect(telegramHost(top())).toBe(false);
    expect(telegramHost(top({ external: {} }))).toBe(false);
  });
});
