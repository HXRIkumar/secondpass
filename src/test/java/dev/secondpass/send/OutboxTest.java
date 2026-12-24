package dev.secondpass.send;

import dev.secondpass.store.CaseLog;
import dev.secondpass.store.Event;
import dev.secondpass.store.StoreException;
import dev.secondpass.store.Stores;
import dev.secondpass.store.TenantStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class OutboxTest {
    @TempDir
    Path dir;

    static byte[] xml(String s) {
        return ("<Invoice>" + s + "</Invoice>").getBytes(StandardCharsets.UTF_8);
    }

    static final class HandClock extends Clock {
        volatile Instant now = Instant.parse("2026-06-01T10:00:00Z");
        void advance(Duration d) { now = now.plus(d); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    @Test
    void approvalWritesTheEventAndTheRowTogether() {
        try (TenantStore s = Stores.open(dir, "acme")) {
            Outbox o = new Outbox(s);
            var q = assertInstanceOf(Outbox.Queued.class, o.approve("c-1", "INV-1", 1, xml("v1"), "dana", null));
            assertEquals(Outbox.PENDING, q.row().state());
            assertEquals(CaseLog.APPROVED, q.approval().kind());
            assertEquals(q.approval().seq(), q.row().approvalSeq());
            assertEquals(Outbox.idemKey("acme", "INV-1", q.row().payloadSha256()), q.row().idemKey());
            assertEquals(q.row().idemKey(), q.approval().body().get("idem_key").asText());
            assertEquals("dana", s.read("c-1").getFirst().body().get("approved_by").asText());
        }
    }

    @Test
    void theKeyDependsOnTenantInvoiceAndContent() {
        String k = Outbox.idemKey("acme", "INV-1", "aa");
        assertEquals(k, Outbox.idemKey("acme", "INV-1", "aa"));
        assertNotEquals(k, Outbox.idemKey("beta", "INV-1", "aa"));
        assertNotEquals(k, Outbox.idemKey("acme", "INV-2", "aa"));
        assertNotEquals(k, Outbox.idemKey("acme", "INV-1", "ab"));
    }

    @Test
    void approvingTheSameContentTwiceWritesNothingNew() {
        try (TenantStore s = Stores.open(dir, "acme")) {
            Outbox o = new Outbox(s);
            var first = (Outbox.Queued) o.approve("c-1", "INV-1", 1, xml("v1"), "dana", null);
            var again = assertInstanceOf(Outbox.AlreadyQueued.class, o.approve("c-1", "INV-1", 1, xml("v1"), "dana", null));
            assertEquals(first.row().id(), again.row().id());
            assertEquals(1, o.rows().size());
            assertEquals(1, s.head().seq());
        }
    }

    @Test
    void aSecondVersionIsRefusedWhileOneIsPendingOrSent() {
        try (TenantStore s = Stores.open(dir, "acme")) {
            Outbox o = new Outbox(s);
            o.approve("c-1", "INV-1", 1, xml("v1"), "dana", null);
            var refused = assertInstanceOf(Outbox.Refused.class, o.approve("c-1", "INV-1", 2, xml("v2"), "dana", null));
            assertEquals(1, refused.live().versionNo());
            assertEquals(1, s.head().seq(), "a refused approval leaves no event");

            Outbox.Row claimed = o.claim("w", Duration.ofSeconds(30)).orElseThrow();
            assertInstanceOf(Outbox.Refused.class, o.approve("c-1", "INV-1", 2, xml("v2"), "dana", null));
            assertTrue(o.markSent(claimed, "w", "R-1", null));
            assertInstanceOf(Outbox.Refused.class, o.approve("c-1", "INV-1", 2, xml("v2"), "dana", null));
            assertEquals(1, o.rows().size());
        }
    }

    @Test
    void afterAVersionIsDeadANewVersionMayBeApproved() {
        try (TenantStore s = Stores.open(dir, "acme")) {
            Outbox o = new Outbox(s);
            o.approve("c-1", "INV-1", 1, xml("v1"), "dana", null);
            Outbox.Row claimed = o.claim("w", Duration.ofSeconds(30)).orElseThrow();
            assertTrue(o.markDead(claimed, "w", "status 422", false));
            assertInstanceOf(Outbox.Queued.class, o.approve("c-1", "INV-1", 2, xml("v2"), "dana", null));
            assertEquals(List.of(CaseLog.APPROVED, CaseLog.SEND_DEAD, CaseLog.APPROVED),
                    s.read("c-1").stream().map(Event::kind).toList());
        }
    }

    @Test
    void aVersionGivenUpOnWithoutAClearAnswerKeepsTheInvoice() {
        try (TenantStore s = Stores.open(dir, "acme")) {
            Outbox o = new Outbox(s);
            o.approve("c-1", "INV-1", 1, xml("v1"), "dana", null);
            Outbox.Row claimed = o.claim("w", Duration.ofSeconds(30)).orElseThrow();
            assertTrue(o.markDead(claimed, "w", "gave up after 8 attempts; last: no answer", true));
            Outbox.Row dead = o.rows().getFirst();
            assertTrue(dead.outcomeUnknown());
            assertTrue(s.read("c-1").getLast().body().get("outcome_unknown").asBoolean(), "the case shows it too");
            long head = s.head().seq();

            var refused = assertInstanceOf(Outbox.Refused.class, o.approve("c-1", "INV-1", 2, xml("v2"), "dana", null));
            assertTrue(refused.reason().contains("may already have reached the buyer"), refused.reason());
            assertTrue(refused.reason().contains("approve that same version again"), refused.reason());
            assertEquals(1, refused.live().versionNo());
            assertEquals(head, s.head().seq(), "a refused approval leaves no event");

            var again = assertInstanceOf(Outbox.Queued.class, o.approve("c-1", "INV-1", 1, xml("v1"), "dana", null));
            assertEquals(dead.id(), again.row().id(), "the same content goes again under the same key");
            assertEquals(dead.idemKey(), again.row().idemKey());
            assertEquals(Outbox.PENDING, again.row().state());
            assertFalse(again.row().outcomeUnknown());

            // This time the network answers clearly that it will not take it: the invoice is free.
            Outbox.Row second = o.claim("w", Duration.ofSeconds(30)).orElseThrow();
            assertTrue(o.markDead(second, "w", "status 422", false));
            assertFalse(o.rows().getFirst().outcomeUnknown());
            assertInstanceOf(Outbox.Queued.class, o.approve("c-1", "INV-1", 2, xml("v2"), "dana", null));
        }
    }

    @Test
    void anOutboxWrittenBeforeTheOutcomeColumnStillOpens() {
        try (TenantStore s = Stores.open(dir, "acme")) {
            s.write(tx -> {
                try (Statement st = tx.connection().createStatement()) {
                    st.execute("""
                            CREATE TABLE outbox(id INTEGER PRIMARY KEY, case_id TEXT NOT NULL, invoice_id TEXT NOT NULL,
                              version_no INTEGER NOT NULL, idem_key TEXT NOT NULL UNIQUE, payload BLOB NOT NULL,
                              payload_sha256 TEXT NOT NULL,
                              state TEXT NOT NULL CHECK (state IN ('pending','sending','sent','dead','rejected')),
                              attempts INTEGER NOT NULL DEFAULT 0, next_attempt_at INTEGER NOT NULL, lease_owner TEXT,
                              lease_until INTEGER, receipt TEXT, last_error TEXT, approval_seq INTEGER NOT NULL)""");
                    return st.executeUpdate("INSERT INTO outbox(case_id, invoice_id, version_no, idem_key, payload, payload_sha256,"
                            + " state, next_attempt_at, approval_seq) VALUES ('c-1','INV-1',1,'k1',x'00','s1','dead',0,1)");
                }
            });
            Outbox o = new Outbox(s);
            assertFalse(o.rows().getFirst().outcomeUnknown());
            assertInstanceOf(Outbox.Queued.class, o.approve("c-1", "INV-1", 2, xml("v2"), "dana", null));
            new Outbox(s); // opening it again does not try to add the column twice
        }
    }

    @Test
    void theDatabaseItselfRefusesTwoLiveRowsForOneInvoice() {
        try (TenantStore s = Stores.open(dir, "acme")) {
            Outbox o = new Outbox(s);
            o.approve("c-1", "INV-1", 1, xml("v1"), "dana", null);
            var e = assertThrows(StoreException.class, () -> s.write(tx -> {
                try (Statement st = tx.connection().createStatement()) {
                    return st.executeUpdate("INSERT INTO outbox(case_id, invoice_id, version_no, idem_key, payload, payload_sha256,"
                            + " state, next_attempt_at, approval_seq) VALUES ('c-1','INV-1',2,'k2',x'00','s2','pending',0,1)");
                }
            }));
            assertTrue(e.getMessage().contains("UNIQUE"), e.getMessage());
        }
    }

    @Test
    void ifTheRowCannotBeWrittenTheApprovalIsNotRecordedEither() {
        try (TenantStore s = Stores.open(dir, "acme")) {
            Outbox o = new Outbox(s);
            s.write(tx -> {
                try (Statement st = tx.connection().createStatement()) {
                    return st.execute("CREATE TEMP TRIGGER boom BEFORE INSERT ON outbox BEGIN SELECT RAISE(ABORT, 'disk full'); END");
                }
            });
            assertThrows(StoreException.class, () -> o.approve("c-1", "INV-1", 1, xml("v1"), "dana", null));
            assertEquals(0, s.head().seq(), "no approval event without its outbox row");
            assertTrue(o.rows().isEmpty());
        }
    }

    @Test
    void aDeadWorkersRowBecomesClaimableWhenItsLeaseRunsOut() {
        HandClock clock = new HandClock();
        try (TenantStore s = Stores.open(dir, "acme", clock)) {
            Outbox o = new Outbox(s);
            o.approve("c-1", "INV-1", 1, xml("v1"), "dana", null);
            Outbox.Row first = o.claim("w1", Duration.ofSeconds(10)).orElseThrow();
            assertEquals(1, first.attempts());
            assertTrue(o.claim("w2", Duration.ofSeconds(10)).isEmpty(), "leased rows are not handed out twice");
            clock.advance(Duration.ofSeconds(9));
            assertTrue(o.claim("w2", Duration.ofSeconds(10)).isEmpty());
            clock.advance(Duration.ofSeconds(2)); // w1 is presumed dead
            Outbox.Row second = o.claim("w2", Duration.ofSeconds(10)).orElseThrow();
            assertEquals(first.id(), second.id());
            assertEquals(2, second.attempts());
            assertEquals("w2", second.leaseOwner());
            assertFalse(o.markSent(first, "w1", "R-1", null), "a worker that lost its lease cannot finish the row");
            assertFalse(o.retryLater(first, "w1", "late", clock.instant()));
            assertTrue(o.markSent(second, "w2", "R-1", null));
            assertEquals(1, s.read("c-1").stream().filter(e -> e.kind().equals(CaseLog.SENT)).count());
        }
    }

    @Test
    void retryLaterWaitsUntilItsTime() {
        HandClock clock = new HandClock();
        try (TenantStore s = Stores.open(dir, "acme", clock)) {
            Outbox o = new Outbox(s);
            o.approve("c-1", "INV-1", 1, xml("v1"), "dana", null);
            Outbox.Row r = o.claim("w1", Duration.ofSeconds(10)).orElseThrow();
            assertTrue(o.retryLater(r, "w1", "503", clock.instant().plusSeconds(5)));
            assertTrue(o.claim("w1", Duration.ofSeconds(10)).isEmpty());
            clock.advance(Duration.ofSeconds(5));
            assertEquals("503", o.claim("w1", Duration.ofSeconds(10)).orElseThrow().lastError());
        }
    }

    @Test
    void concurrentWorkersNeverClaimTheSameRowWhileItIsLeased() throws Exception {
        int rows = 200;
        try (TenantStore s = Stores.open(dir, "acme")) {
            Outbox o = new Outbox(s);
            for (int i = 0; i < rows; i++) o.approve("c-" + i, "INV-" + i, 1, xml("v" + i), "dana", null);
        }
        List<Long> claimed = Collections.synchronizedList(new ArrayList<>());
        List<Thread> ts = new ArrayList<>();
        for (int t = 0; t < 6; t++) {
            String w = "w" + t;
            ts.add(Thread.ofPlatform().start(() -> {
                try (TenantStore s = Stores.open(dir, "acme")) {
                    Outbox o = new Outbox(s);
                    while (true) {
                        var r = o.claim(w, Duration.ofMinutes(5));
                        if (r.isEmpty()) return;
                        claimed.add(r.get().id());
                    }
                }
            }));
        }
        for (Thread t : ts) t.join();
        assertEquals(rows, claimed.size());
        assertEquals(rows, new HashSet<>(claimed).size());
    }
}
