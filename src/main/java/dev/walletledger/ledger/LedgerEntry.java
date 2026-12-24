package dev.walletledger.ledger;

import java.time.Instant;
import java.util.UUID;

/** @param amount signed: negative left the account, positive arrived */
public record LedgerEntry(long id, UUID transactionId, long amount, long balanceAfter, Instant createdAt) {
}
