-- People who started the Escrow bot (docs/TELEGRAM.md). A bot can message only people who started
-- it, so deal notifications go to a Telegram customer only while they have a row here with no stopped_at; stopped_at is
-- set when they block the bot (or Telegram says it cannot reach them) and cleared when they start it again.
--
-- language is the one their Telegram app reported at /start: notifications are written in it.

CREATE TABLE telegram_chats (
    telegram_id bigint      PRIMARY KEY CHECK (telegram_id > 0),
    language    text        NOT NULL DEFAULT 'en' CHECK (language IN ('en', 'am')),
    started_at  timestamptz NOT NULL DEFAULT now(),
    stopped_at  timestamptz
);
