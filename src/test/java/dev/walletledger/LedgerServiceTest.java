package dev.walletledger;

import dev.walletledger.ledger.LedgerService;
import dev.walletledger.wallet.WalletService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LedgerServiceTest extends IntegrationTest {

    @Autowired
    LedgerService ledger;
    @Autowired
    WalletService wallets;
    @Autowired
    TransactionTemplate tx;

    @Test
    void concurrentSpendingNeverOverdraws() throws Exception {
        var from = walletWith(1_000);
        var to = walletWith(0);

        var outcomes = together(50, _ -> attempt(() -> ledger.transfer(key(), from, to, 100, "INR", null)));

        assertThat(outcomes).filteredOn("ok"::equals).hasSize(10);
        assertThat(outcomes).filteredOn("INSUFFICIENT_FUNDS"::equals).hasSize(40);
        assertThat(balance(from)).isZero();
        assertThat(balance(to)).isEqualTo(1_000);
    }

    @Test
    void oppositeTransfersDoNotDeadlock() throws Exception {
        var a = walletWith(10_000);
        var b = walletWith(10_000);

        var outcomes = together(100, i -> attempt(() -> i % 2 == 0
                ? ledger.transfer(key(), a, b, 10, "INR", null)
                : ledger.transfer(key(), b, a, 10, "INR", null)));

        assertThat(outcomes).containsOnly("ok");
        assertThat(balance(a)).isEqualTo(10_000);
        assertThat(balance(b)).isEqualTo(10_000);
    }

    @Test
    void concurrentDuplicatesMoveMoneyOnce() throws Exception {
        var from = walletWith(1_000);
        var to = walletWith(0);
        var key = key();

        var results = together(20, _ -> ledger.transfer(key, from, to, 100, "INR", null));

        assertThat(results).filteredOn(r -> !r.replayed()).hasSize(1);
        assertThat(results).extracting(r -> r.transaction().id()).containsOnly(results.getFirst().transaction().id());
        assertThat(balance(to)).isEqualTo(100);
    }

    @Test
    void aFailedTransferDoesNotUseUpItsKey() {
        var from = walletWith(0);
        var to = walletWith(0);
        var key = key();

        assertThat(attempt(() -> ledger.transfer(key, from, to, 100, "INR", null))).isEqualTo("INSUFFICIENT_FUNDS");
        ledger.deposit(key(), from, 100, "INR");

        assertThat(ledger.transfer(key, from, to, 100, "INR", null).replayed()).isFalse();
        assertThat(balance(to)).isEqualTo(100);
    }

    @Test
    void databaseRefusesUnbalancedOrRewrittenHistory() {
        var from = walletWith(500);
        var to = walletWith(0);
        var id = ledger.transfer(key(), from, to, 100, "INR", null).transaction().id();

        assertThatThrownBy(() -> tx.executeWithoutResult(_ -> jdbc.sql("""
                        INSERT INTO ledger_entries (transaction_id, account_id, amount, balance_after)
                        VALUES (:tx, :account, 1, 1)""")
                .param("tx", id).param("account", to).update()))
                .hasStackTraceContaining("is unbalanced");
        assertThatThrownBy(() -> jdbc.sql("UPDATE ledger_entries SET amount = 1").update())
                .isInstanceOf(DataAccessException.class).hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM ledger_transactions").update())
                .isInstanceOf(DataAccessException.class).hasMessageContaining("append-only");
    }

    @Test
    void reversalReturnsTheMoneyOnce() throws Exception {
        var from = walletWith(500);
        var to = walletWith(0);
        var id = ledger.transfer(key(), from, to, 200, "INR", null).transaction().id();

        var results = together(10, _ -> ledger.reverse(id));

        assertThat(results).filteredOn(r -> !r.replayed()).hasSize(1);
        assertThat(balance(from)).isEqualTo(500);
        assertThat(balance(to)).isZero();
        var reversal = results.getFirst().transaction().id();
        assertThat(attempt(() -> ledger.reverse(reversal))).isEqualTo("NOT_REVERSIBLE");
    }

    @Test
    void reversalNeedsTheMoneyToStillBeThere() {
        var from = walletWith(500);
        var to = walletWith(0);
        var id = ledger.transfer(key(), from, to, 200, "INR", null).transaction().id();
        ledger.withdraw(key(), to, 1, "INR");

        assertThat(attempt(() -> ledger.reverse(id))).isEqualTo("INSUFFICIENT_FUNDS");
        ledger.deposit(key(), to, 1, "INR");
        assertThat(ledger.reverse(id).replayed()).isFalse();
    }

    @Test
    void concurrentWithdrawalsNeverOverdraw() throws Exception {
        var from = walletWith(1_000);

        var outcomes = together(30, _ -> attempt(() -> ledger.withdraw(key(), from, 100, "INR")));

        assertThat(outcomes).filteredOn("ok"::equals).hasSize(10);
        assertThat(balance(from)).isZero();
    }

    @Test
    void limitsHoldEvenWhenPaymentsArriveTogether() throws Exception {
        long most = 5_000_000;
        var from = walletWith(10 * most);
        var to = walletWith(0);
        assertThat(attempt(() -> ledger.transfer(key(), from, to, most + 1, "INR", null))).isEqualTo("PAYMENT_LIMIT");

        var outcomes = together(8, i -> attempt(() -> i % 2 == 0
                ? ledger.transfer(key(), from, to, most, "INR", null)
                : ledger.withdraw(key(), from, most, "INR")));

        assertThat(outcomes).filteredOn("ok"::equals).hasSize(4);
        assertThat(outcomes).filteredOn("DAILY_LIMIT"::equals).hasSize(4);
        assertThat(balance(from)).isEqualTo(6 * most);
    }

    @Test
    void aReversedTransferGivesBackTheDailyLimit() {
        long most = 5_000_000;
        var from = walletWith(5 * most);
        var to = walletWith(0);
        UUID last = null;
        for (int i = 0; i < 4; i++) {
            last = ledger.transfer(key(), from, to, most, "INR", null).transaction().id();
        }
        assertThat(attempt(() -> ledger.transfer(key(), from, to, 1, "INR", null))).isEqualTo("DAILY_LIMIT");
        ledger.reverse(last);
        assertThat(attempt(() -> ledger.transfer(key(), from, to, 1, "INR", null))).isEqualTo("ok");
    }

    @Test
    void aClosedWalletNeverReceivesMoney() throws Exception {
        for (int round = 0; round < 10; round++) {
            var from = walletWith(100);
            var to = walletWith(0);
            var outcomes = together(2, i -> attempt(() -> i == 0
                    ? wallets.close(to)
                    : ledger.transfer(key(), from, to, 100, "INR", null)));
            assertThat(outcomes).filteredOn("ok"::equals).hasSize(1);
            assertThat(wallets.get(to).closedAt() == null).isEqualTo(balance(to) == 100);
        }
    }

    private UUID walletWith(long amount) {
        var id = wallets.create("test", "INR").id();
        if (amount > 0) {
            ledger.deposit(key(), id, amount, "INR");
        }
        return id;
    }

    private long balance(UUID id) {
        return wallets.get(id).balance();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    /** "ok", or the error code of a business rejection. Anything else, such as a deadlock, propagates. */
    private static String attempt(Callable<?> action) {
        try {
            action.call();
            return "ok";
        } catch (ApiException e) {
            return (String) e.getBody().getProperties().get("code");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private interface Task<T> {
        T run(int index) throws Exception;
    }

    private static <T> List<T> together(int count, Task<T> task) throws Exception {
        var start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<T>>();
            for (int i = 0; i < count; i++) {
                int index = i;
                futures.add(executor.submit(() -> {
                    start.await();
                    return task.run(index);
                }));
            }
            start.countDown();
            var results = new ArrayList<T>();
            for (var future : futures) {
                results.add(future.get());
            }
            return results;
        }
    }
}
