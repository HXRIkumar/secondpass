package dev.secondpass.agent;

import com.fasterxml.jackson.databind.JsonNode;
import dev.secondpass.Fixture;
import dev.secondpass.doc.InvoiceDoc;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static dev.secondpass.Fixture.TRN_PATH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The agent without a model: what it can prove from the company's own data, and what it must hand to a person. */
class CaseRunnerTest {
    @TempDir Path tmp;

    @BeforeEach
    void needsRules() {
        assumeTrue(Fixture.available(), "official rule files not downloaded");
    }

    private JsonNode run(String arm, String customerTrn, String xml, Path answers, String... docs) throws IOException {
        Path tenant = Fixture.tenant(tmp.resolve("tenant"), customerTrn, docs);
        Path cas = Fixture.caseDir(tmp.resolve("case"), "c-1", xml);
        return new CaseRunner(Fixture.validator(), null, Arm.of(arm)).run(cas, tenant, tmp.resolve("out-" + arm), answers);
    }

    private static String trn(JsonNode answer) {
        return InvoiceDoc.parse(answer.path("final_invoice").asText().getBytes(StandardCharsets.UTF_8)).get(TRN_PATH);
    }

    @Test
    void repairsFromTheCustomerRecord() throws IOException {
        JsonNode a = run("kernel", Fixture.BUYER_TRN, Fixture.brokenTrn(), null);
        assertTrue(a.path("passes").asBoolean());
        assertEquals(Fixture.BUYER_TRN, trn(a));
        assertEquals(0, a.path("questions").size());
        assertEquals(0, a.path("usage").path("model_calls").asInt());
        assertTrue(Files.exists(tmp.resolve("out-kernel/trace.jsonl")));
    }

    @Test
    void findsAMappingThatForgetsToRemoveSpaces() throws IOException {
        String spaced = "1345 6789 0123 003";
        JsonNode a = run("kernel", spaced, Fixture.invoice().replace(Fixture.BUYER_TRN, spaced), null);
        assertTrue(a.path("passes").asBoolean());
        assertEquals(Fixture.BUYER_TRN, trn(a));
        assertEquals("mapping", a.path("cause").path("kind").asText());
        assertEquals(Fixture.BUYER + "cac:PartyTaxScheme/cbc:CompanyID", a.path("cause").path("ref").asText());
    }

    @Test
    void asksAPersonWhenNothingProvesAValue() throws IOException {
        JsonNode a = run("kernel", "", Fixture.brokenTrn(), null, Fixture.EMAIL, Fixture.OTHER_CERTIFICATE);
        assertFalse(a.path("passes").asBoolean());
        assertEquals("1345", trn(a), "nothing unproven may be written");
        assertEquals(1, a.path("questions").size());
        assertEquals(TRN_PATH, a.path("questions").get(0).path("path").asText());
    }

    @Test
    void usesThePersonsAnswerInTheSecondRound() throws IOException {
        Path answers = tmp.resolve("answers.json");
        Files.writeString(answers, "[{\"path\":\"" + TRN_PATH + "\",\"answer\":\"" + Fixture.BUYER_TRN + "\",\"answered_by\":\"finance\",\"answered_at\":\"2026-12-24\"}]");
        JsonNode a = run("kernel", "", Fixture.brokenTrn(), answers);
        assertTrue(a.path("passes").asBoolean());
        assertEquals(Fixture.BUYER_TRN, trn(a));
        assertEquals("human", a.path("changes").get(0).path("strength").asText());
    }

    @Test
    void repairsATaxTotalFromTheOtherAmountsWithoutAModel() throws IOException {
        String total = "/Invoice/cac:TaxTotal[1]/cbc:TaxAmount[1]";
        String xml = Fixture.invoice().replace("<cbc:TaxAmount currencyID=\"AED\">532.16</cbc:TaxAmount>", "<cbc:TaxAmount currencyID=\"AED\">533.16</cbc:TaxAmount>");
        assumeTrue(!xml.equals(Fixture.invoice()), "example layout changed");
        JsonNode a = run("kernel", Fixture.BUYER_TRN, xml, null);
        assertTrue(a.path("passes").asBoolean());
        assertEquals("532.16", InvoiceDoc.parse(a.path("final_invoice").asText().getBytes(StandardCharsets.UTF_8)).get(total));
        assertEquals("compute", a.path("changes").get(0).path("strength").asText());
        assertEquals(0, a.path("usage").path("model_calls").asInt());
    }

    @Test
    void repairsAPayableAmountFromTheOtherAmountsWithoutAModel() throws IOException {
        String payable = "/Invoice/cac:LegalMonetaryTotal[1]/cbc:PayableAmount[1]";
        InvoiceDoc doc = InvoiceDoc.parse(Fixture.invoice().getBytes(StandardCharsets.UTF_8));
        String right = doc.get(payable);
        doc.set(payable, new java.math.BigDecimal(right).add(java.math.BigDecimal.TEN).toPlainString());
        JsonNode a = run("kernel", Fixture.BUYER_TRN, new String(doc.toXml(), StandardCharsets.UTF_8), null);
        assertTrue(a.path("passes").asBoolean());
        String repaired = InvoiceDoc.parse(a.path("final_invoice").asText().getBytes(StandardCharsets.UTF_8)).get(payable);
        assertEquals(0, new java.math.BigDecimal(right).compareTo(new java.math.BigDecimal(repaired)), repaired);
        assertEquals(1, a.path("changes").size(), "only the wrong amount may change");
    }

    @Test
    void leavesTheInvoiceAloneWhenToldToDoNothing() throws IOException {
        JsonNode a = run("nothing", Fixture.BUYER_TRN, Fixture.brokenTrn(), null);
        assertFalse(a.path("passes").asBoolean());
        assertEquals("1345", trn(a));
    }
}
