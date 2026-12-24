# Wallet and ledger service: notes for AI coding agents

Java 27, Spring Boot 4.2, PostgreSQL, Flyway, plain SQL through `JdbcClient` (no JPA). See README.md for the API and how to run it.

## Commands
- Tests: `mvn test` (needs Docker; starts its own PostgreSQL)
- Run: `docker compose up -d --wait`, then `mvn spring-boot:run`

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
- Tests that touch money extend `IntegrationTest`, which checks the books after every test. The scheduler is off in tests: call the worker directly.

## Do not
- Copy anything from `payment-app` or any employer code, names or designs.
