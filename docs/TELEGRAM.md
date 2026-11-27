# Telegram: the bot and the Mini App (roadmap 4.6 part 2)

The Escrow bot opens the customer web app inside Telegram as a Mini App, and tells Telegram customers what changed in their deals. Sign-in inside the Mini App is Telegram's alone (docs/IDENTITY.md, "Telegram sign-in").

## What it does

| Update | What happens |
|---|---|
| `/start` in a private chat | The person is recorded (`telegram_chats`, V29) with the language their Telegram app reports (Amharic if it starts with `am`, else English), and the bot answers with a button that opens the Mini App. |
| `/start <invite code>` (a `t.me/<bot>?start=K7QXM-2M9PA` link) | The same, and the button opens that invite (`/join/?code=…`). Anything that is not an invite code is ignored. |
| The person blocks or unblocks the bot (`my_chat_member`) | `stopped_at` is set or cleared. |
| Anything else, or anything in a group | Acknowledged and ignored. |

**Deal notifications.** After each committed escrow transition, each party who did not cause it and who signed in with Telegram (`user_profiles.telegram_id`, V28) gets the same short text as Web Push sends, in their language from `/start`, with an "Open the deal" button. Only people who have started the bot, and not blocked it since, are messaged: a bot cannot message anyone else. A 403 from Telegram marks the chat stopped.

**At start** the backend points Telegram at the webhook (`setWebhook`, with the secret and `allowed_updates` message and my_chat_member), sets the chat's menu button to open the Mini App, and sets the `/start` command. Set `telegram.bot.register=false` on any extra deployable so only one does this.

## Settings (backend)

All three are needed; without any of them the bot is off, the webhook answers 404 and nothing is sent.

| Variable | |
|---|---|
| `TELEGRAM_BOT_TOKEN` | From @BotFather. The same bot as Keycloak's `TELEGRAM_BOT_TOKEN`: launch data is signed for it. Never logged: API calls log the method and status only. |
| `TELEGRAM_WEBHOOK_SECRET` | 16 or more random characters (`openssl rand -hex 24`). Telegram sends it as `X-Telegram-Bot-Api-Secret-Token` with every update; requests without it get 401. |
| `TELEGRAM_APP_URL` | The customer web app, `https://…`. The webhook is `<app url>/telegram/webhook`, so Caddy must route that path to the backend (escrow.caddy does). |

## Setting up a bot

1. In Telegram, @BotFather → `/newbot`; note the token.
2. @BotFather → `/newapp` (or Bot Settings → Configure Mini App): the web app URL, so `t.me/<bot>/<app>?startapp=<invite code>` links also work.
3. Put the token in the backend's and Keycloak's environment, with the webhook secret and app URL in the backend's, and restart both. The backend registers the webhook and menu button itself. On staging, `infra/staging/set-telegram-bot.sh` does all of this: it asks for the token without echoing it and generates the secret on the server.
