package dev.secondpass.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteConnection;
import org.sqlite.SQLiteLimits;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One tenant's SQLite file: an append-only, hash-chained event log, plus whatever tables the
 * sending side keeps next to it (see {@link #write}). One handle holds one connection and can be
 * shared by threads; separate processes each open their own handle on the same file.
 */
public final class TenantStore implements AutoCloseable {
    public static final String GENESIS = "0".repeat(64);

    private static final String[] SCHEMA = {
            "CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT NOT NULL)",
            """
            CREATE TABLE IF NOT EXISTS events(
              seq INTEGER PRIMARY KEY, at TEXT NOT NULL, kind TEXT NOT NULL, case_id TEXT NOT NULL,
              body TEXT NOT NULL, prev_hash TEXT NOT NULL, hash TEXT NOT NULL)""",
            "CREATE INDEX IF NOT EXISTS events_case ON events(case_id, seq)",
            """
            CREATE TRIGGER IF NOT EXISTS events_no_update BEFORE UPDATE ON events
            BEGIN SELECT RAISE(ABORT, 'events are append-only'); END""",
            """
            CREATE TRIGGER IF NOT EXISTS events_no_delete BEFORE DELETE ON events
            BEGIN SELECT RAISE(ABORT, 'events are append-only'); END""",
    };

    private final String tenantId;
    private final Path file;
    private final Clock clock;
    private final Connection conn;
    private final ReentrantLock lock = new ReentrantLock();

    TenantStore(String tenantId, Path file, Clock clock) {
        this.tenantId = tenantId;
        this.file = file;
        this.clock = clock;
        try {
            this.conn = connect(file);
        } catch (SQLException e) {
            throw new StoreException("Cannot open the store of tenant " + tenantId, e);
        }
        write(tx -> {
            try (Statement s = tx.connection().createStatement()) {
                for (String ddl : SCHEMA) s.execute(ddl);
            }
            try (PreparedStatement p = tx.connection().prepareStatement(
                    "INSERT OR IGNORE INTO meta(key, value) VALUES ('tenant', ?)")) {
                p.setString(1, tenantId);
                p.executeUpdate();
            }
            String owner = scalar(tx.connection(), "SELECT value FROM meta WHERE key = 'tenant'");
            if (!tenantId.equals(owner)) {
                throw new StoreException("The file at " + file + " belongs to another tenant");
            }
            return null;
        });
    }

    /**
     * WAL so readers never block the writer; synchronous=FULL with fullfsync so a commit is on the
     * drive itself when it returns (on macOS a plain fsync stops at the drive's cache; elsewhere the
     * extra setting does nothing). SECONDPASS_FULLFSYNC=off trades that for speed;
     * a busy timeout so writers from several processes queue instead of failing; no ATTACH, so a
     * connection to this file cannot reach any other file. The busy timeout is set before switching
     * to WAL, because the switch itself needs the lock when several handles open a new file at once.
     */
    static Connection connect(Path file) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.setBusyTimeout(30_000);
        Connection c = DriverManager.getConnection("jdbc:sqlite:" + file, config.toProperties());
        c.unwrap(SQLiteConnection.class).setLimit(SQLiteLimits.SQLITE_LIMIT_ATTACHED, 0);
        try (Statement s = c.createStatement()) {
            for (int attempt = 1; ; attempt++) {
                try {
                    s.execute("PRAGMA journal_mode=WAL");
                    break;
                } catch (SQLException busy) {
                    if (attempt == 50 || !busy.getMessage().contains("SQLITE_BUSY")) throw busy;
                    sleep(20);
                }
            }
            s.execute("PRAGMA synchronous=FULL");
            s.execute("PRAGMA fullfsync=" + (fullFsync() ? "ON" : "OFF"));
        }
        return c;
    }

    public static boolean fullFsync() {
        return !"off".equalsIgnoreCase(System.getenv("SECONDPASS_FULLFSYNC"));
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public String tenantId() {
        return tenantId;
    }

    public Path file() {
        return file;
    }

    public Instant now() {
        return clock.instant();
    }

    // ---- writing ----

    /** Work done inside one write transaction. */
    public interface Work<T> {
        T run(Tx tx) throws SQLException;
    }

    /**
     * An open write transaction on this tenant's file. {@link #connection()} is for tables that must
     * change in the same transaction as an event (the outbox); events themselves only go through
     * {@link #append}.
     */
    public final class Tx {
        private Tx() {}

        public Connection connection() {
            return conn;
        }

        public Instant now() {
            return clock.instant();
        }

        public Event append(String kind, String caseId, JsonNode body) throws SQLException {
            return appendRow(kind, caseId, body);
        }
    }

    /**
     * Runs {@code work} in one {@code BEGIN IMMEDIATE} transaction: the write lock is taken up front,
     * so two processes appending at once queue on the busy timeout instead of both reading the same
     * head. Everything commits together or nothing does.
     */
    public <T> T write(Work<T> work) {
        lock.lock();
        try {
            exec("BEGIN IMMEDIATE");
            try {
                T result = work.run(new Tx());
                exec("COMMIT");
                return result;
            } catch (Throwable t) {
                try {
                    exec("ROLLBACK");
                } catch (SQLException ignored) {
                    // the transaction is already gone
                }
                throw t;
            }
        } catch (SQLException e) {
            throw new StoreException("Write failed in the store of tenant " + tenantId + ": " + e.getMessage(), e);
        } finally {
            lock.unlock();
        }
    }

    /** Appends one event in its own transaction. */
    public Event append(String kind, String caseId, JsonNode body) {
        return write(tx -> tx.append(kind, caseId, body));
    }

    private Event appendRow(String kind, String caseId, JsonNode body) throws SQLException {
        if (kind == null || kind.isBlank()) throw new IllegalArgumentException("kind is required");
        if (caseId == null || caseId.isBlank()) throw new IllegalArgumentException("caseId is required");
        Head head = headRow();
        long seq = head.seq() + 1;
        String at = clock.instant().toString();
        String bodyText = Canonical.json(body == null ? Canonical.MAPPER.createObjectNode() : body);
        String hash = hash(head.hash(), seq, at, kind, caseId, Canonical.parse(bodyText));
        try (PreparedStatement p = conn.prepareStatement(
                "INSERT INTO events(seq, at, kind, case_id, body, prev_hash, hash) VALUES (?,?,?,?,?,?,?)")) {
            p.setLong(1, seq);
            p.setString(2, at);
            p.setString(3, kind);
            p.setString(4, caseId);
            p.setString(5, bodyText);
            p.setString(6, head.hash());
            p.setString(7, hash);
            p.executeUpdate();
        }
        return new Event(seq, at, kind, caseId, Canonical.parse(bodyText), head.hash(), hash);
    }

    /** sha256(prev_hash + canonical JSON of {seq, at, kind, case_id, body}). */
    static String hash(String prevHash, long seq, String at, String kind, String caseId, JsonNode body) {
        ObjectNode material = Canonical.MAPPER.createObjectNode();
        material.put("seq", seq);
        material.put("at", at);
        material.put("kind", kind);
        material.put("case_id", caseId);
        material.set("body", body);
        return Canonical.sha256(prevHash + Canonical.json(material));
    }

    // ---- reading ----

    public record Head(long seq, String hash) {}

    /** The last event's position and hash; seq 0 and the genesis hash when the log is empty. */
    public Head head() {
        return locked(this::headRow);
    }

    private Head headRow() throws SQLException {
        try (Statement s = conn.createStatement();
             ResultSet r = s.executeQuery("SELECT seq, hash FROM events ORDER BY seq DESC LIMIT 1")) {
            return r.next() ? new Head(r.getLong(1), r.getString(2)) : new Head(0, GENESIS);
        }
    }

    /** Every event of one case, oldest first. */
    public List<Event> read(String caseId) {
        return locked(() -> events("SELECT * FROM events WHERE case_id = ? ORDER BY seq", caseId));
    }

    /** Up to {@code limit} events with seq greater than {@code afterSeq}, oldest first. */
    public List<Event> readFrom(long afterSeq, int limit) {
        return locked(() -> events("SELECT * FROM events WHERE seq > ? ORDER BY seq LIMIT ?", afterSeq, limit));
    }

    /** The distinct case ids in this tenant's log. */
    public List<String> caseIds() {
        return locked(() -> {
            List<String> out = new ArrayList<>();
            try (Statement s = conn.createStatement();
                 ResultSet r = s.executeQuery("SELECT case_id FROM events GROUP BY case_id ORDER BY MIN(seq)")) {
                while (r.next()) out.add(r.getString(1));
            }
            return out;
        });
    }

    /**
     * Walks the whole chain in one read snapshot: every seq must follow the one before, every
     * prev_hash must equal the hash before it, and every hash must match its row's content.
     */
    public Verification verify() {
        return locked(() -> {
            exec("BEGIN");
            try (Statement s = conn.createStatement();
                 ResultSet r = s.executeQuery("SELECT * FROM events ORDER BY seq")) {
                long expected = 1;
                String prev = GENESIS;
                long checked = 0;
                while (r.next()) {
                    long seq = r.getLong("seq");
                    if (seq != expected) return Verification.broken(checked, expected, "row " + expected + " is missing");
                    if (!prev.equals(r.getString("prev_hash"))) return Verification.broken(checked, seq, "link to the previous row does not match");
                    JsonNode body;
                    try {
                        body = Canonical.parse(r.getString("body"));
                    } catch (IllegalArgumentException bad) {
                        return Verification.broken(checked, seq, "body is not readable JSON");
                    }
                    String recomputed = hash(prev, seq, r.getString("at"), r.getString("kind"), r.getString("case_id"), body);
                    if (!recomputed.equals(r.getString("hash"))) return Verification.broken(checked, seq, "content does not match its hash");
                    prev = r.getString("hash");
                    expected++;
                    checked++;
                }
                return Verification.intact(checked);
            } finally {
                exec("COMMIT");
            }
        });
    }

    private List<Event> events(String sql, Object... args) throws SQLException {
        try (PreparedStatement p = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
            List<Event> out = new ArrayList<>();
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) out.add(event(r));
            }
            return out;
        }
    }

    private static Event event(ResultSet r) throws SQLException {
        return new Event(r.getLong("seq"), r.getString("at"), r.getString("kind"), r.getString("case_id"),
                Canonical.parse(r.getString("body")), r.getString("prev_hash"), r.getString("hash"));
    }

    // ---- plumbing ----

    private interface SqlCall<T> {
        T call() throws SQLException;
    }

    private <T> T locked(SqlCall<T> call) {
        lock.lock();
        try {
            return call.call();
        } catch (SQLException e) {
            throw new StoreException("Read failed in the store of tenant " + tenantId + ": " + e.getMessage(), e);
        } finally {
            lock.unlock();
        }
    }

    /** Runs a query against this tenant's file, for the sending side's own tables. */
    public <T> T query(Reader<T> reader) {
        return locked(() -> reader.read(conn));
    }

    public interface Reader<T> {
        T read(Connection connection) throws SQLException;
    }

    private void exec(String sql) throws SQLException {
        try (Statement s = conn.createStatement()) {
            s.execute(sql);
        }
    }

    private static String scalar(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            return r.next() ? r.getString(1) : null;
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            conn.close();
        } catch (SQLException e) {
            throw new StoreException("Cannot close the store of tenant " + tenantId, e);
        } finally {
            lock.unlock();
        }
    }
}
