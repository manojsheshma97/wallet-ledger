package dev.walletledger.ledger;

import dev.walletledger.ApiException;
import dev.walletledger.event.Outbox;
import dev.walletledger.event.WalletEvent.BalanceChanged;
import dev.walletledger.ledger.LedgerTransaction.Type;
import dev.walletledger.wallet.WalletService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class LedgerService {

    /** @param replayed true when the key had already been processed and nothing new was posted */
    public record Result(LedgerTransaction transaction, boolean replayed) {
    }

    private final JdbcClient jdbc;
    private final WalletService wallets;
    private final LimitProperties limits;
    private final Outbox outbox;

    LedgerService(JdbcClient jdbc, WalletService wallets, LimitProperties limits, Outbox outbox) {
        this.jdbc = jdbc;
        this.wallets = wallets;
        this.limits = limits;
        this.outbox = outbox;
    }

    /** Credits money the bank has already confirmed. Joins the caller's transaction. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result deposit(String idempotencyKey, UUID walletId, long amount, String currency) {
        requireCurrency(walletId, currency);
        return post(idempotencyKey, Type.DEPOSIT, wallets.externalAccount(currency), walletId, amount, currency,
                null, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result transfer(String idempotencyKey, UUID from, UUID to, long amount, String currency, String note) {
        if (from.equals(to)) {
            throw ApiException.rejected("SAME_WALLET", "Source and destination must be different wallets");
        }
        requireCurrency(from, currency);
        requireCurrency(to, currency);
        return post(idempotencyKey, Type.TRANSFER, from, to, amount, currency, note, null);
    }

    /** Takes money out of the service. The books are settled at once; no bank is told to pay it out. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result withdraw(String idempotencyKey, UUID walletId, long amount, String currency) {
        requireCurrency(walletId, currency);
        return post(idempotencyKey, Type.WITHDRAWAL, walletId, wallets.externalAccount(currency), amount, currency,
                null, null);
    }

    /**
     * Sends a transfer's money back with a new transaction. It needs no key from the caller: a transfer can
     * be reversed only once, so asking again returns the same reversal.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result reverse(UUID transactionId) {
        var original = jdbc.sql("SELECT * FROM ledger_transactions WHERE id = :id")
                .param("id", transactionId)
                .query(LedgerService::map).optional()
                .orElseThrow(() -> ApiException.notFound("Transaction " + transactionId + " does not exist"));
        if (original.type() != Type.TRANSFER) {
            throw ApiException.rejected("NOT_REVERSIBLE", "Only a transfer between wallets can be reversed");
        }
        return post("reversal:" + transactionId, Type.REVERSAL, original.toAccountId(), original.fromAccountId(),
                original.amount(), original.currency(), null, transactionId);
    }

    /** Newest first. Pass the last id of a page as {@code before} to get the next one. */
    public List<LedgerEntry> entries(UUID walletId, long before, int limit) {
        wallets.get(walletId);
        return jdbc.sql("""
                        SELECT e.*, t.type, t.note, other.owner AS counterparty,
                               EXISTS (SELECT 1 FROM ledger_transactions r WHERE r.reverses_id = t.id) AS reversed
                        FROM ledger_entries e
                        JOIN ledger_transactions t ON t.id = e.transaction_id
                        LEFT JOIN accounts other ON other.type = 'WALLET' AND other.id =
                            CASE e.account_id WHEN t.from_account_id THEN t.to_account_id ELSE t.from_account_id END
                        WHERE e.account_id = :account AND e.id < :before
                        ORDER BY e.id DESC LIMIT :limit""")
                .param("account", walletId).param("before", before).param("limit", limit)
                .query((rs, _) -> new LedgerEntry(
                        rs.getLong("id"),
                        rs.getObject("transaction_id", UUID.class),
                        Type.valueOf(rs.getString("type")),
                        rs.getLong("amount"),
                        rs.getLong("balance_after"),
                        rs.getString("counterparty"),
                        rs.getString("note"),
                        rs.getBoolean("reversed"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    private Result post(String key, Type type, UUID from, UUID to, long amount, String currency,
                        String note, UUID reversesId) {
        // Claims the key. A concurrent request with the same key waits here until this one commits
        // (and then sees a conflict) or rolls back (and then does the work itself).
        var id = UUID.randomUUID();
        int claimed = jdbc.sql("""
                        INSERT INTO ledger_transactions
                            (id, idempotency_key, type, from_account_id, to_account_id, amount, currency,
                             note, reverses_id)
                        VALUES (:id, :key, :type, :from, :to, :amount, :currency, :note, :reverses)
                        ON CONFLICT (idempotency_key) DO NOTHING""")
                .param("id", id).param("key", key).param("type", type.name())
                .param("from", from).param("to", to).param("amount", amount).param("currency", currency)
                .param("note", note).param("reverses", reversesId)
                .update();
        var transaction = findByKey(key);
        if (claimed == 0) {
            var sameRequest = transaction.type() == type
                    && transaction.fromAccountId().equals(from)
                    && transaction.toAccountId().equals(to)
                    && transaction.amount() == amount
                    && transaction.currency().equals(currency)
                    && Objects.equals(transaction.note(), note);
            if (!sameRequest) {
                throw ApiException.idempotencyConflict();
            }
            return new Result(transaction, true);
        }

        var balances = lockBalances(from, to);
        if (type != Type.DEPOSIT && balances.get(from) < amount) {
            throw ApiException.rejected("INSUFFICIENT_FUNDS", "The source wallet does not have enough money");
        }
        if (type == Type.TRANSFER || type == Type.WITHDRAWAL) {
            checkLimits(id, from, amount);
        }
        applyEntry(transaction, from, -amount, Math.subtractExact(balances.get(from), amount));
        applyEntry(transaction, to, amount, Math.addExact(balances.get(to), amount));
        return new Result(transaction, false);
    }

    /** Runs while the sender's row is locked, so payments sent together cannot slip past the daily limit. */
    private void checkLimits(UUID transactionId, UUID from, long amount) {
        if (amount > limits.perPayment()) {
            throw ApiException.overLimit("PAYMENT_LIMIT",
                    "One payment can be at most " + limits.perPayment(), limits.perPayment());
        }
        long sentToday = jdbc.sql("""
                        SELECT coalesce(sum(t.amount), 0) FROM ledger_transactions t
                        WHERE t.from_account_id = :from AND t.type IN ('TRANSFER', 'WITHDRAWAL') AND t.id <> :id
                          AND t.created_at >= date_trunc('day', now(), 'UTC')
                          AND NOT EXISTS (SELECT 1 FROM ledger_transactions r WHERE r.reverses_id = t.id)""")
                .param("from", from).param("id", transactionId)
                .query(Long.class).single();
        if (sentToday + amount > limits.perDay()) {
            throw ApiException.overLimit("DAILY_LIMIT",
                    "A wallet can send at most " + limits.perDay() + " a day", limits.perDay());
        }
    }

    /**
     * Refuses closed wallets. Locks both rows in id order, so opposite transfers between two wallets cannot deadlock.
     * NO KEY UPDATE rather than UPDATE, because the foreign keys on the row inserted above already hold
     * KEY SHARE locks on these accounts, and two requests would deadlock upgrading past each other.
     */
    private HashMap<UUID, Long> lockBalances(UUID a, UUID b) {
        var balances = new HashMap<UUID, Long>();
        jdbc.sql("SELECT id, balance, closed_at FROM accounts WHERE id IN (:a, :b) ORDER BY id FOR NO KEY UPDATE")
                .param("a", a).param("b", b)
                .query(rs -> {
                    if (rs.getObject("closed_at") != null) {
                        throw ApiException.walletClosed(rs.getObject("id"));
                    }
                    balances.put(rs.getObject("id", UUID.class), rs.getLong("balance"));
                });
        return balances;
    }

    private void applyEntry(LedgerTransaction transaction, UUID accountId, long amount, long balanceAfter) {
        jdbc.sql("UPDATE accounts SET balance = :balance WHERE id = :id")
                .param("balance", balanceAfter).param("id", accountId)
                .update();
        jdbc.sql("""
                        INSERT INTO ledger_entries (transaction_id, account_id, amount, balance_after)
                        VALUES (:transaction, :account, :amount, :balance)""")
                .param("transaction", transaction.id()).param("account", accountId)
                .param("amount", amount).param("balance", balanceAfter)
                .update();
        boolean external = switch (transaction.type()) {
            case DEPOSIT -> accountId.equals(transaction.fromAccountId());
            case WITHDRAWAL -> accountId.equals(transaction.toAccountId());
            case TRANSFER, REVERSAL -> false;
        };
        if (!external) {
            outbox.balanceChanged(accountId, new BalanceChanged(transaction.id(), transaction.type().name(),
                    amount, balanceAfter, transaction.currency()));
        }
    }

    private LedgerTransaction findByKey(String key) {
        return jdbc.sql("SELECT * FROM ledger_transactions WHERE idempotency_key = :key")
                .param("key", key)
                .query(LedgerService::map)
                .single();
    }

    private static LedgerTransaction map(ResultSet rs, int row) throws SQLException {
        return new LedgerTransaction(
                rs.getObject("id", UUID.class),
                Type.valueOf(rs.getString("type")),
                rs.getObject("from_account_id", UUID.class),
                rs.getObject("to_account_id", UUID.class),
                rs.getLong("amount"),
                rs.getString("currency"),
                rs.getString("note"),
                rs.getObject("reverses_id", UUID.class),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }

    private void requireCurrency(UUID walletId, String currency) {
        var wallet = wallets.get(walletId);
        if (!wallet.currency().equals(currency)) {
            throw ApiException.rejected("CURRENCY_MISMATCH",
                    "Wallet " + walletId + " holds " + wallet.currency() + ", not " + currency);
        }
    }
}
