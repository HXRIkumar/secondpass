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
import java.nio.file.Files;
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
    void rebuildsWhatAnInvoiceInAnotherCurrencyOwesTheTaxCurrency() throws IOException {
        assumeTrue(Fixture.available(), "official rule files not downloaded");
        InvoiceDoc whole = InvoiceDoc.parse(Fixture.export().getBytes(StandardCharsets.UTF_8));
        InvoiceDoc original = whole.copy();
        original.remove("/Invoice/cac:AdditionalDocumentReference[1]");
        original.remove("/Invoice/cac:TaxTotal[2]");
        original.remove("/Invoice/cac:TaxExchangeRate[1]/cbc:SourceCurrencyCode[1]");
        original.remove("/Invoice/cac:TaxExchangeRate[1]/cbc:TargetCurrencyCode[1]");
        assertFalse(Fixture.validator().validate(Fixture.PACK, Fixture.VERSION, original).passes());

        // This company invoices abroad: its mapping does not fix the invoice currency.
        Path tenant = Fixture.tenant(tmp.resolve("t"), Fixture.BUYER_TRN);
        Path connector = tenant.resolve("connector.json");
        Files.writeString(connector, Files.readString(connector).replace("const:AED", "const:USD"));
        Evidence ev = Evidence.link(new Tenant(tenant), original);
        Checker checker = new Checker(Fixture.validator(), Fixture.PACK, Fixture.VERSION, ev, Map.of(), null);
        Kernel.Result k = new Kernel(checker, ev, true, false).run(original, List.of());

        assertTrue(k.checked().report().passes(), k.checked().report().fatalRuleIds() + " " + k.ops());
        for (String path : List.of("/Invoice/cac:AdditionalDocumentReference[1]/cbc:ID[1]",
                "/Invoice/cac:AdditionalDocumentReference[1]/cbc:DocumentTypeCode[1]",
                "/Invoice/cac:AdditionalDocumentReference[1]/cbc:DocumentDescription[1]",
                "/Invoice/cac:TaxTotal[2]/cbc:TaxAmount[1]", "/Invoice/cac:TaxTotal[2]/cbc:TaxAmount[1]/@currencyID",
                "/Invoice/cac:TaxExchangeRate[1]/cbc:SourceCurrencyCode[1]", "/Invoice/cac:TaxExchangeRate[1]/cbc:TargetCurrencyCode[1]")) {
            assertTrue(dev.secondpass.proof.Values.same(whole.get(path), k.checked().doc().get(path)), path + " = " + k.checked().doc().get(path));
        }
        assertEquals(7, k.ops().size(), "nothing else is touched");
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

    @Test
    void aTaxNumberFromTheRecordBringsTheRestOfAGroupTheInvoiceNeverHad() throws IOException {
        assumeTrue(Fixture.available(), "official rule files not downloaded");
        InvoiceDoc original = InvoiceDoc.parse(Fixture.buyerWithoutTaxNumber().getBytes(StandardCharsets.UTF_8));
        Evidence ev = Evidence.link(new Tenant(Fixture.tenant(tmp.resolve("t"), Fixture.BUYER_TRN)), original);
        Checker checker = new Checker(Fixture.validator(), Fixture.PACK, Fixture.VERSION, ev, Map.of(), null);
        Kernel.Result k = new Kernel(checker, ev, true, false).run(original, List.of());

        assertTrue(k.checked().report().passes());
        assertEquals(Fixture.BUYER_TRN, k.checked().doc().get(BUYER + "/cac:PartyTaxScheme[1]/cbc:CompanyID[1]"));
        assertEquals("VAT", k.checked().doc().get(BUYER + "/cac:PartyTaxScheme[1]/cac:TaxScheme[1]/cbc:ID[1]"));
        assertEquals("0235", k.checked().doc().get(BUYER + "/cbc:EndpointID[1]/@schemeID"), "who the rule applies to is not touched");
    }

    @Test
    void aCorrectedValueBringsTheRestOfItsAddressFromTheSameRecord() throws IOException {
        assumeTrue(Fixture.available(), "official rule files not downloaded");
        String address = BUYER + "/cac:PostalAddress[1]";
        InvoiceDoc original = InvoiceDoc.parse(Fixture.invoice().getBytes(StandardCharsets.UTF_8));
        original.set(address + "/cbc:CountrySubentity[1]", "ABU");
        assertFalse(Fixture.validator().validate(Fixture.PACK, Fixture.VERSION, original).passes());

        Path t = Fixture.tenant(tmp.resolve("t"), Fixture.BUYER_TRN);
        String party = "/Invoice/cac:AccountingCustomerParty/cac:Party/cac:PostalAddress/cbc:";
        Files.writeString(t.resolve("connector.json"), Files.readString(t.resolve("connector.json")).replace("\"field_map\":[", """
                "field_map":[
                  {"path":"%1$sCountrySubentity","from":"customer.emirate","via":"trim"},
                  {"path":"%1$sStreetName","from":"customer.street","via":"trim"},
                  {"path":"%1$sCityName","from":"customer.city","via":"trim"},""".formatted(party)));
        Files.writeString(t.resolve("records/customer.jsonl"), """
                {"customer_no":"C-1","legal_name":"Noor Electronics","trn":"%s","emirate":"DXB","street":"14 Creek Road","city":"Dubai"}
                """.formatted(Fixture.BUYER_TRN));

        Evidence ev = Evidence.link(new Tenant(t), original);
        Checker checker = new Checker(Fixture.validator(), Fixture.PACK, Fixture.VERSION, ev, Map.of(), null);
        Kernel.Result k = new Kernel(checker, ev, true, false).run(original, List.of());

        assertTrue(k.checked().report().passes());
        assertEquals("DXB", k.checked().doc().get(address + "/cbc:CountrySubentity[1]"));
        assertEquals("14 Creek Road", k.checked().doc().get(address + "/cbc:StreetName[1]"), "the rules never look at the street, the record still decides it");
        assertEquals("Dubai", k.checked().doc().get(address + "/cbc:CityName[1]"));

        // The same holds with the search switched off, when someone else proposed the one correction the rules ask for.
        Op emirate = Op.set(address + "/cbc:CountrySubentity[1]", "DXB", Proof.record("customer:C-1", "emirate", "trim"));
        Kernel.Result alone = new Kernel(checker, ev, false, false).run(original, List.of(emirate));
        assertTrue(alone.checked().report().passes());
        assertEquals("14 Creek Road", alone.checked().doc().get(address + "/cbc:StreetName[1]"));
        assertEquals("Dubai", alone.checked().doc().get(address + "/cbc:CityName[1]"));
        assertTrue(new Kernel(checker, ev, false, false).run(original, List.of()).ops().isEmpty(), "with nothing proposed, nothing is changed");
    }

    @Test
    void aBlockACorrectionStartedIsNotDoneUntilEveryMappedFieldOfItIsThere() throws IOException {
        String address = BUYER + "/cac:PostalAddress[1]";
        InvoiceDoc original = InvoiceDoc.parse(Fixture.invoice().getBytes(StandardCharsets.UTF_8));
        original.remove(address);
        Path t = Fixture.tenant(tmp.resolve("t"), Fixture.BUYER_TRN);
        String party = "/Invoice/cac:AccountingCustomerParty/cac:Party/cac:PostalAddress/cbc:";
        Files.writeString(t.resolve("connector.json"), Files.readString(t.resolve("connector.json")).replace("\"field_map\":[", """
                "field_map":[
                  {"path":"%1$sCountrySubentity","from":"customer.emirate","via":"trim"},
                  {"path":"%1$sStreetName","from":"customer.street","via":"trim"},""".formatted(party)));
        Evidence ev = Evidence.link(new Tenant(t), original);

        InvoiceDoc fixed = original.copy();
        Op emirate = Op.add(address + "/cbc:CountrySubentity[1]", "DXB", Proof.human());
        fixed.add(emirate.path(), "DXB", (parent, step, existing) -> null);
        assertEquals(List.of(address + "/cbc:StreetName[1]"), Kernel.unfinished(ev, original, fixed, List.of(emirate)));

        fixed.add(address + "/cbc:StreetName[1]", "14 Creek Road", (parent, step, existing) -> null);
        assertEquals(List.of(), Kernel.unfinished(ev, original, fixed, List.of(emirate)));

        InvoiceDoc had = InvoiceDoc.parse(Fixture.invoice().getBytes(StandardCharsets.UTF_8));
        had.remove(address + "/cbc:StreetName[1]");
        Op one = Op.add(address + "/cbc:CountrySubentity[1]", "DXB", Proof.human());
        assertEquals(List.of(), Kernel.unfinished(Evidence.link(new Tenant(t), had), had, had, List.of(one)),
                "a field added to a block the invoice already had starts nothing");
    }

    @Test
    void aRuleReportedAtALineCanBeAboutTheBuyer() {
        String line = "/Invoice/cac:InvoiceLine[3]/cac:Item[1]/cac:ClassifiedTaxCategory[1]";
        String test = "exists(../../../cac:AccountingCustomerParty/cac:Party/cac:PartyTaxScheme/cbc:CompanyID)";
        assertTrue(Kernel.pointed(BUYER + "/cac:PartyTaxScheme[1]/cbc:CompanyID[1]", line, test));
        assertTrue(Kernel.concerns(BUYER + "/cac:PartyTaxScheme[1]/cbc:CompanyID[1]", line, test));
        assertFalse(Kernel.pointed("/Invoice/cac:AccountingSupplierParty[1]/cac:Party[1]/cac:PartyTaxScheme[1]/cbc:CompanyID[1]", line, test),
                "the seller's number has the same name and is not what the rule walks to");
        assertFalse(Kernel.pointed(BUYER + "/cac:PartyLegalEntity[1]/cbc:CompanyID[1]", line, test));
    }
}
