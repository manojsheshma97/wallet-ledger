-- A deposit is a payment: money is credited only after the bank confirms the charge.
CREATE TABLE payments (
    id              uuid        PRIMARY KEY,
    idempotency_key text        NOT NULL UNIQUE,
    wallet_id       uuid        NOT NULL REFERENCES accounts (id),
    amount          bigint      NOT NULL CHECK (amount > 0),
    currency        char(3)     NOT NULL,
    status          text        NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'PROCESSING', 'COMPLETED', 'FAILED', 'NEEDS_REVIEW')),
    attempts        int         NOT NULL DEFAULT 0,
    -- PENDING: when to try next. PROCESSING: when the worker holding it is presumed dead.
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    bank_reference  text,
    failure_reason  text,
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX payments_due ON payments (next_attempt_at) WHERE status IN ('PENDING', 'PROCESSING');

CREATE FUNCTION check_payment_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.wallet_id, NEW.amount, NEW.currency) IS DISTINCT FROM (OLD.wallet_id, OLD.amount, OLD.currency) THEN
        RAISE EXCEPTION 'payment % details cannot change', OLD.id;
    END IF;
    IF NOT (CASE OLD.status
        WHEN 'PENDING'      THEN NEW.status IN ('PENDING', 'PROCESSING')
        WHEN 'PROCESSING'   THEN true
        WHEN 'NEEDS_REVIEW' THEN NEW.status = 'PENDING'
        ELSE false -- COMPLETED and FAILED are final
    END) THEN
        RAISE EXCEPTION 'payment % cannot go from % to %', OLD.id, OLD.status, NEW.status;
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER payment_change BEFORE UPDATE ON payments
    FOR EACH ROW EXECUTE FUNCTION check_payment_change();
