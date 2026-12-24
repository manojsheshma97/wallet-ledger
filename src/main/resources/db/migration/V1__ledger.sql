-- All money is stored as whole minor units (paise, cents). No decimals, no rounding.

CREATE TABLE accounts (
    id         uuid        PRIMARY KEY,
    type       text        NOT NULL CHECK (type IN ('WALLET', 'SYSTEM')),
    owner      text        NOT NULL,
    currency   char(3)     NOT NULL,
    balance    bigint      NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT now(),
    -- SYSTEM accounts stand for the outside world, so they go negative as money comes in.
    CONSTRAINT wallet_not_overdrawn CHECK (type = 'SYSTEM' OR balance >= 0)
);

CREATE UNIQUE INDEX one_system_account_per_currency ON accounts (currency) WHERE type = 'SYSTEM';

CREATE TABLE ledger_transactions (
    id              uuid        PRIMARY KEY,
    idempotency_key text        NOT NULL UNIQUE,
    type            text        NOT NULL CHECK (type IN ('DEPOSIT', 'TRANSFER')),
    from_account_id uuid        NOT NULL REFERENCES accounts (id),
    to_account_id   uuid        NOT NULL REFERENCES accounts (id),
    amount          bigint      NOT NULL CHECK (amount > 0),
    currency        char(3)     NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),
    CHECK (from_account_id <> to_account_id)
);

CREATE TABLE ledger_entries (
    id             bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transaction_id uuid        NOT NULL REFERENCES ledger_transactions (id),
    account_id     uuid        NOT NULL REFERENCES accounts (id),
    amount         bigint      NOT NULL CHECK (amount <> 0), -- negative leaves the account
    balance_after  bigint      NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX ledger_entries_by_account ON ledger_entries (account_id, id DESC);
CREATE INDEX ledger_entries_by_transaction ON ledger_entries (transaction_id);

-- Checked at commit: every transaction has entries, and they add up to zero.
CREATE FUNCTION assert_transaction_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    tx_id uuid;
    entry_count bigint;
    total numeric;
BEGIN
    IF TG_TABLE_NAME = 'ledger_transactions' THEN
        tx_id := NEW.id;
    ELSE
        tx_id := NEW.transaction_id;
    END IF;
    SELECT count(*), coalesce(sum(amount), 0) INTO entry_count, total
    FROM ledger_entries WHERE transaction_id = tx_id;
    IF entry_count < 2 OR total <> 0 THEN
        RAISE EXCEPTION 'ledger transaction % is unbalanced (% entries, sum %)', tx_id, entry_count, total
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER transaction_balanced AFTER INSERT ON ledger_transactions
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION assert_transaction_balanced();
CREATE CONSTRAINT TRIGGER entries_balanced AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION assert_transaction_balanced();

-- History is append-only. Mistakes are corrected with a new transaction.
CREATE FUNCTION reject_history_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME;
END $$;

CREATE TRIGGER transactions_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON ledger_transactions
    FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change();
CREATE TRIGGER entries_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON ledger_entries
    FOR EACH STATEMENT EXECUTE FUNCTION reject_history_change();

INSERT INTO accounts (id, type, owner, currency) VALUES
    (gen_random_uuid(), 'SYSTEM', 'external', 'INR'),
    (gen_random_uuid(), 'SYSTEM', 'external', 'USD'),
    (gen_random_uuid(), 'SYSTEM', 'external', 'EUR');
