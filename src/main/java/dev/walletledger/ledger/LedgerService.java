package dev.walletledger.ledger;

import dev.walletledger.ApiException;
import dev.walletledger.ledger.LedgerTransaction.Type;
import dev.walletledger.wallet.WalletService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

@Service
public class LedgerService {

    /** @param replayed true when the key had already been processed and nothing new was posted */
    public record Result(LedgerTransaction transaction, boolean replayed) {
    }

    private final JdbcClient jdbc;
    private final WalletService wallets;

    LedgerService(JdbcClient jdbc, WalletService wallets) {
        this.jdbc = jdbc;
        this.wallets = wallets;
    }

    /** Credits money the bank has already confirmed. Joins the caller's transaction. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result deposit(String idempotencyKey, UUID walletId, long amount, String currency) {
        requireCurrency(walletId, currency);
        return post(idempotencyKey, Type.DEPOSIT, wallets.externalAccount(currency), walletId, amount, currency);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result transfer(String idempotencyKey, UUID from, UUID to, long amount, String currency) {
        if (from.equals(to)) {
            throw ApiException.rejected("SAME_WALLET", "Source and destination must be different wallets");
        }
        requireCurrency(from, currency);
        requireCurrency(to, currency);
        return post(idempotencyKey, Type.TRANSFER, from, to, amount, currency);
    }

    /** Newest first. Pass the last id of a page as {@code before} to get the next one. */
    public List<LedgerEntry> entries(UUID walletId, long before, int limit) {
        wallets.get(walletId);
        return jdbc.sql("""
                        SELECT * FROM ledger_entries
                        WHERE account_id = :account AND id < :before
                        ORDER BY id DESC LIMIT :limit""")
                .param("account", walletId).param("before", before).param("limit", limit)
                .query((rs, _) -> new LedgerEntry(
                        rs.getLong("id"),
                        rs.getObject("transaction_id", UUID.class),
                        rs.getLong("amount"),
                        rs.getLong("balance_after"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    private Result post(String key, Type type, UUID from, UUID to, long amount, String currency) {
        // Claims the key. A concurrent request with the same key waits here until this one commits
        // (and then sees a conflict) or rolls back (and then does the work itself).
        var id = UUID.randomUUID();
        int claimed = jdbc.sql("""
                        INSERT INTO ledger_transactions
                            (id, idempotency_key, type, from_account_id, to_account_id, amount, currency)
                        VALUES (:id, :key, :type, :from, :to, :amount, :currency)
                        ON CONFLICT (idempotency_key) DO NOTHING""")
                .param("id", id).param("key", key).param("type", type.name())
                .param("from", from).param("to", to).param("amount", amount).param("currency", currency)
                .update();
        var transaction = findByKey(key);
        if (claimed == 0) {
            var sameRequest = transaction.type() == type
                    && transaction.fromAccountId().equals(from)
                    && transaction.toAccountId().equals(to)
                    && transaction.amount() == amount
                    && transaction.currency().equals(currency);
            if (!sameRequest) {
                throw ApiException.idempotencyConflict();
            }
            return new Result(transaction, true);
        }

        var balances = lockBalances(from, to);
        if (type == Type.TRANSFER && balances.get(from) < amount) {
            throw ApiException.rejected("INSUFFICIENT_FUNDS", "The source wallet does not have enough money");
        }
        applyEntry(id, from, -amount, Math.subtractExact(balances.get(from), amount));
        applyEntry(id, to, amount, Math.addExact(balances.get(to), amount));
        return new Result(transaction, false);
    }

    /**
     * Locks both rows in id order, so opposite transfers between two wallets cannot deadlock.
     * NO KEY UPDATE rather than UPDATE, because the foreign keys on the row inserted above already hold
     * KEY SHARE locks on these accounts, and two requests would deadlock upgrading past each other.
     */
    private HashMap<UUID, Long> lockBalances(UUID a, UUID b) {
        var balances = new HashMap<UUID, Long>();
        jdbc.sql("SELECT id, balance FROM accounts WHERE id IN (:a, :b) ORDER BY id FOR NO KEY UPDATE")
                .param("a", a).param("b", b)
                .query(rs -> {
                    balances.put(rs.getObject("id", UUID.class), rs.getLong("balance"));
                });
        return balances;
    }

    private void applyEntry(UUID transactionId, UUID accountId, long amount, long balanceAfter) {
        jdbc.sql("UPDATE accounts SET balance = :balance WHERE id = :id")
                .param("balance", balanceAfter).param("id", accountId)
                .update();
        jdbc.sql("""
                        INSERT INTO ledger_entries (transaction_id, account_id, amount, balance_after)
                        VALUES (:transaction, :account, :amount, :balance)""")
                .param("transaction", transactionId).param("account", accountId)
                .param("amount", amount).param("balance", balanceAfter)
                .update();
    }

    private LedgerTransaction findByKey(String key) {
        return jdbc.sql("SELECT * FROM ledger_transactions WHERE idempotency_key = :key")
                .param("key", key)
                .query((rs, _) -> new LedgerTransaction(
                        rs.getObject("id", UUID.class),
                        Type.valueOf(rs.getString("type")),
                        rs.getObject("from_account_id", UUID.class),
                        rs.getObject("to_account_id", UUID.class),
                        rs.getLong("amount"),
                        rs.getString("currency"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .single();
    }

    private void requireCurrency(UUID walletId, String currency) {
        var wallet = wallets.get(walletId);
        if (!wallet.currency().equals(currency)) {
            throw ApiException.rejected("CURRENCY_MISMATCH",
                    "Wallet " + walletId + " holds " + wallet.currency() + ", not " + currency);
        }
    }
}
