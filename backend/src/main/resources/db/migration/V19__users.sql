-- People who sign in (roadmap 4.1). A user is created the first time a valid token for them reaches the API, keyed by
-- the token's issuer and subject; everything else about them (phone, KYC) is added by later migrations.
--
-- Enforced here, independent of application code:
--   1. One user per (issuer, subject), ever.
--   2. Rows are never changed or deleted: an id, once given to a person, is theirs for good.

CREATE TABLE users (
    id         uuid PRIMARY KEY,
    issuer     text        NOT NULL CHECK (length(issuer) BETWEEN 1 AND 500),
    subject    text        NOT NULL CHECK (length(subject) BETWEEN 1 AND 255),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (issuer, subject)
);

CREATE TRIGGER users_append_only
    BEFORE UPDATE OR DELETE ON users
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER users_no_truncate
    BEFORE TRUNCATE ON users
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
