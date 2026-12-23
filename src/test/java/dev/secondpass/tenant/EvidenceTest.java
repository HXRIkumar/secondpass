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
}
