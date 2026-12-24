package dev.walletledger.payment;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

@ConfigurationProperties("payments")
record PaymentProperties(int maxAttempts, Duration backoff, Duration maxBackoff, Duration lease) {

    /** Doubles each time up to the maximum, then takes a random 50-100% so retries do not arrive in waves. */
    Duration delayAfter(int attempts) {
        long doubled = backoff.toMillis() << Math.min(attempts - 1, 20);
        long capped = Math.min(doubled, maxBackoff.toMillis());
        return Duration.ofMillis(ThreadLocalRandom.current().nextLong(capped / 2, capped + 1));
    }
}
