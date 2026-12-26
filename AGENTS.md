# Wallet and ledger service: notes for AI coding agents

Java 27, Spring Boot 4.2, PostgreSQL, Flyway, plain SQL through `JdbcClient` (no JPA), Kafka through the plain `kafka-clients` producer. See README.md for the API and how to run it.

## Commands
- Tests: `mvn test` (needs Docker; starts its own PostgreSQL and Kafka). CI runs the same command
- Run: `./start.sh` (databases, app and fake bank on port 8080). Stop: `./stop.sh` (app first, then its containers; deletes nothing)
- Measure: `./bench/run.sh service` or `locking` (about two minutes each, app stopped, own databases). They write `static/measured-*.json`, which the Developer page reads. Never edit those numbers by hand; update the README table after `locking`
- `docs/draw_architecture.py` draws `static/architecture*.svg`

## Rules that keep the money right
- Amounts are `long` minor units. Never use floating point.
- Money moves only through `LedgerService.post`. Payment states change only in `PaymentService`. Never update `accounts.balance` anywhere else.
- Lock accounts in id order with `FOR NO KEY UPDATE`. Plain `FOR UPDATE` deadlocks with the foreign key locks.
- Claiming the idempotency key and moving the money stay in one database transaction, at READ COMMITTED.
- A bank timeout or error means "unknown", never FAILED. Retry with the payment id as the reference.
- Never hold a database transaction open during a bank call. `payments.lease` must exceed `bank.timeout`.
- Every update of a claimed payment checks `status = 'PROCESSING' AND attempts = :attempts`, so a late worker cannot overwrite a newer one.
- Ledger rows are append-only. Correct a mistake with a new transaction.
- Once a migration is pushed, do not edit it. Add a new one.
- Tests that touch money extend `IntegrationTest`, which checks the books after every test. The schedulers are off in tests: call the worker or the publisher directly.
- Limits and the closed check run in `LedgerService.post` after the rows are locked. Keep them there.
- A reversal's key is `reversal:<transaction id>`. Callers cannot use keys with a colon.
- Starting a deposit takes `FOR SHARE` on the wallet, which is what stops it from being closed meanwhile.

## Events
- Save events only through `Outbox`, in the same transaction as the change. Add balance events while the wallet row is locked, or its events can go out of order.
- Only `OutboxPublisher` sends to Kafka. Keep its advisory lock (one sender at a time) and one Kafka transaction per batch.
- Delete sent rows by id, never "up to the last id": a slower transaction can commit a lower id later.
- Money must keep moving when Kafka is down. Never call Kafka from a request or the payment worker.
- Do not switch to `spring.kafka.producer.transaction-id-prefix`: it adds a second transaction manager that can replace the database one.
- Other services read these events, so only add fields. Never put owner names or notes in them.

## Web page
- `src/main/resources/static`: plain HTML, CSS and JavaScript modules, no build step or framework.
- Apple style: system font, `#f5f5f7` or black page, rounded cards without outlines, blue accent, pill buttons, 44px targets. Check 375px wide, light and dark, keyboard focus and reduced motion.
- Set server text with `textContent` or `append`, never `innerHTML`.
- `formSheet` keeps one Idempotency-Key until the details change or the server gives a clear answer. Keep that when adding a form that moves money.
- To try things without touching local data, create another database and start with `DB_URL=... SERVER_PORT=8088 mvn spring-boot:run`.

## Do not
- Add employer code, names or designs.
