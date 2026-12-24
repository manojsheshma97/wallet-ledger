package dev.walletledger.event;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/** @param timeout how long to wait for Kafka before giving up and trying again later */
@ConfigurationProperties("events")
record EventProperties(String kafkaUrl, String topic, Duration timeout) {
}
