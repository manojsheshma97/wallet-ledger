package dev.walletledger.event;

import dev.walletledger.event.WalletEvent.BalanceChanged;
import dev.walletledger.event.WalletEvent.DepositStopped;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.UUID;

/**
 * Saves events in the caller's transaction, so an event exists exactly when the change it describes does.
 * Add balance changes while the wallet's row is locked: that keeps one wallet's events in order.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class Outbox {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    Outbox(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public void balanceChanged(UUID walletId, BalanceChanged change) {
        add("balance.changed", walletId, change);
    }

    public void depositFailed(UUID walletId, DepositStopped deposit) {
        add("deposit.failed", walletId, deposit);
    }

    public void depositNeedsReview(UUID walletId, DepositStopped deposit) {
        add("deposit.needs-review", walletId, deposit);
    }

    private void add(String type, UUID walletId, Object data) {
        var event = new WalletEvent(UUID.randomUUID(), type, walletId, Instant.now(), data);
        jdbc.sql("INSERT INTO outbox (wallet_id, payload) VALUES (:wallet, CAST(:payload AS json))")
                .param("wallet", walletId).param("payload", json.writeValueAsString(event))
                .update();
    }
}
