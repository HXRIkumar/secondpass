package dev.secondpass.send;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.secondpass.store.Canonical;
import dev.secondpass.store.CaseLog;
import dev.secondpass.store.TenantStore;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;

/**
 * Reads what the buyer's side said about delivered invoices ({@code GET /events?since=}) and appends a
 * {@code receipt} or {@code buyer_rejected} event to the right case. The position in the feed is saved
 * in the same transaction as the events, so each outcome is recorded exactly once.
 */
public final class BuyerFeed {
    private final Outbox outbox;
    private final URI accessPoint;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public BuyerFeed(Outbox outbox, URI accessPoint) {
        this.outbox = outbox;
        this.accessPoint = accessPoint;
        outbox.store().write(tx -> {
            try (Statement s = tx.connection().createStatement()) {
                s.execute("CREATE TABLE IF NOT EXISTS feed_cursor(source TEXT PRIMARY KEY, last_id INTEGER NOT NULL)");
            }
            return null;
        });
    }

    public record Polled(int read, int recorded, int unmatched) {}

    /** Reads one page of the feed and records it. */
    public Polled pollOnce() throws IOException, InterruptedException {
        TenantStore store = outbox.store();
        long since = store.query(c -> {
            try (Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("SELECT last_id FROM feed_cursor WHERE source = 'access_point'")) {
                return r.next() ? r.getLong(1) : 0L;
            }
        });
        URI uri = accessPoint.resolve("/events?since=" + since + "&tenant="
                + URLEncoder.encode(store.tenantId(), StandardCharsets.UTF_8));
        HttpResponse<String> resp = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) throw new IOException("feed answered " + resp.statusCode());
        JsonNode events = Canonical.parse(resp.body());
        if (events.isEmpty()) return new Polled(0, 0, 0);
        return store.write(tx -> {
            int recorded = 0, unmatched = 0;
            long last = since;
            for (JsonNode e : events) {
                last = Math.max(last, e.get("id").asLong());
                String caseId = null;
                try (PreparedStatement p = tx.connection().prepareStatement("SELECT case_id FROM outbox WHERE receipt = ?")) {
                    p.setString(1, e.path("receipt").asText());
                    try (ResultSet r = p.executeQuery()) {
                        if (r.next()) caseId = r.getString(1);
                    }
                }
                if (caseId == null) {
                    unmatched++;
                    continue;
                }
                ObjectNode body = Canonical.MAPPER.createObjectNode();
                body.put("invoice_id", e.path("invoice_id").asText());
                body.put("receipt", e.path("receipt").asText());
                body.put("feed_id", e.get("id").asLong());
                boolean rejected = "rejected".equals(e.path("kind").asText());
                if (rejected) {
                    body.put("reason", e.path("reason").asText());
                    Outbox.retire(tx.connection(), e.path("receipt").asText());
                }
                tx.append(rejected ? CaseLog.BUYER_REJECTED : CaseLog.RECEIPT, caseId, body);
                recorded++;
            }
            try (PreparedStatement p = tx.connection().prepareStatement(
                    "INSERT INTO feed_cursor(source, last_id) VALUES ('access_point', ?)"
                            + " ON CONFLICT(source) DO UPDATE SET last_id = excluded.last_id")) {
                p.setLong(1, last);
                p.executeUpdate();
            }
            return new Polled(events.size(), recorded, unmatched);
        });
    }
}
