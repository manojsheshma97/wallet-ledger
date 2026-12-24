package dev.walletledger.payment;

import dev.walletledger.ApiException;
import dev.walletledger.IntegrationTest;
import dev.walletledger.bank.fake.FakeBank;
import dev.walletledger.bank.fake.FakeBank.Mode;
import dev.walletledger.payment.Payment.Status;
import dev.walletledger.wallet.WalletService;
import io.github.resilience4j.circuitbreaker.CircuitBreaker.State;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaymentTest extends IntegrationTest {

    @Autowired
    PaymentService payments;
    @Autowired
    PaymentWorker worker;
    @Autowired
    WalletService wallets;

    UUID wallet;

    @BeforeEach
    void createWallet() {
        wallet = wallets.create("test", "INR").id();
    }

    @Test
    void declineIsFinalAndDoesNotCountAgainstTheBank() {
        var id = pay(FakeBank.LIMIT + 1);

        assertThat(worker.processNext()).isTrue();

        assertThat(payments.get(id).status()).isEqualTo(Status.FAILED);
        assertThat(payments.get(id).failureReason()).isEqualTo("LIMIT_EXCEEDED");
        assertThat(balance()).isZero();
        assertThat(breaker.getMetrics().getNumberOfFailedCalls()).isZero();
        makeDue(id);
        assertThat(worker.processNext()).isFalse();
    }

    @Test
    void retriesAfterAnOutageButNotBeforeTheBackoff() {
        BANK.setMode(Mode.DOWN);
        var id = pay(500);
        worker.processNext();
        assertThat(payments.get(id).status()).isEqualTo(Status.PENDING);

        BANK.setMode(Mode.UP);
        assertThat(worker.processNext()).as("still backing off").isFalse();
        makeDue(id);
        worker.processNext();

        assertThat(payments.get(id).status()).isEqualTo(Status.COMPLETED);
        assertThat(payments.get(id).attempts()).isEqualTo(2);
        assertThat(balance()).isEqualTo(500);
    }

    @Test
    void lostReplyIsRetriedAndCreditedOnce() {
        BANK.setMode(Mode.LOSE_REPLIES);
        var id = pay(500);
        worker.processNext();
        assertThat(BANK.hasCharged(id)).isTrue();
        assertThat(payments.get(id).status()).isEqualTo(Status.PENDING);
        assertThat(balance()).isZero();

        BANK.setMode(Mode.UP);
        makeDue(id);
        worker.processNext();

        assertThat(payments.get(id).status()).isEqualTo(Status.COMPLETED);
        assertThat(balance()).isEqualTo(500);
    }

    @Test
    void slowBankTimesOut() {
        BANK.setMode(Mode.SLOW);
        var id = pay(500);
        long start = System.nanoTime();
        worker.processNext();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
        assertThat(payments.get(id).status()).isEqualTo(Status.PENDING);
    }

    @Test
    void runningOutOfRetriesNeedsReviewAndCanStillComplete() {
        BANK.setMode(Mode.LOSE_REPLIES);
        var id = pay(500);
        assertThatThrownBy(() -> payments.retryAfterReview(id)).isInstanceOf(ApiException.class);
        for (int i = 0; i < 3; i++) {
            makeDue(id);
            worker.processNext();
        }
        assertThat(payments.get(id).status()).isEqualTo(Status.NEEDS_REVIEW);
        assertThat(worker.processNext()).isFalse();

        BANK.setMode(Mode.UP);
        payments.retryAfterReview(id);
        worker.processNext();

        assertThat(payments.get(id).status()).isEqualTo(Status.COMPLETED);
        assertThat(balance()).isEqualTo(500);
    }

    @Test
    void openCircuitStopsCallsWithoutUsingAttempts() {
        BANK.setMode(Mode.DOWN);
        for (int i = 0; i < 5; i++) {
            pay(100);
            worker.processNext();
        }
        assertThat(breaker.getState()).isEqualTo(State.OPEN);
        int requests = BANK.requestCount();
        var waiting = pay(500);

        assertThat(worker.processNext()).isFalse();
        assertThat(BANK.requestCount()).isEqualTo(requests);
        assertThat(payments.get(waiting).attempts()).isZero();

        BANK.setMode(Mode.UP);
        breaker.transitionToHalfOpenState();
        pay(500);
        while (worker.processNext()) {
            // the two trial payments
        }
        assertThat(breaker.getState()).isEqualTo(State.CLOSED);
        assertThat(balance()).isEqualTo(1_000);
    }

    @Test
    void idlePollingDoesNotUseUpTheTrialCalls() {
        breaker.transitionToOpenState();
        breaker.transitionToHalfOpenState();
        for (int i = 0; i < 10; i++) {
            assertThat(worker.processNext()).isFalse();
        }
        pay(500);
        assertThat(worker.processNext()).isTrue();
        assertThat(balance()).isEqualTo(500);
    }

    @Test
    void anotherWorkerTakesOverAfterACrash() {
        var id = pay(500);
        var abandoned = payments.claimNext().orElseThrow();
        assertThat(worker.processNext()).as("lease still held").isFalse();

        makeDue(id);
        var takenOver = payments.claimNext().orElseThrow();
        payments.retryLater(abandoned); // the first worker wakes up late: ignored
        payments.complete(abandoned, "late");
        assertThat(payments.get(id).status()).isEqualTo(Status.PROCESSING);
        assertThat(balance()).isZero();

        payments.complete(takenOver, "ok");
        payments.complete(takenOver, "ok");
        assertThat(balance()).isEqualTo(500);
    }

    @Test
    void manyWorkersSendEachPaymentOnce() throws Exception {
        for (int i = 0; i < 40; i++) {
            pay(100);
        }
        int before = BANK.requestCount();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var running = java.util.stream.IntStream.range(0, 8).mapToObj(_ -> executor.submit(() -> {
                while (worker.processNext()) {
                    // until nothing is due
                }
            })).toList();
            for (var worker : running) {
                worker.get();
            }
        }
        assertThat(BANK.requestCount() - before).isEqualTo(40);
        assertThat(balance()).isEqualTo(4_000);
    }

    @Test
    void databaseRefusesIllegalStateChanges() {
        var id = pay(500);
        assertThatThrownBy(() -> setStatus(id, "COMPLETED")).hasMessageContaining("cannot go from PENDING");
        worker.processNext();
        assertThatThrownBy(() -> setStatus(id, "PENDING")).hasMessageContaining("cannot go from COMPLETED");
        assertThatThrownBy(() -> jdbc.sql("UPDATE payments SET amount = 1 WHERE id = :id").param("id", id).update())
                .hasMessageContaining("details cannot change");
    }

    @Test
    void aWalletCannotCloseWhileADepositIsUnderWay() {
        pay(500);
        assertThatThrownBy(() -> wallets.close(wallet)).hasMessageContaining("has not finished");
        worker.processNext();
        assertThatThrownBy(() -> wallets.close(wallet)).hasMessageContaining("Move the money out");
    }

    @Test
    void closingAndDepositingTogetherNeverStrandsMoney() throws Exception {
        for (int round = 0; round < 10; round++) {
            var id = wallets.create("test", "INR").id();
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var closed = executor.submit(() -> succeeds(() -> wallets.close(id)));
                var paid = executor.submit(() -> succeeds(
                        () -> payments.create(UUID.randomUUID().toString(), id, 100, "INR")));
                assertThat(closed.get()).isNotEqualTo(paid.get());
            }
        }
    }

    private static boolean succeeds(Runnable action) {
        try {
            action.run();
            return true;
        } catch (ApiException e) {
            return false;
        }
    }

    private UUID pay(long amount) {
        return payments.create(UUID.randomUUID().toString(), wallet, amount, "INR").payment().id();
    }

    private long balance() {
        return wallets.get(wallet).balance();
    }

    /** Skips the backoff or lease of a payment that is still open. */
    private void makeDue(UUID id) {
        jdbc.sql("UPDATE payments SET next_attempt_at = now() WHERE id = :id AND status IN ('PENDING', 'PROCESSING')")
                .param("id", id).update();
    }

    private void setStatus(UUID id, String status) {
        jdbc.sql("UPDATE payments SET status = :status WHERE id = :id").param("status", status).param("id", id).update();
    }
}
