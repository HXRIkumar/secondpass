package dev.secondpass.agent;

import dev.secondpass.Fixture;
import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.proof.Checker;
import dev.secondpass.proof.Op;
import dev.secondpass.proof.Proof;
import dev.secondpass.tenant.Evidence;
import dev.secondpass.tenant.Tenant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** What the search finds on its own, with no language model. */
class KernelTest {
    private static final String BUYER = "/Invoice/cac:AccountingCustomerParty[1]/cac:Party[1]";

    @TempDir Path tmp;

    @Test
    void fillsACodeTheFormatRequiresWhenARuleLeavesOneValue() throws IOException {
        assumeTrue(Fixture.available(), "official rule files not downloaded");
        InvoiceDoc original = InvoiceDoc.parse(Fixture.invoice().getBytes(StandardCharsets.UTF_8));
        original.remove(BUYER + "/cac:PartyTaxScheme[1]/cac:TaxScheme[1]");
        assertFalse(Fixture.validator().validate(Fixture.PACK, Fixture.VERSION, original).passes());

        Evidence ev = Evidence.link(new Tenant(Fixture.tenant(tmp.resolve("t"), Fixture.BUYER_TRN)), original);
        Checker checker = new Checker(Fixture.validator(), Fixture.PACK, Fixture.VERSION, ev, Map.of(), null);
        Kernel.Result k = new Kernel(checker, ev, true, false).run(original, List.of());

        assertTrue(k.checked().report().passes());
        assertEquals(1, k.ops().size());
        assertEquals(BUYER + "/cac:PartyTaxScheme[1]/cac:TaxScheme[1]/cbc:ID[1]", k.ops().get(0).path());
        assertEquals("VAT", k.ops().get(0).value());
        assertEquals("rule", k.ops().get(0).proof().kind());
    }

    @Test
    void aProvedValueBringsItsSmallGroupAndNothingWider() {
        List<Op> ops = List.of(Op.add(BUYER + "/cac:PartyLegalEntity[1]/cbc:CompanyID[1]", "CN-1", Proof.human()));
        assertTrue(Kernel.near(BUYER + "/cac:PartyLegalEntity[1]/cbc:CompanyID[1]/@schemeAgencyID", ops));
        assertTrue(Kernel.near(BUYER + "/cac:PartyLegalEntity[1]/cbc:RegistrationName[1]", ops));
        assertFalse(Kernel.near(BUYER + "/cac:PartyTaxScheme[1]/cbc:CompanyID[1]", ops));

        List<Op> line = List.of(Op.set("/Invoice/cac:InvoiceLine[2]/cbc:InvoicedQuantity[1]", "2", Proof.human()));
        assertFalse(Kernel.near("/Invoice/cac:InvoiceLine[2]/cac:Price[1]/cbc:PriceAmount[1]", line), "a whole line is not a small group");
        assertFalse(Kernel.near("/Invoice/cbc:DueDate[1]", List.of(Op.set("/Invoice/cbc:IssueDate[1]", "2026-01-01", Proof.human()))));
    }

    @Test
    void namesRecordFieldsTheWayAPersonCountsThem() {
        assertEquals("services[2].hs", Kernel.oneBased("services[1].hs"));
        assertEquals("trn", Kernel.oneBased("trn"));
    }

    @Test
    void doesNotEscapeARuleByChangingWhoItAppliesTo() throws IOException {
        assumeTrue(Fixture.available(), "official rule files not downloaded");
        InvoiceDoc original = InvoiceDoc.parse(Fixture.buyerWithoutTaxNumber().getBytes(StandardCharsets.UTF_8));
        Evidence ev = Evidence.link(new Tenant(Fixture.tenant(tmp.resolve("t"), "")), original);
        Checker checker = new Checker(Fixture.validator(), Fixture.PACK, Fixture.VERSION, ev, Map.of(), null);
        Kernel.Result k = new Kernel(checker, ev, true, false).run(original, List.of());

        assertFalse(k.checked().report().passes(), "nothing on file gives the buyer's tax number, so the invoice stays rejected");
        assertEquals("0235", k.checked().doc().get(BUYER + "/cbc:EndpointID[1]/@schemeID"));
        assertTrue(k.open().stream().anyMatch(o -> o.ruleId().equals("ibr-135-ae")), "the failure is left for a person");
    }
}
