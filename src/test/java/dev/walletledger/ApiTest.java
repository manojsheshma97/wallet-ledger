package dev.walletledger;

import com.jayway.jsonpath.JsonPath;
import dev.walletledger.payment.PaymentWorkers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ApiTest extends IntegrationTest {

    @Autowired
    MockMvc mvc;
    @Autowired
    PaymentWorkers workers;

    @Test
    void depositTransferAndReadHistory() throws Exception {
        var alice = wallet("INR");
        var bob = wallet("INR");
        fund(alice, 500);
        transfer(key(), alice, bob, 200, "INR").andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "false"));

        mvc.perform(get("/wallets/{id}", bob)).andExpect(jsonPath("$.balance").value(200));
        mvc.perform(get("/wallets/{id}/entries", alice))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].amount").value(-200))
                .andExpect(jsonPath("$[0].balanceAfter").value(300));
        mvc.perform(get("/wallets/{id}/entries?limit=1", alice)).andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void depositIsAcceptedThenCredited() throws Exception {
        var alice = wallet("INR");
        var key = key();
        var location = deposit(alice, key, 500).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getHeader("Location");
        mvc.perform(get("/wallets/{id}", alice)).andExpect(jsonPath("$.balance").value(0));

        workers.runDue();

        mvc.perform(get(location)).andExpect(jsonPath("$.status").value("COMPLETED"));
        mvc.perform(get("/wallets/{id}", alice)).andExpect(jsonPath("$.balance").value(500));
        deposit(alice, key, 500).andExpect(status().isAccepted())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.status").value("COMPLETED"));
        deposit(alice, key, 501).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
        workers.runDue();
        mvc.perform(get("/wallets/{id}", alice)).andExpect(jsonPath("$.balance").value(500));
    }

    @Test
    void repeatedTransferReplaysAndChangedRequestConflicts() throws Exception {
        var alice = wallet("INR");
        var bob = wallet("INR");
        fund(alice, 500);
        var key = key();
        var first = transfer(key, alice, bob, 200, "INR").andReturn().getResponse().getContentAsString();

        transfer(key, alice, bob, 200, "INR").andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(JsonPath.<String>read(first, "$.id")));
        transfer(key, alice, bob, 201, "INR").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
        mvc.perform(get("/wallets/{id}", bob)).andExpect(jsonPath("$.balance").value(200));
    }

    @Test
    void rejectsBadRequests() throws Exception {
        var inr = wallet("INR");
        var usd = wallet("USD");
        transfer(key(), inr, usd, 1, "INR").andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("CURRENCY_MISMATCH"));
        transfer(key(), inr, inr, 1, "INR").andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("SAME_WALLET"));
        transfer(key(), inr, wallet("INR"), 1, "INR").andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_FUNDS"));
        transfer(key(), inr, UUID.randomUUID().toString(), 1, "INR").andExpect(status().isNotFound());
        deposit(inr, key(), 0).andExpect(status().isBadRequest());
        deposit(inr, key(), -5).andExpect(status().isBadRequest());
        deposit(inr, " ", 5).andExpect(status().isBadRequest());
        deposit(usd, key(), 5).andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("CURRENCY_MISMATCH"));
        transfer("payment:" + key(), inr, usd, 1, "INR").andExpect(status().isBadRequest());
        mvc.perform(get("/payments/{id}", UUID.randomUUID())).andExpect(status().isNotFound());
        mvc.perform(post("/wallets/{id}/deposits", inr).contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":5,\"currency\":\"INR\"}")).andExpect(status().isBadRequest());
        mvc.perform(post("/wallets").contentType(MediaType.APPLICATION_JSON)
                .content("{\"owner\":\"a\",\"currency\":\"ZZZ\"}")).andExpect(status().is(422));
    }

    @Test
    void externalAccountIsNotReachableAsAWallet() throws Exception {
        var external = jdbc.sql("SELECT id FROM accounts WHERE type = 'SYSTEM' AND currency = 'INR'")
                .query(UUID.class).single().toString();
        transfer(key(), external, wallet("INR"), 1, "INR").andExpect(status().isNotFound());
        mvc.perform(get("/wallets/{id}", external)).andExpect(status().isNotFound());
    }

    private String wallet(String currency) throws Exception {
        var body = mvc.perform(post("/wallets").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"owner\":\"test\",\"currency\":\"%s\"}".formatted(currency)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    private void fund(String wallet, long amount) throws Exception {
        deposit(wallet, key(), amount).andExpect(status().isAccepted());
        workers.runDue();
    }

    private ResultActions deposit(String wallet, String key, long amount) throws Exception {
        return mvc.perform(post("/wallets/{id}/deposits", wallet).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":%d,\"currency\":\"INR\"}".formatted(amount)));
    }

    private ResultActions transfer(String key, String from, String to, long amount, String currency) throws Exception {
        return mvc.perform(post("/transfers").header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"fromWalletId\":\"%s\",\"toWalletId\":\"%s\",\"amount\":%d,\"currency\":\"%s\"}"
                        .formatted(from, to, amount, currency)));
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }
}
