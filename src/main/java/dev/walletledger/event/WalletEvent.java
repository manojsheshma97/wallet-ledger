package dev.walletledger.event;

import java.time.Instant;
import java.util.UUID;

/**
 * What other services read from Kafka. Carries ids and amounts, never names or notes.
 *
 * @param id the same if the event is delivered twice, so readers can skip the repeat
 */
public record WalletEvent(UUID id, String type, UUID walletId, Instant occurredAt, Object data) {

    /** @param amount negative when money left the wallet */
    public record BalanceChanged(UUID transactionId, String transactionType, long amount, long balanceAfter,
                                 String currency) {
    }

    /** @param reason why the bank declined, or null when the outcome is unknown */
    public record DepositStopped(UUID paymentId, long amount, String currency, String reason) {
    }
}
