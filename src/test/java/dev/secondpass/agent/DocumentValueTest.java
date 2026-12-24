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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A value read from a document is written the way the company writes that field, and the checker holds it to that. */
class DocumentValueTest {
    private static final String EMIRATE = "/Invoice/cac:AccountingCustomerParty[1]/cac:Party[1]/cac:PostalAddress[1]/cbc:CountrySubentity[1]";
    private static final String CODE = "/Invoice/cac:InvoiceLine[1]/cac:Item[1]/cac:CommodityClassification[1]/cbc:ItemClassificationCode[1]";
    private static final String LICENCE = """
            {"doc_id":"d-1","type":"trade_licence","date":"2026-01-10","about":{"customer":"C-1"},"from":"licensing office",
             "text":"TRADE LICENCE\\nLegal name: Noor Electronics\\nAddress: Port Road, Unit 41, Al Quoz, Dubai\\nGoods: Gypsum board, HS 5569.49.09"}""";

    @TempDir Path tmp;
    private InvoiceDoc invoice;
    private Evidence ev;

    @BeforeEach
    void company() throws IOException {
        Files.createDirectories(tmp.resolve("records"));
        Files.createDirectories(tmp.resolve("documents"));
        Files.writeString(tmp.resolve("connector.json"), """
                {"tenant":"t-doc",
                 "record_types":{
                   "sales_invoice":{"key":"doc_no","authority":"system_of_record","links":{"customer_no":"customer"}},
                   "customer":{"key":"customer_no","authority":"system_of_record","links":{}}},
                 "document_types":{"trade_licence":{"authority":"official"}},
                 "authority_order":["official","system_of_record"],
                 "invoice_key":{"path":"/Invoice/cbc:ID","record":"sales_invoice","field":"doc_no"},
                 "lookups":{"emirate":{"Dubai":"DXB","Sharjah":"SHJ"}},
                 "field_map":[
                   {"path":"%scac:PostalAddress/cbc:CountrySubentity","from":"customer.region","via":"lookup:emirate"},
                   {"path":"/Invoice/cac:InvoiceLine[*]/cac:Item/cac:CommodityClassification/cbc:ItemClassificationCode","from":"sales_invoice.lines[*].hs_code","via":"trim"}]}
                """.formatted(Fixture.BUYER));
        Files.writeString(tmp.resolve("records/sales_invoice.jsonl"), """
                {"doc_no":"AE-01TEST","customer_no":"C-1","lines":[{"hs_code":""}]}
                {"doc_no":"AE-02","customer_no":"C-2","lines":[{"hs_code":"84713000"},{"hs_code":"85171200"}]}
                {"doc_no":"AE-03","customer_no":"C-2","lines":[{"hs_code":"39269099"}]}
                """);
        Files.writeString(tmp.resolve("records/customer.jsonl"), """
                {"customer_no":"C-1","region":""}
                {"customer_no":"C-2","region":"Sharjah"}
                """);
        Files.writeString(tmp.resolve("documents/d-1.json"), LICENCE);
        invoice = InvoiceDoc.parse(Fixture.invoice().getBytes(StandardCharsets.UTF_8));
        ev = Evidence.link(new Tenant(tmp), invoice);
    }

    private static Op read(String path, String quote, String words) {
        return Op.set(path, words, Proof.document("d-1", quote, words, "identity"));
    }

    @Test
    void aFieldWithACodeTableIsWrittenThroughIt() {
        Op op = CaseRunner.written(ev, "Invoice", read(EMIRATE, "Address: Port Road, Unit 41, Al Quoz, Dubai", "Dubai"));
        assertEquals("DXB", op.value());
        assertEquals("lookup:emirate", op.proof().via());
    }

    @Test
    void wordsTheCodeTableDoesNotKnowAreLeftForTheCheckerToRefuse() {
        Op asRead = read(EMIRATE, "Address: Port Road, Unit 41, Al Quoz, Dubai", "Al Quoz");
        assertEquals(asRead, CaseRunner.written(ev, "Invoice", asRead));
    }

    @Test
    void aCodeIsWrittenInTheFormEveryOtherRecordGivesIt() {
        Op op = CaseRunner.written(ev, "Invoice", read(CODE, "Goods: Gypsum board, HS 5569.49.09", "5569.49.09"));
        assertEquals("55694909", op.value());
        assertEquals("alnum", op.proof().via());
    }

    @Test
    void aFewBadlyKeptRecordsDoNotChangeHowTheCompanyWritesACode() throws IOException {
        Files.writeString(tmp.resolve("records/sales_invoice.jsonl"), """
                {"doc_no":"AE-01TEST","customer_no":"C-1","lines":[{"hs_code":""}]}
                {"doc_no":"AE-02","customer_no":"C-2","lines":[{"hs_code":"84713000"},{"hs_code":"85171200"}]}
                {"doc_no":"AE-03","customer_no":"C-2","lines":[{"hs_code":"39269099"},{"hs_code":"73181500"}]}
                {"doc_no":"AE-04","customer_no":"C-2","lines":[{"hs_code":"3926.90.99"},{"hs_code":"94054090"}]}
                """);
        Evidence kept = Evidence.link(new Tenant(tmp), invoice);
        Op op = CaseRunner.written(kept, "Invoice", read(CODE, "Goods: Gypsum board, HS 5569.49.09", "5569.49.09"));
        assertEquals("55694909", op.value(), "five records in six write digits only");
    }

    @Test
    void theCheckerRefusesTheDocumentsWordsWhereTheCompanyWritesACode() {
        assumeTrue(Fixture.available(), "official rule files not downloaded");
        Checker checker = new Checker(Fixture.validator(), Fixture.PACK, Fixture.VERSION, ev, Map.of(), null);
        Op asRead = read(EMIRATE, "Address: Port Road, Unit 41, Al Quoz, Dubai", "Dubai");
        Op raw = invoice.exists(EMIRATE) ? asRead : Op.add(EMIRATE, asRead.value(), asRead.proof());

        Checker.Verdict refused = checker.check(invoice, List.of(raw)).verdicts().get(0);
        assertFalse(refused.accepted());
        assertTrue(refused.reason().contains("code table"), refused.reason());

        Op coded = CaseRunner.written(ev, "Invoice", raw);
        Checker.Verdict accepted = checker.check(invoice, List.of(coded)).verdicts().get(0);
        assertTrue(accepted.accepted(), String.valueOf(accepted.reason()));
        assertEquals("document:official", accepted.strength());
    }
}
