package dev.secondpass.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class TenantStoreTest {
    @TempDir
    Path dir;

    static ObjectNode body(String k, Object v) {
        ObjectNode n = Canonical.MAPPER.createObjectNode();
        n.set(k, Canonical.MAPPER.valueToTree(v));
        return n;
    }

    @Test
    void appendsReadsAndChains() {
        try (TenantStore s = Stores.open(dir, "acme")) {
            assertEquals(new TenantStore.Head(0, TenantStore.GENESIS), s.head());
            Event a = s.append("case_opened", "c-1", body("invoice_id", "INV-1"));
            Event b = s.append("case_opened", "c-2", body("invoice_id", "INV-2"));
            Event c = s.append("step", "c-1", body("did", "looked"));
            assertEquals(1, a.seq());
            assertEquals(TenantStore.GENESIS, a.prevHash());
            assertEquals(a.hash(), b.prevHash());
            assertEquals(b.hash(), c.prevHash());
            assertEquals(List.of(1L, 3L), s.read("c-1").stream().map(Event::seq).toList());
            assertEquals(List.of(2L, 3L), s.readFrom(1, 10).stream().map(Event::seq).toList());
            assertEquals(List.of(2L), s.readFrom(1, 1).stream().map(Event::seq).toList());
            assertEquals(new TenantStore.Head(3, c.hash()), s.head());
            assertEquals(List.of("c-1", "c-2"), s.caseIds());
            assertTrue(s.verify().ok());
            assertEquals(3, s.verify().checked());
        }
    }

    @Test
    void sameValueAlwaysHashesTheSame() {
        JsonNode one = Canonical.parse("{\"b\":[1,0.10,1E+2,1.0E-4],\"a\":{\"y\":true,\"x\":null,\"z\":\"\\u00e9\"}}");
        JsonNode two = Canonical.parse("{\"a\":{\"z\":\"é\",\"x\":null,\"y\":true},\"b\":[1,0.10,1E+2,1.0E-4]}");
        String text = Canonical.json(one);
        assertEquals(text, Canonical.json(two));
        assertEquals(text, Canonical.json(Canonical.parse(text)), "writing what was read gives the same text");
        ObjectNode fromDouble = Canonical.MAPPER.createObjectNode().put("usd", 0.0001);
        assertEquals(Canonical.json(fromDouble), Canonical.json(Canonical.parse(Canonical.json(fromDouble))));
        try (TenantStore s = Stores.open(dir, "acme")) {
            s.append("step", "c-1", (ObjectNode) one);
            s.append("step", "c-1", fromDouble);
        }
        try (TenantStore s = Stores.open(dir, "acme")) {
            assertTrue(s.verify().ok(), "the chain still checks after the values went through the file");
        }
    }

    @Test
    void triggersRefuseUpdateAndDelete() {
        try (TenantStore s = Stores.open(dir, "acme")) {
            s.append("step", "c-1", body("did", "x"));
            var upd = assertThrows(StoreException.class, () -> s.write(tx -> {
                try (Statement st = tx.connection().createStatement()) {
                    return st.executeUpdate("UPDATE events SET body = '{}' WHERE seq = 1");
                }
            }));
            assertTrue(upd.getMessage().contains("append-only"), upd.getMessage());
            var del = assertThrows(StoreException.class, () -> s.write(tx -> {
                try (Statement st = tx.connection().createStatement()) {
                    return st.executeUpdate("DELETE FROM events");
                }
            }));
            assertTrue(del.getMessage().contains("append-only"), del.getMessage());
            assertEquals(1, s.head().seq());
            assertTrue(s.verify().ok());
        }
    }

    @Test
    void verifyNamesTheRowWhereOneByteWasChanged() throws Exception {
        Path file;
        try (TenantStore s = Stores.open(dir, "acme")) {
            for (int i = 1; i <= 6; i++) s.append("step", "c-" + (i % 2), body("amount", "100" + i));
            file = s.file();
        }
        // An attacker with file access drops the trigger and flips one character of row 4.
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + file); Statement st = raw.createStatement()) {
            st.execute("DROP TRIGGER events_no_update");
            assertEquals(1, st.executeUpdate("UPDATE events SET body = replace(body, '1004', '1009') WHERE seq = 4"));
        }
        try (TenantStore s = Stores.open(dir, "acme")) {
            Verification v = s.verify();
            assertFalse(v.ok());
            assertEquals(4, v.firstBrokenSeq(), v.toString());
            assertEquals(3, v.checked());
            assertTrue(v.reason().contains("hash"), v.reason());
        }
    }

    @Test
    void verifyCatchesARecomputedHashAndADeletedRow() throws Exception {
        Path file;
        try (TenantStore s = Stores.open(dir, "acme")) {
            for (int i = 1; i <= 6; i++) s.append("step", "c-1", body("n", i));
            file = s.file();
        }
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + file); Statement st = raw.createStatement()) {
            st.execute("DROP TRIGGER events_no_update");
            st.execute("DROP TRIGGER events_no_delete");
            // row 2 rewritten with a hash that matches its new content: the link from row 3 breaks
            var r = st.executeQuery("SELECT prev_hash, at FROM events WHERE seq = 2");
            r.next();
            String fake = TenantStore.hash(r.getString(1), 2, r.getString(2), "step", "c-1", Canonical.parse("{\"n\":99}"));
            r.close();
            st.executeUpdate("UPDATE events SET body = '{\"n\":99}', hash = '" + fake + "' WHERE seq = 2");
        }
        try (TenantStore s = Stores.open(dir, "acme")) {
            assertEquals(3, s.verify().firstBrokenSeq());
        }
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + file); Statement st = raw.createStatement()) {
            st.execute("DROP TRIGGER events_no_delete");
            st.executeUpdate("DELETE FROM events WHERE seq >= 2");
            st.executeUpdate("INSERT INTO events SELECT 3, at, kind, case_id, body, prev_hash, hash FROM events WHERE seq = 1");
        }
        try (TenantStore s = Stores.open(dir, "acme")) {
            Verification v = s.verify();
            assertEquals(2, v.firstBrokenSeq(), v.toString());
            assertTrue(v.reason().contains("missing"));
        }
    }

    @Test
    void manyHandlesInOneProcessAppendWithoutLosingOrRepeatingASeq() throws Exception {
        int threads = 8, each = 100;
        List<Thread> ts = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int id = t;
            ts.add(Thread.ofPlatform().start(() -> {
                try (TenantStore s = Stores.open(dir, "acme")) {
                    for (int i = 0; i < each; i++) s.append("step", "w-" + id, body("i", i));
                }
            }));
        }
        for (Thread t : ts) t.join();
        try (TenantStore s = Stores.open(dir, "acme")) {
            assertEquals(threads * each, s.head().seq());
            assertTrue(s.verify().ok());
            for (int t = 0; t < threads; t++) assertEquals(each, s.read("w-" + t).size());
        }
    }

    @Test
    void severalProcessesAppendAtOnce() throws Exception {
        int procs = 4, each = 150;
        Path file;
        try (TenantStore s = Stores.open(dir, "acme")) {
            file = s.file();
        }
        String java = ProcessHandle.current().info().command().orElse("java");
        List<Process> ps = new ArrayList<>();
        for (int p = 0; p < procs; p++) {
            ps.add(new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                    AppendWorker.class.getName(), dir.toString(), "acme", "p-" + p, String.valueOf(each))
                    .inheritIO().start());
        }
        for (Process p : ps) {
            assertTrue(p.waitFor(120, TimeUnit.SECONDS));
            assertEquals(0, p.exitValue());
        }
        try (TenantStore s = Stores.open(dir, "acme")) {
            assertEquals(procs * each, s.head().seq());
            Verification v = s.verify();
            assertTrue(v.ok(), v.toString());
            Set<String> seen = new HashSet<>();
            for (Event e : s.readFrom(0, procs * each)) assertTrue(seen.add(e.caseId() + "/" + e.body().get("i")));
        }
        assertTrue(file.toFile().exists());
    }
}
