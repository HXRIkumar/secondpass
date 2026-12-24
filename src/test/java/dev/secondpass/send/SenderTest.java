package dev.secondpass.send;

import com.fasterxml.jackson.databind.JsonNode;
import dev.secondpass.rules.Validator;
import dev.secondpass.store.Canonical;
import dev.secondpass.store.CaseLog;
import dev.secondpass.store.Stores;
import dev.secondpass.store.TenantStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static dev.secondpass.send.OutboxTest.xml;
import static org.junit.jupiter.api.Assertions.*;

class SenderTest {
    @TempDir
    Path dir;
    MockAccessPoint ap;
    TenantStore store;
    Outbox outbox;

    @BeforeEach
    void start() {
        ap = MockAccessPoint.start(new MockAccessPoint.Options(0, dir.resolve("ap/ap.db"), null, "pint-ae", "1.0.5",
                0.0, Duration.ZERO, 7));
        store = Stores.open(dir, "acme");
        outbox = new Outbox(store);
    }

    @AfterEach
    void stop() {
        store.close();
        ap.close();
    }

    Sender sender(int maxAttempts, Duration timeout, boolean keys) {
        return new Sender(outbox, new Sender.Options("w", ap.uri(), timeout.plusSeconds(5), timeout, maxAttempts,
                Duration.ofMillis(1), Duration.ofMillis(4), keys));
    }

    /** Sends until a row reaches an end state; returns every result on the way. */
    static List<Sender.Result> drive(Sender s) throws Exception {
        List<Sender.Result> out = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            Sender.Result r = s.sendOne();
            if (r == Sender.Result.IDLE) {
                Thread.sleep(2);
                continue;
            }
            out.add(r);
            if (r == Sender.Result.SENT || r == Sender.Result.DEAD) return out;
        }
        fail("row never finished: " + out);
        return out;
    }

    JsonNode get(String path) throws Exception {
        var resp = HttpClient.newHttpClient().send(HttpRequest.newBuilder(ap.uri().resolve(path)).build(),
                HttpResponse.BodyHandlers.ofString());
        return Canonical.parse(resp.body());
    }

    @Test
    void sendsEveryApprovedRowOnceAndRecordsTheReceipt() throws Exception {
        for (int i = 0; i < 20; i++) outbox.approve("c-" + i, "INV-" + i, 1, xml("v" + i), "dana", null);
        Sender s = sender(5, Duration.ofSeconds(5), true);
        s.run(4, Duration.ofMillis(5), () -> outbox.live() == 0);
        assertEquals(20, outbox.counts().get(Outbox.SENT));
        JsonNode deliveries = get("/deliveries");
        assertEquals(20, deliveries.size());
        for (JsonNode d : deliveries) {
            Outbox.Row row = outbox.byReceipt(d.get("receipt").asText()).orElseThrow();
            assertEquals(row.idemKey(), d.get("idem_key").asText());
            assertEquals("acme", d.get("tenant").asText());
            assertEquals(1, store.read(row.caseId()).stream().filter(e -> e.kind().equals(CaseLog.SENT)).count());
        }
        assertTrue(store.verify().ok());
    }

    @Test
    void storedButNoAnswerIsDeliveredOnceThanksToTheKey() throws Exception {
        outbox.approve("c-1", "INV-1", 1, xml("v1"), "dana", null);
        ap.setFaults(new MockAccessPoint.Faults(0, 1.0, 0, 0, 0, 0));
        Sender s = sender(10, Duration.ofSeconds(5), true);
        assertEquals(Sender.Result.RETRY, s.sendOne(), "the access point stored it but never answered");
        assertEquals(1, get("/deliveries").size());
        ap.setFaults(MockAccessPoint.Faults.NONE);
        assertEquals(List.of(Sender.Result.SENT), drive(s));
        JsonNode deliveries = get("/deliveries");
        assertEquals(1, deliveries.size());
        assertEquals(deliveries.get(0).get("receipt").asText(), outbox.rows().getFirst().receipt(),
                "the retry got the original receipt back");
        assertEquals(1, get("/stats").get("duplicates_suppressed").asInt());
        JsonNode sent = store.read("c-1").getLast().body();
        assertTrue(sent.get("response").get("duplicate").asBoolean());
    }

    @Test
    void withoutKeysTheSameFaultDeliversTwice() throws Exception {
        outbox.approve("c-1", "INV-1", 1, xml("v1"), "dana", null);
        ap.setFaults(new MockAccessPoint.Faults(0, 1.0, 0, 0, 0, 0));
        Sender s = sender(10, Duration.ofSeconds(5), false);
        assertEquals(Sender.Result.RETRY, s.sendOne());
        ap.setFaults(MockAccessPoint.Faults.NONE);
        drive(s);
        assertEquals(2, get("/deliveries").size(), "this is why the key exists");
    }

    @Test
    void sameKeyWithOtherContentIsAConflict() throws Exception {
        String key = "k".repeat(64);
        HttpClient c = HttpClient.newHttpClient();
        var first = c.send(HttpRequest.newBuilder(ap.uri().resolve("/invoices")).header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofByteArray(xml("a"))).build(), HttpResponse.BodyHandlers.ofString());
        var same = c.send(HttpRequest.newBuilder(ap.uri().resolve("/invoices")).header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofByteArray(xml("a"))).build(), HttpResponse.BodyHandlers.ofString());
        var other = c.send(HttpRequest.newBuilder(ap.uri().resolve("/invoices")).header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofByteArray(xml("b"))).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, first.statusCode());
        assertEquals(200, same.statusCode());
        assertEquals(Canonical.parse(first.body()).get("receipt"), Canonical.parse(same.body()).get("receipt"));
        assertTrue(Canonical.parse(same.body()).get("duplicate").asBoolean());
        assertEquals(409, other.statusCode());
        assertEquals(1, get("/deliveries").size());
    }

    @Test
    void throttlingAndOutagesAreRetriedWithBackoff() throws Exception {
        outbox.approve("c-1", "INV-1", 1, xml("v1"), "dana", null);
        ap.setFaults(new MockAccessPoint.Faults(0, 0, 0, 0, 2, 2));
        List<Sender.Result> results = drive(sender(10, Duration.ofSeconds(5), true));
        assertEquals(List.of(Sender.Result.RETRY, Sender.Result.RETRY, Sender.Result.RETRY, Sender.Result.RETRY,
                Sender.Result.SENT), results);
        assertEquals(5, outbox.rows().getFirst().attempts());
        assertEquals(1, get("/deliveries").size());
    }

    @Test
    void aSlowAnswerPastTheTimeoutIsRetriedAndStillDeliveredOnce() throws Exception {
        outbox.approve("c-1", "INV-1", 1, xml("v1"), "dana", null);
        ap.setFaults(new MockAccessPoint.Faults(0, 0, 1500, 1.0, 0, 0));
        Sender s = sender(10, Duration.ofMillis(300), true);
        assertEquals(Sender.Result.RETRY, s.sendOne());
        ap.setFaults(MockAccessPoint.Faults.NONE);
        assertEquals(List.of(Sender.Result.SENT), drive(s));
        assertEquals(1, get("/deliveries").size());
    }

    @Test
    void movesToDeadAfterMaxAttempts() throws Exception {
        outbox.approve("c-1", "INV-1", 1, xml("v1"), "dana", null);
        ap.setFaults(new MockAccessPoint.Faults(1.0, 0, 0, 0, 0, 0));
        List<Sender.Result> results = drive(sender(3, Duration.ofSeconds(5), true));
        assertEquals(List.of(Sender.Result.RETRY, Sender.Result.RETRY, Sender.Result.DEAD), results);
        Outbox.Row row = outbox.rows().getFirst();
        assertEquals(Outbox.DEAD, row.state());
        assertTrue(row.lastError().contains("gave up after 3"), row.lastError());
        assertTrue(row.outcomeUnknown(), "no attempt got a clear answer");
        assertEquals(CaseLog.SEND_DEAD, store.read("c-1").getLast().kind());
        assertEquals(0, get("/deliveries").size());
        assertInstanceOf(Outbox.Refused.class, outbox.approve("c-1", "INV-1", 2, xml("v2"), "dana", null),
                "v1 may have arrived, so v2 must wait");
    }

    @Test
    void aClearRefusalFromTheNetworkFreesTheInvoice() throws Exception {
        var q = (Outbox.Queued) outbox.approve("c-1", "INV-1", 1, xml("v1"), "dana", null);
        // The key is already taken at the access point by other bytes, so it answers 409.
        HttpClient.newHttpClient().send(HttpRequest.newBuilder(ap.uri().resolve("/invoices")).header("Idempotency-Key", q.row().idemKey())
                .header("X-Tenant", "acme").POST(HttpRequest.BodyPublishers.ofByteArray(xml("other"))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(List.of(Sender.Result.DEAD), drive(sender(3, Duration.ofSeconds(5), true)));
        Outbox.Row row = outbox.rows().getFirst();
        assertTrue(row.lastError().startsWith("status 409"), row.lastError());
        assertFalse(row.outcomeUnknown());
        assertInstanceOf(Outbox.Queued.class, outbox.approve("c-1", "INV-1", 2, xml("v2"), "dana", null));
    }

    @Test
    void contentChangedAfterApprovalIsNeverSent() throws Exception {
        outbox.approve("c-1", "INV-1", 1, xml("v1"), "dana", null);
        outbox.approve("c-2", "INV-2", 1, xml("v2"), "dana", null);
        // Someone with the file swaps the queued bytes; on the second row they fix up the row's own hash too.
        byte[] other = xml("pay someone else");
        store.write(tx -> {
            try (var p = tx.connection().prepareStatement("UPDATE outbox SET payload = ? WHERE case_id = 'c-1'")) {
                p.setBytes(1, other);
                p.executeUpdate();
            }
            try (var p = tx.connection().prepareStatement("UPDATE outbox SET payload = ?, payload_sha256 = ? WHERE case_id = 'c-2'")) {
                p.setBytes(1, other);
                p.setString(2, Canonical.sha256(other));
                return p.executeUpdate();
            }
        });
        Sender s = sender(3, Duration.ofSeconds(5), true);
        assertEquals(List.of(Sender.Result.DEAD), drive(s));
        assertEquals(List.of(Sender.Result.DEAD), drive(s));
        assertEquals(0, get("/deliveries").size(), "nothing went out");
        for (Outbox.Row row : outbox.rows()) {
            assertEquals(Outbox.DEAD, row.state());
            assertEquals("the queued content is not what was approved", row.lastError());
            var last = store.read(row.caseId()).getLast();
            assertEquals(CaseLog.SEND_DEAD, last.kind());
            assertEquals("the queued content is not what was approved", last.body().get("error").asText());
        }
    }

    @Test
    void theBuyerSidesRejectionLandsOnTheCaseOnce() throws Exception {
        ap.close();
        ap = MockAccessPoint.start(new MockAccessPoint.Options(0, dir.resolve("ap2/ap.db"), null, "pint-ae", "1.0.5",
                1.0, Duration.ZERO, 7));
        outbox.approve("c-1", "INV-1", 1, xml("v1"), "dana", null);
        drive(sender(3, Duration.ofSeconds(5), true));
        BuyerFeed feed = new BuyerFeed(outbox, ap.uri());
        assertEquals(new BuyerFeed.Polled(1, 1, 0), feed.pollOnce());
        assertEquals(new BuyerFeed.Polled(0, 0, 0), feed.pollOnce(), "the feed position was saved with the event");
        var last = store.read("c-1").getLast();
        assertEquals(CaseLog.BUYER_REJECTED, last.kind());
        assertFalse(last.body().get("reason").asText().isBlank());
        assertEquals("rejected_by_buyer", new CaseLog(store).current("c-1").status());
    }

    @Test
    void afterABuyerRejectionOnlyACorrectedVersionCanGoOut() throws Exception {
        ap.close();
        ap = MockAccessPoint.start(new MockAccessPoint.Options(0, dir.resolve("ap4/ap.db"), null, "pint-ae", "1.0.5",
                1.0, Duration.ZERO, 7));
        outbox.approve("c-1", "INV-1", 1, xml("v1"), "dana", null);
        drive(sender(3, Duration.ofSeconds(5), true));
        assertInstanceOf(Outbox.Refused.class, outbox.approve("c-1", "INV-1", 2, xml("v2"), "dana", null), "v1 is still live");
        new BuyerFeed(outbox, ap.uri()).pollOnce();

        assertEquals(Outbox.REJECTED, outbox.rows().getFirst().state());
        assertInstanceOf(Outbox.Refused.class, outbox.approve("c-1", "INV-1", 1, xml("v1"), "dana", null), "the rejected content again");
        assertInstanceOf(Outbox.Queued.class, outbox.approve("c-1", "INV-1", 2, xml("v2"), "dana", null));
        assertEquals(1, outbox.live());
    }

    @Test
    void theAccessPointChecksInvoicesWithTheOfficialRules() throws Exception {
        Path home = Validator.defaultHome();
        Path examples = home.resolve("vendor/pint-ae/1.0.5/unpacked/trn-invoice/example");
        Assumptions.assumeTrue(Files.isDirectory(examples), "needs SECONDPASS_HOME with the rule files");
        ap.close();
        ap = MockAccessPoint.start(new MockAccessPoint.Options(0, dir.resolve("ap3/ap.db"), new Validator(home),
                "pint-ae", "1.0.5", 0.0, Duration.ZERO, 7));
        byte[] good = Files.readAllBytes(examples.resolve("Standard tax invoice.xml"));
        outbox.approve("c-good", "INV-good", 1, good, "dana", null);
        assertEquals(Sender.Result.SENT, drive(sender(3, Duration.ofSeconds(30), true)).getLast());
        outbox.approve("c-bad", "INV-bad", 1, xml("not an invoice"), "dana", null);
        assertEquals(List.of(Sender.Result.DEAD), drive(sender(3, Duration.ofSeconds(30), true)));
        assertTrue(outbox.rows().getLast().lastError().startsWith("status 422"), outbox.rows().getLast().lastError());
        assertEquals(1, get("/deliveries").size());
    }

    @Test
    void refusesALeaseShorterThanARequest() {
        assertThrows(IllegalArgumentException.class, () -> new Sender(outbox, new Sender.Options("w", URI.create("http://x"),
                Duration.ofSeconds(1), Duration.ofSeconds(2), 3, Duration.ofMillis(1), Duration.ofMillis(1), true)));
    }
}
