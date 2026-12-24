# Wallet and ledger service

Wallets backed by a double-entry ledger, with deposits collected through a bank that is allowed to fail. Built with Java, Spring Boot and PostgreSQL.

## Run

Needs Docker and JDK 27, with `JAVA_HOME` pointing at that JDK.

```bash
docker compose up -d --wait
mvn spring-boot:run
```

The API is then at `http://localhost:8080`, with a fake bank at `http://localhost:8090`. The fake bank only starts this way (the `local` profile). Anywhere else, set `BANK_URL`.

### Break the bank

```bash
curl -X PUT http://localhost:8090/mode/DOWN
```

| Mode | What the bank does |
| --- | --- |
| `UP` | Answers normally. Declines charges above 10000000 (₹1,00,000) |
| `DOWN` | Refuses everything |
| `SLOW` | Charges, but answers too late |
| `LOSE_REPLIES` | Charges, then drops the connection |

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
| `POST /wallets/{id}/deposits` | Start a deposit (`amount`, `currency`). Answers 202 with a payment |
| `GET /payments/{id}` | Payment status |
| `POST /payments/{id}/retry` | Try a payment in `NEEDS_REVIEW` once more |
| `POST /transfers` | Move money (`fromWalletId`, `toWalletId`, `amount`, `currency`) |

Deposits and transfers need an `Idempotency-Key` header: up to 100 letters, digits, `-` or `_`.

## Payment states

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> PROCESSING: worker claims it
    PROCESSING --> COMPLETED: bank approved, wallet credited
    PROCESSING --> FAILED: bank declined
    PROCESSING --> PENDING: no clear answer, retry later
    PROCESSING --> NEEDS_REVIEW: out of retries
    NEEDS_REVIEW --> PENDING: manual retry
    COMPLETED --> [*]
    FAILED --> [*]
```

PostgreSQL refuses any other change of state.

## How it stays correct

- **Double entry.** Each transaction writes entries that add up to zero. PostgreSQL checks this at commit and refuses changes to past entries.
- **Idempotent transfers.** The key is a unique column on the transaction, so claiming the key and moving the money commit together. A repeat returns the original transaction with `Idempotent-Replayed: true`. The same key with different details gets a 409. A rejected request does not use up its key.
- **Concurrency.** Both accounts are locked in id order, so opposite transfers cannot deadlock. A check constraint also stops any wallet going below zero.
- **No answer is not a failure.** After a timeout the bank may already have the money. The payment is retried with the same reference, which the bank charges at most once. If retries run out it goes to `NEEDS_REVIEW`, never `FAILED`.
- **Retries survive restarts.** They are stored in the database with exponential backoff and jitter. A worker holds a payment on a lease, so if it crashes another one takes over, and a late result from the first is ignored.
- **Circuit breaker.** When half of recent bank calls fail, calls stop for 10 seconds, then two trial payments decide. Waiting payments do not lose attempts meanwhile.

## Current limits

- No authentication: anyone who can reach the service can move money.
- Each running copy of the service sends one payment at a time, so a slow bank slows the queue.
- The bank must treat a repeated reference as the same charge. The fake one does, until it restarts.
- All deposits in a currency lock the same external account, so they run one at a time.

## Next

- Kafka events through a transactional outbox
- CI and a design diagram
