package dev.secondpass.agent;

import com.fasterxml.jackson.databind.JsonNode;
import dev.secondpass.Fixture;
import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.proof.Op;
import dev.secondpass.proof.Proof;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The calculation is worked out from the inputs as a whole, and the inputs are never written. */
class ArithmeticTest {
    private static final String TOTALS = "/Invoice/cac:LegalMonetaryTotal[1]/";
    private static final String LINE = "/Invoice/cac:InvoiceLine[1]/";
    private static final String SUBTOTAL = "/Invoice/cac:TaxTotal[1]/cac:TaxSubtotal[1]/";
    private static final String BASE_ONE = "<cbc:BaseQuantity unitCode=\"H87\">1</cbc:BaseQuantity>";
    private static final String BASE_TEN = "<cbc:BaseQuantity unitCode=\"H87\">10</cbc:BaseQuantity>";

    @TempDir Path tmp;

    @BeforeEach
    void needsRules() {
        assumeTrue(Fixture.available(), "official rule files not downloaded");
    }

    private InvoiceDoc run(String xml) throws IOException {
        Path tenant = Fixture.tenant(tmp.resolve("tenant"), Fixture.BUYER_TRN);
        Path cas = Fixture.caseDir(tmp.resolve("case"), "c-1", xml);
        JsonNode a = new CaseRunner(Fixture.validator(), null, Arm.of("kernel")).run(cas, tenant, tmp.resolve("out"), null);
        assertTrue(a.path("passes").asBoolean(), a.toPrettyString());
        for (JsonNode c : a.path("changes")) {
            assertTrue(c.path("accepted").asBoolean(), c.toPrettyString());
            assertTrue(c.path("strength").asText().startsWith("compute"), c.toPrettyString());
        }
        return InvoiceDoc.parse(a.path("final_invoice").asText().getBytes(StandardCharsets.UTF_8));
    }

    private static void has(InvoiceDoc doc, Map<String, String> values) {
        values.forEach((path, value) -> assertEquals(0, new java.math.BigDecimal(value).compareTo(new java.math.BigDecimal(doc.get(path))), path));
    }

    private List<Op> derive(String xml, List<Op> taken) throws IOException {
        InvoiceDoc doc = InvoiceDoc.parse(xml.getBytes(StandardCharsets.UTF_8));
        Evidence ev = Evidence.link(new Tenant(Fixture.tenant(tmp.resolve("t"), Fixture.BUYER_TRN)), doc);
        return Arithmetic.derive(ev, doc, doc, taken);
    }

    @Test
    void aWrongLineCarriesDownToThePayableAmount() throws IOException {
        InvoiceDoc doc = run(Fixture.invoice().replace(BASE_ONE, BASE_TEN));
        has(doc, Map.ofEntries(
                Map.entry(LINE + "cbc:LineExtensionAmount[1]", "1666.00"),
                Map.entry(LINE + "cac:ItemPriceExtension[1]/cac:TaxTotal[1]/cbc:TaxAmount[1]", "83.30"),
                Map.entry(LINE + "cac:ItemPriceExtension[1]/cbc:Amount[1]", "1749.30"),
                Map.entry(TOTALS + "cbc:LineExtensionAmount[1]", "1666.00"),
                Map.entry(TOTALS + "cbc:TaxExclusiveAmount[1]", "1823.29"),
                Map.entry(SUBTOTAL + "cbc:TaxableAmount[1]", "1823.29"),
                Map.entry(SUBTOTAL + "cbc:TaxAmount[1]", "91.16"),
                Map.entry("/Invoice/cac:TaxTotal[1]/cbc:TaxAmount[1]", "91.16"),
                Map.entry(TOTALS + "cbc:TaxInclusiveAmount[1]", "1914.45"),
                Map.entry(TOTALS + "cbc:PayableAmount[1]", "1914.50")));
        // the inputs stay as they were
        has(doc, Map.of(
                LINE + "cbc:InvoicedQuantity[1]", "2000",
                LINE + "cac:Price[1]/cbc:PriceAmount[1]", "4.9",
                LINE + "cac:Price[1]/cbc:BaseQuantity[1]", "10",
                TOTALS + "cbc:AllowanceTotalAmount[1]", "262.15",
                TOTALS + "cbc:ChargeTotalAmount[1]", "419.44",
                TOTALS + "cbc:PayableRoundingAmount[1]", "0.05"));
    }

    @Test
    void anInflatedTaxTotalIsBroughtBackWithEverythingAfterIt() throws IOException {
        String xml = Fixture.invoice()
                .replace(">532.16<", ">600.00<")
                .replace(">11175.45<", ">11243.29<")
                .replace(">11175.5<", ">11243.34<");
        InvoiceDoc doc = run(xml);
        has(doc, Map.of(
                "/Invoice/cac:TaxTotal[1]/cbc:TaxAmount[1]", "532.16",
                SUBTOTAL + "cbc:TaxAmount[1]", "532.1645",
                TOTALS + "cbc:TaxInclusiveAmount[1]", "11175.45",
                TOTALS + "cbc:PayableAmount[1]", "11175.50"));
    }

    @Test
    void thePrepaidAmountIsTakenOffAndKept() throws IOException {
        String xml = Fixture.invoice().replace("<cbc:PayableRoundingAmount",
                "<cbc:PrepaidAmount currencyID=\"AED\">5000</cbc:PrepaidAmount><cbc:PayableRoundingAmount");
        InvoiceDoc doc = run(xml);
        has(doc, Map.of(TOTALS + "cbc:PrepaidAmount[1]", "5000", TOTALS + "cbc:PayableAmount[1]", "6175.50"));
    }

    @Test
    void aConsistentInvoiceGetsNoChange() throws IOException {
        assertEquals(List.of(), derive(Fixture.invoice(), List.of()));
    }

    @Test
    void nothingWhenADecidedValueWouldHaveToMove() throws IOException {
        // an earlier step set the subtotal's tax: the chain cannot reach it, so none of it is proposed
        Op decided = Op.set(SUBTOTAL + "cbc:TaxAmount[1]", "532.1645", Proof.unbacked());
        assertEquals(List.of(), derive(Fixture.invoice().replace(BASE_ONE, BASE_TEN), List.of(decided)));
    }

    @Test
    void nothingWhenALineFitsNoSubtotal() throws IOException {
        String xml = Fixture.invoice().replace(BASE_ONE, BASE_TEN)
                .replaceFirst("(<cac:ClassifiedTaxCategory>\\s*<cbc:ID>S</cbc:ID>\\s*<cbc:Percent>)5(</cbc:Percent>)", "$17$2");
        assertTrue(xml.contains("<cbc:Percent>7</cbc:Percent>"));
        assertEquals(List.of(), derive(xml, List.of()));
    }
}
