package dev.walletledger.ledger;

import java.time.Instant;
import java.util.UUID;

/**
 * @param note       what the sender wrote, or null
 * @param reversesId the transfer this one undoes; only set on a REVERSAL
 */
public record LedgerTransaction(UUID id, Type type, UUID fromAccountId, UUID toAccountId,
                                long amount, String currency, String note, UUID reversesId, Instant createdAt) {
    public enum Type { DEPOSIT, TRANSFER, WITHDRAWAL, REVERSAL }
}
