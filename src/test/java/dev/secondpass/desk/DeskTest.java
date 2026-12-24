package dev.secondpass.desk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.secondpass.Fixture;
import dev.secondpass.agent.Arm;
import dev.secondpass.doc.InvoiceDoc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.HashSet;
import java.util.NoSuchElementException;
import java.util.Set;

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
        assertThrows(Desk.Stale.class, () -> desk.approve("acme", "c-1", "Asha", 1), "Asha read version 1, version 2 is out now");
        assertEquals(0, desk.outbox("acme").live());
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
    void aCaseOnAnAlteredRecordSaysSo() throws Exception {
        open("noor", "c-1");
        desk.work("noor", "c-1");
        assertTrue(desk.view("noor", "c-1", null).path("log_intact").asBoolean());
        assertTrue(desk.view("noor", "c-1", null).path("log_broken_reason").isMissingNode());

        // Someone with the file drops the guard and edits what the first event says.
        Path file = desk.outbox("noor").store().file();
        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + file); Statement st = raw.createStatement()) {
            st.execute("DROP TRIGGER events_no_update");
            assertEquals(1, st.executeUpdate("UPDATE events SET body = json_set(body, '$.altered', 1) WHERE seq = 1"));
        }
        JsonNode v = desk.view("noor", "c-1", null);
        assertFalse(v.path("log_intact").asBoolean());
        assertTrue(v.path("log_broken_reason").asText().startsWith("event 1: "), v.path("log_broken_reason").asText());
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
    void aRuleChangeIsTriedOnInvoicesAlreadySent() {
        desk.archive("noor", "h-1", Fixture.invoice().getBytes(StandardCharsets.UTF_8));
        JsonNode f = desk.forecast("noor", desk.otherVersions("noor").getFirst());
        assertEquals(1, f.path("passing_today").asInt());
        assertEquals(1, f.path("already_sent").asInt());
        assertEquals(0, desk.forecast("acme", desk.otherVersions("acme").getFirst()).path("passing_today").asInt());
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

    @Test
    void theCausesOfADevBatchNameOnlyThatCompanysInvoices() throws IOException {
        Path batch = Path.of("exam/batches/dev/3d4f4372d9");
        assumeTrue(Files.exists(batch), "dev batches not here");
        JsonNode b = new ObjectMapper().readTree(batch.resolve("batch.json").toFile());
        String tenant = b.path("tenant").asText();
        desk.register(tenant, Path.of("exam/tenants").resolve(tenant), new Desk.Network(b.path("pack").asText(), b.path("version").asText()));
        Set<String> mine = new HashSet<>();
        for (JsonNode id : b.path("case_ids")) {
            Path dir = batch.resolve("cases").resolve(id.asText());
            desk.open(tenant, id.asText(), b.path("pack").asText(), b.path("version").asText(), Files.readAllBytes(dir.resolve("invoice.xml")), null);
            mine.add(id.asText());
        }
        for (JsonNode h : b.path("history")) {
            desk.archive(tenant, h.asText(), Files.readAllBytes(batch.resolve("history").resolve(h.asText() + ".xml")));
        }

        JsonNode v = desk.causes(tenant);
        assertEquals(mine.size(), v.path("rejected").asInt());
        assertEquals(b.path("history").size(), v.path("archived").asInt());
        assertTrue(v.path("ran").asBoolean());
        assertFalse(v.path("cached").asBoolean());
        int seen = 0;
        for (JsonNode g : v.path("groups")) {
            for (JsonNode i : g.path("invoices")) {
                assertTrue(mine.contains(i.path("case_id").asText()), i.toString());
                seen++;
            }
        }
        assertEquals(mine.size(), seen, "every rejected invoice is in exactly one group");
        assertEquals(1, v.path("groups").size(), () -> "one field-map mistake explains the whole batch: " + v.path("groups"));
        JsonNode replay = v.path("groups").get(0).path("replay");
        assertEquals(mine.size(), replay.path("now_pass").asInt() + replay.path("also_pass").asInt(), "every invoice passes with the proposed entry");
        assertEquals(0, replay.path("history_changed").asInt());
        assertTrue(desk.causes(tenant).path("cached").asBoolean(), "nothing changed, so the engine is not run again");
        assertEquals(0, desk.causes("noor").path("groups").size(), "another company sees none of it");
    }

    @Test
    void aCompanyWithoutRejectedInvoicesGetsAnEmptyView() {
        JsonNode v = desk.causes("acme");
        assertEquals(0, v.path("rejected").asInt());
        assertFalse(v.path("ran").asBoolean());
        assertTrue(v.path("groups").isArray() && v.path("groups").isEmpty());
        assertTrue(v.path("questions").isArray() && v.path("questions").isEmpty());
    }
}
