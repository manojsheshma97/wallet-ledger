-- Events waiting to be sent to Kafka. A row is written in the same transaction as the change it describes
-- and deleted once Kafka has it.
CREATE TABLE outbox (
    id         bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    wallet_id  uuid        NOT NULL,
    payload    json        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
