-- Closing a wallet: only when it is empty, and it stays that way.
ALTER TABLE accounts
    ADD COLUMN closed_at timestamptz,
    ADD CONSTRAINT closed_wallet_is_empty CHECK (closed_at IS NULL OR (type = 'WALLET' AND balance = 0));

CREATE INDEX wallets_newest_first ON accounts (created_at DESC, id DESC) WHERE type = 'WALLET';

ALTER TABLE ledger_transactions
    DROP CONSTRAINT ledger_transactions_type_check,
    ADD CONSTRAINT ledger_transactions_type_check
        CHECK (type IN ('DEPOSIT', 'TRANSFER', 'WITHDRAWAL', 'REVERSAL')),
    ADD COLUMN note text CHECK (length(note) <= 140),
    -- Unique, so a transaction can be reversed only once.
    ADD COLUMN reverses_id uuid UNIQUE REFERENCES ledger_transactions (id),
    ADD CONSTRAINT only_reversals_reverse CHECK ((type = 'REVERSAL') = (reverses_id IS NOT NULL));

-- For adding up what a wallet has sent today.
CREATE INDEX outgoing_by_wallet ON ledger_transactions (from_account_id, created_at)
    WHERE type IN ('TRANSFER', 'WITHDRAWAL');

CREATE INDEX payments_by_wallet ON payments (wallet_id, created_at DESC);
CREATE INDEX payments_newest_first ON payments (created_at DESC, id DESC);
