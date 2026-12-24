package dev.secondpass.desk;

import com.fasterxml.jackson.databind.JsonNode;
import dev.secondpass.Fixture;
import dev.secondpass.agent.Arm;
import dev.secondpass.doc.InvoiceDoc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.NoSuchElementException;

import static dev.secondpass.Fixture.TRN_PATH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The desk without a model: what a person may and may not do with a case, and what the log can prove afterwards. */
class DeskTest {
    @TempDir Path tmp;
    private Desk desk;

    @BeforeEach
    void start() throws IOException {
        assumeTrue(Fixture.available(), "official rule files not downloaded");
        desk = new Desk(tmp.resolve("data"), Fixture.validator(), null, Arm.of("kernel"));
        // "acme" has no tax number on file for the buyer, so the agent has to ask; "noor" has it.
        desk.register("acme", Fixture.tenant(tmp.resolve("src-acme"), "", Fixture.EMAIL), new Desk.Network(Fixture.PACK, Fixture.VERSION));
        desk.register("noor", Fixture.tenant(tmp.resolve("src-noor"), Fixture.BUYER_TRN), new Desk.Network(Fixture.PACK, Fixture.VERSION));
    }

    @AfterEach
    void stop() {
        if (desk != null) desk.close();
    }

    private void open(String tenant, String caseId) {
        desk.open(tenant, caseId, Fixture.PACK, Fixture.VERSION, Fixture.brokenTrn().getBytes(StandardCharsets.UTF_8), "2026-12-24");
    }

    @Test
    void aCaseTheRecordsCanProveIsReadyWithoutAnyQuestion() {
        open("noor", "c-1");
        assertEquals("waiting", desk.view("noor", "c-1", null).path("stage").asText());
        assertTrue(desk.work("noor", "c-1"));
        JsonNode v = desk.view("noor", "c-1", null);
        assertEquals("ready", v.path("stage").asText());
        assertTrue(v.path("can_approve").asBoolean());
        JsonNode change = v.path("versions").get(0).path("changes").get(0);
        assertEquals("1345", change.path("before").asText());
        assertEquals(Fixture.BUYER_TRN, change.path("value").asText());
        assertFalse(desk.work("noor", "c-1"), "nothing new to do");
    }

    @Test
    void nothingGoesOutWhileAQuestionIsOpen() {
        open("acme", "c-1");
        desk.work("acme", "c-1");
        JsonNode v = desk.view("acme", "c-1", null);
        assertEquals("needs_answer", v.path("stage").asText());
        assertFalse(v.path("can_approve").asBoolean());
        assertEquals(TRN_PATH, v.path("questions").get(0).path("path").asText());

        Desk.Decision d = desk.approve("acme", "c-1", "Asha");
        assertFalse(d.ok());
        assertTrue(d.reason().contains("question"), d.reason());
        assertEquals(0, desk.outbox("acme").live());
    }

    @Test
    void anAnswerBecomesANewVersionThatAPersonCanApproveOnce() {
        open("acme", "c-1");
        desk.work("acme", "c-1");
        long before = desk.view("acme", "c-1", null).path("as_of_seq").asLong();

        desk.answer("acme", "c-1", TRN_PATH, Fixture.BUYER_TRN, "Asha");
        assertEquals("waiting", desk.view("acme", "c-1", null).path("stage").asText());
        assertFalse(desk.approve("acme", "c-1", "Asha").ok(), "the answer is not in a version yet");
        assertEquals(java.util.List.of("c-1"), desk.waiting("acme"));
        desk.work("acme", "c-1");

        JsonNode v = desk.view("acme", "c-1", null);
        assertEquals("ready", v.path("stage").asText());
        assertEquals(2, v.path("versions").size());
        assertEquals("human", v.path("versions").get(1).path("changes").get(0).path("strength").asText());
        assertEquals("Asha", v.path("questions").get(0).path("answered_by").asText());
        assertEquals(Fixture.BUYER_TRN, InvoiceDoc.parse(v.path("current_xml").asText().getBytes(StandardCharsets.UTF_8)).get(TRN_PATH));

        assertFalse(desk.approve("acme", "c-1", " ").ok(), "an approval needs a name");
        assertTrue(desk.approve("acme", "c-1", "Asha").ok());
        assertTrue(desk.approve("acme", "c-1", "Asha").ok());
        assertEquals(1, desk.outbox("acme").live(), "approving twice queues one invoice");
        assertEquals("approved", desk.view("acme", "c-1", null).path("stage").asText());

        JsonNode then = desk.view("acme", "c-1", before);
        assertEquals("needs_answer", then.path("stage").asText(), "the case as it stood before the answer");
        assertEquals(1, then.path("versions").size());
        assertTrue(then.path("approval").isMissingNode());
    }

    @Test
    void onlyAnOpenQuestionCanBeAnswered() {
        open("noor", "c-1");
        desk.work("noor", "c-1");
        assertThrows(IllegalArgumentException.class, () -> desk.answer("noor", "c-1", TRN_PATH, "100222333400003", "Asha"));
    }

    @Test
    void openingTheSameInvoiceTwiceChangesNothing() {
        open("noor", "c-1");
        long seq = desk.view("noor", "c-1", null).path("as_of_seq").asLong();
        open("noor", "c-1");
        assertEquals(seq, desk.view("noor", "c-1", null).path("as_of_seq").asLong());
        assertThrows(IllegalArgumentException.class, () -> desk.open("noor", "c-1", Fixture.PACK, Fixture.VERSION,
                Fixture.invoice().getBytes(StandardCharsets.UTF_8), null));
    }

    @Test
    void theSameRulesGiveTheSameVerdictLater() {
        open("noor", "c-1");
        desk.work("noor", "c-1");
        JsonNode r = desk.recheck("noor", "c-1");
        assertTrue(r.path("rule_files_unchanged").asBoolean());
        assertTrue(r.path("reproduced").asBoolean(), r.toString());
        assertEquals(2, r.path("documents").size());
        assertFalse(r.path("documents").get(0).path("now").path("passes").asBoolean());
        assertTrue(r.path("documents").get(1).path("now").path("passes").asBoolean());
        assertTrue(desk.audit("noor").path("ok").asBoolean());
    }

    @Test
    void oneCompanyCannotSeeAnothersCase() {
        open("acme", "c-1");
        desk.work("acme", "c-1");
        assertThrows(NoSuchElementException.class, () -> desk.view("noor", "c-1", null));
        assertThrows(NoSuchElementException.class, () -> desk.approve("noor", "c-1", "Asha"));
        assertThrows(NoSuchElementException.class, () -> desk.view("nobody", "c-1", null));
        assertEquals(0, desk.list("noor").size());
        assertEquals(1, desk.list("acme").size());
    }

    @Test
    void aRuleChangeIsTriedOnWhatPassesToday() {
        open("noor", "c-1");
        desk.work("noor", "c-1");
        String other = desk.otherVersions("noor").getFirst();
        JsonNode f = desk.forecast("noor", other);
        assertEquals(1, f.path("passing_today").asInt());
        assertEquals(f.path("invoices").size(), f.path("would_be_rejected").asInt());
    }

    @Test
    void aSentInvoiceIsKeptOnceAndOnlyInItsOwnCompany() {
        byte[] xml = Fixture.invoice().getBytes(StandardCharsets.UTF_8);
        assertTrue(desk.archive("noor", "h-1", xml));
        assertFalse(desk.archive("noor", "h-1", xml), "the same invoice twice adds nothing");
        assertThrows(IllegalArgumentException.class, () -> desk.archive("noor", "h-1", Fixture.brokenTrn().getBytes(StandardCharsets.UTF_8)));
        assertEquals(1, desk.archived("noor"));
        assertEquals(0, desk.archived("acme"));
    }
}
