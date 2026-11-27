-- Customers who sign in from the Telegram Mini App (docs/IDENTITY.md, "Telegram sign-in"): their Telegram user id, for
-- the bot to message them, and the name on their Telegram account, shown to the other side when they chose none here.
-- Both are copied from the person's latest token, like phone_number.
--
-- telegram_id is not unique: the same Telegram account under another realm (a staging reset) is another user.

ALTER TABLE user_profiles
    ADD COLUMN telegram_id   bigint CHECK (telegram_id > 0),
    ADD COLUMN telegram_name text   CHECK (length(telegram_name) BETWEEN 1 AND 129);

CREATE INDEX user_profiles_telegram_id ON user_profiles (telegram_id) WHERE telegram_id IS NOT NULL;
