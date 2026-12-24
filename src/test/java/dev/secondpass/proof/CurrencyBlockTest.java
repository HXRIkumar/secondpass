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
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * An invoice in one currency with its tax in another carries a rate, the tax total again in the tax currency and
 * the total with tax in that currency. The rules ask for these to be present and say little about their values, so
 * each one has to be held by something else.
 */
class CurrencyBlockTest {
    private static final String RATE = "/Invoice/cac:TaxExchangeRate[1]";
    private static final String RATE_VALUE = RATE + "/cbc:CalculationRate[1]";
    private static final String TAX = "/Invoice/cac:TaxTotal[1]/cbc:TaxAmount[1]";
    private static final String TAX_AGAIN = "/Invoice/cac:TaxTotal[2]/cbc:TaxAmount[1]";
    private static final String TOTAL = "/Invoice/cac:LegalMonetaryTotal[1]/cbc:TaxInclusiveAmount[1]";
    private static final String REF = "/Invoice/cac:AdditionalDocumentReference[1]";
    private static final String CONVERTED_TAX = "round(" + TAX + " * " + RATE_VALUE + ", 2)";
    private static final String CONVERTED_TOTAL = "round(" + TOTAL + " * " + RATE_VALUE + ", 2)";

    @TempDir Path tmp;

    @BeforeEach
    void needsRules() {
        assumeTrue(Fixture.available(), "official rule files not downloaded");
    }

    private Checker.Result check(Consumer<InvoiceDoc> damage, Op... ops) throws IOException {
        InvoiceDoc original = InvoiceDoc.parse(Fixture.export().getBytes(StandardCharsets.UTF_8));
        damage.accept(original);
        Evidence ev = Evidence.link(new Tenant(Fixture.tenant(tmp.resolve("t"), Fixture.BUYER_TRN)), original);
        return new Checker(Fixture.validator(), Fixture.PACK, Fixture.VERSION, ev, Map.of(), null).check(original, List.of(ops));
    }

    private static void withoutReference(InvoiceDoc doc) {
        doc.remove(REF);
    }

    private static void withoutTaxAgain(InvoiceDoc doc) {
        doc.remove("/Invoice/cac:TaxTotal[2]");
    }

    private static void withoutCodes(InvoiceDoc doc) {
        doc.remove(RATE + "/cbc:SourceCurrencyCode[1]");
        doc.remove(RATE + "/cbc:TargetCurrencyCode[1]");
    }

    private static Checker.Verdict verdict(Checker.Result r, String path) {
        return r.verdicts().stream().filter(v -> v.op().path().equals(path)).findFirst().orElseThrow();
    }

    private Op[] reference(String id, String formula, String total) {
        return new Op[]{
                Op.add(REF + "/cbc:ID[1]", id, Proof.example()),
                Op.add(REF + "/cbc:DocumentTypeCode[1]", "aedtotal-incl-vat", Proof.rule("ibr-175-ae")),
                Op.add(REF + "/cbc:DocumentDescription[1]", total, Proof.compute(formula))};
    }

    @Test
    void theExampleIsRejectedWithoutEachPart() throws IOException {
        assertFalse(check(CurrencyBlockTest::withoutReference).report().passes());
        assertFalse(check(CurrencyBlockTest::withoutTaxAgain).report().passes());
        assertFalse(check(CurrencyBlockTest::withoutCodes).report().passes());
    }

    @Test
    void buildsTheTotalInTheTaxCurrencyFromTheRate() throws IOException {
        var r = check(CurrencyBlockTest::withoutReference, reference("AED", CONVERTED_TOTAL, "913621.44"));
        assertTrue(r.report().passes());
        assertEquals("pack_example", verdict(r, REF + "/cbc:ID[1]").strength());
        assertEquals("rule", verdict(r, REF + "/cbc:DocumentTypeCode[1]").strength());
        assertEquals("compute_example", verdict(r, REF + "/cbc:DocumentDescription[1]").strength());
    }

    @Test
    void refusesATotalComputedSomeOtherWay() throws IOException {
        String twice = "round(" + TOTAL + " + " + TOTAL + ", 2)";
        var r = check(CurrencyBlockTest::withoutReference, reference("AED", twice, "497500.00"));
        assertFalse(verdict(r, REF + "/cbc:DocumentDescription[1]").accepted());
        assertFalse(r.report().passes(), "the rules take any number here, so the checker must not");
    }

    @Test
    void refusesARateTypedIntoTheFormula() throws IOException {
        var r = check(CurrencyBlockTest::withoutReference, reference("AED", "round(" + TOTAL + " * 3.67285, 2)", "913621.44"));
        Checker.Verdict v = verdict(r, REF + "/cbc:DocumentDescription[1]");
        assertFalse(v.accepted());
        assertTrue(v.reason().contains("number of its own"), v.reason());
    }

    @Test
    void refusesAReferenceNumberTheExamplesDoNotWrite() throws IOException {
        var r = check(CurrencyBlockTest::withoutReference, reference("TOTAL-1", CONVERTED_TOTAL, "913621.44"));
        assertFalse(verdict(r, REF + "/cbc:ID[1]").accepted());
        assertFalse(r.report().passes());
    }

    @Test
    void anExampleDoesNotVouchForAFieldTheRulesAlreadyPin() throws IOException {
        var r = check(CurrencyBlockTest::withoutCodes,
                Op.add(RATE + "/cbc:SourceCurrencyCode[1]", "USD", Proof.example()),
                Op.add(RATE + "/cbc:TargetCurrencyCode[1]", "AED", Proof.example()));
        assertFalse(r.verdicts().get(0).accepted());
        assertFalse(r.verdicts().get(1).accepted());
    }

    @Test
    void saysTheTaxTotalAgainInTheTaxCurrency() throws IOException {
        var r = check(doc -> {
                    withoutTaxAgain(doc);
                    doc.set(TAX, "100.00");
                },
                Op.add(TAX_AGAIN, "367.29", Proof.compute(CONVERTED_TAX)),
                Op.add(TAX_AGAIN + "/@currencyID", "AED", Proof.rule("ibr-175-ae")));
        assertEquals("compute_converted", verdict(r, TAX_AGAIN).strength());
        assertTrue(verdict(r, TAX_AGAIN + "/@currencyID").accepted());
        assertEquals("367.29", r.doc().get(TAX_AGAIN));
    }

    @Test
    void refusesATaxTotalThatIsNotTheTaxTotalConverted() throws IOException {
        var r = check(doc -> {
                    withoutTaxAgain(doc);
                    doc.set(TAX, "100.00");
                },
                Op.add(TAX_AGAIN, "913621.44", Proof.compute(CONVERTED_TOTAL)),
                Op.add(TAX_AGAIN + "/@currencyID", "AED", Proof.rule("ibr-175-ae")));
        assertFalse(verdict(r, TAX_AGAIN).accepted());
    }

    @Test
    void theRatesOwnCurrenciesComeFromTheRule() throws IOException {
        var r = check(CurrencyBlockTest::withoutCodes,
                Op.add(RATE + "/cbc:SourceCurrencyCode[1]", "USD", Proof.rule("ibr-153-ae")),
                Op.add(RATE + "/cbc:TargetCurrencyCode[1]", "AED", Proof.rule("ibr-153-ae")));
        assertTrue(r.report().passes());
        assertEquals("rule_echo", verdict(r, RATE + "/cbc:SourceCurrencyCode[1]").strength());
        assertEquals("rule", verdict(r, RATE + "/cbc:TargetCurrencyCode[1]").strength());
    }

    @Test
    void refusesTheWrongCurrencyOnTheRate() throws IOException {
        var r = check(CurrencyBlockTest::withoutCodes,
                Op.add(RATE + "/cbc:SourceCurrencyCode[1]", "AED", Proof.rule("ibr-153-ae")),
                Op.add(RATE + "/cbc:TargetCurrencyCode[1]", "AED", Proof.rule("ibr-153-ae")));
        assertFalse(verdict(r, RATE + "/cbc:SourceCurrencyCode[1]").accepted());
        assertFalse(r.report().passes());
    }
}
