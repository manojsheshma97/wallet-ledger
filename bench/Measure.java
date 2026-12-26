import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/** Started by bench/run.sh. Everything here talks to the running service over HTTP ("service"), or to PostgreSQL through pgbench ("locking"). */
public class Measure {

    static final String APP = "http://localhost:8088", BANK = "http://localhost:8090";
    static final HttpClient HTTP = HttpClient.newBuilder().executor(Executors.newVirtualThreadPerTaskExecutor()).build();
    static final Pattern ID = Pattern.compile("\"id\":\"([^\"]+)\"");

    record Load(int clients, int requests, int failed, double perSecond, double p50, double p95, double p99) {
        String json() {
            return String.format(Locale.ROOT, "{\"clients\":%d,\"requests\":%d,\"failed\":%d,\"perSecond\":%.0f,\"p50\":%.1f,\"p95\":%.1f,\"p99\":%.1f}",
                    clients, requests, failed, perSecond, p50, p95, p99);
        }
    }

    public static void main(String[] args) throws Exception {
        var out = new ArrayList<String>();
        out.add("\"measuredOn\":\"" + LocalDate.now() + "\"");
        out.add("\"computer\":\"" + run("sysctl", "-n", "machdep.cpu.brand_string") + ", "
                + Runtime.getRuntime().availableProcessors() + " cores\"");

        if (args[0].equals("locking")) {
            out.add("\"locking\":" + locking());
            save("locking", out);
            return;
        }

        step("Creating 200 wallets and paying money into each");
        var wallets = wallets(200);
        load(wallets, 16, 6); // warm up, not counted

        step("Transfers between many wallets");
        var sizes = new int[] {1, 4, 16, 64};
        var rounds = new ArrayList<List<Load>>();
        for (int i = 0; i <= sizes.length; i++) {
            rounds.add(new ArrayList<>());
        }
        // In turns, so a slow moment on the computer does not hit only one of them. The last is two busy wallets.
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < sizes.length; i++) {
                rounds.get(i).add(load(wallets, sizes[i], 4));
            }
            rounds.getLast().add(load(wallets.subList(0, 2), 16, 4));
        }
        out.add("\"spread\":[" + String.join(",", rounds.subList(0, sizes.length).stream().map(Measure::middle).toList()) + "]");
        out.add("\"hot\":" + middle(rounds.getLast()));

        step("The same transfer sent five times at once");
        out.add("\"duplicates\":" + duplicates(wallets, 200, 5));
        step("Kafka stopped");
        out.add("\"kafka\":" + kafkaDown(wallets));
        step("The bank takes the money but its answers get lost");
        out.add("\"bank\":" + lostReplies());
        out.add("\"books\":" + books("wallet_bench"));
        save("service", out);
    }

    static void save(String part, List<String> out) throws IOException {
        var file = Path.of("src/main/resources/static/measured-" + part + ".json");
        Files.writeString(file, "{\n" + String.join(",\n", out) + "\n}\n");
        System.out.println(Files.readString(file));
    }

    // The service

    static List<String> wallets(int count) throws Exception {
        var ids = new ArrayList<String>();
        for (int i = 0; i < count; i++) {
            ids.add(id(post("/wallets", null, "{\"owner\":\"Bench " + i + "\",\"currency\":\"INR\"}")));
        }
        for (var wallet : ids) {
            post("/wallets/" + wallet + "/deposits", key(), "{\"amount\":10000000,\"currency\":\"INR\"}");
        }
        waitUntil(60, () -> sql("SELECT count(*) FROM payments WHERE status <> 'COMPLETED'").equals("0"));
        return ids;
    }

    /** Each client sends its next transfer as soon as the last one is answered. */
    static Load load(List<String> wallets, int clients, int seconds) throws Exception {
        var failed = new AtomicInteger();
        long start = System.nanoTime(), end = start + seconds * 1_000_000_000L;
        var tasks = new ArrayList<Callable<List<Long>>>();
        for (int c = 0; c < clients; c++) {
            tasks.add(() -> {
                var times = new ArrayList<Long>();
                var random = ThreadLocalRandom.current();
                while (System.nanoTime() < end) {
                    int from = random.nextInt(wallets.size()), to = (from + 1 + random.nextInt(wallets.size() - 1)) % wallets.size();
                    long began = System.nanoTime();
                    if (transfer(key(), wallets.get(from), wallets.get(to)).statusCode() != 201) {
                        failed.incrementAndGet();
                    }
                    times.add(System.nanoTime() - began);
                }
                return times;
            });
        }
        var all = new ArrayList<Long>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (var result : pool.invokeAll(tasks)) {
                all.addAll(result.get());
            }
        }
        double took = (System.nanoTime() - start) / 1e9;
        var sorted = all.stream().mapToLong(Long::longValue).sorted().toArray();
        var load = new Load(clients, sorted.length, failed.get(), sorted.length / took, at(sorted, .50), at(sorted, .95), at(sorted, .99));
        System.out.println("  " + load);
        return load;
    }

    /** The middle round by speed, with the slowest and fastest beside it. */
    static String middle(List<Load> rounds) {
        var sorted = rounds.stream().sorted(Comparator.comparingDouble(Load::perSecond)).toList();
        return sorted.get(1).json().replace("}", String.format(Locale.ROOT, ",\"slowest\":%.0f,\"fastest\":%.0f}",
                sorted.getFirst().perSecond(), sorted.getLast().perSecond()));
    }

    static String duplicates(List<String> wallets, int transfers, int copies) throws Exception {
        long before = Long.parseLong(sql("SELECT count(*) FROM ledger_transactions"));
        int accepted = 0;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < transfers; i++) {
                String key = key(), from = wallets.get(i % 100), to = wallets.get(100 + i % 100);
                var same = new ArrayList<Callable<Integer>>();
                for (int c = 0; c < copies; c++) {
                    same.add(() -> transfer(key, from, to).statusCode());
                }
                for (var result : pool.invokeAll(same)) {
                    accepted += result.get() == 201 ? 1 : 0;
                }
            }
        }
        long moved = Long.parseLong(sql("SELECT count(*) FROM ledger_transactions")) - before;
        return "{\"transfers\":" + transfers + ",\"sent\":" + transfers * copies + ",\"accepted\":" + accepted + ",\"moved\":" + moved + "}";
    }

    static String kafkaDown(List<String> wallets) throws Exception {
        waitUntil(120, () -> sql("SELECT count(*) FROM outbox").equals("0"));
        run("docker", "compose", "stop", "kafka");
        var load = load(wallets, 16, 4);
        var waiting = sql("SELECT count(*) FROM outbox");
        long began = System.nanoTime();
        run("docker", "compose", "up", "-d", "--wait", "kafka");
        waitUntil(120, () -> sql("SELECT count(*) FROM outbox").equals("0"));
        return "{\"load\":" + load.json() + ",\"waiting\":" + waiting
                + String.format(Locale.ROOT, ",\"caughtUpSeconds\":%.0f}", (System.nanoTime() - began) / 1e9);
    }

    static String lostReplies() throws Exception {
        int count = 50;
        var wallet = id(post("/wallets", null, "{\"owner\":\"Lost replies\",\"currency\":\"INR\"}"));
        mode("LOSE_REPLIES");
        for (int i = 0; i < count; i++) {
            post("/wallets/" + wallet + "/deposits", key(), "{\"amount\":100,\"currency\":\"INR\"}");
        }
        Thread.sleep(5_000);
        var lost = sql("SELECT coalesce(sum(attempts), 0) FROM payments WHERE wallet_id = '" + wallet + "'");
        mode("UP");
        long began = System.nanoTime();
        waitUntil(90, () -> sql("SELECT count(*) FROM payments WHERE status IN ('PENDING', 'PROCESSING')").equals("0"));
        double took = (System.nanoTime() - began) / 1e9;
        var where = " FROM payments WHERE wallet_id = '" + wallet + "'";
        return "{\"deposits\":" + count + ",\"answersLost\":" + lost + ",\"completed\":" + sql("SELECT count(*)" + where + " AND status = 'COMPLETED'")
                + ",\"credits\":" + sql("SELECT count(*) FROM ledger_entries WHERE account_id = '" + wallet + "'")
                + ",\"balance\":" + sql("SELECT balance FROM accounts WHERE id = '" + wallet + "'")
                + String.format(Locale.ROOT, ",\"recoveredSeconds\":%.0f}", took);
    }

    // Ways to lock. The same inserts and updates as LedgerService.post, without events and limits.

    record Way(String id, String isolation, String read) {
    }

    static String locking() throws Exception {
        String both = "WHERE id IN (:a, :b)";
        var ways = List.of(
                new Way("none", "READ COMMITTED", both),
                new Way("for-update", "READ COMMITTED", both + " ORDER BY id FOR UPDATE"),
                new Way("any-order", "READ COMMITTED", null),
                new Way("serializable", "SERIALIZABLE", both),
                new Way("used", "READ COMMITTED", both + " ORDER BY id FOR NO KEY UPDATE"));
        var results = new ArrayList<String>();
        var speeds = new double[ways.size()][3];
        var retries = new long[ways.size()];
        var done = new long[ways.size()];
        var failures = new long[ways.size()];
        var stopped = new int[ways.size()];
        var wrong = new String[ways.size()];
        for (int w = 0; w < ways.size(); w++) {
            database("lock_" + w);
            var script = script(ways.get(w));
            run("docker", "compose", "exec", "-T", "postgres", "sh", "-c", "cat > /tmp/way" + w + ".sql <<'END'\n" + script + "END");
        }
        // In turns, so a slow moment on the computer does not hit only one of them.
        for (int round = 0; round < 3; round++) {
            for (int w = 0; w < ways.size(); w++) {
                var text = pgbench(stopped, w, "docker", "compose", "exec", "-T", "postgres", "pgbench", "-U", "wallet", "-n", "-c", "16", "-j", "4", "-T", "4",
                        "--max-tries=100", "-f", "/tmp/way" + w + ".sql", "lock_" + w);
                speeds[w][round] = number(text, "tps = ([0-9.]+)");
                done[w] += (long) number(text, "actually processed: ([0-9]+)");
                retries[w] += (long) number(text, "total number of retries: ([0-9]+)");
                failures[w] += (long) number(text, "number of failed transactions: ([0-9]+)");
            }
        }
        for (int w = 0; w < ways.size(); w++) {
            wrong[w] = sqlIn("lock_" + w, "SELECT count(*) FROM accounts a WHERE type = 'WALLET' AND balance <> 1000000000 + "
                    + "(SELECT coalesce(sum(amount), 0) FROM ledger_entries e WHERE e.account_id = a.id)");
            Arrays.sort(speeds[w]);
            results.add(String.format(Locale.ROOT, "{\"id\":\"%s\",\"perSecond\":%.0f,\"slowest\":%.0f,\"fastest\":%.0f,\"done\":%d,\"retries\":%d,\"failed\":%d,\"stopped\":%d,\"wrongBalances\":%s}",
                    ways.get(w).id(), speeds[w][1], speeds[w][0], speeds[w][2], done[w], retries[w], failures[w], stopped[w], wrong[w]));
            sqlIn("postgres", "DROP DATABASE lock_" + w + " WITH (FORCE)");
        }
        return "{\"clients\":16,\"wallets\":10,\"ways\":[" + String.join(",", results) + "]}";
    }

    /** PostgreSQL can stop a client with an internal error it does not retry. Such a round is counted and run again. */
    static String pgbench(int[] stopped, int way, String... command) throws Exception {
        while (true) {
            try {
                return run(command);
            } catch (IllegalStateException e) {
                System.out.println("  " + e.getMessage().lines().filter(l -> l.contains("ERROR")).findFirst().orElse(e.getMessage()));
                if (++stopped[way] > 5) {
                    throw e;
                }
            }
        }
    }

    static void database(String name) throws Exception {
        sqlIn("postgres", "DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        sqlIn("postgres", "CREATE DATABASE " + name);
        try (var files = Files.list(Path.of("src/main/resources/db/migration"))) {
            for (var file : files.sorted().toList()) {
                sqlIn(name, Files.readString(file));
            }
        }
        sqlIn(name, "INSERT INTO accounts (id, type, owner, currency, balance) SELECT ('00000000-0000-0000-0000-' || lpad(n::text, 12, '0'))::uuid, "
                + "'WALLET', 'Bench', 'INR', 1000000000 FROM generate_series(1, 10) n");
    }

    static String script(Way way) {
        String a = "('00000000-0000-0000-0000-' || lpad(':x', 12, '0'))::uuid", b = a.replace(":x", ":y");
        String read = way.read() != null
                ? "WITH held AS MATERIALIZED (SELECT id, balance FROM accounts " + way.read().replace(":a", a).replace(":b", b) + ")\n"
                + "SELECT max(balance) FILTER (WHERE id = " + a + ") AS p, max(balance) FILTER (WHERE id = " + b + ") AS q FROM held \\gset\n"
                : "SELECT balance AS p FROM accounts WHERE id = " + a + " FOR NO KEY UPDATE \\gset\n"
                + "SELECT balance AS q FROM accounts WHERE id = " + b + " FOR NO KEY UPDATE \\gset\n";
        // Every way but "any-order" goes through the two wallets in id order, so only the lock differs.
        boolean ordered = way.read() != null;
        return "\\set from random(1, 10)\n\\set to 1 + (:from + random(0, 8)) % 10\n"
                + "\\set x " + (ordered ? "least(:from, :to)" : ":from") + "\n\\set y " + (ordered ? "greatest(:from, :to)" : ":to") + "\n"
                + "\\set change case when :x = :from then -100 else 100 end\n"
                + "BEGIN ISOLATION LEVEL " + way.isolation() + ";\n"
                + "SELECT gen_random_uuid() AS t \\gset\n"
                + "INSERT INTO ledger_transactions (id, idempotency_key, type, from_account_id, to_account_id, amount, currency)"
                + " VALUES (':t', ':t', 'TRANSFER', " + a.replace(":x", ":from") + ", " + b.replace(":y", ":to") + ", 100, 'INR') ON CONFLICT (idempotency_key) DO NOTHING;\n"
                + read
                + "UPDATE accounts SET balance = :p + :change WHERE id = " + a + ";\n"
                + "INSERT INTO ledger_entries (transaction_id, account_id, amount, balance_after) VALUES (':t', " + a + ", :change, :p + :change);\n"
                + "UPDATE accounts SET balance = :q - :change WHERE id = " + b + ";\n"
                + "INSERT INTO ledger_entries (transaction_id, account_id, amount, balance_after) VALUES (':t', " + b + ", - :change, :q - :change);\n"
                + "COMMIT;\n";
    }

    // Small parts

    static String books(String database) throws Exception {
        return "{\"transactions\":" + sqlIn(database, "SELECT count(*) FROM ledger_transactions")
                + ",\"wrongBalances\":" + sqlIn(database, "SELECT count(*) FROM accounts a WHERE balance <> (SELECT coalesce(sum(amount), 0) FROM ledger_entries e WHERE e.account_id = a.id)")
                + ",\"total\":" + sqlIn(database, "SELECT sum(balance) FROM accounts") + "}";
    }

    static HttpResponse<String> transfer(String key, String from, String to) throws Exception {
        return post("/transfers", key, "{\"fromWalletId\":\"" + from + "\",\"toWalletId\":\"" + to + "\",\"amount\":100,\"currency\":\"INR\"}");
    }

    static HttpResponse<String> post(String path, String key, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(APP + path)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json").POST(BodyPublishers.ofString(body));
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return HTTP.send(request.build(), BodyHandlers.ofString());
    }

    static void mode(String mode) throws Exception {
        HTTP.send(HttpRequest.newBuilder(URI.create(BANK + "/mode/" + mode)).PUT(BodyPublishers.noBody()).build(), BodyHandlers.discarding());
    }

    static String id(HttpResponse<String> response) {
        var found = ID.matcher(response.body());
        if (!found.find()) {
            throw new IllegalStateException(response.statusCode() + " " + response.body());
        }
        return found.group(1);
    }

    static String key() {
        return UUID.randomUUID().toString();
    }

    static double at(long[] sorted, double share) {
        return sorted[(int) Math.min(sorted.length - 1, Math.ceil(share * sorted.length) - 1)] / 1e6;
    }

    static double number(String text, String pattern) {
        var found = Pattern.compile(pattern).matcher(text);
        if (!found.find()) {
            throw new IllegalStateException("No " + pattern + " in:\n" + text);
        }
        return Double.parseDouble(found.group(1));
    }

    static void waitUntil(int seconds, Callable<Boolean> done) throws Exception {
        long end = System.nanoTime() + seconds * 1_000_000_000L;
        while (!done.call()) {
            if (System.nanoTime() > end) {
                throw new IllegalStateException("Still not finished after " + seconds + " seconds");
            }
            Thread.sleep(200);
        }
    }

    static String sql(String query) throws Exception {
        return sqlIn("wallet_bench", query);
    }

    static String sqlIn(String database, String query) throws Exception {
        return run("docker", "compose", "exec", "-T", "postgres", "psql", "-q", "-v", "ON_ERROR_STOP=1", "-U", "wallet", "-d", database, "-Atc", query);
    }

    static String run(String... command) throws IOException, InterruptedException {
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getOutputStream().close();
        var text = new String(process.getInputStream().readAllBytes()).strip();
        if (process.waitFor() != 0) {
            throw new IllegalStateException(String.join(" ", command) + "\n" + text);
        }
        return text;
    }

    static void step(String text) {
        System.out.println(text);
    }
}
