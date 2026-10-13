-- Continuous wallet reconciliation (DEVICE_GATEWAY_PLAN §5): the observed balance of each Telebirr wallet is compared
-- with the ledger. A shortfall, or a balance nobody has observed recently, pauses payouts and verify-only funding and
-- raises an alert.
--
-- Enforced here, independent of application code:
--   1. Observations and reconciliation results are append-only.
--   2. A reconciliation's status follows from its numbers: the database recomputes it, so a result can never call a
--      shortfall a match.
--   3. An alert is acknowledged once, by someone, and never deleted. At most one alert per kind and subject is open.

-- Pausing verify-only funding: a verified reference alone no longer funds an escrow; every such claim goes to review.
-- Like every flag, turning it on is one person's (or the system's) call, turning it off needs a second operator.
INSERT INTO system_flags (key, enabled, safe_value, reason, updated_by) VALUES
    ('verify_only_funding_paused', false, true, 'initial', 'system:migration');

-- Alerts -------------------------------------------------------------------------------------------------------------

CREATE TABLE ops_alerts (
    id              uuid PRIMARY KEY,
    kind            text        NOT NULL CHECK (kind ~ '^[A-Z][A-Z_]*$'),
    subject         text        NOT NULL CHECK (length(subject) BETWEEN 1 AND 200),
    severity        text        NOT NULL CHECK (severity IN ('WARNING', 'CRITICAL')),
    message         text        NOT NULL CHECK (length(message) BETWEEN 1 AND 2000),
    details         jsonb       NOT NULL DEFAULT '{}',
    raised_at       timestamptz NOT NULL DEFAULT now(),
    last_seen_at    timestamptz NOT NULL DEFAULT now(),
    occurrences     integer     NOT NULL DEFAULT 1 CHECK (occurrences > 0),
    acknowledged_by text,
    acknowledged_at timestamptz,
    note            text,
    CONSTRAINT ops_alerts_acknowledged_once CHECK ((acknowledged_by IS NULL) = (acknowledged_at IS NULL))
);

CREATE UNIQUE INDEX ops_alerts_one_open_idx ON ops_alerts (kind, subject) WHERE acknowledged_at IS NULL;

CREATE FUNCTION ops_alerts_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'alerts are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF (NEW.id, NEW.kind, NEW.subject, NEW.raised_at) IS DISTINCT FROM (OLD.id, OLD.kind, OLD.subject, OLD.raised_at) THEN
        RAISE EXCEPTION 'an alert''s identity is immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.acknowledged_at IS NOT NULL THEN
        RAISE EXCEPTION 'alert % is already acknowledged', OLD.id USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NEW.acknowledged_by IS NOT NULL THEN
        NEW.acknowledged_at := now();
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER ops_alerts_guard
    BEFORE UPDATE OR DELETE ON ops_alerts
    FOR EACH ROW EXECUTE FUNCTION ops_alerts_guard();
CREATE TRIGGER ops_alerts_no_truncate
    BEFORE TRUNCATE ON ops_alerts
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

-- Balance observations -------------------------------------------------------------------------------------------------

-- What a wallet's balance was at a moment, by whom it was seen: the device (a USSD balance check or the balance in a
-- Telebirr SMS) or an operator reading the phone.
CREATE TABLE wallet_balance_observations (
    id          uuid PRIMARY KEY,
    wallet      text        NOT NULL CHECK (wallet ~ '^[a-z0-9][a-z0-9_-]*$'),
    balance     bigint      NOT NULL CHECK (balance >= 0),
    observed_at timestamptz NOT NULL,
    source      text        NOT NULL CHECK (source IN ('DEVICE_USSD', 'DEVICE_SMS', 'OPERATOR')),
    observed_by text        NOT NULL CHECK (length(observed_by) BETWEEN 1 AND 200),
    recorded_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX wallet_balance_observations_latest_idx ON wallet_balance_observations (wallet, observed_at DESC);

CREATE TRIGGER wallet_balance_observations_append_only
    BEFORE UPDATE OR DELETE ON wallet_balance_observations
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER wallet_balance_observations_no_truncate
    BEFORE TRUNCATE ON wallet_balance_observations
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

-- Reconciliation results ---------------------------------------------------------------------------------------------

-- At the observation's moment the ledger says the wallet holds [ledger_cash], of which [in_flight] has been handed to
-- payouts whose outcome is not yet recorded. The wallet must therefore hold between ledger_cash - in_flight and
-- ledger_cash. Less is a SHORTFALL (money is missing); more is a SURPLUS (a deposit not yet recorded). STALE: no
-- observation recent enough to reconcile against.
CREATE TABLE wallet_reconciliations (
    id             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    wallet         text        NOT NULL CHECK (wallet ~ '^[a-z0-9][a-z0-9_-]*$'),
    trigger        text        NOT NULL CHECK (trigger IN ('SCHEDULE', 'OBSERVATION', 'PAYOUT')),
    status         text        NOT NULL CHECK (status IN ('MATCHED', 'SHORTFALL', 'SURPLUS', 'STALE')),
    observation_id uuid REFERENCES wallet_balance_observations (id),
    observed       bigint,
    ledger_cash    bigint,
    in_flight      bigint CHECK (in_flight >= 0),
    difference     bigint,
    run_at         timestamptz NOT NULL,
    CONSTRAINT wallet_reconciliations_consistent CHECK (
        CASE
            WHEN status = 'STALE' THEN observed IS NULL AND ledger_cash IS NULL AND in_flight IS NULL AND difference IS NULL
            ELSE observation_id IS NOT NULL AND observed IS NOT NULL AND ledger_cash IS NOT NULL AND in_flight IS NOT NULL
                AND status = CASE
                                 WHEN observed < ledger_cash - in_flight THEN 'SHORTFALL'
                                 WHEN observed > ledger_cash THEN 'SURPLUS'
                                 ELSE 'MATCHED' END
                AND difference = CASE
                                     WHEN observed < ledger_cash - in_flight THEN observed - (ledger_cash - in_flight)
                                     WHEN observed > ledger_cash THEN observed - ledger_cash
                                     ELSE 0 END
        END)
);

CREATE INDEX wallet_reconciliations_wallet_idx ON wallet_reconciliations (wallet, id DESC);

CREATE TRIGGER wallet_reconciliations_append_only
    BEFORE UPDATE OR DELETE ON wallet_reconciliations
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER wallet_reconciliations_no_truncate
    BEFORE TRUNCATE ON wallet_reconciliations
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
