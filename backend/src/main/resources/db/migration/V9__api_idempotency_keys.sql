-- Responses to mutating API requests, keyed by the client's Idempotency-Key, so a retried request gets the original
-- response instead of being executed again.
--
-- A row is written in the same transaction as the request's own effect, so the two commit together or not at all.
-- Only successful (2xx) responses are stored: a failed request had no effect and may simply be retried.
--
-- Enforced here, independent of application code:
--   1. One response per (scope, key). The scope is the authenticated caller, so keys never collide across callers.
--   2. A stored response never changes, and is deleted only after it has expired.

CREATE TABLE api_idempotency_keys (
    scope                 text        NOT NULL CHECK (length(scope) BETWEEN 1 AND 200),
    idempotency_key       text        NOT NULL CHECK (idempotency_key ~ '^[!-~]{1,255}$'),
    request_hash          char(64)    NOT NULL,
    response_status       integer     NOT NULL CHECK (response_status BETWEEN 200 AND 299),
    response_content_type text,
    response_body         bytea       NOT NULL,
    created_at            timestamptz NOT NULL DEFAULT now(),
    expires_at            timestamptz NOT NULL,
    PRIMARY KEY (scope, idempotency_key),
    CHECK (expires_at > created_at)
);

CREATE INDEX api_idempotency_keys_expiry_idx ON api_idempotency_keys (expires_at);

CREATE FUNCTION api_idempotency_keys_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        RAISE EXCEPTION 'a stored API response is immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.expires_at > now() THEN
        RAISE EXCEPTION 'idempotency key % has not expired', OLD.idempotency_key USING ERRCODE = 'insufficient_privilege';
    END IF;
    RETURN OLD;
END
$$;

CREATE TRIGGER api_idempotency_keys_guard
    BEFORE UPDATE OR DELETE ON api_idempotency_keys
    FOR EACH ROW EXECUTE FUNCTION api_idempotency_keys_guard();
CREATE TRIGGER api_idempotency_keys_no_truncate
    BEFORE TRUNCATE ON api_idempotency_keys
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
