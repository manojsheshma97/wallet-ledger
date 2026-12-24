# Wallet and ledger service

Wallets backed by a double-entry ledger. Built with Java, Spring Boot and PostgreSQL.

## Run

Needs Docker and JDK 27, with `JAVA_HOME` pointing at that JDK.

```bash
docker compose up -d --wait
mvn spring-boot:run
```

The API is then at `http://localhost:8080`.

## Test

```bash
mvn test
```

The tests start their own PostgreSQL in Docker, so nothing else needs to be running.

## API

Amounts are whole minor units: `50000` INR is ₹500.00.

| Request | Purpose |
| --- | --- |
| `POST /wallets` | Create a wallet (`owner`, `currency`: INR, USD or EUR) |
| `GET /wallets/{id}` | Balance |
| `GET /wallets/{id}/entries?before=&limit=` | History, newest first |
| `POST /wallets/{id}/deposits` | Add money (`amount`, `currency`) |
| `POST /transfers` | Move money (`fromWalletId`, `toWalletId`, `amount`, `currency`) |

Both money-moving requests need an `Idempotency-Key` header.

## How it stays correct

- **Double entry.** Each transaction writes entries that add up to zero. PostgreSQL checks this at commit and refuses changes to past entries.
- **Idempotency.** The key is a unique column on the transaction, so claiming the key and moving the money commit together. A repeat returns the original transaction with `Idempotent-Replayed: true`. The same key with different details gets a 409. A rejected request does not use up its key.
- **Concurrency.** Both accounts are locked in id order, so opposite transfers cannot deadlock. A check constraint also stops any wallet going below zero.

## Current limits

- No authentication: anyone who can reach the service can move money.
- Deposits are credited at once. There is no bank behind them yet.
- All deposits in a currency lock the same external account, so they run one at a time.

## Next

- Payment state machine against a fake bank, with retries and a circuit breaker
- Kafka events through a transactional outbox
- CI and a design diagram
