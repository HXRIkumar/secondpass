package dev.secondpass.agent;

import dev.secondpass.Fixture;
import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.proof.Checker;
import dev.secondpass.proof.Op;
import dev.secondpass.proof.Proof;
import dev.secondpass.tenant.Evidence;
import dev.secondpass.tenant.Tenant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The tax breakdown says again what the lines of a category say. Once a line's reason for an exemption is proved, the
 * breakdown follows it, and it follows nothing else. Built on the official example with one exempt line.
 */
class BreakdownTest {
    private static final String LINE = "/Invoice/cac:InvoiceLine[2]/cac:Item[1]/cac:ClassifiedTaxCategory[1]/cbc:TaxExemptionReasonCode[1]";
    private static final String BREAKDOWN = "/Invoice/cac:TaxTotal[1]/cac:TaxSubtotal[2]/cac:TaxCategory[1]/cbc:TaxExemptionReasonCode[1]";

    @TempDir Path tmp;
    private InvoiceDoc whole;
    private String code;

    @BeforeEach
    void company() throws IOException {
        Path example = Fixture.example().resolveSibling("Continuous.supplies.xml");
        assumeTrue(Files.exists(example), "official rule files not downloaded");
        whole = InvoiceDoc.parse(Files.readAllBytes(example));
        code = whole.get(LINE);
        assumeTrue(code != null && !whole.exists(BREAKDOWN), "example layout changed");

        Files.createDirectories(tmp.resolve("records"));
        Files.createDirectories(tmp.resolve("documents"));
        Files.writeString(tmp.resolve("connector.json"), """
                {"tenant":"t-exempt",
                 "record_types":{"sales_invoice":{"key":"doc_no","authority":"system_of_record","links":{}}},
                 "document_types":{},
                 "authority_order":["system_of_record"],
                 "invoice_key":{"path":"/Invoice/cbc:ID","record":"sales_invoice","field":"doc_no"},
                 "lookups":{},
                 "field_map":[
                   {"path":"/Invoice/cac:InvoiceLine[*]/cac:Item/cac:ClassifiedTaxCategory/cbc:TaxExemptionReasonCode","from":"sales_invoice.lines[*].exemption_code","via":"trim"}]}
                """);
        Files.writeString(tmp.resolve("records/sales_invoice.jsonl"),
                "{\"doc_no\":\"" + whole.get("/Invoice/cbc:ID[1]") + "\",\"lines\":[{\"exemption_code\":\"\"},{\"exemption_code\":\"" + code + "\"}]}\n");
    }

    private Kernel.Result search(InvoiceDoc original) throws IOException {
        Evidence ev = Evidence.link(new Tenant(tmp), original);
        Checker checker = new Checker(Fixture.validator(), Fixture.PACK, Fixture.VERSION, ev, Map.of(), null);
        return new Kernel(checker, ev, true, false).run(original, List.of());
    }

    @Test
    void aReasonProvedForTheLineIsRepeatedInTheBreakdown() throws IOException {
        InvoiceDoc original = whole.copy();
        original.remove(LINE);
        assertTrue(Fixture.validator().validate(Fixture.PACK, Fixture.VERSION, original).fatalRuleIds().contains("ibr-167-ae"));

        Kernel.Result k = search(original);

        assertTrue(k.checked().report().passes());
        assertEquals(code, k.checked().doc().get(LINE));
        assertEquals(code, k.checked().doc().get(BREAKDOWN));
        Op repeated = k.ops().stream().filter(o -> o.path().equals(BREAKDOWN)).findFirst().orElseThrow();
        assertEquals("breakdown", repeated.proof().kind());
    }

    @Test
    void anInvoiceNobodyCorrectedIsLeftAsItIs() throws IOException {
        assertTrue(search(whole.copy()).ops().isEmpty(), "the example states the reason on the line only, and that is its business");
    }

    @Test
    void theBreakdownFollowsOnlyAProvedChange() throws IOException {
        Evidence ev = Evidence.link(new Tenant(tmp), whole);
        Checker checker = new Checker(Fixture.validator(), Fixture.PACK, Fixture.VERSION, ev, Map.of(), null);
        Checker.Verdict v = checker.check(whole, List.of(Op.add(BREAKDOWN, code, Proof.breakdown()))).verdicts().get(0);
        assertFalse(v.accepted());
        assertTrue(v.reason().contains("proven change"), v.reason());
    }

    @Test
    void theBreakdownCannotSayAnythingTheLinesDoNot() throws IOException {
        InvoiceDoc original = whole.copy();
        original.remove(LINE);
        Evidence ev = Evidence.link(new Tenant(tmp), original);
        Checker checker = new Checker(Fixture.validator(), Fixture.PACK, Fixture.VERSION, ev, Map.of(), null);
        List<Op> ops = new ArrayList<>(search(original).ops());
        ops.replaceAll(o -> o.path().equals(BREAKDOWN) ? Op.add(BREAKDOWN, "ANOTHER", Proof.breakdown()) : o);

        Checker.Result r = checker.check(original, ops);
        Checker.Verdict v = r.verdicts().get(ops.indexOf(ops.stream().filter(o -> o.path().equals(BREAKDOWN)).findFirst().orElseThrow()));
        assertFalse(v.accepted());
        assertFalse(r.doc().exists(BREAKDOWN));
    }
}
