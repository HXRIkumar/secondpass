package dev.secondpass.send;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.secondpass.rules.Report;
import dev.secondpass.rules.Validator;
import dev.secondpass.store.Canonical;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A stand-in for the e-invoicing network's access point, for tests and experiments. It checks each
 * invoice with the official rules, deduplicates by idempotency key, stores exactly one delivery per
 * key in its own SQLite file, and can be told over HTTP to misbehave. It also plays the buyer's
 * provider: a share of deliveries is later rejected with a reason, readable from {@code GET /events}.
 *
 * <pre>
 * POST /invoices      body = invoice XML; headers Idempotency-Key, X-Tenant, X-Invoice-Id
 *                     200 {receipt, duplicate}; 409 same key, other content; 422 fails the rules;
 *                     429 / 503 when told to; or no answer at all (stored, then connection dropped)
 * GET  /deliveries    what was really delivered: [{id, idem_key, tenant, invoice_id, payload_sha256, receipt, at}]
 * GET  /events?since=N&amp;tenant=T   buyer-side outcomes: [{id, tenant, invoice_id, receipt, kind, reason}]
 * GET  /stats         counters; POST /faults, GET /faults: the fault switches
 * </pre>
 */
public final class MockAccessPoint implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> BUYER_REASONS = List.of(
            "Purchase order number not recognised", "Price differs from the agreed contract",
            "Goods not received", "Already booked under another invoice number");

    /**
     * Fault switches. Shares are probabilities per request. {@code burst429}/{@code burst503}: the next
     * that many requests get that status.
     */
    public record Faults(double failBeforeStore, double dropAfterStore, long slowMs, double slowShare,
                         int burst429, int burst503) {
        public static final Faults NONE = new Faults(0, 0, 0, 0, 0, 0);
    }

    /** {@code validator} null means: accept any body (only for tests that do not need the rules). */
    public record Options(int port, Path dbFile, Validator validator, String packId, String version,
                          double buyerRejectShare, Duration buyerDelay, long seed) {}

    private final Options options;
    private final HttpServer server;
    private final Connection db;
    private final ReentrantLock dbLock = new ReentrantLock();
    private final Random random;
    private volatile Faults faults = Faults.NONE;
    private final AtomicInteger burst429 = new AtomicInteger(), burst503 = new AtomicInteger();
    private final Map<String, AtomicInteger> memory = new HashMap<>();

    private MockAccessPoint(Options options) throws IOException, SQLException {
        this.options = options;
        this.random = new Random(options.seed());
        Files.createDirectories(options.dbFile().toAbsolutePath().getParent());
        this.db = DriverManager.getConnection("jdbc:sqlite:" + options.dbFile().toAbsolutePath());
        try (Statement s = db.createStatement()) {
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("PRAGMA synchronous=FULL");
            s.execute("PRAGMA busy_timeout=30000");
            s.execute("""
                    CREATE TABLE IF NOT EXISTS deliveries(id INTEGER PRIMARY KEY, idem_key TEXT, tenant TEXT,
                      invoice_id TEXT, payload_sha256 TEXT NOT NULL, receipt TEXT, at TEXT NOT NULL)""");
            s.execute("CREATE UNIQUE INDEX IF NOT EXISTS deliveries_key ON deliveries(idem_key) WHERE idem_key IS NOT NULL");
            s.execute("CREATE TABLE IF NOT EXISTS counters(name TEXT PRIMARY KEY, value INTEGER NOT NULL)");
            s.execute("""
                    CREATE TABLE IF NOT EXISTS buyer_events(id INTEGER PRIMARY KEY, tenant TEXT, invoice_id TEXT,
                      receipt TEXT, kind TEXT NOT NULL, reason TEXT, available_at INTEGER NOT NULL)""");
        }
        for (String k : List.of("requests", "failed_before_store", "throttled_429", "unavailable_503", "invalid", "slow"))
            memory.put(k, new AtomicInteger());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", options.port()), 1024);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/invoices", this::invoices);
        server.createContext("/deliveries", ex -> get(ex, () -> deliveries(query(ex).get("tenant"))));
        server.createContext("/events", ex -> get(ex, () -> {
            Map<String, String> q = query(ex);
            return events(Long.parseLong(q.getOrDefault("since", "0")), q.get("tenant"));
        }));
        server.createContext("/stats", ex -> get(ex, this::stats));
        server.createContext("/faults", this::faultsEndpoint);
        server.start();
    }

    public static MockAccessPoint start(Options options) {
        try {
            return new MockAccessPoint(options);
        } catch (IOException | SQLException e) {
            throw new IllegalStateException("Cannot start the access point: " + e.getMessage(), e);
        }
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public URI uri() {
        return URI.create("http://127.0.0.1:" + port());
    }

    public void setFaults(Faults f) {
        faults = f;
        burst429.set(f.burst429());
        burst503.set(f.burst503());
    }

    // ---- POST /invoices ----

    private void invoices(HttpExchange ex) throws IOException {
        try (ex) {
            if (!ex.getRequestMethod().equals("POST")) {
                send(ex, 405, error("POST only"));
                return;
            }
            byte[] body = ex.getRequestBody().readAllBytes();
            memory.get("requests").incrementAndGet();
            Faults f = faults;
            if (burst503.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                memory.get("unavailable_503").incrementAndGet();
                send(ex, 503, error("unavailable"));
                return;
            }
            if (burst429.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                memory.get("throttled_429").incrementAndGet();
                send(ex, 429, error("too many requests"));
                return;
            }
            if (chance(f.failBeforeStore())) {
                memory.get("failed_before_store").incrementAndGet();
                send(ex, 503, error("failed before storing"));
                return;
            }
            if (options.validator() != null) {
                Report r = options.validator().check(options.packId(), options.version(), body);
                if (!r.passes()) {
                    memory.get("invalid").incrementAndGet();
                    ObjectNode e = error("invoice fails the official rules");
                    e.set("fatal_rule_ids", JSON.valueToTree(r.fatalRuleIds()));
                    send(ex, 422, e);
                    return;
                }
            }
            String key = ex.getRequestHeaders().getFirst("Idempotency-Key");
            String tenant = ex.getRequestHeaders().getFirst("X-Tenant");
            String invoice = ex.getRequestHeaders().getFirst("X-Invoice-Id");
            boolean drop = chance(f.dropAfterStore());
            boolean slow = chance(f.slowShare());
            Stored stored = store(key, tenant, invoice, Canonical.sha256(body), drop);
            if (slow && f.slowMs() > 0) {
                memory.get("slow").incrementAndGet();
                try {
                    Thread.sleep(f.slowMs());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (stored.conflict()) {
                send(ex, 409, error("this idempotency key was used for different content"));
                return;
            }
            if (drop) return; // closing the exchange without an answer drops the connection
            ObjectNode ok = JSON.createObjectNode();
            ok.put("receipt", stored.receipt());
            ok.put("duplicate", stored.duplicate());
            send(ex, 200, ok);
        } catch (RuntimeException e) {
            send(ex, 500, error(e.toString()));
        }
    }

    private record Stored(String receipt, boolean duplicate, boolean conflict) {}

    private Stored store(String key, String tenant, String invoice, String sha, boolean drop) {
        return tx(() -> {
            if (drop) count("dropped_after_store");
            if (key != null) {
                try (PreparedStatement p = db.prepareStatement("SELECT payload_sha256, receipt FROM deliveries WHERE idem_key = ?")) {
                    p.setString(1, key);
                    try (ResultSet r = p.executeQuery()) {
                        if (r.next()) {
                            if (!r.getString(1).equals(sha)) {
                                count("conflicts");
                                return new Stored(null, false, true);
                            }
                            count("duplicates_suppressed");
                            return new Stored(r.getString(2), true, false);
                        }
                    }
                }
            }
            long id;
            try (PreparedStatement p = db.prepareStatement(
                    "INSERT INTO deliveries(idem_key, tenant, invoice_id, payload_sha256, at) VALUES (?,?,?,?,?)")) {
                p.setString(1, key);
                p.setString(2, tenant);
                p.setString(3, invoice);
                p.setString(4, sha);
                p.setString(5, Instant.now().toString());
                p.executeUpdate();
            }
            try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("SELECT last_insert_rowid()")) {
                r.next();
                id = r.getLong(1);
            }
            String receipt = "R-" + id + "-" + sha.substring(0, 8);
            try (PreparedStatement p = db.prepareStatement("UPDATE deliveries SET receipt = ? WHERE id = ?")) {
                p.setString(1, receipt);
                p.setLong(2, id);
                p.executeUpdate();
            }
            boolean reject = chance(options.buyerRejectShare());
            try (PreparedStatement p = db.prepareStatement(
                    "INSERT INTO buyer_events(tenant, invoice_id, receipt, kind, reason, available_at) VALUES (?,?,?,?,?,?)")) {
                p.setString(1, tenant);
                p.setString(2, invoice);
                p.setString(3, receipt);
                p.setString(4, reject ? "rejected" : "accepted");
                p.setString(5, reject ? BUYER_REASONS.get(random.nextInt(BUYER_REASONS.size())) : null);
                p.setLong(6, System.currentTimeMillis() + options.buyerDelay().toMillis());
                p.executeUpdate();
            }
            count("stored");
            return new Stored(receipt, false, false);
        });
    }

    // ---- reads ----

    private ArrayNode deliveries(String tenant) {
        return tx(() -> rows("SELECT id, idem_key, tenant, invoice_id, payload_sha256, receipt, at FROM deliveries"
                + (tenant == null ? "" : " WHERE tenant = ?") + " ORDER BY id", tenant));
    }

    private ArrayNode events(long since, String tenant) {
        return tx(() -> rows("SELECT id, tenant, invoice_id, receipt, kind, reason FROM buyer_events WHERE id > ? AND available_at <= ?"
                + (tenant == null ? "" : " AND tenant = ?") + " ORDER BY id LIMIT 1000",
                since, System.currentTimeMillis(), tenant));
    }

    private ObjectNode stats() {
        ObjectNode out = JSON.createObjectNode();
        memory.forEach((k, v) -> out.put(k, v.get()));
        tx(() -> {
            try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("SELECT name, value FROM counters")) {
                while (r.next()) out.put(r.getString(1), r.getLong(2));
            }
            try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("SELECT count(*) FROM deliveries")) {
                r.next();
                out.put("deliveries", r.getLong(1));
            }
            return null;
        });
        return out;
    }

    private void faultsEndpoint(HttpExchange ex) throws IOException {
        try (ex) {
            if (ex.getRequestMethod().equals("POST")) {
                setFaults(JSON.readValue(ex.getRequestBody(), Faults.class));
            }
            send(ex, 200, JSON.valueToTree(faults));
        } catch (RuntimeException e) {
            send(ex, 400, error(e.toString()));
        }
    }

    // ---- plumbing ----

    private interface Sql<T> {
        T run() throws SQLException;
    }

    private <T> T tx(Sql<T> work) {
        dbLock.lock();
        try (Statement s = db.createStatement()) {
            s.execute("BEGIN IMMEDIATE");
            try {
                T t = work.run();
                s.execute("COMMIT");
                return t;
            } catch (SQLException | RuntimeException e) {
                s.execute("ROLLBACK");
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        } finally {
            dbLock.unlock();
        }
    }

    private void count(String name) throws SQLException {
        try (PreparedStatement p = db.prepareStatement(
                "INSERT INTO counters(name, value) VALUES (?, 1) ON CONFLICT(name) DO UPDATE SET value = value + 1")) {
            p.setString(1, name);
            p.executeUpdate();
        }
    }

    private ArrayNode rows(String sql, Object... args) throws SQLException {
        ArrayNode out = JSON.createArrayNode();
        try (PreparedStatement p = db.prepareStatement(sql)) {
            int i = 1;
            for (Object a : args) if (a != null) p.setObject(i++, a);
            try (ResultSet r = p.executeQuery()) {
                int cols = r.getMetaData().getColumnCount();
                while (r.next()) {
                    ObjectNode o = out.addObject();
                    for (int c = 1; c <= cols; c++) {
                        Object v = r.getObject(c);
                        String name = r.getMetaData().getColumnLabel(c);
                        if (v == null) o.putNull(name);
                        else if (v instanceof Number n) o.put(name, n.longValue());
                        else o.put(name, v.toString());
                    }
                }
            }
        }
        return out;
    }

    private boolean chance(double p) {
        if (p <= 0) return false;
        synchronized (random) {
            return random.nextDouble() < p;
        }
    }

    private interface Body {
        Object get();
    }

    private static void get(HttpExchange ex, Body body) throws IOException {
        try (ex) {
            send(ex, 200, body.get());
        } catch (RuntimeException e) {
            send(ex, 500, error(e.toString()));
        }
    }

    private static Map<String, String> query(HttpExchange ex) {
        Map<String, String> out = new HashMap<>();
        String q = ex.getRequestURI().getRawQuery();
        if (q == null) return out;
        for (String part : q.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0) out.put(part.substring(0, eq), java.net.URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return out;
    }

    private static ObjectNode error(String message) {
        return JSON.createObjectNode().put("error", message);
    }

    private static void send(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        dbLock.lock();
        try {
            db.close();
        } catch (SQLException ignored) {
            // closing anyway
        } finally {
            dbLock.unlock();
        }
    }

    /**
     * {@code MockAccessPoint --port 8080 --db var/ap/ap.db [--reject-share 0.1] [--buyer-delay-ms 200]
     * [--seed 1] [--pack pint-ae --version 1.0.5] [--no-rules]}. Prints "listening <port>" once ready.
     */
    public static void main(String[] args) throws Exception {
        Map<String, String> a = Args.parse(args);
        Validator validator = a.containsKey("no-rules") ? null : new Validator(Validator.defaultHome());
        String pack = a.getOrDefault("pack", "pint-ae"), version = a.getOrDefault("version", "1.0.5");
        if (validator != null) warmUp(validator, pack, version);
        MockAccessPoint ap = start(new Options(Integer.parseInt(a.getOrDefault("port", "0")), Path.of(a.get("db")),
                validator, pack, version, Double.parseDouble(a.getOrDefault("reject-share", "0.1")),
                Duration.ofMillis(Long.parseLong(a.getOrDefault("buyer-delay-ms", "200"))),
                Long.parseLong(a.getOrDefault("seed", "1"))));
        System.out.println("listening " + ap.port());
        System.out.flush();
        Thread.currentThread().join();
    }

    /** Compiles the rule files before the first request, so the first answers are not seconds late. */
    static void warmUp(Validator v, String pack, String version) {
        v.check(pack, version, "<Invoice xmlns=\"urn:oasis:names:specification:ubl:schema:xsd:Invoice-2\"/>"
                .getBytes(StandardCharsets.UTF_8));
    }
}
