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
            assertTrue(o.markDead(claimed, "w", "status 422"));
            assertInstanceOf(Outbox.Queued.class, o.approve("c-1", "INV-1", 2, xml("v2"), "dana", null));
            assertEquals(List.of(CaseLog.APPROVED, CaseLog.SEND_DEAD, CaseLog.APPROVED),
                    s.read("c-1").stream().map(Event::kind).toList());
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
