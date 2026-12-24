package dev.walletledger.bank.fake;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A pretend bank on a real local port, for development and tests. It forgets everything when it stops.
 * {@code POST /charges} takes a charge. {@code PUT /mode/DOWN} (or any other {@link Mode}) makes it misbehave.
 */
public class FakeBank implements AutoCloseable {

    public enum Mode {
        UP,
        /** Refuses every request without charging. */
        DOWN,
        /** Charges, but answers after 5 seconds. */
        SLOW,
        /** Charges, then drops the connection, so the caller cannot tell. */
        LOSE_REPLIES
    }

    /** Charges above this are declined. */
    public static final long LIMIT = 10_000_000;

    private final HttpServer server;
    private final JsonMapper json = JsonMapper.builder().build();
    private final Map<UUID, Map<String, Object>> charges = new ConcurrentHashMap<>();
    private final AtomicInteger requests = new AtomicInteger();
    private volatile Mode mode = Mode.UP;

    private record ChargeRequest(UUID reference, long amount, String currency) {
    }

    /** @param port 0 picks a free one */
    public FakeBank(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/charges", this::charge);
        server.createContext("/mode/", this::changeMode);
        server.start();
    }

    private void charge(HttpExchange exchange) throws IOException {
        try (exchange) {
            requests.incrementAndGet();
            var current = mode;
            if (current == Mode.DOWN) {
                exchange.sendResponseHeaders(503, -1);
                return;
            }
            var request = json.readValue(exchange.getRequestBody().readAllBytes(), ChargeRequest.class);
            var answer = charges.computeIfAbsent(request.reference(), _ -> decide(request));
            if (current == Mode.LOSE_REPLIES) {
                return;
            }
            if (current == Mode.SLOW) {
                Thread.sleep(5_000);
            }
            var body = json.writeValueAsBytes(answer);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Map<String, Object> decide(ChargeRequest request) {
        var answer = new HashMap<String, Object>();
        answer.put("reference", request.reference());
        if (request.amount() > LIMIT) {
            answer.put("status", "DECLINED");
            answer.put("reason", "LIMIT_EXCEEDED");
        } else {
            answer.put("status", "APPROVED");
            answer.put("bankReference", "FB-" + UUID.randomUUID());
        }
        return answer;
    }

    private void changeMode(HttpExchange exchange) throws IOException {
        try (exchange) {
            try {
                mode = Mode.valueOf(exchange.getRequestURI().getPath().substring("/mode/".length()));
                exchange.sendResponseHeaders(204, -1);
            } catch (IllegalArgumentException e) {
                exchange.sendResponseHeaders(400, -1);
            }
        }
    }

    public void setMode(Mode mode) {
        this.mode = mode;
    }

    public String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    /** Requests received, including repeats and ones it refused. */
    public int requestCount() {
        return requests.get();
    }

    public boolean hasCharged(UUID reference) {
        var answer = charges.get(reference);
        return answer != null && "APPROVED".equals(answer.get("status"));
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
