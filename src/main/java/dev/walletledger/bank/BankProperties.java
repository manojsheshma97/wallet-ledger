package dev.walletledger.bank;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties("bank")
record BankProperties(String url, Duration timeout) {
}
