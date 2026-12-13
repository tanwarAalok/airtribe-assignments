-- Wallet ledger schema. Money is always whole paise in BIGINT.
-- Sign convention: a CREDIT increases an account's balance, a DEBIT decreases it.
-- Because every transfer's debits equal its credits, SUM(balance) over all accounts is always 0.

CREATE TABLE users (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name        TEXT        NOT NULL,
    email       TEXT        NOT NULL UNIQUE,
    phone       TEXT        NOT NULL UNIQUE,
    kyc_status  TEXT        NOT NULL DEFAULT 'PENDING'
                CHECK (kyc_status IN ('PENDING', 'VERIFIED', 'REJECTED')),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- User wallets and system accounts share one table so a ledger entry always points at "an account".
CREATE TABLE accounts (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id     BIGINT      REFERENCES users (id),
    kind        TEXT        NOT NULL
                CHECK (kind IN ('USER_WALLET', 'SYSTEM_CASH_IN', 'SYSTEM_CASH_OUT', 'SYSTEM_FEE_REVENUE')),
    name        TEXT        NOT NULL,
    currency    CHAR(3)     NOT NULL DEFAULT 'INR' CHECK (currency = 'INR'),
    balance     BIGINT      NOT NULL DEFAULT 0,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- a user wallet belongs to exactly one user; a system account belongs to nobody
    CONSTRAINT accounts_owner_matches_kind CHECK ((kind = 'USER_WALLET') = (user_id IS NOT NULL)),
    -- user wallets can never go negative; system accounts may
    CONSTRAINT accounts_wallet_not_negative CHECK (kind <> 'USER_WALLET' OR balance >= 0)
);
CREATE INDEX accounts_user_id_idx ON accounts (user_id);
CREATE UNIQUE INDEX accounts_one_per_system_kind ON accounts (kind) WHERE user_id IS NULL;

CREATE TABLE transfers (
    id                   BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    type                 TEXT        NOT NULL
                         CHECK (type IN ('TOPUP', 'PEER', 'WITHDRAWAL', 'FEE', 'REVERSAL')),
    status               TEXT        NOT NULL
                         CHECK (status IN ('POSTED', 'HELD', 'CANCELLED', 'REVERSED')),
    amount               BIGINT      NOT NULL CHECK (amount > 0),
    -- business-level source/destination; the ledger entries are the source of truth for money
    from_account_id      BIGINT      NOT NULL REFERENCES accounts (id),
    to_account_id        BIGINT      NOT NULL REFERENCES accounts (id),
    -- UNIQUE: a transfer can be reversed at most once
    reverses_transfer_id BIGINT      UNIQUE REFERENCES transfers (id),
    note                 TEXT,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (from_account_id <> to_account_id),
    CHECK ((type = 'REVERSAL') = (reverses_transfer_id IS NOT NULL))
);
CREATE INDEX transfers_from_created_idx ON transfers (from_account_id, created_at);
CREATE INDEX transfers_to_created_idx   ON transfers (to_account_id, created_at);
CREATE INDEX transfers_from_to_idx      ON transfers (from_account_id, to_account_id);
CREATE INDEX transfers_held_idx         ON transfers (created_at) WHERE status = 'HELD';

-- Positive amount + separate direction: a reader never has to remember which sign means what,
-- and CHECK (amount > 0) rules out zero/negative lines entirely.
CREATE TABLE ledger_entries (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transfer_id BIGINT      NOT NULL REFERENCES transfers (id),
    account_id  BIGINT      NOT NULL REFERENCES accounts (id),
    direction   TEXT        NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
    amount      BIGINT      NOT NULL CHECK (amount > 0),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ledger_entries_statement_idx ON ledger_entries (account_id, created_at DESC, id DESC);
CREATE INDEX ledger_entries_transfer_idx  ON ledger_entries (transfer_id);

-- Ledger entries are append-only.
CREATE FUNCTION ledger_entries_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'ledger_entries is append-only: % is not allowed', TG_OP
        USING ERRCODE = 'restrict_violation';
END $$;
CREATE TRIGGER ledger_entries_no_update_delete
    BEFORE UPDATE OR DELETE ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION ledger_entries_immutable();
CREATE TRIGGER ledger_entries_no_truncate
    BEFORE TRUNCATE ON ledger_entries
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_entries_immutable();

-- Every transfer must balance at COMMIT time (deferred, so all lines of a transfer can be inserted first).
CREATE FUNCTION ledger_entries_check_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    net BIGINT;
BEGIN
    SELECT COALESCE(SUM(CASE direction WHEN 'CREDIT' THEN amount ELSE -amount END), 0)
      INTO net
      FROM ledger_entries
     WHERE transfer_id = NEW.transfer_id;
    IF net <> 0 THEN
        RAISE EXCEPTION 'transfer % is unbalanced (credits - debits = %)', NEW.transfer_id, net
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER ledger_entries_balanced
    AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_entries_check_balanced();

-- Audit log of every status change. "Who" comes from SET LOCAL app.actor inside the transaction.
CREATE TABLE transfer_status_history (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transfer_id BIGINT      NOT NULL REFERENCES transfers (id),
    from_status TEXT,
    to_status   TEXT        NOT NULL,
    changed_by  TEXT        NOT NULL,
    changed_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX transfer_status_history_transfer_idx ON transfer_status_history (transfer_id);

CREATE FUNCTION transfers_audit_status() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' OR NEW.status IS DISTINCT FROM OLD.status THEN
        INSERT INTO transfer_status_history (transfer_id, from_status, to_status, changed_by)
        VALUES (NEW.id,
                CASE WHEN TG_OP = 'UPDATE' THEN OLD.status END,
                NEW.status,
                COALESCE(NULLIF(current_setting('app.actor', true), ''), 'system'));
    END IF;
    RETURN NULL;
END $$;
CREATE TRIGGER transfers_status_audit
    AFTER INSERT OR UPDATE OF status ON transfers
    FOR EACH ROW EXECUTE FUNCTION transfers_audit_status();

-- Idempotency. NULLS NOT DISTINCT (PG15+) so requests with no owning user (POST /users, admin) are unique too.
CREATE TABLE idempotency_keys (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id       BIGINT      REFERENCES users (id),
    key           UUID        NOT NULL,
    request_hash  CHAR(64)    NOT NULL,
    status        TEXT        NOT NULL CHECK (status IN ('IN_PROGRESS', 'COMPLETED')),
    response_code INT,
    response_body TEXT,       -- TEXT, not JSONB: replay must be byte-identical
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT idempotency_keys_user_key UNIQUE NULLS NOT DISTINCT (user_id, key)
);
CREATE INDEX idempotency_keys_created_idx ON idempotency_keys (created_at);

-- Fraud rules: thresholds live in data, not code.
CREATE TABLE risk_rules (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    code           TEXT    NOT NULL UNIQUE,
    description    TEXT    NOT NULL,
    action         TEXT    NOT NULL CHECK (action IN ('HOLD', 'FLAG')),
    enabled        BOOLEAN NOT NULL DEFAULT true,
    max_count      INT,
    window_minutes INT,
    multiplier     NUMERIC,
    lookback_days  INT,
    min_amount     BIGINT
);

CREATE TABLE risk_flags (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transfer_id  BIGINT      NOT NULL REFERENCES transfers (id),
    rule_id      BIGINT      NOT NULL REFERENCES risk_rules (id),
    action       TEXT        NOT NULL CHECK (action IN ('HOLD', 'FLAG')),
    detail       TEXT        NOT NULL,
    label        TEXT        CHECK (label IN ('likely_ok', 'review', 'likely_fraud')),
    explanation  TEXT,
    explained_at TIMESTAMPTZ,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX risk_flags_transfer_idx ON risk_flags (transfer_id);
CREATE INDEX risk_flags_unexplained_idx ON risk_flags (created_at) WHERE explained_at IS NULL;

-- Reconciliation
CREATE TABLE job_locks (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    job_name        TEXT NOT NULL UNIQUE,
    last_started_at TIMESTAMPTZ
);

CREATE TABLE reconciliation_runs (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    started_at    TIMESTAMPTZ NOT NULL,
    finished_at   TIMESTAMPTZ,
    status        TEXT        NOT NULL CHECK (status IN ('OK', 'MISMATCH')),
    checks_run    INT         NOT NULL,
    problem_count INT         NOT NULL,
    issue_count   INT         NOT NULL
);

-- One row per mismatch. caused_by_transfer_id is set when the row is only a symptom of an
-- unbalanced transfer (that transfer is reported as its own problem row).
CREATE TABLE reconciliation_issues (
    id                    BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id                BIGINT NOT NULL REFERENCES reconciliation_runs (id),
    check_name            TEXT   NOT NULL,
    entity_id             BIGINT,
    expected              BIGINT,
    actual                BIGINT,
    caused_by_transfer_id BIGINT
);
CREATE INDEX reconciliation_issues_run_idx ON reconciliation_issues (run_id);

-- Seed data
INSERT INTO accounts (kind, name, user_id) VALUES
    ('SYSTEM_CASH_IN', 'Cash-in (top-ups)', NULL),
    ('SYSTEM_CASH_OUT', 'Cash-out (withdrawals)', NULL),
    ('SYSTEM_FEE_REVENUE', 'Fee revenue', NULL);

INSERT INTO risk_rules (code, description, action, max_count, window_minutes, multiplier, lookback_days, min_amount) VALUES
    ('VELOCITY', 'More than 5 outgoing transfers from one wallet in 10 minutes', 'HOLD', 5, 10, NULL, NULL, NULL),
    ('AMOUNT_SPIKE', 'Amount is over 5x the wallet''s 30-day average transfer', 'HOLD', NULL, NULL, 5, 30, NULL),
    ('NEW_PAYEE_LARGE', 'First transfer to this recipient, above Rs 10,000', 'FLAG', NULL, NULL, NULL, NULL, 1000000);

INSERT INTO job_locks (job_name) VALUES ('reconciliation');
