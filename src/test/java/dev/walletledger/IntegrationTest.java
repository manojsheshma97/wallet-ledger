package dev.walletledger;

import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@AutoConfigureMockMvc
abstract class IntegrationTest {

    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:15");

    static {
        POSTGRES.start();
    }

    @Autowired
    JdbcClient jdbc;

    /** Whatever a test did, the books must still agree. */
    @AfterEach
    void balancesMatchTheLedger() {
        assertThat(jdbc.sql("""
                SELECT count(*) FROM accounts a WHERE a.balance <>
                    (SELECT coalesce(sum(e.amount), 0) FROM ledger_entries e WHERE e.account_id = a.id)""")
                .query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT sum(balance) FROM accounts").query(Long.class).single()).isZero();
    }
}
