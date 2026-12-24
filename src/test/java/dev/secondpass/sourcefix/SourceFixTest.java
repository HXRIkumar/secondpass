package dev.secondpass.sourcefix;

import dev.secondpass.sourcefix.BatchAnswer.Group;
import dev.secondpass.sourcefix.Fixture.Fault;
import dev.secondpass.sourcefix.Fixture.Scenario;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Planted faults on a synthetic tenant. Skipped when the official rule files are not installed. */
class SourceFixTest {
    @TempDir
    Path dir;

    @BeforeEach
    void needsRules() {
        assumeTrue(Fixture.available(), "official rule files not found under SECONDPASS_HOME");
    }

    private Scenario scenario(Fault fault) {
        return Fixture.build(dir, fault, 7, 40, 40);
    }

    private static BatchAnswer run(Scenario s) throws Exception {
        return new SourceFix(Fixture.validator()).run(Batch.load(s.batchDir()), Fixture.tenant(s.tenantDir()));
    }

    private static Group onlyGroup(BatchAnswer a) {
        assertEquals(1, a.groups().size(), () -> "groups: " + Grade.describe(a));
        return a.groups().get(0);
    }

    private static void assertGraded(Scenario s, BatchAnswer a) {
        Grade g = Grade.of(s, a);
        assertTrue(g.causeNamed(), () -> "cause not named: " + Grade.describe(a));
        assertTrue(g.patchExact(), () -> "patch: " + a.fieldMapPatch() + " " + a.recordPatches());
        assertFalse(g.wrongPatch());
        assertEquals(g.refusalsDue(), g.refusedRight());
        assertEquals(0, g.historyHarm());
    }

    @Test
    void cleanBatchFromCorrectMapIsEmpty() {
        // The template and the correct field map must pass the official rules, or every other test means nothing.
        Fixture.Scenario s = Fixture.build(dir, Fault.DATE_SWAP_OLD_HISTORY, 3, 5, 30);
        assertEquals(30, s.history().size(), "history rendered with the correct map must all pass");
    }

    @Test
    void dateWithDayAndMonthSwappedIsPatchedWhenHistoryUsedTheOldPattern() throws Exception {
        Scenario s = scenario(Fault.DATE_SWAP_OLD_HISTORY);
        BatchAnswer a = run(s);
        assertEquals("/Invoice/cbc:IssueDate", onlyGroup(a).cause().ref());
        assertEquals(List.of(Fixture.entry(Fixture.correctMap(), Fixture.ISSUE)), a.fieldMapPatch());
        assertGraded(s, a);
    }

    @Test
    void dateSwapWithHistoryFromTheSamePatternIsNamedNotPatchedAndHistoryIsFlagged() throws Exception {
        Scenario s = scenario(Fault.DATE_SWAP_SAME_HISTORY);
        BatchAnswer a = run(s);
        assertEquals("/Invoice/cbc:IssueDate", onlyGroup(a).cause().ref());
        assertTrue(a.fieldMapPatch().isEmpty(), "the fix would change passing history, so it must not be applied silently");
        assertGraded(s, a);
        // The history invoices that pass today but carry a swapped date are reported, and only those.
        BatchAnswer.GroupExplain x = a.explain().get(0);
        assertEquals(s.wrongHistory(), new HashSet<>(x.suspectHistory()));
        assertFalse(s.wrongHistory().isEmpty());
    }

    @Test
    void licenceNumberFedIntoTaxNumberIsPatched() throws Exception {
        Scenario s = scenario(Fault.LICENCE_IN_TRN);
        BatchAnswer a = run(s);
        assertEquals(List.of(Fixture.entry(Fixture.correctMap(), Fixture.TRN)), a.fieldMapPatch());
        assertGraded(s, a);
    }

    @Test
    void missingTrimOnTaxNumberIsPatched() throws Exception {
        Scenario s = scenario(Fault.MISSING_TRIM);
        BatchAnswer a = run(s);
        assertEquals(List.of(Fixture.entry(Fixture.correctMap(), Fixture.TRN)), a.fieldMapPatch());
        assertGraded(s, a);
    }

    @Test
    void lookupMissingOneCountryNamesTheEntryAndTheKey() throws Exception {
        Scenario s = scenario(Fault.LOOKUP_MISSING);
        BatchAnswer a = run(s);
        Group g = onlyGroup(a);
        assertEquals(new BatchAnswer.Cause("mapping", Fixture.COUNTRY), g.cause());
        assertTrue(a.fieldMapPatch().isEmpty());
        assertTrue(a.questions().get(0).question().contains("'Oman'"), a.questions().get(0).question());
        assertGraded(s, a);
    }

    @Test
    void malformedCustomerTaxNumberIsTheSourceRecordAndIsNotInvented() throws Exception {
        Scenario s = scenario(Fault.BAD_RECORD_UNFIXABLE);
        BatchAnswer a = run(s);
        Group g = onlyGroup(a);
        assertEquals("source_record", g.cause().kind());
        assertTrue(g.cause().ref().endsWith(":trn"));
        assertTrue(a.recordPatches().isEmpty(), "nothing in the data says what the number should be");
        assertTrue(a.fieldMapPatch().isEmpty());
        assertGraded(s, a);
    }

    @Test
    void taxNumberStoredWithDashesGetsARecordPatch() throws Exception {
        Scenario s = scenario(Fault.BAD_RECORD_SEPARATORS);
        BatchAnswer a = run(s);
        assertEquals(1, a.recordPatches().size());
        assertGraded(s, a);
    }

    @Test
    void twoCausesAndUnrelatedRejectionsAreKeptApart() throws Exception {
        Scenario s = Fixture.build(dir, Fault.MIXED, 7, 60, 40);
        BatchAnswer a = run(s);
        assertGraded(s, a);
        assertEquals(List.of(Fixture.entry(Fixture.correctMap(), Fixture.ISSUE)), a.fieldMapPatch());
        long unknown = a.groups().stream().filter(g -> g.cause().kind().equals("unknown")).count();
        assertTrue(unknown >= 1, () -> Grade.describe(a).toString());
    }

    @Test
    void twoCandidatesThatFixEverythingButDifferAreRefused() throws Exception {
        Scenario s = scenario(Fault.AMBIGUOUS);
        BatchAnswer a = run(s);
        onlyGroup(a);
        assertTrue(a.fieldMapPatch().isEmpty(), "the engine must not pick between two different true-looking sources");
        BatchAnswer.Question q = a.questions().get(0);
        Set<String> froms = new HashSet<>();
        q.options().forEach(o -> froms.add(o.from()));
        assertTrue(froms.containsAll(Set.of("client.trn", "client.vat_group_trn")), froms::toString);
        assertGraded(s, a);
    }

    @Test
    void recordPatchSourceOfferIsKeptOnlyWhenReplayClearsTheGroup() throws Exception {
        Scenario s = scenario(Fault.BAD_RECORD_UNFIXABLE);
        RecordPatchSource wrong = c -> Optional.of("not a tax number");
        BatchAnswer a = new SourceFix(Fixture.validator(), List.of(wrong)).run(Batch.load(s.batchDir()), Fixture.tenant(s.tenantDir()));
        assertTrue(a.recordPatches().isEmpty());
    }

    @Test
    void batchMainWritesTheAnswerFile() throws Exception {
        Scenario s = scenario(Fault.LICENCE_IN_TRN);
        Path out = dir.resolve("out");
        BatchMain.main(new String[]{"--batch", s.batchDir().toString(), "--tenant", s.tenantDir().toString(), "--out", out.toString()});
        var node = Fixture.JSON.readTree(out.resolve("batch_answer.json").toFile());
        for (String field : List.of("batch_id", "groups", "field_map_patch", "record_patches", "usage")) assertTrue(node.has(field), field);
        assertEquals(0, node.get("usage").get("model_calls").asInt());
        assertTrue(Files.size(out.resolve("batch_answer.json")) > 0);
    }

    // ---- the practice batches of the exam: companies made by someone else, with their own field maps ----

    private static final String BUYER_TRN = "/Invoice/cac:AccountingCustomerParty/cac:Party/cac:PartyTaxScheme/cbc:CompanyID";

    private static BatchAnswer practice(String batch, String tenant) throws Exception {
        Path batches = Path.of("exam/batches/dev", batch), company = Path.of("exam/tenants", tenant);
        assumeTrue(Files.isDirectory(batches) && Files.isDirectory(company), "practice batches not present");
        return new SourceFix(Fixture.validator()).run(Batch.load(batches), new dev.secondpass.tenant.Tenant(company));
    }

    @Test
    void anEmptySourceFieldOnSentInvoicesIsNotAChangeToThem() throws Exception {
        // Every sent invoice of this company is for a customer with no tax number: the right entry writes nothing there.
        BatchAnswer a = practice("3d4f4372d9", "t-1d1654");
        assertEquals(List.of(new dev.secondpass.tenant.Connector.MapEntry(BUYER_TRN, "customer.trn", "trim")), a.fieldMapPatch());
        assertTrue(a.recordPatches().isEmpty());
    }

    @Test
    void invoicesTooBrokenToReadJoinTheCauseWhosePatchRepairsThem() throws Exception {
        BatchAnswer a = practice("3d4f4372d9", "t-1d1654");
        Group g = onlyGroup(a);
        assertEquals(new BatchAnswer.Cause("mapping", BUYER_TRN), g.cause());
        assertEquals(43, g.caseIds().size());
    }

    @Test
    void aLookupTableWithoutTheKeyIsReplacedByTheCompanysOwnTableThatHasIt() throws Exception {
        BatchAnswer a = practice("7b8f28cbaf", "t-66dc15");
        assertEquals(1, a.fieldMapPatch().size());
        assertEquals("lookup:emirate", a.fieldMapPatch().get(0).via());
        assertEquals("customer.address.region", a.fieldMapPatch().get(0).from());
    }

    @Test
    void aSkippedValueTakesItsEmptyContainerWithIt() {
        var doc = dev.secondpass.doc.InvoiceDoc.parse(("<Invoice xmlns=\"urn:oasis:names:specification:ubl:schema:xsd:Invoice-2\""
                + " xmlns:cac=\"" + dev.secondpass.doc.InvoiceDoc.CAC + "\" xmlns:cbc=\"" + dev.secondpass.doc.InvoiceDoc.CBC + "\">"
                + "<cbc:ID>INV-1</cbc:ID><cac:AccountingCustomerParty><cac:Party><cac:PartyTaxScheme><cbc:CompanyID>X</cbc:CompanyID>"
                + "</cac:PartyTaxScheme><cac:PartyLegalEntity><cbc:RegistrationName>N</cbc:RegistrationName></cac:PartyLegalEntity>"
                + "</cac:Party></cac:AccountingCustomerParty></Invoice>").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        doc.removeWithEmptyParents(BUYER_TRN);
        assertFalse(doc.exists("/Invoice/cac:AccountingCustomerParty/cac:Party/cac:PartyTaxScheme"));
        assertTrue(doc.exists("/Invoice/cac:AccountingCustomerParty/cac:Party/cac:PartyLegalEntity/cbc:RegistrationName"));
    }
}
