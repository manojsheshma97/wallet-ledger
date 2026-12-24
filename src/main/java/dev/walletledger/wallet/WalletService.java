package dev.walletledger.wallet;

import dev.walletledger.ApiException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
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
                .query((rs, _) -> new Wallet(
                        rs.getObject("id", UUID.class),
                        rs.getString("owner"),
                        rs.getString("currency"),
                        rs.getLong("balance"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .optional()
                .orElseThrow(() -> ApiException.notFound("Wallet " + id + " does not exist"));
    }

    /** The account that stands for money outside this service. */
    public UUID externalAccount(String currency) {
        return jdbc.sql("SELECT id FROM accounts WHERE type = 'SYSTEM' AND currency = :currency")
                .param("currency", currency)
                .query(UUID.class)
                .optional()
                .orElseThrow(() -> ApiException.rejected("UNSUPPORTED_CURRENCY", currency + " is not supported"));
    }
}
