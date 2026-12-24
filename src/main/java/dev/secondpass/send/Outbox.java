package dev.secondpass.send;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.secondpass.store.Canonical;
import dev.secondpass.store.CaseLog;
import dev.secondpass.store.Event;
import dev.secondpass.store.TenantStore;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The transactional outbox, in the tenant's own SQLite file. Approving a correction writes the
 * approval event and the outbox row in one transaction, so there is never an approval without a
 * row to send, or a row without its approval. One invoice has at most one live version
 * (pending, sending or sent); the database itself enforces that with a partial unique index.
 * A version that was given up on without a clear answer from the network may have been delivered
 * all the same, so it keeps the invoice for itself too (see {@link #approve}).
 */
public final class Outbox {
    public static final String PENDING = "pending", SENDING = "sending", SENT = "sent", DEAD = "dead", REJECTED = "rejected";

    private static final String[] SCHEMA = {
            """
            CREATE TABLE IF NOT EXISTS outbox(
              id INTEGER PRIMARY KEY,
              case_id TEXT NOT NULL,
              invoice_id TEXT NOT NULL,
              version_no INTEGER NOT NULL,
              idem_key TEXT NOT NULL UNIQUE,
              payload BLOB NOT NULL,
              payload_sha256 TEXT NOT NULL,
              state TEXT NOT NULL CHECK (state IN ('pending','sending','sent','dead','rejected')),
              attempts INTEGER NOT NULL DEFAULT 0,
              next_attempt_at INTEGER NOT NULL,
              lease_owner TEXT,
              lease_until INTEGER,
              receipt TEXT,
              last_error TEXT,
              approval_seq INTEGER NOT NULL,
              outcome_unknown INTEGER NOT NULL DEFAULT 0)""",
            "CREATE UNIQUE INDEX IF NOT EXISTS outbox_one_live ON outbox(invoice_id) WHERE state IN ('pending','sending','sent')",
            "CREATE INDEX IF NOT EXISTS outbox_due ON outbox(state, next_attempt_at)",
    };

    /** One outbox row. {@code payload} is null when the row was listed rather than claimed. */
    public record Row(long id, String caseId, String invoiceId, int versionNo, String idemKey, byte[] payload,
                      String payloadSha256, String state, int attempts, long nextAttemptAt, String leaseOwner,
                      long leaseUntil, String receipt, String lastError, long approvalSeq, boolean outcomeUnknown) {}

    public sealed interface Approval permits Queued, AlreadyQueued, Refused {}

    /** The approval was recorded and the row is waiting to be sent. */
    public record Queued(Row row, Event approval) implements Approval {}

    /** This exact content of this invoice was approved before; nothing new was written. */
    public record AlreadyQueued(Row row) implements Approval {}

    /** Another version of this invoice is already on its way or delivered. Nothing was written. */
    public record Refused(String reason, Row live) implements Approval {}

    private final TenantStore store;

    public Outbox(TenantStore store) {
        this.store = store;
        store.write(tx -> {
            try (Statement s = tx.connection().createStatement()) {
                for (String ddl : SCHEMA) s.execute(ddl);
                // Data folders written before the column existed: their dead rows are taken as definite.
                boolean has = false;
                try (ResultSet r = s.executeQuery("PRAGMA table_info(outbox)")) {
                    while (r.next()) has |= r.getString("name").equals("outcome_unknown");
                }
                if (!has) s.execute("ALTER TABLE outbox ADD COLUMN outcome_unknown INTEGER NOT NULL DEFAULT 0");
            }
            return null;
        });
    }

    public TenantStore store() {
        return store;
    }

    /** The key the network deduplicates on: the same tenant, invoice and content always give the same key. */
    public static String idemKey(String tenantId, String invoiceId, String payloadSha256) {
        return Canonical.sha256(tenantId + "\n" + invoiceId + "\n" + payloadSha256);
    }

    /**
     * Records a human's approval of one corrected version and queues it for sending, in one transaction.
     * A different version of the same invoice that is pending, sending or sent is refused, and so is one
     * while an earlier version was given up on without a definite answer: that one may have reached the
     * buyer, and two versions of one invoice must never both arrive. Approving the exact same content
     * again returns the row already queued; if that row had been given up on (dead), it is queued again
     * under the same key, which is safe because the network deduplicates on it.
     */
    public Approval approve(String caseId, String invoiceId, int versionNo, byte[] payload, String approvedBy, JsonNode note) {
        String sha = Canonical.sha256(payload);
        String key = idemKey(store.tenantId(), invoiceId, sha);
        return store.write(tx -> {
            Connection c = tx.connection();
            Row live = one(c, "SELECT " + LIST + " FROM outbox WHERE invoice_id = ? AND state IN ('pending','sending','sent')", invoiceId);
            if (live != null && !live.idemKey().equals(key)) {
                return new Refused("invoice " + invoiceId + " already has version " + live.versionNo()
                        + " " + live.state() + "; only one version of an invoice may be live", live);
            }
            if (live != null) return new AlreadyQueued(live);
            Row unsure = one(c, "SELECT " + LIST + " FROM outbox WHERE invoice_id = ? AND state = 'dead' AND outcome_unknown = 1"
                    + " AND idem_key <> ?", invoiceId, key);
            if (unsure != null) {
                return new Refused("version " + unsure.versionNo() + " of invoice " + invoiceId + " may already have reached the buyer,"
                        + " because sending it never got a clear answer; approve that same version again to resend it"
                        + " (safe: the network recognises it and keeps one copy) until the answer is definite", unsure);
            }
            Row same = one(c, "SELECT " + LIST + " FROM outbox WHERE idem_key = ?", key);
            if (same != null && same.state().equals(REJECTED)) {
                return new Refused("the buyer's side already rejected exactly this content of invoice " + invoiceId
                        + "; a corrected version is needed", same);
            }

            ObjectNode body = Canonical.MAPPER.createObjectNode();
            body.put("invoice_id", invoiceId);
            body.put("version_no", versionNo);
            body.put("payload_sha256", sha);
            body.put("idem_key", key);
            body.put("approved_by", approvedBy);
            if (note != null) body.set("note", note);
            if (same != null) body.put("requeued_outbox_id", same.id());
            Event approval = tx.append(CaseLog.APPROVED, caseId, body);

            long now = tx.now().toEpochMilli();
            if (same != null) {
                update(c, "UPDATE outbox SET state = 'pending', attempts = 0, next_attempt_at = ?, lease_owner = NULL,"
                        + " lease_until = NULL, last_error = NULL, approval_seq = ?, outcome_unknown = 0 WHERE id = ?", now, approval.seq(), same.id());
            } else {
                try (PreparedStatement p = c.prepareStatement("""
                        INSERT INTO outbox(case_id, invoice_id, version_no, idem_key, payload, payload_sha256, state,
                                           attempts, next_attempt_at, approval_seq)
                        VALUES (?,?,?,?,?,?,'pending',0,?,?)""")) {
                    p.setString(1, caseId);
                    p.setString(2, invoiceId);
                    p.setInt(3, versionNo);
                    p.setString(4, key);
                    p.setBytes(5, payload);
                    p.setString(6, sha);
                    p.setLong(7, now);
                    p.setLong(8, approval.seq());
                    p.executeUpdate();
                }
            }
            return new Queued(one(c, "SELECT " + LIST + " FROM outbox WHERE idem_key = ?", key), approval);
        });
    }

    /**
     * Takes one row that is due, or whose previous worker's lease ran out, and leases it to {@code worker}.
     * Counts as an attempt. The row comes with its payload.
     */
    public Optional<Row> claim(String worker, Duration lease) {
        return store.write(tx -> {
            Connection c = tx.connection();
            long now = tx.now().toEpochMilli();
            Row due = one(c, "SELECT " + LIST + " FROM outbox WHERE (state = 'pending' AND next_attempt_at <= ?)"
                    + " OR (state = 'sending' AND lease_until <= ?) ORDER BY next_attempt_at, id LIMIT 1", now, now);
            if (due == null) return Optional.empty();
            update(c, "UPDATE outbox SET state = 'sending', lease_owner = ?, lease_until = ?, attempts = attempts + 1 WHERE id = ?",
                    worker, now + lease.toMillis(), due.id());
            return Optional.of(full(c, due.id()));
        });
    }

    /**
     * Stores the receipt and appends the {@code sent} event in one transaction, but only while
     * {@code worker} still holds the lease. Returns false when the lease was lost; then another worker
     * owns the row and will hear the same receipt from the network under the same key.
     */
    public boolean markSent(Row claimed, String worker, String receipt, JsonNode response) {
        return store.write(tx -> {
            int n = update(tx.connection(), "UPDATE outbox SET state = 'sent', receipt = ?, lease_owner = NULL, lease_until = NULL,"
                    + " last_error = NULL WHERE id = ? AND state = 'sending' AND lease_owner = ?", receipt, claimed.id(), worker);
            if (n == 0) return false;
            ObjectNode body = event(claimed);
            body.put("receipt", receipt);
            body.put("attempts", claimed.attempts());
            body.put("worker", worker);
            if (response != null) body.set("response", response);
            tx.append(CaseLog.SENT, claimed.caseId(), body);
            return true;
        });
    }

    /**
     * The buyer's side turned a delivered version down: its row stops being live, so a corrected version
     * of the invoice can be approved. Runs inside the transaction that records the rejection on the case.
     */
    static boolean retire(Connection c, String receipt) throws SQLException {
        return update(c, "UPDATE outbox SET state = 'rejected' WHERE receipt = ? AND state = 'sent'", receipt) == 1;
    }

    /** Puts the row back to wait until {@code when}. False when the lease was lost. */
    public boolean retryLater(Row claimed, String worker, String error, Instant when) {
        return store.write(tx -> update(tx.connection(), "UPDATE outbox SET state = 'pending', next_attempt_at = ?, lease_owner = NULL,"
                + " lease_until = NULL, last_error = ? WHERE id = ? AND state = 'sending' AND lease_owner = ?",
                when.toEpochMilli(), error, claimed.id(), worker) == 1);
    }

    /**
     * Gives up on the row and records why, in one transaction. False when the lease was lost.
     *
     * @param outcomeUnknown true when no attempt got a definite answer (timeouts, no answer, 5xx), so
     *                       the network may hold the invoice; false when it clearly refused it
     */
    public boolean markDead(Row claimed, String worker, String error, boolean outcomeUnknown) {
        return store.write(tx -> {
            int n = update(tx.connection(), "UPDATE outbox SET state = 'dead', lease_owner = NULL, lease_until = NULL, last_error = ?,"
                    + " outcome_unknown = ? WHERE id = ? AND state = 'sending' AND lease_owner = ?",
                    error, outcomeUnknown ? 1 : 0, claimed.id(), worker);
            if (n == 0) return false;
            ObjectNode body = event(claimed);
            body.put("attempts", claimed.attempts());
            body.put("error", error);
            if (outcomeUnknown) body.put("outcome_unknown", true);
            tx.append(CaseLog.SEND_DEAD, claimed.caseId(), body);
            return true;
        });
    }

    /** Rows per state. */
    public Map<String, Integer> counts() {
        return store.query(c -> {
            Map<String, Integer> out = new LinkedHashMap<>();
            for (String s : List.of(PENDING, SENDING, SENT, DEAD, REJECTED)) out.put(s, 0);
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT state, count(*) FROM outbox GROUP BY state")) {
                while (r.next()) out.put(r.getString(1), r.getInt(2));
            }
            return out;
        });
    }

    /** Rows still to be sent: pending, or sending under a lease. */
    public int live() {
        Map<String, Integer> c = counts();
        return c.get(PENDING) + c.get(SENDING);
    }

    /** Every row, without payloads. */
    public List<Row> rows() {
        return store.query(c -> many(c, "SELECT " + LIST + " FROM outbox ORDER BY id"));
    }

    public Optional<Row> byReceipt(String receipt) {
        return Optional.ofNullable(store.query(c -> one(c, "SELECT " + LIST + " FROM outbox WHERE receipt = ?", receipt)));
    }

    // ---- plumbing ----

    private static final String LIST = "id, case_id, invoice_id, version_no, idem_key, NULL AS payload, payload_sha256, state,"
            + " attempts, next_attempt_at, lease_owner, lease_until, receipt, last_error, approval_seq, outcome_unknown";

    private static ObjectNode event(Row r) {
        ObjectNode b = Canonical.MAPPER.createObjectNode();
        b.put("outbox_id", r.id());
        b.put("invoice_id", r.invoiceId());
        b.put("version_no", r.versionNo());
        b.put("idem_key", r.idemKey());
        b.put("payload_sha256", r.payloadSha256());
        return b;
    }

    private static Row full(Connection c, long id) throws SQLException {
        return one(c, "SELECT " + LIST.replace("NULL AS payload", "payload") + " FROM outbox WHERE id = ?", id);
    }

    private static Row one(Connection c, String sql, Object... args) throws SQLException {
        List<Row> rows = many(c, sql, args);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private static List<Row> many(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
            List<Row> out = new ArrayList<>();
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    out.add(new Row(r.getLong(1), r.getString(2), r.getString(3), r.getInt(4), r.getString(5), r.getBytes(6),
                            r.getString(7), r.getString(8), r.getInt(9), r.getLong(10), r.getString(11), r.getLong(12),
                            r.getString(13), r.getString(14), r.getLong(15), r.getInt(16) != 0));
                }
            }
            return out;
        }
    }

    private static int update(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
            return p.executeUpdate();
        }
    }
}
