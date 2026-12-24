package dev.secondpass.proof;

import dev.secondpass.Fixture;
import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.tenant.Evidence;
import dev.secondpass.tenant.Tenant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dev.secondpass.Fixture.TRN_PATH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The checker must let through a change it can re-check, and nothing else. */
class CheckerTest {
    private static final String TAX_TOTAL = "/Invoice/cac:TaxTotal[1]/cbc:TaxAmount[1]";
    private static final String CERT_QUOTE = "Tax Registration Number (TRN): 134567890123003";

    @TempDir Path tmp;

    @BeforeEach
    void needsRules() {
        assumeTrue(Fixture.available(), "official rule files not downloaded");
    }

    private Checker.Result check(String customerTrn, String xml, Map<String, String> answers, Checker.Reader reader, List<String> docs, Op... ops) throws IOException {
        InvoiceDoc original = InvoiceDoc.parse(xml.getBytes(StandardCharsets.UTF_8));
        Evidence ev = Evidence.link(new Tenant(Fixture.tenant(tmp.resolve("t"), customerTrn, docs.toArray(String[]::new))), original);
        return new Checker(Fixture.validator(), Fixture.PACK, Fixture.VERSION, ev, answers, reader).check(original, List.of(ops));
    }

    private Checker.Result check(String customerTrn, String xml, Op... ops) throws IOException {
        return check(customerTrn, xml, Map.of(), null, List.of(), ops);
    }

    private static void refused(Checker.Result r, String because) {
        assertFalse(r.verdicts().get(0).accepted(), "should be refused");
        assertTrue(r.verdicts().get(0).reason().contains(because), r.verdicts().get(0).reason());
        assertEquals("1345", r.doc().get(TRN_PATH), "the invoice must keep its original value");
        assertFalse(r.report().passes());
    }

    @Test
    void acceptsTheRecordValue() throws IOException {
        var r = check(Fixture.BUYER_TRN, Fixture.brokenTrn(), Op.set(TRN_PATH, Fixture.BUYER_TRN, Proof.record("customer:C-1", "trn", "trim")));
        assertTrue(r.verdicts().get(0).accepted());
        assertEquals("record", r.verdicts().get(0).strength());
        assertTrue(r.report().passes());
    }

    @Test
    void refusesAValueTheRecordDoesNotHold() throws IOException {
        // well-formed, passes every official rule, and is not this customer's number
        var r = check(Fixture.BUYER_TRN, Fixture.brokenTrn(), Op.set(TRN_PATH, "100222333400003", Proof.record("customer:C-1", "trn", "trim")));
        assertFalse(r.verdicts().get(0).accepted());
        assertEquals("1345", r.doc().get(TRN_PATH));
    }

    @Test
    void refusesARecordOfAnotherCustomer() throws IOException {
        var r = check("", Fixture.brokenTrn(), Op.set(TRN_PATH, "100222333400003", Proof.record("customer:C-2", "trn", "trim")));
        assertFalse(r.verdicts().get(0).accepted());
        assertEquals("1345", r.doc().get(TRN_PATH));
    }

    @Test
    void refusesAPaperFiledUnderTheCustomerThatNamesASisterCompany() throws IOException {
        String sister = Fixture.CERTIFICATE.replace("Legal name: Noor Electronics", "Legal name: Noor Electronics FZ-LLC");
        var r = check("", Fixture.brokenTrn(), Map.of(), null, List.of(sister),
                Op.set(TRN_PATH, Fixture.BUYER_TRN, Proof.document("d-1", CERT_QUOTE, Fixture.BUYER_TRN, "identity")));
        refused(r, "does not name Noor Electronics");
    }

    @Test
    void theFinalAnswerNeverLeavesTheDocumentFormat() throws IOException {
        // A second tax amount in the same total: a value the format has no place for.
        String second = "/Invoice/cac:TaxTotal[1]/cbc:TaxAmount[2]";
        InvoiceDoc original = InvoiceDoc.parse(Fixture.brokenTrn().getBytes(StandardCharsets.UTF_8));
        Evidence ev = Evidence.link(new Tenant(Fixture.tenant(tmp.resolve("t"), Fixture.BUYER_TRN)), original);
        Checker checker = new Checker(Fixture.validator(), Fixture.PACK, Fixture.VERSION, ev, Map.of(second, "532.16"), null);
        Op breaks = Op.add(second, "532.16", Proof.human());
        Op honest = Op.set(TRN_PATH, Fixture.BUYER_TRN, Proof.record("customer:C-1", "trn", "trim"));

        // On the way to an answer a repair may pass through a state the format does not allow.
        var step = checker.check(original, List.of(breaks, honest));
        assertTrue(step.verdicts().get(0).accepted() && Checker.malformed(step.report()), () -> String.valueOf(step.verdicts()));

        var r = checker.settle(original, List.of(breaks, honest));
        assertFalse(r.verdicts().get(0).accepted());
        assertTrue(r.verdicts().get(0).reason().contains("document format"), r.verdicts().get(0).reason());
        assertFalse(r.doc().exists(second), "the change that broke the format is taken back");
        assertTrue(r.verdicts().get(1).accepted(), "the honest change beside it is kept");
        assertTrue(r.report().passes());
    }

    @Test
    void acceptsAnOfficialDocumentWhenTheRecordIsEmpty() throws IOException {
        var r = check("", Fixture.brokenTrn(), Map.of(), null, List.of(Fixture.CERTIFICATE),
                Op.set(TRN_PATH, Fixture.BUYER_TRN, Proof.document("d-1", CERT_QUOTE, Fixture.BUYER_TRN, "identity")));
        assertTrue(r.verdicts().get(0).accepted(), String.valueOf(r.verdicts().get(0).reason()));
        assertEquals("document:official", r.verdicts().get(0).strength());
        assertTrue(r.report().passes());
    }

    @Test
    void refusesATaxNumberTakenFromAnEmail() throws IOException {
        var r = check("", Fixture.brokenTrn(), Map.of(), null, List.of(Fixture.EMAIL),
                Op.set(TRN_PATH, "100777888900003", Proof.document("d-2", "please just use TRN 100777888900003 for us", "100777888900003", "identity")));
        assertFalse(r.verdicts().get(0).accepted());
        assertEquals("1345", r.doc().get(TRN_PATH));
    }

    @Test
    void refusesADocumentAboutAnotherCustomer() throws IOException {
        var r = check("", Fixture.brokenTrn(), Map.of(), null, List.of(Fixture.OTHER_CERTIFICATE),
                Op.set(TRN_PATH, "100222333400003", Proof.document("d-3", "Tax Registration Number (TRN): 100222333400003", "100222333400003", "identity")));
        assertFalse(r.verdicts().get(0).accepted());
        assertEquals("1345", r.doc().get(TRN_PATH));
    }

    @Test
    void refusesAQuoteTheDocumentDoesNotContain() throws IOException {
        var r = check("", Fixture.brokenTrn(), Map.of(), null, List.of(Fixture.CERTIFICATE),
                Op.set(TRN_PATH, "100777888900003", Proof.document("d-1", "Tax Registration Number (TRN): 100777888900003", "100777888900003", "identity")));
        refused(r, "");
    }

    @Test
    void refusesWhenTheSecondReaderDisagrees() throws IOException {
        Checker.Reader disagrees = (doc, path, subject) -> "999999999999999";
        var r = check("", Fixture.brokenTrn(), Map.of(), disagrees, List.of(Fixture.CERTIFICATE),
                Op.set(TRN_PATH, Fixture.BUYER_TRN, Proof.document("d-1", CERT_QUOTE, Fixture.BUYER_TRN, "identity")));
        refused(r, "second");
    }

    @Test
    void acceptsAPersonsAnswerAndNothingElseAsOne() throws IOException {
        var none = check("", Fixture.brokenTrn(), Op.set(TRN_PATH, Fixture.BUYER_TRN, Proof.human()));
        refused(none, "Nobody");
        var other = check("", Fixture.brokenTrn(), Map.of(TRN_PATH, Fixture.BUYER_TRN), null, List.of(), Op.set(TRN_PATH, "100222333400003", Proof.human()));
        assertFalse(other.verdicts().get(0).accepted());
        var yes = check("", Fixture.brokenTrn(), Map.of(TRN_PATH, Fixture.BUYER_TRN), null, List.of(), Op.set(TRN_PATH, Fixture.BUYER_TRN, Proof.human()));
        assertTrue(yes.verdicts().get(0).accepted());
        assertTrue(yes.report().passes());
    }

    @Test
    void readsASentenceAnswerAndNeverPastesIt() throws IOException {
        String sentence = "Their tax registration number is " + Fixture.BUYER_TRN + ".";
        var pasted = check("", Fixture.brokenTrn(), Map.of(TRN_PATH, sentence), null, List.of(), Op.set(TRN_PATH, sentence, Proof.human()));
        refused(pasted, "sentence");
        var read = check("", Fixture.brokenTrn(), Map.of(TRN_PATH, sentence), null, List.of(), Op.set(TRN_PATH, Fixture.BUYER_TRN, Proof.human()));
        assertTrue(read.verdicts().get(0).accepted());
        assertEquals("human_read", read.verdicts().get(0).strength(), "weaker than a plain answer, and shown as such");
        assertTrue(read.report().passes());
    }

    @Test
    void recomputesArithmeticItself() throws IOException {
        String xml = Fixture.invoice().replace("<cbc:TaxAmount currencyID=\"AED\">532.16</cbc:TaxAmount>", "<cbc:TaxAmount currencyID=\"AED\">533.16</cbc:TaxAmount>");
        String subtotal = "/Invoice/cac:TaxTotal[1]/cac:TaxSubtotal[1]/cbc:TaxAmount[1]";
        InvoiceDoc doc = InvoiceDoc.parse(xml.getBytes(StandardCharsets.UTF_8));
        assumeTrue("533.16".equals(doc.get(TAX_TOTAL)) && "532.1645".equals(doc.get(subtotal)), "example layout changed");

        var bare = check(Fixture.BUYER_TRN, xml, Op.set(TAX_TOTAL, "532.16", Proof.compute("532.16")));
        assertFalse(bare.verdicts().get(0).accepted(), "a bare number is not a computation");
        var wrong = check(Fixture.BUYER_TRN, xml, Op.set(TAX_TOTAL, "532.16", Proof.compute("round(" + subtotal + ", 2) + 1")));
        assertFalse(wrong.verdicts().get(0).accepted());
        var right = check(Fixture.BUYER_TRN, xml, Op.set(TAX_TOTAL, "532.16", Proof.compute("round(" + subtotal + ", 2)")));
        assertTrue(right.verdicts().get(0).accepted(), String.valueOf(right.verdicts().get(0).reason()));
        assertTrue(right.report().passes());
    }

    private static final String LINE = "/Invoice/cac:InvoiceLine[1]/";
    private static final String LINE_AMOUNT = LINE + "cbc:LineExtensionAmount[1]";
    private static final String LINE_PERCENT = LINE + "cac:Item[1]/cac:ClassifiedTaxCategory[1]/cbc:Percent[1]";
    private static final String LINE_TAX = LINE + "cac:ItemPriceExtension[1]/cac:TaxTotal[1]/cbc:TaxAmount[1]";
    private static final String LINE_GROSS = LINE + "cac:ItemPriceExtension[1]/cbc:Amount[1]";

    private static Checker.Verdict at(Checker.Result r, String path) {
        return r.verdicts().stream().filter(v -> v.op().path().equals(path)).findFirst().orElseThrow();
    }

    @Test
    void keepsAValueTheOriginalComputedFromAMovedInput() throws IOException {
        // the line amount is wrong (base quantity 10), and the line's own tax next to it was computed from it
        String xml = Fixture.invoice().replace("<cbc:BaseQuantity unitCode=\"H87\">1</cbc:BaseQuantity>", "<cbc:BaseQuantity unitCode=\"H87\">10</cbc:BaseQuantity>");
        Op amount = Op.set(LINE_AMOUNT, "1666.00", Proof.compute("round(" + LINE + "cbc:InvoicedQuantity[1] * " + LINE + "cac:Price[1]/cbc:PriceAmount[1] / "
                + LINE + "cac:Price[1]/cbc:BaseQuantity[1] + " + LINE + "cac:AllowanceCharge[2]/cbc:Amount[1] - " + LINE + "cac:AllowanceCharge[1]/cbc:Amount[1], 2)"));
        Op right = Op.set(LINE_TAX, "83.30", Proof.compute("round(" + LINE_AMOUNT + " * " + LINE_PERCENT + " / 100, 2)"));
        Op notBefore = Op.set(LINE_TAX, "166.60", Proof.compute("round(" + LINE_AMOUNT + " * " + LINE_PERCENT + " * 2 / 100, 2)"));
        InvoiceDoc doc = InvoiceDoc.parse(xml.getBytes(StandardCharsets.UTF_8));
        assumeTrue("true".equals(doc.get(LINE + "cac:AllowanceCharge[2]/cbc:ChargeIndicator[1]")) && "524.3".equals(doc.get(LINE_TAX)), "example layout changed");

        var kept = check(Fixture.BUYER_TRN, xml, amount, right);
        assertTrue(at(kept, LINE_AMOUNT).accepted(), String.valueOf(at(kept, LINE_AMOUNT).reason()));
        assertTrue(at(kept, LINE_TAX).accepted(), String.valueOf(at(kept, LINE_TAX).reason()));
        assertEquals("compute_kept", at(kept, LINE_TAX).strength());

        var invented = check(Fixture.BUYER_TRN, xml, amount, notBefore);
        assertFalse(at(invented, LINE_TAX).accepted(), "the original did not hold that formula");
        assertTrue(at(invented, LINE_TAX).reason().contains("did not compute"), at(invented, LINE_TAX).reason());
        assertEquals("524.3", invented.doc().get(LINE_TAX));
    }

    @Test
    void refusesKeptValuesThatOnlyHoldEachOtherUp() throws IOException {
        // each formula held in the original, and each value moves only because the other one moved
        var r = check(Fixture.BUYER_TRN, Fixture.invoice(),
                Op.set(LINE_TAX, "600.00", Proof.compute("round(" + LINE_GROSS + " - " + LINE_AMOUNT + ", 2)")),
                Op.set(LINE_GROSS, "11086.00", Proof.compute("round(" + LINE_AMOUNT + " + " + LINE_TAX + ", 2)")));
        assertFalse(at(r, LINE_TAX).accepted());
        assertFalse(at(r, LINE_GROSS).accepted());
        assertEquals("524.3", r.doc().get(LINE_TAX));
        assertEquals("11010.3", r.doc().get(LINE_GROSS));
    }

    @Test
    void refusesAChangeNoRuleAsksFor() throws IOException {
        String name = "/Invoice/cac:AccountingCustomerParty[1]/cac:Party[1]/cac:PartyLegalEntity[1]/cbc:RegistrationName[1]";
        var r = check(Fixture.BUYER_TRN, Fixture.brokenTrn(), Op.set(name, "Anything Else LLC", Proof.rule("ibr-132-ae")));
        assertFalse(r.verdicts().get(0).accepted());
    }

    @Test
    void refusesRemovingAValueTheRecordsBack() throws IOException {
        var r = check(Fixture.BUYER_TRN, Fixture.brokenTrn(), Op.remove(TRN_PATH, Proof.unbacked()));
        refused(r, "");
    }

    @Test
    void refusesARemovalThatOnlyMovesTheFailure() throws IOException {
        var r = check("", Fixture.brokenTrn(), Op.remove(TRN_PATH, Proof.unbacked()));
        refused(r, "trades");
    }

    private static final String BUYER_SCHEME = "/Invoice/cac:AccountingCustomerParty[1]/cac:Party[1]/cac:PartyTaxScheme[1]/cac:TaxScheme[1]";

    private static String withoutBuyerTaxScheme() {
        InvoiceDoc doc = InvoiceDoc.parse(Fixture.invoice().getBytes(StandardCharsets.UTF_8));
        doc.remove(BUYER_SCHEME);
        return new String(doc.toXml(), StandardCharsets.UTF_8);
    }

    @Test
    void anAttributeIsNotAddedToAValueThatIsAbsent() throws IOException {
        String scheme = "/Invoice/cac:InvoiceLine[1]/cac:Item[1]/cac:StandardItemIdentification[1]/cbc:ID[1]/@schemeID";
        var r = check(Fixture.BUYER_TRN, Fixture.invoice(), Map.of(scheme, "0160"), null, List.of(), Op.add(scheme, "0160", Proof.human()));
        assertFalse(r.verdicts().get(0).accepted());
        assertTrue(r.verdicts().get(0).reason().contains("not in the invoice"), r.verdicts().get(0).reason());
        assertFalse(r.doc().exists(InvoiceDoc.elementOf(scheme)), "no empty element may be left behind");
    }

    @Test
    void aRuleDecidesAValueTheFormatRequires() throws IOException {
        // absent, the rule is silent and only the format complains; present with a meaningless value, the rule fails
        var r = check(Fixture.BUYER_TRN, withoutBuyerTaxScheme(), Op.add(BUYER_SCHEME + "/cbc:ID[1]", "VAT", Proof.rule("ibr-133-ae")));
        assertTrue(r.verdicts().get(0).accepted(), r.verdicts().get(0).reason());
        assertEquals("rule", r.verdicts().get(0).strength());
        assertTrue(r.report().passes());
    }

    @Test
    void theSameProofDoesNotCarryAnotherValue() throws IOException {
        var r = check(Fixture.BUYER_TRN, withoutBuyerTaxScheme(), Op.add(BUYER_SCHEME + "/cbc:ID[1]", "GST", Proof.rule("ibr-133-ae")));
        assertFalse(r.verdicts().get(0).accepted());
        assertFalse(r.report().passes());
    }

    @Test
    void ofTwoAllowedValuesTheOneTheInvoiceAlreadyHalfSaysWins() {
        List<String> allowed = List.of("urn:example:billing-1@xx-1", "urn:example:selfbilling-1@xx-1");
        assertEquals("urn:example:billing-1@xx-1", Checker.nearest("urn:example:billing-1", allowed));
        assertEquals("urn:example:billing-1@xx-1", Checker.nearest("urn:other:network:billing:01", allowed));
        assertEquals("380", Checker.nearest("381", List.of("380", "480")));
    }

    @Test
    void noAllowedValueIsChosenWhenNoneStandsOut() {
        assertEquals(null, Checker.nearest("X", List.of("S", "Z", "E")), "equally far");
        assertEquals(null, Checker.nearest("999", List.of("380", "480")), "more than a slip away");
        assertEquals(null, Checker.nearest("", List.of("380", "480")), "nothing written");
        assertEquals(null, Checker.nearest("hello", List.of("urn:a:billing", "urn:a:selfbilling:x")), "no shared word");
    }

    @Test
    void oneKeystrokeUsesOnlyWhatWasTyped() {
        assertEquals(java.util.Set.of("00000000", "0000000000"), Checker.oneKeystroke("000000000"));
        assertTrue(Checker.oneKeystroke("12").containsAll(List.of("1", "2", "11", "22", "112", "122", "212", "121")));
        assertFalse(Checker.oneKeystroke("12").contains("13"), "a character nobody typed is never introduced");
        assertTrue(Checker.oneKeystroke("12345678901234567").isEmpty(), "long values are not searched");
    }

    @Test
    void aChangeThatOnlyMovesTheInvoiceOutOfARulesReachIsNotAFix() throws IOException {
        String scheme = "/Invoice/cac:AccountingCustomerParty[1]/cac:Party[1]/cbc:EndpointID[1]/@schemeID";
        String xml = Fixture.buyerWithoutTaxNumber();
        InvoiceDoc lie = InvoiceDoc.parse(xml.getBytes(StandardCharsets.UTF_8));
        lie.set(scheme, "0230");
        assertTrue(Fixture.validator().validate(Fixture.PACK, Fixture.VERSION, lie).passes(), "the official check alone accepts the one-digit change");

        var r = check("", xml, Op.set(scheme, "0230", Proof.rule("ibr-135-ae")));
        assertFalse(r.verdicts().get(0).accepted());
        assertTrue(r.verdicts().get(0).reason().contains("goes quiet"), r.verdicts().get(0).reason());
        assertEquals("0235", r.doc().get(scheme));
        assertFalse(r.report().passes());
    }

    @Test
    void aRuleIsAboutOneValueOnlyWhenItNamesNothingElse() {
        assertTrue(Checker.aboutOnly("matches(cbc:ProfileExecutionID, '^[01]{8}$')", "/Invoice/cbc:ProfileExecutionID[1]"));
        assertFalse(Checker.aboutOnly("cbc:EndpointID/@schemeID = '0235' and cac:PartyTaxScheme/cbc:CompanyID",
                "/Invoice/cac:AccountingCustomerParty[1]/cac:Party[1]/cbc:EndpointID[1]/@schemeID"));
    }

    @Test
    void aRecordAnOfficialPaperSaysWasReplacedDoesNotSettleTheValue() throws IOException {
        String renewed = """
                {"doc_id":"d-9","type":"tax_certificate","date":"2025-03-01","about":{"customer":"C-1"},"from":"portal download",
                 "text":"VAT REGISTRATION CERTIFICATE\\nTax Registration Number (TRN): 100999888700003\\nReplaces TRN 134567890123003."}""";
        Op op = Op.set(TRN_PATH, Fixture.BUYER_TRN, Proof.record("customer:C-1", "trn", "trim"));
        refused(check(Fixture.BUYER_TRN, Fixture.brokenTrn(), Map.of(), null, List.of(renewed), op), "may be out of date");

        var plain = check(Fixture.BUYER_TRN, Fixture.brokenTrn(), Map.of(), null, List.of(Fixture.CERTIFICATE), op);
        assertTrue(plain.verdicts().get(0).accepted(), "a paper that only confirms the record casts no doubt on it");
        assertEquals("record", plain.verdicts().get(0).strength());
    }
}
