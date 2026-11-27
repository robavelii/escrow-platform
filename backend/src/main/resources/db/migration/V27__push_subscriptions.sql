-- Where to send a customer's deal notifications (docs/REDESIGN.md, C5): one Web Push subscription per browser they
-- turned notifications on in. The endpoint is a URL at their browser's push service; p256dh and auth are the keys a
-- message is encrypted to (RFC 8291). A subscription the push service reports gone is deleted.

CREATE TABLE push_subscriptions (
    id              uuid PRIMARY KEY,
    user_id         uuid        NOT NULL REFERENCES users (id),
    endpoint        text        NOT NULL UNIQUE CHECK (endpoint ~ '^https://' AND length(endpoint) <= 2000),
    p256dh          text        NOT NULL CHECK (p256dh ~ '^[A-Za-z0-9_-]{86,88}={0,2}$'),
    auth            text        NOT NULL CHECK (auth ~ '^[A-Za-z0-9_-]{22,24}={0,2}$'),
    language        text        NOT NULL CHECK (language IN ('en', 'am')),
    created_at      timestamptz NOT NULL DEFAULT now(),
    last_sent_at    timestamptz,
    failures        integer     NOT NULL DEFAULT 0 CHECK (failures >= 0)
);

CREATE INDEX push_subscriptions_user_idx ON push_subscriptions (user_id);
