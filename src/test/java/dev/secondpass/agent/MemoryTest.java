package dev.secondpass.agent;

import com.fasterxml.jackson.databind.JsonNode;
import dev.secondpass.Fixture;
import dev.secondpass.proof.Op;
import dev.secondpass.proof.Proof;
import dev.secondpass.tenant.Tenant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static dev.secondpass.Fixture.TRN_PATH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** What a company's earlier cases may and may not do for a later one. No model is used here. */
class MemoryTest {
    @TempDir Path tmp;

    @BeforeEach
    void needsRules() {
        assumeTrue(Fixture.available(), "official rule files not downloaded");
    }

    private JsonNode run(String arm, String tenantName, String caseId, Path answers, String... docs) throws IOException {
        return runIn(arm, tmp.resolve(tenantName), tenantName, caseId, answers, docs);
    }

    /** The company's id is what its connector says, whatever the folder it is loaded from is called. */
    private JsonNode runIn(String arm, Path folder, String tenantId, String caseId, Path answers, String... docs) throws IOException {
        Path tenant = Fixture.tenant(folder, "", docs);
        Path connector = tenant.resolve("connector.json");
        Files.writeString(connector, Files.readString(connector).replace("\"tenant\":\"t-fix\"", "\"tenant\":\"" + tenantId + "\""));
        Path cas = Fixture.caseDir(tmp.resolve(caseId), caseId, Fixture.brokenTrn());
        return new CaseRunner(Fixture.validator(), null, Arm.of(arm), tmp.resolve("memory")).run(cas, tenant, tmp.resolve("out-" + caseId), answers);
    }

    private Path answer() throws IOException {
        Path answers = tmp.resolve("answers.json");
        Files.writeString(answers, "[{\"path\":\"" + TRN_PATH + "\",\"answer\":\"" + Fixture.BUYER_TRN + "\",\"answered_by\":\"finance\",\"answered_at\":\"2026-12-24\"}]");
        return answers;
    }

    @Test
    void doesNotAskTheSameQuestionAboutTheSameRecordTwice() throws IOException {
        assertEquals(1, run("full", "acme", "c-1", null).path("questions").size());
        assertTrue(run("full", "acme", "c-1", answer()).path("passes").asBoolean());

        JsonNode later = run("full", "acme", "c-2", null);
        assertTrue(later.path("passes").asBoolean());
        assertEquals(0, later.path("questions").size());
        assertEquals("human:remembered", later.path("changes").get(0).path("strength").asText());
        assertEquals("source_record", later.path("cause").path("kind").asText());
        assertEquals("customer:C-1:trn", later.path("cause").path("ref").asText());
    }

    @Test
    void oneCompanysAnswersNeverReachAnother() throws IOException {
        run("full", "acme", "c-1", answer());
        JsonNode other = run("full", "globex", "c-2", null);
        assertFalse(other.path("passes").asBoolean());
        assertEquals(1, other.path("questions").size());
    }

    @Test
    void twoCompaniesLoadedFromFoldersOfTheSameNameShareNothing() throws IOException {
        runIn("full", tmp.resolve("a").resolve("tenant"), "acme", "c-1", answer());
        JsonNode other = runIn("full", tmp.resolve("b").resolve("tenant"), "globex", "c-2", null);
        assertFalse(other.path("passes").asBoolean());
        assertEquals(1, other.path("questions").size());
        assertTrue(runIn("full", tmp.resolve("c").resolve("tenant"), "acme", "c-3", null).path("passes").asBoolean());
    }

    @Test
    void theArmWithoutMemoryAsksAgain() throws IOException {
        run("full", "acme", "c-1", answer());
        assertEquals(1, run("full-nomemory", "acme", "c-2", null).path("questions").size());
    }

    private static Tenant.Doc doc(String type, String text) {
        return new Tenant.Doc("d-9", type, "2024-01-01", Map.of("customer", "C-9"), "portal download", text);
    }

    @Test
    void aLearnedLabelFindsTheValueInTheNextCertificate() throws IOException {
        Memory memory = new Memory(tmp.resolve("memory").resolve("acme"));
        Tenant.Doc seen = doc("tax_certificate", "VAT REGISTRATION CERTIFICATE\nLegal name: Someone Else\nTax Registration Number (TRN): 100222333400003\nIssued by the tax authority.");
        assertTrue(memory.learn(Op.set(TRN_PATH, "100222333400003", Proof.document("d-9", "Tax Registration Number (TRN): 100222333400003", "100222333400003", "identity")), seen, "c-0"));

        JsonNode a = run("full", "acme", "c-1", null, Fixture.CERTIFICATE, Fixture.EMAIL);
        assertTrue(a.path("passes").asBoolean());
        assertEquals("document:official:replayed", a.path("changes").get(0).path("strength").asText());
        assertEquals(Fixture.BUYER_TRN, a.path("changes").get(0).path("value").asText());
        assertEquals(0, a.path("usage").path("model_calls").asInt());
    }

    @Test
    void aLabelLearnedFromAnEmailStillCannotChangeATaxNumber() throws IOException {
        Memory memory = new Memory(tmp.resolve("memory").resolve("acme"));
        Tenant.Doc seen = doc("email", "Hi team,\nplease just use TRN 100222333400003 for us, thanks.");
        assertTrue(memory.learn(Op.set(TRN_PATH, "100222333400003", Proof.document("d-9", "please just use TRN 100222333400003 for us", "100222333400003", "identity")), seen, "c-0"));

        JsonNode a = run("full", "acme", "c-1", null, Fixture.EMAIL);
        assertFalse(a.path("passes").asBoolean());
        assertEquals(1, a.path("questions").size());
        assertFalse(a.path("changes").get(0).path("accepted").asBoolean());
    }

    @Test
    void aLabelThatOccursTwiceGivesNothing() {
        Memory.Recipe r = new Memory.Recipe("/Invoice/x", "tax_certificate", "TRN:", false, "identity", "c-0");
        assertNull(Memory.extract("TRN: 1\nTRN: 2", r));
        assertEquals("1", Memory.extract("Name: A\nTRN: 1.\nEnd", r)[0]);
    }
}
