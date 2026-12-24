package dev.walletledger.payment;

import java.time.Instant;
import java.util.UUID;

/** @param failureReason why the bank declined; only set when FAILED */
public record Payment(UUID id, UUID walletId, long amount, String currency, Status status, int attempts,
                      String failureReason, Instant createdAt, Instant updatedAt) {

    public enum Status {
        /** Waiting for its first attempt or its next retry. */
        PENDING,
        /** A worker is talking to the bank. */
        PROCESSING,
        /** The bank took the money and the wallet was credited. Final. */
        COMPLETED,
        /** The bank declined. Final. */
        FAILED,
        /** Out of retries with the outcome unknown: the bank may or may not have taken the money. */
        NEEDS_REVIEW
    }
}
