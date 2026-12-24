package dev.walletledger.ledger;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * How much a wallet may send, by transfer or withdrawal, in minor units of its currency.
 *
 * @param perPayment most in one go
 * @param perDay     most in one UTC day; reversed transfers do not count
 */
@ConfigurationProperties("limits")
record LimitProperties(long perPayment, long perDay) {
}
