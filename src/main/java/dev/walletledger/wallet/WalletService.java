package dev.walletledger.wallet;

import dev.walletledger.ApiException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Service
public class WalletService {

    private final JdbcClient jdbc;

    WalletService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Wallet create(String owner, String currency) {
        externalAccount(currency);
        var id = UUID.randomUUID();
        jdbc.sql("INSERT INTO accounts (id, type, owner, currency) VALUES (:id, 'WALLET', :owner, :currency)")
                .param("id", id).param("owner", owner).param("currency", currency)
                .update();
        return get(id);
    }

    public Wallet get(UUID id) {
        return jdbc.sql("SELECT * FROM accounts WHERE id = :id AND type = 'WALLET'")
                .param("id", id)
                .query(WalletService::map)
                .optional()
                .orElseThrow(() -> ApiException.notFound("Wallet " + id + " does not exist"));
    }

    /** Newest first. Pass the last id of a page as {@code before} to get the next one. */
    public List<Wallet> list(UUID before, int limit) {
        return jdbc.sql("""
                        SELECT * FROM accounts
                        WHERE type = 'WALLET' AND (CAST(:before AS uuid) IS NULL OR (created_at, id) <
                            (SELECT created_at, id FROM accounts WHERE id = CAST(:before AS uuid)))
                        ORDER BY created_at DESC, id DESC LIMIT :limit""")
                .param("before", before).param("limit", limit)
                .query(WalletService::map).list();
    }

    /**
     * Closes an empty wallet for good. The row lock keeps money from moving meanwhile, and
     * {@link #lockForDeposit} keeps a new deposit from starting. Closing twice changes nothing.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Wallet close(UUID id) {
        get(id);
        jdbc.sql("SELECT id FROM accounts WHERE id = :id FOR NO KEY UPDATE").param("id", id).query(UUID.class).single();
        var wallet = get(id);
        if (wallet.closedAt() != null) {
            return wallet;
        }
        if (wallet.balance() != 0) {
            throw ApiException.rejected("WALLET_NOT_EMPTY", "Move the money out before closing the wallet");
        }
        boolean waiting = jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM payments
                                       WHERE wallet_id = :id AND status NOT IN ('COMPLETED', 'FAILED'))""")
                .param("id", id).query(Boolean.class).single();
        if (waiting) {
            throw ApiException.rejected("DEPOSIT_IN_PROGRESS", "A deposit to this wallet has not finished yet");
        }
        jdbc.sql("UPDATE accounts SET closed_at = now() WHERE id = :id").param("id", id).update();
        return get(id);
    }

    /** Reads a wallet and stops it from being closed until the caller's transaction ends. */
    public Wallet lockForDeposit(UUID id) {
        get(id);
        jdbc.sql("SELECT id FROM accounts WHERE id = :id FOR SHARE").param("id", id).query(UUID.class).single();
        return get(id);
    }

    /** The account that stands for money outside this service. */
    public UUID externalAccount(String currency) {
        return jdbc.sql("SELECT id FROM accounts WHERE type = 'SYSTEM' AND currency = :currency")
                .param("currency", currency)
                .query(UUID.class)
                .optional()
                .orElseThrow(() -> ApiException.rejected("UNSUPPORTED_CURRENCY", currency + " is not supported"));
    }

    private static Wallet map(ResultSet rs, int row) throws SQLException {
        var closedAt = rs.getObject("closed_at", OffsetDateTime.class);
        return new Wallet(
                rs.getObject("id", UUID.class),
                rs.getString("owner"),
                rs.getString("currency"),
                rs.getLong("balance"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                closedAt == null ? null : closedAt.toInstant());
    }
}
