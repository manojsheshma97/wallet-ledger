# Wallet and ledger service

Wallets backed by a double-entry ledger, with deposits collected through a bank that is allowed to fail. Built with Java, Spring Boot, PostgreSQL and Kafka, with a small web page to use it.

- Add money, send it, withdraw it and undo a transfer
- Limits per payment and per day
- Follow deposits while the bank is slow or down
- See the full history of a wallet, and close it when it is empty
- Tell other services about every balance change through Kafka

## Design

![Architecture](src/main/resources/static/architecture.svg)

The Developer page (<http://localhost:8080/developer.html>) shows the measurements below, and what happens when things fail.

| Way to lock (16 callers, 10 wallets, PostgreSQL only) | Transfers a second | Wrong balances |
| --- | --- | --- |
| No lock | 1,577 | 10 of 10 |
| `FOR NO KEY UPDATE` in id order (used) | 1,256 | none |
| `SERIALIZABLE` with retries | 911 | none |
| `FOR NO KEY UPDATE`, sender first | 5 | none |
| `FOR UPDATE` in id order | under 1 | none |

Measured on a busy laptop on 26 December 2026. To measure again, stop the app and run `./bench/run.sh locking` or `./bench/run.sh service`. They use their own databases.

## Run

Needs Docker and JDK 27, with `JAVA_HOME` pointing at that JDK.

```bash
./start.sh
./stop.sh     # stops the app, PostgreSQL and Kafka; keeps your data
```

Then open <http://localhost:8080>. The API is at the same address, with a fake bank at `http://localhost:8090`. The fake bank only starts this way (the `local` profile). Anywhere else, set `BANK_URL`. In this profile the app answers only your own computer, because there is no sign-in.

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

The tests start their own PostgreSQL and Kafka in Docker, so nothing else needs to be running. GitHub runs them on every push to `main` and every pull request.

## API

Amounts are whole minor units: `50000` INR is ₹500.00.

| Request | Purpose |
| --- | --- |
| `POST /wallets` | Create a wallet (`owner`, `currency`: INR, USD or EUR) |
| `GET /wallets?before=&limit=` | Wallets, newest first |
| `GET /wallets/{id}` | Balance |
| `GET /wallets/{id}/entries?before=&limit=` | History, newest first |
| `POST /wallets/{id}/deposits` | Start a deposit (`amount`, `currency`). Answers 202 with a payment |
| `POST /wallets/{id}/withdrawals` | Take money out (`amount`, `currency`) |
| `POST /wallets/{id}/close` | Close an empty wallet for good |
| `GET /payments?walletId=&status=&limit=` | Deposits, newest first |
| `GET /payments/{id}` | Payment status |
| `POST /payments/{id}/retry` | Try a payment in `NEEDS_REVIEW` once more |
| `POST /transfers` | Move money (`fromWalletId`, `toWalletId`, `amount`, `currency`, optional `note`) |
| `POST /transactions/{id}/reversal` | Undo a transfer, once |

Deposits, withdrawals and transfers need an `Idempotency-Key` header: up to 100 letters, digits, `-` or `_`.

A wallet can send up to 5000000 (50,000.00) at a time and 20000000 (200,000.00) a day, counting transfers and withdrawals. Days follow UTC. Change this under `limits` in `application.yaml`.

## Payment states

![Architecture](src/main/resources/static/architecture.svg)

The Developer page (<http://localhost:8080/developer.html>) shows the measurements below, and what happens when things fail.

| Way to lock (16 callers, 10 wallets, PostgreSQL only) | Transfers a second | Wrong balances |
| --- | --- | --- |
| No lock | 1,577 | 10 of 10 |
| `FOR NO KEY UPDATE` in id order (used) | 1,256 | none |
| `SERIALIZABLE` with retries | 911 | none |
| `FOR NO KEY UPDATE`, sender first | 5 | none |
| `FOR UPDATE` in id order | under 1 | none |

Measured on a busy laptop on 26 December 2026. To measure again, stop the app and run `./bench/run.sh locking` or `./bench/run.sh service`. They use their own databases.

PostgreSQL refuses any other change of state.

## Events

These are published to the Kafka topic `wallet-events`, keyed by wallet id. Set `KAFKA_URL` to use another Kafka. To watch it locally:

```bash
docker compose exec kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 --topic wallet-events --from-beginning --isolation-level read_committed
```

| `type` | When | `data` |
| --- | --- | --- |
| `balance.changed` | Money entered or left a wallet | `transactionId`, `transactionType`, `amount` (negative when it left), `balanceAfter`, `currency` |
| `deposit.failed` | The bank declined | `paymentId`, `amount`, `currency`, `reason` |
| `deposit.needs-review` | Retries ran out with the outcome unknown | `paymentId`, `amount`, `currency` |

Each event also has an `id`, `walletId` and `occurredAt`. Names and notes are never included. A transfer makes two events, one for each wallet.

Readers should use `read_committed` and skip an `id` they have already handled, because an event can arrive twice.

## How it stays correct

- **Double entry.** Each transaction writes entries that add up to zero. PostgreSQL checks this at commit and refuses changes to past entries.
- **Idempotent transfers.** The key is a unique column on the transaction, so claiming the key and moving the money commit together. A repeat returns the original transaction with `Idempotent-Replayed: true`. The same key with different details gets a 409. A rejected request does not use up its key.
- **Concurrency.** Both accounts are locked in id order, so opposite transfers cannot deadlock. A check constraint also stops any wallet going below zero.
- **Undoing adds, never erases.** A reversal is a new transaction linked to the original. A unique column allows only one, and it needs the money to still be there.
- **Limits hold under load.** The day's total is added up while the sender's row is locked, so payments sent together cannot slip past.
- **Closed means closed.** A wallet closes only when it is empty and no deposit is under way. Locks stop money or a new deposit from arriving at the same moment.
- **No answer is not a failure.** After a timeout the bank may already have the money. The payment is retried with the same reference, which the bank charges at most once. If retries run out it goes to `NEEDS_REVIEW`, never `FAILED`.
- **Retries survive restarts.** They are stored in the database with exponential backoff and jitter. A worker holds a payment on a lease, so if it crashes another one takes over, and a late result from the first is ignored.
- **No lost or invented events.** An event is saved in the same transaction as the money it describes, then sent to Kafka. If Kafka is down, money still moves and the events wait.
- **Events stay in order for each wallet.** They are saved while the wallet is locked, and only one copy of the service sends at a time. A batch is one Kafka transaction, so a failure part-way shows readers nothing.
- **Circuit breaker.** When half of recent bank calls fail, calls stop for 10 seconds, then two trial payments decide. Waiting payments do not lose attempts meanwhile.

## Current limits

- No authentication: anyone who can reach the service can move money.
- A withdrawal settles the books at once. It does not send a payout through the bank.
- Money cannot be converted between currencies, so transfers need two wallets in the same one.
- Each running copy of the service sends one payment at a time, so a slow bank slows the queue.
- The bank must treat a repeated reference as the same charge. The fake one does, until it restarts.
- All deposits in a currency lock the same external account, so they run one at a time.
- Events start from when this feature was added. Older history is only in the ledger.
