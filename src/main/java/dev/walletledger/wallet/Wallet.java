package dev.walletledger.wallet;

import java.time.Instant;
import java.util.UUID;

/** @param balance in minor units, e.g. paise */
public record Wallet(UUID id, String owner, String currency, long balance, Instant createdAt) {
}
