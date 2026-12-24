package dev.walletledger;

import dev.walletledger.bank.fake.FakeBank;
import dev.walletledger.payment.PaymentWorkers;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.IOException;
import java.io.UncheckedIOException;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "payments.scheduler-enabled=false", // tests call the worker and the publisher themselves
        "events.scheduler-enabled=false",
        "payments.max-attempts=3",
        "payments.backoff=1h",
        "payments.max-backoff=1h",
        "bank.timeout=300ms"
})
@AutoConfigureMockMvc
@Import(PaymentWorkers.class)
public abstract class IntegrationTest {

    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:15");

    protected static final FakeBank BANK;

    static {
        POSTGRES.start();
        try {
            BANK = new FakeBank(0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @DynamicPropertySource
    static void bank(DynamicPropertyRegistry registry) {
        registry.add("bank.url", BANK::url);
    }

    @Autowired
    protected JdbcClient jdbc;
    @Autowired
    protected CircuitBreaker breaker;

    @BeforeEach
    void startWithAHealthyBankAndNoPayments() {
        BANK.setMode(FakeBank.Mode.UP);
        breaker.reset();
        jdbc.sql("DELETE FROM payments").update();
        jdbc.sql("DELETE FROM outbox").update();
    }

    /** Whatever a test did, the books must still agree. */
    @AfterEach
    void balancesMatchTheLedger() {
        assertThat(jdbc.sql("""
                SELECT count(*) FROM accounts a WHERE a.balance <>
                    (SELECT coalesce(sum(e.amount), 0) FROM ledger_entries e WHERE e.account_id = a.id)""")
                .query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT sum(balance) FROM accounts").query(Long.class).single()).isZero();
        // A payment is COMPLETED exactly when its money is in the ledger.
        assertThat(jdbc.sql("""
                SELECT count(*) FROM payments p WHERE (p.status = 'COMPLETED') <>
                    EXISTS (SELECT 1 FROM ledger_transactions t WHERE t.idempotency_key = 'payment:' || p.id)""")
                .query(Long.class).single()).isZero();
    }
}
