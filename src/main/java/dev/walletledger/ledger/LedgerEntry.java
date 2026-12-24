package dev.walletledger.ledger;

import java.time.Instant;
import java.util.UUID;

/**
 * One line of a wallet's history.
 *
 * @param amount       signed: negative left the account, positive arrived
 * @param counterparty owner of the wallet on the other side, or null when it was the outside world
 * @param reversed     true when a later transaction undid this one
 */
public record LedgerEntry(long id, UUID transactionId, LedgerTransaction.Type type, long amount, long balanceAfter,
                          String counterparty, String note, boolean reversed, Instant createdAt) {
}
