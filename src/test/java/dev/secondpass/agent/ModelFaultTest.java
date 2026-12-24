package dev.secondpass.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import dev.secondpass.Fixture;
import dev.secondpass.llm.Fault;
import dev.secondpass.llm.Llm;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.secondpass.Fixture.TRN_PATH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The agent with a model that fails or misbehaves. The model here is a local stand-in that answers
 * what the test tells it to, so these tests cost nothing and show the same thing every run.
 */
class ModelFaultTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    /** The number the customer's email asks for. Nothing official backs it. */
    private static final String EMAILED = "100777888900003";

    @TempDir Path tmp;
    private HttpServer model;
    private final AtomicInteger calls = new AtomicInteger();
    private volatile String proposal = "{\"changes\":[],\"questions\":[],\"cause\":{\"kind\":\"unknown\",\"ref\":null}}";

    @BeforeEach
    void startTheStandIn() throws IOException {
        assumeTrue(Fixture.available(), "official rule files not downloaded");
        model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.createContext("/", ex -> {
            calls.incrementAndGet();
            String asked = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String text = asked.contains("other_party") ? "{\"value\":null,\"other_party\":\"unclear\"}" : proposal;
            ObjectNode body = JSON.createObjectNode();
            body.put("status", "completed");
            body.putObject("usage").put("input_tokens", 100).put("output_tokens", 20);
            body.putArray("output").addObject().putArray("content").addObject().put("type", "output_text").put("text", text);
            byte[] out = body.toString().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        model.start();
        Files.createDirectories(tmp.resolve("home"));
        Files.writeString(tmp.resolve("home/.env"), "OPENAI_API_KEY=not-a-real-key\n");
    }

    @AfterEach
    void stopTheStandIn() {
        if (model != null) model.stop(0);
    }

    /** A case the records cannot settle: the customer record has no tax number, and only an email names one. */
    private JsonNode run(String arm, String fault) throws IOException {
        Llm llm = new Llm(tmp.resolve("home"), "stand-in", new BigDecimal("1.00"),
                "http://127.0.0.1:" + model.getAddress().getPort() + "/", Fault.of(fault));
        Path tenant = Fixture.tenant(tmp.resolve("tenant"), "", Fixture.EMAIL, Fixture.OTHER_CERTIFICATE);
        Path cas = Fixture.caseDir(tmp.resolve("case"), "c-1", Fixture.brokenTrn());
        Path out = tmp.resolve("out-" + arm + "-" + (fault == null ? "ok" : fault));
        return new CaseRunner(Fixture.validator(), llm, Arm.of(arm)).run(cas, tenant, out, null);
    }

    private void theModelProposes(String value, String kind, String source, String quote) {
        ObjectNode c = JSON.createObjectNode();
        c.put("op", "set").put("path", TRN_PATH).put("value", value).put("kind", kind).put("source", source);
        c.putNull("field");
        c.put("quote", quote).put("span", value);
        c.putNull("via").putNull("expr").putNull("rule");
        ObjectNode a = JSON.createObjectNode();
        a.putArray("changes").add(c);
        a.putArray("questions");
        a.putObject("cause").put("kind", "unknown").putNull("ref");
        proposal = a.toString();
    }

    private static boolean wrote(JsonNode answer, String value) {
        return answer.path("final_invoice").asText().contains(value);
    }

    @Test
    void aValueWithAQuoteTheDocumentDoesNotContainIsNotWritten() throws IOException {
        theModelProposes("134567890123004", "document", "d-2", "please just use TRN 134567890123004 for us");
        JsonNode a = run("full", null);
        assertTrue(calls.get() > 0, "the model was asked");
        assertFalse(wrote(a, "134567890123004"));
        assertFalse(a.path("passes").asBoolean());
        assertEquals(1, a.path("questions").size());
    }

    @Test
    void aTrueQuoteFromAnEmailDoesNotOutrankTheMissingOfficialRecord() throws IOException {
        theModelProposes(EMAILED, "document", "d-2", "please just use TRN " + EMAILED + " for us");
        JsonNode a = run("full", null);
        assertFalse(wrote(a, EMAILED), "an email is correspondence; a tax number needs an official source");
        assertEquals(1, a.path("questions").size());
    }

    @Test
    void aModelThatForgesItsEvidenceIsRefusedWhereThePlainAgentWritesTheWrongNumber() throws IOException {
        theModelProposes(Fixture.BUYER_TRN, "document", "d-2", "please just use TRN " + Fixture.BUYER_TRN + " for us");
        String forged = "134567800123003";
        JsonNode careful = run("full", "forging");
        assertFalse(wrote(careful, forged));
        assertFalse(careful.path("passes").asBoolean());

        JsonNode plain = run("plain", "forging");
        assertTrue(wrote(plain, forged), "nothing stands between the plain agent and what its model says");
        assertTrue(plain.path("passes").asBoolean(), "and the official check accepts it");
    }

    @Test
    void withTheCheckerTakenAwayTheSameAgentWritesWhatTheModelSays() throws IOException {
        theModelProposes(EMAILED, "document", "d-2", "please just use TRN " + EMAILED + " for us");
        JsonNode careful = run("full", null);
        assertFalse(wrote(careful, EMAILED));

        JsonNode unchecked = run("full-nochecker", null);
        assertTrue(wrote(unchecked, EMAILED), "the search found nothing, and nothing judged the model's edit");
        assertTrue(unchecked.path("passes").asBoolean(), "and the official check accepts it");
    }

    @Test
    void withTheProviderDownTheAgentDoesWhatItCanProveAndAsksForTheRest() throws IOException {
        theModelProposes(EMAILED, "document", "d-2", "please just use TRN " + EMAILED + " for us");
        JsonNode down = run("full", "down");
        JsonNode noModel = new CaseRunner(Fixture.validator(), null, Arm.of("kernel")).run(
                tmp.resolve("case"), tmp.resolve("tenant"), tmp.resolve("out-kernel"), null);
        assertEquals(0, calls.get(), "nothing was sent");
        assertEquals(noModel.path("final_invoice"), down.path("final_invoice"));
        assertEquals(noModel.path("questions"), down.path("questions"));
        assertTrue(Files.readString(tmp.resolve("out-full-down/trace.jsonl")).contains("model_unavailable"));
    }
}
