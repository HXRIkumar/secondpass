package dev.secondpass.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.secondpass.Fixture;
import dev.secondpass.agent.Arm;
import dev.secondpass.desk.Desk;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;

import static dev.secondpass.Fixture.TRN_PATH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The service from the outside, without a model: who may read and change what, and one invoice all the way to the buyer. */
class HttpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path tmp;
    private App app;
    private Http http;
    private final HttpClient client = HttpClient.newHttpClient();

    private record Reply(int status, JsonNode json, HttpResponse<String> raw) {}

    @BeforeEach
    void start() throws IOException {
        assumeTrue(Fixture.available(), "official rule files not downloaded");
        app = new App(Fixture.validator(), null, new App.Settings(tmp.resolve("data"), Arm.of("kernel"), 0, Duration.ofMillis(100), 2));
        app.addCompany("acme", Fixture.tenant(tmp.resolve("src-acme"), "", Fixture.EMAIL), new Desk.Network(Fixture.PACK, Fixture.VERSION));
        app.addCompany("noor", Fixture.tenant(tmp.resolve("src-noor"), Fixture.BUYER_TRN), new Desk.Network(Fixture.PACK, Fixture.VERSION));
        http = new Http(app, 0);
    }

    @AfterEach
    void stop() {
        if (http != null) http.close();
        if (app != null) app.close();
    }

    private Reply call(String method, String path, String cookie, String body, String... headers) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http.port() + path));
        if (cookie != null) b.header("Cookie", cookie);
        for (int i = 0; i + 1 < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        if (method.equals("POST")) {
            if (headers.length == 0) b.header("Content-Type", "application/json");
            b.POST(HttpRequest.BodyPublishers.ofString(body));
        }
        HttpResponse<String> r = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
        JsonNode json = r.headers().firstValue("Content-Type").orElse("").startsWith("application/json") ? JSON.readTree(r.body()) : null;
        return new Reply(r.statusCode(), json, r);
    }

    private String signIn(String tenant, String name) throws Exception {
        Reply r = call("POST", "/api/login", null, JSON.writeValueAsString(java.util.Map.of("tenant", tenant, "name", name)));
        assertEquals(200, r.status());
        String cookie = r.raw().headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(cookie.contains("HttpOnly") && cookie.contains("SameSite=Strict"), cookie);
        return cookie.substring(0, cookie.indexOf(';'));
    }

    private JsonNode until(String cookie, String path, Predicate<JsonNode> done) throws Exception {
        JsonNode last = null;
        for (int i = 0; i < 200; i++) {
            last = call("GET", path, cookie, null).json();
            if (done.test(last)) return last;
            Thread.sleep(50);
        }
        throw new AssertionError("Still not there: " + last);
    }

    @Test
    void nothingIsReadableWithoutASessionOrFromAnotherCompany() throws Exception {
        app.desk().open("noor", "c-1", Fixture.PACK, Fixture.VERSION, Fixture.brokenTrn().getBytes(), null);
        assertEquals(401, call("GET", "/api/t/noor/cases", null, null).status());
        assertEquals(401, call("GET", "/api/t/noor/cases", "sp=made-up", null).status());

        String acme = signIn("acme", "Mallory");
        assertEquals(403, call("GET", "/api/t/noor/cases", acme, null).status());
        assertEquals(403, call("GET", "/api/t/noor/cases/c-1", acme, null).status());
        assertEquals(403, call("GET", "/api/t/noor/audit", acme, null).status());
        assertEquals(403, call("POST", "/api/t/noor/cases/c-1/approve", acme, "{}").status());
        assertEquals(404, call("GET", "/api/t/acme/cases/c-1", acme, null).status(), "the same id in her own company is simply not there");
        assertEquals(0, call("GET", "/api/t/acme/cases", acme, null).json().path("cases").size());
    }

    @Test
    void theCausesPageShowsOnlyTheSignedInCompanysInvoices() throws Exception {
        Path source = Path.of("exam/batches/dev/3d4f4372d9");
        assumeTrue(Files.exists(source), "dev batches not here");
        Path batches = tmp.resolve("batches");
        try (var files = Files.walk(source)) {
            for (Path f : files.toList()) {
                Path to = batches.resolve(source.getFileName().toString()).resolve(source.relativize(f).toString());
                if (Files.isDirectory(f)) Files.createDirectories(to);
                else Files.copy(f, to);
            }
        }
        JsonNode b = JSON.readTree(source.resolve("batch.json").toFile());
        String tenant = b.path("tenant").asText();
        int opened = app.seedBatches(Path.of("exam/tenants"), batches);
        assertEquals(b.path("case_ids").size(), opened);
        assertEquals(opened, app.seedBatches(Path.of("exam/tenants"), batches), "loading the same folder again adds nothing");
        assertEquals(opened, app.desk().list(tenant).size());
        assertEquals(b.path("history").size(), app.desk().archived(tenant));

        Set<String> mine = new HashSet<>();
        b.path("case_ids").forEach(id -> mine.add(id.asText()));
        String own = signIn(tenant, "Asha");
        Reply r = call("GET", "/api/t/" + tenant + "/causes", own, null);
        assertEquals(200, r.status());
        assertTrue(r.json().path("groups").size() > 0, r.json().toString());
        for (JsonNode g : r.json().path("groups")) {
            for (JsonNode i : g.path("invoices")) assertTrue(mine.contains(i.path("case_id").asText()), i.toString());
        }

        String acme = signIn("acme", "Mallory");
        assertEquals(403, call("GET", "/api/t/" + tenant + "/causes", acme, null).status());
        Reply empty = call("GET", "/api/t/acme/causes", acme, null);
        assertEquals(200, empty.status());
        assertEquals(0, empty.json().path("rejected").asInt());
        assertTrue(empty.json().path("groups").isArray() && empty.json().path("groups").isEmpty());
        assertTrue(empty.json().path("questions").isArray());
    }

    /** The HTTP client will not let a caller choose the Host header, so this one writes the request itself. */
    private int rawStatus(String method, String path, String host, String... headers) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", http.port())) {
            StringBuilder req = new StringBuilder(method + " " + path + " HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n");
            for (int i = 0; i + 1 < headers.length; i += 2) req.append(headers[i]).append(": ").append(headers[i + 1]).append("\r\n");
            String body = method.equals("POST") ? "{\"tenant\":\"acme\",\"name\":\"Asha\"}" : "";
            if (method.equals("POST")) req.append("Content-Type: application/json\r\nContent-Length: ").append(body.length()).append("\r\n");
            OutputStream out = socket.getOutputStream();
            out.write((req + "\r\n" + body).getBytes(StandardCharsets.UTF_8));
            out.flush();
            InputStream in = socket.getInputStream();
            String status = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().findFirst().orElse("");
            return Integer.parseInt(status.split(" ")[1]);
        }
    }

    @Test
    void onlyThisMachinesOwnNamesAreAnswered() throws Exception {
        String acme = signIn("acme", "Asha");
        // A rebinding page: its own name now points at 127.0.0.1, so its Origin and Host agree.
        String evil = "evil.example:" + http.port();
        assertEquals(421, rawStatus("POST", "/api/login", evil, "Origin", "http://" + evil));
        assertEquals(421, rawStatus("GET", "/api/t/acme/cases", evil, "Cookie", acme));
        assertEquals(421, rawStatus("GET", "/", evil));
        assertEquals(421, rawStatus("GET", "/", "127.0.0.1.evil.example"));

        for (String host : new String[]{"localhost", "localhost:" + http.port(), "127.0.0.1:" + http.port(), "[::1]:" + http.port()}) {
            assertEquals(200, rawStatus("GET", "/", host), host);
            assertEquals(200, rawStatus("GET", "/api/t/acme/cases", host, "Cookie", acme), host);
        }
        assertEquals(200, rawStatus("POST", "/api/login", "localhost:" + http.port(), "Origin", "http://localhost:" + http.port()));
    }

    @Test
    void aChangeMustBeJsonFromThisSite() throws Exception {
        String acme = signIn("acme", "Asha");
        assertEquals(415, call("POST", "/api/t/acme/cases/c-1/approve", acme, "x=1", "Content-Type", "application/x-www-form-urlencoded").status());
        assertEquals(403, call("POST", "/api/t/acme/cases/c-1/approve", acme, "{}", "Content-Type", "application/json", "Origin", "http://evil.example").status());
        assertEquals(400, call("POST", "/api/login", null, "{\"tenant\":\"acme\",\"name\":\" \"}").status());
        assertEquals(404, call("POST", "/api/login", null, "{\"tenant\":\"nobody\",\"name\":\"A\"}").status());
    }

    @Test
    void oneInvoiceFromRejectionToTheBuyersAnswer() throws Exception {
        String acme = signIn("acme", "Asha");
        String xml = JSON.writeValueAsString(java.util.Map.of("case_id", "c-9", "xml", Fixture.brokenTrn()));
        assertEquals(200, call("POST", "/api/t/acme/cases", acme, xml).status());
        JsonNode v = until(acme, "/api/t/acme/cases/c-9", n -> n.path("stage").asText().equals("needs_answer"));
        assertFalse(v.path("can_approve").asBoolean());
        assertFalse(call("POST", "/api/t/acme/cases/c-9/approve", acme, "{}").json().path("ok").asBoolean());

        // The name on the answer is the signed-in person's, whatever the request claims.
        String answer = JSON.writeValueAsString(java.util.Map.of("path", TRN_PATH, "value", Fixture.BUYER_TRN, "by", "Someone Else"));
        assertEquals(200, call("POST", "/api/t/acme/cases/c-9/answer", acme, answer).status());
        v = until(acme, "/api/t/acme/cases/c-9", n -> n.path("stage").asText().equals("ready"));
        assertEquals("Asha", v.path("questions").get(0).path("answered_by").asText());

        int latest = v.path("versions").size();
        assertEquals(2, latest, "the answer made a second version");
        // A page still showing version 1 cannot approve what it never showed.
        Reply stale = call("POST", "/api/t/acme/cases/c-9/approve", acme, "{\"version_no\":1}");
        assertEquals(409, stale.status());
        assertEquals("This invoice changed after you opened it. Read it again before approving.", stale.json().path("error").asText());
        assertEquals(400, call("POST", "/api/t/acme/cases/c-9/approve", acme, "{\"version_no\":\"2\"}").status());
        assertTrue(call("POST", "/api/t/acme/cases/c-9/approve", acme, "{}").json().path("ok").asBoolean(), "without a version it still works");
        assertTrue(call("POST", "/api/t/acme/cases/c-9/approve", acme, "{\"version_no\":" + latest + "}").json().path("ok").asBoolean());
        v = until(acme, "/api/t/acme/cases/c-9", n -> n.path("stage").asText().equals("accepted"));
        assertEquals("Asha", v.path("approval").path("by").asText());
        assertNotNull(v.path("delivery").path("receipt").asText(null));

        assertTrue(call("GET", "/api/t/acme/audit", acme, null).json().path("ok").asBoolean());
        assertTrue(call("GET", "/api/t/acme/cases/c-9/recheck", acme, null).json().path("reproduced").asBoolean());
        JsonNode list = call("GET", "/api/t/acme/cases", acme, null).json();
        assertEquals(1, list.path("stages").path("accepted").asInt());
    }

    @Test
    void thePublishersOwnExamplesAreTriedAgainstTheNextVersion() throws Exception {
        assumeTrue(Fixture.validator().packs().stream().anyMatch(p -> p.key().equals("peppol-bis3@3.1.0")), "second rule pack not downloaded");
        int kept = app.seedExamples("peppol-bis3", "3.0.22");
        assertTrue(kept > 0);
        String room = "examples-peppol-bis3-3-0-22";
        String cookie = signIn(room, "Asha");
        JsonNode f = call("GET", "/api/t/" + room + "/forecast?to=3.1.0", cookie, null).json();
        assertEquals(kept, f.path("passing_today").asInt());
        assertEquals(kept, f.path("already_sent").asInt());
        assertTrue(f.path("would_be_rejected").asInt() > 0, "the publisher's own examples do not all survive its next version");
        assertEquals("sent_before", f.path("invoices").get(0).path("stage").asText());
        assertEquals(403, call("GET", "/api/t/" + room + "/forecast", signIn("acme", "Asha"), null).status());
    }

    @Test
    void theServiceComesBackWithItsCompaniesAndUnfinishedCases() throws Exception {
        app.desk().open("noor", "c-1", Fixture.PACK, Fixture.VERSION, Fixture.brokenTrn().getBytes(), null);
        http.close();
        app.close();

        app = new App(Fixture.validator(), null, new App.Settings(tmp.resolve("data"), Arm.of("kernel"), 0, Duration.ofMillis(100), 2));
        app.restore();
        assertEquals(1, app.resume(), "the case that was never worked is picked up");
        http = new Http(app, 0);
        String noor = signIn("noor", "Asha");
        until(noor, "/api/t/noor/cases/c-1", n -> n.path("stage").asText().equals("ready"));
    }
}
