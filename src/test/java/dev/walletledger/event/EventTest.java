package dev.walletledger.event;

import dev.walletledger.ApiException;
import dev.walletledger.IntegrationTest;
import dev.walletledger.bank.fake.FakeBank;
import dev.walletledger.ledger.LedgerService;
import dev.walletledger.payment.PaymentService;
import dev.walletledger.payment.PaymentWorkers;
import dev.walletledger.wallet.WalletService;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EventTest extends IntegrationTest {

    static final String TOPIC = "wallet-events";
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.1.1")
            .withEnv("KAFKA_NUM_PARTITIONS", "3");

    static {
        KAFKA.start();
    }

    @DynamicPropertySource
    static void kafka(DynamicPropertyRegistry registry) {
        registry.add("events.kafka-url", KAFKA::getBootstrapServers);
    }

    @Autowired
    OutboxPublisher publisher;
    @Autowired
    Outbox outbox;
    @Autowired
    LedgerService ledger;
    @Autowired
    WalletService wallets;
    @Autowired
    PaymentService payments;
    @Autowired
    PaymentWorkers worker;
    @Autowired
    TransactionTemplate tx;
    @Autowired
    JsonMapper json;

    @Test
    void aTransferTellsBothWallets() {
        var from = walletWith(1_000);
        var to = wallets.create("Private Name", "INR").id();
        var id = ledger.transfer(key(), from, to, 300, "INR", "private note").transaction().id();

        publishAll();

        assertThat(eventsOf(from)).extracting(e -> e.at("/data/amount").asLong()).containsExactly(1_000L, -300L);
        var received = eventsOf(to);
        assertThat(received).hasSize(1);
        var event = received.getFirst();
        assertThat(event.at("/type").asString()).isEqualTo("balance.changed");
        assertThat(event.at("/data/transactionId").asString()).isEqualTo(id.toString());
        assertThat(event.at("/data/transactionType").asString()).isEqualTo("TRANSFER");
        assertThat(event.at("/data/balanceAfter").asLong()).isEqualTo(300);
        assertThat(event.at("/data/currency").asString()).isEqualTo("INR");
        assertThat(event.toString()).doesNotContain("Private Name", "private note");
        assertThat(waiting()).isZero();
    }

    @Test
    void onlyMoneyThatMovedMakesAnEvent() {
        var from = walletWith(100);
        var to = walletWith(0);
        assertThatThrownBy(() -> ledger.transfer(key(), from, to, 101, "INR", null)).isInstanceOf(ApiException.class);
        assertThat(waiting()).as("the opening deposit").isEqualTo(1);

        var key = key();
        ledger.transfer(key, from, to, 50, "INR", null);
        ledger.transfer(key, from, to, 50, "INR", null);
        assertThat(waiting()).as("a repeated request adds nothing").isEqualTo(3);

        ledger.withdraw(key(), to, 50, "INR");
        assertThat(waiting()).as("the outside account is not a wallet").isEqualTo(4);
    }

    @Test
    void anEventCannotBeSavedOnItsOwn() {
        assertThatThrownBy(() -> outbox.depositFailed(UUID.randomUUID(), null))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void depositsThatStopSaySo() {
        var wallet = walletWith(0);
        payments.create(key(), wallet, FakeBank.LIMIT + 1, "INR");
        worker.runDue();
        BANK.setMode(FakeBank.Mode.LOSE_REPLIES);
        payments.create(key(), wallet, 500, "INR");
        for (int i = 0; i < 3; i++) {
            jdbc.sql("UPDATE payments SET next_attempt_at = now() WHERE status = 'PENDING'").update();
            worker.runDue();
        }

        publishAll();

        assertThat(eventsOf(wallet)).extracting(e -> e.at("/type").asString())
                .containsExactly("deposit.failed", "deposit.needs-review");
        assertThat(eventsOf(wallet).getFirst().at("/data/reason").asString()).isEqualTo("LIMIT_EXCEEDED");
    }

    @Test
    void moneyStillMovesWhileKafkaIsDownAndTheEventsWait() {
        var broken = publisher("localhost:1");
        var wallet = walletWith(100);
        assertThatThrownBy(broken::publishNext).isInstanceOf(RuntimeException.class);

        ledger.withdraw(key(), wallet, 40, "INR");
        assertThat(waiting()).isEqualTo(2);

        publishAll();
        assertThat(eventsOf(wallet)).extracting(e -> e.at("/data/balanceAfter").asLong()).containsExactly(100L, 60L);
    }

    @Test
    void aBatchIsPublishedWholeOrNotAtAll() {
        var wallet = walletWith(100);
        // Kafka refuses a message this large, after the one before it was already sent.
        jdbc.sql("INSERT INTO outbox (wallet_id, payload) VALUES (:wallet, to_json(repeat('x', 2000000)))")
                .param("wallet", wallet).update();

        assertThatThrownBy(publisher::publishNext).isInstanceOf(RuntimeException.class);
        assertThat(eventsOf(wallet)).isEmpty();
        assertThat(waiting()).isEqualTo(2);

        jdbc.sql("DELETE FROM outbox WHERE length(payload::text) > 1000000").update();
        publishAll();
        assertThat(eventsOf(wallet)).hasSize(1);
    }

    @Test
    void aCrashAfterSendingRepeatsTheSameEvents() {
        var wallet = walletWith(100);
        ledger.withdraw(key(), wallet, 10, "INR");
        tx.executeWithoutResult(status -> {
            assertThat(publisher.publishNext()).isTrue();
            status.setRollbackOnly(); // Kafka has them, but the rows were never deleted
        });

        publishAll();

        var ids = eventsOf(wallet).stream().map(e -> e.at("/id").asString()).toList();
        assertThat(ids).hasSize(4);
        assertThat(ids.subList(2, 4)).isEqualTo(ids.subList(0, 2)).doesNotHaveDuplicates();
    }

    @Test
    void busyWalletsKeepTheirOrderWithSeveralSenders() throws Exception {
        var a = walletWith(100_000);
        var b = walletWith(100_000);
        var senders = List.of(publisher(KAFKA.getBootstrapServers()), publisher(KAFKA.getBootstrapServers()),
                publisher(KAFKA.getBootstrapServers()));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var transfers = IntStream.range(0, 300).mapToObj(i -> executor.submit(() -> i % 2 == 0
                    ? ledger.transfer(key(), a, b, 10 + i, "INR", null)
                    : ledger.transfer(key(), b, a, 10 + i, "INR", null))).toList();
            var sending = senders.stream().map(sender -> executor.submit(() -> {
                while (transfers.stream().anyMatch(t -> !t.isDone()) || waiting() > 0) {
                    sender.publishNext();
                }
            })).toList();
            for (var transfer : transfers) {
                transfer.get();
            }
            for (var sender : sending) {
                sender.get();
            }
        } finally {
            senders.forEach(OutboxPublisher::close);
        }

        for (var wallet : List.of(a, b)) {
            var events = eventsOf(wallet);
            assertThat(events).hasSize(301);
            long balance = 0;
            for (var event : events) {
                balance += event.at("/data/amount").asLong();
                assertThat(event.at("/data/balanceAfter").asLong()).isEqualTo(balance);
            }
            assertThat(balance).isEqualTo(wallets.get(wallet).balance());
        }
    }

    private OutboxPublisher publisher(String kafkaUrl) {
        return new OutboxPublisher(jdbc, tx, new EventProperties(kafkaUrl, TOPIC,
                kafkaUrl.equals("localhost:1") ? Duration.ofSeconds(1) : Duration.ofSeconds(10)));
    }

    private void publishAll() {
        while (publisher.publishNext()) {
            // until the outbox is empty
        }
    }

    private long waiting() {
        return jdbc.sql("SELECT count(*) FROM outbox").query(Long.class).single();
    }

    /** Everything a careful reader sees for one wallet, oldest first. */
    private List<JsonNode> eventsOf(UUID wallet) {
        try (var consumer = new KafkaConsumer<>(Map.<String, Object>of(
                "bootstrap.servers", KAFKA.getBootstrapServers(), "isolation.level", "read_committed"),
                new StringDeserializer(), new StringDeserializer())) {
            var partitions = consumer.partitionsFor(TOPIC).stream()
                    .map(p -> new TopicPartition(TOPIC, p.partition())).toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            var end = consumer.endOffsets(partitions);
            var events = new ArrayList<JsonNode>();
            while (partitions.stream().anyMatch(p -> consumer.position(p) < end.get(p))) {
                for (var message : consumer.poll(Duration.ofMillis(100))) {
                    if (message.key().equals(wallet.toString())) {
                        events.add(json.readTree(message.value()));
                    }
                }
            }
            return events;
        }
    }

    private UUID walletWith(long amount) {
        var id = wallets.create("test", "INR").id();
        if (amount > 0) {
            ledger.deposit(key(), id, amount, "INR");
        }
        return id;
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }
}
