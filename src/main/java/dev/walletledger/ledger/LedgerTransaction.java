package dev.walletledger.ledger;

import java.time.Instant;
import java.util.UUID;

public record LedgerTransaction(UUID id, Type type, UUID fromAccountId, UUID toAccountId,
                                long amount, String currency, Instant createdAt) {
    public enum Type { DEPOSIT, TRANSFER }
}
