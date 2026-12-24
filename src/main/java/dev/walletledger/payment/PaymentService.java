package dev.walletledger.payment;

import dev.walletledger.ApiException;
import dev.walletledger.event.Outbox;
import dev.walletledger.event.WalletEvent.DepositStopped;
import dev.walletledger.ledger.LedgerService;
import dev.walletledger.payment.Payment.Status;
import dev.walletledger.wallet.WalletService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Owns every change of a payment's state. */
@Service
public class PaymentService {

    /** @param replayed true when the key had already been used for this same deposit */
    public record Result(Payment payment, boolean replayed) {
    }

    private final JdbcClient jdbc;
    private final WalletService wallets;
    private final LedgerService ledger;
    private final PaymentProperties properties;
    private final Outbox outbox;

    PaymentService(JdbcClient jdbc, WalletService wallets, LedgerService ledger, PaymentProperties properties,
                   Outbox outbox) {
        this.jdbc = jdbc;
        this.wallets = wallets;
        this.ledger = ledger;
        this.properties = properties;
        this.outbox = outbox;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result create(String idempotencyKey, UUID walletId, long amount, String currency) {
        var wallet = wallets.lockForDeposit(walletId);
        if (!wallet.currency().equals(currency)) {
            throw ApiException.rejected("CURRENCY_MISMATCH",
                    "Wallet " + walletId + " holds " + wallet.currency() + ", not " + currency);
        }
        int created = jdbc.sql("""
                        INSERT INTO payments (id, idempotency_key, wallet_id, amount, currency)
                        VALUES (:id, :key, :wallet, :amount, :currency)
                        ON CONFLICT (idempotency_key) DO NOTHING""")
                .param("id", UUID.randomUUID()).param("key", idempotencyKey)
                .param("wallet", walletId).param("amount", amount).param("currency", currency)
                .update();
        var payment = jdbc.sql("SELECT * FROM payments WHERE idempotency_key = :key")
                .param("key", idempotencyKey)
                .query(PaymentService::map).single();
        if (!payment.walletId().equals(walletId) || payment.amount() != amount
                || !payment.currency().equals(currency)) {
            throw ApiException.idempotencyConflict();
        }
        if (created == 1 && wallet.closedAt() != null) {
            throw ApiException.walletClosed(walletId);
        }
        return new Result(payment, created == 0);
    }

    public Payment get(UUID id) {
        return jdbc.sql("SELECT * FROM payments WHERE id = :id")
                .param("id", id)
                .query(PaymentService::map).optional()
                .orElseThrow(() -> ApiException.notFound("Payment " + id + " does not exist"));
    }

    /** Newest first. Null filters match everything. */
    public List<Payment> list(UUID walletId, Status status, int limit) {
        return jdbc.sql("""
                        SELECT * FROM payments
                        WHERE (CAST(:wallet AS uuid) IS NULL OR wallet_id = CAST(:wallet AS uuid))
                          AND (CAST(:status AS text) IS NULL OR status = CAST(:status AS text))
                        ORDER BY created_at DESC, id DESC LIMIT :limit""")
                .param("wallet", walletId).param("status", status == null ? null : status.name())
                .param("limit", limit)
                .query(PaymentService::map).list();
    }

    /**
     * Takes one due payment for the caller to send to the bank. SKIP LOCKED keeps workers off each other's
     * rows. The claim is a lease: if the worker dies, the payment becomes due again when it runs out.
     */
    Optional<Payment> claimNext() {
        return jdbc.sql("""
                        UPDATE payments
                        SET status = 'PROCESSING', attempts = attempts + 1, updated_at = now(),
                            next_attempt_at = now() + :lease * interval '1 millisecond'
                        WHERE id = (SELECT id FROM payments
                                    WHERE status IN ('PENDING', 'PROCESSING') AND next_attempt_at <= now()
                                    ORDER BY next_attempt_at LIMIT 1
                                    FOR UPDATE SKIP LOCKED)
                        RETURNING *""")
                .param("lease", properties.lease().toMillis())
                .query(PaymentService::map).optional();
    }

    /** Marks the payment done and credits the wallet, both or neither. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    void complete(Payment claimed, String bankReference) {
        int updated = jdbc.sql("""
                        UPDATE payments SET status = 'COMPLETED', bank_reference = :reference, updated_at = now()
                        WHERE id = :id AND status = 'PROCESSING' AND attempts = :attempts""")
                .param("reference", bankReference)
                .param("id", claimed.id()).param("attempts", claimed.attempts())
                .update();
        if (updated == 1) {
            ledger.deposit("payment:" + claimed.id(), claimed.walletId(), claimed.amount(), claimed.currency());
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    void fail(Payment claimed, String reason) {
        int updated = jdbc.sql("""
                        UPDATE payments SET status = 'FAILED', failure_reason = :reason, updated_at = now()
                        WHERE id = :id AND status = 'PROCESSING' AND attempts = :attempts""")
                .param("reason", reason)
                .param("id", claimed.id()).param("attempts", claimed.attempts())
                .update();
        if (updated == 1) {
            outbox.depositFailed(claimed.walletId(), stopped(claimed, reason));
        }
    }

    /** The bank gave no clear answer. Never FAILED: it may have taken the money before the reply was lost. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    void retryLater(Payment claimed) {
        var next = claimed.attempts() >= properties.maxAttempts() ? Status.NEEDS_REVIEW : Status.PENDING;
        int updated = jdbc.sql("""
                        UPDATE payments SET status = :status, updated_at = now(),
                            next_attempt_at = now() + :delay * interval '1 millisecond'
                        WHERE id = :id AND status = 'PROCESSING' AND attempts = :attempts""")
                .param("status", next.name())
                .param("delay", properties.delayAfter(claimed.attempts()).toMillis())
                .param("id", claimed.id()).param("attempts", claimed.attempts())
                .update();
        if (updated == 1 && next == Status.NEEDS_REVIEW) {
            outbox.depositNeedsReview(claimed.walletId(), stopped(claimed, null));
        }
    }

    private static DepositStopped stopped(Payment payment, String reason) {
        return new DepositStopped(payment.id(), payment.amount(), payment.currency(), reason);
    }

    /** Gives a payment one more attempt. Safe because the bank charges a payment id at most once. */
    public Payment retryAfterReview(UUID id) {
        get(id);
        int updated = jdbc.sql("""
                        UPDATE payments SET status = 'PENDING', next_attempt_at = now(), updated_at = now()
                        WHERE id = :id AND status = 'NEEDS_REVIEW'""")
                .param("id", id).update();
        if (updated == 0) {
            throw ApiException.rejected("NOT_IN_REVIEW", "Only a payment in NEEDS_REVIEW can be retried");
        }
        return get(id);
    }

    private static Payment map(ResultSet rs, int row) throws SQLException {
        return new Payment(
                rs.getObject("id", UUID.class),
                rs.getObject("wallet_id", UUID.class),
                rs.getLong("amount"),
                rs.getString("currency"),
                Status.valueOf(rs.getString("status")),
                rs.getInt("attempts"),
                rs.getString("failure_reason"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }
}
