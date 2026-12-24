package dev.secondpass.tenant;

import dev.secondpass.doc.InvoiceDoc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** How a field map turns one company's records into the values an invoice should carry. */
class EvidenceTest {
    @TempDir Path tmp;

    @Test
    void aConstantOnARepeatedElementIsWrittenOncePerLineOfTheRecord() throws IOException {
        Files.createDirectories(tmp.resolve("records"));
        Files.createDirectories(tmp.resolve("documents"));
        Files.writeString(tmp.resolve("connector.json"), """
                {"tenant":"t-lines",
                 "record_types":{"sales_invoice":{"key":"doc_no","authority":"system_of_record","links":{}}},
                 "document_types":{},
                 "authority_order":["system_of_record"],
                 "invoice_key":{"path":"/Invoice/cbc:ID","record":"sales_invoice","field":"doc_no"},
                 "lookups":{},
                 "field_map":[
                   {"path":"/Invoice/cac:InvoiceLine[*]/cac:Item/cac:CommodityClassification/cbc:ItemClassificationCode","from":"sales_invoice.lines[*].hs_code","via":"trim"},
                   {"path":"/Invoice/cac:InvoiceLine[*]/cac:Item/cac:CommodityClassification/cbc:ItemClassificationCode/@listID","from":"","via":"const:HS"},
                   {"path":"/CreditNote/cac:CreditNoteLine[*]/cbc:Note","from":"","via":"const:n/a"}]}
                """);
        Files.writeString(tmp.resolve("records/sales_invoice.jsonl"), """
                {"doc_no":"INV-1","lines":[{"hs_code":"847130"},{"hs_code":"851712"}]}
                """);
        InvoiceDoc invoice = InvoiceDoc.parse("""
                <Invoice xmlns="urn:oasis:names:specification:ubl:schema:xsd:Invoice-2"
                         xmlns:cbc="urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2"><cbc:ID>INV-1</cbc:ID></Invoice>
                """.getBytes(StandardCharsets.UTF_8));

        List<String> listIds = Evidence.link(new Tenant(tmp), invoice).mapped("Invoice").stream()
                .filter(m -> m.path().endsWith("/@listID"))
                .map(m -> m.path() + "=" + m.value())
                .toList();

        String code = "/cac:Item[1]/cac:CommodityClassification[1]/cbc:ItemClassificationCode[1]/@listID=HS";
        assertEquals(List.of("/Invoice/cac:InvoiceLine[1]" + code, "/Invoice/cac:InvoiceLine[2]" + code), listIds);
    }

    @Test
    void twoVersionsValidOnTheInvoiceDateSpeakOnlyWhereTheyAgree() throws IOException {
        Files.createDirectories(tmp.resolve("records"));
        Files.createDirectories(tmp.resolve("documents"));
        Files.writeString(tmp.resolve("connector.json"), """
                {"tenant":"t-versions",
                 "record_types":{
                   "sales_invoice":{"key":"doc_no","authority":"system_of_record","links":{"customer_no":"customer"}},
                   "customer":{"key":"customer_no","authority":"system_of_record","links":{}}},
                 "document_types":{},
                 "authority_order":["system_of_record"],
                 "invoice_key":{"path":"/Invoice/cbc:ID","record":"sales_invoice","field":"doc_no"},
                 "lookups":{},
                 "field_map":[
                   {"path":"/Invoice/cac:AccountingCustomerParty/cac:Party/cac:PartyLegalEntity/cbc:RegistrationName","from":"customer.name","via":"trim"},
                   {"path":"/Invoice/cac:AccountingCustomerParty/cac:Party/cac:PartyLegalEntity/cbc:CompanyID","from":"customer.licence","via":"trim"}]}
                """);
        Files.writeString(tmp.resolve("records/sales_invoice.jsonl"), """
                {"doc_no":"INV-1","customer_no":"C-1"}
                """);
        Files.writeString(tmp.resolve("records/customer.jsonl"), """
                {"customer_no":"C-1","name":"Noor Electronics","licence":"L-200","valid_from":"2026-05-01"}
                {"customer_no":"C-1","name":"Noor Electronics","licence":"L-100","valid_from":"2025-01-01","valid_to":"2026-08-01"}
                {"customer_no":"C-1","name":"Noor Trading","licence":"L-001","valid_from":"2020-01-01","valid_to":"2024-12-31"}
                """);
        InvoiceDoc invoice = InvoiceDoc.parse("""
                <Invoice xmlns="urn:oasis:names:specification:ubl:schema:xsd:Invoice-2"
                         xmlns:cbc="urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2"><cbc:ID>INV-1</cbc:ID>
                  <cbc:IssueDate>2026-06-15</cbc:IssueDate></Invoice>
                """.getBytes(StandardCharsets.UTF_8));

        List<Evidence.Mapped> mapped = Evidence.link(new Tenant(tmp), invoice).mapped("Invoice");

        Evidence.Mapped name = mapped.stream().filter(m -> m.path().endsWith("cbc:RegistrationName[1]")).findFirst().orElseThrow();
        Evidence.Mapped licence = mapped.stream().filter(m -> m.path().endsWith("cbc:CompanyID[1]")).findFirst().orElseThrow();
        assertEquals("Noor Electronics", name.value());
        assertNull(name.rivals());
        assertNull(licence.value());
        assertEquals(List.of("L-200", "L-100"), licence.rivals());
    }
}
