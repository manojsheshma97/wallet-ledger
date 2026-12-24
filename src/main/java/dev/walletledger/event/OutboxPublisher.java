package dev.walletledger.event;

import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Moves events from the outbox to Kafka, at least once and in order for each wallet.
 * A batch is one Kafka transaction, so a failure part-way never shows readers a later event without an earlier one.
 */
@Component
class OutboxPublisher {

    private static final int BATCH = 200;
    /** Any fixed number. Shared by every copy of the service. */
    private static final long LOCK = 7_301_001;

    private record Row(long id, String walletId, String payload) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final EventProperties properties;
    /** Stays the same when the producer is replaced, so Kafka cancels whatever the old one left unfinished. */
    private final String transactionalId = "wallet-ledger-" + UUID.randomUUID();
    private KafkaProducer<String, String> producer;

    OutboxPublisher(JdbcClient jdbc, TransactionTemplate tx, EventProperties properties) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.properties = properties;
    }

    /**
     * Sends one batch. If the service stops after Kafka accepts it but before the rows are deleted, the same
     * events are sent again with the same ids.
     *
     * @return false if nothing is waiting, or another copy of the service is already sending
     */
    synchronized boolean publishNext() {
        return Boolean.TRUE.equals(tx.execute(_ -> {
            // One sender at a time, or two could swap the order of a wallet's events.
            if (!jdbc.sql("SELECT pg_try_advisory_xact_lock(:lock)").param("lock", LOCK).query(Boolean.class).single()) {
                return false;
            }
            var rows = jdbc.sql("SELECT id, wallet_id, payload FROM outbox ORDER BY id LIMIT :batch")
                    .param("batch", BATCH)
                    .query((rs, _) -> new Row(rs.getLong("id"), rs.getString("wallet_id"), rs.getString("payload")))
                    .list();
            if (rows.isEmpty()) {
                return false;
            }
            send(rows);
            // By id, not "up to the last id": a slower transaction may still commit a lower one.
            jdbc.sql("DELETE FROM outbox WHERE id IN (:ids)").param("ids", rows.stream().map(Row::id).toList()).update();
            return true;
        }));
    }

    private void send(List<Row> rows) {
        try {
            if (producer == null) {
                producer = connect();
                producer.initTransactions();
            }
            producer.beginTransaction();
            for (var row : rows) {
                producer.send(new ProducerRecord<>(properties.topic(), row.walletId(), row.payload()));
            }
            producer.commitTransaction(); // throws if any send failed
        } catch (RuntimeException e) {
            close(); // whatever went wrong, a new producer starts clean
            throw e;
        }
    }

    private KafkaProducer<String, String> connect() {
        int timeout = Math.toIntExact(properties.timeout().toMillis());
        return new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, properties.kafkaUrl(),
                ProducerConfig.TRANSACTIONAL_ID_CONFIG, transactionalId,
                ProducerConfig.MAX_BLOCK_MS_CONFIG, timeout,
                ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, timeout / 2,
                ProducerConfig.LINGER_MS_CONFIG, 0,
                ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, timeout,
                // Readers wait behind an unfinished transaction, so do not leave one open for long after a crash.
                ProducerConfig.TRANSACTION_TIMEOUT_CONFIG, timeout * 2),
                new StringSerializer(), new StringSerializer());
    }

    @PreDestroy
    synchronized void close() {
        if (producer != null) {
            producer.close(Duration.ZERO);
            producer = null;
        }
    }
}
